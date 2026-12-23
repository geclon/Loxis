package com.gw7.netbridge.health.measure

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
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
        var caps by remember { mutableStateOf<Set<String>?>(null) }
        var consent by remember { mutableStateOf(false) }
        val revision by HealthBackground.consentRevision.collectAsState()
        val remote by HealthWatchSync.pending.collectAsState()
        LaunchedEffect(revision,resumed) {
            if (!resumed) return@LaunchedEffect
            consent=try { store.settings().enabled } catch (e:CancellationException) { throw e } catch (_:Exception) { false }
            if (!consent) { stop(); message="Enable health collection on this watch first." }
            caps=try { client.getSupportedHealthTrackerTypes() } catch (e:CancellationException) { throw e } catch (_:Exception) { emptySet() }
        }
        val selected=choice
        val live=progress
        val type=selected?.tracker
        val missing=remember(selected,permissionRefresh) { type?.let { HealthPermissions.missingFor(this@MeasurementActivity,it) }.orEmpty() }
        fun back() { stop(); if (selected == null) finish() else { choice=null;message=null } }
        BackHandler { back() }
        WatchPage {
            item { WatchHeading(selected?.title ?: "Measure",pageTitle=true) }
            if (selected == null) {
                val pending=remote
                if (pending?.profile != null) {
                    item { WatchHeading("Paired iPhone profile") }
                    item { WatchDetail("This build has no authorized body-composition sensor. Your profile will not be saved or used.") }
                    item { WatchAction("Dismiss profile") { HealthWatchSync.take(pending.id) } }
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
                for (option in Measure.entries) item {
                    WatchAction(option.title, detail=when {
                        caps==null -> "Checking watch"
                        !option.supported(caps.orEmpty()) -> "Unavailable"
                        option == Measure.BREATHING -> "1, 3 or 5 min"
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
                    selected.needsPartner -> "No authorized sensor provider for this measurement in this build. Changing watch settings will not make it available."
                    caps==null -> "Checking this watch's sensors."
                    !selected.supported(caps.orEmpty()) -> "This watch does not expose the required public sensor."
                    selected==Measure.BREATHING -> "Follow the pace at a comfortable depth. No sensor is used. Only the completed duration is saved."
                    selected==Measure.VARIABILITY -> "Hold still for 60 seconds after a signal appears. Loxis saves beat variability, not a stress score or rhythm diagnosis."
                    else -> "Hold still for 20 seconds after a signal appears. Loxis saves your median heart rate."
                }) }
                if (selected==Measure.ECG) item { WatchDetail("For fitness and wellness only; not a medical device. Does not diagnose AFib or any heart condition.") }
                if (selected.supported(caps.orEmpty()) && consent) {
                    if (selected==Measure.BREATHING) item { WatchAction("Duration: $minutes min",detail="Tap to change") {
                        minutes=when(minutes) { 1->3;3->5;else->1 }
                    } }
                    item { WatchDetail("Saved on this watch; shared with your paired iPhone only if health sync is on.") }
                    if (missing.isNotEmpty()) item { WatchAction("Allow sensor access") { request.launch(missing.toTypedArray()) } }
                    else item { WatchAction("Start and save",primary=true,enabled=resumed) {
                        if (active?.isCompleted != false && resumed) {
                            message=null
                            progress=Progress("Starting",if (selected==Measure.BREATHING) minutes*60 else selected.seconds,0f)
                            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            active=scope.launch {
                                try {
                                    if (!store.settings().enabled || !resumed) throw SessionIssue("Health collection is off.")
                                    if (!selected.supported(client.getSupportedHealthTrackerTypes())) throw SessionIssue("Sensor unavailable.")
                                    val record=MeasurementSession(client).run(selected,minutes) { progress=it }
                                    ensureActive()
                                    if (type!=null && HealthPermissions.missingFor(this@MeasurementActivity,type).isNotEmpty())
                                        throw SessionIssue("Sensor permission was revoked. Nothing was saved.")
                                    if (!store.append(record)) throw SessionIssue("Not saved. Check health collection and free storage.")
                                    message=when (selected) {
                                        Measure.HEART -> "Saved: ${record.values.getValue("bpm").toInt()} bpm"
                                        Measure.VARIABILITY -> String.format(Locale.getDefault(),"Saved: SDNN %.1f ms · RMSSD %.1f ms",record.values["sdnnMs"],record.values["rmssdMs"])
                                        else -> "Saved: $minutes min of breathing"
                                    }
                                } catch (e:CancellationException) { throw e }
                                  catch (e:SessionIssue) { message=e.display }
                                  catch (e:HealthClientException) { message=e.message }
                                  catch (_:Exception) { message="Could not complete the session. Check health permissions and storage." }
                                finally { progress=null;window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                            }
                        }
                    } }
                }
            }
            message?.let { note -> item { WatchDetail(note,centered=true) } }
            item { WatchAction(if (selected==null) "Done" else "Back") { back() } }
        }
    }
}
