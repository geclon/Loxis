package com.gw7.netbridge.health.measure

import android.content.Context
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.os.PowerManager
import com.gw7.netbridge.BuildConfig
import com.gw7.netbridge.R
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.gw7.netbridge.health.BodyProfileEditor
import com.gw7.netbridge.health.background.HealthBackground
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.ipc.HealthClientException
import com.gw7.netbridge.health.ipc.HealthPermissions
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.sync.HealthWatchSync
import com.gw7.netbridge.ui.*
import kotlin.math.roundToInt
import kotlinx.coroutines.*

/** On non-Samsung watches, a vendor probe or an extended event shape never becomes a measurement. */
internal fun Measure.isPublicMeasurement(): Boolean =
    this in setOf(Measure.HEART, Measure.VARIABILITY, Measure.STRESS, Measure.BREATHING)

internal fun Measure.displayTitle(context: Context): String = context.getString(
    when (this) {
        Measure.HEART -> R.string.health_nav_heart
        Measure.VARIABILITY -> R.string.wear_measure_variability
        Measure.BREATHING -> R.string.wear_measure_breathing
        Measure.OXYGEN -> R.string.wear_measure_oxygen
        Measure.TEMPERATURE -> R.string.wear_measure_temperature
        Measure.BODY -> R.string.wear_measure_body
        Measure.ECG -> R.string.wear_measure_ecg
        Measure.RUN -> R.string.wear_measure_sweat
        Measure.STRESS -> R.string.wear_measure_stress
        Measure.MFBIA -> R.string.wear_measure_mfbia
    }
)

internal fun Measure.hintLabel(context: Context): String = context.getString(
    when (this) {
        Measure.HEART -> R.string.wear_measure_hint_heart
        Measure.VARIABILITY, Measure.STRESS -> R.string.wear_measure_hint_hrv
        Measure.BREATHING -> R.string.wear_measure_hint_breathing
        Measure.OXYGEN -> R.string.wear_measure_hint_oxygen
        Measure.TEMPERATURE -> R.string.wear_measure_hint_temperature
        Measure.BODY -> R.string.wear_measure_hint_body
        Measure.ECG -> R.string.wear_measure_hint_ecg
        Measure.RUN -> R.string.wear_measure_hint_run
        Measure.MFBIA -> R.string.wear_measure_hint_mfbia
    }
)

internal fun Measure.visibleOnWatch(
    samsungWatch: Boolean, caps: com.gw7.netbridge.health.ipc.HealthCapabilities?,
): Boolean = samsungWatch || (isPublicMeasurement() && (this == Measure.BREATHING ||
    caps?.let { resolve(it.copy(samsung = emptySet(), samsungDiscoveryFailure = null)) != null } == true))

/** A non-exported foreground screen. Opening the screen (even from a phone request) is not consent. */
class MeasurementActivity : ComponentActivity() {
    companion object {
        const val EXTRA_REMOTE_MEASURE = "loxis.extra.REMOTE_MEASURE"

        @Volatile private var cachedConsent: Boolean? = null // Rendering hint only; never authorizes a measurement.
        /** Last successful sensor probe. Reusing it makes a reopened screen render Start instantly. */
        @Volatile private var cachedCaps: com.gw7.netbridge.health.ipc.HealthCapabilities? = null
    }

    private val client by lazy { HealthPlatformClient(this) }
    private val store by lazy { HealthRecordStore(this) }
    private var active: Job? = null
    private var activeEcgDiagnostic: EcgAttemptDiagnostics? = null
    private fun ecgContext(diagnostic: EcgAttemptDiagnostics?) {
        if (diagnostic != null) diagnostic.context(
            runCatching { getSystemService(PowerManager::class.java).isInteractive }.getOrNull(), resumed)
    }
    private var progress by mutableStateOf<Progress?>(null)
    private var message by mutableStateOf<String?>(null)
    private var choice by mutableStateOf<Measure?>(null)
    private var resumed by mutableStateOf(false)
    private var locked by mutableStateOf(true)
    private val keyguard get() = getSystemService(android.app.KeyguardManager::class.java)
    private fun refreshLock() {
        locked = keyguard.isDeviceLocked
        if (locked) stop(EcgDiagCause.DEVICE_LOCKED)
    }
    private val lockEvents = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, intent: android.content.Intent) {
            if (intent.action == android.content.Intent.ACTION_SCREEN_OFF) { locked = true; stop(EcgDiagCause.SCREEN_OFF) }
            else refreshLock()
        }
    }
    private var permissionRefresh by mutableStateOf(0)
    private var remoteLaunchKey: String? = null
    private val request = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        permissionRefresh++
        message = if (result.isNotEmpty() && result.values.all { it }) {
            if (choice == Measure.ECG) getString(R.string.health_feature_sensor_permission_granted)
            else getString(R.string.health_feature_permission_start)
        } else getString(R.string.health_feature_permission_denied)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        refreshLock()
        registerReceiver(lockEvents, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF).apply {
            addAction(android.content.Intent.ACTION_USER_PRESENT)
        })
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        remoteLaunchKey = intent?.getStringExtra(EXTRA_REMOTE_MEASURE)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        applyRemoteLaunch()
        setContent { NetBridgeWearTheme { Screen() } }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        remoteLaunchKey = intent.getStringExtra(EXTRA_REMOTE_MEASURE)
        applyRemoteLaunch()
    }

    /** A remote request selects its measurement before the first frame and consumes the pending ask. */
    private fun applyRemoteLaunch() {
        val key = remoteLaunchKey ?: return
        remoteLaunchKey = null
        HealthWatchSync.dismissRemoteNotification(this)
        val target = Measure.entries.firstOrNull { it.key == key } ?: return
        if (!Build.MANUFACTURER.equals("samsung", ignoreCase = true) && !target.isPublicMeasurement()) {
            choice = null
            message = getString(R.string.wear_measure_not_exposed)
        } else {
            choice = target
            message = null
        }
        val pending = HealthWatchSync.pending.value
        if (pending != null && pending.measurement == key) HealthWatchSync.take(pending.id)
    }

    override fun onDestroy() { unregisterReceiver(lockEvents); super.onDestroy() }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) refreshLock()
    }
    override fun onResume() { super.onResume(); refreshLock(); resumed = true; permissionRefresh++ }
    override fun onPause() {
        resumed = false
        stop(EcgDiagCause.ON_PAUSE)
        super.onPause()
    }
    private fun stop(cause: EcgDiagCause = EcgDiagCause.CANCELLED) {
        if (active?.isActive == true) {
            activeEcgDiagnostic?.reason(cause)
            ecgContext(activeEcgDiagnostic)
            active?.cancel()
            message = getString(R.string.wear_measure_session_stopped)
        }
        progress = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun <N : Number> Map<String, N>.firstNumber(vararg keys: String): N? {
        for (key in keys) this[key]?.let { return it }
        return null
    }

    /** Concise picker subtitle: guide summary with duration/status fallbacks. */
    private fun Measure.pickerDetail(caps: com.gw7.netbridge.health.ipc.HealthCapabilities?): String {
        if (this == Measure.BREATHING) return hintLabel(this@MeasurementActivity)
        if (caps == null) return getString(R.string.wear_measure_checking)
        return when {
            resolve(caps) == null -> getString(R.string.wear_measure_unavailable)
            this == Measure.RUN -> getString(R.string.wear_measure_run_minimum)
            else -> hintLabel(this@MeasurementActivity).ifBlank { getString(R.string.wear_measure_seconds, seconds) }
        }
    }

    @Composable private fun Screen() {
        if (locked) {
            WatchExpressivePage {
                item { WatchHeading(getString(R.string.wear_measure_unlock_review), pageTitle = true) }
                item { WatchListAction(getString(R.string.wear_measure_unlock), primary = true) {
                    keyguard.requestDismissKeyguard(this@MeasurementActivity, object : android.app.KeyguardManager.KeyguardDismissCallback() {
                        override fun onDismissSucceeded() = refreshLock()
                    })
                } }
            }
            return
        }
        val scope = rememberCoroutineScope()
        var minutes by remember { mutableIntStateOf(1) }
        // Seeded from the last probe so reopening renders instantly; the refresh stays async.
        var caps by remember { mutableStateOf(cachedCaps) }
        var probed by remember { mutableStateOf(false) }
        val samsungWatch = Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        LaunchedEffect(choice, caps, probed) {
            if (probed && choice == Measure.MFBIA && caps?.hasMultiFrequencyBia == false) {
                choice = null
                message = getString(R.string.wear_measure_mfbia_unavailable)
            } else if (!samsungWatch && probed && choice?.let { !it.visibleOnWatch(false, caps) } == true) {
                choice = null
                message = getString(R.string.wear_measure_not_exposed)
            }
        }
        var consent by remember { mutableStateOf(cachedConsent == true) }
        var consentLoaded by remember { mutableStateOf(cachedConsent != null) }
        val revision by HealthBackground.consentRevision.collectAsState()
        val remote by HealthWatchSync.pending.collectAsState()
        LaunchedEffect(revision, resumed) {
            if (!resumed) return@LaunchedEffect
            probed = false
            coroutineScope {
                val consentDeferred = async {
                    try { store.settings().enabled } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
                }
                val capsDeferred = async {
                    try { client.capabilities() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                }
                consent = consentDeferred.await()
                cachedConsent = consent
                consentLoaded = true
                if (!consent) { stop(EcgDiagCause.CONSENT); message = getString(R.string.health_feature_enable_collection) }
                val fresh = capsDeferred.await()?.let { if (samsungWatch) it else it.copy(samsung = emptySet(), samsungDiscoveryFailure = null) }
                cachedCaps = fresh
                caps = fresh
                probed = true
            }
        }
        var profile by remember { mutableStateOf<com.gw7.netbridge.health.sync.HealthUserProfile?>(null) }
        var editing by remember { mutableStateOf(false) }
        LaunchedEffect(choice, resumed, revision) {
            if (resumed) profile = runCatching { store.profile() }.getOrNull()
        }
        val selected = choice
        var ecgAction by remember(selected) { mutableStateOf(getString(R.string.wear_measure_record_ecg)) }
        var resultDetails by remember(selected) { mutableStateOf<String?>(null) }
        val live = progress
        val runStatus by SweatLossService.status.collectAsState()
        val selectedCaps = selected?.let { measure -> caps?.let(measure::sessionCapabilities) }
        val type = selectedCaps?.let { selected?.resolve(it) }
        val missing = remember(selected, type, selectedCaps, permissionRefresh) { type?.let { HealthPermissions.missingFor(this@MeasurementActivity, it, if (selectedCaps?.samsungName(it) != null) com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG else com.gw7.netbridge.health.ipc.SensorSource.WEAR) }.orEmpty() }
        fun startSession(selected: Measure) {
            val body = selected == Measure.BODY || selected == Measure.MFBIA
            if (active?.isCompleted != false && resumed && consent) {
                message = null
                resultDetails = null
                val warm = selected in setOf(Measure.HEART, Measure.VARIABILITY, Measure.STRESS)
                val route = caps?.let(selected::sessionCapabilities)
                val resolved = route?.let(selected::resolve)
                if (selected == Measure.ECG) ecgAction = getString(R.string.wear_measure_retry)
                val initialHint = when {
                    warm -> getString(R.string.health_feature_sensor_warming)
                    selected == Measure.ECG -> getString(R.string.health_feature_ecg_hold_button)
                    else -> getString(R.string.health_feature_preparing_measurement)
                }
                progress = Progress(initialHint, if (selected == Measure.BREATHING) minutes * 60 else selected.seconds, 0f)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val diagnostic = if (BuildConfig.ENABLE_HEALTH_ECG_DIAGNOSTICS && selected == Measure.ECG)
                    EcgAttemptDiagnostics(SystemClock.elapsedRealtime()) else null
                activeEcgDiagnostic = diagnostic
                ecgContext(diagnostic)
                active = scope.launch {
                    try {
                        if (keyguard.isDeviceLocked || !resumed) throw SessionIssue(getString(R.string.health_feature_unlock_watch), EcgDiagCause.DEVICE_LOCKED)
                        if (selected != Measure.BREATHING && resolved == null) throw SessionIssue(getString(R.string.health_feature_sensor_unavailable), EcgDiagCause.SENSOR_UNAVAILABLE)
                        val trackerProfile = if (!body) null else store.profile()?.let { com.gw7.netbridge.health.ipc.TrackerUserProfile(it.heightCm.toFloat(), it.weightKg.toFloat(), if (it.sex == "female") 0 else 1, it.age) }
                        val measured = HealthBackground.manualSession(selected != Measure.BREATHING) {
                            // Authoritative opt-in check inside sensorOwner lock; avoids a
                            // duplicate SQLite read before entering the session.
                            if (keyguard.isDeviceLocked || !resumed || !store.settings().enabled)
                                throw SessionIssue(getString(R.string.health_feature_unlock_and_enable_health),
                                    if (keyguard.isDeviceLocked || !resumed) EcgDiagCause.DEVICE_LOCKED else EcgDiagCause.CONSENT)
                            MeasurementSession(client, route, resolved, trackerProfile, diagnostic, this@MeasurementActivity)
                                .run(selected, minutes) { progress = it }
                        }
                        val record = if (selected == Measure.STRESS) store.stressWithBaseline(measured, manual = true) else measured
                        ensureActive()
                        if (resolved != null && route?.samsungName(resolved) != null && client.policyBlocked()) throw HealthClientException(com.gw7.netbridge.health.ipc.HealthFailure.SDK_POLICY_ERROR, getString(R.string.wear_measure_samsung_policy_guidance))
                        if (resolved != null && HealthPermissions.missingFor(this@MeasurementActivity, resolved, if (route?.samsungName(resolved) != null) com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG else com.gw7.netbridge.health.ipc.SensorSource.WEAR).isNotEmpty())
                            throw SessionIssue(getString(R.string.health_feature_permission_revoked), EcgDiagCause.PERMISSION)
                        if (keyguard.isDeviceLocked || !resumed)
                            throw SessionIssue(getString(R.string.health_feature_not_saved_check_storage), EcgDiagCause.DEVICE_LOCKED)
                        if (!store.settings().enabled)
                            throw SessionIssue(getString(R.string.health_feature_not_saved_check_storage), EcgDiagCause.CONSENT)
                        if (!store.append(record))
                            throw SessionIssue(getString(R.string.health_feature_not_saved_check_storage), EcgDiagCause.STORAGE)
                        diagnostic?.reason(EcgDiagCause.SAVED)
                        message = when (selected) {
                            Measure.BODY -> {
                                val fat = record.values.firstNumber("bodyFatPercent")
                                val muscle = record.values.firstNumber("skeletalMuscleMassKg")
                                val water = record.values.firstNumber("totalBodyWaterLiters")
                                val bmr = record.values.firstNumber("bmrKcal")
                                if (fat != null && muscle != null && water != null && bmr != null)
                                    getString(R.string.wear_measure_body_saved_fmt, fat, muscle, water, bmr)
                                else getString(R.string.wear_measure_body_saved)
                            }
                            Measure.MFBIA -> {
                                getString(R.string.wear_measure_mfbia_saved)
                            }
                            Measure.OXYGEN -> {
                                val spo2 = record.values.firstNumber("percent", "spo2Percent", "spo2")
                                val bpm = record.values.firstNumber("bpm", "heartRate")
                                val base = spo2?.let { getString(R.string.wear_measure_spo2_saved_fmt, it) } ?: getString(R.string.wear_measure_oxygen_saved)
                                if (bpm != null) base + " · " + getString(R.string.wear_workout_hr, bpm.roundToInt()) else base
                            }
                            Measure.TEMPERATURE -> record.values.firstNumber("celsius", "wristTemperatureC", "skinTemperatureC")
                                ?.let { getString(R.string.wear_measure_temp_saved_fmt, it) } ?: getString(R.string.wear_measure_temp_saved)
                            Measure.ECG -> {
                                ecgAction = getString(R.string.wear_measure_record_again)
                                listOfNotNull(
                                    ecgSavedLabel(record.values, this@MeasurementActivity),
                                    ecgBpmLabel(record.values.firstNumber("bpm", "heartRate"), this@MeasurementActivity),
                                    ecgSignalQualityLabel(record.values, this@MeasurementActivity)
                                ).joinToString("\n")
                            }
                            Measure.HEART -> record.values.firstNumber("bpm", "heartRate")
                                ?.let { getString(R.string.wear_workout_hr, it.roundToInt()) } ?: getString(R.string.wear_measure_hr_saved)
                            Measure.VARIABILITY -> {
                                val sdnn = record.values.firstNumber("sdnnMs")
                                val rmssd = record.values.firstNumber("rmssdMs")
                                if (sdnn != null && rmssd != null) {
                                    resultDetails = getString(R.string.wear_measure_hrv_saved_fmt, sdnn, rmssd)
                                }
                                getString(R.string.wear_measure_hrv_saved)
                            }
                            Measure.STRESS -> {
                                val baseline = record.values.firstNumber("stressBaselinePairs")?.takeIf { it in 0.0..30.0 && it % 1.0 == 0.0 }
                                val meanBpm = record.values.firstNumber("stressIbiMeanBpm")?.takeIf { it in 30.0..200.0 }
                                val sdnn = record.values.firstNumber("sdnnMs")
                                val rmssd = record.values.firstNumber("rmssdMs")
                                val estimate = record.values.firstNumber("stressIndexV2")?.takeIf {
                                    record.quality == "estimated" && baseline != null && baseline >= 7 &&
                                        meanBpm != null && rmssd != null && rmssd > 0.0 && rmssd <= 1_700.0 &&
                                        it in 0.0..100.0 && it % 5.0 == 0.0
                                }
                                val parts = mutableListOf<String>()
                                if (estimate != null)
                                    parts += getString(R.string.health_feature_stress_estimate, estimate.toInt())
                                else if (baseline != null && baseline < 7 && meanBpm != null && rmssd != null && rmssd > 0.0)
                                    parts += getString(R.string.health_feature_stress_baseline, baseline.toInt())
                                else
                                    parts += getString(R.string.health_feature_stress_no_estimate)
                                meanBpm?.let { parts += getString(R.string.wear_workout_hr, it.roundToInt()) }
                                if (sdnn != null && rmssd != null) {
                                    resultDetails = getString(R.string.wear_measure_stress_hrv_fmt, sdnn, rmssd)
                                }
                                parts.joinToString(" · ")
                            }
                            Measure.BREATHING -> getString(R.string.wear_measure_breathing_saved_fmt, minutes)
                            else -> getString(R.string.wear_measure_session_saved)
                        }
                    } catch (e: CancellationException) { diagnostic?.reason(EcgDiagCause.CANCELLED); throw e }
                      catch (e: SessionIssue) { diagnostic?.reason(e.ecgCause ?: EcgDiagCause.UNKNOWN); message = e.display }
                      catch (e: HealthClientException) { diagnostic?.reason(ecgFailureCode(e)); message = getString(e.messageResource()) }
                      catch (_: Exception) { diagnostic?.reason(EcgDiagCause.UNKNOWN); message = getString(R.string.health_feature_session_failed) }
                    finally {
                        ecgContext(diagnostic)
                        progress = null; window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }.also { job ->
                    diagnostic?.let { d -> job.invokeOnCompletion { cause ->
                        d.logOnce(SystemClock.elapsedRealtime(),
                            if (cause is CancellationException) EcgDiagCause.CANCELLED else EcgDiagCause.UNKNOWN)
                    } }
                }
            }
        }
        if (editing) {
            val canStart = selected != null && selected != Measure.RUN && type != null && consent && resumed && missing.isEmpty()
            BackHandler { editing = false }
            BodyProfileEditor(store, profile, { editing = false }, startAfterSave = canStart) {
                profile = it
                editing = false
                if (canStart) startSession(selected)
                else message = getString(R.string.wear_measure_profile_saved_start)
            }
            return
        }
        fun back() { stop(); if (selected == null) finish() else { choice = null; message = null } }
        BackHandler { back() }
        key(selected, live != null, message, remote?.id) { WatchExpressivePage {
            if (selected != null && live == null) {
                val hasMessage = message != null
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(top = if (hasMessage) 0.dp else 4.dp, bottom = if (hasMessage) 0.dp else 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(if (hasMessage) 2.dp else 4.dp)
                    ) {
                        MeasureIconBadge(selected.key, size = if (hasMessage) 24.dp else 36.dp)
                        Text(
                            selected.displayTitle(this@MeasurementActivity),
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            maxLines = if (hasMessage) 1 else 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            style = if (hasMessage) MaterialTheme.typography.title3 else MaterialTheme.typography.title2,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colors.onBackground
                        )
                        message?.let { note ->
                            Text(
                                note,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp).then(
                                    if (selected == Measure.ECG) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
                                ),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                style = MaterialTheme.typography.caption2,
                                color = MaterialTheme.colors.onSurfaceVariant
                            )
                        } ?: Text(
                            when {
                                selected == Measure.ECG && type != null -> getString(R.string.health_feature_ecg_rest_arms)
                                selected == Measure.RUN && !runStatus.active -> getString(R.string.wear_measure_run_minimum)
                                else -> selected.hintLabel(this@MeasurementActivity)
                            },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            maxLines = if (selected == Measure.ECG) Int.MAX_VALUE else 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.caption2,
                            color = MaterialTheme.colors.onSurfaceVariant
                        )
                    }
                }
            } else if (selected != null) {
                item {
                    Text(
                        selected.displayTitle(this@MeasurementActivity),
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 0.dp),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.title3,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colors.onBackground
                    )
                }
            } else {
                item { WatchHeading(getString(R.string.wear_measure_title), pageTitle = true) }
            }
            if (selected == null || live != null) {
                message?.let { note -> item { WatchDetail(note, centered = true) } }
            }
            if (selected == null) {
                val pending = remote
                if (pending?.settings != null) item { WatchListAction(getString(R.string.wear_measure_review_settings)) { finish() } }
                if (pending?.profile != null) {
                    item { WatchHeading(getString(R.string.wear_measure_paired_profile)) }
                    val proposed = pending.profile
                    item {
                        val sexLabel = when (proposed.sex) {
                            "male" -> R.string.wear_measure_profile_male
                            "female" -> R.string.wear_measure_profile_female
                            "other" -> R.string.wear_measure_profile_other
                            else -> R.string.wear_measure_profile_unknown
                        }
                        WatchDetail(getString(
                            R.string.wear_measure_profile_summary_fmt,
                            proposed.heightCm, proposed.weightKg, proposed.age, getString(sexLabel)
                        ))
                    }
                    item { WatchListAction(getString(R.string.wear_measure_save_watch)) { scope.launch {
                        val acceptedAt = System.currentTimeMillis()
                        val confirmed = HealthWatchSync.take(pending.id)?.profile ?: return@launch
                        message = getString(if (runCatching { store.saveProfile(confirmed, acceptedAt) }.getOrDefault(false)) R.string.wear_measure_profile_saved else R.string.wear_measure_profile_save_failed)
                    } } }
                    item { WatchListAction(getString(R.string.wear_measure_decline)) { HealthWatchSync.take(pending.id) } }
                }
                if (pending?.measurement != null) {
                    val target = Measure.entries.firstOrNull { it.key == pending.measurement }?.takeUnless {
                        !it.visibleOnWatch(samsungWatch, caps) || (it == Measure.MFBIA && caps?.hasMultiFrequencyBia != true)
                    }
                    item { WatchHeading(getString(R.string.wear_measure_paired_request)) }
                    if (target != null) item { WatchListAction(getString(R.string.wear_measure_review_kind, target.displayTitle(this@MeasurementActivity))) {
                        if (HealthWatchSync.take(pending.id) != null) { choice = target; message = null }
                    } }
                    if (target == null && (probed || pending.measurement == Measure.MFBIA.key && caps?.hasMultiFrequencyBia == false))
                        item { WatchDetail(getString(R.string.wear_measure_not_exposed)) }
                    item { WatchListAction(getString(R.string.wear_measure_decline_request)) { HealthWatchSync.take(pending.id) } }
                }
                if (!samsungWatch && !probed && caps == null) item { WatchDetail(getString(R.string.wear_measure_checking_public)) }
                for (option in Measure.primary.filter { it.visibleOnWatch(samsungWatch, caps) }) item {
                    val glyph = when (option) {
                        Measure.HEART -> WatchGlyph.Heart
                        Measure.VARIABILITY, Measure.STRESS -> WatchGlyph.Stress
                        Measure.BREATHING -> WatchGlyph.Clock
                        Measure.OXYGEN -> WatchGlyph.Oxygen
                        Measure.TEMPERATURE -> WatchGlyph.Temperature
                        Measure.BODY, Measure.MFBIA -> WatchGlyph.Chart
                        Measure.ECG -> WatchGlyph.Pulse
                        Measure.RUN -> WatchGlyph.Run
                    }
                    WatchListAction(option.displayTitle(this@MeasurementActivity), option.pickerDetail(caps), glyph = glyph) {
                        choice = option
                        message = null
                    }
                }
            } else if (live != null) {
                val accent = measureAccent(selected.key)
                item {
                    if (selected == Measure.ECG) {
                        EcgLiveReadout(live, accent)
                    } else if (selected == Measure.BREATHING) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            BreathingPaceRing(
                                elapsedSec = (minutes * 60 - live.remaining).coerceAtLeast(0),
                                remainingSec = live.remaining,
                                accent = accent
                            )
                        }
                    } else {
                        val fraction = live.fraction.coerceIn(0f, 1f)
                        val showingSensorProgress =
                            (selected == Measure.BODY || selected == Measure.MFBIA) && fraction > 0f
                        LiveMeasurementStage(
                            key = selected.key,
                            value = if (showingSensorProgress) "${(fraction * 100).toInt()}%" else getString(R.string.wear_measure_seconds, live.remaining),
                            caption = if (showingSensorProgress) selected.displayTitle(this@MeasurementActivity) else getString(R.string.wear_health_time_left),
                            fraction = fraction,
                            accent = accent
                        )
                    }
                }
                if (selected != Measure.ECG && selected != Measure.BREATHING) item { WatchDetail(live.guidance, centered = true) }
                item { WatchListAction(getString(if (selected == Measure.ECG) R.string.wear_measure_cancel_ecg else R.string.wear_measure_stop), glyph = WatchGlyph.Stop, primary = true) { stop() } }
            } else {
                val body = selected == Measure.BODY || selected == Measure.MFBIA
                resultDetails?.takeIf { consent && message != null }?.let { details ->
                    item {
                        var expanded by remember(details) { mutableStateOf(false) }
                        WatchListAction(
                            label = getString(if (expanded) R.string.feature_clipboard_less else R.string.wear_measure_details),
                            detail = if (expanded) details else null,
                            glyph = WatchGlyph.Chart
                        ) { expanded = !expanded }
                    }
                }
                if (caps != null && selected != Measure.BREATHING && type == null) {
                    item { WatchDetail(if (selected == Measure.ECG) getString(R.string.health_feature_ecg_unavailable)
                        else getString(R.string.health_feature_watch_sensor_unavailable)) }
                } else {
                    when {
                        selected == Measure.RUN && runStatus.active -> Unit
                        !consentLoaded -> item { WatchDetail(getString(R.string.wear_measure_checking)) }
                        !consent -> item { WatchDetail(getString(R.string.health_feature_enable_collection)) }
                        // Breathing needs no sensor: never wait on the capabilities probe.
                        selected == Measure.BREATHING -> item { WatchListAction(getString(R.string.wear_measure_start), glyph = WatchGlyph.Play, primary = true, enabled = resumed) { startSession(selected) } }
                        caps == null -> item { WatchDetail(getString(if (probed) R.string.wear_measure_sensors_unavailable_retry else R.string.wear_measure_checking_sensors)) }
                        missing.isNotEmpty() -> item { WatchListAction(getString(if (selected == Measure.RUN) R.string.wear_measure_allow_sensor_activity else R.string.wear_measure_allow_sensor), primary = true) { request.launch(missing.toTypedArray()) } }
                        (body || selected == Measure.RUN) && profile == null -> item { WatchListAction(getString(R.string.wear_measure_setup_profile), primary = true) { editing = true } }
                        selected == Measure.RUN -> item { WatchListAction(getString(R.string.wear_measure_start_run), glyph = WatchGlyph.Play, primary = true, enabled = resumed) {
                            scope.launch {
                                message = null
                                if (!keyguard.isDeviceLocked && resumed && store.settings().enabled) {
                                    try {
                                        startForegroundService(android.content.Intent(this@MeasurementActivity, SweatLossService::class.java).setAction(SweatLossService.START))
                                    } catch (_: IllegalStateException) { message = getString(R.string.wear_measure_keep_open_run) }
                                      catch (_: SecurityException) { message = getString(R.string.wear_measure_allow_run_settings) }
                                } else message = getString(R.string.health_feature_unlock_and_enable_health)
                            }
                        } }
                        else -> {
                            item {
                                WatchListAction(
                                    label = if (selected == Measure.ECG) ecgAction else getString(R.string.wear_measure_start),
                                    glyph = WatchGlyph.Play,
                                    primary = true,
                                    enabled = resumed
                                ) { startSession(selected) }
                            }
                        }
                    }
                    if (selected != Measure.RUN || !runStatus.active) item { MeasurePrepGuideCard(selected.key) }
                    if (selected == Measure.ECG) item { WatchDetail(getString(R.string.health_feature_ecg_wellness), centered = true) }
                }
                if ((body || (selected == Measure.RUN && !runStatus.active)) && profile != null) item { WatchListAction(getString(R.string.wear_measure_edit_profile)) { editing = true } }
                if (selected == Measure.BODY && caps?.hasMultiFrequencyBia == true) item { WatchListAction(getString(R.string.wear_measure_mfbia)) { choice = Measure.MFBIA; message = null } }
                if (selected == Measure.VARIABILITY) item { WatchListAction(getString(R.string.wear_measure_stress_check)) { choice = Measure.STRESS; message = null } }
                if (selected == Measure.BREATHING) item { WatchListAction(getString(R.string.wear_measure_duration_fmt, minutes), detail = getString(R.string.wear_measure_tap_change)) {
                    minutes = when (minutes) { 1 -> 3; 3 -> 5; else -> 1 }
                } }
                if (selected == Measure.RUN) {
                    if (consentLoaded && consent && runStatus.text.isNotEmpty()) {
                        runStatus.fraction?.let { fraction ->
                            item {
                                LiveMeasurementStage(
                                    key = Measure.RUN.key,
                                    value = "${(fraction * 100).toInt()}%",
                                    caption = getString(R.string.wear_measure_run_minimum),
                                    fraction = fraction
                                )
                            }
                        }
                        item { WatchDetail(runStatus.text, centered = true) }
                    }
                    if (runStatus.active) {
                        item { WatchListAction(getString(R.string.wear_measure_finish_run), enabled = runStatus.canFinish) { startService(android.content.Intent(this@MeasurementActivity, SweatLossService::class.java).setAction(SweatLossService.FINISH)) } }
                        item { WatchListAction(getString(R.string.wear_measure_cancel_run)) { startService(android.content.Intent(this@MeasurementActivity, SweatLossService::class.java).setAction(SweatLossService.CANCEL)) } }
                    }
                }
                if (samsungWatch && client.policyBlocked()) item { WatchListAction(getString(R.string.wear_measure_retry_samsung)) { client.retryPolicy(); scope.launch {
                    val fresh = runCatching { client.capabilities() }.getOrNull()
                    if (fresh != null) cachedCaps = fresh
                    caps = fresh ?: caps
                } } }
            }
            if (live == null) item { WatchListAction(getString(if (selected == null) R.string.wear_measure_done else R.string.wear_health_back),
                glyph = if (selected == null) WatchGlyph.Check else WatchGlyph.Back) { back() } }
        } }
    }
}
