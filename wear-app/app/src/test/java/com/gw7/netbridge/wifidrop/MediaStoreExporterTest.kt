package com.gw7.netbridge.wifidrop

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore.MediaColumns
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class MediaStoreExporterTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun routesGenericMimeByExtensionAndHonorsExplicitMime() {
        fun route(name: String, mime: String? = "application/octet-stream") =
            MediaStoreExporter.routeMediaStoreTarget(name, mime) { null }

        assertEquals(MediaStoreRoute(MediaStoreCollection.IMAGES, "Pictures/LoxisDrop", "image/heic"), route("Camera.HEIC"))
        assertEquals(MediaStoreRoute(MediaStoreCollection.VIDEO, "Movies/LoxisDrop", "video/quicktime"), route("clip.mov", ""))
        assertEquals(MediaStoreRoute(MediaStoreCollection.AUDIO, "Music/LoxisDrop", "audio/opus"), route("track.opus", null))
        assertEquals(MediaStoreRoute(MediaStoreCollection.DOWNLOADS, "Download/LoxisDrop", "application/pdf"), route("guide.pdf"))
        assertEquals("text/plain", route("picture.png", "text/plain").mimeType)
        assertEquals("application/example", MediaStoreExporter.resolveEffectiveMimeType("file.custom", null) { extension ->
            assertEquals("custom", extension)
            "application/example"
        })
    }

    @Test
    fun publishesThenPrunesAndFiltersByOwnerEvenWhenOwnerSelectionIsRejected() {
        val context = RuntimeEnvironment.getApplication()
        val provider = registerTestMediaProvider(context, temp.newFolder()).apply { rejectOwnerSelection = true }
        val bytes = byteArrayOf(1, 2, 3)
        val source = File(temp.root, "track.mp3").apply { writeBytes(bytes) }
        val exported = MediaStoreExporter.exportAndPrunePrivateCopy(context, source, null) as MediaStoreExportResult.Success
        assertEquals(3L, exported.bytesCopied)
        assertFalse(source.exists())
        assertEquals(listOf(1, 0), provider.pendingStates)
        assertArrayEquals(bytes, provider.rows.getValue(exported.uri).file.readBytes())
        provider.add(MediaStoreCollection.AUDIO, "someone-elses.mp3", bytes, "Music/LoxisDrop/", "other.package")
        assertEquals(listOf(exported.uri), MediaStoreExporter.queryOwnedLoxisDropMedia(context).map { it.uri })
    }

    @Test
    fun preservesPrivateFileAndRemovesPendingRowOnPublishFailure() {
        val context = RuntimeEnvironment.getApplication()
        val provider = registerTestMediaProvider(context, temp.newFolder()).apply { failPublish = true }
        val source = File(temp.root, "clip.mp4").apply { writeText("video bytes") }
        assertTrue(MediaStoreExporter.exportAndPrunePrivateCopy(context, source, null) is MediaStoreExportResult.Failure)
        assertTrue(provider.rows.isEmpty())
        assertEquals("video bytes", source.readText())
    }
}

internal fun registerTestMediaProvider(context: Context, directory: File): TestMediaProvider =
    TestMediaProvider(context.packageName, directory, shadowOf(context.contentResolver)).also {
        ShadowContentResolver.registerProviderInternal("media", it)
    }

internal class TestMediaProvider(
    private val owner: String, private val directory: File, private val resolver: ShadowContentResolver
) : ContentProvider() {
    data class Row(val values: ContentValues, val file: File)

    var failPublish = false
    var rejectOwnerSelection = false
    val rows = linkedMapOf<Uri, Row>()
    val pendingStates = mutableListOf<Int>()
    private var nextId = 0L

    fun add(collection: MediaStoreCollection, name: String, bytes: ByteArray, path: String, packageName: String = owner): Uri {
        val uri = insert(collection.uri(), ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, name)
            put(MediaColumns.MIME_TYPE, MediaStoreExporter.resolveEffectiveMimeType(name, null))
            put(MediaColumns.RELATIVE_PATH, path)
            put(MediaColumns.IS_PENDING, 0)
        })
        rows.getValue(uri).also {
            it.file.writeBytes(bytes)
            it.values.put(MediaColumns.OWNER_PACKAGE_NAME, packageName)
        }
        return uri
    }

    override fun onCreate(): Boolean = true

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val id = ++nextId
        val item = ContentUris.withAppendedId(uri, id)
        val row = ContentValues(checkNotNull(values)).apply {
            put(MediaColumns._ID, id)
            put(MediaColumns.OWNER_PACKAGE_NAME, owner)
            put(MediaColumns.DATE_MODIFIED, 123L)
        }
        pendingStates.add(row.getAsInteger(MediaColumns.IS_PENDING))
        val file = File(directory, "$id.bin").apply { createNewFile() }
        rows[item] = Row(row, file)
        resolver.registerInputStreamSupplier(item) { file.inputStream() }
        resolver.registerOutputStreamSupplier(item) { file.outputStream() }
        return item
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        val row = rows[uri] ?: return 0
        val changes = checkNotNull(values)
        changes.getAsInteger(MediaColumns.IS_PENDING)?.let {
            if (failPublish) return 0
            pendingStates.add(it)
        }
        row.values.putAll(changes)
        return 1
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val row = rows.remove(uri) ?: return 0
        row.file.delete()
        return 1
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor {
        val columns = checkNotNull(projection)
        if (rejectOwnerSelection && selection?.contains(MediaColumns.OWNER_PACKAGE_NAME) == true) {
            throw SecurityException("Owner selection is unavailable")
        }
        return MatrixCursor(columns).apply {
            rows.filter { (item, row) ->
                (item == uri || item.toString().substringBeforeLast('/') == uri.toString()) &&
                    row.values.getAsInteger(MediaColumns.IS_PENDING) == 0 &&
                    (selection == null || "LoxisDrop" in row.values.getAsString(MediaColumns.RELATIVE_PATH)) &&
                    (selectionArgs?.size != 2 || row.values.getAsString(MediaColumns.OWNER_PACKAGE_NAME) == selectionArgs[0])
            }.values.forEach { row ->
                addRow(columns.map { if (it == MediaColumns.SIZE) row.file.length() else row.values.get(it) }.toTypedArray())
            }
        }
    }

    override fun getType(uri: Uri): String? = rows[uri]?.values?.getAsString(MediaColumns.MIME_TYPE)

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(rows.getValue(uri).file, ParcelFileDescriptor.parseMode(mode))
}
