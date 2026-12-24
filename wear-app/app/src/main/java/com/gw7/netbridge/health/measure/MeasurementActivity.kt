package com.gw7.netbridge.health.measure

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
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
    private val client by lazy { HealthPlatformClient(this) }
    private val store by lazy { HealthRecordStore(this) }
    private var active: Job? = null
    private var progress by mutableStateOf<Progress?>(null)
    private var message by mutableStateOf<String?>(null)
    private var resumed by mutableStateOf(false)
    private var permissionRefresh by mutableStateOf(0)
    private val request = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        permissionRefresh++
        message = if (result.isNotEmpty() && result.values.all { it }) "Permission granted. Tap Start when ready."
            else "Permission was not granted. Nothing was recorded."
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { NetBridgeWearTheme { Screen() } }
    }
    override fun onResume() { super.onResume(); resumed=true; permissionRefresh++ }
    override fun onPause() {
        resumed=false
        stop()
        super.onPause()
    }
    private fun stop() {
        if (active?.isActive == true) {
            active?.cancel()
            message="Session stopped."
        }
        progress=null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @Composable private fun Screen() {
        val scope=rememberCoroutineScope()
        var choice by remember { mutableStateOf<Measure?>(null) }
        var minutes by remember { mutableIntStateOf(1) }
        var caps by remember { mutableStateOf<com.gw7.netbridge.health.ipc.HealthCapabilities?>(null) }
        var consent by remember { mutableStateOf(false) }
        val revision by HealthBackground.consentRevision.collectAsState()
        val remote by HealthWatchSync.pending.collectAsState()
        LaunchedEffect(revision,resumed) {
            if (!resumed) return@LaunchedEffect
            consent=try { store.settings().enabled } catch (e:CancellationException) { throw e } catch (_:Exception) { false }
            if (!consent) { stop(); message="Enable health collection on this watch first." }
            caps=try { client.capabilities() } catch (e:CancellationException) { throw e } catch (_:Exception) { null }
        }
        var profile by remember { mutableStateOf<com.gw7.netbridge.health.sync.HealthUserProfile?>(null) }
        var editing by remember { mutableStateOf(false) }
        LaunchedEffect(choice, resumed, revision) {
            if (resumed) profile = runCatching { store.profile() }.getOrNull()
        }
        val selected=choice
        val live=progress
        val runStatus by SweatLossService.status.collectAsState()
        val type=selected?.let { choice -> caps?.let(choice::resolve) }
        val missing=remember(selected,type,caps,permissionRefresh) { type?.let { HealthPermissions.missingFor(this@MeasurementActivity,it, if (caps?.samsungName(it) != null) com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG else com.gw7.netbridge.health.ipc.SensorSource.WEAR) }.orEmpty() }
        fun startSession(selected: Measure) {
            val body = selected == Measure.BODY || selected == Measure.MFBIA
            if (active?.isCompleted != false && resumed && consent) {
                message=null
                progress=Progress("Starting",if (selected==Measure.BREATHING) minutes*60 else selected.seconds,0f)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                active=scope.launch {
                    try {
                        if (!store.settings().enabled || !resumed) throw SessionIssue("Health collection is off.")
                        if (selected != Measure.BREATHING && selected.resolve(client.capabilities()) == null) throw SessionIssue("Sensor unavailable.")
                        val trackerProfile = if (!body) null else store.profile()?.let { com.gw7.netbridge.health.ipc.TrackerUserProfile(it.heightCm.toFloat(),it.weightKg.toFloat(),if (it.sex == "female") 0 else 1,it.age) }
                        val measured=HealthBackground.manualSession(selected != Measure.BREATHING) {
                            MeasurementSession(client,trackerProfile).run(selected,minutes) { progress=it }
                        }
                        val record = if (selected == Measure.STRESS) store.stressWithBaseline(measured) else measured
                        ensureActive()
                        if (type != null && caps?.samsungName(type) != null && client.policyBlocked()) throw HealthClientException(com.gw7.netbridge.health.ipc.HealthFailure.SDK_POLICY_ERROR,com.gw7.netbridge.health.ipc.SAMSUNG_POLICY_GUIDANCE)
                        if (type!=null && HealthPermissions.missingFor(this@MeasurementActivity,type,if (caps?.samsungName(type) != null) com.gw7.netbridge.health.ipc.SensorSource.SAMSUNG else com.gw7.netbridge.health.ipc.SensorSource.WEAR).isNotEmpty())
                            throw SessionIssue("Sensor permission was revoked. Nothing was saved.")
                        if (!store.append(record)) throw SessionIssue("Not saved. Check health collection and free storage.")
                        message=when (selected) {
                            Measure.HEART -> "Saved: ${record.values.getValue("bpm").toInt()} bpm"
                            Measure.STRESS -> record.values["variabilityRelativePercent"]?.let { "Experimental personal variability change: ${it.toInt()}%" } ?: "HRV saved. Baseline ${record.values["baselineSessions"]?.toInt() ?: 0}/7 sessions. SDNN ${record.values["sdnnMs"]?.toInt()} ms, RMSSD ${record.values["rmssdMs"]?.toInt()} ms"
                            Measure.VARIABILITY -> String.format(Locale.getDefault(),"Saved: SDNN %.1f ms · RMSSD %.1f ms",record.values["sdnnMs"],record.values["rmssdMs"])
                            Measure.BREATHING -> "Saved: $minutes min of breathing"
                            else -> "Saved: " + record.values.entries.joinToString(" · ") { (key,value) -> "$key ${String.format(Locale.getDefault(), "%.1f",value)}" }
                        }
                    } catch (e:CancellationException) { throw e }
                      catch (e:SessionIssue) { message=e.display }
                      catch (e:HealthClientException) { message=e.message }
                      catch (_:Exception) { message="Could not complete the session. Check health permissions and storage." }
                    finally { progress=null;window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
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
        fun back() { stop(); if (selected == null) finish() else { choice=null;message=null } }
        BackHandler { back() }
        key(selected, live != null, message, remote?.id) { WatchPage {
            item { WatchHeading(selected?.title ?: "Measure",pageTitle=true) }
            message?.let { note -> item { WatchDetail(note,centered=true) } }
            if (selected == null) {
                val pending=remote
                if (pending?.settings != null) item { WatchAction("Review iPhone settings") { finish() } }
                if (pending?.profile != null) {
                    item { WatchHeading("Paired iPhone profile") }
                    val proposed = pending.profile
                    item { WatchDetail("${proposed.heightCm} cm, ${proposed.weightKg} kg, age ${proposed.age}, ${proposed.sex}") }
                    item { WatchAction("Save on watch") { scope.launch {
                        val acceptedAt = System.currentTimeMillis()
                        val confirmed = HealthWatchSync.take(pending.id)?.profile ?: return@launch
                        message = if (runCatching { store.saveProfile(confirmed,acceptedAt) }.getOrDefault(false)) "Profile saved" else "Profile could not be saved"
                    } } }
                    item { WatchAction("Decline") { HealthWatchSync.take(pending.id) } }
                }
                if (pending?.measurement != null) {
                    val target=Measure.entries.firstOrNull { it.key == pending.measurement } ?:
                        if (pending.measurement == "mfbia") Measure.BODY else null
                    item { WatchHeading("Paired iPhone request") }
                    if (target!=null) item { WatchAction("Review "+target.title) {
                        if (HealthWatchSync.take(pending.id) != null) { choice=target; message=null }
                    } }
                    item { WatchAction("Decline request") { HealthWatchSync.take(pending.id) } }
                }
                item { WatchDetail("Choose a session. Opening a measurement does not start it.") }
                for (option in Measure.primary) item {
                    WatchAction(option.title, detail=when {
                        caps==null -> "Checking watch"
                        option != Measure.BREATHING && caps?.let(option::resolve) == null -> "Unavailable"
                        option == Measure.BREATHING -> "1, 3 or 5 min"
                        option == Measure.RUN -> "Run at least 5 min"
                        else -> "${option.seconds} s"
                    }) { choice=option;message=null }
                }
            } else if (live!=null) {
                item { WatchHeading(live.guidance) }
                item { WatchDetail("${live.remaining} s remaining",centered=true) }
                item { WatchTransferLine(live.fraction,false,"") }
                item { WatchAction("Stop",glyph=WatchGlyph.Stop) { stop() } }
            } else {
                item { WatchDetail(when {
                    caps==null -> "Checking this watch's sensors."
                    selected != Measure.BREATHING && type == null -> "This watch does not expose the required sensor."
                    selected==Measure.BREATHING -> "Follow the pace at a comfortable depth. No sensor is used. Only the completed duration is saved."
                    selected == Measure.OXYGEN -> "Wear the watch snugly and hold your wrist still until the oxygen reading completes."
                    selected == Measure.TEMPERATURE -> "Keep the sensor against your wrist and remain still."
                    selected == Measure.BODY || selected == Measure.MFBIA -> "Confirm your profile, keep your arms apart and touch the electrodes with two fingers."
                    selected == Measure.ECG -> "Rest your arm and lightly touch the ECG electrode with a finger from the opposite hand."
                    selected == Measure.RUN -> "Start a run; finish after at least five minutes and two kilometers."
                    selected in setOf(Measure.VARIABILITY, Measure.STRESS) -> "Hold still for 60 seconds after a signal appears. Loxis saves beat variability, not a stress score or rhythm diagnosis."
                    else -> "Hold still for 20 seconds after a signal appears. Loxis saves your median heart rate."
                }) }
                val body = selected == Measure.BODY || selected == Measure.MFBIA
                if (body && consent) item {
                    WatchAction(if (profile == null) "Set up body profile" else "Edit body profile",
                        profile?.let { "${it.heightCm} cm · ${it.weightKg} kg · ${it.age} · ${it.sex}" } ?: "Required for composition") {
                        editing = true
                    }
                }
                if (selected==Measure.ECG) item { WatchDetail("For fitness and wellness only; not a medical device. Does not diagnose AFib or any heart condition.") }
                if (selected == Measure.BODY && caps?.let(Measure.MFBIA::resolve) != null) item { WatchAction("Multi-frequency BIA") { choice=Measure.MFBIA } }
                if (selected == Measure.VARIABILITY) item { WatchAction("Experimental stress") { choice=Measure.STRESS } }
                if (client.policyBlocked()) item { WatchAction("Retry Samsung sensor access") { client.retryPolicy(); scope.launch { caps = runCatching { client.capabilities() }.getOrNull() } } }
                if ((selected == Measure.BREATHING || type != null) && consent) {
                    if (selected==Measure.BREATHING) item { WatchAction("Duration: $minutes min",detail="Tap to change") {
                        minutes=when(minutes) { 1->3;3->5;else->1 }
                    } }
                    item { WatchDetail("Saved on this watch; shared with your paired iPhone only if health sync is on.") }
                    if (missing.isNotEmpty()) item { WatchAction("Allow sensor access") { request.launch(missing.toTypedArray()) } }
                    else if (body && profile == null) item { WatchDetail("Save your profile to enable Start.") }
                    else if (selected == Measure.RUN) {
                        item { WatchDetail("Run at least five minutes and two kilometers. Finish to request an estimated result.") }
                        runStatus?.let { text -> item { WatchDetail(text) } }
                        item { WatchAction("Start run") { startForegroundService(android.content.Intent(this@MeasurementActivity,SweatLossService::class.java)) } }
                        item { WatchAction("Finish run") { startService(android.content.Intent(this@MeasurementActivity,SweatLossService::class.java).setAction("FINISH")) } }
                        item { WatchAction("Cancel run") { stopService(android.content.Intent(this@MeasurementActivity,SweatLossService::class.java)) } }
                    } else item { WatchAction("Start and save",primary=true,enabled=resumed) {
                        startSession(selected)
                    } }
                }
            }
            item { WatchAction(if (selected==null) "Done" else "Back") { back() } }
        }
        }
    }
}
