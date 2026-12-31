package com.gw7.netbridge.health.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable

/** Android's standard, on-change wrist-contact signal. No polling or private sensor access. */
internal object OffBodySensor {
    fun observe(context: Context, allowed: () -> Boolean, onChange: (Boolean?, Long) -> Unit): Closeable? {
        if (!allowed()) return null
        val manager = context.getSystemService(SensorManager::class.java) ?: return null
        val sensor = manager.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT) ?: return null
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                if (allowed() && accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) onChange(null, SystemClock.elapsedRealtime())
            }
            override fun onSensorChanged(event: SensorEvent) {
                if (!allowed()) return
                val now = SystemClock.elapsedRealtimeNanos()
                if (event.timestamp <= 0L || event.timestamp > now || now-event.timestamp > 10_000_000_000L) return
                onChange(decode(event.values.firstOrNull()), event.timestamp / 1_000_000L)
            }
        }
        val registered = runCatching {
            allowed() && manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(Looper.getMainLooper()))
        }.getOrDefault(false)
        return if (registered) Closeable { manager.unregisterListener(listener) } else null
    }

    // Standard Android values: 0 = off-body, 1 = on-body. Unknown is not on-body.
    fun decode(value: Float?): Boolean? = when (value) { 0f -> false; 1f -> true; else -> null }
}

/** A single on-change event can remain in effect; repeated samples are not required. */
internal class WristContactWarning(private val holdMs: Long = 3_000L) {
    private var lastEventMs = -1L
    private var offSinceMs: Long? = null

    fun accept(onBody: Boolean?, eventMs: Long) {
        if (eventMs < 0L || eventMs < lastEventMs) return
        lastEventMs = eventMs
        if (onBody == false) {
            if (offSinceMs == null) offSinceMs = eventMs
        } else offSinceMs = null
    }

    fun active(nowMs: Long): Boolean = offSinceMs?.let { nowMs >= it && nowMs-it >= holdMs } == true
    fun clear() { lastEventMs = -1L; offSinceMs = null }
}
