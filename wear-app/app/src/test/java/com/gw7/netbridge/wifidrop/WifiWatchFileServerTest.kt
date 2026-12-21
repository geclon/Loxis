package com.gw7.netbridge.wifidrop

import android.Manifest.permission
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.gw7.netbridge.reminders.ReminderSyncApplier
import com.gw7.netbridge.reminders.SyncedRemindersStore
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URLEncoder
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class WifiWatchFileServerTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var external: File
    private lateinit var received: File
    private lateinit var staging: File
    private lateinit var cache: File
    private lateinit var server: WifiWatchFileServer
    private var port = 0
    private var allFilesAccess = false
    private val activity = AtomicInteger()

    @Before
    fun start() {
        external = temp.newFolder("external")
        received = temp.newFolder("received")
        staging = temp.newFolder("staging")
        cache = temp.newFolder("cache")
        startServer()
    }

    private fun startServer(reminders: ReminderSyncApplier? = null) {
        server = WifiWatchFileServer(null, "Watch test", received, staging, cache, external,
            preferredPorts = listOf(0), bindAddress = InetAddress.getLoopbackAddress(),
            hasAllFilesAccess = { allFilesAccess }, onActivity = { activity.incrementAndGet() },
            onRemindersDelta = reminders?.let { it::applyBatchJson }, onRemindersStatus = reminders?.let { it::statusJson })
        port = server.start()
    }

    @After
    fun close() = server.close()

    @Test
    fun reminderRouteRequiresAuthAndVerifiesTheWholeChunkedBatch() {
        close()
        startServer(ReminderSyncApplier(SyncedRemindersStore(File(temp.root, "reminders.json"))))
        val route = "reminders/delta/chunk"
        val batch = """{"protocol":"gw7-reminders-delta-v1","deviceId":"phone","batchId":"batch","upserts":[],"deletions":["id"]}"""
            .encodeToByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(batch).joinToString("") { "%02x".format(it) }
        fun send(offset: Int, bytes: ByteArray, sha256: String, authorized: Boolean = true) =
            request("POST", route, bytes, authenticated = authorized, headers = mapOf(
                "X-Loxis-Batch-Id" to "batch", "X-Loxis-Offset" to offset.toString(),
                "X-Loxis-Total-Size" to batch.size.toString(), "X-Loxis-Sha256" to sha256
            ))

        assertEquals(401, request("GET", "reminders/status", authenticated = false).status)
        assertEquals(401, send(0, batch, hash, authorized = false).status)
        assertEquals(422, send(0, batch, "0".repeat(64)).status)
        val first = send(0, batch.copyOfRange(0, 10), hash)
        assertEquals(200, first.status)
        assertEquals(10, first.json().getInt("nextOffset"))
        assertEquals(0L, request("GET", "reminders/status").json().getLong("lastSyncedMs"))
        val last = send(10, batch.copyOfRange(10, batch.size), hash)
        assertEquals(200, last.status)
        assertEquals(hash, last.json().getString("verifiedSha256"))
        assertEquals(1, last.json().getInt("appliedDeletions"))
        assertTrue(request("GET", "reminders/status").json().getLong("lastSyncedMs") > 0)
    }

    @Test
    fun reusesOneSocketForSequentialHttp11Requests() {
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 5_000
            val input = socket.getInputStream().buffered()
            val output = socket.getOutputStream()

            output.write("GET /api/v1/watch/info HTTP/1.1\r\nHost: localhost\r\n\r\n".encodeToByteArray())
            output.flush()
            val info = readReply(input)
            assertEquals(200, info.status)
            assertEquals("keep-alive", info.headers["connection"])
            assertEquals("loxis-watchfs-v1", info.json().getString("protocol"))

            val listRequest = "GET /api/v1/fs/list HTTP/1.1\r\nHost: localhost\r\n" +
                "Authorization: Bearer ${server.watchToken}\r\nConnection: Close\r\n\r\n"
            output.write(listRequest.encodeToByteArray())
            output.flush()
            val list = readReply(input)
            assertEquals(200, list.status)
            assertEquals("close", list.headers["connection"])
            assertEquals("", list.json().getString("path"))
            assertEquals(-1, input.read())
        }
    }

    @Test
    fun infoPairingLockoutAndBearerAuth() {
        val info = request("GET", "watch/info", authenticated = false).json()
        assertEquals("loxis-watchfs-v1", info.getString("protocol"))
        assertEquals("Watch test", info.getString("deviceName"))
        assertEquals(2_097_152, info.getInt("chunkSize"))
        assertTrue(info.getBoolean("requiresAuth"))
        assertFalse(info.getBoolean("hasAllFilesAccess"))
        assertTrue(info.getLong("storageTotalBytes") > 0)
        assertTrue(info.getLong("storageFreeBytes") >= 0)
        assertTrue(server.watchPin.matches(Regex("[0-9]{4}")))
        assertTrue(server.watchToken.matches(Regex("[0-9a-f]{32}")))
        val denied = request("GET", "fs/containers", authenticated = false)
        assertEquals(401, denied.status)
        assertEquals("Bearer", denied.headers["www-authenticate"])
        assertEquals("unauthorized", denied.json().getString("error"))
        assertEquals(0, activity.get())

        val wrong = if (server.watchPin == "0000") "0001" else "0000"
        assertEquals(4, pair(wrong).json().getInt("remainingAttempts"))
        val approved = pair(server.watchPin)
        assertEquals(200, approved.status)
        assertEquals("approved", approved.json().getString("status"))
        assertEquals(server.watchToken, approved.json().getString("token"))
        assertTrue(activity.get() > 0)
        for (remaining in 4 downTo 0) {
            val rejected = pair(wrong)
            assertEquals(403, rejected.status)
            assertEquals("invalid_pin", rejected.json().getString("error"))
            assertEquals(remaining, rejected.json().getInt("remainingAttempts"))
        }
        val locked = pair(server.watchPin)
        assertEquals(429, locked.status)
        assertEquals("too_many_attempts", locked.json().getString("error"))
        assertEquals(0, locked.json().getInt("remainingAttempts"))
    }

    @Test
    fun containersListingsAndPathJail() {
        File(external, "Download").mkdir()
        File(external, "docs").mkdir()
        File(external, "Books").mkdir()
        File(external, "a+.jpg").writeText("not an image")
        File(external, "Z.txt").writeText("text")
        File(received, "notes.txt").writeText("private inbox")
        val containers = JSONArray(request("GET", "fs/containers").bytes.decodeToString())
        assertEquals(listOf("all", "dcim", "pictures", "downloads", "documents", "music", "recordings", "movies", "loxisdrop"),
            (0 until containers.length()).map { containers.getJSONObject(it).getString("id") })
        assertEquals("Download", containers.getJSONObject(3).getString("path"))
        assertEquals(1, containers.getJSONObject(8).getInt("itemCount"))
        assertEquals(5, containers.getJSONObject(0).getInt("itemCount"))
        val root = listing()
        assertTrue(root.isNull("parentPath"))
        assertFalse(root.getBoolean("hasAllFilesAccess"))
        val items = root.getJSONArray("items")
        assertEquals(listOf("Books", "docs", "Download", "a+.jpg", "Z.txt"),
            (0 until items.length()).map { items.getJSONObject(it).getString("name") })
        assertTrue(items.getJSONObject(3).getBoolean("hasThumbnail"))
        assertEquals("", listing("Download").getString("parentPath"))
        assertTrue(listing("@loxisdrop").isNull("parentPath"))
        allFilesAccess = true
        assertTrue(listing().getBoolean("hasAllFilesAccess"))
        assertEquals(200, request("GET", "fs/meta?path=${encode("a+.jpg")}").status)

        for (path in listOf("../received", "@loxisdrop/../external", "/Download", "Download/\u0000", "Download\\..")) {
            assertEquals(400, request("GET", "fs/list?path=${encode(path)}").status)
        }
        val symlink = File(external, "outside").toPath()
        if (runCatching { Files.createSymbolicLink(symlink, received.toPath()) }.isSuccess) {
            assertEquals(403, request("GET", "fs/meta?path=${encode("outside/notes.txt")}").status)
            val safe = File(external, "Download/link").toPath()
            Files.createSymbolicLink(safe, received.toPath())
            assertEquals(200, request("DELETE", "fs/item?path=Download").status)
            assertTrue(File(received, "notes.txt").isFile)
        }
    }

    @Test
    fun metadataAndResumableBinaryDownload() {
        val bytes = ByteArray(280_000) { (it xor (it ushr 8)).toByte() }
        val file = File(received, "дані +.bin").apply { writeBytes(bytes) }
        val path = encode("@loxisdrop/${file.name}")
        val hash = WifiDropCrypto.sha256Hex(bytes)
        val meta = request("GET", "fs/meta?path=$path").json()
        assertEquals(hash, meta.getString("sha256"))
        assertEquals(bytes.size, meta.getInt("totalSize"))
        assertEquals(file.lastModified(), meta.getLong("modifiedMs"))
        val peerChunkSize = 262_144
        val first = request("GET", "fs/download?path=$path&offset=0&length=$peerChunkSize")
        val second = request("GET", "fs/download?path=$path&offset=$peerChunkSize&length=$peerChunkSize")
        assertArrayEquals(bytes, first.bytes + second.bytes)
        assertEquals("application/octet-stream", first.headers["content-type"])
        for ((offset, chunk) in listOf(0 to first, peerChunkSize to second)) {
            assertEquals(200, chunk.status)
            assertEquals(offset.toString(), chunk.headers["x-transfer-offset"])
            assertEquals(bytes.size.toString(), chunk.headers["x-transfer-total-size"])
            assertEquals((offset + chunk.bytes.size).toString(), chunk.headers["x-transfer-next-offset"])
            assertEquals(WifiDropCrypto.sha256Hex(chunk.bytes), chunk.headers["x-transfer-chunk-sha256"])
            assertEquals(hash, chunk.headers["x-transfer-file-sha256"])
        }
        assertEquals("false", first.headers["x-transfer-complete"])
        assertEquals("true", second.headers["x-transfer-complete"])
        assertEquals(416, request("GET", "fs/download?path=$path&offset=280001&length=1").status)
        assertEquals(400, request("GET", "fs/download?path=$path&offset=0&length=${MAX_CHUNK_SIZE + 1}").status)
    }

    @Test
    fun uploadResumesAfterRestartAndValidatesOffsetsAndHashes() {
        val first = byteArrayOf(-1, 0, -127, 10)
        val last = byteArrayOf(42, -2, 13)
        val bytes = first + last
        val hash = WifiDropCrypto.sha256Hex(bytes)
        val id = "file-01"
        val metadata = uploadInfo(id, "@loxisdrop/sub", "part/.bin", bytes.size, hash)
        val init = jsonRequest("POST", "fs/upload/init", metadata)
        assertEquals(200, init.status)
        assertFalse(init.json().getBoolean("isComplete"))
        assertEquals(0, init.json().getInt("nextOffset"))
        assertEquals(DEFAULT_CHUNK_SIZE, init.json().getInt("chunkSize"))
        assertEquals(4, chunk(id, 0, bytes.size, hash, first).json().getInt("nextOffset"))
        assertArrayEquals(first, File(staging, "$id.part").readBytes())
        assertTrue(File(staging, "$id.meta").isFile)

        server.close()
        startServer()
        val resume = jsonRequest("POST", "fs/upload/init", metadata)
        assertEquals(4, resume.json().getInt("nextOffset"))
        val conflict = chunk(id, 0, bytes.size, hash, last)
        assertEquals(409, conflict.status)
        assertEquals("offset_mismatch", conflict.json().getString("error"))
        assertEquals(4, conflict.json().getInt("nextOffset"))
        val bad = chunk(id, 4, bytes.size, hash, last, EMPTY_SHA256)
        assertEquals(422, bad.status)
        assertEquals("chunk_checksum_mismatch", bad.json().getString("error"))
        assertEquals(4, bad.json().getInt("nextOffset"))

        val saved = chunk(id, 4, bytes.size, hash, last)
        assertEquals(200, saved.status)
        assertTrue(saved.json().getBoolean("isComplete"))
        assertEquals(hash, saved.json().getString("verifiedSha256"))
        assertEquals("@loxisdrop/sub/part.bin", saved.json().getString("savedPath"))
        assertEquals("part.bin", saved.json().getString("savedFileName"))
        assertArrayEquals(bytes, File(received, "sub/part.bin").readBytes())
        assertFalse(File(staging, "$id.meta").exists())
        assertFalse(File(staging, "$id.part").exists())
        assertEquals(saved.json().getString("savedPath"),
            chunk(id, 4, bytes.size, hash, last).json().getString("savedPath"))

        val badId = "wrong-hash"
        jsonRequest("POST", "fs/upload/init", uploadInfo(badId, "", "bad.bin", bytes.size, EMPTY_SHA256))
        val mismatch = chunk(badId, 0, bytes.size, EMPTY_SHA256, bytes)
        assertEquals(422, mismatch.status)
        assertEquals("file_checksum_mismatch", mismatch.json().getString("error"))
        assertEquals(0, mismatch.json().getInt("nextOffset"))
        assertFalse(File(staging, "$badId.part").exists())
        assertFalse(File(external, "bad.bin").exists())
        for (invalid in listOf(".", "..", "invalid/id")) {
            assertEquals(400, jsonRequest("POST", "fs/upload/init",
                uploadInfo(invalid, "", "bad.bin", 0, EMPTY_SHA256)).status)
        }
    }

    @Test
    fun directoriesEmptyFilesThumbnailsAndOpen() {
        val mkdir = jsonRequest("POST", "fs/mkdir", JSONObject().put("path", "@loxisdrop").put("name", "New/Folder"))
        assertEquals(200, mkdir.status)
        val dir = mkdir.json().getString("path")
        assertEquals("@loxisdrop/NewFolder", dir)
        assertEquals("@loxisdrop", listing(dir).getString("parentPath"))
        val empty = uploadInfo("empty", dir, "empty.bin", 0, EMPTY_SHA256)
        assertEquals(200, jsonRequest("POST", "fs/upload/init", empty).status)
        assertTrue(chunk("empty", 0, 0, EMPTY_SHA256, ByteArray(0)).json().getBoolean("isComplete"))

        val file = "$dir/empty.bin"
        val path = encode(file)
        val downloaded = request("GET", "fs/download?path=$path&offset=0&length=32")
        assertEquals(200, downloaded.status)
        assertEquals(0, downloaded.bytes.size)
        assertEquals(EMPTY_SHA256, downloaded.headers["x-transfer-chunk-sha256"])
        assertEquals(EMPTY_SHA256, downloaded.headers["x-transfer-file-sha256"])
        assertEquals("true", downloaded.headers["x-transfer-complete"])
        assertEquals(404, request("GET", "fs/thumbnail?path=$path").status)
        val opened = jsonRequest("POST", "fs/open", JSONObject().put("path", file))
        assertEquals(422, opened.status)
        assertFalse(opened.json().getBoolean("opened"))
        assertEquals("no_viewer", opened.json().getString("error"))
        assertEquals(400, request("DELETE", "fs/item?path=").status)
        assertEquals(400, request("DELETE", "fs/item?path=%40loxisdrop").status)
        val deleted = request("DELETE", "fs/item?path=${encode(dir)}")
        assertEquals(200, deleted.status)
        assertTrue(deleted.json().getBoolean("deleted"))
        assertFalse(File(received, "NewFolder").exists())
        assertEquals(404, request("GET", "fs/meta?path=$path").status)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun generatesAndCachesBoundedJpegThumbnail() {
        server.close()
        server = WifiWatchFileServer(RuntimeEnvironment.getApplication(), "Watch test", received, staging,
            cache, external, preferredPorts = listOf(0), bindAddress = InetAddress.getLoopbackAddress(),
            hasAllFilesAccess = { false })
        port = server.start()
        val image = File(received, "photo.png")
        val source = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888)
        image.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        source.recycle()
        val target = "fs/thumbnail?path=${encode("@loxisdrop/photo.png")}"
        val thumbnail = request("GET", target)
        assertEquals(200, thumbnail.status)
        assertEquals("image/jpeg", thumbnail.headers["content-type"])
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(thumbnail.bytes, 0, thumbnail.bytes.size, bounds)
        assertEquals(160, bounds.outWidth)
        assertEquals(80, bounds.outHeight)
        assertEquals(1, cache.listFiles().orEmpty().size)
        assertArrayEquals(thumbnail.bytes, request("GET", target).bytes)
        File(received, "broken.jpg").writeText("Invalid image")
        assertEquals(404, request("GET", "fs/thumbnail?path=%40loxisdrop%2Fbroken.jpg").status)
    }

    @Test
    fun rejectsOversizedHeadersAndBodies() {
        val oversizedHeader = "GET /api/v1/watch/info HTTP/1.1\r\nX-Fill: ".padEnd(16_384, 'a')
        assertEquals(431, raw(oversizedHeader).status)
        val oversizedBody = MAX_CHUNK_SIZE + 1
        assertEquals(413,
            raw("PUT /api/v1/fs/upload/chunk HTTP/1.1\r\nContent-Length: $oversizedBody\r\n\r\n").status)
        assertEquals(400, raw("PUT /api/v1/fs/upload/chunk HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n").status)
    }

    @Test
    fun inProcessRoutesUseBleTokenAndChunkSizeWithoutListening() {
        close()
        server = WifiWatchFileServer(null, "Watch test", received, staging, cache, external,
            hasAllFilesAccess = { false })
        val token = "phone-tunnel-token"
        fun call(method: String, path: String, body: ByteArray = ByteArray(0), bearer: String = token) =
            server.handleInProcessRequest(method, "/api/v1/$path", mapOf("authorization" to "Bearer $bearer"),
                body, BLE_DROP_CHUNK_SIZE, token)

        assertEquals(BLE_DROP_CHUNK_SIZE, JSONObject(call("GET", "watch/info").body.decodeToString()).getInt("chunkSize"))
        assertEquals(401, call("GET", "fs/list?path=@loxisdrop", bearer = "wrong").status)
        assertEquals(200, call("GET", "fs/list?path=@loxisdrop", bearer = server.watchToken).status)
        val bytes = ByteArray(BLE_DROP_CHUNK_SIZE + 1) { it.toByte() }
        File(received, "photo.jpg").writeBytes(bytes)
        val source = encode("@loxisdrop/photo.jpg")
        val meta = call("GET", "fs/meta?path=$source")
        assertEquals(BLE_DROP_CHUNK_SIZE, JSONObject(meta.body.decodeToString()).getInt("chunkSize"))
        assertArrayEquals(bytes.copyOf(BLE_DROP_CHUNK_SIZE),
            call("GET", "fs/download?path=$source&offset=0&length=$BLE_DROP_CHUNK_SIZE").body)
        assertEquals(400, call("GET", "fs/download?path=$source&offset=0&length=${BLE_DROP_CHUNK_SIZE + 1}").status)
        val upload = uploadInfo("ble-upload", "@loxisdrop", "upload.jpg", bytes.size, WifiDropCrypto.sha256Hex(bytes))
        val initialized = call("POST", "fs/upload/init", upload.toString().encodeToByteArray())
        assertEquals(BLE_DROP_CHUNK_SIZE, JSONObject(initialized.body.decodeToString()).getInt("chunkSize"))
    }

    @Test
    fun renameRejectsConflictTraversalAndReadOnlyPaths() {
        File(received, "notes.txt").writeText("notes")
        File(received, "exists.txt").writeText("existing")
        fun rename(path: String, name: String) =
            jsonRequest("POST", "fs/rename", JSONObject().put("path", path).put("newName", name))

        assertEquals(409, rename("@loxisdrop/notes.txt", "exists.txt").status)
        assertEquals(404, rename("@loxisdrop/missing.txt", "new.txt").status)
        assertEquals(400, rename("@loxisdrop/notes.txt", "..").status)
        assertEquals(403, rename("@loxisdrop/../notes.txt", "new.txt").status)
        assertEquals("read_only", rename("@media/images/1/photo.jpg", "new.jpg").json().getString("error"))
        val result = rename("@loxisdrop/notes.txt", "renamed.txt")
        assertEquals(200, result.status)
        assertEquals("@loxisdrop/renamed.txt", result.json().getString("path"))
        assertEquals("notes", File(received, "renamed.txt").readText())
        assertFalse(File(received, "notes.txt").exists())
    }

    @Test
    fun receivedUploadPublishesMediaAndSupportsVirtualFileOperations() {
        close()
        val context = RuntimeEnvironment.getApplication()
        val provider = registerTestMediaProvider(context, temp.newFolder())
        server = WifiWatchFileServer(context, "Watch test", received, staging, cache, external,
            hasAllFilesAccess = { false })
        fun call(method: String, path: String, body: ByteArray = ByteArray(0), headers: Map<String, String> = emptyMap()) =
            server.handleInProcessRequest(method, "/api/v1/$path",
                headers + ("Authorization" to "Bearer ${server.watchToken}"), body)
        val body = byteArrayOf(1, 2, 3)
        val hash = WifiDropCrypto.sha256Hex(body)
        assertEquals(200, call("POST", "fs/upload/init",
            uploadInfo("gallery", "@loxisdrop", "photo.jpg", body.size, hash).toString().encodeToByteArray()).status)
        val uploaded = call("PUT", "fs/upload/chunk?transferId=gallery", body, mapOf(
            "X-Transfer-Offset" to "0", "X-Transfer-Total-Size" to "3",
            "X-Transfer-File-Sha256" to hash, "X-Transfer-Chunk-Sha256" to hash
        ))
        assertEquals(200, uploaded.status)
        assertFalse(File(received, "photo.jpg").exists())
        assertArrayEquals(body, provider.rows.values.single().file.readBytes())
        val path = JSONObject(uploaded.body.decodeToString()).getString("savedPath")
        assertTrue(path.startsWith("@loxisdrop/ms/images/"))
        val listing = JSONObject(call("GET", "fs/list?path=@loxisdrop").body.decodeToString()).getJSONArray("items")
        assertEquals(path, listing.getJSONObject(0).getString("path"))
        assertEquals(hash, JSONObject(call("GET", "fs/meta?path=${encode(path)}").body.decodeToString()).getString("sha256"))
        assertArrayEquals(body, call("GET", "fs/download?path=${encode(path)}&offset=0&length=3").body)
        val renamed = call("POST", "fs/rename",
            JSONObject().put("path", path).put("newName", "renamed.jpg").toString().encodeToByteArray())
        assertEquals(200, renamed.status)
        val newPath = JSONObject(renamed.body.decodeToString()).getString("path")
        assertTrue(newPath.endsWith("/renamed.jpg"))
        assertEquals(200, call("DELETE", "fs/item?path=${encode(newPath)}").status)
        assertTrue(provider.rows.isEmpty())
    }

    @Test
    fun grantedMediaCollectionIsListedReadOnly() {
        close()
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(permission.READ_MEDIA_IMAGES)
        val provider = registerTestMediaProvider(context, temp.newFolder())
        provider.add(MediaStoreCollection.IMAGES, "photo.jpg", byteArrayOf(1, 2), "DCIM/", "camera.app")
        server = WifiWatchFileServer(context, "Watch test", received, staging, cache, external,
            hasAllFilesAccess = { false })

        fun call(method: String, path: String, body: JSONObject? = null) =
            server.handleInProcessRequest(method, "/api/v1/$path", mapOf("Authorization" to "Bearer ${server.watchToken}"),
                body?.toString()?.encodeToByteArray() ?: ByteArray(0))

        val containers = JSONArray(call("GET", "fs/containers").body.decodeToString())
        val dcim = containers.getJSONObject(1)
        assertEquals("@media/images", dcim.getString("path"))
        assertTrue(dcim.getBoolean("readOnly"))
        val list = JSONObject(call("GET", "fs/list?path=@media/images").body.decodeToString())
        assertTrue(list.getBoolean("hasMediaAccess"))
        val path = list.getJSONArray("items").getJSONObject(0).getString("path")
        assertTrue(path.startsWith("@media/images/"))
        assertEquals(200, call("GET", "fs/meta?path=${encode(path)}").status)
        assertEquals(403, call("DELETE", "fs/item?path=${encode(path)}").status)
        assertEquals(403, call("POST", "fs/mkdir", JSONObject().put("path", "@media/images").put("name", "new")).status)
        assertEquals(403, call("POST", "fs/upload/init",
            uploadInfo("read-only", "@media/images", "photo.jpg", 0, EMPTY_SHA256)).status)
    }

    @Test
    fun replacesTextOnlyWhenTheOriginalMatchesAndKeepsExactUtf8() {
        val file = File(received, "notes.txt")
        val original = "Перший рядок\r\nSecond line\n".encodeToByteArray()
        val replacement = "Оновлено\n🌙\n".encodeToByteArray()
        file.writeBytes(original)
        val path = encode("@loxisdrop/notes.txt")
        val base = WifiDropCrypto.sha256Hex(original)
        fun put(bytes: ByteArray, originalHash: String = base, authorized: Boolean = true) =
            request("PUT", "fs/text?path=$path", bytes, authenticated = authorized, headers = mapOf(
                "X-Loxis-Original-Sha256" to originalHash,
                "X-Transfer-File-Sha256" to WifiDropCrypto.sha256Hex(bytes)
            ))

        assertEquals(401, put(replacement, authorized = false).status)
        assertEquals(422, put(byteArrayOf(0xc0.toByte(), 0)).status)
        assertEquals(413, put(ByteArray(DriveTextFile.LIMIT + 1)).status)
        assertEquals(409, put(replacement, originalHash = "0".repeat(64)).status)
        assertTrue(file.readBytes().contentEquals(original))

        val saved = put(replacement)
        assertEquals(200, saved.status)
        assertEquals(WifiDropCrypto.sha256Hex(replacement), saved.json().getString("sha256"))
        assertTrue(file.readBytes().contentEquals(replacement))
        assertEquals(200, put(replacement).status)
        assertEquals(409, put(original).status)
        assertEquals(listOf("notes.txt"), received.list()?.toList())
    }

    @Test
    fun updateEndpointRequiresAuthenticationAndRejectsGenericApkOpen() {
        val path = JSONObject().put("path", "@loxisdrop/test.apk")
        assertEquals(401, jsonRequest("POST", "fs/loxis-update", path, authenticated = false).status)
        assertEquals(403, jsonRequest("POST", "fs/open", path).status)
        assertEquals(422, jsonRequest("POST", "fs/loxis-update", JSONObject().put("path", "notes.txt")).status)
        assertEquals(503, jsonRequest("POST", "fs/loxis-update", path).status)
    }

    @Test
    fun updaterAcceptsOnlyTheInstalledPackageSignerAndNonDowngrades() {
        val installedKeys = setOf(android.content.pm.Signature(byteArrayOf(1)))
        fun accepts(
            candidate: String = "com.loxis.wear", version: Long = 50,
            keys: Set<android.content.pm.Signature> = installedKeys
        ) =
            LoxisUpdate.accepts("com.loxis.wear", 49, installedKeys, candidate, version, keys)
        assertTrue(accepts())
        assertFalse(accepts("another.package"))
        assertFalse(accepts(version = 48))
        assertFalse(accepts(keys = emptySet()))
        assertFalse(accepts(keys = setOf(android.content.pm.Signature(byteArrayOf(2)))))
    }

    private fun transfer(operation: String, path: String, to: String, auth: Boolean = true) =
        jsonRequest("POST", "fs/$operation", JSONObject().put("path", path).put("destinationDir", to), auth)

    @Test
    fun movesTreesAcrossRootsAndPreservesConflicts() {
        val folder = File(external, "Folder").apply { mkdir() }
        val nested = File(folder, "sub").apply { mkdir() }
        File(nested, "note.txt").writeText("original")
        assertEquals(401, transfer("move", "Folder", "@loxisdrop", false).status)
        assertEquals(400, transfer("move", "Folder", "Folder/sub").status)
        assertEquals(403, transfer("move", "@loxisdrop", "").status)
        assertEquals(403, transfer("move", "Folder", "@media").status)
        assertEquals(403, transfer("move", "Folder", "@loxisdrop/ms").status)
        assertEquals(400, transfer("move", "Folder", "../received").status)
        assertEquals(404, transfer("move", "Folder", "missing").status)
        assertEquals("@loxisdrop/Folder", transfer("move", "Folder", "@loxisdrop").json().getString("path"))
        assertFalse(folder.exists())
        val path = "@loxisdrop/Folder/sub/note.txt"
        val note = File(external, "note.txt").apply { writeText("existing") }
        assertEquals(409, transfer("move", path, "").status)
        assertEquals("existing", note.readText())
        folder.mkdir()
        assertEquals(200, transfer("move", path, "Folder").status)
        assertEquals(200, transfer("move", "Folder/note.txt", "@loxisdrop").status)
        assertEquals(200, transfer("move", "@loxisdrop/note.txt", "@loxisdrop/Folder").status)
        assertEquals("original", File(received, "Folder/note.txt").readText())
    }

    @Test
    fun rejectsLinkedDestinationAndNestedSourceLinks() {
        val folder = File(external, "source").apply { mkdir() }
        val link = File(folder, "link")
        try {
            Files.createSymbolicLink(link.toPath(), received.toPath())
        } catch (_: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeTrue("Symlinks unavailable", false)
        }
        File(external, "note").writeText("text")
        assertEquals(403, transfer("move", "note", "source/link").status)
        assertEquals(403, transfer("move", "source", "@loxisdrop").status)
        assertTrue(folder.exists())
        assertTrue(received.list()!!.isEmpty())
    }

    private fun archive(vararg entries: String) {
        ZipOutputStream(File(external, "files.ZIP").outputStream()).use { out ->
            for (name in entries) {
                out.putNextEntry(ZipEntry(name))
                if (!name.endsWith('/')) out.write("content".encodeToByteArray())
                out.closeEntry()
            }
        }
    }

    @Test
    fun extractsIntoNewFolderOnlyAndKeepsArchive() {
        archive("nested/note.txt", "empty/")
        assertEquals(401, transfer("extract", "files.ZIP", "@loxisdrop", false).status)
        val result = transfer("extract", "files.ZIP", "@loxisdrop")
        assertEquals(200, result.status)
        assertEquals("@loxisdrop/files", result.json().getString("path"))
        assertTrue(File(external, "files.ZIP").exists())
        assertTrue(File(received, "files/empty").isDirectory)
        val note = File(received, "files/nested/note.txt")
        assertEquals("content", note.readText())
        note.writeText("changed")
        assertEquals(409, transfer("extract", "files.ZIP", "@loxisdrop").status)
        assertEquals("changed", note.readText())
    }

    @Test
    fun rejectsUnsafeOrOversizedArchivesWithoutPublishingPartialOutput() {
        for (bad in listOf("../escape", "/absolute", "a/../../escape", "a\\b", "C:/drive", ".loxisdrop-hidden")) {
            archive("ok.txt", bad)
            assertEquals(400, transfer("extract", "files.ZIP", "@loxisdrop").status)
            assertTrue(received.list()!!.isEmpty())
        }
        archive(*(0..2048).map { "$it/" }.toTypedArray())
        assertEquals(413, transfer("extract", "files.ZIP", "@loxisdrop").status)
        File(external, "files.ZIP").writeText("invalid")
        assertEquals(400, transfer("extract", "files.ZIP", "@loxisdrop").status)
        assertTrue(received.list()!!.isEmpty())
    }

    private fun drive(operation: String, vararg values: Pair<String, Any>) =
        jsonRequest("POST", "fs/$operation", JSONObject().apply { values.forEach { put(it.first, it.second) } })

    @Test
    fun newRoutesRequireAuthentication() {
        for (route in listOf("create", "copy", "zip", "trash", "restore", "purge", "install-apk",
            "uninstall-app", "reconcile-gallery")) {
            assertEquals(401, request("POST", "fs/$route", authenticated = false).status)
        }
        for (route in listOf("zip", "trash", "search", "info", "apps", "apk-info", "analysis")) {
            assertEquals(401, request("GET", "fs/$route", authenticated = false).status)
        }
    }

    @Test
    fun createsAndCopiesArbitraryExtensionsWithoutOverwriting() {
        assertEquals(200, drive("create", "path" to "", "name" to "empty.data").status)
        assertEquals(0L, File(external, "empty.data").length())
        assertEquals(400, drive("create", "path" to "", "name" to "../escape").status)
        assertEquals(403, drive("create", "path" to "", "name" to ".loxisdrop-trash").status)
        val text = "Привіт 👋"
        assertEquals(200, drive("create", "path" to "", "name" to "example.test", "content" to text).status)
        val file = File(external, "example.test")
        assertEquals(text, file.readText())
        assertEquals(409, transfer("copy", file.name, "").status)
        val duplicate = drive("copy", "path" to file.name, "destinationDir" to "", "conflict" to "keepBoth")
        assertEquals("example (2).test", duplicate.json().getString("name"))
        assertEquals(text, File(external, "example (2).test").readText())
        assertEquals(400, drive("move", "path" to file.name, "destinationDir" to "", "conflict" to "replace").status)
        assertEquals(text, file.readText())
        val dest = File(received, file.name).apply { writeText("old") }
        val skip = drive("move", "path" to file.name, "destinationDir" to "@loxisdrop", "conflict" to "skip")
        assertTrue(skip.json().getBoolean("skipped"))
        assertEquals("old", dest.readText())
        assertEquals(200, drive("copy", "path" to file.name, "destinationDir" to "@loxisdrop",
            "conflict" to "replace").status)
        assertEquals(text, dest.readText())
        assertEquals(text, file.readText())
        val saved = request("GET", "fs/trash").json().getJSONArray("items").getJSONObject(0)
        assertEquals(200, drive("restore", "id" to saved.getString("id"), "conflict" to "keepBoth").status)
        assertEquals("old", File(received, "example (2).test").readText())
    }

    @Test
    fun zipListsAndExtractsOnlyRequestedEntriesAndRollsBackFailure() {
        val folder = File(external, "folder").apply { mkdir() }
        File(folder, "a.txt").writeText("first")
        File(folder, "b.txt").writeText("second")
        File(received, "more.txt").writeText("third")
        val paths = JSONArray().put("folder").put("@loxisdrop/more.txt")
        assertEquals(400, drive("zip", "paths" to paths, "destinationDir" to "folder", "name" to "in.zip").status)
        assertEquals(200, drive("zip", "paths" to paths, "destinationDir" to "", "name" to "pack.zip").status)
        val entries = request("GET", "fs/zip?path=pack.zip").json().getJSONArray("items")
        assertEquals(setOf("folder", "folder/a.txt", "folder/b.txt", "more.txt"),
            (0 until entries.length()).map { entries.getJSONObject(it).getString("name") }.toSet())
        fun extract(name: String) = drive("extract", "path" to "pack.zip", "destinationDir" to "@loxisdrop",
            "entries" to JSONArray().put(name), "conflict" to "replace")
        assertEquals(200, extract("folder/a.txt").status)
        val first = File(received, "pack/folder/a.txt")
        assertEquals("first", first.readText())
        assertFalse(File(received, "pack/folder/b.txt").exists())
        assertFalse(File(received, "pack/more.txt").exists())
        assertEquals(404, extract("missing").status)
        assertEquals("first", first.readText())
        assertEquals(0, request("GET", "fs/trash").json().getJSONArray("items").length())
        assertEquals(200, extract("folder").status)
        assertEquals("second", File(received, "pack/folder/b.txt").readText())
    }

    @Test
    fun trashSurvivesRestartAndCannotBeAccessedThroughNormalRoutes() {
        val tree = File(external, "tree").apply { mkdir() }
        File(tree, "report.bin").writeText("payload")
        val deleted = drive("trash", "path" to "tree").json()
        val id = deleted.getString("id")
        assertFalse(tree.exists())
        assertEquals(403, drive("trash", "path" to "").status)
        assertEquals(403, drive("trash", "path" to "@loxisdrop").status)
        assertEquals(400, drive("purge", "id" to "../tree").status)
        assertEquals(403, request("GET", "fs/list?path=.loxisdrop-trash").status)
        assertEquals(403, request("DELETE", "fs/item?path=.loxisdrop-trash/$id").status)
        assertEquals(0, request("GET", "fs/search?q=report").json().getJSONArray("items").length())
        close()
        startServer()
        val list = request("GET", "fs/trash").json().getJSONArray("items")
        assertEquals(id, list.getJSONObject(0).getString("id"))
        assertEquals(200, drive("restore", "id" to id).status)
        assertEquals("payload", File(tree, "report.bin").readText())
        val second = drive("trash", "path" to "tree").json().getString("id")
        assertEquals(200, drive("purge", "id" to second).status)
        assertEquals(404, drive("restore", "id" to second).status)
        assertFalse(tree.exists())
    }

    @Test
    fun recursiveInfoAndSearchReflectBothRootsAndExcludeInternalFiles() {
        File(external, "docs/deep").mkdirs()
        File(external, "docs/deep/Report.txt").writeText("123")
        File(external, "docs/readme").writeText("4567")
        assertEquals(200, transfer("copy", "docs", "@loxisdrop").status)
        assertEquals(400, transfer("copy", "docs", "docs/deep").status)
        File(received, "docs/.loxisdrop-report").writeText("excluded")
        val found = request("GET", "fs/search?q=report").json().getJSONArray("items")
        assertEquals(setOf("docs/deep/Report.txt", "@loxisdrop/docs/deep/Report.txt"),
            (0 until found.length()).map { found.getJSONObject(it).getString("path") }.toSet())
        val info = request("GET", "fs/info?path=@loxisdrop/docs").json()
        assertEquals(7L, info.getLong("size"))
        assertEquals(2, info.getInt("fileCount"))
        assertEquals(1, info.getInt("directoryCount"))
    }

    private fun pair(pin: String) = jsonRequest("POST", "watch/pair",
        JSONObject().put("deviceName", "iPhone").put("pin", pin), authenticated = false)

    private fun listing(path: String = "") = request("GET", "fs/list?path=${encode(path)}").json()

    private fun uploadInfo(id: String, directory: String, name: String, size: Int, hash: String) =
        JSONObject().put("transferId", id).put("dirPath", directory).put("fileName", name)
            .put("totalSize", size).put("sha256", hash)

    private fun chunk(id: String, offset: Int, size: Int, hash: String, bytes: ByteArray,
                      chunkHash: String = WifiDropCrypto.sha256Hex(bytes)) =
        request("PUT", "fs/upload/chunk?transferId=$id", bytes, headers = mapOf(
            "X-Transfer-Offset" to offset.toString(), "X-Transfer-Total-Size" to size.toString(),
            "X-Transfer-File-Sha256" to hash, "X-Transfer-Chunk-Sha256" to chunkHash
        ))

    private fun jsonRequest(method: String, route: String, body: JSONObject, authenticated: Boolean = true) =
        request(method, route, body.toString().encodeToByteArray(), authenticated,
            mapOf("Content-Type" to "application/json"))

    private fun request(method: String, route: String, body: ByteArray = ByteArray(0), authenticated: Boolean = true,
                        headers: Map<String, String> = emptyMap()): Reply {
        val head = buildString {
            append("$method /api/v1/$route HTTP/1.1\r\nHost: localhost\r\n")
            append("Content-Length: ${body.size}\r\nConnection: close\r\n")
            if (authenticated) append("Authorization: Bearer ${server.watchToken}\r\n")
            headers.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        return raw(head, body)
    }

    private fun raw(head: String, body: ByteArray = ByteArray(0)): Reply =
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().apply { write(head.encodeToByteArray()); write(body); flush() }
            readReply(socket.getInputStream().buffered()).also { assertEquals("close", it.headers["connection"]) }
        }

    private fun readReply(input: InputStream): Reply {
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            val next = input.read()
            check(next != -1) { "Incomplete HTTP response" }
            header.append(next.toChar())
        }
        val lines = header.trimEnd().split("\r\n")
        val fields = lines.drop(1).associate {
            it.substringBefore(':').lowercase(Locale.ROOT) to it.substringAfter(':').trim()
        }
        val length = fields.getValue("content-length").toInt()
        val payload = input.readNBytes(length)
        assertEquals(length, payload.size)
        return Reply(lines[0].split(' ')[1].toInt(), fields, payload)
    }

    private fun encode(path: String) = URLEncoder.encode(path, "UTF-8")

    private data class Reply(val status: Int, val headers: Map<String, String>, val bytes: ByteArray) {
        fun json() = JSONObject(bytes.decodeToString())
    }
}
