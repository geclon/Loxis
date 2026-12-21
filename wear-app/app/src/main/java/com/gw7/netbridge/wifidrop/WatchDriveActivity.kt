package com.gw7.netbridge.wifidrop

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.format.Formatter
import android.widget.EditText
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.gw7.netbridge.R
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.ui.WatchAction
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchGlyph
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Local L Drive has no dependency on a running transfer service or a paired phone. */
class WatchDriveActivity : ComponentActivity() {
    private data class Entry(
        val path: String, val name: String, val directory: Boolean, val size: Long,
        val id: String = "", val media: OwnedMediaStoreEntry? = null
    )
    private data class Transfer(val entry: Entry, val operation: String)
    private val storage = Environment.getExternalStorageDirectory()
    private val drive by lazy { DriveOperations(storage, File(filesDir, "loxisdrop/received"), this) }
    private val collections = mapOf(
        MediaStoreCollection.IMAGES to R.string.l_drop_picker_photos,
        MediaStoreCollection.VIDEO to R.string.l_drop_picker_videos,
        MediaStoreCollection.AUDIO to R.string.l_drop_picker_audio
    )
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++ }
    private fun collection(path: String?) = collections.keys.firstOrNull { path == "@media/${it.id}" }
    private var folder by mutableStateOf<String?>(null)
    private var selected by mutableStateOf<Entry?>(null)
    private var transfer by mutableStateOf<Transfer?>(null)
    private var entries by mutableStateOf(emptyList<Entry>())
    private var refresh by mutableStateOf(0)
    private var busy by mutableStateOf(false)
    private var loading by mutableStateOf(false)
    private var error by mutableStateOf(false)
    private var fullAccess by mutableStateOf(false)
    private var free by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { NetBridgeWearTheme { Browser() } }
    }

    override fun onResume() {
        super.onResume()
        fullAccess = Environment.isExternalStorageManager()
        refresh++
    }

    private fun size(bytes: Long) = Formatter.formatShortFileSize(this, bytes)

    private fun list(path: String): List<Entry> {
        collection(path)?.let { category ->
            return MediaStoreExporter.queryMediaStoreCollection(this, category).map {
                Entry(it.uri.toString(), it.displayName, false, it.size, media = it)
            }
        }
        val response = drive.execute(if (path == TRASH) "trash-list" else "list", JSONObject().put("path", path))
        val rows = response.getJSONArray("items")
        return buildList {
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                add(Entry(row.getString("path"), row.getString("name"), row.getBoolean("isDirectory"),
                    row.optLong("size"), row.optString("id")))
            }
            if (path == RECEIVED && transfer == null) {
                MediaStoreExporter.queryOwnedLoxisDropMedia(this@WatchDriveActivity).forEach {
                    add(Entry(it.uri.toString(), it.displayName, false, it.size, media = it))
                }
            }
        }
    }

    private fun up() {
        if (busy) return
        val path = folder
        when {
            selected != null -> selected = null
            path == TRASH || collection(path) != null -> folder = null
            path != null -> folder = if ('/' in path) path.substringBeforeLast('/')
                else if (path == RECEIVED || path.isEmpty()) null else ""
            transfer != null -> cancelTransfer()
            else -> finish()
        }
    }

    private fun cancelTransfer() {
        folder = transfer?.entry?.path?.substringBeforeLast('/', "")
        transfer = null
    }

    private fun title(path: String) = when (path) {
        "" -> getString(R.string.drive_storage)
        RECEIVED -> getString(R.string.wifi_drop_received)
        TRASH -> getString(R.string.drive_trash)
        else -> collection(path)?.let { getString(collections.getValue(it)) } ?: path.substringAfterLast('/')
    }

    @Composable
    private fun Browser() {
        val path = folder
        val picking = transfer
        val chosen = selected
        BackHandler { up() }
        LaunchedEffect(path, refresh, picking) {
            loading = true
            entries = emptyList()
            error = false
            try {
                free = withContext(Dispatchers.IO) { size(filesDir.usableSpace) }
                if (path != null) entries = withContext(Dispatchers.IO) { list(path) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = true
            } finally {
                loading = false
            }
        }
        key(path, chosen, picking) {
            when {
                busy -> WatchPage { item { WatchDetail(getString(R.string.drive_busy), centered = true) } }
                chosen != null -> Actions(chosen)
                else -> WatchPage {
                    item { WatchHeading(path?.let(::title) ?: "L Drive", pageTitle = true) }
                    item { WatchDetail(getString(R.string.drive_free, free), centered = true) }
                    if (picking != null) {
                        item { WatchDetail(picking.entry.name) }
                        if (path != null && !error && !loading) item {
                            WatchAction(getString(R.string.drive_here), primary = true) {
                                execute(picking.operation, JSONObject().put("path", picking.entry.path)
                                    .put("destinationDir", path).put("conflict", "keepBoth"))
                            }
                        }
                        item { WatchAction(getString(android.R.string.cancel)) { cancelTransfer() } }
                    }
                    if (path == null) {
                        if (fullAccess) item {
                            WatchAction(title(""), glyph = WatchGlyph.Files) { folder = "" }
                        } else item {
                            WatchAction(getString(R.string.wifi_drop_all_files), getString(R.string.l_drop_access_limited)) {
                                requestAccess()
                            }
                        }
                        item { WatchAction(title(RECEIVED), glyph = WatchGlyph.Files) { folder = RECEIVED } }
                        if (picking == null && !fullAccess) {
                            collections.forEach { (category, label) ->
                                if (canReadMedia(this@WatchDriveActivity, category)) item {
                                    WatchAction(getString(label)) { folder = "@media/${category.id}" }
                                }
                            }
                            val missing = missingMediaPermissions(this@WatchDriveActivity)
                            if (missing.isNotEmpty()) item {
                                WatchAction(getString(R.string.l_drop_media_allow)) { permissions.launch(missing.toTypedArray()) }
                            }
                        }
                        if (picking == null) item { WatchAction(title(TRASH)) { folder = TRASH } }
                    } else {
                        item { WatchAction(getString(R.string.drive_up)) { up() } }
                        if (loading) item { WatchDetail(getString(R.string.drive_busy)) }
                        else if (error) item { WatchDetail(getString(R.string.drive_failed)) }
                        else {
                            if (path != TRASH && collection(path) == null) {
                                if (picking == null && path != RECEIVED && path.isNotEmpty()) item {
                                    WatchAction(title(path), getString(R.string.drive_rename) + " · " + getString(R.string.drive_move)) {
                                        selected = Entry(path, title(path), true, 0)
                                    }
                                }
                                item { WatchAction(getString(R.string.drive_folder)) { nameDialog("mkdir", path) } }
                                if (picking == null) item {
                                    WatchAction(getString(R.string.drive_file)) { nameDialog("create", path) }
                                }
                            }
                            val visible = entries.filter { picking == null || it.directory && it.path != picking.entry.path }
                            if (visible.isEmpty()) item { WatchDetail(getString(R.string.drive_empty)) }
                            items(visible.size) { index ->
                                val entry = visible[index]
                                WatchAction(entry.name, if (entry.directory) null else size(entry.size),
                                    glyph = if (entry.directory) WatchGlyph.Files else null) {
                                    if (entry.directory && path != TRASH) folder = entry.path else selected = entry
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Actions(entry: Entry) {
        WatchPage {
            item { WatchHeading(entry.name, pageTitle = true) }
            if (folder == TRASH) {
                item { WatchAction(getString(R.string.drive_restore)) {
                    execute("restore", JSONObject().put("id", entry.id).put("conflict", "keepBoth"))
                } }
                item { WatchAction(getString(R.string.drive_purge)) { confirmDelete(entry) } }
            } else {
                if (!entry.directory) {
                    item { WatchDetail(size(entry.size), centered = true) }
                    val apk = entry.name.endsWith(".apk", true) || entry.media?.mimeType == LoxisUpdate.APK_TYPE
                    item { WatchAction(getString(if (apk) R.string.drive_install else R.string.drive_open), primary = true) {
                        if (apk) review(entry) else open(entry)
                    } }
                }
                if (entry.media == null) {
                    if (!entry.directory && entry.name.endsWith(".zip", true)) item {
                        WatchAction(getString(R.string.drive_extract)) { pick(entry, "extract") }
                    }
                    item { WatchAction(getString(R.string.drive_copy)) { pick(entry, "copy") } }
                    item { WatchAction(getString(R.string.drive_move)) { pick(entry, "move") } }
                }
                if (collection(folder) == null) {
                    item { WatchAction(getString(R.string.drive_rename)) { nameDialog("rename", entry.path, entry) } }
                    item { WatchAction(getString(if (entry.media == null) R.string.drive_remove else R.string.drive_purge)) {
                        confirmDelete(entry)
                    } }
                }
            }
            item { WatchAction(getString(android.R.string.cancel)) { up() } }
        }
    }

    private fun pick(entry: Entry, operation: String) {
        selected = null
        transfer = Transfer(entry, operation)
        folder = null
    }

    private fun requestAccess() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: RuntimeException) {
            AlertDialog.Builder(this).setMessage(R.string.l_drop_all_files_setup).setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun nameDialog(operation: String, path: String, entry: Entry? = null) {
        val input = EditText(this).apply { setSingleLine(); setText(entry?.name.orEmpty()) }
        val title = when (operation) {
            "rename" -> R.string.drive_rename
            "mkdir" -> R.string.drive_folder
            else -> R.string.drive_file
        }
        AlertDialog.Builder(this).setTitle(title).setView(input).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name) {
                    Toast.makeText(this, R.string.drive_failed, Toast.LENGTH_SHORT).show()
                } else if (entry?.media != null) {
                    runTask({ check(MediaStoreExporter.renameOwnedMediaStoreEntry(this, entry.media.uri, name)) }) { changed() }
                } else execute(operation, JSONObject().put("path", path).put(if (entry == null) "name" else "newName", name))
            }.show()
    }

    private fun confirmDelete(entry: Entry) {
        val purge = folder == TRASH || entry.media != null
        AlertDialog.Builder(this).setTitle(if (purge) R.string.drive_purge else R.string.drive_remove)
            .setMessage(entry.name).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                when {
                    entry.media != null -> runTask({
                        check(MediaStoreExporter.deleteOwnedMediaStoreEntry(this, entry.media.uri))
                    }) { changed() }
                    purge -> execute("purge", JSONObject().put("id", entry.id))
                    else -> execute("trash", JSONObject().put("path", entry.path))
                }
            }.show()
    }

    private fun execute(operation: String, body: JSONObject) {
        runTask({ drive.execute(operation, body) }) {
            if (operation == "mkdir" && transfer != null) {
                folder = it.getString("path")
            } else {
                if (selected?.directory == true && folder != TRASH) folder = folder?.substringBeforeLast('/', "")
                changed()
            }
        }
    }

    private fun changed() {
        selected = null
        transfer = null
        refresh++
    }

    private fun open(entry: Entry) {
        runTask({
            val source = entry.media
            val file = if (source == null) drive.resolve(entry.path) else null
            if (entry.size <= DriveTextFile.LIMIT && DriveTextFile.supports(entry.name,
                    source?.mimeType ?: MediaStoreExporter.resolveEffectiveMimeType(entry.name, null))) {
                (file?.inputStream() ?: contentResolver.openInputStream(checkNotNull(source).uri))?.bufferedReader()?.use {
                    val text = CharArray(DriveTextFile.LIMIT)
                    var length = 0
                    while (length < text.size) {
                        val count = it.read(text, length, text.size - length)
                        if (count <= 0) break
                        length += count
                    }
                    String(text, 0, length)
                }
            } else null
        }) { text ->
            when {
                text != null -> AlertDialog.Builder(this).setTitle(entry.name).setMessage(text)
                    .setPositiveButton(android.R.string.ok, null).show()
                entry.media != null -> openWifiDropUri(this, entry.media.uri, entry.media.mimeType)
                else -> openWifiDropFile(this, drive.resolve(entry.path))
            }
        }
    }

    private fun review(entry: Entry) {
        runTask({
            if (entry.media == null) DriveApps.info(this, drive.resolve(entry.path)) else DriveApps.info(this, entry.media.uri)
        }) { info ->
            val dialog = AlertDialog.Builder(this).setTitle(info.getString("name"))
                .setMessage(info.getString("packageName") + "\n" + info.getString("versionName") + " · " + size(entry.size))
                .setNegativeButton(android.R.string.cancel, null)
            if (info.getBoolean("compatible")) {
                dialog.setPositiveButton(R.string.drive_install) { _, _ ->
                    runTask({
                        if (entry.media == null) DriveApps.install(this, drive.resolve(entry.path), local = true)
                        else DriveApps.install(this, entry.media.uri, local = true)
                    }) { selected = null }
                }
            } else dialog.setTitle(R.string.drive_incompatible)
            dialog.show()
        }
    }

    private fun <T> runTask(work: () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        lifecycleScope.launch {
            try {
                done(withContext(Dispatchers.IO) { work() })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val message = when {
                    failure is ActivityNotFoundException -> R.string.drive_unsupported
                    failure is DriveFailure && failure.status == 409 -> R.string.drive_conflict
                    else -> R.string.drive_failed
                }
                Toast.makeText(this@WatchDriveActivity, message, Toast.LENGTH_SHORT).show()
            } finally {
                busy = false
            }
        }
    }

    private companion object {
        const val RECEIVED = "@loxisdrop"
        const val TRASH = "@trash/"
    }
}
