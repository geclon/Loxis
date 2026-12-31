package com.gw7.netbridge.calls

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog.Calls
import android.telephony.PhoneNumberUtils
import android.util.Log
import androidx.core.content.PermissionChecker
import com.gw7.netbridge.map.PbapClient.CallHistoryEntry
import com.gw7.netbridge.map.PbapClient.CallKind
import kotlin.math.abs

internal object SystemCallLogMirror {
    data class Summary(
        val inserted: Int = 0,
        val skippedDuplicate: Int = 0,
        val permissionGranted: Boolean,
        val error: Error? = null
    )

    enum class Error { ACCESS_DENIED, QUERY_FAILED, INSERT_FAILED }

    data class WatchOriginatedCall(val number: String?, val timestampMs: Long)

    private val SAMSUNG_LOGS_CALL_URI = Uri.parse("content://logs/call")
    private const val COL_SEC_COMPANION_CALLLOG_ID = "sec_companion_calllog_id"
    private const val WATCH_ORIGIN_MATCH_WINDOW_MS = 120_000L
    const val WATCH_ORIGIN_BLANK_NUMBER_WINDOW_MS = 15_000L
    private data class Row(val id: Long?, val date: Long, val durationSec: Long, var companionId: Long?)

    private const val DATE_TOLERANCE_MS = 5_000L
    private val permissions = listOf(Manifest.permission.WRITE_CALL_LOG, Manifest.permission.READ_CALL_LOG)
    private data class CallKey(val number: String, val type: Int)

    fun missingPermissions(context: Context): List<String> = permissions.filter {
        context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }

    fun normalizedDigits(number: String?) = PhoneNumberUtils.normalizeNumber(number.orEmpty()).orEmpty().filter(Char::isDigit)

    private fun isWatchOriginated(event: CallHistoryEntry, call: WatchOriginatedCall): Boolean {
        val distance = abs(event.timestampMs - call.timestampMs)
        if (call.number.isNullOrBlank()) return distance <= WATCH_ORIGIN_BLANK_NUMBER_WINDOW_MS
        if (distance > WATCH_ORIGIN_MATCH_WINDOW_MS) return false
        val a = normalizedDigits(event.number)
        val b = normalizedDigits(call.number)
        val length = minOf(9, a.length, b.length)
        return a.isNotEmpty() && (a == b || length >= 7 && a.takeLast(length) == b.takeLast(length))
    }

    private fun matchWatchCalls(events: List<CallHistoryEntry>, calls: List<WatchOriginatedCall>): Set<CallHistoryEntry> {
        val available = events.filter { it.kind == CallKind.DIALED }.toMutableSet()
        val matched = mutableSetOf<CallHistoryEntry>()
        // Match known numbers first, then assign each anonymous tap to the nearest remaining call.
        for (call in calls.sortedBy { it.number.isNullOrBlank() }) {
            val event = available.filter { isWatchOriginated(it, call) }
                .minByOrNull { abs(it.timestampMs - call.timestampMs) } ?: continue
            matched.add(event)
            available.remove(event)
        }
        return matched
    }

    private fun updateCompanionTag(resolver: ContentResolver, rowId: Long, companionId: Long?): Boolean {
        val values = ContentValues().apply {
            if (companionId == null) putNull(COL_SEC_COMPANION_CALLLOG_ID)
            else put(COL_SEC_COMPANION_CALLLOG_ID, companionId)
        }
        return runCatching {
            resolver.update(SAMSUNG_LOGS_CALL_URI, values, "${Calls._ID} = ?", arrayOf(rowId.toString())) > 0
        }.getOrElse {
            if (it is SecurityException || it !is RuntimeException) throw it
            if (it !is IllegalArgumentException && it !is UnsupportedOperationException) {
                Log.w("SystemCallLog", "Companion tag update failed: ${it.javaClass.simpleName}")
            }
            false
        }
    }

    private fun Row.reconcileOrigin(resolver: ContentResolver, watchOriginated: Boolean) {
        val rowId = id ?: return
        val hasWatchBadge = (companionId ?: 0L) <= 0
        if (durationSec != 0L || hasWatchBadge == watchOriginated) return
        val tag = if (watchOriginated) null else rowId.coerceAtLeast(1L)
        if (updateCompanionTag(resolver, rowId, tag)) companionId = tag
    }

    @Synchronized
    fun sync(
        context: Context, events: List<CallHistoryEntry>, watchOriginatedCalls: List<WatchOriginatedCall> = emptyList()
    ): Summary {
        if (missingPermissions(context).isNotEmpty()) return Summary(permissionGranted = false)
        if (events.isEmpty()) return Summary(permissionGranted = true)

        val resolver = context.contentResolver
        val rowsByCall = mutableMapOf<CallKey, MutableList<Row>>()
        var samsungSupported = false
        val prefs = context.getSharedPreferences("gw7_call_log_mirror_dedup", Context.MODE_PRIVATE)
        var usedLocalDedup = false
        runCatching {
            // A denied read app-op can return an empty cursor instead of throwing.
            if (permissions.any { PermissionChecker.checkSelfPermission(context, it) != PermissionChecker.PERMISSION_GRANTED }) {
                return Summary(permissionGranted = true, error = Error.ACCESS_DENIED)
            }
            val columns = arrayOf(Calls._ID, Calls.NUMBER, Calls.TYPE, Calls.DATE, Calls.DURATION)
            val samsung = try {
                resolver.query(SAMSUNG_LOGS_CALL_URI, columns + COL_SEC_COMPANION_CALLLOG_ID, null, null, null)
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            }
            samsungSupported = samsung != null
            val cursor = samsung ?: resolver.query(Calls.CONTENT_URI, columns, null, null, null)
            checkNotNull(cursor).use {
                var count = 0
                while (count < 500 && it.moveToNext()) {
                    count++
                    val key = CallKey(PhoneNumberUtils.normalizeNumber(it.getString(1).orEmpty()).orEmpty(), it.getInt(2))
                    val companionId = if (samsungSupported && !it.isNull(5)) it.getLong(5) else null
                    rowsByCall.getOrPut(key) { mutableListOf() }.add(Row(it.getLong(0), it.getLong(3), it.getLong(4), companionId))
                }
            }
        }.onFailure {
            if (it is SecurityException) {
                Log.w("SystemCallLog", "Query denied: ${it.message}")
                return Summary(permissionGranted = true, error = Error.ACCESS_DENIED)
            }
            Log.w("SystemCallLog", "Query fallback to local dedup: ${it.javaClass.simpleName}: ${it.message}")
            samsungSupported = false
            usedLocalDedup = true
            prefs.getStringSet("keys", emptySet()).orEmpty().forEach { entry ->
                val parts = entry.split('|')
                if (parts.size == 3) {
                    val type = parts[1].toIntOrNull()
                    val ts = parts[2].toLongOrNull()
                    if (type != null && ts != null) {
                        rowsByCall.getOrPut(CallKey(parts[0], type)) { mutableListOf() }.add(Row(null, ts, 0, null))
                    }
                }
            }
        }

        var inserted = 0
        var duplicates = 0
        var error: Error? = null
        val newLocalKeys = if (usedLocalDedup) prefs.getStringSet("keys", emptySet()).orEmpty().toMutableSet() else mutableSetOf()
        val watchEvents = matchWatchCalls(events, watchOriginatedCalls)
        for (event in events) {
            val type = when (event.kind) {
                CallKind.RECEIVED -> Calls.INCOMING_TYPE
                CallKind.DIALED -> Calls.OUTGOING_TYPE
                CallKind.MISSED -> Calls.MISSED_TYPE
            }
            val number = event.number.orEmpty()
            val norm = PhoneNumberUtils.normalizeNumber(number).orEmpty()
            val key = CallKey(norm, type)
            val watchOriginated = event in watchEvents
            val rows = rowsByCall.getOrPut(key) { mutableListOf() }
            val earliest = event.timestampMs.coerceAtLeast(Long.MIN_VALUE + DATE_TOLERANCE_MS) - DATE_TOLERANCE_MS
            val latest = event.timestampMs.coerceAtMost(Long.MAX_VALUE - DATE_TOLERANCE_MS) + DATE_TOLERANCE_MS
            val existing = rows.filter { it.date in earliest..latest }.minByOrNull { abs(it.date - event.timestampMs) }
            if (existing != null) {
                duplicates++
                try {
                    if (samsungSupported) existing.reconcileOrigin(resolver, watchOriginated)
                } catch (_: SecurityException) {
                    error = Error.ACCESS_DENIED
                    break
                }
                continue
            }
            val values = ContentValues().apply {
                put(Calls.NUMBER, number)
                put(Calls.TYPE, type)
                put(Calls.DATE, event.timestampMs)
                put(Calls.DURATION, 0L)
                put(Calls.CACHED_NAME, event.name)
                put(Calls.NEW, 0)
                put(Calls.IS_READ, 1)
            }
            runCatching {
                val uri = checkNotNull(resolver.insert(Calls.CONTENT_URI, values))
                inserted++
                val id = runCatching { ContentUris.parseId(uri) }.getOrDefault(-1L).takeIf { it > 0 }
                val row = Row(id, event.timestampMs, 0, null)
                rows.add(row)
                if (samsungSupported) row.reconcileOrigin(resolver, watchOriginated)
                if (usedLocalDedup) newLocalKeys.add("$norm|$type|${event.timestampMs}")
            }.onFailure {
                Log.w("SystemCallLog", "Write failed: ${it.javaClass.simpleName}: ${it.message}")
                error = if (it is SecurityException) Error.ACCESS_DENIED else Error.INSERT_FAILED
            }
            if (error == Error.ACCESS_DENIED) break
        }
        if (usedLocalDedup && inserted > 0) {
            val capped = if (newLocalKeys.size > 500) newLocalKeys.toList().takeLast(500).toSet() else newLocalKeys
            prefs.edit().putStringSet("keys", capped).apply()
        }
        Log.i("SystemCallLog", "Synced: inserted=$inserted skipped=$duplicates error=$error")
        return Summary(inserted, duplicates, permissionGranted = true, error = error)
    }
}
