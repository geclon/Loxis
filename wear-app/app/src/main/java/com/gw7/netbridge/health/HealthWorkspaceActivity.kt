package com.gw7.netbridge.health

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import com.gw7.netbridge.health.background.*
import androidx.activity.compose.BackHandler
import com.gw7.netbridge.health.measure.MeasurementActivity
import com.gw7.netbridge.health.measure.MeasureIconBadge
import com.gw7.netbridge.health.measure.measureAccent
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.sync.HealthWatchSync
import com.gw7.netbridge.ui.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** All health controls are independent of the existing Bridge and notification settings. */
class HealthWorkspaceActivity : ComponentActivity() {
    private val scope = MainScope()
    private var prefs by mutableStateOf<HealthSettings?>(null)
    private var message by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var synced by mutableStateOf(false)
    private var candidate by mutableStateOf<String?>(null)
    private var revision by mutableIntStateOf(0)
    private val client by lazy { com.gw7.netbridge.health.ipc.HealthPlatformClient(this) }
    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        revision++
        message = if (it) "Permission granted." else "Permission was not granted."
        prefs?.takeIf { p -> p.background }?.let { configure(it) }
    }

    private fun has(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        setContent { NetBridgeWearTheme { Workspace() } }
    }

    override fun onResume() {
        super.onResume()
        revision++
        synced = HealthWatchSync.isEnabled(this)
        candidate = HealthWatchSync.candidatePeerId
        scope.launch {
            try {
                if (!busy) {
                    val store = HealthRecordStore(this@HealthWorkspaceActivity)
                    val current = store.settings()
                    prefs = current
                    if (current.enabled) {
                        syncPending(store, showStatus = false)
                        if (current.passive && HealthBackground.activityGranted(this@HealthWorkspaceActivity)) {
                            HealthBackground.reconcile(this@HealthWorkspaceActivity)
                        }
                    }
                }
            }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "Could not read local Health settings." }
        }
    }

    private suspend fun syncPending(store: HealthRecordStore, showStatus: Boolean) {
        val status = when {
            !HealthWatchSync.isEnabled(this) -> "Turn on iPhone sync first."
            HealthWatchSync.candidatePeerId == null -> "Connect your paired iPhone to sync."
            store.pending(1, HealthWatchSync.isRawExportEnabled(this)).isEmpty() -> "No new readings to sync."
            else -> { HealthWatchSync.syncNow(this); "Sync requested." }
        }
        if (showStatus) message = status
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun configure(next: HealthSettings) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (!next.enabled) {
                    HealthWatchSync.setEnabled(this@HealthWorkspaceActivity, false, null)
                    synced = false
                }
                message = HealthBackground.configure(this@HealthWorkspaceActivity, next)
                prefs = HealthRecordStore(this@HealthWorkspaceActivity).settings()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "Could not apply all Health settings. Reopen Health to check." }
            finally { busy = false }
        }
    }

    @Composable private fun Workspace() {
        val settings = prefs
        var confirmErase by remember { mutableStateOf(false) }
        var profile by remember { mutableStateOf<com.gw7.netbridge.health.sync.HealthUserProfile?>(null) }
        var capabilities by remember { mutableStateOf<com.gw7.netbridge.health.ipc.HealthCapabilities?>(null) }
        var page by remember { mutableStateOf("Health") }
        var editing by remember { mutableStateOf(false) }
        var todaySteps by remember { mutableIntStateOf(0) }
        LaunchedEffect(revision, settings?.enabled) {
            profile = HealthRecordStore(this@HealthWorkspaceActivity).profile()
            capabilities = runCatching { client.capabilities() }.getOrNull()
        }
        LaunchedEffect(page, revision, settings?.enabled) {
            todaySteps = runCatching { HealthRecordStore(this@HealthWorkspaceActivity).todaySteps() }.getOrDefault(0)
        }
        val grants = remember(revision) {
            Triple(has(Manifest.permission.ACTIVITY_RECOGNITION),
                HealthPermissions.missingFor(this@HealthWorkspaceActivity, HealthTrackers.HEART_RATE_CONTINUOUS).isEmpty(),
                Build.VERSION.SDK_INT < 33 || has(HealthPermissions.background(Build.VERSION.SDK_INT, applicationInfo.targetSdkVersion)))
        }
        fun open(title: String) { page = title; message = ""; confirmErase = false }
        if (editing) {
            BackHandler { editing = false }
            BodyProfileEditor(HealthRecordStore(this@HealthWorkspaceActivity), profile, { editing = false }) {
                profile = it
                editing = false
                message = "Profile saved."
            }
            return
        }
        BackHandler(page != "Health") { open(if (page == "iPhone sync" || page == "Settings") "Health" else "Settings") }
        var paused by remember { mutableStateOf(powerPaused(this@HealthWorkspaceActivity)) }
        var lastSync by remember { mutableLongStateOf(HealthWatchSync.lastSync(this@HealthWorkspaceActivity)) }
        LaunchedEffect(page, revision) {
            while (true) {
                paused = powerPaused(this@HealthWorkspaceActivity)
                candidate = HealthWatchSync.candidatePeerId
                lastSync = HealthWatchSync.lastSync(this@HealthWorkspaceActivity)
                if (page == "Health") todaySteps = runCatching { HealthRecordStore(this@HealthWorkspaceActivity).todaySteps() }.getOrDefault(0)
                kotlinx.coroutines.delay(5000)
            }
        }
        val pending by HealthWatchSync.pending.collectAsState()
        key(page, settings?.enabled, pending?.id) { WatchPage {
            item { WatchHeading(if (page == "Health") "Health" else page, pageTitle = true) }
            if (message.isNotBlank()) item { WatchDetail(message) }
            if (busy) item { WatchDetail("Applying settings…") }
            if (settings == null) return@WatchPage
            if (!settings.enabled) {
                item { WatchDetail("Automatic sleep includes overnight blood oxygen and wrist temperature when supported and permitted.") }
                item { WatchAction("Enable Health", "Samsung Health defaults: steps, HR every 10m still & auto sleep", enabled = !busy) {
                    configure(HealthSettings.samsungDefaults())
                } }
                item { WatchAction("Manual only", "Measure on demand, no background monitoring.", enabled = !busy) {
                    configure(HealthSettings(enabled = true, heartRateMode = HeartRateMode.MANUAL_ONLY))
                } }
                if (page == "Health") item { WatchDetail("For fitness and wellness only. Not a medical device.") }
                if (page != "Health") item { WatchAction("Back") { open("Health") } }
                return@WatchPage
            }
            if (page == "Health") item { StepsTodayCard(todaySteps) }
            if (page == "Health" && !grants.first) item { WatchAction("Allow step counting", "Activity recognition is off, so steps stay at 0.") {
                request.launch(Manifest.permission.ACTIVITY_RECOGNITION)
            } }
            if (page == "Health" && grants.first && !settings.passive) item { WatchAction("Turn on Activity history", "Steps need activity tracking (Settings → Advanced).", enabled = !busy) {
                configure(settings.copy(passive = true))
            } }
            if (paused && settings.background) item { WatchDetail("Paused by Power saving mode") }
            when (page) {
                "Health" -> {
                    val proposal = pending?.takeIf { it.settings != null }
                    if (proposal != null) {
                        val proposed = checkNotNull(proposal.settings)
                        item { WatchDetail("iPhone request") }
                        item { WatchDetail(buildList {
                            add("Heart rate · " + proposed.heartRateMode.label)
                            if (proposed.highAlert) add("High alert at ${proposed.highBpm} bpm")
                            if (proposed.lowAlert) add("Low alert at ${proposed.lowBpm} bpm")
                            add("Stress · " + proposed.stressMode.label)
                            add(when {
                                !proposed.overnight -> "Sleep off · clears queued sleep data"
                                proposed.scheduleStartHour == null -> "Automatic sleep"
                                else -> "Sleep ${proposed.scheduleStartHour}:00 to ${proposed.scheduleEndHour}:00"
                            })
                            if (proposed.overnight) {
                                add(if (proposed.sleepSpo2) "Oxygen on" else "Oxygen off")
                                add(if (proposed.sleepSkinTemp) "Temperature on" else "Temperature off")
                            }
                        }.joinToString("\n")) }
                        item { WatchAction("Apply on watch", enabled = !busy) {
                            if (HealthWatchSync.take(proposal.id) != null) configure(proposed.copy(
                                enabled = settings.enabled, passive = settings.passive, rawPpg = settings.rawPpg && proposed.overnight))
                        } }
                        item { WatchAction("Decline") { HealthWatchSync.take(proposal.id) } }
                    }
                    item { IconRow("heartRate", "Measure", if (pending != null && proposal == null) "Review iPhone request" else "Start a session", primary = true) {
                        startActivity(Intent(this@HealthWorkspaceActivity, MeasurementActivity::class.java))
                    } }
                    item { IconRow("sync", "iPhone sync", if (synced) "On" else "Off") { open("iPhone sync") } }
                    item { IconRow("profile", "Body profile", profile?.let { "${it.heightCm.toInt()} cm · ${it.weightKg.toInt()} kg" } ?: "Set up") { editing = true } }
                    item {
                        val hr = when (settings.heartRateMode) {
                            HeartRateMode.EVERY_10_MIN_STILL -> "10m still"
                            HeartRateMode.CONTINUOUS -> "continuous"
                            HeartRateMode.MANUAL_ONLY -> "manual"
                        }
                        IconRow("settings", "Measurement settings", "HR: $hr · Sleep: " + if (settings.overnight) "On" else "Off") { open("Settings") }
                    }
                    item { WatchDetail("For fitness and wellness only. Not a medical device.") }
                }
                "Settings" -> {
                    item { WatchAction("Heart rate", settings.heartRateMode.label) { open("Heart rate") } }
                    item { WatchAction("Stress", settings.stressMode.label) { open("Stress") } }
                    item { WatchAction("Sleep", if (settings.overnight) "On" else "Off") { open("Sleep") } }
                    item { WatchAction("Advanced", "Activity, raw PPG and diagnostics") { open("Advanced") } }
                    item { WatchDetail("For fitness and wellness only. Not a medical device.") }
                }
                "Heart rate" -> {
                    for (mode in HeartRateMode.entries) item {
                        WatchAction(mode.label, primary = mode == settings.heartRateMode, enabled = !busy) {
                            configure(settings.copy(heartRateMode = mode))
                        }
                    }
                    item { WatchDetail("Rest alerts need continuous HR and 10 minutes of stillness.") }
                    if (settings.continuous) {
                        item { WatchAction("High HR alert", if (settings.highAlert) "On" else "Off", enabled = !busy) {
                            configure(settings.copy(highAlert = !settings.highAlert))
                        } }
                        if (settings.highAlert) item { StepControl("${settings.highBpm} bpm", settings.highBpm, 100..200) { configure(settings.copy(highBpm = it)) } }
                        item { WatchAction("Low HR alert", if (settings.lowAlert) "On" else "Off", enabled = !busy) {
                            configure(settings.copy(lowAlert = !settings.lowAlert))
                        } }
                        if (settings.lowAlert) item { StepControl("${settings.lowBpm} bpm", settings.lowBpm, 30..60) { configure(settings.copy(lowBpm = it)) } }
                    }
                }
                "Stress" -> {
                    for (mode in StressMode.entries) item {
                        WatchAction(mode.label, primary = mode == settings.stressMode, enabled = !busy) {
                            configure(settings.copy(stressMode = mode))
                        }
                    }
                    item { WatchDetail("Variability trend · experimental.") }
                }
                "Sleep" -> {
                    item { WatchAction("Sleep tracking", if (settings.overnight) "On" else "Off", enabled = !busy) {
                        configure(settings.copy(overnight = !settings.overnight, rawPpg = false))
                    } }
                    val start = settings.scheduleStartHour
                    val end = settings.scheduleEndHour
                    item { WatchAction("Sleep schedule", if (start == null) "Automatic · tap for schedule" else "Schedule · tap for automatic", enabled = !busy) {
                        configure(settings.copy(scheduleStartHour = if (start == null) 23 else null, scheduleEndHour = if (start == null) 7 else null))
                    } }
                    if (start != null && end != null) {
                        item { StepControl("From $start:00", start, 0..23) { if (it != end) configure(settings.copy(scheduleStartHour = it)) } }
                        item { StepControl("Until $end:00", end, 0..23) { if (it != start) configure(settings.copy(scheduleEndHour = it)) } }
                    }
                    item { WatchAction("Blood oxygen", if (settings.sleepSpo2) "On" else "Off", enabled = !busy) {
                        configure(settings.copy(sleepSpo2 = !settings.sleepSpo2))
                    } }
                    item { WatchAction("Skin temperature", if (settings.sleepSkinTemp) "On" else "Off", enabled = !busy) {
                        configure(settings.copy(sleepSkinTemp = !settings.sleepSkinTemp))
                    } }
                    item { WatchDetail("Sleep tracking may use more battery.") }
                }
                "iPhone sync" -> {
                    item { WatchDetail(if (candidate == null) "iPhone disconnected" else "Connected to $candidate") }
                    item { WatchAction("iPhone sync", if (synced) "On" else "Off", enabled = !busy) {
                        val desired = !synced
                        if (!HealthWatchSync.setEnabled(this@HealthWorkspaceActivity, desired, if (desired) candidate else null))
                            message = "Connect your own bonded iPhone first."
                        else message = if (desired) "Enabled for this iPhone." else "Health sync off."
                        synced = HealthWatchSync.isEnabled(this@HealthWorkspaceActivity)
                    } }
                    item { WatchAction("Sync now", enabled = !busy) {
                        scope.launch {
                            try { syncPending(HealthRecordStore(this@HealthWorkspaceActivity), showStatus = true) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { message = "Could not read queued measurements. Try again." }
                        }
                    } }
                    item { WatchDetail(if (lastSync == 0L) "No completed sync yet" else "Last sync " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(lastSync))) }
                }
                "Advanced" -> {
                    item { WatchAction("Activity history", if (settings.passive) "On" else "Off", enabled = !busy) {
                        configure(settings.copy(passive = !settings.passive))
                    } }
                    capabilities?.let { status ->
                        item { WatchDetail("Samsung: ${status.samsung.size} trackers · Wear: ${status.public.size} sensors") }
                        val missing = status.samsung.flatMap { HealthPermissions.missingFor(this@HealthWorkspaceActivity, it, SensorSource.SAMSUNG) }.distinct()
                        for (permission in missing) item { WatchAction("Allow ${permission.substringAfterLast('.').replace('_',' ').lowercase()}") { request.launch(permission) } }
                    }
                    if (synced) item { WatchAction(if (HealthWatchSync.isRawExportEnabled(this@HealthWorkspaceActivity)) "Stop raw PPG sharing" else "Share raw PPG") {
                        HealthWatchSync.setRawExportEnabled(this@HealthWorkspaceActivity, !HealthWatchSync.isRawExportEnabled(this@HealthWorkspaceActivity)); revision++
                    } }
                    if (settings.overnight) item { WatchAction(if (settings.rawPpg) "Stop raw PPG recording" else "Record raw PPG") { configure(settings.copy(rawPpg = !settings.rawPpg)) } }
                    if (client.policyBlocked()) {
                        item { WatchDetail(com.gw7.netbridge.health.ipc.SAMSUNG_POLICY_GUIDANCE) }
                        item { WatchAction("Retry") { client.retryPolicy(); revision++ } }
                    }
                    if (profile != null) item { WatchAction("Delete profile") {
                        message = "Profile deleted."
                        scope.launch { HealthRecordStore(this@HealthWorkspaceActivity).deleteProfile(); revision++ }
                    } }
                    item { WatchAction("Turn off Health", "Stop collection and erase local health records.", enabled = !busy) { confirmErase = true } }
                    if (confirmErase) {
                        item { WatchAction("Confirm stop and erase", enabled = !busy) { confirmErase = false; open("Health"); configure(HealthSettings()) } }
                        item { WatchAction("Keep records") { confirmErase = false } }
                    }
                }
            }
            if (settings.background && page in listOf("Health", "Heart rate", "Sleep", "Stress", "Advanced")) {
                if (!grants.first && page != "Health" && (settings.passive || settings.overnight)) item { WatchAction("Allow activity recognition", "For steps and sleep events.") { request.launch(Manifest.permission.ACTIVITY_RECOGNITION) } }
                if (!grants.second) item { WatchAction("Allow body sensors") { request.launch(HealthPermissions.requiredFor(this@HealthWorkspaceActivity, HealthTrackers.HEART_RATE_CONTINUOUS).single()) } }
                if (grants.second && !grants.third) item { WatchAction("Allow background sensors", "Manual sessions still work.") {
                    request.launch(HealthPermissions.background(Build.VERSION.SDK_INT, applicationInfo.targetSdkVersion))
                } }
            }
            if (page != "Health") item { WatchAction("Back") { open(if (page == "iPhone sync" || page == "Settings") "Health" else "Settings") } }
        } }
    }

    /** Steps Today hero card: badge, bold count, and a subtle bar toward the 6,000-step goal. */
    @Composable private fun StepsTodayCard(steps: Int) {
        val accent = measureAccent("steps")
        val shape = RoundedCornerShape(24.dp)
        val fraction = (steps / 6000f).coerceIn(0f, 1f)
        Row(
            Modifier.fillMaxWidth().clip(shape)
                .background(Color(0xFF171C20))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MeasureIconBadge("steps", size = 34.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Steps today", style = MaterialTheme.typography.caption2, color = MaterialTheme.colors.onSurfaceVariant)
                Text(String.format(Locale.getDefault(), "%,d steps", steps), style = MaterialTheme.typography.title2,
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colors.onBackground)
                val trackColor = MaterialTheme.colors.onSurfaceVariant.copy(alpha = 0.18f)
                Canvas(Modifier.fillMaxWidth().height(5.dp)) {
                    val corner = CornerRadius(size.height / 2)
                    drawRoundRect(trackColor, cornerRadius = corner)
                    if (fraction > 0f) drawRoundRect(accent, size = Size(size.width * fraction, size.height), cornerRadius = corner)
                }
                Text("${(fraction * 100).toInt()}% of 6,000 goal", style = MaterialTheme.typography.caption2,
                    color = MaterialTheme.colors.onSurfaceVariant)
            }
        }
    }

    /** Home row with a metric-tinted icon badge, matching the measurement picker. */
    @Composable private fun IconRow(iconKey: String, label: String, detail: String, primary: Boolean = false, onClick: () -> Unit) {
        val accent = measureAccent(iconKey)
        val colors = MaterialTheme.colors
        val shape = RoundedCornerShape(28.dp)
        val foreground = colors.onSurface
        Row(
            Modifier.fillMaxWidth().clip(shape)
                .background(if (primary) Color(0xFF20242A) else Color(0xFF16181C))
                .clickable(role = Role.Button, onClick = onClick)
                .heightIn(min = 48.dp)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MeasureIconBadge(iconKey, accent = accent, size = 34.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, style = MaterialTheme.typography.button, fontWeight = FontWeight.SemiBold, color = foreground)
                Text(detail, style = MaterialTheme.typography.caption2, color = foreground.copy(alpha = 0.76f))
            }
        }
    }
}
