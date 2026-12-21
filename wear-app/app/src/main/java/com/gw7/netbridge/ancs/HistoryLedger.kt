package com.gw7.netbridge.ancs

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

/** Deliberately no user content, sender, action, ANCS UID, or source-provided timestamp. */
internal data class HistoryEntry(
    val id: String,
    val appId: String,
    val category: Int,
    val receivedAtMillis: Long,
    val flags: Int = 0
)

internal data class HistorySnapshot(
    val enabled: Boolean = false,
    val entries: List<HistoryEntry> = emptyList(),
    val available: Boolean = true
)

internal interface HistoryBackend {
    fun read(): ByteArray?
    fun write(plaintext: ByteArray)
    fun erase()
}

/** The sole writer. A missing file means OFF; an opted-in empty history still has an owner. */
internal class HistoryLedger(
    private val backend: HistoryBackend,
    private val now: () -> Long,
    private val elapsed: () -> Long = { -1L },
    private val boot: () -> Int = { -1 },
    private val onExpiry: (Long?) -> Unit = {},
    private val onChanged: () -> Unit = {}
) {
    private data class Saved(
        val owner: String,
        val consent: String,
        val since: Long,
        val wall: Long,
        val uptime: Long,
        val boot: Int,
        val rows: List<HistoryEntry>
    )
    private data class Time(val wall: Long, val uptime: Long, val boot: Int)
    private data class Change<T>(val state: Saved?, val result: T)
    private var eraseBeforeReuse = false
    private var available = true
    private var highWater = 0L

    fun snapshot(peer: String): HistorySnapshot = transaction(HistorySnapshot(available = false)) { state, _ ->
        Change(state, if (state == null || state.owner != peer) HistorySnapshot()
            else HistorySnapshot(enabled = true, entries = state.rows.toList()))
    }
    fun isEnabled(peer: String): Boolean = snapshot(peer).enabled
    fun consentToken(peer: String): String? = transaction(null as String?) { s, _ -> Change(s, s?.takeIf { it.owner == peer }?.consent) }
    fun selectedPeer(): String? = transaction(null as String?) { s, _ -> Change(s, s?.owner) }

    fun setEnabled(peer: String, enabled: Boolean): Boolean = transaction(false) { state, t ->
        when {
            !PEER.matches(peer) -> Change(state, false)
            !enabled -> Change(if (state?.owner == peer) null else state, true)
            state?.owner == peer -> Change(state, true)
            else -> Change(Saved(peer, UUID.randomUUID().toString(), t.wall, t.wall, t.uptime, t.boot, emptyList()), true)
        }
    }

    /** Selecting a different bonded device must not grant capture to that device. */
    fun selectPeer(peer: String?): Boolean = transaction(false) { state, _ ->
        Change(state?.takeIf { it.owner == peer }, peer == null || PEER.matches(peer))
    }
    fun forget(peer: String): Boolean = setEnabled(peer, false)
    fun clear(peer: String): Boolean = transaction(false) { state, t ->
        if (state == null || state.owner != peer) Change(state, false)
        else Change(state.copy(since = t.wall, consent = UUID.randomUUID().toString(), rows = emptyList()), true)
    }

    fun record(peer: String, eventId: String, appId: String, category: Int,
               receivedAtMillis: Long, flags: Int = 0, consentToken: String? = null): Boolean = transaction(false) { state, t ->
        if (state == null || state.owner != peer || (consentToken != null && consentToken != state.consent) ||
            !EVENT.matches(eventId) || !APP.matches(appId) ||
            category !in 0..11 || receivedAtMillis < state.since || !live(receivedAtMillis, t.wall)) {
            Change(state, false)
        } else {
            val previous = state.rows.firstOrNull { it.id == eventId }
            // Metadata updates can change the admitted flags/category, never the receipt time.
            val entry = HistoryEntry(eventId, appId, category, previous?.receivedAtMillis ?: receivedAtMillis, flags and 0x05)
            val rows = if (entry == previous) state.rows else
                (listOf(entry) + state.rows.filterNot { it.id == eventId })
                    .sortedByDescending { it.receivedAtMillis }.take(MAX)
            Change(state.copy(rows = rows), true)
        }
    }

    fun remove(peer: String, eventId: String): Boolean = transaction(false) { state, _ ->
        if (state == null || state.owner != peer) Change(state, false)
        else Change(state.copy(rows = state.rows.filterNot { it.id == eventId }), true)
    }

    fun prunePolicy(peer: String, allow: (String, Int, Int) -> Boolean): Boolean = transaction(false) { state, _ ->
        if (state == null || state.owner != peer) Change(state, false)
        else Change(state.copy(rows = state.rows.filter { allow(it.appId, it.category, it.flags) }), true)
    }

    fun reconcile() { transaction(Unit) { state, _ -> Change(state, Unit) } }

    @Synchronized private fun <T> transaction(failure: T, block: (Saved?, Time) -> Change<T>): T {
        try {
            if (eraseBeforeReuse) { backend.erase(); eraseBeforeReuse = false }
            val wall = now()
            require(wall in 1..Long.MAX_VALUE-TTL)
            val t = Time(wall, elapsed(), boot())
            val previous = backend.read()?.let { bytes ->
                try { decode(bytes) } finally { bytes.fill(0) }
            }
            // A backward wall-clock jump must not prolong retention. A stable boot's elapsed
            // clock also catches time changes between reads (including across process death).
            val sameBoot = previous != null && t.boot >= 0 && previous.boot == t.boot &&
                previous.uptime >= 0L && t.uptime >= previous.uptime
            val expected = if (previous != null && sameBoot) {
                val delta = t.uptime - previous.uptime
                if (delta > Long.MAX_VALUE - previous.wall) Long.MAX_VALUE else previous.wall + delta
            } else 0L
            val rollback = wall < highWater || (previous != null && wall < previous.wall) ||
                (expected > wall && expected - wall > 2000L)
            val safeNow = maxOf(wall, expected)
            val state = previous?.let { saved ->
                if (rollback) saved.copy(since = wall, consent = UUID.randomUUID().toString(), rows = emptyList())
                else saved.copy(rows = saved.rows.filter { live(it.receivedAtMillis, safeNow) })
            }
            highWater = wall
            val change = block(state, t)
            var after = change.state
            // Keep last clock checkpoint without a write on every UI poll.
            if (after != null && (after != previous || rollback || after.boot != t.boot ||
                    wall - after.wall >= 60L * 60L * 1000L)) {
                after = after.copy(wall = wall, uptime = t.uptime, boot = t.boot)
            }
            if (after != previous) {
                if (after == null) backend.erase() else {
                    // Explicit clear, changing owner, or clock rollback destroys the old key first.
                    if (previous != null && previous.consent != after.consent) backend.erase()
                    val bytes = encode(after)
                    try { backend.write(bytes) } finally { bytes.fill(0) }
                }
            }
            if (after != previous || !available) onChanged()
            available = true
            signal(after)
            return change.result
        } catch (_: Exception) {
            // Never return stale entries or silently use plaintext after key, format, or I/O failure.
            eraseBeforeReuse = true
            try { backend.erase(); eraseBeforeReuse = false } catch (_: Exception) { }
            if (available) onChanged()
            available = false
            signal(null)
            return failure
        }
    }

    private fun signal(state: Saved?) {
        // OS cleanup alarms can be deferred. Admission and reads enforce TTL independently.
        try { onExpiry(state?.rows?.minOfOrNull { it.receivedAtMillis + TTL }) } catch (_: RuntimeException) { }
    }

    private fun encode(state: Saved): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(FORMAT); d.writeUTF(state.owner); d.writeUTF(state.consent); d.writeLong(state.since)
            d.writeLong(state.wall); d.writeLong(state.uptime); d.writeInt(state.boot)
            d.writeInt(state.rows.size)
            for (e in state.rows) {
                d.writeUTF(e.id); d.writeUTF(e.appId); d.writeByte(e.category)
                d.writeLong(e.receivedAtMillis); d.writeByte(e.flags)
            }
        }
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray): Saved = DataInputStream(ByteArrayInputStream(bytes)).use { d ->
        require(bytes.size <= MAX_BYTES && d.readInt() == FORMAT)
        val owner = d.readUTF(); val consent = d.readUTF(); val since = d.readLong(); val wall = d.readLong()
        val uptime = d.readLong(); val boot = d.readInt()
        require(PEER.matches(owner) && EVENT.matches(consent) && since > 0 && since <= wall && wall <= Long.MAX_VALUE-TTL)
        val count = d.readInt(); require(count in 0..MAX)
        val ids = HashSet<String>()
        val rows = List(count) {
            val id = d.readUTF(); val app = d.readUTF(); val cat = d.readUnsignedByte()
            val at = d.readLong(); val flags = d.readUnsignedByte()
            require(EVENT.matches(id) && ids.add(id) && APP.matches(app) && cat in 0..11 &&
                at in since..wall && flags == (flags and 0x05))
            HistoryEntry(id, app, cat, at, flags)
        }.sortedByDescending { it.receivedAtMillis }
        require(d.read() == -1)
        Saved(owner, consent, since, wall, uptime, boot, rows)
    }

    companion object {
        const val TTL = 48L * 60L * 60L * 1000L
        const val MAX = 256
        const val MAX_BYTES = 96 * 1024
        private const val FORMAT = 1
        private val PEER = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")
        private val EVENT = Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")
        private val APP = Regex("[A-Za-z0-9][A-Za-z0-9.-]{0,254}")
        private fun live(at: Long, now: Long): Boolean = at > 0 && at <= now && now - at < TTL
    }
}
