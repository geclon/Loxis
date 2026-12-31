package com.gw7.netbridge.health.sync

import android.content.Context
import android.os.Looper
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

/** Synthetic queue integration, crossing the production 64-row refill boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HealthSyncRechargeWireTest {
    private val c: Context get() = RuntimeEnvironment.getApplication()
    private fun record(now: Long) = HealthRecord(UUID.randomUUID().toString(), "heartRate", now, now,
        mapOf("bpm" to 72.0), "wear", "measured")
    private fun receipt(row: HealthRecord): ByteArray {
        val id = UUID.fromString(row.id)
        return ByteBuffer.allocate(17).put(2.toByte()).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()
    }
    private fun digest(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).copyOf(16)

    private fun read(streaming: Boolean, mtu: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var total = Int.MAX_VALUE
        while (out.size() < total) {
            val b = HealthWatchSync.read(c, "phone", mtu)!!
            assertEquals(1, b[0].toInt())
            assertEquals(out.size(), (b[1].toInt() and 255) or ((b[2].toInt() and 255) shl 8))
            val advertised = (b[3].toInt() and 255) or ((b[4].toInt() and 255) shl 8)
            if (out.size() != 0) assertEquals(total, advertised)
            total = advertised
            // Read Blob cannot advance the streaming cursor.
            if (out.size() == 0) assertArrayEquals(b, HealthWatchSync.read(c, "phone", mtu, 1))
            out.write(b, 5, b.size - 5)
            if (!streaming && out.size() < total) assertTrue(HealthWatchSync.control(c, "phone",
                byteArrayOf(1, out.size().toByte(), (out.size() shr 8).toByte())))
        }
        return out.toByteArray()
    }

    private fun withQueue(test: (HealthRecordStore, Long) -> Unit) {
        val owner = Any()
        val now = System.currentTimeMillis()
        val store = HealthRecordStore(c)
        HealthWatchSync.setEnabled(c, false)
        runBlocking { store.configure(HealthSettings(), now - 1_000); store.configure(HealthSettings(enabled = true), now - 1_000) }
        HealthWatchSync.connected(c, owner, "phone") {}
        try {
            assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
            test(store, now)
        } finally {
            HealthWatchSync.setEnabled(c, false)
            HealthWatchSync.disconnected(owner)
            runBlocking { store.configure(HealthSettings(), now) }
            HealthRecordStore.closeForTest(c)
        }
    }

    @Test fun legacy65AndNegotiated129RefillOnlyQueueAndReplayReceipt() {
        for ((count, batch) in listOf(65 to false, 129 to true)) withQueue { store, now ->
            val rows = List(count) { record(now) }
            runBlocking { assertTrue(store.appendBatch(rows, notify = false)) }
            val prior = HealthWatchSync.passiveRefreshRequests
            assertFalse(HealthWatchSync.control(c, "other", byteArrayOf(3, 0)))
            assertEquals(prior, HealthWatchSync.passiveRefreshRequests)
            val mtu = if (batch) 517 else 185
            val rewind = if (batch) byteArrayOf(3, 30, 5, 2) else byteArrayOf(3, 0)
            assertTrue(HealthWatchSync.control(c, "phone", rewind))
            assertEquals(prior + 1, HealthWatchSync.passiveRefreshRequests)
            for (envelope in rows.chunked(if (batch) 16 else 1)) {
                val bytes = read(batch, mtu)
                assertArrayEquals(HealthWire.records(envelope), bytes)
                val ack = if (envelope.size == 1) receipt(envelope.first()) else byteArrayOf(7) + digest(bytes)
                assertTrue(HealthWatchSync.control(c, "phone", ack))
                assertTrue(HealthWatchSync.control(c, "phone", ack)) // lost write reply
                assertEquals(prior + 1, HealthWatchSync.passiveRefreshRequests)
            }
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", mtu))
            assertTrue(runBlocking { store.pending(128).isEmpty() })
            assertEquals(prior + 1, HealthWatchSync.passiveRefreshRequests)
        }
    }

    @Test fun rejectingAWholePageDoesNotWakeSensorsOrDeleteAnyRow() = withQueue { store, now ->
        val rows = List(65) { record(now) }
        runBlocking { assertTrue(store.appendBatch(rows, notify = false)) }
        val prior = HealthWatchSync.passiveRefreshRequests
        assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 2, 5, 2)))
        for (row in rows) {
            val bytes = read(true, 517)
            assertArrayEquals(HealthWire.records(row), bytes)
            assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(6) + digest(bytes)))
            assertEquals(prior + 1, HealthWatchSync.passiveRefreshRequests)
        }
        assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 517))
        assertEquals(rows, runBlocking { store.pending(128) })
        // An old rejected row remains durable, even after all 65 rows are skipped.
        assertEquals(prior + 1, HealthWatchSync.passiveRefreshRequests)
    }

    @Test fun rowCommittedDuringLastReadIsReannouncedAtEof() {
        val owner = Any()
        val now = System.currentTimeMillis()
        val store = HealthRecordStore(c)
        HealthWatchSync.setEnabled(c, false)
        runBlocking { store.configure(HealthSettings(), now - 1_000); store.configure(HealthSettings(enabled = true), now - 1_000) }
        var signals = 0
        HealthWatchSync.connected(c, owner, "phone") { signals++ }
        try {
            assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
            val first = record(now)
            val late = record(now)
            runBlocking { assertTrue(store.appendBatch(listOf(first), notify = false)) }
            assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 0)))
            assertArrayEquals(HealthWire.records(first), read(false, 185))
            assertTrue(HealthWatchSync.control(c, "phone", receipt(first))) // refill saw empty queue
            runBlocking { assertTrue(store.append(late)) }
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(Duration.ofMillis(700)) // an active pull, even at a pending EOF, coalesces the signal
            assertEquals(0, signals)
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 185))
            main.idleFor(Duration.ofMillis(600))
            repeat(100) { if (signals == 0) { Thread.sleep(10); main.idle() } }
            assertEquals(1, signals)
            assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 0)))
            assertArrayEquals(HealthWire.records(late), read(false, 185))
            assertTrue(HealthWatchSync.control(c, "phone", receipt(late)))
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.read(c, "phone", 185))
        } finally {
            HealthWatchSync.setEnabled(c, false)
            HealthWatchSync.disconnected(owner)
            runBlocking { store.configure(HealthSettings(), now) }
            HealthRecordStore.closeForTest(c)
        }
    }

    @Test fun stalePeerActivityTokenCannotExecuteAControlOrRenewPower() = withQueue { _, _ ->
        val old = HealthWatchSync.activityToken(c, "phone")!!
        var actions = 0
        HealthWatchSync.withActivityToken(c, "phone", old) { actions++ }
        assertEquals(1, actions)
        assertNull(HealthWatchSync.activityToken(c, "other"))
        HealthWatchSync.invalidateLocalData(c)
        assertFalse(HealthWatchSync.control(c, "phone", byteArrayOf(5), old))
        assertNull(HealthWatchSync.read(c, "phone", 185, 0, old))
        HealthWatchSync.withActivityToken(c, "phone", old) { actions++ }
        assertEquals(1, actions)
        val fresh = HealthWatchSync.activityToken(c, "phone")!!
        assertNotEquals(old, fresh)
        HealthWatchSync.setEnabled(c, false)
        assertNull(HealthWatchSync.activityToken(c, "phone"))
        HealthWatchSync.withActivityToken(c, "phone", fresh) { actions++ }
        assertEquals(1, actions)
    }
}
