package com.gw7.netbridge.wifidrop

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.os.Environment
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import com.gw7.netbridge.R
import com.gw7.netbridge.getStringOrFallback
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@Suppress("DEPRECATION")
class WifiWatchFileServer(
    private val context: Context?,
    private val deviceName: String,
    private val receivedDir: File,
    private val stagingDir: File,
    private val cacheDir: File,
    private val externalRoot: File = Environment.getExternalStorageDirectory(),
    private val preferredPorts: List<Int> = WATCH_FS_DEFAULT_PORTS + 0,
    private val bindAddress: InetAddress? = null,
    private val hasAllFilesAccess: () -> Boolean = { Environment.isExternalStorageManager() },
    private val onFilesChanged: () -> Unit = {},
    private val onActivity: () -> Unit = {},
    private val onContactsDelta: ((ByteArray, String, String) -> String)? = null,
    private val onContactsStatus: (() -> String)? = null,
    private val onRemindersDelta: ((ByteArray, String, String) -> String)? = null,
    private val onRemindersStatus: (() -> String)? = null
) : AutoCloseable {
    private val random = SecureRandom()
    val watchPin: String = random.nextInt(10_000).toString().padStart(4, '0')
    val watchToken: String = ByteArray(16).apply(random::nextBytes)
        .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }

    private val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(8))
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private var listener: ServerSocket? = null
    @Volatile private var prepared = false
    @Volatile private var closed = false
    private val pairLock = Any()
    private var failures = 0
    private val mutationLock = DriveOperations.lock
    private val drive by lazy { DriveOperations(externalRoot, receivedDir, context) }
    private val driveDeviceId by lazy {
        context?.let { app ->
            synchronized(DriveOperations.lock) {
                val preferences = app.getSharedPreferences("loxis_drive", Context.MODE_PRIVATE)
                preferences.getString("device_id", null) ?: java.util.UUID.randomUUID().toString().also { id ->
                    preferences.edit().putString("device_id", id).apply()
                }
            }
        }
    }
    private val mediaSync = WatchMediaSync(context, externalRoot)
    private data class DeltaUpload(val id: String, val total: Long, val hash: String)
    private val contactsDelta = DeltaReceiver("contacts", onContactsDelta)
    private val remindersDelta = DeltaReceiver("reminders", onRemindersDelta)
    private data class FileVersion(val path: String, val size: Long, val modified: Long)
    private val hashes = object : LinkedHashMap<FileVersion, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<FileVersion, String>) = size > 128
    }
    private data class Upload(val id: String, val dir: String, val name: String, val size: Long, val hash: String, val mime: String)
    private data class CompletedUpload(val upload: Upload, val path: String, val name: String)
    private val completedUploads = object : LinkedHashMap<String, CompletedUpload>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CompletedUpload>) = size > 128
    }

    @Synchronized
    fun start(): Int {
        check(!closed)
        listener?.let { return it.localPort }
        prepareStorage()
        for (port in preferredPorts) {
            val socket = ServerSocket()
            try {
                socket.bind(InetSocketAddress(bindAddress, port))
            } catch (_: IOException) {
                socket.close()
                continue
            }
            listener = socket
            thread(name = "GW7 watch file server", isDaemon = true) { accept(socket) }
            return socket.localPort
        }
        throw IOException("Unable to bind Watch File Server")
    }

    @Synchronized
    private fun prepareStorage() {
        if (closed) throw HttpFailure(503, "server_stopped")
        if (prepared) return
        ensureDirectory(receivedDir)
        ensureDirectory(stagingDir)
        contactsDelta.prepare()
        remindersDelta.prepare()
        prepared = true
    }

    data class InProcessResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    fun handleInProcessRequest(
        method: String, target: String, headers: Map<String, String>, body: ByteArray,
        chunkSizeOverride: Int? = null, extraValidToken: String? = null
    ): InProcessResponse {
        val response = when {
            !target.startsWith('/') -> error(400, "bad_request")
            body.size > MAX_CHUNK_SIZE -> error(413, "body_too_large")
            else -> respond(Request(method, target, "HTTP/1.1",
                headers.mapKeys { it.key.lowercase(Locale.ROOT) }, body, chunkSizeOverride, extraValidToken))
        }
        return InProcessResponse(response.status, response.headers +
            mapOf("Content-Type" to response.type, "Content-Length" to response.body.size.toString(),
                "Cache-Control" to "no-store"), response.body)
    }

    private fun accept(server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                return
            }
            synchronized(this) {
                if (closed) {
                    socket.close()
                    return
                }
                connections.add(socket)
                try {
                    workers.execute {
                        try {
                            socket.use(::serve)
                        } finally {
                            connections.remove(socket)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    connections.remove(socket)
                    socket.close()
                }
            }
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        listener?.close()
        listener = null
        connections.forEach { runCatching { it.close() } }
        connections.clear()
        workers.shutdownNow()
        contactsDelta.clean()
        remindersDelta.clean()
    }

    private fun serve(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            runCatching {
                socket.sendBufferSize = 262_144
                socket.receiveBufferSize = 262_144
            }
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream(), 65_536)
            val output = BufferedOutputStream(socket.getOutputStream(), 65_536)
            try {
                for (requestCount in 1..256) {
                    val request = readRequest(input) ?: return
                    val options = request.headers["connection"].orEmpty().lowercase(Locale.ROOT)
                        .split(',').map { it.trim() }
                    val keepAlive = requestCount < 256 && "close" !in options &&
                        (request.httpVersion == "HTTP/1.1" || "keep-alive" in options)
                    respond(request).write(output, keepAlive)
                    if (!keepAlive) return
                }
            } catch (failure: HttpFailure) {
                error(failure.status, failure.message.orEmpty()).write(output, keepAlive = false)
            }
        } catch (_: IOException) {
            // Closed connection or a request that timed out.
        }
    }

    private fun respond(request: Request): Response = try {
        route(request)
    } catch (failure: DriveFailure) {
        error(failure.status, failure.message.orEmpty())
    } catch (failure: HttpFailure) {
        error(failure.status, failure.message.orEmpty())
    } catch (_: IllegalArgumentException) {
        error(400, "bad_request")
    } catch (_: JSONException) {
        error(400, "bad_request")
    } catch (_: SecurityException) {
        error(403, "forbidden")
    } catch (_: IOException) {
        error(500, "storage_error")
    } catch (_: RuntimeException) {
        error(500, "internal_error")
    }

    private fun route(req: Request): Response {
        val path = "/api/v1"
        when (req.method to req.path) {
            "GET" to "$path/watch/info" -> return json(storageInfo().put("protocol", "loxis-watchfs-v1")
                .put("driveDeviceId", driveDeviceId)
                .put("deviceName", deviceName).put("chunkSize", req.effectiveChunkSize).put("requiresAuth", true))
            "POST" to "$path/watch/pair" -> if (req.extraValidToken == null) return pair(req.json())
        }
        val auth = req.headers["authorization"].orEmpty()
        val candidate = auth.encodeToByteArray()
        val watchAuthorized = MessageDigest.isEqual(candidate, "Bearer $watchToken".encodeToByteArray())
        val tunnelAuthorized = req.extraValidToken?.takeIf { it.isNotBlank() }?.let {
            MessageDigest.isEqual(candidate, "Bearer $it".encodeToByteArray())
        } ?: false
        if (!watchAuthorized && !tunnelAuthorized) {
            return Response(401, jsonError("unauthorized"), headers = mapOf("WWW-Authenticate" to "Bearer"))
        }
        prepareStorage()
        onActivity()
        return try {
            authenticatedRoute(req, path)
        } finally {
            onActivity()
        }
    }

    private fun authenticatedRoute(req: Request, path: String): Response =
        when (req.method to req.path) {
            "POST" to "$path/contacts/delta/chunk" -> receiveDelta(req, contactsDelta)
            "POST" to "$path/reminders/delta/chunk" -> receiveDelta(req, remindersDelta)
            "GET" to "$path/reminders/status" -> onRemindersStatus?.let { json(it()) } ?: error(404, "not_found")
            "GET" to "$path/contacts/status" -> json(onContactsStatus?.invoke()
                ?: """{"contactCount":0,"writeContactsGranted":false,"lastSyncedMs":0}""")
            "GET" to "$path/fs/containers" -> containers()
            "GET" to "$path/fs/list" -> list(req.query("path") ?: "")
            "GET" to "$path/fs/thumbnail" -> thumbnail(req.requireQuery("path"))
            "GET" to "$path/fs/meta" -> meta(req.requireQuery("path"), req.effectiveChunkSize)
            "GET" to "$path/fs/download" -> download(req)
            "PUT" to "$path/fs/text" -> synchronized(mutationLock) { replaceText(req) }
            "POST" to "$path/fs/loxis-update" -> synchronized(mutationLock) { requestUpdate(req.json().getString("path")) }
            "POST" to "$path/fs/upload/init" -> synchronized(mutationLock) { initUpload(req.json(), req.effectiveChunkSize) }
            "PUT" to "$path/fs/upload/chunk" -> synchronized(mutationLock) { uploadChunk(req) }
            "POST" to "$path/fs/mkdir" -> synchronized(mutationLock) { mkdir(req.json()) }
            "POST" to "$path/fs/rename" -> synchronized(mutationLock) { rename(req.json()) }
            "POST" to "$path/fs/move", "POST" to "$path/fs/copy", "POST" to "$path/fs/create",
            "POST" to "$path/fs/zip", "POST" to "$path/fs/extract", "POST" to "$path/fs/trash",
            "POST" to "$path/fs/restore", "POST" to "$path/fs/purge" ->
                synchronized(mutationLock) { driveRequest(req.path.substringAfterLast('/'), req.json()) }
            "GET" to "$path/fs/trash" -> json(drive.execute("trash-list", JSONObject()))
            "GET" to "$path/fs/search" -> json(drive.execute("search", JSONObject().put("q", req.requireQuery("q"))))
            "GET" to "$path/fs/zip", "GET" to "$path/fs/info" -> driveRequest(
                if (req.path.endsWith("/zip")) "zip-list" else "info", JSONObject().put("path", req.requireQuery("path"))
            )
            "GET" to "$path/fs/analysis" -> json(DriveStorageAnalysis(context, externalRoot, receivedDir,
                hasAllFilesAccess()).report(req.query("duplicates") == "1"))
            "POST" to "$path/fs/reconcile-gallery" -> synchronized(mutationLock) {
                json(DriveStorageAnalysis(context, externalRoot, receivedDir, hasAllFilesAccess()).reconcileGallery())
            }
            "GET" to "$path/fs/apps" -> json(DriveApps.list(checkNotNull(context),
                req.query("offset")?.toInt() ?: 0, req.query("limit")?.toInt() ?: 16))
            "GET" to "$path/fs/apk-info" -> apk(req.requireQuery("path"), install = false)
            "POST" to "$path/fs/install-apk" -> synchronized(mutationLock) {
                apk(req.json().getString("path"), install = true)
            }
            "POST" to "$path/fs/uninstall-app" ->
                json(DriveApps.uninstall(checkNotNull(context), req.json().getString("packageName")))
            "DELETE" to "$path/fs/item" -> synchronized(mutationLock) { delete(req.requireQuery("path")) }
            "POST" to "$path/fs/open" -> open(req.json().getString("path"))
            else -> error(404, "not_found")
        }

    private fun receiveDelta(req: Request, receiver: DeltaReceiver): Response = synchronized(mutationLock) {
        if (closed) return@synchronized error(503, "server_stopped")
        try { receiver.receive(req) }
        finally { if (closed) receiver.clean() }
    }

    private inner class DeltaReceiver(
        private val namespace: String, private val applyBatch: ((ByteArray, String, String) -> String)?
    ) {
        private val directory = File(stagingDir, namespace)
        private val partName = Regex(Regex.escape(namespace) + "-[A-Za-z0-9_-]{1,64}\\.part")
        private var activeUpload: DeltaUpload? = null
        private var lastAck: Pair<DeltaUpload, String>? = null

        fun prepare() {
            if (applyBatch == null) return
            ensureDirectory(directory)
            clean()
        }

        fun clean() {
            if (applyBatch == null) return
            directory.listFiles()?.filter { partName.matches(it.name) }?.forEach { it.delete() }
        }

        private fun partFile(upload: DeltaUpload) = File(directory, "$namespace-" + upload.id + ".part")

        fun receive(req: Request): Response {
            val apply = applyBatch ?: return error(404, "not_found")
            val id = req.headers["x-loxis-batch-id"].orEmpty()
            val offset = req.headers["x-loxis-offset"]?.toLongOrNull()
            val total = req.headers["x-loxis-total-size"]?.toLongOrNull()
            val hash = req.headers["x-loxis-sha256"].orEmpty().lowercase(Locale.ROOT)
            if (!DELTA_ID.matches(id) || total == null || total !in 1..16L * 1024 * 1024 ||
                offset == null || offset !in 0 until total || req.body.isEmpty() ||
                req.body.size > total - offset || !DELTA_HASH.matches(hash)) return error(400, "bad_request")

            val chunkHash = req.headers["x-loxis-chunk-sha256"]?.lowercase(Locale.ROOT)
            if (chunkHash != null && !matchesChunk(req.body, chunkHash)) return error(422, "chunk_checksum_mismatch")
            val upload = DeltaUpload(id, total, hash)
            lastAck?.let { (completed, ack) ->
                if (completed.id == id) return if (completed == upload) json(ack) else error(409, "batch_conflict")
            }
            val current = activeUpload
            if (current != upload) {
                if (current?.id == id || offset != 0L) return error(409, "batch_conflict")
                current?.let {
                    if (!partFile(it).delete() && partFile(it).exists()) throw IOException("Delta staging cleanup failed")
                }
                activeUpload = upload
            }

            val part = partFile(upload)
            val nextOffset = offset + req.body.size
            RandomAccessFile(part, "rw").use { file ->
                val length = file.length()
                if (offset > length || (offset < length && nextOffset > length)) return error(409, "offset_conflict")
                file.seek(offset)
                if (offset < length) {
                    val previous = ByteArray(req.body.size)
                    file.readFully(previous)
                    if (!previous.contentEquals(req.body)) return error(409, "chunk_conflict")
                } else {
                    try {
                        file.write(req.body)
                    } catch (failure: IOException) {
                        file.setLength(length)
                        throw failure
                    }
                }
            }
            if (nextOffset < total) return json(JSONObject().put("nextOffset", nextOffset)
                .put("totalSize", total).put("isComplete", false))

            try {
                if (streamedHash(part) != hash) return error(422, "file_checksum_mismatch")
                val ack = apply(part.readBytes(), id, hash)
                lastAck = upload to ack
                return json(ack)
            } finally {
                if (part.delete() || !part.exists()) activeUpload = null
            }
        }
    }

    private fun pair(body: JSONObject): Response {
        val pin = body.getString("pin")
        body.getString("deviceName")
        return synchronized(pairLock) {
            if (failures >= 5) return@synchronized json(JSONObject().put("error", "too_many_attempts")
                .put("remainingAttempts", 0), 429)
            if (pin != watchPin) {
                failures++
                return@synchronized json(JSONObject().put("error", "invalid_pin")
                    .put("remainingAttempts", 5 - failures), 403)
            }
            failures = 0
            onActivity()
            json(JSONObject().put("status", "approved").put("token", watchToken).put("deviceName", deviceName))
        }
    }

    private fun storageInfo() = JSONObject().put("hasAllFilesAccess", hasAllFilesAccess())
        .put("hasMediaAccess", hasMediaAccess(context))
        .put("storageFreeBytes", externalRoot.usableSpace).put("storageTotalBytes", externalRoot.totalSpace)

    private fun containers(): Response {
        fun label(resId: Int, fallback: String): String = context.getStringOrFallback(resId, fallback)
        val entries = listOf(
            Triple("all", label(R.string.watchfs_container_all, "All files"), ""),
            Triple("dcim", label(R.string.watchfs_container_dcim, "Photos (DCIM)"), "DCIM"),
            Triple("pictures", label(R.string.watchfs_container_pictures, "Pictures"), "Pictures"),
            Triple("downloads", label(R.string.watchfs_container_downloads, "Downloads"), "Download"),
            Triple("documents", label(R.string.watchfs_container_documents, "Documents"), "Documents"),
            Triple("music", label(R.string.watchfs_container_music, "Music"), "Music"),
            Triple("recordings", label(R.string.watchfs_container_recordings, "Recordings"), "Recordings"),
            Triple("movies", label(R.string.watchfs_container_movies, "Videos"), "Movies"),
            Triple("loxisdrop", "LoxisDrop", RECEIVED)
        )
        return json(JSONArray(entries.map { (id, title, localPath) ->
            val collection = when (id) {
                "dcim", "pictures" -> MediaStoreCollection.IMAGES
                "movies" -> MediaStoreCollection.VIDEO
                "music", "recordings" -> MediaStoreCollection.AUDIO
                else -> null
            }
            val useMedia = !hasAllFilesAccess() && collection != null && canReadMedia(context, collection)
            val path = if (useMedia) "$MEDIA/${checkNotNull(collection).id}" else localPath
            val folder = if (useMedia) null else runCatching { resolve(path) }.getOrNull()
            JSONObject().put("id", id).put("title", title).put("path", path)
                .put("readOnly", useMedia).put("exists", useMedia || folder?.isDirectory == true)
                .put("itemCount", children(path, folder).size + mediaChildren(path).size)
        }))
    }

    private fun list(path: String): Response {
        val directory = if (isReadOnly(path)) {
            if (mediaContainer(path) == null) throw HttpFailure(404, "not_found")
            null
        } else resolve(path).also {
            if (!it.isDirectory) throw HttpFailure(404, "not_found")
        }
        val items = children(path, directory)
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                .thenBy { it.name })
            .map { file ->
                val isDirectory = file.isDirectory
                val mime = mimeType(file)
                JSONObject().put("name", file.name).put("path", childPath(path, file.name))
                    .put("isDirectory", isDirectory).put("size", if (isDirectory) 0L else file.length())
                    .put("modifiedMs", file.lastModified()).put("mimeType", mime)
                    .put("hasThumbnail", !isDirectory && isMedia(mime))
            }
        val parent = if (path.isEmpty() || path == RECEIVED || isReadOnly(path)) JSONObject.NULL
            else path.substringBeforeLast('/', "")
        val media = mediaChildren(path).map { entry ->
            JSONObject().put("name", entry.displayName).put("path", mediaPath(entry, path == RECEIVED))
                .put("isDirectory", false).put("size", entry.size).put("modifiedMs", entry.modifiedMs)
                .put("mimeType", entry.mimeType).put("hasThumbnail", isMedia(entry.mimeType))
        }
        return json(storageInfo().put("path", path).put("parentPath", parent).put("items", JSONArray(items + media)))
    }

    private fun children(path: String, directory: File?): List<File> =
        directory?.listFiles().orEmpty().filter { file ->
            (path.isNotEmpty() || file.name != RECEIVED) &&
                !file.name.startsWith(".loxisdrop-") &&
                runCatching { resolve(childPath(path, file.name)) == file }.getOrDefault(false)
        }

    private fun meta(path: String, chunkSize: Int): Response {
        mediaItem(path)?.let { entry ->
            return json(JSONObject().put("name", entry.displayName).put("path", path)
                .put("totalSize", entry.size).put("sha256", mediaHash(entry)).put("mimeType", entry.mimeType)
                .put("modifiedMs", entry.modifiedMs).put("chunkSize", chunkSize))
        }
        val file = regularFile(path)
        val version = version(file)
        val sha256 = hash(file, version)
        return json(JSONObject().put("name", file.name).put("path", path)
            .put("totalSize", version.size).put("sha256", sha256).put("mimeType", mimeType(file))
            .put("modifiedMs", version.modified).put("chunkSize", chunkSize))
    }

    private fun download(req: Request): Response {
        val path = req.requireQuery("path")
        val offset = req.requireQuery("offset").toLong()
        val length = req.requireQuery("length").toInt()
        require(offset >= 0 && length in 0..(req.chunkSizeOverride?.let { req.effectiveChunkSize } ?: MAX_CHUNK_SIZE))
        mediaItem(path)?.let { entry ->
            if (offset > entry.size) return error(416, "offset_out_of_range")
            val hash = mediaHash(entry)
            val bytes = ByteArray(minOf(length.toLong(), entry.size - offset).toInt())
            mediaStream(entry).use { source ->
                var remaining = offset
                while (remaining > 0) {
                    if (Thread.currentThread().isInterrupted) throw IOException("MediaStore download interrupted")
                    val skipped = source.skip(remaining)
                    if (skipped > 0) remaining -= skipped
                    else {
                        if (source.read() == -1) throw HttpFailure(409, "file_changed")
                        remaining--
                    }
                }
                java.io.DataInputStream(source).readFully(bytes)
            }
            verifyMedia(entry, path.startsWith(OWNED_MEDIA))
            return downloadResponse(offset, entry.size, hash, bytes)
        }
        val file = regularFile(path)
        val version = version(file)
        if (offset > version.size) return error(416, "offset_out_of_range")
        val sha256 = hash(file, version)
        val bytes = ByteArray(minOf(length.toLong(), version.size - offset).toInt())
        RandomAccessFile(file, "r").use { source ->
            source.seek(offset)
            source.readFully(bytes)
        }
        verifyVersion(file, version)
        return downloadResponse(offset, version.size, sha256, bytes)
    }

    private fun downloadResponse(offset: Long, size: Long, sha256: String, bytes: ByteArray): Response {
        val next = offset + bytes.size
        return Response(200, bytes, "application/octet-stream", mapOf(
            "X-Transfer-Offset" to offset.toString(), "X-Transfer-Total-Size" to size.toString(),
            "X-Transfer-Next-Offset" to next.toString(), "X-Transfer-Chunk-Sha256" to WifiDropCrypto.sha256Hex(bytes),
            "X-Transfer-File-Sha256" to sha256, "X-Transfer-Complete" to (next == size).toString()
        ))
    }

    private fun isReadOnly(path: String) = path == MEDIA || path.startsWith("$MEDIA/")

    private fun mediaContainer(path: String): MediaStoreCollection? = MediaStoreCollection.entries.firstOrNull {
        path == "$MEDIA/${it.id}" && !hasAllFilesAccess() && canReadMedia(context, it)
    }

    private fun mediaChildren(path: String): List<OwnedMediaStoreEntry> {
        val app = context ?: return emptyList()
        if (path == RECEIVED) return MediaStoreExporter.queryOwnedLoxisDropMedia(app)
        val collection = mediaContainer(path) ?: return emptyList()
        return MediaStoreExporter.queryMediaStoreCollection(app, collection)
    }

    private fun mediaPath(entry: OwnedMediaStoreEntry, owned: Boolean): String {
        val root = if (owned) OWNED_MEDIA else "$MEDIA/"
        val name = WifiDropFileSanitizer.sanitizeFileName(entry.displayName)
        return "$root${entry.collection.id}/${entry.mediaId}/$name"
    }

    private fun mediaItem(path: String): OwnedMediaStoreEntry? {
        val owned = path.startsWith(OWNED_MEDIA)
        if (!owned && !isReadOnly(path)) return null
        if (!validPath(path)) throw HttpFailure(403, "forbidden")
        val pieces = path.removePrefix(if (owned) OWNED_MEDIA else "$MEDIA/").split('/')
        if (pieces.size != 3) throw HttpFailure(404, "not_found")
        val collection = MediaStoreCollection.entries.firstOrNull { it.id == pieces[0] }
            ?: throw HttpFailure(404, "not_found")
        if (!owned && mediaContainer("$MEDIA/${collection.id}") == null) throw HttpFailure(403, "forbidden")
        val id = pieces[1].toLongOrNull()?.takeIf { it >= 0 } ?: throw HttpFailure(404, "not_found")
        return context?.let { MediaStoreExporter.findEntry(it, collection, id, owned) }
            ?.takeIf { mediaPath(it, owned) == path } ?: throw HttpFailure(404, "not_found")
    }

    private fun verifyMedia(entry: OwnedMediaStoreEntry, owned: Boolean) {
        if (MediaStoreExporter.findEntry(checkNotNull(context), entry.collection, entry.mediaId, owned) != entry) {
            throw HttpFailure(409, "file_changed")
        }
    }

    private fun mediaStream(entry: OwnedMediaStoreEntry) =
        checkNotNull(context).contentResolver.openInputStream(entry.uri) ?: throw IOException("Could not open MediaStore file")

    private fun mediaHash(entry: OwnedMediaStoreEntry): String {
        val version = FileVersion(entry.uri.toString(), entry.size, entry.modifiedMs)
        synchronized(hashes) { hashes[version] }?.let { return it }
        val hash = MessageDigest.getInstance("SHA-256")
        mediaStream(entry).use { input ->
            val buffer = ByteArray(65_536)
            var size = 0L
            while (true) {
                if (Thread.currentThread().isInterrupted) throw IOException("MediaStore hashing interrupted")
                val count = input.read(buffer)
                if (count == -1) break
                hash.update(buffer, 0, count)
                size += count
            }
            if (size != entry.size) throw HttpFailure(409, "file_changed")
        }
        verifyMedia(entry, owned = false)
        val value = hash.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
        synchronized(hashes) { hashes[version] = value }
        return value
    }

    private fun version(file: File) = FileVersion(file.path, file.length(), file.lastModified())

    private fun verifyVersion(file: File, original: FileVersion) {
        if (!file.isFile || version(file) != original) throw HttpFailure(409, "file_changed")
    }

    private fun hash(file: File, version: FileVersion): String {
        synchronized(hashes) { hashes[version] }?.let { return it }
        val sha256 = streamedHash(file)
        verifyVersion(file, version)
        synchronized(hashes) { hashes[version] = sha256 }
        return sha256
    }

    private fun streamedHash(file: File) = WifiDropCrypto.sha256Hex(file) {
        if (Thread.currentThread().isInterrupted) throw IOException("Server stopped")
    }

    private fun uploadSpec(body: JSONObject): Upload {
        val size = body.getLong("totalSize")
        val hash = body.getString("sha256").lowercase(Locale.ROOT)
        require(size in 0..MAX_FILE_SIZE && WifiDropCrypto.isValidSha256Hex(hash))
        return Upload(body.getString("transferId"), body.getString("dirPath"),
            WifiDropFileSanitizer.sanitizeFileName(body.getString("fileName")), size, hash, body.optString("mimeType"))
    }

    private fun initUpload(body: JSONObject, chunkSize: Int): Response {
        val upload = uploadSpec(body)
        requireWritableDirectory(upload.dir)
        val (part, meta) = uploadFiles(upload.id)
        val target = resolve(upload.dir)
        if (target.exists() && !target.isDirectory) throw HttpFailure(400, "invalid_directory")
        if (completedUploads[upload.id]?.upload != upload) completedUploads.remove(upload.id)
        val expected = if (completedUploads.containsKey(upload.id)) {
            upload.size
        } else if (readUpload(meta) == upload && part.isFile && part.length() <= upload.size) {
            part.length()
        } else {
            Files.deleteIfExists(meta.toPath())
            RandomAccessFile(part, "rw").use { it.setLength(0) }
            val temporary = File.createTempFile(".loxisdrop-", ".tmp", stagingDir)
            try {
                temporary.writeText(body.put("fileName", upload.name).put("sha256", upload.hash).toString())
                Files.move(temporary.toPath(), meta.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                temporary.delete()
            }
            0L
        }
        return json(ack(upload, expected).put("transferId", upload.id).put("chunkSize", chunkSize))
    }

    private fun uploadChunk(req: Request): Response {
        if (Thread.currentThread().isInterrupted) throw IOException("Upload request was interrupted")
        val id = req.requireQuery("transferId")
        val (part, meta) = uploadFiles(id)
        val completed = completedUploads[id]
        val upload = completed?.upload ?: readUpload(meta)?.takeIf { it.id == id && part.isFile }
            ?: throw HttpFailure(404, "not_found")
        requireWritableDirectory(upload.dir)
        if (req.chunkSizeOverride != null) require(req.body.size <= req.effectiveChunkSize)
        val offset = req.headers.getValueOrBadRequest("x-transfer-offset").toLong()
        val size = req.headers.getValueOrBadRequest("x-transfer-total-size").toLong()
        val fileHash = req.headers.getValueOrBadRequest("x-transfer-file-sha256")
        val chunkHash = req.headers.getValueOrBadRequest("x-transfer-chunk-sha256")
        require(size == upload.size && fileHash.equals(upload.hash, ignoreCase = true))
        if (completed != null) {
            if (offset !in 0..upload.size || req.body.size.toLong() != upload.size - offset) {
                return json(ack(upload, upload.size, "offset_mismatch"), 409)
            }
            if (!matchesChunk(req.body, chunkHash)) {
                return json(ack(upload, upload.size, "chunk_checksum_mismatch"), 422)
            }
            return completedAck(completed)
        }
        val expected = part.length()
        if (offset != expected) return json(ack(upload, expected, "offset_mismatch"), 409)
        require(req.body.size <= upload.size - offset)
        if (!matchesChunk(req.body, chunkHash)) {
            return json(ack(upload, expected, "chunk_checksum_mismatch"), 422)
        }
        RandomAccessFile(part, "rw").use {
            try {
                it.seek(offset)
                it.write(req.body)
            } catch (failure: IOException) {
                it.setLength(offset)
                throw failure
            }
        }
        val next = expected + req.body.size
        if (next != upload.size) return json(ack(upload, next))
        if (streamedHash(part) != upload.hash) {
            Files.deleteIfExists(meta.toPath())
            Files.deleteIfExists(part.toPath())
            return json(ack(upload, 0, "file_checksum_mismatch"), 422)
        }
        val directory = resolve(upload.dir)
        ensureDirectory(directory)
        val requested = childPath(upload.dir, upload.name)
        requireWritableDirectory(requested)
        val destination = WifiDropFileSanitizer.uniqueFile(directory, upload.name)
        val savedPath = childPath(upload.dir, destination.name)
        if (resolve(savedPath) != destination) throw HttpFailure(403, "forbidden")
        publish(part, destination)
        var saved = CompletedUpload(upload, savedPath, destination.name)
        context?.let { app ->
            val mime = MediaStoreExporter.resolveEffectiveMimeType(destination.name, upload.mime)
            if (upload.dir == RECEIVED && !DriveTextFile.supports(destination.name, mime) &&
                !destination.name.endsWith(".apk", ignoreCase = true)
            ) {
                val exported = MediaStoreExporter.exportAndPrunePrivateCopy(app, destination, mime)
                if (exported is MediaStoreExportResult.Success) {
                    val collection = exported.route.collection
                    val mediaId = android.content.ContentUris.parseId(exported.uri)
                    val entry = MediaStoreExporter.findEntry(app, collection, mediaId, owned = true)
                    val name = entry?.displayName ?: destination.name
                    val path = entry?.let { mediaPath(it, owned = true) }
                        ?: "$OWNED_MEDIA${collection.id}/$mediaId/${WifiDropFileSanitizer.sanitizeFileName(name)}"
                    saved = CompletedUpload(upload, path, name)
                }
            } else if (upload.dir != RECEIVED && !upload.dir.startsWith("$RECEIVED/")) {
                scanPaths(arrayOf(destination.path), arrayOf(mime))
            }
        }
        completedUploads[id] = saved
        Files.deleteIfExists(meta.toPath())
        onFilesChanged()
        return completedAck(saved)
    }

    private fun matchesChunk(bytes: ByteArray, sha256: String) =
        WifiDropCrypto.sha256Hex(bytes).equals(sha256, ignoreCase = true)

    private fun publish(part: File, destination: File) {
        // Stage the copy next to the destination so publishing also works across volumes.
        val temp = File.createTempFile(".loxisdrop-", ".tmp", checkNotNull(destination.parentFile))
        try {
            part.inputStream().use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_CHUNK_SIZE)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw IOException("Server stopped")
                        val count = input.read(buffer)
                        if (count == -1) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            Files.move(temp.toPath(), destination.toPath())
            part.delete()
        } finally {
            temp.delete()
        }
    }

    private fun uploadFiles(id: String): Pair<File, File> {
        val part = WifiDropFileSanitizer.partFile(stagingDir, id)
        val meta = WifiDropFileSanitizer.metaFile(stagingDir, id)
        if (Files.isSymbolicLink(part.toPath()) || Files.isSymbolicLink(meta.toPath())) {
            throw HttpFailure(403, "forbidden")
        }
        return part to meta
    }

    private fun readUpload(meta: File): Upload? =
        runCatching { uploadSpec(JSONObject(meta.readText())) }.getOrNull()

    private fun ack(upload: Upload, offset: Long, error: String? = null) =
        JSONObject().put("nextOffset", offset).put("totalSize", upload.size).put("isComplete", false)
            .apply { if (error != null) put("error", error) }

    private fun completedAck(saved: CompletedUpload) = json(ack(saved.upload, saved.upload.size)
        .put("isComplete", true).put("verifiedSha256", saved.upload.hash)
        .put("savedPath", saved.path).put("savedFileName", saved.name))

    private fun mkdir(body: JSONObject): Response {
        val parent = body.getString("path")
        requireWritableDirectory(parent)
        val name = WifiDropFileSanitizer.sanitizeFileName(body.getString("name"))
        if (!resolve(parent).isDirectory) throw HttpFailure(404, "not_found")
        val path = childPath(parent, name)
        requireWritableDirectory(path)
        val file = resolve(path)
        if (path == RECEIVED || !file.mkdir() && !file.isDirectory) throw HttpFailure(409, "mkdir_failed")
        onFilesChanged()
        return json(JSONObject().put("path", path).put("name", name))
    }

    private fun requireWritableDirectory(path: String) {
        if (isReadOnly(path)) throw HttpFailure(403, "read_only")
        if (path == "$RECEIVED/ms" || path.startsWith(OWNED_MEDIA)) throw HttpFailure(403, "forbidden")
    }

    private fun apk(path: String, install: Boolean): Response {
        val app = checkNotNull(context)
        val uri = mediaItem(path)?.uri
        return json(when {
            uri != null && install -> DriveApps.install(app, uri)
            uri != null -> DriveApps.info(app, uri)
            install -> DriveApps.install(app, regularFile(path))
            else -> DriveApps.info(app, regularFile(path))
        })
    }

    private fun physicalPath(path: String): String {
        if (!path.startsWith(OWNED_MEDIA)) return path
        if (!hasAllFilesAccess()) throw HttpFailure(403, "forbidden")
        val entry = mediaItem(path) ?: throw HttpFailure(404, "not_found")
        verifyMedia(entry, owned = true)
        val relative = entry.relativePath.trimEnd('/')
        if (relative.isEmpty() || '/' in entry.displayName) throw HttpFailure(403, "forbidden")
        val actual = childPath(relative, entry.displayName)
        val file = resolve(actual)
        if (!file.isFile || file.length() != entry.size) throw HttpFailure(409, "file_changed")
        return actual
    }

    private fun driveRequest(operation: String, body: JSONObject): Response {
        val original = body.opt("path") as? String
        if (operation == "zip") {
            val paths = body.getJSONArray("paths")
            for (i in 0 until paths.length()) paths.put(i, physicalPath(paths.get(i) as? String
                ?: throw HttpFailure(400, "bad_request")))
        } else if (original != null && operation != "create") {
            body.put("path", physicalPath(original))
        }
        val result = drive.execute(operation, body)
        if (!result.optBoolean("skipped")) {
            when (operation) {
                "zip-list", "info" -> Unit
                "move" -> {
                    filesChanged(result.getString("path"))
                    filesChanged(checkNotNull(original), result.getString("path"), result.getString("name"))
                }
                "trash" -> filesChanged(checkNotNull(original))
                "purge" -> onFilesChanged()
                else -> filesChanged(result.getString("path"))
            }
        }
        return json(result)
    }

    private fun rename(body: JSONObject): Response {
        val path = body.getString("path")
        if (isReadOnly(path)) throw HttpFailure(403, "read_only")
        if (!validPath(path)) throw HttpFailure(403, "forbidden")
        if (path.isEmpty() || path == RECEIVED || path == "$RECEIVED/ms") throw HttpFailure(403, "forbidden")
        val rawName = body.getString("newName").trim()
        if (rawName.isEmpty() || rawName == "." || rawName == "..") throw HttpFailure(400, "invalid_name")
        val name = WifiDropFileSanitizer.sanitizeFileName(rawName)
        if (name.startsWith(".loxisdrop-")) throw HttpFailure(403, "forbidden")
        val entry = mediaItem(path)
        val (newPath, actualName) = if (entry != null) {
            val app = checkNotNull(context)
            if (mediaChildren(RECEIVED).any { it.uri != entry.uri && it.relativePath == entry.relativePath &&
                    it.displayName.equals(name, ignoreCase = true) }) throw HttpFailure(409, "rename_conflict")
            if (name != entry.displayName && !MediaStoreExporter.renameOwnedMediaStoreEntry(app, entry.uri, name)) {
                throw HttpFailure(403, "forbidden")
            }
            val updated = MediaStoreExporter.findEntry(app, entry.collection, entry.mediaId, owned = true)
                ?: throw HttpFailure(404, "not_found")
            mediaPath(updated, owned = true) to updated.displayName
        } else {
            val source = resolve(path)
            if (!source.exists()) throw HttpFailure(404, "not_found")
            val targetPath = childPath(path.substringBeforeLast('/', ""), name)
            requireWritableDirectory(targetPath)
            val target = resolve(targetPath)
            if (source != target) {
                if (target.exists() || (!path.startsWith("$RECEIVED/") &&
                        source.parentFile?.list()?.any { it != source.name && it.equals(name, ignoreCase = true) } == true)) {
                    throw HttpFailure(409, "rename_conflict")
                }
                try {
                    Files.move(source.toPath(), target.toPath())
                } catch (_: FileAlreadyExistsException) {
                    throw HttpFailure(409, "rename_conflict")
                }
                mediaSync.moved(source, target)
            }
            targetPath to name
        }
        filesChanged(path, newPath, actualName)
        return json(JSONObject().put("path", newPath).put("name", actualName))
    }

    private fun scanPaths(paths: Array<String>, mimeTypes: Array<String>? = null) {
        context?.let {
            runCatching { MediaScannerConnection.scanFile(it, paths, mimeTypes, null) }
                .onFailure { failure -> Log.w("WifiWatchFileServer", "Media scan failed", failure) }
        }
    }

    private fun filesChanged(path: String, newPath: String? = null, newName: String? = null) {
        synchronized(hashes) { hashes.clear() }
        if (newPath == null) {
            completedUploads.entries.removeAll { it.value.path == path || it.value.path.startsWith("$path/") }
        } else {
            completedUploads.replaceAll { _, upload ->
                when {
                    upload.path == path -> upload.copy(path = newPath, name = newName ?: upload.name)
                    upload.path.startsWith("$path/") -> upload.copy(path = newPath + upload.path.removePrefix(path))
                    else -> upload
                }
            }
        }
        onFilesChanged()
    }

    private fun delete(path: String): Response {
        if (isReadOnly(path)) throw HttpFailure(403, "read_only")
        require(path.isNotEmpty() && path != RECEIVED)
        mediaItem(path)?.let {
            if (!MediaStoreExporter.deleteOwnedMediaStoreEntry(checkNotNull(context), it.uri)) {
                throw HttpFailure(403, "forbidden")
            }
            filesChanged(path)
            return json(JSONObject().put("deleted", true).put("path", path))
        }
        val file = resolve(path)
        if (!file.exists()) throw HttpFailure(404, "not_found")
        val removedFiles = mutableListOf<File>()
        fun reconcileRemovedFiles() {
            mediaSync.removed(removedFiles)
            removedFiles.clear()
        }
        try {
            Files.walkFileTree(file.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (Thread.currentThread().isInterrupted) throw IOException("Server stopped")
                    Files.delete(file)
                    removedFiles.add(file.toFile())
                    if (removedFiles.size >= 128) reconcileRemovedFiles()
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        } finally {
            reconcileRemovedFiles()
            filesChanged(path)
        }
        return json(JSONObject().put("deleted", true).put("path", path))
    }

    private fun replaceText(req: Request): Response {
        val path = req.requireQuery("path")
        if (isReadOnly(path)) return error(403, "read_only")
        val expected = req.headers.getValueOrBadRequest("x-loxis-original-sha256")
        val incoming = req.headers.getValueOrBadRequest("x-transfer-file-sha256")
        require(DELTA_HASH.matches(expected) && DELTA_HASH.matches(incoming))
        val entry = mediaItem(path)
        val name = entry?.displayName ?: path.substringAfterLast('/')
        val file = if (entry == null) regularFile(path) else {
            if (entry.collection != MediaStoreCollection.DOWNLOADS ||
                entry.relativePath.trimEnd('/') != "Download/LoxisDrop" || '/' in entry.displayName
            ) return error(403, "read_only")
            verifyMedia(entry, owned = true)
            regularFile("Download/LoxisDrop/" + entry.displayName)
        }
        if (!DriveTextFile.supports(name, entry?.mimeType ?: mimeType(file))) return error(422, "invalid_text")
        when (DriveTextFile.replace(file, expected, incoming, req.body)) {
            DriveTextFile.Result.TOO_LARGE -> return error(413, "text_too_large")
            DriveTextFile.Result.INVALID -> return error(422, "invalid_text")
            DriveTextFile.Result.CONFLICT -> return error(409, "file_changed")
            DriveTextFile.Result.SAVED -> {
                filesChanged(path)
                if (entry != null || !path.startsWith("$RECEIVED/")) scanPaths(arrayOf(file.path))
            }
        }
        return json(JSONObject().put("sha256", incoming))
    }

    private fun requestUpdate(path: String): Response {
        if (!path.endsWith(".apk", ignoreCase = true)) return error(422, "invalid_apk")
        if (isReadOnly(path)) return error(403, "read_only")
        val app = context ?: return error(503, "installer_unavailable")
        val entry = mediaItem(path)
        val input = if (entry == null) regularFile(path).inputStream() else mediaStream(entry)
        return when (input.use { LoxisUpdate.request(app, it) }) {
            LoxisUpdate.Result.INVALID -> error(422, "invalid_apk")
            LoxisUpdate.Result.UNAVAILABLE -> error(503, "installer_unavailable")
            LoxisUpdate.Result.PENDING -> json(JSONObject().put("pendingConfirmation", true))
        }
    }

    private fun open(path: String): Response {
        if (path.endsWith(".apk", ignoreCase = true)) return error(403, "use_loxis_update")
        val entry = mediaItem(path)
        if (entry?.mimeType == LoxisUpdate.APK_TYPE) return error(403, "use_loxis_update")
        val file = if (entry == null) regularFile(path) else null
        val opened = context?.let { app ->
            runCatching {
                if (entry != null) openWifiDropUri(app, entry.uri, entry.mimeType)
                else openWifiDropFile(app, checkNotNull(file))
            }.isSuccess
        } ?: false
        return json(JSONObject().put("opened", opened).apply {
            if (!opened) put("error", "no_viewer")
        }, if (opened) 200 else 422)
    }

    private fun thumbnail(path: String): Response {
        val entry = mediaItem(path)
        val file = if (entry == null) regularFile(path) else null
        val mime = entry?.mimeType ?: mimeType(checkNotNull(file))
        if (!isMedia(mime) || context == null) throw HttpFailure(404, "not_found")
        ensureDirectory(cacheDir)
        val version = entry?.let { "${it.uri}:${it.modifiedMs}:${it.size}" }
            ?: "${checkNotNull(file).path}:${file.lastModified()}:${file.length()}"
        val key = WifiDropCrypto.sha256Hex(version.encodeToByteArray())
        val cached = File(cacheDir, "$key.jpg")
        if (cached.isFile) return Response(200, cached.readBytes(), "image/jpeg")
        val bytes = runCatching {
            watchThumbnail(mime, decodeImage = { options ->
                if (entry == null) BitmapFactory.decodeFile(checkNotNull(file).path, options)
                else mediaStream(entry).use { BitmapFactory.decodeStream(it, null, options) }
            }, setVideoSource = { retriever ->
                if (entry == null) retriever.setDataSource(checkNotNull(file).path)
                else retriever.setDataSource(context, entry.uri)
            })
        }.getOrNull()
            ?: throw HttpFailure(404, "not_found")
        val temp = File.createTempFile(".thumb-", ".tmp", cacheDir)
        try {
            temp.writeBytes(bytes)
            Files.move(temp.toPath(), cached.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
        return Response(200, bytes, "image/jpeg")
    }

    private fun regularFile(path: String): File = resolve(path).also {
        if (!it.isFile) throw HttpFailure(404, "not_found")
    }

    private fun validPath(path: String): Boolean =
        '\u0000' !in path && '\\' !in path &&
            (path.isEmpty() || path.split('/').none { it.isEmpty() || it == "." || it == ".." })

    private fun resolve(path: String): File = drive.resolve(path)

    private fun ensureDirectory(directory: File) {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Unable to create directory")
        }
    }

    private fun mimeType(file: File): String = if (file.isDirectory) "inode/directory" else wifiDropMimeType(file, context)

    private fun isMedia(mime: String) = mime.startsWith("image/") || mime.startsWith("video/")
    private fun childPath(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"

    private data class Request(
        val method: String, val target: String, val httpVersion: String,
        val headers: Map<String, String>, val body: ByteArray,
        val chunkSizeOverride: Int? = null, val extraValidToken: String? = null
    ) {
        val effectiveChunkSize = chunkSizeOverride?.coerceIn(1, MAX_CHUNK_SIZE) ?: DEFAULT_CHUNK_SIZE
        val path = target.substringBefore('?')
        fun json() = JSONObject(body.decodeToString())
        fun query(name: String): String? = target.substringAfter('?', "").split('&')
            .firstOrNull { it.substringBefore('=') == name }
            ?.let { URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
        fun requireQuery(name: String) = query(name) ?: throw HttpFailure(400, "bad_request")
    }

    private fun readRequest(input: BufferedInputStream): Request? {
        val first = input.read()
        if (first == -1) return null
        val started = System.nanoTime()
        val header = ByteArrayOutputStream()
        header.write(first)
        var tail = first
        while (tail != 0x0d0a0d0a) {
            if (header.size() == 16 * 1024) throw HttpFailure(431, "headers_too_large")
            val byte = input.read()
            if (byte == -1) throw IOException("Incomplete request")
            if (System.nanoTime() - started > TimeUnit.SECONDS.toNanos(10)) throw HttpFailure(408, "timeout")
            tail = (tail shl 8) or byte
            header.write(byte)
        }
        val lines = header.toString("ISO-8859-1").removeSuffix("\r\n\r\n").split("\r\n")
        val start = lines.first().split(' ')
        if (start.size != 3 || !start[1].startsWith('/') || start[2] !in listOf("HTTP/1.1", "HTTP/1.0")) {
            throw HttpFailure(400, "bad_request")
        }
        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val name = line.substringBefore(':').lowercase(Locale.ROOT)
            if (':' !in line || !HEADER_NAME.matches(name) ||
                headers.put(name, line.substringAfter(':').trim()) != null) throw HttpFailure(400, "bad_headers")
        }
        if ("transfer-encoding" in headers) throw HttpFailure(400, "unsupported_transfer_encoding")
        val length = headers["content-length"]?.let { it.toLongOrNull() ?: throw HttpFailure(400, "bad_length") } ?: 0L
        if (length < 0) throw HttpFailure(400, "bad_length")
        if (length > MAX_CHUNK_SIZE) throw HttpFailure(413, "body_too_large")
        val body = ByteArray(length.toInt())
        var read = 0
        while (read < body.size) {
            val count = input.read(body, read, body.size - read)
            if (count == -1) throw IOException("Incomplete body")
            if (System.nanoTime() - started > TimeUnit.SECONDS.toNanos(30)) throw HttpFailure(408, "timeout")
            read += count
        }
        return Request(start[0], start[1], start[2], headers, body)
    }

    private fun Map<String, String>.getValueOrBadRequest(name: String) =
        this[name] ?: throw HttpFailure(400, "missing_header")

    private data class Response(
        val status: Int, val body: ByteArray, val type: String = "application/json; charset=utf-8",
        val headers: Map<String, String> = emptyMap()
    ) {
        fun write(output: BufferedOutputStream, keepAlive: Boolean) {
            val reason = when (status) {
                200 -> "OK"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                403 -> "Forbidden"
                404 -> "Not Found"
                408 -> "Request Timeout"
                409 -> "Conflict"
                413 -> "Content Too Large"
                416 -> "Range Not Satisfiable"
                422 -> "Unprocessable Entity"
                429 -> "Too Many Requests"
                431 -> "Request Header Fields Too Large"
                503 -> "Service Unavailable"
                else -> "Internal Server Error"
            }
            val connection = if (keepAlive) "keep-alive" else "close"
            val head = buildString {
                append("HTTP/1.1 $status $reason\r\nContent-Type: $type\r\n")
                append("Content-Length: ${body.size}\r\nConnection: $connection\r\nCache-Control: no-store\r\n")
                headers.forEach { (name, value) -> append("$name: $value\r\n") }
                append("\r\n")
            }
            output.apply {
                write(head.encodeToByteArray())
                write(body)
                flush()
            }
        }
    }

    private class HttpFailure(val status: Int, message: String) : RuntimeException(message)
    private fun json(value: Any, status: Int = 200) = Response(status, value.toString().encodeToByteArray())
    private fun jsonError(message: String) = JSONObject().put("error", message).toString().encodeToByteArray()
    private fun error(status: Int, message: String) = Response(status, jsonError(message))

    private companion object {
        const val RECEIVED = "@loxisdrop"
        const val OWNED_MEDIA = "$RECEIVED/ms/"
        const val MEDIA = "@media"
        val DELTA_ID = Regex("[A-Za-z0-9_-]{1,64}")
        val DELTA_HASH = Regex("[0-9a-f]{64}")
        val HEADER_NAME = Regex("[a-z0-9!#$%&'*+.^_`|~-]+")
    }
}

internal fun wifiDropMimeType(file: File, context: Context? = null): String =
    if (context == null) MediaStoreExporter.resolveEffectiveMimeType(file.name, null) { null }
    else MediaStoreExporter.resolveEffectiveMimeType(file.name, null)

internal fun openWifiDropFile(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.wifidrop.fileprovider", file)
    openWifiDropUri(context, uri, wifiDropMimeType(file, context))
}

internal fun openWifiDropUri(context: Context, uri: Uri, mime: String) {
    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun watchThumbnail(
    mime: String, decodeImage: (BitmapFactory.Options) -> Bitmap?, setVideoSource: (MediaMetadataRetriever) -> Unit
): ByteArray? {
    val max = 160
    val bitmap = if (mime.startsWith("image/")) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decodeImage(bounds)
        if (minOf(bounds.outWidth, bounds.outHeight) <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample >= max * 2) sample *= 2
        decodeImage(BitmapFactory.Options().apply { inSampleSize = sample })
    } else {
        MediaMetadataRetriever().use { retriever ->
            setVideoSource(retriever)
            retriever.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, max, max)
        }
    } ?: return null
    try {
        val ratio = minOf(1.0, max.toDouble() / maxOf(bitmap.width, bitmap.height))
        val scaled = Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1), true)
        try {
            return ByteArrayOutputStream().use { bytes ->
                if (scaled.compress(Bitmap.CompressFormat.JPEG, 85, bytes)) bytes.toByteArray() else null
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    } finally {
        bitmap.recycle()
    }
}
