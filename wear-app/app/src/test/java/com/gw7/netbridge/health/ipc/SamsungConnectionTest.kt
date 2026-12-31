package com.gw7.netbridge.health.ipc

import android.app.Application
import com.samsung.android.service.health.tracking.data.ServiceValue
import com.gw7.netbridge.health.background.NightHrProfile
import com.gw7.netbridge.health.background.drainSamsungPreparation
import com.gw7.netbridge.health.background.finishMotionPreparation
import com.gw7.netbridge.health.background.samsungPreparationControl
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.Channel
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SamsungConnectionTest {
    @get:Rule val testTimeout: Timeout = Timeout.seconds(15)
    private class Fixture {
        val app: Application = RuntimeEnvironment.getApplication()
        val component = ComponentName(SamsungTrackerBinder.PACKAGE,SamsungTrackerBinder.SERVICE)
        val transactions = java.util.concurrent.CopyOnWriteArrayList<Int>()
        var policy = false
        var registered: ((IBinder) -> Unit)? = null
        var unregistered: (() -> Unit)? = null
        var flushRequested: (() -> Unit)? = null
        var mode = "connected"
        var binds = 0
        @Volatile var unbinds = 0
        var death: IBinder.DeathRecipient? = null
        val server = object : Binder() {
            init { attachInterface(null,SamsungTrackerBinder.DESCRIPTOR) }
            override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { death = recipient }
            override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean { death = null; return true }
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(SamsungTrackerBinder.DESCRIPTOR)
                transactions.add(code)
                if (code == 3) unregistered?.invoke()
                if (code == 4) flushRequested?.invoke()
                if (code == 2 && !policy && registered != null) {
                    data.readString(); data.readString()
                    registered!!.invoke(requireNotNull(data.readStrongBinder()))
                }
                if (code == 2 && policy) {
                    data.readString(); data.readString()
                    val client = data.readStrongBinder()!!
                    val callback = Parcel.obtain()
                    val cbReply = Parcel.obtain()
                    try {
                        callback.writeInterfaceToken(SamsungEventListener.DESCRIPTOR); callback.writeInt(1)
                        callback.setDataPosition(0)
                        val handled = client.transact(2,callback,cbReply,0)
                        check(handled) { "Callback transact returned false for ${client.javaClass.name}" }
                        cbReply.setDataPosition(0)
                        cbReply.readException()
                    } finally { cbReply.recycle(); callback.recycle() }
                }
                reply?.writeNoException()
                if (code == 5) reply?.writeStringList(listOf(HealthTrackers.HEART_RATE_CONTINUOUS,HealthTrackers.SPO2_ON_DEMAND))
                return true
            }
        }
        val context = object : ContextWrapper(app) {
            override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
                binds++
                when (mode) {
                    "connected" -> conn.onServiceConnected(component,server)
                    "null" -> conn.onNullBinding(component)
                    "timeout" -> Unit
                }
                return true
            }
            override fun unbindService(conn: ServiceConnection) { unbinds++ }
        }
        init {
            val pm = shadowOf(app.packageManager)
            val info = pm.addServiceIfNotPresent(component)
            info.exported = true
            info.applicationInfo = ApplicationInfo(app.applicationInfo).apply { packageName = component.packageName; uid = Binder.getCallingUid() }
            pm.addOrUpdateService(info)
            pm.addIntentFilterForService(component, IntentFilter(SamsungTrackerBinder.ACTION))
            val resolvedUid = app.packageManager.resolveService(Intent(SamsungTrackerBinder.ACTION).setComponent(component), 0)!!.serviceInfo.applicationInfo.uid
            ShadowBinder.setCallingUid(resolvedUid)
            shadowOf(app).grantPermissions(android.Manifest.permission.BODY_SENSORS)
        }
        val connection = SamsungTrackerConnection(context)
    }
    private suspend fun failure(action: suspend () -> Unit): HealthFailure {
        val caught = runCatching { action() }.exceptionOrNull()
        val error = caught as? HealthClientException ?: error("Expected health failure, got: $caught")
        return error.reason
    }
    @Test fun discoveryCoalescesAndExplicitRetryRefreshes() = runBlocking {
        val f = Fixture()
        val first = async { f.connection.discover() }
        assertEquals(f.connection.discover(), first.await())
        assertEquals(listOf(5), f.transactions)
        assertEquals(1, f.binds); assertEquals(0, f.unbinds)
        f.connection.retry()
        assertTrue(f.connection.discover().isNotEmpty())
        assertEquals(listOf(5,5), f.transactions)
        assertEquals(2, f.binds); assertEquals(1, f.unbinds)
        f.connection.retry()
    }

    @Test fun unsupportedServiceReturnsNoCapabilities() = runBlocking {
        assertTrue(SamsungTrackerConnection(RuntimeEnvironment.getApplication()).discover().isEmpty())
    }
    @Test fun policyRejectionReleasesListenerAndDoesNotRetry() = runBlocking {
        val f = Fixture(); f.policy = true
        assertEquals(HealthFailure.SDK_POLICY_ERROR,failure { f.connection.batches(HealthTrackers.SPO2_ON_DEMAND,null,null).first() })
        assertTrue(f.connection.blocked())
        assertEquals(listOf(1,2,3),f.transactions)
        assertEquals(HealthFailure.SDK_POLICY_ERROR,failure { f.connection.batches(HealthTrackers.SPO2_ON_DEMAND,null,null).first() })
        assertEquals(listOf(1,2,3),f.transactions)
        assertEquals(1,f.binds); assertEquals(1,f.unbinds)
        f.connection.retry(); assertFalse(f.connection.blocked())
    }
    @Test fun nullBindingAndTimeoutUnbindWithoutRegistration() = runBlocking {
        val f = Fixture(); f.mode = "null"
        assertEquals(HealthFailure.SERVICE_DISCONNECTED,failure { f.connection.discover() })
        assertEquals(1,f.unbinds)
        f.mode = "timeout"
        assertEquals(HealthFailure.TIMEOUT,failure { f.connection.discover() })
        assertEquals(2,f.unbinds); assertTrue(f.transactions.isEmpty())
    }
    @Test fun cancellationAndConcurrentOwnershipReleaseTheSharedLink() = runBlocking {
        val f = Fixture(); val tracker = HealthTrackers.HEART_RATE_CONTINUOUS
        val capture = launch { f.connection.batches(tracker,null,null).collect() }
        try {
            f.connection.awaitRegistration(tracker)
            assertEquals(HealthFailure.BUSY,failure { f.connection.batches(tracker,null,null).first() })
            assertEquals(1,f.binds); assertEquals(0,f.unbinds)
        } finally { capture.cancelAndJoin() }
        assertEquals(listOf(1,2,3),f.transactions)
        assertEquals(0,f.unbinds)
        f.connection.retry()
        assertEquals(1,f.unbinds); assertNull(f.death)
    }

    @Test fun discoveryAndCaptureShareLinkThenIdleUnbinds() = runBlocking {
        val f = Fixture()
        val timeout = CompletableDeferred<Unit>()
        val conn = SamsungTrackerConnection(f.context) { timeout.await() }
        val type = HealthTrackers.HEART_RATE_CONTINUOUS
        assertTrue(type in conn.discover())
        val job = launch { conn.batches(type, null, null).collect() }
        try {
            conn.awaitRegistration(type)
            timeout.complete(Unit) // Even an expiring discovery lease cannot close an active capture.
            assertEquals(1, f.binds); assertEquals(0, f.unbinds)
        } finally { job.cancelAndJoin() }
        withTimeout(3000) { while (f.unbinds == 0) delay(10) }
        assertEquals(1, f.unbinds)
        assertTrue(type in conn.discover())
        assertEquals(1, f.binds) // Discovery survives normal idle unbind.
    }

    @Test fun capabilitySnapshotKeepsDiscoveryFailureDistinctFromMissingTrackers() = runBlocking {
        val f = Fixture()
        val client = HealthPlatformClient(PublicSensorClient(f.context), f.connection)
        f.mode = "null"
        val failed = client.capabilities()
        assertTrue(failed.samsung.isEmpty())
        assertEquals(HealthFailure.SERVICE_DISCONNECTED, failed.samsungDiscoveryFailure)
        assertEquals(HealthFailure.SERVICE_DISCONNECTED, failure {
            client.batchesResolved(failed, HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS).first()
        })

        f.mode = "connected"
        val available = client.capabilities()
        assertNull(available.samsungDiscoveryFailure)
        assertTrue(HealthTrackers.HEART_RATE_CONTINUOUS in available.samsung)
        assertEquals(HealthFailure.SENSOR_UNAVAILABLE, failure {
            client.batchesResolved(available, HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS).first()
        })
        f.connection.retry()
    }

    private fun callback(listener: IBinder, code: Int, write: Parcel.() -> Unit = {}) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SamsungEventListener.DESCRIPTOR)
            data.write()
            data.setDataPosition(0)
            assertTrue(listener.transact(code, data, reply, 0))
            reply.setDataPosition(0)
            reply.readException()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun sendSample(listener: IBinder, timestamp: Long, values: List<ServiceValue>) =
        callback(listener, 1) {
            writeInt(1)
            writeInt(1)
            writeLong(timestamp)
            writeList(values)
        }

    private fun sendNightHeart(listener: IBinder, timestamp: Long) = sendSample(listener, timestamp,
        listOf(70, 0, 1, 1, 900, 0).map { ServiceValue(it) })

    @Test fun preparationKeepsSamsungMotionAcrossBatchesAndFlushesOnlyAtHandoff() = runBlocking {
        val f = Fixture()
        shadowOf(f.app).grantPermissions(android.Manifest.permission.ACTIVITY_RECOGNITION)
        val listener = CompletableDeferred<IBinder>()
        val request = CompletableDeferred<Unit>()
        val samples = Channel<Long>(Channel.UNLIMITED)
        val night = java.util.concurrent.atomic.AtomicBoolean(false)
        val control = samsungPreparationControl(request, { true }, night::get)
        f.registered = { listener.complete(it) }
        val collector = async {
            drainSamsungPreparation(control, request, night::get) {
                f.connection.batches(HealthTrackers.ACCELEROMETER_CONTINUOUS, null, null, control).collect {
                    for (sample in it.samples) samples.send(sample.timestampMs)
                }
            }
        }
        try {
            withTimeout(4_000L) {
                val target = listener.await()
                val axes = listOf(4096, 0, -10).map { ServiceValue(it) }
                for (at in listOf(12_000L, 24_000L, 36_000L)) {
                    sendSample(target, at, axes)
                    assertEquals(at, samples.receive())
                    assertFalse(control.finishRequest.isCompleted)
                    assertEquals(listOf(1, 2), f.transactions)
                }
                f.flushRequested = {
                    sendSample(target, 37_000L, axes)
                    callback(target, 3)
                }
                night.set(true)
                assertTrue(finishMotionPreparation(collector, request, night::get))
                assertEquals(NightTerminalOutcome.STRICT, collector.await())
                assertEquals(37_000L, samples.receive())
                assertEquals(listOf(1, 2, 4, 3), f.transactions)
            }
        } finally {
            collector.cancelAndJoin()
            f.connection.retry()
        }
    }

    @Test fun cancelledPeriodicWaiterCannotSupplyTheTerminalFence() = runBlocking {
        val f = Fixture()
        val tracker = HealthTrackers.HEART_RATE_CONTINUOUS
        val control = SamsungNightHrControl()
        val listener = CompletableDeferred<IBinder>()
        val flushes = Channel<Unit>(Channel.UNLIMITED)
        val reading = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val received = mutableListOf<Long>()
        f.registered = { listener.complete(it) }
        f.flushRequested = { flushes.trySend(Unit).getOrThrow() }
        val collector = launch {
            f.connection.batches(tracker, null, null, control).collect { batch ->
                received += batch.samples.single().timestampMs
                if (received.size == 1) {
                    reading.complete(Unit)
                    resume.await()
                }
            }
        }
        try {
            withTimeout(4_000) {
                val target = listener.await()
                sendNightHeart(target, 1000)
                reading.await()
                val periodic = launch { control.flush() }
                flushes.receive()
                periodic.cancelAndJoin()

                val stop = async(start = CoroutineStart.UNDISPATCHED) { control.finish() }
                assertNull(withTimeoutOrNull(100) { flushes.receive() })
                callback(target, 3) // F1 arrived after its waiter was cancelled.
                flushes.receive() // A genuinely distinct terminal F2 is now in flight.
                assertFalse(stop.isCompleted)
                sendNightHeart(target, 2000) // F1 did not drain this tail.
                callback(target, 3)
                // With no request ID, this callback after F1 may be a replay.
                // Neither a successful Binder return nor local order proves F2.
                assertEquals(NightTerminalOutcome.AMBIGUOUS_ACK, stop.await())
                sendNightHeart(target, 3000) // Events after normal close are excluded.
                assertFalse(collector.isCompleted)
                resume.complete(Unit)
                collector.join()
                assertEquals(listOf(1000L, 2000L), received)
                assertEquals(listOf(1, 2, 4, 4, 3), f.transactions)
            }
        } finally {
            resume.complete(Unit)
            collector.cancelAndJoin()
            f.connection.retry()
        }
    }

    @Test fun freshTerminalAcceptsLegitimateSynchronousAckButNeverAReservedRequestAck() = runBlocking {
        for (early in listOf(true,false)) {
            val f = Fixture()
            val listener = CompletableDeferred<IBinder>()
            val beforeInvoke = CompletableDeferred<Unit>()
            val permitInvoke = CompletableDeferred<Unit>()
            val control = SamsungNightHrControl()
            f.registered = { listener.complete(it) }
            val connection = SamsungTrackerConnection(f.context, beforeNightFlushInvocation = {
                if (early) {
                    beforeInvoke.complete(Unit)
                    permitInvoke.await()
                }
            })
            val collector = async {
                runCatching { connection.batches(HealthTrackers.HEART_RATE_CONTINUOUS, null, null, control).collect() }
            }
            try {
                withTimeout(4_000) {
                    val target = listener.await()
                    f.flushRequested = { callback(target, 3) }
                    val finish = async { control.finish() }
                    if (early) {
                        beforeInvoke.await()
                        callback(target,3) // Reservation exists but Binder has not been invoked.
                        permitInvoke.complete(Unit)
                        assertEquals(NightTerminalOutcome.FAILED, finish.await())
                        assertTrue(collector.await().isFailure)
                        assertEquals(0, f.transactions.count { it == 4 })
                    } else {
                        assertEquals(NightTerminalOutcome.STRICT, finish.await()) // ACK was delivered inside the Binder transaction.
                        assertTrue(collector.await().isSuccess)
                        assertEquals(1, f.transactions.count { it == 4 })
                    }
                }
            } finally {
                permitInvoke.complete(Unit)
                collector.cancelAndJoin()
                connection.retry()
            }
        }
    }

    @Test fun replayedPeriodicAckBeforeTerminalBinderInvocationCannotCertifyDrain() = runBlocking {
        val f = Fixture()
        val listener = CompletableDeferred<IBinder>()
        val terminalReserved = CompletableDeferred<Unit>()
        val permitTerminal = CompletableDeferred<Unit>()
        val firstInvoked = CompletableDeferred<Unit>()
        val control = SamsungNightHrControl()
        f.registered = { listener.complete(it) }
        f.flushRequested = { firstInvoked.complete(Unit) }
        val connection = SamsungTrackerConnection(f.context, beforeNightFlushInvocation = { terminal ->
            if (terminal) { terminalReserved.complete(Unit); permitTerminal.await() }
        })
        val collector = async {
            runCatching { connection.batches(HealthTrackers.HEART_RATE_CONTINUOUS, null, null, control).collect() }
        }
        try {
            withTimeout(4_000) {
                val target = listener.await()
                val periodic = async { control.flush() }
                firstInvoked.await()
                callback(target,3)
                assertTrue(periodic.await())
                val stop = async { control.finish() }
                terminalReserved.await()
                callback(target,3) // Replayed F1, before F2 invocation.
                permitTerminal.complete(Unit)
                assertEquals(NightTerminalOutcome.FAILED, stop.await())
                assertTrue(collector.await().isFailure)
                assertEquals(1, f.transactions.count { it == 4 })
            }
        } finally {
            permitTerminal.complete(Unit)
            collector.cancelAndJoin()
            connection.retry()
        }
    }

    @Test fun missingPeriodicOrTerminalAckCannotCertifyAStoppedRegistration() = runBlocking {
        val tracker = HealthTrackers.HEART_RATE_CONTINUOUS
        for (ackPeriodic in listOf(false, true)) {
            val f = Fixture()
            val listener = CompletableDeferred<IBinder>()
            val flushes = Channel<Unit>(Channel.UNLIMITED)
            val control = SamsungNightHrControl()
            f.registered = { listener.complete(it) }
            f.flushRequested = { flushes.trySend(Unit).getOrThrow() }
            val collector = launch { f.connection.batches(tracker, null, null, control).collect() }
            try {
                withTimeout(4_000) {
                    val target = listener.await()
                    val periodic = launch { control.flush() }
                    flushes.receive()
                    periodic.cancelAndJoin()
                    val stop = async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeoutOrNull(300) { control.finish() }
                    }
                    if (ackPeriodic) {
                        callback(target, 3)
                        flushes.receive()
                    }

                    assertNull(stop.await())
                    callback(target, 3) // Too late to certify the timed-out stop.
                    assertEquals(NightTerminalOutcome.FAILED, control.flushed.await())
                    collector.cancelAndJoin()
                    assertEquals(if (ackPeriodic) listOf(1, 2, 4, 4, 3) else listOf(1, 2, 4, 3), f.transactions)
                }
            } finally {
                collector.cancelAndJoin()
                f.connection.retry()
            }
        }
    }

    @Test fun nightHrProfilesDistinguishPeriodicAndTerminalFlushAcks() = runBlocking {
        for (profile in listOf(NightHrProfile.A0, NightHrProfile.B3)) {
            val f = Fixture()
            val listener = CompletableDeferred<IBinder>()
            val control = SamsungNightHrControl()
            f.registered = { listener.complete(it) }
            val collector = launch {
                f.connection.batches(HealthTrackers.HEART_RATE_CONTINUOUS, null, null, control).collect()
            }
            try {
                withTimeout(4_000) {
                    val target = listener.await()
                    f.flushRequested = { callback(target, 3) }
                    if (profile.flushMs != null) assertTrue(control.flush())
                    val expected = if (profile == NightHrProfile.A0) {
                        NightTerminalOutcome.AMBIGUOUS_ACK
                    } else {
                        NightTerminalOutcome.STRICT
                    }
                    assertEquals(expected, control.finish())
                    assertEquals(if (profile == NightHrProfile.A0) 2 else 1, f.transactions.count { it == 4 })
                }
            } finally {
                collector.cancelAndJoin()
                f.connection.retry()
            }
        }
    }

    @Test fun continuousTemperatureOverflowFailsInsteadOfDroppingTheOldestBatch() = runBlocking {
        val f = Fixture()
        val listener = CompletableDeferred<IBinder>()
        val reading = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val tracker = HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS
        f.registered = { listener.complete(it) }
        val collector = async {
            failure {
                f.connection.batches(tracker, null, null).collect {
                    reading.complete(Unit)
                    resume.await()
                }
            }
        }
        try {
            withTimeout(4_000) {
                val target = listener.await()
                val values = listOf(ServiceValue(-1, 33f), ServiceValue(-1, 24f), ServiceValue(0))
                sendSample(target, 1000, values)
                reading.await()
                repeat(512) { sendSample(target, 1001L + it, values) }
                resume.complete(Unit)
                assertEquals(HealthFailure.SENSOR_FAILURE, collector.await())
                assertEquals(listOf(1, 2, 3), f.transactions)
            }
        } finally {
            resume.complete(Unit)
            collector.cancelAndJoin()
            f.connection.retry()
        }
    }

    /** Synthetic typed packet for the fake service only. It has no relation to a person's ECG. */
    private fun sendEcg(listener: IBinder, measuredAt: Long, seq: Int) {
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SamsungEventListener.DESCRIPTOR)
            data.writeInt(5)
            repeat(5) { i ->
                data.writeInt(1); data.writeLong(measuredAt)
                data.writeList(listOf(
                    ServiceValue(-999, .1f),
                    ServiceValue(-1),
                    ServiceValue(if (i == 0) 0 else -1),
                    ServiceValue(if (i == 0) seq else -1)))
            }
            data.setDataPosition(0); assertTrue(listener.transact(1, data, reply, 0))
            reply.setDataPosition(0); reply.readException()
        } finally { reply.recycle(); data.recycle() }
    }

    @Test fun ecgCutoffUnregistersOnceWhileConsumerIsPausedAndOnlyAdmittedBatchesDrain() = runBlocking {
        val f = Fixture()
        val clock = AtomicLong(350L)
        val listener = CompletableDeferred<IBinder>()
        val stopped = CompletableDeferred<Unit>()
        val timerArmed = CompletableDeferred<Unit>()
        val fireTimer = Channel<Unit>(1)
        val firstRead = CompletableDeferred<Unit>()
        val resumeReader = CompletableDeferred<Unit>()
        val received = mutableListOf<Long>()
        f.registered = { listener.complete(it) }
        f.unregistered = { stopped.complete(Unit) }
        val conn = SamsungTrackerConnection(f.context, ecgMonotonic = clock::get, ecgUtc = { 10_000L + clock.get() - 350L }, ecgWait = {
            timerArmed.complete(Unit); fireTimer.receive()
        })
        val job = launch {
            conn.batches(HealthTrackers.ECG_ON_DEMAND, null, null).collect { batch ->
                received += batch.samples.first().timestampMs
                if (received.size == 1) { firstRead.complete(Unit); resumeReader.await() }
            }
        }
        try {
            val target = listener.await()
            timerArmed.await()
            sendEcg(target, 9_980L, 255) // buffered by the mock service before registration, never eligible
            sendEcg(target, 10_000L, 0)
            firstRead.await()
            clock.set(30_349L) // last admissible millisecond relative to registration
            sendEcg(target, 39_980L, 1)
            clock.set(30_350L) // deadline wins even if a callback is scheduled before the timer
            sendEcg(target, 40_000L, 2)
            fireTimer.trySend(Unit)
            withTimeout(4_000L) { stopped.await() }
            assertEquals(listOf(1, 2, 3), f.transactions)
            clock.incrementAndGet()
            resumeReader.complete(Unit)
            withTimeout(4_000L) { job.join() }
            assertEquals(listOf(10_000L, 39_980L), received)
            assertEquals(listOf(1, 2, 3), f.transactions)
        } finally {
            resumeReader.complete(Unit); job.cancelAndJoin(); conn.retry()
        }
    }

    @Test fun silentEcgHasOneBoundedRegistrationAndNeverPublishesAResult() = runBlocking {
        val f = Fixture()
        val clock = AtomicLong(900L)
        val armed = CompletableDeferred<Unit>()
        val fire = Channel<Unit>(1)
        val stopped = CompletableDeferred<Unit>()
        f.unregistered = { stopped.complete(Unit) }
        val conn = SamsungTrackerConnection(f.context, ecgMonotonic = clock::get, ecgWait = {
            armed.complete(Unit); fire.receive()
        })
        val job = launch {
            conn.batches(HealthTrackers.ECG_ON_DEMAND, null, null).collect { fail("Quiet tracker emitted a batch") }
        }
        try {
            conn.awaitRegistration(HealthTrackers.ECG_ON_DEMAND)
            armed.await()
            clock.addAndGet(30_000L); fire.send(Unit)
            withTimeout(4_000L) { stopped.await(); job.join() }
            assertEquals(listOf(1, 2, 3), f.transactions)
        } finally { job.cancelAndJoin(); conn.retry() }
    }

    @Test fun binderDeathTerminatesTheCollectionAndReleasesOwnership() = runBlocking {
        val f = Fixture(); val tracker = HealthTrackers.HEART_RATE_CONTINUOUS
        val captured = async { failure { f.connection.batches(tracker,null,null).first() } }
        f.connection.awaitRegistration(tracker)
        f.death!!.binderDied()
        assertEquals(HealthFailure.SERVICE_DISCONNECTED,withTimeout(5000) { captured.await() })
        assertEquals(1,f.unbinds); assertNull(f.death)
    }

    @Test fun accelerometerParcelAcceptsNativeBatchBeyond4096AndKeepsExactAxisLayout() {
        val data = Parcel.obtain()
        try {
            val accel = HealthTrackers.ACCELEROMETER_CONTINUOUS
            val axes = listOf(ServiceValue(4096), ServiceValue(0), ServiceValue(-10))
            data.writeInt(4097)
            repeat(4097) {
                data.writeInt(1)
                data.writeLong(it * 40L)
                data.writeList(axes)
            }
            data.setDataPosition(0)
            val batch = SamsungEventListener.decode(data, accel)
            assertEquals(4097, batch.samples.size)
            assertEquals(listOf(4096, 0, -10), batch.samples.last().values.map { it.intValue })
            data.writeInt(0)
            data.setDataPosition(0)
            assertThrows(IllegalStateException::class.java) { SamsungEventListener.decode(data, accel) }
            data.setDataPosition(0)
            assertThrows(IllegalStateException::class.java) {
                SamsungEventListener.decode(data, HealthTrackers.HEART_RATE_CONTINUOUS)
            }
        } finally { data.recycle() }
    }

}
