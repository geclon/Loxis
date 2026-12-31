package com.gw7.netbridge.feature

import com.gw7.netbridge.ancs.AncsNotificationFilterOptions
import com.gw7.netbridge.ancs.AncsNotificationRules
import java.io.ByteArrayOutputStream
import kotlin.random.Random

// All integers are little-endian. A page is read on demand, never on notification delivery.
// Send labels (falling back to the app identifier), flags and temporary row numbers only.
internal class NotificationFilterSync(
    private val read: () -> AncsNotificationRules,
    private val setOptions: (AncsNotificationFilterOptions) -> Boolean,
    private val setAllowed: (String, Boolean) -> Boolean,
    private val storeRevision: () -> Long = { 0L }
) {
    private var revision = 0L
    private var rows = emptyList<String>()
    private var snapshotVersion = 0L
    private var snapshot: AncsNotificationRules? = null

    fun clear() {
        rows = emptyList()
        snapshot = null
        revision = 0
    }

    fun handle(request: ByteArray): ByteArray {
        if (!validRequest(request)) return FeatureStatus.INVALID.encode()
        val op = request.u8(0)
        val token = request.le(1, 4)
        val value = request.le(5, 2).toInt()
        val rules = read()
        if (op == 0 && token == 0L) {
            // Freeze the mapping so a newly learned or renamed app cannot redirect a toggle.
            rows = rules.apps.sortedBy { (it.displayName ?: it.bundleId).lowercase() }
                .take(256).map { it.bundleId }
            snapshot = rules
            snapshotVersion = storeRevision()
            revision = Random.nextLong(1L, 0x100000000L)
        }
        if (revision == 0L || token != 0L && token != revision) return FeatureStatus.NOT_FOUND.encode()
        val original = snapshot ?: return FeatureStatus.NOT_FOUND.encode()
        // Local watch edits invalidate this snapshot instead of overwriting unseen settings.
        val current = rules.apps.associateBy { it.bundleId }
        if (storeRevision() != snapshotVersion || original.options != rules.options || original.apps.any { current[it.bundleId] != it }) {
            clear()
            return FeatureStatus.NOT_FOUND.encode()
        }
        return when (op) {
            0 -> page(rules, value)
            1 -> {
                val committed = setOptions(AncsNotificationFilterOptions(
                    showSilent = value and 0x1000 != 0,
                    showPreexisting = value and 0x2000 != 0,
                    blockedCategoryIds = AncsNotificationFilterOptions.FILTERABLE_CATEGORY_IDS
                        .filterTo(mutableSetOf()) { value and (1 shl it) == 0 },
                    respectWatchDnd = value and 0x4000 != 0
                ))
                if (!committed) FeatureStatus.FAILED.encode() else {
                    snapshot = read()
                    snapshotVersion = storeRevision()
                    FeatureStatus.OK.encode()
                }
            }
            else -> {
                val key = rows.getOrNull(value) ?: return FeatureStatus.NOT_FOUND.encode()
                if (!setAllowed(key, request.u8(7) == 1)) FeatureStatus.FAILED.encode() else {
                    snapshot = read()
                    snapshotVersion = storeRevision()
                    FeatureStatus.OK.encode()
                }
            }
        }
    }

    private fun page(rules: AncsNotificationRules, offset: Int): ByteArray {
        if (offset > rows.size) return FeatureStatus.NOT_FOUND.encode()
        val apps = rules.apps.associateBy { it.bundleId }
        val data = ByteArrayOutputStream()
        var index = offset
        while (index < rows.size) {
            val app = apps[rows[index]] ?: return FeatureStatus.NOT_FOUND.encode()
            val label = app.displayName?.takeIf { it.isNotBlank() } ?: app.bundleId
            val name = label.toByteArray(Charsets.UTF_8)
            var count = minOf(name.size, 96)
            while (count < name.size && count > 0 && name.u8(count) in 128..191) count--
            if (count == 0) return FeatureStatus.INVALID.encode()
            if (9 + data.size() + 2 + count > 128) break
            data.write(index)
            data.write(if (app.allowed) count or 128 else count)
            data.write(name, 0, count)
            index++
        }
        val next = if (index < rows.size) index else 65535
        var flags = 0xfff
        val options = rules.options
        for (id in options.blockedCategoryIds) {
            if (id in AncsNotificationFilterOptions.FILTERABLE_CATEGORY_IDS) flags = flags and (1 shl id).inv()
        }
        if (options.showSilent) flags = flags or 0x1000
        if (options.showPreexisting) flags = flags or 0x2000
        if (options.respectWatchDnd) flags = flags or 0x4000
        return FeatureStatus.OK.encode() + littleEndian(revision, 4) + littleEndian(flags.toLong(), 2) +
            littleEndian(next.toLong(), 2) + data.toByteArray()
    }

    companion object {
        fun validRequest(body: ByteArray): Boolean {
            if (body.size !in 7..8) return false
            val token = body.le(1, 4)
            val value = body.le(5, 2).toInt()
            return when (body.u8(0)) {
                0 -> body.size == 7 && value < 256 && (value == 0 || token != 0L)
                1 -> body.size == 7 && token != 0L && value < 32768
                2 -> body.size == 8 && token != 0L && value < 256 && body.u8(7) <= 1
                else -> false
            }
        }

        fun validateReply(body: ByteArray) {
            val status = FeatureStatus.parse(body.u8(0))
            if (body.size == 1) return
            require(status == FeatureStatus.OK && body.size in 9..128 && body.le(1, 4) != 0L)
            require(body.u8(6) < 128)
            val next = body.le(7, 2).toInt()
            var cursor = 9
            var previous = -1
            while (cursor < body.size) {
                require(cursor + 2 <= body.size)
                val id = body.u8(cursor++)
                require(previous < 0 || id == previous + 1)
                previous = id
                val count = body.u8(cursor++) and 127
                require(count in 1..96 && cursor + count <= body.size)
                decodeUtf8(body, cursor, count)
                cursor += count
            }
            require(next == 65535 || next in 1..255 && next == previous + 1)
        }
    }
}
