package com.gw7.netbridge.health.background

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEventListener
import android.hardware.SensorEventListener2
import android.hardware.SensorManager
import android.os.SystemClock
import com.gw7.netbridge.health.ipc.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSensorManager
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

/** Exercise the real public sensor flow with a synthetic sensor/flush callback, not a hardware claim. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SleepPrepDrainIntegrationTest {
    private val start = 12_000_000L
    private val tracker = HealthTrackers.ACCELEROMETER_CONTINUOUS
    private data class Setup(val context: Context, val sensor: Sensor, val shadow: ShadowSensorManager)

    private fun setup(): Setup {
        val context = RuntimeEnvironment.getApplication()
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        val manager = context.getSystemService(SensorManager::class.java)
        val shadow = Shadows.shadowOf(manager)
        shadow.addSensor(sensor)
        return Setup(context, sensor, shadow)
    }

    private suspend fun Setup.awaitRegistration(): SensorEventListener = withTimeout(5000) {
        while (true) {
            shadow.listeners.singleOrNull()?.let { return@withTimeout it }
            delay(1)
        }
        error("unreachable")
    }

    private fun emitMotion(s: Setup, listener: SensorEventListener, initialNs: Long, count: Int) {
        ShadowSystemClock.advanceBy(40L * count, TimeUnit.MILLISECONDS)
        val event = ShadowSensorManager.createSensorEvent(3, Sensor.TYPE_ACCELEROMETER)
        event.sensor = s.sensor
        event.accuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH
        repeat(count) { i ->
            event.timestamp = initialNs + i * 40_000_000L
            event.values[0] = if (i % 2 == 0) 9f else 11f
            event.values[1] = 0f
            event.values[2] = 0f
            listener.onSensorChanged(event)
        }
    }

    @Test fun successfulOneShotFlushDrains375QueuedPointsIntoTheExistingEpochBeforeReregister() = runBlocking {
        val setup = setup()
        val request = CompletableDeferred<Unit>()
        val flushListener = CompletableDeferred<SensorEventListener>()
        val flushCalls = AtomicInteger()
        val history = MotionHistory()
        var completedSamples = 0
        val client = PublicSensorClient(setup.context) { _, listener ->
            flushCalls.incrementAndGet()
            assertTrue(setup.shadow.hasListener(listener, setup.sensor))
            flushListener.complete(listener)
            true
        }
        val job = launch {
            client.samples(tracker, batchUs = 180_000_000, accelerometerPeriodUs = 40_000,
                epochClock = { start }, finishOnFlush = request).collect {
                history.add(it)
                completedSamples++
            }
        }

        val original = setup.awaitRegistration()
        assertEquals(0, flushCalls.get())
        val firstNs = SystemClock.elapsedRealtimeNanos()
        val handover = async { finishMotionPreparation(job, request, { true }, 2000L) }
        val active = withTimeout(5000) { flushListener.await() }
        assertSame("flush only the original registration", original, active)
        assertEquals(1, setup.shadow.listeners.size)
        assertFalse(handover.isCompleted)
        emitMotion(setup, active, firstNs, 375)
        (active as SensorEventListener2).onFlushCompleted(setup.sensor)
        assertTrue(handover.await())
        assertTrue(job.isCompleted)
        assertEquals(1, flushCalls.get())
        assertTrue(setup.shadow.listeners.isEmpty())
        assertEquals("drain completion must not discard queued emissions", 375, completedSamples)

        val transferred = history.takeForCapture(start)
        assertTrue(transferred.prefix.isEmpty())
        val grid = SleepEpochGrid(start)
        grid.seedActive(start, transferred.active)
        for (i in 375 until 750) {
            grid.add(SensorSample(tracker, start + 40L * i,
                listOf(SensorValue(floatValue = if (i % 2 == 0) 9f else 11f),
                    SensorValue(floatValue = 0f), SensorValue(floatValue = 0f))),
                start + 30_000L)
        }
        val row = grid.takeElapsed(start + 30_000L)!!
        assertEquals(750.0, row.values["accSamples"])
        assertNotNull(row.values["motionVariance"])
    }

    @Test fun refusedFlushClosesOriginalFlowAndDoesNotInventSamplesOrTryAgain() = runBlocking {
        val setup = setup()
        val request = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val client = PublicSensorClient(setup.context) { _, _ ->
            calls.incrementAndGet()
            false
        }
        val recorded = mutableListOf<SensorSample>()
        val job = launch {
            client.samples(tracker, batchUs = 180_000_000, epochClock = { start },
                finishOnFlush = request).collect { recorded.add(it) }
        }
        setup.awaitRegistration()
        assertTrue(finishMotionPreparation(job, request, { true }, 2000L))
        assertEquals(1, calls.get())
        assertTrue(recorded.isEmpty())
        assertTrue(job.isCompleted)
        assertTrue(setup.shadow.listeners.isEmpty())
    }

    @Test fun cancelledOrIneligiblePreparationNeverStartsAFlushOrReplacementListener() = runBlocking {
        val setup = setup()
        val request = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val client = PublicSensorClient(setup.context) { _, _ -> calls.incrementAndGet(); true }
        val job = launch {
            client.samples(tracker, batchUs = 180_000_000, epochClock = { start },
                finishOnFlush = request).collect {}
        }
        setup.awaitRegistration()
        assertFalse(finishMotionPreparation(job, request, { false }, 2000L))
        assertFalse(request.isCompleted)
        assertTrue(job.isCompleted)
        assertEquals(0, calls.get())
        assertTrue(setup.shadow.listeners.isEmpty())
    }

    @Test fun absentFlushCompletionTimesOutAndReleasesOnlyOriginalRegistration() = runBlocking {
        val setup = setup()
        val request = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val issued = CompletableDeferred<Unit>()
        val client = PublicSensorClient(setup.context) { _, _ ->
            calls.incrementAndGet()
            issued.complete(Unit)
            true // driver accepts but never sends its completion callback
        }
        val job = launch {
            client.samples(tracker, batchUs = 180_000_000, epochClock = { start },
                finishOnFlush = request).collect {}
        }
        setup.awaitRegistration()
        val finishing = async { finishMotionPreparation(job, request, { true }, 1000L) }
        withTimeout(5000L) { issued.await() }
        assertTrue(withTimeout(5000L) { finishing.await() })
        assertEquals(1, calls.get())
        assertTrue(job.isCompleted)
        assertTrue(setup.shadow.listeners.isEmpty())
    }

    @Test fun revocationDuringFlushCannotAuthorizeHandoff() = runBlocking {
        val setup = setup()
        val request = CompletableDeferred<Unit>()
        val allowed = AtomicBoolean(true)
        val issued = CompletableDeferred<SensorEventListener>()
        val client = PublicSensorClient(setup.context) { _, listener ->
            issued.complete(listener)
            true
        }
        var failure: HealthFailure? = null
        val job = launch {
            try {
                client.samples(tracker, batchUs = 180_000_000, epochClock = { start },
                    finishOnFlush = request, mayFinishOnFlush = allowed::get).collect {}
            } catch (e: HealthClientException) {
                failure = e.reason
            }
        }
        setup.awaitRegistration()
        val finishing = async { finishMotionPreparation(job, request, allowed::get, 2000L) }
        val listener = withTimeout(5000) { issued.await() }
        allowed.set(false)
        (listener as SensorEventListener2).onFlushCompleted(setup.sensor)
        assertFalse(finishing.await())
        assertEquals(HealthFailure.PERMISSION_DENIED, failure)
        assertTrue(job.isCompleted)
        assertTrue(setup.shadow.listeners.isEmpty())
    }

    @Test fun activeDrainReportsActualRegistrationAndConsumesQueuedEventsWithoutReregistering() = runBlocking {
        val setup = setup()
        val control = ActiveMotionControl(experimentalBatching = true)
        val issued = CompletableDeferred<SensorEventListener>()
        val calls = AtomicInteger()
        val client = PublicSensorClient(setup.context) { _, listener ->
            calls.incrementAndGet()
            issued.complete(listener)
            true
        }
        var consumed = 0
        val job = launch {
            client.samples(tracker, accelerometerPeriodUs = 40_000, epochClock = { start },
                activeMotion = control).collect { consumed++ }
        }
        val original = setup.awaitRegistration()
        val plan = withTimeout(5000L) { control.registered.await() }
        assertEquals(MotionPlan.active(setup.sensor.fifoMaxEventCount, setup.sensor.fifoReservedEventCount,
            setup.sensor.isWakeUpSensor, true), plan)
        assertFalse(plan.wake)
        assertTrue(plan.batchUs <= 30_000_000) // shared/unknown reserve cannot enable experiment
        val initialNs = SystemClock.elapsedRealtimeNanos()
        val drain = async { control.finish() }
        val listener = withTimeout(5000L) { issued.await() }
        assertSame(original, listener)
        assertEquals(1, setup.shadow.listeners.size)
        assertFalse(drain.isCompleted)
        emitMotion(setup, listener, initialNs, 750)
        (listener as SensorEventListener2).onFlushCompleted(setup.sensor)
        assertTrue(withTimeout(5000L) { drain.await() })
        withTimeout(5000L) { job.join() }
        assertEquals(750, consumed) // ack alone is not the consumer barrier
        assertTrue(control.finish()) // idempotent request; no second physical flush
        assertEquals(1, calls.get())
        assertTrue(setup.shadow.listeners.isEmpty())
    }

    @Test fun activeRefusedFlushIsNotACompletionClaim() = runBlocking {
        val setup = setup()
        val control = ActiveMotionControl()
        val calls = AtomicInteger()
        val client = PublicSensorClient(setup.context) { _, _ -> calls.incrementAndGet(); false }
        val job = launch {
            client.samples(tracker, accelerometerPeriodUs = 40_000, epochClock = { start },
                activeMotion = control).collect { fail("No invented motion") }
        }
        withTimeout(5000L) { control.registered.await() }
        assertFalse(withTimeout(5000L) { control.finish() })
        withTimeout(5000L) { job.join() }
        assertEquals(1, calls.get())
        assertTrue(setup.shadow.listeners.isEmpty())
    }

    @Test fun activeConsentLossDuringDrainClosesWithoutAcknowledgingCompletion() = runBlocking {
        val setup = setup()
        val control = ActiveMotionControl()
        val allowed = AtomicBoolean(true)
        val issued = CompletableDeferred<SensorEventListener>()
        val client = PublicSensorClient(setup.context) { _, listener -> issued.complete(listener); true }
        var failure: HealthFailure? = null
        val job = launch {
            try {
                client.samples(tracker, accelerometerPeriodUs = 40_000, epochClock = { start },
                    activeMotion = control, mayFinishOnFlush = allowed::get).collect {}
            } catch (e: HealthClientException) { failure = e.reason }
        }
        withTimeout(5000L) { control.registered.await() }
        val drain = async { control.finish() }
        val listener = withTimeout(5000L) { issued.await() }
        allowed.set(false)
        (listener as SensorEventListener2).onFlushCompleted(setup.sensor)
        assertFalse(withTimeout(5000L) { drain.await() })
        withTimeout(5000L) { job.join() }
        assertEquals(HealthFailure.PERMISSION_DENIED, failure)
        assertTrue(setup.shadow.listeners.isEmpty())
    }

    @Test fun activeInterruptedBeforeRequestUnregistersWithoutFlush() = runBlocking {
        val setup = setup()
        val control = ActiveMotionControl()
        val calls = AtomicInteger()
        val client = PublicSensorClient(setup.context) { _, _ -> calls.incrementAndGet(); true }
        val job = launch {
            client.samples(tracker, accelerometerPeriodUs = 40_000, epochClock = { start },
                activeMotion = control).collect {}
        }
        withTimeout(5000L) { control.registered.await() }
        job.cancelAndJoin()
        assertFalse(control.flushed.await())
        assertEquals(0, calls.get())
        assertFalse(control.request.isCompleted)
        assertTrue(setup.shadow.listeners.isEmpty())
    }

    @Test fun ownerCancellationWhileWaitingAlwaysCancelsAndJoinsOldPreparation() = runBlocking {
        val request = CompletableDeferred<Unit>()
        val cleaned = CompletableDeferred<Unit>()
        val old = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() }
            finally { cleaned.complete(Unit) }
        }
        val finishing = launch { finishMotionPreparation(old, request, { true }, 2000L) }
        withTimeout(5000L) { request.await() }
        finishing.cancelAndJoin()
        assertTrue(old.isCompleted)
        assertTrue(cleaned.isCompleted)
        assertTrue(finishing.isCancelled)
    }

    @Test fun samsungPreparationJoinsBeforeOneReplacementAndRejectsLateCallbacks() = runBlocking {
        for (complete in listOf(true, false)) {
            val request = CompletableDeferred<Unit>()
            var night = false
            val mayDrain = { night }
            val control = samsungPreparationControl(request, { true }, mayDrain)
            val samples = kotlinx.coroutines.channels.Channel<Int>(2)
            val prepared = CompletableDeferred<Unit>()
            val consumed = mutableListOf<Int>()
            var registered = 0
            var outcome: NightTerminalOutcome? = null
            val pre = launch {
                registered++
                try {
                    outcome = drainSamsungPreparation(control, request, mayDrain) {
                        prepared.complete(Unit)
                        for (sample in samples) consumed.add(sample)
                    }
                } finally {
                    samples.cancel()
                    registered--
                }
            }
            prepared.await()
            for (batchAt in listOf(12, 24, 36)) {
                assertTrue(control.mayFlush()) // The Samsung callback checks this before forwarding each batch.
                samples.send(batchAt)
            }
            assertFalse(control.finishRequest.isCompleted)
            night = true
            val transition = async { finishMotionPreparation(pre, request, mayDrain, if (complete) 2_000L else 250L) }
            withTimeout(2_000) { control.finishRequest.await() }
            assertEquals(1, registered)
            if (complete) {
                control.flushed.complete(NightTerminalOutcome.STRICT)
                assertFalse(transition.isCompleted)
                samples.send(26)
                samples.close()
                control.closedNormally.complete(true)
            }
            assertTrue(transition.await())
            assertEquals(0, registered)
            assertTrue(samples.trySend(27).isFailure)
            registered++
            assertEquals(1, registered)
            assertEquals(listOf(12, 24, 36) + if (complete) listOf(26) else emptyList<Int>(), consumed)
            assertEquals(if (complete) NightTerminalOutcome.STRICT else null, outcome)
        }
    }

    @Test fun samsungPreparationCannotFlushOnCancellationOrARequestWithoutAdmission() = runBlocking {
        for (requested in listOf(false, true)) {
            val request = CompletableDeferred<Unit>()
            val mayDrain = { false }
            val control = samsungPreparationControl(request, { true }, mayDrain)
            val end = CompletableDeferred<Unit>()
            val pre = async { drainSamsungPreparation(control, request, mayDrain) { end.await() } }
            if (requested) {
                request.complete(Unit)
                assertFalse(control.mayFlush())
                end.complete(Unit)
                assertEquals(NightTerminalOutcome.FAILED, pre.await())
            } else pre.cancelAndJoin()
            assertFalse(control.finishRequest.isCompleted)
        }
    }

}

