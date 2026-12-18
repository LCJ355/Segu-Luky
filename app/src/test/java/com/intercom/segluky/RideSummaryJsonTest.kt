package com.intercom.segluky

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RideSummaryJsonTest {

    private fun summary(): RideSummary = RideSummary(
        id = "segu_recorrido_20261209_184200",
        startedAtWallMs = 1_700_000_000_000L,
        endedAtWallMs = 1_700_004_320_000L,
        durationMs = 4_320_000L,
        movingTimeMs = 3_600_000L,
        distanceM = 68_420.0,
        maxLeanLeftDeg = 34f,
        maxLeanRightDeg = 38f,
        p90LeanDeg = 31f,
        timeOver20Ms = 768_000L,
        timeOver30Ms = 120_000L,
        leftTimeMs = 1_700_000L,
        rightTimeMs = 1_900_000L,
        sampleCount = 7_200,
        avgSpeedKmh = 57f,
        maxSpeedKmh = 104f,
        gaps = 2,
        heatmap = List(RideHeatmap.CELLS) { index -> if (index == 17) 42.5f else 0f },
        chart = listOf(
            RideChartPoint(elapsedMs = 0L, leanDeg = -12f, speedKmh = 50f, pitchDeg = -5f),
            RideChartPoint(elapsedMs = 5_000L, leanDeg = 18f, speedKmh = null, pitchDeg = null),
            RideChartPoint(elapsedMs = 10_000L, leanDeg = 0f, speedKmh = 72f, pitchDeg = 14f)
        ),
        startLocation = RideGeoPoint(40.416775, -3.703790),
        endLocation = RideGeoPoint(40.453400, -3.688300)
    )

    @Test
    fun roundTripsEveryField() {
        val original = summary()
        val decoded = RideSummaryJson.decode(RideSummaryJson.encode(original))
        assertNotNull(decoded)
        requireNotNull(decoded)
        assertEquals(original.id, decoded.id)
        assertEquals(original.startedAtWallMs, decoded.startedAtWallMs)
        assertEquals(original.endedAtWallMs, decoded.endedAtWallMs)
        assertEquals(original.durationMs, decoded.durationMs)
        assertEquals(original.movingTimeMs, decoded.movingTimeMs)
        assertEquals(original.distanceM, decoded.distanceM, 0.001)
        assertEquals(original.maxLeanLeftDeg, decoded.maxLeanLeftDeg, 0.01f)
        assertEquals(original.maxLeanRightDeg, decoded.maxLeanRightDeg, 0.01f)
        assertEquals(original.p90LeanDeg, decoded.p90LeanDeg, 0.01f)
        assertEquals(original.timeOver20Ms, decoded.timeOver20Ms)
        assertEquals(original.timeOver30Ms, decoded.timeOver30Ms)
        assertEquals(original.leftTimeMs, decoded.leftTimeMs)
        assertEquals(original.rightTimeMs, decoded.rightTimeMs)
        assertEquals(original.sampleCount, decoded.sampleCount)
        assertEquals(original.avgSpeedKmh, decoded.avgSpeedKmh, 0.01f)
        assertEquals(original.maxSpeedKmh, decoded.maxSpeedKmh, 0.01f)
        assertEquals(original.gaps, decoded.gaps)
        assertEquals(original.closedBySos, decoded.closedBySos)
        assertEquals(original.heatmap, decoded.heatmap)
        assertEquals(original.chart, decoded.chart)
        assertEquals(original.startLocation, decoded.startLocation)
        assertEquals(original.endLocation, decoded.endLocation)
        assertTrue(decoded.hasRouteLocations)
    }

    @Test
    fun decodesAnOldSummaryWithoutHeatmapAsZeros() {
        val json = """
            {"id":"r1","started_at_wall_ms":1,"ended_at_wall_ms":2,
             "duration_ms":1,"moving_time_ms":1,"sample_count":1}
        """.trimIndent()
        val decoded = RideSummaryJson.decode(json)
        assertNotNull(decoded)
        assertEquals(RideHeatmap.CELLS, requireNotNull(decoded).heatmap.size)
        assertEquals(0f, decoded.heatmap.sum(), 0.001f)
        assertEquals(emptyList<RideChartPoint>(), decoded.chart)
        assertFalse(decoded.closedBySos)
        assertEquals(null, decoded.startLocation)
        assertEquals(null, decoded.endLocation)
        assertFalse(decoded.hasRouteLocations)
    }

    @Test
    fun roundTripsTheAutomaticCloseAfterSos() {
        val original = summary().copy(closedBySos = true)
        val decoded = RideSummaryJson.decode(RideSummaryJson.encode(original))
        assertNotNull(decoded)
        assertTrue(requireNotNull(decoded).closedBySos)
    }

    @Test
    fun csvRowLeavesSpeedEmptyWhenThereIsNoFix() {
        assertEquals(
            "500,12.345,50.00,7.500",
            RideCsv.row(RideBucket(500L, 12.345f, 50f, 7.5f))
        )
        assertEquals(
            "1000,-8.500,,-3.250",
            RideCsv.row(RideBucket(1_000L, -8.5f, null, -3.25f))
        )
        assertEquals("1500,-8.500,,", RideCsv.row(RideBucket(1_500L, -8.5f, null)))
    }

    @Test
    fun percentBalanceIgnoresUprightTime() {
        val balanced = summary()
        assertEquals(47, balanced.leftPercent)
        assertEquals(53, balanced.rightPercent)
    }
}
