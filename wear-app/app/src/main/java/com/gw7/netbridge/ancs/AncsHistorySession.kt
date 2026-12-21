package com.gw7.netbridge.ancs

import java.util.UUID

/** Only the live ANCS session knows how an ephemeral notification UID maps to a history row.
 * An unsolicited Modify, reconnect replay, debug notification or previously withheld event
 * is never admitted as a new notification. No titles, bodies, ANCS action keys or peer UIDs
 * reach persistent storage through this type. AncsClient serializes access with its GATT lock.
 */
internal class AncsHistorySession(
    private val limit: Int = 512,
    private val makeId: () -> String = { UUID.randomUUID().toString() }
) {
    data class Ticket(val id: String, val consent: String, val receivedAt: Long)
    private val live = LinkedHashMap<Long, Ticket>()

    fun receive(event: AncsNotificationEvent, now: Long, consent: String?, withdraw: (String) -> Unit) {
        val old = live[event.uid]
        when {
            event.eventId == AncsEventId.REMOVED || consent == null ||
                event.eventFlags.has(AncsEventFlags.PRE_EXISTING) ||
                isProtectedAncsCall(event.categoryId) || event.categoryId !in 0..11 -> forget(event.uid, withdraw)
            event.eventId == AncsEventId.MODIFIED -> {
                // Withdraw old metadata while a possibly newly private or blocked update is unresolved.
                if (old?.consent != consent) forget(event.uid, withdraw) else withdraw(old.id)
            }
            event.eventId == AncsEventId.ADDED -> {
                if (old?.consent == consent) return // duplicate: original receipt and expiration remain
                forget(event.uid, withdraw)
                if (live.size >= limit) forget(live.keys.first(), withdraw)
                live[event.uid] = Ticket(makeId(), consent, now)
            }
        }
    }

    fun ticket(uid: Long): Ticket? = live[uid]
    fun forget(uid: Long, withdraw: (String) -> Unit) { live.remove(uid)?.let { withdraw(it.id) } }
    fun reset() { live.clear() }
}
