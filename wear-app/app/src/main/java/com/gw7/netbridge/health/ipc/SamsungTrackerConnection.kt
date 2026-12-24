package com.gw7.netbridge.health.ipc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class SamsungTrackerConnection(private val app: Context) {
    private val mutex = Mutex()
    private val active = mutableMapOf<String, Active>()
    private val linkMutex = Mutex()
    private val demandMutex = Mutex()
    private val demandActive = MutableStateFlow(false)
    private var sharedLink: Link? = null
    private var references = 0
    private val failureScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = app.getSharedPreferences("health_sensor_policy", Context.MODE_PRIVATE)
    private val intent = Intent(SamsungTrackerBinder.ACTION).setComponent(ComponentName(SamsungTrackerBinder.PACKAGE, SamsungTrackerBinder.SERVICE))
    private data class Active(val binder: SamsungTrackerBinder, val flush: CompletableDeferred<Unit>, val ready: CompletableDeferred<Unit>, val fail: (Throwable) -> Unit)
    private class Link(val binder: SamsungTrackerBinder, val uid: Int, val close: () -> Unit)
    fun blocked() = prefs.getBoolean("blocked", false)
    fun retry() { prefs.edit().remove("blocked").apply() }
    private fun policyError() = HealthClientException(HealthFailure.SDK_POLICY_ERROR, SAMSUNG_POLICY_GUIDANCE)
    private fun disconnected() = HealthClientException(HealthFailure.SERVICE_DISCONNECTED, "Samsung sensor service disconnected")
    private suspend fun connect(onFailure: (Throwable) -> Unit): Link {
        val info = app.packageManager.resolveService(intent, 0)?.serviceInfo ?: throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "Samsung sensor service unavailable")
        if (info.packageName != SamsungTrackerBinder.PACKAGE || info.name != SamsungTrackerBinder.SERVICE || !info.exported) throw protocol("Unexpected Samsung service identity")
        val result = CompletableDeferred<IBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) { if (name == intent.component) result.complete(service) else result.completeExceptionally(disconnected()) }
            override fun onServiceDisconnected(name: ComponentName) { result.completeExceptionally(disconnected()); onFailure(disconnected()) }
            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
            override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
        }
        val bound = try { app.bindService(intent, connection, Context.BIND_AUTO_CREATE) } catch (_: SecurityException) { throw HealthClientException(HealthFailure.PERMISSION_DENIED,"Samsung service binding denied") }
        if (!bound) throw disconnected()
        try {
            val remote = withTimeoutOrNull(5000) { result.await() } ?: throw HealthClientException(HealthFailure.TIMEOUT, "Samsung connection timed out")
            val binder = SamsungTrackerBinder(remote, app.packageName)
            val death = IBinder.DeathRecipient { onFailure(disconnected()) }
            remote.linkToDeath(death, 0)
            return Link(binder, info.applicationInfo.uid) { runCatching { remote.unlinkToDeath(death, 0) }; app.unbindService(connection) }
        } catch (e: Throwable) { app.unbindService(connection); throw e }
    }
    private suspend fun acquire(): Link = linkMutex.withLock {
        val link = sharedLink ?: connect { failure ->
            failureScope.launch { mutex.withLock { active.values.forEach { it.fail(failure) } } }
        }.also { sharedLink = it }
        references++
        link
    }
    private suspend fun release() = linkMutex.withLock {
        references--
        if (references == 0) { sharedLink?.close(); sharedLink = null }
    }
    suspend fun discover(): Set<String> = withContext(Dispatchers.IO) {
        if (blocked()) throw policyError()
        if (app.packageManager.resolveService(intent, 0) == null) return@withContext emptySet()
        val link = acquire()
        try { link.binder.discover() } finally { withContext(NonCancellable) { release() } }
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    fun batches(tracker: String, profile: TrackerUserProfile?, exercise: String?): Flow<SensorBatch> =
        if (tracker.endsWith("ON_DEMAND")) flow {
            if (!demandMutex.tryLock()) throw HealthClientException(HealthFailure.BUSY, "Another on-demand measurement is running")
            demandActive.value = true
            try {
                withTimeout(5000) {
                    while (mutex.withLock { active.keys.any { it.endsWith("CONTINUOUS") } }) delay(20)
                }
                emitAll(registeredBatches(tracker, profile, exercise))
            } finally { demandActive.value = false; demandMutex.unlock() }
        } else if (tracker.endsWith("CONTINUOUS")) demandActive.flatMapLatest { paused ->
            if (paused) emptyFlow() else registeredBatches(tracker, profile, exercise)
        } else registeredBatches(tracker, profile, exercise)

    private fun registeredBatches(tracker: String, profile: TrackerUserProfile?, exercise: String?): Flow<SensorBatch> = callbackFlow {
        if (blocked()) throw policyError()
        if (HealthPermissions.missingFor(app, tracker).isNotEmpty()) throw HealthClientException(HealthFailure.PERMISSION_DENIED, "Sensor permission required")
        val link = acquire()
        val flush = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<Unit>()
        var owned = false
        try {
            mutex.withLock {
                if (tracker in active || (tracker.endsWith("ON_DEMAND") && active.keys.any { it.endsWith("ON_DEMAND") })) throw HealthClientException(HealthFailure.BUSY, "Sensor already in use")
                active[tracker] = Active(link.binder, flush, ready) { close(it) }; owned = true
            }
            val listener = SamsungEventListener(tracker, link.uid, { batch ->
                if (HealthPermissions.missingFor(app, tracker).isNotEmpty()) close(HealthClientException(HealthFailure.PERMISSION_DENIED, "Sensor permission revoked"))
                else if (trySend(batch).let { it.isFailure && !it.isClosed }) close(protocol("Sensor delivery overflow"))
            }, { error ->
                if (error.reason == HealthFailure.SDK_POLICY_ERROR) {
                    prefs.edit().putBoolean("blocked", true).apply()
                    failureScope.launch { mutex.withLock { active.values.forEach { it.fail(error) } } }
                }
                close(error)
            }, { flush.complete(Unit) })
            link.binder.create(tracker, profile, exercise)
            if (tracker.startsWith("PPG_")) link.binder.ppg(tracker)
            link.binder.register(tracker, listener)
            ready.complete(Unit)
            if (!isClosedForSend) awaitClose()
        } finally {
            withContext(NonCancellable) {
                if (owned) { runCatching { link.binder.unregister(tracker) }; mutex.withLock { active.remove(tracker) } }
                release()
            }
        }
    }.flowOn(Dispatchers.IO).onEach { if (blocked()) throw policyError() }
    suspend fun awaitRegistration(tracker: String) = withTimeout(5000) {
        var session: Active? = null
        while (session == null) { session = mutex.withLock { active[tracker] }; if (session == null) delay(20) }
        checkNotNull(session).ready.await()
    }
    suspend fun flush(tracker: String) = withContext(Dispatchers.IO) {
        require(tracker.endsWith("CONTINUOUS"))
        val session = mutex.withLock { active[tracker] } ?: return@withContext
        session.binder.flush(tracker)
        withTimeout(2000) { session.flush.await() }
    }
    suspend fun exerciseState(tracker: String, state: String) = withContext(Dispatchers.IO) { mutex.withLock { active[tracker]?.binder ?: throw disconnected() }.exerciseState(tracker, state) }
    suspend fun exerciseData(tracker: String, cadence: FloatArray, timestamps: LongArray) = withContext(Dispatchers.IO) { mutex.withLock { active[tracker]?.binder ?: throw disconnected() }.exerciseData(tracker, cadence, timestamps) }
    companion object {
        @Volatile private var instance: SamsungTrackerConnection? = null
        fun get(context: Context): SamsungTrackerConnection = instance ?: synchronized(this) { instance ?: SamsungTrackerConnection(context.applicationContext).also { instance = it } }
    }
}
