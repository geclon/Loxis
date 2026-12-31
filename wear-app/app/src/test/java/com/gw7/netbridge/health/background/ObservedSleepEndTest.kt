package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test

class ObservedSleepEndTest {
    private val start = 1_800_000L
    private val stop = start + 60_000L

    @Test fun verifiedWakeInAutoStartedCaptureIsNotAManualBedToWakeProof() {
        val entered = ExplicitSleepBoundary(1_000_000L, start)
        val tapped = ExplicitSleepBoundary(61_000_000_000L, start + 60_999L)
        val bounds = ManualNightBounds(null, entered, 7)
        bounds.latchWake(tapped)
        assertEquals(tapped, bounds.observedWake)
        assertNull(bounds.wake)
        val rejected = ManualNightBounds(null, entered, 7)
        rejected.latchWake(tapped, evidenceAllowed = false)
        rejected.latchWake(tapped, evidenceAllowed = true)
        assertNull(rejected.observedWake)
        val replay = ManualNightBounds(null, entered, 7)
        replay.latchWake(entered)
        assertNull(replay.observedWake)
    }

    @Test fun timersUnknownAndInterruptedRunsDoNotInventAReport() {
        for (state in listOf(SleepV2State.ACTIVE, SleepV2State.INTERRUPTED))
            assertNull(observedSleepEndRecord(start, start, stop, state, stop, stop, stop))
        assertNull(observedSleepEndRecord(start, start, stop, SleepV2State.NATURAL_END, stop, null, null))
        assertNull(observedSleepEndRecord(start, start, stop, SleepV2State.GRACEFUL_END, null, stop, stop))
        assertNull(observedSleepEndRecord(start, start, stop, SleepV2State.GRACEFUL_END, stop-1, null, null))
        assertNull(observedSleepEndRecord(start, start, stop, SleepV2State.NATURAL_END, null, start, stop+1))
        val behavior = observedSleepEndRecord(start, start, stop, SleepV2State.NATURAL_END, null, stop-3, null)!!
        assertEquals(stop-3, behavior.endMs)
        val whs = observedSleepEndRecord(start, start, stop, SleepV2State.NATURAL_END, null, stop-3, stop-5)!!
        assertEquals(stop-5, whs.endMs)
        assertEquals(behavior.id, whs.id)
        assertEquals(2.0, behavior.values.getValue("wakeSource"), 0.0)
        assertEquals(3.0, whs.values.getValue("wakeSource"), 0.0)
    }

    @Test fun actualCaptureSendsObservedWakeEvenWhenTerminalSensorDrainFails() = runBlocking {
        var clock = start
        val hr = SamsungNightHrControl()
        hr.flushAction.complete { true }
        val reports = mutableListOf<HealthRecord>()
        val slots = mutableListOf<HealthRecord>()
        captureSleepEpochs(grid = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3)),
            now = { clock }, state = { if (clock < stop) SleepV2State.ACTIVE else SleepV2State.GRACEFUL_END },
            samples = { flow { awaitCancellation() } }, append = { slots.add(it) },
            waitMs = { clock += it; yield() },
            beatTracker = HealthTrackers.HEART_RATE_CONTINUOUS, beatSource = SensorSource.SAMSUNG,
            samsungBatches = flow {
                hr.finishRequest.await()
                hr.flushed.complete(NightTerminalOutcome.FAILED)
                hr.closedNormally.complete(true)
            },
            nightHr = hr, manualStopAt = { stop.takeIf { clock >= stop } },
            onObservedEnd = { terminal, cutoff ->
                reports += requireNotNull(observedSleepEndRecord(start, start, cutoff, terminal, stop, null, null))
            })
        val event = reports.single()
        assertEquals("sleepEndObservedV1", event.kind)
        assertEquals(start, event.startMs)
        assertEquals(stop, event.endMs)
        assertEquals(1.0, event.values.getValue("wakeSource"), 0.0)
        assertFalse(slots.any { it.kind == "sleepSession" || it.kind == "sleepObservationV1" })
    }
}
