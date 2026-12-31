package com.gw7.netbridge.ancs

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/** No phone, notification service, real payload, network, or system clock used. */
class HistoryLedgerContractTest {
    private class Memory : HistoryBackend {
        var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes?.copyOf()
        override fun write(plaintext: ByteArray) { bytes = plaintext.copyOf() }
        override fun erase() { bytes = null }
    }
    private class Fixture {
        val storage = Memory()
        var time = BASE
        var ledger = HistoryLedger(storage, { time })
        fun reopen() { ledger = HistoryLedger(storage, { time }) }
        fun enable() { assertTrue(ledger.setEnabled(A, true)) }
        fun add(n: Int, app: String = APP, at: Long = time, flags: Int = 0) =
            ledger.record(A, id(n), app, 4, at, flags)
        fun ids(peer: String = A) = ledger.snapshot(peer).entries.map { it.id }.toSet()
    }

    @Test fun newInstallDoesNotRecordAndClearIsNotOptOut() = with(Fixture()) {
        assertFalse(ledger.snapshot(A).enabled)
        add(1); reopen()
        assertTrue(ids().isEmpty())
        enable(); assertTrue(add(2))
        assertTrue(ledger.clear(A)); reopen()
        assertTrue(ledger.snapshot(A).enabled); assertTrue(ids().isEmpty())
        assertTrue(add(3)); assertTrue(ledger.setEnabled(A, false)); reopen()
        add(4); assertFalse(ledger.snapshot(A).enabled); assertTrue(ids().isEmpty())
        enable(); assertTrue(ids().isEmpty())
    }

    @Test fun exact48HoursFromReceiptAcrossRestartAndNoExpiryExtensionOnDuplicate() = with(Fixture()) {
        enable(); assertTrue(add(1))
        time += 1000; assertTrue(add(2)); assertTrue(add(1))
        time = BASE + TTL - 1; reopen()
        assertEquals(setOf(id(1), id(2)), ids())
        assertEquals(BASE, ledger.snapshot(A).entries.single { it.id == id(1) }.receivedAtMillis)
        time++; assertEquals(setOf(id(2)), ids())
        reopen(); assertEquals(setOf(id(2)), ids())
        time = BASE + TTL + 1000; ledger.reconcile(); reopen()
        assertTrue(ids().isEmpty())
    }

    @Test fun backwardsWallClockAndProcessRestartCannotResurrectExpiredRecords() = with(Fixture()) {
        enable(); assertTrue(add(1))
        time = BASE + TTL; ledger.reconcile()
        time = BASE + 1000; reopen()
        assertTrue(ids().isEmpty())
        time = BASE + TTL + 10_000; reopen()
        assertTrue(ids().isEmpty())
    }

    @Test fun rollbackWhileRecordsAreLiveFailsClosed() = with(Fixture()) {
        enable(); assertTrue(add(1))
        time += 10_000; assertTrue(add(2))
        time -= 5_000; reopen()
        assertTrue(ids().isEmpty())
        time += 5_000; reopen(); assertTrue(ids().isEmpty())
    }

    @Test fun alreadyExpiredOrFutureReceiptCannotBeDisplayed() = with(Fixture()) {
        time = BASE - TTL - 1000; enable(); time = BASE
        add(1, at = BASE - TTL); add(2, at = BASE + 60_000)
        assertTrue(ids().isEmpty()); reopen(); assertTrue(ids().isEmpty())
        assertTrue(add(3, at = BASE - TTL + 1)); assertEquals(setOf(id(3)), ids())
        time++; assertTrue(ids().isEmpty())
    }

    @Test fun wrongPeerCannotReadOrClearAndChangingPeerRevokesOldConsent() = with(Fixture()) {
        enable(); assertTrue(add(1))
        assertFalse(ledger.snapshot(B).enabled); assertTrue(ids(B).isEmpty())
        ledger.remove(B, id(1)); ledger.clear(B)
        assertEquals(setOf(id(1)), ids())
        ledger.selectPeer(B); reopen()
        assertTrue(ids().isEmpty()); assertFalse(ledger.snapshot(A).enabled)
        assertFalse(ledger.snapshot(B).enabled); assertTrue(ids(B).isEmpty())
        assertTrue(ledger.setEnabled(B, true))
        assertTrue(ledger.record(B, id(2), APP, 4, time))
        add(3); assertTrue(ids().isEmpty()); assertEquals(setOf(id(2)), ids(B))
        ledger.selectPeer(null); reopen(); assertTrue(ids(B).isEmpty())
    }

    @Test fun removeAndFilterRevocationPersistAndRestoringPermissionDoesNotReplayRows() = with(Fixture()) {
        enable(); assertTrue(add(1)); assertTrue(add(2, app = HIDDEN))
        assertTrue(add(3, flags = 0x01)); assertTrue(add(4, flags = 0x04))
        assertTrue(add(5)); assertTrue(ledger.remove(A, id(5)))
        assertTrue(ledger.prunePolicy(A) { app, _, flags -> app != HIDDEN && flags and 0x05 == 0 })
        reopen(); assertEquals(setOf(id(1)), ids())
        ledger.prunePolicy(A) { _, _, _ -> true }; reopen()
        assertEquals(setOf(id(1)), ids())
        assertTrue(ledger.forget(A)); reopen()
        assertFalse(ledger.snapshot(A).enabled); assertTrue(ids().isEmpty())
    }

    @Test fun oldConsentCannotWriteEvenWithinSameMillisecondOfClearOrOptOut() = with(Fixture()) {
        enable()
        val old = requireNotNull(ledger.consentToken(A))
        assertTrue(ledger.clear(A))
        assertFalse(ledger.record(A, id(1), APP, 4, time, 0, old))
        val beforeOptOut = requireNotNull(ledger.consentToken(A))
        assertNotEquals(old, beforeOptOut)
        assertTrue(ledger.setEnabled(A, false)); enable(); reopen()
        assertFalse(ledger.record(A, id(2), APP, 4, time, 0, beforeOptOut))
        assertTrue(ids().isEmpty())
        assertTrue(ledger.record(A, id(3), APP, 4, time, 0, requireNotNull(ledger.consentToken(A))))
    }

    @Test fun sameBootElapsedTimeStopsFrozenWallClockExtendingRetention() {
        val data = Memory()
        var wall = BASE
        var uptime = 100_000L
        fun open() = HistoryLedger(data, { wall }, { uptime }, { 123 })
        val store = open()
        assertTrue(store.setEnabled(A, true))
        assertTrue(store.record(A, id(1), APP, 4, wall))
        uptime += TTL
        wall += 1_000
        assertTrue(open().snapshot(A).entries.isEmpty())
    }

    @Test fun actionBitsAreNeverRecoveredAsCapabilities() = with(Fixture()) {
        enable(); assertTrue(add(1, flags = 0x1F))
        val seen = mutableListOf<Int>()
        ledger.prunePolicy(A) { _, _, flags -> seen += flags; true }; reopen()
        assertEquals(listOf(0x05), seen)
        val row = ledger.snapshot(A).entries.single()
        val fields = row.javaClass.declaredFields.filterNot {
            it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers)
        }.map { it.name }
        assertTrue("Unexpected persisted record fields: " + fields,
            fields.all { it in setOf("id", "receivedAtMillis", "appId", "category", "flags") })
    }

    @Test fun countIsBoundedAndDoesNotDiscardNewestAtCapacity() = with(Fixture()) {
        enable()
        for (n in 1..260) { time++; assertTrue(add(n)) }
        reopen()
        assertEquals((5..260).map(::id).toSet(), ids())
    }

    @Test fun unreadableSyntheticBytesFailClosedNotAsHistory() = with(Fixture()) {
        storage.bytes = byteArrayOf(0, 2, 13, 10, 1); reopen()
        assertTrue(ids().isEmpty()); assertFalse(ledger.snapshot(A).enabled)
    }

    private companion object {
        const val A = "02:00:00:AB:CD:01"
        const val B = "02:00:00:AB:CD:02"
        const val APP = "org.example.synthetic"
        const val HIDDEN = "org.example.hidden"
        const val BASE = 1_800_000_000_000L
        const val TTL = 48 * 60 * 60 * 1000L
        fun id(n: Int): String = UUID(0L, n.toLong()).toString()
    }
}
