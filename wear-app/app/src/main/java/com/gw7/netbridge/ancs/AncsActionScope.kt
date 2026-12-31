package com.gw7.netbridge.ancs

import java.util.UUID

/** Process-local capability. A reused 32-bit UID alone never authorizes a command. */
internal data class AncsActionKey(val session: String, val uid: Long, val revision: Long, val token: String)
internal data class AncsTap(val key: AncsActionKey, val kind: Int) {
    companion object { const val LOCAL = -1 }
}

internal class AncsActionScope(private val limit: Int = 512) {
    private class Entry(val key: AncsActionKey, var reserved: Int? = null, var used: Boolean = false)
    private var session = UUID.randomUUID().toString()
    private var nextRevision = 0L
    private val active = LinkedHashMap<Long, Entry>()
    fun reset() { active.clear(); nextRevision = 0; session = UUID.randomUUID().toString() }
    fun advance(uid: Long): AncsActionKey {
        active.remove(uid)
        while (active.size >= limit) active.remove(active.keys.first())
        return AncsActionKey(session, uid, ++nextRevision, UUID.randomUUID().toString()).also {
            active[uid] = Entry(it)
        }
    }
    fun current(key: AncsActionKey): Boolean = active[key.uid]?.key == key
    fun key(uid: Long): AncsActionKey? = active[uid]?.key
    fun forget(uid: Long) { active.remove(uid) }
    fun reserve(tap: AncsTap): Boolean {
        val e = active[tap.key.uid] ?: return false
        if (tap.kind !in 0..1 || e.key != tap.key || e.used || e.reserved != null) return false
        e.reserved = tap.kind
        return true
    }
    fun consume(tap: AncsTap): Boolean {
        val e = active[tap.key.uid] ?: return false
        if (e.key != tap.key || e.used || e.reserved != tap.kind) return false
        e.used = true
        return true
    }
}
