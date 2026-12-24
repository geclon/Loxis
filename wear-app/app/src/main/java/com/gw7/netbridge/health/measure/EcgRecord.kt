package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.sync.HealthRecord
import java.util.Base64
import java.util.UUID

/** Export calibrated retained samples with their own time origin and no rhythm classification. */
internal fun EcgTrace.Result.record(source: String): HealthRecord {
    require(source == "wear" || source == "samsung")
    val bytes = littleEndianMicrovolts
    require(durationSec in setOf(25, 30) && bytes.size == EcgTrace.RATE*durationSec*2 && startMs in 0..Long.MAX_VALUE-durationSec*1000L)
    return HealthRecord(id=UUID.randomUUID().toString(),kind="ecg",startMs=startMs,endMs=startMs+durationSec*1000L,
        values=mapOf("durationSec" to durationSec.toDouble(),"sampleRateHz" to EcgTrace.RATE.toDouble()),
        source=source,quality="measured",payloadBase64=Base64.getEncoder().encodeToString(bytes))
}
