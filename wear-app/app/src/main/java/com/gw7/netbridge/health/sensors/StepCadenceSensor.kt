package com.gw7.netbridge.health.sensors

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.Closeable
import kotlin.math.roundToInt

/** Standard Android step events only. Google private type 131087's units are not validated. */
internal object StepCadenceSensor {
    fun observe(context: Context, allowed: () -> Boolean, onStep: (Boolean, Long, Int) -> Unit): Closeable? {
        fun granted() = allowed() && context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED
        if (!granted()) return null
        val manager = context.getSystemService(SensorManager::class.java) ?: return null
        for (type in listOf(Sensor.TYPE_STEP_DETECTOR, Sensor.TYPE_STEP_COUNTER)) {
            val sensor = manager.getDefaultSensor(type) ?: continue
            val counter = type == Sensor.TYPE_STEP_COUNTER
            val listener = object : SensorEventListener {
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                override fun onSensorChanged(event: SensorEvent) {
                    if (!granted()) return
                    val value = event.values.firstOrNull() ?: return
                    val now = SystemClock.elapsedRealtimeNanos()
                    if (event.timestamp <= 0L || event.timestamp > now || now-event.timestamp > 10_000_000_000L) return
                    if (counter) {
                        // A float cannot encode all integers beyond this point.
                        if (!value.isFinite() || value < 0 || value >= 16_777_216f || value != value.toInt().toFloat()) return
                        onStep(true, event.timestamp / 1_000_000L, value.toInt())
                    } else if (value == 1f) {
                        onStep(false, event.timestamp / 1_000_000L, 1)
                    }
                }
            }
            val registered = runCatching {
                granted() && manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(Looper.getMainLooper()))
            }.getOrDefault(false)
            if (registered) return Closeable { manager.unregisterListener(listener) }
        }
        return null
    }
}

/** Monotonic rolling cadence from genuine steps; no interpolation of individual step times. */
internal class RollingStepCadence {
    private data class Sample(val timeMs: Long, val count: Long)
    private val samples = ArrayDeque<Sample>()
    private var routeCounter: Boolean? = null
    private var total = 0L
    private var segmentStartMs = Long.MAX_VALUE

    fun reset(startMs: Long = Long.MAX_VALUE) {
        samples.clear()
        total = 0L
        routeCounter = null
        segmentStartMs = startMs
    }

    fun accept(counter: Boolean, timeMs: Long, count: Int) {
        if (timeMs < segmentStartMs || count < 0 || !counter && count != 1) return
        val old = samples.lastOrNull()
        if (old != null && timeMs <= old.timeMs) return
        if (routeCounter != counter || old != null && (timeMs-old.timeMs > WINDOW_MS ||
                counter && count.toLong() < old.count)) {
            reset(timeMs)
        }
        if (counter && samples.lastOrNull()?.count == count.toLong()) return
        routeCounter = counter
        total = if (counter) count.toLong() else total+1
        samples.addLast(Sample(timeMs, total))
        while (samples.size > 1 && timeMs-samples.first().timeMs > WINDOW_MS) samples.removeFirst()
    }

    fun stepsPerMinute(nowMs: Long): Int? {
        val last = samples.lastOrNull() ?: return null
        if (nowMs-last.timeMs !in 0L..STALE_MS) return null
        val first = samples.first()
        val count = last.count-first.count
        val dt = last.timeMs-first.timeMs
        if (count < 2L || dt < 400L) return null
        // Large counter bursts outside physiological bounds are not cadence.
        return (count*60_000.0/dt).takeIf { it in 15.0..300.0 }?.roundToInt()
    }

    companion object {
        private const val WINDOW_MS = 8_000L
        private const val STALE_MS = 3_000L
    }
}
