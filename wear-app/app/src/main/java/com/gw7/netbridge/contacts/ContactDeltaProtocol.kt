package com.gw7.netbridge.contacts

import org.json.JSONArray
import org.json.JSONObject

internal data class ContactPhone(val label: String, val number: String) {
    fun json() = JSONObject().put("label", label).put("number", number)
}

internal data class SyncedContact(
    val contactId: String,
    val displayName: String,
    val givenName: String,
    val familyName: String,
    val phones: List<ContactPhone>,
    val isFavorite: Boolean,
    val thumbnailBase64: String?,
    val contentHash: String
) {
    fun json() = JSONObject().put("contactId", contactId).put("displayName", displayName)
        .put("givenName", givenName).put("familyName", familyName)
        .put("phones", JSONArray(phones.map(ContactPhone::json))).put("isFavorite", isFavorite)
        .put("thumbnailBase64", thumbnailBase64).put("contentHash", contentHash)

    companion object {
        fun parse(json: JSONObject): SyncedContact {
            val phones = json.getJSONArray("phones")
            val thumbnail = json.optString("thumbnailBase64").takeUnless { json.isNull("thumbnailBase64") }
            require(thumbnail == null || thumbnail.length <= 10_924)
            return SyncedContact(
                json.getString("contactId").checkedId(), json.getString("displayName"),
                json.getString("givenName"), json.getString("familyName"),
                List(phones.length()) { index ->
                    val phone = phones.getJSONObject(index)
                    val number = phone.getString("number")
                    require(number.matches(Regex("\\+?[0-9]+")))
                    ContactPhone(phone.getString("label"), number)
                }, json.getBoolean("isFavorite"), thumbnail,
                json.getString("contentHash").also { require(it.matches(Regex("[0-9a-f]{64}"))) }
            )
        }
    }
}

private fun String.checkedId() = also { require(it.isNotBlank() && it.length <= 256 && '\u0000' !in it) }

internal data class ContactDeltaBatch(
    val batchId: String,
    val deviceId: String,
    val upserts: List<SyncedContact>,
    val deletions: List<String>
) {
    companion object {
        fun parse(bytes: ByteArray): ContactDeltaBatch {
            val json = JSONObject(bytes.decodeToString(throwOnInvalidSequence = true))
            require(json.getString("protocol") == "gw7-contacts-delta-v1")
            val upserts = json.getJSONArray("upserts")
            val deletions = json.getJSONArray("deletions")
            val batch = ContactDeltaBatch(
                json.getString("batchId").checkedId(), json.getString("deviceId").checkedId(),
                List(upserts.length()) { SyncedContact.parse(upserts.getJSONObject(it)) },
                List(deletions.length()) { deletions.getString(it).checkedId() }
            )
            val ids = batch.upserts.map { it.contactId } + batch.deletions
            require(ids.toSet().size == ids.size)
            return batch
        }
    }
}
