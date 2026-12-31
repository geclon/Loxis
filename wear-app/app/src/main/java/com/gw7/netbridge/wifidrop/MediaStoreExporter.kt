package com.gw7.netbridge.wifidrop

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URLConnection
import java.util.Locale

enum class MediaStoreCollection(val id: String) {
    IMAGES("images"), VIDEO("videos"), AUDIO("audio"), DOWNLOADS("downloads");

    internal fun uri(): Uri = when (this) {
        IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        DOWNLOADS -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
    }
}

data class MediaStoreRoute(val collection: MediaStoreCollection, val relativePath: String, val mimeType: String)

sealed interface MediaStoreExportResult {
    data class Success(val uri: Uri, val route: MediaStoreRoute, val bytesCopied: Long) : MediaStoreExportResult
    data class Failure(val reason: String, val cause: Throwable? = null) : MediaStoreExportResult
}

data class OwnedMediaStoreEntry(
    val uri: Uri, val collection: MediaStoreCollection, val mediaId: Long, val displayName: String,
    val size: Long, val modifiedMs: Long, val mimeType: String, val relativePath: String
)

private const val BINARY = "application/octet-stream"
private val knownMimeTypes = mapOf(
    "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "heic" to "image/heic",
    "heif" to "image/heif", "webp" to "image/webp", "gif" to "image/gif", "bmp" to "image/bmp",
    "tif" to "image/tiff", "tiff" to "image/tiff", "mp4" to "video/mp4", "mov" to "video/quicktime",
    "m4v" to "video/x-m4v", "mkv" to "video/x-matroska", "webm" to "video/webm", "3gp" to "video/3gpp",
    "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "wav" to "audio/wav", "ogg" to "audio/ogg",
    "aac" to "audio/aac", "flac" to "audio/flac", "opus" to "audio/opus",
    "pdf" to "application/pdf", "txt" to "text/plain", "json" to "application/json",
    "zip" to "application/zip", "apk" to "application/vnd.android.package-archive"
)

object MediaStoreExporter {
    private const val TAG = "MediaStoreExporter"

    fun resolveEffectiveMimeType(
        fileName: String, rawMimeType: String?,
        mimeLookup: (String) -> String? = { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(it) }
    ): String {
        rawMimeType?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() && it != BINARY }?.let { return it }
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return knownMimeTypes[extension]
            ?: mimeLookup(extension)?.takeIf { it.isNotBlank() && !it.equals(BINARY, true) }
            ?: URLConnection.guessContentTypeFromName(fileName.lowercase(Locale.ROOT))
            ?: BINARY
    }

    fun routeMediaStoreTarget(
        fileName: String, rawMimeType: String?,
        mimeLookup: (String) -> String? = { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(it) }
    ): MediaStoreRoute {
        val mime = resolveEffectiveMimeType(fileName, rawMimeType, mimeLookup)
        val (collection, folder) = when {
            mime.startsWith("image/") -> MediaStoreCollection.IMAGES to "Pictures"
            mime.startsWith("video/") -> MediaStoreCollection.VIDEO to "Movies"
            mime.startsWith("audio/") -> MediaStoreCollection.AUDIO to "Music"
            else -> MediaStoreCollection.DOWNLOADS to "Download"
        }
        return MediaStoreRoute(collection, "$folder/LoxisDrop", mime)
    }

    fun exportToMediaStore(context: Context, sourceFile: File, rawMimeType: String?): MediaStoreExportResult {
        var uri: Uri? = null
        return try {
            val resolver = context.contentResolver
            val route = routeMediaStoreTarget(sourceFile.name, rawMimeType)
            val expectedSize = sourceFile.length()
            val created = resolver.insert(route.collection.uri(), ContentValues().apply {
                put(MediaColumns.DISPLAY_NAME, WifiDropFileSanitizer.sanitizeFileName(sourceFile.name))
                put(MediaColumns.MIME_TYPE, route.mimeType)
                put(MediaColumns.RELATIVE_PATH, route.relativePath)
                put(MediaColumns.IS_PENDING, 1)
            }) ?: throw IOException("MediaStore insert returned no URI")
            uri = created
            val output = resolver.openOutputStream(created) ?: throw IOException("Could not open MediaStore output")
            val copied = output.use { stream ->
                val size = sourceFile.inputStream().use { input ->
                    var total = 0L
                    val buffer = ByteArray(65_536)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Media export interrupted")
                        val count = input.read(buffer)
                        if (count == -1) break
                        stream.write(buffer, 0, count)
                        total += count
                    }
                    total
                }
                stream.flush()
                size
            }
            if (copied != expectedSize || copied != sourceFile.length()) throw IOException("Media export size mismatch")
            val published = ContentValues().apply { put(MediaColumns.IS_PENDING, 0) }
            if (resolver.update(created, published, null, null) != 1) throw IOException("Could not publish MediaStore item")
            MediaStoreExportResult.Success(created, route, copied)
        } catch (failure: Exception) {
            uri?.let { orphan ->
                runCatching { context.contentResolver.delete(orphan, null, null) }
                    .onFailure { Log.w(TAG, "Could not clean up the pending MediaStore item", it) }
            }
            Log.w(TAG, "MediaStore export failed", failure)
            MediaStoreExportResult.Failure("MediaStore export failed", failure)
        }
    }

    fun exportAndPrunePrivateCopy(context: Context, privateFile: File, rawMimeType: String?): MediaStoreExportResult =
        exportToMediaStore(context, privateFile, rawMimeType).also {
            if (it is MediaStoreExportResult.Success) {
                try {
                    if (!privateFile.delete() && privateFile.exists()) Log.w(TAG, "Could not remove the private copy after export")
                } catch (failure: SecurityException) {
                    Log.w(TAG, "Could not remove the private copy after export", failure)
                }
            }
        }

    fun queryOwnedLoxisDropMedia(context: Context): List<OwnedMediaStoreEntry> =
        MediaStoreCollection.entries.flatMap { collection ->
            val path = "${MediaColumns.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("%LoxisDrop%")
            try {
                query(context, collection, "${MediaColumns.OWNER_PACKAGE_NAME} = ? AND $path",
                    arrayOf(context.packageName, *args)).filter { "LoxisDrop" in it.relativePath.split('/') }
            } catch (_: SecurityException) {
                queryOwnedFallback(context, collection, path, args)
            } catch (_: RuntimeException) {
                queryOwnedFallback(context, collection, path, args)
            }
        }

    private fun queryOwnedFallback(
        context: Context, collection: MediaStoreCollection, selection: String, args: Array<String>
    ): List<OwnedMediaStoreEntry> = try {
        // Require provider-confirmed ownership even when it rejects an owner predicate.
        query(context, collection, selection, args, owner = context.packageName)
            .filter { "LoxisDrop" in it.relativePath.split('/') }
    } catch (_: SecurityException) {
        emptyList()
    } catch (failure: RuntimeException) {
        Log.w(TAG, "Could not query owned MediaStore entries", failure)
        emptyList()
    }

    fun queryMediaStoreCollection(context: Context, collection: MediaStoreCollection): List<OwnedMediaStoreEntry> =
        try {
            query(context, collection, null, null)
        } catch (_: SecurityException) {
            emptyList()
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not query MediaStore collection", failure)
            emptyList()
        }

    internal fun findEntry(
        context: Context, collection: MediaStoreCollection, id: Long, owned: Boolean
    ): OwnedMediaStoreEntry? = try {
        val owner = if (owned) context.packageName else null
        query(context, collection, null, null, owner, ContentUris.withAppendedId(collection.uri(), id))
            .firstOrNull()?.takeIf { !owned || "LoxisDrop" in it.relativePath.split('/') }
    } catch (_: SecurityException) {
        null
    } catch (failure: RuntimeException) {
        Log.w(TAG, "Could not look up the MediaStore item", failure)
        null
    }

    private fun query(
        context: Context, collection: MediaStoreCollection, selection: String?, args: Array<String>?,
        owner: String? = null, uri: Uri = collection.uri()
    ): List<OwnedMediaStoreEntry> {
        val columns = arrayOf(MediaColumns._ID, MediaColumns.DISPLAY_NAME, MediaColumns.SIZE, MediaColumns.DATE_MODIFIED,
            MediaColumns.MIME_TYPE, MediaColumns.RELATIVE_PATH)
        val projection = if (owner == null) columns else columns + MediaColumns.OWNER_PACKAGE_NAME
        return context.contentResolver.query(uri, projection, selection, args, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    if (owner != null && cursor.getString(6) != owner) continue
                    val id = cursor.getLong(0)
                    val name = cursor.getString(1) ?: continue
                    add(OwnedMediaStoreEntry(ContentUris.withAppendedId(collection.uri(), id), collection, id, name,
                        cursor.getLong(2), cursor.getLong(3) * 1_000, resolveEffectiveMimeType(name, cursor.getString(4)),
                        cursor.getString(5).orEmpty()))
                }
            }
        }.orEmpty()
    }

    fun renameOwnedMediaStoreEntry(context: Context, uri: Uri, newName: String): Boolean =
        mutateOwned(context, uri) {
            context.contentResolver.update(uri, ContentValues().apply { put(MediaColumns.DISPLAY_NAME, newName) }, null, null)
        }

    fun deleteOwnedMediaStoreEntry(context: Context, uri: Uri): Boolean =
        mutateOwned(context, uri) { context.contentResolver.delete(uri, null, null) }

    private inline fun mutateOwned(context: Context, uri: Uri, mutate: () -> Int): Boolean = try {
        val id = ContentUris.parseId(uri)
        val collection = MediaStoreCollection.entries.firstOrNull { ContentUris.withAppendedId(it.uri(), id) == uri }
        collection != null && findEntry(context, collection, id, owned = true) != null && mutate() == 1
    } catch (failure: RuntimeException) {
        Log.w(TAG, "Could not modify the MediaStore item", failure)
        false
    }
}
