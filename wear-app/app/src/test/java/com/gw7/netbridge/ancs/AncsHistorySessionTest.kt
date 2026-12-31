package com.gw7.netbridge.ancs

import org.junit.Assert.*
import org.junit.Test

class AncsHistorySessionTest {
    private var n = 0
    private val journal = AncsHistorySession(2) { "event-${++n}" }
    private val withdrawn = mutableListOf<String>()
    private fun observe(uid:Long, type:AncsEventId, now:Long, consent:String?="allow",
        flags:Int=0, category:Int=4) = journal.receive(
            AncsNotificationEvent(type, AncsEventFlags(flags), category, 0, uid), now, consent
        ) { withdrawn.add(it) }
    @Test fun noReplayNoBackfill() {
        observe(1,AncsEventId.ADDED,100,null)
        observe(1,AncsEventId.MODIFIED,200)
        observe(2,AncsEventId.ADDED,220,flags=AncsEventFlags.PRE_EXISTING)
        observe(3,AncsEventId.ADDED,250,category=1)
        observe(4,AncsEventId.ADDED,300,category=250)
        (1L..4L).forEach { assertNull(journal.ticket(it)) }
    }
    @Test fun modifyWithdrawsAndKeepsFirstReceipt() {
        observe(1,AncsEventId.ADDED,100)
        val original=journal.ticket(1)!!
        observe(1,AncsEventId.MODIFIED,200)
        assertEquals(original, journal.ticket(1)); assertEquals(listOf(original.id),withdrawn)
        observe(1,AncsEventId.REMOVED,300); assertNull(journal.ticket(1))
        observe(1,AncsEventId.MODIFIED,310); assertNull(journal.ticket(1))
        observe(1,AncsEventId.ADDED,400); assertNotEquals(original.id,journal.ticket(1)!!.id)
    }
    @Test fun revokeAndSessionResetCannotResurrect() {
        observe(1,AncsEventId.ADDED,10,consent="old")
        observe(1,AncsEventId.MODIFIED,20,consent="new"); assertNull(journal.ticket(1))
        observe(2,AncsEventId.ADDED,30)
        journal.reset(); observe(2,AncsEventId.MODIFIED,40); assertNull(journal.ticket(2))
    }
    @Test fun boundedMapWithDuplicatesAndFilterRevoke() {
        observe(1,AncsEventId.ADDED,10); val original=journal.ticket(1)!!
        observe(1,AncsEventId.ADDED,20); assertEquals(original,journal.ticket(1))
        observe(2,AncsEventId.ADDED,30); observe(3,AncsEventId.ADDED,40)
        assertEquals(listOf(original.id), withdrawn); assertNull(journal.ticket(1))
        journal.forget(2) { withdrawn.add(it) }
        observe(2,AncsEventId.MODIFIED,50); assertNull(journal.ticket(2))
    }
}
