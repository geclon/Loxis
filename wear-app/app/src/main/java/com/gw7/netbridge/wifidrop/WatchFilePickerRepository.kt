package com.gw7.netbridge.wifidrop

import android.Manifest.permission
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import java.io.File
import java.nio.file.Files

enum class WatchPickerCategory { LOXIS_DROP, PHOTOS, VIDEOS, AUDIO, DOWNLOADS, ALL_FILES }

sealed interface PickedWatchSource {
    data class LocalFile(val file: File) : PickedWatchSource
    data class ContentUri(val uri: Uri, val displayName: String, val size: Long, val mimeType: String) : PickedWatchSource
}

data class WatchPickerEntry(
    val id: String, val name: String, val isDirectory: Boolean, val size: Long, val modifiedMs: Long,
    val mimeType: String, val directory: File? = null, val source: PickedWatchSource? = null
)

private fun mediaPermission(collection: MediaStoreCollection): String? =
    if (collection == MediaStoreCollection.DOWNLOADS) null
    else if (Build.VERSION.SDK_INT < 33) permission.READ_EXTERNAL_STORAGE
    else when (collection) {
        MediaStoreCollection.IMAGES -> permission.READ_MEDIA_IMAGES
        MediaStoreCollection.VIDEO -> permission.READ_MEDIA_VIDEO
        MediaStoreCollection.AUDIO -> permission.READ_MEDIA_AUDIO
        MediaStoreCollection.DOWNLOADS -> null
    }

internal fun canReadMedia(context: Context?, collection: MediaStoreCollection): Boolean {
    val app = context ?: return false
    val required = mediaPermission(collection) ?: return false
    return app.checkSelfPermission(required) == PackageManager.PERMISSION_GRANTED ||
        (app.applicationInfo.targetSdkVersion < 33 &&
            app.checkSelfPermission(permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED)
}

internal fun hasMediaAccess(context: Context?): Boolean =
    MediaStoreCollection.entries.any { canReadMedia(context, it) }

fun missingMediaPermissions(context: Context): List<String> {
    val missing = MediaStoreCollection.entries.filterNot { canReadMedia(context, it) }.mapNotNull(::mediaPermission)
    if (missing.isEmpty()) return emptyList()
    // Android uses the legacy grant for applications targeting API 32 or earlier.
    return if (context.applicationInfo.targetSdkVersion < 33) listOf(permission.READ_EXTERNAL_STORAGE)
        else missing.distinct()
}

class WatchFilePickerRepository(
    private val context: Context,
    private val externalRoot: File = Environment.getExternalStorageDirectory(),
    private val hasAllFilesAccess: () -> Boolean = { Environment.isExternalStorageManager() }
) {
    private val received = File(context.filesDir, "loxisdrop/received")
    private val outbox = File(context.filesDir, "loxisdrop/outbox")

    fun receivedEntries(): List<WatchPickerEntry> = sorted(
        localEntries(received, received) + ownedEntries().map(::mediaEntry)
    )

    fun list(category: WatchPickerCategory, directory: File? = null): List<WatchPickerEntry> {
        if (category == WatchPickerCategory.LOXIS_DROP) {
            if (directory == null) return sorted(receivedEntries() + localEntries(outbox, outbox))
            return sorted(localEntries(received, directory) + localEntries(outbox, directory))
        }
        val (folders, collection) = when (category) {
            WatchPickerCategory.PHOTOS -> listOf("DCIM", "Pictures") to MediaStoreCollection.IMAGES
            WatchPickerCategory.VIDEOS -> listOf("Movies") to MediaStoreCollection.VIDEO
            WatchPickerCategory.AUDIO -> listOf("Music", "Recordings") to MediaStoreCollection.AUDIO
            WatchPickerCategory.DOWNLOADS -> listOf("Download") to MediaStoreCollection.DOWNLOADS
            WatchPickerCategory.ALL_FILES -> listOf("") to null
            WatchPickerCategory.LOXIS_DROP -> error("Unexpected LoxisDrop category")
        }
        if (!hasAllFilesAccess()) {
            if (directory != null || collection == null) return emptyList()
            val entries = if (canReadMedia(context, collection)) MediaStoreExporter.queryMediaStoreCollection(context, collection)
                else ownedEntries().filter { it.collection == collection }
            return sorted(entries.map(::mediaEntry))
        }
        return sorted(folders.flatMap { path ->
            val root = File(externalRoot, path)
            localEntries(root, directory ?: root)
        })
    }

    private fun ownedEntries() = MediaStoreExporter.queryOwnedLoxisDropMedia(context)

    private fun localEntries(root: File, directory: File): List<WatchPickerEntry> = runCatching {
        val base = root.absoluteFile
        val folder = directory.absoluteFile
        val relative = base.toPath().relativize(folder.toPath())
        val canonicalRoot = base.canonicalFile
        if (relative.startsWith("..") || Files.isSymbolicLink(base.toPath()) ||
            folder.canonicalFile.toPath() != canonicalRoot.toPath().resolve(relative)) return emptyList()
        folder.listFiles().orEmpty().filter {
            !it.name.startsWith(".loxisdrop-") && !Files.isSymbolicLink(it.toPath()) && it.canRead() &&
                (it.isDirectory || it.isFile && it.length() <= MAX_FILE_SIZE)
        }.map { file ->
            val isDirectory = file.isDirectory
            WatchPickerEntry(file.path, file.name, isDirectory, if (isDirectory) 0 else file.length(),
                file.lastModified(), if (isDirectory) "inode/directory" else wifiDropMimeType(file, context),
                directory = file.takeIf { isDirectory },
                source = if (isDirectory) null else PickedWatchSource.LocalFile(file))
        }
    }.getOrDefault(emptyList())

    private fun mediaEntry(entry: OwnedMediaStoreEntry) = WatchPickerEntry(
        entry.uri.toString(), entry.displayName, false, entry.size, entry.modifiedMs, entry.mimeType,
        source = PickedWatchSource.ContentUri(entry.uri, entry.displayName, entry.size, entry.mimeType)
    )

    private fun sorted(entries: List<WatchPickerEntry>) =
        entries.sortedWith(compareBy<WatchPickerEntry> { !it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
}
