package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.sync.HealthRecord
import com.gw7.netbridge.health.sync.HealthWire
import java.util.Base64
import java.util.UUID
import kotlin.math.roundToInt

/** Export calibrated retained samples with their own time origin and no rhythm classification. */
internal fun EcgTrace.Result.record(source: String): HealthRecord {
    require(source == "wear" || source == "samsung")
    val bytes = littleEndianMicrovolts
    require(sampleRateHz in setOf(EcgTrace.RATE, 500) && durationSec in setOf(25, 30))
    require(bytes.size == sampleRateHz * durationSec * 2 && startMs in 0..Long.MAX_VALUE-durationSec*1000L)
    // Older records and legacy fixtures have neither optional field. Never
    // infer a quality rating from trace length, amplitude, or missing BPM.
    require((signalQuality == null) == (badSqiPct == null))
    val values = buildMap {
        put("durationSec", durationSec.toDouble())
        put("sampleRateHz", sampleRateHz.toDouble())
        val maxBpm = if (sampleRateHz == 500) 200.0 else 220.0
        bpm?.takeIf { it.isFinite() && it in 30.0..maxBpm }?.let { put("bpm", (it * 10.0).roundToInt() / 10.0) }
        signalQuality?.let { rating ->
            require(sampleRateHz == 500)
            val wireCode = when (rating) {
                EcgSignalQuality.GOOD -> 0.0
                EcgSignalQuality.FAIR -> 1.0
                EcgSignalQuality.POOR -> throw IllegalArgumentException("Poor ECG must not be saved")
            }
            put("signalQuality", wireCode)
            // The fraction used for the quality verdict is preserved exactly,
            // rather than rounded across the GOOD/FAIR threshold.
            put("badSqiPct", requireNotNull(badSqiPct))
        }
    }
    return HealthRecord(id=UUID.randomUUID().toString(),kind="ecg",startMs=startMs,endMs=startMs+durationSec*1000L,
        values=values,source=source,quality="measured",payloadBase64=Base64.getEncoder().encodeToString(bytes)).also {
        if (signalQuality != null) HealthWire.validate(it)
    }
}
