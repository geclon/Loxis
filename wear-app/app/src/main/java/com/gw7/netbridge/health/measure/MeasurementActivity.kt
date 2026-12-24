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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
    }

    private val client by lazy { HealthPlatformClient(this) }
    private val store by lazy { HealthRecordStore(this) }
    private var active: Job? = null
    private var progress by mutableStateOf<Progress?>(null)
    private var message by mutableStateOf<String?>(null)
    private var resumed by mutableStateOf(false)
    private var permissionRefresh by mutableStateOf(0)
    private var remoteLaunchKey by mutableStateOf<String?>(null)
    private val request = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        permissionRefresh++
        message = if (result.isNotEmpty() && result.values.all { it }) "Permission granted. Tap Start when ready."
            else "Permission was not granted. Nothing was recorded."
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        remoteLaunchKey = intent?.getStringExtra(EXTRA_REMOTE_MEASURE)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { NetBridgeWearTheme { Screen() } }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        remoteLaunchKey = intent.getStringExtra(EXTRA_REMOTE_MEASURE)
    }

    override fun onResume() { super.onResume(); resumed = true; permissionRefresh++ }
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

    @Composable private fun Screen() {
        val scope = rememberCoroutineScope()
        var choice by remember { mutableStateOf<Measure?>(null) }
        var minutes by remember { mutableIntStateOf(1) }
        var caps by remember { mutableStateOf<com.gw7.netbridge.health.ipc.HealthCapabilities?>(null) }
        var consent by remember { mutableStateOf(false) }
        val revision by HealthBackground.consentRevision.collectAsState()
        val remote by HealthWatchSync.pending.collectAsState()
        LaunchedEffect(revision, resumed) {
            if (!resumed) return@LaunchedEffect
            consent = try { store.settings().enabled } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            if (!consent) { stop(); message = "Enable health collection on this watch first." }
            caps = try { client.capabilities() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
        LaunchedEffect(remoteLaunchKey) {
            val key = remoteLaunchKey ?: return@LaunchedEffect
            val target = Measure.entries.firstOrNull { it.key == key }
            remoteLaunchKey = null
            if (target != null) {
                choice = target
                message = null
                val pending = HealthWatchSync.pending.value
                if (pending != null && pending.measurement == key) HealthWatchSync.take(pending.id)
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
        val type = selected?.let { choice -> caps?.let(choice::resolve) }
        val missing = remember(selected, type, caps, permissionRefresh) { type?.let { HealthPermissions.missingFor(this@MeasurementActivity, it, if (caps?.samsungName(it) != null) com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG else com.gw7.netbridge.health.ipc.SensorSource.WEAR) }.orEmpty() }
        fun startSession(selected: Measure) {
            val body = selected == Measure.BODY || selected == Measure.MFBIA
            if (active?.isCompleted != false && resumed && consent) {
                message = null
                progress = Progress("Starting", if (selected == Measure.BREATHING) minutes * 60 else selected.seconds, 0f)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                active = scope.launch {
                    try {
                        if (!store.settings().enabled || !resumed) throw SessionIssue("Health collection is off.")
                        if (selected != Measure.BREATHING && selected.resolve(client.capabilities()) == null) throw SessionIssue("Sensor unavailable.")
                        val trackerProfile = if (!body) null else store.profile()?.let { com.gw7.netbridge.health.ipc.TrackerUserProfile(it.heightCm.toFloat(), it.weightKg.toFloat(), if (it.sex == "female") 0 else 1, it.age) }
                        val measured = HealthBackground.manualSession(selected != Measure.BREATHING) {
                            MeasurementSession(client, trackerProfile).run(selected, minutes) { progress = it }
                        }
                        val record = if (selected == Measure.STRESS) store.stressWithBaseline(measured) else measured
                        ensureActive()
                        if (type != null && caps?.samsungName(type) != null && client.policyBlocked()) throw HealthClientException(com.gw7.netbridge.health.ipc.HealthFailure.SDK_POLICY_ERROR, com.gw7.netbridge.health.ipc.SAMSUNG_POLICY_GUIDANCE)
                        if (type != null && HealthPermissions.missingFor(this@MeasurementActivity, type, if (caps?.samsungName(type) != null) com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG else com.gw7.netbridge.health.ipc.SensorSource.WEAR).isNotEmpty())
                            throw SessionIssue("Sensor permission was revoked. Nothing was saved.")
                        if (!store.append(record)) throw SessionIssue("Not saved. Check health collection and free storage.")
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
            val canStart = selected != null && type != null && consent && resumed && missing.isEmpty()
            BackHandler { editing = false }
            BodyProfileEditor(store, profile, { editing = false }, startAfterSave = canStart) {
                profile = it
                editing = false
                if (canStart && selected != null) startSession(selected)
                else message = "Profile saved. Tap Start when ready."
            }
            return
        }
        fun back() { stop(); if (selected == null) finish() else { choice = null; message = null } }
        BackHandler { back() }
        key(selected, live != null, message, remote?.id) { WatchPage {
            item { WatchHeading(selected?.title ?: "Measure", pageTitle = true) }
            message?.let { note -> item { WatchDetail(note, centered = true) } }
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
                    val target = Measure.entries.firstOrNull { it.key == pending.measurement } ?:
                        if (pending.measurement == "mfbia") Measure.BODY else null
                    item { WatchHeading("Paired iPhone request") }
                    if (target != null) item { WatchAction("Review " + target.title) {
                        if (HealthWatchSync.take(pending.id) != null) { choice = target; message = null }
                    } }
                    item { WatchAction("Decline request") { HealthWatchSync.take(pending.id) } }
                }
                item { WatchDetail("Choose a session. Opening a measurement does not start it.") }
                for (option in Measure.primary) item {
                    WatchAction(option.title, detail = when {
                        caps == null -> "Checking watch"
                        option != Measure.BREATHING && caps?.let(option::resolve) == null -> "Unavailable"
                        option == Measure.BREATHING -> "1, 3 or 5 min"
                        option == Measure.RUN -> "Run at least 5 min"
                        else -> "${option.seconds} s"
                    }) { choice = option; message = null }
                }
            } else if (live != null) {
                val accent = when (selected) {
                    Measure.HEART, Measure.ECG -> Color(0xFFFF5C7A)
                    Measure.OXYGEN -> Color(0xFF5ECBFF)
                    Measure.BODY, Measure.MFBIA -> Color(0xFFB78BFF)
                    Measure.TEMPERATURE -> Color(0xFFFFA756)
                    else -> Color(0xFF8DE8CF)
                }
                item {
                    val sweep by animateFloatAsState(
                        targetValue = live.fraction.coerceIn(0f, 1f) * 360f,
                        animationSpec = tween(250),
                        label = "vitalsRing"
                    )
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
                            Canvas(Modifier.size(84.dp)) {
                                val stroke = Stroke(width = 7.dp.toPx(), cap = StrokeCap.Round)
                                drawArc(accent.copy(alpha = 0.2f), 0f, 360f, false, style = stroke)
                                drawArc(accent, -90f, sweep.coerceAtLeast(12f), false, style = stroke)
                            }
                            Text("${live.remaining}s", style = MaterialTheme.typography.title2, fontWeight = FontWeight.Bold, color = accent)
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
                        !consent -> item { WatchDetail("Enable health collection on this watch first.") }
                        caps == null -> item { WatchDetail("Checking this watch's sensors.") }
                        missing.isNotEmpty() -> item { WatchAction("Allow sensor access", primary = true) { request.launch(missing.toTypedArray()) } }
                        body && profile == null -> item { WatchAction("Set up body profile", primary = true) { editing = true } }
                        selected == Measure.RUN -> item { WatchAction("Start run", primary = true, enabled = resumed) {
                            startForegroundService(android.content.Intent(this@MeasurementActivity, SweatLossService::class.java))
                        } }
                        else -> item { WatchAction("Start", primary = true, enabled = resumed) { startSession(selected) } }
                    }
                }
                item { WatchDetail(when (selected) {
                    Measure.BODY, Measure.MFBIA -> "Touch side buttons with 2 fingers"
                    Measure.ECG -> "Rest finger on top button"
                    Measure.BREATHING -> "Follow breathing pace"
                    Measure.RUN -> "Run at least 5 minutes to save a result"
                    else -> "Hold wrist still"
                }, centered = true) }
                if (body && profile != null) item { WatchAction("Edit body profile") { editing = true } }
                if (selected == Measure.BODY && caps?.let(Measure.MFBIA::resolve) != null) item { WatchAction("Multi-frequency BIA") { choice = Measure.MFBIA; message = null } }
                if (selected == Measure.VARIABILITY) item { WatchAction("Stress check") { choice = Measure.STRESS; message = null } }
                if (selected == Measure.BREATHING) item { WatchAction("Duration: $minutes min", detail = "Tap to change") {
                    minutes = when (minutes) { 1 -> 3; 3 -> 5; else -> 1 }
                } }
                if (selected == Measure.RUN) {
                    runStatus?.let { text -> item { WatchDetail(text) } }
                    item { WatchAction("Finish run") { startService(android.content.Intent(this@MeasurementActivity, SweatLossService::class.java).setAction("FINISH")) } }
                    item { WatchAction("Cancel run") { stopService(android.content.Intent(this@MeasurementActivity, SweatLossService::class.java)) } }
                }
                if (client.policyBlocked()) item { WatchAction("Retry Samsung sensor access") { client.retryPolicy(); scope.launch { caps = runCatching { client.capabilities() }.getOrNull() } } }
            }
            item { WatchAction(if (selected == null) "Done" else "Back") { back() } }
        } }
    }
}
