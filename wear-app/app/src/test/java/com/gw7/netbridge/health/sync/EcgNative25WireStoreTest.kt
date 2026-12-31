package com.gw7.netbridge.health.sync

import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
import com.gw7.netbridge.health.measure.EcgTrace
import com.gw7.netbridge.health.measure.record
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Synthetic model/wire/store tests only. Never create or retain a patient trace. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EcgNative25WireStoreTest {
    private val fixedId = "00000000-0000-4000-8000-000000000001"

    @Test fun exactNative25ResultKeepsEveryRealSizedSampleAndMetadata() {
        val bytes = ByteArray(25_000) { (it * 37).toByte() }
        val trace = EcgTrace.Result(bytes, 0, 1234, durationSec = 25, sampleRateHz = 500, bpm = 73.25)
        val row = trace.record("samsung")
        HealthWire.validate(row)
        assertEquals(1234L, row.startMs)
        assertEquals(26234L, row.endMs)
        assertEquals(mapOf("durationSec" to 25.0, "sampleRateHz" to 500.0, "bpm" to 73.3), row.values)
        assertEquals(33_336, row.payloadBase64!!.length)
        assertArrayEquals(bytes, Base64.getDecoder().decode(row.payloadBase64))
        assertEquals(row, HealthWire.decodeRecord(HealthWire.encodeRecord(row)))
        for (bpm in listOf(null, Double.NaN, Double.POSITIVE_INFINITY, 29.9, 200.1))
            assertFalse(trace.copy(bpm = bpm).record("wear").values.containsKey("bpm"))
        for (bad in listOf(trace.copy(durationSec = 24), trace.copy(durationSec = 30),
            trace.copy(sampleRateHz = 250), trace.copy(startMs = Long.MAX_VALUE - 24_999L),
            trace.copy(littleEndianMicrovolts = bytes.copyOf(24_998)),
            trace.copy(littleEndianMicrovolts = bytes.copyOf(25_002))))
            assertThrows(IllegalArgumentException::class.java) { bad.record("samsung") }
    }

    @Test fun native25StandaloneWireFitsExistingCapEvenWithMaximalSlashPayload() {
        val bytes = ByteArray(25_000) { -1 }
        val row = EcgTrace.Result(bytes, 0, Long.MAX_VALUE - 25_000L,
            durationSec = 25, sampleRateHz = 500).record("samsung").copy(
                id = fixedId, values = mapOf("durationSec" to 25.0, "sampleRateHz" to 500.0,
                    "bpm" to 199.99999999999997),
            )
        assertEquals(33_336, row.payloadBase64!!.length)
        assertEquals(33_583, HealthWire.encodeRecord(row).toByteArray().size)
        val envelope = HealthWire.records(row)
        assertEquals(33_620, envelope.size)
        assertTrue(envelope.size <= HealthWire.MAX_BYTES)
        assertTrue(envelope.size <= 0xffff)
        assertEquals(row, HealthWire.decodeRecord(HealthWire.encodeRecord(row)))
        val other = HealthRecord("00000000-0000-4000-8000-000000000002", "heartRate", 1, 2,
            mapOf("bpm" to 72.0), "wear", "measured")
        assertThrows(IllegalArgumentException::class.java) { HealthWire.records(listOf(row, other)) }
        assertThrows(IllegalArgumentException::class.java) { HealthWire.records(listOf(other, row)) }
    }

    @Test fun malformedNative25ShapesCannotUseLargePayloadException() {
        val row = EcgTrace.Result(ByteArray(25_000) { -1 }, 0, 5000L, durationSec = 25,
            sampleRateHz = 500).record("samsung")
        val payload = row.payloadBase64!!
        // Same decoded value as the canonical final quantum /w==, but nonzero
        // discarded padding bits. Canonical transport must still reject it.
        assertTrue(payload.endsWith("/w=="))
        val nonCanonical = payload.dropLast(3) + "x=="
        assertArrayEquals(Base64.getDecoder().decode(payload), Base64.getDecoder().decode(nonCanonical))
        val bad = listOf(
            row.copy(kind = "ppg"),
            row.copy(source = "manual"), row.copy(quality = "estimated"),
            row.copy(endMs = row.endMs - 1),
            row.copy(values = row.values + ("durationSec" to 25.5)),
            row.copy(values = row.values + ("durationSec" to 27.0), endMs = row.startMs + 27_000),
            row.copy(values = row.values + ("durationSec" to 30.0), endMs = row.startMs + 30_000),
            row.copy(values = row.values - "durationSec"),
            row.copy(values = row.values + ("sampleRateHz" to 250.0)),
            row.copy(values = row.values + ("otherMetric" to 1.0)),
            row.copy(values = row.values + ("bpm" to 29.99)),
            row.copy(values = row.values + ("bpm" to 200.01)),
            row.copy(payloadBase64 = null),
            row.copy(payloadBase64 = Base64.getEncoder().encodeToString(ByteArray(24_998))),
            // 25,001 and 25,002 bytes can have the same Base64 length. The
            // independently decoded byte-count check must reject both.
            row.copy(payloadBase64 = Base64.getEncoder().encodeToString(ByteArray(25_001))),
            row.copy(payloadBase64 = Base64.getEncoder().encodeToString(ByteArray(25_002))),
            row.copy(payloadBase64 = nonCanonical),
            row.copy(payloadBase64 = "/".repeat(40_000)),
        )
        for (invalid in bad)
            assertThrows(IllegalArgumentException::class.java) { HealthWire.encodeRecord(invalid) }
    }

    @Test fun priorNative30AndLegacy250FormatsRemainCompatible() {
        for ((seconds, rate) in listOf(30 to 500, 25 to 250, 30 to 250)) {
            val bytes = ByteArray(seconds * rate * 2) { it.toByte() }
            val row = EcgTrace.Result(bytes, 0, 1234L, durationSec = seconds, sampleRateHz = rate,
                bpm = if (rate == 250) 215.3 else 199.9).record("wear")
            assertEquals(row, HealthWire.decodeRecord(HealthWire.encodeRecord(row)))
            assertArrayEquals(bytes, Base64.getDecoder().decode(row.payloadBase64))
            assertTrue(HealthWire.records(row).size <= HealthWire.MAX_BYTES)
        }
    }

    @Test fun consentCheckedQueueStoresNative25AndPreservesOldWaveformOrdering() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = HealthRecordStore(context)
        val start = System.currentTimeMillis() - 90_000L
        val native = EcgTrace.Result(ByteArray(25_000) { it.toByte() }, 0, start,
            durationSec = 25, sampleRateHz = 500).record("samsung")
        val legacy = EcgTrace.Result(ByteArray(12_500) { it.toByte() }, 0, start + 30_000L,
            durationSec = 25, sampleRateHz = 250).record("samsung")
        try {
            store.configure(HealthSettings(), start - 1000)
            assertFalse(store.appendBatch(listOf(native), notify = false))
            store.configure(HealthSettings(enabled = true), start - 1000)
            assertTrue(store.appendBatch(listOf(native, legacy), notify = false))
            // The existing queue hands ECG rows out as standalone envelopes.
            assertEquals(listOf(native), store.pending(8))
            store.acknowledge(listOf(native.id))
            assertEquals(listOf(legacy), store.pending(8))
            store.acknowledge(listOf(legacy.id))
            assertTrue(store.pending(8).isEmpty())
        } finally {
            store.configure(HealthSettings(), System.currentTimeMillis())
            HealthRecordStore.closeForTest(context)
        }
    }
}
