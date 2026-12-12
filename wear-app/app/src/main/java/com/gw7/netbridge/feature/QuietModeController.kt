package com.gw7.netbridge.feature

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal class QuietModeController(
    private val context: Context,
    private val sendSnapshot: (FeatureQuietState) -> Unit = {},
    private val sender: () -> ((FeatureQuietState, (FeatureQuietAck) -> Unit) -> Unit)?
) {
    data class State(
        val quietEnabled: Boolean = false,
        val phoneFocusStatus: Int = 0,
        val watchFocusStatus: Int = 0,
        val dndAccessGranted: Boolean = false,
        val syncing: Boolean = false,
        val syncStatus: FeatureStatus? = null
    )

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val sleepPowerSaving = SleepPowerSavingController(context)
    private val workPreferences = context.getSharedPreferences("work_sound_mode", Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private var revision = 0L
    private var observingDnd = false
    private var observedWatchFocus = 0
    private val dndReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.RINGER_MODE_CHANGED_ACTION) {
                val mode = intent.getIntExtra(AudioManager.EXTRA_RINGER_MODE, -1)
                if (mode != -1 && mode != AudioManager.RINGER_MODE_VIBRATE && audio?.ringerMode == mode &&
                    workPreferences.contains(PREVIOUS_MODE)) {
                    // Keep the work session active, but relinquish its right to restore the old mode.
                    workPreferences.edit().putInt(PREVIOUS_MODE, AudioManager.RINGER_MODE_VIBRATE).apply()
                }
                return
            }
            if (intent.action != NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED) return
            val previous = observedWatchFocus
            refreshWatchFocus()
            val current = state.value.watchFocusStatus
            observedWatchFocus = current
            if (previous !in 1..2 || current !in 1..2 || previous == current) return
            val enabled = current == 2
            if (state.value.quietEnabled != enabled) {
                revision++
                mutableState.update { it.copy(quietEnabled = enabled, syncing = false, syncStatus = null) }
            }
            sendSnapshot(snapshot(source = 2))
        }
    }

    fun startObservingDnd() {
        if (observingDnd) return
        val filter = IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED).apply {
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(dndReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(dndReceiver, filter)
        sleepPowerSaving.startObserving()
        observingDnd = true
        refreshWatchFocus()
        observedWatchFocus = state.value.watchFocusStatus
    }

    fun stopObservingDnd() {
        if (!observingDnd) return
        context.unregisterReceiver(dndReceiver)
        sleepPowerSaving.stopObserving()
        observingDnd = false
    }

    fun setQuietEnabled(enabled: Boolean) {
        val send = sender()
        val change = ++revision
        applyWatchDnd(enabled)
        refreshWatchFocus()
        mutableState.update {
            it.copy(quietEnabled = enabled,
                syncing = send != null, syncStatus = if (send == null) FeatureStatus.UNAVAILABLE else null)
        }
        send?.invoke(snapshot(source = 1)) { ack ->
            if (change == revision) mutableState.update {
                it.copy(
                    quietEnabled = if (ack.status == FeatureStatus.OK) ack.effectiveQuietEnabled else it.quietEnabled,
                    syncing = false, syncStatus = ack.status
                )
            }
        }
    }

    fun receive(value: FeatureQuietState, isRequest: Boolean = true): FeatureQuietAck {
        if (value.sleepPowerSaving) {
            if (!isRequest) return FeatureQuietAck(FeatureStatus.INVALID, false)
            return sleepPowerSaving.applyAndVerify(value.quietEnabled)
        }
        if (value.workMode) {
            val status = if (isRequest) applyWorkMode(value.quietEnabled) else FeatureStatus.INVALID
            return FeatureQuietAck(status, state.value.quietEnabled)
        }
        if (isRequest) {
            revision++
            if (value.applyWatchDnd) applyWatchDnd(value.quietEnabled)
        }
        refreshWatchFocus()
        mutableState.update {
            it.copy(
                quietEnabled = if (isRequest || !it.syncing) value.quietEnabled else it.quietEnabled,
                phoneFocusStatus = value.focusStatus,
                syncing = !isRequest && it.syncing,
                syncStatus = if (isRequest) FeatureStatus.OK else it.syncStatus
            )
        }
        return FeatureQuietAck(FeatureStatus.OK, state.value.quietEnabled)
    }

    private fun applyWorkMode(enabled: Boolean): FeatureStatus {
        val audio = audio ?: return FeatureStatus.UNAVAILABLE
        val current = audio.ringerMode
        val saved = workPreferences.getInt(PREVIOUS_MODE, -1)
        if (!enabled && saved == -1) return FeatureStatus.OK
        if (enabled && saved != -1 && current == AudioManager.RINGER_MODE_VIBRATE) return FeatureStatus.OK

        val wanted = if (enabled) AudioManager.RINGER_MODE_VIBRATE else saved
        if (enabled || current == AudioManager.RINGER_MODE_VIBRATE) {
            val status = try {
                if (current != wanted) audio.ringerMode = wanted
                if (audio.ringerMode == wanted) FeatureStatus.OK else FeatureStatus.FAILED
            } catch (_: SecurityException) {
                FeatureStatus.DENIED
            }
            if (status != FeatureStatus.OK) return status
        }
        val edit = workPreferences.edit()
        if (enabled) edit.putInt(PREVIOUS_MODE, current) else edit.remove(PREVIOUS_MODE)
        edit.apply()
        return FeatureStatus.OK
    }

    fun snapshot(source: Int = 2): FeatureQuietState {
        refreshWatchFocus()
        val local = state.value
        return FeatureQuietState(local.quietEnabled, local.watchFocusStatus, source = source)
    }

    fun refreshWatchFocus() {
        val focus = readWatchFocus()
        val access = runCatching { manager?.isNotificationPolicyAccessGranted == true }.getOrDefault(false)
        mutableState.update { it.copy(watchFocusStatus = focus, dndAccessGranted = access) }
    }

    fun onDisconnected() {
        revision++
        mutableState.update {
            it.copy(phoneFocusStatus = 0, syncing = false,
                syncStatus = if (it.syncing) FeatureStatus.UNAVAILABLE else it.syncStatus)
        }
    }

    private fun readWatchFocus(): Int = runCatching {
        when (manager?.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> 1
            NotificationManager.INTERRUPTION_FILTER_PRIORITY, NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> 2
            else -> 0
        }
    }.getOrDefault(0)

    private fun applyWatchDnd(enabled: Boolean) {
        val target = if (enabled) NotificationManager.INTERRUPTION_FILTER_PRIORITY
            else NotificationManager.INTERRUPTION_FILTER_ALL
        val applied = runCatching {
            val notifications = manager ?: return@runCatching false
            if (!notifications.isNotificationPolicyAccessGranted) return@runCatching false
            notifications.setInterruptionFilter(target)
            notifications.currentInterruptionFilter == target
        }.getOrDefault(false)
        if (!applied) {
            runCatching { Settings.Global.putInt(context.contentResolver, "zen_mode", if (enabled) 1 else 0) }
        }
    }

    private companion object {
        const val PREVIOUS_MODE = "previous_ringer_mode"
    }
}
