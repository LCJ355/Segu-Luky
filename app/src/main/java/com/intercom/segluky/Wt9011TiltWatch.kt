package com.intercom.segluky

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Condicion de vuelco, cabeceo peligroso e inclinacion del sensor externo.
 *
 * Usa los angulos de actitud que calcula el propio WT9011, con los mismos ejes
 * que su aplicacion WitMotion, pero sin mezclar los dos ejes:
 * - angleY (Pitch): giro sobre el eje longitudinal; -izquierda / +derecha. Es
 *   la inclinacion lateral: barra X de la pantalla y perfil de recorrido. Si
 *   supera el umbral de vuelco, en valor absoluto, durante 5 s abre el SOS.
 * - angleX (Roll): giro sobre el eje transversal; +cabeceo / -culeo. Es la
 *   barra Y de la pantalla. Si supera el umbral de cabeceo, en valor absoluto,
 *   solo muestra la alerta CABECEO PELIGROSO.
 * - angleZ (Yaw): rumbo; no interviene en la inclinacion.
 *
 * No recalcula la inclinacion con el acelerometro. La referencia se aprende
 * durante [calibrationMs] con el sensor horizontal: la moto vertical y quieta.
 * Si el sensor se mueve, o no esta horizontal, la calibracion se reinicia. El
 * giroscopio solo descarta movimiento durante la calibracion.
 */
class Wt9011TiltWatch(
    thresholdDegrees: Float = Wt9011Settings.DEFAULT_THRESHOLD_DEGREES,
    pitchThresholdDegrees: Float = Wt9011Settings.DEFAULT_PITCH_THRESHOLD_DEGREES,
    private val sustainedMs: Long = SUSTAINED_TILT_MS,
    private val calibrationMs: Long = CALIBRATION_MS,
    private val rearmMs: Long = REARM_MS,
    private val hysteresisDegrees: Float = HYSTERESIS_DEGREES
) {
    data class Reading(
        val calibrated: Boolean,
        /** Eje X horizontal: angulo Y del sensor (Pitch); -izquierda / +derecha. */
        val axisXDegrees: Float?,
        /** Eje Y vertical: angulo X del sensor (Roll); +cabeceo / -culeo. */
        val axisYDegrees: Float?,
        /** La condicion de vuelco esta activa (inclinacion lateral sostenida). */
        val sustained: Boolean,
        /** Flanco: se ha alcanzado el vuelco y aun no se ha rearmado. */
        val triggered: Boolean,
        /** El cabeceo supera su umbral: solo alerta, no dispara el SOS. */
        val pitchAlert: Boolean
    )

    private var threshold = thresholdDegrees.coerceIn(
        Wt9011Settings.MIN_THRESHOLD_DEGREES,
        Wt9011Settings.MAX_THRESHOLD_DEGREES
    )
    private var pitchThreshold = pitchThresholdDegrees.coerceIn(
        Wt9011Settings.MIN_PITCH_THRESHOLD_DEGREES,
        Wt9011Settings.MAX_PITCH_THRESHOLD_DEGREES
    )

    private var calibrationStartedAt: Long? = null
    private var calibrationSamples = 0
    private var sumAngleX = 0f
    private var sumAngleY = 0f
    private var sumSqAngleX = 0f
    private var sumSqAngleY = 0f

    private var baselineAngleX = 0f
    private var baselineAngleY = 0f
    private var calibrated = false
    private var relaxedCalibration = false

    private var tiltedSince: Long? = null
    private var triggered = false
    private var rearmSince: Long? = null
    private var pitchAlert = false

    private var lastAxisX: Float? = null
    private var lastAxisY: Float? = null

    val thresholdDegrees: Float get() = threshold
    val pitchThresholdDegrees: Float get() = pitchThreshold

    fun setThreshold(degrees: Float) {
        threshold = degrees.coerceIn(
            Wt9011Settings.MIN_THRESHOLD_DEGREES,
            Wt9011Settings.MAX_THRESHOLD_DEGREES
        )
    }

    fun setPitchThreshold(degrees: Float) {
        pitchThreshold = degrees.coerceIn(
            Wt9011Settings.MIN_PITCH_THRESHOLD_DEGREES,
            Wt9011Settings.MAX_PITCH_THRESHOLD_DEGREES
        )
    }

    /**
     * Vuelve a aprender la referencia y borra la condicion en curso.
     * [force] lo usa el boton CALIBRAR: acepta un montaje mas inclinado porque
     * el usuario confirma que la moto esta vertical. La calibracion automatica
     * sigue exigiendo estar a menos de 10 grados de la horizontal para no
     * aprender la pata de cabra como si fuera la vertical.
     */
    fun calibrate(force: Boolean = false) {
        reset()
        relaxedCalibration = force
    }

    fun reset() {
        relaxedCalibration = false
        calibrationStartedAt = null
        calibrationSamples = 0
        sumAngleX = 0f
        sumAngleY = 0f
        sumSqAngleX = 0f
        sumSqAngleY = 0f
        calibrated = false
        baselineAngleX = 0f
        baselineAngleY = 0f
        tiltedSince = null
        triggered = false
        rearmSince = null
        pitchAlert = false
        lastAxisX = null
        lastAxisY = null
    }

    /**
     * [angleXDegrees] es el Roll del sensor (eje X, cabeceo) y [angleYDegrees]
     * su Pitch (eje Y, inclinacion lateral), tal como los entrega la trama
     * `55 61`. [gyroDps] es el modulo del giroscopio en grados por segundo.
     */
    fun feed(
        angleXDegrees: Float,
        angleYDegrees: Float,
        gyroDps: Float,
        timestamp: Long
    ): Reading {
        if (!angleXDegrees.isFinite() || !angleYDegrees.isFinite() ||
            !gyroDps.isFinite() || timestamp < 0L
        ) {
            return currentReading()
        }
        if (Math.abs(angleXDegrees) > 180.5f || Math.abs(angleYDegrees) > 90.5f) {
            return currentReading()
        }
        val roll = angleXDegrees.coerceIn(-180f, 180f)
        val pitch = angleYDegrees.coerceIn(-90f, 90f)

        if (!calibrated) {
            // Con el sensor tumbado no se puede aprender la vertical: su eje Z
            // tiene que estar razonablemente arriba. El giro descarta un
            // movimiento franco; la estabilidad de la media descarta una moto
            // en marcha.
            val upZ = cos(Math.toRadians(roll.toDouble())).toFloat() *
                cos(Math.toRadians(pitch.toDouble())).toFloat()
            val minimumUnitZ = if (relaxedCalibration) {
                RELAXED_MIN_CALIBRATION_UNIT_Z
            } else {
                MIN_CALIBRATION_UNIT_Z
            }
            if (upZ < minimumUnitZ || gyroDps > MAX_CALIBRATION_GYRO_DPS) {
                restartCalibration()
                return currentReading()
            }
            val startedAt = calibrationStartedAt
            if (startedAt == null || timestamp < startedAt) {
                calibrationStartedAt = timestamp
                compileCalibrationSample(roll, pitch)
                return currentReading()
            }
            compileCalibrationSample(roll, pitch)
            if (timestamp - startedAt < calibrationMs || calibrationSamples < MIN_CALIBRATION_SAMPLES) {
                return currentReading()
            }
            val averageX = sumAngleX / calibrationSamples
            val averageY = sumAngleY / calibrationSamples
            val varianceX = (sumSqAngleX / calibrationSamples - averageX * averageX)
                .coerceAtLeast(0f)
            val varianceY = (sumSqAngleY / calibrationSamples - averageY * averageY)
                .coerceAtLeast(0f)
            if (sqrt(varianceX + varianceY) > MAX_CALIBRATION_DEVIATION_DEGREES) {
                // La moto se movio durante la ventana: se vuelve a empezar.
                restartCalibration()
                return currentReading()
            }
            baselineAngleX = averageX
            baselineAngleY = averageY
            calibrated = true
            relaxedCalibration = false
            lastAxisX = 0f
            lastAxisY = 0f
            pitchAlert = false
            return Reading(
                calibrated = true,
                axisXDegrees = 0f,
                axisYDegrees = 0f,
                sustained = false,
                triggered = false,
                pitchAlert = false
            )
        }

        val lateral = wrapSigned(angleYDegrees - baselineAngleY)
        val cabeceo = wrapSigned(angleXDegrees - baselineAngleX)

        lastAxisX = lateral
        lastAxisY = cabeceo

        // Vuelco solo por inclinacion lateral (eje Y del sensor), en los dos
        // sentidos. No se combina con el cabeceo.
        val lateralAbs = abs(lateral)
        if (lateralAbs >= threshold) {
            rearmSince = null
            val since = tiltedSince ?: timestamp.also { tiltedSince = it }
            if (!triggered && timestamp >= since && timestamp - since >= sustainedMs) {
                triggered = true
            }
        } else if (lateralAbs < threshold - hysteresisDegrees) {
            tiltedSince = null
            if (triggered) {
                val since = rearmSince ?: timestamp.also { rearmSince = it }
                if (timestamp >= since && timestamp - since >= rearmMs) {
                    triggered = false
                    rearmSince = null
                }
            }
        }

        // Cabeceo peligroso: solo alerta visual, sin cuenta atras ni SOS.
        val cabeceoAbs = abs(cabeceo)
        if (cabeceoAbs >= pitchThreshold) {
            pitchAlert = true
        } else if (cabeceoAbs < pitchThreshold - hysteresisDegrees) {
            pitchAlert = false
        }

        return Reading(
            calibrated = true,
            axisXDegrees = lastAxisX,
            axisYDegrees = lastAxisY,
            sustained = triggered,
            triggered = triggered,
            pitchAlert = pitchAlert
        )
    }

    private fun compileCalibrationSample(angleX: Float, angleY: Float) {
        sumAngleX += angleX
        sumAngleY += angleY
        sumSqAngleX += angleX * angleX
        sumSqAngleY += angleY * angleY
        calibrationSamples++
    }

    private fun restartCalibration() {
        calibrationStartedAt = null
        calibrationSamples = 0
        sumAngleX = 0f
        sumAngleY = 0f
        sumSqAngleX = 0f
        sumSqAngleY = 0f
    }

    private fun currentReading(): Reading = Reading(
        calibrated = calibrated,
        axisXDegrees = lastAxisX,
        axisYDegrees = lastAxisY,
        sustained = triggered,
        triggered = triggered,
        pitchAlert = pitchAlert
    )

    private fun wrapSigned(degrees: Float): Float {
        var value = degrees % 360f
        if (value > 180f) value -= 360f
        if (value < -180f) value += 360f
        return value
    }

    companion object {
        const val SUSTAINED_TILT_MS = 5_000L
        const val CALIBRATION_MS = 3_000L
        const val REARM_MS = 3_000L
        const val HYSTERESIS_DEGREES = 5f

        // No se calibra con la moto en la pata de cabra: solo se acepta una
        // vertical a menos de 10 grados. Si esta ladeada, la app espera a que
        // se enderece y la mantenga quieta.
        private const val MIN_CALIBRATION_UNIT_Z = 0.985f
        private const val RELAXED_MIN_CALIBRATION_UNIT_Z = 0.5f
        private const val MAX_CALIBRATION_GYRO_DPS = 180f
        private const val MAX_CALIBRATION_DEVIATION_DEGREES = 5.7f
        private const val MIN_CALIBRATION_SAMPLES = 20
    }
}
