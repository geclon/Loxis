package com.gw7.netbridge.calls

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.util.Log
import com.gw7.netbridge.ancs.AncsCategoryId
import com.gw7.netbridge.ancs.AncsEventFlags
import com.gw7.netbridge.ancs.AncsEventId
import com.gw7.netbridge.ancs.AncsNotificationEvent
import com.gw7.netbridge.calls.SystemCallLogMirror.WatchOriginatedCall
import com.gw7.netbridge.storage.writeAtomically
import com.gw7.netbridge.map.PbapClient
import com.gw7.netbridge.map.PbapClient.CallHistoryEntry
import com.gw7.netbridge.map.PbapClient.CallKind
import com.gw7.netbridge.map.PbapClient.HistoryException
import com.gw7.netbridge.map.PbapClient.HistoryFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal class CallEventLogStore(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    data class Entry(val uid: Long, val category: AncsCategoryId, val timestampMs: Long)
    data class State(
        val enabled: Boolean = false, val entries: List<Entry> = emptyList(),
        val pbapEntries: List<CallHistoryEntry> = emptyList(),
        val watchOriginatedCalls: List<WatchOriginatedCall> = emptyList()
    )

    private val mutable = MutableStateFlow(read())
    val state = mutable.asStateFlow()
    private val mutableMirrorSummary = MutableStateFlow<SystemCallLogMirror.Summary?>(null)
    val mirrorSummary = mutableMirrorSummary.asStateFlow()

    @Synchronized
    fun replacePbapHistory(entries: List<CallHistoryEntry>): Boolean {
        val next = mutable.value.copy(pbapEntries = entries.sortedByDescending { it.timestampMs }.take(50))
        return next == mutable.value || save(next)
    }

    @Synchronized
    fun recordWatchOriginatedCall(number: String?, timestampMs: Long = clock()): Boolean {
        val current = state.value
        val calls = current.watchOriginatedCalls
        val nearby = calls.filter {
            kotlin.math.abs(it.timestampMs - timestampMs) <= SystemCallLogMirror.WATCH_ORIGIN_BLANK_NUMBER_WINDOW_MS
        }
        val digits = SystemCallLogMirror.normalizedDigits(number)
        if (nearby.any { SystemCallLogMirror.normalizedDigits(it.number) == digits }) return true
        val blank = nearby.filter { it.number.isNullOrBlank() }.minByOrNull { kotlin.math.abs(it.timestampMs - timestampMs) }
        val call = WatchOriginatedCall(number?.takeIf(String::isNotBlank), blank?.timestampMs ?: timestampMs)
        val updated = (calls.filterNot { it == blank } + call).sortedByDescending { it.timestampMs }.take(50)
        return save(current.copy(watchOriginatedCalls = updated))
    }

    @Synchronized
    fun setEnabled(enabled: Boolean) = save(mutable.value.copy(enabled = enabled))

    @Synchronized
    fun clear() = save(mutable.value.copy(entries = emptyList(), pbapEntries = emptyList(), watchOriginatedCalls = emptyList()))

    @Synchronized
    fun recordFromAncs(event: AncsNotificationEvent) {
        val current = state.value
        if (!current.enabled || event.eventId == AncsEventId.REMOVED ||
            event.eventFlags.has(AncsEventFlags.PRE_EXISTING)) return
        val category = when (event.categoryId) {
            AncsCategoryId.INCOMING_CALL.id -> AncsCategoryId.INCOMING_CALL
            AncsCategoryId.MISSED_CALL.id -> AncsCategoryId.MISSED_CALL
            else -> return
        }
        val now = clock()
        if (current.entries.any { it.uid == event.uid && now - it.timestampMs in 0..10_000L }) return
        save(current.copy(entries = (listOf(Entry(event.uid, category, now)) + current.entries).take(50)))
    }

    private fun read(): State = runCatching {
        val json = JSONObject(file.readText())
        val entries = json.getJSONArray("entries")
        val pbap = json.optJSONArray("pbap") ?: JSONArray()
        val origins = json.optJSONArray("watchOriginated") ?: JSONArray()
        State(json.getBoolean("enabled"), List(minOf(entries.length(), 50)) {
            val item = entries.getJSONObject(it)
            Entry(item.getLong("uid"), AncsCategoryId.valueOf(item.getString("category")), item.getLong("time"))
        }, List(minOf(pbap.length(), 50)) {
            val item = pbap.getJSONObject(it)
            CallHistoryEntry(item.getLong("time"), CallKind.valueOf(item.getString("kind")),
                item.optString("name").takeIf(String::isNotEmpty),
                item.optString("number").takeIf(String::isNotEmpty))
        }, List(minOf(origins.length(), 50)) {
            val item = origins.getJSONObject(it)
            WatchOriginatedCall(item.optString("number").takeIf(String::isNotBlank), item.getLong("time"))
        })
    }.getOrDefault(State())

    private fun save(next: State): Boolean = runCatching {
        val entries = JSONArray(next.entries.map {
            JSONObject().put("uid", it.uid).put("category", it.category.name).put("time", it.timestampMs)
        })
        val pbap = JSONArray(next.pbapEntries.map {
            JSONObject().put("time", it.timestampMs).put("kind", it.kind.name)
                .put("name", it.name).put("number", it.number)
        })
        val origins = JSONArray(next.watchOriginatedCalls.map {
            JSONObject().put("time", it.timestampMs).put("number", it.number)
        })
        val bytes = JSONObject().put("enabled", next.enabled).put("entries", entries)
            .put("pbap", pbap).put("watchOriginated", origins).toString().encodeToByteArray()
        file.writeAtomically(bytes)
        mutable.value = next
        true
    }.getOrElse {
        Log.w("CallEventLog", "Call history storage failed")
        false
    }


    companion object {
        private val historyPull = Mutex()

        suspend fun syncPbapIfInteractive(context: Context, preferredDevice: BluetoothDevice? = null): Int? =
            historyPull.withLock {
                try {
                    val entries = PbapClient.pullCallHistoryIfInteractive(context, preferredDevice) ?: return@withLock null
                    withContext(Dispatchers.IO) {
                        val store = get(context)
                        val saved = store.replacePbapHistory(entries)
                        store.mutableMirrorSummary.value = SystemCallLogMirror.sync(context, entries, store.state.value.watchOriginatedCalls)
                        if (!saved) throw HistoryException(HistoryFailure.STORAGE)
                    }
                    entries.size
                } catch (e: HistoryException) {
                    val response = e.response?.let { " ${it.operation}=0x${it.code.toString(16)}" }.orEmpty()
                    Log.w("CallEventLog", "PBAP sync failed: ${e.reason}$response")
                    throw e
                }
            }

        suspend fun mirrorSavedPbapHistory(context: Context) = historyPull.withLock {
            withContext(Dispatchers.IO) {
                val store = get(context)
                val state = store.state.value
                store.mutableMirrorSummary.value = SystemCallLogMirror.sync(context, state.pbapEntries, state.watchOriginatedCalls)
            }
        }

        private var instance: CallEventLogStore? = null

        @Synchronized
        fun get(context: Context) = instance ?: CallEventLogStore(File(context.noBackupFilesDir, "gw7_call_events.json"))
            .also { instance = it }
    }
}
