package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.sync.HealthRecord
import java.util.Base64
import java.util.UUID

/** Export only the calibrated retained samples, with their own time origin and no rhythm classification.
 * This is not called from the watch picker until an authorized calibrated ECG source is available. */
internal fun EcgTrace.Result.record(source: String): HealthRecord {
    require(source == "wear" || source == "samsung")
    val bytes = littleEndianMicrovolts
    require(bytes.size == EcgTrace.RATE*30*2 && startMs in 0..Long.MAX_VALUE-30_000L)
    return HealthRecord(id=UUID.randomUUID().toString(),kind="ecg",startMs=startMs,endMs=startMs+30_000L,
        values=mapOf("durationSec" to 30.0,"sampleRateHz" to EcgTrace.RATE.toDouble()),
        source=source,quality="measured",payloadBase64=Base64.getEncoder().encodeToString(bytes))
}
