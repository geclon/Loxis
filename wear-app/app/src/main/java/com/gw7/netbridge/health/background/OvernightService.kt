package com.gw7.netbridge.health.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.gw7.netbridge.R
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.sync.HealthWatchSync
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import com.gw7.netbridge.health.ipc.*
import android.content.BroadcastReceiver
import android.content.IntentFilter
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.measure.SamsungMeasurements

/** One transition only. A normal provider close drains the queued real events;
 * timeout/unsupported retains only events already consumed. Always release the
 * old registration before the active one begins. Returning true means eligible
 * to continue, not that a flush or all sensor data was verified. */
internal suspend fun finishMotionPreparation(
    job: Job, request: CompletableDeferred<Unit>?, allowed: () -> Boolean, timeoutMs: Long = 2_000L
): Boolean {
    require(timeoutMs in 1..2_000L)
    try {
        if (!allowed()) return false
        if (job.isActive && request != null) {
            request.complete(Unit)
            withTimeoutOrNull(timeoutMs) { job.join() }
        }
    } finally {
        withContext(NonCancellable) { job.cancelAndJoin() }
    }
    return allowed()
}

internal fun samsungPreparationControl(
    request: CompletableDeferred<Unit>, mayPrepare: () -> Boolean, mayDrain: () -> Boolean,
): SamsungNightHrControl = SamsungNightHrControl {
    if (request.isCompleted) mayDrain() else mayPrepare()
}

internal suspend fun drainSamsungPreparation(
    control: SamsungNightHrControl, request: CompletableDeferred<Unit>, mayDrain: () -> Boolean,
    collect: suspend () -> Unit,
): NightTerminalOutcome? = coroutineScope {
    val finish = async {
        request.await()
        if (mayDrain()) control.finish() else NightTerminalOutcome.FAILED
    }
    try {
        collect()
        if (request.isCompleted) finish.await() else null
    } finally { finish.cancel() }
}

/** The PRE sensor owner is bounded by lifecycle/consent, not by callbacks.
 * No alarm or wake lock is used. Its children are joined before another
 * registration is eligible or a normal drain completes. */
internal suspend fun guardedPreparation(
    manual: StateFlow<Boolean>, revision: StateFlow<Long>, expectedRevision: Long,
    allowed: suspend () -> Boolean, checkDelay: () -> Long,
    onInvalid: () -> Unit, fastAllowed: (() -> Boolean)? = null,
    fastCheckDelayMs: Long = 5_000L, collect: suspend () -> Unit
) = coroutineScope {
    require(fastCheckDelayMs in 1L..5_000L)
    fun validSignals() = !manual.value && revision.value == expectedRevision && fastAllowed?.invoke() != false
    if (!validSignals() || !allowed()) {
        onInvalid()
        return@coroutineScope
    }
    val owner = currentCoroutineContext().job
    val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            onInvalid()
            owner.cancel(CancellationException("Sleep preparation no longer allowed"))
        }
    }
    val signalGuard = launch(start = CoroutineStart.UNDISPATCHED) {
        combine(manual, revision) { busy, version -> busy || version != expectedRevision }.first { it }
        stop()
    }
    val timedGuard = launch {
        while (true) {
            delay(checkDelay().coerceIn(1L, 30_000L))
            if (!validSignals() || !allowed()) { stop(); break }
        }
    }
    // Cheap permission/power/ownership rechecks every 5s when the
    // process can actually run, independently of the slower SQL/window check.
    // Coroutine delay does not wake a suspended AP or promise wall-time teardown.
    val fastGuard = fastAllowed?.let {
        launch {
            while (true) {
                delay(fastCheckDelayMs)
                if (!validSignals()) { stop(); break }
            }
        }
    }
    try {
        currentCoroutineContext().ensureActive()
        if (!validSignals()) stop() else collect()
    } finally {
        signalGuard.cancel()
        timedGuard.cancel()
        fastGuard?.cancel()
    }
}

/** No polling or wake lock: wait for the first confirmed contact of this
 * session, or for consent/manual invalidation, while HR/ACC run independently. */
internal suspend fun awaitTemperatureContact(
    epochs: StateFlow<Long>, consent: StateFlow<Long>, expectedConsent: Long,
    manual: StateFlow<Boolean>, validContact: (Long) -> Boolean
): Long? {
    while (true) {
        val candidate = combine(epochs, consent, manual) { epoch, revision, busy ->
            Triple(epoch, revision, busy)
        }.first { (epoch, revision, busy) -> busy || revision != expectedConsent || validContact(epoch) }
        if (candidate.third || candidate.second != expectedConsent ||
            manual.value || consent.value != expectedConsent) return null
        if (validContact(candidate.first)) return candidate.first
        // Contact changed before we acquired the lease: suspend for a new
        // valid event rather than permanently losing temperature for this night.
    }
}

internal fun ignoreImplicitNightDowngrade(active: Boolean, requestedNight: Boolean,
                                          explicitBed: Boolean, explicitStop: Boolean): Boolean =
    active && !requestedNight && !explicitBed && !explicitStop

/** Both UI commands may carry their direct click timestamp. A notification
 * PendingIntent has no click-time extra, so the observed action receipt is
 * the boundary; an older stamped command is rejected, never backdated. */
private const val EXTRA_ACTION_ELAPSED = "loxis.health.actionElapsedNanos"
private const val EXTRA_ACTION_UTC = "loxis.health.actionUtcMs"
private const val EXTRA_ACTION_REVISION = "loxis.health.actionConsentRevision"
private const val EXTRA_WAKE_SESSION = "loxis.health.wakeSession"

private fun Intent.stampBoundary(boundary: ExplicitSleepBoundary): Intent =
    putExtra(EXTRA_ACTION_ELAPSED, boundary.elapsedNanos)
        .putExtra(EXTRA_ACTION_UTC, boundary.utcMs)
        .putExtra(EXTRA_ACTION_REVISION, HealthBackground.consentRevision.value)

private fun Intent.acceptedBoundary(receipt: ExplicitSleepBoundary): ExplicitSleepBoundary? {
    val stamped = hasExtra(EXTRA_ACTION_ELAPSED) || hasExtra(EXTRA_ACTION_UTC) || hasExtra(EXTRA_ACTION_REVISION)
    if (!stamped) return receipt
    if (!hasExtra(EXTRA_ACTION_ELAPSED) || !hasExtra(EXTRA_ACTION_UTC) ||
        getLongExtra(EXTRA_ACTION_REVISION, -1L) != HealthBackground.consentRevision.value) return null
    return acceptedExplicitBoundary(ExplicitSleepBoundary(
        getLongExtra(EXTRA_ACTION_ELAPSED, -1L), getLongExtra(EXTRA_ACTION_UTC, -1L)), receipt)
}

/** Corroborated automatic wake detector. Enforces >= 60 epochs (30 min) minimum,
 * distinct unlocked screen-on sessions, safe midnight step re-baselining, and
 * rejects isolated motion or locked 20s notification glances. */
internal class WakeDetector(
    private val minEpochs: Int = 60,
    private val screenHoldMs: Long = 20_000L,
    private val windowMs: Long = 180_000L,
    private val stepDeltaThreshold: Int = 15,
    private val highMotionThreshold: Double = 0.25,
    private val highMotionEpochsRequired: Int = 3,
) {
    private var capturedEpochs = 0
    private var baselineSteps: Int? = null
    private var baselineDay: java.time.LocalDate? = null
    private var evidenceIdentity: StepIdentity? = null
    private val baselineEvidence = mutableMapOf<StepWakeScale, StepWakeObservation>()
    private val lastStepEvidence = mutableMapOf<StepWakeScale, StepWakeObservation>()
    private var lastStepElapsed: Long? = null
    private var stepWakeFired = false
    private var providerFallback = false
    private var screenOnAt: Long? = null
    private var lastScreenOnAt: Long = -1L
    private var unlockedThisScreenOn = false
    private val unlockedSessions = ArrayDeque<Long>()
    private var highMotionStreak = 0
    private var lastMotionCount = 0
    private var lastMotionAt = -1L

    fun reset(initialSteps: Int? = null, day: java.time.LocalDate = java.time.LocalDate.now()) {
        baselineDay = day
        capturedEpochs = 0
        baselineSteps = initialSteps
        evidenceIdentity = null
        baselineEvidence.clear()
        lastStepEvidence.clear()
        lastStepElapsed = null
        stepWakeFired = false
        providerFallback = false
        screenOnAt = null
        lastScreenOnAt = -1L
        unlockedThisScreenOn = false
        unlockedSessions.clear()
        highMotionStreak = 0
        lastMotionCount = 0
        lastMotionAt = -1L
    }

    fun onScreenOn(nowElapsed: Long) {
        screenOnAt = nowElapsed
        lastScreenOnAt = nowElapsed
        unlockedThisScreenOn = false
    }

    fun onScreenOff() {
        screenOnAt = null
        unlockedThisScreenOn = false
    }

    /** Returns true when unlocked session triggers wake (>= 2 distinct unlocked sessions in 3 min,
     * sustained >= 20s unlocked hold, or >= 3 high-motion epochs corroborated by this unlock). */
    fun onUserPresent(nowElapsed: Long): Boolean {
        val started = screenOnAt ?: return false
        if (unlockedThisScreenOn) return false
        unlockedThisScreenOn = true
        unlockedSessions.addLast(nowElapsed)
        while (unlockedSessions.isNotEmpty() && nowElapsed - unlockedSessions.first() > windowMs) {
            unlockedSessions.removeFirst()
        }
        if (capturedEpochs < minEpochs) return false
        return unlockedSessions.size >= 2 ||
            (nowElapsed - started >= screenHoldMs) ||
            (highMotionStreak >= highMotionEpochsRequired && lastMotionAt >= 0 &&
                nowElapsed - lastMotionAt in 0..windowMs)
    }

    /** Called when screen stays on for screenHoldMs; wakes only if unlocked during this screen-on. */
    fun onScreenHoldElapsed(startedAt: Long): Boolean =
        capturedEpochs >= minEpochs && screenOnAt == startedAt && unlockedThisScreenOn

    /** Returns true if sustained high motion (>= 3 epochs) is corroborated by a recent screen-on. */
    fun onEpoch(count: Int, motionVariance: Double?, epochEndElapsed: Long,
                receiptElapsed: Long = epochEndElapsed): Boolean {
        // Timely motion review is independent of delayed HR finalization. Actual
        // epoch time, not callback delivery time, is the corroboration clock.
        if (count <= lastMotionCount || epochEndElapsed <= lastMotionAt ||
            epochEndElapsed > receiptElapsed) return false
        capturedEpochs = maxOf(capturedEpochs, count)
        if (count != lastMotionCount + 1) highMotionStreak = 0
        lastMotionCount = count
        lastMotionAt = epochEndElapsed
        // Missing or stale coverage breaks a consecutive run just like a quiet epoch.
        if (receiptElapsed - epochEndElapsed > windowMs || motionVariance == null ||
            !motionVariance.isFinite() || motionVariance < highMotionThreshold) {
            highMotionStreak = 0
            return false
        }
        highMotionStreak++
        if (capturedEpochs < minEpochs || highMotionStreak < highMotionEpochsRequired) return false
        return lastScreenOnAt >= 0L && epochEndElapsed - lastScreenOnAt in 0..windowMs
    }

    fun resetEvidence(initial: StepWakeEvidence?) {
        reset()
        if (initial != null) installStepBaselines(initial)
    }

    private fun installStepBaselines(evidence: StepWakeEvidence) {
        evidenceIdentity = evidence.identity
        baselineEvidence.clear()
        lastStepEvidence.clear()
        evidence.observations.forEach {
            baselineEvidence[it.scale] = it
            lastStepEvidence[it.scale] = it
        }
        lastStepElapsed = evidence.observedElapsedMs
        stepWakeFired = false
        providerFallback = false
    }

    /** Compare only observations on the same actual source and scale generation. Interleaved
     * WHS snapshots are not hardware increments, and two sources are never added together. */
    fun onStepsEvidence(current: StepWakeEvidence?, epochs: Int = capturedEpochs): StepWakeObservation? {
        capturedEpochs = maxOf(capturedEpochs, epochs)
        current ?: return null
        val previousIdentity = evidenceIdentity
        if (previousIdentity != current.identity) {
            if (previousIdentity?.access?.boot == current.identity.access.boot &&
                current.observedElapsedMs <= (lastStepElapsed ?: -1L)) return null
            installStepBaselines(current)
            return null
        }
        // If a working raw hardware scale exists, a discrepant WHS catch-up cannot
        // override it. After a prolonged absence of raw readings, re-baseline the
        // provider-only fallback once; retain raw scale continuity if it returns.
        val priorHardware = lastStepEvidence[StepWakeScale.HARDWARE]
        val preferHardware = current.observations.any { it.scale == StepWakeScale.HARDWARE } ||
            priorHardware?.let { current.observedElapsedMs - it.observedElapsedMs in 0L..windowMs } == true
        if (!preferHardware && priorHardware != null && !providerFallback) {
            listOf(StepWakeScale.WHS_DAILY,StepWakeScale.WHS_DELTA).forEach {
                baselineEvidence.remove(it)
                lastStepEvidence.remove(it)
            }
            providerFallback = true
        } else if (preferHardware) providerFallback = false
        var claim: StepWakeObservation? = null
        current.observations.forEach { observation ->
            if (observation.identity != current.identity || observation.count < 0 ||
                observation.observedElapsedMs < 0L) return@forEach
            val previous = lastStepEvidence[observation.scale]
            if (previous != null && observation.observedElapsedMs < previous.observedElapsedMs) return@forEach
            val base = baselineEvidence[observation.scale]
            if (base == null || base.scaleGeneration != observation.scaleGeneration ||
                observation.count < base.count) {
                // A correction/re-anchor on this scale establishes a new baseline only.
                baselineEvidence[observation.scale] = observation
                lastStepEvidence[observation.scale] = observation
                return@forEach
            }
            if (previous != null && observation.observedElapsedMs <= previous.observedElapsedMs) return@forEach
            lastStepEvidence[observation.scale] = observation
            if (!stepWakeFired && claim == null && capturedEpochs >= minEpochs &&
                (!preferHardware || observation.scale == StepWakeScale.HARDWARE) &&
                observation.count - base.count >= stepDeltaThreshold) claim = observation
        }
        lastStepElapsed = maxOf(lastStepElapsed ?: -1L,current.observedElapsedMs)
        if (claim != null) stepWakeFired = true
        return claim
    }

    fun rejectStepWake(identity: StepIdentity) {
        if (evidenceIdentity == identity) stepWakeFired = false
    }

    /** Midnight-safe step check: re-baselines lazily if baseline is null or counter decreased. */
    fun onSteps(currentSteps: Int?, epochs: Int = capturedEpochs,
                day: java.time.LocalDate = java.time.LocalDate.now()): Boolean {
        capturedEpochs = maxOf(capturedEpochs, epochs)
        val current = currentSteps ?: return false
        val base = baselineSteps
        if (base == null || current < base || day != baselineDay) {
            baselineDay = day
            baselineSteps = current
            return false
        }
        return capturedEpochs >= minEpochs && (current - base) >= stepDeltaThreshold
    }
}

// Motion FIFO, screen and unlock events all share one service-scoped, cancellable check.
// A slow Health Services call must never delay the epoch writer or the stop barrier.
internal class StepWakeRequests(private val scope: CoroutineScope, private val clock: () -> Long,
                                private val read: suspend (Int) -> Unit) {
    private var running: Job? = null
    private var last: Long? = null
    @Synchronized fun request(epochs: Int) {
        val now = clock()
        if (running?.isCompleted == false || last?.let { now - it in 0 until 30_000L } == true) return
        last = now
        running = scope.launch(Dispatchers.IO) { read(epochs) }
    }
    @Synchronized fun cancel() {
        running?.cancel()
        last = null
    }
}

/** User-visible bounded capture. Sensor flows (and hence listeners) are cancelled between cycles.
 * Health Services does the idle sleep detection; no always-on movement polling. */
class OvernightService : Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var runner:Job?=null
    private val daytimePaused = MutableStateFlow(false)
    @Volatile private var wakeFence: PendingPreWake.Token? = null
    @Volatile private var reevaluateAfterStop = false
    @Volatile private var v2Registration: V2Registration? = null

    private fun fenceWake(bounds: ManualNightBounds, at: Long): PendingPreWake.Token =
        PendingPreWake.armProvisional(this, at, bounds.id, bounds.observedSleepSince ?: bounds.accepted?.utcMs)
            .also { wakeFence = it }
    @Volatile private var stopping=false
    private var gracefulStopJob: Job? = null
    @Volatile private var userOrPowerStop=false
    @Volatile private var lowBatteryStop=false
    @Volatile private var manualWake=false
    @Volatile private var manualBounds: ManualNightBounds? = null
    @Volatile private var autoWakeAt: Long? = null
    private val autoWakeTriggered get() = autoWakeAt != null
    @Volatile private var preJob: Job? = null
    @Volatile private var preDrainRequest: CompletableDeferred<Unit>? = null
    // Contact unregister clears WristContact.onBody. A definite off-wrist
    // observation must survive that reset during this transition.
    @Volatile private var transitionContactLost = false
    private val leadIn = MotionHistory()
    private val temperatureLock = Any()
    private var activeTemperature: NightTemperatureProvider? = null
    private var activeTemperatureJob: Job? = null
    private var temperatureSession: Any? = null
    private var temperatureMayStart = false

    private fun invalidateTemperatureContact() = synchronized(temperatureLock) {
        activeTemperature?.invalidateContact()
        activeTemperatureJob?.cancel()
    }
    @Volatile private var earlyStart = false
    @Volatile private var quietStart = false
    private val wrist: WristContact = WristContact(this) {
        // Unknown contact cannot authorize temperature either. The active
        // sleep collector retains its existing off-body grace.
        if (!wristOn()) invalidateTemperatureContact()
        if (wristOff()) {
            transitionContactLost = true
            leadIn.clear()
            preJob?.cancel()
        } else if (wristOn()) transitionContactLost = false
        wakeChannel.trySend(Unit)
    }
    private fun wristOff() = wrist.onBody == false
    private fun wristOn() = wrist.onBody == true
    private var contactUsers = 0 // Serialized with sensor callbacks on Main.
    private suspend fun withSleepContact(allow: suspend () -> Boolean = { true },
                                         work: suspend () -> Unit) = withContext(Dispatchers.Main.immediate) {
        if (stopping) return@withContext
        if (!allow() || stopping) return@withContext
        if (contactUsers++ == 0) wrist.register()
        try { withContext(Dispatchers.Default) { work() } }
        finally { if (contactUsers > 0 && --contactUsers == 0) wrist.unregister() }
    }

    private fun sleepPermitted(s: HealthSettings, mode: AutomaticSleepMode? = null): Boolean =
        s.enabled && s.overnight && s.sleepV2 &&
            HealthBackground.sensorsGranted(this) &&
            (s.scheduleStartHour != null && mode != AutomaticSleepMode.WHS_DAYTIME_NAP || HealthBackground.activityGranted(this))

    @Volatile private var sleepV2Active=false
    private val nightWakeDetector = WakeDetector()
    private val daytimeWakeDetector = WakeDetector(minEpochs = 0)
    private val wakeDetector get() = if (admittedMode == AutomaticSleepMode.WHS_DAYTIME_NAP)
        daytimeWakeDetector else nightWakeDetector
    private val stepWake = StepWakeRequests(scope, SystemClock::elapsedRealtime, ::checkStepWake)
    private val wakeLock = Any()
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)
    private var screenOnJob: Job? = null
    private val night = MutableStateFlow(false)

    // Mirror the capture budgets so a valid, delayed callback is not killed by this watchdog.
    // This is a service watchdog only, not a sensor or wakelock extension.
    private fun requestGracefulExit(timeoutMs: Long = NIGHT_TERMINAL_DRAIN_MS + NIGHT_TERMINAL_COMMIT_MS + 1_000L) {
        wakeChannel.trySend(Unit)
        if (runner?.isActive != true) { stopSelf(); return }
        if (gracefulStopJob?.isActive == true) return
        gracefulStopJob = scope.launch {
            delay(timeoutMs)
            runner?.cancel()
            stopSelf()
        }
    }

    private fun triggerAutoWake(at: Long = System.currentTimeMillis()) {
        synchronized(wakeLock) {
            if (manualWake || userOrPowerStop) return
            val previous = autoWakeAt
            if (previous != null && (admittedMode != AutomaticSleepMode.WHS_DAYTIME_NAP || at >= previous)) return
            autoWakeAt = at
        }
        wakeChannel.trySend(Unit)
    }

    private fun prepareMotion() {
        // A cancelled owner may still be unregistering. Never replace it until
        // completion, including repeat scheduler intents from another thread.
        if (preJob?.isCompleted == false) return
        val drainRequest = CompletableDeferred<Unit>()
        transitionContactLost = wristOff()
        preDrainRequest = drainRequest
        preJob = scope.launch(Dispatchers.Default) {
            val store = HealthRecordStore(this@OvernightService)
            val config = store.settings()
            val client = HealthPlatformClient(this@OvernightService)
            val revision = HealthBackground.consentRevision.value
            val tracker = HealthTrackers.ACCELEROMETER_CONTINUOUS
            val caps = try { client.capabilities() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                leadIn.clear()
                if (!night.value && !config.continuous) stopSelf()
                return@launch
            }
            val motionSource = client.sleepV2MotionSource(this@OvernightService, caps)
            val plan = MotionPlan.choose(this@OvernightService, true)
            val battery = getSystemService(android.os.BatteryManager::class.java)
            val origin = System.currentTimeMillis() - SystemClock.elapsedRealtime()
            var nextTriggerCheck = 0L
            fun motionPermitted() = motionSource != null &&
                HealthPermissions.backgroundAllowedFor(this@OvernightService, tracker, motionSource) &&
                (motionSource != SensorSource.SAMSUNG || !client.policyBlocked())
            fun fastPreparationAllowed() = !stopping && !userOrPowerStop && !lowBatteryStop &&
                !manualWake && !HealthBackground.manual.value && !wristOff() && !transitionContactLost &&
                revision == HealthBackground.consentRevision.value &&
                sleepPermitted(config) && motionPermitted() && !battery.isCharging && !sleepPowerPaused(this@OvernightService) &&
                kotlin.math.abs(origin + SystemClock.elapsedRealtime() - System.currentTimeMillis()) <= 2_000
            fun mayDrain() = night.value && fastPreparationAllowed()

            suspend fun allowed(): Boolean {
                val now = System.currentTimeMillis()
                if (stopping || userOrPowerStop || manualWake || wristOff() || transitionContactLost ||
                    kotlin.math.abs(origin + SystemClock.elapsedRealtime() - now) > 2_000) return false
                if (night.value) return mayDrain() && store.settings() == config && !store.paused(now)
                return when (HealthBackground.preEligibility(this@OvernightService, config, store, now)) {
                    PreEligibility.READY -> true
                    PreEligibility.OUTSIDE_WINDOW -> {
                        // The scheduled start/hour boundary may arrive without
                        // an ACC event. Ask the scheduler, then preserve at most
                        // the bounded eligible handoff, not a new PRE window.
                        if (!HealthBackground.shouldRun(this@OvernightService, config, store, now)) false
                        else HealthBackground.updateOvernight(this@OvernightService) &&
                            withTimeoutOrNull(2_000L) { night.first { it } } == true && mayDrain()
                    }
                    else -> false
                }
            }
            var started = false
            try {
                val began = System.currentTimeMillis()
                if (night.value || motionSource == null || (motionSource == SensorSource.WEAR && plan.batchUs == 0) ||
                    wristOff() ||
                    HealthBackground.preEligibility(this@OvernightService, config, store, began) != PreEligibility.READY) {
                    leadIn.clear()
                    return@launch
                }
                withSleepContact(allow = { allowed() && !night.value }) {
                    // Re-evaluate just before the actual sensor owner, and
                    // watch invalidation while the flow is completely silent.
                    guardedPreparation(HealthBackground.manual, HealthBackground.consentRevision, revision,
                        allowed = ::allowed,
                        checkDelay = { preCheckDelay(System.currentTimeMillis()) },
                        onInvalid = { leadIn.clear() },
                        fastAllowed = ::fastPreparationAllowed
                    ) {
                        if (night.value || !fastPreparationAllowed()) return@guardedPreparation
                        started = true
                        val lease = NightPhaseAudit.beginPre()
                        val control = if (motionSource == SensorSource.SAMSUNG)
                            samsungPreparationControl(drainRequest, ::fastPreparationAllowed, ::mayDrain) else null
                        var registered = false
                        var drain: NightTerminalOutcome? = null
                        val samples = if (control != null)
                            client.batchesResolved(caps, tracker, nightHr = control).transform { batch ->
                                batch.samples.sortedBy { it.timestampMs }.forEach { emit(it) }
                            }
                        else client.sleepV2Samples(tracker, { n -> origin + n / 1_000_000L }, plan.batchUs,
                            finishOnFlush = drainRequest, mayFinishOnFlush = ::mayDrain, onRegistered = { registered = true })
                        try {
                            suspend fun collectMotion() = samples.collect { sample ->
                                val now = System.currentTimeMillis()
                                if (!fastPreparationAllowed()) {
                                    leadIn.clear()
                                    throw CancellationException("Sleep preparation revoked")
                                }
                                if (sample.source != motionSource || sample.timestampMs !in (now - 3_600_000L)..(now + 1_000L))
                                    return@collect
                                if (leadIn.add(sample, origin, revision) && wrist.onBody == true &&
                                    config.scheduleStartHour == null && now >= nextTriggerCheck && !night.value &&
                                    now - sample.timestampMs in 0 until 185_000) {
                                    nextTriggerCheck = now + 60_000
                                    if (getSystemService(PowerManager::class.java).isInteractive ||
                                        store.observedWakeSince(now - 30*60_000L) ||
                                        HealthBackground.preEligibility(this@OvernightService, config, store, now) != PreEligibility.READY)
                                        return@collect
                                    withContext(Dispatchers.Main.immediate) {
                                        if (!night.value && fastPreparationAllowed() && wristOn() &&
                                            !getSystemService(PowerManager::class.java).isInteractive)
                                            startService(Intent(this@OvernightService, OvernightService::class.java)
                                                .putExtra("night", true).putExtra("quiet", true))
                                    }
                                }
                            }
                            if (control != null) drain = drainSamsungPreparation(control, drainRequest, ::mayDrain, ::collectMotion)
                            else collectMotion()
                        } finally {
                            SleepDiagnostics.logPreparation(motionSource,
                                if (registered || control?.flushAction?.isCompleted == true) 1 else 0,
                                drain ?: NightTerminalOutcome.FAILED.takeIf { control != null && drainRequest.isCompleted },
                                getSystemService(PowerManager::class.java).isPowerSaveMode)
                            NightPhaseAudit.endPre(lease)
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { leadIn.clear() }
            finally {
                // Only a real, permitted transition may keep already consumed
                // prefix/partial data, including a timed-out final provider
                // flush. Everything else releases both listeners and history.
                if (!started || !mayDrain()) leadIn.clear()
                if (!night.value && !config.continuous) stopSelf()
            }
        }
    }

    private val power = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED, Intent.ACTION_BATTERY_CHANGED -> {
                    daytimePaused.value = powerPaused(context)
                    val battery = context.getSystemService(android.os.BatteryManager::class.java)
                    val plugged = intent.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) > 0
                    if (plugged || battery.isCharging || sleepPowerPaused(context)) {
                        leadIn.clear()
                        preJob?.cancel()
                        if (sleepV2Active) {
                            lowBatteryStop = true
                            requestGracefulExit()
                        }
                    }
                }
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
                    if (intent.action == Intent.ACTION_TIMEZONE_CHANGED) manualBounds?.observeTimeZone(intent.getStringExtra("time-zone"))
                    // PRE clocks/window choice need rebuilding with a fresh
                    // monotonic origin. Do not stop the independent HR runner.
                    leadIn.clear()
                    preJob?.cancel()
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (!sleepV2Active) return
                    val nowElapsed = SystemClock.elapsedRealtime()
                    synchronized(wakeLock) { wakeDetector.onScreenOn(nowElapsed) }
                    screenOnJob?.cancel()
                    screenOnJob = scope.launch {
                        delay(20_000L)
                        val shouldWake = synchronized(wakeLock) { sleepV2Active && wakeDetector.onScreenHoldElapsed(nowElapsed) }
                        if (shouldWake) triggerAutoWake()
                    }
                    stepWake.request(-1)
                }
                Intent.ACTION_USER_PRESENT -> {
                    if (!sleepV2Active) return
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val shouldWake = synchronized(wakeLock) { wakeDetector.onUserPresent(nowElapsed) }
                    if (shouldWake) {
                        triggerAutoWake()
                        return
                    }
                    stepWake.request(-1)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    synchronized(wakeLock) { wakeDetector.onScreenOff() }
                    screenOnJob?.cancel()
                    screenOnJob = null
                }
            }
        }
    }

    private suspend fun checkStepWake(epochs: Int) {
        val owner = manualBounds ?: return
        val revision = HealthBackground.consentRevision.value
        fun eligible() = manualBounds === owner && HealthBackground.consentRevision.value == revision &&
            sleepV2Active && !autoWakeTriggered && !manualWake && !userOrPowerStop &&
            !lowBatteryStop && !stopping && !wristOff() && !HealthBackground.manual.value
        if (!eligible()) return
        try {
            val app = applicationContext
            if (HealthBackground.activityGranted(app)) {
                HealthBackground.flushPassive(app, PassiveFlushReason.WAKE)
                if (!eligible() || !HealthBackground.activityGranted(app)) return
                val store = HealthRecordStore(app)
                // HS success alone is not wake evidence.
                val current = store.observedStepEvidence()
                currentCoroutineContext().ensureActive()
                if (!eligible() || !HealthBackground.activityGranted(app) || current == null ||
                    current.identity.access.day != java.time.LocalDate.now().toString() ||
                    current.identity.access.zone != java.time.ZoneId.systemDefault().id) return
                val claim = synchronized(wakeLock) {
                    if (epochs >= 0) wakeDetector.onStepsEvidence(current, epochs) else wakeDetector.onStepsEvidence(current)
                }
                if (claim != null) {
                    // Re-read the actual selected scale under the writer; a
                    // newer DAILY snapshot cannot validate old hardware.
                    val confirmed = store.confirmStepWake(claim)
                    currentCoroutineContext().ensureActive()
                    val access = confirmed?.identity?.access
                    val boot = android.provider.Settings.Global.getInt(app.contentResolver,
                        android.provider.Settings.Global.BOOT_COUNT, -1)
                    val grant = ActivityGrantFence.current(app)
                    val zone = java.time.ZoneId.systemDefault()
                    val day = java.time.LocalDate.now(zone).toString()
                    if (confirmed != null && access != null &&
                        confirmed.identity == claim.identity && confirmed.scale == claim.scale &&
                        confirmed.scaleGeneration == claim.scaleGeneration &&
                        confirmed.count >= claim.count && confirmed.observedElapsedMs >= claim.observedElapsedMs &&
                        access.boot >= 0 && access.boot == boot && access.day == day && access.zone == zone.id &&
                        grant != null && grant.token == access.grantToken && eligible() &&
                        // Last check before the trigger; DB/AppOps waits may
                        // have exhausted this exact scale's 10-second age.
                        confirmed.isFreshAt(SystemClock.elapsedRealtime()))
                        triggerAutoWake(if (admittedMode == AutomaticSleepMode.WHS_DAYTIME_NAP)
                            System.currentTimeMillis() - (SystemClock.elapsedRealtime() - claim.observedElapsedMs)
                            else System.currentTimeMillis())
                    else if (manualBounds === owner) synchronized(wakeLock) {
                        wakeDetector.rejectStepWake(current.identity)
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* No step evidence, no wake claim. */ }
    }

    override fun onCreate() {
        super.onCreate()
        daytimePaused.value = powerPaused(this)
        registerReceiver(power, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED).apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        })
    }
    override fun onBind(intent:Intent?):IBinder?=null

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val action = intent?.action
        if (action == ACTION_CHECK_IDLE) {
            // Re-read policy on the receiving service, not the delayed
            // scheduler snapshot. stopSelf(startId) protects a newer start.
            scope.launch {
                val store = HealthRecordStore(this@OvernightService)
                val settings = store.settings()
                val now = System.currentTimeMillis()
                if (night.value) {
                    // The active V2 owner handles power and consent transitions itself.
                    if (!HealthBackground.overnightAllowed(this@OvernightService, settings, store, now, admittedMode)) {
                        if (!sleepV2Active) stopSelf(startId)
                        else wakeChannel.trySend(Unit)
                    }
                } else {
                    val wanted = HealthBackground.shouldRun(this@OvernightService, settings, store, now) ||
                        HealthBackground.preEligibility(this@OvernightService, settings, store, now) == PreEligibility.READY ||
                        HealthBackground.continuousAllowed(this@OvernightService, settings, store, now)
                    if (!night.value && !wanted) stopSelf(startId)
                }
            }
            return START_NOT_STICKY
        }
        if (action == STOP) userOrPowerStop=true
        if (action == ACTION_WAKE_NOW) {
            val receipt = ExplicitSleepBoundary.capture()
            val bounds = manualBounds
            // Old notifications or a queued wake from another session must
            // not end the new owner, even when the action string matches.
            if (!night.value || bounds == null || intent?.getStringExtra(EXTRA_WAKE_SESSION) != bounds.id) {
                if (!night.value && runner?.isActive != true) stopSelf(startId)
                return START_NOT_STICKY
            }
            val explicit = intent?.acceptedBoundary(receipt)?.takeIf { candidate ->
                bounds.accepted?.let { candidate.follows(it) } == true
            }
            val previous = bounds.stopBoundary
            val battery = getSystemService(android.os.BatteryManager::class.java)
            val boundary = bounds.latchWake(explicit ?: receipt,
                evidenceAllowed = explicit != null && sleepV2Active && !stopping && !userOrPowerStop &&
                    !lowBatteryStop && !HealthBackground.manual.value && !wristOff() &&
                    !battery.isCharging && !sleepPowerPaused(this) &&
                    bounds.consentRevision == HealthBackground.consentRevision.value)
            // Latch the immutable monotonic cutoff before cancellation,
            // AtomicFile/SQLite or any dispatcher suspension. An invalid
            // explicit stamp still stops at receipt but cannot certify wake.
            manualWake = true
            if (previous == null) fenceWake(bounds, boundary.utcMs)
            reevaluateAfterStop = true
            leadIn.clear()
            preJob?.cancel()
            wakeChannel.trySend(Unit)
            requestGracefulExit()
            return START_NOT_STICKY
        }
        if (wakeFence != null && action != STOP) return START_NOT_STICKY
        val pre = intent?.getBooleanExtra("pre",false) == true
        val startNow = action == ACTION_BED || action == ACTION_NAP
        val requestedNight = intent?.getBooleanExtra("night",false) == true
        // The scheduler intent is a snapshot, not an instruction to stop.
        // A delayed PRE/continuous-only command cannot replace an accepted
        // active owner or its wake tail. Normal closure and explicit STOP or
        // consent revocation still cancel through their own paths.
        if (ignoreImplicitNightDowngrade(night.value, requestedNight, startNow, action == STOP))
            return START_NOT_STICKY
        if (!night.value) {
            val receipt = ExplicitSleepBoundary.capture()
            val bed = if (startNow) intent?.acceptedBoundary(receipt) else null
            // A stale Going to bed command may not retroactively mark bedtime
            // or start an unrequested night.
            if (startNow && bed == null) {
                if (runner?.isActive != true) stopSelf(startId)
                return START_NOT_STICKY
            }
            quietStart = !startNow && intent?.getBooleanExtra("quiet",false) == true
            if (quietStart && (!wristOn() || getSystemService(PowerManager::class.java).isInteractive))
                return START_NOT_STICKY
            earlyStart = startNow || quietStart
            manualWake = false
            manualBounds = if (startNow || requestedNight)
                ManualNightBounds(bed, receipt, HealthBackground.consentRevision.value, nap = action == ACTION_NAP) else null
            actionSession = manualBounds?.id
        }
        night.value = startNow || requestedNight
        val notifications=getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL,getString(R.string.health_app_label),NotificationManager.IMPORTANCE_LOW))
        val stop=PendingIntent.getService(this,410,Intent(this,OvernightService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = Notification.Builder(this,CHANNEL).setContentTitle(getString(R.string.health_app_label))
            .setContentText(if (night.value) getString(R.string.health_feature_sleep_tracking_on) else if (pre) getString(R.string.health_feature_sleep_prep_motion) else getString(R.string.health_feature_continuous_hr_on)).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setSmallIcon(android.R.drawable.ic_menu_recent_history)
        if (night.value) {
            manualBounds?.let { owner ->
                val wakeIntent = PendingIntent.getService(this, 411,
                    Intent(this, OvernightService::class.java).setAction(ACTION_WAKE_NOW)
                        .setData(android.net.Uri.parse("loxis://health/wake/"+owner.id))
                        .putExtra(EXTRA_WAKE_SESSION, owner.id),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                builder.addAction(Notification.Action.Builder(null, getString(R.string.health_feature_awake_now), wakeIntent).build())
            }
        } else if (pre) {
            val bedIntent = PendingIntent.getService(this, 412, Intent(this, OvernightService::class.java).setAction(ACTION_BED),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(Notification.Action.Builder(null, getString(R.string.health_feature_going_to_bed), bedIntent).build())
        }
        val notification = builder.addAction(Notification.Action.Builder(null,getString(R.string.wear_overnight_pause_12h),stop).build()).build()
        try { startForeground(NOTIFICATION,notification) } catch(_:RuntimeException) {
            if (night.value) SleepDiagnostics.logSleepAdmission(null, SleepReason.FGS_DENIED)
            stopSelf(); return START_NOT_STICKY
        }
        if (night.value) StillNapOwner.reset(SleepReason.ALREADY_RUNNING)
        running=true
        updateSleeping(night.value)
        if (night.value && wristOff()) transitionContactLost = true
        if (pre && !night.value && action != STOP && !HealthBackground.manual.value) prepareMotion()
        else if (!night.value || action == STOP || stopping || userOrPowerStop ||
            HealthBackground.manual.value || wristOff()) preJob?.cancel()
        // A valid transition keeps the old listener only until monitor drains
        // it once and joins it. Other transitions cancel immediately.
        if(action==STOP && !stopping) {
            stopping=true
            val prev=runner; runner=null; prev?.cancel()
            scope.launch {
                try { HealthRecordStore(this@OvernightService).pauseNight(System.currentTimeMillis()+12*60*60_000L) }
                finally { stopSelf() }
            }
        } else if(!stopping && runner?.isActive!=true) {
            runner=scope.launch {
                try {
                    withContext(Dispatchers.Default) {
                        val store = HealthRecordStore(this@OvernightService)
                        combine(HealthBackground.manual, night) { manual, asleep -> manual to asleep }
                            .collectLatest { (manual, asleep) ->
                                if (manual) {
                                    preJob?.cancel()
                                    leadIn.clear()
                                }
                                if (manual) return@collectLatest
                                val config = store.settings()
                                if (asleep && config.sleepV2) {
                                    HealthBackground.backgroundSession {
                                        if (!sleepPowerPaused(this@OvernightService) && !store.paused(System.currentTimeMillis()))
                                            monitor()
                                    }
                                    if (!HealthBackground.manual.value) stopSelf()
                                } else daytimePaused.collectLatest { paused ->
                                    HealthBackground.backgroundSession {
                                        val now = System.currentTimeMillis()
                                        if (!paused && !store.paused(now)) {
                                            if (asleep) monitor()
                                            else if (HealthBackground.continuousAllowed(this@OvernightService, config, store, now))
                                                HeartMonitor(this@OvernightService, store, config).continuous()
                                        }
                                        if (!HealthBackground.manual.value && (asleep || preJob?.isActive != true))
                                            stopSelf()
                                    }
                                }
                            }
                    }
                }
                catch(e:CancellationException){ throw e }
                catch(_:Exception) { /* stop on storage, provider, or permission errors */ }
                finally { if(!stopping) stopSelf() }
            }
        }
        return START_NOT_STICKY
    }
    private suspend fun monitor() {
        val store=HealthRecordStore(this)
        val start=SystemClock.elapsedRealtime()
        val client=HealthPlatformClient(this)
        val sessionBounds = manualBounds
        val settings = store.settings()
        if (settings.sleepV2) {
            // A scheduler intent queued before the user's wake must re-check
            // the same automatic-start decision immediately before sensors.
            val now = System.currentTimeMillis()
            val mode = if (!earlyStart && HealthBackground.overnightAllowed(this, settings, store, now))
                store.automaticSleepMode(settings, now) else null
            if (!earlyStart && mode == null) {
                SleepDiagnostics.logSleepAdmission(null, when {
                    !HealthBackground.activityGranted(this) && settings.scheduleStartHour == null -> SleepReason.NO_ACTIVITY_GRANT
                    store.paused(now) -> SleepReason.PAUSED
                    store.holdingWake(now) || PendingPreWake.current() != null -> SleepReason.WAKE_FENCE
                    else -> SleepReason.NO_SLEEP_PROOF
                })
                leadIn.clear()
                preJob?.cancelAndJoin()
                return
            }
            if (quietStart && HealthBackground.preEligibility(this, settings, store, System.currentTimeMillis()) != PreEligibility.READY &&
                !HealthBackground.shouldRun(this, settings, store, System.currentTimeMillis())) {
                leadIn.clear()
                preJob?.cancelAndJoin()
                return
            }
            val preparing = preJob
            val request = preDrainRequest
            if (preparing == null || (preparing.isCompleted && transitionContactLost)) {
                leadIn.clear()
                // A prior, released off-body listener no longer describes a
                // new explicit/asleep start; active capture registers afresh.
                if (!quietStart) transitionContactLost = false
            }
            val revision = HealthBackground.consentRevision.value
            val battery = getSystemService(android.os.BatteryManager::class.java)
            fun mayDrain() = night.value && !stopping && !userOrPowerStop && !lowBatteryStop &&
                !manualWake && !HealthBackground.manual.value && !wristOff() && !transitionContactLost &&
                revision == HealthBackground.consentRevision.value &&
                sleepPermitted(settings, mode) && !battery.isCharging && !sleepPowerPaused(this)
            try {
                if (!mayDrain() || store.settings() != settings || store.paused(System.currentTimeMillis())) {
                    leadIn.clear()
                    return
                }
                if (preparing != null && !finishMotionPreparation(preparing, request, ::mayDrain)) {
                    leadIn.clear()
                    return
                }
                if (!mayDrain() || store.settings() != settings || store.paused(System.currentTimeMillis())) {
                    leadIn.clear()
                    return
                }
            } catch (e: CancellationException) {
                leadIn.clear()
                throw e
            } finally {
                withContext(NonCancellable) { preparing?.cancelAndJoin() }
            }
            val admission = if (mode != null) store.automaticSleepAdmission(settings, System.currentTimeMillis()) else null
            if (mode != admission?.mode) {
                leadIn.clear()
                SleepDiagnostics.logSleepAdmission(mode, SleepReason.NO_SLEEP_PROOF)
                return
            }
            admittedMode = mode
            withSleepContact {
                // V2 never falls through to raw/legacy routes. Background
                // on-demand oxygen/temperature is unsupported; only an explicit
                // supported continuous-temperature provider may run at night.
                sleepV2Active = true
                updateSleeping(true)
                val phase = NightPhaseAudit.beginActive()
                try {
                    sessionBounds?.observedSleepSince = store.asleepSince()
                    val initialSteps = runCatching { store.observedStepEvidence() }.getOrNull()
                    currentCoroutineContext().ensureActive()
                    var quietAfterWake = 0
                    synchronized(wakeLock) { wakeDetector.resetEvidence(initialSteps) }
                    coroutineScope {
                        val tempSession = Any()
                        synchronized(temperatureLock) {
                            temperatureSession = tempSession
                            temperatureMayStart = settings.nightTemperature
                        }
                        val aux = if (settings.nightTemperature) launch {
                            while (isActive) {
                                val contactEpoch = awaitTemperatureContact(wrist.temperatureContactEpoch,
                                    HealthBackground.consentRevision, revision, HealthBackground.manual,
                                    wrist::validTemperatureContact) ?: return@launch
                                currentCoroutineContext().ensureActive()
                                if (revision != HealthBackground.consentRevision.value ||
                                    !night.value || !sleepV2Active || stopping || userOrPowerStop ||
                                    manualWake || lowBatteryStop || battery.isCharging || sleepPowerPaused(this@OvernightService))
                                    return@launch
                                val temperature = NightTemperatureProvider(this@OvernightService, store, client, settings)
                                val job = currentCoroutineContext().job
                                val admitted = synchronized(temperatureLock) {
                                    if (temperatureSession === tempSession && temperatureMayStart &&
                                        wrist.validTemperatureContact(contactEpoch)) {
                                        temperatureMayStart = false // exactly one admitted registration per night
                                        activeTemperature = temperature
                                        activeTemperatureJob = job
                                        true
                                    } else false
                                }
                                if (!admitted) {
                                    temperature.invalidateContact()
                                    if (!synchronized(temperatureLock) { temperatureSession === tempSession && temperatureMayStart })
                                        return@launch
                                    // Contact switched before admission. Wait for a
                                    // genuine new on-body event, never poll or run a sensor.
                                    continue
                                }
                                try {
                                    temperature.run {
                                        wrist.validTemperatureContact(contactEpoch) &&
                                            night.value && !lowBatteryStop && !userOrPowerStop && !stopping
                                    }
                                } finally {
                                    synchronized(temperatureLock) {
                                        if (activeTemperature === temperature) {
                                            activeTemperature = null
                                            activeTemperatureJob = null
                                        }
                                    }
                                }
                                return@launch
                            }
                        } else null
                        try {
                            SleepV2Capture(
                                context = this@OvernightService,
                                store = store,
                                client = client,
                                config = settings,
                                stopRequested = { userOrPowerStop || stopping },
                                gracefulStopRequested = { lowBatteryStop },
                                manualWakeCutoffNanos = { sessionBounds?.stopBoundary?.elapsedNanos },
                                manualBounds = sessionBounds,
                                history = leadIn, bedTime = sessionBounds?.bed?.utcMs, earlyStart = earlyStart, contact = wrist,
                                autoWakeAt = { autoWakeAt },
                                automaticAdmission = admission,
                                verifiedQuietStart = quietStart,
                                wakeFence = { wakeFence },
                                onProvidersRegistered = { valid ->
                                    SleepDiagnostics.logSleepAdmission(mode, SleepReason.PROVIDERS_REGISTERED)
                                    V2Registration(settings, revision, valid) { wakeChannel.trySend(Unit) }.also {
                                        v2Registration = it
                                        activeV2Registration.set(it)
                                    }
                                },
                                wakeChannel = wakeChannel,
                                onEpochCaptured = { count, variance, epochEndElapsed ->
                                    val receiptElapsed = SystemClock.elapsedRealtime()
                                    val wake = autoWakeAt
                                    if (wake != null && mode != AutomaticSleepMode.WHS_DAYTIME_NAP) {
                                        // A delayed FIFO must not claim pre-wake motion
                                        // as consecutive quiet time after waking.
                                        val wakeElapsed = wake - (System.currentTimeMillis() - receiptElapsed)
                                        quietAfterWake = if (epochEndElapsed - 30_000L >= wakeElapsed &&
                                            variance != null && variance.isFinite() && variance < 0.08) quietAfterWake + 1 else 0
                                        if (quietAfterWake >= 20 && wrist.onBody == true && !getSystemService(PowerManager::class.java).isInteractive) {
                                            autoWakeAt = null
                                            quietAfterWake = 0
                                            val steps = store.observedStepEvidence()
                                            synchronized(wakeLock) { wakeDetector.resetEvidence(steps) }
                                        }
                                    }
                                    val shouldWake = synchronized(wakeLock) {
                                        wakeDetector.onEpoch(count, variance, epochEndElapsed, receiptElapsed)
                                    }
                                    if (shouldWake) triggerAutoWake()
                                },
                                onCheckStepWake = { stepWake.request(it) },
                                onStopping = { cutoff ->
                                    clearV2Registration()
                                    if (sessionBounds != null && !lowBatteryStop && !battery.isCharging &&
                                        !sleepPowerPaused(this@OvernightService) && !userOrPowerStop) {
                                        fenceWake(sessionBounds, cutoff)
                                        reevaluateAfterStop = true
                                    }
                                    stepWake.cancel()
                                    synchronized(temperatureLock) {
                                        if (temperatureSession === tempSession) {
                                            temperatureMayStart = false
                                            activeTemperature?.stopAt(cutoff)
                                        }
                                    }
                                },
                            ).run()
                        } catch (e: HealthClientException) {
                            SleepDiagnostics.logSleepAdmission(mode, SleepReason.PROVIDER_FAILED)
                            throw e
                        } finally {
                            synchronized(temperatureLock) {
                                if (temperatureSession === tempSession) temperatureMayStart = false
                            }
                            try { aux?.cancelAndJoin() } finally {
                                synchronized(temperatureLock) {
                                    if (temperatureSession === tempSession) {
                                        temperatureSession = null
                                        activeTemperature = null
                                        activeTemperatureJob = null
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    clearV2Registration()
                    sleepV2Active = false
                    admittedMode = null
                    NightPhaseAudit.endActive(phase)
                    stepWake.cancel()
                }
            }
            return
        }
        while(currentCoroutineContext().isActive && !HealthBackground.manual.value && SystemClock.elapsedRealtime()-start < 12*60*60_000L) {
            val config=store.settings()
            if(config.sleepV2 || !HealthBackground.shouldRun(this,config,store,System.currentTimeMillis())) return
            val cycle=DutyCycle(120_000L,780_000L)
            val elapsed=SystemClock.elapsedRealtime()-start
            val rest=cycle.toNextActive(elapsed)
            if(rest>0) { delay(rest); continue }
            val capabilities=client.capabilities()
            val caps=capabilities.all
            val wanted = buildList {
                add(HealthTrackers.HEART_RATE_CONTINUOUS)
                if (HealthTrackers.HEART_RATE_CONTINUOUS !in capabilities.samsung) add(HealthTrackers.HEART_BEAT_CONTINUOUS)
                add(HealthTrackers.ACCELEROMETER_CONTINUOUS)
                if (config.rawPpg) add(HealthTrackers.PPG_CONTINUOUS)
            }
            fun permitted(tracker: String) = tracker in caps && HealthPermissions.backgroundAllowedFor(
                this,tracker,if (tracker in capabilities.samsung) SensorSource.SAMSUNG else SensorSource.WEAR)
            val available = wanted.filter(::permitted)
            // Do not turn unsupported background spot trackers into repeated
            // foreground-style requests, fabricated readings, or fallback polls.
            if (available.isEmpty()) return
            val duration=cycle.remainingActive(SystemClock.elapsedRealtime()-start)
            if(duration<=0) continue
            val beganElapsed=SystemClock.elapsedRealtime()
            val started=System.currentTimeMillis()
            val windows=mutableMapOf<Long,OvernightWindow>()
            // Keep a hard timeout at the OS level even if delivery or cancellation stalls.
            val lock=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Loxis:HealthWindow")
            try {
                // No background on-demand spot follows this window. Bound
                // the existing lock to active collection + short flush/cleanup.
                lock.acquire(duration+5_000)
                coroutineScope {
                    var lastSamsungBeat = 0L
                    val jobs = available.map { tracker -> launch {
                        if (HealthBackground.manual.value) return@launch
                        client.batchesResolved(capabilities,tracker).takeWhile { !HealthBackground.manual.value }.collect { batch ->
                            if (!com.gw7.netbridge.health.ipc.HealthPermissions.backgroundAllowedFor(this@OvernightService,tracker,batch.source)) throw com.gw7.netbridge.health.ipc.HealthClientException(com.gw7.netbridge.health.ipc.HealthFailure.PERMISSION_DENIED,"Background sensor permission revoked")
                            val chunks = mutableListOf<com.gw7.netbridge.health.sync.HealthRecord>()
                            synchronized(windows) {
                                fun window(t: Long) = windows.getOrPut(bucket(t)) { OvernightWindow(bucket(t),config.rawPpg,"HEART_BEAT_CONTINUOUS" in available) }
                                if (batch.source == SensorSource.SAMSUNG && tracker == "HEART_RATE_CONTINUOUS") {
                                    val ordered = SamsungMeasurements.timedIntervals(batch)
                                    for ((time, interval) in ordered) {
                                        if (time !in started..System.currentTimeMillis()+1000 || time <= lastSamsungBeat) continue
                                        window(time).addBeat(time, interval, batch.source)
                                        if (interval != null) lastSamsungBeat = time
                                    }
                                }
                                for (sample in batch.samples) {
                                    val t = sample.timestampMs
                                    if (t !in started..System.currentTimeMillis()+1000 || t-started > duration+2000) continue
                                    val accumulator = window(t)
                                    accumulator.add(sample)
                                    if (accumulator.fullRaw()) chunks.addAll(accumulator.drainRaw())
                                }
                            }
                            for (chunk in chunks) if (!store.append(chunk)) throw CancellationException("Raw recording stopped")
                        }
                    } }
                    try {
                        if (available.isNotEmpty()) delay(duration)
                        if (!HealthBackground.manual.value) withTimeoutOrNull(2000) { coroutineScope {
                            available.filter { it in capabilities.samsung && it.endsWith("CONTINUOUS") }.forEach { tracker -> launch { client.flush(tracker) } }
                        } }
                    } finally { jobs.forEach { it.cancel() }; jobs.joinAll() }
                }
                if (HealthBackground.manual.value) return
            } finally { if(lock.isHeld) lock.release() }
            if (HealthBackground.manual.value) return
            if (available.any { !com.gw7.netbridge.health.ipc.HealthPermissions.backgroundAllowedFor(this,it,if (it in capabilities.samsung) SensorSource.SAMSUNG else SensorSource.WEAR) }) return
            val records=synchronized(windows) { windows.values.flatMap { it.records() } }
            if(store.settings() != config || !HealthBackground.shouldRun(this,config,store,System.currentTimeMillis())) return
            for(record in records) if(!store.append(record,config)) return
            // Even providers which complete immediately must not trigger a tight restart loop.
            val spent=SystemClock.elapsedRealtime()-beganElapsed
            if(spent<duration) delay(duration-spent)
        }
    }
    @Synchronized private fun updateSleeping(value: Boolean) {
        if (sleeping == value || (value && stopping)) return
        sleeping = value
        HealthBackground.rearmStillAlarmForSleepState(applicationContext)
    }

    private fun clearV2Registration() {
        v2Registration?.let { activeV2Registration.compareAndSet(it, null) }
        v2Registration = null
    }

    override fun onDestroy() {
        stopping = true
        contactUsers = 0
        invalidateTemperatureContact()
        wrist.unregister()
        preJob?.cancel()
        leadIn.clear()
        unregisterReceiver(power)
        screenOnJob?.cancel()
        gracefulStopJob?.cancel()
        sleepV2Active = false
        clearV2Registration()
        if (actionSession == manualBounds?.id) actionSession = null
        running = false
        updateSleeping(false)
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
        val fence = wakeFence
        if (fence != null || reevaluateAfterStop) {
            val app = applicationContext
            val previousRunner = runner
            val previousPrep = preJob
            CoroutineScope(Dispatchers.Main.immediate).launch {
                previousRunner?.join()
                previousPrep?.join()
                if (fence != null) {
                    val released = runCatching { HealthRecordStore(app).releaseProvisionalWake(fence) }.isSuccess
                    if (!released) {
                        PendingPreWake.retryProvisionalRelease(fence)
                        return@launch
                    }
                }
                if (reevaluateAfterStop && !userOrPowerStop)
                    runCatching { HealthBackground.updateOvernight(app) }
            }
        }
    }

    private class V2Registration(val settings: HealthSettings, val revision: Long, val valid: () -> Boolean,
                                 val activityChanged: () -> Unit)

    companion object {
        private val activeV2Registration = java.util.concurrent.atomic.AtomicReference<V2Registration?>()
        internal fun notifyActivityChanged() { activeV2Registration.get()?.activityChanged?.invoke() }
        internal fun hasActiveV2Owner(settings: HealthSettings, revision: Long): Boolean =
            activeV2Registration.get()?.let { it.settings == settings && it.revision == revision && it.valid() } == true
        @Volatile internal var admittedMode: AutomaticSleepMode? = null; private set
        @Volatile internal var running:Boolean=false; private set
        @Volatile var sleeping:Boolean=false; private set
        @Volatile private var actionSession: String? = null

        internal fun bedtimeIntent(context: Context): Intent =
            Intent(context, OvernightService::class.java).setAction(ACTION_BED)
                .stampBoundary(ExplicitSleepBoundary.capture())

        internal fun napIntent(context: Context): Intent =
            Intent(context, OvernightService::class.java).setAction(ACTION_NAP)
                .stampBoundary(ExplicitSleepBoundary.capture())

        internal fun wakeIntent(context: Context): Intent =
            Intent(context, OvernightService::class.java).setAction(ACTION_WAKE_NOW)
                .putExtra(EXTRA_WAKE_SESSION, requireNotNull(actionSession))
                .stampBoundary(ExplicitSleepBoundary.capture())

        internal const val ACTION_CHECK_IDLE = "loxis.health.CHECK_IDLE"
        const val ACTION_WAKE_NOW = "loxis.health.WAKE_NOW"
        private const val ACTION_NAP = "loxis.health.START_NAP"
        const val ACTION_BED = "loxis.health.GOING_TO_BED"
        private const val CHANNEL="loxis_health_overnight"
        private const val STOP="loxis.health.PAUSE_NIGHT"
        private const val NOTIFICATION=0x4c4800
    }
}
