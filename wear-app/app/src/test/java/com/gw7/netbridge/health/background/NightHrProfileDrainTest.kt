package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class NightHrProfileDrainTest {
    private val start = 1_800_000L
    private fun report(t: Long, bpm: Int = 70, pairs: List<Pair<Int, Int>> = listOf(1000 to 0)) =
        SensorSample(HealthTrackers.HEART_RATE_CONTINUOUS, t,
            (listOf(bpm, 0, 1, pairs.size) + pairs.flatMap { listOf(it.first, it.second) })
                .map { SensorValue(intValue = it) }, SensorSource.SAMSUNG)
    private fun motion(t: Long) = SensorSample(HealthTrackers.ACCELEROMETER_CONTINUOUS, t,
        listOf(SensorValue(floatValue = 9.81f), SensorValue(floatValue = 0f), SensorValue(floatValue = 0f)), SensorSource.WEAR)
    private fun beats(row: HealthRecord) = row.payloadBase64?.let { Base64.getDecoder().decode(it).size / 4 } ?: 0

    @Test fun referenceCadenceAndExperimentalRetentionAreExplicit() {
        assertEquals(60_000L, NightHrProfile.A0.flushMs)
        assertEquals(720_000L, NightHrProfile.A0.retentionMs)
        assertEquals(65_000L, NightHrProfile.A0.graceMs)
        assertEquals(120_000L, NightHrProfile.B1.flushMs)
        assertEquals(180_000L, NightHrProfile.B2.flushMs)
        assertNull(NightHrProfile.B3.flushMs)
        for (mode in listOf(NightHrProfile.B1, NightHrProfile.B2))
            assertEquals(720_000L, mode.retentionMs)
        assertEquals(900_000L, NightHrProfile.B3.retentionMs)
    }

    @Test fun nativeTenMinuteBatchAfterMissedForcedFlushRetainsOldestIntervals() {
        val batch = (1..600).map { second ->
            report(start + second * 1000L, pairs = if (second == 1) List(600) { 1000 to 0 } else emptyList())
        }
        for (profile in NightHrProfile.values()) {
            val g = SleepEpochGrid(start, policy = NightCapturePolicy(profile))
            val arrival = start + 600_000L
            assertNull(g.takeElapsed(g.readyThrough(arrival, profile.graceMs, true)))
            g.samsung(batch, SamsungBeatSequencer(), arrival)
            val rows = generateSequence { g.takeElapsed(g.readyThrough(arrival + profile.graceMs, profile.graceMs, true)) }.toList()
            assertEquals(20, rows.size)
            assertEquals(29, beats(rows.first()))
            assertEquals(599, rows.sumOf(::beats))
            assertEquals(0, g.lateIbi)
            assertEquals(0, g.expiredIbi)
            assertEquals(1, g.ibiBatches)
        }
    }

    @Test fun retentionBoundaryAndLaterGapCannotPretendEarlierCoverage() {
        for (offset in listOf(-1L, 0L, 1L)) {
            val g = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3))
            val t = start + 1000L
            g.addBeat(t, 1000, t + 900_000L + offset)
            val row = g.takeElapsed(start + 30_000L)!!
            assertEquals(if (offset > 0) 0 else 1, beats(row))
            assertEquals(if (offset > 0) 1 else 0, g.expiredIbi)
        }
        val g = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3))
        val seq = SamsungBeatSequencer()
        val now = start + 155_000L
        g.samsung((60..90).map { report(start + it * 1000L) }, seq, now)
        assertNull(g.takeElapsed(g.readyThrough(now, 65_000L, true)))
        assertTrue(g.waitForEpoch(now, 65_000L, true, 30_000L) > 0)
        // A late earlier batch can fill coverage before its actual deadline.
        g.samsung((1..59).map { report(start + it * 1000L) }, seq, now)
        val ready = g.readyThrough(now, 65_000L, true)
        val retained = generateSequence { g.takeElapsed(ready) }.flatMap { intervals(it).asSequence() }.toList()
        assertEquals((1..89).map { it * 1000L to 1000 }, retained)
        assertEquals(0, g.lateIbi)
        assertEquals(0, g.expiredIbi)
        val silent = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3))
        assertNull(silent.takeElapsed(silent.readyThrough(start + 929_999L, 65_000L, true)))
        assertEquals("unknown", silent.takeElapsed(silent.readyThrough(start + 930_000L, 65_000L, true))!!.quality)
    }

    private fun intervals(row: HealthRecord): List<Pair<Long, Int>> {
        val payload = row.payloadBase64 ?: return emptyList()
        val bytes = ByteBuffer.wrap(Base64.getDecoder().decode(payload)).order(ByteOrder.LITTLE_ENDIAN)
        return List(bytes.remaining() / 4) {
            row.startMs - start + (bytes.short.toInt() and 0xffff) to (bytes.short.toInt() and 0xffff)
        }
    }

    @Test fun ordinaryDuplicateAndReorderedCallbacksProduceOneChronologicalChain() {
        val first = report(start + 1000, pairs = listOf(800 to 0))
        val second = first.copy(timestampMs = start + 2000)
        val third = first.copy(timestampMs = start + 3000)
        for (callbacks in listOf(
            listOf(first, second, second, third),
            listOf(third, first, second, third, second, first),
        )) {
            val g = SleepEpochGrid(start)
            val seq = SamsungBeatSequencer()
            for (callback in callbacks) g.samsung(listOf(callback), seq, start + 95_000L)
            val row = g.takeElapsed(g.readyThrough(start + 95_000L, 65_000L, false))!!
            assertEquals(listOf(1000L to 800, 1800L to 800, 2600L to 800), intervals(row))
            assertEquals(0, g.ambiguousIbiBatches)
        }
    }

    @Test fun conflictingOrdinaryReportsAndMalformedCallbacksLeaveAStickyClockBreak() {
        val first = report(start + 1000, pairs = listOf(800 to 0))
        val second = first.copy(timestampMs = start + 2000)
        val third = first.copy(timestampMs = start + 3000)
        val conflicting = report(start + 2000, pairs = listOf(900 to 0))
        val malformed = second.copy(values = second.values.dropLast(1))
        for (bad in listOf(conflicting, malformed)) {
            val g = SleepEpochGrid(start)
            val seq = SamsungBeatSequencer()
            for (callback in listOf(first, second, third, bad, second, bad)) {
                g.samsung(listOf(callback), seq, start + 4000L)
            }
            assertEquals(listOf(1000L to 800, 3000L to 800), intervals(g.takeElapsed(start + 30_000L)!!))
            assertTrue(g.ambiguousIbiBatches > 0)
        }
    }

    @Test fun reorderedBadAccuracyNeverBridgesTheFollowingReport() {
        val first = report(start + 1000, pairs = listOf(800 to 0))
        val second = report(start + 2000, pairs = listOf(800 to -1))
        val third = first.copy(timestampMs = start + 3000)
        val g = SleepEpochGrid(start)
        val seq = SamsungBeatSequencer()
        for (callback in listOf(first, third, second)) g.samsung(listOf(callback), seq, start + 4000L)
        assertEquals(listOf(1000L to 800, 3000L to 800), intervals(g.takeElapsed(start + 30_000L)!!))
    }

    @Test fun independentlyTimedPackedWindowBreaksOrdinaryReplayInEventTime() {
        val before = report(start + 1900, pairs = listOf(800 to 0))
        val overlap = before.copy(timestampMs = start + 2500)
        val after = before.copy(timestampMs = start + 3600)
        val packed = listOf(report(start + 2000, pairs = List(5) { 350 to 0 }),
            report(start + 3500, pairs = emptyList()))
        val g = SleepEpochGrid(start)
        val seq = SamsungBeatSequencer()
        for (callback in listOf(listOf(before), listOf(overlap), listOf(after), packed, listOf(overlap))) {
            g.samsung(callback, seq, start + 4000L)
        }
        assertEquals(listOf(1900L to 800, 2100L to 350, 2450L to 350, 2800L to 350, 3150L to 350,
            3500L to 350, 3600L to 800), intervals(g.takeElapsed(start + 30_000L)!!))
        assertEquals(1, g.ibiBatches)
    }

    @Test fun sealingAnEpochDoesNotAllowReanchoringItsMeasuredIntervals() {
        val g = SleepEpochGrid(start)
        val seq = SamsungBeatSequencer()
        g.samsung(listOf(report(start + 28_500, pairs = listOf(800 to 0)),
            report(start + 30_400, pairs = List(2) { 800 to 0 })), seq, start + 31_000L)
        val sealed = g.takeElapsed(start + 30_000L)!!
        assertEquals(listOf(28_500L to 800, 29_300L to 800), intervals(sealed))
        g.samsung(listOf(report(start + 30_000, pairs = listOf(800 to 0))), seq, start + 32_000L)
        // A later report may continue the frozen checkpoint with a new
        // measured endpoint in the still-open epoch, even within anchor drift.
        g.samsung(listOf(report(start + 31_200, pairs = listOf(300 to 0))), seq, start + 32_000L)
        assertEquals(listOf(30_100L to 800, 30_400L to 300), intervals(g.takeElapsed(start + 60_000L)!!))
        assertEquals(listOf(28_500L to 800, 29_300L to 800), intervals(sealed))
    }

    @Test fun ordinaryRetentionClipsTheProjectedEndpointAtAdmission() {
        val g = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3))
        val seq = SamsungBeatSequencer()
        g.samsung(listOf(report(start + 1000, pairs = List(2) { 800 to 0 })), seq, start + 900_500L)
        assertEquals(listOf(1000L to 800), intervals(g.takeElapsed(start + 30_000L)!!))
        assertEquals(1, g.expiredIbi)
    }

    @Test fun motionReviewNeverWaitsForDelayedHeartBatch() {
        val g = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3))
        val now = start + 90_000L
        repeat(750) { g.add(motion(start + it * 40L), now) }
        g.add(motion(start + 30_000L), now)
        assertNull(g.takeElapsed(g.readyThrough(now, 65_000L, true, 10_000L)))
        val review = g.takeMotionReview(g.motionReady(now, 10_000L))!!
        assertEquals(1, review.count)
        assertEquals(start + 30_000L, review.end)
        assertEquals(0.0, review.variance!!, 1e-12)
        assertNull(g.takeMotionReview(g.motionReady(now, 10_000L)))
    }

    private suspend fun terminal(ack: Boolean, failTransaction: Boolean = false, classified: Boolean = false,
                                 activeEpochs: Int = 2, nap: Boolean = false,
                                 manualBounds: ManualNightBounds? = null): Triple<List<HealthRecord>, Boolean, List<List<String>>> {
        var time = start
        val stop = start + activeEpochs * 30_000L
        val hr = SamsungNightHrControl()
        val acc = ActiveMotionControl()
        var periodicFlushes = 0
        hr.flushAction.complete { periodicFlushes++; true }
        val rows = mutableListOf<HealthRecord>()
        val batches = mutableListOf<List<String>>()
        var finalized = false
        captureSleepEpochs(
            grid = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3)),
            now = { time },
            state = { if (time < stop) SleepV2State.ACTIVE else if (manualBounds == null)
                SleepV2State.NATURAL_END else SleepV2State.GRACEFUL_END },
            samples = { flow {
                acc.registered.complete(MotionPlan(false, 4_000))
                acc.request.await()
                acc.flushed.complete(true) // ACK before the final buffered sample is consumed.
                yield()
                emit(motion(start + 29_000L))
            } },
            append = { error("Atomic batch entry point expected") },
            waitMs = { dt -> if (dt >= 60_000L) awaitCancellation() else { time += dt; yield() } },
            beatTracker = HealthTrackers.HEART_RATE_CONTINUOUS,
            beatSource = SensorSource.SAMSUNG,
            samsungBatches = flow {
                hr.finishRequest.await()
                hr.flushed.complete(if (ack) NightTerminalOutcome.STRICT else NightTerminalOutcome.FAILED)
                hr.closedNormally.complete(true)
                yield()
                // A true pre-stop tail follows the ACK; the cutoff ignores the post-stop point.
                val points = (1..59).map { report(start + it * 1000L) } + report(start + 61_000L, 99)
                emit(SensorBatch(HealthTrackers.HEART_RATE_CONTINUOUS, SensorSource.SAMSUNG, points))
            },
            nightHr = hr,
            activeMotion = acc,
            manualStopAt = { stop.takeIf { manualBounds != null && time >= stop } },
            appendBatch = { batch, _ ->
                batches.add(batch.map { it.kind })
                if (failTransaction && batch.any { it.kind == "sleepSession" }) false
                else { rows.addAll(batch); true }
            },
            onFinalized = { finalized = true },
            captureContext = if (classified) { epochs, end ->
                val eligible = eligibleSleepCaptureEnd(end, manualBed = true,
                    manualBounds?.stopBoundary?.elapsedNanos, manualBounds?.wake, safeManualEnd = true)
                sleepCaptureContext(epochs, nap, 1, eligible, "Europe/Kyiv")
            } else null,
        )
        assertEquals(0, periodicFlushes)
        return Triple(rows, finalized, batches)
    }

    @Test fun normalAmbiguousManualA0ProducesOnlyAtomicObservedPrefix() = runBlocking {
        val wake = start + 64 * 30_000L
        for (outcome in listOf(NightTerminalOutcome.AMBIGUOUS_ACK, NightTerminalOutcome.FAILED)) {
            for (motionAck in listOf(true,false)) {
                var time = start
                val grid = SleepEpochGrid(start)
                val seq = SamsungBeatSequencer()
                val hr = SamsungNightHrControl()
                val acc = ActiveMotionControl()
                hr.flushAction.complete { true }
                val batches = mutableListOf<List<HealthRecord>>()
                var finalized = false
                var nextMotion = start
                var nextBeat = start + 1_000L
                captureSleepEpochs(grid = grid, now = { time },
                    state = { if (time >= wake) SleepV2State.GRACEFUL_END else SleepV2State.ACTIVE },
                    samples = { flow {
                        acc.registered.complete(MotionPlan(false,4_000))
                        acc.request.await()
                        acc.flushed.complete(motionAck)
                    } },
                    append = { error("Atomic writer required") },
                    waitMs = { dt ->
                        if (dt >= 60_000L) awaitCancellation() // periodic Binder contract tested separately
                        time += dt
                        val observedUntil = minOf(time,wake)
                        while (nextMotion < observedUntil) {
                            grid.add(motion(nextMotion),time)
                            nextMotion += 40L
                        }
                        val reports = mutableListOf<SensorSample>()
                        while (nextBeat < observedUntil) { reports.add(report(nextBeat)); nextBeat += 1000L }
                        if (reports.isNotEmpty()) grid.samsung(reports,seq,time)
                        yield()
                    },
                    beatTracker = HealthTrackers.HEART_RATE_CONTINUOUS, beatSource = SensorSource.SAMSUNG,
                    samsungBatches = flow {
                        hr.finishRequest.await()
                        hr.flushed.complete(outcome)
                        hr.closedNormally.complete(true)
                    },
                    nightHr = hr, activeMotion = acc,
                    manualStopAt = { wake.takeIf { time >= wake } },
                    manualObservationBounds = { (start to wake).takeIf { time >= wake } },
                    appendBatch = { rows,_ -> batches.add(rows); true },
                    appendTerminal = { rows,_,allowed -> if (allowed()) { batches.add(rows); true } else false },
                    onFinalized = { finalized = true })
                val rows = batches.flatten()
                val eligible = outcome == NightTerminalOutcome.AMBIGUOUS_ACK && motionAck
                assertFalse(finalized)
                assertTrue(rows.none { it.kind == "sleepSession" })
                assertEquals(61, rows.count { it.kind == "sleepEpoch" })
                val proof = rows.singleOrNull { it.kind == "sleepObservationV1" }
                assertEquals(eligible, proof != null)
                if (proof != null) {
                    assertEquals(wake-90_000L,proof.endMs)
                    assertEquals(61.0,proof.values.getValue("committedEpochs"),0.0)
                    assertEquals(wake.toDouble(),proof.values.getValue("expectedEndMs"),0.0)
                    assertTrue(batches.last().any { it.kind == "sleepEpoch" })
                    assertEquals(proof,batches.last().last())
                }
            }
        }
    }

    @Test fun eightHourProofKeepsExpectedAndObservedDurationsDifferent() {
        val grid = SleepEpochGrid(start)
        val wake = start + 960 * 30_000L
        val proof = sleepObservationRecord(grid,wake-90_000L,wake,start,wake)!!
        assertEquals("sleepObservationV1",proof.kind)
        assertNull(proof.payloadBase64)
        assertEquals(957.0,proof.values.getValue("committedEpochs"),0.0)
        assertEquals(wake.toDouble(),proof.values.getValue("expectedEndMs"),0.0)
        assertEquals(wake-90_000L,proof.endMs)
        assertNull(sleepObservationRecord(SleepEpochGrid(start,policy=NightCapturePolicy(NightHrProfile.B3)),
            wake-90_000L,wake,start,wake))
    }

    @Test fun terminalAckIsNotConsumerFenceAndMarkerSharesDurableTailTransaction() = runBlocking {
        val (rows, done, batches) = terminal(ack = true)
        assertTrue(done)
        val epochs = rows.filter { it.kind == "sleepEpoch" }
        assertEquals(2, epochs.size)
        assertEquals(29, beats(epochs.first()))
        assertEquals(30, beats(epochs.last()))
        assertEquals(1.0, epochs.first().values.getValue("accSamples"), 0.0)
        assertEquals(start + 60_000L, rows.last().endMs)
        assertEquals("sleepSession", rows.last().kind)
        assertTrue(batches.last().containsAll(listOf("sleepEpoch", "sleepSession")))
    }

    @Test fun uncertainDrainOrFailedFinalTransactionHasNoCompletion() = runBlocking {
        val (rows, done, _) = terminal(ack = false)
        assertFalse(done)
        assertTrue(rows.none { it.kind == "sleepSession" })
        val (failedRows, failed, _) = terminal(ack = true, failTransaction = true)
        assertFalse(failed)
        assertTrue(failedRows.none { it.kind == "sleepSession" })
    }

    @Test fun b3PublishesSettledDiagnosticOnlyAfterStrictTerminalDrain() = runBlocking {
        val (complete, finalized, batches) = terminal(true, classified = true)
        assertFalse(finalized)
        assertTrue(complete.none { it.kind == "sleepSession" || it.kind == "sleepObservationV1" })
        val context = complete.single { it.kind == "sleepContextV1" }
        assertEquals(0.0, context.values.getValue("role"), 0.0)
        assertEquals(2.0, context.values.getValue("activeEpochs"), 0.0)
        assertTrue(batches.last().contains("sleepEpoch"))
        assertEquals("sleepContextV1", batches.last().last())
        val (failed, _, _) = terminal(false, classified = true)
        assertTrue(failed.none { it.kind == "sleepContextV1" || it.kind == "sleepObservationV1" })
    }

    @Test fun b3StrictDrainCannotCertifyReceiptOnlyManualWake() = runBlocking {
        val stop = start + 60 * EPOCH_MS
        val bed = ExplicitSleepBoundary(start * 1_000_000L, start)
        for (explicit in listOf(false, true)) {
            val bounds = ManualNightBounds(bed)
            val wake = ExplicitSleepBoundary(stop * 1_000_000L, stop)
            bounds.latchWake(wake, evidenceAllowed = explicit)
            val (rows, finalized, _) = terminal(ack = true, classified = true,
                activeEpochs = 60, manualBounds = bounds)
            assertEquals(explicit, finalized)
            assertEquals(explicit, rows.any { it.kind == "sleepSession" })
            assertEquals(60, rows.count { it.kind == "sleepEpoch" })
            assertEquals(if (explicit) 1.0 else 0.0,
                rows.single { it.kind == "sleepContextV1" }.values.getValue("role"), 0.0)
        }
    }

    @Test fun manualCompletionNeedsMatchingWakeAndSafeEndWithoutChangingAutomaticEndRules() {
        val wake = ExplicitSleepBoundary(1_000_000_000L, 1_000L)
        val cutoff = wake.elapsedNanos
        assertFalse(eligibleSleepCaptureEnd(SleepV2State.GRACEFUL_END, true, cutoff, null, true))
        assertFalse(eligibleSleepCaptureEnd(SleepV2State.GRACEFUL_END, true, cutoff + 1, wake, true))
        assertFalse(eligibleSleepCaptureEnd(SleepV2State.GRACEFUL_END, true, cutoff, wake, false))
        assertTrue(eligibleSleepCaptureEnd(SleepV2State.GRACEFUL_END, true, cutoff, wake, true))
        assertTrue(eligibleSleepCaptureEnd(SleepV2State.GRACEFUL_END, false, cutoff, null, true))
        assertTrue(eligibleSleepCaptureEnd(SleepV2State.NATURAL_END, true, null, null, true))
        assertFalse(eligibleSleepCaptureEnd(SleepV2State.INTERRUPTED, true, cutoff, wake, true))
    }


    @Test fun durationOnlyNapPublishesContextBeforeLegacyMinimum() = runBlocking {
        for (count in listOf(39, 40, 59, 60)) {
            val (rows, _, batches) = terminal(true, classified = true, activeEpochs = count, nap = true)
            assertEquals(count >= 60, rows.any { it.kind == "sleepSession" })
            val context = rows.single { it.kind == "sleepContextV1" }
            assertEquals(count.toDouble(), context.values.getValue("activeEpochs"), 0.0)
            assertEquals(if (count >= 40) 2.0 else 0.0, context.values.getValue("role"), 0.0)
            assertEquals(1.0, context.values.getValue("confirmation"), 0.0)
            assertEquals("sleepContextV1", batches.last().last())
        }
    }
}
