package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.SensorValue
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import org.junit.Assert.*
import org.junit.Test

class SleepSamsungBatchTimingTest {
    private val start = 12_000_500L

    private fun report(
        time: Long,
        intervals: List<Pair<Int?, Int?>>,
        count: Int? = intervals.size,
    ): SensorSample {
        val fields = listOf(60, 0, 1, count) + intervals.flatMap { listOf(it.first, it.second) }
        return SensorSample(
            HealthTrackers.HEART_RATE_CONTINUOUS, time,
            fields.map { SensorValue(intValue = it) }, SensorSource.SAMSUNG,
        )
    }

    private fun minute(begin: Long, count: Int, interval: Int) =
        List(60) { i ->
            report(begin + i * 1000L, if (i == 0) List(count) { interval to 0 } else emptyList())
        }

    @Test fun fullAndPartialPackedMinutesShareTheSameRightEdgeRule() {
        for ((count, interval) in listOf(60 to 1000, 55 to 1000, 55 to 990)) {
            val batch = minute(start, count, interval)
            val timing = SleepSamsungBatchTiming.resolve(batch)
            assertTrue(timing.packed)
            assertFalse(timing.ambiguous)
            assertEquals(start, timing.windowStartMs)
            val anchored = timing.reports.single()
            assertEquals(start + 59_000, anchored.timestampMs)
            assertSame(batch.first().values, anchored.values)
            val beats = SamsungBeatSequencer().process(anchored)
            assertEquals(count, beats.size)
            assertEquals(start + 59_000 - (count - 1) * interval, beats.first().first)
            assertEquals(start + 59_000, beats.last().first)
            assertTrue(beats.all { (t, ibi) -> t >= start && ibi == interval })
        }
    }

    @Test fun delayedPartialBatchUsesEventClockAndPreservesStatusAndUnknownGaps() {
        val pairs = listOf(1000 to 0, null to -1, 1000 to 0, 1000 to -1, 900 to 0)
        val batch = listOf(
            report(start, pairs),
            report(start + 9400, emptyList(), count = null),
        )
        val timing = SleepSamsungBatchTiming.resolve(batch)
        assertTrue(timing.packed)
        assertEquals(start + 9400, timing.reports.single().timestampMs)
        assertSame(batch.first().values, timing.reports.single().values)
        // Existing sequencer retains known durations, drops bad status, and does
        // not assign times before an interval whose duration is unknown.
        assertEquals(
            listOf(start + 7500 to 1000, start + 9400 to 900),
            SamsungBeatSequencer().process(timing.reports.single()),
        )
    }

    @Test fun ordinaryReportsAndPulseOnlyKeepRealAnchors() {
        val individual = listOf(
            report(start + 1000, listOf(1000 to 0)),
            report(start, listOf(1000 to 0)),
        )
        val timing = SleepSamsungBatchTiming.resolve(individual)
        assertFalse(timing.packed)
        assertFalse(timing.ambiguous)
        assertNull(timing.windowStartMs)
        assertEquals(individual.reversed(), timing.reports)
        val single = SleepSamsungBatchTiming.resolve(listOf(report(start, List(4) { 500 to 0 })))
        assertFalse(single.packed)
        assertFalse(single.ambiguous)
        assertEquals(start, single.reports.single().timestampMs)
        val pulseOnly = SleepSamsungBatchTiming.resolve(minute(start, 0, 1000))
        assertFalse(pulseOnly.packed)
        assertFalse(pulseOnly.ambiguous)
        assertTrue(pulseOnly.reports.flatMap { SamsungBeatSequencer().process(it) }.isEmpty())
    }

    @Test fun firstOnlyShortListNeverGuessesWhichEpochContainsTheBeats() {
        for (count in 1..4) {
            // Multiple native DataPoints with flattened empty lists could be
            // an aggregate, or sparse ordinary reports. Leave IBI timing
            // unknown rather than move a genuine early interval to the end.
            val batch = listOf(report(start, List(count) { 800 to 0 }),
                report(start + 59_000, emptyList()))
            val timing = SleepSamsungBatchTiming.resolve(batch)
            assertFalse(timing.packed)
            assertTrue(timing.ambiguous)
            assertTrue(timing.reports.isEmpty())
            assertNull(timing.windowStartMs)
        }
    }

    @Test fun malformedOrUnanchoredAggregateNeverFallsBackToHeaderTime() {
        val first = report(start, List(55) { 1000 to 0 })
        val later = report(start + 60_000, listOf(1000 to 0))
        val noIbi = report(start + 60_000, emptyList())
        val invalidLayouts = listOf(
            listOf(first),
            listOf(first, later),
            listOf(report(start, emptyList()), first.copy(timestampMs = start + 60_000)),
            listOf(first, noIbi.copy(timestampMs = start)),
            listOf(first, noIbi.copy(timestampMs = start - 1000)),
            listOf(report(start, List(3) { 1000 to 0 }, count = 55), noIbi),
            listOf(first, report(start + 1000, emptyList(), count = -1)),
        )
        for (layout in invalidLayouts) {
            val timing = SleepSamsungBatchTiming.resolve(layout)
            assertTrue(timing.ambiguous)
            assertFalse(timing.packed)
            assertTrue(timing.reports.isEmpty())
            assertNull(timing.windowStartMs)
        }
    }

    @Test fun identicalOrdinaryReplaysAreDeduplicatedAndConflictsAreAmbiguous() {
        val first = report(start, listOf(1000 to 0))
        val next = report(start + 1000, listOf(1000 to 0))
        val duplicates = SleepSamsungBatchTiming.resolve(listOf(first, first, next))
        assertFalse(duplicates.ambiguous)
        assertEquals(listOf(first, next), duplicates.reports)
        val conflicting = SleepSamsungBatchTiming.resolve(
            listOf(first, report(start, listOf(900 to 0)), next),
        )
        assertFalse(conflicting.ambiguous)
        assertEquals(listOf(start), conflicting.conflictedAnchors)
        assertEquals(listOf(next), conflicting.reports)
    }

    @Test fun resetBreaksPriorClockContinuity() {
        val seq = SamsungBeatSequencer()
        assertEquals(start, seq.process(report(start, listOf(1000 to 0))).single().first)
        seq.reset()
        assertEquals(start + 1500, seq.process(report(start + 1500, listOf(1000 to 0))).single().first)
        seq.reset()
        assertEquals(start, seq.process(report(start, listOf(1000 to 0))).single().first)
    }

    @Test fun oversizedDurationIsNotEvidenceForAnEarlierWindow() {
        val batch = minute(start, 80, 1000)
        val timing = SleepSamsungBatchTiming.resolve(batch)
        assertTrue(timing.packed)
        // Caller clips provisional endpoints against this actual batch window.
        assertEquals(start, timing.windowStartMs)
        assertEquals(start + 59_000, timing.reports.single().timestampMs)
        assertSame(batch.first().values, timing.reports.single().values)
    }
}
