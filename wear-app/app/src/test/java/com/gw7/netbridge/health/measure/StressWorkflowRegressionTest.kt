package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.background.StressBaseline
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.SensorValue
import com.gw7.netbridge.health.sync.HealthWire
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sqrt

/** Manual stress path integration over synthetic typed sensor fixtures, not a clinical test. */
class StressWorkflowRegressionTest {
    private val origin = 1_750_000_000_000L
    private val day = 86_400_000L

    private fun report(
        at: Long,
        bpm: Int = 175,
        flag: Int = 1,
        source: SensorSource = SensorSource.SAMSUNG,
        vararg beats: Pair<Int, Int>,
    ): SensorSample = SensorSample(
        if (source == SensorSource.SAMSUNG) HealthTrackers.HEART_RATE_CONTINUOUS else HealthTrackers.HEART_BEAT_CONTINUOUS,
        at,
        (listOf(bpm, 0, flag, beats.size) + beats.flatMap { listOf(it.first, it.second) })
            .map { SensorValue(intValue = it) },
        source,
    )

    @Test fun bpmOnlyAndUnavailableIbiNeverCompleteManualStressCapture() = runBlocking {
        var elapsed = 0L
        var closed = false
        val seen = mutableListOf<Progress>()
        val session = MeasurementSession({ flow {
            try {
                var tick = 0
                while (true) {
                    val due = tick * 1_000L
                    while (elapsed < due) yield()
                    val packet = when (tick % 5) {
                        0 -> report(origin + due)
                        1 -> report(origin + due, beats = arrayOf(0 to 500))
                        2 -> report(origin + due, beats = arrayOf(900 to -1))
                        3 -> report(origin + due, flag = 0, beats = arrayOf(-1 to 0))
                        else -> report(origin + due, flag = -8, beats = arrayOf(900 to 0))
                    }
                    emit(packet)
                    tick++
                    yield()
                }
            } finally { closed = true }
        } }, { elapsed }, { origin }, { elapsed += it; yield() })
        try {
            session.run(Measure.STRESS, 1) { seen += it }
            fail("BPM-only or unavailable IBI cannot be a stress record")
        } catch (_: SessionIssue) {
            assertTrue("must wait for acquisition rather than fail at the first empty packet", elapsed >= 40_000L)
        }
        assertTrue(closed)
        assertTrue(seen.isNotEmpty())
        assertTrue(seen.all { it.fraction == 0f })
        assertTrue(seen.any { it.guidance.contains("175 bpm") })
    }

    @Test fun orderedGenuineWarmupIsRequiredEvenIfRepeatedOrReorderedReportsLookClean() {
        val c = SpotCollector(Measure.STRESS, origin)
        fun send(delta: Long, flag: Int, vararg beats: Pair<Int, Int>) =
            c.add(report(origin + delta, flag = flag, beats = beats), delta)
        send(1_000, 0, 800 to 0)
        send(1_000, 0, 800 to 0)
        assertNull(c.lockElapsed)
        assertEquals(0, c.beatCount)
        send(2_000, -8) // no contact
        send(1_500, 1, 800 to 0)
        assertNull(c.lockElapsed)
        assertNull(c.liveBpm)
        send(2_000, 1, 800 to 0) // loss wins over positive duplicate
        assertNull(c.lockElapsed)
        send(3_000, 1) // an empty BPM tick does not establish beat lock
        assertNull(c.lockElapsed)
        send(4_000, 0, 900 to 0)
        send(4_500, 0, 0 to 500)
        assertNull(c.lockElapsed)
        send(5_000, 0, 1_100 to 0)
        assertNotNull(c.lockElapsed)
        assertEquals(1, c.beatCount) // no reconstruction of the earlier candidate
        assertThrows(SessionIssue::class.java) { c.finish(origin + 5_000) }
    }

    @Test fun mixedSourcesAndReplayedPacketsCannotChangeSelectedWindowOrMeanRate() {
        val c = SpotCollector(Measure.STRESS, origin)
        repeat(40) { i ->
            val t = origin + (i + 1L) * 1_000L
            val rr = if (i % 2 == 0) 900 else 1_100
            val point = report(t, flag = if (i % 7 == 3) 0 else 1, beats = arrayOf(rr to 0))
            c.add(point, t - origin)
            // A clean-looking different source and a wrong tracker neither add beats nor advance the accepted clock.
            c.add(report(t + 100, source = SensorSource.WEAR, beats = arrayOf(400 to 0)), t - origin + 100)
            c.add(report(t + 200, beats = arrayOf(400 to 0)).copy(trackerType = HealthTrackers.HEART_BEAT_CONTINUOUS), t - origin + 200)
            c.add(point, t - origin + 250)
            c.add(report(t + 300, beats = arrayOf(0 to 500)), t - origin + 300)
            c.add(report(t + 250, beats = arrayOf(400 to 0)), t - origin + 350)
        }
        val (_, metrics) = c.finish(origin + 40_500L)
        assertEquals(SensorSource.SAMSUNG, c.source)
        assertEquals(40, c.beatCount)
        // Exact native IBI sequence, independently calculated. The deliberately high live BPM is not this rate.
        assertEquals(175, c.liveBpm)
        assertEquals(60.0, metrics.getValue("stressIbiMeanBpm"), 1e-9)
        assertEquals(200.0, metrics.getValue("rmssdMs"), 1e-9)
        assertEquals(sqrt(40 * 100.0 * 100 / 39), metrics.getValue("sdnnMs"), 1e-9)
        assertTrue(metrics.keys.none { it.contains("index", ignoreCase = true) || it.contains("score", ignoreCase = true) })
    }

    @Test fun publicBeatSessionExportsARealPairWithoutInventingLiveBpmOrStressScore() = runBlocking {
        // Public TYPE_HEART_BEAT supplies actual peak-to-peak intervals, with no BPM slot.
        var elapsed = 0L
        var closed = false
        val delivered = mutableListOf<Int>()
        val session = MeasurementSession({ type -> flow {
            assertEquals(HealthTrackers.HEART_BEAT_CONTINUOUS, type)
            try {
                var due = 0L
                var i = 0
                while (true) {
                    val rr = if (i++ % 2 == 0) 900 else 1_100
                    due += rr
                    while (elapsed < due) yield()
                    emit(SensorSample(type, origin + due,
                        listOf(SensorValue(), SensorValue(), SensorValue(intValue = 1),
                            SensorValue(intValue = 1), SensorValue(intValue = rr), SensorValue(intValue = 0)),
                        SensorSource.WEAR))
                    delivered += rr
                    yield()
                }
            } finally { closed = true }
        } }, { elapsed }, { origin }, { elapsed += it; yield() })
        val record = session.run(Measure.STRESS, 1) {}
        assertTrue(closed)
        assertTrue(delivered.size >= 30 && delivered.sum() >= 30_000)
        assertEquals("stress", record.kind)
        assertEquals("wear", record.source)
        assertEquals("unknown", record.quality)
        assertEquals(setOf("sdnnMs", "rmssdMs", "stressIbiMeanBpm"), record.values.keys)
        val mean = delivered.average()
        assertEquals(60_000.0 / mean, record.values.getValue("stressIbiMeanBpm"), 1e-9)
        assertEquals(sqrt(delivered.sumOf { (it - mean) * (it - mean) } / (delivered.size - 1)),
            record.values.getValue("sdnnMs"), 1e-9)
        assertEquals(200.0, record.values.getValue("rmssdMs"), 1e-9)
        HealthWire.validate(record)
        val observation = StressBaseline.Observation(record.id, record.startMs, record.endMs, record.source,
            record.values.getValue("stressIbiMeanBpm"), record.values.getValue("rmssdMs"))
        assertNull(StressBaseline.assess(observation, emptyList(), record.endMs).score)
    }

    private fun observation(id: String, start: Long, rr: List<Int>): StressBaseline.Observation {
        val collector = SpotCollector(Measure.STRESS, start)
        var t = start
        rr.forEach { interval ->
            t += interval
            collector.add(report(t, beats = arrayOf(interval to 0)), t - start)
        }
        val (acceptedStart, values) = collector.finish(t)
        return StressBaseline.Observation(
            id, acceptedStart, t, collector.source.name.lowercase(),
            values.getValue("stressIbiMeanBpm"), values.getValue("rmssdMs"),
        )
    }

    @Test fun contactLossBreaksSuccessiveDifferencesInsteadOfFabricatingAFreshBeat() {
        val c = SpotCollector(Measure.STRESS, origin)
        repeat(21) { i ->
            val elapsed = (i + 1L) * 800
            c.add(report(origin + elapsed, beats = arrayOf(800 to 0)), elapsed)
        }
        val loss = 17_000L
        c.add(report(origin + loss, flag = -8), loss)
        assertNull(c.liveBpm)
        c.add(report(origin + loss, beats = arrayOf(400 to 0)), loss)
        assertNull(c.liveBpm)
        repeat(21) { i ->
            val elapsed = loss + (i + 1L) * 900
            c.add(report(origin + elapsed, beats = arrayOf(900 to 0)), elapsed)
        }
        val (_, metrics) = c.finish(origin + 36_000)
        assertEquals(42, c.beatCount)
        assertEquals(0.0, metrics.getValue("rmssdMs"), 0.0) // no artificial 800→900 pair over a loss
        assertEquals(60_000.0 / 850, metrics.getValue("stressIbiMeanBpm"), 1e-9)
        val assessment = StressBaseline.assess(
            StressBaseline.Observation("flat", origin, origin + 36_000, "samsung", 60_000.0 / 850, 0.0),
            emptyList(), origin + 36_000,
        )
        assertEquals(0, assessment.pairs)
        assertNull(assessment.score)
    }

    @Test fun impossibleAggregateDurationCannotBecomeQualifiedStressByRetimestampingAReplay() {
        val c = SpotCollector(Measure.STRESS, origin)
        val legitimate = report(origin + 5_000, beats = Array(5) { 1_000 to 0 })
        // One 5-second batched report is plausible. Repeating it every second
        // would claim five times the measured elapsed duration, even if timestamps
        // and BPM are distinct/ordered. This does not assert detection of a replay
        // whose timing and values are indistinguishable from actual new readings.
        try {
            c.add(legitimate, 5_000)
            for (i in 1L..30L) c.add(legitimate.copy(timestampMs = origin + 5_000L + i * 1_000), 5_000L + i * 1_000)
            c.finish(origin + 35_000L)
            fail("An impossible sum of RR intervals produced a stress record")
        } catch (_: SessionIssue) { /* integrity failure, never a record */ }
    }

    @Test fun aSingleImpossibleFirstBatchDoesNotEstablishStressLock() {
        val c = SpotCollector(Measure.STRESS, origin)
        // At most one actual second has elapsed. Even allowance for provider
        // batching phase cannot justify claiming twenty new seconds of intervals.
        val impossible = report(origin + 1_000L, beats = Array(20) { 1_000 to 0 })
        c.add(impossible, 1_000)
        assertNull(c.lockElapsed)
        assertEquals(0, c.beatCount)
        c.add(report(origin + 2_000, beats = arrayOf(900 to 0)), 2_000)
        assertEquals(2_000L, c.lockElapsed)
        assertEquals(1, c.beatCount)
        assertThrows(SessionIssue::class.java) { c.finish(origin + 2_000) }
    }

    @Test fun malformedIbiVectorNeverLocksOrSuppliesPartiallyDecodedBeats() {
        val valid = report(origin + 3_000, beats = arrayOf(900 to 0, 1_100 to 0))
        fun SensorSample.slot(index: Int, value: SensorValue): SensorSample =
            copy(values = values.toMutableList().also { it[index] = value })
        val malformed = listOf(
            valid.slot(3, SensorValue(intValue = 8)), // declares more pairs than provided
            valid.slot(3, SensorValue(intValue = 1)), // undeclared trailing pair
            valid.copy(values = valid.values.dropLast(1)), // missing accuracy
            valid.slot(4, SensorValue(floatValue = 900f)), // wrong IBI slot type
            valid.slot(5, SensorValue(floatValue = 0f)), // wrong accuracy slot type
            valid.slot(3, SensorValue(intValue = -1)), // impossible count
        )
        for ((i, sample) in malformed.withIndex()) {
            val c = SpotCollector(Measure.STRESS, origin)
            c.add(report(origin + 1_000, flag = 0, beats = arrayOf(900 to 0)), 1_000)
            assertNull(c.lockElapsed)
            c.add(sample, 3_000)
            assertNull("malformed case $i locked", c.lockElapsed)
            assertEquals("malformed case $i admitted a beat", 0, c.beatCount)
            c.add(report(origin + 4_000, flag = 0, beats = arrayOf(900 to 0)), 4_000)
            assertNull("malformed case $i reused an earlier provisional beat", c.lockElapsed)
            assertThrows(SessionIssue::class.java) { c.finish(origin + 4_000) }
        }
    }

    @Test fun malformedPacketAfterLockCannotBeIgnoredToSalvageAQualifiedPrefix() {
        val c = SpotCollector(Measure.STRESS, origin)
        var t = 0L
        repeat(30) { i ->
            val rr = if (i % 2 == 0) 900 else 1_100
            t += rr
            c.add(report(origin + t, beats = arrayOf(rr to 0)), t)
        }
        assertTrue(c.hasValidIntervals())
        val bad = report(origin + t + 1_000, beats = arrayOf(1_000 to 0)).let { p ->
            p.copy(values = p.values.toMutableList().also { it[3] = SensorValue(intValue = 2) })
        }
        // MeasurementSession propagates SessionIssue and never enters finish()/save.
        assertThrows(SessionIssue::class.java) { c.add(bad, t + 1_000) }
    }

    @Test fun actualDelayedMultiBeatBatchesDoNotLoseMeasuredIntervals() {
        val c = SpotCollector(Measure.STRESS, origin)
        // Each synthetic report contains exactly five independently provided intervals,
        // alternating 900/1,100. The provider timestamps the report, and the consumer
        // wakes 100..1,100 ms later. No use of the arrival delta as fake beat duration.
        val intervals = List(40) { if (it % 2 == 0) 900 else 1_100 }
        var measuredEnd = 0L
        intervals.chunked(5).forEachIndexed { i, batch ->
            measuredEnd += batch.sum()
            val jitter = if (i % 2 == 0) 100L else 1_100L
            c.add(report(origin + measuredEnd, beats = batch.map { it to 0 }.toTypedArray()), measuredEnd + jitter)
        }
        val (_, metrics) = c.finish(origin + measuredEnd + 1_100L)
        assertEquals(40, c.beatCount)
        assertEquals(60.0, metrics.getValue("stressIbiMeanBpm"), 1e-9)
        assertEquals(200.0, metrics.getValue("rmssdMs"), 1e-9)
    }

    @Test fun measuredPairFeedsPersonalBaselineOnlyAfterSevenDistinctPriorSessions() {
        val rr = List(40) { if (it % 2 == 0) 900 else 1_100 }
        val current = observation("current", origin, rr)
        val clean = (1..6).map { n -> observation("prior-$n", origin - n * day, rr) }
        assertEquals(60.0, current.bpm, 1e-9)
        assertEquals(200.0, current.rmssdMs, 1e-9)
        val clutter = clean + listOf(
            clean.first(), // replay
            clean.first().copy(id = "copy"), // same measured time under a new ID
            observation("stale", origin - 16 * day, rr),
            observation("future", origin + day, rr),
            current, // self
            clean[1].copy(id = "different-tracker", source = "wear"),
        )
        val none = StressBaseline.assess(current, emptyList(), current.endMs)
        assertEquals(0, none.pairs); assertNull(none.score)
        val six = StressBaseline.assess(current, clutter, current.endMs)
        assertEquals(6, six.pairs); assertNull(six.score)
        val seven = StressBaseline.assess(current, clutter + observation("seventh", origin - 7 * day, rr), current.endMs)
        assertEquals(7, seven.pairs)
        assertEquals(50.0, requireNotNull(seven.score), 0.0)
        // No valid current measurement (e.g. true BPM-only session failed) -> no inherited score.
        assertNull(StressBaseline.assess(null, clutter, current.endMs).score)
        assertNull(StressBaseline.assess(current.copy(rmssdMs = 0.0), clutter, current.endMs).score)
    }
}
