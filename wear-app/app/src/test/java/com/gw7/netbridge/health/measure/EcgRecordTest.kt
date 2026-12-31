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
    @Test fun fullRateExportKeepsAllSamplesAndOnlyMeasuredPulse() {
        val bytes = ByteArray(30_000) { it.toByte() }
        val trace = EcgTrace.Result(bytes, 0, 1_234, durationSec = 30, sampleRateHz = 500, bpm = 73.25)
        val record = trace.record("samsung")
        HealthWire.validate(record)
        assertEquals(31_234L, record.endMs)
        assertEquals(mapOf("durationSec" to 30.0, "sampleRateHz" to 500.0, "bpm" to 73.3), record.values)
        assertArrayEquals(bytes, Base64.getDecoder().decode(record.payloadBase64))
        for (invalid in listOf(null, Double.NaN, Double.POSITIVE_INFINITY, 29.9, 200.1))
            assertFalse(trace.copy(bpm = invalid).record("wear").values.containsKey("bpm"))
        for (invalid in listOf(trace.copy(durationSec = 25), trace.copy(sampleRateHz = 499),
            trace.copy(littleEndianMicrovolts = bytes.copyOf(29_998)), trace.copy(startMs = Long.MAX_VALUE-29_999)))
            assertThrows(IllegalArgumentException::class.java) { invalid.record("wear") }
        // The older 250 Hz flow still permits its original 30...220 BPM range.
        val legacy = EcgTrace.Result(ByteArray(15_000), 0, 1_234, bpm = 215.3).record("wear")
        assertEquals(215.3, legacy.values.getValue("bpm"), 0.0)
    }

    @Test fun samsungRetainsTwentyFiveSeconds() {
        val data = ByteArray(12500)
        val record = EcgTrace.Result(data,0,1234,bpm=67.84).record("samsung")
        HealthWire.validate(record)
        assertEquals(26234L,record.endMs)
        assertEquals(25.0,record.values.getValue("durationSec"),0.0)
        assertEquals(67.8,record.values.getValue("bpm"),0.0)
        assertArrayEquals(data,Base64.getDecoder().decode(record.payloadBase64))
    }
    @Test fun omitsOutOfRangeBpmFromExport() {
        val record = EcgTrace.Result(ByteArray(12500),0,1234,bpm=12.0).record("samsung")
        assertFalse(record.values.containsKey("bpm"))
    }
    @Test fun neverLabelSimulationOrMalformedPayloadAsMeasured() {
        assertThrows(IllegalArgumentException::class.java){EcgTrace.Result(ByteArray(15000),0,50).record("estimated")}
        assertThrows(IllegalArgumentException::class.java){EcgTrace.Result(ByteArray(20),0,50).record("wear")}
    }
}
