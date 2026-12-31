package com.gw7.netbridge.health.background

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock

/** The samples carry only a comparable cumulative source and elapsed-time evidence. */
internal data class StillNapCandidate(
    val times: List<Long>,
    val step: StepWakeObservation,
    val revision: Long,
) {
    val streak get() = times.size

    data class Decision(val candidate: StillNapCandidate?, val reason: SleepReason)

    companion object {
        fun advance(previous: StillNapCandidate?, now: Long, revision: Long,
                    screenOff: Boolean, contactHrSaved: Boolean, step: StepWakeObservation?): Decision {
            if (!screenOff) return Decision(null, SleepReason.SCREEN_ON)
            if (!contactHrSaved) return Decision(null, SleepReason.NO_CONTACT_HR)
            if (step == null || step.scale == StepWakeScale.WHS_DELTA || step.count < 0 || !step.isFreshAt(now))
                return Decision(null, SleepReason.NO_FRESH_STEPS)
            fun first() = Decision(StillNapCandidate(listOf(now), step, revision), SleepReason.ACCUMULATING)
            if (previous == null || previous.revision != revision ||
                now - previous.times.last() !in 7 * 60_000L..18 * 60_000L) return first()
            val old = previous.step
            if (old.identity != step.identity || old.scale != step.scale ||
                old.scaleGeneration != step.scaleGeneration || step.observedElapsedMs <= old.observedElapsedMs ||
                step.count < old.count) return Decision(null, SleepReason.NO_FRESH_STEPS)
            if (step.count > old.count) return Decision(null, SleepReason.STEP_INCREASE)
            val times = previous.times.takeLast(2) + now
            val qualified = times.size == 3 && now - times.first() >= 20 * 60_000L
            return Decision(StillNapCandidate(if (qualified) times else times.takeLast(2), step, revision),
                if (qualified) SleepReason.QUALIFIED else SleepReason.ACCUMULATING)
        }
    }
}

/** Receives resets throughout a sample and while a streak exists. The sampling schedule owns all timing. */
internal object StillNapOwner {
    private var candidate: StillNapCandidate? = null
    private var generation = 0L
    private var registeredWith: Context? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> reset(SleepReason.SCREEN_ON)
                Intent.ACTION_POWER_CONNECTED -> reset(SleepReason.CHARGING)
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED ->
                    if (context.getSystemService(PowerManager::class.java).isPowerSaveMode) reset(SleepReason.POWER_SAVE)
                Intent.ACTION_TIME_CHANGED -> reset(SleepReason.CLOCK_MISMATCH)
                Intent.ACTION_TIMEZONE_CHANGED -> reset(SleepReason.ZONE_CHANGED)
            }
        }
    }

    @Synchronized fun generation() = generation
    @Synchronized fun isCurrent(expected: Long) = generation == expected

    @Synchronized fun reset(reason: SleepReason) {
        generation++
        if (candidate != null) SleepDiagnostics.logStillNap(0, false, reason)
        candidate = null
        unregister()
    }

    private fun unregister() {
        registeredWith?.unregisterReceiver(receiver)
        registeredWith = null
    }

    @Synchronized fun beginSample(context: Context, current: () -> Boolean): Long? {
        if (!current()) return null
        if (registeredWith != null) return generation
        val app = context.applicationContext
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        try {
            androidx.core.content.ContextCompat.registerReceiver(app, receiver, filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            registeredWith = app
            generation++
        } catch (_: RuntimeException) {
            reset(SleepReason.INELIGIBLE)
            return null
        }
        return generation
    }

    @Synchronized fun endSample(expected: Long) {
        if (generation == expected && candidate == null) unregister()
    }

    @Synchronized fun reject(expected: Long, reason: SleepReason, current: () -> Boolean) {
        if (generation == expected && current()) {
            if (candidate == null) SleepDiagnostics.logStillNap(0, false, reason)
            reset(reason)
        }
    }

    @Synchronized fun observe(context: Context, expected: Long, revision: Long,
                              screenOff: Boolean, hrSaved: Boolean, evidence: StepWakeEvidence?,
                              current: () -> Boolean): Boolean {
        if (generation != expected || registeredWith == null || !current()) return false
        val now = SystemClock.elapsedRealtime()
        val step = evidence?.observations?.firstOrNull { it.scale == StepWakeScale.HARDWARE && it.isFreshAt(now) }
            ?: evidence?.observations?.firstOrNull { it.scale == StepWakeScale.WHS_DAILY && it.isFreshAt(now) }
        val decision = StillNapCandidate.advance(candidate, now, revision, screenOff, hrSaved, step)
        if (decision.candidate == null) {
            reject(expected, decision.reason, current)
            return false
        }
        candidate = decision.candidate
        val app = context.applicationContext
        if (app.getSystemService(PowerManager::class.java).isInteractive) {
            reset(SleepReason.SCREEN_ON)
            return false
        }
        if (app.getSystemService(BatteryManager::class.java).isCharging) {
            reset(SleepReason.CHARGING)
            return false
        }
        if (decision.reason == SleepReason.QUALIFIED) return true
        SleepDiagnostics.logStillNap(decision.candidate.streak, false, decision.reason)
        return false
    }

    @Synchronized fun finish(expected: Long, current: () -> Boolean, reason: SleepReason,
                             triggered: Boolean) {
        if (generation != expected || !current()) return
        SleepDiagnostics.logStillNap(candidate?.streak ?: 0, triggered, reason)
        candidate = null
        reset(reason)
    }
}
