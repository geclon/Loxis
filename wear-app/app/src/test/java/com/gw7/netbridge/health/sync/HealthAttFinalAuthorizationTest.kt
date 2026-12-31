package com.gw7.netbridge.health.sync

import android.bluetooth.BluetoothGatt
import android.content.Context
import android.database.sqlite.SQLiteOpenHelper
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the same final send gate used by WatchBatteryServer, with synthetic ATT callbacks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HealthAttFinalAuthorizationTest {
    private val c: Context get() = RuntimeEnvironment.getApplication()
    private fun row(now: Long, raw: Boolean = false) = if (raw)
        HealthRecord(UUID.randomUUID().toString(), "ppg", now, now, emptyMap(), "wear", "measured", "AA==")
    else HealthRecord(UUID.randomUUID().toString(), "heartRate", now, now, mapOf("bpm" to 72.0), "wear", "measured")
    private fun receipt(row: HealthRecord): ByteArray {
        val id = UUID.fromString(row.id)
        return ByteBuffer.allocate(17).put(2.toByte()).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()
    }
    private fun batchReceipt(rows: List<HealthRecord>): ByteArray = byteArrayOf(7) +
        MessageDigest.getInstance("SHA-256").digest(HealthWire.records(rows)).copyOf(16)

    private fun withPeer(raw: Boolean = false, test: (HealthRecordStore, Any, Long) -> Unit) {
        val owner = Any()
        val now = System.currentTimeMillis()
        val store = HealthRecordStore(c)
        HealthWatchSync.setEnabled(c, false)
        runBlocking {
            store.configure(HealthSettings(), now - 1_000)
            store.configure(HealthSettings(enabled = true, overnight = raw, rawPpg = raw), now - 1_000)
        }
        HealthWatchSync.connected(c, owner, "phone") {}
        try {
            assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
            if (raw) HealthWatchSync.setRawExportEnabled(c, true)
            test(store, owner, now)
        } finally {
            HealthWatchSync.setEnabled(c, false)
            HealthWatchSync.disconnected(owner)
            runBlocking { store.configure(HealthSettings(), now) }
            HealthRecordStore.closeForTest(c)
        }
    }

    private data class Sent(var status: Int = -1, var data: ByteArray? = null,
                            var progress: Int = 0, var eof: Int = 0, var accepted: Boolean = false)
    private fun send(token: Long, frame: HealthWatchSync.PreparedRead?, offset: Int,
                     bonded: Boolean = true, transportAccepted: Boolean = true): Sent = Sent().also { result ->
        result.accepted = HealthWatchSync.sendPreparedRead(c, "phone", token, frame, offset, { bonded },
            { status, data -> result.status = status; result.data = data; transportAccepted },
            { result.progress++ }, { result.eof++ })
    }

    @Test fun revokeRawOffAndOwnerChangeBetweenPrepareAndActualSendDenyEveryFrame() {
        for (blob in listOf(false, true)) for (mode in listOf("master", "raw", "reconnect", "differentPeer")) {
            withPeer(raw = mode == "raw") { store, owner, now ->
                runBlocking { assertTrue(store.appendBatch(listOf(row(now, mode == "raw")), notify = false)) }
                assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, (if (mode == "raw") 31 else 30).toByte(), 5, 2)))
                val token = HealthWatchSync.activityToken(c, "phone")!!
                if (blob) {
                    val initial = HealthWatchSync.prepareRead(c, "phone", 517, 0, token)!!
                    assertEquals(BluetoothGatt.GATT_SUCCESS, send(token, initial, 0).status)
                }
                val offset = if (blob) 6 else 0
                val frame = HealthWatchSync.prepareRead(c, "phone", 517, offset, token)!!
                var newOwner: Any? = null
                when (mode) {
                    "master" -> assertTrue(HealthWatchSync.setEnabled(c, false))
                    "raw" -> HealthWatchSync.setRawExportEnabled(c, false)
                    "reconnect" -> { HealthWatchSync.disconnected(owner); HealthWatchSync.connected(c, owner, "phone") {} }
                    "differentPeer" -> {
                        HealthWatchSync.disconnected(owner)
                        val next = Any()
                        newOwner = next
                        HealthWatchSync.connected(c, next, "other") {}
                        assertTrue(HealthWatchSync.setEnabled(c, true, "other"))
                    }
                }
                try {
                    val result = send(token, frame, offset)
                    assertFalse("$mode blob=$blob", result.accepted)
                    assertNotEquals(BluetoothGatt.GATT_SUCCESS, result.status)
                    assertNull(result.data)
                    assertEquals(0, result.progress)
                } finally { newOwner?.let(HealthWatchSync::disconnected) }
            }
        }
    }

    @Test fun freshBondAndOffsetChecksAndFailedTransportDoNotAdvanceCursor() = withPeer { store, _, now ->
        runBlocking { assertTrue(store.appendBatch(listOf(row(now)), notify = false)) }
        assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 30, 5, 2)))
        val token = HealthWatchSync.activityToken(c, "phone")!!
        val failed = HealthWatchSync.prepareRead(c, "phone", 23, 0, token)!!
        val denied = send(token, failed, 0, bonded = false)
        assertEquals(BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION, denied.status)
        assertNull(denied.data); assertEquals(0, denied.progress)
        val unavailable = send(token, failed, 0, transportAccepted = false)
        assertFalse(unavailable.accepted); assertEquals(0, unavailable.progress)
        val retry = HealthWatchSync.prepareRead(c, "phone", 23, 0, token)!!
        assertArrayEquals(failed.packet, retry.packet)
        assertEquals(1, send(token, retry, 0).progress)
        val offset = retry.packet.size + 1
        val blob = HealthWatchSync.prepareRead(c, "phone", 23, offset, token)!!
        val invalid = send(token, blob, offset)
        assertEquals(BluetoothGatt.GATT_INVALID_OFFSET, invalid.status)
        assertNull(invalid.data); assertEquals(0, invalid.progress)
    }

    @Test fun actualSendIsSerializedWithRevocation() = withPeer { store, _, now ->
        runBlocking { assertTrue(store.appendBatch(listOf(row(now)), notify = false)) }
        assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 30, 5, 2)))
        val token = HealthWatchSync.activityToken(c, "phone")!!
        val first = HealthWatchSync.prepareRead(c, "phone", 517, 0, token)!!
        val entered = CountDownLatch(1); val allowSend = CountDownLatch(1)
        val revokeStarted = CountDownLatch(1); val revoked = CountDownLatch(1)
        val error = AtomicReference<Throwable?>(null)
        val sender = Thread {
            try {
                assertTrue(HealthWatchSync.sendPreparedRead(c, "phone", token, first, 0, { true },
                    { status, data ->
                        assertEquals(BluetoothGatt.GATT_SUCCESS, status); assertNotNull(data)
                        entered.countDown()
                        assertTrue(allowSend.await(5, TimeUnit.SECONDS)); true
                    }, {}, {}))
            } catch (t: Throwable) { error.set(t); entered.countDown() }
        }.apply { isDaemon = true }
        val revoker = Thread {
            try { revokeStarted.countDown(); assertTrue(HealthWatchSync.setEnabled(c, false)) }
            catch (t: Throwable) { error.set(t) }
            finally { revoked.countDown() }
        }.apply { isDaemon = true }
        sender.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS)); revoker.start()
            assertTrue(revokeStarted.await(5, TimeUnit.SECONDS))
            assertFalse(revoked.await(100, TimeUnit.MILLISECONDS)) // revoke cannot return ahead of this send
        } finally { allowSend.countDown(); sender.join(5_000); revoker.join(5_000) }
        assertFalse(sender.isAlive); assertFalse(revoker.isAlive)
        error.get()?.let { throw it }
        assertFalse(send(token, first, 0).accepted)
    }

    @Test fun repeatedFramesPreflightAndLostAckReplySucceedWithoutWakeProgress() = withPeer { store, _, now ->
        val row = row(now)
        runBlocking { assertTrue(store.appendBatch(listOf(row), notify = false)) }
        val token = HealthWatchSync.activityToken(c, "phone")!!
        assertEquals(HealthControlOutcome.REPLAY, HealthWatchSync.controlForResponse(c, "phone", byteArrayOf(3, 30, 5, 2), token))
        var progress = 0
        val frame = HealthWatchSync.prepareRead(c, "phone", 517, 0, token)!!
        assertEquals(HealthWire.records(row).size + 5, frame.packet.size)
        progress += send(token, frame, 0).progress
        repeat(30) {
            for (offset in listOf(0, 6)) {
                val repeated = HealthWatchSync.prepareRead(c, "phone", 517, offset, token)!!
                val result = send(token, repeated, offset)
                assertTrue(result.accepted); progress += result.progress
            }
            val preflight = HealthWatchSync.controlForResponse(c, "phone", byteArrayOf(5), token)
            assertEquals(HealthControlOutcome.REPLAY, preflight)
            assertTrue(HealthWatchSync.sendControlResponse(c, "phone", token, preflight, true, { true },
                { status -> status == BluetoothGatt.GATT_SUCCESS }, { progress++ }))
        }
        assertEquals(1, progress)
        val receipt = receipt(row)
        val committed = HealthWatchSync.controlForResponse(c, "phone", receipt, token)
        assertEquals(HealthControlOutcome.PROGRESS, committed)
        assertFalse(HealthWatchSync.sendControlResponse(c, "phone", token, committed, false, { true }, { false }, { progress++ }))
        repeat(30) {
            val replay = HealthWatchSync.controlForResponse(c, "phone", receipt, token)
            assertEquals(HealthControlOutcome.REPLAY, replay)
            assertTrue(HealthWatchSync.sendControlResponse(c, "phone", token, replay, false, { true },
                { status -> status == BluetoothGatt.GATT_SUCCESS }, { progress++ }))
        }
        assertEquals(1, progress)
        val eof = send(token, HealthWatchSync.prepareRead(c, "phone", 517, 0, token), 0)
        assertEquals(1, eof.eof); assertEquals(0, eof.progress)
        assertTrue(runBlocking { store.pending(1).isEmpty() })
    }

    @Test fun mutationFenceBlocksFreshRewindUntilLastLocalWriterFinishes() = withPeer { store, _, now ->
        runBlocking { assertTrue(store.appendBatch(listOf(row(now)), notify = false)) }
        val token = HealthWatchSync.activityToken(c, "phone")!!
        val a = HealthWatchSync.beginLocalDataMutation()
        val b = HealthWatchSync.beginLocalDataMutation()
        try {
            assertNull(HealthWatchSync.activityToken(c, "phone"))
            assertFalse(HealthWatchSync.control(c, "phone", byteArrayOf(3, 0)))
            HealthWatchSync.endLocalDataMutation(c, a)
            assertNull(HealthWatchSync.activityToken(c, "phone"))
        } finally { HealthWatchSync.endLocalDataMutation(c, a); HealthWatchSync.endLocalDataMutation(c, b) }
        assertNotEquals(token, HealthWatchSync.activityToken(c, "phone"))
        assertTrue(HealthWatchSync.control(c, "phone", byteArrayOf(3, 0)))
    }

    /** The pinned API-34 SQLiteConnectionPool parks the actual requesting thread while
     * waiting for its primary connection. Observe that wait, not an arbitrary sleep. */
    private fun awaitQueuedWriter(worker: Thread) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < until) {
            if (worker.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) &&
                worker.stackTrace.any { frame -> frame.className == "android.database.sqlite.SQLiteConnectionPool" &&
                    frame.methodName.endsWith("waitForConnection") }) return
            Thread.sleep(1)
        }
        fail("ACK did not queue for the SQLite writer: ${worker.state}, ${worker.stackTrace.joinToString()}")
    }

    @Test fun ackWaitingBehindWriterCannotDeleteRecreatedIdAfterOwnerChange() {
        for (batch in listOf(false, true)) withPeer { store, owner, now ->
            val rows = List(if (batch) 2 else 1) { row(now) }
            runBlocking { assertTrue(store.appendBatch(rows, notify = false)) }
            val replacement = rows.map { it.copy(values = mapOf("bpm" to 73.0)) }
            val token = HealthWatchSync.activityToken(c, "phone")!!
            val started = CountDownLatch(1); val checked = CountDownLatch(1)
            val result = AtomicReference<Boolean?>(null)
            val error = AtomicReference<Throwable?>(null)
            // Production stores for the same file share one SQLiteOpenHelper. A separately
            // opened database has another writer pool and may fail with SQLITE_BUSY instead.
            val helper = HealthRecordStore::class.java.getDeclaredField("helper").apply { isAccessible = true }
                .get(store) as SQLiteOpenHelper
            val db = helper.writableDatabase // borrowed; withPeer/closeForTest owns this handle
            val worker = AtomicReference<Thread>()
            val newOwner = Any()
            val task = Thread {
                try {
                    val guard = {
                        assertTrue("ACK authorization must run inside the acquired writer", db.inTransaction())
                        checked.countDown()
                        HealthWatchSync.activityToken(c, "phone") == token
                    }
                    // tx() uses withContext(IO); starting on IO makes the captured thread
                    // the actual SQLite writer requester rather than a runBlocking caller.
                    result.set(runBlocking(Dispatchers.IO) {
                        worker.set(Thread.currentThread())
                        started.countDown()
                        if (batch) store.acknowledgePeerBatch("phone", rows.map { it.id },
                            batchReceipt(rows).drop(1).joinToString("") { "%02x".format(it) }, valid = guard)
                        else store.acknowledgePeer("phone", rows.first().id, valid = guard)
                    })
                } catch (t: Throwable) { error.set(t) }
            }.apply { isDaemon = true }
            try {
                db.beginTransaction()
                try {
                    task.start()
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    awaitQueuedWriter(worker.get())
                    assertEquals("ACK must not authorize while its writer is queued", 1L, checked.count)
                    HealthWatchSync.disconnected(owner)
                    HealthWatchSync.connected(c, newOwner, "other") {}
                    assertTrue(HealthWatchSync.setEnabled(c, true, "other"))
                    for (r in replacement) {
                        db.delete("queue", "id=?", arrayOf(r.id))
                        val json = HealthWire.encodeRecord(r)
                        db.execSQL("INSERT INTO queue(id,mode,created,bytes,record) VALUES(?,?,?,?,?)",
                            arrayOf(r.id, "manual", now, json.toByteArray().size, json))
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                task.join(7_000)
                assertFalse(task.isAlive); error.get()?.let { throw it }
                assertEquals(false, result.get()); assertEquals(0L, checked.count)
                assertEquals(replacement, runBlocking { store.pending(10) })
                assertNull(runBlocking { store.lastAcknowledged("phone") })
                assertNull(runBlocking { store.lastAcknowledgedBatch("phone") })
            } finally {
                task.join(7_000) // release the writer before cleanup, including on assertion failure
                HealthWatchSync.disconnected(newOwner)
            }
        }
    }

    @Test fun energyRewindIsRevokedAcrossSessions() = withPeer { store, owner, now ->
        val end = now / 30_000L * 30_000L
        val start = end - 30_000L
        val config = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
        val sidecar = HealthRecord(UUID.randomUUID().toString(), "sleepContextV1", start, end,
            mapOf("version" to 1.0, "role" to 0.0, "confirmation" to 1.0, "preEpochs" to 0.0,
                "activeEpochs" to 1.0), "wear", "measured", timeZoneIdentifier = "Europe/Kyiv")
        runBlocking {
            store.configure(HealthSettings(), start - 1_000L)
            store.configure(config, start - 1_000L)
            assertTrue(store.appendNightBatch(listOf(sidecar), config,
                com.gw7.netbridge.health.background.HealthBackground.consentRevision.value))
        }
        assertTrue(HealthWatchSync.setEnabled(c, true, "phone"))
        fun rewind(flags: Int) = HealthWatchSync.control(c, "phone", byteArrayOf(3, flags.toByte(), 5, 2))
        val token = HealthWatchSync.activityToken(c, "phone")!!
        assertFalse(HealthWatchSync.control(c, "phone", byteArrayOf(3, 0x92.toByte())))
        assertFalse(rewind(0x80))
        assertFalse(rewind(0x82))
        assertTrue(rewind(0x16))
        assertArrayEquals(byteArrayOf(0), HealthWatchSync.prepareRead(c, "phone", 517, 0, token)!!.packet)
        assertTrue(rewind(0x96))
        val frame = HealthWatchSync.prepareRead(c, "phone", 517, 0, token)!!
        assertTrue(frame.packet.copyOfRange(5, frame.packet.size).decodeToString().contains("Europe/Kyiv"))
        assertTrue(send(token, frame, 0).accepted)
        assertTrue(rewind(0x16))
        assertFalse(send(token, frame, 0).accepted)
        assertFalse(HealthWatchSync.control(c, "phone", receipt(sidecar), token))
        runBlocking { assertEquals(sidecar, store.pending(1, includeEnergyContext = true).single()) }

        assertTrue(rewind(0x96))
        val stale = HealthWatchSync.prepareRead(c, "phone", 517, 0, token)!!
        HealthWatchSync.disconnected(owner)
        val next = Any()
        HealthWatchSync.connected(c, next, "phone") {}
        try {
            assertFalse(send(token, stale, 0).accepted)
            assertTrue(rewind(0x16))
            val newToken = HealthWatchSync.activityToken(c, "phone")!!
            assertArrayEquals(byteArrayOf(0), HealthWatchSync.prepareRead(c, "phone", 517, 0, newToken)!!.packet)
            assertTrue(rewind(0x96))
            assertTrue(send(newToken, HealthWatchSync.prepareRead(c, "phone", 517, 0, newToken), 0).accepted)
            assertTrue(HealthWatchSync.control(c, "phone", receipt(sidecar), newToken))
            assertTrue(rewind(0x16))
            assertFalse(HealthWatchSync.control(c, "phone", receipt(sidecar), newToken))
        } finally { HealthWatchSync.disconnected(next) }
    }

}
