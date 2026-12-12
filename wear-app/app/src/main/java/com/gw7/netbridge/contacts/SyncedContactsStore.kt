package com.gw7.netbridge.contacts

import com.gw7.netbridge.storage.writeAtomically
import java.io.File
import java.io.FileNotFoundException
import java.text.Normalizer
import java.util.Locale
import org.json.JSONObject

internal class SyncedContactsStore(private val file: File) {
    data class Snapshot(
        val devices: Map<String, Map<String, SyncedContact>> = emptyMap(),
        val lastBatchId: String? = null,
        val lastSyncedMs: Long = 0
    ) {
        val contacts: List<SyncedContact>
            get() {
                val seen = mutableSetOf<Pair<String, List<String>>>()
                return devices.values.flatMap { it.values }.associateBy { it.contactId }.values
                    .sortedBy { it.contactId }
                    .map { contact ->
                        contact.copy(phones = contact.phones.sortedBy { it.number }
                            .distinctBy { it.number.removePrefix("+") })
                    }.filter { contact ->
                        val name = Normalizer.normalize(contact.displayName.trim(), Normalizer.Form.NFC)
                            .lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
                        val phones = contact.phones.map { it.number.removePrefix("+") }.sorted()
                        name.isEmpty() || phones.isEmpty() || seen.add(name to phones)
                    }
            }
    }

    fun read(): Snapshot {
        val bytes = try {
            file.readBytes()
        } catch (failure: FileNotFoundException) {
            if (file.exists()) throw failure
            return Snapshot()
        }
        val json = JSONObject(bytes.decodeToString())
        val devices = json.getJSONObject("devices")
        return Snapshot(devices.keys().asSequence().associateWith { device ->
            val contacts = devices.getJSONObject(device)
            contacts.keys().asSequence().associateWith { SyncedContact.parse(contacts.getJSONObject(it)) }
        }, json.optString("lastBatchId").takeUnless { json.isNull("lastBatchId") }, json.optLong("lastSyncedMs"))
    }

    fun apply(batch: ContactDeltaBatch, current: Snapshot = read(), now: Long = System.currentTimeMillis()): Snapshot {
        val contacts = current.devices[batch.deviceId].orEmpty().toMutableMap()
        batch.deletions.forEach { contacts.remove(it) }
        batch.upserts.forEach { contacts[it.contactId] = it }
        val snapshot = Snapshot(current.devices + (batch.deviceId to contacts), batch.batchId, now)
        val devices = JSONObject(snapshot.devices.mapValues { (_, contacts) ->
            JSONObject(contacts.mapValues { it.value.json() })
        })
        val bytes = JSONObject().put("devices", devices).put("lastBatchId", snapshot.lastBatchId)
            .put("lastSyncedMs", snapshot.lastSyncedMs).toString().encodeToByteArray()
        file.writeAtomically(bytes)
        return snapshot
    }
}
