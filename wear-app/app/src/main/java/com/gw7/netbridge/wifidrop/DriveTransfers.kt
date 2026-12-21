package com.gw7.netbridge.wifidrop

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.FileVisitResult
import java.nio.file.FileVisitResult.CONTINUE
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal fun checkRunning() {
    if (Thread.currentThread().isInterrupted) throw IOException("Server stopped")
}

// Never follow a link while cleaning up an interrupted transfer.
internal fun removeTree(root: Path) {
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes) = CONTINUE.also { Files.delete(file) }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
            if (exc != null) throw exc
            Files.delete(dir)
            return CONTINUE
        }
    })
}

internal fun stageDriveItem(target: File, write: (File) -> Unit) {
    val stage = Files.createTempDirectory(target.toPath().parent, ".loxisdrop-")
    try {
        val item = stage.resolve("item")
        write(item.toFile())
        Files.move(item, target.toPath())
    } finally {
        removeTree(stage)
    }
}

internal fun moveDriveItem(source: File, target: File, crossRoot: Boolean, copyOnly: Boolean = false) {
    val from = source.toPath()
    val to = target.toPath()
    // Private app storage and shared storage may be different filesystems.
    // Copy there first, then publish by renaming within each parent directory.
    val stage = if (crossRoot || copyOnly) Files.createTempDirectory(to.parent, ".loxisdrop-") else null
    val copy = stage?.resolve("item")
    try {
        Files.walkFileTree(from, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes) = CONTINUE.also {
                checkRunning()
                if (dir.fileName.toString().startsWith(".loxisdrop-", true)) throw SecurityException()
                if (copy != null) Files.createDirectory(copy.resolve(from.relativize(dir)))
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes) = CONTINUE.also {
                checkRunning()
                if (!attrs.isRegularFile || file.fileName.toString().startsWith(".loxisdrop-", true)) throw SecurityException()
                if (copy != null) {
                    Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                        Files.copy(input, copy.resolve(from.relativize(file)))
                    }
                    val current = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (current.size() != attrs.size() || current.lastModifiedTime() != attrs.lastModifiedTime()) {
                        throw IOException("Source changed")
                    }
                }
            }
        })
        if (copy == null) {
            Files.move(from, to)
            return
        }
        if (copyOnly) {
            Files.move(copy, to)
            return
        }
        val backup = Files.createTempDirectory(from.parent, ".loxisdrop-")
        val original = backup.resolve("item")
        try {
            Files.move(from, original)
            try {
                Files.move(copy, to)
            } catch (failure: Exception) {
                Files.move(original, from)
                throw failure
            }
            removeTree(original)
        } finally {
            // Preserve the original if rollback was blocked by another writer.
            if (Files.notExists(original, NOFOLLOW_LINKS)) Files.delete(backup)
        }
    } finally {
        if (stage != null) removeTree(stage)
    }
}

internal object DriveArchive {
    private const val MAX_ENTRIES = 2048
    private const val MAX_BYTES = 128L * 1024 * 1024
    private const val MAX_DEPTH = 32
    class TooLarge : IOException()

    // ZipFile reads the central directory into memory before size() can be checked.
    // Bound that allocation on the watch, including archives with oversized comments.
    private fun checkDirectorySize(source: File) {
        val endRecordSize = 22
        val tail = RandomAccessFile(source, "r").use { file ->
            if (file.length() > MAX_BYTES) throw TooLarge()
            val bytes = ByteArray(minOf(file.length().toInt(), endRecordSize + 65535))
            file.seek(file.length() - bytes.size)
            file.readFully(bytes)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        }
        for (offset in tail.limit() - endRecordSize downTo 0) {
            if (tail.getInt(offset) != 0x06054b50) continue
            val commentLength = tail.getShort(offset + 20).toInt() and 0xffff
            if (offset + endRecordSize + commentLength != tail.limit()) continue
            val entries = tail.getShort(offset + 10).toInt() and 0xffff
            val directorySize = tail.getInt(offset + 12)
            if (entries > MAX_ENTRIES || directorySize !in 0..(4 * 1024 * 1024)) throw TooLarge()
            return
        }
        throw ZipException("Missing end of central directory")
    }

    private fun validate(name: String, seen: MutableSet<String>): List<String> {
        val parts = name.split('/')
        if (parts.size > MAX_DEPTH || name.length > 1024 || seen.size >= MAX_ENTRIES) throw TooLarge()
        if ('\\' in name || ':' in name || '\u0000' in name || !seen.add(name) ||
            parts.any { it.isBlank() || it == "." || it == ".." || it.startsWith(".loxisdrop-", true) }
        ) throw ZipException("Invalid entry")
        return parts
    }

    fun list(source: File): JSONObject {
        if (!source.isFile) throw ZipException("Not a file")
        checkDirectorySize(source)
        val items = JSONArray()
        val seen = mutableSetOf<String>()
        ZipFile(source).use { zip ->
            if (zip.size() > MAX_ENTRIES) throw TooLarge()
            for (entry in zip.entries()) {
                checkRunning()
                val name = entry.name.removeSuffix("/")
                validate(name, seen)
                items.put(JSONObject().put("name", name).put("size", entry.size).put("isDirectory", entry.isDirectory))
            }
        }
        return JSONObject().put("items", items)
    }

    fun create(sources: List<File>, target: File) = stageDriveItem(target) { stage ->
        val seen = mutableSetOf<String>()
        var remaining = MAX_BYTES
        val buffer = ByteArray(32 * 1024)
        ZipOutputStream(Files.newOutputStream(stage.toPath(), CREATE_NEW).buffered()).use { zip ->
            for (source in sources) {
                val parent = source.toPath().parent
                Files.walkFileTree(source.toPath(), object : SimpleFileVisitor<Path>() {
                    private fun entry(path: Path, directory: Boolean) {
                        checkRunning()
                        val name = parent.relativize(path).toFile().invariantSeparatorsPath
                        validate(name, seen)
                        zip.putNextEntry(ZipEntry(if (directory) "$name/" else name))
                        if (!directory) Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                            while (true) {
                                checkRunning()
                                val count = input.read(buffer)
                                if (count == -1) break
                                remaining -= count
                                if (remaining < 0) throw TooLarge()
                                zip.write(buffer, 0, count)
                            }
                        }
                        zip.closeEntry()
                    }

                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes) = CONTINUE.also {
                        entry(dir, true)
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes) = CONTINUE.also {
                        if (!attrs.isRegularFile) throw SecurityException()
                        entry(file, false)
                    }
                })
            }
        }
        checkDirectorySize(stage)
    }

    fun extract(source: File, target: File, selected: Set<String>? = null) {
        checkDirectorySize(source)
        val stage = Files.createTempDirectory(target.toPath().parent, ".loxisdrop-")
        try {
            ZipFile(source).use { zip ->
                if (zip.size() > MAX_ENTRIES) throw TooLarge()
                val buffer = ByteArray(32 * 1024)
                val seen = mutableSetOf<String>()
                val missing = selected?.toMutableSet()
                var remaining = MAX_BYTES
                for (entry in zip.entries()) {
                    checkRunning()
                    val name = entry.name.removeSuffix("/")
                    val parts = validate(name, seen)
                    if (selected != null) {
                        missing?.remove(name)
                        if (name !in selected && selected.none { name.startsWith("$it/") }) continue
                    }
                    if (entry.size > remaining) throw TooLarge()
                    var directory = stage
                    for (part in parts.dropLast(if (entry.isDirectory) 0 else 1)) {
                        directory = directory.resolve(part)
                        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) Files.createDirectory(directory)
                    }
                    if (entry.isDirectory) continue
                    val crc = CRC32()
                    var size = 0L
                    // Even entries marked as Unix symlinks only produce ordinary files.
                    Files.newOutputStream(directory.resolve(parts.last()), CREATE_NEW).use { output ->
                        zip.getInputStream(entry).use { input ->
                            while (true) {
                                checkRunning()
                                val count = input.read(buffer)
                                if (count == -1) break
                                remaining -= count
                                if (remaining < 0) throw TooLarge()
                                size += count
                                crc.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    if (size != entry.size || crc.value != entry.crc) throw ZipException("Corrupt entry")
                }
                if (!missing.isNullOrEmpty()) throw DriveFailure(404, "not_found")
            }
            Files.move(stage, target.toPath())
        } finally {
            if (Files.exists(stage, NOFOLLOW_LINKS)) removeTree(stage)
        }
    }
}
