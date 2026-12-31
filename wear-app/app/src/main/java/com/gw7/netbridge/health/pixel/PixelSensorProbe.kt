package com.gw7.netbridge.health.pixel

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/** Only publicly enumerated sensors. The exact vendor type AND string must agree. */
internal object PixelProbeSensors {
    const val HEART_RATE_EXTENDED = 131086
    const val SKIN_TEMPERATURE = 65555
    const val STEP_CADENCE = 131087
    const val HEART_RATE_PERMISSION = "android.permission.health.READ_HEART_RATE"
    const val TEMPERATURE_PERMISSION = "android.permission.health.READ_SKIN_TEMPERATURE"
    const val BACKGROUND_PERMISSION = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
    const val LEGACY_BACKGROUND_PERMISSION = "android.permission.BODY_SENSORS_BACKGROUND"

    enum class Candidate(val type: Int, val vendorString: String?, val label: String, val capability: String?) {
        HEART(Sensor.TYPE_HEART_RATE, null, "Heart rate", null),
        EXTENDED(HEART_RATE_EXTENDED, "com.google.sensor.heart_rate_extended", "Extended heart rate", "heartRateExtended"),
        TEMPERATURE(SKIN_TEMPERATURE, "com.google.sensor.skin_temperature", "Skin temperature", "publicSkinTemp"),
        CADENCE(STEP_CADENCE, "com.google.sensor.step_cadence", "Step cadence", "stepCadence"),
        OFF_BODY(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT, null, "Off-body", "offBodyDetect");

        fun matches(type: Int, stringType: String?): Boolean =
            this.type == type && (vendorString == null || stringType == vendorString)

        /** Explicit public grants only. The OS remains the final authority at registerListener. */
        fun permitted(sdk: Int, target: Int, granted: (String) -> Boolean): Boolean {
            val legacy = (sdk < 36 || target < 36) && granted(Manifest.permission.BODY_SENSORS)
            return when (this) {
                HEART -> if (sdk >= 36 && target >= 36) granted(HEART_RATE_PERMISSION) else legacy
                EXTENDED -> legacy || granted(HEART_RATE_PERMISSION)
                TEMPERATURE -> legacy || granted(TEMPERATURE_PERMISSION)
                CADENCE -> sdk < 29 || granted(Manifest.permission.ACTIVITY_RECOGNITION)
                OFF_BODY -> true
            }
        }
    }

    fun discover(manager: SensorManager): Map<Candidate, Sensor> {
        val all = runCatching { manager.getSensorList(Sensor.TYPE_ALL) }.getOrDefault(emptyList())
        return Candidate.entries.mapNotNull { candidate ->
            val match = all.firstOrNull { candidate.matches(it.type, it.stringType) }
                ?: if (candidate.vendorString == null) {
                    runCatching { manager.getDefaultSensor(candidate.type) }.getOrNull()
                } else null
            match?.let { candidate to it }
        }.toMap()
    }
}

internal enum class ProbeStatus {
    ABSENT, PRECHECK_GRANT_MISSING, PLATFORM_PERMISSION_DENIED, REGISTRATION_FAILED, NO_EVENTS, EVENTS
}

/** Bounded summaries, not measurements. No timestamps, identifiers or parsed vendor units. */
internal class ProbeEvents {
    companion object {
        const val MAX_FIELDS = 32
        const val MAX_EXAMPLES = 3
    }

    var count = 0
        private set
    private var minSize = Int.MAX_VALUE
    private var maxSize = 0
    private val sizes = sortedSetOf<Int>()
    private val accuracy = sortedSetOf<Int>()
    private val min = DoubleArray(MAX_FIELDS) { Double.POSITIVE_INFINITY }
    private val max = DoubleArray(MAX_FIELDS) { Double.NEGATIVE_INFINITY }
    private val examples = mutableListOf<List<Double?>>()
    private var lastTimestampNs: Long? = null
    private var dtMin = Long.MAX_VALUE
    private var dtMax = 0L
    private var dtSumMs = 0.0
    private var dtCount = 0
    private var nonIncreasing = 0

    fun add(timestampNs: Long, eventAccuracy: Int, values: FloatArray) {
        count++
        minSize = minOf(minSize, values.size)
        maxSize = maxOf(maxSize, values.size)
        if (sizes.size < MAX_FIELDS) sizes += values.size
        if (accuracy.size < 16) accuracy += eventAccuracy
        lastTimestampNs?.let {
            val dt = timestampNs - it
            if (dt > 0) {
                dtMin = minOf(dtMin, dt)
                dtMax = maxOf(dtMax, dt)
                dtSumMs += dt / 1_000_000.0
                dtCount++
            } else nonIncreasing++
        }
        lastTimestampNs = timestampNs
        val observed = values.take(MAX_FIELDS).map { it.toDouble().takeIf(Double::isFinite) }
        observed.forEachIndexed { index, value ->
            if (value != null) {
                min[index] = minOf(min[index], value)
                max[index] = maxOf(max[index], value)
            }
        }
        if (examples.size < MAX_EXAMPLES) examples += observed
    }

    fun summary(includeValues: Boolean): JSONObject = JSONObject().apply {
        put("eventCount", count)
        if (count == 0) return@apply
        put("valuesSizeMin", minSize)
        put("valuesSizeMax", maxSize)
        put("observedSizes", JSONArray(sizes.toList()))
        put("accuracy", JSONArray(accuracy.toList()))
        put("nonIncreasingTimestamps", nonIncreasing)
        if (dtCount > 0) {
            put("intervalMinMs", dtMin / 1_000_000.0)
            put("intervalMeanMs", dtSumMs / dtCount)
            put("intervalMaxMs", dtMax / 1_000_000.0)
        }
        if (includeValues) {
            val n = maxSize.coerceAtMost(MAX_FIELDS)
            put("min", numberArray(min.take(n)))
            put("max", numberArray(max.take(n)))
            put("examples", JSONArray(examples.map { JSONArray(it.map { value -> value ?: JSONObject.NULL }) }))
            put("valuesTruncated", maxSize > MAX_FIELDS)
        }
    }

    private fun numberArray(values: List<Double>): JSONArray =
        JSONArray(values.map { if (it.isFinite()) it else JSONObject.NULL })
}

/** One explicit foreground test. Everything stays in memory until the user copies a report. */
internal class PixelSensorProbe(private val context: Context, private val manager: SensorManager) {
    companion object {
        const val DURATION_MS = 15_000L
        private const val PERIOD_US = 100_000 // nominal diagnostic request, not a production cadence
    }

    private data class Row(
        val candidate: PixelProbeSensors.Candidate,
        val sensor: Sensor?,
        var status: ProbeStatus,
        val events: ProbeEvents = ProbeEvents(),
        var error: String? = null,
    )

    private val rows = mutableListOf<Row>()
    private val listeners = mutableListOf<SensorEventListener>()
    private var deadline = 0L
    val active: Boolean get() = deadline != 0L

    fun start() {
        stop()
        rows.clear()
        val discovered = PixelProbeSensors.discover(manager)
        deadline = SystemClock.elapsedRealtime() + DURATION_MS
        for (candidate in PixelProbeSensors.Candidate.entries) {
            val sensor = discovered[candidate]
            val row = Row(candidate, sensor, ProbeStatus.ABSENT)
            rows += row
            if (sensor == null) continue
            val permitted = candidate.permitted(Build.VERSION.SDK_INT, context.applicationInfo.targetSdkVersion) {
                context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }
            if (!permitted) {
                row.status = ProbeStatus.PRECHECK_GRANT_MISSING
                continue
            }
            val listener = object : SensorEventListener {
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
                override fun onSensorChanged(event: SensorEvent) {
                    if (!active || SystemClock.elapsedRealtime() >= deadline || event.sensor != sensor) return
                    row.events.add(event.timestamp, event.accuracy, event.values)
                    row.status = ProbeStatus.EVENTS
                }
            }
            try {
                row.status = if (manager.registerListener(listener, sensor, PERIOD_US, 0)) {
                    listeners += listener
                    ProbeStatus.NO_EVENTS
                } else ProbeStatus.REGISTRATION_FAILED
            } catch (e: SecurityException) {
                row.status = ProbeStatus.PLATFORM_PERMISSION_DENIED
                // Keep the failure category and known required permission; raw exception text can contain UID/package data.
                val known = listOf(
                    Manifest.permission.BODY_SENSORS, Manifest.permission.ACTIVITY_RECOGNITION,
                    PixelProbeSensors.HEART_RATE_PERMISSION, PixelProbeSensors.TEMPERATURE_PERMISSION,
                ).filter { e.message?.contains(it) == true }
                row.error = "SecurityException: registration denied" + known.joinToString(", ", prefix = if (known.isEmpty()) "" else " (", postfix = if (known.isEmpty()) "" else ")")
            } catch (_: RuntimeException) {
                row.status = ProbeStatus.REGISTRATION_FAILED
                row.error = "RuntimeException: registration failed"
            }
        }
    }

    fun stop() {
        deadline = 0L // Ignore callbacks already queued even before unregister returns.
        listeners.forEach { runCatching { manager.unregisterListener(it) } }
        listeners.clear()
    }

    fun report(includeValues: Boolean): JSONObject = JSONObject().apply {
        put("durationLimitMs", DURATION_MS)
        put("sdk", Build.VERSION.SDK_INT)
        put("targetSdk", context.applicationInfo.targetSdkVersion)
        put("sensors", JSONArray(rows.map { row ->
            row.events.summary(includeValues).apply {
                put("type", row.candidate.type)
                put("stringType", row.sensor?.stringType ?: row.candidate.vendorString ?: JSONObject.NULL)
                put("status", row.status.name)
                row.error?.let { put("error", it) }
            }
        }))
    }

    fun clear() {
        stop()
        rows.clear()
    }
}
