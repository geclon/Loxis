package com.gw7.netbridge.contacts

import android.Manifest
import android.content.res.ColorStateList
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.content.pm.PackageManager
import android.widget.EditText
import android.widget.LinearLayout
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import android.widget.Button
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.widget.doAfterTextChanged
import androidx.compose.ui.graphics.toArgb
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
import com.gw7.netbridge.ui.bridgeColors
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
import kotlin.math.roundToInt

class ContactsAndCallsActivity : ComponentActivity() {
    private val scope = MainScope()
    private val applier by lazy { ContactSyncApplier(this) }
    private val calls by lazy { CallEventLogStore.get(this) }
    private var contacts = emptyList<SyncedContact>()
    private lateinit var count: TextView
    private lateinit var permission: Button
    private lateinit var search: EditText
    private lateinit var contactList: ContactAdapter
    private lateinit var pbapButton: Button
    private lateinit var pbapStatus: TextView
    private lateinit var callLogPermission: Button
    private lateinit var callLogStatus: TextView
    private var historyJob: Job? = null
    private var foreground = false
    private var lastHistoryAttempt: Long? = null
    private val requestBluetooth = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) pullCallHistory(manual = true)
        else pbapStatus.text = formatContactsCallsDiagnostic(ContactsCallsDiagnosticReason.MISSING_BLUETOOTH_CONNECT)
    }
    private var refreshJob: kotlinx.coroutines.Job? = null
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
        val round = resources.configuration.isScreenRound
        val side = (resources.displayMetrics.widthPixels * if (round) 0.13f else 0.06f).roundToInt()
        val cap = (resources.displayMetrics.heightPixels * if (round) 0.15f else 0.08f).roundToInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        fun addControl(view: View) {
            column.addView(view, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(7) })
        }
        column.addView(TextView(this).apply {
            text = getString(R.string.wear_contacts)
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            isAccessibilityHeading = true
            setTextColor(bridgeColors.onBackground.toArgb())
            setPadding(0, 0, 0, dp(10))
        })
        count = detailLabel()
        column.addView(count)
        permission = contactAction(getString(R.string.wear_contacts_allow_write)) {
            requestPermission.launch(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS))
        }
        addControl(permission)
        column.addView(detailLabel().apply {
            text = getString(R.string.wear_contacts_calls_heading)
            setTextColor(bridgeColors.secondary.toArgb())
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(13), 0, dp(3))
            isAccessibilityHeading = true
        })
        val hfp = detailLabel()
        column.addView(hfp)
        val toggle = Switch(this).apply {
            text = getString(R.string.wear_contacts_ancs_call_log)
            setTextColor(bridgeColors.onSurface.toArgb())
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(10), dp(13), dp(10))
            switchPadding = dp(8)
            minimumHeight = dp(48)
            background = rowBackground()
            thumbTintList = checkedColor(bridgeColors.primary.toArgb(), bridgeColors.onSurfaceVariant.toArgb())
            trackTintList = checkedColor(0xFF446D62.toInt(), 0xFF3E4B55.toInt())
            setOnClickListener { calls.setEnabled(isChecked) }
        }
        addControl(toggle)
        pbapButton = contactAction(getString(R.string.wear_contacts_sync_pbap), emphasized = true) {
            if (canUseBluetooth()) pullCallHistory(manual = true)
            else requestBluetooth.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
        addControl(pbapButton)
        pbapStatus = detailLabel()
        column.addView(pbapStatus)
        column.addView(detailLabel().apply {
            text = getString(R.string.wear_contacts_pbap_hint)
        })
        callLogStatus = detailLabel()
        column.addView(callLogStatus)
        callLogPermission = contactAction(getString(R.string.wear_contacts_allow_call_log)) {
            val missing = SystemCallLogMirror.missingPermissions(this@ContactsAndCallsActivity)
            if (missing.isNotEmpty()) requestCallLogPermission.launch(missing.toTypedArray())
        }
        addControl(callLogPermission)
        addControl(contactAction(getString(R.string.wear_contacts_clear_log)) { calls.clear() })
        val history = detailLabel()
        column.addView(history)
        search = EditText(this).apply {
            hint = getString(R.string.wear_contacts_search_hint)
            isSingleLine = true
            minimumHeight = dp(48)
            setTextColor(bridgeColors.onSurface.toArgb())
            setHintTextColor(bridgeColors.onSurfaceVariant.toArgb())
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = rowBackground()
            doAfterTextChanged { showContacts(it.toString()) }
        }
        addControl(search)
        contactList = ContactAdapter()
        setContentView(ListView(this).apply {
            setBackgroundColor(bridgeColors.background.toArgb())
            setPadding(side, cap, side, cap)
            clipToPadding = false
            divider = null
            dividerHeight = dp(4)
            isVerticalScrollBarEnabled = true
            addHeaderView(column, null, false)
            itemsCanFocus = true
            adapter = contactList
            setOnItemClickListener { _, _, position, _ ->
                contactList.getItem(position - headerViewsCount).number?.let(::dial)
            }
        })
        scope.launch { ContactSyncApplier.changes.drop(1).collect { refreshContacts() } }
        scope.launch { calls.mirrorSummary.collect { updateCallLogStatus() } }
        scope.launch {
            HfpAutoConnectStateStore.snapshot.collect { snap ->
                val strings = if (snap.reason != HfpDiagnosticReason.NONE) {
                    WearDiagnostics.hfpStrings(snap.reason)
                } else {
                    com.gw7.netbridge.diagnostics.DiagnosticStrings(WearDiagnostics.hfpStateLabelRes(snap.state))
                }
                val title = getString(strings.titleRes)
                val hint = strings.hintRes?.let { "\n${getString(it)}" }.orEmpty()
                hfp.text = getString(R.string.wear_contacts_hfp_status, title) + hint
            }
        }
        scope.launch {
            calls.state.collect { state ->
                toggle.isChecked = state.enabled
                val format = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                val pbapRows = state.pbapEntries.map {
                    val kind = getString(when (it.kind) {
                        CallKind.MISSED -> R.string.wear_contacts_call_missed
                        CallKind.RECEIVED -> R.string.wear_contacts_call_received
                        CallKind.DIALED -> R.string.wear_contacts_call_dialed
                    })
                    val caller = listOfNotNull(it.name, it.number).distinct().joinToString(" · ")
                    it.timestampMs to listOf(kind, caller, format.format(Date(it.timestampMs)))
                        .filter(String::isNotEmpty).joinToString(" · ")
                }
                val ancsRows = state.entries.map {
                    val kind = getString(
                        if (it.category == AncsCategoryId.MISSED_CALL) R.string.wear_contacts_call_missed
                        else R.string.wear_contacts_call_received
                    )
                    it.timestampMs to getString(R.string.wear_contacts_call_ancs_fmt, kind, format.format(Date(it.timestampMs)))
                }
                history.text = (pbapRows + ancsRows).sortedByDescending { it.first }
                    .joinToString("\n") { it.second }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun contactAction(title: String, emphasized: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        setPadding(dp(13), dp(10), dp(13), dp(10))
        setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(bridgeColors.onSurfaceVariant.toArgb(),
                (if (emphasized) bridgeColors.primary else bridgeColors.onSurface).toArgb())
        ))
        backgroundTintList = null
        background = rowBackground(if (emphasized) 0xFF203632.toInt() else bridgeColors.surface.toArgb())
        stateListAnimator = null
        setOnClickListener { action() }
    }

    private fun checkedColor(checked: Int, unchecked: Int) = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(checked, unchecked)
    )

    private fun detailLabel() = TextView(this).apply {
        textSize = 13f
        setTextColor(bridgeColors.onSurfaceVariant.toArgb())
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun rowBackground(color: Int = bridgeColors.surface.toArgb()): RippleDrawable {
        val fill = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(color)
        }
        return RippleDrawable(ColorStateList.valueOf(bridgeColors.primary.copy(alpha = .25f).toArgb()), fill, null)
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
        callLogPermission.visibility = if (missing.isEmpty()) View.GONE else View.VISIBLE
        callLogStatus.text = buildString {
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
                pbapButton.isEnabled = false
                pbapStatus.text = getString(R.string.wear_contacts_pbap_syncing)
                val total = CallEventLogStore.syncPbapIfInteractive(this@ContactsAndCallsActivity)
                pbapStatus.text = when (total) {
                    null -> getString(R.string.wear_contacts_pbap_wake_screen)
                    0 -> getString(R.string.wear_contacts_pbap_empty)
                    else -> getString(R.string.wear_contacts_pbap_count, total)
                }
            } catch (e: CancellationException) {
                if (historyJob === coroutineContext[Job]) pbapStatus.text = ""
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
                pbapStatus.text = if (e.reason == HistoryFailure.OBEX && e.response != null) {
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
                pbapStatus.text = getString(R.string.wear_contacts_pbap_generic_error)
            } finally {
                if (historyJob === coroutineContext[Job]) pbapButton.isEnabled = true
            }
        }
    }

    private fun refreshContacts(backfill: Boolean = false) {
        if (!::contactList.isInitialized) return
        val canWrite = applier.hasWritePermission() &&
            checkSelfPermission(Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        permission.visibility = if (canWrite) android.view.View.GONE else android.view.View.VISIBLE
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    if (backfill) applier.syncProvider()
                    applier.contacts()
                }.getOrNull()
            }
            count.text = buildString {
                append(
                    if (loaded == null) getString(R.string.wear_contacts_read_error)
                    else getString(R.string.wear_contacts_count, loaded.size)
                )
                if (!canWrite) {
                    append('\n').append(formatContactsCallsDiagnostic(ContactsCallsDiagnosticReason.MISSING_CONTACTS_PERMISSION))
                }
            }
            contacts = loaded.orEmpty().sortedBy { it.displayName.lowercase() }
            showContacts(search.text.toString())
        }
    }

    private fun showContacts(query: String) {
        val rows = contacts.flatMap { contact ->
            val nameMatches = contact.displayName.contains(query, ignoreCase = true)
            if (contact.phones.isEmpty() && nameMatches) listOf(ContactRow(contact.displayName, null))
            else contact.phones.filter { nameMatches || it.number.contains(query) }
                .map { ContactRow(contact.displayName, it.number) }
        }
        contactList.update(rows)
    }

    private fun dial(number: String) {
        BleCentralKeepAliveService.notifyWatchDialClicked(packageName, number)
        BleCentralKeepAliveService.notifyOutgoingCallUiActivity(packageName)
        runCatching { startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))) }
            .onFailure { Toast.makeText(this, getString(R.string.wear_contacts_dial_unavailable), Toast.LENGTH_SHORT).show() }
    }

    private data class ContactRow(val name: String, val number: String?)

    private inner class ContactAdapter : BaseAdapter() {
        private var rows = emptyList<ContactRow>()

        fun update(rows: List<ContactRow>) {
            this.rows = rows
            notifyDataSetChanged()
        }

        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = getItem(position)
            val label = (convertView as? TextView) ?: TextView(parent.context).apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                textSize = 14f
                minimumHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(bridgeColors.onSurface.toArgb())
                background = rowBackground()
            }
            label.text = row.number?.let { "${row.name}\n$it" } ?: row.name
            return label
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
