package com.intercom.segluky

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Una muestra agregada del recorrido. [elapsedMs] es relativo al inicio. */
data class RideBucket(
    val elapsedMs: Long,
    val leanDeg: Float,
    val speedKmh: Float?,
    /** Cabeceo/culeo (eje Y de la pantalla), en grados. */
    val pitchDeg: Float? = null
)

/** Punto de la grafica temporal: tiempo, inclinacion, velocidad y cabeceo. */
data class RideChartPoint(
    val elapsedMs: Long,
    val leanDeg: Float,
    val speedKmh: Float?,
    val pitchDeg: Float? = null
)

/** Coordenada GPS del inicio o del fin del recorrido. */
data class RideGeoPoint(
    val latitude: Double,
    val longitude: Double
) {
    val isValid: Boolean
        get() = latitude.isFinite() && longitude.isFinite() &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0
}

/**
 * Resumen de un recorrido. La inclinacion positiva es derecha y la negativa
 * izquierda, igual que la barra X de la pantalla principal.
 *
 * [heatmap] tiene [RideHeatmap.CELLS] valores en segundos. El indice se calcula
 * con [RideHeatmap.cellIndex]: bandas de 20 km/h en horizontal y de 7,5 grados
 * en vertical.
 */
data class RideSummary(
    val id: String,
    val startedAtWallMs: Long,
    val endedAtWallMs: Long,
    val durationMs: Long,
    val movingTimeMs: Long,
    val distanceM: Double,
    val maxLeanLeftDeg: Float,
    val maxLeanRightDeg: Float,
    val p90LeanDeg: Float,
    val timeOver20Ms: Long,
    val timeOver30Ms: Long,
    val leftTimeMs: Long,
    val rightTimeMs: Long,
    val sampleCount: Int,
    val avgSpeedKmh: Float,
    val maxSpeedKmh: Float,
    val gaps: Int,
    /**
     * True si el recorrido se cerro solo 30 s despues de lanzar un SOS, para
     * distinguirlo de un DETENER manual.
     */
    val closedBySos: Boolean = false,
    val heatmap: List<Float> = List(RideHeatmap.CELLS) { 0f },
    /** Serie temporal reducida (una muestra cada 5 s) para la grafica. */
    val chart: List<RideChartPoint> = emptyList(),
    /** Primer y ultimo fix GPS valido durante la grabacion, si hubo GPS. */
    val startLocation: RideGeoPoint? = null,
    val endLocation: RideGeoPoint? = null
) {
    val hasRouteLocations: Boolean
        get() = startLocation?.isValid == true && endLocation?.isValid == true
    val hasMovingData: Boolean get() = movingTimeMs > 0L
    val totalLeanTimeMs: Long get() = leftTimeMs + rightTimeMs
    val leftPercent: Int
        get() = if (totalLeanTimeMs <= 0L) 0 else ((leftTimeMs * 100L) / totalLeanTimeMs).toInt()
    val rightPercent: Int
        get() = if (totalLeanTimeMs <= 0L) 0 else 100 - leftPercent
    val maxLeanDeg: Float get() = maxOf(maxLeanLeftDeg, maxLeanRightDeg)
}

/** Geometria fija del mapa de calor: 7 bandas de velocidad x 6 de inclinacion. */
object RideHeatmap {
    const val SPEED_BINS = 7
    const val LEAN_BINS = 6
    const val CELLS = SPEED_BINS * LEAN_BINS
    const val SPEED_STEP_KMH = 20f
    const val LEAN_STEP_DEG = 7.5f

    /** Indice de la celda, con la fila 0 abajo (0-7,5 grados). */
    fun cellIndex(leanDeg: Float, speedKmh: Float): Int {
        val leanBin = (kotlin.math.abs(leanDeg) / LEAN_STEP_DEG).toInt()
            .coerceIn(0, LEAN_BINS - 1)
        val speedBin = (speedKmh / SPEED_STEP_KMH).toInt()
            .coerceIn(0, SPEED_BINS - 1)
        return leanBin * SPEED_BINS + speedBin
    }

    fun speedLabel(bin: Int): String = when (bin) {
        0 -> "0"
        1 -> "20"
        2 -> "40"
        3 -> "60"
        4 -> "80"
        5 -> "100"
        else -> "120"
    }

    /** Etiquetas de las lineas horizontales del mapa (no de cada celda). */
    fun leanLabel(bin: Int): String = when (bin) {
        5 -> "45°"
        3 -> "30°"
        1 -> "15°"
        0 -> "0°"
        else -> ""
    }
}

/** Codificacion del CSV que se comparte; las filas se escriben a 2 Hz. */
object RideCsv {
    const val HEADER = "t_ms,lean_deg,speed_kmh,pitch_deg"

    fun row(bucket: RideBucket): String {
        val lean = String.format(Locale.US, "%.3f", bucket.leanDeg)
        val speed = bucket.speedKmh?.let { String.format(Locale.US, "%.2f", it) } ?: ""
        val pitch = bucket.pitchDeg?.takeIf { it.isFinite() }
            ?.let { String.format(Locale.US, "%.3f", it) } ?: ""
        return "${bucket.elapsedMs},$lean,$speed,$pitch"
    }
}

/** Enlaces de Google Maps para el inicio y el fin de un recorrido. */
object RideMaps {
    fun routeUrl(start: RideGeoPoint, end: RideGeoPoint): String =
        "https://www.google.com/maps/dir/?api=1&origin=${coords(start)}" +
            "&destination=${coords(end)}&travelmode=driving"

    private fun coords(point: RideGeoPoint): String =
        String.format(Locale.US, "%.6f,%.6f", point.latitude, point.longitude)
}

/** JSON local del resumen; el CSV completo se guarda aparte. */
object RideSummaryJson {
    private const val SCHEMA = 1

    fun encode(summary: RideSummary): String {
        val heatmap = JSONArray()
        summary.heatmap.forEach { heatmap.put(it.toDouble()) }
        val chart = JSONArray()
        summary.chart.forEach { point ->
            val json = JSONObject()
                .put("t", point.elapsedMs)
                .put("lean", point.leanDeg.toDouble())
            if (point.speedKmh != null) {
                json.put("speed", point.speedKmh.toDouble())
            } else {
                json.put("speed", JSONObject.NULL)
            }
            if (point.pitchDeg != null && point.pitchDeg.isFinite()) {
                json.put("pitch", point.pitchDeg.toDouble())
            } else {
                json.put("pitch", JSONObject.NULL)
            }
            chart.put(json)
        }
        val json = JSONObject()
            .put("schema", SCHEMA)
            .put("id", summary.id)
            .put("started_at_wall_ms", summary.startedAtWallMs)
            .put("ended_at_wall_ms", summary.endedAtWallMs)
            .put("duration_ms", summary.durationMs)
            .put("moving_time_ms", summary.movingTimeMs)
            .put("distance_m", summary.distanceM)
            .put("max_lean_left_deg", summary.maxLeanLeftDeg.toDouble())
            .put("max_lean_right_deg", summary.maxLeanRightDeg.toDouble())
            .put("p90_lean_deg", summary.p90LeanDeg.toDouble())
            .put("time_over_20_ms", summary.timeOver20Ms)
            .put("time_over_30_ms", summary.timeOver30Ms)
            .put("left_time_ms", summary.leftTimeMs)
            .put("right_time_ms", summary.rightTimeMs)
            .put("sample_count", summary.sampleCount)
            .put("avg_speed_kmh", summary.avgSpeedKmh.toDouble())
            .put("max_speed_kmh", summary.maxSpeedKmh.toDouble())
            .put("gaps", summary.gaps)
            .put("closed_by_sos", summary.closedBySos)
            .put("heatmap", heatmap)
            .put("chart", chart)
        summary.startLocation?.takeIf { it.isValid }?.let { point ->
            json.put("start_lat", point.latitude).put("start_lon", point.longitude)
        }
        summary.endLocation?.takeIf { it.isValid }?.let { point ->
            json.put("end_lat", point.latitude).put("end_lon", point.longitude)
        }
        return json.toString()
    }

    fun decode(text: String): RideSummary? = runCatching {
        val json = JSONObject(text)
        val heatmapJson = json.optJSONArray("heatmap")
        val heatmap = List(RideHeatmap.CELLS) { index ->
            heatmapJson?.optDouble(index, 0.0)?.toFloat() ?: 0f
        }
        val chartJson = json.optJSONArray("chart")
        val chart = buildList {
            if (chartJson != null) {
                for (index in 0 until chartJson.length()) {
                    val point = chartJson.optJSONObject(index) ?: continue
                    val elapsed = point.optLong("t", -1L)
                    val lean = point.optDouble("lean", Double.NaN)
                    if (elapsed < 0L || !lean.isFinite()) continue
                    add(
                        RideChartPoint(
                            elapsedMs = elapsed,
                            leanDeg = lean.toFloat(),
                            speedKmh = if (point.isNull("speed")) {
                                null
                            } else {
                                point.optDouble("speed", Double.NaN)
                                    .takeIf { it.isFinite() }
                                    ?.toFloat()
                            },
                            pitchDeg = if (point.isNull("pitch")) {
                                null
                            } else {
                                point.optDouble("pitch", Double.NaN)
                                    .takeIf { it.isFinite() }
                                    ?.toFloat()
                            }
                        )
                    )
                }
            }
        }
        RideSummary(
            id = json.getString("id"),
            startedAtWallMs = json.getLong("started_at_wall_ms"),
            endedAtWallMs = json.getLong("ended_at_wall_ms"),
            durationMs = json.getLong("duration_ms"),
            movingTimeMs = json.getLong("moving_time_ms"),
            distanceM = json.optDouble("distance_m", 0.0),
            maxLeanLeftDeg = json.optDouble("max_lean_left_deg", 0.0).toFloat(),
            maxLeanRightDeg = json.optDouble("max_lean_right_deg", 0.0).toFloat(),
            p90LeanDeg = json.optDouble("p90_lean_deg", 0.0).toFloat(),
            timeOver20Ms = json.optLong("time_over_20_ms", 0L),
            timeOver30Ms = json.optLong("time_over_30_ms", 0L),
            leftTimeMs = json.optLong("left_time_ms", 0L),
            rightTimeMs = json.optLong("right_time_ms", 0L),
            sampleCount = json.optInt("sample_count", 0),
            avgSpeedKmh = json.optDouble("avg_speed_kmh", 0.0).toFloat(),
            maxSpeedKmh = json.optDouble("max_speed_kmh", 0.0).toFloat(),
            gaps = json.optInt("gaps", 0),
            closedBySos = json.optBoolean("closed_by_sos", false),
            heatmap = heatmap,
            chart = chart,
            startLocation = json.optGeoPoint("start"),
            endLocation = json.optGeoPoint("end")
        )
    }.getOrNull()

    private fun JSONObject.optGeoPoint(prefix: String): RideGeoPoint? {
        val latKey = "${prefix}_lat"
        val lonKey = "${prefix}_lon"
        if (!has(latKey) || !has(lonKey) || isNull(latKey) || isNull(lonKey)) return null
        val lat = optDouble(latKey, Double.NaN)
        val lon = optDouble(lonKey, Double.NaN)
        if (!lat.isFinite() || !lon.isFinite()) return null
        return RideGeoPoint(lat, lon).takeIf { it.isValid }
    }
}
