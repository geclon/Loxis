package com.gw7.netbridge.health.sync

import org.junit.Assert.*
import org.junit.Test

class HealthSyncPowerTest {
    @Test fun externalRefreshIsSingleFlightEvenAfterCooldown() {
        val gate = HealthFlushGate()
        val first = gate.begin(0)!!
        repeat(100) { assertNull(gate.begin(it.toLong())) }
        assertNull(gate.begin(15_000)) // First request has not finished.
        gate.finish(first)
        assertNull(gate.begin(14_999))
        val second = gate.begin(15_000)!!
        gate.finish(first)
        assertNull(gate.begin(30_000)) // Stale completion cannot clear the new request.
        gate.finish(second)
        assertNotNull(gate.begin(30_000))
    }

    @Test fun commitsCoalesceDuringProgressThenBecomeReadyOnEofOrQuiet() {
        val gate = HealthAnnouncementGate()
        gate.progress(0)
        repeat(100) { gate.changed() }
        assertEquals(30_000L, gate.waitMs(0)!!)
        assertFalse(gate.takeReady(29_999))
        gate.progress(29_999)
        assertEquals(29_999L, gate.waitMs(30_000)!!)
        gate.endPull()
        assertTrue(gate.takeReady(30_000))
        assertFalse(gate.takeReady(30_000))
        gate.progress(31_000); gate.changed()
        assertFalse(gate.takeReady(60_999))
        assertTrue(gate.takeReady(61_000)) // Aborted pull; pending rows are not stranded.
        gate.changed(); gate.reset()
        assertNull(gate.waitMs(61_001)) // Owner change discards only old notification state.
    }

    @Test fun commitDuringQueueQueryStaysDirty() {
        val gate = HealthAnnouncementGate()
        gate.changed(); assertTrue(gate.takeReady(0))
        gate.changed() // SQLite commit concurrently with a pending-row query.
        assertTrue(gate.pending)
        gate.progress(10)
        assertFalse(gate.takeReady(10))
        gate.endPull()
        assertTrue(gate.takeReady(11))
        assertNull(gate.waitMs(11))
    }

    @Test fun genuineTransferLongerThanWatchdogRefreshesWithoutPerFrameAcquisition() {
        val lease = HealthTransferLease()
        val owner = HealthLeaseOwner(1, "approved")
        var acquisitions = 0
        var signals = 0
        var previous: Long? = null
        for (time in 0L..45_000L step 100) {
            val decision = lease.progress(owner, time, held = acquisitions != 0)
            if (decision.acquire) acquisitions++
            if (decision.signal) signals++
            assertEquals(HealthTransferLease.IDLE_MS, lease.untilIdle(decision.ticket, time)!!)
            previous?.let { assertNull(lease.untilIdle(it, time)) }
            previous = decision.ticket
        }
        assertEquals(5, acquisitions)
        assertEquals(23, signals)
        assertEquals(1L, lease.untilIdle(previous!!, 46_999L)!!)
        assertEquals(0L, lease.untilIdle(previous!!, 47_000L)!!)
        lease.release()
        assertNull(lease.owner)
        assertNull(lease.untilIdle(previous!!, 47_000L))
    }

    @Test fun oldIdleAndOldPeerCannotReleaseTheNewLease() {
        val lease = HealthTransferLease()
        val old = lease.progress(HealthLeaseOwner(1, "a"), 100, false)
        val replacement = lease.progress(HealthLeaseOwner(2, "b"), 200, true)
        assertTrue(replacement.replace)
        assertTrue(replacement.acquire)
        assertNull(lease.untilIdle(old.ticket, 3_000))
        assertEquals(HealthLeaseOwner(2, "b"), lease.owner)
        assertEquals(1L, lease.untilIdle(replacement.ticket, 2_199)!!)
        // Also renew if the actual system watchdog released the lock before the next progress.
        assertTrue(lease.progress(HealthLeaseOwner(2, "b"), 2_200, false).acquire)
    }
    @Test fun failingPendingQueryRestoresDirtyBitWithBoundedBackoffAndResets() {
        val gate = HealthAnnouncementGate()
        gate.changed()
        assertTrue(gate.takeReady(0))
        gate.queryFailed(10)
        assertTrue(gate.pending)
        gate.changed() // a newer row does not thrash the writer while it is failing
        assertFalse(gate.takeReady(1_009))
        assertTrue(gate.takeReady(1_010))
        gate.queried()
        assertNull(gate.waitMs(1_010))
        gate.changed(); assertTrue(gate.takeReady(1_011))
        var now = 2_000L
        repeat(10) {
            gate.queryFailed(now)
            val delay = gate.waitMs(now)!!
            assertTrue(delay in 1_000L..30_000L)
            assertFalse(gate.takeReady(now + delay - 1))
            now += delay
            assertTrue(gate.takeReady(now))
        }
        gate.queryFailed(now)
        gate.clearPending() // manual Sync now owns the immediate request instead
        assertNull(gate.waitMs(now))
        gate.changed(); gate.reset() // owner replacement discards only the old signal, not SQL rows
        assertNull(gate.waitMs(now))
    }

    @Test fun identicalRangesAndRewindsNeverRenewIdleLease() {
        val ranges = HealthEnvelopeProgress(cap = 2)
        val lease = HealthTransferLease()
        val owner = HealthLeaseOwner(1, "phone")
        assertTrue(ranges.delivered("first", 0, 80))
        val first = lease.progress(owner, 0, false)
        for (i in 1L..30L) {
            assertFalse(ranges.delivered("first", 0, 80))
            assertFalse(ranges.delivered("first", 10, 80)) // Read Blob
            assertEquals(if (i == 1L) 1_000L else 0L, lease.untilIdle(first.ticket, i * 1_000L)!!)
        }
        assertFalse(ranges.delivered("first", 81, 90)) // cannot claim a gap as progress
        assertTrue(ranges.delivered("first", 80, 90))
        assertTrue(ranges.delivered("second", 0, 10))
        assertFalse(ranges.delivered("third", 0, 10)) // bounded and fail closed for power only
        ranges.clear()
        assertTrue(ranges.delivered("third", 0, 10))
    }
}
