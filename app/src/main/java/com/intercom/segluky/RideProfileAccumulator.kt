package com.intercom.segluky

import kotlin.math.abs

/**
 * Agrega las muestras del WT9011 a 2 Hz y construye el resumen del recorrido.
 *
 * El sensor entrega unos 50 Hz; guardar todo seria innecesario y caro. Cada
 * bloque de [samplePeriodMs] se queda con la inclinacion de mayor valor absoluto
 * (el apice de la curva) y con la ultima velocidad GPS fresca. Solo los bloques
 * en movimiento (>= [minMovingSpeedKmh]) entran en el perfil, los maximos y el
 * balance; asi una moto parada en la pata de cabra no ensucia el mapa de calor.
 *
 * Es Kotlin puro: no toca Android, archivos ni relojes. Todas las marcas de
 * tiempo las pone quien lo usa.
 */
class RideProfileAccumulator(
    private val id: String,
    private val startedAtWallMs: Long,
    private val startedAtElapsedMs: Long,
    private val samplePeriodMs: Long = DEFAULT_SAMPLE_PERIOD_MS,
    private val minMovingSpeedKmh: Float = DEFAULT_MIN_MOVING_SPEED_KMH,
    private val speedMaxAgeMs: Long = DEFAULT_SPEED_MAX_AGE_MS,
    private val maxValidLeanDeg: Float = DEFAULT_MAX_VALID_LEAN_DEG,
    private val onBucket: (RideBucket) -> Unit = {}
) {
    private var bucketStartElapsedMs: Long? = null
    private var bucketMaxLeanDeg: Float? = null
    private var bucketMaxPitchDeg: Float? = null
    private var lastLeanAtElapsedMs: Long? = null
    private var lastSpeedKmh: Float? = null
    private var lastSpeedAtElapsedMs: Long? = null

    private var totalBuckets = 0
    private var movingBuckets = 0
    private var maxLeanRightDeg = 0f
    private var minLeanLeftDeg = 0f
    private val p90Values = ArrayList<Float>(512)
    private val heatmap = FloatArray(RideHeatmap.CELLS)
    private var timeOver20Ms = 0L
    private var timeOver30Ms = 0L
    private var leftTimeMs = 0L
    private var rightTimeMs = 0L
    private var speedSum = 0.0
    private var speedSamples = 0
    private var maxSpeedKmh = 0f
    private var distanceM = 0.0
    private var gaps = 0
    private val chartPoints = ArrayList<RideChartPoint>(256)
    private var nextChartAtMs = 0L
    private var startLocation: RideGeoPoint? = null
    private var endLocation: RideGeoPoint? = null

    /** Velocidad GPS. Se guarda la ultima aunque el bloque aun no haya cerrado. */
    fun onSpeed(timestampMs: Long, speedKmh: Float) {
        if (!timestampMs.isFiniteTimestamp()) return
        if (!speedKmh.isFinite() || speedKmh < 0f || speedKmh > MAX_SPEED_KMH) return
        lastSpeedKmh = speedKmh
        lastSpeedAtElapsedMs = timestampMs
    }

    /** Distancia recorrida entre dos fixes GPS validos, en metros. */
    fun onDistance(deltaMeters: Double) {
        if (!deltaMeters.isFinite() || deltaMeters <= 0.0 || deltaMeters > MAX_DISTANCE_JUMP_M) return
        distanceM += deltaMeters
    }

    /**
     * Fix GPS valido durante la grabacion. El primero queda como inicio y el
     * ultimo como fin; los recorridos sin GPS se quedan sin coordenadas.
     */
    fun onLocation(latitude: Double, longitude: Double) {
        val point = RideGeoPoint(latitude, longitude)
        if (!point.isValid) return
        if (startLocation == null) startLocation = point
        endLocation = point
    }

    /**
     * Muestra de inclinacion lateral (positivo = derecha) y cabeceo/culeo
     * ([pitchDeg], eje Y de la pantalla) del WT9011.
     */
    fun onLean(timestampMs: Long, leanDeg: Float, pitchDeg: Float? = null) {
        if (!timestampMs.isFiniteTimestamp()) return
        if (!leanDeg.isFinite() || abs(leanDeg) > maxValidLeanDeg) return
        val validPitch = pitchDeg?.takeIf { it.isFinite() && abs(it) <= maxValidLeanDeg }
        val start = bucketStartElapsedMs
        if (start != null && timestampMs < start) return

        val previousLeanAt = lastLeanAtElapsedMs
        if (previousLeanAt != null && timestampMs - previousLeanAt > GAP_MS) {
            gaps++
            // Cierra lo que hubiera del bloque anterior y empieza de cero:
            // durante el hueco no se inventan muestras.
            if (bucketMaxLeanDeg != null && start != null) {
                finalizeBucket(start + samplePeriodMs)
            }
            bucketStartElapsedMs = null
            bucketMaxLeanDeg = null
            bucketMaxPitchDeg = null
        }

        if (bucketStartElapsedMs == null) {
            bucketStartElapsedMs = timestampMs
        }
        val bucketStart = bucketStartElapsedMs ?: timestampMs
        if (timestampMs - bucketStart >= samplePeriodMs) {
            if (bucketMaxLeanDeg != null) {
                finalizeBucket(bucketStart + samplePeriodMs)
            }
            bucketStartElapsedMs = timestampMs
            bucketMaxLeanDeg = null
            bucketMaxPitchDeg = null
        }

        val currentMax = bucketMaxLeanDeg
        if (currentMax == null || abs(leanDeg) > abs(currentMax)) {
            bucketMaxLeanDeg = leanDeg
        }
        val currentPitch = bucketMaxPitchDeg
        if (validPitch != null && (currentPitch == null || abs(validPitch) > abs(currentPitch))) {
            bucketMaxPitchDeg = validPitch
        }
        lastLeanAtElapsedMs = timestampMs
    }

    /**
     * Cierra el ultimo bloque y devuelve el resumen. [endedAtWallMs] es la hora
     * de pared para el historial; [nowElapsedMs] marca el final real.
     */
    fun finish(
        endedAtWallMs: Long,
        nowElapsedMs: Long,
        closedBySos: Boolean = false
    ): RideSummary {
        val end = nowElapsedMs.coerceAtLeast(startedAtElapsedMs)
        if (bucketMaxLeanDeg != null) {
            finalizeBucket(end)
        }
        val duration = (end - startedAtElapsedMs).coerceAtLeast(0L)
        val movingTime = movingBuckets.toLong() * samplePeriodMs
        val p90 = if (p90Values.isEmpty()) {
            0f
        } else {
            val sorted = p90Values.sorted()
            val index = (kotlin.math.ceil(sorted.size * 0.90).toInt() - 1)
                .coerceIn(0, sorted.lastIndex)
            sorted[index]
        }
        val avgSpeed = if (speedSamples == 0) 0f else (speedSum / speedSamples).toFloat()
        return RideSummary(
            id = id,
            startedAtWallMs = startedAtWallMs,
            endedAtWallMs = endedAtWallMs,
            durationMs = duration,
            movingTimeMs = movingTime,
            distanceM = distanceM,
            maxLeanLeftDeg = abs(minLeanLeftDeg),
            maxLeanRightDeg = maxLeanRightDeg,
            p90LeanDeg = p90,
            timeOver20Ms = timeOver20Ms,
            timeOver30Ms = timeOver30Ms,
            leftTimeMs = leftTimeMs,
            rightTimeMs = rightTimeMs,
            sampleCount = totalBuckets,
            avgSpeedKmh = avgSpeed,
            maxSpeedKmh = maxSpeedKmh,
            gaps = gaps,
            closedBySos = closedBySos,
            heatmap = heatmap.toList(),
            chart = chartPoints.toList(),
            startLocation = startLocation,
            endLocation = endLocation
        )
    }

    private fun finalizeBucket(endElapsedMs: Long) {
        val start = bucketStartElapsedMs ?: return
        val lean = bucketMaxLeanDeg ?: return
        val speed = lastSpeedKmh?.takeIf { candidate ->
            val speedTimestamp = lastSpeedAtElapsedMs ?: return@takeIf false
            candidate.isFinite() && endElapsedMs - speedTimestamp in 0..speedMaxAgeMs
        }
        val elapsed = (start - startedAtElapsedMs).coerceAtLeast(0L)
        val pitch = bucketMaxPitchDeg
        val bucket = RideBucket(
            elapsedMs = elapsed,
            leanDeg = lean,
            speedKmh = speed,
            pitchDeg = pitch
        )
        totalBuckets++
        if (speed != null && speed >= minMovingSpeedKmh) {
            movingBuckets++
            val absoluteLean = abs(lean)
            if (lean > maxLeanRightDeg) maxLeanRightDeg = lean
            if (lean < minLeanLeftDeg) minLeanLeftDeg = lean
            p90Values.add(absoluteLean)
            if (absoluteLean >= LEAN_20_DEG) timeOver20Ms += samplePeriodMs
            if (absoluteLean >= LEAN_30_DEG) timeOver30Ms += samplePeriodMs
            if (lean <= -BALANCE_DEADBAND_DEG) {
                leftTimeMs += samplePeriodMs
            } else if (lean >= BALANCE_DEADBAND_DEG) {
                rightTimeMs += samplePeriodMs
            }
            heatmap[RideHeatmap.cellIndex(lean, speed)] += samplePeriodMs / 1000f
            speedSum += speed
            speedSamples++
            if (speed > maxSpeedKmh) maxSpeedKmh = speed
        }
        if (elapsed >= nextChartAtMs) {
            chartPoints.add(RideChartPoint(elapsed, lean, speed, pitch))
            nextChartAtMs = elapsed + CHART_PERIOD_MS
        }
        onBucket(bucket)
    }

    private fun Long.isFiniteTimestamp(): Boolean = this >= 0L

    companion object {
        const val DEFAULT_SAMPLE_PERIOD_MS = 500L
        const val DEFAULT_MIN_MOVING_SPEED_KMH = 3f
        const val DEFAULT_SPEED_MAX_AGE_MS = 2_500L
        const val DEFAULT_MAX_VALID_LEAN_DEG = 60f
        const val GAP_MS = 2_000L
        const val LEAN_20_DEG = 20f
        const val LEAN_30_DEG = 30f
        const val BALANCE_DEADBAND_DEG = 3f
        const val MAX_SPEED_KMH = 250f
        const val MAX_DISTANCE_JUMP_M = 1_000.0
        const val CHART_PERIOD_MS = 5_000L
    }
}
