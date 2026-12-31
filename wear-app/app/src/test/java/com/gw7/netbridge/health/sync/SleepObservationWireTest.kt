package com.gw7.netbridge.health.sync

import android.bluetooth.BluetoothGatt
import android.content.Context
import android.os.Looper
import com.gw7.netbridge.health.background.HealthBackground
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SleepObservationWireTest {
    private val c: Context get() = RuntimeEnvironment.getApplication()
    private fun observation(session: Long, committed: Int, id: String = UUID.randomUUID().toString(), pre: Int = 0): HealthRecord {
        val prefix = session + committed * 30_000L
        val wake = prefix + 90_000L
        return HealthRecord(id, HealthWire.SLEEP_OBSERVATION_V1, session, prefix,
            mapOf("version" to 1.0, "incomplete" to 1.0, "reason" to 1.0, "profile" to 0.0,
                "sessionMs" to session.toDouble(), "preEpochs" to pre.toDouble(),
                "bedMs" to (session + pre * 30_000L).toDouble(), "wakeMs" to wake.toDouble(),
                "wakeSource" to 1.0, "actualStopMs" to wake.toDouble(), "prefixEndMs" to prefix.toDouble(),
                "committedEpochs" to committed.toDouble(), "expectedEndMs" to wake.toDouble()), "wear", "unknown")
    }
    private fun epoch(session: Long, index: Int): HealthRecord {
        val at = session + index * 30_000L
        return HealthRecord(UUID.randomUUID().toString(), "sleepEpoch", at, at + 30_000L,
            mapOf("sessionMs" to session.toDouble(), "accSamples" to 0.0), "wear", "unknown")
    }
    private fun singleAck(row: HealthRecord): ByteArray {
        val u = UUID.fromString(row.id)
        return ByteBuffer.allocate(17).put(2.toByte()).putLong(u.mostSignificantBits).putLong(u.leastSignificantBits).array()
    }
    private fun ack(rows: List<HealthRecord>, envelope: ByteArray) = if (rows.size == 1) singleAck(rows.first()) else
        byteArrayOf(7) + MessageDigest.getInstance("SHA-256").digest(envelope).copyOf(16)
    private fun rewind(flags: Int, mtu: Int): ByteArray = byteArrayOf(3, flags.toByte(), mtu.toByte(), (mtu shr 8).toByte())
    private fun readEnvelope(mtu: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var total = Int.MAX_VALUE
        while (out.size() < total) {
            val frame = HealthWatchSync.read(c, "phone", mtu)!!
            assertEquals(1, frame[0].toInt())
            assertEquals(out.size(), (frame[1].toInt() and 255) or ((frame[2].toInt() and 255) shl 8))
            val advertised = (frame[3].toInt() and 255) or ((frame[4].toInt() and 255) shl 8)
            if (out.size() != 0) assertEquals(total, advertised)
            total = advertised
            out.write(frame, 5, frame.size - 5)
        }
        return out.toByteArray()
    }

    @Test fun observedWakeIsNegotiatedDurableAndNeverALegacyCompletion() {
        val store = HealthRecordStore(c)
        val cfg = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
        val now = System.currentTimeMillis()
        val start = (now - 3_600_000L) / 30_000L * 30_000L
        val wake = HealthRecord(com.gw7.netbridge.health.background.stableId("sleepV2/$start/wakeObservedV1"),
            HealthWire.SLEEP_END_OBSERVED_V1, start, start + 450_173L,
            mapOf("version" to 1.0, "wakeSource" to 2.0), "wear", "measured")
        val owner = Any()
        val legacy = rewind(0x32, 23)
        val extended = legacy + byteArrayOf(1)
        HealthWatchSync.setEnabled(c, false)
        try {
            runBlocking {
                store.configure(HealthSettings(), start - 30_000); store.configure(cfg, start - 30_000)
                val revision = HealthBackground.consentRevision.value
                assertFalse(store.append(wake))
                assertFalse(store.appendNightBatch(listOf(wake), cfg, revision))
                assertFalse(store.appendObservedWake(wake, cfg, revision) { false })
                assertFalse(store.appendObservedWake(wake.copy(values = wake.values + ("wakeSource" to 3.0)), cfg, revision))
                assertTrue(store.appendObservedWake(wake, cfg, revision))
                assertTrue(store.appendObservedWake(wake, cfg, revision))
                val later = (0 until 65).map { epoch(start, it) }
                for (chunk in later.chunked(8)) assertTrue(store.appendNightBatch(chunk, cfg, revision, notify = false))
                assertEquals(later.take(64), store.pending(64, includeSleepObservation = true))
                store.acknowledge(later.map { it.id })
                assertFalse(store.acknowledgePeer("phone", wake.id))
                assertTrue(store.pending(1, includeSleepObservation = true).isEmpty())
            }
            HealthWatchSync.connected(c, owner, "phone") {}
            assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
            for (bad in listOf(rewind(0x12, 23) + byteArrayOf(1), legacy + byteArrayOf(0), legacy + byteArrayOf(3))) {
                assertFalse(HealthWatchSync.control(c, "phone", bad))
            }
            assertTrue(HealthWatchSync.control(c, "phone", legacy))
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 23))
            assertTrue(HealthWatchSync.control(c, "phone", extended))
            assertEquals(1, HealthWatchSync.read(c, "phone", 23)!![0].toInt())
            HealthWatchSync.disconnected(owner)
            HealthWatchSync.connected(c, owner, "phone") {}
            assertFalse(HealthWatchSync.control(c, "other", extended))
            assertTrue(HealthWatchSync.control(c, "phone", legacy))
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 23))
            assertTrue(HealthWatchSync.control(c, "phone", extended))
            assertArrayEquals(HealthWire.records(wake), readEnvelope(23))
            val receipt = singleAck(wake)
            assertEquals(HealthControlOutcome.PROGRESS, HealthWatchSync.controlForResponse(c, "phone", receipt))
            assertEquals(HealthControlOutcome.REPLAY, HealthWatchSync.controlForResponse(c, "phone", receipt))
            assertTrue(HealthWatchSync.control(c, "phone", legacy))
            assertFalse(HealthWatchSync.control(c, "phone", receipt))
            assertTrue(runBlocking { store.pending(1, includeSleepObservation = true, includeWakeEvidence = true).isEmpty() })
            assertThrows(IllegalStateException::class.java) { HealthWire.legacySleep(wake) }
            assertThrows(IllegalArgumentException::class.java) { HealthWire.validate(wake.copy(endMs = start)) }
            assertThrows(IllegalArgumentException::class.java) { HealthWire.validate(wake.copy(values = wake.values + ("epochs" to 15.0))) }
        } finally {
            HealthWatchSync.setEnabled(c, false)
            HealthWatchSync.disconnected(owner)
            runBlocking { store.configure(HealthSettings(), now) }
            HealthRecordStore.closeForTest(c)
        }
    }

    @Test fun exactObservationGoldenMatchesSwiftAndCannotBecomeLegacyCompletion() {
        val row = observation(1_800_000L, 957, "00000000-0000-4000-8000-000000000001")
        val json = """{"endMs":30510000,"id":"00000000-0000-4000-8000-000000000001","kind":"sleepObservationV1","quality":"unknown","source":"wear","startMs":1800000,"values":{"actualStopMs":30600000,"bedMs":1800000,"committedEpochs":957,"expectedEndMs":30600000,"incomplete":1,"preEpochs":0,"prefixEndMs":30510000,"profile":0,"reason":1,"sessionMs":1800000,"version":1,"wakeMs":30600000,"wakeSource":1}}"""
        assertEquals(json, HealthWire.encodeRecord(row))
        assertEquals(row, HealthWire.decodeRecord(json))
        assertArrayEquals(("""{"records":[""" + json + """],"type":"records","v":1}""").toByteArray(), HealthWire.records(row))
        assertThrows(IllegalStateException::class.java) { HealthWire.legacySleep(row) }
        for (bad in listOf(row.copy(quality = "measured"), row.copy(source = "samsung"), row.copy(payloadBase64 = "AA=="),
            row.copy(values = row.values - "reason"), row.copy(values = row.values + ("unknown" to 1.0)),
            row.copy(values = row.values + ("reason" to 2.0)), row.copy(values = row.values + ("profile" to 1.0)),
            row.copy(values = row.values + ("wakeSource" to 2.0)), row.copy(values = row.values + ("bedMs" to 1_800_000.5)),
            row.copy(values = row.values + ("committedEpochs" to 956.0)),
            row.copy(values = row.values + ("expectedEndMs" to 30_599_999.0)),
            row.copy(values = row.values + ("actualStopMs" to 30_599_999.0)),
            row.copy(values = row.values + ("preEpochs" to 1.0)))) {
            assertThrows(IllegalArgumentException::class.java) { HealthWire.validate(bad) }
        }
        // A within-window manual wake precedes the end of a later observed tail.
        HealthWire.validate(row.copy(values = row.values + mapOf("wakeMs" to 30_480_000.0,
            "expectedEndMs" to 30_480_000.0)))
    }

    @Test fun legacy65And129RowsDrainAcrossHiddenObservationAndReconnectOnlyOptedInCanAck() {
        for ((count, mtu) in listOf(65 to 23, 129 to 517)) {
            val owner = Any()
            val now = System.currentTimeMillis()
            val start = (now - 10_800_000L) / 30_000L * 30_000L
            val store = HealthRecordStore(c)
            val cfg = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
            HealthWatchSync.setEnabled(c, false)
            runBlocking { store.configure(HealthSettings(), start - 30_000); store.configure(cfg, start - 30_000) }
            val revision = HealthBackground.consentRevision.value
            val prefix = List(count - 1) { epoch(start, it) }
            val incomplete = observation(start, prefix.size)
            val next = epoch(incomplete.values.getValue("expectedEndMs").toLong() + 60_000, 0)
            runBlocking {
                assertFalse(store.append(incomplete)) // only an atomic terminal append may create it
                prefix.dropLast(1).chunked(10).forEach { assertTrue(store.appendNightBatch(it, cfg, revision, notify = false)) }
                assertFalse(store.appendNightBatch(listOf(incomplete), cfg, revision, notify = false))
                assertTrue(store.appendNightBatch(listOf(prefix.last(), incomplete), cfg, revision))
                assertTrue(store.appendNightBatch(listOf(next), cfg, revision, notify = false))
                assertFalse(store.pending(128, includeSleepObservation = false).contains(incomplete))
            }
            HealthWatchSync.connected(c, owner, "phone") {}
            try {
                assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
                assertFalse(HealthWatchSync.observationNegotiated(c))
                for (bad in listOf(byteArrayOf(3, 32), rewind(32, mtu), rewind(34, mtu), rewind(48, mtu), rewind(64, mtu)))
                    assertFalse(HealthWatchSync.control(c, "phone", bad))
                // The old non-V2 phone sees neither epochs nor the observation.
                assertTrue(HealthWatchSync.control(c, "phone", rewind(0, mtu)))
                assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", mtu))
                // Old V2 supports nightStats but not new bit. The marker is hidden before page limits.
                val legacyFlags = if (mtu == 23) 18 else 30
                assertTrue(HealthWatchSync.control(c, "phone", rewind(legacyFlags, mtu)))
                assertFalse(HealthWatchSync.observationNegotiated(c))
                assertFalse(HealthWatchSync.control(c, "phone", singleAck(incomplete)))
                val before = HealthWatchSync.passiveRefreshRequests
                // A hidden row lies between exact 64-row pages and the last visible row.
                // Break pages explicitly because batching is also bounded by a 64-row page.
                for (part in (prefix + next).chunked(64)) for (rows in part.chunked(if (mtu == 23) 1 else 16)) {
                    val data = readEnvelope(mtu)
                    assertArrayEquals(HealthWire.records(rows), data)
                    assertTrue(HealthWatchSync.control(c, "phone", ack(rows, data)))
                    assertEquals(before, HealthWatchSync.passiveRefreshRequests)
                }
                assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", mtu))
                assertTrue(runBlocking { store.pending(1).isEmpty() })
                assertEquals(listOf(incomplete), runBlocking { store.pending(1, includeSleepObservation = true) })
                assertTrue(runBlocking { store.pending(1, includeSleepV2 = false, includeSleepObservation = true).isEmpty() })
                // Reconnect with only hidden data: do not announce to an unknown/old peer.
                HealthWatchSync.disconnected(owner)
                var announcements = 0
                HealthWatchSync.connected(c, owner, "phone") { announcements++ }
                assertFalse(HealthWatchSync.observationNegotiated(c))
                val main = shadowOf(Looper.getMainLooper())
                main.idleFor(Duration.ofMillis(700))
                repeat(30) { Thread.sleep(5); main.idle() }
                assertEquals(0, announcements)
                // Explicitly negotiated new phone can retrieve the retained proof on both MTUs.
                assertTrue(HealthWatchSync.control(c, "phone", rewind(legacyFlags or 0x20, mtu)))
                assertTrue(HealthWatchSync.observationNegotiated(c))
                val token = HealthWatchSync.activityToken(c, "phone")!!
                val prepared = HealthWatchSync.prepareRead(c, "phone", mtu, 0, token)!!
                assertTrue(prepared.observation)
                // Downgrading before sending must invalidate the prepared proof frame.
                assertTrue(HealthWatchSync.control(c, "phone", rewind(legacyFlags, mtu)))
                var status = -1
                var payload: ByteArray? = null
                assertFalse(HealthWatchSync.sendPreparedRead(c, "phone", token, prepared, 0, { true },
                    { code, data -> status = code; payload = data; true }, { fail("hidden frame woke link") }, {}))
                assertNotEquals(BluetoothGatt.GATT_SUCCESS, status)
                assertNull(payload)
                assertTrue(HealthWatchSync.control(c, "phone", rewind(legacyFlags or 0x20, mtu)))
                val data = readEnvelope(mtu)
                assertArrayEquals(HealthWire.records(incomplete), data)
                val proof = singleAck(incomplete)
                assertEquals(HealthControlOutcome.PROGRESS, HealthWatchSync.controlForResponse(c, "phone", proof))
                assertEquals(HealthControlOutcome.REPLAY, HealthWatchSync.controlForResponse(c, "phone", proof))
                HealthWatchSync.disconnected(owner)
                HealthWatchSync.connected(c, owner, "phone") {}
                // Already committed receipt may be replayed after reconnect, with no new progress.
                assertEquals(HealthControlOutcome.REPLAY, HealthWatchSync.controlForResponse(c, "phone", proof))
                assertFalse(HealthWatchSync.observationNegotiated(c))
                assertTrue(runBlocking { store.pending(1, includeSleepObservation = true).isEmpty() })
            } finally {
                HealthWatchSync.setEnabled(c, false)
                HealthWatchSync.disconnected(owner)
                runBlocking { store.configure(HealthSettings(), now) }
                HealthRecordStore.closeForTest(c)
            }
        }
    }

    @Test fun onlyExtendedTemperatureNegotiationDeliversAndAcknowledgesSanitizedRows() {
        val owner = Any()
        val now = System.currentTimeMillis()
        val store = HealthRecordStore(c)
        val cfg = HealthSettings(enabled = true, overnight = true, sleepV2 = true,
            nightTemperature = true, shareNightTemperature = true)
        val values = mapOf("skinTempCelsius" to 34.0, "sampleCount" to 1.0, "ambientSampleCount" to 0.0, "providerStatus" to 0.0)
        val rows = (1L..2L).map {
            val time = now - it
            HealthRecord(UUID.randomUUID().toString(), HealthWire.OVERNIGHT_TEMPERATURE, time, time,
                values, "samsung", "measured")
        }
        HealthWatchSync.setEnabled(c, false)
        runBlocking {
            store.configure(HealthSettings(), now - 60_000L)
            store.configure(cfg, now - 60_000L)
            assertTrue(store.appendNightAuxiliary(rows, cfg, HealthBackground.consentRevision.value))
        }
        HealthWatchSync.connected(c, owner, "phone") {}
        try {
            assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
            assertTrue(HealthWatchSync.control(c, "phone", rewind(0x12, 517)))
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 517))
            assertFalse(HealthWatchSync.control(c, "phone", singleAck(rows.first())))
            assertFalse(HealthWatchSync.control(c, "phone", rewind(0x42, 517)))
            assertTrue(HealthWatchSync.control(c, "phone", rewind(0x7f, 517)))
            val token = HealthWatchSync.activityToken(c, "phone")!!
            val prepared = HealthWatchSync.prepareRead(c, "phone", 517, expectedActivity = token)!!
            assertTrue(prepared.temperature)
            assertTrue(HealthWatchSync.control(c, "phone", rewind(0x12, 517)))
            assertFalse(HealthWatchSync.sendPreparedRead(c, "phone", token, prepared, 0, { true },
                { status, bytes -> assertNotEquals(BluetoothGatt.GATT_SUCCESS, status); assertNull(bytes); true }, {}, {}))
            assertTrue(HealthWatchSync.control(c, "phone", rewind(0x5e, 517)))
            val data = readEnvelope(517)
            assertArrayEquals(HealthWire.records(rows.map(HealthWire::sanitizeForWire)), data)
            assertTrue(HealthWatchSync.control(c, "phone", ack(rows, data)))
            assertTrue(runBlocking { store.pending(64, includeNightTemperature = true).isEmpty() })
        } finally {
            HealthWatchSync.disconnected(owner)
            HealthWatchSync.setEnabled(c, false)
            runBlocking { store.configure(HealthSettings(), now) }
            HealthRecordStore.closeForTest(c)
        }
    }

}
