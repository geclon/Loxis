package com.gw7.netbridge.health.background

import com.gw7.netbridge.BuildConfig
import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class NightTerminalFenceTest {
    private val start = 1_800_000L
    private suspend fun capture(
        limit: Int, pre: Int = 0, reject: Boolean = false, heartbeatAck: Boolean = true,
        advanceDuringCommit: Boolean = false, terminalDelayMs: Long = 0L
    ): List<List<HealthRecord>> {
        val grid = SleepEpochGrid(start, limit, pre)
        val acc = ActiveMotionControl()
        val beat = PublicBeatControl()
        val committed = mutableListOf<List<HealthRecord>>()
        var now = grid.next
        var finalized = false
        captureSleepEpochs(grid, { now }, { SleepV2State.ACTIVE }, { tracker -> flow {
            if (tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS) {
                acc.registered.complete(MotionPlan(true, 30_000_000))
                acc.request.await()
                emit(SensorSample(tracker, grid.end - 40L, List(3) { SensorValue(floatValue = 1f) }))
                acc.flushed.complete(true)
            } else {
                beat.request.await()
                if (terminalDelayMs > 0) delay(terminalDelayMs)
                beat.flushed.complete(heartbeatAck)
                yield() // the consumer must still finish before the marker
                emit(SensorSample(tracker, grid.end - 1000L,
                    listOf(0, 0, 1, 1, 800, 0).map { SensorValue(intValue = it) }))
            }
        } }, { error("single row append") }, waitMs = { now = grid.end; yield() },
            activeMotion = acc, publicBeat = beat,
            appendBatch = { _, _ -> error("expected terminal gate") },
            appendTerminal = { batch, _, gate ->
                if (advanceDuringCommit) now += 5_001
                if (!gate() || (reject && batch.any { it.kind == "sleepSession" })) false
                else { committed.add(batch); true }
            }, onFinalized = { finalized = true })
        assertEquals(!reject && heartbeatAck && !advanceDuringCommit, finalized)
        assertTrue(now <= grid.end + if (advanceDuringCommit) 5001L else 0L)
        return committed
    }

    @Test fun exactBatchMultiplesKeepLastGroupWithMarkerAndConsumerTail() = runBlocking {
        for (limit in listOf(10, 20, 1440)) {
            val rows = capture(limit)
            assertEquals(limit / 10, rows.size)
            assertEquals(10, rows.last().count { it.kind == "sleepEpoch" })
            val lastEpoch = rows.last().last { it.kind == "sleepEpoch" }
            assertEquals(1.0, lastEpoch.values.getValue("accSamples"), 0.0)
            assertNotNull(lastEpoch.payloadBase64)
            assertEquals("sleepSession", rows.last().last().kind)
            val failed = capture(limit, reject = true)
            assertEquals(limit - 10, failed.flatten().count { it.kind == "sleepEpoch" })
            assertFalse(failed.flatten().any { it.kind == "sleepSession" })
        }
        val prefixed = capture(1440, pre = 120).flatten()
        assertEquals(1320, prefixed.count { it.kind == "sleepEpoch" })
        assertEquals(1440.0, prefixed.last().values.getValue("epochs"), 0.0)
    }

    @Test fun delayedRegisteredCallbackStillRequiresBothBarriersAndDurableTail() = runBlocking {
        // Real callback after the former 2-second timeout, but still within the
        // single terminal budget. Never infer completion from the delay itself.
        val rows = capture(10, terminalDelayMs = 2_150L).flatten()
        assertEquals(10, rows.count { it.kind == "sleepEpoch" })
        assertEquals("sleepSession", rows.last().kind)
        assertFalse(capture(10, terminalDelayMs = 2_150L, heartbeatAck = false)
            .flatten().any { it.kind == "sleepSession" })
    }

    @Test fun unconfirmedPublicBarrierOrExpiredCommitCannotCertifyTail() = runBlocking {
        assertFalse(capture(10, heartbeatAck = false).flatten().any { it.kind == "sleepSession" })
        assertTrue(capture(10, advanceDuringCommit = true).isEmpty())
    }

    @Test fun shortGraceDoesNotCommitTheLastTenBeforeStop() = runBlocking {
        val grid = SleepEpochGrid(start)
        val cutoff = start + 60 * 30_000L
        var now = start
        val durable = mutableListOf<HealthRecord>()
        val beat = PublicBeatControl()
        var terminal = 0
        captureSleepEpochs(grid, { now }, {
            if (now >= cutoff + 15_000L) SleepV2State.GRACEFUL_END else SleepV2State.ACTIVE
        }, { tracker -> flow {
            if (tracker == HealthTrackers.HEART_BEAT_CONTINUOUS) {
                beat.request.await()
                beat.flushed.complete(true)
            } else awaitCancellation()
        } }, { error("unexpected single write") }, waitMs = {
            now = if (now == start) cutoff + 10_000L else cutoff + 15_000L
            yield()
        }, publicBeat = beat, motionBatchMs = 0,
        appendBatch = { rows, _ -> durable.addAll(rows); true },
        appendTerminal = { rows, _, _ ->
            terminal++
            assertEquals(10, rows.count { it.kind == "sleepEpoch" })
            assertEquals("sleepSession", rows.last().kind)
            false
        }, onFinalized = { fail("rejected transaction") })
        assertEquals(1, terminal)
        assertEquals(50, durable.size)
    }

    @Test fun debugAuditCountsOnlyCommittedEpochsAndDiscardsInvalidatedCaptures() {
        NightCaptureAudit.clear()
        val started = NightCaptureAudit.begin()
        if (!BuildConfig.DEBUG) {
            // Release must never create/publish a diagnostic capture.
            assertNull(started)
            assertNull(NightCaptureAudit.last)
            return
        }
        val grid = SleepEpochGrid(start)
        val audit = requireNotNull(started)
        try {
            val data = ByteBuffer.allocate(29 * 4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(29) { i ->
                data.putShort(((i + 1) * 1000).toShort()).putShort(1000)
            }
            val row = HealthRecord("measured", "sleepEpoch", start, start + 30_000L,
                mapOf("sessionMs" to start.toDouble(), "accSamples" to 750.0, "motionVariance" to 0.0),
                "wear", "measured", Base64.getEncoder().encodeToString(data.array()))
            val gap = HealthRecord("gap", "sleepEpoch", start + 30_000L, start + 60_000L,
                mapOf("sessionMs" to start.toDouble(), "accSamples" to 0.0), "wear", "unknown")
            audit.committed(listOf(row, gap))
            val summary = audit.summary(grid, 4, 120L, 0)
            assertEquals(1L, summary["motionAndAnyIbi"])
            assertEquals(28_000L, summary["linkedIbiMs"])
            assertEquals(1L, summary["motionAndLinkedIbi90Pct"])
            assertEquals(3L, summary["longestGapEpochs"])
            assertEquals(3L, summary["longestLinkedJointGapEpochs"])
            assertEquals(2L, summary["durable"])
            NightCaptureAudit.clear()
            NightCaptureAudit.end(audit, summary)
            assertNull(NightCaptureAudit.last)
        } finally {
            NightCaptureAudit.clear()
        }
    }

    @Test fun hrRiskRemainsADiagnosticUnderB3() {
        val grid = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3))
        assertFalse(grid.hrAtRisk(start + 659_999L))
        assertTrue(grid.hrAtRisk(start + 660_000L))
        assertTrue(grid.hrAtRisk(start + 720_000L))
    }

    @Test fun midnightRebaselinesEvenWhenNewStepCounterIsHigher() {
        val d = WakeDetector()
        val today = LocalDate.of(2026, 12, 28)
        d.reset(10, today.minusDays(1))
        assertFalse(d.onSteps(50, 60, today))
        assertTrue(d.onSteps(65, 61, today))
    }

    @Test fun delayedPassiveFlushIsSingleFlightAndDoesNotHoldTheWriter() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        var t = 0L
        val gate = StepWakeRequests(this, { t }) {
            calls.incrementAndGet()
            started.complete(Unit)
            try { release.await() } finally { stopped.complete(Unit) }
        }
        gate.request(60)
        withTimeout(3000) { started.await() }
        repeat(24) { t += 30_000L; gate.request(63 + it); gate.request(-1) }
        assertEquals(1, calls.get())
        gate.cancel()
        withTimeout(3000) { stopped.await() }
        assertFalse(release.isCompleted)
    }

    @Test fun b3StartsBothTerminalDrainsConcurrentlyAndNeverFlushesMidSession() = runBlocking {
        for ((hrOutcome, accOutcome) in listOf(
            NightTerminalOutcome.STRICT to NightTerminalOutcome.STRICT,
            NightTerminalOutcome.AMBIGUOUS_ACK to NightTerminalOutcome.STRICT,
            NightTerminalOutcome.STRICT to NightTerminalOutcome.AMBIGUOUS_ACK,
        )) {
            val diag = SleepDiagnostics()
            val hr = SamsungNightHrControl()
            val acc = SamsungNightHrControl()
            val flushes = AtomicInteger()
            hr.flushAction.complete { flushes.incrementAndGet(); true }
            acc.flushAction.complete { flushes.incrementAndGet(); true }
            val stop = start + 720_000L
            var now = start
            val rows = mutableListOf<HealthRecord>()
            val accTracker = HealthTrackers.ACCELEROMETER_CONTINUOUS
            val hrTracker = HealthTrackers.HEART_RATE_CONTINUOUS
            captureSleepEpochs(
                SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3), motionSource = SensorSource.SAMSUNG, diagnostics = diag),
                { now }, { if (now >= stop) SleepV2State.NATURAL_END else SleepV2State.ACTIVE },
                { error("Samsung capture should consume batches directly") },
                { rows.add(it) }, waitMs = { now += it; yield() },
                beatTracker = hrTracker, beatSource = SensorSource.SAMSUNG, nightHr = hr, nightMotion = acc,
                samsungBatches = flow {
                    hr.finishRequest.await()
                    acc.finishRequest.await()
                    hr.flushed.complete(hrOutcome)
                    hr.closedNormally.complete(true)
                },
                samsungMotionBatches = flow {
                    acc.finishRequest.await()
                    hr.finishRequest.await()
                    acc.flushed.complete(accOutcome)
                    acc.closedNormally.complete(true)
                    yield()
                    emit(SensorBatch(accTracker, SensorSource.SAMSUNG, listOf(
                        SensorSample(accTracker, stop - 40L, List(3) { SensorValue(intValue = 100) }, SensorSource.SAMSUNG)
                    )))
                }
            )
            assertEquals(0, flushes.get())
            val strict = hrOutcome == NightTerminalOutcome.STRICT && accOutcome == NightTerminalOutcome.STRICT
            assertEquals(strict, rows.any { it.kind == "sleepSession" })
            assertEquals(when {
                strict -> "marker-committed"
                hrOutcome == NightTerminalOutcome.AMBIGUOUS_ACK -> "ambiguous-ack"
                else -> "provider-drain-failed"
            }, diag.completionReason)
            assertTrue(rows.none { it.kind == "sleepObservationV1" })
            if (strict) assertEquals(1.0, rows.last { it.kind == "sleepEpoch" }.values.getValue("accSamples"), 0.0)
        }
    }

}
