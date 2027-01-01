package com.gw7.netbridge.health.background

import android.util.Log
import com.gw7.netbridge.diagnostics.WearDiagnosticLog
import com.gw7.netbridge.health.ipc.NightTerminalOutcome
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import kotlin.math.sqrt

internal enum class SleepReason {
    ACCEPTED, NO_ACTIVITY_GRANT, UNSUPPORTED_ASLEEP, NO_REGISTRATION, REGISTRATION_PENDING,
    REGISTRATION_CHANGED, BEFORE_REGISTRATION, BEFORE_GRANT, CONSENT_CHANGED, BOOT_CHANGED,
    ZONE_CHANGED, CLOCK_MISMATCH, FUTURE_EVENT, EVENT_TOO_OLD, WRITER_EXPIRED, REPLAY,
    WAKE_FENCE, PAUSED, POWER_SAVE, LOW_BATTERY, CHARGING, MANUAL_BUSY, ALREADY_RUNNING,
    NO_FRESH_STEPS, STEP_INCREASE, NO_CONTACT_HR, SCREEN_ON, FGS_DENIED, PROVIDER_FAILED,
    ACCUMULATING, QUALIFIED_NO_SLEEP_PROOF, QUALIFIED, INELIGIBLE, NO_SLEEP_PROOF, NO_BODY_GRANT,
    START_REQUESTED, PROVIDERS_REGISTERED
}

internal enum class WhsRegistrationResult { REUSED, REGISTERED, CLEARED, FAILED, UNSUPPORTED_ASLEEP, NO_ACTIVITY_GRANT }

internal enum class OvernightRequest { START_REQUESTED, ALREADY_ACTIVE, REJECTED }

/** Debug-only aggregates. No individual sensor values leave the capture. */
internal class SleepDiagnostics {
    private val diagnosticGeneration = WearDiagnosticLog.healthGeneration()
    private var accBatches = 0L
    private var accSamples = 0L
    private var maxBatchSamples = 0
    private var accMaxLagMs = 0L
    private var maxCallbackGapMs = 0L
    private var lastCallback: Long? = null
    private var qualifiedEpochs = 0
    private var totalEpochs = 0
    private var restCount = 0L
    internal var restMagnitudeMean = 0.0
        private set
    private var restM2 = 0.0
    internal val restMagnitudeSD
        get() = if (restCount > 1) sqrt(restM2 / (restCount - 1)) else 0.0

    var preSource: SensorSource? = null
    var motionRegistrations = 0
    var activeEpochs = 0
    // Aggregate terminal reason only. No event times, identifiers, pulse or raw motion.
    var completionReason = "interrupted"
    var endState = SleepV2State.INTERRUPTED
    var wakeDisposition = "failed"
    var powerSave = false

    companion object {
        private val enabled get() = com.gw7.netbridge.BuildConfig.DEBUG ||
            com.gw7.netbridge.BuildConfig.ENABLE_SLEEP_DIAGNOSTICS

        private inline fun emit(generation: Long? = null, message: () -> String) {
            if (enabled) {
                val text = message()
                WearDiagnosticLog.sleepAggregate(text, generation ?: WearDiagnosticLog.healthGeneration())
                Log.i("LoxisSleepDiag", text)
            }
        }

        fun logWhsReconcile(activityGranted: Boolean, bodyGranted: Boolean, asleepSupported: Boolean,
                            watchActivity: Boolean, result: WhsRegistrationResult) = emit {
            "whsReconcile activityGranted=$activityGranted bodyGranted=$bodyGranted asleepSupported=$asleepSupported " +
                "watchActivity=$watchActivity registration=$result"
        }

        fun logWhsActivity(kind: ActivityTransitionKind, ageMs: Long, authOk: Boolean, changed: Boolean,
                           request: OvernightRequest, reason: SleepReason) = emit {
            "whsActivity state=$kind ageMin=${ageMs / 60_000L} authOk=$authOk changed=$changed request=$request reason=$reason"
        }

        fun logStillNap(streak: Int, triggered: Boolean, reason: SleepReason) = emit {
            "stillNap streak=$streak triggered=$triggered reason=$reason"
        }

        fun logSleepAdmission(mode: AutomaticSleepMode?, result: SleepReason) = emit {
            "sleepAdmission mode=$mode result=$result"
        }

        fun logPreparation(source: SensorSource, registrations: Int, drain: NightTerminalOutcome?, powerSave: Boolean) {
            emit { "preSource=$source preRegistrations=$registrations preDrain=$drain powerSave=$powerSave" }
        }
    }

    var hrDrain: NightTerminalOutcome? = null
    var accDrain: NightTerminalOutcome? = null
    var drainMs = 0L

    fun batch(now: Long, samples: List<SensorSample>) {
        callback(now, samples.size, samples.minOfOrNull { it.timestampMs })
    }

    fun callback(now: Long, count: Int, oldest: Long?) {
        accBatches++
        accSamples += count
        maxBatchSamples = maxOf(maxBatchSamples, count)
        oldest?.let { accMaxLagMs = maxOf(accMaxLagMs, now - it) }
        lastCallback?.let { maxCallbackGapMs = maxOf(maxCallbackGapMs, now - it) }
        lastCallback = now
    }

    fun epoch(epoch: SleepEpoch?, variance: Double?) {
        totalEpochs++
        if (variance == null) return
        qualifiedEpochs++
        if (variance >= 0.25) return
        epoch?.rawMagnitudes { magnitude ->
            restCount++
            val delta = magnitude - restMagnitudeMean
            restMagnitudeMean += delta / restCount
            restM2 += delta * (magnitude - restMagnitudeMean)
        }
    }

    fun log(grid: SleepEpochGrid, elapsedDeltaMs: Long, uptimeDeltaMs: Long, now: Long) {
        emit(diagnosticGeneration) { "motionSource=${grid.motionSource} hrProfile=${grid.policy.hr} " +
            "accBatches=$accBatches accSamples=$accSamples maxBatchSamples=$maxBatchSamples " +
            "accMaxLagMs=$accMaxLagMs maxCallbackGapMs=$maxCallbackGapMs " +
            "accQualifiedEpochs=$qualifiedEpochs totalEpochs=$totalEpochs accExpired=${grid.expiredMotion} " +
            "lateIbi=${grid.lateIbi} hrMaxLagMs=${grid.maxHrLagMs} hrAtRisk=${grid.hrAtRisk(now)} " +
            "elapsedDeltaMs=$elapsedDeltaMs uptimeDeltaMs=$uptimeDeltaMs " +
            "preSource=$preSource motionRegistrations=$motionRegistrations activeEpochs=$activeEpochs " +
            "endState=$endState completionReason=$completionReason wakeDisposition=$wakeDisposition powerSave=$powerSave " +
            "hrDrain=$hrDrain accDrain=$accDrain drainMs=$drainMs" }
    }
}
