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
import com.gw7.netbridge.health.background.*
import com.gw7.netbridge.health.measure.MeasurementActivity
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.sync.HealthWatchSync
import com.gw7.netbridge.ui.*
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.gw7.netbridge.R

/** All health controls are independent of the existing Bridge and notification settings. */
class HealthWorkspaceActivity : ComponentActivity() {
    private val scope = MainScope()
    private var prefs by mutableStateOf<HealthSettings?>(null)
    private var message by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var synced by mutableStateOf(false)
    private var candidate by mutableStateOf<String?>(null)
    private var revision by mutableIntStateOf(0)
    private var daylightSupported by mutableStateOf(false)
    private var daylightOn by mutableStateOf(false)
    private val client by lazy { com.gw7.netbridge.health.ipc.HealthPlatformClient(this) }
    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        revision++
        message = getString(if (it) R.string.hw_perm_granted else R.string.hw_perm_denied)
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
        daylightSupported = com.gw7.netbridge.health.sensors.DaylightTracker.isSupported(this)
        daylightOn = com.gw7.netbridge.health.sensors.DaylightTracker.isEnabled(this)
        synced = HealthWatchSync.isEnabled(this)
        candidate = HealthWatchSync.candidatePeerId
        scope.launch {
            try {
                if (!busy) {
                    val store = HealthRecordStore(this@HealthWorkspaceActivity)
                    val current = store.settings()
                    prefs = current
                    if (current.enabled) {
                        if (current.background) HealthBackground.reconcile(this@HealthWorkspaceActivity)
                        if (current.passive && HealthBackground.activityGranted(this@HealthWorkspaceActivity)) {
                            HealthBackground.flushPassive(this@HealthWorkspaceActivity)
                            revision++
                        }
                        syncPending(store, showStatus = false)
                        runCatching {
                            com.gw7.netbridge.health.sensors.WatchHealthCapabilities.publishIfChanged(
                                this@HealthWorkspaceActivity, client, store
                            )
                        }
                        com.gw7.netbridge.health.sensors.DaylightTracker.startIfEnabled(this@HealthWorkspaceActivity)
                        if (current.checkStill) scope.launch {
                            try { HealthBackground.runStillIfDue(this@HealthWorkspaceActivity) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { }
                        }
                    }
                }
            }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = getString(R.string.hw_read_error) }
        }
    }

    private suspend fun syncPending(store: HealthRecordStore, showStatus: Boolean) {
        if (showStatus && HealthWatchSync.isEnabled(this) && HealthWatchSync.candidatePeerId != null) {
            HealthBackground.flushPassive(this)
            revision++
        }
        val status = when {
            !HealthWatchSync.isEnabled(this) -> getString(R.string.hw_sync_enable_first)
            HealthWatchSync.candidatePeerId == null -> getString(R.string.hw_sync_connect_first)
            store.pending(1, HealthWatchSync.isRawExportEnabled(this), includeSleepObservation = HealthWatchSync.observationNegotiated(this)).isEmpty() -> getString(R.string.health_feature_nothing_to_sync)
            else -> { HealthWatchSync.syncNow(this); getString(R.string.hw_sync_requested) }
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
            catch (_: Exception) { message = getString(R.string.hw_apply_error) }
            finally { busy = false }
        }
    }

    private fun heartRateModeLabel(mode: HeartRateMode): String = getString(when (mode) {
        HeartRateMode.CONTINUOUS -> R.string.hw_mode_continuous
        HeartRateMode.EVERY_10_MIN_STILL -> R.string.hw_mode_every_10_still
        HeartRateMode.MANUAL_ONLY -> R.string.hw_mode_manual_only
    })

    private fun stressModeLabel(mode: StressMode): String = getString(when (mode) {
        StressMode.CONTINUOUS -> R.string.health_feature_stress_auto_hrv
        StressMode.MANUAL_ONLY -> R.string.hw_mode_manual_only
    })

    @Composable private fun Workspace() {
        val settings = prefs
        var profile by remember { mutableStateOf<com.gw7.netbridge.health.sync.HealthUserProfile?>(null) }
        var capabilities by remember { mutableStateOf<com.gw7.netbridge.health.ipc.HealthCapabilities?>(null) }
        var route by rememberSaveable { mutableStateOf("today") }
        var sleepV2Supported by remember { mutableStateOf<Boolean?>(null) }
        var nightTemperatureStatus by remember { mutableStateOf<AuxiliaryAvailability?>(null) }
        LaunchedEffect(route, revision, settings?.overnight, settings?.sleepV2) {
            sleepV2Supported = null
            nightTemperatureStatus = null
            if (route in listOf("sleep", "sleep_settings") && settings?.overnight == true) {
                sleepV2Supported = try { client.supportsSleepV2(this@HealthWorkspaceActivity) }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { false }
                if (settings.sleepV2)
                    nightTemperatureStatus = NightAuxiliaryCapabilities.temperature(this@HealthWorkspaceActivity, client)
            }
        }
        var todaySteps by remember { mutableStateOf<Int?>(null) }
        LaunchedEffect(revision, settings?.enabled) {
            profile = HealthRecordStore(this@HealthWorkspaceActivity).profile()
        }
        // The V2 screen needs only its public sensor check, not vendor discovery for Advanced.
        LaunchedEffect(route, revision, settings?.enabled) {
            capabilities = if (route == "advanced" && settings?.enabled == true) {
                try { client.capabilities() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            } else null
        }
        val activityAllowed = remember(revision) { has(Manifest.permission.ACTIVITY_RECOGNITION) }
        val heartGrant = remember(revision) { HealthPermissions.nextHeartGrant(this@HealthWorkspaceActivity) }
        val backgroundGrant = HealthPermissions.background(Build.VERSION.SDK_INT, applicationInfo.targetSdkVersion)
        var lastCheck by remember { mutableStateOf(HealthBackground.lastStillCheck(this@HealthWorkspaceActivity)) }
        var heartFromToday by rememberSaveable { mutableStateOf(false) }
        fun open(destination: String) {
            if (destination == "heart") heartFromToday = route == "today"
            route = destination
            message = ""
        }
        val parent = when (route) {
            "today" -> null
            "sleep_settings" -> "sleep"
            "heart" -> if (heartFromToday) "today" else "settings"
            "stress", "advanced", "privacy", "sync" -> "settings"
            "profile", "erase_profile", "erase_health" -> "privacy"
            else -> "today"
        }
        val goBack: (() -> Unit)? = parent?.let { destination -> { open(destination) } }
        var paused by remember { mutableStateOf(powerPaused(this@HealthWorkspaceActivity)) }
        var sleepBatteryPaused by remember { mutableStateOf(sleepPowerPaused(this@HealthWorkspaceActivity)) }
        var sleepPaused by remember { mutableStateOf(true) }
        var charging by remember { mutableStateOf(false) }
        var sleeping by remember { mutableStateOf(OvernightService.sleeping) }
        var lastSync by remember { mutableLongStateOf(HealthWatchSync.lastSync(this@HealthWorkspaceActivity)) }
        LaunchedEffect(route, revision, settings?.enabled) {
            while (true) {
                paused = powerPaused(this@HealthWorkspaceActivity)
                sleeping = OvernightService.sleeping
                if (route == "sleep") {
                    sleepBatteryPaused = sleepPowerPaused(this@HealthWorkspaceActivity)
                    sleepPaused = HealthRecordStore(this@HealthWorkspaceActivity).paused(System.currentTimeMillis())
                    charging = getSystemService(android.os.BatteryManager::class.java).isCharging
                }
                lastCheck = HealthBackground.lastStillCheck(this@HealthWorkspaceActivity)
                candidate = HealthWatchSync.candidatePeerId
                lastSync = HealthWatchSync.lastSync(this@HealthWorkspaceActivity)
                if (route == "today" && settings?.enabled == true) {
                    todaySteps = try {
                        HealthRecordStore(this@HealthWorkspaceActivity).observedStepsToday()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                } else if (settings?.enabled != true) {
                    todaySteps = null
                }
                kotlinx.coroutines.delay(5000)
            }
        }
        val pending by HealthWatchSync.pending.collectAsState()
        val samsungWatch = Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        val publicBeatAvailable = remember(revision) {
            getSystemService(android.hardware.SensorManager::class.java)
                ?.getDefaultSensor(android.hardware.Sensor.TYPE_HEART_BEAT) != null
        }
        val policyBlocked = remember(revision, route, sleepV2Supported) { samsungWatch && client.policyBlocked() }
        WatchRoute(route, goBack) { page ->
            if (page == "profile") {
                val store = remember { HealthRecordStore(this@HealthWorkspaceActivity) }
                BodyProfileEditor(store, profile, { open("privacy") }) {
                    profile = it
                    open("privacy")
                    message = getString(R.string.hw_profile_saved)
                }
            } else WatchExpressivePage {
                val heading = when (page) {
                    "settings" -> R.string.health_nav_settings
                    "sleep" -> R.string.health_nav_sleep
                    "sleep_settings" -> R.string.health_nav_sleep_settings
                    "heart" -> R.string.health_nav_heart
                    "stress" -> R.string.health_nav_stress
                    "advanced" -> R.string.health_nav_advanced
                    "sync" -> R.string.health_nav_sync
                    "privacy" -> R.string.health_nav_privacy
                    "erase_profile" -> R.string.health_nav_delete_profile
                    "erase_health" -> R.string.health_nav_erase_health
                    "request" -> R.string.health_nav_request
                    else -> if (settings?.enabled == true) R.string.health_nav_today else R.string.health_nav_health
                }
                item { WatchHeading(getString(heading), pageTitle = true) }
                if (message.isNotBlank()) item { WatchDetail(message) }
                if (busy) item { WatchDetail(getString(R.string.hw_applying)) }
                if (settings == null) return@WatchExpressivePage
                if (!settings.enabled) {
                    item { WatchDetail(getString(R.string.health_feature_sleep_sensor_scope)) }
                    item { WatchListAction(getString(R.string.hw_enable_health), getString(R.string.hw_enable_health_detail), enabled = !busy) {
                        configure(HealthSettings.samsungDefaults())
                    } }
                    item { WatchListAction(getString(R.string.hw_manual_only), getString(R.string.hw_manual_only_detail), enabled = !busy) {
                        configure(HealthSettings(enabled = true, heartRateMode = HeartRateMode.MANUAL_ONLY))
                    } }
                    item { WatchDetail(getString(R.string.hw_wellness_note)) }
                    if (page != "today") item { WatchListAction(getString(R.string.health_nav_back), glyph = WatchGlyph.Back) { goBack?.invoke() } }
                    return@WatchExpressivePage
                }
                val proposal = pending?.takeIf { it.settings != null }
                if (page == "today") {
                    item {
                        val steps = todaySteps
                        WatchArcValue(
                            value = steps?.let { java.text.NumberFormat.getIntegerInstance().format(it) } ?: "—",
                            caption = getString(
                                if (steps == null) R.string.health_nav_steps_unavailable else R.string.health_nav_steps_today
                            ),
                            fraction = null,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (proposal != null) item {
                        WatchListAction(getString(R.string.health_nav_review_request), glyph = WatchGlyph.Info, primary = true) {
                            open("request")
                        }
                    }
                }
                if ((settings.checkStill || settings.continuous || settings.overnight) &&
                    page in listOf("heart", "sleep", "sleep_settings", "advanced", "stress") && heartGrant != null) {
                    val background = heartGrant == backgroundGrant
                    item { WatchListAction(getString(if (background) R.string.hw_allow_bg_sensors else R.string.hw_allow_hr_access),
                        getString(if (background) R.string.hw_allow_bg_detail else R.string.hw_allow_hr_detail), glyph = WatchGlyph.Shield, primary = true) {
                        request.launch(heartGrant)
                    } }
                    item { WatchListAction(getString(R.string.hw_open_perm_settings),
                        getString(if (background) R.string.hw_open_perm_bg_detail else R.string.hw_open_perm_detail), glyph = WatchGlyph.Settings) {
                        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", packageName, null))
                        try { startActivity(intent) }
                        catch (_: android.content.ActivityNotFoundException) { message = getString(R.string.hw_open_perm_fallback) }
                    } }
                }
                if (settings.checkStill && page in listOf("heart", "advanced")) item {
                    WatchDetail(lastCheck?.let { (time, reason) ->
                        getString(R.string.hw_last_check_fmt, java.text.DateFormat.getDateTimeInstance().format(java.util.Date(time)), reason)
                    } ?: getString(R.string.hw_no_auto_check))
                }
                if (!sleeping && page == "sleep" && settings.overnight && settings.sleepV2) {
                    val bedtimeBlocked = when {
                        charging -> getString(R.string.health_feature_sleep_unplug)
                        sleepBatteryPaused -> getString(R.string.hw_sleep_battery_low)
                        sleepPaused -> getString(R.string.hw_sleep_paused)
                        heartGrant != null -> getString(R.string.health_feature_sensor_permission_first)
                        settings.scheduleStartHour == null && !activityAllowed -> getString(R.string.health_feature_activity_permission_first)
                        sleepV2Supported == null -> getString(R.string.health_feature_checking_sensors)
                        sleepV2Supported != true -> if (policyBlocked) getString(R.string.health_feature_samsung_sensor_denied) else getString(R.string.health_feature_sleep_sensors_unavailable)
                        else -> null
                    }
                    item { WatchListAction(getString(R.string.health_feature_going_to_bed), bedtimeBlocked ?: getString(R.string.health_feature_bedtime_hint),
                        glyph = WatchGlyph.Sleep, primary = true, enabled = !busy && bedtimeBlocked == null) {
                        runCatching { checkNotNull(startForegroundService(OvernightService.bedtimeIntent(this@HealthWorkspaceActivity))) }
                            .onSuccess { message = getString(R.string.health_feature_sleep_starting) }
                            .onFailure { message = getString(R.string.health_feature_check_sensor_battery) }
                    } }
                    item { WatchListAction(getString(R.string.hw_start_nap), bedtimeBlocked ?:
                        getString(R.string.hw_start_nap_detail),
                        glyph = WatchGlyph.Sleep, enabled = !busy && bedtimeBlocked == null) {
                        runCatching { checkNotNull(startForegroundService(OvernightService.napIntent(this@HealthWorkspaceActivity))) }
                            .onSuccess { message = getString(R.string.hw_nap_starting) }
                            .onFailure { message = getString(R.string.hw_nap_error) }
                    } }
                }
                if (sleeping && page in listOf("today", "sleep")) {
                    item { WatchListAction(getString(R.string.health_feature_awake_analyze), getString(R.string.health_feature_awake_sync_hint), glyph = WatchGlyph.Check, primary = true) {
                        runCatching {
                            checkNotNull(startService(OvernightService.wakeIntent(this@HealthWorkspaceActivity)))
                        }.onSuccess {
                            message = getString(R.string.health_feature_wake_sent)
                        }.onFailure { message = getString(R.string.health_feature_wake_failed) }
                    } }
                }
                when (page) {
                    "request" -> {
                        if (proposal != null) {
                            val proposed = checkNotNull(proposal.settings)
                            item { WatchDetail(buildList {
                                add(getString(R.string.hw_req_hr_fmt, heartRateModeLabel(proposed.heartRateMode)))
                                if (proposed.highAlert) add(getString(R.string.hw_req_high_alert_fmt, proposed.highBpm))
                                if (proposed.lowAlert) add(getString(R.string.hw_req_low_alert_fmt, proposed.lowBpm))
                                add(getString(R.string.hw_req_stress_fmt, stressModeLabel(proposed.stressMode)))
                                add(when {
                                    !proposed.overnight -> getString(R.string.hw_req_sleep_off)
                                    proposed.scheduleStartHour == null -> getString(R.string.hw_req_sleep_auto)
                                    else -> getString(R.string.hw_req_sleep_sched_fmt, proposed.scheduleStartHour, proposed.scheduleEndHour)
                                })
                                if (proposed.overnight) add(getString(R.string.hw_req_temp_on_watch))
                            }.joinToString("\n")) }
                            item { WatchListAction(getString(R.string.hw_apply_on_watch), glyph = WatchGlyph.Check, enabled = !busy) {
                                if (HealthWatchSync.take(proposal.id) != null) {
                                    open("today")
                                    configure(proposed.withWatchConsent(settings))
                                }
                            } }
                            item { WatchListAction(getString(R.string.hw_decline)) {
                                HealthWatchSync.take(proposal.id)
                                open("today")
                            } }
                        } else item { WatchDetail(getString(R.string.health_nav_no_request)) }
                    }
                    "today" -> {
                        if (pending != null && proposal == null) item {
                            WatchListAction(getString(R.string.health_nav_review_request), glyph = WatchGlyph.Info, primary = true) {
                                startActivity(Intent(this@HealthWorkspaceActivity, MeasurementActivity::class.java))
                            }
                        }
                        item { WatchListAction(getString(R.string.health_nav_workout), glyph = WatchGlyph.Workout) {
                            startActivity(Intent(this@HealthWorkspaceActivity, com.gw7.netbridge.health.activity.WorkoutActivity::class.java))
                        } }
                        item { WatchListAction(getString(R.string.health_nav_measure), glyph = WatchGlyph.Pulse) {
                            startActivity(Intent(this@HealthWorkspaceActivity, MeasurementActivity::class.java))
                        } }
                        item { WatchListAction(getString(R.string.health_nav_sleep), glyph = WatchGlyph.Sleep) { open("sleep") } }
                        item { WatchListAction(getString(R.string.health_nav_settings), glyph = WatchGlyph.Settings) { open("settings") } }
                    }
                    "settings" -> {
                        item { WatchListAction(getString(R.string.health_nav_heart), heartRateModeLabel(settings.heartRateMode), glyph = WatchGlyph.Heart) { open("heart") } }
                        item {
                            val supported = samsungWatch || publicBeatAvailable
                            val detail = when {
                                !supported -> getString(R.string.health_stress_requires_beats)
                                else -> stressModeLabel(settings.stressMode)
                            }
                            WatchListAction(getString(R.string.health_nav_stress), detail, glyph = WatchGlyph.Stress, enabled = supported) { open("stress") }
                        }
                        item { WatchListAction(getString(R.string.health_nav_sync), glyph = WatchGlyph.Sync) { open("sync") } }
                        item { WatchListAction(getString(R.string.health_nav_privacy), glyph = WatchGlyph.Shield) { open("privacy") } }
                        item { WatchListAction(getString(R.string.health_nav_advanced), glyph = WatchGlyph.Diagnostics) { open("advanced") } }
                        item { WatchDetail(getString(R.string.hw_wellness_note)) }
                    }
                    "heart" -> {
                        for (mode in HeartRateMode.entries) item {
                            WatchListAction(heartRateModeLabel(mode), primary = mode == settings.heartRateMode, enabled = !busy) {
                                configure(settings.copy(heartRateMode = mode))
                            }
                        }
                        item { WatchDetail(getString(R.string.hw_rest_alerts_note)) }
                        if (settings.continuous) {
                            item { WatchListAction(getString(R.string.hw_high_hr_alert), getString(if (settings.highAlert) R.string.health_nav_on else R.string.health_nav_off), enabled = !busy) {
                                configure(settings.copy(highAlert = !settings.highAlert))
                            } }
                            if (settings.highAlert) item { StepControl(getString(R.string.hw_bpm_fmt, settings.highBpm), settings.highBpm, 100..200) { configure(settings.copy(highBpm = it)) } }
                            item { WatchListAction(getString(R.string.hw_low_hr_alert), getString(if (settings.lowAlert) R.string.health_nav_on else R.string.health_nav_off), enabled = !busy) {
                                configure(settings.copy(lowAlert = !settings.lowAlert))
                            } }
                            if (settings.lowAlert) item { StepControl(getString(R.string.hw_bpm_fmt, settings.lowBpm), settings.lowBpm, 30..60) { configure(settings.copy(lowBpm = it)) } }
                        }
                    }
                    "stress" -> {
                        for (mode in StressMode.entries) item {
                            WatchListAction(stressModeLabel(mode),
                                primary = mode == settings.stressMode, enabled = !busy) {
                                configure(settings.copy(stressMode = mode))
                            }
                        }
                        item { WatchDetail(getString(R.string.health_feature_stress_manual_hint)) }
                    }
                    "sleep" -> {
                        item { WatchListAction(
                            getString(R.string.health_nav_sleep_settings),
                            getString(if (settings.overnight) R.string.health_nav_on else R.string.health_nav_off),
                            glyph = WatchGlyph.Settings
                        ) { open("sleep_settings") } }
                    }
                    "sleep_settings" -> {
                        item { WatchListAction(getString(R.string.hw_sleep_tracking), getString(if (settings.overnight) R.string.health_nav_on else R.string.health_nav_off), glyph = WatchGlyph.Sleep, enabled = !busy) {
                            configure(settings.copy(overnight = !settings.overnight, rawPpg = false))
                        } }
                        val start = settings.scheduleStartHour
                        val end = settings.scheduleEndHour
                        item { WatchListAction(getString(R.string.hw_sleep_schedule), getString(if (start == null) R.string.hw_sleep_sched_auto else R.string.hw_sleep_sched_manual), glyph = WatchGlyph.Clock, enabled = !busy) {
                            configure(settings.copy(scheduleStartHour = if (start == null) 23 else null, scheduleEndHour = if (start == null) 7 else null))
                        } }
                        if (start != null && end != null) {
                            item { StepControl(getString(R.string.hw_from_hour_fmt, start), start, 0..23) { if (it != end) configure(settings.copy(scheduleStartHour = it)) } }
                            item { StepControl(getString(R.string.hw_until_hour_fmt, end), end, 0..23) { if (it != start) configure(settings.copy(scheduleEndHour = it)) } }
                        }
                        if (settings.overnight) {
                            val status = when {
                                heartGrant != null -> getString(R.string.health_feature_sensor_permission_needed)
                                sleepV2Supported == null -> getString(R.string.health_feature_checking_sensors)
                                sleepV2Supported != true && policyBlocked -> getString(R.string.health_feature_samsung_sensor_denied)
                                sleepV2Supported != true -> getString(R.string.health_feature_sensor_unsupported)
                                settings.sleepV2 -> getString(R.string.health_nav_on)
                                else -> getString(R.string.health_feature_off)
                            }
                            val canEnable = sleepV2Supported == true && heartGrant == null
                            item { WatchListAction(getString(if (settings.sleepV2) R.string.hw_sleep_stages_on else R.string.hw_sleep_stages_off), status,
                                enabled = !busy && (settings.sleepV2 || canEnable)) {
                                configure(settings.copy(sleepV2 = !settings.sleepV2))
                            } }
                            if (sleepV2Supported == false && heartGrant == null && policyBlocked) {
                                item { WatchDetail(getString(R.string.wear_measure_samsung_policy_guidance)) }
                                item { WatchListAction(getString(R.string.hw_retry_samsung), glyph = WatchGlyph.Reconnect) { client.retryPolicy(); revision++ } }
                            } else {
                                item { WatchDetail(if (sleepV2Supported == false && heartGrant == null)
                                    getString(R.string.hw_sleep_v4_missing)
                                else getString(R.string.hw_sleep_v4_detail)) }
                            }
                        }
                        if (settings.overnight && settings.sleepV2 && settings.scheduleStartHour != null) item {
                            WatchListAction(getString(R.string.hw_daytime_naps), getString(if (settings.daytimeNaps) R.string.health_nav_on else R.string.health_nav_off), enabled = !busy) {
                                configure(settings.copy(daytimeNaps = !settings.daytimeNaps))
                            }
                            WatchDetail(getString(R.string.hw_daytime_naps_detail))
                        }
                        if (settings.sleepV2) item { WatchDetail(getString(R.string.health_feature_sleep_v2_unsynced)) }
                        item { WatchDetail(getString(R.string.health_feature_night_oxygen, getString(NightAuxiliaryCapabilities.oxygen.labelRes))) }
                        if (settings.overnight && settings.sleepV2) {
                            val canEnable = nightTemperatureStatus == AuxiliaryAvailability.AVAILABLE_CONTINUOUS
                            val tempStatus = when {
                                nightTemperatureStatus == null -> getString(R.string.health_feature_checking_continuous_sensor)
                                !canEnable -> nightTemperatureStatus?.let { getString(it.labelRes) } ?: getString(R.string.health_feature_unavailable)
                                settings.nightTemperatureSharing -> getString(R.string.hw_temp_sharing_on)
                                settings.nightTemperature -> getString(R.string.hw_temp_watch_only)
                                else -> getString(R.string.health_feature_off)
                            }
                            item { WatchListAction(if (settings.nightTemperature) getString(R.string.health_feature_night_temperature_off) else getString(R.string.health_feature_night_temperature),
                                tempStatus, enabled = !busy && (settings.nightTemperature || canEnable)) {
                                configure(settings.copy(nightTemperature = !settings.nightTemperature))
                            } }
                            if (nightTemperatureStatus == AuxiliaryAvailability.PERMISSION_MISSING ||
                                nightTemperatureStatus == AuxiliaryAvailability.BACKGROUND_DENIED) {
                                val grant = if (nightTemperatureStatus == AuxiliaryAvailability.PERMISSION_MISSING)
                                    HealthPermissions.missingFor(this@HealthWorkspaceActivity, HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS).firstOrNull()
                                else backgroundGrant
                                if (grant != null) item { WatchListAction(getString(R.string.health_feature_allow_temperature), glyph = WatchGlyph.Temperature) { request.launch(grant) } }
                            }
                            if (settings.nightTemperature) {
                                item { WatchListAction(getString(if (settings.shareNightTemperature) R.string.hw_temp_stop_sharing
                                    else R.string.hw_temp_share_future), enabled = !busy) {
                                    configure(settings.copy(shareNightTemperature = !settings.shareNightTemperature))
                                } }
                            }
                            item { WatchDetail(getString(R.string.hw_temp_share_detail)) }
                        } else {
                            item { WatchDetail(getString(R.string.health_feature_temperature_requirements)) }
                        }
                        item { WatchDetail(getString(R.string.hw_sleep_battery_note)) }
                    }
                    "sync" -> {
                        item { WatchDetail(if (candidate == null) getString(R.string.hw_iphone_disconnected) else getString(R.string.hw_connected_to_fmt, candidate)) }
                        item { WatchListAction(getString(R.string.hw_iphone_sync), getString(if (synced) R.string.health_nav_on else R.string.health_nav_off), enabled = !busy) {
                            val desired = !synced
                            if (!HealthWatchSync.setEnabled(this@HealthWorkspaceActivity, desired, if (desired) candidate else null))
                                message = getString(R.string.hw_sync_need_bonded)
                            else message = getString(if (desired) R.string.hw_sync_enabled_msg else R.string.hw_sync_off_msg)
                            synced = HealthWatchSync.isEnabled(this@HealthWorkspaceActivity)
                        } }
                        item { WatchListAction(getString(R.string.hw_sync_now), glyph = WatchGlyph.Sync, enabled = !busy) {
                            scope.launch {
                                try { syncPending(HealthRecordStore(this@HealthWorkspaceActivity), showStatus = true) }
                                catch (e: CancellationException) { throw e }
                                catch (_: Exception) { message = getString(R.string.hw_sync_queue_error) }
                            }
                        } }
                        item { WatchDetail(if (lastSync == 0L) getString(R.string.hw_no_completed_sync) else getString(R.string.hw_last_sync_fmt, java.text.DateFormat.getDateTimeInstance().format(java.util.Date(lastSync)))) }
                    }
                    "advanced" -> {
                        item { WatchListAction(getString(R.string.hw_activity_history), getString(if (settings.passive) R.string.health_nav_on else R.string.health_nav_off), glyph = WatchGlyph.Chart, enabled = !busy) {
                            configure(settings.copy(passive = !settings.passive))
                        } }
                        if (daylightSupported) {
                            item { WatchListAction(getString(R.string.hw_time_in_daylight), getString(if (daylightOn) R.string.health_nav_on else R.string.health_nav_off), enabled = !busy) {
                                val next = !daylightOn
                                val started = com.gw7.netbridge.health.sensors.DaylightTracker.setEnabled(this@HealthWorkspaceActivity, next)
                                daylightOn = com.gw7.netbridge.health.sensors.DaylightTracker.isEnabled(this@HealthWorkspaceActivity)
                                message = when {
                                    next && !started -> getString(R.string.hw_daylight_unavailable)
                                    daylightOn -> getString(R.string.hw_daylight_on)
                                    else -> getString(R.string.hw_daylight_off)
                                }
                                revision++
                            } }
                        }
                        if (samsungWatch) item { WatchListAction(getString(R.string.hw_ppg_title), getString(R.string.hw_ppg_detail)) {
                            startActivity(Intent(this@HealthWorkspaceActivity, com.gw7.netbridge.health.sensors.PpgOnDemandActivity::class.java))
                        } }
                        item { WatchListAction(getString(R.string.hw_diagnostics), getString(R.string.hw_diagnostics_detail), glyph = WatchGlyph.Diagnostics) {
                            startActivity(Intent(this@HealthWorkspaceActivity, com.gw7.netbridge.health.pixel.PixelProbeActivity::class.java))
                        } }
                        item { WatchDetail(getString(R.string.health_feature_active_time_coverage, getString(NightAuxiliaryCapabilities.activityDay.labelRes))) }
                        capabilities?.let { status ->
                            item { WatchDetail(if (samsungWatch) getString(R.string.hw_caps_samsung_fmt, status.samsung.size, status.public.size) else getString(R.string.hw_caps_wear_fmt, status.public.size)) }
                            val missing = if (samsungWatch) status.samsung.flatMap { HealthPermissions.missingFor(this@HealthWorkspaceActivity, it, SensorSource.SAMSUNG) }.distinct() else emptyList()
                            for (permission in missing) item {
                                val label = when (permission) {
                                    Manifest.permission.ACTIVITY_RECOGNITION -> getString(R.string.hw_allow_activity)
                                    "android.permission.health.READ_HEART_RATE" -> getString(R.string.hw_allow_hr_access)
                                    "android.permission.health.READ_SKIN_TEMPERATURE" -> getString(R.string.health_feature_allow_temperature)
                                    "android.permission.health.READ_OXYGEN_SATURATION" ->
                                        getString(R.string.hw_allow_perm_fmt, getString(R.string.wear_measure_oxygen))
                                    else -> getString(R.string.wear_measure_allow_sensor)
                                }
                                WatchListAction(label, glyph = WatchGlyph.Shield) { request.launch(permission) }
                            }
                        }
                        if (settings.overnight && !settings.sleepV2 && (samsungWatch || settings.rawPpg)) item { WatchListAction(getString(if (settings.rawPpg) R.string.hw_stop_raw_ppg else R.string.hw_record_raw_ppg)) { configure(settings.copy(rawPpg = !settings.rawPpg)) } }
                        if (policyBlocked) {
                            item { WatchDetail(getString(R.string.wear_measure_samsung_policy_guidance)) }
                            item { WatchListAction(getString(R.string.hw_retry)) { client.retryPolicy(); revision++ } }
                        }
                    }
                    "privacy" -> {
                        item { WatchListAction(getString(R.string.health_nav_profile), glyph = WatchGlyph.Health) { open("profile") } }
                        if (synced && (samsungWatch || HealthWatchSync.isRawExportEnabled(this@HealthWorkspaceActivity))) item { WatchListAction(getString(if (HealthWatchSync.isRawExportEnabled(this@HealthWorkspaceActivity)) R.string.hw_stop_share_raw_ppg else R.string.hw_share_raw_ppg)) {
                            HealthWatchSync.setRawExportEnabled(this@HealthWorkspaceActivity, !HealthWatchSync.isRawExportEnabled(this@HealthWorkspaceActivity)); revision++
                        } }
                        if (profile != null) item {
                            WatchListAction(getString(R.string.health_nav_delete_profile), glyph = WatchGlyph.Delete, enabled = !busy) {
                                open("erase_profile")
                            }
                        }
                        item { WatchListAction(getString(R.string.health_nav_erase_health), glyph = WatchGlyph.Delete, enabled = !busy) {
                            open("erase_health")
                        } }
                    }
                    "erase_profile" -> {
                        item { WatchDetail(getString(R.string.health_nav_profile_erase_detail)) }
                        item { WatchListAction(getString(R.string.health_nav_delete_profile), glyph = WatchGlyph.Delete, enabled = !busy) {
                            busy = true
                            scope.launch {
                                try {
                                    HealthRecordStore(this@HealthWorkspaceActivity).deleteProfile()
                                    profile = null
                                    revision++
                                    if (route == "erase_profile") open("privacy")
                                    message = getString(R.string.health_nav_profile_deleted)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    message = getString(R.string.health_nav_profile_delete_failed)
                                } finally {
                                    busy = false
                                }
                            }
                        } }
                    }
                    "erase_health" -> {
                        item { WatchDetail(getString(R.string.health_nav_erase_detail)) }
                        item { WatchListAction(getString(R.string.health_nav_confirm_erase), glyph = WatchGlyph.Delete, enabled = !busy) {
                            open("today")
                            configure(HealthSettings())
                        } }
                    }
                }
                if (page == "today" && !activityAllowed) item {
                    WatchListAction(
                        getString(R.string.health_nav_allow_steps), getString(R.string.health_nav_allow_steps_detail),
                        glyph = WatchGlyph.Steps
                    ) { request.launch(Manifest.permission.ACTIVITY_RECOGNITION) }
                }
                if (page == "today" && activityAllowed && !settings.passive) item {
                    WatchListAction(
                        getString(R.string.health_nav_enable_activity), getString(R.string.health_nav_activity_required),
                        glyph = WatchGlyph.Steps, enabled = !busy
                    ) { configure(settings.copy(passive = true)) }
                }
                if (paused && (settings.checkStill || settings.continuous) && page in listOf("heart", "advanced"))
                    item { WatchDetail(getString(R.string.hw_power_paused_hr)) }
                if (page == "today" && heartGrant != null && (settings.checkStill || settings.continuous || settings.overnight)) {
                    item { WatchListAction(getString(R.string.health_nav_sensor_access), glyph = WatchGlyph.Shield) {
                        open(if (settings.checkStill || settings.continuous) "heart" else "sleep")
                    } }
                }
                if (settings.background && page in listOf("heart", "sleep", "sleep_settings", "stress", "advanced")) {
                    if (!activityAllowed && (settings.passive || settings.overnight)) item {
                        WatchListAction(getString(R.string.hw_allow_activity), getString(R.string.hw_allow_activity_detail), glyph = WatchGlyph.Steps) {
                            request.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                        }
                    }
                }
                if (page != "today") item {
                    val label = if (page == "erase_health" || page == "erase_profile") R.string.health_nav_cancel else R.string.health_nav_back
                    WatchListAction(getString(label), glyph = WatchGlyph.Back) { goBack?.invoke() }
                }
            }
        }
    }
}
