package com.gw7.netbridge.map

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.ContactsContract
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.util.Locale
import org.json.JSONObject

internal class PbapContactStore(private val context: Context) {
    private data class Snapshot(
        val phoneAddress: String?,
        val syncedAt: Long,
        val contacts: Map<String, RecipientHandle>
    )

    private val file = AtomicFile(File(context.filesDir, "pbap_contacts_cache.json"))
    private var loaded = false
    @Volatile
    private var snapshot = Snapshot(null, 0, emptyMap())
    private val photoCache = object : LinkedHashMap<String, Bitmap?>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap?>?) = size > 32
    }

    @Synchronized
    fun needsSync(phoneAddress: String?): Boolean {
        load()
        return snapshot.phoneAddress != phoneAddress || snapshot.contacts.isEmpty() ||
            System.currentTimeMillis() - snapshot.syncedAt !in 0 until CACHE_LIFETIME_MS
    }

    fun cachedRecipient(rawTitle: String, phoneAddress: String?): RecipientHandle? =
        resolveDirectHandle(rawTitle, detectDefaultCountryIso(context))
            ?: snapshot.takeIf { it.phoneAddress == phoneAddress }?.contacts?.get(normalizeName(rawTitle))

    fun resolveRecipient(rawTitle: String, phoneAddress: String? = null): RecipientHandle? {
        synchronized(this) {
            load()
            cachedRecipient(rawTitle, phoneAddress)?.let { return it }
        }
        val key = normalizeName(rawTitle)
        if (key.isEmpty()) return null
        val handle = lookupAndroidContact(cleanTitle(rawTitle)) ?: return null
        synchronized(this) {
            val previous = snapshot.takeIf { it.phoneAddress == phoneAddress }
            cachedRecipient(rawTitle, phoneAddress)?.let { return it }
            save(Snapshot(phoneAddress, previous?.syncedAt ?: 0, previous?.contacts.orEmpty() + (key to handle)))
        }
        return handle
    }

    @Synchronized
    fun replace(phoneAddress: String?, contacts: Map<String, RecipientHandle>) {
        load()
        save(Snapshot(phoneAddress, System.currentTimeMillis(), contacts))
    }

    private fun load() {
        if (loaded) return
        loaded = true
        try {
            val json = JSONObject(file.readFully().decodeToString())
            if (json.optInt("version") != CACHE_VERSION) return
            val entries = json.getJSONObject("contacts")
            val countryIso = detectDefaultCountryIso(context)
            val contacts = buildMap {
                for (name in entries.keys()) {
                    val rawValue = entries.getString(name)
                    val handle = validEmail(rawValue) ?: normalizePbapPhone(rawValue, countryIso)?.let {
                        RecipientHandle.Phone(it)
                    }
                    handle?.let { put(name, it) }
                }
            }
            snapshot = Snapshot(
                if (json.isNull("phone")) null else json.getString("phone"), json.getLong("syncedAt"), contacts
            )
        } catch (_: java.io.FileNotFoundException) {
        } catch (_: Exception) {
            Log.w(TAG, "Could not load PBAP contacts")
        }
    }

    private fun save(updated: Snapshot) {
        snapshot = updated
        try {
            val entries = JSONObject()
            updated.contacts.forEach { (name, handle) ->
                entries.put(name, when (handle) {
                    is RecipientHandle.Phone -> handle.number
                    is RecipientHandle.Email -> handle.address
                })
            }
            val json = JSONObject()
                .put("version", CACHE_VERSION)
                .put("phone", updated.phoneAddress ?: JSONObject.NULL)
                .put("syncedAt", updated.syncedAt)
                .put("contacts", entries)
            val output = file.startWrite()
            try {
                output.write(json.toString().encodeToByteArray())
                file.finishWrite(output)
            } catch (e: Exception) {
                file.failWrite(output)
                throw e
            }
        } catch (_: Exception) {
            Log.w(TAG, "Could not save PBAP contacts")
        }
    }

    private fun lookupAndroidContact(title: String): RecipientHandle? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val phone = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val email = ContactsContract.CommonDataKinds.Email.CONTENT_URI
        val name = ContactsContract.Contacts.DISPLAY_NAME
        val data = ContactsContract.Data.DATA1
        val type = ContactsContract.Data.DATA2
        val contactId = ContactsContract.Data.CONTACT_ID
        var best: RecipientHandle? = null
        var bestRank = 0
        val ids = mutableSetOf<Long>()
        try {
            for (uri in listOf(phone, email)) {
                context.contentResolver.query(
                    uri, arrayOf(data, type, contactId), "$name = ? COLLATE NOCASE", arrayOf(title), null
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val raw = cursor.getString(0) ?: continue
                        val countryIso = detectDefaultCountryIso(context)
                        val handle = validEmail(raw) ?: normalizePbapPhone(raw, countryIso)?.let {
                            RecipientHandle.Phone(it)
                        } ?: continue
                        val rank = when (handle) {
                            is RecipientHandle.Phone -> when {
                                handle.number.startsWith('+') && cursor.getInt(1) == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE -> 4
                                handle.number.startsWith('+') -> 3
                                else -> 2
                            }
                            is RecipientHandle.Email -> 1
                        }
                        ids += cursor.getLong(2)
                        if (rank > bestRank) {
                            bestRank = rank
                            best = handle
                        }
                    }
                }
            }
        } catch (_: SecurityException) {
            return null
        } catch (_: IllegalArgumentException) {
            Log.w(TAG, "Could not query Android contacts")
            return null
        }
        return best.takeIf { ids.size == 1 }
    }

    @Synchronized
    fun putContactPhoto(rawTitle: String, bitmap: Bitmap?) {
        val key = normalizeName(rawTitle)
        if (key.isNotEmpty()) photoCache[key] = bitmap
    }

    fun resolveContactPhoto(rawTitle: String, recipient: RecipientHandle? = null): Bitmap? {
        val key = normalizeName(rawTitle)
        if (key.isEmpty()) return null
        synchronized(this) {
            if (photoCache.containsKey(key)) return photoCache[key]
        }
        val bitmap = queryAndroidContactPhoto(
            cleanTitle(rawTitle),
            recipient ?: resolveDirectHandle(rawTitle, detectDefaultCountryIso(context))
        )
        synchronized(this) {
            if (bitmap != null) photoCache[key] = bitmap
        }
        return bitmap
    }

    private fun queryAndroidContactPhoto(title: String, handle: RecipientHandle?): Bitmap? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val resolver = context.contentResolver
        try {
            if (handle is RecipientHandle.Phone && handle.number.isNotBlank()) {
                val lookupUri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(handle.number)
                )
                resolver.query(lookupUri, arrayOf(ContactsContract.PhoneLookup.CONTACT_ID), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val contactId = c.getLong(0)
                        openPhoto(contactId)?.let { return it }
                    }
                }
            }
            if (handle is RecipientHandle.Email) {
                val lookupUri = Uri.withAppendedPath(
                    ContactsContract.CommonDataKinds.Email.CONTENT_LOOKUP_URI, Uri.encode(handle.address)
                )
                resolver.query(lookupUri, arrayOf(ContactsContract.Data.CONTACT_ID), null, null, null)?.use { c ->
                    if (c.moveToFirst()) openPhoto(c.getLong(0))?.let { return it }
                }
            }
            if (title.isNotBlank()) {
                resolver.query(
                    ContactsContract.Contacts.CONTENT_URI,
                    arrayOf(ContactsContract.Contacts._ID),
                    "${ContactsContract.Contacts.DISPLAY_NAME} = ? COLLATE NOCASE",
                    arrayOf(title),
                    null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val contactId = c.getLong(0)
                        openPhoto(contactId)?.let { return it }
                    }
                }
            }
        } catch (_: SecurityException) {
            return null
        } catch (_: Exception) {
            Log.w(TAG, "Could not query contact photo")
        }
        return null
    }

    private fun openPhoto(contactId: Long): Bitmap? {
        val uri = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, contactId)
        return ContactsContract.Contacts.openContactPhotoInputStream(context.contentResolver, uri, false)?.use {
            BitmapFactory.decodeStream(it)
        }
    }

    companion object {
        private const val TAG = "GW7Pbap"
        // Bump cache version to invalidate snapshots that ranked contact EMAIL over TEL.
        private const val CACHE_VERSION = 3
        private const val CACHE_LIFETIME_MS = 24 * 60 * 60 * 1000L
        private val formatting = Regex("[\u202A-\u202E\u2066-\u2069\u200E\u200F\uFEFF]")
        private val spaces = Regex("\\s+")

        fun resolveDirectHandle(
            rawTitle: String,
            countryIso: String? = detectDefaultCountryIso()
        ): RecipientHandle? =
            validEmail(rawTitle) ?: normalizeE164(rawTitle, countryIso)?.let { RecipientHandle.Phone(it) }

        fun normalizeName(value: String): String = cleanTitle(value).replace(spaces, " ").lowercase(Locale.ROOT)

        private fun cleanTitle(value: String): String = value.replace(formatting, "").replace('\u00A0', ' ').trim()
    }
}
