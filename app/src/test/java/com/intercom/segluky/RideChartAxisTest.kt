package com.intercom.segluky

import org.junit.Assert.assertEquals
import org.junit.Test

class RideChartAxisTest {

    @Test
    fun emptyRideKeepsAMinimumReadableScale() {
        assertEquals(listOf(20f, 15f, 10f, 5f, 0f), speedAxisTicks(0f))
        assertEquals(listOf(20f, 15f, 10f, 5f, 0f), speedAxisTicks(Float.NaN))
    }

    @Test
    fun slowRideFitsWithoutForcingSixty() {
        val ticks = speedAxisTicks(12f)
        assertEquals(listOf(20f, 15f, 10f, 5f, 0f), ticks)
    }

    @Test
    fun mediumRideUsesFifteenKmhSteps() {
        val ticks = speedAxisTicks(47f)
        assertEquals(listOf(60f, 45f, 30f, 15f, 0f), ticks)
    }

    @Test
    fun fastRideUsesTwentyFiveKmhSteps() {
        val ticks = speedAxisTicks(92f)
        assertEquals(listOf(100f, 75f, 50f, 25f, 0f), ticks)
    }

    @Test
    fun higherRideScalesUpAutomatically() {
        val ticks = speedAxisTicks(130f)
        assertEquals(listOf(160f, 120f, 80f, 40f, 0f), ticks)
    }
}
