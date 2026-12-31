package com.gw7.netbridge.health.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.sync.HealthRecord
import com.gw7.netbridge.health.sync.HealthWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

data class DaylightWindow(
    val startMs: Long,
    val endMs: Long,
    val daylightMinutes: Double,
    val luxMedian: Double,
    val sampleCount: Int,
) {
    fun toHealthRecord(): HealthRecord {
        val id = UUID.nameUUIDFromBytes(
            ("loxis.daylight.v1/$startMs/$endMs/$sampleCount").toByteArray(StandardCharsets.UTF_8)
        ).toString()
        return HealthRecord(
            id = id,
            kind = HealthWire.DAYLIGHT_V1,
            startMs = startMs,
            endMs = endMs,
            values = linkedMapOf(
                "daylightMinutes" to daylightMinutes,
                "luxMedian" to luxMedian,
                "sampleCount" to sampleCount.toDouble(),
            ),
            source = "wear",
            quality = "measured",
        )
    }
}

/**
 * Pure outdoor daylight accumulator.
 * - Counts intervals where lux >= 1000f (outdoor daylight convention).
 * - Caps any single inter-sample step at maxStepMs (2 min) so screen-off or pocket gaps
 *   never inflate daylight minutes.
 * - Emits completed windows once accumulated daylight >= minFlushMinutes (1.0 min).
 */
class DaylightAccumulator(
    private val luxThreshold: Float = OUTDOOR_LUX_THRESHOLD,
    private val maxStepMs: Long = MAX_STEP_MS,
    private val minFlushMinutes: Double = MIN_FLUSH_MINUTES,
) {
    private var lastSampleMs: Long? = null
    private var lastWasDaylight: Boolean = false
    private var windowStartMs: Long? = null
    private var windowEndMs: Long? = null
    private var accumulatedMs: Long = 0L
    private val daylightLuxSamples = mutableListOf<Double>()

    fun onSample(lux: Float, timestampMs: Long): DaylightWindow? {
        if (!lux.isFinite() || lux < 0f || timestampMs <= 0L) return null
        val isDaylight = lux >= luxThreshold
        val prevMs = lastSampleMs
        if (prevMs != null && timestampMs > prevMs) {
            val stepMs = (timestampMs - prevMs).coerceAtMost(maxStepMs)
            if (isDaylight && lastWasDaylight) {
                if (windowStartMs == null) windowStartMs = prevMs
                accumulatedMs += stepMs
                windowEndMs = timestampMs
                daylightLuxSamples += lux.toDouble().coerceAtMost(MAX_RECORDED_LUX)
            }
        } else if (isDaylight && windowStartMs == null) {
            windowStartMs = timestampMs
            daylightLuxSamples += lux.toDouble().coerceAtMost(MAX_RECORDED_LUX)
        }
        lastSampleMs = timestampMs
        lastWasDaylight = isDaylight

        if (!isDaylight && accumulatedMs >= (minFlushMinutes * 60_000.0).toLong()) {
            return drainWindow()
        }
        return null
    }

    fun flush(): DaylightWindow? {
        if (accumulatedMs < (minFlushMinutes * 60_000.0).toLong()) return null
        return drainWindow()
    }

    fun reset() {
        lastSampleMs = null
        lastWasDaylight = false
        windowStartMs = null
        windowEndMs = null
        accumulatedMs = 0L
        daylightLuxSamples.clear()
    }

    private fun drainWindow(): DaylightWindow? {
        val start = windowStartMs ?: return null
        val end = windowEndMs ?: return null
        if (end <= start || daylightLuxSamples.isEmpty()) {
            clearWindow()
            return null
        }
        val minutes = (accumulatedMs / 60_000.0).coerceIn(0.001, 1_440.0)
        val sorted = daylightLuxSamples.sorted()
        val median = if (sorted.size % 2 == 1) {
            sorted[sorted.size / 2]
        } else {
            (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
        }
        val count = daylightLuxSamples.size
        clearWindow()
        return DaylightWindow(
            startMs = start,
            endMs = end,
            daylightMinutes = minutes,
            luxMedian = median,
            sampleCount = count,
        )
    }

    private fun clearWindow() {
        windowStartMs = null
        windowEndMs = null
        accumulatedMs = 0L
        daylightLuxSamples.clear()
    }

    companion object {
        const val OUTDOOR_LUX_THRESHOLD = 1000f
        const val MAX_STEP_MS = 120_000L
        const val MIN_FLUSH_MINUTES = 1.0
        private const val MAX_RECORDED_LUX = 200_000.0
    }
}

/**
 * Low-power non-wakeup ambient light daylight tracker.
 * Separate explicit opt-in preference (default false); never silently enabled.
 */
object DaylightTracker {
    private const val PREFS_NAME = "loxis_daylight_prefs_v1"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TODAY_DAY = "todayDay"
    private const val KEY_TODAY_MINUTES = "todayMinutes"
    private const val SAMPLING_PERIOD_US = 10_000_000 // 10 s
    private const val MAX_REPORT_LATENCY_US = 60_000_000 // 60 s hardware batching

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeManager: SensorManager? = null
    private var activeListener: SensorEventListener? = null
    private var activeContext: Context? = null
    private var handlerThread: HandlerThread? = null
    private var listenerHandler: Handler? = null
    private val accumulator = DaylightAccumulator()

    fun isSupported(context: Context): Boolean =
        context.applicationContext.getSystemService(SensorManager::class.java)
            ?.let { findLightSensor(it) != null } == true

    private fun findLightSensor(manager: SensorManager): Sensor? =
        manager.getDefaultSensor(Sensor.TYPE_LIGHT, false)
            ?: manager.getDefaultSensor(Sensor.TYPE_LIGHT)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        val app = context.applicationContext
        if (!enabled) {
            prefs(app).edit().putBoolean(KEY_ENABLED, false).apply()
            stop()
            return true
        }
        prefs(app).edit().putBoolean(KEY_ENABLED, true).apply()
        val started = startIfEnabled(app)
        if (!started) {
            prefs(app).edit().putBoolean(KEY_ENABLED, false).apply()
        }
        return started
    }

    fun startIfEnabled(context: Context): Boolean {
        val app = context.applicationContext
        if (!isEnabled(app)) return false
        synchronized(lock) {
            if (activeListener != null) return true
            val manager = app.getSystemService(SensorManager::class.java) ?: return false
            val sensor = findLightSensor(manager) ?: return false
            accumulator.reset()
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val lux = event.values.firstOrNull() ?: return
                    val window = synchronized(lock) {
                        accumulator.onSample(lux, System.currentTimeMillis())
                    }
                    if (window != null) persistWindow(app, window)
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            val handler = ensureHandler()
            val ok = runCatching {
                manager.registerListener(listener, sensor, SAMPLING_PERIOD_US, MAX_REPORT_LATENCY_US, handler)
            }.getOrDefault(false) || runCatching {
                manager.registerListener(listener, sensor, SAMPLING_PERIOD_US, handler)
            }.getOrDefault(false)
            if (ok) {
                activeManager = manager
                activeListener = listener
                activeContext = app
            }
            return ok
        }
    }

    private fun ensureHandler(): Handler {
        listenerHandler?.let { return it }
        val thread = HandlerThread("LoxisDaylight", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        val handler = Handler(thread.looper)
        handlerThread = thread
        listenerHandler = handler
        return handler
    }

    fun stop() {
        val pending: Pair<Context, DaylightWindow>? = synchronized(lock) {
            val listener = activeListener
            val manager = activeManager
            val ctx = activeContext
            if (listener != null && manager != null) {
                runCatching { manager.unregisterListener(listener) }
            }
            activeListener = null
            activeManager = null
            activeContext = null
            handlerThread?.quitSafely()
            handlerThread = null
            listenerHandler = null
            val window = accumulator.flush()
            accumulator.reset()
            if (ctx != null && window != null) ctx to window else null
        }
        if (pending != null) persistWindow(pending.first, pending.second)
    }

    fun todayMinutes(context: Context, nowMs: Long = System.currentTimeMillis()): Double {
        val p = prefs(context)
        val today = dayKey(nowMs)
        return if (p.getString(KEY_TODAY_DAY, null) == today) {
            p.getFloat(KEY_TODAY_MINUTES, 0f).toDouble()
        } else 0.0
    }

    fun clear(context: Context) {
        stop()
        prefs(context).edit().clear().apply()
    }

    private fun persistWindow(context: Context, window: DaylightWindow) {
        if (!isEnabled(context)) return
        scope.launch {
            val store = HealthRecordStore(context)
            if (!store.settings().enabled || !isEnabled(context)) return@launch
            val record = window.toHealthRecord()
            if (store.append(record)) {
                addTodayMinutes(context, window.daylightMinutes, window.endMs)
            }
        }
    }

    private fun addTodayMinutes(context: Context, deltaMinutes: Double, nowMs: Long) {
        val p = prefs(context)
        val today = dayKey(nowMs)
        val current = if (p.getString(KEY_TODAY_DAY, null) == today) {
            p.getFloat(KEY_TODAY_MINUTES, 0f).toDouble()
        } else 0.0
        val updated = (current + deltaMinutes).coerceAtMost(1_440.0).toFloat()
        p.edit().putString(KEY_TODAY_DAY, today).putFloat(KEY_TODAY_MINUTES, updated).apply()
    }

    private fun dayKey(nowMs: Long): String =
        Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
