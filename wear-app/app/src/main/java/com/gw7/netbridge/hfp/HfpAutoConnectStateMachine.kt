package com.gw7.netbridge.hfp

import android.bluetooth.BluetoothProfile
import com.gw7.netbridge.ClassicCoexistenceLimiter
import com.gw7.netbridge.TimeProvider
import com.gw7.netbridge.TimerScheduler
import com.gw7.netbridge.diagnostics.HfpDiagnosticReason
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class HfpAutoConnectState(val label: String) {
    DISABLED("Disabled"),
    IDLE("Waiting BLE"),
    NO_CLASSIC_BOND("No Classic bond"),
    PROXY_CONNECTING("Opening HFP profile"),
    CONNECTED("Connected"),
    CONNECTING("Connecting"),
    DISCONNECTING("Disconnecting HFP"),
    TURBO_IDLE("Turbo (HFP standby)"),
    DISCONNECTED("Disconnected"),
    API_UNAVAILABLE("HFP API unavailable"),
    PERMISSION_DENIED("HFP permission denied"),
    POLICY_FORBIDDEN("HFP connect rejected")
}

internal data class HfpAutoConnectSnapshot(
    val state: HfpAutoConnectState = HfpAutoConnectState.IDLE,
    val detail: String? = null,
    val reason: HfpDiagnosticReason = HfpDiagnosticReason.NONE
)

internal class HfpApiUnavailableException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

internal interface HfpProfileSession {
    fun probe(address: String): Boolean
    fun connect(address: String): Boolean
    fun disconnect(address: String): Boolean
    fun connectionState(address: String): Int
    fun hasActiveCalls(address: String): Boolean
    fun reportBattery(address: String, level: Int, initialize: Boolean): Boolean
}

internal interface HfpProfile {
    val session: HfpProfileSession?
    fun targetLookup(): () -> String?
    // Reserve the listener on the owner and return the work for the bind executor.
    fun prepareBind(onReady: () -> Unit, onLost: (bluetoothOn: Boolean) -> Unit): () -> Boolean
    fun close(onApiUnavailable: (() -> Unit)? = null)
}

internal class HfpProfileBindWorker(private val executor: Executor) {
    private val permits = Semaphore(MAX_CONCURRENT_BINDS)

    fun tryExecute(operation: () -> Runnable?): Boolean {
        if (!permits.tryAcquire()) return false
        val started = AtomicBoolean()
        try {
            executor.execute {
                started.set(true)
                val completion = try {
                    operation()
                } finally {
                    permits.release()
                }
                completion?.run()
            }
        } catch (error: RejectedExecutionException) {
            // An inline executor can propagate a task failure after the permit was released.
            if (started.get()) throw error
            permits.release()
            return false
        }
        return true
    }

    companion object {
        private const val MAX_CONCURRENT_BINDS = 2

        // Permits cap work in flight. The queue covers the handoff between worker tasks.
        fun newExecutor(): ThreadPoolExecutor = ThreadPoolExecutor(
            MAX_CONCURRENT_BINDS, MAX_CONCURRENT_BINDS, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(),
            { task -> Thread(task, "HFP profile bind").apply { isDaemon = true } }
        ).apply { allowCoreThreadTimeOut(true) }
    }
}

/** The owner handles events and timers. Lookup and session IPC share a serial worker. */
internal class HfpAutoConnectStateMachine(
    private val profile: HfpProfile,
    private val clock: TimeProvider,
    private val timers: TimerScheduler,
    private val coexistence: ClassicCoexistenceLimiter,
    private val worker: Executor,
    private val bindWorker: HfpProfileBindWorker,
    private val postToOwner: (Runnable) -> Unit,
    private val isAwakeNow: () -> Boolean,
    private val holdCallWakeLock: (remainingMs: Long) -> Unit = {},
    private val publish: (HfpAutoConnectSnapshot) -> Unit = {},
    private val onSetupSkippedDesired: (Boolean) -> Unit = {},
    private val isAudioInCallNow: () -> Boolean = { false },
    private val turboTimers: TimerScheduler = timers
) {
    private enum class Trigger { AUTOMATIC, ACL_VERIFICATION, INCOMING_CALL, OUTGOING_CALL, MANUAL, TURBO_CHECK }

    private class ProfileWork<T>(
        private val operation: () -> T,
        callbacks: Callbacks<T>
    ) : Runnable {
        class Callbacks<T>(
            val currentTrigger: () -> Trigger?,
            val isEligible: (Trigger) -> Boolean?,
            val postToOwner: (Runnable) -> Unit,
            val onResult: (Trigger, Result<T>?) -> Unit
        )

        private val callbacks = AtomicReference<Callbacks<T>?>(callbacks)

        override fun run() {
            prepareCompletion()?.run()
        }

        fun prepareCompletion(): Runnable? {
            val trigger = callbacks.get()?.currentTrigger?.invoke() ?: return null
            val result = try {
                when (callbacks.get()?.isEligible?.invoke(trigger)) {
                    true -> Result.success(operation())
                    false -> null
                    null -> return null
                }
            } catch (error: Exception) {
                Result.failure(error)
            } catch (error: LinkageError) {
                Result.failure(error)
            }
            return Runnable {
                callbacks.get()?.postToOwner?.invoke(Runnable {
                    callbacks.get()?.onResult?.invoke(trigger, result)
                })
            }
        }

        fun detach() {
            callbacks.set(null)
        }
    }

    private val automaticTimer = Any()
    private val attemptTimer = Any()
    private val coexistenceTimer = Any()
    private val coexistenceToken = Any()
    private val turboIdleTimer = Any()
    private val disconnectFallbackTimer = Any()
    @Volatile private var autoTurboEnabled = false
    @Volatile private var outgoingCallUiUntil = 0L
    private var manualHoldUntil = 0L
    private var postCallCooldownUntil = 0L
    @Volatile private var hfpCallOrAudioActive = false
    @Volatile private var phoneCallActive = false
    private var sampledCallActive = false
    private var pendingCallReconnect = false
    private var disconnecting = false
    private var disconnectStartedAt = 0L
    private var disconnectWakeHeld = false
    @Volatile private var turboDisconnectGeneration = 0L
    private var turboDisconnectDispatch: AtomicBoolean? = null
    private var enabled = true
    private var systemAllowed = true
    private var hasBluetoothConnect = false
    private var stopped = false
    @Volatile private var awake = false
    @Volatile private var attemptId = 0L
    @Volatile private var inFlight: Trigger? = null
    private var settleAt: Long? = null
    private var classicMac: String? = null
    private val battery = HfpBatteryReporter(worker)

    fun onWatchBattery(percent: Int) = battery.update(percent)
    private var classicAclConnected = false
    private var aclUnverified = false
    private var aclEpoch = 0L
    private var availabilityGeneration = 0L
    private var waitingForProxy = false
    private var bindWork: ProfileWork<*>? = null
    private var pendingManualReconnect = false
    private var pendingInterruptedCheck = false
    private var terminalError: HfpAutoConnectSnapshot? = null
    private var failures = 0
    private var retryAt = 0L
    private var wakeCheckAt = 0L
    private var lastProbeAt: Long? = null
    private var coexistenceAcquiredAtMs: Long? = null
    private var connectDispatch: AtomicBoolean? = null
    private var connectAcceptedForCurrentAttempt = false
    private var consecutiveAcceptedConnectDrops = 0
    private val activeCallUids = mutableSetOf<Long>()
    @Volatile private var hasActiveCall = false

    var snapshot = HfpAutoConnectSnapshot()
        private set

    private val settingsAllow: Boolean get() = enabled && systemAllowed && hasBluetoothConnect
    private val canCheck: Boolean get() = !stopped && settingsAllow && settleAt != null && terminalError == null
    private val exhausted: Boolean get() = failures >= RETRY_DELAYS_MS.size
    private val hasTerminalRetryDiagnostic: Boolean
        get() = snapshot.reason == HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE ||
            snapshot.reason == HfpDiagnosticReason.RETRY_LIMIT_REACHED

    fun updateSettings(
        enabled: Boolean,
        hfpAllowedBySystem: Boolean,
        hasBluetoothConnect: Boolean,
        bluetoothConnectJustGranted: Boolean = false,
        autoTurboEnabled: Boolean = false
    ) {
        if (stopped) return
        checkCoexistenceDeadline()
        val wasAllowed = settingsAllow
        val wasTurbo = this.autoTurboEnabled
        this.autoTurboEnabled = autoTurboEnabled
        this.enabled = enabled
        systemAllowed = hfpAllowedBySystem
        this.hasBluetoothConnect = hasBluetoothConnect
        if (!enabled || !systemAllowed) {
            pendingManualReconnect = false
            consecutiveAcceptedConnectDrops = 0
        }
        if (!settingsAllow || (wasTurbo && !autoTurboEnabled)) {
            val needsReconnect = disconnecting || snapshot.state == HfpAutoConnectState.TURBO_IDLE ||
                inFlight == Trigger.TURBO_CHECK
            clearTurboState()
            if (settingsAllow && needsReconnect) {
                if (waitingForProxy) closeProfile()
                else if (inFlight == Trigger.TURBO_CHECK) finishAttempt()
                resetBackoff()
                publishAvailability()
                scheduleAutomaticCheck()
            }
        }
        val permissionRecovered =
            bluetoothConnectJustGranted && terminalError?.state == HfpAutoConnectState.PERMISSION_DENIED
        when {
            !settingsAllow -> {
                if (wasAllowed) availabilityGeneration++
                closeProfile()
                publishAvailability()
            }
            !wasAllowed || permissionRecovered -> {
                if (terminalError?.state == HfpAutoConnectState.PERMISSION_DENIED) terminalError = null
                resetBackoff()
                publishAvailability()
                resumeEligibleChecks()
            }
            autoTurboEnabled && !wasTurbo && canCheck -> {
                if (!hasCallDemand()) {
                    timers.cancel(automaticTimer)
                    if (inFlight == Trigger.AUTOMATIC || inFlight == Trigger.ACL_VERIFICATION) {
                        if (waitingForProxy) closeProfile() else finishAttempt()
                    }
                    scheduleTurboCheck()
                } else {
                    scheduleAutomaticCheck()
                    scheduleTurboCheck()
                }
            }
        }
    }

    fun onBleConnected() {
        if (stopped || settleAt != null) return
        settleAt = clock.elapsedRealtime() + POST_BLE_SETTLE_DELAY_MS
        resetBackoff()
        lastProbeAt = null
        publishAvailability()
        resumeEligibleChecks()
    }

    fun onBleDisconnected() {
        phoneCallActive = false
        consecutiveAcceptedConnectDrops = 0
        if (stopped) return
        settleAt = null
        clearTurboState()
        availabilityGeneration++
        closeProfile()
        onAncsSessionEnded()
        publishAvailability()
    }

    fun stop() {
        if (stopped) return
        pendingManualReconnect = false
        onBleDisconnected()
        stopped = true
    }

    fun onPowerState(isInteractive: Boolean, isDeepIdle: Boolean) {
        awake = isInteractive && !isDeepIdle
        checkCoexistenceDeadline()
        if (awake) return
        timers.cancel(automaticTimer)
        val trigger = inFlight ?: return
        if (!mayUseRadio(trigger)) pauseAttempt()
    }

    fun onScreenOn(isDeepIdle: Boolean) {
        onPowerState(isInteractive = true, isDeepIdle = isDeepIdle)
        if (!awake || inFlight != null) return
        wakeCheckAt = maxOf(wakeCheckAt, lastProbeAt?.plus(SCREEN_ON_MIN_INTERVAL_MS) ?: 0L)
        if (!pendingInterruptedCheck && !pendingManualReconnect && !aclUnverified &&
            snapshot.state == HfpAutoConnectState.CONNECTED &&
            wakeCheckAt > clock.elapsedRealtime()
        ) return
        resumeEligibleChecks()
    }

    fun onActivity() {
        checkCoexistenceDeadline()
    }

    fun onIncomingCall(uid: Long) {
        checkCoexistenceDeadline()
        if (!canCheck || !activeCallUids.add(uid)) return
        hasActiveCall = true
        if (autoTurboEnabled) requestUrgentCallConnect(Trigger.INCOMING_CALL)
        else {
            resetBackoff()
            startCheck(Trigger.INCOMING_CALL)
        }
    }

    fun onIncomingCallRemoved(uid: Long) {
        checkCoexistenceDeadline()
        activeCallUids.remove(uid)
        revokeCallBypassIfEnded()
    }

    fun onAncsSessionEnded() {
        checkCoexistenceDeadline()
        activeCallUids.clear()
        revokeCallBypassIfEnded()
    }

    private fun revokeCallBypassIfEnded() {
        if (activeCallUids.isNotEmpty()) return
        val wasActive = hasActiveCall
        hasActiveCall = false
        if (inFlight == Trigger.INCOMING_CALL && !mayUseRadio(Trigger.INCOMING_CALL)) pauseAttempt()
        if (wasActive && autoTurboEnabled && canCheck && !phoneCallActive && !hfpCallOrAudioActive) {
            startPostCallCooldown()
        }
    }

    fun onManualReconnect() {
        if (stopped || !enabled || !systemAllowed) return
        checkCoexistenceDeadline()
        if (autoTurboEnabled) {
            manualHoldUntil = clock.elapsedRealtime() + MANUAL_HOLD_MS
            onSetupSkippedDesired(false)
            turboTimers.cancel(turboIdleTimer)
            if (disconnecting && canCheck) {
                requestUrgentCallConnect(Trigger.MANUAL)
                return
            }
            scheduleTurboCheck()
        }
        pendingManualReconnect = true
        if (settleAt == null) publishAvailability()
        resumeEligibleChecks()
    }

    fun onOutgoingCallUiActivity() {
        if (!canCheck) return
        onSetupSkippedDesired(false)
        outgoingCallUiUntil = clock.elapsedRealtime() + OUTGOING_CALL_UI_HOLD_MS
        val connected = snapshot.state == HfpAutoConnectState.CONNECTED &&
            !aclUnverified && snapshot.reason == HfpDiagnosticReason.NONE
        if (!autoTurboEnabled) {
            if (!connected) {
                resetBackoff()
                startCheck(Trigger.OUTGOING_CALL)
            }
            return
        }
        if (connected && !disconnecting) {
            scheduleTurboCheck()
        } else {
            requestUrgentCallConnect(Trigger.OUTGOING_CALL)
        }
    }

    fun onHfpCallOrAudioStateChanged(active: Boolean) {
        if (!canCheck) return
        val wasActive = hfpCallOrAudioActive
        hfpCallOrAudioActive = active
        if (active) {
            onSetupSkippedDesired(false)
            turboTimers.cancel(turboIdleTimer)
            if (autoTurboEnabled && (snapshot.state != HfpAutoConnectState.CONNECTED || disconnecting)) {
                requestUrgentCallConnect(Trigger.INCOMING_CALL)
            }
        } else if (wasActive && autoTurboEnabled && !hasActiveCall && !phoneCallActive) {
            startPostCallCooldown()
        }
    }

    fun onPhoneCallStateChanged(active: Boolean) {
        val wasActive = phoneCallActive
        phoneCallActive = active
        if (!canCheck || !autoTurboEnabled) return
        if (active) {
            requestUrgentCallConnect(Trigger.INCOMING_CALL)
        } else if (wasActive && !hasActiveCall && !hfpCallOrAudioActive) {
            if (inFlight == Trigger.INCOMING_CALL && !mayUseRadio(Trigger.INCOMING_CALL)) pauseAttempt()
            startPostCallCooldown()
        }
    }

    fun onHfpProfileStateChanged(address: String, profileState: Int) {
        if (!canCheck || (classicMac != null && !matchesClassicMac(address))) return
        // Resolve the companion before accepting profile broadcasts as authoritative.
        if (classicMac == null) {
            if (autoTurboEnabled && profileState == BluetoothProfile.STATE_CONNECTED) {
                onSetupSkippedDesired(false)
                scheduleTurboCheck()
            }
            return
        }
        // The in-flight bind will sample the current state when its proxy arrives.
        if (waitingForProxy) return
        when (profileState) {
            BluetoothProfile.STATE_DISCONNECTED -> {
                // Verification owns a new connection attempt, including late broadcasts from a prior drop.
                if (autoTurboEnabled && !disconnecting && connectDispatch != null) return
                val reconnect = pendingCallReconnect
                cancelTurboDisconnect()
                if (reconnect || (autoTurboEnabled && hasCallDemand())) {
                    finishAttempt()
                    requestUrgentCallConnect(callTrigger())
                } else if (autoTurboEnabled) {
                    enterTurboIdle()
                } else {
                    recordClassicDisconnect()
                }
            }
            BluetoothProfile.STATE_CONNECTED -> {
                if (disconnecting) return
                onVerified()
            }
            BluetoothProfile.STATE_CONNECTING -> if (autoTurboEnabled &&
                snapshot.state == HfpAutoConnectState.TURBO_IDLE
            ) {
                onSetupSkippedDesired(false)
                scheduleTurboCheck(POST_CONNECT_IDLE_VERIFY_MS)
            }
            BluetoothProfile.STATE_DISCONNECTING -> if (autoTurboEnabled && !disconnecting) {
                finishAttempt()
                markDisconnecting()
                scheduleDisconnectFallback(DISCONNECT_FALLBACK_MS)
            }
        }
    }

    fun onClassicAclConnected(address: String) {
        checkCoexistenceDeadline()
        if (!canCheck || !matchesClassicMac(address) || classicAclConnected) return
        classicAclConnected = true
        if (snapshot.state == HfpAutoConnectState.DISCONNECTED) {
            if (failures == 0) retryAt = 0L
            scheduleAutomaticCheck()
        } else if (autoTurboEnabled && snapshot.state == HfpAutoConnectState.TURBO_IDLE) {
            scheduleTurboCheck(POST_CONNECT_IDLE_VERIFY_MS)
        }
    }

    fun onClassicAclDisconnected(address: String, verifyBeforeDisconnect: Boolean = false) {
        checkCoexistenceDeadline()
        if (!canCheck || !matchesClassicMac(address)) return
        if (autoTurboEnabled && (disconnecting || snapshot.state == HfpAutoConnectState.TURBO_IDLE)) return
        aclEpoch++
        if (verifyBeforeDisconnect) {
            if (snapshot.state == HfpAutoConnectState.CONNECTED) {
                aclUnverified = true
                scheduleAutomaticCheck()
            }
            return
        }
        recordClassicDisconnect()
    }

    fun onBondChanged(address: String, bonded: Boolean) {
        checkCoexistenceDeadline()
        if (!canCheck) return
        if (!bonded && matchesClassicMac(address)) {
            closeProfile()
            setState(HfpAutoConnectState.NO_CLASSIC_BOND, reason = HfpDiagnosticReason.NO_CLASSIC_BOND)
        } else if (!bonded || (classicMac != null && !matchesClassicMac(address))) {
            return
        }
        resetBackoff()
        resumeEligibleChecks()
    }

    private fun recordClassicDisconnect() {
        aclUnverified = false
        classicAclConnected = false
        val interruptedTrigger = inFlight
        val automaticRetryScheduled = when (snapshot.state) {
            HfpAutoConnectState.CONNECTED -> {
                if (interruptedTrigger != null) finishAttempt()
                setState(HfpAutoConnectState.DISCONNECTED)
                retryAt = clock.elapsedRealtime() + RETRY_DELAYS_MS.first()
                false
            }
            HfpAutoConnectState.CONNECTING -> endConnectAttempt()
            HfpAutoConnectState.DISCONNECTED -> {
                if (interruptedTrigger != null || !hasIncomingCallDemand()) return
                false
            }
            else -> return
        }
        restartAfterClassicDisconnect(interruptedTrigger, automaticRetryScheduled)
    }

    private fun restartAfterClassicDisconnect(trigger: Trigger?, automaticRetryScheduled: Boolean = false) {
        when {
            hasIncomingCallDemand() -> {
                if (!exhausted) startCheck(Trigger.INCOMING_CALL)
            }
            trigger == Trigger.MANUAL -> {
                if (!exhausted) startCheck(Trigger.MANUAL)
            }
            !automaticRetryScheduled -> scheduleAutomaticCheck()
        }
    }

    private fun matchesClassicMac(address: String): Boolean = address.equals(classicMac, ignoreCase = true)

    private fun publishAvailability() {
        when {
            !enabled -> setState(HfpAutoConnectState.DISABLED, reason = HfpDiagnosticReason.DISABLED)
            !systemAllowed -> setState(HfpAutoConnectState.DISABLED, "SysProxy HFP OFF", HfpDiagnosticReason.SYSPROXY_HFP_OFF)
            !hasBluetoothConnect -> setState(HfpAutoConnectState.PERMISSION_DENIED, "BLUETOOTH_CONNECT required", HfpDiagnosticReason.MISSING_BLUETOOTH_CONNECT)
            settleAt == null -> setState(HfpAutoConnectState.IDLE, if (pendingManualReconnect) "Reconnect on BLE" else null, HfpDiagnosticReason.WAITING_FOR_BLE)
            terminalError != null -> updateSnapshot(checkNotNull(terminalError))
            else -> setState(HfpAutoConnectState.DISCONNECTED, "Waiting for BLE setup", HfpDiagnosticReason.NONE)
        }
    }

    private fun resumeEligibleChecks() {
        if (pendingManualReconnect && settingsAllow && settleAt != null && mayUseRadio(Trigger.MANUAL)) {
            pendingManualReconnect = false
            terminalError = null
            resetBackoff()
            if (waitingForProxy) closeProfile()
            startCheck(Trigger.MANUAL)
        } else {
            scheduleAutomaticCheck()
        }
    }

    private fun isRadioEligible(): Boolean = awake && isAwakeNow()

    private fun mayUseRadio(trigger: Trigger): Boolean = when (trigger) {
        Trigger.INCOMING_CALL -> hasIncomingCallDemand() || isRadioEligible()
        Trigger.OUTGOING_CALL -> clock.elapsedRealtime() < outgoingCallUiUntil || isRadioEligible()
        Trigger.TURBO_CHECK -> true
        else -> isRadioEligible()
    }

    private fun scheduleAutomaticCheck() {
        if (autoTurboEnabled && canCheck && !hasCallDemand()) {
            if (snapshot.state != HfpAutoConnectState.TURBO_IDLE && !exhausted) {
                scheduleTurboCheck(maxOf(checkNotNull(settleAt), retryAt) - clock.elapsedRealtime())
            }
            return
        }
        if (!canCheck || !awake || inFlight != null || (exhausted && !aclUnverified)) return
        val deadline = if (aclUnverified) {
            if (pendingInterruptedCheck) wakeCheckAt else clock.elapsedRealtime()
        } else {
            maxOf(checkNotNull(settleAt), retryAt, wakeCheckAt)
        }
        timers.schedule((deadline - clock.elapsedRealtime()).coerceAtLeast(0L), automaticTimer, Runnable {
            checkCoexistenceDeadline()
            if (canCheck && inFlight == null && (aclUnverified || !exhausted)) {
                val trigger = when {
                    autoTurboEnabled && !hasCallDemand() -> Trigger.TURBO_CHECK
                    aclUnverified -> Trigger.ACL_VERIFICATION
                    else -> Trigger.AUTOMATIC
                }
                startCheck(trigger)
            }
        })
    }

    private fun startCheck(trigger: Trigger) {
        if (!canCheck || (trigger == Trigger.TURBO_CHECK && hasTerminalRetryDiagnostic)) return
        if (!mayUseRadio(trigger)) {
            if (trigger == Trigger.MANUAL) pendingManualReconnect = true
            return
        }
        val runningTrigger = inFlight
        if (runningTrigger != null) {
            if (trigger != Trigger.INCOMING_CALL && trigger != Trigger.OUTGOING_CALL && trigger != Trigger.MANUAL) return
            if (runningTrigger != Trigger.ACL_VERIFICATION) {
                // Keep the existing handshake, giving a live call priority through sleep.
                if (runningTrigger != Trigger.INCOMING_CALL) {
                    inFlight = trigger
                    if (trigger == Trigger.INCOMING_CALL) protectCallDeadline()
                }
                return
            }
            finishAttempt()
        }
        timers.cancel(automaticTimer)
        wakeCheckAt = 0L
        pendingInterruptedCheck = false
        inFlight = trigger
        if (trigger == Trigger.ACL_VERIFICATION) {
            val address = classicMac
            val session = profile.session
            if (address == null || session == null) {
                finishAttempt()
                recordClassicDisconnect()
            } else {
                probe(session, address) { connected ->
                    if (connected) onVerified() else {
                        finishAttempt()
                        recordClassicDisconnect()
                    }
                }
            }
            return
        }
        runOnOwner {
            runProfileWork(profile.targetLookup()) { address ->
                if (!address.equals(classicMac, ignoreCase = true)) {
                    classicAclConnected = false
                    battery.disconnect()
                }
                classicMac = address
                when {
                    address == null -> {
                        closeProfile()
                        setState(HfpAutoConnectState.NO_CLASSIC_BOND, "Pair the iPhone for calls", HfpDiagnosticReason.NO_CLASSIC_BOND)
                    }
                    profile.session != null -> checkSession(checkNotNull(profile.session), address)
                    else -> bind()
                }
            }
        }
    }

    private fun bind() {
        waitingForProxy = true
        setState(HfpAutoConnectState.PROXY_CONNECTING)
        val id = attemptId
        timers.schedule(PROXY_BIND_TIMEOUT_MS, attemptTimer, Runnable {
            if (id == attemptId && waitingForProxy) {
                onTransientProxyFailure("HFP profile bind timed out")
            }
        })
        val register = profile.prepareBind(
            onReady = { if (id == attemptId) onProxyReady() },
            onLost = ::onProxyLost
        )
        runProfileWork(register, isBind = true) { registered ->
            if (!registered && waitingForProxy) onTransientProxyFailure("HFP profile bind failed")
        }
    }

    private fun onProxyReady() {
        if (!waitingForProxy || !canContinue()) return
        waitingForProxy = false
        timers.cancel(attemptTimer)
        val session = profile.session
        if (session == null) onTransientProxyFailure("HFP profile disconnected")
        else checkSession(session, checkNotNull(classicMac))
    }

    private fun onProxyLost(bluetoothOn: Boolean) {
        if (bluetoothOn) onTransientProxyFailure("HFP profile disconnected")
        else onBleDisconnected()
    }

    private fun onTransientProxyFailure(detail: String) {
        closeProfile()
        failAttempt(HfpAutoConnectState.DISCONNECTED, detail, HfpDiagnosticReason.PROXY_BIND_FAILED)
    }

    private fun hasCallDemand(now: Long = clock.elapsedRealtime()): Boolean =
        hasActiveCall || phoneCallActive || hfpCallOrAudioActive || isAudioInCallNow() ||
            now < maxOf(outgoingCallUiUntil, manualHoldUntil, postCallCooldownUntil)

    private fun hasIncomingCallDemand(): Boolean =
        hasActiveCall || (autoTurboEnabled && (phoneCallActive || hfpCallOrAudioActive))

    private fun callTrigger(): Trigger =
        if (hasActiveCall || phoneCallActive || hfpCallOrAudioActive) Trigger.INCOMING_CALL else Trigger.OUTGOING_CALL

    private fun requestUrgentCallConnect(trigger: Trigger) {
        turboTimers.cancel(turboIdleTimer)
        onSetupSkippedDesired(false)
        pendingCallReconnect = disconnecting
        if (disconnecting) {
            turboDisconnectDispatch?.set(true)
            if (trigger == Trigger.INCOMING_CALL) {
                disconnectWakeHeld = true
                holdCallWakeLock(DISCONNECT_FALLBACK_MS)
            }
            scheduleDisconnectFallback(URGENT_DISCONNECT_FALLBACK_MS)
            return
        }
        resetBackoff()
        startCheck(trigger)
    }

    private fun startPostCallCooldown() {
        sampledCallActive = false
        postCallCooldownUntil = clock.elapsedRealtime() + POST_CALL_COOLDOWN_MS
        scheduleTurboCheck()
    }

    private fun scheduleTurboCheck(minDelayMs: Long = 0L) {
        if (!autoTurboEnabled || !canCheck || disconnecting || hasTerminalRetryDiagnostic) return
        turboTimers.cancel(turboIdleTimer)
        if (hasActiveCall || phoneCallActive || hfpCallOrAudioActive) return
        val now = clock.elapsedRealtime()
        val remainingDemandMs = maxOf(outgoingCallUiUntil, manualHoldUntil, postCallCooldownUntil) - now
        val audioDelay = if (isAudioInCallNow()) {
            sampledCallActive = true
            ACTIVE_CALL_RECHECK_MS
        } else 0L
        turboTimers.schedule(maxOf(minDelayMs, remainingDemandMs, audioDelay), turboIdleTimer, Runnable {
            if (!autoTurboEnabled || !canCheck || disconnecting || inFlight != null) return@Runnable
            if (hasCallDemand()) scheduleTurboCheck()
            else startCheck(Trigger.TURBO_CHECK)
        })
    }

    private fun attemptTurboDisconnect(session: HfpProfileSession, address: String) {
        runProfileWork(operation = {
            val active = session.hasActiveCalls(address) || isAudioInCallNow()
            session.connectionState(address) to active
        }, session = session) { (state, active) ->
            if (inFlight != Trigger.TURBO_CHECK && hasCallDemand()) {
                probeThenConnect(session, address)
                return@runProfileWork
            }
            finishAttempt()
            when {
                active -> {
                    sampledCallActive = true
                    onSetupSkippedDesired(false)
                    if (state == BluetoothProfile.STATE_CONNECTED) setState(HfpAutoConnectState.CONNECTED)
                    scheduleTurboCheck(ACTIVE_CALL_RECHECK_MS)
                }
                hasCallDemand() -> scheduleTurboCheck()
                sampledCallActive -> startPostCallCooldown()
                state == BluetoothProfile.STATE_DISCONNECTED -> enterTurboIdle()
                state == BluetoothProfile.STATE_DISCONNECTING -> {
                    markDisconnecting()
                    scheduleDisconnectFallback(DISCONNECT_FALLBACK_MS)
                }
                state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_CONNECTING -> {
                    onSetupSkippedDesired(false)
                    markDisconnecting()
                    val dispatch = AtomicBoolean()
                    turboDisconnectDispatch = dispatch
                    runTurboDisconnectWork(session, operation = {
                        if (hasActiveCall || phoneCallActive || hfpCallOrAudioActive ||
                            session.hasActiveCalls(address) || isAudioInCallNow() ||
                            !dispatch.compareAndSet(false, true)
                        ) null else session.disconnect(address)
                    }) { result ->
                        if (result.getOrNull() == true) {
                            if (!pendingCallReconnect) scheduleDisconnectFallback(DISCONNECT_FALLBACK_MS)
                        } else {
                            val reconnect = pendingCallReconnect
                            cancelTurboDisconnect()
                            val rejected = result.isFailure || result.getOrNull() == false
                            setState(
                                HfpAutoConnectState.CONNECTED,
                                if (rejected) "Turbo disconnect unavailable" else null,
                                if (rejected) HfpDiagnosticReason.TURBO_DISCONNECT_UNAVAILABLE else HfpDiagnosticReason.NONE
                            )
                            if (reconnect) requestUrgentCallConnect(callTrigger())
                            else if (!rejected) {
                                sampledCallActive = true
                                scheduleTurboCheck(ACTIVE_CALL_RECHECK_MS)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun markDisconnecting() {
        disconnecting = true
        disconnectStartedAt = clock.elapsedRealtime()
        setState(HfpAutoConnectState.DISCONNECTING)
    }

    private fun scheduleDisconnectFallback(delayMs: Long) {
        turboTimers.schedule(delayMs, disconnectFallbackTimer, Runnable {
            val session = profile.session ?: return@Runnable
            val address = classicMac ?: return@Runnable
            runTurboDisconnectWork(session, operation = { session.connectionState(address) }) { result ->
                val state = result.getOrNull()
                when {
                    state == BluetoothProfile.STATE_DISCONNECTED -> onHfpProfileStateChanged(address, state)
                    state == BluetoothProfile.STATE_DISCONNECTING ||
                        clock.elapsedRealtime() - disconnectStartedAt < DISCONNECT_FALLBACK_MS -> {
                        scheduleDisconnectFallback(
                            if (pendingCallReconnect) URGENT_DISCONNECT_FALLBACK_MS else DISCONNECT_FALLBACK_MS
                        )
                    }
                    else -> {
                        val reconnect = pendingCallReconnect
                        cancelTurboDisconnect()
                        setState(HfpAutoConnectState.CONNECTED, "Turbo disconnect unverified", HfpDiagnosticReason.TURBO_DISCONNECT_UNVERIFIED)
                        if (reconnect || hasCallDemand()) requestUrgentCallConnect(callTrigger())
                    }
                }
            }
        })
    }

    private fun <T> runTurboDisconnectWork(
        session: HfpProfileSession,
        operation: () -> T,
        onResult: (Result<T>) -> Unit
    ) {
        val generation = turboDisconnectGeneration
        try {
            worker.execute {
                if (generation != turboDisconnectGeneration || profile.session !== session) return@execute
                val result = runCatching(operation)
                postToOwner(Runnable {
                    if (generation == turboDisconnectGeneration && disconnecting && canCheck) onResult(result)
                })
            }
        } catch (error: RejectedExecutionException) {
            onResult(Result.failure(error))
        }
    }

    private fun cancelTurboDisconnect() {
        turboDisconnectDispatch?.set(true)
        turboDisconnectDispatch = null
        turboDisconnectGeneration++
        turboTimers.cancel(disconnectFallbackTimer)
        disconnecting = false
        pendingCallReconnect = false
        if (disconnectWakeHeld) {
            disconnectWakeHeld = false
            holdCallWakeLock(0L)
        }
    }

    private fun clearTurboState() {
        turboTimers.cancel(turboIdleTimer)
        cancelTurboDisconnect()
        outgoingCallUiUntil = 0L
        manualHoldUntil = 0L
        postCallCooldownUntil = 0L
        hfpCallOrAudioActive = false
        phoneCallActive = false
        sampledCallActive = false
        onSetupSkippedDesired(false)
    }

    private fun enterTurboIdle() {
        finishAttempt()
        timers.cancel(automaticTimer)
        turboTimers.cancel(turboIdleTimer)
        aclUnverified = false
        classicAclConnected = false
        setState(HfpAutoConnectState.TURBO_IDLE)
        onSetupSkippedDesired(true)
    }

    private fun checkSession(session: HfpProfileSession, address: String) {
        if (inFlight == Trigger.TURBO_CHECK) {
            attemptTurboDisconnect(session, address)
        } else {
            probeThenConnect(session, address)
        }
    }

    private fun probeThenConnect(session: HfpProfileSession, address: String) {
        probe(session, address) { connected ->
            if (connected) {
                onVerified()
            } else {
                aclUnverified = false
                if (autoTurboEnabled && !hasCallDemand()) attemptTurboDisconnect(session, address)
                else connect(session, address)
            }
        }
    }

    private fun connect(session: HfpProfileSession, address: String) {
        if (!canContinue()) return
        val acquiredAt = clock.elapsedRealtime()
        val dispatch = AtomicBoolean()
        connectDispatch = dispatch
        coexistenceAcquiredAtMs = acquiredAt
        timers.schedule(COEXISTENCE_HOLD_MS, coexistenceTimer, Runnable { checkCoexistenceDeadline() })
        coexistence.acquire(coexistenceToken)
        if (inFlight == Trigger.INCOMING_CALL && hasIncomingCallDemand()) protectCallDeadline()
        setState(HfpAutoConnectState.CONNECTING)
        runProfileWork(
            operation = { dispatch.compareAndSet(false, true) && session.connect(address) },
            session = session,
            deadline = acquiredAt + COEXISTENCE_HOLD_MS
        ) { accepted ->
            if (!accepted) {
                connectAcceptedForCurrentAttempt = false
                failAttempt(HfpAutoConnectState.POLICY_FORBIDDEN, reason = HfpDiagnosticReason.POLICY_FORBIDDEN)
            } else {
                connectAcceptedForCurrentAttempt = true
                val verifyIn = (acquiredAt + CONNECT_VERIFY_DELAY_MS - clock.elapsedRealtime()).coerceAtLeast(0L)
                timers.schedule(verifyIn, attemptTimer, Runnable {
                    if (canContinue()) probe(session, address) { connected ->
                        if (connected) onVerified() else {
                            val dropReason = recordAcceptedConnectDrop()
                            failAttempt(HfpAutoConnectState.DISCONNECTED, reason = dropReason)
                        }
                    }
                })
            }
        }
    }

    private fun probe(session: HfpProfileSession, address: String, onResult: (Boolean) -> Unit) {
        lastProbeAt = clock.elapsedRealtime()
        val dispatchedAclEpoch = aclEpoch
        runProfileWork(
            operation = {
                if (autoTurboEnabled) session.connectionState(address) == BluetoothProfile.STATE_CONNECTED
                else session.probe(address)
            },
            session = session,
            deadline = coexistenceAcquiredAtMs?.plus(COEXISTENCE_HOLD_MS)
        ) { connected ->
            if (dispatchedAclEpoch == aclEpoch) {
                onResult(connected)
            } else {
                val trigger = inFlight
                finishAttempt()
                restartAfterClassicDisconnect(trigger)
            }
        }
    }

    private fun <T> runProfileWork(
        operation: () -> T,
        session: HfpProfileSession? = null,
        deadline: Long? = null,
        isBind: Boolean = false,
        onResult: (T) -> Unit
    ) {
        if (!canContinue()) return
        val id = attemptId
        val work = ProfileWork(
            operation,
            ProfileWork.Callbacks(
                currentTrigger = { inFlight.takeIf { id == attemptId } },
                isEligible = { trigger ->
                    val eligible = mayUseRadio(trigger) && (deadline == null || clock.elapsedRealtime() < deadline) &&
                        (session == null || profile.session === session)
                    eligible.takeIf { id == attemptId }
                },
                postToOwner = postToOwner,
                onResult = result@{ trigger, result ->
                    if (id != attemptId || !canContinue()) return@result
                    when {
                        result != null -> runOnOwner { onResult(result.getOrThrow()) }
                        session != null && profile.session !== session ->
                            onTransientProxyFailure("HFP profile changed")
                        trigger != inFlight &&
                            (inFlight == Trigger.INCOMING_CALL || inFlight == Trigger.OUTGOING_CALL) ->
                            runProfileWork(operation, session, deadline, isBind, onResult)
                        else -> {
                            pauseAttempt()
                            resumeEligibleChecks()
                        }
                    }
                }
            )
        )
        if (isBind) {
            // A blocked registration must only hold the operation and the clearable callbacks.
            bindWork?.detach()
            bindWork = work
            if (!bindWorker.tryExecute(work::prepareCompletion)) {
                stopWithError(HfpAutoConnectState.API_UNAVAILABLE, "HFP profile bind workers busy", HfpDiagnosticReason.API_UNAVAILABLE)
            }
            return
        }
        try {
            worker.execute(work)
        } catch (_: RejectedExecutionException) {
            stopWithError(HfpAutoConnectState.API_UNAVAILABLE, "HFP worker unavailable", HfpDiagnosticReason.API_UNAVAILABLE)
        }
    }

    private fun canContinue(): Boolean {
        val id = attemptId
        checkCoexistenceDeadline()
        val trigger = inFlight
        if (id != attemptId || trigger == null || !canCheck) return false
        if (mayUseRadio(trigger)) return true
        pauseAttempt()
        return false
    }

    private fun pauseAttempt() {
        val trigger = inFlight
        if (trigger != Trigger.MANUAL && trigger != Trigger.TURBO_CHECK) pendingInterruptedCheck = true
        when {
            waitingForProxy -> {
                if (trigger == Trigger.MANUAL) pendingManualReconnect = true
                finishAttempt()
                detachProfile()
                setState(HfpAutoConnectState.DISCONNECTED)
            }
            connectDispatch != null -> {
                if (!endConnectAttempt() && trigger == Trigger.MANUAL) pendingManualReconnect = true
            }
            else -> {
                if (trigger == Trigger.MANUAL) pendingManualReconnect = true
                finishAttempt()
                if (snapshot.state == HfpAutoConnectState.PROXY_CONNECTING) {
                    setState(HfpAutoConnectState.DISCONNECTED)
                }
            }
        }
        if (autoTurboEnabled && !hasCallDemand()) scheduleTurboCheck()
    }

    private fun endConnectAttempt(
        detail: String? = null,
        fallbackReason: HfpDiagnosticReason = HfpDiagnosticReason.NONE
    ): Boolean {
        // The worker claims the dispatch immediately before invoking connect. The owner can cancel it first.
        val started = connectDispatch?.getAndSet(true) == true
        if (started) {
            val dropReason = recordAcceptedConnectDrop()
            val effectiveReason = if (dropReason != HfpDiagnosticReason.NONE) dropReason else fallbackReason
            failAttempt(HfpAutoConnectState.DISCONNECTED, detail, effectiveReason)
        } else {
            connectAcceptedForCurrentAttempt = false
            finishAttempt()
            setState(HfpAutoConnectState.DISCONNECTED, detail, HfpDiagnosticReason.NONE)
        }
        return started
    }

    private fun recordAcceptedConnectDrop(): HfpDiagnosticReason {
        if (!connectAcceptedForCurrentAttempt) return HfpDiagnosticReason.NONE
        connectAcceptedForCurrentAttempt = false
        consecutiveAcceptedConnectDrops++
        return if (consecutiveAcceptedConnectDrops >= 2) {
            HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE
        } else {
            HfpDiagnosticReason.NONE
        }
    }

    private fun checkCoexistenceDeadline() {
        val acquiredAt = coexistenceAcquiredAtMs ?: return
        if (clock.elapsedRealtime() - acquiredAt >= COEXISTENCE_HOLD_MS) {
            if (!endConnectAttempt("HFP verification timed out", HfpDiagnosticReason.CONNECT_VERIFY_TIMEOUT)) {
                scheduleAutomaticCheck()
            }
        }
    }

    private fun protectCallDeadline() {
        // The Handler timer uses uptime, so keep the CPU awake for the remainder of a call's hold.
        val acquiredAt = coexistenceAcquiredAtMs ?: return
        val remaining = acquiredAt + COEXISTENCE_HOLD_MS - clock.elapsedRealtime()
        if (remaining > 0L) holdCallWakeLock(remaining)
    }

    private fun onVerified() {
        finishAttempt()
        aclUnverified = false
        consecutiveAcceptedConnectDrops = 0
        if (!exhausted) resetBackoff()
        setState(HfpAutoConnectState.CONNECTED, reason = HfpDiagnosticReason.NONE)
        onSetupSkippedDesired(false)
        scheduleTurboCheck(POST_CONNECT_IDLE_VERIFY_MS)
    }

    private fun runOnOwner(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            when (error) {
                is SecurityException -> stopWithError(HfpAutoConnectState.PERMISSION_DENIED, "Bluetooth access denied", HfpDiagnosticReason.MISSING_BLUETOOTH_CONNECT)
                is HfpApiUnavailableException, is ReflectiveOperationException, is UnsupportedOperationException ->
                    stopWithError(HfpAutoConnectState.API_UNAVAILABLE, error.message ?: "Bluetooth method unavailable", HfpDiagnosticReason.API_UNAVAILABLE)
                else -> {
                    if (inFlight == Trigger.ACL_VERIFICATION) finishAttempt()
                    else onTransientProxyFailure(error.javaClass.simpleName)
                }
            }
        } catch (_: LinkageError) {
            stopWithError(HfpAutoConnectState.API_UNAVAILABLE, "HFP method unavailable", HfpDiagnosticReason.API_UNAVAILABLE)
        }
    }

    private fun failAttempt(
        state: HfpAutoConnectState,
        detail: String? = null,
        reason: HfpDiagnosticReason = HfpDiagnosticReason.NONE
    ) {
        finishAttempt()
        if (!exhausted) {
            retryAt = clock.elapsedRealtime() + RETRY_DELAYS_MS[failures]
            failures++
        }
        val effectiveReason = when {
            reason == HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE -> HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE
            exhausted -> HfpDiagnosticReason.RETRY_LIMIT_REACHED
            reason != HfpDiagnosticReason.NONE -> reason
            else -> when (state) {
                HfpAutoConnectState.POLICY_FORBIDDEN -> HfpDiagnosticReason.POLICY_FORBIDDEN
                HfpAutoConnectState.API_UNAVAILABLE -> HfpDiagnosticReason.API_UNAVAILABLE
                HfpAutoConnectState.PERMISSION_DENIED -> HfpDiagnosticReason.MISSING_BLUETOOTH_CONNECT
                HfpAutoConnectState.NO_CLASSIC_BOND -> HfpDiagnosticReason.NO_CLASSIC_BOND
                else -> HfpDiagnosticReason.NONE
            }
        }
        setState(state, if (exhausted) "Retry limit reached" else detail, effectiveReason)
        scheduleAutomaticCheck()
        if (autoTurboEnabled && !exhausted && effectiveReason != HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE) {
            scheduleTurboCheck()
        } else if (autoTurboEnabled) {
            turboTimers.cancel(turboIdleTimer)
        }
    }

    private fun resetBackoff() {
        failures = 0
        retryAt = 0L
        wakeCheckAt = 0L
    }

    private fun stopWithError(state: HfpAutoConnectState, detail: String, reason: HfpDiagnosticReason) {
        val error = HfpAutoConnectSnapshot(state, detail, reason)
        terminalError = error
        closeProfile()
        updateSnapshot(error)
    }

    private fun finishAttempt() {
        val wasCallHold = inFlight == Trigger.INCOMING_CALL && coexistenceAcquiredAtMs != null
        bindWork?.detach()
        bindWork = null
        connectDispatch?.set(true)
        connectDispatch = null
        connectAcceptedForCurrentAttempt = false
        attemptId++
        inFlight = null
        waitingForProxy = false
        timers.cancel(attemptTimer)
        timers.cancel(coexistenceTimer)
        coexistenceAcquiredAtMs = null
        coexistence.release(coexistenceToken)
        if (wasCallHold) holdCallWakeLock(0L)
    }

    private fun closeProfile() {
        timers.cancel(automaticTimer)
        turboTimers.cancel(turboIdleTimer)
        cancelTurboDisconnect()
        if (autoTurboEnabled) onSetupSkippedDesired(false)
        finishAttempt()
        pendingInterruptedCheck = false
        aclUnverified = false
        classicMac = null
        classicAclConnected = false
        detachProfile()
    }

    private fun detachProfile() {
        battery.disconnect()
        if (!canCheck) {
            profile.close()
            return
        }
        val generation = availabilityGeneration
        profile.close {
            if (generation == availabilityGeneration && canCheck) {
                stopWithError(HfpAutoConnectState.API_UNAVAILABLE, "HFP profile cleanup unavailable", HfpDiagnosticReason.API_UNAVAILABLE)
            }
        }
    }

    private fun setState(state: HfpAutoConnectState, detail: String? = null, reason: HfpDiagnosticReason = HfpDiagnosticReason.NONE) =
        updateSnapshot(HfpAutoConnectSnapshot(state, detail, reason))

    private fun updateSnapshot(value: HfpAutoConnectSnapshot) {
        val session = profile.session
        val address = classicMac
        if (value.state == HfpAutoConnectState.CONNECTED && session != null && address != null) {
            battery.connected(session, address)
        } else {
            battery.disconnect()
        }
        if (snapshot == value) return
        snapshot = value
        publish(value)
    }

    companion object {
        const val POST_BLE_SETTLE_DELAY_MS = 8_000L
        const val SCREEN_ON_MIN_INTERVAL_MS = 10_000L
        const val CONNECT_VERIFY_DELAY_MS = 4_000L
        const val COEXISTENCE_HOLD_MS = 6_000L
        internal const val OUTGOING_CALL_UI_HOLD_MS = 45_000L
        private const val MANUAL_HOLD_MS = 60_000L
        private const val POST_CALL_COOLDOWN_MS = 12_000L
        private const val POST_CONNECT_IDLE_VERIFY_MS = 2_000L
        private const val ACTIVE_CALL_RECHECK_MS = 10_000L
        private const val DISCONNECT_FALLBACK_MS = 3_000L
        private const val URGENT_DISCONNECT_FALLBACK_MS = 600L
        private const val PROXY_BIND_TIMEOUT_MS = 6_000L
        private val RETRY_DELAYS_MS = longArrayOf(15_000L, 60_000L, 300_000L)

        // Share the cap across service restarts and reject submissions when both workers are blocked.
        val profileBindWorker = HfpProfileBindWorker(HfpProfileBindWorker.newExecutor())
    }
}
