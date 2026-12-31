package com.gw7.netbridge.feature

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import com.gw7.netbridge.R
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.ui.WatchAction
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchGlyph
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchPage

class FindPhoneActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val find = FeatureSuite.get(this).find
        setContent {
            NetBridgeWearTheme {
                val state by find.state.collectAsState()
                WatchPage {
                    item { WatchHeading(stringResource(R.string.feature_find_phone), pageTitle = true) }
                    item { WatchDetail(stringResource(R.string.feature_find_duration), centered = true) }
                    item {
                        WatchAction(stringResource(R.string.feature_find_both),
                            glyph = WatchGlyph.FindPhone, enabled = !state.phonePending, primary = true) {
                            find.findPhone(3, durationSec = 5)
                        }
                    }
                    item {
                        WatchAction(stringResource(R.string.feature_find_sound), glyph = WatchGlyph.Bell,
                            enabled = !state.phonePending) {
                            find.findPhone(1, durationSec = 5)
                        }
                    }
                    item {
                        WatchAction(stringResource(R.string.feature_find_vibration), glyph = WatchGlyph.Pulse,
                            enabled = !state.phonePending) {
                            find.findPhone(2, durationSec = 5)
                        }
                    }
                    if (state.phonePending || state.phoneStatus != null) {
                        item { FeatureStatusRow(state.phonePending, state.phoneStatus) }
                    }
                    item {
                        WatchAction(stringResource(R.string.feature_find_stop_phone), glyph = WatchGlyph.Stop,
                            onClick = find::stopFindPhone)
                    }
                }
            }
        }
    }
}
