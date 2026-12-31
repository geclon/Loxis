package com.gw7.netbridge.wifidrop

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.UUID

/** Private metadata names the original path. Keep the payload on its original volume for atomic renames. */
internal class DriveTrash(
    private val external: File,
    private val received: File,
    private val sync: WatchMediaSync
) {
    private fun directory(root: File): File {
        val dir = File(root, ".loxisdrop-trash")
        if (Files.isSymbolicLink(dir.toPath()) || dir.canonicalFile != dir) throw DriveFailure(403, "forbidden")
        return dir
    }

    private fun metadata(id: String): File {
        require(id.length == 36 && UUID.fromString(id).toString() == id)
        return File(directory(received), "$id.json")
    }

    private fun payload(record: JSONObject): File {
        val root = if (record.string("path").startsWith("@loxisdrop/")) received else external
        val file = File(directory(root), record.string("id"))
        if (Files.isSymbolicLink(file.toPath())) throw DriveFailure(403, "forbidden")
        return file
    }

    fun record(id: String): JSONObject {
        val file = metadata(id)
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) throw DriveFailure(404, "not_found")
        val item = JSONObject(file.readText())
        require(item.string("id") == id)
        if (!payload(item).exists()) throw DriveFailure(404, "not_found")
        return item
    }

    fun list(): JSONObject {
        val items = directory(received).list().orEmpty().filter { it.endsWith(".json") }
            .mapNotNull { runCatching { record(it.removeSuffix(".json")) }.getOrNull() }
            .sortedByDescending { it.getLong("deletedMs") }
        return JSONObject().put("items", JSONArray(items))
    }

    fun put(path: String, file: File): JSONObject {
        val id = UUID.randomUUID().toString()
        val item = driveInfo(file, path, strict = true).put("id", id).put("deletedMs", System.currentTimeMillis())
        val meta = metadata(id)
        val target = payload(item)
        Files.createDirectories(checkNotNull(meta.parentFile).toPath())
        val targetDir = checkNotNull(target.parentFile)
        Files.createDirectories(targetDir.toPath())
        val noMedia = File(targetDir, ".nomedia")
        if (!Files.exists(noMedia.toPath(), NOFOLLOW_LINKS)) Files.createFile(noMedia.toPath())
        Files.write(meta.toPath(), item.toString().encodeToByteArray(), CREATE_NEW)
        try {
            Files.move(file.toPath(), target.toPath())
        } catch (failure: Exception) {
            Files.deleteIfExists(meta.toPath())
            throw failure
        }
        sync.moved(file, target)
        return item
    }

    fun restore(item: JSONObject, target: File) {
        val file = payload(item)
        driveInfo(file, item.string("path"), strict = true)
        Files.move(file.toPath(), target.toPath())
        metadata(item.string("id")).delete()
    }

    fun purge(id: String): JSONObject {
        removeTree(payload(record(id)).toPath())
        metadata(id).delete()
        return JSONObject().put("deleted", true)
    }
}
