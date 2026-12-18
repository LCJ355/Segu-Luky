package com.intercom.segluky

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Wt9011TiltWatchTest {

    private fun feedAngles(
        watch: Wt9011TiltWatch,
        startMs: Long,
        durationMs: Long,
        angleXDegrees: Float = 0f,
        angleYDegrees: Float = 0f,
        stepMs: Long = 20L,
        gyroDps: Float = 0f
    ): Wt9011TiltWatch.Reading {
        var last = watch.feed(angleXDegrees, angleYDegrees, gyroDps, startMs)
        var time = startMs + stepMs
        val end = startMs + durationMs
        while (time <= end) {
            last = watch.feed(angleXDegrees, angleYDegrees, gyroDps, time)
            time += stepMs
        }
        return last
    }

    /** Alimenta solo el angulo Y (inclinacion lateral) con X a cero. */
    private fun feed(
        watch: Wt9011TiltWatch,
        degrees: Float,
        startMs: Long,
        durationMs: Long,
        stepMs: Long = 20L
    ): Wt9011TiltWatch.Reading = feedAngles(
        watch = watch,
        startMs = startMs,
        durationMs = durationMs,
        angleYDegrees = degrees,
        stepMs = stepMs
    )

    private fun calibratedWatch(
        threshold: Float = 50f,
        pitchThreshold: Float = 50f
    ): Wt9011TiltWatch {
        val watch = Wt9011TiltWatch(
            thresholdDegrees = threshold,
            pitchThresholdDegrees = pitchThreshold
        )
        val reading = feed(watch, 0f, 0L, 3_100L)
        assertTrue(reading.calibrated)
        return watch
    }

    @Test
    fun defaultThresholdsAreFiftyAndStayInRange() {
        val watch = Wt9011TiltWatch()
        assertEquals(50f, watch.thresholdDegrees, 0.001f)
        assertEquals(50f, watch.pitchThresholdDegrees, 0.001f)
        watch.setThreshold(80f)
        assertEquals(50f, watch.thresholdDegrees, 0.001f)
        watch.setThreshold(10f)
        assertEquals(35f, watch.thresholdDegrees, 0.001f)
        watch.setPitchThreshold(80f)
        assertEquals(50f, watch.pitchThresholdDegrees, 0.001f)
        watch.setPitchThreshold(10f)
        assertEquals(25f, watch.pitchThresholdDegrees, 0.001f)
    }

    @Test
    fun learnsUprightReferenceBeforeTriggering() {
        val watch = Wt9011TiltWatch()
        val uncalibrated = feed(watch, 0f, 0L, 1_000L)
        assertFalse(uncalibrated.calibrated)
        val calibrated = feed(watch, 0f, 1_020L, 2_100L)
        assertTrue(calibrated.calibrated)
        assertEquals(0f, calibrated.axisXDegrees ?: -1f, 0.01f)
        assertEquals(0f, calibrated.axisYDegrees ?: -1f, 0.01f)
        assertFalse(calibrated.triggered)
        assertFalse(calibrated.pitchAlert)
    }

    @Test
    fun relativeLeanSubtractsTheCalibrationBaseline() {
        val watch = Wt9011TiltWatch()
        val calibrated = feed(watch, 5f, 0L, 3_200L)
        assertTrue(calibrated.calibrated)
        assertEquals(0f, calibrated.axisXDegrees ?: -1f, 0.3f)
        assertEquals(0f, calibrated.axisYDegrees ?: -1f, 0.3f)

        val leaning = feed(watch, 25f, 3_220L, 1_200L)
        assertEquals(20f, leaning.axisXDegrees ?: 0f, 1.5f)
        assertEquals(0f, leaning.axisYDegrees ?: -1f, 0.3f)
        assertFalse(leaning.triggered)
    }

    @Test
    fun separatesBothBaselinesAfterCalibration() {
        val watch = Wt9011TiltWatch()
        val calibrated = feedAngles(
            watch = watch,
            startMs = 0L,
            durationMs = 3_200L,
            angleXDegrees = 5f,
            angleYDegrees = -3f
        )
        assertTrue(calibrated.calibrated)
        val reading = feedAngles(
            watch = watch,
            startMs = 3_220L,
            durationMs = 500L,
            angleXDegrees = 25f,
            angleYDegrees = 17f
        )
        assertEquals(20f, reading.axisXDegrees ?: 0f, 1f)
        assertEquals(20f, reading.axisYDegrees ?: 0f, 1f)
    }

    @Test
    fun leftLeanKeepsWitMotionNegativeSign() {
        val watch = calibratedWatch()
        val reading = feed(watch, -25f, 3_200L, 500L)
        assertEquals(-25f, reading.axisXDegrees ?: 0f, 0.2f)
        assertEquals(0f, reading.axisYDegrees ?: -1f, 0.2f)
    }

    @Test
    fun separatesLateralLeanFromCabeceo() {
        val watch = calibratedWatch()
        val reading = feedAngles(
            watch = watch,
            startMs = 3_200L,
            durationMs = 500L,
            angleXDegrees = 12f,
            angleYDegrees = -20f
        )
        // Eje X de la pantalla = angulo Y del sensor (lateral, -izquierda/+derecha).
        assertEquals(-20f, reading.axisXDegrees ?: 0f, 0.1f)
        // Eje Y de la pantalla = angulo X del sensor (+cabeceo/-culeo).
        assertEquals(12f, reading.axisYDegrees ?: 0f, 0.1f)
        assertFalse(reading.triggered)
        assertFalse(reading.pitchAlert)
    }

    @Test
    fun doesNotCombineAxesForRollover() {
        val watch = calibratedWatch()
        // 45 grados en cada eje superan el umbral combinado antiguo, pero
        // ninguno supera por separado los 50 grados de su umbral.
        val reading = feedAngles(
            watch = watch,
            startMs = 3_200L,
            durationMs = 10_000L,
            angleXDegrees = 45f,
            angleYDegrees = 45f
        )
        assertEquals(45f, reading.axisXDegrees ?: 0f, 0.2f)
        assertEquals(45f, reading.axisYDegrees ?: 0f, 0.2f)
        assertFalse(reading.triggered)
        assertFalse(reading.pitchAlert)
    }

    @Test
    fun doesNotCalibrateWithTheBikeOnTheSideStand() {
        val watch = Wt9011TiltWatch()
        val reading = feed(watch, 15f, 0L, 4_000L)
        assertFalse(reading.calibrated)
    }

    @Test
    fun toleratesASmallMountingSlope() {
        val watch = Wt9011TiltWatch()
        val reading = feed(watch, 5f, 0L, 3_200L)
        assertTrue(reading.calibrated)
        assertEquals(0f, reading.axisXDegrees ?: -1f, 0.2f)
    }

    @Test
    fun manualCalibrationAcceptsASteeperMount() {
        val watch = Wt9011TiltWatch()
        watch.calibrate(force = true)
        val reading = feed(watch, 15f, 0L, 3_200L)
        assertTrue(reading.calibrated)
        assertEquals(0f, reading.axisXDegrees ?: -1f, 0.2f)
    }

    @Test
    fun doesNotCalibrateWithSensorOnItsSide() {
        val watch = Wt9011TiltWatch()
        val last = feedAngles(watch, startMs = 0L, durationMs = 4_000L, angleXDegrees = 90f)
        assertFalse(last.calibrated)
        assertNull(last.axisXDegrees)
        assertNull(last.axisYDegrees)
    }

    @Test
    fun rolloverTriggersAfterFiveSecondsOfLateralLean() {
        val watch = calibratedWatch()
        var firstAboveAt: Long? = null
        var triggeredAt: Long? = null
        var time = 3_200L
        while (time <= 20_000L) {
            val reading = feed(watch, 56f, time, 0L)
            val lean = kotlin.math.abs(reading.axisXDegrees ?: 0f)
            if (firstAboveAt == null && lean >= watch.thresholdDegrees) firstAboveAt = time
            if (reading.triggered) {
                triggeredAt = time
                break
            }
            time += 20L
        }
        assertNotNull("debe superar el umbral", firstAboveAt)
        assertNotNull("debe disparar", triggeredAt)
        assertTrue(triggeredAt!! - firstAboveAt!! >= 4_980L)
    }

    @Test
    fun rolloverAlsoTriggersOnTheLeftSide() {
        val watch = calibratedWatch()
        val reading = feed(watch, -56f, 3_200L, 8_000L)
        assertEquals(-56f, reading.axisXDegrees ?: 0f, 0.2f)
        assertTrue(reading.triggered)
        assertFalse(reading.pitchAlert)
    }

    @Test
    fun doesNotTriggerBelowThresholdMinusHysteresis() {
        val watch = calibratedWatch()
        val reading = feed(watch, 44f, 3_200L, 10_000L)
        assertFalse(reading.triggered)
    }

    @Test
    fun cabeceoAlertRequiresOnlyItsOwnThresholdAndNotSos() {
        val watch = calibratedWatch()
        val reading = feedAngles(
            watch = watch,
            startMs = 3_200L,
            durationMs = 10_000L,
            angleXDegrees = 56f,
            angleYDegrees = 0f
        )
        assertEquals(56f, reading.axisYDegrees ?: 0f, 0.2f)
        assertEquals(0f, reading.axisXDegrees ?: -1f, 0.2f)
        assertTrue(reading.pitchAlert)
        assertFalse(reading.triggered)
    }

    @Test
    fun cabeceoAlertAlsoWorksForNegativeCuleo() {
        val watch = calibratedWatch()
        val reading = feedAngles(
            watch = watch,
            startMs = 3_200L,
            durationMs = 2_000L,
            angleXDegrees = -56f,
            angleYDegrees = 0f
        )
        assertEquals(-56f, reading.axisYDegrees ?: 0f, 0.2f)
        assertTrue(reading.pitchAlert)
        assertFalse(reading.triggered)
    }

    @Test
    fun cabeceoAlertClearsWithHysteresis() {
        val watch = calibratedWatch()
        val above = feedAngles(
            watch = watch,
            startMs = 3_200L,
            durationMs = 500L,
            angleXDegrees = 56f
        )
        assertTrue(above.pitchAlert)
        val insideBand = feedAngles(
            watch = watch,
            startMs = 3_720L,
            durationMs = 500L,
            angleXDegrees = 47f
        )
        assertTrue("dentro de la banda de histeresis sigue activa", insideBand.pitchAlert)
        val normal = feedAngles(
            watch = watch,
            startMs = 4_240L,
            durationMs = 500L,
            angleXDegrees = 44f
        )
        assertFalse(normal.pitchAlert)
        assertFalse(normal.triggered)
    }

    @Test
    fun pitchThresholdChangeAppliesToTheSameCalibration() {
        val watch = calibratedWatch(pitchThreshold = 50f)
        watch.setPitchThreshold(25f)
        val reading = feedAngles(
            watch = watch,
            startMs = 3_200L,
            durationMs = 500L,
            angleXDegrees = 30f
        )
        assertEquals(25f, watch.pitchThresholdDegrees, 0.001f)
        assertTrue(reading.pitchAlert)
        assertFalse(reading.triggered)
    }

    @Test
    fun rearmRequiresUprightForThreeSeconds() {
        val watch = calibratedWatch()
        var triggeredAt: Long? = null
        var time = 3_200L
        while (time <= 20_000L) {
            if (feed(watch, 56f, time, 0L).triggered) {
                triggeredAt = time
                break
            }
            time += 20L
        }
        assertNotNull(triggeredAt)

        val upright = feed(watch, 30f, time + 100L, 2_800L)
        assertTrue("debe seguir disparado mientras no pase el rearme", upright.triggered)
        val rearmed = feed(watch, 30f, time + 3_000L, 400L)
        assertFalse(rearmed.triggered)

        val second = feed(watch, 56f, time + 3_600L, 8_000L)
        assertTrue(second.triggered)
    }

    @Test
    fun thresholdChangeAppliesToTheSameCalibration() {
        val watch = calibratedWatch(threshold = 50f)
        watch.setThreshold(35f)
        val reading = feed(watch, 40f, 3_200L, 10_000L)
        assertTrue(reading.triggered)
    }

    @Test
    fun reportsSeparateXAndYComponents() {
        val watch = calibratedWatch()
        val reading = feed(watch, 20f, 3_200L, 2_000L)
        assertEquals(20f, reading.axisXDegrees ?: -1f, 0.5f)
        assertEquals(0f, reading.axisYDegrees ?: -1f, 0.5f)
        assertFalse(reading.pitchAlert)
        assertFalse(reading.triggered)
    }

    @Test
    fun ignoresSamplesOutsideAngleRange() {
        val watch = calibratedWatch()
        val badPitch = feedAngles(
            watch = watch,
            startMs = 5_000L,
            durationMs = 0L,
            angleYDegrees = 120f
        )
        assertTrue(badPitch.calibrated)
        assertEquals(0f, badPitch.axisXDegrees ?: -1f, 0.01f)
        assertFalse(badPitch.pitchAlert)

        val badRoll = feedAngles(
            watch = watch,
            startMs = 5_020L,
            durationMs = 0L,
            angleXDegrees = 200f
        )
        assertEquals(0f, badRoll.axisYDegrees ?: -1f, 0.01f)
        assertFalse(badRoll.pitchAlert)
    }
}
