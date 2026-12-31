package com.gw7.netbridge.health.pixel

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.runtime.*
import com.gw7.netbridge.R
import com.gw7.netbridge.health.background.HealthBackground
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.ui.WatchAction
import com.gw7.netbridge.ui.WatchArcValue
import com.gw7.netbridge.ui.WatchGlyph
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchPage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.json.JSONObject

/** This diagnostic has no production sensor adapters, HealthRecord writes, uploads or background service. */
class PixelProbeActivity : ComponentActivity() {
    private enum class PermState(val jsonValue: String, @StringRes val labelRes: Int) {
        CHECKING("Checking", R.string.wear_pixel_perm_checking),
        GRANTED("Granted", R.string.wear_pixel_perm_granted),
        NOT_GRANTED("Not granted", R.string.wear_pixel_perm_not_granted),
        UNAVAILABLE("Unavailable on this OS", R.string.wear_pixel_perm_unavailable_os),
        NOT_RUNTIME_GRANTABLE("Not runtime-grantable", R.string.wear_pixel_perm_not_runtime),
        UNKNOWN("Unknown", R.string.wear_pixel_perm_unknown),
    }

    private val scope = MainScope()
    private val store by lazy { HealthRecordStore(this) }
    private var probe: PixelSensorProbe? = null
    private var capture: Job? = null
    private var resumed = false
    private var consent by mutableStateOf(false)
    private var running by mutableStateOf(false)
    private var remainingSeconds by mutableIntStateOf(15)
    private var statusRes by mutableIntStateOf(R.string.wear_pixel_status_none)
    private var completed by mutableStateOf(false)
    private var permissions by mutableStateOf<Map<String, PermState>>(emptyMap())
    private var capturedPermissions: Map<String, String> = emptyMap()
    private var confirmRawCopy by mutableStateOf(false)
    private var registered = false

    private val grants = linkedMapOf(
        Manifest.permission.BODY_SENSORS to R.string.wear_pixel_perm_body_sensors_legacy,
        PixelProbeSensors.HEART_RATE_PERMISSION to R.string.wear_pixel_perm_read_hr,
        PixelProbeSensors.TEMPERATURE_PERMISSION to R.string.wear_pixel_perm_read_skin_temp,
        Manifest.permission.ACTIVITY_RECOGNITION to R.string.wear_pixel_perm_activity,
        PixelProbeSensors.LEGACY_BACKGROUND_PERMISSION to R.string.wear_pixel_perm_bg_legacy,
        PixelProbeSensors.BACKGROUND_PERMISSION to R.string.wear_pixel_perm_bg_health,
    )

    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshPermissions()
        statusRes = if (it) R.string.wear_pixel_status_perm_granted else R.string.wear_pixel_status_perm_denied
    }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF && running) abort(R.string.wear_pixel_status_screen_off)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val manager = getSystemService(SensorManager::class.java)
        if (manager != null) probe = PixelSensorProbe(this, manager)
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        registered = true
        scope.launch {
            HealthBackground.consentRevision.collect {
                if (resumed) refreshConsent()
            }
        }
        setContent { NetBridgeWearTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        refreshPermissions()
        scope.launch { refreshConsent() }
    }

    override fun onPause() {
        resumed = false
        if (running || capture?.isActive == true) abort(R.string.wear_pixel_status_left_screen)
        consent = false // A fresh consent check is required after every resume.
        super.onPause()
    }

    override fun onDestroy() {
        abort(R.string.wear_pixel_status_closed)
        probe?.clear()
        scope.cancel()
        if (registered) unregisterReceiver(screenOff)
        super.onDestroy()
    }

    private suspend fun readConsent(): Boolean =
        try { store.settings().enabled } catch (e: CancellationException) { throw e } catch (_: Exception) { false }

    private suspend fun refreshConsent() {
        val enabled = readConsent()
        if (!resumed) return
        consent = enabled
        if (!enabled) abort(R.string.wear_pixel_status_enable_health)
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun permissionStatus(permission: String): PermState {
        val info = try { packageManager.getPermissionInfo(permission, 0) }
            catch (_: PackageManager.NameNotFoundException) { return PermState.UNAVAILABLE }
            catch (_: RuntimeException) { return PermState.UNKNOWN }
        if (granted(permission)) return PermState.GRANTED
        if ((info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE) != PermissionInfo.PROTECTION_DANGEROUS) return PermState.NOT_RUNTIME_GRANTABLE
        return PermState.NOT_GRANTED
    }

    private fun refreshPermissions() {
        permissions = grants.keys.associateWith(::permissionStatus)
    }

    private fun candidateLabel(candidate: PixelProbeSensors.Candidate): String = getString(
        when (candidate) {
            PixelProbeSensors.Candidate.HEART -> R.string.wear_pixel_sensor_hr
            PixelProbeSensors.Candidate.EXTENDED -> R.string.wear_pixel_sensor_hr_extended
            PixelProbeSensors.Candidate.TEMPERATURE -> R.string.wear_pixel_sensor_skin_temp
            PixelProbeSensors.Candidate.CADENCE -> R.string.wear_pixel_sensor_cadence
            PixelProbeSensors.Candidate.OFF_BODY -> R.string.wear_pixel_sensor_off_body
        }
    )

    private fun probeStatusLabel(rawStatus: String): String = when (rawStatus) {
        ProbeStatus.ABSENT.name -> getString(R.string.wear_pixel_probe_absent)
        ProbeStatus.PRECHECK_GRANT_MISSING.name -> getString(R.string.wear_pixel_probe_grant_missing)
        ProbeStatus.PLATFORM_PERMISSION_DENIED.name -> getString(R.string.wear_pixel_probe_denied)
        ProbeStatus.REGISTRATION_FAILED.name -> getString(R.string.wear_pixel_probe_reg_failed)
        ProbeStatus.NO_EVENTS.name -> getString(R.string.wear_pixel_probe_no_events)
        ProbeStatus.EVENTS.name -> getString(R.string.wear_pixel_probe_events)
        else -> rawStatus
    }

    private fun foregroundFirst(permission: String): Boolean = when (permission) {
        PixelProbeSensors.LEGACY_BACKGROUND_PERMISSION -> granted(Manifest.permission.BODY_SENSORS)
        PixelProbeSensors.BACKGROUND_PERMISSION ->
            granted(PixelProbeSensors.HEART_RATE_PERMISSION) || granted(PixelProbeSensors.TEMPERATURE_PERMISSION)
        else -> true
    }

    private fun interactable(): Boolean =
        resumed && (getSystemService(PowerManager::class.java)?.isInteractive == true) &&
            (getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false)

    private fun start() {
        val collector = probe ?: return
        if (capture?.isCompleted == false || !consent || !interactable()) return
        completed = false
        confirmRawCopy = false
        collector.clear()
        running = true
        remainingSeconds = 15
        statusRes = R.string.wear_pixel_status_collecting
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        capture = scope.launch {
            try {
                if (!readConsent() || !interactable()) {
                    statusRes = R.string.wear_pixel_status_consent_required
                    return@launch
                }
                refreshPermissions()
                capturedPermissions = permissions.mapValues { it.value.jsonValue }
                val end = SystemClock.elapsedRealtime() + PixelSensorProbe.DURATION_MS
                collector.start()
                while (true) {
                    val left = end - SystemClock.elapsedRealtime()
                    if (!interactable() || !consent) {
                        collector.clear()
                        statusRes = R.string.wear_pixel_status_cancelled_access
                        return@launch
                    }
                    if (left <= 0L) break
                    remainingSeconds = ((left + 999) / 1000).toInt()
                    delay(minOf(left, 250L))
                }
                collector.stop()
                if (!readConsent() || !interactable()) {
                    collector.clear()
                    statusRes = R.string.wear_pixel_status_cancelled_access
                    return@launch
                }
                completed = true
                statusRes = R.string.wear_pixel_status_finished
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                collector.clear()
                statusRes = R.string.wear_pixel_status_failed
            } finally {
                collector.stop()
                running = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun abort(@StringRes messageRes: Int) {
        capture?.cancel()
        probe?.clear()
        completed = false
        running = false
        confirmRawCopy = false
        capturedPermissions = emptyMap()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        statusRes = messageRes
    }

    private fun copyReport(raw: Boolean) {
        if (!completed || !consent || !interactable() || running) return
        scope.launch {
            if (!readConsent() || !completed || !interactable()) return@launch
            val report = probe?.report(raw) ?: return@launch
            report.put("permissionsAtStart", JSONObject(capturedPermissions))
            report.put("rawValuesIncluded", raw)
            val clip = ClipData.newPlainText(getString(R.string.wear_pixel_clip_label), report.toString())
            clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            val clipboard = getSystemService(ClipboardManager::class.java)
            if (clipboard != null) {
                clipboard.setPrimaryClip(clip)
                statusRes = R.string.wear_pixel_status_copied
            } else statusRes = R.string.wear_pixel_status_clipboard_unavailable
            confirmRawCopy = false
        }
    }

    @Composable
    private fun Screen() {
        var showingPermissions by remember { mutableStateOf(false) }
        BackHandler(enabled = showingPermissions || confirmRawCopy) {
            if (showingPermissions) showingPermissions = false else confirmRawCopy = false
        }
        key(showingPermissions, running, confirmRawCopy) {
            WatchPage {
                if (showingPermissions) {
                    item { WatchHeading(getString(R.string.wear_pixel_permissions), pageTitle = true) }
                    item { WatchDetail(getString(statusRes)) }
                    for ((permission, labelRes) in grants) {
                        val label = getString(labelRes)
                        val grant = permissions[permission] ?: PermState.CHECKING
                        val needsForeground = grant == PermState.NOT_GRANTED && !foregroundFirst(permission)
                        if (consent && grant == PermState.NOT_GRANTED && !needsForeground) {
                            item {
                                WatchAction(label, getString(grant.labelRes), glyph = WatchGlyph.Shield) {
                                    if (consent && interactable()) request.launch(permission)
                                }
                            }
                        } else {
                            val detail = if (needsForeground) getString(R.string.wear_pixel_perm_grant_fg_first) else getString(grant.labelRes)
                            item { WatchDetail("$label · $detail") }
                        }
                    }
                    item { WatchAction(getString(R.string.wear_health_back), glyph = WatchGlyph.Back) { showingPermissions = false } }
                    return@WatchPage
                }
                item { WatchHeading(getString(R.string.wear_pixel_diag_title), pageTitle = true) }
                if (running) {
                    item {
                        WatchArcValue(
                            value = getString(R.string.wear_measure_seconds, remainingSeconds),
                            caption = getString(R.string.wear_health_time_left),
                            fraction = 1f - remainingSeconds * 1000f / PixelSensorProbe.DURATION_MS
                        )
                    }
                    item { WatchAction(getString(R.string.wear_workout_cancel), glyph = WatchGlyph.Stop, primary = true) { abort(R.string.wear_pixel_status_cancelled_user) } }
                    item { WatchDetail(getString(statusRes)) }
                    return@WatchPage
                }
                if (!confirmRawCopy) item { WatchDetail(getString(statusRes)) }
                if (!completed) {
                    item { WatchDetail(getString(R.string.wear_pixel_desc)) }
                    if (!consent) item { WatchDetail(getString(R.string.wear_pixel_consent_required)) }
                    item { WatchAction(getString(R.string.wear_pixel_diag_run), glyph = WatchGlyph.Play, enabled = consent && probe != null, primary = true) { start() } }
                    item { WatchAction(getString(R.string.wear_pixel_permissions), glyph = WatchGlyph.Shield) { showingPermissions = true } }
                    item { WatchDetail(getString(R.string.wear_pixel_android_sdk, Build.VERSION.SDK_INT, applicationInfo.targetSdkVersion)) }
                }
                if (completed && confirmRawCopy) {
                    item { WatchDetail(getString(R.string.wear_pixel_raw_warning)) }
                    val raw = probe?.report(true)?.getJSONArray("sensors")
                    if (raw != null) for (index in 0 until raw.length()) {
                        val sensor = raw.getJSONObject(index)
                        if (sensor.has("examples")) item {
                            WatchDetail(
                                getString(
                                    R.string.wear_pixel_raw_preview_fmt,
                                    candidateLabel(PixelProbeSensors.Candidate.entries[index]),
                                    sensor.optJSONArray("examples")?.toString().orEmpty(),
                                    sensor.optJSONArray("min")?.toString().orEmpty(),
                                    sensor.optJSONArray("max")?.toString().orEmpty(),
                                )
                            )
                        }
                    }
                    item { WatchAction(getString(R.string.wear_pixel_diag_confirm_raw), glyph = WatchGlyph.Check, primary = true) { copyReport(true) } }
                    item { WatchAction(getString(R.string.wear_pixel_diag_cancel_copy), glyph = WatchGlyph.Back) { confirmRawCopy = false } }
                    return@WatchPage
                }
                if (completed) {
                    item { WatchAction(getString(R.string.wear_pixel_diag_copy_summary), getString(R.string.wear_pixel_diag_no_values), glyph = WatchGlyph.Check, primary = true) { copyReport(false) } }
                    item { WatchAction(getString(R.string.wear_pixel_diag_preview_raw), getString(R.string.wear_pixel_sensitive_hint), glyph = WatchGlyph.Info) { confirmRawCopy = true } }
                    val sensors = probe?.report(false)?.getJSONArray("sensors")
                    if (sensors != null) for (index in 0 until sensors.length()) {
                        val sensor = sensors.getJSONObject(index)
                        val title = candidateLabel(PixelProbeSensors.Candidate.entries[index])
                        val statusText = probeStatusLabel(sensor.getString("status"))
                        item { WatchDetail(getString(R.string.wear_pixel_sensor_events, title, statusText, sensor.getInt("eventCount"))) }
                    }
                    item { WatchAction(getString(R.string.wear_pixel_diag_run), glyph = WatchGlyph.Play, enabled = consent && probe != null) { start() } }
                    item { WatchAction(getString(R.string.wear_pixel_permissions), glyph = WatchGlyph.Shield) { showingPermissions = true } }
                    item { WatchDetail(getString(R.string.wear_pixel_android_sdk, Build.VERSION.SDK_INT, applicationInfo.targetSdkVersion)) }
                    item { WatchAction(getString(R.string.wear_pixel_diag_clear_report), glyph = WatchGlyph.Delete) { abort(R.string.wear_pixel_status_cleared) } }
                }
                item { WatchAction(getString(R.string.wear_workout_done), glyph = WatchGlyph.Check) { finish() } }
            }
        }
    }
}
