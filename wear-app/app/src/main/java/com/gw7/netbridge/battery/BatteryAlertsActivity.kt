package com.gw7.netbridge.battery

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.Text
import com.gw7.netbridge.R
import com.gw7.netbridge.ancs.AncsNotificationPoster
import com.gw7.netbridge.feature.FeatureSuite
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.ui.WatchAction
import com.gw7.netbridge.ui.WatchArcValue
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchGlyph
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchPage
import com.gw7.netbridge.ui.WatchPanel
import com.gw7.netbridge.ui.WatchSwitch

class BatteryAlertsActivity : ComponentActivity() {
    private var granted by mutableStateOf(true)
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }

    override fun onResume() {
        super.onResume()
        granted = AncsNotificationPoster.canPostNotifications(this)
        FeatureSuite.get(this).requestPhoneBatteryRefresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val suite = FeatureSuite.get(this)
        val alerts = suite.batteryAlerts
        setContent {
            var enabled by remember { mutableStateOf(alerts.enabled) }
            var limits by remember { mutableStateOf(alerts.limits) }
            val level by suite.phoneBattery.collectAsState()
            val charging by suite.phoneBatteryCharging.collectAsState()
            NetBridgeWearTheme {
                WatchPage {
                    item("title") { WatchHeading(stringResource(R.string.iphone_battery), pageTitle = true) }
                    item("level") {
                        WatchArcValue(
                            value = level?.let { "$it%" } ?: "—",
                            caption = when {
                                level == null -> stringResource(R.string.feature_unavailable)
                                charging -> stringResource(R.string.wear_iphone_battery_charging)
                                else -> stringResource(R.string.iphone_battery)
                            },
                            fraction = level?.let { it / 100f }
                        )
                    }
                    item("alerts") {
                        WatchSwitch(stringResource(R.string.wear_feature_notifications), enabled) {
                            enabled = it
                            alerts.enabled = it
                            if (it && !granted) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                    if (enabled && !granted) {
                        item("permission") {
                            WatchAction(stringResource(R.string.wear_grant_notifications), glyph = WatchGlyph.Bell) {
                                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                    }
                    item("low") {
                        BatteryThreshold(stringResource(R.string.iphone_battery_low), limits.low, 1 until limits.high) {
                            limits = limits.copy(low = it)
                            alerts.limits = limits
                        }
                    }
                    item("high") {
                        BatteryThreshold(stringResource(R.string.iphone_battery_high), limits.high, (limits.low + 1)..100) {
                            limits = limits.copy(high = it)
                            alerts.limits = limits
                        }
                    }
                    item("reset") {
                        WatchAction(stringResource(R.string.iphone_battery_reset), glyph = WatchGlyph.Reconnect) {
                            limits = BatteryLimits()
                            alerts.limits = limits
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BatteryThreshold(label: String, value: Int, range: IntRange, onChange: (Int) -> Unit) {
    WatchPanel {
        WatchDetail(label, centered = true)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { onChange(value - 1) }, enabled = value > range.first, modifier = Modifier.size(44.dp)) {
                Text("−")
            }
            Text("$value%", Modifier.weight(1f), textAlign = TextAlign.Center, maxLines = 1)
            Button(onClick = { onChange(value + 1) }, enabled = value < range.last, modifier = Modifier.size(44.dp)) {
                Text("+")
            }
        }
    }
}
