package com.gw7.netbridge.reminders

import android.content.Context
import com.gw7.netbridge.storage.writeAtomically
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal class SyncedRemindersStore(
    private val file: File, private val clock: () -> Long = System::currentTimeMillis
) {
    private data class Source(val items: Map<String, SyncedReminder>, val ack: ReminderDeltaAck)
    private data class Snapshot(val sources: Map<String, Source>, val lastSyncedMs: Long) {
        fun sortedItems() = sources.values.flatMap { it.items.values }.sortedWith(
            compareBy<SyncedReminder> { it.isCompleted }.thenBy { it.dueAtMs ?: Long.MAX_VALUE }
                .thenBy { it.title }.thenBy { it.reminderId }
        )
    }
    private var snapshot = Snapshot(emptyMap(), 0)
    private val readFailure = runCatching { snapshot = read() }.exceptionOrNull()
    val isReadable get() = readFailure == null
    private val mutableItems = MutableStateFlow(snapshot.sortedItems())
    val items = mutableItems.asStateFlow()

    @Synchronized
    fun apply(delta: ReminderDelta, hash: String): ReminderDeltaAck {
        readFailure?.let { throw it }
        val source = snapshot.sources[delta.deviceId]
        if (source?.ack?.batchId == delta.batchId) {
            require(source.ack.verifiedSha256 == hash)
            return source.ack
        }
        val updated = source?.items.orEmpty().toMutableMap()
        delta.deletions.forEach { updated.remove(it) }
        delta.upserts.forEach { updated[it.reminderId] = it }
        val ack = ReminderDeltaAck(delta.batchId, hash, delta.upserts.size, delta.deletions.size)
        val next = Snapshot(snapshot.sources + (delta.deviceId to Source(updated, ack)), clock())
        val sources = JSONObject()
        next.sources.forEach { (deviceId, data) ->
            sources.put(deviceId, JSONObject().put("ack", data.ack.toJson())
                .put("items", JSONArray(data.items.values.map { it.toJson() })))
        }
        file.writeAtomically(JSONObject().put("sources", sources).put("lastSyncedMs", next.lastSyncedMs)
            .toString().encodeToByteArray())
        snapshot = next
        mutableItems.value = next.sortedItems()
        return ack
    }

    @Synchronized
    fun statusJson(): String {
        readFailure?.let { throw it }
        return JSONObject().put("protocol", REMINDER_DELTA_PROTOCOL)
            .put("reminderCount", items.value.size).put("lastSyncedMs", snapshot.lastSyncedMs).toString()
    }

    private fun read(): Snapshot {
        if (!file.exists()) return Snapshot(emptyMap(), 0)
        val json = JSONObject(file.readText())
        val sources = json.getJSONObject("sources")
        return Snapshot(sources.keys().asSequence().associateWith { id ->
            val source = sources.getJSONObject(id)
            val items = source.getJSONArray("items")
            Source(List(items.length()) { SyncedReminder.fromJson(items.getJSONObject(it)) }
                .associateBy { it.reminderId }, ReminderDeltaAck.fromJson(source.getJSONObject("ack")))
        }, json.getLong("lastSyncedMs"))
    }

    companion object {
        private var instance: SyncedRemindersStore? = null

        @Synchronized
        fun get(context: Context) = instance ?: SyncedRemindersStore(File(context.noBackupFilesDir, "gw7_reminders.json"))
            .also { instance = it }
    }
}
