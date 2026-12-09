package com.intercom.segluky

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RideProfileAccumulatorTest {

    private fun accumulator(
        onBucket: (RideBucket) -> Unit = {}
    ) = RideProfileAccumulator(
        id = "test",
        startedAtWallMs = 1_000L,
        startedAtElapsedMs = 0L,
        samplePeriodMs = 500L,
        onBucket = onBucket
    )

    private fun feedLean(
        accumulator: RideProfileAccumulator,
        fromMs: Long,
        toMs: Long,
        leanDeg: Float,
        stepMs: Long = 20L
    ) {
        var time = fromMs
        while (time <= toMs) {
            accumulator.onLean(time, leanDeg)
            time += stepMs
        }
    }

    @Test
    fun aggregatesTwoBucketsPerSecondAndFillsTheHeatmap() {
        val buckets = mutableListOf<RideBucket>()
        val accumulator = accumulator { buckets.add(it) }
        accumulator.onSpeed(0L, 50f)
        feedLean(accumulator, 0L, 980L, 20f)
        val summary = accumulator.finish(endedAtWallMs = 2_000L, nowElapsedMs = 1_000L)

        assertEquals(2, summary.sampleCount)
        assertEquals(1_000L, summary.movingTimeMs)
        assertEquals(20f, summary.maxLeanRightDeg, 0.1f)
        assertEquals(20f, summary.p90LeanDeg, 0.1f)
        assertEquals(1_000L, summary.rightTimeMs)
        assertEquals(0L, summary.leftTimeMs)
        assertEquals(1.0f, summary.heatmap[RideHeatmap.cellIndex(20f, 50f)], 0.01f)
        assertEquals(2, buckets.size)
        assertEquals(0L, buckets.first().elapsedMs)
        assertEquals(50f, buckets.first().speedKmh ?: -1f, 0.01f)
    }

    @Test
    fun stoppedTimeDoesNotEnterTheProfile() {
        val accumulator = accumulator()
        accumulator.onSpeed(0L, 0f)
        feedLean(accumulator, 0L, 1_000L, 35f)
        val summary = accumulator.finish(endedAtWallMs = 2_000L, nowElapsedMs = 1_000L)

        assertEquals(3, summary.sampleCount)
        assertEquals(0L, summary.movingTimeMs)
        assertEquals(0f, summary.maxLeanRightDeg, 0.01f)
        assertEquals(0f, summary.maxLeanLeftDeg, 0.01f)
        assertTrue(summary.heatmap.all { it == 0f })
        assertEquals(0L, summary.leftTimeMs)
        assertEquals(0L, summary.rightTimeMs)
    }

    @Test
    fun keepsBothSidesAndTheBalance() {
        val accumulator = accumulator()
        accumulator.onSpeed(0L, 60f)
        feedLean(accumulator, 0L, 480L, -35f)
        feedLean(accumulator, 500L, 980L, 40f)
        val summary = accumulator.finish(endedAtWallMs = 2_000L, nowElapsedMs = 1_000L)

        assertEquals(35f, summary.maxLeanLeftDeg, 0.5f)
        assertEquals(40f, summary.maxLeanRightDeg, 0.5f)
        assertEquals(500L, summary.leftTimeMs)
        assertEquals(500L, summary.rightTimeMs)
        assertEquals(50, summary.leftPercent)
        assertEquals(50, summary.rightPercent)
    }

    @Test
    fun aSensorGapIsAMarkedHoleNotInventedData() {
        val accumulator = accumulator()
        accumulator.onSpeed(0L, 50f)
        accumulator.onLean(0L, 10f)
        accumulator.onLean(100L, 12f)
        accumulator.onLean(4_000L, 20f)
        accumulator.onLean(4_500L, 22f)
        val summary = accumulator.finish(endedAtWallMs = 5_000L, nowElapsedMs = 4_700L)

        assertEquals(1, summary.gaps)
        // Dos bloques utiles antes del hueco y uno despues; no siete de relleno.
        assertEquals(3, summary.sampleCount)
    }

    @Test
    fun p90UsesTheNearestRankOfMovingBuckets() {
        val accumulator = accumulator()
        val leans = listOf(10f, 20f, 30f, 40f, 50f, 15f, 25f, 35f, 45f, 55f)
        leans.forEachIndexed { index, lean ->
            val time = index * 500L
            accumulator.onSpeed(time, 50f)
            accumulator.onLean(time, lean)
        }
        val summary = accumulator.finish(endedAtWallMs = 6_000L, nowElapsedMs = 5_000L)

        assertEquals(50f, summary.p90LeanDeg, 0.1f)
    }

    @Test
    fun distanceAcceptsSmallStepsAndRejectsJumps() {
        val accumulator = accumulator()
        accumulator.onDistance(10.0)
        accumulator.onDistance(20.0)
        accumulator.onDistance(5_000.0)
        accumulator.onDistance(Double.NaN)
        val summary = accumulator.finish(endedAtWallMs = 2_000L, nowElapsedMs = 1_000L)

        assertEquals(30.0, summary.distanceM, 0.001)
    }

    @Test
    fun finishEmitsTheLastPartialBucket() {
        val buckets = mutableListOf<RideBucket>()
        val accumulator = accumulator { buckets.add(it) }
        accumulator.onSpeed(0L, 50f)
        accumulator.onLean(0L, 10f)
        accumulator.onLean(200L, 20f)
        val summary = accumulator.finish(endedAtWallMs = 2_000L, nowElapsedMs = 300L)

        assertEquals(1, summary.sampleCount)
        assertEquals(1, buckets.size)
        assertEquals(20f, buckets.single().leanDeg, 0.01f)
    }

    @Test
    fun chartKeepsOnePointEveryFiveSeconds() {
        val accumulator = accumulator()
        accumulator.onSpeed(0L, 50f)
        feedLean(accumulator, 0L, 12_000L, 20f)
        val summary = accumulator.finish(endedAtWallMs = 13_000L, nowElapsedMs = 12_000L)

        assertEquals(3, summary.chart.size)
        assertEquals(listOf(0L, 5_000L, 10_000L), summary.chart.map { it.elapsedMs })
        assertEquals(20f, summary.chart.first().leanDeg, 0.1f)
        assertEquals(50f, summary.chart.first().speedKmh ?: -1f, 0.1f)
    }

    @Test
    fun heatmapIndexUsesSpeedAndLeanBands() {
        assertEquals(0, RideHeatmap.cellIndex(0f, 0f))
        assertEquals(17, RideHeatmap.cellIndex(22f, 65f))
        assertEquals(RideHeatmap.CELLS - 1, RideHeatmap.cellIndex(90f, 240f))
    }
}
