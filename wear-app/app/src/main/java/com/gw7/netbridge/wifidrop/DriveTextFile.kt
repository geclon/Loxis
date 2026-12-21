package com.gw7.netbridge.wifidrop

import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale

internal object DriveTextFile {
    const val LIMIT = 128 * 1024
    private val textExtensions = setOf("txt", "md", "csv", "tsv", "json", "xml", "html", "css", "js",
        "yaml", "yml", "ini", "conf", "cfg", "log", "srt", "vtt", "svg", "toml", "rtf")
    enum class Result { SAVED, CONFLICT, INVALID, TOO_LARGE }

    fun supports(name: String, mime: String) =
        mime.startsWith("text/", ignoreCase = true) || name.substringAfterLast('.', "").lowercase(Locale.ROOT) in textExtensions

    private fun isText(data: ByteArray) =
        0.toByte() !in data && Charsets.UTF_8.newDecoder().runCatching {
            decode(ByteBuffer.wrap(data))
        }.isSuccess

    // The server serializes mutations. Recheck the original just before the atomic rename.
    fun replace(file: File, expected: String, incoming: String, data: ByteArray): Result {
        if (data.size > LIMIT || file.length() > LIMIT) return Result.TOO_LARGE
        if (!isText(data) || WifiDropCrypto.sha256Hex(data) != incoming) return Result.INVALID
        val staged = File.createTempFile(".loxisdrop-", ".tmp", checkNotNull(file.parentFile))
        try {
            staged.outputStream().use { out ->
                out.write(data)
                out.fd.sync()
            }
            if (Files.isSymbolicLink(file.toPath()) || !file.isFile) return Result.CONFLICT
            val current = file.inputStream().use { it.readBytesBounded() }
            if (current.size > LIMIT) return Result.TOO_LARGE
            if (current.contentEquals(data)) return Result.SAVED
            if (WifiDropCrypto.sha256Hex(current) != expected) return Result.CONFLICT
            if (!isText(current)) return Result.INVALID
            Files.move(staged.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            return Result.SAVED
        } finally {
            staged.delete()
        }
    }

    private fun InputStream.readBytesBounded(): ByteArray {
        val bytes = ByteArray(LIMIT + 1)
        var used = 0
        while (used < bytes.size) {
            val count = read(bytes, used, bytes.size - used)
            if (count < 0) break
            used += count
        }
        return bytes.copyOf(used)
    }
}
