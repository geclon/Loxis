package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.*
import org.junit.Assert.*
import org.junit.Test

class SleepMotionAccumulatorTest {
    private val start = 60_000L

    @Test fun nominalCadenceCrossingUtcBinsKeepsAll750MeasuredPoints() {
        val accumulator = SleepMotionAccumulator(start)
        val expected = List(750) { i -> if (i % 2 == 0) 9.0 else 11.0 }
        // The original floor bins collapse these 38/42ms intervals to roughly
        // half as many occupied bins. Send in reverse order to cover late batches.
        for (i in 749 downTo 0) {
            val jitter = if (i % 2 == 0) 1 else -1
            accumulator.add(start + i * 40 + jitter, expected[i].toFloat(), 0f, 0f)
        }
        assertEquals(expected, accumulator.magnitudes())
        assertEquals(expected, accumulator.magnitudes())
    }

    @Test fun oversamplingKeepsOldMeanAxesAndCoverageThreshold() {
        val accumulator = SleepMotionAccumulator(start)
        repeat(674) { i ->
            accumulator.add(start + i * 40, 6f, 8f, 0f)
            accumulator.add(start + i * 40 + 20, -6f, 8f, 0f)
        }
        // Averaging axes first yields 8; averaging the two magnitudes would yield 10.
        assertEquals(List(674) { 8.0 }, accumulator.magnitudes())
        accumulator.add(start + 674 * 40, 0f, 0f, 12f)
        assertEquals(List(674) { 8.0 } + 12.0, accumulator.magnitudes())
    }

    @Test fun manyDistinctPointsInShortBurstsCannotManufactureCoverage() {
        val accumulator = SleepMotionAccumulator(start)
        repeat(100) { burst ->
            // Eight points near each grid edge; 800 events but only 100
            // bounded, separated observation intervals.
            repeat(8) { i ->
                val t = start + burst * 200 + 36 + i
                accumulator.add(t, 10f, 0f, 0f)
                repeat(3) { accumulator.add(t, 199f, 0f, 0f) }
            }
        }
        assertEquals(List(100) { 10.0 }, accumulator.magnitudes())
    }

    @Test fun longOutageCannotBeRepairedByAdjacentOversampling() {
        val accumulator = SleepMotionAccumulator(start)
        repeat(750) { i ->
            if (i !in 250 until 450) {
                repeat(8) { j -> accumulator.add(start + i * 40 + j, 9f, 0f, 0f) }
            }
        }
        assertEquals(List(550) { 9.0 }, accumulator.magnitudes())
    }

    @Test fun invalidAndOutOfEpochPointsAndDuplicateTimestampsDoNotCount() {
        val accumulator = SleepMotionAccumulator(start)
        accumulator.add(start - 1, 9f, 0f, 0f)
        accumulator.add(start + 30_000, 9f, 0f, 0f)
        accumulator.add(start + 40, Float.NaN, 0f, 0f)
        accumulator.add(start + 80, 0f, Float.POSITIVE_INFINITY, 0f)
        accumulator.add(start + 120, 0f, 0f, -201f)
        accumulator.add(Long.MAX_VALUE, 9f, 0f, 0f)
        assertTrue(accumulator.magnitudes().isEmpty())
        accumulator.add(start, 3f, 4f, 0f)
        accumulator.add(start, 100f, 100f, 100f)
        assertEquals(listOf(5.0), accumulator.magnitudes())
    }

    @Test fun samsungMotionCountsOnlySelectedValidAxesAndReportsGravity() {
        val t = 1_800_000L
        val diagnostics = SleepDiagnostics()
        val grid = SleepEpochGrid(t, policy = NightCapturePolicy(NightHrProfile.B3),
            motionSource = SensorSource.SAMSUNG, diagnostics = diagnostics)
        val tracker = HealthTrackers.ACCELEROMETER_CONTINUOUS
        fun sample(at: Long, axes: List<SensorValue>, source: SensorSource = SensorSource.SAMSUNG) =
            SensorSample(tracker, at, axes, source)
        val gravity = listOf(4096, 0, 0).map { SensorValue(intValue = it) }
        repeat(675) { grid.add(sample(t + it * 40L, gravity), t + 60_000L) }
        val later = t + 33_000L
        grid.add(sample(later, gravity + SensorValue(intValue = 0)), t + 60_000L)
        grid.add(sample(later, List(3) { SensorValue(floatValue = 1f) }), t + 60_000L)
        grid.add(sample(later, List(3) { SensorValue(intValue = Int.MAX_VALUE) }), t + 60_000L)
        grid.add(sample(later, List(3) { SensorValue(floatValue = 1f) }, SensorSource.WEAR), t + 60_000L)
        assertTrue(grid.motionReady(t + 60_000L, 0) < t + 30_000L)
        grid.add(sample(later, gravity), t + 60_000L)
        assertEquals(later, grid.motionReady(t + 60_000L, 0))
        val row = grid.takeElapsed(t + 30_000L)!!
        assertEquals("wear", row.source)
        assertEquals(675.0, row.values.getValue("accSamples"), 0.0)
        assertEquals(9.81, diagnostics.restMagnitudeMean, 0.001)
        assertEquals(0.0, diagnostics.restMagnitudeSD, 0.0)
    }

}
