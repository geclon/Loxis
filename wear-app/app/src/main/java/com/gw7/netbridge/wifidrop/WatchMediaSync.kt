package com.gw7.netbridge.wifidrop

import android.content.Context
import android.media.MediaScannerConnection
import android.util.Log
import java.io.File
import java.nio.file.Files

/** Reconcile public filesystem changes only. Owned content URIs already go through MediaStore. */
internal class WatchMediaSync(
    externalRoot: File,
    private val scan: (Array<String>) -> Unit
) {
    constructor(context: Context?, externalRoot: File) : this(externalRoot, { paths ->
        if (context != null) MediaScannerConnection.scanFile(context, paths, null, null)
    })

    private val root = externalRoot.canonicalFile.toPath()

    // Let MediaProvider check current existence, including files recreated since the delete.
    // An explicit resolver.delete could also unlink a replacement file.
    fun removed(file: File) = removed(listOf(file))

    fun removed(files: List<File>) = reconcile { submit(files) }

    fun moved(source: File, target: File) = changedTree(target, source)

    fun created(file: File) = changedTree(file, null)

    private fun changedTree(target: File, source: File?) = reconcile {
        // The old directory no longer exists. Reconstruct its precise child paths from the new tree.
        Files.walk(target.toPath()).use { paths ->
            paths.iterator().asSequence()
                .filter { Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                .flatMap { path ->
                    val file = path.toFile()
                    if (source == null) listOf(file)
                    else if (file == target) listOf(source, file)
                    else listOf(source.resolve(file.relativeTo(target)), file)
                }
                .chunked(128)
                .forEach(::submit)
        }
    }

    private fun submit(files: List<File>) {
        val paths = files.filter { file ->
            val path = file.toPath()
            path != root && path.startsWith(root) && file.canonicalFile == file &&
                root.relativize(path).none { it.toString().startsWith(".loxisdrop-", true) }
        }.map { it.path }
        if (paths.isNotEmpty()) scan(paths.toTypedArray())
    }

    private inline fun reconcile(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            // The filesystem operation has already succeeded.
            Log.w("WatchMediaSync", "Could not request media scan", failure)
        }
    }
}
