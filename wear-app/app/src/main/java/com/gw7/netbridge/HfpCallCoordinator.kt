package com.gw7.netbridge

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Parcelable
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_AG_CALL_CHANGED
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_AUDIO_STATE
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_CALL_CHANGED
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ACTION_HFP_PROFILE_STATE
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.EXTRA_HFP_CALL
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.HFP_AUTO_TURBO_KEY
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.HFP_ENABLED_KEY
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.PBAP_HISTORY_WAKE_INTERVAL_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.WatchDialClick
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.hasBluetoothConnectPermission
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.hfpPreferences
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.isHfpAutoConnectEnabled
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.isHfpAutoTurboEnabled
import com.gw7.netbridge.calls.CallEventLogStore
import com.gw7.netbridge.calls.SystemCallLogMirror
import com.gw7.netbridge.calls.WatchDialOriginTracker
import com.gw7.netbridge.diagnostics.WearAccessibilityDiagnostics
import com.gw7.netbridge.hfp.HfpAutoConnectStateMachine
import com.gw7.netbridge.hfp.HfpAutoConnectStateStore
import com.gw7.netbridge.hfp.HfpProfileReflectionAdapter
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay

internal class HfpCallCoordinator(
    private val context: Context,
    private val mainHandler: Handler,
    private val powerTimers: LinkPowerTimerScheduler,
    private val classicCoexistence: ClassicCoexistenceLimiter,
    private val isDestroyed: () -> Boolean,
    private val isInteractive: () -> Boolean,
    private val isDeepIdle: () -> Boolean,
    private val getActiveGatt: () -> BluetoothGatt?,
    private val getActiveTargetSource: () -> CompanionMacSource?,
    private val getActiveTargetMac: () -> String?,
    private val areFeatureClientsStarted: () -> Boolean,
    private val launchInContactsScope: (suspend CoroutineScope.() -> Unit) -> Job,
    private val takePendingWatchDial: () -> WatchDialClick?,
    private val isAccessibilityEnabled: (Context) -> Boolean = WearAccessibilityDiagnostics::isBezelBridgeEnabled
) {
    private var hfpCallWakeLock: PowerManager.WakeLock? = null
    private var bluetoothOnForHfp = true
    private var pbapCallHistoryJob: Job? = null
    private var nextPbapCallHistoryWakeAttemptAt = 0L
    private val watchDialOriginTracker = WatchDialOriginTracker()

    private val activeHfpCalls = mutableMapOf<String, MutableSet<Int>>()
    private val activeHfpAudio = mutableSetOf<String>()
    private val hfpWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "HFP Bluetooth").apply { isDaemon = true }
    }
    private val hfpPreferenceStore by lazy { hfpPreferences(context) }
    private val hfpPreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isDestroyed() && (key == HFP_ENABLED_KEY || key == HFP_AUTO_TURBO_KEY || key == null)) {
            refreshSettings()
        }
    }
    private val hfpSettingsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            if (!isDestroyed()) refreshSettings()
        }
    }
    private val hfp by lazy {
        HfpAutoConnectStateMachine(
            HfpProfileReflectionAdapter(
                context.applicationContext,
                preferredDevice = {
                    getActiveGatt()?.device?.takeIf { getActiveTargetSource() == CompanionMacSource.BLE_SCAN_CENTRAL }
                },
                companionAddress = {
                    val store = ContentResolverGlobalSettingsStore(context.contentResolver)
                    WearSysProxySettingsEnforcer.readCompanionAddressState(store)
                },
                unverifiedGattPeer = {
                    getActiveGatt()?.device?.takeIf { getActiveTargetSource() == CompanionMacSource.GATT_SERVER_FALLBACK }
                },
                isBluetoothOn = { bluetoothOnForHfp }
            ),
            TimeProvider(SystemClock::elapsedRealtime),
            powerTimers.handlerTimers,
            classicCoexistence,
            worker = hfpWorker,
            bindWorker = HfpAutoConnectStateMachine.profileBindWorker,
            postToOwner = { mainHandler.post(it) },
            isAwakeNow = { isInteractive() && !isDeepIdle() },
            holdCallWakeLock = ::holdHfpCallWakeLock,
            onSetupSkippedDesired = { skipped -> WearSysProxySettingsEnforcer.setSetupSkipped(context, skipped) },
            isAudioInCallNow = {
                when (context.getSystemService(AudioManager::class.java)?.mode) {
                    AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION -> true
                    else -> false
                }
            },
            turboTimers = powerTimers.wakeupTimers,
            publish = { snap ->
                Log.i(TAG, "HFP state changed: ${snap.state}${snap.detail?.let { " ($it)" }.orEmpty()}")
                HfpAutoConnectStateStore.update(snap)
            }
        )
    }

    fun start() {
        hfpPreferenceStore.registerOnSharedPreferenceChangeListener(hfpPreferenceListener)
        for (key in listOf(
            WearSysProxySettingsEnforcer.KEY_BLUETOOTH_DISABLED_PROFILES,
            WearSysProxySettingsEnforcer.KEY_USER_HFP_CLIENT_SETTING
        )) {
            context.contentResolver.registerContentObserver(Settings.Global.getUriFor(key), false, hfpSettingsObserver)
        }
        WearAccessibilityDiagnostics.observeBridgeSettings(context, hfpSettingsObserver)
        hfp.onPowerState(isInteractive(), isDeepIdle())
        WearSysProxySettingsEnforcer.setSetupSkipped(context, false)
        refreshSettings()
    }

    fun stop() = hfp.stop()

    fun stopAndClearSetupSkipped(context: Context = this.context) {
        stop()
        WearSysProxySettingsEnforcer.setSetupSkipped(context, false)
    }

    fun shutdown(beforeUnregistering: () -> Unit) {
        stopAndClearSetupSkipped()
        beforeUnregistering()
        hfpPreferenceStore.unregisterOnSharedPreferenceChangeListener(hfpPreferenceListener)
        context.contentResolver.unregisterContentObserver(hfpSettingsObserver)
        hfpWorker.shutdownNow()
    }

    fun onBluetoothStateChanged(enabled: Boolean) {
        bluetoothOnForHfp = enabled
    }

    fun onBleConnected() = hfp.onBleConnected()

    fun onBleDisconnected() = hfp.onBleDisconnected()

    fun onWatchBattery(percent: Int) = hfp.onWatchBattery(percent)

    fun onPowerState(isInteractive: Boolean, isDeepIdle: Boolean) = hfp.onPowerState(isInteractive, isDeepIdle)

    fun onScreenOn(isDeepIdle: Boolean) = hfp.onScreenOn(isDeepIdle)

    fun onPhoneCallStateChanged(active: Boolean) = hfp.onPhoneCallStateChanged(active)

    fun onActivity() = hfp.onActivity()

    fun onManualReconnect() = hfp.onManualReconnect()

    fun onIncomingCall(uid: Long) = hfp.onIncomingCall(uid)

    fun onIncomingCallRemoved(uid: Long) = hfp.onIncomingCallRemoved(uid)

    fun onAncsSessionEnded() = hfp.onAncsSessionEnded()

    fun onOutgoingCallUiActivity() = hfp.onOutgoingCallUiActivity()

    fun clearActiveStateOnGattClose() {
        activeHfpCalls.clear()
        activeHfpAudio.clear()
    }

    fun applyPendingWatchDial() {
        takePendingWatchDial()?.let { watchDialOriginTracker.onWatchDialClicked(it.elapsedMs, it.number) }
    }

    @Suppress("DEPRECATION")
    fun onHfpClientProfileEvent(intent: Intent) {
        if (!hasBluetoothConnectPermission(context)) return
        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
        val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothAdapter.ERROR)
        when (intent.action) {
            ACTION_HFP_PROFILE_STATE -> {
                val address = device?.address ?: return
                if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    activeHfpCalls.remove(address)?.forEach(watchDialOriginTracker::forgetCall)
                    activeHfpAudio.remove(address)
                    publishHfpCallOrAudioState()
                }
                hfp.onHfpProfileStateChanged(address, state)
            }
            ACTION_HFP_CALL_CHANGED, ACTION_HFP_AG_CALL_CHANGED -> runCatching {
                val call = intent.getParcelableExtra<Parcelable>(EXTRA_HFP_CALL) ?: return
                val address = device?.address ?: runCatching {
                    (call.javaClass.getMethod("getDevice").invoke(call) as? BluetoothDevice)?.address
                }.getOrNull() ?: getActiveTargetMac() ?: "hfp"
                val parsed = readHfpCall(call) ?: return
                applyPendingWatchDial()
                watchDialOriginTracker.onHfpCallChanged(
                    parsed.id, parsed.state, parsed.isOutgoing, parsed.number, parsed.active,
                    isInteractive(), SystemClock.elapsedRealtime(), System.currentTimeMillis()
                )?.let { event ->
                    launchInContactsScope {
                        CallEventLogStore.get(context)
                            .recordWatchOriginatedCall(event.number, event.timestampMs)
                    }
                }
                if (parsed.active) {
                    pbapCallHistoryJob?.cancel()
                    activeHfpCalls.getOrPut(address) { mutableSetOf() }.add(parsed.id)
                } else {
                    val calls = activeHfpCalls[address]
                    val wasActive = calls?.remove(parsed.id) == true
                    if (calls.isNullOrEmpty()) {
                        activeHfpCalls.remove(address)
                        if (wasActive && activeHfpCalls.isEmpty()) {
                            schedulePbapCallHistory(device)
                        }
                    }
                }
                publishHfpCallOrAudioState()
            }.onFailure { Log.w(TAG, "Could not read HFP call state") }
            ACTION_HFP_AUDIO_STATE -> if (state != BluetoothAdapter.ERROR) {
                val address = device?.address ?: return
                if (state == BluetoothProfile.STATE_DISCONNECTED) activeHfpAudio.remove(address)
                else activeHfpAudio.add(address)
                publishHfpCallOrAudioState()
            }
        }
    }

    fun refreshSystemCallHistoryOnWake() {
        // Calls made solely on the iPhone may have no HFP end event on the watch.
        val device = getActiveGatt()?.device?.takeIf { areFeatureClientsStarted() } ?: return
        if (SystemClock.elapsedRealtime() < nextPbapCallHistoryWakeAttemptAt || activeHfpCalls.isNotEmpty()) return
        if (SystemCallLogMirror.missingPermissions(context).isNotEmpty()) return
        schedulePbapCallHistory(device)
    }

    fun schedulePbapCallHistory(device: BluetoothDevice?) {
        if (!isInteractive() || isDeepIdle() || pbapCallHistoryJob?.isActive == true) return
        pbapCallHistoryJob = launchInContactsScope {
            // Let iPhone recents settle and avoid starting OBEX immediately on wake.
            delay(2_000)
            if (!isInteractive() || isDeepIdle() || activeHfpCalls.isNotEmpty()) return@launchInContactsScope
            nextPbapCallHistoryWakeAttemptAt = SystemClock.elapsedRealtime() + PBAP_HISTORY_WAKE_INTERVAL_MS
            try {
                CallEventLogStore.syncPbapIfInteractive(context, device)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Opening the journal or tapping sync provides the next attempt.
            }
        }
    }

    private fun publishHfpCallOrAudioState() {
        hfp.onHfpCallOrAudioStateChanged(activeHfpCalls.isNotEmpty() || activeHfpAudio.isNotEmpty())
    }

    @Suppress("DEPRECATION")
    fun onHfpBluetoothDeviceEvent(intent: Intent) {
        val action = intent.action
        val transport = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO)
        if (action != BluetoothDevice.ACTION_BOND_STATE_CHANGED && transport == BluetoothDevice.TRANSPORT_LE) return
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
        } ?: return
        when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> hfp.onClassicAclConnected(device.address)
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> hfp.onClassicAclDisconnected(
                device.address,
                verifyBeforeDisconnect = transport != BluetoothDevice.TRANSPORT_BREDR
            )
            BluetoothDevice.ACTION_BOND_STATE_CHANGED -> when (
                intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            ) {
                BluetoothDevice.BOND_BONDED -> hfp.onBondChanged(device.address, bonded = true)
                BluetoothDevice.BOND_NONE -> hfp.onBondChanged(device.address, bonded = false)
                else -> Unit
            }
            else -> Unit
        }
    }

    fun refreshSettings(bluetoothConnectJustGranted: Boolean = false) {
        hfp.updateSettings(
            enabled = isHfpAutoConnectEnabled(context),
            hfpAllowedBySystem = WearSysProxySettingsEnforcer.readStatus(context).isHfpEnabled,
            hasBluetoothConnect = hasBluetoothConnectPermission(context),
            bluetoothConnectJustGranted = bluetoothConnectJustGranted,
            autoTurboEnabled = isHfpAutoTurboEnabled(context) && isAccessibilityEnabled(context)
        )
    }

    fun holdHfpCallWakeLock(remainingMs: Long) {
        try {
            if (remainingMs == 0L) {
                hfpCallWakeLock?.takeIf { it.isHeld }?.release()
                return
            }
            val wakeLock = hfpCallWakeLock ?: context.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NetBridge:HfpCall")
                ?.apply { setReferenceCounted(false) }
                ?.also { hfpCallWakeLock = it }
            wakeLock?.acquire(remainingMs)
        } catch (error: RuntimeException) {
            Log.w(TAG, "HFP call wake lock failed", error)
        }
    }

    private companion object {
        const val TAG = "BleCentralKeepAlive"
    }
}
