package com.gw7.netbridge.ancs

import android.app.KeyguardManager
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.material.Text
import com.gw7.netbridge.R
import com.gw7.netbridge.ui.*
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Local receipt metadata only; no card content, actions, remote commands or permission prompts. */
class NotificationHistoryActivity : ComponentActivity() {
    private val scope = MainScope()
    private val refresh = MutableStateFlow(0L)
    private val ancs by lazy { AncsClient.get(applicationContext) }
    private val locked get() = getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false ||
        getSystemService(PowerManager::class.java)?.isInteractive != true
    private var observer: Job? = null
    private var visible = false
    private var page by mutableStateOf(Page())
    private var pending by mutableStateOf<Pair<String, Change>?>(null)
    private var settingsOpen by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var failed by mutableStateOf(false)

    private data class Row(val id: String, val app: String, val received: Long)
    private data class Page(val peer: String? = null, val ready: Boolean = false,
        val enabled: Boolean = false, val rows: List<Row> = emptyList(), val loading: Boolean = true)
    private enum class Change { ENABLE, CLEAR, DISABLE }

    private val systemChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Drop the old view synchronously, including a pending destructive confirmation.
            page = Page()
            pending = null
            settingsOpen = false
            failed = false
            refresh.value++
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { NetBridgeWearTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(systemChanged, filter, Context.RECEIVER_EXPORTED)
        else registerReceiver(systemChanged, filter)
        observer = scope.launch {
            combine(ancs.state, WearNotificationHistory.changes, refresh) { _, _, _ -> Unit }
                .collectLatest {
                    while (isActive) {
                        val peer = if (locked) null else ancs.historyPeer()
                        if (page.peer != peer) {
                            page = Page()
                            pending = null
                            settingsOpen = false
                            failed = false
                        }
                        val next = if (peer == null) Page(loading = false) else withContext(Dispatchers.IO) {
                            val history = WearNotificationHistory.snapshot(applicationContext, peer)
                            val names = AncsNotificationStore.get(applicationContext).rulesForPhone(peer)?.apps
                                ?.associate { it.bundleId to it.displayName }.orEmpty()
                            Page(peer, history.available, history.enabled, history.entries.map {
                                Row(it.id, names[it.appId]?.takeIf(String::isNotBlank) ?: it.appId, it.receivedAtMillis)
                            }, loading = false)
                        }
                        if (locked || ancs.historyPeer() != peer) {
                            page = Page(loading = false)
                            pending = null
                            settingsOpen = false
                            if (peer != null) continue
                        } else page = next
                        // A visible list must expire even if the watch receives no new notifications.
                        val oldest = page.rows.minOfOrNull { it.received }
                        if (oldest == null) awaitCancellation()
                        delay((oldest + RETENTION_MS - System.currentTimeMillis()).coerceIn(1L, RETENTION_MS))
                    }
                }
        }
    }

    override fun onPause() {
        visible = false
        unregisterReceiver(systemChanged)
        observer?.cancel()
        page = Page()
        pending = null
        settingsOpen = false
        failed = false
        super.onPause()
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun change(peer: String, action: Change) {
        if (busy || !visible || locked || page.peer != peer || ancs.historyPeer() != peer) return
        pending = null
        busy = true
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    !locked && ancs.historyPeer() == peer && when (action) {
                        Change.CLEAR -> WearNotificationHistory.clear(applicationContext, peer)
                        else -> WearNotificationHistory.setEnabled(applicationContext, peer, action == Change.ENABLE)
                    }
                }
                if (visible && page.peer == peer) failed = !ok
                refresh.value++
            } finally { busy = false }
        }
    }

    @Composable private fun Screen() {
        val model = page
        val choice = pending?.takeIf { model.ready && it.first == model.peer }
        BackHandler(enabled = choice != null || settingsOpen) {
            if (choice != null) pending = null else settingsOpen = false
        }
        val dates = DateFormat.getLongDateFormat(this)
        val times = DateFormat.getTimeFormat(this)
        val zone = ZoneId.systemDefault()
        key(choice?.second, model.peer, settingsOpen) {
            WatchPage {
                item("title") { WatchHeading(stringResource(R.string.nh_title), pageTitle = true) }
                if (choice != null) {
                    val disabling = choice.second == Change.DISABLE
                    item("question") { WatchDetail(stringResource(if (disabling) R.string.nh_confirm_disable
                        else R.string.nh_confirm_clear), centered = true) }
                    item("cancel") { WatchAction(stringResource(R.string.nh_cancel), primary = true) { pending = null } }
                    item("confirm") { WatchAction(stringResource(if (disabling) R.string.nh_disable else R.string.nh_clear), glyph = WatchGlyph.Delete) {
                        change(choice.first, choice.second)
                    } }
                } else if (!model.ready) {
                    item("state") { WatchDetail(stringResource(if (model.loading) R.string.nh_loading
                        else if (model.peer == null) R.string.nh_peer else R.string.nh_unavailable), centered = true) }
                } else {
                    val peer = checkNotNull(model.peer)
                    if (!model.enabled || settingsOpen) {
                        item("note") { WatchDetail(stringResource(R.string.nh_notice)) }
                        if (failed) item("failed") { WatchDetail(stringResource(R.string.nh_error)) }
                        item("setting") {
                            WatchAction(
                                stringResource(if (model.enabled) R.string.nh_disable else R.string.nh_enable),
                                enabled = !busy, primary = !model.enabled
                            ) {
                                if (!model.enabled) change(peer, Change.ENABLE) else pending = peer to Change.DISABLE
                            }
                        }
                        if (model.enabled && model.rows.isNotEmpty()) item("clear") {
                            WatchAction(stringResource(R.string.nh_clear), glyph = WatchGlyph.Delete, enabled = !busy) {
                                pending = peer to Change.CLEAR
                            }
                        }
                        if (settingsOpen) item("back") {
                            WatchAction(stringResource(R.string.l_drop_back), glyph = WatchGlyph.Back) { settingsOpen = false }
                        }
                    } else {
                        item("manage") {
                            WatchAction(stringResource(R.string.wear_notification_history_settings), glyph = WatchGlyph.Settings) {
                                settingsOpen = true
                            }
                        }
                        if (model.rows.isEmpty()) item("empty") {
                            WatchDetail(stringResource(R.string.nh_empty), centered = true)
                        }
                        model.rows.groupBy { Instant.ofEpochMilli(it.received).atZone(zone).toLocalDate() }
                            .forEach { (day, rows) ->
                                item("day:$day") { WatchHeading(dates.format(Date(rows.first().received))) }
                                rows.forEach { row -> item("row:${row.id}") {
                                    WatchPanel {
                                        Column(Modifier.semantics(mergeDescendants = true) {}) {
                                            Text(row.app)
                                            WatchDetail(stringResource(R.string.nh_received, times.format(Date(row.received))))
                                        }
                                    }
                                } }
                            }
                    }
                }
            }
        }
    }

    private companion object { const val RETENTION_MS = 48L * 60 * 60 * 1000 }
}
