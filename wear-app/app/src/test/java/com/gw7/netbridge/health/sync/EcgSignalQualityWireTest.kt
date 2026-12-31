package com.gw7.netbridge.health.sync

import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
import com.gw7.netbridge.health.measure.EcgSignalQuality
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

/** Synthetic quality metadata/wire/storage tests; no personal waveform. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EcgSignalQualityWireTest {
    private val id = "00000000-0000-4000-8000-000000000001"

    private fun trace(
        seconds: Int = 25, hz: Int = 500, start: Long = 1234L, bpm: Double? = 73.25,
        rating: EcgSignalQuality? = EcgSignalQuality.GOOD, badPct: Double? = 0.0,
    ) = EcgTrace.Result(ByteArray(seconds * hz * 2) { (it * 37).toByte() }, 0, start,
        durationSec = seconds, sampleRateHz = hz, bpm = bpm,
        signalQuality = rating, badSqiPct = badPct)

    @Test fun exactBoundariesAndUnroundedFractionAreCanonical() {
        for (duration in listOf(25, 30)) {
            for ((rating, badPct) in listOf(
                EcgSignalQuality.GOOD to 0.0,
                EcgSignalQuality.GOOD to 9.999999999999998,
                EcgSignalQuality.FAIR to 10.0,
                EcgSignalQuality.FAIR to 25.0,
            )) {
                val result = trace(seconds = duration, rating = rating, badPct = badPct)
                val row = result.record("samsung")
                HealthWire.validate(row)
                assertEquals("measured", row.quality)
                assertEquals(if (rating == EcgSignalQuality.GOOD) 0.0 else 1.0,
                    row.values.getValue("signalQuality"), 0.0)
                assertEquals(badPct, row.values.getValue("badSqiPct"), 0.0)
                assertEquals(73.3, row.values.getValue("bpm"), 0.0)
                assertEquals(result.startMs + duration * 1000L, row.endMs)
                assertArrayEquals(result.littleEndianMicrovolts, Base64.getDecoder().decode(row.payloadBase64))
                assertEquals(row, HealthWire.decodeRecord(HealthWire.encodeRecord(row)))
            }
        }
    }

    @Test fun modelNeverSavesPoorOrUnpairedOrUnreliableQuality() {
        val good = trace()
        val invalid = listOf(
            good.copy(signalQuality = EcgSignalQuality.POOR, badSqiPct = 26.0),
            good.copy(signalQuality = EcgSignalQuality.POOR, badSqiPct = 0.0, bpm = null),
            good.copy(signalQuality = null),
            good.copy(badSqiPct = null),
            good.copy(badSqiPct = Double.NaN), good.copy(badSqiPct = Double.POSITIVE_INFINITY),
            good.copy(badSqiPct = -0.1), good.copy(badSqiPct = 10.0),
            good.copy(signalQuality = EcgSignalQuality.FAIR, badSqiPct = 9.999999999999998),
            good.copy(signalQuality = EcgSignalQuality.FAIR, badSqiPct = 25.000000000000004),
            good.copy(bpm = null), good.copy(bpm = Double.NaN), good.copy(bpm = 29.97),
            good.copy(bpm = 200.03),
            trace(hz = 250),
        )
        for (bad in invalid)
            assertThrows(IllegalArgumentException::class.java) { bad.record("samsung") }
    }

    @Test fun decoderRejectsForgedOrContradictoryQualityMetadata() {
        val row = trace().record("samsung")
        fun patch(vararg fields: Pair<String, Double>) = row.copy(values = row.values + fields.toMap())
        val legacy = trace(hz = 250, rating = null, badPct = null).record("samsung")
        val other = HealthRecord(id, "heartRate", 1L, 2L,
            mapOf("bpm" to 72.0), "wear", "measured")
        val invalid = listOf(
            row.copy(values = row.values - "signalQuality"),
            row.copy(values = row.values - "badSqiPct"),
            row.copy(values = row.values - "bpm"),
            patch("signalQuality" to 2.0, "badSqiPct" to 30.0),
            row.copy(values = row.values - "bpm" + mapOf("signalQuality" to 2.0,"badSqiPct" to 100.0)),
            patch("signalQuality" to 0.5), patch("signalQuality" to -1.0),
            patch("signalQuality" to Double.NaN), patch("badSqiPct" to Double.POSITIVE_INFINITY),
            patch("badSqiPct" to -0.1), patch("badSqiPct" to 10.0),
            patch("signalQuality" to 1.0, "badSqiPct" to 9.9),
            patch("signalQuality" to 1.0, "badSqiPct" to 25.000000000000004),
            patch("bpm" to 29.99), patch("bpm" to 200.01),
            patch("extraQuality" to 0.0),
            legacy.copy(values = legacy.values + mapOf("signalQuality" to 0.0, "badSqiPct" to 0.0)),
            other.copy(values = other.values + mapOf("signalQuality" to 0.0, "badSqiPct" to 0.0)),
        )
        for (bad in invalid)
            assertThrows(IllegalArgumentException::class.java) { HealthWire.encodeRecord(bad) }
        // A malicious text envelope must fail on decode too; it cannot bypass
        // the encoder's shared validator.
        val canonical = HealthWire.encodeRecord(row)
        val badWire = canonical.replace("\"signalQuality\":0", "\"signalQuality\":2")
        assertNotEquals(canonical, badWire)
        assertThrows(IllegalArgumentException::class.java) { HealthWire.decodeRecord(badWire) }
    }

    @Test fun olderNativeAndLegacyRecordsHaveNoInventedRating() {
        for ((seconds, rate) in listOf(25 to 500, 30 to 500, 25 to 250, 30 to 250)) {
            val older = trace(seconds, rate, bpm = null, rating = null, badPct = null).record("wear")
            assertEquals(setOf("durationSec","sampleRateHz"), older.values.keys)
            val decoded = HealthWire.decodeRecord(HealthWire.encodeRecord(older))
            assertEquals(older, decoded)
            assertFalse(decoded.values.containsKey("signalQuality"))
            assertFalse(decoded.values.containsKey("badSqiPct"))
        }
    }

    @Test fun nativeQualityEnvelopeFitsExistingByteLimitAndRemainsStandalone() {
        val other = HealthRecord("00000000-0000-4000-8000-000000000002", "heartRate", 1, 2,
            mapOf("bpm" to 72.0), "wear", "measured")
        for (seconds in listOf(25, 30)) {
            val result = trace(seconds = seconds, start = Long.MAX_VALUE - seconds * 1000L,
                rating = EcgSignalQuality.FAIR, badPct = 24.999999999999996)
                .copy(littleEndianMicrovolts = ByteArray(seconds * 1000) { -1 })
            val record = result.record("samsung").copy(id = id,
                values = result.record("samsung").values + ("bpm" to 199.99999999999997))
            val envelope = HealthWire.records(record)
            assertTrue(envelope.size <= HealthWire.MAX_BYTES)
            assertTrue(envelope.size <= 0xffff)
            assertEquals(record, HealthWire.decodeRecord(HealthWire.encodeRecord(record)))
            assertThrows(IllegalArgumentException::class.java) { HealthWire.records(listOf(record, other)) }
            assertThrows(IllegalArgumentException::class.java) { HealthWire.records(listOf(other, record)) }
        }
    }

    @Test fun storedQualityIsExactAndInvalidMetadataCannotEnterQueue() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = HealthRecordStore(context)
        val start = System.currentTimeMillis() - 90_000L
        val row = trace(start = start, rating = EcgSignalQuality.FAIR, badPct = 12.345678901234567)
            .record("samsung")
        val malformed = row.copy(id = id, values = row.values + ("signalQuality" to 2.0))
        try {
            store.configure(HealthSettings(), start - 1000)
            assertFalse(store.appendBatch(listOf(row), notify = false))
            store.configure(HealthSettings(enabled = true), start - 1000)
            assertTrue(store.appendBatch(listOf(row), notify = false))
            val error = runCatching { store.appendBatch(listOf(malformed), notify = false) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertEquals(listOf(row), store.pending(8))
            assertEquals(12.345678901234567, store.pending(8).single().values.getValue("badSqiPct"), 0.0)
            store.acknowledge(listOf(row.id))
            assertTrue(store.pending(8).isEmpty())
        } finally {
            store.configure(HealthSettings(), System.currentTimeMillis())
            HealthRecordStore.closeForTest(context)
        }
    }
}
