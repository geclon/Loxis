package com.gw7.netbridge

import android.app.AlarmManager
import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Schedules link-power timers and delivers their callbacks on the service's handler. */
internal class LinkPowerTimerScheduler(
    private val context: Context,
    private val handler: Handler,
    private val isInteractive: () -> Boolean,
    private val isDestroyed: () -> Boolean,
    private val onAlarmStarted: () -> Unit,
    private val onAlarmFinished: () -> Unit
) : PowerTimerScheduler {
    private val alarmListeners = mutableMapOf<Any, AlarmManager.OnAlarmListener>()

    val handlerTimers: TimerScheduler = object : TimerScheduler {
        override fun schedule(delayMs: Long, token: Any, action: Runnable) {
            cancel(token)
            handler.postDelayed(action, token, delayMs)
        }

        override fun cancel(token: Any) {
            handler.removeCallbacksAndMessages(token)
        }
    }

    // HFP turbo deadlines can use wakeup alarms while the screen is on.
    val wakeupTimers: TimerScheduler = object : TimerScheduler {
        override fun schedule(delayMs: Long, token: Any, action: Runnable) {
            if (delayMs < MIN_WAKEUP_DELAY_MS) {
                handlerTimers.schedule(delayMs, token, action)
            } else {
                scheduleWakeupAt(SystemClock.elapsedRealtime() + delayMs, token, action)
            }
        }

        override fun cancel(token: Any) = this@LinkPowerTimerScheduler.cancel(token)
    }

    override fun schedule(delayMs: Long, token: Any, action: Runnable) {
        if (isInteractive() || delayMs < MIN_WAKEUP_DELAY_MS) {
            cancel(token)
            handler.postDelayed(action, token, delayMs)
            return
        }
        scheduleWakeupAt(SystemClock.elapsedRealtime() + delayMs, token, action)
    }

    override fun scheduleWakeupAt(deadlineMs: Long, token: Any, action: Runnable) {
        cancel(token)
        val delayMs = (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        val fired = AtomicBoolean(false)
        val runOnce = Runnable {
            if (fired.compareAndSet(false, true)) {
                cancel(token)
                if (!isDestroyed()) action.run()
            }
        }
        handler.postDelayed(runOnce, token, delayMs)
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val windowLengthMs = minOf(delayMs / 2L, MAX_ALARM_WINDOW_MS).coerceAtLeast(1_000L)
        val alarmListener = object : AlarmManager.OnAlarmListener {
            override fun onAlarm() {
                if (alarmListeners[token] !== this) return
                alarmListeners.remove(token)
                if (!isDestroyed()) onAlarmStarted()
                runOnce.run()
                onAlarmFinished()
            }
        }
        alarmListeners[token] = alarmListener
        try {
            alarmManager.setWindow(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                deadlineMs,
                windowLengthMs,
                "NetBridge:LinkPower",
                alarmListener,
                handler
            )
        } catch (error: RuntimeException) {
            Log.w(TAG, "AlarmManager.setWindow failed for link power timer", error)
            if (alarmListeners[token] === alarmListener) {
                alarmListeners.remove(token)
            }
        }
    }

    override fun cancel(token: Any) {
        handlerTimers.cancel(token)
        alarmListeners.remove(token)?.let { listener ->
            runCatching { context.getSystemService(AlarmManager::class.java)?.cancel(listener) }
        }
    }

    fun cancelAlarms() {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        alarmListeners.values.forEach { listener ->
            runCatching { alarmManager?.cancel(listener) }
        }
        alarmListeners.clear()
    }

    companion object {
        private const val MIN_WAKEUP_DELAY_MS = 1_000L
        private const val MAX_ALARM_WINDOW_MS = 2_000L
        private const val TAG = "BleCentralKeepAlive"
    }
}
