package com.gw7.netbridge.wifidrop

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitResult.CONTINUE
import java.nio.file.FileVisitResult.SKIP_SUBTREE
import java.nio.file.FileVisitResult.TERMINATE
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal fun driveInfo(file: File, path: String, strict: Boolean): JSONObject {
    var bytes = 0L
    var files = 0L
    var directories = 0L
    var partial = false
    val start = file.toPath()
    Files.walkFileTree(start, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkRunning()
            if (dir != start) {
                if (dir.fileName.toString().startsWith(".loxisdrop-", true)) {
                    if (strict) throw DriveFailure(403, "forbidden")
                    return SKIP_SUBTREE
                }
                directories++
            }
            return CONTINUE
        }

        override fun visitFile(item: Path, attrs: BasicFileAttributes): FileVisitResult {
            checkRunning()
            if (!attrs.isRegularFile || item.fileName.toString().startsWith(".loxisdrop-", true)) {
                if (strict) throw DriveFailure(403, "forbidden")
            } else {
                files++
                bytes += attrs.size()
            }
            return CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
            if (strict || file == start) throw exc
            partial = true
            return CONTINUE
        }
    })
    return JSONObject().put("size", bytes).put("fileCount", files).put("directoryCount", directories)
        .put("modifiedMs", file.lastModified()).put("name", file.name).put("path", path)
        .put("isDirectory", file.isDirectory).put("partial", partial)
}

internal class DriveBrowser(
    private val context: Context?,
    private val external: File,
    private val received: File,
    private val resolve: (String) -> File
) {
    fun info(path: String): JSONObject {
        val file = resolve(path)
        if (!file.exists()) throw DriveFailure(404, "not_found")
        return driveInfo(file, path, strict = false)
    }

    private fun item(file: File, path: String): JSONObject {
        val mime = if (file.isDirectory) "inode/directory" else wifiDropMimeType(file, context)
        return JSONObject().put("name", file.name).put("path", path).put("isDirectory", file.isDirectory)
            .put("size", if (file.isDirectory) 0L else file.length()).put("modifiedMs", file.lastModified())
            .put("mimeType", mime).put("hasThumbnail", mime.startsWith("image/") || mime.startsWith("video/"))
    }

    fun list(path: String): JSONObject {
        val dir = resolve(path)
        if (!dir.isDirectory) throw DriveFailure(404, "not_found")
        val items = dir.listFiles().orEmpty().sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            .mapNotNull { file ->
                val child = if (path.isEmpty()) file.name else "$path/" + file.name
                if (runCatching { resolve(child) == file }.getOrDefault(false)) item(file, child) else null
            }
        return JSONObject().put("items", JSONArray(items))
    }

    fun search(query: String): JSONObject {
        require(query.isNotBlank())
        val items = JSONArray()
        var truncated = false
        var partial = false
        for ((root, prefix) in listOf(received.toPath() to "@loxisdrop/", external.toPath() to "")) {
            if (truncated) break
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                private fun inspect(file: Path): FileVisitResult {
                    checkRunning()
                    val name = file.fileName.toString()
                    if (name.startsWith(".loxisdrop-", true)) return SKIP_SUBTREE
                    if (file.parent == root && (prefix.isEmpty() && name in setOf("@media", "@loxisdrop") ||
                            prefix.isNotEmpty() && name == "ms")) return SKIP_SUBTREE
                    if (name.contains(query, ignoreCase = true)) {
                        val path = prefix + root.relativize(file).toFile().invariantSeparatorsPath
                        if (runCatching { resolve(path) == file.toFile() }.getOrDefault(false)) {
                            if (items.length() >= 500) {
                                truncated = true
                                return TERMINATE
                            }
                            items.put(item(file.toFile(), path))
                        }
                    }
                    return CONTINUE
                }

                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes) =
                    if (dir == root) CONTINUE else inspect(dir)

                override fun visitFile(file: Path, attrs: BasicFileAttributes) =
                    if (attrs.isRegularFile) inspect(file) else CONTINUE

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    partial = true
                    return CONTINUE
                }
            })
        }
        return JSONObject().put("items", items).put("truncated", truncated).put("partial", partial)
    }
}
