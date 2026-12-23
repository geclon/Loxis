package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.sync.HealthWire
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class EcgRecordTest {
    @Test fun exportedTracePreservesSignedBytesAndExactRetainedTime() {
        val data=ByteArray(15_000){it.toByte()}
        val r=EcgTrace.Result(data,0,1234).record("wear")
        HealthWire.validate(r)
        assertArrayEquals(data,Base64.getDecoder().decode(r.payloadBase64))
        assertEquals(1234L,r.startMs);assertEquals(31234L,r.endMs)
        assertEquals(30.0,r.values["durationSec"]!!,0.0)
        assertEquals(250.0,r.values["sampleRateHz"]!!,0.0)
        assertEquals(setOf("durationSec","sampleRateHz"),r.values.keys)
    }
    @Test fun neverLabelSimulationOrMalformedPayloadAsMeasured() {
        assertThrows(IllegalArgumentException::class.java){EcgTrace.Result(ByteArray(15000),0,50).record("estimated")}
        assertThrows(IllegalArgumentException::class.java){EcgTrace.Result(ByteArray(20),0,50).record("wear")}
    }
}
