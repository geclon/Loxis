package com.gw7.netbridge.feature

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.gw7.netbridge.R
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.ui.WatchAction
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchGlyph
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchPage
import com.gw7.netbridge.ui.WatchPanel
import com.gw7.netbridge.ui.WatchSwitch

class FeatureToolsActivity : ComponentActivity() {
    private val suite by lazy { FeatureSuite.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { NetBridgeWearTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        suite.quiet.refreshWatchFocus()
    }

    @Composable
    private fun Screen() {
        val clipboard by suite.clipboard.state.collectAsState()
        var expanded by remember(clipboard.receivedText) { mutableStateOf(false) }
        val quiet by suite.quiet.state.collectAsState()
        val forwarding by suite.notifications.settings.collectAsState()

        WatchPage {
            item { WatchHeading(stringResource(R.string.feature_tools), pageTitle = true) }

            item { Heading(R.string.feature_clipboard) }
            item {
                WatchAction(
                    stringResource(R.string.feature_clipboard_send), glyph = WatchGlyph.Send,
                    enabled = !clipboard.sending, onClick = suite.clipboard::sendFromClipboard
                )
            }
            val limit = clipboard.limitExceeded
            when {
                limit != null -> item {
                    WatchDetail(if (limit == FeatureClipboard.LEGACY) stringResource(R.string.feature_clipboard_legacy)
                        else stringResource(R.string.feature_clipboard_limit, limit))
                }
                clipboard.cancelled -> item { WatchDetail(stringResource(R.string.feature_clipboard_stopped)) }
                clipboard.sending && clipboard.count > 1 -> {
                    item { WatchDetail("${clipboard.completed} / ${clipboard.count}") }
                    item { Action(R.string.feature_clipboard_cancel, glyph = WatchGlyph.Stop, action = suite.clipboard::cancel) }
                }
                else -> item { FeatureStatusRow(clipboard.sending, clipboard.sendStatus, emptyLabel = R.string.feature_clipboard_empty) }
            }
            clipboard.receivedText?.let { received ->
                item {
                    WatchPanel {
                        Text(received, maxLines = if (expanded) Int.MAX_VALUE else 4,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.body2,
                            color = MaterialTheme.colors.onSurface)
                    }
                }
                item {
                    WatchAction(stringResource(R.string.feature_clipboard_copy), glyph = WatchGlyph.Clipboard,
                        primary = true, onClick = ::copyReceived)
                }
                if (received.length > 40 || received.contains('\n')) {
                    item {
                        Action(if (expanded) R.string.feature_clipboard_less else R.string.feature_clipboard_more) {
                            expanded = !expanded
                        }
                    }
                }
                item { Action(R.string.feature_clipboard_clear, glyph = WatchGlyph.Delete, action = suite.clipboard::clearReceived) }
            }

            item { Heading(R.string.wear_feature_focus) }
            item { Toggle(R.string.feature_quiet, quiet.quietEnabled, suite.quiet::setQuietEnabled) }
            item {
                WatchDetail(stringResource(R.string.feature_focus,
                    stringResource(focusLabel(quiet.phoneFocusStatus)), stringResource(focusLabel(quiet.watchFocusStatus))))
            }
            item { FeatureStatusRow(quiet.syncing, quiet.syncStatus) }
            item {
                WatchAction(
                    label = stringResource(R.string.feature_dnd_access),
                    detail = stringResource(if (quiet.dndAccessGranted) R.string.feature_dnd_granted
                        else R.string.feature_dnd_not_granted),
                    glyph = WatchGlyph.Shield
                ) {
                    runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
                        .onFailure { showStatus(FeatureStatus.UNAVAILABLE) }
                }
            }

            item { Heading(R.string.wear_feature_notifications) }
            item { Toggle(R.string.feature_forward, forwarding.enabled, suite.notifications::setEnabled) }
            item { Toggle(R.string.feature_forward_content, forwarding.shareContent, suite.notifications::setShareContent) }
            item { Toggle(R.string.feature_forward_health, forwarding.samsungHealth, suite.notifications::setSamsungHealth) }
            item { Toggle(R.string.feature_forward_apps, forwarding.allApps, suite.notifications::setAllApps) }
        }
    }

    private fun copyReceived() = showStatus(suite.clipboard.copyReceivedToClipboard())

    private fun showStatus(status: FeatureStatus) {
        Toast.makeText(this, status.label(), Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun Heading(@StringRes label: Int) = WatchHeading(stringResource(label))

@Composable
private fun Action(@StringRes label: Int, glyph: WatchGlyph? = null, enabled: Boolean = true, action: () -> Unit) {
    WatchAction(stringResource(label), glyph = glyph, enabled = enabled, onClick = action)
}

@Composable
private fun Toggle(@StringRes label: Int, checked: Boolean, change: (Boolean) -> Unit) {
    WatchSwitch(stringResource(label), checked, change = change)
}

@Composable
internal fun FeatureStatusRow(pending: Boolean, status: FeatureStatus?, @StringRes emptyLabel: Int = R.string.feature_invalid) {
    val label = when {
        pending -> R.string.feature_pending
        status == FeatureStatus.INVALID -> emptyLabel
        else -> status?.label()
    }
    if (label != null) WatchDetail(stringResource(label))
}

private fun focusLabel(focus: Int) = when (focus) {
    1 -> R.string.feature_focus_off
    2 -> R.string.feature_focus_on
    else -> R.string.feature_focus_unknown
}

private fun FeatureStatus.label() = when (this) {
    FeatureStatus.OK -> R.string.feature_ok
    FeatureStatus.INVALID -> R.string.feature_invalid
    FeatureStatus.BUSY -> R.string.feature_busy
    FeatureStatus.DENIED -> R.string.feature_denied
    FeatureStatus.UNAVAILABLE -> R.string.feature_unavailable
    FeatureStatus.NOT_FOUND -> R.string.feature_not_found
    FeatureStatus.FAILED -> R.string.feature_failed
}
