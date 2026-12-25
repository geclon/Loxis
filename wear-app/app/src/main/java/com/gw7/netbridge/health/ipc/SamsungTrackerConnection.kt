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

internal class SamsungTrackerConnection(
    private val app: Context,
    private val waitForIdle: suspend () -> Unit = { delay(15_000L) }
) {
    private val mutex = Mutex()
    private val active = mutableMapOf<String, Active>()
    private val linkMutex = Mutex()
    private val demandMutex = Mutex()
    private val demandActive = MutableStateFlow(false)
    private var sharedLink: Link? = null
    private var idleClose: Job? = null
    private val generation = java.util.concurrent.atomic.AtomicLong(0)
    private val failureScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = app.getSharedPreferences("health_sensor_policy", Context.MODE_PRIVATE)
    private val intent = Intent(SamsungTrackerBinder.ACTION).setComponent(ComponentName(SamsungTrackerBinder.PACKAGE, SamsungTrackerBinder.SERVICE))
    private data class Active(val link: Link, @Volatile var flush: CompletableDeferred<Unit>?, val ready: CompletableDeferred<Unit>, val fail: (Throwable) -> Unit)
    private class Token(val generation: Long) { @Volatile var retired = false }
    private class Link(val binder: SamsungTrackerBinder, val uid: Int, val token: Token, val close: () -> Unit) {
        var references = 0 // linkMutex; an old session can never release the replacement.
    }
    private class Discovery(val at: Long, val generation: Long, val types: Set<String>)
    fun blocked() = prefs.getBoolean("blocked", false)
    private val discoveryMutex = Mutex()
    @Volatile private var cached: Discovery? = null
    fun retry() {
        val next = generation.incrementAndGet()
        cached = null
        prefs.edit().remove("blocked").apply()
        closeInvalidated(next, disconnected())
    }

    private fun closeInvalidated(next: Long, cause: Throwable) {
        failureScope.launch(start = CoroutineStart.UNDISPATCHED) {
            linkMutex.withLock { sharedLink?.takeIf { it.token.generation < next }?.let(::closeLocked) }
            mutex.withLock { active.values.filter { it.link.token.generation < next }.forEach { it.fail(cause) } }
        }
    }

    private fun invalidate(token: Token, cause: Throwable) {
        if (token.retired || !generation.compareAndSet(token.generation, token.generation + 1)) return
        cached = null
        closeInvalidated(token.generation + 1, cause)
    }

    // Caller holds linkMutex. idempotent despite concurrent failure / release / idle expiry.
    private fun closeLocked(link: Link) {
        if (sharedLink !== link) return
        idleClose?.cancel()
        idleClose = null
        sharedLink = null
        link.token.retired = true
        runCatching { link.close() }
    }
    private fun policyError() = HealthClientException(HealthFailure.SDK_POLICY_ERROR, SAMSUNG_POLICY_GUIDANCE)
    private fun disconnected() = HealthClientException(HealthFailure.SERVICE_DISCONNECTED, "Samsung sensor service disconnected")
    private suspend fun connect(token: Token, onFailure: (Throwable) -> Unit): Link {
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
            return Link(binder, info.applicationInfo.uid, token) { runCatching { remote.unlinkToDeath(death, 0) }; app.unbindService(connection) }
        } catch (e: Throwable) { app.unbindService(connection); throw e }
    }
    private suspend fun acquire(): Link = linkMutex.withLock {
        if (blocked()) throw policyError()
        idleClose?.cancel()
        idleClose = null
        val id = generation.get()
        sharedLink?.takeIf { it.token.generation != id }?.let(::closeLocked)
        val link = sharedLink ?: run {
            val token = Token(id)
            connect(token) { invalidate(token, it) }.also { sharedLink = it }
        }
        if (generation.get() != id || blocked()) {
            closeLocked(link)
            throw if (blocked()) policyError() else disconnected()
        }
        link.references++
        link
    }
    private suspend fun release(link: Link) = linkMutex.withLock {
        link.references--
        if (sharedLink !== link || link.references != 0) return@withLock
        if (blocked() || link.token.generation != generation.get()) {
            closeLocked(link)
        } else {
            idleClose = failureScope.launch {
                waitForIdle()
                linkMutex.withLock {
                    if (sharedLink === link && link.references == 0) closeLocked(link)
                }
            }
        }
    }
    suspend fun discover(): Set<String> = withContext(Dispatchers.IO) {
        // Shared by the workspace, activity and registration. Never cache a
        // failed bind or permission decision, and invalidate on disconnect/policy/retry.
        discoveryMutex.withLock {
            if (blocked()) throw policyError()
            cached?.let {
                if (it.generation == generation.get() && android.os.SystemClock.elapsedRealtime() - it.at in 0L until 300_000L)
                    return@withLock it.types
            }
            if (app.packageManager.resolveService(intent, 0) == null) return@withLock emptySet()
            val link = acquire()
            try {
                val types = link.binder.discover()
                if (blocked()) throw policyError()
                if (generation.get() != link.token.generation) throw disconnected()
                cached = Discovery(android.os.SystemClock.elapsedRealtime(), link.token.generation, types)
                types
            } finally { withContext(NonCancellable) { release(link) } }
        }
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
        val ready = CompletableDeferred<Unit>()
        val activeSession = Active(link, null, ready) { close(it) }
        var owned = false
        try {
            mutex.withLock {
                if (tracker in active || (tracker.endsWith("ON_DEMAND") && active.keys.any { it.endsWith("ON_DEMAND") })) throw HealthClientException(HealthFailure.BUSY, "Sensor already in use")
                if (blocked()) throw policyError()
                if (link.token.generation != generation.get()) throw disconnected()
                active[tracker] = activeSession; owned = true
            }
            val listener = SamsungEventListener(tracker, link.uid, { batch ->
                if (HealthPermissions.missingFor(app, tracker).isNotEmpty()) close(HealthClientException(HealthFailure.PERMISSION_DENIED, "Sensor permission revoked"))
                else trySend(batch)
            }, { error ->
                if (error.reason == HealthFailure.SDK_POLICY_ERROR) {
                    prefs.edit().putBoolean("blocked", true).apply()
                    invalidate(link.token, error)
                }
                close(error)
            }, { activeSession.flush?.complete(Unit) })
            link.binder.create(tracker, profile, exercise)
            if (tracker.startsWith("PPG_")) link.binder.ppg(tracker)
            link.binder.register(tracker, listener)
            ready.complete(Unit)
            if (!isClosedForSend) awaitClose()
        } finally {
            withContext(NonCancellable) {
                if (owned) { runCatching { link.binder.unregister(tracker) }; mutex.withLock { active.remove(tracker) } }
                release(link)
            }
        }
    }.buffer(256, kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST).flowOn(Dispatchers.IO).onEach { if (blocked()) throw policyError() }
    suspend fun awaitRegistration(tracker: String) = withTimeout(5000) {
        var session: Active? = null
        while (session == null) { session = mutex.withLock { active[tracker] }; if (session == null) delay(20) }
        checkNotNull(session).ready.await()
    }
    suspend fun flush(tracker: String) = withContext(Dispatchers.IO) {
        require(tracker.endsWith("CONTINUOUS"))
        val pending = CompletableDeferred<Unit>()
        val session = mutex.withLock {
            active[tracker]?.takeIf { it.ready.isCompleted }?.also { it.flush = pending }
        } ?: return@withContext
        try {
            session.link.binder.flush(tracker)
            withTimeout(2000) { pending.await() }
        } finally {
            mutex.withLock { if (session.flush === pending) session.flush = null }
        }
    }
    suspend fun exerciseState(tracker: String, state: String) = withContext(Dispatchers.IO) { mutex.withLock { active[tracker]?.link?.binder ?: throw disconnected() }.exerciseState(tracker, state) }
    suspend fun exerciseData(tracker: String, cadence: FloatArray, timestamps: LongArray) = withContext(Dispatchers.IO) { mutex.withLock { active[tracker]?.link?.binder ?: throw disconnected() }.exerciseData(tracker, cadence, timestamps) }
    companion object {
        @Volatile private var instance: SamsungTrackerConnection? = null
        fun get(context: Context): SamsungTrackerConnection = instance ?: synchronized(this) { instance ?: SamsungTrackerConnection(context.applicationContext).also { instance = it } }
    }
}
