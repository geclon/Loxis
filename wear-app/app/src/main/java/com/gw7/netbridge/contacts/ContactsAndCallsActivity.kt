package com.gw7.netbridge.contacts

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.R
import com.gw7.netbridge.ancs.AncsCategoryId
import com.gw7.netbridge.calls.CallEventLogStore
import com.gw7.netbridge.calls.SystemCallLogMirror
import com.gw7.netbridge.diagnostics.ContactsCallsDiagnosticReason
import com.gw7.netbridge.diagnostics.HfpDiagnosticReason
import com.gw7.netbridge.diagnostics.WearDiagnostics
import com.gw7.netbridge.hfp.HfpAutoConnectStateStore
import com.gw7.netbridge.map.PbapClient.CallKind
import com.gw7.netbridge.map.PbapClient.HistoryException
import com.gw7.netbridge.map.PbapClient.HistoryFailure
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.ui.WatchAction
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchGlyph
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchPage
import com.gw7.netbridge.ui.WatchPanel
import com.gw7.netbridge.ui.WatchSwitch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ContactsAndCallsActivity : ComponentActivity() {
    private val scope = MainScope()
    private val applier by lazy { ContactSyncApplier(this) }
    private val calls by lazy { CallEventLogStore.get(this) }
    private var contacts by mutableStateOf(emptyList<SyncedContact>())
    private var contactStatus by mutableStateOf("")
    private var needsContactPermission by mutableStateOf(false)
    private var needsCallLogPermission by mutableStateOf(false)
    private var callLogStatus by mutableStateOf("")
    private var pbapStatus by mutableStateOf("")
    private var syncing by mutableStateOf(false)
    private var historyJob: Job? = null
    private var foreground = false
    private var lastHistoryAttempt: Long? = null
    private val requestBluetooth = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) pullCallHistory(manual = true)
        else pbapStatus = formatContactsCallsDiagnostic(ContactsCallsDiagnosticReason.MISSING_BLUETOOTH_CONNECT)
    }
    private var refreshJob: Job? = null
    private val requestPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshContacts(backfill = true)
    }
    private val requestCallLogPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        updateCallLogStatus()
        if (SystemCallLogMirror.missingPermissions(this).isEmpty()) {
            scope.launch { CallEventLogStore.mirrorSavedPbapHistory(this@ContactsAndCallsActivity) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { NetBridgeWearTheme { Screen() } }
        scope.launch { ContactSyncApplier.changes.drop(1).collect { refreshContacts() } }
        scope.launch { calls.mirrorSummary.collect { updateCallLogStatus() } }
    }

    @Composable
    private fun Screen() {
        var showingCalls by rememberSaveable { mutableStateOf(false) }
        var query by rememberSaveable { mutableStateOf("") }
        BackHandler(enabled = showingCalls) { showingCalls = false }
        key(showingCalls) {
            if (showingCalls) {
                CallsPage { showingCalls = false }
            } else {
                val rows = remember(contacts, query) { contactRows(query.trim()) }
                WatchPage {
                    item("title") { WatchHeading(stringResource(R.string.wear_contacts), pageTitle = true) }
                    item("calls") {
                        WatchAction(stringResource(R.string.wear_contacts_calls_heading), glyph = WatchGlyph.Phone) {
                            showingCalls = true
                        }
                    }
                    if (needsContactPermission) item("permissions") {
                        WatchAction(stringResource(R.string.wear_contacts_allow_write), primary = true) {
                            requestPermission.launch(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS))
                        }
                    }
                    if (contactStatus.isNotEmpty()) item("status") { WatchDetail(contactStatus) }
                    if (contacts.isNotEmpty()) item("search") { ContactSearch(query) { query = it } }
                    if (contacts.isNotEmpty() && rows.isEmpty()) item("no-results") {
                        WatchDetail(stringResource(R.string.wear_contacts_no_results), centered = true)
                    }
                    items(rows.size) { index ->
                        val row = rows[index]
                        val number = row.number
                        if (number == null) WatchPanel { Text(row.name) }
                        else WatchAction(row.name, detail = number, glyph = WatchGlyph.Phone) { dial(number) }
                    }
                }
            }
        }
    }

    @Composable
    private fun ContactSearch(query: String, change: (String) -> Unit) {
        val label = stringResource(R.string.wear_contacts_search_hint)
        val colors = MaterialTheme.colors
        BasicTextField(
            value = query,
            onValueChange = change,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            singleLine = true,
            textStyle = MaterialTheme.typography.body1.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            decorationBox = { field ->
                Box(
                    Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(24.dp))
                        .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (query.isEmpty()) Text(label, color = colors.onSurfaceVariant)
                    field()
                }
            }
        )
    }

    @Composable
    private fun CallsPage(back: () -> Unit) {
        val state by calls.state.collectAsState()
        val hfp by HfpAutoConnectStateStore.snapshot.collectAsState()
        val history = remember(state) {
            val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            val pbapRows = state.pbapEntries.map {
                val kind = getString(when (it.kind) {
                    CallKind.MISSED -> R.string.wear_contacts_call_missed
                    CallKind.RECEIVED -> R.string.wear_contacts_call_received
                    CallKind.DIALED -> R.string.wear_contacts_call_dialed
                })
                val caller = listOfNotNull(it.name, it.number).distinct().joinToString(" · ")
                HistoryRow(it.timestampMs, caller.ifBlank { kind },
                    listOf(kind.takeIf { caller.isNotBlank() }, format.format(Date(it.timestampMs)))
                        .filterNotNull().joinToString(" · "))
            }
            val ancsRows = state.entries.map {
                val kind = getString(
                    if (it.category == AncsCategoryId.MISSED_CALL) R.string.wear_contacts_call_missed
                    else R.string.wear_contacts_call_received
                )
                HistoryRow(it.timestampMs,
                    getString(R.string.wear_contacts_call_ancs_fmt, kind, format.format(Date(it.timestampMs))), null)
            }
            (pbapRows + ancsRows).sortedByDescending { it.timestamp }
        }
        val hfpStrings = if (hfp.reason != HfpDiagnosticReason.NONE) {
            WearDiagnostics.hfpStrings(hfp.reason)
        } else {
            com.gw7.netbridge.diagnostics.DiagnosticStrings(WearDiagnostics.hfpStateLabelRes(hfp.state))
        }
        WatchPage {
            item("title") { WatchHeading(stringResource(R.string.wear_contacts_calls_heading), pageTitle = true) }
            item("sync") {
                WatchAction(
                    stringResource(R.string.wear_contacts_sync_pbap),
                    detail = pbapStatus.ifBlank { null },
                    glyph = WatchGlyph.Sync,
                    enabled = !syncing,
                    primary = true
                ) {
                    if (canUseBluetooth()) pullCallHistory(manual = true)
                    else requestBluetooth.launch(Manifest.permission.BLUETOOTH_CONNECT)
                }
            }
            if (history.isEmpty()) item("empty") {
                WatchDetail(stringResource(R.string.wear_contacts_no_calls), centered = true)
            }
            items(history.size) { index ->
                val row = history[index]
                WatchPanel {
                    Text(row.title, style = MaterialTheme.typography.body1)
                    row.detail?.let { WatchDetail(it) }
                }
            }
            item("logging") { WatchSwitch(stringResource(R.string.wear_contacts_ancs_call_log), state.enabled, change = { calls.setEnabled(it) }) }
            if (needsCallLogPermission) item("permission") {
                WatchAction(stringResource(R.string.wear_contacts_allow_call_log), glyph = WatchGlyph.Settings) {
                    val missing = SystemCallLogMirror.missingPermissions(this@ContactsAndCallsActivity)
                    if (missing.isNotEmpty()) requestCallLogPermission.launch(missing.toTypedArray())
                }
            }
            if (history.isNotEmpty()) item("clear") {
                WatchAction(stringResource(R.string.wear_contacts_clear_log), glyph = WatchGlyph.Delete) { calls.clear() }
            }
            item("diagnostics") {
                val hfpTitle = stringResource(R.string.wear_contacts_hfp_status, stringResource(hfpStrings.titleRes))
                val hint = hfpStrings.hintRes?.let { stringResource(it) }
                WatchDetail(listOfNotNull(hfpTitle, hint, callLogStatus, stringResource(R.string.wear_contacts_pbap_hint))
                    .filter(String::isNotBlank).joinToString("\n"))
            }
            item("back") { WatchAction(stringResource(R.string.wear_contacts), glyph = WatchGlyph.Back, onClick = back) }
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        updateCallLogStatus()
        if (SystemCallLogMirror.missingPermissions(this).isEmpty() && calls.state.value.pbapEntries.isNotEmpty()) {
            scope.launch { CallEventLogStore.mirrorSavedPbapHistory(this@ContactsAndCallsActivity) }
        }
        refreshContacts(backfill = true)
        pullCallHistory()
    }

    override fun onPause() {
        foreground = false
        historyJob?.cancel()
        super.onPause()
    }

    private fun canUseBluetooth() = android.os.Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun formatContactsCallsDiagnostic(reason: ContactsCallsDiagnosticReason): String {
        val strings = WearDiagnostics.contactsCallsStrings(reason)
        return listOfNotNull(getString(strings.titleRes), strings.hintRes?.let(::getString))
            .joinToString("\n")
    }

    private fun updateCallLogStatus() {
        val missing = SystemCallLogMirror.missingPermissions(this)
        val writeCallLogGranted = Manifest.permission.WRITE_CALL_LOG !in missing
        val summary = calls.mirrorSummary.value?.takeIf { it.permissionGranted && missing.isEmpty() }
        needsCallLogPermission = missing.isNotEmpty()
        callLogStatus = buildString {
            append(
                getString(
                    R.string.wear_contacts_call_log_prefix,
                    getString(
                        if (writeCallLogGranted) R.string.wear_contacts_call_log_write_ok
                        else R.string.wear_contacts_call_log_write_missing
                    )
                )
            )
            if (Manifest.permission.READ_CALL_LOG in missing) {
                append(getString(R.string.wear_contacts_call_log_read_missing))
            }
            if (missing.isNotEmpty()) {
                append('\n').append(formatContactsCallsDiagnostic(ContactsCallsDiagnosticReason.MISSING_CALL_LOG_PERMISSION))
            }
            if (summary != null) {
                append('\n').append(getString(R.string.wear_contacts_call_log_added, summary.inserted))
                val errorReason = when (summary.error) {
                    SystemCallLogMirror.Error.ACCESS_DENIED -> ContactsCallsDiagnosticReason.CALL_LOG_ACCESS_DENIED
                    SystemCallLogMirror.Error.QUERY_FAILED -> ContactsCallsDiagnosticReason.CALL_LOG_QUERY_FAILED
                    SystemCallLogMirror.Error.INSERT_FAILED -> ContactsCallsDiagnosticReason.CALL_LOG_INSERT_FAILED
                    null -> null
                }
                errorReason?.let { append('\n').append(formatContactsCallsDiagnostic(it)) }
            }
        }
    }

    private fun pullCallHistory(manual: Boolean = false) {
        if (!foreground || !canUseBluetooth() || getSystemService(PowerManager::class.java)?.isInteractive != true) return
        if (historyJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (!manual && lastHistoryAttempt?.let { now - it < 10_000 } == true) return
        historyJob?.cancel()
        historyJob = scope.launch {
            try {
                lastHistoryAttempt = SystemClock.elapsedRealtime()
                syncing = true
                pbapStatus = getString(R.string.wear_contacts_pbap_syncing)
                val total = CallEventLogStore.syncPbapIfInteractive(this@ContactsAndCallsActivity)
                pbapStatus = when (total) {
                    null -> getString(R.string.wear_contacts_pbap_wake_screen)
                    0 -> getString(R.string.wear_contacts_pbap_empty)
                    else -> getString(R.string.wear_contacts_pbap_count, total)
                }
            } catch (e: CancellationException) {
                if (historyJob === coroutineContext[Job]) pbapStatus = ""
                throw e
            } catch (e: HistoryException) {
                val reason = when (e.reason) {
                    HistoryFailure.NO_BOND -> ContactsCallsDiagnosticReason.PBAP_NO_BOND
                    HistoryFailure.BLUETOOTH -> ContactsCallsDiagnosticReason.PBAP_BLUETOOTH_ERROR
                    HistoryFailure.TIMEOUT -> ContactsCallsDiagnosticReason.PBAP_TIMEOUT
                    HistoryFailure.OBEX -> ContactsCallsDiagnosticReason.PBAP_OBEX_REJECTED
                    HistoryFailure.INVALID_RESPONSE -> ContactsCallsDiagnosticReason.PBAP_INVALID_RESPONSE
                    HistoryFailure.STORAGE -> ContactsCallsDiagnosticReason.PBAP_STORAGE_ERROR
                }
                pbapStatus = if (e.reason == HistoryFailure.OBEX && e.response != null) {
                    val response = checkNotNull(e.response)
                    val detail = getString(
                        R.string.wear_contacts_pbap_obex_detail,
                        response.operation,
                        response.code.toString(16)
                    )
                    val strings = WearDiagnostics.contactsCallsStrings(reason)
                    val hint = strings.hintRes?.let(::getString)
                    listOfNotNull(detail, hint).joinToString("\n")
                } else {
                    formatContactsCallsDiagnostic(reason)
                }
            } catch (_: Exception) {
                pbapStatus = getString(R.string.wear_contacts_pbap_generic_error)
            } finally {
                if (historyJob === coroutineContext[Job]) syncing = false
            }
        }
    }

    private fun refreshContacts(backfill: Boolean = false) {
        val canWrite = applier.hasWritePermission() &&
            checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        needsContactPermission = !canWrite
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    if (backfill) applier.syncProvider()
                    applier.contacts()
                }.getOrNull()
            }
            contactStatus = buildString {
                append(
                    if (loaded == null) getString(R.string.wear_contacts_read_error)
                    else getString(R.string.wear_contacts_count, loaded.size)
                )
                if (!canWrite) {
                    append('\n').append(formatContactsCallsDiagnostic(ContactsCallsDiagnosticReason.MISSING_CONTACTS_PERMISSION))
                }
            }
            contacts = loaded.orEmpty().sortedBy { it.displayName.lowercase() }
        }
    }

    private fun contactRows(query: String) = contacts.flatMap { contact ->
        val nameMatches = contact.displayName.contains(query, ignoreCase = true)
        if (contact.phones.isEmpty() && nameMatches) listOf(ContactRow(contact.displayName, null))
        else contact.phones.filter { nameMatches || it.number.contains(query) }
            .map { ContactRow(contact.displayName, it.number) }
    }

    private fun dial(number: String) {
        BleCentralKeepAliveService.notifyWatchDialClicked(packageName, number)
        BleCentralKeepAliveService.notifyOutgoingCallUiActivity(packageName)
        runCatching { startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))) }
            .onFailure { Toast.makeText(this, getString(R.string.wear_contacts_dial_unavailable), Toast.LENGTH_SHORT).show() }
    }

    private data class ContactRow(val name: String, val number: String?)

    private data class HistoryRow(val timestamp: Long, val title: String, val detail: String?)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
