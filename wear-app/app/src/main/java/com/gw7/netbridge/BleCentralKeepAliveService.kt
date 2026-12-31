package com.gw7.netbridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.diagnostics.BleDiagnosticReason
import com.gw7.netbridge.feature.FeatureChannel
import com.gw7.netbridge.map.ClassicIphoneLocator
import java.util.UUID

/**
 * Lightweight ForegroundService (`connectedDevice`) that discovers the paired iPhone's active BLE
 * RPA via `BluetoothLeScanner` (filtered on [KEEPALIVE_SERVICE_UUID]) and initiates an active
 * BLE GATT client (`autoConnect = false`, `TRANSPORT_LE`) from Galaxy Watch 7.
 *
 * Initiating as BLE Central causes the watch controller to negotiate a 15.00 ms LE ACL interval
 * (`Conn Int_MIN: 10 ms, MAX: 20 ms`) instead of iOS's 30.00 ms Peripheral-initiated interval,
 * and keeps `clcb_num: 1` active in `bta_gattc` to prevent 30s ATT Service Changed drops.
 * If scanning is unavailable or times out, falls back to any already-connected `GATT_SERVER`
 * LE peer so `clcb_num >= 1` stays active on the peer's current RPA.
 */
class BleCentralKeepAliveService : Service() {
    internal val mainHandler = Handler(Looper.getMainLooper())
    internal var telegramWakeLock: PowerManager.WakeLock? = null
    internal val stateMachine = KeepAliveStateMachine()
    internal val classicCoexistence = ClassicCoexistenceLimiter { bleConnector.onClassicCoexistenceChanged(it) }
    internal var powerTransitionWakeLock: PowerManager.WakeLock? = null
    private val receivers = KeepAliveReceiverRegistration()
    internal fun getConnectedDevice(): BluetoothDevice? = when (stateMachine.state) {
        BleCentralRoleState.CONNECTED_15MS, BleCentralRoleState.CONNECTED_FALLBACK -> bleConnector.activeGatt?.device
        else -> null
    }

    private var lastPostedNotificationText: String? = null
    private var pendingNotificationText: String? = null
    internal var destroyed = false

    internal val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent == null) return
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) {
                runOnMain {
                    if (!destroyed) {
                        when (intent.action) {
                            ACTION_HFP_PROFILE_STATE, ACTION_HFP_CALL_CHANGED, ACTION_HFP_AG_CALL_CHANGED,
                            ACTION_HFP_AUDIO_STATE ->
                                hfpCalls.onHfpClientProfileEvent(intent)
                            else -> {
                                if (intent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                                    @Suppress("DEPRECATION")
                                    intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)?.let {
                                        gattSession.phoneBattery.onBondStateChanged(it)
                                        if (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR) ==
                                            BluetoothDevice.BOND_NONE
                                        ) {
                                            batteryServer.forget(it)
                                            com.gw7.netbridge.ancs.WearNotificationHistory.forget(context, it.address)
                                        }
                                    }
                                }
                                hfpCalls.onHfpBluetoothDeviceEvent(intent)
                                if (intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO) ==
                                    BluetoothDevice.TRANSPORT_LE
                                ) {
                                    @Suppress("DEPRECATION")
                                    val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                                        ?: return@runOnMain
                                    when (intent.action) {
                                        BluetoothDevice.ACTION_ACL_CONNECTED -> bleConnector.onLeAclConnected(device)
                                        BluetoothDevice.ACTION_ACL_DISCONNECTED -> featureClients.releaseRetainedAms(device)
                                        else -> Unit
                                    }
                                }
                            }
                        }
                    }
                }
                return
            }
            val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            runOnMain {
                if (destroyed) return@runOnMain
                when (btState) {
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                        bleConnector.handleBluetoothOff()
                    }
                    BluetoothAdapter.STATE_ON -> {
                        bleConnector.handleBluetoothOn()
                    }
                }
            }
        }
    }

    internal fun isInteractive(): Boolean = getSystemService(PowerManager::class.java)?.isInteractive != false

    internal fun isDeepIdle(): Boolean = getSystemService(PowerManager::class.java)?.isDeviceIdleMode == true

    internal fun isScreenInteractiveForUpgradeScan(): Boolean = isInteractive() && !isDeepIdle()

    internal fun acquirePowerTransitionWakeLock() {
        try {
            val wakeLock = powerTransitionWakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NetBridge:LinkPower")
                ?.apply { setReferenceCounted(false) }
                ?.also { powerTransitionWakeLock = it }
            wakeLock?.acquire(POWER_TRANSITION_WAKELOCK_MS)
        } catch (error: RuntimeException) {
            Log.w(TAG, "LinkPower wake lock failed", error)
        }
    }

    internal fun releasePowerTransitionWakeLockIfIdle() {
        val wakeLock = powerTransitionWakeLock ?: return
        if (!wakeLock.isHeld) return
        if (!gattSession.isPowerIdleForWakeLock()) return
        runCatching { wakeLock.release() }
    }

    internal val linkMonitor = KeepAliveLinkMonitor(this)
    internal val bleConnector = KeepAliveBleConnector(this)
    internal val gattSession = KeepAliveGattSession(this)
    internal val powerTimers: LinkPowerTimerScheduler = createPowerTimers()

    internal val powerLink = KeepAlivePowerLink(this)
    internal val intervalProber = createIntervalProber()
    internal val sysProxyRecovery = SysProxyRecoveryCoordinator(this, mainHandler) { destroyed }

    internal val mediaRoute: MediaRouteGattBridge = createMediaRoute()

    internal val featureClients: KeepAliveFeatureClientsBridge = createFeatureClients()

    internal val hfpCalls: HfpCallCoordinator = createHfpCalls(::takePendingWatchDial)
    internal val batteryServer by lazy {
        WatchBatteryServer(applicationContext) {
            runOnMain {
                if (!destroyed) powerLink.powerGovernor.notifyHealthSyncActivity()
            }
        }
    }
    private var batteryPercent: Int? = null

    internal val screenPowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            runOnMain {
                if (destroyed) return@runOnMain
                if (action == Intent.ACTION_BATTERY_CHANGED) {
                    val percent = watchBatteryPercent(
                        intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
                        intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    ) ?: return@runOnMain
                    if (percent != batteryPercent) {
                        batteryPercent = percent
                        batteryServer.update(percent)
                        hfpCalls.onWatchBattery(percent)
                    }
                    return@runOnMain
                }
                handleScreenPowerBroadcast(context, action)
            }
        }
    }

    internal val gattCallback = KeepAliveGattCallback(bleConnector, gattSession)
    fun findValidKeepAliveService(gatt: BluetoothGatt) = gattSession.findValidKeepAliveService(gatt)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        featureClients.cleanupStaleWifiDropRadioIfNeeded()
        WearSysProxySettingsEnforcer.setSetupSkipped(this, false)
        featureClients.start { liveService = this }
        hfpCalls.start()
        ClassicIphoneLocator.startPassiveCarKitSdp(this)
        ensureNotificationChannel()
        Log.i(TAG, "Loxis ${BuildConfig.VERSION_NAME} build=${BuildConfig.VERSION_CODE} git=${BuildConfig.GIT_SHA}")
        linkMonitor.start()
        receivers.register(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            hfpCalls.stop()
            stopSelf()
            return START_NOT_STICKY
        }

        val foregroundText = pendingNotificationText ?: lastPostedNotificationText
            ?: getStringOrFallback(R.string.wear_fgs_starting, "Starting...")
        if (!promoteToForeground(foregroundText)) {
            stateMachine.onStopped()
            publishSnapshot(
                errorNote = "Missing BLUETOOTH_CONNECT or FGS blocked",
                reason = BleDiagnosticReason.MISSING_BLUETOOTH_CONNECT,
                running = false
            )
            stopSelf()
            return START_NOT_STICKY
        }

        val action = intent?.action
        val forceReconnect = action == ACTION_RECONNECT ||
            (action == ACTION_SYSPROXY_RECOVER && ProxyPsmSignal.usesSettingsOnPlatform())
        mainHandler.post {
            if (!destroyed) {
                hfpCalls.refreshSettings()
                ClassicIphoneLocator.startPassiveCarKitSdp(this)
                if (action == ACTION_HFP_RECONNECT) hfpCalls.onManualReconnect()
                bleConnector.connectToCompanion(forceReconnect = forceReconnect)
                sysProxyRecovery.scheduleAtBootIfNeeded()
                when (action) {
                    ACTION_RECONNECT ->
                        sysProxyRecovery.schedule(0L, "manual_ble_reconnect")
                    ACTION_SYSPROXY_RECOVER ->
                        sysProxyRecovery.schedule(0L, "manual_sysproxy_recover")
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        batteryServer.destroy()
        linkMonitor.stop()
        featureClients.unbind()
        // Cancel contact work and release wake locks before HFP unregisters its observers.
        hfpCalls.shutdown {
            bleConnector.preferHighPriorityScanOnce = false
            featureClients.cancelContactsScope()
            if (liveService === this) liveService = null
            sysProxyRecovery.cancel("destroy")
            powerTimers.cancelAlarms()
            telegramWakeLock?.takeIf { it.isHeld }?.release()
            powerTransitionWakeLock?.takeIf { it.isHeld }?.release()
            featureClients.unregisterPreferenceListeners()
        }
        bleConnector.destroy()
        ClassicIphoneLocator.stopPassiveCarKitSdp()
        featureClients.stop()
        classicCoexistence.clear()
        stateMachine.onStopped()
        receivers.unregister(this)
        publishSnapshot(errorNote = null, reason = BleDiagnosticReason.NONE, running = false)
        lastPostedNotificationText = null
        pendingNotificationText = null
        super.onDestroy()
    }

    private fun promoteToForeground(text: String): Boolean {
        return try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(text),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
            lastPostedNotificationText = text
            pendingNotificationText = null
            true
        } catch (se: SecurityException) {
            Log.w(TAG, "startForeground SecurityException: ${se.message}")
            false
        } catch (ise: IllegalStateException) {
            Log.w(TAG, "startForeground IllegalStateException: ${ise.message}")
            false
        }
    }

    internal fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) action() else mainHandler.post { action() }
    }

    internal fun publishSnapshot(
        lastStatus: Int? = stateMachine.lastStatus,
        errorNote: String? = null,
        reason: BleDiagnosticReason = BleDiagnosticReason.NONE,
        running: Boolean
    ) {
        when (reason) {
            BleDiagnosticReason.GATT_DISCONNECTED -> linkMonitor.recordFailure(reason, lastStatus)
            BleDiagnosticReason.BLUETOOTH_OFF, BleDiagnosticReason.GATT_SETUP_FAILED ->
                linkMonitor.recordFailure(reason, null)
            else -> Unit
        }
        BleCentralKeepAliveState.update(
            BleCentralKeepAliveSnapshot(
                state = stateMachine.state,
                targetMac = bleConnector.activeTargetMac,
                targetSource = bleConnector.activeTargetSource,
                lastStatus = lastStatus,
                errorNote = errorNote,
                reason = reason,
                running = running,
                gear = powerLink.powerGovernor.gear,
                isAdaptiveActive = powerLink.powerGovernor.isAdaptiveActive,
                observedIntervalMs = powerLink.powerGovernor.observedIntervalMs,
                observedLatency = powerLink.powerGovernor.observedLatency,
                keepAliveNotificationsEnabled = gattSession.keepAliveSubscribedViaCccdForGatt,
                controlsReady = running && linkMonitor.controlsReady,
                controlsConnectedAt = linkMonitor.connectedAt,
                lastLinkFailure = linkMonitor.lastFailure,
                lastLinkStatus = linkMonitor.failureStatus
            )
        )
    }

    internal fun publishPowerState() {
        val previous = BleCentralKeepAliveState.snapshot.value
        val gear = powerLink.powerGovernor.gear
        val adaptive = powerLink.powerGovernor.isAdaptiveActive
        if (previous.gear != gear || previous.isAdaptiveActive != adaptive) {
            Log.i(
                TAG,
                "Power state changed: gear=${previous.gear}->$gear, adaptive=${previous.isAdaptiveActive}->$adaptive, " +
                    "intervalMs=${powerLink.powerGovernor.observedIntervalMs}, latency=${powerLink.powerGovernor.observedLatency}"
            )
        }
        BleCentralKeepAliveState.update(
            previous.copy(
                gear = gear,
                isAdaptiveActive = adaptive,
                observedIntervalMs = powerLink.powerGovernor.observedIntervalMs,
                observedLatency = powerLink.powerGovernor.observedLatency
            )
        )
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getStringOrFallback(R.string.wear_fgs_channel_name, "Loxis KeepAlive"),
            NotificationManager.IMPORTANCE_MIN
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Loxis")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    internal fun flushPendingNotification() {
        if (pendingNotificationText != null) refreshLinkNotification()
    }

    private var linkFallback: String? = null

    internal fun refreshLinkNotification() {
        if (lastPostedNotificationText == null || destroyed) return
        updateNotification(linkFallback ?: getStringOrFallback(R.string.wear_fgs_starting, "Starting..."), immediate = true)
    }

    internal fun updateNotification(fallback: String, immediate: Boolean = false) {
        linkFallback = fallback
        val text = linkMonitor.notification(fallback)
        if (text == lastPostedNotificationText && pendingNotificationText == null) return
        if (!immediate && text == fallback && !isInteractive()) {
            pendingNotificationText = text
            return
        }
        pendingNotificationText = null
        if (text == lastPostedNotificationText) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(text))
        lastPostedNotificationText = text
    }

    companion object {
        @Volatile private var liveService: BleCentralKeepAliveService? = null

        /** The channel follows this service's existing bonded GATT session. */
        fun currentFeatureChannel(): FeatureChannel? = liveService?.featureClients?.featureChannel
        internal const val TAG = "BleCentralKeepAlive"
        private const val CHANNEL_ID = "ble_central_keepalive"
        internal const val HFP_ENABLED_KEY = "enabled"
        internal const val HFP_AUTO_TURBO_KEY = "hfp_auto_turbo_enabled"
        internal const val PBAP_HISTORY_WAKE_INTERVAL_MS = 5 * 60_000L
        internal const val ACTION_HFP_PROFILE_STATE = "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED"
        internal const val ACTION_HFP_CALL_CHANGED = "android.bluetooth.headsetclient.profile.action.CALL_CHANGED"
        internal const val ACTION_HFP_AG_CALL_CHANGED = "android.bluetooth.headsetclient.profile.action.AG_CALL_CHANGED"
        internal const val ACTION_HFP_AUDIO_STATE = "android.bluetooth.headsetclient.profile.action.AUDIO_STATE_CHANGED"
        internal const val EXTRA_HFP_CALL = "android.bluetooth.headsetclient.extra.CALL"
        private const val NOTIFICATION_ID = 2
        internal const val SCAN_TIMEOUT_MS = 12_000L
        internal const val SCREEN_OFF_SCAN_TIMEOUT_MS = 5_000L
        internal const val CONNECT_TIMEOUT_MS = 10_000L
        internal const val TARGET_MTU_BYTES = 517
        internal const val MTU_NEGOTIATION_TIMEOUT_MS = 2_500L
        internal const val DISCOVERY_TIMEOUT_MS = 20_000L
        internal const val FEATURE_CLIENTS_FALLBACK_DELAY_MS = 5_000L
        internal const val FEATURE_CLIENTS_FALLBACK_DEFER_MS = 1_000L
        internal const val MAX_FEATURE_CLIENTS_FALLBACK_DEFERS = 3
        internal const val PBAP_POST_CONNECT_DEFER_MS = 15_000L
        internal const val MAX_DISCOVER_RETRIES = 4
        internal const val POST_REFRESH_DISCOVER_RETRY_DELAY_MS = 3_000L
        internal const val CCCD_RETRY_DELAY_MS = 600L
        internal const val MAX_CCCD_RETRIES = 3
        internal const val MAX_INITIAL_SETUP_READ_TIMEOUTS = 2
        internal const val ABANDONED_READ_DRAIN_TIMEOUT_MS = 4_000L
        internal const val MAX_INTERVAL_WRITE_RETRIES = 3
        internal const val INTERVAL_WRITE_RETRY_DELAY_MS = 500L
        internal const val CONNECTION_SETTLE_STREAK_MS = 10_000L
        internal const val GATT_CLOSE_SETTLE_DELAY_MS = 600L
        internal const val UPGRADE_SCAN_INTERVAL_MS = 30_000L
        internal val UPGRADE_SCAN_BACKOFF_MS = longArrayOf(30_000L, 60_000L, 300_000L)
        internal const val UPGRADE_SCAN_DURATION_MS = 4_000L
        internal const val KEEPALIVE_WRITE_TIMEOUT_MS = 5_000L
        internal const val POWER_CONTROL_WRITE_RETRY_DELAY_MS = 200L
        internal const val MAX_POWER_CONTROL_WRITE_RETRIES = 2
        internal const val PROBE_BUSY_RETRY_DELAY_MS = 500L
        internal const val MAX_PROBE_RETRIES = 3
        internal const val SYSPROXY_RECOVERY_START_DELAY_MS = 1_500L
        internal const val SYSPROXY_RECOVERY_HOLD_MS = 400L
        private const val POWER_TRANSITION_WAKELOCK_MS = 2_500L
        internal const val RESET_RECONNECT_DELAY_MS = KeepAliveStateMachine.RESET_RECONNECT_DELAY_MS

        val KEEPALIVE_SERVICE_UUID: UUID = UUID.fromString("7A1F0010-A898-43E2-B168-302C369E686F")
        val KEEPALIVE_CHAR_UUID: UUID = UUID.fromString("7A1F0011-A898-43E2-B168-302C369E686F")
        val KEEPALIVE_INTERVAL_CHAR_UUID: UUID = UUID.fromString("7a1f0012-a898-43e2-b168-302c369e686f")
        val MEDIA_ROUTE_STATE_CHAR_UUID: UUID = UUID.fromString("7A1F0013-A898-43E2-B168-302C369E686F")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val ACTION_START = "com.gw7.netbridge.action.CENTRAL_KEEPALIVE_START"
        const val ACTION_RECONNECT = "com.gw7.netbridge.action.CENTRAL_KEEPALIVE_RECONNECT"
        const val ACTION_STOP = "com.gw7.netbridge.action.CENTRAL_KEEPALIVE_STOP"
        private const val ACTION_HFP_RECONNECT = "com.gw7.netbridge.action.HFP_RECONNECT"
        private const val ACTION_SYSPROXY_RECOVER = "com.gw7.netbridge.action.SYSPROXY_RECOVER"

        fun requestPhoneBleDropWake(): Boolean = liveService?.gattSession?.requestPhoneBleDropWake() ?: false

        fun requestPhoneWiFiDropWake(): Boolean = liveService?.gattSession?.requestPhoneWiFiDropWake() ?: false

        fun recoverSysProxy(context: Context): Boolean {
            // Re-subscribe to KeepAlive so the iPhone delivers ProxyConfig again.
            if (ProxyPsmSignal.usesSettingsOnPlatform()) {
                return hasBluetoothConnectPermission(context) &&
                    startServiceWithAction(context, ACTION_SYSPROXY_RECOVER)
            }
            val service = liveService
            if (service != null) {
                service.runOnMain {
                    if (!service.destroyed) {
                        service.sysProxyRecovery.schedule(0L, "manual_sysproxy_recover")
                    }
                }
                return true
            }
            return if (hasBluetoothConnectPermission(context)) {
                startServiceWithAction(context, ACTION_SYSPROXY_RECOVER)
            } else {
                false
            }
        }

        fun notifyActivity(reason: LinkPowerReason) {
            val service = liveService ?: return
            service.runOnMain {
                if (!service.destroyed) {
                    service.hfpCalls.onActivity()
                    service.powerLink.powerGovernor.notifyActivity(reason)
                }
            }
        }

        internal fun hfpPreferences(context: Context): SharedPreferences =
            context.getSharedPreferences("hfp_auto_connect", Context.MODE_PRIVATE)

        fun isHfpAutoConnectEnabled(context: Context): Boolean =
            hfpPreferences(context).getBoolean(HFP_ENABLED_KEY, true)

        fun setHfpAutoConnectEnabled(context: Context, enabled: Boolean) {
            hfpPreferences(context).edit().putBoolean(HFP_ENABLED_KEY, enabled).apply()
            if (!enabled) WearSysProxySettingsEnforcer.setSetupSkipped(context, false)
        }

        fun isHfpAutoTurboEnabled(context: Context): Boolean =
            hfpPreferences(context).getBoolean(HFP_AUTO_TURBO_KEY, true)

        fun setHfpAutoTurboEnabled(context: Context, enabled: Boolean) {
            hfpPreferences(context).edit().putBoolean(HFP_AUTO_TURBO_KEY, enabled).apply()
            if (!enabled) WearSysProxySettingsEnforcer.setSetupSkipped(context, false)
        }

        fun notifyIncomingCall(uid: Long) {
            withLiveHfp { hfpCalls.onIncomingCall(uid) }
        }

        internal data class WatchDialClick(val elapsedMs: Long, val number: String?)
        @Volatile private var pendingWatchDial: WatchDialClick? = null

        @Synchronized
        private fun takePendingWatchDial() = pendingWatchDial.also { pendingWatchDial = null }

        fun notifyWatchDialClicked(packageName: String, number: String? = null) {
            synchronized(this) { pendingWatchDial = WatchDialClick(SystemClock.elapsedRealtime(), number) }
            Log.d(TAG, "Watch dial click from $packageName")
            withLiveHfp { hfpCalls.applyPendingWatchDial() }
        }

        fun notifyOutgoingCallUiActivity(packageName: String) {
            withLiveHfp {
                Log.i(TAG, "Outgoing call UI trigger from $packageName")
                hfpCalls.onOutgoingCallUiActivity()
            }
        }

        fun notifyIncomingCallRemoved(uid: Long) {
            withLiveHfp { hfpCalls.onIncomingCallRemoved(uid) }
        }

        fun notifyAncsSessionEnded() {
            withLiveHfp { hfpCalls.onAncsSessionEnded() }
        }

        fun refreshHfpAutoConnectSettings(bluetoothConnectJustGranted: Boolean = false) {
            withLiveHfp { hfpCalls.refreshSettings(bluetoothConnectJustGranted) }
        }

        fun reconnectHfp(context: Context) {
            val dispatched = withLiveHfp {
                hfpCalls.refreshSettings()
                hfpCalls.onManualReconnect()
            }
            if (!dispatched && hasBluetoothConnectPermission(context)) {
                startServiceWithAction(context, ACTION_HFP_RECONNECT)
            }
        }

        private fun withLiveHfp(action: BleCentralKeepAliveService.() -> Unit): Boolean {
            val service = liveService ?: return false
            service.runOnMain {
                if (!service.destroyed) action(service)
            }
            return true
        }

        internal fun prepareForClassicRfcomm(): (() -> Unit)? =
            liveService?.let(KeepAliveServiceActions::prepareForClassicRfcomm)

        internal fun releaseTelegramWakeLock() {
            val service = liveService ?: return
            service.mainHandler.post {
                service.telegramWakeLock?.takeIf { it.isHeld }?.release()
            }
        }

        internal fun wakeForTelegram() {
            val service = liveService ?: return
            service.mainHandler.post {
                if (service.destroyed) return@post
                runCatching {
                    val wakeLock = service.telegramWakeLock ?: service.getSystemService(PowerManager::class.java)
                        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NetBridge:Telegram")
                        ?.apply { setReferenceCounted(false) }
                        ?.also { service.telegramWakeLock = it }
                    if (wakeLock != null && !wakeLock.isHeld) wakeLock.acquire(3_000L)
                }.onFailure { Log.w(TAG, "Could not hold wake lock for Telegram", it) }
            }
        }

        fun hasBluetoothConnectPermission(context: Context): Boolean =
            KeepAliveServiceActions.hasBluetoothConnectPermission(context)

        internal fun bluetoothScanPermission(): String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_SCAN
            else Manifest.permission.ACCESS_FINE_LOCATION

        fun hasBluetoothScanPermission(context: Context): Boolean =
            context.checkSelfPermission(bluetoothScanPermission()) == PackageManager.PERMISSION_GRANTED

        @SuppressLint("MissingPermission")
        fun resolveTarget(context: Context): CompanionTarget? =
            KeepAliveServiceActions.resolveTarget(context)

        fun hasValidCompanionAddress(context: Context): Boolean {
            val store = ContentResolverGlobalSettingsStore(context.contentResolver)
            val raw = WearSysProxySettingsEnforcer.readCompanionAddressRaw(store)
            return CompanionTargetResolver.normalizeValidMac(raw) != null
        }

        fun startIfEligible(context: Context): Boolean {
            if (!hasBluetoothConnectPermission(context)) return false
            if (BleCentralKeepAliveState.snapshot.value.running) return true
            if (resolveTarget(context) == null) return false
            return startServiceWithAction(context, ACTION_START)
        }

        fun reconnect(context: Context): Boolean {
            if (!hasBluetoothConnectPermission(context)) return false
            return startServiceWithAction(context, ACTION_RECONNECT)
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, BleCentralKeepAliveService::class.java))
            } catch (_: Exception) {
            }
        }

        private fun startServiceWithAction(context: Context, action: String): Boolean =
            KeepAliveServiceActions.startServiceWithAction(context, action)
    }
}
