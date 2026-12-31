package com.gw7.netbridge.health.sensors

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.ipc.HealthCapabilities
import com.gw7.netbridge.health.ipc.HealthClientException
import com.gw7.netbridge.health.measure.messageResource
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.R
import com.gw7.netbridge.ui.WatchListAction
import com.gw7.netbridge.health.measure.LiveMeasurementStage
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchGlyph
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchExpressivePage
import com.gw7.netbridge.ui.WatchSwitch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Manual foreground-only 25 Hz multi-channel (Green/Red/IR) PPG capture screen.
 * Requires explicit consent confirmation before any sensor stream starts.
 */
class PpgOnDemandActivity : ComponentActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val client by lazy { HealthPlatformClient(this) }
    private val store by lazy { HealthRecordStore(this) }

    private var activeJob: Job? = null
    private var caps by mutableStateOf<HealthCapabilities?>(null)
    private var healthEnabled by mutableStateOf(false)
    private var consented by mutableStateOf(false)
    private var progress by mutableStateOf<PpgOnDemandProgress?>(null)
    private var statusMessage by mutableStateOf<String?>(null)
    private var permissionRefresh by mutableStateOf(0)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        permissionRefresh++
        statusMessage = if (result.isNotEmpty() && result.values.all { it }) {
            getString(R.string.health_feature_permission_start)
        } else {
            getString(R.string.health_feature_permission_denied)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        consented = PpgOnDemandSession.hasConsent(this)
        setContent {
            NetBridgeWearTheme {
                Screen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        consented = PpgOnDemandSession.hasConsent(this)
        permissionRefresh++
        scope.launch {
            healthEnabled = runCatching { store.settings().enabled }.getOrDefault(false)
            caps = runCatching { client.capabilities() }.getOrNull()
        }
    }

    override fun onPause() {
        stopCapture(getString(R.string.wear_ppg_status_stopped))
        super.onPause()
    }

    override fun onDestroy() {
        stopCapture(null)
        scope.cancel()
        super.onDestroy()
    }

    private fun startCapture() {
        if (activeJob?.isActive == true) return
        val currentCaps = caps ?: return
        val tracker = PpgOnDemandSession.resolveTracker(currentCaps) ?: run {
            statusMessage = getString(R.string.wear_ppg_status_unavailable)
            return
        }
        val missing = HealthPermissions.missingFor(this, tracker, SensorSource.SAMSUNG)
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        statusMessage = getString(R.string.wear_ppg_status_hold_still, PpgOnDemandCollector.DEFAULT_DURATION_SEC)
        progress = PpgOnDemandProgress(0, PpgOnDemandCollector.DEFAULT_DURATION_SEC, 0, null, null, null)
        activeJob = scope.launch {
            try {
                val record = PpgOnDemandSession.run(
                    context = this@PpgOnDemandActivity,
                    client = client,
                    store = store,
                    durationSec = PpgOnDemandCollector.DEFAULT_DURATION_SEC,
                    onProgress = { p -> progress = p },
                )
                val frames = record.values["frames"]?.toInt() ?: 0
                statusMessage = getString(R.string.wear_ppg_status_saved, frames)
            } catch (_: CancellationException) {
                // Handled by stopCapture
            } catch (e: HealthClientException) {
                statusMessage = getString(e.messageResource())
            } catch (_: Exception) {
                statusMessage = getString(R.string.wear_ppg_status_error)
            } finally {
                progress = null
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun stopCapture(reason: String?) {
        if (activeJob?.isActive == true) {
            activeJob?.cancel()
            if (reason != null) statusMessage = reason
        }
        activeJob = null
        progress = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @Composable
    private fun Screen() {
        LaunchedEffect(permissionRefresh) {
            healthEnabled = runCatching { store.settings().enabled }.getOrDefault(false)
        }
        val running = progress != null
        val tracker = caps?.let { PpgOnDemandSession.resolveTracker(it) }
        val policyBlocked = client.policyBlocked()
        val canStart = healthEnabled && consented && tracker != null && !policyBlocked && !running

        WatchExpressivePage {
            item { WatchHeading(getString(R.string.wear_ppg_title), pageTitle = true) }

            if (running) {
                val p = progress!!
                item {
                    LiveMeasurementStage(
                        key = "ppg",
                        value = getString(R.string.wear_ppg_elapsed_fmt, p.elapsedSec, p.targetSec),
                        caption = getString(R.string.wear_ppg_frames, p.frames),
                        fraction = (p.frames.toFloat() /
                            (p.targetSec * PpgOnDemandCollector.SAMPLE_RATE_HZ).coerceAtLeast(1)).coerceIn(0f, 1f)
                    )
                }
                item {
                    WatchListAction(getString(R.string.wear_workout_cancel), glyph = WatchGlyph.Stop, primary = true) { stopCapture(getString(R.string.wear_ppg_status_cancelled)) }
                }
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        ChannelStat("G", p.lastGreen, Color(0xFF38D9A9))
                        ChannelStat("R", p.lastRed, Color(0xFFFF5C7A))
                        ChannelStat("IR", p.lastIr, Color(0xFFB4C9FF))
                    }
                }
            } else {
                item {
                    WatchSwitch(
                        label = getString(R.string.wear_ppg_allow_switch),
                        checked = consented,
                        detail = getString(R.string.wear_ppg_allow_detail),
                        change = { next ->
                            consented = next
                            PpgOnDemandSession.setConsent(this@PpgOnDemandActivity, next)
                        },
                    )
                }
                item {
                    val detail = when {
                        !healthEnabled -> getString(R.string.wear_ppg_hint_enable_health)
                        policyBlocked -> getString(R.string.wear_ppg_hint_samsung_dev)
                        caps == null -> getString(R.string.wear_ppg_hint_checking)
                        tracker == null -> getString(R.string.wear_ppg_hint_unsupported)
                        !consented -> getString(R.string.wear_ppg_hint_consent)
                        else -> getString(R.string.wear_ppg_hint_ready, PpgOnDemandCollector.DEFAULT_DURATION_SEC)
                    }
                    WatchListAction(
                        label = getString(R.string.wear_ppg_start),
                        glyph = WatchGlyph.Play,
                        detail = detail,
                        primary = canStart,
                        enabled = canStart,
                        onClick = { startCapture() },
                    )
                }
            }

            statusMessage?.let { msg ->
                item { WatchDetail(msg, centered = true) }
            }

            item {
                WatchDetail(
                    getString(R.string.wear_ppg_disclaimer),
                    centered = true,
                )
            }
        }
    }

    @Composable
    private fun ChannelStat(label: String, value: Int?, color: Color) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, style = MaterialTheme.typography.caption2, color = color, fontWeight = FontWeight.SemiBold)
            Text(
                value?.toString() ?: "--",
                style = MaterialTheme.typography.caption2,
                color = MaterialTheme.colors.onSurface,
                textAlign = TextAlign.Center,
            )
        }
    }
}
