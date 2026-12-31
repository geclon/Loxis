package com.gw7.netbridge.wifidrop

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.TreeMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class WifiDropClientTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = "test-transfer"
    private val token = "test-token"
    private val chunkSize = DEFAULT_CHUNK_SIZE.toLong()
    private val sample = ByteArray(2 * DEFAULT_CHUNK_SIZE + 88 * 1024) { (it xor (it ushr 8)).toByte() }

    @Test
    fun registersWatchFilePeerThroughPairedPhoneEndpoint() {
        val client = WifiDropClient(object : WifiDropHttpTransport {
            override fun execute(request: HttpRequest): HttpResponse {
                checkRequest(request, "POST", "/watch/register")
                val body = JSONObject(request.body!!.decodeToString())
                assertEquals("Galaxy Watch", body.getString("deviceName"))
                assertEquals("192.168.1.10", body.getString("host"))
                assertEquals(18_098, body.getInt("port"))
                assertEquals("watch-token", body.getString("token"))
                assertTrue(body.getBoolean("hasAllFilesAccess"))
                return json(200, """{"status":"registered"}""")
            }
        })
        client.registerWatchPeer("http://127.0.0.1:8097", token, "Galaxy Watch", "192.168.1.10",
            18_098, "watch-token", true)
    }

    @Test
    fun sanitizesNamesAndPreservesExtensionWhenTruncatingOrResolvingCollisions() {
        val names = WifiDropFileSanitizer
        assertEquals("....etcpasswd", names.sanitizeFileName("../../etc/passwd"))
        assertEquals("dirnotes.txt", names.sanitizeFileName("dir\\notes\u0000.txt\n"))
        for (candidate in listOf("", ".", "..", "/\\", "\n ")) {
            assertEquals("file.bin", names.sanitizeFileName(candidate))
        }
        val directory = temp.newFolder()
        val long = names.sanitizeFileName("a".repeat(180) + ".txt")
        assertEquals(128, long.length)
        assertTrue(long.endsWith(".txt"))
        val multibyte = names.sanitizeFileName("файл📄".repeat(50) + ".txt")
        assertTrue(multibyte.encodeToByteArray().size <= 255)
        assertTrue(multibyte.endsWith(".txt"))
        File(directory, long).createNewFile()
        val unique = names.uniqueFile(directory, long)
        assertEquals(128, unique.name.length)
        assertTrue(unique.name.endsWith(" (1).txt"))
        unique.createNewFile()
        assertTrue(names.uniqueFile(directory, long).name.endsWith(" (2).txt"))
        assertThrows(IllegalArgumentException::class.java) { names.partFile(directory, "../escape") }
    }

    @Test
    fun pairingWithPinAndOneTapApproval() {
        val peerChunkSize = 262_144
        val requests = listOf<(HttpRequest) -> HttpResponse>(
            { req ->
                checkRequest(req, "GET", "/info", authenticated = false)
                json(200, JSONObject().put("protocol", "loxis-wifidrop-v1").put("deviceName", "iPhone")
                    .put("chunkSize", peerChunkSize).put("requiresPairing", true))
            },
            { req ->
                checkRequest(req, "POST", "/pair/request", authenticated = false)
                assertEquals("Watch", req.json().getString("deviceName"))
                assertEquals("0123", req.json().getString("pin"))
                json(200, """{"pairId":"pin","status":"approved","token":"test-token","deviceName":"iPhone"}""")
            },
            { req ->
                checkRequest(req, "POST", "/pair/request", authenticated = false)
                assertEquals("9876", req.json().getString("pin"))
                json(403, """{"error":"invalid_pin","remainingAttempts":2}""")
            },
            { req ->
                checkRequest(req, "POST", "/pair/request", authenticated = false)
                json(429, """{"error":"too_many_attempts","remainingAttempts":0}""")
            },
            { req ->
                checkRequest(req, "POST", "/pair/request", authenticated = false)
                assertFalse(req.json().has("pin"))
                json(202, """{"pairId":"tap","status":"pending"}""")
            },
            { req ->
                checkRequest(req, "GET", "/pair/tap", authenticated = false)
                json(200, """{"pairId":"tap","status":"pending"}""")
            },
            { req ->
                checkRequest(req, "GET", "/pair/tap", authenticated = false)
                json(200, """{"pairId":"tap","status":"approved","token":"test-token"}""")
            }
        )
        LoopbackServer(requests).use { server ->
            val client = WifiDropClient(HttpUrlConnectionTransport { null })
            val url = server.url
            assertEquals(WifiDropServerInfo(PROTOCOL_VERSION, "iPhone", peerChunkSize, true), client.fetchInfo(url))
            assertEquals(token, client.requestPairing(url, "Watch", "0123").token)
            val rejected = client.requestPairing(url, "Watch", "9876")
            assertEquals("invalid_pin", rejected.error)
            assertEquals(2, rejected.remainingAttempts)
            assertEquals(0, client.requestPairing(url, "Watch", "9876").remainingAttempts)
            val pending = client.requestPairing(url, "Watch")
            assertEquals("pending", pending.status)
            assertNull(pending.token)
            assertEquals("pending", client.pollPairing(url, pending.pairId!!).status)
            assertEquals(token, client.pollPairing(url, pending.pairId).token)
            server.verify()
        }
    }

    @Test
    fun freshMultiChunkDownloadUsesBinaryFramingAndPostsFullChecksum() = runBlocking {
        val fake = DownloadPeer(sample)
        val requests = List<(HttpRequest) -> HttpResponse>(5) { fake::execute }
        LoopbackServer(requests).use { server ->
            val progress = mutableListOf<WifiDropProgress>()
            val result = WifiDropClient(HttpUrlConnectionTransport { null }).downloadFileResumable(
                server.url, token, id, temp.newFolder(), temp.newFolder(), progress::add
            )
            assertEquals(listOf(0L, chunkSize, 2 * chunkSize), fake.offsets)
            assertEquals(listOf(0L, chunkSize, 2 * chunkSize, sample.size.toLong()), progress.map { it.bytesTransferred })
            assertEquals(1, fake.completions)
            assertTrue(result.verified)
            assertEquals(WifiDropCrypto.sha256Hex(sample), result.sha256)
            assertArrayEquals(sample, result.savedFile!!.readBytes())
            server.verify()
        }
    }

    @Test
    fun resumesMatchingPartAtItsLength() = runBlocking {
        val peer = DownloadPeer(sample)
        val staging = temp.newFolder()
        seedPartial(staging, WifiDropCrypto.sha256Hex(sample))
        val destination = temp.newFolder()
        val result = WifiDropClient(peer).downloadFileResumable(FAKE_URL, token, id, staging, destination)
        assertEquals(listOf(chunkSize, 2 * chunkSize), peer.offsets)
        assertArrayEquals(sample, result.savedFile!!.readBytes())
        assertFalse(WifiDropFileSanitizer.metaFile(staging, id).exists())
        assertFalse(WifiDropFileSanitizer.partFile(staging, id).exists())
    }

    @Test
    fun resetsMismatchedMetadataAndRetriesCorruptChunkAtSameOffset() = runBlocking {
        val peer = DownloadPeer(sample, corruptFirstChunk = true)
        val staging = temp.newFolder()
        seedPartial(staging, EMPTY_SHA256)
        val result = WifiDropClient(peer).downloadFileResumable(FAKE_URL, token, id, staging, temp.newFolder())
        assertEquals(listOf(0L, 0L, chunkSize, 2 * chunkSize), peer.offsets)
        assertArrayEquals(sample, result.savedFile!!.readBytes())
    }

    @Test
    fun fullFileHashMismatchRemovesUnusablePartialAndNeverCompletes() = runBlocking {
        val staging = temp.newFolder()
        val destination = temp.newFolder()
        val damaged = sample.copyOf().apply { this[0] = 42 }
        val peer = DownloadPeer(damaged, fileHash = WifiDropCrypto.sha256Hex(sample))
        try {
            WifiDropClient(peer).downloadFileResumable(FAKE_URL, token, id, staging, destination)
            fail("Download should reject a whole-file checksum mismatch")
        } catch (_: IOException) {
            assertArrayEquals(emptyArray<File>(), staging.listFiles())
            assertArrayEquals(emptyArray<File>(), destination.listFiles())
            assertEquals(0, peer.completions)
        }
    }

    @Test
    fun retriesLostCompletionWithoutSavingDuplicateFile() = runBlocking {
        val staging = temp.newFolder()
        val destination = temp.newFolder()
        val peer = DownloadPeer(sample, loseFirstCompletion = true)
        val client = WifiDropClient(peer)
        try {
            client.downloadFileResumable(FAKE_URL, token, id, staging, destination)
            fail("First completion should fail")
        } catch (_: IOException) {
            assertEquals(1, destination.listFiles()!!.size)
        }
        val result = client.downloadFileResumable(FAKE_URL, token, id, staging, destination)
        assertEquals(result.savedFile, destination.listFiles()!!.single())
        assertEquals(1, peer.acceptances)
        assertEquals(2, peer.completions)
        assertFalse(WifiDropFileSanitizer.metaFile(staging, id).exists())
    }

    @Test
    fun uploadPollsResyncs409AndRetries422ThroughRealHttpTransport() = runBlocking {
        val source = temp.newFile("upload.bin").apply { writeBytes(sample) }
        val size = sample.size.toLong()
        val digest = WifiDropCrypto.sha256Hex(sample)
        val midChunk = DEFAULT_CHUNK_SIZE + 128L
        val lastOffset = midChunk + DEFAULT_CHUNK_SIZE
        val requests = listOf<(HttpRequest) -> HttpResponse>(
            { req ->
                checkRequest(req, "POST", "/transfers/offer")
                assertEquals(id, req.json().getString("transferId"))
                assertEquals("upload.bin", req.json().getString("fileName"))
                assertEquals(size, req.json().getLong("totalSize"))
                assertEquals(digest, req.json().getString("sha256"))
                assertEquals("application/octet-stream", req.json().getString("mimeType"))
                assertEquals("Watch", req.json().getString("senderName"))
                status(202, "pending_approval", 0, size)
            },
            { req ->
                checkRequest(req, "GET", "/transfers/$id/status")
                status(200, "accepted", DEFAULT_CHUNK_SIZE.toLong(), size)
            },
            { req ->
                checkPut(req, sample, DEFAULT_CHUNK_SIZE.toLong(), DEFAULT_CHUNK_SIZE)
                ack(409, midChunk, size, error = "offset_mismatch")
            },
            { req ->
                checkPut(req, sample, midChunk, DEFAULT_CHUNK_SIZE)
                ack(422, midChunk, size, error = "chunk_checksum_mismatch")
            },
            { req ->
                checkPut(req, sample, midChunk, DEFAULT_CHUNK_SIZE)
                ack(200, lastOffset, size)
            },
            { req ->
                checkPut(req, sample, lastOffset, (size - lastOffset).toInt())
                ack(200, size, size, digest = digest)
            }
        )
        LoopbackServer(requests).use { server ->
            val updates = mutableListOf<WifiDropProgress>()
            val result = WifiDropClient(HttpUrlConnectionTransport { null }, pollIntervalMillis = 0)
                .uploadFileResumable(server.url, token, source, "application/octet-stream", "Watch", id,
                    onProgress = updates::add)
            assertTrue(result.verified)
            assertEquals(digest, result.sha256)
            assertEquals(listOf(DEFAULT_CHUNK_SIZE.toLong(), midChunk, lastOffset, size), updates.map { it.bytesTransferred })
            server.verify()
        }
    }

    @Test
    fun listsAndDeclinesOfferAndCompletesEmptyTransfersInBothDirections() = runBlocking {
        val empty = ByteArray(0)
        val downloadPeer = DownloadPeer(empty)
        val transport = object : WifiDropHttpTransport {
            override fun execute(request: HttpRequest): HttpResponse {
                return when {
                    request.url.endsWith("/offers") -> {
                        checkRequest(request, "GET", "/offers")
                        val offer = offerJson(empty).put("status", "pending_approval")
                            .put("mimeType", "text/plain").put("senderName", "iPhone").put("transferredBytes", 0)
                        HttpResponse(200, body = JSONArray().put(offer).toString().encodeToByteArray())
                    }
                    request.url.endsWith("/decline") -> {
                        checkRequest(request, "POST", "/offers/$id/decline")
                        json(200, JSONObject().put("transferId", id).put("status", "declined"))
                    }
                    request.url.endsWith("/transfers/offer") -> {
                        checkRequest(request, "POST", "/transfers/offer")
                        assertEquals(EMPTY_SHA256, request.json().getString("sha256"))
                        status(200, "accepted", 0, 0)
                    }
                    request.method == "PUT" -> {
                        checkPut(request, empty, 0, 0)
                        ack(200, 0, 0, digest = EMPTY_SHA256)
                    }
                    else -> downloadPeer.execute(request)
                }
            }
        }
        LoopbackServer(List(6) { transport::execute }).use { server ->
            val client = WifiDropClient(HttpUrlConnectionTransport { null })
            val offer = client.fetchOffers(server.url, token).single()
            assertEquals("phone_to_watch", offer.direction)
            assertEquals("text/plain", offer.mimeType)
            client.declineOffer(server.url, token, offer.transferId)
            val download = client.downloadFileResumable(server.url, token, id, temp.newFolder(), temp.newFolder())
            assertTrue(download.verified)
            assertTrue(download.savedFile!!.isFile)
            assertEquals(0L, download.savedFile.length())
            assertEquals(1, downloadPeer.completions)
            assertTrue(downloadPeer.offsets.isEmpty())
            val upload = client.uploadFileResumable(server.url, token, temp.newFile(), "text/plain", "Watch", id)
            assertTrue(upload.verified)
            assertEquals(EMPTY_SHA256, upload.sha256)
            server.verify()
        }
    }

    @Test
    fun rejectsWrongFinalUploadHash() = runBlocking {
        val source = temp.newFile().apply { writeText("payload") }
        val size = source.length()
        val transport = object : WifiDropHttpTransport {
            override fun execute(request: HttpRequest): HttpResponse = if (request.method == "PUT") {
                ack(200, size, size, digest = EMPTY_SHA256)
            } else {
                status(200, "accepted", 0, size)
            }
        }
        try {
            WifiDropClient(transport).uploadFileResumable(FAKE_URL, token, source, "text/plain", "Watch", id)
            fail("Upload should reject an incorrect verified digest")
        } catch (failure: IOException) {
            assertEquals("Upload file checksum verification failed", failure.message)
        }
    }

    private fun seedPartial(staging: File, hash: String) {
        WifiDropFileSanitizer.partFile(staging, id).writeBytes(sample.copyOf(DEFAULT_CHUNK_SIZE))
        WifiDropFileSanitizer.metaFile(staging, id).writeText(
            JSONObject().put("transferId", id).put("sha256", hash)
                .put("totalSize", sample.size).put("fileName", "download.bin").toString()
        )
    }

    private inner class DownloadPeer(
        private val bytes: ByteArray,
        private val corruptFirstChunk: Boolean = false,
        private val loseFirstCompletion: Boolean = false,
        private val fileHash: String = WifiDropCrypto.sha256Hex(bytes)
    ) : WifiDropHttpTransport {
        val offsets = mutableListOf<Long>()
        var completions = 0
        var acceptances = 0

        override fun execute(request: HttpRequest): HttpResponse {
            when {
                request.url.endsWith("/accept") -> {
                    checkRequest(request, "POST", "/offers/$id/accept")
                    acceptances++
                    return json(200, offerJson(bytes, fileHash))
                }
                request.url.endsWith("/complete") -> {
                    checkRequest(request, "POST", "/transfers/$id/complete")
                    assertEquals(fileHash, request.json().getString("verifiedSha256"))
                    assertEquals(bytes.size.toLong(), request.json().getLong("receivedBytes"))
                    assertEquals(2, request.json().length())
                    completions++
                    if (loseFirstCompletion && completions == 1) throw IOException("Simulated lost acknowledgement")
                    return json(200, """{"status":"completed","verified":true}""")
                }
                else -> {
                    val offset = request.url.substringAfter("offset=").substringBefore("&").toInt()
                    val count = request.url.substringAfter("length=").toInt()
                    checkRequest(request, "GET", "/transfers/$id/chunk?offset=$offset&length=$count")
                    assertEquals(minOf(DEFAULT_CHUNK_SIZE, bytes.size - offset), count)
                    offsets += offset.toLong()
                    val chunk = bytes.copyOfRange(offset, offset + count)
                    val next = offset + count
                    return HttpResponse(200, mapOf(
                        "Content-Type" to "application/octet-stream",
                        "x-transfer-offset" to offset.toString(),
                        "X-Transfer-Total-Size" to bytes.size.toString(),
                        "X-Transfer-Next-Offset" to next.toString(),
                        "X-Transfer-Complete" to (next == bytes.size).toString(),
                        "X-Transfer-File-Sha256" to fileHash,
                        "X-Transfer-Chunk-Sha256" to if (corruptFirstChunk && offsets.size == 1) EMPTY_SHA256
                            else WifiDropCrypto.sha256Hex(chunk)
                    ), chunk)
                }
            }
        }
    }

    private fun checkRequest(request: HttpRequest, method: String, path: String, authenticated: Boolean = true) {
        assertEquals(method, request.method)
        assertTrue(request.url.endsWith("/api/v1$path"))
        assertEquals(if (authenticated) "Bearer $token" else null, request.headers["authorization"])
    }

    private fun checkPut(request: HttpRequest, file: ByteArray, offset: Long, length: Int) {
        checkRequest(request, "PUT", "/transfers/$id/chunk")
        val body = file.copyOfRange(offset.toInt(), offset.toInt() + length)
        assertEquals("application/octet-stream", request.headers["content-type"])
        assertEquals(offset.toString(), request.headers["x-transfer-offset"])
        assertEquals(file.size.toString(), request.headers["x-transfer-total-size"])
        assertEquals(WifiDropCrypto.sha256Hex(file), request.headers["x-transfer-file-sha256"])
        assertEquals(WifiDropCrypto.sha256Hex(body), request.headers["x-transfer-chunk-sha256"])
        assertArrayEquals(body, request.body)
    }

    private fun offerJson(file: ByteArray, hash: String = WifiDropCrypto.sha256Hex(file)) = JSONObject()
        .put("transferId", id).put("status", "accepted").put("fileName", "download.bin")
        .put("totalSize", file.size).put("sha256", hash).put("chunkSize", DEFAULT_CHUNK_SIZE)

    private fun status(code: Int, state: String, offset: Long, size: Long) = json(code, JSONObject()
        .put("transferId", id).put("status", state).put("nextOffset", offset)
        .put("totalSize", size).put("isComplete", state == "completed"))

    private fun ack(code: Int, offset: Long, size: Long, error: String? = null, digest: String? = null) =
        json(code, JSONObject().put("nextOffset", offset).put("totalSize", size)
            .put("isComplete", digest != null).put("error", error).put("verifiedSha256", digest))

    private fun json(code: Int, body: JSONObject) = json(code, body.toString())
    private fun json(code: Int, body: String) =
        HttpResponse(code, mapOf("Content-Type" to "application/json"), body.encodeToByteArray())

    private fun HttpRequest.json() = JSONObject(body!!.decodeToString())

    private class LoopbackServer(handlers: List<(HttpRequest) -> HttpResponse>) : AutoCloseable {
        private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}"
        private val serve = FutureTask {
            for (handle in handlers) {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream().buffered()
                    val (method, path) = input.httpLine().split(' ')
                    val headers = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
                    while (true) {
                        val line = input.httpLine()
                        if (line.isEmpty()) break
                        headers[line.substringBefore(':')] = line.substringAfter(':').trim()
                    }
                    assertNull("Requests must use fixed-length framing", headers["Transfer-Encoding"])
                    val length = headers["Content-Length"]?.toInt()
                    if (method == "PUT" || method == "POST") assertNotNull(length)
                    val request = HttpRequest(method, url + path, headers, length?.let(input::readNBytes))
                    val response = handle(request)
                    val reason = when (response.statusCode) {
                        200 -> "OK"
                        202 -> "Accepted"
                        403 -> "Forbidden"
                        409 -> "Conflict"
                        422 -> "Unprocessable Entity"
                        429 -> "Too Many Requests"
                        else -> error("Unexpected response code")
                    }
                    val head = buildString {
                        append("HTTP/1.1 ${response.statusCode} $reason\r\n")
                        append("Content-Length: ${response.body.size}\r\nConnection: close\r\n")
                        response.headers.forEach { (name, value) -> append("$name: $value\r\n") }
                        append("\r\n")
                    }
                    val output = socket.getOutputStream()
                    output.write(head.encodeToByteArray())
                    output.write(response.body)
                    output.flush()
                }
            }
        }

        init {
            server.soTimeout = 5_000
            Thread(serve, "WifiDrop-loopback-test").apply { isDaemon = true }.start()
        }

        fun verify() {
            serve.get(5, TimeUnit.SECONDS)
        }

        override fun close() {
            server.close()
        }

        private fun BufferedInputStream.httpLine(): String = buildString {
            while (true) {
                val byte = read()
                if (byte == -1) throw IOException("Unexpected HTTP EOF")
                if (byte == '\n'.code) break
                if (byte != '\r'.code) append(byte.toChar())
            }
        }
    }

    private companion object {
        const val FAKE_URL = "http://fake.invalid"
    }
}
