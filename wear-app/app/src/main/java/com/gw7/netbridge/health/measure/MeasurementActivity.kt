package com.gw7.netbridge.health.measure

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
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
import java.util.Locale
import kotlinx.coroutines.*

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
    private var progress by mutableStateOf<Progress?>(null)
    private var message by mutableStateOf<String?>(null)
    private var choice by mutableStateOf<Measure?>(null)
    private var resumed by mutableStateOf(false)
    private var locked by mutableStateOf(true)
    private val keyguard get() = getSystemService(android.app.KeyguardManager::class.java)
    private fun refreshLock() {
        locked = keyguard.isDeviceLocked
        if (locked) stop()
    }
    private val lockEvents = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, intent: android.content.Intent) {
            if (intent.action == android.content.Intent.ACTION_SCREEN_OFF) { locked = true; stop() }
            else refreshLock()
        }
    }
    private var permissionRefresh by mutableStateOf(0)
    private var remoteLaunchKey: String? = null
    private val request = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        permissionRefresh++
        message = if (result.isNotEmpty() && result.values.all { it }) "Permission granted. Tap Start when ready."
            else "Permission was not granted. Nothing was recorded."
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
        choice = target
        message = null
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
        stop()
        super.onPause()
    }
    private fun stop() {
        if (active?.isActive == true) {
            active?.cancel()
            message = "Session stopped."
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
        val subtitle = measureGuide(key).subtitle
        if (this == Measure.BREATHING) return subtitle.ifBlank { "1, 3 or 5 min" }
        if (caps == null) return "Checking watch"
        return when {
            resolve(caps) == null -> "Unavailable"
            this == Measure.RUN -> "At least 5 min and 2 km"
            else -> subtitle.ifBlank { "$seconds s" }
        }
    }

    @Composable private fun Screen() {
        if (locked) {
            WatchPage {
                item { WatchHeading("Unlock watch to review", pageTitle = true) }
                item { WatchAction("Unlock", primary = true) {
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
        LaunchedEffect(choice, caps, probed) {
            if (probed && choice == Measure.MFBIA && caps?.hasMultiFrequencyBia == false) {
                choice = null
                message = "Multi-frequency BIA is not available on this watch."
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
                if (!consent) { stop(); message = "Enable health collection on this watch first." }
                val fresh = capsDeferred.await()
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
        val live = progress
        val runStatus by SweatLossService.status.collectAsState()
        val selectedCaps = selected?.let { measure -> caps?.let(measure::sessionCapabilities) }
        val type = selectedCaps?.let { selected?.resolve(it) }
        val missing = remember(selected, type, selectedCaps, permissionRefresh) { type?.let { HealthPermissions.missingFor(this@MeasurementActivity, it, if (selectedCaps?.samsungName(it) != null) com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG else com.gw7.netbridge.health.ipc.SensorSource.WEAR) }.orEmpty() }
        fun startSession(selected: Measure) {
            val body = selected == Measure.BODY || selected == Measure.MFBIA
            if (active?.isCompleted != false && resumed && consent) {
                message = null
                val warm = selected in setOf(Measure.HEART, Measure.VARIABILITY, Measure.STRESS)
                val route = caps?.let(selected::sessionCapabilities)
                val resolved = route?.let(selected::resolve)
                progress = Progress(if (warm) "Warming up sensor… hold wrist still" else "Preparing measurement", if (selected == Measure.BREATHING) minutes * 60 else selected.seconds, 0f)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                active = scope.launch {
                    try {
                        if (keyguard.isDeviceLocked || !resumed) throw SessionIssue("Unlock the watch first.")
                        if (selected != Measure.BREATHING && resolved == null) throw SessionIssue("Sensor unavailable.")
                        val trackerProfile = if (!body) null else store.profile()?.let { com.gw7.netbridge.health.ipc.TrackerUserProfile(it.heightCm.toFloat(), it.weightKg.toFloat(), if (it.sex == "female") 0 else 1, it.age) }
                        val measured = HealthBackground.manualSession(selected != Measure.BREATHING) {
                            // Authoritative opt-in check inside sensorOwner lock; avoids a
                            // duplicate SQLite read before entering the session.
                            if (keyguard.isDeviceLocked || !resumed || !store.settings().enabled)
                                throw SessionIssue("Unlock the watch and enable Health first.")
                            MeasurementSession(client, route, resolved, trackerProfile).run(selected, minutes) { progress = it }
                        }
                        val record = if (selected == Measure.STRESS) store.stressWithBaseline(measured) else measured
                        ensureActive()
                        if (resolved != null && route?.samsungName(resolved) != null && client.policyBlocked()) throw HealthClientException(com.gw7.netbridge.health.ipc.HealthFailure.SDK_POLICY_ERROR, com.gw7.netbridge.health.ipc.SAMSUNG_POLICY_GUIDANCE)
                        if (resolved != null && HealthPermissions.missingFor(this@MeasurementActivity, resolved, if (route?.samsungName(resolved) != null) com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG else com.gw7.netbridge.health.ipc.SensorSource.WEAR).isNotEmpty())
                            throw SessionIssue("Sensor permission was revoked. Nothing was saved.")
                        if (keyguard.isDeviceLocked || !resumed || !store.settings().enabled || !store.append(record)) throw SessionIssue("Not saved. Check health collection and free storage.")
                        message = when (selected) {
                            Measure.BODY -> {
                                val fat = record.values.firstNumber("bodyFatPercent")
                                val muscle = record.values.firstNumber("skeletalMuscleMassKg")
                                val water = record.values.firstNumber("totalBodyWaterLiters")
                                val bmr = record.values.firstNumber("bmrKcal")
                                if (fat != null && muscle != null && water != null && bmr != null)
                                    String.format(Locale.getDefault(), "Body fat %.1f%% · Muscle %.1f kg · Water %.1f L · BMR %.0f kcal", fat, muscle, water, bmr)
                                else "Body analysis saved"
                            }
                            Measure.MFBIA -> {
                                val five = record.values.firstNumber("impedance5KOhm", "impedance5kOhm")
                                val fifty = record.values.firstNumber("impedance50KOhm", "impedance50kOhm")
                                if (five != null && fifty != null)
                                    String.format(Locale.getDefault(), "MF-BIA saved (5k %.0fΩ · 50k %.0fΩ)", five, fifty)
                                else "MF-BIA saved"
                            }
                            Measure.OXYGEN -> {
                                val spo2 = record.values.firstNumber("percent", "spo2Percent", "spo2")
                                val bpm = record.values.firstNumber("bpm", "heartRate")
                                val base = spo2?.let { String.format(Locale.getDefault(), "SpO2 %.0f%%", it) } ?: "Oxygen reading saved"
                                if (bpm != null) base + " · " + String.format(Locale.getDefault(), "%.0f bpm", bpm) else base
                            }
                            Measure.TEMPERATURE -> record.values.firstNumber("celsius", "wristTemperatureC", "skinTemperatureC")
                                ?.let { String.format(Locale.getDefault(), "Wrist %.1f °C", it) } ?: "Temperature saved"
                            Measure.ECG -> record.values.firstNumber("bpm", "heartRate")
                                ?.let { "ECG saved · " + String.format(Locale.getDefault(), "%.0f bpm", it) } ?: "ECG saved"
                            Measure.HEART -> record.values.firstNumber("bpm", "heartRate")
                                ?.let { String.format(Locale.getDefault(), "%.0f bpm", it) } ?: "Heart rate saved"
                            Measure.VARIABILITY -> {
                                val sdnn = record.values.firstNumber("sdnnMs")
                                val rmssd = record.values.firstNumber("rmssdMs")
                                if (sdnn != null && rmssd != null) String.format(Locale.getDefault(), "SDNN %.1f ms · RMSSD %.1f ms", sdnn, rmssd)
                                else "HRV saved"
                            }
                            Measure.STRESS -> {
                                val change = record.values.firstNumber("variabilityRelativePercent")
                                val sdnn = record.values.firstNumber("sdnnMs")
                                val rmssd = record.values.firstNumber("rmssdMs")
                                val parts = mutableListOf<String>()
                                if (change != null) parts += String.format(Locale.getDefault(), "Variability change %.0f%%", change)
                                if (sdnn != null && rmssd != null) parts += String.format(Locale.getDefault(), "SDNN %.0f ms · RMSSD %.0f ms", sdnn, rmssd)
                                if (parts.isEmpty()) parts += "HRV saved"
                                parts.joinToString(" · ")
                            }
                            Measure.BREATHING -> "$minutes min of breathing saved"
                            else -> "Session saved"
                        }
                    } catch (e: CancellationException) { throw e }
                      catch (e: SessionIssue) { message = e.display }
                      catch (e: HealthClientException) { message = e.message }
                      catch (_: Exception) { message = "Could not complete the session. Check health permissions and storage." }
                    finally { progress = null; window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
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
                else message = "Profile saved. Tap Start when ready."
            }
            return
        }
        fun back() { stop(); if (selected == null) finish() else { choice = null; message = null } }
        BackHandler { back() }
        key(selected, live != null, message, remote?.id) { WatchPage {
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
                            selected.title,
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
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                maxLines = 3,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.caption2,
                                color = MaterialTheme.colors.onSurfaceVariant
                            )
                        } ?: Text(
                            measureGuide(selected.key).subtitle,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            maxLines = 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.caption2,
                            color = MaterialTheme.colors.onSurfaceVariant
                        )
                    }
                }
            } else if (selected != null) {
                item {
                    Text(
                        selected.title,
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
                item { WatchHeading("Measure", pageTitle = true) }
            }
            if (selected == null || live != null) {
                message?.let { note -> item { WatchDetail(note, centered = true) } }
            }
            if (selected == null) {
                val pending = remote
                if (pending?.settings != null) item { WatchAction("Review iPhone settings") { finish() } }
                if (pending?.profile != null) {
                    item { WatchHeading("Paired iPhone profile") }
                    val proposed = pending.profile
                    item { WatchDetail("${proposed.heightCm} cm, ${proposed.weightKg} kg, age ${proposed.age}, ${proposed.sex}") }
                    item { WatchAction("Save on watch") { scope.launch {
                        val acceptedAt = System.currentTimeMillis()
                        val confirmed = HealthWatchSync.take(pending.id)?.profile ?: return@launch
                        message = if (runCatching { store.saveProfile(confirmed, acceptedAt) }.getOrDefault(false)) "Profile saved" else "Profile could not be saved"
                    } } }
                    item { WatchAction("Decline") { HealthWatchSync.take(pending.id) } }
                }
                if (pending?.measurement != null) {
                    val target = Measure.entries.firstOrNull { it.key == pending.measurement }?.takeUnless {
                        it == Measure.MFBIA && caps?.hasMultiFrequencyBia != true
                    }
                    item { WatchHeading("Paired iPhone request") }
                    if (target != null) item { WatchAction("Review " + target.title) {
                        if (HealthWatchSync.take(pending.id) != null) { choice = target; message = null }
                    } }
                    if (pending.measurement == Measure.MFBIA.key && caps?.hasMultiFrequencyBia == false)
                        item { WatchDetail("Multi-frequency BIA is not available on this watch.") }
                    item { WatchAction("Decline request") { HealthWatchSync.take(pending.id) } }
                }
                item { WatchDetail("Choose a session. Opening a measurement does not start it.") }
                for (option in Measure.primary) item {
                    val shape = RoundedCornerShape(28.dp)
                    Row(
                        Modifier.fillMaxWidth().clip(shape)
                            .background(androidx.compose.ui.graphics.Color(0xFF1A1D24))
                            .clickable(role = Role.Button) { choice = option; message = null }
                            .heightIn(min = 52.dp)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        MeasureIconBadge(option.key, size = 34.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(option.title, style = MaterialTheme.typography.button, fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colors.onSurface)
                            Text(option.pickerDetail(caps), style = MaterialTheme.typography.caption2,
                                color = MaterialTheme.colors.onSurfaceVariant)
                        }
                    }
                }
            } else if (live != null) {
                val accent = measureAccent(selected.key)
                item {
                    if (selected == Measure.BREATHING) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            BreathingPaceRing(
                                elapsedSec = (minutes * 60 - live.remaining).coerceAtLeast(0),
                                remainingSec = live.remaining,
                                accent = accent
                            )
                        }
                    } else {
                        val sweep by animateFloatAsState(
                            targetValue = live.fraction.coerceIn(0f, 1f) * 360f,
                            animationSpec = tween(250),
                            label = "vitalsRing"
                        )
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(80.dp), contentAlignment = Alignment.Center) {
                                Canvas(Modifier.size(80.dp)) {
                                    val stroke = Stroke(width = 6.dp.toPx(), cap = StrokeCap.Round)
                                    drawArc(accent.copy(alpha = 0.2f), 0f, 360f, false, style = stroke)
                                    drawArc(accent, -90f, sweep.coerceAtLeast(12f), false, style = stroke)
                                }
                                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    MeasureIconBadge(selected.key, size = 20.dp)
                                    Text(
                                        if ((selected == Measure.BODY || selected == Measure.MFBIA) && live.fraction > 0f)
                                            "${(live.fraction * 100).toInt()}%"
                                        else "${live.remaining}s",
                                        style = MaterialTheme.typography.title3, fontWeight = FontWeight.Bold, color = accent
                                    )
                                }
                            }
                        }
                    }
                }
                item { WatchDetail(live.guidance, centered = true) }
                item { WatchAction("Stop", glyph = WatchGlyph.Stop) { stop() } }
            } else {
                val body = selected == Measure.BODY || selected == Measure.MFBIA
                if (caps != null && selected != Measure.BREATHING && type == null) {
                    item { WatchDetail("This watch does not expose the required sensor.") }
                } else {
                    when {
                        selected == Measure.RUN && runStatus.active -> Unit
                        !consentLoaded -> item { WatchDetail("Checking watch…") }
                        !consent -> item { WatchDetail("Enable health collection on this watch first.") }
                        // Breathing needs no sensor: never wait on the capabilities probe.
                        selected == Measure.BREATHING -> item { WatchAction("Start", primary = true, enabled = resumed) { startSession(selected) } }
                        caps == null -> item { WatchDetail(if (probed) "Sensor information is unavailable. Reopen this screen to retry." else "Checking this watch's sensors.") }
                        missing.isNotEmpty() -> item { WatchAction(if (selected == Measure.RUN) "Allow sensor and activity access" else "Allow sensor access", primary = true) { request.launch(missing.toTypedArray()) } }
                        (body || selected == Measure.RUN) && profile == null -> item { WatchAction("Set up body profile", primary = true) { editing = true } }
                        selected == Measure.RUN -> item { WatchAction("Start run", primary = true, enabled = resumed) {
                            scope.launch {
                                message = null
                                if (!keyguard.isDeviceLocked && resumed && store.settings().enabled) {
                                    try {
                                        startForegroundService(android.content.Intent(this@MeasurementActivity, SweatLossService::class.java).setAction(SweatLossService.START))
                                    } catch (_: IllegalStateException) { message = "Keep Loxis open and tap Start run again." }
                                      catch (_: SecurityException) { message = "Allow sensor and physical activity access in watch Settings." }
                                } else message = "Unlock the watch and enable Health first."
                            }
                        } }
                        else -> item {
                            androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                                WatchAction("Start", primary = true, enabled = resumed) { startSession(selected) }
                            }
                        }
                    }
                    if (selected == Measure.RUN) {
                        if (!runStatus.active) item { WatchDetail("Run at least 5 minutes and 2 km. The estimate also needs consistent heart rate and cadence. Cancel anytime; nothing will be saved.") }
                    } else item { MeasurePrepGuideCard(selected.key) }
                }
                if ((body || (selected == Measure.RUN && !runStatus.active)) && profile != null) item { WatchAction("Edit body profile") { editing = true } }
                if (selected == Measure.BODY && caps?.hasMultiFrequencyBia == true) item { WatchAction("Multi-frequency BIA") { choice = Measure.MFBIA; message = null } }
                if (selected == Measure.VARIABILITY) item { WatchAction("Stress check") { choice = Measure.STRESS; message = null } }
                if (selected == Measure.BREATHING) item { WatchAction("Duration: $minutes min", detail = "Tap to change") {
                    minutes = when (minutes) { 1 -> 3; 3 -> 5; else -> 1 }
                } }
                if (selected == Measure.RUN) {
                    if (consentLoaded && consent && runStatus.text.isNotEmpty()) item { WatchDetail(runStatus.text, centered = true) }
                    if (runStatus.active) {
                        item { WatchAction("Finish run", enabled = runStatus.canFinish) { startService(android.content.Intent(this@MeasurementActivity, SweatLossService::class.java).setAction(SweatLossService.FINISH)) } }
                        item { WatchAction("Cancel run") { startService(android.content.Intent(this@MeasurementActivity, SweatLossService::class.java).setAction(SweatLossService.CANCEL)) } }
                    }
                }
                if (client.policyBlocked()) item { WatchAction("Retry Samsung sensor access") { client.retryPolicy(); scope.launch {
                    val fresh = runCatching { client.capabilities() }.getOrNull()
                    if (fresh != null) cachedCaps = fresh
                    caps = fresh ?: caps
                } } }
            }
            item { WatchAction(if (selected == null) "Done" else "Back") { back() } }
        } }
    }
}
