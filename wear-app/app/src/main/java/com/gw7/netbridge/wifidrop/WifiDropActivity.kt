package com.gw7.netbridge.wifidrop

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.gw7.netbridge.R
import com.gw7.netbridge.diagnostics.WearDiagnostics
import com.gw7.netbridge.diagnostics.WifiDropDiagnosticReason
import com.gw7.netbridge.ui.LinkTone
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.ui.WatchAction
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchGlyph
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchConnectionStatus
import com.gw7.netbridge.ui.WatchPage
import com.gw7.netbridge.ui.WatchPanel
import com.gw7.netbridge.ui.WatchTransferLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class WifiDropActivity : ComponentActivity() {
    private var manualAddress = ""
    private var allFilesAccess by mutableStateOf(false)
    private var offlineReceived by mutableStateOf(emptyList<WatchPickerEntry>())
    private var missingPermissions by mutableStateOf(emptyList<String>())
    private var showPicker by mutableStateOf(false)
    private val pickerRepository by lazy { WatchFilePickerRepository(this) }
    private val mediaPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshStorageAccess()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WifiDropService.saveTransportMode(this, WifiDropService.transportMode(this))
        lifecycleScope.launch {
            WifiDropService.ui.collectLatest { state ->
                if (!state.running) {
                    offlineReceived = withContext(Dispatchers.IO) { listReceivedFiles(this@WifiDropActivity) }
                }
            }
        }
        setContent { NetBridgeWearTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        refreshStorageAccess()
    }

    private fun refreshStorageAccess() {
        allFilesAccess = Environment.isExternalStorageManager()
        missingPermissions = missingMediaPermissions(this)
        WifiDropService.active?.refreshStoragePermissions()
    }

    private fun sendPicked(source: PickedWatchSource) {
        showPicker = false
        val service = WifiDropService.active
        if (service != null) {
            service.sendPickedSource(source)
        } else when (source) {
            is PickedWatchSource.LocalFile -> WifiDropService.sendFileToPhone(this, source.file)
            is PickedWatchSource.ContentUri ->
                WifiDropService.sendDocumentToPhone(this, source.uri, source.displayName, source.mimeType)
        }
    }

    private fun setRunning(running: Boolean) {
        val intent = Intent(this, WifiDropService::class.java)
        if (running) startForegroundService(intent) else stopService(intent)
    }

    private fun showNotice(message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun showAllFilesSetup() {
        AlertDialog.Builder(this)
            .setTitle(R.string.wifi_drop_all_files)
            .setMessage(R.string.l_drop_all_files_setup)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showManualPairing() {
        val address = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = getString(R.string.wifi_drop_address_hint)
            setSingleLine()
            setText(manualAddress)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.wifi_drop_manual)
            .setView(address)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.wifi_drop_next) { _, _ ->
                manualAddress = address.text.toString().trim()
                val endpoints = parseAddress(manualAddress)
                if (endpoints.isEmpty()) showNotice(R.string.wifi_drop_address_error)
                else showPin(endpoints)
            }
            .show()
    }

    private fun showPin(endpoints: List<WifiDropEndpoint>) {
        val pin = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = getString(R.string.wifi_drop_pin_hint)
            setSingleLine()
            filters = arrayOf(android.text.InputFilter.LengthFilter(4))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.wifi_drop_pin)
            .setView(pin)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.wifi_drop_request_approval) { _, _ -> WifiDropService.active?.pair(endpoints) }
            .setPositiveButton(R.string.wifi_drop_connect) { _, _ ->
                val value = pin.text.toString()
                if (value.length == 4 && value.all { it in '0'..'9' }) WifiDropService.active?.pair(endpoints, value)
                else showNotice(R.string.wifi_drop_pin_hint)
            }
            .show()
    }

    private fun parseAddress(address: String): List<WifiDropEndpoint> {
        val pieces = address.split(':')
        val octets = pieces.first().split('.')
        if (pieces.size > 2 || octets.size != 4 || octets.any {
                it.isEmpty() || it.length > 3 || it.any { char -> char !in '0'..'9' } || it.toInt() !in 0..255
            }
        ) return emptyList()
        val host = octets.joinToString(".") { it.toInt().toString() }
        val ports = if (pieces.size == 1) WIFI_DROP_DEFAULT_PORTS else {
            val port = pieces[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return emptyList()
            listOf(port)
        }
        return ports.map { WifiDropEndpoint(host, host, it) }
    }

    @Composable
    private fun Screen() {
        val state by WifiDropService.ui.collectAsState()
        if (showPicker) {
            FilePicker()
            return
        }
        val bluetooth = state.transportMode == LDropTransportMode.BLUETOOTH_POWER_SAVING
        val linkConnected = if (bluetooth) state.bluetoothConnected else state.connected
        val available = linkConnected && !state.busy
        val canTransfer = available && state.pairedDevice != null
        val received = if (state.running) state.received else offlineReceived
        WatchPage {
            item("drop-status") {
                val status = when {
                    state.bluetoothConnected -> R.string.l_drop_bluetooth_connected
                    state.connected -> R.string.wifi_drop_connected
                    state.running && bluetooth -> R.string.l_drop_bluetooth_connecting
                    state.running -> R.string.wifi_drop_connecting
                    state.sleptAutomatically -> R.string.wifi_drop_auto_sleep
                    else -> R.string.wifi_drop_off
                }
                val tone = when {
                    linkConnected -> LinkTone.Ready
                    state.running -> LinkTone.Joining
                    else -> LinkTone.Idle
                }
                WatchConnectionStatus(
                    stringResource(R.string.wifi_drop_title), stringResource(status), tone,
                    detail = if (state.wifiAutoEnabled) stringResource(R.string.wifi_drop_wifi_auto_enabled) else null,
                    wifi = !bluetooth
                )
            }
            item("drop-transport") {
                DropChip(stringResource(if (bluetooth) R.string.l_drop_bluetooth_mode else R.string.l_drop_wifi_mode),
                    !state.busy, {
                        val mode = if (bluetooth) LDropTransportMode.WIFI_FAST else LDropTransportMode.BLUETOOTH_POWER_SAVING
                        val service = WifiDropService.active
                        if (service != null) service.setTransportMode(mode)
                        else WifiDropService.saveTransportMode(this@WifiDropActivity, mode)
                    })
            }
            item("drop-toggle") {
                WatchAction(
                    stringResource(if (state.running) R.string.wifi_drop_stop else R.string.wifi_drop_start),
                    primary = !state.running
                ) { setRunning(!state.running) }
            }
            if (state.watchIpAddress != null || state.watchPin != null || state.pairedDevice != null) {
                item("drop-pairing") {
                    WatchPanel {
                        state.watchIpAddress?.let { ip ->
                            WatchDetail(stringResource(R.string.wifi_drop_watch_address, ip, state.watchPort))
                        }
                        state.watchPin?.let { pin ->
                            WatchDetail(stringResource(R.string.wifi_drop_watch_pin, pin))
                        }
                        state.pairedDevice?.let { device ->
                            WatchDetail(stringResource(R.string.wifi_drop_paired, device))
                        }
                    }
                }
            }
            val diagnostic = state.diagnosticReason
            if (diagnostic != WifiDropDiagnosticReason.NONE) {
                item("drop-diagnostic") {
                    val strings = WearDiagnostics.wifiDropStrings(diagnostic)
                    val title = if (diagnostic == WifiDropDiagnosticReason.WRONG_PIN) {
                        stringResource(strings.titleRes, state.diagnosticArg ?: 0)
                    } else {
                        stringResource(strings.titleRes)
                    }
                    WatchPanel {
                        Text(title, style = MaterialTheme.typography.button, color = MaterialTheme.colors.error)
                        strings.hintRes?.let { WatchDetail(stringResource(it)) }
                    }
                }
            } else {
                val notice = state.message
                if (notice != null) item { Text(notice, textAlign = TextAlign.Center) }
            }
            state.activeName?.let { item { TransferCard(it, state) } }
            if (state.busy && state.activeName == null) item { CancelTransfer() }
            if (state.canRetry && !state.busy && state.result == null) {
                item { DropChip(stringResource(R.string.wifi_drop_retry), canTransfer,
                    { WifiDropService.active?.retryTransfer() }) }
            }
            item { Section(R.string.wifi_drop_send) }
            item { WatchAction(stringResource(R.string.wifi_drop_picker), glyph = WatchGlyph.Send) { showPicker = true } }
            item {
                DropChip(stringResource(R.string.wifi_drop_sample), !state.busy, {
                    WifiDropService.sendSampleToPhone(this@WifiDropActivity)
                })
            }
            item { Section(R.string.wifi_drop_incoming) }
            if (state.offers.isEmpty()) item { WatchDetail(stringResource(R.string.wifi_drop_no_offers)) }
            items(state.offers.size, key = { "offer-${state.offers[it].transferId}" }) { index ->
                val offer = state.offers[index]
                WatchPanel {
                    Text(
                        "${WifiDropFileSanitizer.sanitizeFileName(offer.fileName)}\n" +
                            "${formatSize(offer.totalSize)} · ${offer.sha256.take(8)}",
                        textAlign = TextAlign.Center
                    )
                    val action = if (offer.transferId in state.resumableOffers) R.string.wifi_drop_resume
                        else R.string.wifi_drop_accept
                    WatchAction(stringResource(action), enabled = canTransfer, primary = true) {
                        WifiDropService.active?.download(offer)
                    }
                    DropChip(stringResource(R.string.wifi_drop_decline), canTransfer, { WifiDropService.active?.decline(offer) })
                }
            }
            item { Section(R.string.wifi_drop_received) }
            if (received.isEmpty()) item { WatchDetail(stringResource(R.string.wifi_drop_no_received)) }
            items(received.size, key = { "received-${received[it].id}" }) { index ->
                val entry = received[index]
                DropChip(entry.name, true, {
                    runCatching {
                        when (val source = entry.source) {
                            is PickedWatchSource.LocalFile -> openWifiDropFile(this@WifiDropActivity, source.file)
                            is PickedWatchSource.ContentUri -> openWifiDropUri(this@WifiDropActivity, source.uri, source.mimeType)
                            null -> Unit
                        }
                    }.onFailure { showNotice(R.string.wifi_drop_no_viewer) }
                }, formatSize(entry.size))
            }
            items(state.endpoints.size) { index ->
                val endpoint = state.endpoints[index]
                DropChip(endpoint.deviceName, available, { showPin(listOf(endpoint)) }, "${endpoint.host}:${endpoint.port}")
            }
            if (!bluetooth) item { DropChip(stringResource(R.string.wifi_drop_manual), available, ::showManualPairing) }
            item {
                DropChip(stringResource(R.string.wifi_drop_auto_accept), state.running,
                    { WifiDropService.active?.toggleAutoAccept() },
                    stringResource(if (state.autoAccept) R.string.wifi_drop_on else R.string.wifi_drop_off))
            }
            item {
                DropChip(stringResource(R.string.wifi_drop_all_files), !allFilesAccess, ::showAllFilesSetup,
                    stringResource(if (allFilesAccess) R.string.wifi_drop_access_granted else R.string.l_drop_access_limited))
            }
            item("media-permissions") { MediaAccessChip(state.mediaAccessGranted || hasMediaAccess(this@WifiDropActivity)) }
        }
    }

    @Composable
    private fun TransferCard(name: String, state: WifiDropUiState) {
        val update = state.progress
        val fraction = update?.let {
            if (it.totalSize > 0) (it.bytesTransferred.toDouble() / it.totalSize).toFloat() else null
        }
        WatchPanel {
            Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.title3)
            WatchTransferLine(fraction, state.result?.verified == true, stringResource(R.string.wifi_drop_verified))
            if (update != null && state.result?.verified != true) {
                val percent = ((fraction ?: 0f).coerceIn(0f, 1f) * 100).toInt()
                WatchDetail(stringResource(
                    R.string.wifi_drop_progress, percent, formatSize(update.bytesTransferred),
                    formatSize(update.totalSize), formatSize(update.speedBytesPerSec.toLong())
                ))
            } else if (state.busy && update == null) {
                WatchDetail(stringResource(R.string.wifi_drop_preparing))
            }
            if (state.busy) CancelTransfer()
        }
    }

    @Composable
    private fun CancelTransfer() {
        WatchAction(stringResource(R.string.l_drop_cancel)) { WifiDropService.active?.cancelActiveTransfer() }
    }

    @Composable
    private fun MediaAccessChip(granted: Boolean) {
        val available = missingPermissions.isEmpty()
        DropChip(
            stringResource(if (available) R.string.l_drop_media_access else R.string.l_drop_media_allow),
            !available,
            { mediaPermissions.launch(missingPermissions.toTypedArray()) },
            when {
                available -> stringResource(R.string.wifi_drop_access_granted)
                granted -> stringResource(R.string.l_drop_media_partial)
                else -> null
            }
        )
    }

    @Composable
    private fun FilePicker() {
        var category by remember { mutableStateOf<WatchPickerCategory?>(null) }
        var folders by remember { mutableStateOf(emptyList<File>()) }
        val directory = folders.lastOrNull()
        val selected = category
        var entries by remember(selected, directory, allFilesAccess, missingPermissions) {
            mutableStateOf<List<WatchPickerEntry>?>(null)
        }
        LaunchedEffect(selected, directory, allFilesAccess, missingPermissions) {
            if (selected != null) entries = withContext(Dispatchers.IO) { pickerRepository.list(selected, directory) }
        }
        val goBack = {
            when {
                folders.isNotEmpty() -> folders = folders.dropLast(1)
                category != null -> category = null
                else -> showPicker = false
            }
        }
        BackHandler(onBack = goBack)
        key(selected, directory) {
            WatchPage {
                item {
                    WatchHeading(directory?.name ?: stringResource(selected?.let(::categoryLabel) ?: R.string.wifi_drop_picker),
                        pageTitle = true)
                }
                item { WatchAction(stringResource(R.string.l_drop_back), onClick = goBack) }
                if (selected == null) {
                    WatchPickerCategory.entries.forEach { option ->
                        item(option.name) {
                            val enabled = option != WatchPickerCategory.ALL_FILES || allFilesAccess
                            DropChip(stringResource(categoryLabel(option)), enabled, { category = option })
                        }
                    }
                } else {
                    val visible = entries
                    if (visible == null) item { WatchDetail(stringResource(R.string.l_drop_loading_files)) }
                    else if (visible.isEmpty()) item { WatchDetail(stringResource(R.string.l_drop_empty_folder)) }
                    else items(visible.size, key = { visible[it].id }) { index ->
                        val entry = visible[index]
                        DropChip(entry.name, true, {
                            entry.directory?.let { folders = folders + it }
                            entry.source?.let(::sendPicked)
                        }, if (entry.isDirectory) null else formatSize(entry.size))
                    }
                }
                if (!allFilesAccess && missingPermissions.isNotEmpty()) {
                    item { MediaAccessChip(hasMediaAccess(this@WifiDropActivity)) }
                }
            }
        }
    }

    private fun categoryLabel(category: WatchPickerCategory): Int = when (category) {
        WatchPickerCategory.LOXIS_DROP -> R.string.l_drop_picker_loxis
        WatchPickerCategory.PHOTOS -> R.string.l_drop_picker_photos
        WatchPickerCategory.VIDEOS -> R.string.l_drop_picker_videos
        WatchPickerCategory.AUDIO -> R.string.l_drop_picker_audio
        WatchPickerCategory.DOWNLOADS -> R.string.l_drop_picker_downloads
        WatchPickerCategory.ALL_FILES -> R.string.l_drop_picker_all_files
    }

    @Composable
    private fun Section(title: Int) = WatchHeading(stringResource(title))

    @Composable
    private fun DropChip(label: String, enabled: Boolean, onClick: () -> Unit, detail: String? = null) {
        WatchAction(label, detail = detail, enabled = enabled, onClick = onClick)
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1_048_576 -> getString(R.string.wifi_drop_mb, bytes / 1_048_576.0)
        bytes >= 1024 -> getString(R.string.wifi_drop_kb, bytes / 1024.0)
        else -> getString(R.string.wifi_drop_bytes, bytes)
    }
}
