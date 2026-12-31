package com.gw7.netbridge.contacts

import android.Manifest
import android.app.AppOpsManager
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Process
import android.provider.CallLog.Calls
import com.gw7.netbridge.ancs.AncsCategoryId
import com.gw7.netbridge.ancs.AncsEventFlags
import com.gw7.netbridge.ancs.AncsEventId
import com.gw7.netbridge.ancs.AncsNotificationEvent
import com.gw7.netbridge.calls.CallEventLogStore
import com.gw7.netbridge.calls.SystemCallLogMirror
import com.gw7.netbridge.calls.SystemCallLogMirror.WatchOriginatedCall
import com.gw7.netbridge.map.PbapClient.CallHistoryEntry
import com.gw7.netbridge.map.PbapClient.CallKind
import com.gw7.netbridge.wifidrop.WifiDropCrypto
import com.gw7.netbridge.wifidrop.WifiWatchFileServer
import java.io.File
import java.net.InetAddress
import java.net.Socket
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class ContactDeltaAndCallLogTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun parsesAndPersistsUpsertEditDeleteAndNoOp() {
        val file = File(temp.root, "contacts.json")
        val store = SyncedContactsStore(file)
        val first = sample("First")
        val add = ContactDeltaBatch.parse(batchJson("add", listOf(first)))
        assertEquals(listOf(first), add.upserts)
        assertEquals(listOf(first), store.apply(add).contacts)

        val edit = sample("Edited")
        assertEquals(listOf(edit), store.apply(ContactDeltaBatch.parse(batchJson("edit", listOf(edit)))).contacts)
        assertEquals(listOf(edit), store.apply(ContactDeltaBatch.parse(batchJson("noop"))).contacts)
        assertEquals(listOf(edit), SyncedContactsStore(file).read().contacts)
        val deletion = ContactDeltaBatch.parse(batchJson("delete", deletions = listOf(first.contactId)))
        assertTrue(store.apply(deletion).contacts.isEmpty())
        assertEquals("delete", SyncedContactsStore(file).read().lastBatchId)
    }

    @Test fun replayedUpsertsReuseOneRawContactAcrossBatchesAndSenderIds() {
        val store = SyncedContactsStore(File(temp.root, "contacts.json"))
        val contact = sample("Sample Person").copy(phones = listOf(
            ContactPhone("mobile", "+123"), ContactPhone("home", "123")
        ))
        val duplicate = sample(" sample  person ").copy(contactId = "other")
        val upsert = ContactDeltaBatch.parse(batchJson("first", listOf(contact, duplicate)))
        val live = ContactSyncApplier.ProviderContact(11, "id", contact.contentHash, false, 0)
        val tombstone = live.copy(rawId = 10, deleted = true)
        var provider = listOf(tombstone, live, live.copy(rawId = 12), live.copy(rawId = 13, sourceId = "other"))
        for (batch in listOf(upsert, upsert, upsert.copy(batchId = "next", deviceId = "reconnected"))) {
            val snapshot = store.apply(batch)
            assertEquals(listOf("id"), snapshot.contacts.map { it.contactId })
            assertEquals(listOf("+123"), snapshot.contacts.single().phones.map { it.number })
            val ids = snapshot.contacts.map { it.contactId }.toSet()
            val (existing, delete) = ContactSyncApplier.selectProviderRows(ids, provider)
            assertTrue((ids - existing.keys).isEmpty())
            assertEquals(live, existing.getValue("id"))
            assertEquals(if (provider.size > 1) listOf(12L, 13L, 10L) else emptyList<Long>(), delete)
            provider = provider.filterNot { it.rawId in delete }
        }
        val (restorable, delete) = ContactSyncApplier.selectProviderRows(setOf("id"), listOf(tombstone))
        assertEquals(tombstone, restorable.getValue("id"))
        assertTrue(delete.isEmpty())
    }

    @Test fun applierUsesLocalBackendWhenPermissionIsMissingAndLogsOnlyMetadata() {
        val applier = ContactSyncApplier(RuntimeEnvironment.getApplication())
        val name = "private-person"
        val contact = sample(name).copy(thumbnailBase64 = "cHJpdmF0ZS1hdmF0YXI=")
        val id = "3a4ca78b-23b0-49e6-a24e-96ef4d883f35"
        val bytes = batchJson(id, listOf(contact))
        val hash = WifiDropCrypto.sha256Hex(bytes)
        val ack = JSONObject(applier.applyBatchJson(bytes, id, hash))
        assertEquals("ok", ack.getString("status"))
        assertEquals(id, ack.getString("batchId"))
        assertEquals(1, ack.getInt("appliedUpserts"))
        assertEquals(0, ack.getInt("appliedDeletions"))
        assertEquals(hash, ack.getString("verifiedSha256"))
        assertEquals("local", ack.getString("syncBackend"))
        val status = JSONObject(applier.statusJson())
        assertEquals(1, status.getInt("contactCount"))
        assertFalse(status.getBoolean("writeContactsGranted"))
        assertEquals(id, status.getString("lastBatchId"))
        assertTrue(status.getLong("lastSyncedMs") > 0)
        val logs = ShadowLog.getLogsForTag("ContactSync").joinToString { it.msg }
        assertTrue(logs.contains("batch=3a4ca78b sha256=verified"))
        assertFalse(logs.contains(name))
        assertFalse(logs.contains(contact.phones.first().number))
        assertFalse(logs.contains(checkNotNull(contact.thumbnailBase64)))
    }

    @Test fun chunkedUploadRequiresBearerCorrectOffsetsAndBothHashes() {
        val external = temp.newFolder("external")
        val staging = temp.newFolder("staging")
        val bytes = batchJson("batch-1", listOf(sample("First")))
        val hash = WifiDropCrypto.sha256Hex(bytes)
        val first = bytes.copyOfRange(0, 50)
        val last = bytes.copyOfRange(50, bytes.size)
        var count = 0
        var applied = 0
        WifiWatchFileServer(null, "Test", temp.newFolder("received"), staging, temp.newFolder("cache"),
            external, preferredPorts = listOf(0), bindAddress = InetAddress.getByName("127.0.0.1"),
            onContactsStatus = { JSONObject().put("contactCount", count).toString() },
            onContactsDelta = { verified, id, sha ->
                assertArrayEquals(bytes, verified)
                assertEquals("batch-1", id)
                assertEquals(hash, sha)
                count = ContactDeltaBatch.parse(verified).upserts.size
                applied++
                JSONObject().put("status", "ok").put("verifiedSha256", sha).toString()
            }).use { server ->
            val port = server.start()
            fun chunk(offset: Int, body: ByteArray, full: String = hash,
                      chunkSha: String = WifiDropCrypto.sha256Hex(body), auth: Boolean = true): Pair<Int, JSONObject> {
                return request(port, "contacts/delta/chunk", server.watchToken.takeIf { auth }, body, mapOf(
                    "X-Loxis-Batch-Id" to "batch-1", "X-Loxis-Offset" to offset.toString(),
                    "X-Loxis-Total-Size" to bytes.size.toString(), "X-Loxis-Sha256" to full,
                    "X-Loxis-Chunk-Sha256" to chunkSha
                ))
            }

            assertEquals(401, request(port, "contacts/status", null).first)
            assertEquals(401, chunk(0, first, auth = false).first)
            assertEquals(0, request(port, "contacts/status", server.watchToken).second.getInt("contactCount"))
            assertEquals(409, chunk(50, last).first)
            assertEquals(422, chunk(0, first, chunkSha = "0".repeat(64)).first)
            val wrong = "0".repeat(64)
            assertEquals(200, chunk(0, first, full = wrong).first)
            assertEquals(422, chunk(50, last, full = wrong).first)
            assertEquals(0, applied)
            assertTrue(File(staging, "contacts").listFiles().orEmpty().isEmpty())

            val progress = chunk(0, first)
            assertEquals(200, progress.first)
            assertEquals(50, progress.second.getInt("nextOffset"))
            assertEquals(bytes.size, progress.second.getInt("totalSize"))
            assertFalse(progress.second.getBoolean("isComplete"))
            assertEquals(200, chunk(0, first).first)
            assertEquals(409, chunk(49, bytes.copyOfRange(49, bytes.size)).first)
            val complete = chunk(50, last)
            assertEquals(200, complete.first)
            assertEquals(hash, complete.second.getString("verifiedSha256"))
            assertEquals(200, chunk(50, last).first)
            assertEquals(1, applied)
            assertEquals(1, request(port, "contacts/status", server.watchToken).second.getInt("contactCount"))
            assertTrue(File(staging, "contacts").listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun callHistoryRequiresOptInDeduplicatesPersistsCapsAndClears() {
        val file = File(temp.root, "calls.json")
        var now = 1_000L
        val store = CallEventLogStore(file) { now }
        fun event(uid: Long, category: AncsCategoryId, kind: AncsEventId = AncsEventId.ADDED, flags: Int = 0) =
            AncsNotificationEvent(kind, AncsEventFlags(flags), category.id, 1, uid)
        val incoming = event(1, AncsCategoryId.INCOMING_CALL)
        val missed = event(2, AncsCategoryId.MISSED_CALL)
        store.recordFromAncs(incoming)
        assertFalse(file.exists())
        store.setEnabled(true)
        store.recordFromAncs(incoming)
        now += 1_000
        store.recordFromAncs(incoming)
        store.recordFromAncs(missed)
        store.recordFromAncs(event(3, AncsCategoryId.INCOMING_CALL, flags = AncsEventFlags.PRE_EXISTING))
        store.recordFromAncs(event(4, AncsCategoryId.INCOMING_CALL, kind = AncsEventId.REMOVED))
        store.recordFromAncs(event(5, AncsCategoryId.SOCIAL))
        assertEquals(listOf(AncsCategoryId.MISSED_CALL, AncsCategoryId.INCOMING_CALL),
            store.state.value.entries.map { it.category })
        now += 10_001
        store.recordFromAncs(incoming)
        assertEquals(3, store.state.value.entries.size)
        for (uid in 6L..60L) store.recordFromAncs(event(uid, AncsCategoryId.MISSED_CALL))
        val restored = CallEventLogStore(file)
        assertTrue(restored.state.value.enabled)
        assertEquals(50, restored.state.value.entries.size)
        assertEquals(60L, restored.state.value.entries.first().uid)
        restored.setEnabled(false)
        restored.clear()
        val cleared = CallEventLogStore(file).state.value
        assertFalse(cleared.enabled)
        assertTrue(cleared.entries.isEmpty())
    }

    @Test fun pbapHistoryPersistsAndPublishesEvenWhenAncsIsOff() {
        val file = File(temp.root, "pbap.json")
        val store = CallEventLogStore(file)
        val entries = listOf(
            CallHistoryEntry(1, CallKind.RECEIVED, null, null),
            CallHistoryEntry(2, CallKind.MISSED, "Sample", "+15550100")
        )
        assertTrue(store.replacePbapHistory(entries))
        assertFalse(store.state.value.enabled)
        assertEquals(entries.reversed(), store.state.value.pbapEntries)
        assertEquals(store.state.value, CallEventLogStore(file).state.value)
        assertTrue(store.replacePbapHistory(entries))
        assertTrue(store.clear())
        assertTrue(CallEventLogStore(file).state.value.pbapEntries.isEmpty())
    }

    @Test fun watchOriginsUpgradeDeduplicateAndPersistAcrossLegacyFiles() {
        val file = File(temp.root, "calls.json")
        file.writeText("""{"enabled":true,"entries":[],"pbap":[]}""")
        val store = CallEventLogStore(file) { 90_000L }
        assertTrue(store.state.value.enabled)
        assertTrue(store.state.value.watchOriginatedCalls.isEmpty())
        assertTrue(store.recordWatchOriginatedCall(null))
        assertEquals(listOf(WatchOriginatedCall(null, 90_000L)), CallEventLogStore(file).state.value.watchOriginatedCalls)
        assertTrue(store.recordWatchOriginatedCall("+1 555-0100", 91_000L))
        assertTrue(store.recordWatchOriginatedCall("15550100", 105_000L))
        val restored = CallEventLogStore(file)
        assertEquals(listOf(WatchOriginatedCall("+1 555-0100", 90_000L)), restored.state.value.watchOriginatedCalls)
        for (i in 1..51) restored.recordWatchOriginatedCall("555$i", 105_000L + i)
        val capped = CallEventLogStore(file).state.value.watchOriginatedCalls
        assertEquals(50, capped.size)
        assertEquals("5552", capped.last().number)
        assertTrue(restored.clear())
        assertTrue(CallEventLogStore(file).state.value.watchOriginatedCalls.isEmpty())
    }

    @Test fun samsungTagsOnlyCompanionCallsAndRepairsMirroredRowsOnReplay() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
        val standard = Robolectric.setupContentProvider(TestCallLogProvider::class.java, Calls.CONTENT_URI.authority)
        val samsung = Robolectric.setupContentProvider(TestCallLogProvider::class.java, "logs")
        samsung.db = standard.db
        val entries = listOf(
            CallHistoryEntry(100_000L, CallKind.RECEIVED, null, "123"),
            CallHistoryEntry(100_000L, CallKind.MISSED, null, "123"),
            CallHistoryEntry(100_000L, CallKind.DIALED, null, "456"),
            CallHistoryEntry(100_000L, CallKind.DIALED, null, "123"),
            CallHistoryEntry(100_000L, CallKind.DIALED, null, "+12025550104"),
            CallHistoryEntry(300_000L, CallKind.DIALED, null, "700"),
            CallHistoryEntry(310_000L, CallKind.DIALED, null, "701")
        )
        val origins = listOf(WatchOriginatedCall("123", 100_000L), WatchOriginatedCall("2025550104", 220_000L),
            WatchOriginatedCall(null, 301_000L))
        fun tags() = standard.db.rawQuery("SELECT sec_companion_calllog_id FROM calls ORDER BY _id", null).use {
            buildList<Long?> { while (it.moveToNext()) add(if (it.isNull(0)) null else it.getLong(0)) }
        }
        assertEquals(7, SystemCallLogMirror.sync(app, entries, origins).inserted)
        assertEquals(listOf(1L, 2L, 3L, null, null, null, 7L), tags())
        standard.db.execSQL("UPDATE calls SET sec_companion_calllog_id = NULL WHERE _id IN (1, 2)")
        standard.db.execSQL("UPDATE calls SET duration = 42 WHERE _id = 2")
        standard.db.execSQL("UPDATE calls SET sec_companion_calllog_id = 99 WHERE _id = 4")
        assertEquals(7, SystemCallLogMirror.sync(app, entries, origins).skippedDuplicate)
        assertEquals(listOf(1L, null, 3L, null, null, null, 7L), tags())
        assertEquals(7, standard.insertCount)
        assertEquals(6, samsung.updateCount)
    }

    @Test fun unsupportedSamsungQueriesUseStandardProvider() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
        val standard = Robolectric.setupContentProvider(TestCallLogProvider::class.java, Calls.CONTENT_URI.authority)
        val samsung = Robolectric.setupContentProvider(TestCallLogProvider::class.java, "logs")
        val entry = CallHistoryEntry(12_000L, CallKind.MISSED, null, "123")
        samsung.rejectQuery = true
        assertEquals(1, SystemCallLogMirror.sync(app, listOf(entry)).inserted)
        samsung.rejectQuery = false
        samsung.nullQuery = true
        assertEquals(1, SystemCallLogMirror.sync(app, listOf(entry)).skippedDuplicate)
        assertEquals(2, standard.queryCount)
        assertEquals(0, samsung.updateCount)
    }

    @Test fun systemCallLogMirrorsPbapFieldsAndSkipsReplay() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
        Robolectric.setupContentProvider(TestCallLogProvider::class.java, Calls.CONTENT_URI.authority)
        val entries = listOf(
            CallHistoryEntry(12_000L, CallKind.RECEIVED, "Sample A", "+1 (555) 0100"),
            CallHistoryEntry(12_000L, CallKind.DIALED, "Sample B", "+15550100"),
            CallHistoryEntry(12_000L, CallKind.MISSED, null, "+15550100")
        )

        assertEquals(SystemCallLogMirror.Summary(inserted = 3, skippedDuplicate = 1, permissionGranted = true),
            SystemCallLogMirror.sync(app, entries + entries.first()))
        val replay = SystemCallLogMirror.sync(app, entries)
        assertEquals(SystemCallLogMirror.Summary(skippedDuplicate = 3, permissionGranted = true), replay)
        val shifted = entries.first().copy(timestampMs = 17_000L, number = "+15550100")
        assertEquals(SystemCallLogMirror.Summary(skippedDuplicate = 1, permissionGranted = true),
            SystemCallLogMirror.sync(app, listOf(shifted)))

        val projection = arrayOf(Calls.TYPE, Calls.NUMBER, Calls.DATE, Calls.CACHED_NAME,
            Calls.DURATION, Calls.NEW, Calls.IS_READ)
        checkNotNull(app.contentResolver.query(Calls.CONTENT_URI, projection, null, null, Calls.TYPE)).use { rows ->
            assertEquals(3, rows.count)
            entries.forEachIndexed { index, entry ->
                assertTrue(rows.moveToNext())
                assertEquals(index + 1, rows.getInt(0))
                assertEquals(entry.number, rows.getString(1))
                assertEquals(entry.timestampMs, rows.getLong(2))
                assertEquals(entry.name, rows.getString(3))
                assertEquals(0L, rows.getLong(4))
                assertEquals(0, rows.getInt(5))
                assertEquals(1, rows.getInt(6))
            }
        }

        assertEquals(1, SystemCallLogMirror.sync(app, listOf(shifted.copy(timestampMs = 17_001L))).inserted)
    }

    @Test fun systemCallLogSkipsProviderWhenWritePermissionIsMissing() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG)
        shadowOf(app).denyPermissions(Manifest.permission.WRITE_CALL_LOG)
        val provider = Robolectric.setupContentProvider(TestCallLogProvider::class.java, Calls.CONTENT_URI.authority)
        val result = SystemCallLogMirror.sync(app, listOf(CallHistoryEntry(12_000L, CallKind.MISSED, null, null)))

        assertEquals(SystemCallLogMirror.Summary(permissionGranted = false), result)
        assertEquals(0, provider.queryCount)
        assertEquals(0, provider.insertCount)
    }

    @Test fun systemCallLogSkipsProviderWhenReadAppOpIsIgnored() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
        shadowOf(app.getSystemService(AppOpsManager::class.java))
            .setMode(AppOpsManager.OPSTR_READ_CALL_LOG, Process.myUid(), app.packageName, AppOpsManager.MODE_IGNORED)
        val provider = Robolectric.setupContentProvider(TestCallLogProvider::class.java, Calls.CONTENT_URI.authority)
        val result = SystemCallLogMirror.sync(app, listOf(CallHistoryEntry(12_000L, CallKind.MISSED, null, null)))

        assertEquals(SystemCallLogMirror.Summary(permissionGranted = true, error = SystemCallLogMirror.Error.ACCESS_DENIED), result)
        assertEquals(0, provider.queryCount)
        assertEquals(0, provider.insertCount)
    }

    class TestCallLogProvider : ContentProvider() {
        lateinit var db: SQLiteDatabase
        var rejectQuery = false
        var nullQuery = false
        var updateCount = 0
        var queryCount = 0
            private set
        var insertCount = 0
            private set

        override fun onCreate(): Boolean {
            db = SQLiteDatabase.create(null)
            db.execSQL("CREATE TABLE calls (_id INTEGER PRIMARY KEY, number TEXT, type INTEGER, date INTEGER, " +
                "name TEXT, duration INTEGER, new INTEGER, is_read INTEGER, sec_companion_calllog_id INTEGER)")
            return true
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
            queryCount++
            if (rejectQuery) throw IllegalArgumentException()
            if (nullQuery) return null
            if (uri.authority == "logs") check(uri == Uri.parse("content://logs/call"))
            else check(projection?.contains("sec_companion_calllog_id") != true)
            return db.query("calls", projection, selection, selectionArgs, null, null, sortOrder)
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri {
            check(uri == Calls.CONTENT_URI && values?.containsKey("sec_companion_calllog_id") != true)
            insertCount++
            return ContentUris.withAppendedId(uri, db.insertOrThrow("calls", null, values))
        }

        override fun getType(uri: Uri): String = Calls.CONTENT_TYPE
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            check(uri == Uri.parse("content://logs/call") && selection == "_id = ?")
            check(values?.keySet() == setOf("sec_companion_calllog_id"))
            updateCount++
            return db.update("calls", values, selection, selectionArgs)
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) =
            throw UnsupportedOperationException()
    }

    private fun sample(name: String) = SyncedContact("id", name, name, "", listOf(ContactPhone("mobile", "+123")),
        false, null, WifiDropCrypto.sha256Hex(name.encodeToByteArray()))

    private fun batchJson(id: String, upserts: List<SyncedContact> = emptyList(), deletions: List<String> = emptyList()) =
        JSONObject().put("protocol", "gw7-contacts-delta-v1").put("batchId", id).put("deviceId", "device")
            .put("upserts", JSONArray(upserts.map(SyncedContact::json))).put("deletions", JSONArray(deletions))
            .toString().encodeToByteArray()

    private fun request(port: Int, path: String, token: String?, body: ByteArray? = null,
                        headers: Map<String, String> = emptyMap()): Pair<Int, JSONObject> {
        Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
            socket.soTimeout = 5_000
            val request = buildString {
                val method = if (body == null) "GET" else "POST"
                append("$method /api/v1/$path HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n")
                if (token != null) append("Authorization: Bearer $token\r\n")
                if (body != null) append("Content-Length: ${body.size}\r\n")
                headers.forEach { (name, value) -> append("$name: $value\r\n") }
                append("\r\n")
            }
            val output = socket.getOutputStream()
            output.write(request.encodeToByteArray())
            if (body != null) output.write(body)
            output.flush()
            val input = socket.getInputStream().bufferedReader()
            val status = input.readLine().split(' ')[1].toInt()
            while (input.readLine().isNotEmpty()) { /* Skip HTTP headers. */ }
            return status to JSONObject(input.readText())
        }
    }
}
