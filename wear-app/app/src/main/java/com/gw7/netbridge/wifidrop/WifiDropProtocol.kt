package com.gw7.netbridge.wifidrop

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

const val PROTOCOL_VERSION = "loxis-wifidrop-v1"
const val DEFAULT_CHUNK_SIZE = 2_097_152
const val MAX_CHUNK_SIZE = 4_194_304
const val MAX_FILE_SIZE = 536_870_912L
const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
const val WIFI_DROP_SERVICE_TYPE = "_loxisdrop._tcp."
const val WATCH_FS_SERVICE_TYPE = "_loxiswatch._tcp."
val WATCH_FS_DEFAULT_PORTS = listOf(8098, 18098)
val WIFI_DROP_DEFAULT_PORTS = listOf(8099, 18099)

data class WifiDropEndpoint(val deviceName: String, val host: String, val port: Int) {
    val baseUrl: String get() = "http://$host:$port"
}

data class WifiDropServerInfo(
    val protocol: String, val deviceName: String, val chunkSize: Int, val requiresPairing: Boolean
)

data class WifiDropPairResult(
    val pairId: String?, val status: String, val token: String? = null,
    val deviceName: String? = null, val error: String? = null, val remainingAttempts: Int? = null
)

data class WifiDropOffer(
    val transferId: String, val direction: String, val fileName: String, val totalSize: Long,
    val sha256: String, val mimeType: String, val senderName: String, val status: String,
    val transferredBytes: Long, val chunkSize: Int = DEFAULT_CHUNK_SIZE
)

data class WifiDropTransferStatusResponse(
    val transferId: String, val status: String, val nextOffset: Long, val totalSize: Long,
    val isComplete: Boolean, val savedFileName: String?
)

data class WifiDropChunkAck(
    val nextOffset: Long, val totalSize: Long, val isComplete: Boolean,
    val verifiedSha256: String?, val savedFileName: String?, val error: String?
)

data class WifiDropProgress(val bytesTransferred: Long, val totalSize: Long, val speedBytesPerSec: Double)

data class WifiDropResult(
    val transferId: String, val fileName: String, val totalSize: Long,
    val sha256: String, val verified: Boolean, val savedFile: File? = null
)

internal data class DownloadMetadata(
    val transferId: String, val sha256: String, val totalSize: Long, val fileName: String,
    val savedFileName: String? = null
)

object WifiDropCrypto {
    private val sha256Pattern = Regex("[a-fA-F0-9]{64}")
    private const val HEX = "0123456789abcdef"

    fun sha256Hex(file: File): String = sha256Hex(file) {}

    internal fun sha256Hex(file: File, checkActive: () -> Unit): String =
        file.inputStream().use { sha256Hex(it, checkActive) }

    internal fun sha256Hex(input: InputStream, checkActive: () -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65_536)
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count == -1) break
            digest.update(buffer, 0, count)
        }
        return digest.digest().toHex()
    }

    fun sha256Hex(bytes: ByteArray, length: Int = bytes.size): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes, 0, length)
        return digest.digest().toHex()
    }

    fun isValidSha256Hex(value: String): Boolean = sha256Pattern.matches(value)

    private fun ByteArray.toHex(): String = buildString(size * 2) {
        for (byte in this@toHex) {
            val value = byte.toInt() and 0xff
            append(HEX[value ushr 4])
            append(HEX[value and 0xf])
        }
    }
}

object WifiDropFileSanitizer {
    private const val MAX_NAME_LENGTH = 128
    private const val MAX_NAME_BYTES = 255
    private val transferIdPattern = Regex("[a-zA-Z0-9._-]{1,128}")

    fun sanitizeFileName(rawName: String): String {
        val name = rawName.filterNot { it == '/' || it == '\\' || it.isISOControl() }.trim()
        if (name.isEmpty() || name == "." || name == "..") return "file.bin"
        return truncateName(name)
    }

    fun uniqueFile(directory: File, fileName: String): File {
        val name = sanitizeFileName(fileName)
        var candidate = File(directory, name)
        var index = 1
        while (candidate.exists()) {
            candidate = File(directory, truncateName(name, " (${index++})"))
        }
        return candidate
    }

    private fun truncateName(name: String, suffix: String = ""): String {
        val dot = name.lastIndexOf('.').takeIf { it in 1 until name.lastIndex }
        val extension = dot?.let { name.substring(it) }.orEmpty()
        val keptExtension = extension.fit(MAX_NAME_LENGTH - suffix.length - 1, MAX_NAME_BYTES - suffix.length - 4)
        val stem = dot?.let { name.substring(0, it) } ?: name
        return stem.fit(
            MAX_NAME_LENGTH - suffix.length - keptExtension.length,
            MAX_NAME_BYTES - suffix.length - keptExtension.encodeToByteArray().size
        ) + suffix + keptExtension
    }

    private fun String.fit(chars: Int, bytes: Int): String {
        var prefix = take(chars)
        while (prefix.lastOrNull()?.isHighSurrogate() == true || prefix.encodeToByteArray().size > bytes) {
            prefix = prefix.dropLast(1)
        }
        return prefix
    }

    fun partFile(stagingDir: File, transferId: String) = File(stagingDir, "${checkedId(transferId)}.part")

    fun metaFile(stagingDir: File, transferId: String) = File(stagingDir, "${checkedId(transferId)}.meta")

    private fun checkedId(transferId: String): String {
        require(transferIdPattern.matches(transferId) && transferId != "." && transferId != "..") {
            "Invalid transfer ID"
        }
        return transferId
    }
}

object WifiDropJson {
    fun info(json: JSONObject) = WifiDropServerInfo(
        json.getString("protocol"), json.getString("deviceName"),
        json.getInt("chunkSize"), json.getBoolean("requiresPairing")
    )

    fun pairRequest(deviceName: String, pin: String?): JSONObject =
        JSONObject().put("deviceName", deviceName).put("pin", pin)

    fun pairResult(json: JSONObject): WifiDropPairResult {
        val error = json.optionalString("error")
        return WifiDropPairResult(
            json.optionalString("pairId"), error ?: json.getString("status"),
            json.optionalString("token"), json.optionalString("deviceName"), error,
            if (json.isNull("remainingAttempts")) null else json.getInt("remainingAttempts")
        )
    }

    fun offers(json: JSONArray): List<WifiDropOffer> =
        List(json.length()) { offer(json.getJSONObject(it)) }

    fun offer(json: JSONObject) = WifiDropOffer(
        json.getString("transferId"), json.optString("direction", "phone_to_watch"),
        json.getString("fileName"), json.getLong("totalSize"), json.getString("sha256"),
        json.optString("mimeType", "application/octet-stream"), json.optString("senderName"),
        json.getString("status"), json.optLong("transferredBytes"), json.optInt("chunkSize", DEFAULT_CHUNK_SIZE)
    )

    fun uploadOffer(id: String, name: String, size: Long, sha256: String, mimeType: String, sender: String) =
        JSONObject().put("transferId", id).put("fileName", name).put("totalSize", size)
            .put("sha256", sha256).put("mimeType", mimeType).put("senderName", sender)

    fun status(json: JSONObject) = WifiDropTransferStatusResponse(
        json.getString("transferId"), json.getString("status"), json.getLong("nextOffset"),
        json.getLong("totalSize"), json.getBoolean("isComplete"), json.optionalString("savedFileName")
    )

    fun chunkAck(json: JSONObject) = WifiDropChunkAck(
        json.getLong("nextOffset"), json.getLong("totalSize"), json.getBoolean("isComplete"),
        json.optionalString("verifiedSha256"), json.optionalString("savedFileName"), json.optionalString("error")
    )

    fun completion(sha256: String, size: Long) =
        JSONObject().put("verifiedSha256", sha256).put("receivedBytes", size)

    internal fun metadata(value: DownloadMetadata) =
        JSONObject().put("transferId", value.transferId).put("sha256", value.sha256)
            .put("totalSize", value.totalSize).put("fileName", value.fileName)
            .put("savedFileName", value.savedFileName)

    internal fun metadata(json: JSONObject) = DownloadMetadata(
        json.getString("transferId"), json.getString("sha256"),
        json.getLong("totalSize"), json.getString("fileName"), json.optionalString("savedFileName")
    )

    private fun JSONObject.optionalString(key: String): String? = if (isNull(key)) null else getString(key)
}
