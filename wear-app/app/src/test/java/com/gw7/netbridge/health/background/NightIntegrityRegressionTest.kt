package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import com.gw7.netbridge.health.sync.HealthRecord
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test

/** Synthetic event-time conformance, not measured on-watch power or physiology. */
class NightIntegrityRegressionTest {
    private val start = 1_800_000L
    private fun report(at: Long, count: Int, ibi: Int = 800) = SensorSample(
        HealthTrackers.HEART_RATE_CONTINUOUS, start + at,
        (listOf(70, 0, 1, count) + List(count) { listOf(ibi, 0) }.flatten())
            .map { SensorValue(intValue = it) }, SensorSource.SAMSUNG)
    private fun packed(first: Long, last: Long, ibi: Int) =
        listOf(report(first, 5, ibi), report(last, 0))
    private fun decode(row: HealthRecord): List<Pair<Long, Int>> {
        val payload = row.payloadBase64 ?: return emptyList()
        val data = ByteBuffer.wrap(Base64.getDecoder().decode(payload)).order(ByteOrder.LITTLE_ENDIAN)
        return List(data.remaining() / 4) {
            row.startMs - start + (data.short.toInt() and 0xffff) to (data.short.toInt() and 0xffff)
        }
    }
    private fun rows(g: SleepEpochGrid, until: Long) =
        generateSequence { g.takeElapsed(start + until) }.toList()

    @Test fun ordinaryPartialTailAnchorBeforeStopIsEligibleEvenAfterStopFence() {
        for (drain in listOf(false, true)) {
            val g = SleepEpochGrid(start)
            val seq = SamsungBeatSequencer()
            if (drain) g.stopAt(start + 35_000)
            g.samsung(listOf(report(30_400, 2)), seq, start + if (drain) 35_500 else 34_900)
            if (!drain) g.stopAt(start + 35_000)
            val records = rows(g, 60_000)
            assertEquals(1, records.size)
            assertEquals(listOf(29_600L to 800), decode(records.single()))
        }
    }

    @Test fun postStopOrdinaryAnchorCanNeverProjectBackAcrossExportEdge() {
        for (drain in listOf(false, true)) {
            for (anchor in listOf(35_000L, 35_600L)) {
                val g = SleepEpochGrid(start)
                val seq = SamsungBeatSequencer()
                if (drain) g.stopAt(start + 35_000)
                g.samsung(listOf(report(anchor, 4, 2000)), seq, start + if (drain) 36_000 else 34_900)
                if (!drain) g.stopAt(start + 35_000)
                val record = rows(g, 60_000).single()
                assertTrue(decode(record).isEmpty())
            }
        }
    }

    @Test fun packedTailUsesItsActualLastAnchorAndNeverTheExportEdge() {
        for (drain in listOf(false, true)) for (anchor in listOf(30_400L, 35_600L)) {
            val g = SleepEpochGrid(start)
            val seq = SamsungBeatSequencer()
            if (drain) g.stopAt(start + 35_000)
            g.samsung(packed(1000, anchor, if (anchor == 30_400L) 800 else 2000), seq, start + if (drain) 36_000 else 34_900)
            if (!drain) g.stopAt(start + 35_000)
            val expected = if (anchor == 30_400L)
                listOf(27_200L, 28_000L, 28_800L, 29_600L).map { it to 800 }
                else emptyList()
            assertEquals(expected, decode(rows(g, 60_000).single()))
        }
    }

    @Test fun identicalPackedReplaysAreIdempotentButConflictingListsAreUnknown() {
        val a = packed(1000, 6000, 800)
        val b = packed(1000, 6000, 900)
        for (order in listOf(listOf(a, a), listOf(b, b), listOf(a, b, a), listOf(b, a, b))) {
            val g = SleepEpochGrid(start)
            val seq = SamsungBeatSequencer()
            order.forEach { g.samsung(it, seq, start + 10_000L) }
            val retained = decode(rows(g, 30_000).single())
            if (order.distinct().size == 1) {
                assertEquals(5, retained.size)
                assertEquals(0, g.ambiguousIbiBatches)
            } else {
                assertTrue(retained.isEmpty())
                assertTrue(g.ambiguousIbiBatches > 0)
            }
        }
    }

    @Test fun overlappingPackedWindowsHaveAStickyOrderIndependentUnion() {
        val a = packed(1000, 6000, 800)
        val b = packed(5000, 9000, 900)
        val c = packed(8000, 12_000, 800)
        val separate = packed(13_000, 18_000, 1000)
        for (order in listOf(listOf(a,b,c), listOf(c,a,b), listOf(c,b,a), listOf(b,c,a))) {
            val g = SleepEpochGrid(start)
            val seq = SamsungBeatSequencer()
            (order + listOf(separate) + order.reversed()).forEach {
                g.samsung(it, seq, start + 20_000L)
            }
            assertEquals(listOf(14_000L,15_000L,16_000L,17_000L,18_000L).map { it to 1000 },
                decode(rows(g, 30_000).single()))
        }
    }

    @Test fun conflictsCannotRewriteDurableEpochButCanWithholdAnAmbiguousUnsealedTail() {
        val a = listOf(report(25_000, 15), report(36_000, 0))
        val b = listOf(report(25_000, 15, 900), report(36_000, 0))
        for ((first, second) in listOf(a to b, b to a)) {
            val g = SleepEpochGrid(start)
            val seq = SamsungBeatSequencer()
            g.samsung(first, seq, start + 37_000)
            val sealed = rows(g, 30_000).single()
            val before = decode(sealed)
            assertTrue(before.isNotEmpty())
            // Conflict received after the earlier slot was made immutable.
            g.samsung(second, seq, start + 38_000)
            g.samsung(first, seq, start + 38_000)
            assertEquals(before, decode(sealed))
            assertTrue(decode(rows(g, 60_000).single()).isEmpty())
        }
    }

    @Test fun profileReplayDoesNotInventOrLoseIntervalsWithinRetention() {
        // Deliberately deliver the second callback first, and replay the first.
        // A0/B profiles must write identical records when the same real-time
        // evidence arrives before the earliest applicable expiry.
        val callbacks = (0..3).map { slot ->
            List(30) { second ->
                report(slot * 30_000L + 500 + second * 1000, if (second == 0) 30 else 0, 1000)
            }
        }
        var reference: List<HealthRecord>? = null
        for (profile in NightHrProfile.entries) {
            val g = SleepEpochGrid(start, policy = NightCapturePolicy(profile))
            val seq = SamsungBeatSequencer()
            listOf(1, 0, 0, 3, 2).forEach { g.samsung(callbacks[it], seq, start + 121_000) }
            val actual = rows(g, 120_000)
            assertEquals(4, actual.size)
            assertEquals(120, actual.sumOf { decode(it).size })
            assertEquals(0, g.ambiguousIbiBatches)
            reference?.let { assertEquals(it, actual) }
            reference = actual
        }
    }

    @Test fun terminalDrainAdmitsPreStopPartialAnchorBeforeAtomicMarker() = runBlocking {
        val grid = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3))
        assertEquals(900_000L, grid.policy.retentionMs)
        val hr = SamsungNightHrControl()
        val acc = ActiveMotionControl()
        val committed = mutableListOf<List<HealthRecord>>()
        var time = start
        var finalized = false
        hr.flushAction.complete { true }
        captureSleepEpochs(
            grid, { time },
            { if (time >= start + 35_000) SleepV2State.NATURAL_END else SleepV2State.ACTIVE },
            { flow {
                acc.registered.complete(MotionPlan(true, 30_000_000))
                acc.request.await()
                acc.flushed.complete(true)
            } },
            append = { error("expected atomic append") },
            waitMs = { dt ->
                if (dt >= 60_000L) awaitCancellation()
                else { time = minOf(time + dt, start + 35_000L); yield() }
            },
            beatTracker = HealthTrackers.HEART_RATE_CONTINUOUS,
            beatSource = SensorSource.SAMSUNG,
            samsungBatches = flow {
                hr.finishRequest.await()
                hr.flushed.complete(NightTerminalOutcome.STRICT)
                hr.closedNormally.complete(true)
                yield()
                emit(SensorBatch(HealthTrackers.HEART_RATE_CONTINUOUS, SensorSource.SAMSUNG,
                    listOf(report(30_400, 2), report(35_600, 4, 2000))))
            },
            nightHr = hr, activeMotion = acc, emitHrWindow = false,
            appendBatch = { rows, _ -> committed.add(rows); true },
            appendTerminal = { rows, _, gate ->
                if (!gate()) false else { committed.add(rows); true }
            }, onFinalized = { finalized = true },
        )
        assertTrue(finalized)
        val batch = committed.single()
        assertEquals(listOf("sleepEpoch", "sleepSession"), batch.map { it.kind })
        assertEquals(listOf(29_600L to 800), decode(batch.first()))
        assertEquals(start + 30_000L, batch.last().endMs)
    }

    private fun auditedRow(slot: Int, offsets: List<Int>, motion: Boolean = true): HealthRecord {
        val data = ByteBuffer.allocate(offsets.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        offsets.forEach { data.putShort(it.toShort()).putShort(1000) }
        val at = start + slot * 30_000L
        val values = mutableMapOf("sessionMs" to start.toDouble(), "accSamples" to if (motion) 750.0 else 0.0)
        if (motion) values["motionVariance"] = 0.0
        return HealthRecord("synthetic-$slot", "sleepEpoch", at, at+30_000,
            values, "wear", "measured", Base64.getEncoder().encodeToString(data.array()))
    }

    @Test fun auditDistinguishesAnyIbiFromLinkedTimeAndDoesNotInventCoverageBetweenGaps() {
        val grid = SleepEpochGrid(start)
        val audit = NightCaptureAudit()
        audit.committed(listOf(auditedRow(0, (1000..29_000 step 1000).toList())))
        val one = audit.summary(grid, 4, 0L, 0)
        assertEquals(28_000L, one["linkedIbiMs"])
        audit.committed(listOf(auditedRow(1, (0..29_000 step 1000).toList()),
            auditedRow(2, listOf(500, 10_000))))
        val summary = audit.summary(grid, 4, 0L, 0)
        assertEquals(3L, summary["anyIbi"])
        assertEquals(58_000L, summary["linkedIbiMs"])
        assertEquals(120_000L, summary["linkedIbiExpectedMs"])
        assertEquals(2L, summary["linkedIbiEpochs90Pct"])
        assertEquals(2L, summary["motionAndLinkedIbi90Pct"])
        assertEquals(2L, summary["longestLinkedJointGapEpochs"])
        assertEquals(summary, audit.summary(grid, 4, 0L, 0))
    }
}
