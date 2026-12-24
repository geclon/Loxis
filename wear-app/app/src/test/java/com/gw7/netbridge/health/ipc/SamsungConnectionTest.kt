package com.gw7.netbridge.health.ipc

import android.app.Application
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

    @Test fun binderDeathTerminatesTheCollectionAndReleasesOwnership() = runBlocking {
        val f = Fixture(); val tracker = HealthTrackers.HEART_RATE_CONTINUOUS
        val captured = async { failure { f.connection.batches(tracker,null,null).first() } }
        f.connection.awaitRegistration(tracker)
        f.death!!.binderDied()
        assertEquals(HealthFailure.SERVICE_DISCONNECTED,withTimeout(5000) { captured.await() })
        assertEquals(1,f.unbinds); assertNull(f.death)
    }
}
