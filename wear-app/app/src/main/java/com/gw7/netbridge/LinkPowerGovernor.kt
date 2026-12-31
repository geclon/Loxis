package com.gw7.netbridge

import com.gw7.netbridge.LinkPowerGear.ACTIVE_BURST
import com.gw7.netbridge.LinkPowerGear.DOZE_SLEEP
import com.gw7.netbridge.LinkPowerGear.INTERACTIVE_BALANCED
import com.gw7.netbridge.LinkPowerProtocol.FLAG_ADAPTIVE_BALANCED
import com.gw7.netbridge.LinkPowerProtocol.FLAG_ADAPTIVE_CONTROL_V1
import com.gw7.netbridge.LinkPowerProtocol.FLAG_ADAPTIVE_SLEEP
import com.gw7.netbridge.LinkPowerProtocol.FLAG_RAW_OBSERVATION
import com.gw7.netbridge.LinkPowerProtocol.FLAG_SLEEP_HIGH_LATENCY
import kotlin.random.Random

fun interface GattPriorityRequester {
    fun requestConnectionPriority(priority: Int): Boolean
}

fun interface LinkPowerFrameSender {
    fun sendLinkPowerFrame(frame: LinkPowerFrame)
}

fun interface TimeProvider {
    fun elapsedRealtime(): Long
}

interface TimerScheduler {
    fun schedule(delayMs: Long, token: Any, action: Runnable)
    fun cancel(token: Any)
}

interface PowerTimerScheduler : TimerScheduler {
    fun scheduleWakeupAt(deadlineMs: Long, token: Any, action: Runnable)
}

/** All entry points, frame delivery and timers run on the same owner thread. */
class LinkPowerGovernor(
    private val priorities: GattPriorityRequester,
    private val sender: LinkPowerFrameSender,
    private val clock: TimeProvider,
    private val timers: PowerTimerScheduler,
    private val epochSource: () -> Long = { Random.nextLong(1, 0x100000000L) },
    private val waitForWriteAttempt: Boolean = false,
    private val onLegacyFallback: () -> Unit = {},
    private val onPeerSessionLost: () -> Unit = {},
    private val onStateChanged: () -> Unit = {}
) {
    private data class Downshift(
        val frame: LinkPowerFrame,
        val previousDownshiftAt: Long?,
        val retried: Boolean = false
    )

    private data class BurstPriorityRetry(val deadlineMs: Long, val isFast: Boolean)

    var gear: LinkPowerGear = INTERACTIVE_BALANCED
        private set
    var observedIntervalMs: Float? = null
        private set
    var observedLatency: Int? = null
        private set
    private var observedTimeoutUnits: Int? = null
    private var lastValidObservation: LinkPowerBody.Obs? = null
    private var fastObservationCurrent = false
    private var priorityObservationInvalidated = false

    private var priorityRequestInFlight = false
    private var pendingPriorityGear: LinkPowerGear? = null
    private var priorityCallbackMayBeOrphaned = false
    private var burstPriorityRejectedWithoutObservation = false
    private var burstPriorityRetry: BurstPriorityRetry? = null
    private var burstPriorityRetries = 0
    private var consecutivePeripheralRejections = 0
    private var sleepBounceActive = false
    private var sleepBounceCooldownUntil = 0L
    private var epoch = 0L
    private var seq = 1
    private var flags = 0
    private var epochNegotiationRetries = 0
    private var peerSupportedAdaptiveOnLink = false
    private var awaitingCaps = false
    private var checkingFeatures = false
    private var postRollbackSuppressionUntilMs = 0L
    val isAdaptiveActive: Boolean get() = flags and FLAG_ADAPTIVE_CONTROL_V1 != 0
    internal val isRenegotiating: Boolean get() = awaitingCaps && (peerSupportedAdaptiveOnLink || checkingFeatures)
    internal val hasPendingPowerTransition: Boolean
        get() = pending != null || awaitingCaps || sleepBounceActive || pendingPriorityGear != null

    private var connected = false
    private var interactive = true
    private var deepIdle = false
    private var classicActive = false
    private var burstUntil = 0L
    private var idleSince = 0L
    private var demandReason = LinkPowerReason.INIT
    private var lastDownshiftAt: Long? = null
    private var busyUntil = 0L
    private var cooldownUntil = 0L
    private val failures = ArrayDeque<Long>()
    private var pending: Downshift? = null
    private var awaitingDownshiftAck = false
    private var immediateIntent: LinkPowerFrame? = null
    private var epochCheck: LinkPowerFrame? = null
    private var syncRetries = 0
    private var pendingSyncAfterFallback = false
    private val demandTimer = Any()
    private val burstPriorityRetryTimer = Any()
    private val sleepConfirmationTimer = Any()
    private val sleepBounceTimer = Any()
    private val ackTimer = Any()
    private val capsTimer = Any()
    private val syncRetryTimer = Any()

    fun onLinkEstablished(isInteractive: Boolean, isDeepIdle: Boolean, isClassicActive: Boolean = false) {
        onDisconnected()
        connected = true
        interactive = isInteractive
        deepIdle = isDeepIdle
        classicActive = isClassicActive
        idleSince = clock.elapsedRealtime()
        demandReason = LinkPowerReason.INIT
        burstUntil = idleSince + HOLD_BURST_MS
        requestBurstPriority()
        startEpoch()
        scheduleBurstPriorityRetry()
    }

    fun onGattServicesChanged() {
        if (connected) startEpoch()
    }

    fun onPeerProbe(checkFeatures: Boolean = false): Boolean {
        if (!connected || isAdaptiveActive || awaitingCaps || (!peerSupportedAdaptiveOnLink && !checkFeatures)) return false
        epochNegotiationRetries = 0
        startEpoch(checkFeatures)
        return true
    }

    internal fun verifyPeerEpoch() {
        if (!isAdaptiveActive) return
        // Reassert the current gear without replacing a power transition or
        // treating its ACK as a reason to change connection priority.
        val check = nextFrame(gear, LinkPowerBody.Intent(LinkPowerReason.INIT)) ?: return
        epochCheck = check
        sender.sendLinkPowerFrame(check)
    }

    fun onDisconnected() {
        connected = false
        consecutivePeripheralRejections = 0
        clearAdaptiveState()
        resetBurstPriorityRetry()
        peerSupportedAdaptiveOnLink = false
        postRollbackSuppressionUntilMs = 0L
        epochNegotiationRetries = 0
        gear = INTERACTIVE_BALANCED
        observedIntervalMs = null
        observedLatency = null
        observedTimeoutUnits = null
        lastValidObservation = null
        fastObservationCurrent = false
        priorityObservationInvalidated = false
        priorityRequestInFlight = false
        pendingPriorityGear = null
        priorityCallbackMayBeOrphaned = false
        burstPriorityRejectedWithoutObservation = false
        lastDownshiftAt = null
        busyUntil = 0L
        cooldownUntil = 0L
        failures.clear()
        onStateChanged()
    }

    private fun startEpoch(checkFeatures: Boolean = false) {
        val wasAdaptive = isAdaptiveActive
        clearAdaptiveState()
        if (wasAdaptive) restoreLegacyPriority()
        val candidate = epochSource()
        require(candidate in 1..0xffffffffL)
        epoch = if (candidate == epoch) candidate % 0xffffffffL + 1 else candidate
        seq = 1
        awaitingCaps = true
        checkingFeatures = checkFeatures
        if (!waitForWriteAttempt) scheduleCapsTimeout()
        val offered = if (checkFeatures) SUPPORTED_FLAGS or LinkPowerProtocol.FLAG_FEATURE_REPROBE else SUPPORTED_FLAGS
        sender.sendLinkPowerFrame(LinkPowerFrame(gear, epoch, seq++, LinkPowerBody.Hello(offered)))
        onStateChanged()
        if (wasAdaptive) onLegacyFallback()
    }

    private fun scheduleCapsTimeout() {
        val expectedEpoch = epoch
        timers.schedule(CAPS_TIMEOUT_MS, capsTimer, Runnable {
            if (!connected || epoch != expectedEpoch || !awaitingCaps) return@Runnable
            awaitingCaps = false
            onStateChanged()
        })
    }

    private fun clearAdaptiveState() {
        cancelSleepBounce()
        sleepBounceCooldownUntil = 0L
        timers.cancel(demandTimer)
        timers.cancel(capsTimer)
        timers.cancel(syncRetryTimer)
        timers.cancel(sleepConfirmationTimer)
        if (pendingPriorityGear == DOZE_SLEEP) clearPendingPriority()
        cancelDownshift()
        immediateIntent = null
        epochCheck = null
        syncRetries = 0
        pendingSyncAfterFallback = false
        busyUntil = 0L
        flags = 0
        awaitingCaps = false
    }

    private fun restoreLegacyPriority() {
        postRollbackSuppressionUntilMs = clock.elapsedRealtime() + POST_ROLLBACK_SUPPRESSION_MS
        if (burstPriorityRetry != null) return
        if (!isPeripheralBurstBackedOff) requestBurstPriority()
        scheduleBurstPriorityRetry()
    }

    private fun exitAdaptiveMode() {
        clearAdaptiveState()
        restoreLegacyPriority()
        onStateChanged()
        onLegacyFallback()
    }

    /** Handles valid legacy interval observations after an adaptive exit on this link. */
    internal fun shouldSuppressLegacyInterval(intervalUnits: Int): Boolean {
        if (intervalUnits <= KeepAliveIntervalCalculator.MAX_INTERVAL_15MS_UNITS ||
            clock.elapsedRealtime() >= postRollbackSuppressionUntilMs
        ) {
            postRollbackSuppressionUntilMs = 0L
            return false
        }
        return true
    }

    fun onFrame(frame: LinkPowerFrame) {
        if (!connected || frame.epoch != epoch) return
        when (val body = frame.body) {
            is LinkPowerBody.Caps -> {
                if (!awaitingCaps && !isAdaptiveActive) return
                // Initial CAPS, policy updates and unsolicited bits cannot reset controls.
                if (awaitingCaps && checkingFeatures && body.flags and LinkPowerProtocol.FLAG_FEATURE_REPROBE != 0) {
                    onPeerSessionLost()
                }
                val negotiated = body.flags and SUPPORTED_FLAGS
                if (negotiated and FLAG_ADAPTIVE_CONTROL_V1 == 0) {
                    peerSupportedAdaptiveOnLink = true
                    exitAdaptiveMode()
                    return
                }
                timers.cancel(capsTimer)
                epochNegotiationRetries = 0
                syncRetries = 0
                peerSupportedAdaptiveOnLink = true
                val firstCaps = awaitingCaps
                awaitingCaps = false
                flags = negotiated
                postRollbackSuppressionUntilMs = 0L
                // Android can publish the interval before HELLO completes, then stay silent.
                // Replay only once per handshake, never across a physical disconnect.
                if (firstCaps && flags and FLAG_RAW_OBSERVATION != 0) {
                    lastValidObservation?.let { nextFrame(gear, it)?.let(sender::sendLinkPowerFrame) }
                }
                onStateChanged()
                if (sleepBounceActive && flags and FLAG_ADAPTIVE_SLEEP == 0) {
                    finishSleepBounce()
                }
                if (gear == DOZE_SLEEP &&
                    (flags and FLAG_ADAPTIVE_SLEEP == 0 ||
                        sleepObservationViolatesPolicy(observedIntervalMs, observedLatency, observedTimeoutUnits))
                ) {
                    fallbackToBalanced()
                }
                scheduleBurstPriorityRetry()
                reevaluate()
            }
            is LinkPowerBody.Ack -> {
                val forCheck = body.ackedType == LinkPowerType.INTENT && frame.seq == epochCheck?.seq
                if (forCheck) epochCheck = null
                val pendingDownshift = pending?.takeIf {
                    awaitingDownshiftAck && frame.seq == it.frame.seq && body.ackedType == LinkPowerType.INTENT
                }
                val request = pendingDownshift?.frame
                if (body.result == LinkPowerAckResult.REJECTED_EPOCH) {
                    val forImmediateIntent = body.ackedType == LinkPowerType.INTENT && frame.seq == immediateIntent?.seq
                    val forHello = body.ackedType == LinkPowerType.HELLO && awaitingCaps && frame.seq == 1
                    val forObs = body.ackedType == LinkPowerType.OBS && isAdaptiveActive
                    if (request == null && !forCheck && !forImmediateIntent && !forHello && !forObs) return
                    val lostActiveEpoch = isAdaptiveActive
                    if (epochNegotiationRetries < MAX_EPOCH_NEGOTIATION_RETRIES) {
                        epochNegotiationRetries++
                        startEpoch()
                    } else {
                        exitAdaptiveMode()
                    }
                    // Notify once on loss, never on HELLO retries or CAPS refreshes.
                    if (lostActiveEpoch) onPeerSessionLost()
                    return
                }
                if (pendingDownshift == null || request == null) {
                    val matchedImmediate = immediateIntent?.takeIf {
                        body.ackedType == LinkPowerType.INTENT && frame.seq == it.seq
                    }
                    if (matchedImmediate != null) {
                        if (body.result == LinkPowerAckResult.BUSY &&
                            matchedImmediate.gear == INTERACTIVE_BALANCED &&
                            gear == INTERACTIVE_BALANCED &&
                            pendingSyncAfterFallback &&
                            syncRetries < MAX_SYNC_RETRIES
                        ) {
                            val reason = (matchedImmediate.body as? LinkPowerBody.Intent)?.reason
                                ?: LinkPowerReason.RECOVERY_FALLBACK
                            immediateIntent = null
                            scheduleSyncRetry(reason)
                        } else {
                            immediateIntent = null
                            timers.cancel(syncRetryTimer)
                            syncRetries = 0
                            pendingSyncAfterFallback = false
                            if (sleepBounceActive && matchedImmediate.gear == DOZE_SLEEP &&
                                body.result == LinkPowerAckResult.REJECTED_UNSUPPORTED
                            ) {
                                flags = flags and FLAG_ADAPTIVE_SLEEP.inv()
                                finishSleepBounce()
                            } else if (matchedImmediate.gear == ACTIVE_BURST &&
                                body.result == LinkPowerAckResult.ACCEPTED &&
                                hasBurstDemand() && !isObservedInPriorityRange(ACTIVE_BURST)
                            ) {
                                clearPendingBurstPriority()
                                cancelBurstPriorityRetry()
                                if (requestBurstPriority()) onStateChanged()
                            }
                        }
                    }
                    return
                }
                if (body.result == LinkPowerAckResult.ACCEPTED && frame.gear != request.gear) return
                cancelDownshift()
                when (body.result) {
                    LinkPowerAckResult.ACCEPTED -> {
                        if (request.gear == DOZE_SLEEP && flags and FLAG_ADAPTIVE_SLEEP == 0) {
                            fallbackToBalanced()
                        } else if (request.gear == DOZE_SLEEP &&
                            sleepObservationViolatesPolicy(
                                observedIntervalMs,
                                observedLatency,
                                observedTimeoutUnits
                            )
                        ) {
                            recordFailure()
                            fallbackToBalanced()
                        } else if (applyPriorityForGear(request.gear)) {
                            gear = request.gear
                            onStateChanged()
                        } else {
                            recordFailure()
                            if (request.gear == DOZE_SLEEP) fallbackToBalanced()
                        }
                    }
                    LinkPowerAckResult.BUSY -> {
                        // Peer holdoff or transient busy state must not burn flap/unstable failure budget.
                        lastDownshiftAt = pendingDownshift.previousDownshiftAt
                        busyUntil = clock.elapsedRealtime() + BUSY_RETRY_DELAY_MS
                    }
                    LinkPowerAckResult.REJECTED_UNSUPPORTED -> {
                        val unsupportedBit = when (request.gear) {
                            DOZE_SLEEP -> FLAG_ADAPTIVE_SLEEP
                            INTERACTIVE_BALANCED -> FLAG_ADAPTIVE_BALANCED
                            ACTIVE_BURST -> 0
                        }
                        flags = flags and unsupportedBit.inv()
                    }
                    LinkPowerAckResult.REJECTED_EPOCH -> Unit
                }
                reevaluate()
            }
            is LinkPowerBody.Wake -> {
                if (body.reason == LinkPowerReason.ROLLBACK) {
                    peerSupportedAdaptiveOnLink = true
                    exitAdaptiveMode()
                } else if (isAdaptiveActive) {
                    // A V1 traffic WAKE also serves as a keepalive for the existing burst hold.
                    holdActivity(body.reason, forceBurst = body.reason != LinkPowerReason.V1_TRAFFIC)
                }
            }
            else -> Unit
        }
    }

    fun onPowerState(isInteractive: Boolean, isDeepIdle: Boolean) {
        if (!connected) return
        val now = clock.elapsedRealtime()
        val screenTurnedOn = !interactive && isInteractive
        val screenTurnedOff = interactive && !isInteractive
        val hadBurstDemand = hasBurstDemand()
        if (screenTurnedOff) {
            idleSince = now
            burstUntil = minOf(burstUntil, now + SCREEN_OFF_BURST_CAP_MS)
            demandReason = LinkPowerReason.SCREEN_OFF
        }
        interactive = isInteractive
        deepIdle = isDeepIdle
        if (screenTurnedOn) {
            holdActivity(LinkPowerReason.SCREEN_ON, forceBurst = true, hadBurstDemand = hadBurstDemand)
            return
        }
        if (pending?.frame?.gear == DOZE_SLEEP &&
            (interactive || (!deepIdle && now < idleSince + IDLE_TO_SLEEP_DELAY_MS))
        ) {
            cancelDownshift()
            sendIntent(gear, LinkPowerReason.ROLLBACK)
        }
        reevaluate()
        if (screenTurnedOff) burstPriorityRetry?.let(::armBurstPriorityRetry)
    }

    fun notifyActivity(reason: LinkPowerReason) {
        if (reason == LinkPowerReason.SCREEN_ON && !interactive) {
            onPowerState(isInteractive = true, isDeepIdle = false)
            return
        }
        val hadBurstDemand = hasBurstDemand()
        if (reason == LinkPowerReason.SCREEN_ON) {
            deepIdle = false
        }
        holdActivity(reason, forceBurst = reason == LinkPowerReason.SCREEN_ON, hadBurstDemand = hadBurstDemand)
    }

    /** Health mailbox pull must wake from DOZE_SLEEP even when deepIdle && !interactive. */
    fun notifyHealthSyncActivity() {
        if (!connected) return
        val hadBurstDemand = hasBurstDemand()
        cancelSleepBounce()
        holdActivity(LinkPowerReason.V1_TRAFFIC, forceBurst = true, hadBurstDemand = hadBurstDemand, ignoreDeepIdle = true)
    }

    private fun holdActivity(
        reason: LinkPowerReason,
        forceBurst: Boolean,
        hadBurstDemand: Boolean = hasBurstDemand(),
        ignoreDeepIdle: Boolean = false
    ) {
        if (!connected) return
        if (!ignoreDeepIdle && deepIdle && !interactive && reason == LinkPowerReason.V1_TRAFFIC) return
        if (!interactive && (reason == LinkPowerReason.ANCS || reason == LinkPowerReason.AMS_MEDIA)) return
        val now = clock.elapsedRealtime()
        if (!hadBurstDemand) expireBurstDemand()
        val hold = when (reason) {
            LinkPowerReason.SCREEN_ON -> HOLD_SCREEN_ON_MS
            LinkPowerReason.ANCS, LinkPowerReason.AMS_MEDIA -> HOLD_NOTIFICATION_MS
            else -> HOLD_BURST_MS
        }
        burstUntil = maxOf(burstUntil, now + hold)
        idleSince = now
        demandReason = reason
        if (reason.isUrgentWake() || (!sleepBounceActive &&
                (forceBurst || pending != null || (gear != ACTIVE_BURST && burstPriorityRetry == null)))
        ) requestBurst(reason)
        if (isAdaptiveActive) scheduleBurstPriorityRetry()
        reevaluate()
    }

    fun setClassicRfcommActive(active: Boolean) {
        if (!connected || classicActive == active) return
        classicActive = active
        val wasDownshifting = pending != null
        cancelDownshift()
        if (active) {
            if (sleepBounceActive || gear == DOZE_SLEEP || pendingPriorityGear == DOZE_SLEEP) {
                cancelSleepBounce()
                requestBurst(LinkPowerReason.CLASSIC_RFCOMM)
            } else if (wasDownshifting) {
                sendIntent(ACTIVE_BURST, LinkPowerReason.CLASSIC_RFCOMM)
            }
        } else if (hasBurstDemand() && !isObservedInPriorityRange(ACTIVE_BURST)) {
            requestBurst(demandReason)
            scheduleBurstPriorityRetry()
        }
        reevaluate()
    }

    fun onConnectionUpdated(interval: Int, latency: Int, timeout: Int, status: Int) {
        if (!connected) return
        val completedPriorityGear = pendingPriorityGear
        // Android reports no request identifier and can omit callbacks for accepted requests.
        val isSleepRequestFailure = status != 0 && completedPriorityGear == DOZE_SLEEP &&
            !priorityCallbackMayBeOrphaned
        val isBurstUpdate = completedPriorityGear == ACTIVE_BURST ||
            (completedPriorityGear == null && hasBurstDemand() &&
                (gear == ACTIVE_BURST || burstPriorityRetry != null))
        val validInterval = interval.takeIf { it in 1..0xffff }
        val validLatency = latency.takeIf { it in 0 until LinkPowerProtocol.UNKNOWN_LATENCY }
        val validTimeout = timeout.takeIf { it in 1..0xffff }
        val observation = LinkPowerBody.Obs(
            LinkPowerProtocol.OBS_SOURCE_CONNECTION_UPDATED, status and 0xff,
            validInterval ?: 0, validLatency ?: LinkPowerProtocol.UNKNOWN_LATENCY, validTimeout ?: 0
        )
        if (status == 0 && validInterval != null) lastValidObservation = observation
        val intervalMs = validInterval?.times(1.25f)
        val violatesSleepPolicy = status == 0 &&
            sleepObservationViolatesPolicy(intervalMs, validLatency, validTimeout)
        // Use the effective interval so shorter intervals with peripheral latency can confirm sleep.
        val confirmsSleep = status == 0 && intervalMs != null && validLatency != null &&
            validTimeout != null && (validLatency + 1) * intervalMs > MAX_BALANCED_INTERVAL_MS &&
            !violatesSleepPolicy
        if (confirmsSleep) {
            consecutivePeripheralRejections = 0
            burstPriorityRetries = 0
        }
        val completesPriorityRequest = completedPriorityGear != DOZE_SLEEP || confirmsSleep || isSleepRequestFailure
        if (completesPriorityRequest) {
            priorityRequestInFlight = false
            pendingPriorityGear = null
        }
        if (status == 0) {
            if (completesPriorityRequest) priorityCallbackMayBeOrphaned = false
            observedIntervalMs = intervalMs
            observedLatency = validLatency
            observedTimeoutUnits = validTimeout
            priorityObservationInvalidated = false
            fastObservationCurrent = intervalMs != null && intervalMs <= 15f && validLatency == 0
            burstPriorityRejectedWithoutObservation = false
            onStateChanged()
        } else if (completedPriorityGear == ACTIVE_BURST && observedIntervalMs == null) {
            burstPriorityRejectedWithoutObservation = true
        }
        // Preserve the rejection cadence until a confirmed transition or an urgent wake.
        if (!isPeripheralBurstBackedOff && status != HCI_STATUS_PERIPHERAL_REJECTED) {
            consecutivePeripheralRejections = 0
        }
        if (!sleepBounceActive && status == 0 && fastObservationCurrent) {
            cancelBurstPriorityRetry()
            consecutivePeripheralRejections = 0
            if (hasBurstDemand() && requestBurstPriority()) publishRecoveredBurst()
        } else if (!sleepBounceActive && (isBurstUpdate || (status == 0 && validInterval != null))) {
            val wasBackedOff = isPeripheralBurstBackedOff
            if (isBurstUpdate && !wasBackedOff && status == HCI_STATUS_PERIPHERAL_REJECTED) {
                consecutivePeripheralRejections++
            }
            scheduleBurstPriorityRetry(reschedule = confirmsSleep || (!wasBackedOff && isPeripheralBurstBackedOff))
        }
        if (!isAdaptiveActive) return
        if (flags and FLAG_RAW_OBSERVATION != 0) {
            nextFrame(gear, observation)?.let(sender::sendLinkPowerFrame)
        }
        if (sleepBounceActive) {
            if (status == 0 && intervalMs != null && intervalMs >= 80f) finishSleepBounce()
        } else if (gear == DOZE_SLEEP) {
            when {
                isSleepRequestFailure -> failSleepConfirmation()
                violatesSleepPolicy -> failSleepConfirmation()
                confirmsSleep -> timers.cancel(sleepConfirmationTimer)
            }
        } else {
            maybeStartSleepBounce()
        }
    }

    private fun maybeStartSleepBounce() {
        val now = clock.elapsedRealtime()
        if (sleepBounceActive || classicActive || !isAdaptiveActive || flags and FLAG_ADAPTIVE_SLEEP == 0 ||
            gear != ACTIVE_BURST || !hasBurstDemand() || !isPeripheralBurstBackedOff ||
            observedIntervalMs?.let { it in 20f..50f } != true || now < sleepBounceCooldownUntil
        ) return

        sleepBounceActive = true
        sleepBounceCooldownUntil = now + SLEEP_BOUNCE_COOLDOWN_MS
        resetBurstPriorityRetry()
        clearPendingBurstPriority()
        timers.scheduleWakeupAt(now + SLEEP_BOUNCE_TIMEOUT_MS, sleepBounceTimer, Runnable(::finishSleepBounce))
        sendIntent(DOZE_SLEEP, LinkPowerReason.RECOVERY_FALLBACK)
        // Sending an intent can restart negotiation if the sequence budget was exhausted.
        if (!sleepBounceActive) return
        if (applyPriorityForGear(DOZE_SLEEP)) gear = DOZE_SLEEP
        onStateChanged()
    }

    private fun cancelSleepBounce() {
        if (!sleepBounceActive) return
        sleepBounceActive = false
        timers.cancel(sleepBounceTimer)
        if (immediateIntent?.gear == DOZE_SLEEP) immediateIntent = null
        if (pendingPriorityGear == DOZE_SLEEP) clearPendingPriority()
    }

    private fun finishSleepBounce() {
        if (!sleepBounceActive) return
        cancelSleepBounce()
        consecutivePeripheralRejections = 0
        resetBurstPriorityRetry()
        if (hasBurstDemand()) requestBurst(demandReason)
        reevaluate()
    }

    private fun sleepObservationViolatesPolicy(
        intervalMs: Float?,
        latency: Int?,
        timeoutUnits: Int?
    ): Boolean {
        val effectiveMs = if (intervalMs != null && latency != null) (latency + 1) * intervalMs else return false
        val maxEffectiveMs = if (flags and FLAG_SLEEP_HIGH_LATENCY != 0) {
            MAX_HIGH_LATENCY_SLEEP_EFFECTIVE_MS
        } else {
            MAX_STANDARD_SLEEP_EFFECTIVE_MS
        }
        val unsafeSupervision = timeoutUnits != null && timeoutUnits * 10f <= 2f * effectiveMs
        return unsafeSupervision || effectiveMs > maxEffectiveMs
    }

    /** The GATT writer can discard queued requests cancelled by a newer local decision. */
    internal fun isFrameCurrent(frame: LinkPowerFrame): Boolean {
        if (!connected || frame.epoch != epoch) return false
        return when (frame.type) {
            LinkPowerType.HELLO -> awaitingCaps
            LinkPowerType.INTENT -> frame == epochCheck || frame == pending?.frame ||
                (frame == immediateIntent && (!frame.isBurstDemandIntent() || hasBurstDemand()))
            LinkPowerType.OBS -> isAdaptiveActive
            else -> false
        }
    }

    private fun LinkPowerFrame.isBurstDemandIntent(): Boolean =
        gear == ACTIVE_BURST && body is LinkPowerBody.Intent && body.reason != LinkPowerReason.ROLLBACK

    private fun isObservedInPriorityRange(target: LinkPowerGear): Boolean {
        if (priorityRequestInFlight || priorityObservationInvalidated) return false
        val intervalMs = observedIntervalMs ?: return false
        val latency = observedLatency ?: return false
        return when (target) {
            ACTIVE_BURST -> fastObservationCurrent
            INTERACTIVE_BALANCED -> intervalMs in 30f..MAX_BALANCED_INTERVAL_MS && latency == 0
            DOZE_SLEEP -> intervalMs in 100f..125f && latency >= 2
        }
    }

    private fun applyPriorityForGear(target: LinkPowerGear): Boolean {
        if (isObservedInPriorityRange(target)) {
            if (target != DOZE_SLEEP) timers.cancel(sleepConfirmationTimer)
            return true
        }
        if (target == INTERACTIVE_BALANCED && !priorityRequestInFlight &&
            observedIntervalMs == null && burstPriorityRejectedWithoutObservation
        ) return true
        val started = priorities.requestConnectionPriority(target.androidPriority)
        if (started) {
            if (pendingPriorityGear != null && pendingPriorityGear != target) {
                priorityCallbackMayBeOrphaned = true
            }
            priorityRequestInFlight = true
            pendingPriorityGear = target
            if (target == DOZE_SLEEP) {
                consecutivePeripheralRejections = 0
                burstPriorityRetries = 0
                if (!sleepBounceActive) {
                    timers.schedule(SLEEP_CONFIRMATION_TIMEOUT_MS, sleepConfirmationTimer, Runnable {
                        if (pendingPriorityGear == DOZE_SLEEP) clearPendingPriority()
                        if (gear == DOZE_SLEEP) failSleepConfirmation()
                    })
                }
            } else {
                timers.cancel(sleepConfirmationTimer)
            }
            if (target != ACTIVE_BURST) fastObservationCurrent = false
            if (target != INTERACTIVE_BALANCED) burstPriorityRejectedWithoutObservation = false
        }
        return started
    }

    private fun hasBurstDemand(): Boolean = connected &&
        (!isAdaptiveActive || interactive || classicActive || clock.elapsedRealtime() < burstUntil)

    private val isPeripheralBurstBackedOff: Boolean
        get() = consecutivePeripheralRejections >= PERIPHERAL_REJECTION_THRESHOLD

    private fun resetBurstPriorityRetry() {
        cancelBurstPriorityRetry()
        burstPriorityRetries = 0
    }

    private fun cancelBurstPriorityRetry() {
        timers.cancel(burstPriorityRetryTimer)
        burstPriorityRetry = null
    }

    private fun clearPendingBurstPriority() {
        if (pendingPriorityGear == ACTIVE_BURST) clearPendingPriority()
    }

    private fun clearPendingPriority() {
        priorityCallbackMayBeOrphaned = true
        priorityRequestInFlight = false
        pendingPriorityGear = null
    }

    private fun expireBurstDemand() {
        resetBurstPriorityRetry()
        if (pendingPriorityGear == ACTIVE_BURST) {
            // An unconfirmed HIGH can still supersede the last observation.
            priorityObservationInvalidated = true
            clearPendingPriority()
        }
        if (immediateIntent?.isBurstDemandIntent() == true) immediateIntent = null
    }

    private fun scheduleBurstPriorityRetry(reschedule: Boolean = false) {
        if (sleepBounceActive || !hasBurstDemand() || isObservedInPriorityRange(ACTIVE_BURST) ||
            (burstPriorityRetry != null && !reschedule)
        ) return
        val delay = when {
            isPeripheralBurstBackedOff -> PERIPHERAL_REJECTED_RETRY_MS
            burstPriorityRetries >= MAX_BURST_PRIORITY_RETRIES -> SLOW_BURST_PRIORITY_RETRY_MS
            else -> BURST_PRIORITY_RETRY_MS
        }
        val retry = BurstPriorityRetry(clock.elapsedRealtime() + delay, delay == BURST_PRIORITY_RETRY_MS)
        burstPriorityRetry = retry
        armBurstPriorityRetry(retry)
    }

    private fun armBurstPriorityRetry(retry: BurstPriorityRetry) {
        val action = Runnable {
            if (burstPriorityRetry !== retry) return@Runnable
            burstPriorityRetry = null
            if (!hasBurstDemand()) {
                expireBurstDemand()
                return@Runnable
            }
            // Android accepting the request does not guarantee a connection-update callback.
            clearPendingBurstPriority()
            if (isObservedInPriorityRange(ACTIVE_BURST)) return@Runnable
            if (retry.isFast) burstPriorityRetries++
            if (requestBurstPriority()) publishRecoveredBurst()
            scheduleBurstPriorityRetry()
        }
        if (interactive) {
            val remainingMs = (retry.deadlineMs - clock.elapsedRealtime()).coerceAtLeast(0L)
            timers.schedule(remainingMs, burstPriorityRetryTimer, action)
        } else {
            timers.scheduleWakeupAt(retry.deadlineMs, burstPriorityRetryTimer, action)
        }
    }

    private fun publishRecoveredBurst() {
        sendIntent(ACTIVE_BURST, demandReason)
        onStateChanged()
    }

    private fun requestBurstPriority(): Boolean {
        if (!applyPriorityForGear(ACTIVE_BURST)) {
            scheduleBurstPriorityRetry()
            return false
        }
        val changed = gear != ACTIVE_BURST
        gear = ACTIVE_BURST
        if (isAdaptiveActive) scheduleBurstPriorityRetry()
        return changed
    }

    private fun requestBurst(reason: LinkPowerReason) {
        cancelDownshift()
        if (reason.isUrgentWake()) {
            cancelSleepBounce()
            if (reason == LinkPowerReason.CALL) sleepBounceCooldownUntil = 0L
            consecutivePeripheralRejections = 0
            resetBurstPriorityRetry()
            requestBurstPriority()
        } else if (isPeripheralBurstBackedOff) {
            scheduleBurstPriorityRetry()
        } else if (burstPriorityRetry == null && pendingPriorityGear != ACTIVE_BURST) {
            requestBurstPriority()
        }
        sendIntent(ACTIVE_BURST, reason)
        onStateChanged()
    }

    private fun LinkPowerReason.isUrgentWake(): Boolean =
        this == LinkPowerReason.SCREEN_ON || this == LinkPowerReason.CALL || this == LinkPowerReason.USER_ACTION

    private fun reevaluate() {
        timers.cancel(demandTimer)
        if (!connected || !isAdaptiveActive || classicActive || interactive || sleepBounceActive || pending != null) return
        val now = clock.elapsedRealtime()
        val sleepAllowed = flags and FLAG_ADAPTIVE_SLEEP != 0
        val sleepAt = if (deepIdle) now else idleSince + IDLE_TO_SLEEP_DELAY_MS
        if (now < burstUntil) {
            val needsEarlyBurstExpiry = burstPriorityRetry != null ||
                pendingPriorityGear == ACTIVE_BURST ||
                immediateIntent?.isBurstDemandIntent() == true
            val nextWakeAt = if (sleepAllowed && !deepIdle && !needsEarlyBurstExpiry && sleepAt > burstUntil) {
                sleepAt
            } else {
                burstUntil
            }
            scheduleEvaluation(nextWakeAt - now)
            return
        }
        expireBurstDemand()

        if (sleepAllowed && now < sleepAt) {
            scheduleEvaluation(sleepAt - now)
            return
        }
        val target = when {
            sleepAllowed -> DOZE_SLEEP
            flags and FLAG_ADAPTIVE_BALANCED != 0 -> INTERACTIVE_BALANCED
            else -> gear
        }

        if (gear == DOZE_SLEEP && target == INTERACTIVE_BALANCED) {
            fallbackToBalanced()
        }
        if (target.wire > gear.wire) {
            val allowedAt = maxOf(cooldownUntil, busyUntil, lastDownshiftAt?.plus(FLAP_INTERVAL_MS) ?: now)
            if (now < allowedAt) {
                scheduleEvaluation(allowedAt - now)
                return
            }
            val reason = when {
                target == DOZE_SLEEP && deepIdle -> LinkPowerReason.DOZE_IDLE
                target == DOZE_SLEEP -> LinkPowerReason.IDLE_TIMEOUT
                else -> demandReason
            }
            val frame = nextFrame(target, LinkPowerBody.Intent(reason)) ?: return
            timers.cancel(syncRetryTimer)
            immediateIntent = null
            syncRetries = 0
            pendingSyncAfterFallback = false
            transmitDownshift(Downshift(frame, lastDownshiftAt))
        }
    }

    private fun transmitDownshift(request: Downshift) {
        pending = request
        if (!waitForWriteAttempt) onFrameWriteAttempted(request.frame)
        sender.sendLinkPowerFrame(request.frame)
    }

    internal fun onFrameWriteAttempted(frame: LinkPowerFrame) {
        if (frame.type == LinkPowerType.HELLO && frame.epoch == epoch && awaitingCaps) {
            scheduleCapsTimeout()
            return
        }
        val request = pending?.takeIf { it.frame == frame } ?: return
        awaitingDownshiftAck = true
        if (!request.retried) lastDownshiftAt = clock.elapsedRealtime()
        timers.schedule(ACK_TIMEOUT_MS, ackTimer, Runnable {
            if (pending !== request) return@Runnable
            if (request.retried) {
                failDownshift()
            } else {
                transmitDownshift(request.copy(retried = true))
            }
        })
    }

    internal fun onFrameWriteFailed(frame: LinkPowerFrame, retriesExhausted: Boolean) {
        if (frame.type == LinkPowerType.HELLO && frame.epoch == epoch && awaitingCaps && retriesExhausted) {
            awaitingCaps = false
            timers.cancel(capsTimer)
            onStateChanged()
            return
        }
        if (frame == immediateIntent) {
            if (retriesExhausted) {
                immediateIntent = null
                if (connected && isAdaptiveActive && gear == INTERACTIVE_BALANCED &&
                    pendingSyncAfterFallback && syncRetries < MAX_SYNC_RETRIES
                ) {
                    val reason = (frame.body as? LinkPowerBody.Intent)?.reason ?: LinkPowerReason.RECOVERY_FALLBACK
                    scheduleSyncRetry(reason)
                } else {
                    syncRetries = 0
                    pendingSyncAfterFallback = false
                }
            }
            return
        }
        if (frame != pending?.frame) return
        timers.cancel(ackTimer)
        if (retriesExhausted) failDownshift()
    }

    private fun failDownshift() {
        cancelDownshift()
        recordFailure()
        sendIntent(gear, LinkPowerReason.ROLLBACK)
        reevaluate()
    }

    private fun cancelDownshift() {
        pending = null
        awaitingDownshiftAck = false
        timers.cancel(ackTimer)
    }

    private fun recordFailure() {
        val now = clock.elapsedRealtime()
        if (now < cooldownUntil) return
        while (failures.isNotEmpty() && now - failures.first() > UNSTABLE_WINDOW_MS) failures.removeFirst()
        failures.addLast(now)
        if (failures.size >= 3) {
            cooldownUntil = now + UNSTABLE_COOLDOWN_MS
            failures.clear()
        }
    }

    private fun fallbackToBalanced() {
        if (gear != INTERACTIVE_BALANCED &&
            applyPriorityForGear(INTERACTIVE_BALANCED)
        ) gear = INTERACTIVE_BALANCED
        pendingSyncAfterFallback = true
        sendIntent(INTERACTIVE_BALANCED, LinkPowerReason.RECOVERY_FALLBACK, keepFallbackSync = true)
        onStateChanged()
    }

    private fun failSleepConfirmation() {
        timers.cancel(sleepConfirmationTimer)
        recordFailure()
        fallbackToBalanced()
        reevaluate()
    }

    private fun scheduleEvaluation(delay: Long) {
        timers.schedule(delay, demandTimer, Runnable(::reevaluate))
    }

    private fun scheduleSyncRetry(reason: LinkPowerReason) {
        syncRetries++
        timers.schedule(BUSY_RETRY_DELAY_MS, syncRetryTimer, Runnable {
            if (!connected || !isAdaptiveActive || gear != INTERACTIVE_BALANCED) {
                syncRetries = 0
                pendingSyncAfterFallback = false
                return@Runnable
            }
            if (!pendingSyncAfterFallback) {
                syncRetries = 0
                return@Runnable
            }
            if (immediateIntent != null || pending != null) return@Runnable
            sendIntent(INTERACTIVE_BALANCED, reason, resetRetryBudget = false)
        })
    }

    private fun sendIntent(
        target: LinkPowerGear,
        reason: LinkPowerReason,
        resetRetryBudget: Boolean = true,
        keepFallbackSync: Boolean = !resetRetryBudget && pendingSyncAfterFallback
    ) {
        if (!isAdaptiveActive) return
        timers.cancel(syncRetryTimer)
        if (resetRetryBudget) {
            syncRetries = 0
            pendingSyncAfterFallback = keepFallbackSync
        }
        val frame = nextFrame(target, LinkPowerBody.Intent(reason)) ?: return
        immediateIntent = frame
        sender.sendLinkPowerFrame(frame)
    }

    private fun nextFrame(target: LinkPowerGear, body: LinkPowerBody): LinkPowerFrame? {
        if (seq >= 65000) {
            startEpoch()
            return null
        }
        return LinkPowerFrame(target, epoch, seq++, body)
    }

    companion object {
        private const val MAX_BALANCED_INTERVAL_MS = 50f
        private const val POST_ROLLBACK_SUPPRESSION_MS = 5_000L
        const val HOLD_SCREEN_ON_MS = 8_000L
        const val HOLD_BURST_MS = 8_000L
        const val HOLD_NOTIFICATION_MS = 2_000L
        const val BURST_PRIORITY_RETRY_MS = 1_250L
        const val MAX_BURST_PRIORITY_RETRIES = 3
        const val SLOW_BURST_PRIORITY_RETRY_MS = 5_000L
        const val PERIPHERAL_REJECTED_RETRY_MS = 10_000L
        private const val HCI_STATUS_PERIPHERAL_REJECTED = 0x1a
        private const val PERIPHERAL_REJECTION_THRESHOLD = 2
        const val SCREEN_OFF_BURST_CAP_MS = 3_000L
        const val IDLE_TO_SLEEP_DELAY_MS = 4_000L
        const val ACK_TIMEOUT_MS = 2_000L
        const val SLEEP_CONFIRMATION_TIMEOUT_MS = 5_000L
        const val SLEEP_BOUNCE_TIMEOUT_MS = 2_000L
        const val SLEEP_BOUNCE_COOLDOWN_MS = 60_000L
        const val CAPS_TIMEOUT_MS = 10_000L
        const val BUSY_RETRY_DELAY_MS = 5_000L
        const val FLAP_INTERVAL_MS = 15_000L
        const val UNSTABLE_WINDOW_MS = 60_000L
        const val UNSTABLE_COOLDOWN_MS = 300_000L
        const val MAX_EPOCH_NEGOTIATION_RETRIES = 3
        const val MAX_SYNC_RETRIES = 3
        const val MAX_STANDARD_SLEEP_EFFECTIVE_MS = 500f
        const val MAX_HIGH_LATENCY_SLEEP_EFFECTIVE_MS = 2_000f
        const val SUPPORTED_FLAGS = FLAG_ADAPTIVE_CONTROL_V1 or FLAG_RAW_OBSERVATION or
            FLAG_ADAPTIVE_BALANCED or FLAG_ADAPTIVE_SLEEP or FLAG_SLEEP_HIGH_LATENCY
    }
}
