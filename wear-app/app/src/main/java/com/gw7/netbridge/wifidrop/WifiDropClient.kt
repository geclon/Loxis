package com.gw7.netbridge.wifidrop

import android.net.Network
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.FileInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.TreeMap
import java.util.UUID

interface WifiDropHttpTransport {
    fun execute(request: HttpRequest): HttpResponse
}

class HttpRequest(
    val method: String,
    val url: String,
    headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null
) {
    val headers: Map<String, String> = caseInsensitiveHeaders(headers)
}

class HttpResponse(val statusCode: Int, headers: Map<String, String> = emptyMap(), val body: ByteArray) {
    val headers: Map<String, String> = caseInsensitiveHeaders(headers)
}

private fun caseInsensitiveHeaders(headers: Map<String, String>): Map<String, String> =
    TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER).apply { putAll(headers) }

class HttpUrlConnectionTransport(
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 30_000,
    private val networkProvider: () -> Network?
) : WifiDropHttpTransport {
    override fun execute(request: HttpRequest): HttpResponse {
        val url = URL(request.url)
        val connection = (networkProvider()?.openConnection(url, Proxy.NO_PROXY)
            ?: url.openConnection(Proxy.NO_PROXY)) as HttpURLConnection
        var reusable = false
        try {
            connection.requestMethod = request.method
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Connection", "keep-alive")
            request.headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            request.body?.let { body ->
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val headers = connection.headerFields.entries
                .mapNotNull { (key, values) -> key?.let { name -> values.firstOrNull()?.let { name to it } } }
                .toMap()
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val body = stream?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(65_536)
                // Give JSON responses more room than a single binary chunk, with a hard memory limit.
                val limit = if (status == 200 && request.method == "GET" && "/chunk?" in request.url) {
                    MAX_CHUNK_SIZE
                } else {
                    2 * MAX_CHUNK_SIZE
                }
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    if (output.size() + count > limit) throw IOException("Wi-Fi Drop response is too large")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } ?: ByteArray(0)
            reusable = status in 200..299
            return HttpResponse(status, headers, body)
        } finally {
            if (!reusable) connection.disconnect()
        }
    }
}

class WifiDropHttpException(val statusCode: Int) : IOException("Wi-Fi Drop HTTP $statusCode")
class WifiDropUploadRejectedException(val status: String) : IOException("Upload $status")

class WifiDropClient(
    private val transport: WifiDropHttpTransport,
    private val pollIntervalMillis: Long = 1_000,
    private val maxChunkSize: Int = MAX_CHUNK_SIZE
) {
    init {
        require(maxChunkSize in 1..MAX_CHUNK_SIZE) { "Invalid maximum transfer chunk size" }
    }

    fun fetchInfo(baseUrl: String, token: String? = null): WifiDropServerInfo {
        val info = WifiDropJson.info(request(baseUrl, "/info", token).expect(200).json())
        require(info.protocol == PROTOCOL_VERSION) { "Unsupported Wi-Fi Drop protocol" }
        validateChunkSize(info.chunkSize)
        return info
    }

    fun requestPairing(baseUrl: String, deviceName: String, pin: String? = null): WifiDropPairResult =
        WifiDropJson.pairResult(request(
            baseUrl, "/pair/request", method = "POST", json = WifiDropJson.pairRequest(deviceName, pin)
        ).expect(200, 202, 403, 429).json())

    fun pollPairing(baseUrl: String, pairId: String): WifiDropPairResult =
        WifiDropJson.pairResult(request(baseUrl, "/pair/${pathSegment(pairId)}").expect(200).json())

    fun registerWatchPeer(
        baseUrl: String, token: String, deviceName: String, host: String,
        port: Int, watchToken: String, hasAllFilesAccess: Boolean
    ) {
        val peer = JSONObject().put("deviceName", deviceName).put("host", host)
            .put("port", port).put("token", watchToken).put("hasAllFilesAccess", hasAllFilesAccess)
        val response = request(baseUrl, "/watch/register", token, "POST", peer)
        if (response.statusCode !in 200..299) throw WifiDropHttpException(response.statusCode)
    }

    fun fetchOffers(baseUrl: String, token: String): List<WifiDropOffer> =
        WifiDropJson.offers(JSONArray(request(baseUrl, "/offers", token).expect(200).body.decodeToString()))

    fun acceptOffer(baseUrl: String, token: String, transferId: String): WifiDropOffer =
        WifiDropJson.offer(request(baseUrl, "/offers/${pathSegment(transferId)}/accept", token, "POST")
            .expect(200).json())

    fun declineOffer(baseUrl: String, token: String, transferId: String) {
        request(baseUrl, "/offers/${pathSegment(transferId)}/decline", token, "POST").expect(200)
    }

    suspend fun downloadFileResumable(
        baseUrl: String,
        token: String,
        transferId: String,
        stagingDir: File,
        destinationDir: File,
        onProgress: (WifiDropProgress) -> Unit = {}
    ): WifiDropResult {
        val context = currentCoroutineContext()
        ensureDirectory(stagingDir)
        ensureDirectory(destinationDir)
        val part = WifiDropFileSanitizer.partFile(stagingDir, transferId)
        val meta = WifiDropFileSanitizer.metaFile(stagingDir, transferId)
        val previous = readMetadata(meta)
        val transferPath = "/transfers/${pathSegment(transferId)}"

        // A lost /complete response must not publish another copy of a file already saved.
        val savedName = previous?.savedFileName
        if (!part.exists() && previous != null && savedName != null && previous.transferId == transferId &&
            savedName == WifiDropFileSanitizer.sanitizeFileName(savedName)
        ) {
            val saved = File(destinationDir, savedName)
            if (saved.isFile && saved.length() == previous.totalSize &&
                WifiDropCrypto.sha256Hex(saved, context::ensureActive) == previous.sha256
            ) {
                onProgress(WifiDropProgress(previous.totalSize, previous.totalSize, 0.0))
                return runInterruptible { completeDownload(baseUrl, token, transferPath, previous, saved, meta) }
            }
        }

        context.ensureActive()
        val offer = runInterruptible { acceptOffer(baseUrl, token, transferId) }
        require(offer.transferId == transferId) { "Unexpected download transfer ID" }
        validateChunkSize(offer.chunkSize)
        val sha256 = offer.sha256.lowercase(Locale.ROOT)
        val size = offer.totalSize
        require(size in 0..MAX_FILE_SIZE && WifiDropCrypto.isValidSha256Hex(sha256)) { "Invalid download metadata" }
        require(size != 0L || sha256 == EMPTY_SHA256) { "Invalid empty file checksum" }
        val metadata = DownloadMetadata(transferId, sha256, size, WifiDropFileSanitizer.sanitizeFileName(offer.fileName))
        if (previous == null || previous.transferId != transferId || !sha256.equals(previous.sha256, ignoreCase = true) ||
            previous.totalSize != size || part.length() > size
        ) {
            Files.deleteIfExists(part.toPath())
        }
        writeMetadata(meta, metadata)

        val progress = ProgressReporter(size, onProgress)
        RandomAccessFile(part, "rw").use { file ->
            var offset = file.length()
            file.seek(offset)
            progress.report(offset)
            while (offset < size) {
                context.ensureActive()
                val length = minOf(offer.chunkSize.toLong(), maxChunkSize.toLong(), size - offset).toInt()
                val bytes = downloadChunk(baseUrl, token, transferPath, offset, length, size, sha256)
                context.ensureActive()
                file.write(bytes)
                offset += bytes.size
                progress.report(offset)
            }
        }
        if (WifiDropCrypto.sha256Hex(part, context::ensureActive) != sha256) {
            Files.deleteIfExists(part.toPath())
            Files.deleteIfExists(meta.toPath())
            throw IOException("Download file checksum mismatch")
        }

        val saved = synchronized(downloadPublishLock) {
            context.ensureActive()
            val destination = WifiDropFileSanitizer.uniqueFile(destinationDir, metadata.fileName)
            writeMetadata(meta, metadata.copy(savedFileName = destination.name))
            if (!part.renameTo(destination)) {
                val copy = File.createTempFile(".loxisdrop-", ".tmp", destinationDir)
                try {
                    part.inputStream().use { input ->
                        copy.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_CHUNK_SIZE)
                            while (true) {
                                context.ensureActive()
                                val count = input.read(buffer)
                                if (count == -1) break
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    context.ensureActive()
                    Files.move(copy.toPath(), destination.toPath())
                    Files.delete(part.toPath())
                } finally {
                    copy.delete()
                }
            }
            destination
        }
        context.ensureActive()
        return runInterruptible { completeDownload(baseUrl, token, transferPath, metadata, saved, meta) }
    }

    suspend fun uploadFileResumable(
        baseUrl: String,
        token: String,
        file: File,
        mimeType: String,
        senderName: String,
        transferId: String = UUID.randomUUID().toString(),
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        fileName: String = file.name,
        onProgress: (WifiDropProgress) -> Unit = {}
    ): WifiDropResult {
        val context = currentCoroutineContext()
        val size = file.length()
        require(file.isFile && size in 0..MAX_FILE_SIZE) { "Invalid upload file or file size" }
        val sha256 = WifiDropCrypto.sha256Hex(file, context::ensureActive)
        require(file.length() == size) { "Upload file size changed" }
        return uploadSeekableResumable(baseUrl, token, fileName, size, sha256, mimeType, senderName,
            transferId, chunkSize, onProgress) { file.inputStream() }
    }

    internal suspend fun uploadSeekableResumable(
        baseUrl: String, token: String, fileName: String, size: Long, sha256: String, mimeType: String,
        senderName: String, transferId: String, chunkSize: Int, onProgress: (WifiDropProgress) -> Unit,
        openSource: () -> FileInputStream
    ): WifiDropResult {
        val context = currentCoroutineContext()
        validateChunkSize(chunkSize)
        val name = WifiDropFileSanitizer.sanitizeFileName(fileName)
        val path = "/transfers/${pathSegment(transferId)}"
        val offer = WifiDropJson.uploadOffer(transferId, name, size, sha256, mimeType, senderName)
        var status = runInterruptible {
            WifiDropJson.status(request(baseUrl, "/transfers/offer", token, "POST", offer).expect(200, 202).json())
        }
        val progress = ProgressReporter(size, onProgress)
        // A peer reporting completed confirms it has accepted the offered file digest.
        while (true) {
            context.ensureActive()
            require(status.transferId == transferId) { "Unexpected upload transfer ID" }
            validateOffset(status.nextOffset, status.totalSize, size)
            when (status.status) {
                "completed" -> return completedUpload(status, transferId, name, size, sha256, progress)
                "accepted", "transferring" -> {
                    require(!status.isComplete) { "Inconsistent upload status" }
                    break
                }
                "pending_approval" -> delay(pollIntervalMillis)
                "declined", "cancelled", "failed" -> throw WifiDropUploadRejectedException(status.status)
                else -> throw IOException("Unexpected upload status")
            }
            context.ensureActive()
            status = runInterruptible { WifiDropJson.status(request(baseUrl, "$path/status", token).expect(200).json()) }
        }

        var offset = status.nextOffset
        var resyncs = 0
        progress.report(offset)
        openSource().use { source ->
            val input = DataInputStream(source)
            while (size == 0L || offset < size) {
                context.ensureActive()
                val bytes = ByteArray(minOf(chunkSize.toLong(), maxChunkSize.toLong(), size - offset).toInt())
                runInterruptible {
                    source.channel.position(offset)
                    input.readFully(bytes)
                }
                val ack = uploadChunk(baseUrl, token, path, offset, size, sha256, bytes)
                validateOffset(ack.nextOffset, ack.totalSize, size)
                if (ack.error == "offset_mismatch") {
                    if (++resyncs > 8) throw IOException("Upload offset could not be resynchronized")
                    offset = ack.nextOffset
                    progress.report(offset)
                    continue
                }

                require(ack.nextOffset == offset + bytes.size) { "Invalid upload acknowledgement offset" }
                offset = ack.nextOffset
                progress.report(offset)
                if (ack.isComplete) {
                    if (offset != size || !sha256.equals(ack.verifiedSha256, ignoreCase = true)) {
                        throw IOException("Upload file checksum verification failed")
                    }
                    return WifiDropResult(transferId, ack.savedFileName ?: name, size, sha256, verified = true)
                }
                if (size == 0L) break
            }
        }
        // The final PUT may have reached the phone before a disconnect or an offset conflict.
        if (size > 0 && offset == size) {
            context.ensureActive()
            val finalStatus = runInterruptible { WifiDropJson.status(request(baseUrl, "$path/status", token).expect(200).json()) }
            return completedUpload(finalStatus, transferId, name, size, sha256, progress)
        }
        throw IOException("Phone did not confirm upload completion")
    }

    private fun completedUpload(
        status: WifiDropTransferStatusResponse, id: String, name: String, size: Long, sha256: String,
        progress: ProgressReporter
    ): WifiDropResult {
        if (status.transferId != id || status.totalSize != size || status.nextOffset != size ||
            status.status != "completed" || !status.isComplete
        ) {
            throw IOException("Phone did not confirm upload completion")
        }
        progress.report(size)
        return WifiDropResult(id, status.savedFileName ?: name, size, sha256, verified = true)
    }

    private suspend fun downloadChunk(
        baseUrl: String, token: String, path: String, offset: Long, length: Int, size: Long, sha256: String
    ): ByteArray {
        repeat(CHUNK_RETRIES + 1) { attempt ->
            currentCoroutineContext().ensureActive()
            try {
                val response = runInterruptible {
                    request(baseUrl, "$path/chunk?offset=$offset&length=$length", token).expect(200)
                }
                val nextOffset = offset + response.body.size
                val headers = response.headers
                if (response.body.isEmpty() || response.body.size > length ||
                    headers["X-Transfer-Offset"]?.toLongOrNull() != offset ||
                    headers["X-Transfer-Next-Offset"]?.toLongOrNull() != nextOffset ||
                    headers["X-Transfer-Total-Size"]?.toLongOrNull() != size ||
                    headers["X-Transfer-Complete"] != (nextOffset == size).toString() ||
                    !sha256.equals(headers["X-Transfer-File-Sha256"], ignoreCase = true) ||
                    !WifiDropCrypto.sha256Hex(response.body).equals(headers["X-Transfer-Chunk-Sha256"], ignoreCase = true)
                ) {
                    throw IOException("Download chunk verification failed")
                }
                return response.body
            } catch (failure: IOException) {
                if (attempt == CHUNK_RETRIES || failure is WifiDropHttpException &&
                    failure.statusCode !in 500..599 && failure.statusCode !in listOf(408, 429)
                ) throw failure
            }
        }
        error("Unreachable download retry state")
    }

    private suspend fun uploadChunk(
        baseUrl: String, token: String, path: String, offset: Long, size: Long, sha256: String, bytes: ByteArray
    ): WifiDropChunkAck {
        val headers = mapOf(
            "Content-Type" to "application/octet-stream",
            "X-Transfer-Offset" to offset.toString(),
            "X-Transfer-Total-Size" to size.toString(),
            "X-Transfer-File-Sha256" to sha256,
            "X-Transfer-Chunk-Sha256" to WifiDropCrypto.sha256Hex(bytes)
        )
        repeat(CHUNK_RETRIES + 1) { attempt ->
            currentCoroutineContext().ensureActive()
            val response = runInterruptible {
                request(baseUrl, "$path/chunk", token, "PUT", body = bytes, headers = headers).expect(200, 409, 422)
            }
            val ack = WifiDropJson.chunkAck(response.json())
            when (response.statusCode) {
                200 -> if (ack.error == null) return ack
                409 -> if (ack.error == "offset_mismatch" && !ack.isComplete) return ack
                422 -> if (ack.error == "chunk_checksum_mismatch" && attempt < CHUNK_RETRIES) {
                    return@repeat
                } else if (ack.error == "file_checksum_mismatch") {
                    throw IOException("Phone reported an upload file checksum mismatch")
                }
            }
            throw IOException("Phone rejected the upload chunk (HTTP ${response.statusCode})")
        }
        error("Unreachable upload retry state")
    }

    private fun completeDownload(
        baseUrl: String, token: String, path: String, metadata: DownloadMetadata, saved: File, meta: File
    ): WifiDropResult {
        val response = request(baseUrl, "$path/complete", token, "POST", WifiDropJson.completion(
            metadata.sha256, metadata.totalSize
        )).expect(200).json()
        if (response.getString("status") != "completed" || !response.getBoolean("verified")) {
            throw IOException("Phone did not confirm download verification")
        }
        Files.deleteIfExists(meta.toPath())
        return WifiDropResult(metadata.transferId, saved.name, metadata.totalSize, metadata.sha256, true, saved)
    }

    private fun request(
        baseUrl: String,
        path: String,
        token: String? = null,
        method: String = "GET",
        json: JSONObject? = null,
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap()
    ): HttpResponse {
        val requestHeaders = headers.toMutableMap()
        if (token != null) requestHeaders["Authorization"] = "Bearer $token"
        if (json != null) requestHeaders["Content-Type"] = "application/json"
        val payload = json?.toString()?.encodeToByteArray() ?: body ?: if (method == "POST") ByteArray(0) else null
        return transport.execute(HttpRequest(method, "${baseUrl.trimEnd('/')}/api/v1$path", requestHeaders, payload))
    }

    private fun HttpResponse.expect(vararg codes: Int): HttpResponse {
        if (statusCode !in codes) throw WifiDropHttpException(statusCode)
        return this
    }

    private fun HttpResponse.json() = JSONObject(body.decodeToString())

    private fun validateChunkSize(size: Int) {
        require(size in 1..MAX_CHUNK_SIZE) { "Invalid Wi-Fi Drop chunk size" }
    }

    private fun validateOffset(offset: Long, reportedSize: Long, size: Long) {
        require(reportedSize == size && offset in 0..size) { "Invalid upload offset or total size" }
    }

    private fun ensureDirectory(directory: File) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create Wi-Fi Drop directory")
    }

    private fun readMetadata(file: File): DownloadMetadata? =
        if (file.isFile) runCatching { WifiDropJson.metadata(JSONObject(file.readText())) }.getOrNull() else null

    private fun writeMetadata(file: File, metadata: DownloadMetadata) {
        val temp = File.createTempFile(".loxisdrop-", ".meta", file.parentFile)
        try {
            temp.writeText(WifiDropJson.metadata(metadata).toString())
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temp.delete()
        }
    }

    private fun pathSegment(value: String): String {
        require(value.isNotEmpty() && value != "." && value != "..") { "Invalid Wi-Fi Drop identifier" }
        return java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }

    private class ProgressReporter(private val total: Long, private val callback: (WifiDropProgress) -> Unit) {
        private var lastBytes: Long? = null
        private var lastTime = System.nanoTime()

        fun report(bytes: Long) {
            val now = System.nanoTime()
            val delta = (bytes - (lastBytes ?: bytes)).coerceAtLeast(0)
            val seconds = (now - lastTime).coerceAtLeast(1) / 1_000_000_000.0
            lastBytes = bytes
            lastTime = now
            callback(WifiDropProgress(bytes, total, delta / seconds))
        }
    }

    private companion object {
        const val CHUNK_RETRIES = 3
        val downloadPublishLock = Any()
    }
}
