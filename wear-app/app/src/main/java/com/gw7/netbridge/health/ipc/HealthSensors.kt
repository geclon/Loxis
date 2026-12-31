package com.gw7.netbridge.health.ipc

import android.hardware.Sensor
import android.hardware.SensorManager
import kotlin.math.roundToInt

/** Typed slots from supported watch sensors. An empty slot means unavailable, never a zero reading. */
data class SensorValue(val intValue: Int? = null, val floatValue: Float? = null, val longValue: Long? = null)
enum class SensorSource { SAMSUNG, WEAR }
data class SensorSample(val trackerType: String, val timestampMs: Long, val values: List<SensorValue>, val source: SensorSource = SensorSource.WEAR)
data class SensorBatch(val trackerType: String, val source: SensorSource, val samples: List<SensorSample>)
data class HealthCapabilities(
    val samsung: Set<String>,
    val public: Set<String>,
    val samsungDiscoveryFailure: HealthFailure? = null,
) {
    val all get() = samsung + public
    val hasMultiFrequencyBia get() = samsungName(HealthTrackers.MFBIA_ON_DEMAND) != null
    fun samsungName(tracker: String): String? = tracker.takeIf { it in samsung } ?:
        if (tracker == HealthTrackers.MFBIA_ON_DEMAND) HealthTrackers.MF_BIA_ON_DEMAND.takeIf { it in samsung } else null
}
data class TrackerUserProfile(val heightCm: Float, val weightKg: Float, val gender: Int, val age: Int)

object HealthTrackers {
    const val HEART_RATE_CONTINUOUS = "HEART_RATE_CONTINUOUS"
    const val HEART_BEAT_CONTINUOUS = "HEART_BEAT_CONTINUOUS"
    const val ACCELEROMETER_CONTINUOUS = "ACCELEROMETER_CONTINUOUS"

    internal val publicTypes = mapOf(
        HEART_RATE_CONTINUOUS to Sensor.TYPE_HEART_RATE,
        HEART_BEAT_CONTINUOUS to Sensor.TYPE_HEART_BEAT,
        ACCELEROMETER_CONTINUOUS to Sensor.TYPE_ACCELEROMETER,
    )
    const val SPO2_ON_DEMAND = "SPO2_ON_DEMAND"
    const val SKIN_TEMPERATURE_ON_DEMAND = "SKIN_TEMPERATURE_ON_DEMAND"
    const val SKIN_TEMPERATURE_CONTINUOUS = "SKIN_TEMPERATURE_CONTINUOUS"
    const val ECG_ON_DEMAND = "ECG_ON_DEMAND"
    const val BIA_ON_DEMAND = "BIA_ON_DEMAND"
    const val MFBIA_ON_DEMAND = "MFBIA_ON_DEMAND"
    const val MF_BIA_ON_DEMAND = "MF_BIA_ON_DEMAND"
    const val SWEAT_LOSS = "SWEAT_LOSS"
    const val PPG_CONTINUOUS = "PPG_CONTINUOUS"
    const val PPG_ON_DEMAND = "PPG_ON_DEMAND"
    const val EDA_CONTINUOUS = "EDA_CONTINUOUS"
    // Authorized on-demand oxygen and temperature are foreground-only.
    internal val foregroundOnly = setOf(SPO2_ON_DEMAND, SKIN_TEMPERATURE_ON_DEMAND)
    internal val samsungTypes = setOf(HEART_RATE_CONTINUOUS, ACCELEROMETER_CONTINUOUS, SPO2_ON_DEMAND, SKIN_TEMPERATURE_ON_DEMAND, SKIN_TEMPERATURE_CONTINUOUS, ECG_ON_DEMAND, BIA_ON_DEMAND, MFBIA_ON_DEMAND, MF_BIA_ON_DEMAND, SWEAT_LOSS, PPG_CONTINUOUS, PPG_ON_DEMAND, EDA_CONTINUOUS)
}

enum class HealthFailure { PERMISSION_DENIED, SENSOR_UNAVAILABLE, SDK_POLICY_ERROR, UNSUPPORTED_TRACKER, SENSOR_FAILURE, SERVICE_DISCONNECTED, PROTOCOL_ERROR, TIMEOUT, BUSY }
class HealthClientException(val reason: HealthFailure, message: String) : IllegalStateException(message)

/** Session-local UTC anchor keeps elapsed-time intervals independent of wall-clock corrections. */
internal class SampleDecoder(
    private val tracker: String,
    private val startNanos: Long,
    private val startUtcMs: Long,
    private val reportHeartLoss: Boolean = false,
) {
    private var lastEvent = -1L
    private var lastPeak: Long? = null

    fun onAccuracyChanged(accuracy: Int) {
        if (accuracy == SensorManager.SENSOR_STATUS_NO_CONTACT) lastPeak = null
    }

    fun decode(nanos: Long, nowElapsedNanos: Long, accuracy: Int, v: FloatArray): SensorSample? {
        if (nanos < startNanos || nanos > nowElapsedNanos || nanos < lastEvent) return null
        if (nanos == lastEvent) {
            // A loss and a preceding reading can share one sensor tick. Loss wins;
            // a duplicate good value must never resurrect that same tick.
            if (!reportHeartLoss || tracker != HealthTrackers.HEART_RATE_CONTINUOUS ||
                (accuracy in SensorManager.SENSOR_STATUS_ACCURACY_LOW..SensorManager.SENSOR_STATUS_ACCURACY_HIGH &&
                    v.firstOrNull()?.let { it in 20f..250f } == true)) return null
        }
        lastEvent = nanos
        val utc = startUtcMs + (nanos - startNanos) / 1_000_000L
        if (utc < 0) return null
        val values = when (tracker) {
            HealthTrackers.HEART_RATE_CONTINUOUS -> {
                val bpm = v.firstOrNull()?.takeIf { it.isFinite() && it >= 1f && it <= 500f }
                val reliable = accuracy in SensorManager.SENSOR_STATUS_ACCURACY_LOW..SensorManager.SENSOR_STATUS_ACCURACY_HIGH
                if (bpm == null || !reliable || (reportHeartLoss && bpm !in 20f..250f)) {
                    // Foreground spot sessions must retract the last live value. A loss
                    // marker has no BPM; background callers continue to ignore it.
                    if (!reportHeartLoss) return null
                    listOf(SensorValue(), SensorValue(), SensorValue(intValue = 0), SensorValue(intValue = 0))
                } else {
                    listOf(SensorValue(intValue = bpm.roundToInt()), SensorValue(), SensorValue(intValue = 1), SensorValue(intValue = 0))
                }
            }
            HealthTrackers.HEART_BEAT_CONTINUOUS -> {
                // Confidence and peak timestamps come from TYPE_HEART_BEAT, not averaged HR.
                if (accuracy == SensorManager.SENSOR_STATUS_NO_CONTACT || v.firstOrNull()?.let { it in 0.8f..1f } != true) {
                    lastPeak = null
                    return null
                }
                val previous = lastPeak
                lastPeak = nanos
                if (previous == null) return null
                val intervalNanos = nanos - previous
                if (intervalNanos !in 300_000_000L..2_000_000_000L) return null
                val ibi = ((intervalNanos + 500_000L) / 1_000_000L).toInt()
                listOf(SensorValue(), SensorValue(), SensorValue(intValue = 1), SensorValue(intValue = 1),
                    SensorValue(intValue = ibi), SensorValue(intValue = 0))
            }
            HealthTrackers.ACCELEROMETER_CONTINUOUS -> {
                if (v.size < 3 || !v[0].isFinite() || !v[1].isFinite() || !v[2].isFinite()) return null
                List(3) { SensorValue(floatValue = v[it]) }
            }
            else -> return null
        }
        return SensorSample(tracker, utc, values)
    }
}
