package com.gw7.netbridge.health

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import com.gw7.netbridge.health.background.HealthBackground
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
import com.gw7.netbridge.health.measure.MeasurementActivity
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.sync.HealthWatchSync
import com.gw7.netbridge.ui.*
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
        message = if (it) "Permission granted." else "Permission was not granted. Other features remain available."
        prefs?.takeIf { p -> p.enabled && (p.passive || p.overnight) }?.let { configure(it) }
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
            try { if (!busy) prefs = HealthRecordStore(this@HealthWorkspaceActivity).settings() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "Could not read local Health settings." }
        }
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
        LaunchedEffect(revision, settings?.enabled) {
            profile = HealthRecordStore(this@HealthWorkspaceActivity).profile()
            capabilities = runCatching { client.capabilities() }.getOrNull()
        }
        val grants = remember(revision) {
            Triple(has(Manifest.permission.ACTIVITY_RECOGNITION), HealthPermissions.missingFor(this@HealthWorkspaceActivity,HealthTrackers.HEART_RATE_CONTINUOUS).isEmpty(),
                Build.VERSION.SDK_INT < 33 || has(HealthPermissions.background(Build.VERSION.SDK_INT,applicationInfo.targetSdkVersion)))
        }
        WatchPage {
            item { WatchHeading("Loxis Health", pageTitle = true) }
            if (message.isNotBlank()) item { WatchDetail(message) }
            if (busy) item { WatchDetail("Applying settings...") }
            if (settings == null) return@WatchPage
            item { WatchAction(if (settings.enabled) "Turn off Health" else "Enable local Health",
                detail = if (settings.enabled) "Stops collection and deletes local health records." else "Local only. No background sensors or sharing are enabled.",
                enabled = !busy) {
                if (settings.enabled) confirmErase = true else configure(HealthSettings(enabled = true))
            } }
            if (confirmErase) {
                item { WatchAction("Confirm: stop and erase", enabled = !busy) { confirmErase = false; configure(HealthSettings()) } }
                item { WatchAction("Keep local records") { confirmErase = false } }
            }
            if (!settings.enabled) return@WatchPage
            item { WatchAction("Measurements", "Record here or review a request from your phone.", enabled = !busy) {
                startActivity(Intent(this@HealthWorkspaceActivity, MeasurementActivity::class.java))
            } }
            item { WatchHeading("Background collection") }
            item { WatchAction(if (settings.passive) "Stop passive monitoring" else "Enable passive monitoring",
                "Watch activity and optional heart rate, when supported.", enabled = !busy) {
                configure(settings.copy(passive = !settings.passive))
            } }
            item { WatchAction(if (settings.overnight) "Stop overnight monitoring" else "Enable overnight monitoring",
                "Intermittent sampling while asleep or on your selected schedule. May increase battery use.", enabled = !busy) {
                configure(settings.copy(overnight = !settings.overnight, rawPpg = false))
            } }
            if (settings.overnight) {
                val scheduled = settings.scheduleStartHour != null
                item { WatchAction("Overnight trigger",
                    if (scheduled) "Scheduled: ${settings.scheduleStartHour}:00 to ${settings.scheduleEndHour}:00. Tap for watch sleep events instead." else "Watch sleep events. Tap to use 23:00 to 07:00 local time instead.",
                    enabled = !busy) {
                    configure(settings.copy(scheduleStartHour = if (scheduled) null else 23, scheduleEndHour = if (scheduled) null else 7))
                } }
                item { WatchAction("Sampling interval", "${settings.activeMinutes} minutes on, ${settings.restMinutes} minutes off. Tap to switch preset.", enabled = !busy) {
                    val light = settings.activeMinutes == 3
                    configure(settings.copy(activeMinutes = if (light) 2 else 3, restMinutes = if (light) 15 else 12))
                } }
            }
            if (settings.passive || settings.overnight) {
                if (!grants.first) item { WatchAction("Allow activity recognition", "For steps and sleep events.", enabled = !busy) { request.launch(Manifest.permission.ACTIVITY_RECOGNITION) } }
                if (!grants.second) item { WatchAction("Allow body sensors", "Optional for passive HR; required for overnight HR.", enabled = !busy) { request.launch(HealthPermissions.requiredFor(this@HealthWorkspaceActivity,HealthTrackers.HEART_RATE_CONTINUOUS).single()) } }
                if (grants.second && !grants.third) item {
                    WatchAction("Background sensor access", "Review permissions in system settings. If unavailable, use foreground measurements.", enabled = !busy) {
                        request.launch(HealthPermissions.background(Build.VERSION.SDK_INT,applicationInfo.targetSdkVersion))
                    }
                }
                item { WatchAction("Apply current permissions", enabled = !busy) { configure(settings) } }
            }
            item { WatchHeading("Sharing") }
            item { WatchAction("Connected iPhone", candidate ?: "None. Tap to refresh.", enabled = !busy) { candidate = HealthWatchSync.candidatePeerId } }
            item { WatchAction(if (synced) "Stop health sync" else "Sync with my paired iPhone",
                "Only choose this while your own paired iPhone is connected. Both devices must opt in.", enabled = !busy) {
                val desired = !synced
                if (!HealthWatchSync.setEnabled(this@HealthWorkspaceActivity, desired, if (desired) candidate else null))
                    message = "Not enabled. Connect your own bonded iPhone securely first."
                else message = if (desired) "Health sync enabled for this paired iPhone." else "Health sync off."
                synced = HealthWatchSync.isEnabled(this@HealthWorkspaceActivity)
            } }
            capabilities?.let { status ->
                item { WatchDetail("Samsung: ${status.samsung.size} trackers; Wear: ${status.public.size} sensors") }
                val missing = status.samsung.flatMap { HealthPermissions.missingFor(this@HealthWorkspaceActivity,it,SensorSource.SAMSUNG) }.distinct()
                for (permission in missing) item { WatchAction("Allow ${permission.substringAfterLast('.').replace('_',' ').lowercase()}") { request.launch(permission) } }
            }
            profile?.let { value ->
                item { WatchDetail("Profile: ${value.heightCm} cm, ${value.weightKg} kg, ${value.sex}, age ${value.age}") }
                item { WatchAction("Delete profile") { scope.launch { HealthRecordStore(this@HealthWorkspaceActivity).deleteProfile(); revision++ } } }
            }
            if (synced) item { WatchAction(if (HealthWatchSync.isRawExportEnabled(this@HealthWorkspaceActivity)) "Stop raw PPG sharing" else "Share raw PPG") {
                HealthWatchSync.setRawExportEnabled(this@HealthWorkspaceActivity,!HealthWatchSync.isRawExportEnabled(this@HealthWorkspaceActivity)); revision++
            } }
            if (settings.overnight) item { WatchAction(if (settings.rawPpg) "Stop raw PPG recording" else "Record raw PPG") { configure(settings.copy(rawPpg = !settings.rawPpg)) } }
            if (client.policyBlocked()) {
                item { WatchDetail(com.gw7.netbridge.health.ipc.SAMSUNG_POLICY_GUIDANCE) }
                item { WatchAction("Retry") { client.retryPolicy(); revision++ } }
            }
            item { WatchDetail("For fitness and wellness only. Not a medical device.") }
        }
    }
}
