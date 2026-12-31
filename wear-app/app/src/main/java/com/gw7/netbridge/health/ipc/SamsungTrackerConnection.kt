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
    private val ecgMonotonic: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val ecgUtc: () -> Long = System::currentTimeMillis,
    private val ecgWait: suspend (Long) -> Unit = { delay(it) },
    private val beforeNightFlushInvocation: suspend (Boolean) -> Unit = {},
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
    private class EcgWindow(val untilElapsed: Long, val startUtc: Long) {
        val hasFreshBatch = java.util.concurrent.atomic.AtomicBoolean(false)
    }
    private data class Active(val link: Link, @Volatile var flush: CompletableDeferred<Unit>?,
        val ready: CompletableDeferred<Unit>, val nightHr: SamsungNightHrControl? = null, val fail: (Throwable) -> Unit)
    private class NightFlush(val terminal: Boolean, val distinguishable: Boolean) {
        // Set at local invocation immediately before calling Binder, under
        // the same lock that evaluates callbacks. A pending reservation alone
        // is not evidence that any flush was actually invoked.
        var invoked = false
        val sent = CompletableDeferred<Unit>()
        val ack = CompletableDeferred<Unit>()
        val acknowledged get() = sent.isCompleted && !sent.isCancelled && ack.isCompleted

        suspend fun awaitAck() {
            sent.await()
            ack.await()
        }
    }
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
    fun batches(tracker: String, profile: TrackerUserProfile?, exercise: String?, nightHr: SamsungNightHrControl? = null): Flow<SensorBatch> =
        if (nightHr != null) flow {
            require(tracker == HealthTrackers.HEART_RATE_CONTINUOUS || tracker == HealthTrackers.ACCELEROMETER_CONTINUOUS)
            coroutineScope {
                if (demandActive.value) throw HealthClientException(HealthFailure.BUSY, "Sensor already in use")
                val preemption = launch {
                    demandActive.first { it }
                    throw HealthClientException(HealthFailure.BUSY, "Night sensor preempted")
                }
                try { emitAll(registeredBatches(tracker, profile, exercise, nightHr)) }
                finally { preemption.cancel() }
            }
        } else if (tracker.endsWith("ON_DEMAND")) flow {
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

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun registeredBatches(tracker: String, profile: TrackerUserProfile?, exercise: String?,
                                  nightHr: SamsungNightHrControl? = null): Flow<SensorBatch> = callbackFlow {
        if (blocked()) throw policyError()
        if (HealthPermissions.missingFor(app, tracker).isNotEmpty()) throw HealthClientException(HealthFailure.PERMISSION_DENIED, "Sensor permission required")
        val link = acquire()
        val ready = CompletableDeferred<Unit>()
        val activeSession = Active(link, null, ready, nightHr) { close(it) }
        var owned = false
        var nightFinish: Job? = null
        val nightFlushLock = Any()
        var pendingNightFlush: NightFlush? = null // guarded by nightFlushLock
        var nightFenceObserved = false // guarded by nightFlushLock
        var issuedNightFlushes = 0 // registration-local; guarded by nightFlushLock
        val requireCompleteDelivery = tracker == HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS
        fun nightAccessChanged() = HealthClientException(HealthFailure.PERMISSION_DENIED, "Night sensor access changed")
        fun nightAccessAllowed() = link.token.generation == generation.get() && nightHr?.mayFlush() == true
        fun mayFlushNightHr() = !isClosedForSend && nightHr?.flushed?.isCompleted == false && nightAccessAllowed()

        // Caller holds nightFlushLock. The producer owns the request even if a
        // periodic waiter is cancelled. Both the Binder result and the callback
        // must succeed before another flush can use this registration.
        fun issueNightFlush(terminal: Boolean): NightFlush {
            // Samsung's AIDL callback carries no request identifier. The
            // documented SDK completion callback does not establish exactly-once
            // or ordering for this AIDL route. A terminal ACK after any prior
            // request is potentially a replay: it cannot certify strict
            // completeness, even if Binder accepted the terminal invocation.
            val flush = NightFlush(terminal, distinguishable = issuedNightFlushes == 0)
            issuedNightFlushes++
            pendingNightFlush = flush
            launch(Dispatchers.IO) {
                try {
                    beforeNightFlushInvocation(terminal)
                    val mayInvoke = synchronized(nightFlushLock) {
                        if (pendingNightFlush !== flush || isClosedForSend || nightHr?.flushed?.isCompleted != false) false
                        else {
                            if (!nightAccessAllowed()) throw nightAccessChanged()
                            flush.invoked = true
                            true
                        }
                    }
                    if (!mayInvoke) return@launch
                    // Do not hold the lock over Binder: a legitimate completion
                    // may arrive synchronously inside the transaction.
                    link.binder.flush(tracker)
                    flush.sent.complete(Unit)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    flush.sent.completeExceptionally(e)
                    close(e)
                }
            }
            return flush
        }
        // ECG only: admission and hardware lifetime belong to the producer, not to
        // a slower collector/DSP/UI. Closing retains already admitted whole packets;
        // cancelling the consumer still tears down the listener without a drain.
        val ecgWindow = if (tracker == HealthTrackers.ECG_ON_DEMAND) java.util.concurrent.atomic.AtomicReference<EcgWindow?>() else null
        var ecgStop: Job? = null
        try {
            mutex.withLock {
                if (tracker in active || (tracker.endsWith("ON_DEMAND") && active.keys.any { it.endsWith("ON_DEMAND") })) throw HealthClientException(HealthFailure.BUSY, "Sensor already in use")
                if (blocked()) throw policyError()
                if (link.token.generation != generation.get()) throw disconnected()
                active[tracker] = activeSession; owned = true
            }
            val listener = SamsungEventListener(tracker, link.uid, { batch ->
                if (HealthPermissions.missingFor(app, tracker).isNotEmpty()) close(HealthClientException(HealthFailure.PERMISSION_DENIED, "Sensor permission revoked"))
                else if (ecgWindow != null) {
                    val window = ecgWindow.get()
                    if (window == null || ecgMonotonic() >= window.untilElapsed) close()
                    else if (batch.samples.any { it.timestampMs >= window.startUtc + ECG_ACTIVE_MS }) {
                        // A callback admitted before stop cannot authorize a provider
                        // timestamp at or after the end of this registration.
                        close(protocol("ECG timing changed. Nothing was saved. Retry."))
                    } else if (batch.samples.any { it.timestampMs < window.startUtc }) {
                        // A buffered prefix can predate this registration while still
                        // looking fresh relative to a preceding, slow service bind.
                        // Never trim individual points from a packet or splice a gap.
                        if (window.hasFreshBatch.get()) close(protocol("ECG timing changed. Nothing was saved. Retry."))
                    } else {
                        window.hasFreshBatch.set(true)
                        val sent = trySend(batch)
                        if (sent.isFailure && !sent.isClosed)
                            close(protocol("ECG delivery interrupted. Nothing was saved. Retry."))
                    }
                } else if (nightHr != null) synchronized(nightFlushLock) {
                    if (!nightFenceObserved) {
                        if (!nightAccessAllowed()) close(nightAccessChanged())
                        else {
                            val sent = trySend(batch)
                            if (sent.isFailure && !sent.isClosed)
                                close(protocol("Night HR delivery interrupted"))
                        }
                    }
                } else {
                    val sent = trySend(batch)
                    if (requireCompleteDelivery && sent.isFailure && !sent.isClosed)
                        close(HealthClientException(HealthFailure.SENSOR_FAILURE, "Temperature delivery interrupted"))
                }
            }, { error ->
                if (error.reason == HealthFailure.SDK_POLICY_ERROR) {
                    prefs.edit().putBoolean("blocked", true).apply()
                    invalidate(link.token, error)
                }
                close(error)
            }, {
                if (nightHr != null) synchronized(nightFlushLock) {
                    if (!isClosedForSend && !nightHr.flushed.isCompleted) {
                        val pending = pendingNightFlush
                        if (pending == null || !pending.invoked || pending.ack.isCompleted)
                            close(protocol("Unexpected night HR flush callback"))
                        else {
                            // Only a fresh registration's single terminal
                            // request can use this untagged callback as a
                            // candidate fence. Do not discard later batches
                            // on an ambiguous repeated terminal callback.
                            if (pending.terminal && pending.distinguishable) nightFenceObserved = true
                            pending.ack.complete(Unit)
                        }
                    }
                } else activeSession.flush?.complete(Unit)
            })
            link.binder.create(tracker, profile, exercise)
            if (tracker.startsWith("PPG_")) link.binder.ppg(tracker)
            if (ecgWindow != null) {
                // Start before register(): that call itself can synchronously publish.
                val end = ecgMonotonic() + ECG_ACTIVE_MS
                ecgWindow.set(EcgWindow(end, ecgUtc()))
                ecgStop = launch {
                    val remaining = end - ecgMonotonic()
                    if (remaining > 0) ecgWait(remaining)
                    close()
                }
            }
            link.binder.register(tracker, listener)
            ready.complete(Unit)
            if (nightHr != null) {
                nightHr.flushAction.complete {
                    val periodic = synchronized(nightFlushLock) {
                        if (nightHr.finishRequest.isCompleted || !mayFlushNightHr()) null
                        else pendingNightFlush?.takeUnless { it.acknowledged } ?: issueNightFlush(terminal = false)
                    }
                    periodic?.awaitAck()
                    periodic != null && mayFlushNightHr()
                }
                nightFinish = launch {
                    nightHr.finishRequest.await()
                    val periodic = synchronized(nightFlushLock) { pendingNightFlush }
                    periodic?.awaitAck()

                    // The periodic ACK only covers the old request. Send a fresh
                    // fence after stop, within the capture owner's drain deadline.
                    val terminal = synchronized(nightFlushLock) {
                        if (mayFlushNightHr()) issueNightFlush(terminal = true) else null
                    }
                    terminal?.awaitAck()
                    synchronized(nightFlushLock) {
                        val outcome = when {
                            terminal == null || !terminal.acknowledged || !mayFlushNightHr() ->
                                NightTerminalOutcome.FAILED
                            terminal.distinguishable && nightFenceObserved -> NightTerminalOutcome.STRICT
                            !terminal.distinguishable -> NightTerminalOutcome.AMBIGUOUS_ACK
                            else -> NightTerminalOutcome.FAILED
                        }
                        // Ambiguous means Binder accepted a new invocation and
                        // a callback arrived after invocation; neither proves
                        // a terminal barrier. A close/cleanup failure is not
                        // eligible for the separate observed-prefix product.
                        if (close()) nightHr.flushed.complete(outcome)
                    }
                }
            }
            if (!isClosedForSend) awaitClose()
        } finally {
            ecgStop?.cancel()
            synchronized(nightFlushLock) {
                nightFinish?.cancel()
                nightHr?.flushed?.complete(NightTerminalOutcome.FAILED)
            }
            withContext(NonCancellable) {
                var closedNormally = false
                try {
                    if (owned) {
                        closedNormally = runCatching { link.binder.unregister(tracker) }.isSuccess
                        mutex.withLock { active.remove(tracker) }
                    }
                    release(link)
                } catch (e: Throwable) {
                    closedNormally = false
                    throw e
                } finally {
                    nightHr?.closedNormally?.complete(closedNormally)
                }
            }
        }
    }.buffer(256, if (tracker == HealthTrackers.ECG_ON_DEMAND || nightHr != null ||
                      tracker == HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS) kotlinx.coroutines.channels.BufferOverflow.SUSPEND
                  else kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST).flowOn(Dispatchers.IO).onEach { if (blocked()) throw policyError() }
    suspend fun awaitRegistration(tracker: String) = withTimeout(5000) {
        var session: Active? = null
        while (session == null) { session = mutex.withLock { active[tracker] }; if (session == null) delay(20) }
        checkNotNull(session).ready.await()
    }
    suspend fun flush(tracker: String) = withContext(Dispatchers.IO) {
        require(tracker.endsWith("CONTINUOUS"))
        val pending = CompletableDeferred<Unit>()
        val session = mutex.withLock {
            active[tracker]?.takeIf { it.ready.isCompleted }?.also {
                if (it.nightHr == null) it.flush = pending
            }
        } ?: return@withContext
        session.nightHr?.let { it.flush(); return@withContext }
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
        private const val ECG_ACTIVE_MS = 30_000L
        @Volatile private var instance: SamsungTrackerConnection? = null
        fun get(context: Context): SamsungTrackerConnection = instance ?: synchronized(this) { instance ?: SamsungTrackerConnection(context.applicationContext).also { instance = it } }
    }
}
