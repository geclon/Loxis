package com.gw7.netbridge

import android.Manifest
import android.content.Intent
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.gw7.netbridge.ams.AmsClient
import com.gw7.netbridge.ams.AmsState
import com.gw7.netbridge.ancs.AncsClient
import com.gw7.netbridge.ancs.AncsNotificationPoster
import com.gw7.netbridge.ancs.AncsState
import com.gw7.netbridge.calls.CallEventLogStore
import com.gw7.netbridge.calls.SystemCallLogMirror
import com.gw7.netbridge.diagnostics.AmsDiagnosticReason
import com.gw7.netbridge.diagnostics.AncsDiagnosticReason
import com.gw7.netbridge.diagnostics.BleDiagnosticReason
import com.gw7.netbridge.diagnostics.DiagnosticStrings
import com.gw7.netbridge.diagnostics.HfpDiagnosticReason
import com.gw7.netbridge.diagnostics.SysProxyDiagnosticReason
import com.gw7.netbridge.diagnostics.WearAccessibilityDiagnostics
import com.gw7.netbridge.diagnostics.WearDiagnostics
import com.gw7.netbridge.diagnostics.WearDiagnosticExport
import com.gw7.netbridge.diagnostics.WearDiagnosticLog
import com.gw7.netbridge.feature.FeatureToolsActivity
import com.gw7.netbridge.feature.FeatureSuite
import com.gw7.netbridge.battery.BatteryAlertsActivity
import com.gw7.netbridge.feature.FindPhoneActivity
import com.gw7.netbridge.hfp.HfpAutoConnectState
import com.gw7.netbridge.hfp.HfpAutoConnectStateStore
import com.gw7.netbridge.ui.LinkTone
import com.gw7.netbridge.ui.NetBridgeWearTheme
import com.gw7.netbridge.ui.WatchListAction
import com.gw7.netbridge.ui.WatchConnectionStatus
import com.gw7.netbridge.ui.WatchDetail
import com.gw7.netbridge.ui.WatchGlyph
import com.gw7.netbridge.ui.WatchHeading
import com.gw7.netbridge.ui.WatchExpressivePage
import com.gw7.netbridge.ui.WatchRoute
import com.gw7.netbridge.ui.WatchPanel
import com.gw7.netbridge.ui.WatchSwitch
import kotlin.math.roundToInt
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val scope = MainScope()
    private var sysProxyStatus by mutableStateOf<SysProxyEnforcerStatus?>(null)
    private var hasBluetoothConnect by mutableStateOf(false)
    private var hasBluetoothScan by mutableStateOf(false)
    private var pendingCentralReconnect = false
    private var ancsEnabled by mutableStateOf(true)
    private val ancsClient by lazy { AncsClient.get(this) }
    private var amsEnabled by mutableStateOf(true)
    private var batteryAlertsEnabled by mutableStateOf(true)
    private val amsClient by lazy { AmsClient.get(this) }
    private var hfpEnabled by mutableStateOf(true)
    private var hfpAutoTurboEnabled by mutableStateOf(true)
    private var hasPostNotifications by mutableStateOf(true)
    private var hasCompanionAddress by mutableStateOf(true)
    private var isAccessibilityEnabled by mutableStateOf(true)
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasPostNotifications = AncsNotificationPoster.canPostNotifications(this)
        if (it && amsEnabled) amsClient.refreshNowBar()
    }

    private val centralPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        hasPostNotifications = AncsNotificationPoster.canPostNotifications(this)
        if (grants[Manifest.permission.POST_NOTIFICATIONS] == true && amsEnabled) amsClient.refreshNowBar()
        hasBluetoothConnect = BleCentralKeepAliveService.hasBluetoothConnectPermission(this)
        hasBluetoothScan = BleCentralKeepAliveService.hasBluetoothScanPermission(this)
        hasCompanionAddress = BleCentralKeepAliveService.hasValidCompanionAddress(this)
        BleCentralKeepAliveService.refreshHfpAutoConnectSettings(
            bluetoothConnectJustGranted = grants[Manifest.permission.BLUETOOTH_CONNECT] == true
        )
        val shouldReconnect = pendingCentralReconnect
        pendingCentralReconnect = false
        if (hasBluetoothConnect) {
            if (shouldReconnect) {
                BleCentralKeepAliveService.reconnect(this)
            } else {
                BleCentralKeepAliveService.startIfEligible(this)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ancsEnabled = AncsClient.isEnabled(this)
        amsEnabled = AmsClient.isEnabled(this)
        batteryAlertsEnabled = FeatureSuite.get(this).batteryAlerts.enabled
        hfpEnabled = BleCentralKeepAliveService.isHfpAutoConnectEnabled(this)
        hfpAutoTurboEnabled = BleCentralKeepAliveService.isHfpAutoTurboEnabled(this)
        refreshAndApplySysProxySettings()
        ensureCentralKeepAliveStarted(userRequestedReconnect = false, requestPermissionIfMissing = true)
        if (hasBluetoothConnect && hasBluetoothScan) requestNotificationPermission()
        setContent { NetBridgeWearTheme { Screen() } }
    }

    override fun onResume() {
        super.onResume()
        batteryAlertsEnabled = FeatureSuite.get(this).batteryAlerts.enabled
        FeatureSuite.get(this).requestPhoneBatteryRefresh()
        hfpAutoTurboEnabled = BleCentralKeepAliveService.isHfpAutoTurboEnabled(this)
        refreshAndApplySysProxySettings()
        ensureCentralKeepAliveStarted(userRequestedReconnect = false, requestPermissionIfMissing = false)
        if (amsEnabled) amsClient.refreshNowBar()
        if (SystemCallLogMirror.missingPermissions(this).isEmpty()) {
            scope.launch { CallEventLogStore.mirrorSavedPbapHistory(this@MainActivity) }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshAndApplySysProxySettings() {
        sysProxyStatus = WearSysProxySettingsEnforcer.ensureApplied(this)
        BleCentralKeepAliveService.refreshHfpAutoConnectSettings()
        SysProxySettingsJobService.schedule(this)
        hasBluetoothConnect = BleCentralKeepAliveService.hasBluetoothConnectPermission(this)
        hasBluetoothScan = BleCentralKeepAliveService.hasBluetoothScanPermission(this)
        hasPostNotifications = AncsNotificationPoster.canPostNotifications(this)
        hasCompanionAddress = BleCentralKeepAliveService.hasValidCompanionAddress(this)
        isAccessibilityEnabled = WearAccessibilityDiagnostics.isBezelBridgeEnabled(this)
    }

    private fun openAccessibilitySettings() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
    }

    private fun ensureCentralKeepAliveStarted(
        userRequestedReconnect: Boolean,
        requestPermissionIfMissing: Boolean
    ) {
        hasBluetoothConnect = BleCentralKeepAliveService.hasBluetoothConnectPermission(this)
        hasBluetoothScan = BleCentralKeepAliveService.hasBluetoothScanPermission(this)
        if (!hasBluetoothConnect || (!hasBluetoothScan && requestPermissionIfMissing)) {
            if (requestPermissionIfMissing) {
                pendingCentralReconnect = userRequestedReconnect
                val toRequest = buildList {
                    if (!hasBluetoothConnect && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        add(Manifest.permission.BLUETOOTH_CONNECT)
                    }
                    if (!hasBluetoothScan) {
                        add(BleCentralKeepAliveService.bluetoothScanPermission())
                    }
                    if (needsNotificationPermission()) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }.toTypedArray()
                if (toRequest.isNotEmpty()) {
                    centralPerms.launch(toRequest)
                    return
                }
            }
            if (!hasBluetoothConnect) {
                return
            }
        }
        if (userRequestedReconnect) {
            BleCentralKeepAliveService.reconnect(this)
        } else {
            BleCentralKeepAliveService.startIfEligible(this)
        }
    }

    private fun needsNotificationPermission(): Boolean =
        (ancsEnabled || amsEnabled || batteryAlertsEnabled) && !AncsNotificationPoster.canPostNotifications(this)

    private fun requestNotificationPermission() {
        if (needsNotificationPermission()) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @Composable
    private fun formatDiagnostic(strings: DiagnosticStrings): String {
        val title = stringResource(strings.titleRes)
        val hint = strings.hintRes?.let { stringResource(it) }
        return if (hint != null) "$title\n$hint" else title
    }

    @Composable
    private fun Screen() {
        var sysProxyNetworkPresent by remember { mutableStateOf(false) }
        var sysProxyNetworkConnected by remember { mutableStateOf(false) }
        DisposableEffect(Unit) {
            val connectivity = getSystemService(ConnectivityManager::class.java)
            val handler = Handler(mainLooper)
            val networks = mutableMapOf<Network, Boolean>()
            fun updateNetwork(network: Network, caps: NetworkCapabilities?) {
                if (WearDiagnostics.isSysProxyNetwork(caps)) {
                    networks[network] = WearDiagnostics.isValidatedSysProxy(caps)
                } else {
                    networks.remove(network)
                }
                sysProxyNetworkPresent = networks.isNotEmpty()
                sysProxyNetworkConnected = networks.containsValue(true)
            }
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    updateNetwork(network, caps)
                }

                override fun onLost(network: Network) {
                    updateNetwork(network, null)
                }
            }
            val request = NetworkRequest.Builder().clearCapabilities()
                .addTransportType(NetworkCapabilities.TRANSPORT_BLUETOOTH).build()
            connectivity?.registerNetworkCallback(request, callback, handler)
            @Suppress("DEPRECATION")
            connectivity?.allNetworks?.forEach { network ->
                updateNetwork(network, connectivity.getNetworkCapabilities(network))
            }
            val accessibilityObserver = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    isAccessibilityEnabled = WearAccessibilityDiagnostics.isBezelBridgeEnabled(this@MainActivity)
                }
            }
            WearAccessibilityDiagnostics.observeBridgeSettings(this@MainActivity, accessibilityObserver)
            isAccessibilityEnabled = WearAccessibilityDiagnostics.isBezelBridgeEnabled(this@MainActivity)
            onDispose {
                connectivity?.unregisterNetworkCallback(callback)
                contentResolver.unregisterContentObserver(accessibilityObserver)
            }
        }
        val centralSnap by BleCentralKeepAliveState.snapshot.collectAsState()
        val suite = FeatureSuite.get(this)
        val phoneBattery by suite.phoneBattery.collectAsState()
        val phoneBatteryCharging by suite.phoneBatteryCharging.collectAsState()
        val hfpSnap by HfpAutoConnectStateStore.snapshot.collectAsState()
        val ancsState by ancsClient.state.collectAsState()
        val ancsClientReason by ancsClient.diagnosticReason.collectAsState()
        val ancsReason = WearDiagnostics.resolveAncsReason(
            enabled = ancsEnabled,
            state = ancsState,
            clientReason = ancsClientReason,
            canPostNotifications = hasPostNotifications
        )
        val ancsText = formatDiagnostic(WearDiagnostics.ancsStrings(ancsReason))

        val amsState by amsClient.state.collectAsState()
        val amsClientReason by amsClient.diagnosticReason.collectAsState()
        val amsReason = WearDiagnostics.resolveAmsReason(
            enabled = amsEnabled,
            state = amsState,
            clientReason = amsClientReason,
            canPostNotifications = hasPostNotifications
        )
        val amsText = formatDiagnostic(WearDiagnostics.amsStrings(amsReason))

        val sysProxy = sysProxyStatus
        val sysProxyReason = WearDiagnostics.resolveSysProxyReason(sysProxy)
        val bleReason = WearDiagnostics.resolveBleReason(
            snapshot = centralSnap,
            hasBluetoothConnect = hasBluetoothConnect,
            hasBluetoothScan = hasBluetoothScan,
            hasCompanionAddress = hasCompanionAddress
        )
        val hfpReason = WearDiagnostics.resolveHfpReason(
            enabled = hfpEnabled,
            hasBluetoothConnect = hasBluetoothConnect,
            sysProxyHfpEnabled = sysProxy?.isHfpEnabled,
            serviceRunning = centralSnap.running,
            snapshot = hfpSnap
        )
        val hfpNeedsBluetoothSettings = when (hfpReason) {
            HfpDiagnosticReason.API_UNAVAILABLE,
            HfpDiagnosticReason.MISSING_BLUETOOTH_CONNECT,
            HfpDiagnosticReason.POLICY_FORBIDDEN,
            HfpDiagnosticReason.NO_CLASSIC_BOND,
            HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE -> true
            else -> false
        }
        val hfpStatus = if (hfpReason != HfpDiagnosticReason.NONE) {
            formatDiagnostic(WearDiagnostics.hfpStrings(hfpReason))
        } else {
            stringResource(WearDiagnostics.hfpStateLabelRes(hfpSnap.state))
        }
        val missingAccessibility = WearDiagnostics.shouldWarnMissingAccessibility(
            hfpEnabled = hfpEnabled,
            autoTurboEnabled = hfpAutoTurboEnabled,
            amsEnabled = amsEnabled,
            accessibilityEnabled = isAccessibilityEnabled
        )

        var route by rememberSaveable { mutableStateOf("home") }
        var showDiagnostics by rememberSaveable { mutableStateOf(false) }
        var exportingLogs by remember { mutableStateOf(false) }
        var logExportResult by remember { mutableStateOf<String?>(null) }
        val link = WearDiagnostics.linkStatus(
            centralSnap, bleReason, sysProxyReason, hasBluetoothConnect, sysProxyNetworkConnected
        )
        val connected = link.bleConnected
        val waiting = link.channelClosed && link.tone == LinkTone.Joining
        var checking by remember(waiting, sysProxyNetworkPresent) { mutableStateOf(waiting) }
        LaunchedEffect(waiting, sysProxyNetworkPresent) {
            if (waiting) {
                delay(20_000L)
                checking = false
            }
        }

        val goHome = {
            showDiagnostics = false
            route = "home"
        }
        WatchRoute(route, if (route == "home") null else goHome) { page ->
            WatchExpressivePage {
                if (page == "home") {
                    item("link") {
                        val bleDiagText = if (bleReason != BleDiagnosticReason.NONE) {
                            formatDiagnostic(WearDiagnostics.bleStrings(bleReason))
                        } else null
                        val detail = when {
                            sysProxyNetworkConnected && centralSnap.running && !centralSnap.controlsReady &&
                                hasBluetoothConnect && bleReason != BleDiagnosticReason.BLUETOOTH_OFF ->
                                stringResource(R.string.wear_fgs_recovering_controls)
                            link.channelClosed -> stringResource(link.networkDetail(checking, sysProxyNetworkPresent))
                            bleReason != BleDiagnosticReason.NONE && bleReason != BleDiagnosticReason.FALLBACK_MODE -> bleDiagText
                            centralSnap.state == BleCentralRoleState.CONNECTED_FALLBACK -> bleDiagText
                            else -> null
                        }
                        val phoneLevel = phoneBattery?.let { stringResource(R.string.wear_iphone_battery, it) }
                        WatchConnectionStatus(
                            "Loxis", stringResource(link.title), link.tone, detail,
                            channelClosed = link.channelClosed && !checking && !sysProxyNetworkPresent,
                            phoneBattery = phoneLevel,
                            phoneCharging = phoneBatteryCharging
                        )
                    }
                }
                if (page == "settings") item("integrations-heading") {
                    WatchHeading(stringResource(R.string.wear_integrations), pageTitle = true)
                }
                if (page == "settings" || (page == "home" && (!connected || !hasBluetoothConnect || (link.channelClosed && !centralSnap.controlsReady)))) {
                    item("reconnect-ble") {
                        WatchListAction(
                            label = stringResource(if (hasBluetoothConnect) R.string.wear_reconnect_ble else R.string.wear_allow_ble),
                            glyph = WatchGlyph.Reconnect,
                            primary = !connected
                        ) {
                            ensureCentralKeepAliveStarted(userRequestedReconnect = true, requestPermissionIfMissing = true)
                        }
                    }
                }
                when (page) {
                    "home" -> {
                        item("health") {
                            WatchListAction(stringResource(R.string.health_app_label), glyph = WatchGlyph.Health, primary = connected) {
                                startActivity(Intent(this@MainActivity, com.gw7.netbridge.health.HealthWorkspaceActivity::class.java))
                            }
                        }
                        item("find-iphone") {
                            WatchListAction(stringResource(R.string.feature_find_phone), glyph = WatchGlyph.FindPhone) {
                                startActivity(Intent(this@MainActivity, FindPhoneActivity::class.java))
                            }
                        }
                        item("iphone") {
                            WatchListAction(
                                "iPhone",
                                detail = stringResource(R.string.wear_contacts) + " · " + stringResource(R.string.wear_reminders),
                                glyph = WatchGlyph.Tools
                            ) { route = "phone" }
                        }
                        item("settings") {
                            WatchListAction(stringResource(R.string.wear_integrations), glyph = WatchGlyph.Settings) {
                                route = "settings"
                            }
                        }
                    }
                    "phone" -> {
                        item { WatchHeading("iPhone", pageTitle = true) }
                        item("contacts") {
                            WatchListAction(stringResource(R.string.wear_contacts), glyph = WatchGlyph.People) {
                                startActivity(Intent(this@MainActivity, com.gw7.netbridge.contacts.ContactsAndCallsActivity::class.java))
                            }
                        }
                        item("reminders") {
                            WatchListAction(stringResource(R.string.wear_reminders), glyph = WatchGlyph.Reminders) {
                                startActivity(Intent(this@MainActivity, com.gw7.netbridge.reminders.RemindersActivity::class.java))
                            }
                        }
                        item("notification-history") {
                            WatchListAction(stringResource(R.string.nh_title), glyph = WatchGlyph.History) {
                                startActivity(Intent(this@MainActivity, com.gw7.netbridge.ancs.NotificationHistoryActivity::class.java))
                            }
                        }
                        item("iphone-battery") {
                            WatchListAction(stringResource(R.string.iphone_battery),
                                detail = phoneBattery?.let { "$it%" } ?: stringResource(R.string.feature_unavailable),
                                glyph = WatchGlyph.Battery,
                                detailCharging = phoneBattery != null && phoneBatteryCharging) {
                                startActivity(Intent(this@MainActivity, BatteryAlertsActivity::class.java))
                            }
                        }
                        item("tools") {
                            WatchListAction(stringResource(R.string.feature_tools), glyph = WatchGlyph.Tools) {
                                startActivity(Intent(this@MainActivity, FeatureToolsActivity::class.java))
                            }
                        }
                    }
                    "settings" -> {
                        if (sysProxyReason == SysProxyDiagnosticReason.MISSING_WRITE_SECURE_SETTINGS ||
                            sysProxyReason == SysProxyDiagnosticReason.WRITE_ERROR
                        ) {
                            item("sysproxy-attention") {
                                WatchPanel {
                                    WatchDetail(formatDiagnostic(WearDiagnostics.sysProxyStrings(sysProxyReason)))
                                }
                            }
                        }
                        item("ancs") {
                            WatchSwitch(stringResource(R.string.wear_ancs), ancsEnabled, ancsText) { enabled ->
                                ancsEnabled = enabled
                                AncsClient.preferences(this@MainActivity).edit().putBoolean(AncsClient.ENABLED_KEY, enabled).apply()
                                if (enabled) requestNotificationPermission()
                            }
                        }
                        item("ams") {
                            WatchSwitch(stringResource(R.string.wear_ams), amsEnabled, amsText) { enabled ->
                                amsEnabled = enabled
                                AmsClient.preferences(this@MainActivity).edit().putBoolean(AmsClient.ENABLED_KEY, enabled).apply()
                                if (enabled) requestNotificationPermission()
                            }
                        }
                        if ((ancsEnabled || amsEnabled || batteryAlertsEnabled) && !hasPostNotifications) {
                            item("notifications-permission") {
                                WatchListAction(stringResource(R.string.wear_grant_notifications), glyph = WatchGlyph.Bell) {
                                    requestNotificationPermission()
                                }
                            }
                        }
                        item("hfp") {
                            WatchSwitch(stringResource(R.string.wear_hfp), hfpEnabled, hfpStatus) { enabled ->
                                hfpEnabled = enabled
                                BleCentralKeepAliveService.setHfpAutoConnectEnabled(this@MainActivity, enabled)
                            }
                        }
                        if (hfpEnabled) {
                            item("hfp-turbo") {
                                WatchSwitch(stringResource(R.string.wear_hfp_auto_turbo), hfpAutoTurboEnabled) { enabled ->
                                    hfpAutoTurboEnabled = enabled
                                    BleCentralKeepAliveService.setHfpAutoTurboEnabled(this@MainActivity, enabled)
                                    BleCentralKeepAliveService.refreshHfpAutoConnectSettings()
                                }
                            }
                            if (!hasBluetoothConnect || hfpNeedsBluetoothSettings) {
                                item("bluetooth-settings") {
                                    WatchListAction(stringResource(R.string.wear_bluetooth_settings), glyph = WatchGlyph.Link) {
                                        startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                                    }
                                }
                            }
                        }
                        if (missingAccessibility) {
                            item("accessibility-warning") {
                                WatchPanel {
                                    WatchDetail(
                                        formatDiagnostic(
                                            DiagnosticStrings(
                                                R.string.diag_hfp_accessibility_warning_title,
                                                if (hfpEnabled && hfpAutoTurboEnabled) R.string.wear_hfp_turbo_paused
                                                else R.string.diag_hfp_accessibility_warning_hint
                                            )
                                        )
                                    )
                                }
                            }
                            item("accessibility-settings") {
                                WatchListAction(stringResource(R.string.wear_accessibility_settings), glyph = WatchGlyph.Shield) {
                                    openAccessibilitySettings()
                                }
                            }
                        }
                        item("diagnostics") {
                            WatchListAction(
                                stringResource(if (showDiagnostics) R.string.wear_hide_diagnostics else R.string.wear_diagnostics),
                                glyph = WatchGlyph.Diagnostics
                            ) { showDiagnostics = !showDiagnostics }
                        }
                        if (showDiagnostics) {
                            item("export-logs") {
                                WatchListAction(
                                    stringResource(if (exportingLogs) R.string.wear_logs_saving else R.string.wear_logs_export),
                                    detail = stringResource(R.string.wear_logs_export_detail),
                                    glyph = WatchGlyph.Files,
                                    enabled = !exportingLogs
                                ) {
                                    exportingLogs = true
                                    logExportResult = null
                                    // Capture only typed diagnostic state, never MAC addresses, contacts or raw health records.
                                    val header = listOf(
                                        "version=${BuildConfig.VERSION_NAME} build=${BuildConfig.VERSION_CODE} git=${BuildConfig.GIT_SHA}",
                                        "BLE state=${centralSnap.state} reason=$bleReason controlsReady=${centralSnap.controlsReady} " +
                                            "gear=${centralSnap.gear} intervalMs=${centralSnap.observedIntervalMs} latency=${centralSnap.observedLatency}",
                                        "ANCS state=$ancsState reason=$ancsReason enabled=$ancsEnabled",
                                        "AMS state=$amsState reason=$amsReason enabled=$amsEnabled",
                                        "HFP state=${hfpSnap.state} reason=$hfpReason enabled=$hfpEnabled",
                                        "SysProxy reason=$sysProxyReason present=$sysProxyNetworkPresent validated=$sysProxyNetworkConnected",
                                        "permissions bluetoothConnect=$hasBluetoothConnect bluetoothScan=$hasBluetoothScan " +
                                            "notifications=$hasPostNotifications accessibility=$isAccessibilityEnabled " +
                                            "writeSecureSettings=${sysProxy?.hasWriteSecureSettings}",
                                        "sleepDiagnostics=${BuildConfig.DEBUG || BuildConfig.ENABLE_SLEEP_DIAGNOSTICS} " +
                                            "ecgDiagnostics=${BuildConfig.ENABLE_HEALTH_ECG_DIAGNOSTICS}"
                                    )
                                    scope.launch {
                                        try {
                                            val name = withContext(Dispatchers.IO) {
                                                WearDiagnosticExport.save(applicationContext, WearDiagnosticLog.report(header))
                                            }
                                            logExportResult = if (name != null) getString(R.string.wear_logs_saved, name)
                                                else getString(R.string.wear_logs_export_failed)
                                        } finally {
                                            exportingLogs = false
                                        }
                                    }
                                }
                            }
                            logExportResult?.let { message ->
                                item("export-logs-result") { WatchDetail(message) }
                            }
                            if (hfpEnabled) {
                                item("hfp-reconnect") {
                                    WatchListAction(
                                        stringResource(R.string.wear_reconnect_hfp), glyph = WatchGlyph.Reconnect,
                                        enabled = hasBluetoothConnect && sysProxy?.isHfpEnabled != false
                                    ) {
                                        BleCentralKeepAliveService.reconnectHfp(this@MainActivity)
                                    }
                                }
                            }
                            item("ble-diagnostic") {
                                val ok = stringResource(R.string.wear_perm_ok)
                                val missing = stringResource(R.string.wear_perm_missing)
                                val adaptiveLabel = stringResource(
                                    if (centralSnap.isAdaptiveActive) R.string.wear_ble_adaptive_on else R.string.wear_ble_adaptive_off
                                )
                                val latencySuffix = centralSnap.observedLatency?.let {
                                    stringResource(R.string.wear_ble_interval_latency, it)
                                }
                                val gearLine = stringResource(R.string.wear_ble_diag_gear, centralSnap.gear)
                                val intervalSuffix = centralSnap.observedIntervalMs?.let {
                                    stringResource(R.string.wear_ble_diag_interval_ms, it.toString())
                                }
                                WatchPanel {
                                    WatchHeading("BLE")
                                    centralSnap.controlsConnectedAt?.let {
                                        val time = java.text.DateFormat.getDateTimeInstance(
                                            java.text.DateFormat.SHORT, java.text.DateFormat.MEDIUM
                                        ).format(java.util.Date(it))
                                        WatchDetail(stringResource(R.string.wear_last_controls) + " · " + time)
                                    }
                                    if (centralSnap.lastLinkFailure != BleDiagnosticReason.NONE) {
                                        val cause = stringResource(WearDiagnostics.bleStrings(centralSnap.lastLinkFailure).titleRes)
                                        WatchDetail(stringResource(R.string.wear_last_disconnect) + " · " + cause +
                                            (centralSnap.lastLinkStatus?.let { " ($it)" } ?: ""))
                                    }
                                    WatchDetail(buildString {
                                        append(formatDiagnostic(WearDiagnostics.bleStrings(bleReason)))
                                        centralSnap.targetMac?.let { append("\nMAC: ").append(it) }
                                        centralSnap.errorNote?.let { append('\n').append(it) }
                                        append('\n').append(gearLine)
                                        intervalSuffix?.let { append(it) }
                                        latencySuffix?.let { append(it) }
                                        append('\n').append(adaptiveLabel)
                                    })
                                    val scan = BleCentralKeepAliveService.bluetoothScanPermission().substringAfterLast('.')
                                    WatchDetail(
                                        "WRITE_SECURE_SETTINGS: ${if (sysProxy?.hasWriteSecureSettings == true) ok else missing}\n" +
                                            "BLUETOOTH_CONNECT: ${if (hasBluetoothConnect) ok else missing}\n" +
                                            "$scan: ${if (hasBluetoothScan) ok else missing}"
                                    )
                                }
                            }
                            item("sysproxy-diagnostic") {
                                WatchPanel {
                                    WatchHeading("SysProxy")
                                    if (sysProxy == null || sysProxyReason == null) {
                                        WatchDetail(stringResource(R.string.wear_sysproxy_checking))
                                    } else {
                                        WatchDetail(formatDiagnostic(WearDiagnostics.sysProxyStrings(sysProxyReason)))
                                        val settings = stringResource(
                                            if (sysProxy.isAllApplied) R.string.wear_sysproxy_applied else R.string.wear_sysproxy_pending
                                        )
                                        val hfp = stringResource(when {
                                            !sysProxy.disableHfp && sysProxy.isHfpEnabled -> R.string.wear_sysproxy_hfp_enabled
                                            !sysProxy.disableHfp -> R.string.wear_sysproxy_hfp_enable_pending
                                            sysProxy.isHfpProfileDisabled && sysProxy.isUserHfpClientDisabled -> R.string.wear_sysproxy_hfp_disabled_opt_in
                                            else -> R.string.wear_sysproxy_hfp_disable_pending_opt_in
                                        })
                                        WatchDetail(
                                            stringResource(
                                                R.string.wear_sysproxy_summary_fmt,
                                                settings,
                                                sysProxy.runtimeType?.toString() ?: "—",
                                                sysProxy.forceBleMode?.toString() ?: "—",
                                                sysProxy.pairedDeviceOsType?.toString() ?: "—",
                                                hfp
                                            )
                                        )
                                        sysProxy.writeError?.let { WatchDetail(it) }
                                    }
                                }
                            }
                            item("sysproxy-recover") {
                                WatchListAction(stringResource(if (sysProxy?.isAllApplied == true) R.string.wear_sysproxy_check
                                    else R.string.wear_sysproxy_apply), glyph = WatchGlyph.Sync) {
                                    refreshAndApplySysProxySettings()
                                    if (sysProxyStatus?.isAllApplied == true) {
                                        BleCentralKeepAliveService.recoverSysProxy(this@MainActivity)
                                    }
                                }
                            }
                        }
                    }
                }
                if (page != "home") item("back") {
                    WatchListAction(stringResource(R.string.health_nav_back), glyph = WatchGlyph.Back) { goHome() }
                }
            }
        }
    }
}
