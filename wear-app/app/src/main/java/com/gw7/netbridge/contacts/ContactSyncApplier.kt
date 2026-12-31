package com.gw7.netbridge.contacts

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Photo
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import android.util.Base64
import android.util.Log
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal class ContactSyncApplier(private val context: Context) {
    private val store = SyncedContactsStore(File(context.filesDir, "gw7_synced_contacts.json"))
    internal data class ProviderContact(
        val rawId: Long, val sourceId: String?, val hash: String?, val deleted: Boolean, val aggregationMode: Int
    )

    fun applyBatchJson(bytes: ByteArray, batchId: String, verifiedSha256: String): String = synchronized(lock) {
        val batch = ContactDeltaBatch.parse(bytes)
        require(batch.batchId == batchId)
        val snapshot = store.apply(batch)
        val backend = if (canAccessProvider() && applyToProvider(snapshot)) "android_contacts" else "local"
        contactChanges.value += 1
        val prefix = batchId.take(8).takeIf { UUID_PATTERN.matches(batchId) } ?: "custom"
        Log.i("ContactSync", "batch=$prefix sha256=verified upserts=${batch.upserts.size} deletions=${batch.deletions.size}")
        JSONObject().put("status", "ok").put("batchId", batchId).put("appliedUpserts", batch.upserts.size)
            .put("appliedDeletions", batch.deletions.size).put("verifiedSha256", verifiedSha256)
            .put("syncBackend", backend).toString()
    }

    fun statusJson(): String = synchronized(lock) {
        val current = store.read()
        JSONObject().put("contactCount", current.contacts.size).put("writeContactsGranted", hasWritePermission())
            .put("lastBatchId", current.lastBatchId).put("lastSyncedMs", current.lastSyncedMs).toString()
    }

    fun contacts(): List<SyncedContact> = synchronized(lock) { store.read().contacts }

    fun syncProvider(): Unit = synchronized(lock) {
        if (!canAccessProvider()) return@synchronized
        val snapshot = store.read()
        if (snapshot.lastBatchId != null) applyToProvider(snapshot)
    }

    fun hasWritePermission() = hasPermission(Manifest.permission.WRITE_CONTACTS)

    private fun hasPermission(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun canAccessProvider() = hasWritePermission() && hasPermission(Manifest.permission.READ_CONTACTS)

    private fun applyToProvider(snapshot: SyncedContactsStore.Snapshot): Boolean {
        try {
            val manager = AccountManager.get(context)
            val account = Account(ACCOUNT_NAME, ACCOUNT_TYPE)
            if (account !in manager.getAccountsByType(ACCOUNT_TYPE) &&
                !manager.addAccountExplicitly(account, null, null)) return false
            reconcileProvider(snapshot)
            return true
        } catch (_: Exception) {
            Log.w("ContactSync", "Android contacts update failed")
            return false
        }
    }

    private fun reconcileProvider(snapshot: SyncedContactsStore.Snapshot) {
        val resolver = context.contentResolver
        // SOURCE_ID identifies a contact within this account, even if its sender device ID changed.
        val desired = snapshot.contacts.associateBy { it.contactId }
        val rows = mutableListOf<ProviderContact>()
        val operations = arrayListOf<ContentProviderOperation>()
        resolver.query(syncUri(RawContacts.CONTENT_URI),
            arrayOf(RawContacts._ID, RawContacts.SOURCE_ID, RawContacts.SYNC2, RawContacts.DELETED,
                RawContacts.AGGREGATION_MODE),
            "${RawContacts.ACCOUNT_TYPE}=? AND ${RawContacts.ACCOUNT_NAME}=?",
            arrayOf(ACCOUNT_TYPE, ACCOUNT_NAME), null)?.use { cursor ->
            while (cursor.moveToNext()) {
                rows += ProviderContact(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                    cursor.getInt(3) != 0, cursor.getInt(4))
            }
        } ?: error("Contacts provider unavailable")
        val (existing, deletions) = selectProviderRows(desired.keys, rows)

        fun flush() {
            if (operations.isNotEmpty()) resolver.applyBatch(ContactsContract.AUTHORITY, operations)
            operations.clear()
        }
        for (id in deletions) {
            operations += ContentProviderOperation.newDelete(rawUri(id)).build()
            if (operations.size >= 50) flush()
        }
        for ((sourceId, contact) in desired) {
            val row = existing[sourceId]
            if (row != null && !row.deleted && row.hash == contact.contentHash &&
                row.aggregationMode == RawContacts.AGGREGATION_MODE_DEFAULT) continue
            if (operations.size >= 50) flush()
            val values = ContentValues().apply {
                put(RawContacts.STARRED, if (contact.isFavorite) 1 else 0)
                put(RawContacts.SYNC2, contact.contentHash)
                put(RawContacts.AGGREGATION_MODE, RawContacts.AGGREGATION_MODE_DEFAULT)
            }
            val insertIndex = if (row == null) operations.size else null
            if (row == null) {
                values.put(RawContacts.ACCOUNT_TYPE, ACCOUNT_TYPE)
                values.put(RawContacts.ACCOUNT_NAME, ACCOUNT_NAME)
                values.put(RawContacts.SOURCE_ID, sourceId)
                operations += ContentProviderOperation.newInsert(syncUri(RawContacts.CONTENT_URI)).withValues(values).build()
            } else {
                if (row.deleted) values.put(RawContacts.DELETED, 0)
                operations += ContentProviderOperation.newUpdate(rawUri(row.rawId)).withValues(values)
                    .withExpectedCount(1).build()
                operations += ContentProviderOperation.newDelete(syncUri(Data.CONTENT_URI))
                    .withSelection("${Data.RAW_CONTACT_ID}=?", arrayOf(row.rawId.toString())).build()
            }
            fun addData(mime: String, fill: ContentValues.() -> Unit) {
                val data = ContentValues().apply { put(Data.MIMETYPE, mime); fill() }
                val operation = ContentProviderOperation.newInsert(syncUri(Data.CONTENT_URI)).withValues(data)
                if (insertIndex != null) operation.withValueBackReference(Data.RAW_CONTACT_ID, insertIndex)
                else operation.withValue(Data.RAW_CONTACT_ID, checkNotNull(row).rawId)
                operations += operation.build()
            }
            addData(StructuredName.CONTENT_ITEM_TYPE) {
                put(StructuredName.DISPLAY_NAME, contact.displayName)
                if (contact.givenName.isNotBlank()) put(StructuredName.GIVEN_NAME, contact.givenName)
                if (contact.familyName.isNotBlank()) put(StructuredName.FAMILY_NAME, contact.familyName)
            }
            for (phone in contact.phones) addData(Phone.CONTENT_ITEM_TYPE) {
                put(Phone.NUMBER, phone.number)
                put(Phone.TYPE, Phone.TYPE_CUSTOM)
                put(Phone.LABEL, phone.label)
            }
            contact.thumbnailBase64?.let {
                val photo = Base64.decode(it, Base64.DEFAULT)
                if (photo.size <= 8192) addData(Photo.CONTENT_ITEM_TYPE) { put(Photo.PHOTO, photo) }
            }
        }
        flush()
    }

    private fun rawUri(id: Long) = syncUri(Uri.withAppendedPath(RawContacts.CONTENT_URI, id.toString()))
    private fun syncUri(uri: Uri) = uri.buildUpon()
        .appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true").build()

    companion object {
        const val ACCOUNT_TYPE = "com.loxis.wear.contacts"
        const val ACCOUNT_NAME = "Loxis Sync"
        private val UUID_PATTERN = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        private val lock = Any()
        private val contactChanges = MutableStateFlow(0L)
        val changes = contactChanges.asStateFlow()

        internal fun selectProviderRows(sourceIds: Set<String>, rows: List<ProviderContact>):
            Pair<Map<String, ProviderContact>, List<Long>> {
            val existing = mutableMapOf<String, ProviderContact>()
            val deletions = mutableListOf<Long>()
            for (row in rows.sortedWith(compareBy<ProviderContact> { it.deleted }.thenBy { it.rawId })) {
                val sourceId = row.sourceId
                if (sourceId == null || sourceId !in sourceIds || existing.putIfAbsent(sourceId, row) != null) {
                    deletions += row.rawId
                }
            }
            return existing to deletions
        }
    }
}
