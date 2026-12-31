package com.gw7.netbridge.wifidrop

import android.content.Context
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest

/** Read-only storage inventory. Destructive actions are separate, explicit Drive operations. */
internal class DriveStorageAnalysis(
    private val context: Context?,
    private val externalRoot: File,
    private val receivedDir: File,
    private val allFiles: Boolean
) {
    private data class Entry(val file: File, val path: String, val size: Long, val modified: Long) {
        fun json() = JSONObject().put("path", path).put("name", file.name)
            .put("size", size).put("modifiedMs", modified).put("isDirectory", file.isDirectory)
    }

    private val entries = mutableListOf<Entry>()
    private val emptyDirs = mutableListOf<Entry>()
    private val totals = sortedMapOf<String, Long>()
    private var incomplete = false
    private var visited = 0

    fun report(duplicates: Boolean): JSONObject {
        if (allFiles) scan(externalRoot.canonicalFile, "", 0)
        if (receivedDir.isDirectory && (!allFiles || !receivedDir.canonicalFile.toPath()
                .startsWith(externalRoot.canonicalFile.toPath()))) {
            scan(receivedDir.canonicalFile, "@loxisdrop", 0)
        }
        val largest = entries.sortedByDescending { it.size }
        val installers = entries.filter { it.file.extension.lowercase() in setOf("apk", "zip") }
            .sortedBy { it.modified }
        val groups = if (duplicates) duplicatesByContent() else JSONArray()
        val captures = entries.filter { it.path.contains("screenshot", true) &&
            it.file.extension.lowercase() in setOf("png", "jpeg", "jpg", "webp") }
        val recordings = entries.filter { (it.path.contains("record", true) || it.path.contains("voice", true)) &&
            it.file.extension.lowercase() in setOf("aac", "wav", "m4a", "mp3", "ogg", "flac", "opus", "amr", "3gp") }
        return JSONObject().put("totals", JSONObject(totals))
            .put("screenshots", rows(captures.sortedByDescending { it.modified }))
            .put("recordings", rows(recordings.sortedByDescending { it.modified }))
            .put("largest", rows(largest)).put("emptyFolders", rows(emptyDirs))
            .put("archives", rows(installers)).put("duplicates", groups)
            .put("files", entries.size).put("partial", incomplete || !allFiles)
            .put("freeBytes", externalRoot.usableSpace).put("totalBytes", externalRoot.totalSpace)
    }

    private fun rows(items: List<Entry>) = JSONArray(items.take(60).map { it.json() })

    private fun scan(dir: File, prefix: String, depth: Int) {
        if (depth > 48 || visited >= MAX_ITEMS) {
            incomplete = true
            return
        }
        val children = dir.listFiles()
        if (children == null) {
            incomplete = true
            return
        }
        if (children.isEmpty() && depth > 0) emptyDirs.add(Entry(dir, prefix, 0, dir.lastModified()))
        for (child in children) {
            if (Thread.currentThread().isInterrupted) throw IOException("Scan cancelled")
            if (++visited > MAX_ITEMS) {
                incomplete = true
                return
            }
            if (child.name.startsWith(".loxis") || Files.isSymbolicLink(child.toPath())) continue
            val path = if (prefix.isEmpty()) child.name else prefix + "/" + child.name
            if (path == "Android/data" || path == "Android/obb" || path.length > 512) {
                incomplete = true
                continue
            }
            if (child.isDirectory) {
                scan(child, path, depth + 1)
            } else if (Files.isRegularFile(child.toPath(), NOFOLLOW_LINKS)) {
                val size = child.length()
                entries.add(Entry(child, path, size, child.lastModified()))
                val category = when (child.extension.lowercase()) {
                    "jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp" -> "photos"
                    "mkv", "webm", "mp4", "mov", "3gp", "m4v" -> "video"
                    "aac", "wav", "m4a", "mp3", "ogg", "flac", "opus" -> "audio"
                    "apk", "zip", "rar", "7z", "tar", "gz" -> "archives"
                    "pdf", "doc", "docx", "xls", "xlsx", "json", "csv", "txt", "md" -> "documents"
                    else -> "other"
                }
                totals[category] = totals.getOrDefault(category, 0L) + size
            }
        }
    }

    private fun duplicatesByContent(): JSONArray {
        val result = JSONArray()
        var budget = 512L * 1024 * 1024
        val candidates = entries.filter { it.size > 0 }.groupBy { it.size }
        for (sameSize in candidates.values.filter { it.size > 1 }) {
            val groups = mutableMapOf<List<Byte>, MutableList<Entry>>()
            for (entry in sameSize) {
                if (entry.size > budget) {
                    incomplete = true
                    continue
                }
                budget -= entry.size
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    Files.newInputStream(entry.file.toPath(), NOFOLLOW_LINKS).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw IOException("Scan cancelled")
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                    }
                    if (entry.size == entry.file.length() && entry.modified == entry.file.lastModified()) {
                        groups.getOrPut(digest.digest().toList()) { mutableListOf() }.add(entry)
                    }
                } catch (failure: IOException) {
                    if (Thread.currentThread().isInterrupted) throw failure
                    incomplete = true
                }
            }
            for (group in groups.values.filter { it.size > 1 }) {
                if (result.length() >= 20) {
                    incomplete = true
                    return result
                }
                result.put(rows(group.take(8)))
                if (group.size > 8) incomplete = true
            }
        }
        return result
    }

    fun reconcileGallery(): JSONObject {
        val app = checkNotNull(context)
        if (!allFiles) throw SecurityException("All files access required")
        val root = externalRoot.canonicalFile.toPath()
        val missing = mutableListOf<File>()
        val uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME)
        val cursor = app.contentResolver.query(uri, columns, null, null, null)
            ?: throw IOException("Gallery unavailable")
        cursor.use {
            while (it.moveToNext()) {
                val relative = it.getString(0) ?: continue
                val name = it.getString(1) ?: continue
                if (name.isBlank() || '/' in name || relative.startsWith("Android/")) continue
                val file = root.resolve(relative).resolve(name)
                if (!file.startsWith(root) || file.normalize() != file || file.toFile().canonicalFile.toPath() != file) continue
                val parent = file.parent ?: continue
                if (Files.isReadable(parent) && Files.notExists(file, NOFOLLOW_LINKS)) missing.add(file.toFile())
            }
        }
        val media = WatchMediaSync(app, externalRoot)
        missing.chunked(128).forEach { media.removed(it) }
        return JSONObject().put("scanned", missing.size)
    }

    private companion object { const val MAX_ITEMS = 30_000 }
}
