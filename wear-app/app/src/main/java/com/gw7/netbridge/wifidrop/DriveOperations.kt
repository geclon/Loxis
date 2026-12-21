package com.gw7.netbridge.wifidrop

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.zip.ZipException

internal class DriveFailure(val status: Int, message: String) : RuntimeException(message)

internal fun JSONObject.string(key: String) = get(key) as? String ?: throw DriveFailure(400, "bad_request")

internal class DriveOperations(
    externalRoot: File,
    receivedDir: File,
    private val context: Context? = null
) {
    companion object {
        // The local UI, BLE tunnel and Wi-Fi server can operate on the same files.
        val lock = Any()
        private const val RECEIVED = "@loxisdrop"
    }

    private val external = externalRoot.canonicalFile
    private val received = receivedDir.canonicalFile
    private val sync = WatchMediaSync(context, external)
    private val trash = DriveTrash(external, received, sync)
    private val browser = DriveBrowser(context, external, received, ::resolve)

    private fun isReceived(path: String) = path == RECEIVED || path.startsWith("$RECEIVED/")
    private fun child(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"

    fun resolve(path: String): File {
        require('\u0000' !in path && '\\' !in path &&
            (path.isEmpty() || path.split('/').none { it.isEmpty() || it == "." || it == ".." }))
        if (path == "@media" || path.startsWith("@media/") || path == "$RECEIVED/ms" ||
            path.startsWith("$RECEIVED/ms/") || path.split('/').any { it.startsWith(".loxisdrop-", true) }
        ) throw DriveFailure(403, "forbidden")
        val root = if (isReceived(path)) received else external
        val relative = if (isReceived(path)) path.removePrefix(RECEIVED).removePrefix("/") else path
        if (relative.isEmpty()) return root
        val file = File(root, relative)
        if (!file.toPath().startsWith(root.toPath()) || file.canonicalFile != file) throw DriveFailure(403, "forbidden")
        var segment = file
        while (segment != root) {
            if (Files.isSymbolicLink(segment.toPath())) throw DriveFailure(403, "forbidden")
            segment = checkNotNull(segment.parentFile)
        }
        return file
    }

    private fun source(path: String): File {
        if (path.isEmpty() || path == RECEIVED) throw DriveFailure(403, "forbidden")
        return resolve(path).also { if (!it.exists()) throw DriveFailure(404, "not_found") }
    }

    fun execute(operation: String, body: JSONObject): JSONObject = synchronized(lock) {
        try {
            if (!received.isDirectory && !received.mkdirs() && !received.isDirectory) throw DriveFailure(500, "storage_error")
            when (operation) {
                "list" -> browser.list(body.string("path"))
                "search" -> browser.search(body.string("q"))
                "info" -> browser.info(body.string("path"))
                "zip-list" -> DriveArchive.list(source(body.string("path")))
                "trash-list" -> trash.list()
                "trash" -> body.string("path").let { trash.put(it, source(it)) }
                "purge" -> trash.purge(body.string("id"))
                "restore" -> {
                    val record = trash.record(body.string("id"))
                    val path = record.string("path")
                    publish(body, path.substringBeforeLast('/', ""), record.string("name"), record.getBoolean("isDirectory")) {
                        trash.restore(record, it)
                    }
                }
                "mkdir", "create" -> publish(body, body.string("path"), body.string("name"), operation == "mkdir") {
                    if (operation == "mkdir") Files.createDirectory(it.toPath())
                    else {
                        val text = if (body.has("content")) body.string("content") else ""
                        stageDriveItem(it) { file -> Files.write(file.toPath(), text.encodeToByteArray(), CREATE_NEW) }
                    }
                }
                "copy", "move", "rename", "extract" -> transfer(operation, body)
                "zip" -> {
                    val paths = body.getJSONArray("paths")
                    require(paths.length() in 1..2048)
                    val files = (0 until paths.length()).map { source(paths.get(it) as? String
                        ?: throw DriveFailure(400, "bad_request")) }
                    val name = body.string("name")
                    require(name.endsWith(".zip", true) && name.length > 4)
                    publish(body, body.string("destinationDir"), name, false, files) { DriveArchive.create(files, it) }
                }
                else -> throw DriveFailure(400, "bad_request")
            }
        } catch (_: FileAlreadyExistsException) {
            throw DriveFailure(409, "conflict")
        } catch (_: DriveArchive.TooLarge) {
            throw DriveFailure(413, "archive_too_large")
        } catch (_: ZipException) {
            throw DriveFailure(400, "invalid_zip")
        } catch (_: EOFException) {
            throw DriveFailure(400, "invalid_zip")
        }
    }

    private fun transfer(operation: String, body: JSONObject): JSONObject {
        val path = body.string("path")
        val from = source(path)
        val destination = if (operation == "rename") path.substringBeforeLast('/', "") else body.string("destinationDir")
        val name = when (operation) {
            "rename" -> body.string("newName")
            "extract" -> {
                if (!from.isFile || !from.extension.equals("zip", true)) throw DriveFailure(400, "invalid_zip")
                from.nameWithoutExtension
            }
            else -> from.name
        }
        val moving = operation == "move" || operation == "rename"
        return publish(body, destination, name, from.isDirectory || operation == "extract", listOf(from),
            if (moving) from else null) { target ->
            when (operation) {
                "extract" -> {
                    val selected = if (!body.has("entries")) null else body.getJSONArray("entries").let { array ->
                        require(array.length() in 1..2048)
                        (0 until array.length()).map { array.get(it) as? String ?: throw DriveFailure(400, "bad_request") }.toSet()
                    }
                    DriveArchive.extract(from, target, selected)
                }
                "copy" -> moveDriveItem(from, target, crossRoot = false, copyOnly = true)
                else -> moveDriveItem(from, target, isReceived(path) != isReceived(destination))
            }
        }
    }

    private fun publish(
        body: JSONObject,
        destination: String,
        name: String,
        directory: Boolean,
        inputs: List<File> = emptyList(),
        movedFrom: File? = null,
        write: (File) -> Unit
    ): JSONObject {
        if (name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name ||
            '\u0000' in name || name.encodeToByteArray().size > 255) throw DriveFailure(400, "invalid_name")
        val parent = resolve(destination)
        if (!parent.isDirectory) throw DriveFailure(404, "not_found")
        if (inputs.any { parent.toPath().startsWith(it.toPath()) }) throw DriveFailure(400, "invalid_move")
        val policy = if (body.has("conflict")) body.string("conflict") else "fail"
        require(policy in setOf("fail", "replace", "skip", "keepBoth"))
        val names = parent.list().orEmpty().associateBy { it.lowercase() }
        var candidate = name
        val existing = names[name.lowercase()]
        if (existing != null && policy == "keepBoth") {
            val dot = name.lastIndexOf('.').takeIf { !directory && it > 0 } ?: name.length
            var number = 2
            do {
                candidate = name.take(dot) + " ($number)" + name.drop(dot)
                number++
            } while (candidate.lowercase() in names)
        }
        val path = child(destination, candidate)
        val target = resolve(path)
        if (target != File(parent, candidate)) throw DriveFailure(403, "forbidden")
        val result = JSONObject().put("path", path).put("name", candidate)
        var saved: JSONObject? = null
        if (existing != null && policy != "keepBoth") {
            if (policy == "skip") return result.put("skipped", true)
            if (policy != "replace" || existing != name) throw DriveFailure(409, "conflict")
            if (inputs.any { it.toPath().startsWith(target.toPath()) }) throw DriveFailure(400, "invalid_move")
            saved = trash.put(path, target)
        }
        try {
            write(target)
        } catch (failure: Exception) {
            if (saved != null && Files.notExists(target.toPath(), NOFOLLOW_LINKS)) {
                // If a concurrent writer blocks rollback the original remains recoverable in Trash.
                trash.restore(saved, target)
                sync.created(target)
            }
            throw failure
        }
        if (movedFrom != null) sync.moved(movedFrom, target) else sync.created(target)
        return result
    }
}
