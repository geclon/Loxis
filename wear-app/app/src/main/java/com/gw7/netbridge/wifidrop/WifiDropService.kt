package com.gw7.netbridge.wifidrop

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.R
import com.gw7.netbridge.LinkPowerReason
import com.gw7.netbridge.diagnostics.WifiDropDiagnosticReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class LDropTransportMode { BLUETOOTH_POWER_SAVING, WIFI_FAST }

internal data class WifiDropUiState(
    val transportMode: LDropTransportMode = LDropTransportMode.BLUETOOTH_POWER_SAVING,
    val bluetoothConnected: Boolean = false,
    val mediaAccessGranted: Boolean = false,
    val running: Boolean = false,
    val connected: Boolean = false,
    val wifiAutoEnabled: Boolean = false,
    val sleptAutomatically: Boolean = false,
    val endpoints: List<WifiDropEndpoint> = emptyList(),
    val pairedDevice: String? = null,
    val watchIpAddress: String? = null,
    val watchPort: Int = 0,
    val watchPin: String? = null,
    val autoAccept: Boolean = true,
    val offers: List<WifiDropOffer> = emptyList(),
    val resumableOffers: Set<String> = emptySet(),
    val received: List<WatchPickerEntry> = emptyList(),
    val message: String? = null,
    val diagnosticReason: WifiDropDiagnosticReason = WifiDropDiagnosticReason.NONE,
    val diagnosticArg: Int? = null,
    val activeName: String? = null,
    val progress: WifiDropProgress? = null,
    val result: WifiDropResult? = null,
    val canRetry: Boolean = false,
    val busy: Boolean = false
)

@OptIn(ExperimentalCoroutinesApi::class)
class WifiDropService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val networkHelper by lazy { WifiDropNetworkHelper(this) }
    private val radioController by lazy { WifiDropRadioController(this) }
    private val client = WifiDropClient(HttpUrlConnectionTransport(networkProvider = ::requireWifiNetwork))
    private val wifiWakeClient = WifiDropClient(HttpUrlConnectionTransport(2_000, 2_000, ::requireWifiNetwork))
    private val root by lazy { File(filesDir, "loxisdrop") }
    private val sharedFilesDir by lazy { File(root, "outbox") }
    private val receivedDir by lazy { File(root, "received") }
    private val staging by lazy { File(root, "staging") }
    private val uploads by lazy { getSharedPreferences("wifi_drop_uploads", MODE_PRIVATE) }
    private val deviceName = Build.MODEL

    private data class Session(
        val baseUrl: String, val server: WifiDropServerInfo, val token: String, val client: WifiDropClient
    )
    private var mode = LDropTransportMode.BLUETOOTH_POWER_SAVING
    private var tunnel: BleDropTunnelClient? = null
    private var tunnelJob: Job? = null
    private var tunnelToken: String? = null
    private var tunnelGrant: String? = null
    private var directSession: DirectWake? = null
    private var activeWork: Job? = null
    private var wifiModeStarted = false
    private var lastBleWakeRequest: Long? = null
    private data class PeerRegistration(val session: Session, val host: String, val hasAllFilesAccess: Boolean)
    private var session: Session? = null
    private var peerRegistration: PeerRegistration? = null
    private var server: WifiWatchFileServer? = null
    private var bleWakePeer: WifiDropBleSignal.Wake? = null
    private var bleConnectionJob: Job? = null
    private val idleTimeoutMs = MutableStateFlow(MANUAL_IDLE_TIMEOUT_MS)
    private var idleTimedOut = false
    private var serverStartFailed = false
    private var retry: (() -> Unit)? = null
    private sealed interface PendingUpload {
        data class Document(val uri: Uri, val displayName: String? = null, val mimeType: String? = null) : PendingUpload
        data class LocalFile(val file: File) : PendingUpload
        data object Sample : PendingUpload
    }

    private val pendingUploads = ArrayDeque<PendingUpload>()
    private val registrationMutex = Mutex()
    private var wifiAvailableAt: Long? = null
    private var wifiAcquireJob: Job? = null
    private var modeGeneration = 0L
    private val autoAttempted = mutableSetOf<String>()
    private val lastActivity = AtomicLong()
    private val filesDirty = AtomicBoolean(true)
    private var wakeLock: PowerManager.WakeLock? = null

    private fun requireWifiNetwork(): Network =
        networkHelper.network.value ?: throw IOException("Wi-Fi is unavailable")

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val selected = transportMode(this)
        val fromBle = intent?.action == ACTION_BLE_WAKE
        val fromDirect = intent?.action == ACTION_DIRECT_BLE_TUNNEL_WAKE
        val direct = if (fromDirect) consumeDirectWake(intent?.getStringExtra(EXTRA_GRANT)) else null
        if (fromDirect && direct == null) {
            if (server == null) stopSelf()
            return START_NOT_STICKY
        }
        val fromTunnel = intent?.action == ACTION_BLE_TUNNEL_WAKE || fromDirect
        val wakeToken = direct?.wake?.token ?: intent?.getStringExtra(EXTRA_TOKEN)
        val requested = when {
            fromBle -> LDropTransportMode.WIFI_FAST
            fromTunnel -> LDropTransportMode.BLUETOOTH_POWER_SAVING
            else -> selected
        }
        if (fromBle || fromTunnel) {
            // A delayed legacy keepalive wake cannot replace an active encrypted CoC.
            if (direct == null && directSession?.routeValid() == true &&
                (tunnelJob?.isActive == true || tunnel?.isConnected == true)) return START_NOT_STICKY
            if (wakeToken.isNullOrBlank() ||
                (fromBle && (intent?.getStringExtra(EXTRA_HOST).isNullOrBlank() ||
                    (intent?.getIntExtra(EXTRA_PORT, 0) ?: 0) !in 1..65535))) {
                if (server == null) stopSelf()
                return START_NOT_STICKY
            }
            if (!acceptWake(this, requested, ui.value.busy || activeWork?.isActive == true)) {
                return START_NOT_STICKY
            }
            if (server != null && mode != requested) stopMode(releaseWifi = true)
        }
        mode = requested
        val upload = when (intent?.action) {
            ACTION_SEND_FILE -> intent.getStringExtra(EXTRA_FILE)?.let { PendingUpload.LocalFile(File(it)) }
            ACTION_SEND_SAMPLE -> PendingUpload.Sample
            ACTION_SEND_URI -> intent.data?.let {
                PendingUpload.Document(it, intent.getStringExtra(EXTRA_NAME), intent.getStringExtra(EXTRA_MIME))
            }
            else -> null
        }
        if (upload != null) {
            pendingUploads.addLast(upload)
            markActivity()
            idleTimeoutMs.value = BLE_IDLE_TIMEOUT_MS
        }
        if (mode == LDropTransportMode.BLUETOOTH_POWER_SAVING) {
            val token = if (fromTunnel) wakeToken else null
            if (fromTunnel && (token != tunnelToken || direct?.wake?.grant != tunnelGrant)) {
                markActivity()
                idleTimeoutMs.value = BLE_IDLE_TIMEOUT_MS
            }
            if (server == null) {
                startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                startBluetoothMode(token, direct)
            } else if (token != null) {
                connectTunnel(token, direct)
            } else if (upload != null) {
                if (session == null) requestBluetoothWake()
                sendPendingWatchUpload()
            }
            return START_NOT_STICKY
        }
        if (fromBle) {
            val original = checkNotNull(intent)
            val host = checkNotNull(original.getStringExtra(EXTRA_HOST))
            val port = original.getIntExtra(EXTRA_PORT, 0)
            val token = checkNotNull(original.getStringExtra(EXTRA_TOKEN))
            val wake = WifiDropBleSignal.Wake(host, port, token)
            val previousWake = bleWakePeer
            // The baseline Watch File Server generates its own token. Also recognize repeats
            // of the phone's token so a retransmitted wake leaves the running server intact.
            if (server != null && server?.watchToken != token && previousWake?.token != token) {
                stopMode(releaseWifi = false)
            }
            bleWakePeer = wake
            markActivity()
            idleTimeoutMs.value = BLE_IDLE_TIMEOUT_MS
            if (server != null) {
                if (networkHelper.network.value == null) acquireWifiForMode(modeGeneration)
                if (previousWake != wake || (peerRegistration == null && bleConnectionJob?.isActive != true)) {
                    connectBlePeer()
                }
                return START_NOT_STICKY
            }
        } else if (server != null) {
            if (upload != null) {
                if (networkHelper.network.value == null) acquireWifiForMode(modeGeneration)
                if (session == null && bleWakePeer == null) BleCentralKeepAliveService.requestPhoneWiFiDropWake()
                sendPendingWatchUpload()
            }
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        startWifiMode()
        return START_NOT_STICKY
    }

    private fun createFileServer(): WifiWatchFileServer {
        val contacts = com.gw7.netbridge.contacts.ContactSyncApplier(this)
        val reminders = com.gw7.netbridge.reminders.ReminderSyncApplier(
            com.gw7.netbridge.reminders.SyncedRemindersStore.get(this)
        )
        return WifiWatchFileServer(this, deviceName, receivedDir, File(root, "watchfs-staging"),
            File(cacheDir, "loxisdrop-thumbs"), onFilesChanged = { filesDirty.set(true) },
            onActivity = ::markActivity, onContactsDelta = contacts::applyBatchJson,
            onContactsStatus = contacts::statusJson, onRemindersDelta = reminders::applyBatchJson,
            onRemindersStatus = reminders::statusJson)
    }

    private fun startWifiMode() {
        val generation = modeGeneration
        val fileServer = createFileServer()
        val port = try {
            fileServer.start()
        } catch (_: IOException) {
            runCatching { fileServer.close() }
            serverStartFailed = true
            updateUi {
                copy(
                    message = getString(R.string.wifi_drop_server_failed),
                    diagnosticReason = WifiDropDiagnosticReason.SERVER_START_FAILED,
                    diagnosticArg = null
                )
            }
            stopSelf()
            return
        }
        server = fileServer
        wifiModeStarted = true
        active = this
        markActivity()
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "NetBridge:WifiDrop"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        updateUi {
            WifiDropUiState(
                running = true, watchPort = port, watchPin = fileServer.watchPin,
                autoAccept = autoAccept, received = received,
                transportMode = mode, mediaAccessGranted = hasMediaAccess(this@WifiDropService),
                wifiAutoEnabled = wifiAutoEnabled
            )
        }
        networkHelper.start()
        acquireWifiForMode(generation)
        if (bleWakePeer == null) BleCentralKeepAliveService.requestPhoneWiFiDropWake()
        scope.launch {
            networkHelper.network.collect { network ->
                wifiAvailableAt = network?.let { SystemClock.elapsedRealtime() }
                peerRegistration = null
                autoAttempted.clear()
                updateUi {
                    copy(
                        connected = network != null,
                        diagnosticReason = if (network != null && diagnosticReason == WifiDropDiagnosticReason.NO_WIFI) {
                            WifiDropDiagnosticReason.NONE
                        } else {
                            diagnosticReason
                        }
                    )
                }
                connectBlePeer()
            }
        }
        scope.launch {
            networkHelper.endpoints.collect { endpoints -> updateUi { copy(endpoints = endpoints) } }
        }
        scope.launch {
            networkHelper.watchIpAddress.collect { ip ->
                updateUi { copy(watchIpAddress = ip) }
                if (ip != null) {
                    networkHelper.registerWatchService(port, deviceName)
                    if (bleWakePeer != null && peerRegistration?.host != ip) {
                        val paired = session
                        if (peerRegistration == null || paired == null) {
                            connectBlePeer()
                        } else {
                            launch { registerPeer(paired, wifiWakeClient) }
                        }
                    }
                }
            }
        }
        watchIdleTimeout()
        scope.launch {
            while (isActive) {
                if (filesDirty.getAndSet(false)) refreshFiles()
                if (networkHelper.network.value != null) {
                    if (networkHelper.watchIpAddress.value != null) networkHelper.registerWatchService(port, deviceName)
                    sendPendingWatchUpload()
                    if (bleConnectionJob?.isActive != true) {
                        val paired = session
                        if (paired != null && !ui.value.busy) {
                            registerPeer(paired)
                            if (session == paired && !ui.value.busy) pollOffers(paired)
                        }
                    }
                }
                delay(2_000)
            }
        }
    }

    private fun watchIdleTimeout() {
        scope.launch {
            idleTimeoutMs.collectLatest { timeoutMs ->
                while (true) {
                    val remaining = timeoutMs - (SystemClock.elapsedRealtime() - lastActivity.get())
                    if (remaining <= 0) {
                        idleTimedOut = true
                        stopSelf()
                        break
                    }
                    delay(remaining)
                }
            }
        }
    }

    private fun startBluetoothMode(token: String? = null, direct: DirectWake? = null) {
        server = createFileServer()
        active = this
        markActivity()
        updateUi {
            WifiDropUiState(running = true, autoAccept = autoAccept, received = received,
                transportMode = mode, mediaAccessGranted = hasMediaAccess(this@WifiDropService))
        }
        if (token != null) connectTunnel(token, direct) else requestBluetoothWake()
        watchIdleTimeout()
        scope.launch {
            while (isActive) {
                if (filesDirty.getAndSet(false)) refreshFiles()
                if (directSession?.routeValid() == false) {
                    tunnel?.close()
                    tunnelJob?.cancel()
                    activeWork?.cancel()
                    directSession = null
                    tunnelGrant = null
                    forgetPeer()
                }
                if (tunnelJob?.isActive != true && tunnel?.isConnected != true) {
                    if (session != null) forgetPeer()
                    updateUi { copy(bluetoothConnected = false) }
                    requestBluetoothWake()
                }
                sendPendingWatchUpload()
                session?.takeUnless { ui.value.busy }?.let { pollOffers(it) }
                delay(2_000)
            }
        }
    }

    private fun requestBluetoothWake() {
        val now = SystemClock.elapsedRealtime()
        if (lastBleWakeRequest?.let { now - it < 5_000 } == true) return
        lastBleWakeRequest = now
        BleCentralKeepAliveService.requestPhoneBleDropWake()
    }

    @SuppressLint("MissingPermission")
    private fun connectTunnel(token: String, direct: DirectWake? = null) {
        val fileServer = server ?: return
        if (direct != null && !direct.valid()) return
        if (tunnelToken == token && tunnelGrant == direct?.wake?.grant &&
            (tunnelJob?.isActive == true || tunnel?.isConnected == true)) return
        tunnelJob?.cancel()
        activeWork?.cancel()
        tunnel?.close()
        forgetPeer()
        tunnelToken = token
        tunnelGrant = direct?.wake?.grant
        directSession = direct
        updateUi { copy(bluetoothConnected = false) }
        val connection = BleDropTunnelClient(
            getSystemService(ConnectivityManager::class.java), token, deviceName,
            Environment.isExternalStorageManager(), hasMediaAccess(this),
            inProcessRequestHandler = { req ->
                fileServer.handleInProcessRequest(req.method, req.url, req.headers, req.body ?: ByteArray(0),
                    chunkSizeOverride = BLE_DROP_CHUNK_SIZE, extraValidToken = token)
            },
            onActivity = ::markActivity,
            onBleTransferActive = { BleCentralKeepAliveService.notifyActivity(LinkPowerReason.USER_ACTION) },
            directSocketFactory = direct?.let { request ->
                { request.device.createL2capChannel(request.wake.psm) }
            },
            directGrant = direct?.wake?.grant
        )
        tunnel = connection
        tunnelJob = scope.launch {
            try {
                if (direct != null && !direct.valid()) throw IOException("Direct Bluetooth grant expired")
                val baseUrl = "http://$BLE_DROP_LOOPBACK_HOST:$BLE_DROP_LOOPBACK_PORT"
                val tunnelClient = WifiDropClient(connection, maxChunkSize = BLE_DROP_CHUNK_SIZE)
                val peerName = runInterruptible(Dispatchers.IO, connection::connect) ?: "iPhone"
                if (direct != null && !direct.valid()) throw IOException("Direct Bluetooth peer changed")
                val info = WifiDropServerInfo(PROTOCOL_VERSION, peerName, BLE_DROP_CHUNK_SIZE, false)
                session = Session(baseUrl, info, token, tunnelClient)
                updateUi {
                    copy(bluetoothConnected = true, pairedDevice = info.deviceName,
                        diagnosticReason = WifiDropDiagnosticReason.NONE, message = null)
                }
                sendPendingWatchUpload()
            } catch (cancelled: CancellationException) {
                connection.close()
                throw cancelled
            } catch (failure: Exception) {
                connection.close()
                Log.w("WifiDropService", "Could not connect the L Drop Bluetooth tunnel", failure)
                if (tunnel === connection) {
                    val reason = if (failure is BleSysProxyUnavailableException) {
                        WifiDropDiagnosticReason.BLE_SYSPROXY_UNAVAILABLE
                    } else WifiDropDiagnosticReason.TRANSFER_FAILED
                    updateUi { copy(bluetoothConnected = false, diagnosticReason = reason) }
                }
            }
        }
    }

    internal fun setTransportMode(newMode: LDropTransportMode) {
        if (mode == newMode) return
        saveTransportMode(this, newMode)
        stopMode(releaseWifi = true)
        mode = newMode
        idleTimeoutMs.value = MANUAL_IDLE_TIMEOUT_MS
        if (newMode == LDropTransportMode.WIFI_FAST) startWifiMode() else startBluetoothMode()
    }

    internal fun cancelActiveTransfer() {
        val work = activeWork?.takeIf { it.isActive } ?: return
        updateUi { copy(message = getString(R.string.l_drop_cancelled)) }
        work.cancel()
    }

    internal fun refreshStoragePermissions() {
        filesDirty.set(true)
        updateUi { copy(mediaAccessGranted = hasMediaAccess(this@WifiDropService)) }
    }

    private fun acquireWifiForMode(generation: Long) {
        if (wifiAcquireJob?.isActive == true || ui.value.wifiAutoEnabled) return
        wifiAcquireJob = scope.launch(Dispatchers.IO) {
            val toggled = radioController.acquireWifiForDrop { isActive }
            withContext(Dispatchers.Main.immediate) {
                if (modeGeneration == generation && active === this@WifiDropService) {
                    updateUi { copy(wifiAutoEnabled = toggled) }
                }
            }
        }
    }

    private fun stopMode(releaseWifi: Boolean) {
        modeGeneration++
        scope.coroutineContext.cancelChildren()
        wifiAcquireJob = null
        runCatching { server?.close() }
        server = null
        tunnel?.close()
        tunnel = null
        tunnelJob = null
        tunnelToken = null
        tunnelGrant = null
        directSession = null
        activeWork = null
        lastBleWakeRequest = null
        if (wifiModeStarted) networkHelper.stop()
        wifiModeStarted = false
        if (releaseWifi && wakeLock != null) {
            radioController.releaseWifiForDrop()
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        }
        wifiAvailableAt = null
        bleConnectionJob = null
        bleWakePeer = null
        session = null
        peerRegistration = null
        retry = null
        autoAttempted.clear()
        filesDirty.set(true)
    }

    override fun onDestroy() {
        stopMode(releaseWifi = true)
        scope.cancel()
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        if (active === this) active = null
        updateUi {
            WifiDropUiState(
                sleptAutomatically = idleTimedOut, received = received, transportMode = mode,
                mediaAccessGranted = mediaAccessGranted,
                message = if (serverStartFailed) message else null,
                diagnosticReason = if (serverStartFailed) diagnosticReason else WifiDropDiagnosticReason.NONE,
                diagnosticArg = if (serverStartFailed) diagnosticArg else null
            )
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } finally {
            super.onDestroy()
        }
    }

    private fun connectBlePeer() {
        bleConnectionJob?.cancel()
        val wake = bleWakePeer ?: return
        val baseUrl = "http://${wake.host}:${wake.port}"
        session?.let {
            if (it.baseUrl != baseUrl || it.token != wake.token) forgetPeer()
        }
        if (networkHelper.network.value == null) return

        bleConnectionJob = scope.launch {
            withTimeoutOrNull(20_000L) {
                while (isActive) {
                    val paired = session ?: try {
                        val info = withContext(Dispatchers.IO) { wifiWakeClient.fetchInfo(baseUrl, wake.token) }
                        Session(baseUrl, info, wake.token, client).also {
                            session = it
                            updateUi {
                            copy(
                                pairedDevice = info.deviceName,
                                message = null,
                                diagnosticReason = WifiDropDiagnosticReason.NONE,
                                diagnosticArg = null
                            )
                        }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (paired != null) {
                        registerPeer(paired, wifiWakeClient)
                        if (session !== paired || peerRegistration != null) break
                    }
                    delay(1_000L)
                }
            }
        }
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.wifi_drop_title),
            NotificationManager.IMPORTANCE_LOW))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val show = PendingIntent.getActivity(this, 0, Intent(this, WifiDropActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 0, Intent(this, WifiDropService::class.java).setAction(ACTION_STOP), flags)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.wifi_drop_title))
            .setContentText(getString(R.string.wifi_drop_running)).setContentIntent(show).setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.wifi_drop_stop), stop).build()).build()
    }

    private fun markActivity() {
        lastActivity.updateAndGet { previous -> maxOf(previous, SystemClock.elapsedRealtime()) }
    }

    private inline fun updateUi(update: WifiDropUiState.() -> WifiDropUiState) {
        state.value = state.value.update()
    }

    internal fun toggleAutoAccept() {
        markActivity()
        autoAttempted.clear()
        updateUi { copy(autoAccept = !autoAccept) }
    }

    internal fun retryTransfer() {
        retry?.invoke()
    }

    internal fun sendSample() = send(File(sharedFilesDir, "loxis-test-1mb.bin"), sample = true)

    internal fun sendPickedSource(source: PickedWatchSource) {
        when (source) {
            is PickedWatchSource.LocalFile -> pendingUploads.addLast(PendingUpload.LocalFile(source.file))
            is PickedWatchSource.ContentUri ->
                pendingUploads.addLast(PendingUpload.Document(source.uri, source.displayName, source.mimeType))
        }
        requestPendingUpload()
    }

    internal fun sendDocument(uri: Uri, displayName: String? = null, mimeType: String? = null) {
        pendingUploads.addLast(PendingUpload.Document(uri, displayName, mimeType))
        requestPendingUpload()
    }

    private fun requestPendingUpload() {
        markActivity()
        if (session == null) {
            if (mode == LDropTransportMode.BLUETOOTH_POWER_SAVING) requestBluetoothWake()
            else BleCentralKeepAliveService.requestPhoneWiFiDropWake()
        }
        sendPendingWatchUpload()
    }

    private fun sendPendingWatchUpload() {
        if (!ui.value.running || (!ui.value.connected && !ui.value.bluetoothConnected) || ui.value.busy) return
        val paired = session ?: return
        when (val pending = pendingUploads.removeFirstOrNull()) {
            is PendingUpload.LocalFile -> send(pending.file)
            PendingUpload.Sample -> sendSample()
            is PendingUpload.Document -> sendContent(paired, pending)
            null -> Unit
        }
    }

    private fun forgetPeer() {
        session = null
        peerRegistration = null
        autoAttempted.clear()
        retry = null
        updateUi { copy(pairedDevice = null, offers = emptyList(), resumableOffers = emptySet(), canRetry = false) }
    }

    private suspend fun registerPeer(paired: Session, registrationClient: WifiDropClient = client) {
        registrationMutex.withLock {
            val fileServer = server ?: return
            val network = networkHelper.network.value ?: return
            if (session !== paired) return
            val availableAt = wifiAvailableAt ?: return
            val waitingForIpElapsedMs = SystemClock.elapsedRealtime() - availableAt
            val host = networkHelper.watchIpAddress.value
            if (host.isNullOrBlank() && waitingForIpElapsedMs < IPV4_WAIT_MS) return
            val registration = PeerRegistration(paired, host.orEmpty(), Environment.isExternalStorageManager())
            if (peerRegistration == registration) return

            val port = ui.value.watchPort
            try {
                withContext(Dispatchers.IO) {
                    registrationClient.registerWatchPeer(paired.baseUrl, paired.token, deviceName, registration.host,
                        port, fileServer.watchToken, registration.hasAllFilesAccess)
                }
                if (session === paired && networkHelper.network.value == network) peerRegistration = registration
            } catch (failure: WifiDropHttpException) {
                if (session !== paired || networkHelper.network.value != network) return
                when (failure.statusCode) {
                    401 -> {
                        forgetPeer()
                        updateUi {
                            copy(
                                message = getString(R.string.wifi_drop_pair_again),
                                diagnosticReason = WifiDropDiagnosticReason.PAIR_AGAIN,
                                diagnosticArg = null
                            )
                        }
                    }
                    404, 405, 501 -> peerRegistration = registration
                }
            } catch (_: IOException) {
                // Retry on the next poll without dropping the paired session.
            }
        }
    }

    private suspend fun pollOffers(paired: Session) {
        try {
            val (incoming, partial) = withContext(Dispatchers.IO) {
                val visible = runInterruptible { paired.client.fetchOffers(paired.baseUrl, paired.token) }.filter {
                    it.direction == "phone_to_watch" && it.status in setOf("pending_approval", "accepted", "transferring")
                }
                visible to visible.mapNotNull { offer ->
                    val hasPart = runCatching {
                        WifiDropFileSanitizer.partFile(staging, offer.transferId).isFile
                    }.getOrDefault(false)
                    offer.transferId.takeIf { hasPart }
                }.toSet()
            }
            if (session == paired && !ui.value.busy) {
                updateUi { copy(offers = incoming, resumableOffers = partial) }
                autoAttempted.retainAll(incoming.map { it.transferId }.toSet())
                if (ui.value.autoAccept) {
                    incoming.firstOrNull { autoAttempted.add(it.transferId) }?.let(::download)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            if (failure is WifiDropHttpException && failure.statusCode == 401 && session == paired && !ui.value.busy) {
                if (mode == LDropTransportMode.BLUETOOTH_POWER_SAVING) tunnel?.close()
                forgetPeer()
                updateUi {
                    copy(
                        message = getString(R.string.wifi_drop_pair_again),
                        diagnosticReason = WifiDropDiagnosticReason.PAIR_AGAIN,
                        diagnosticArg = null
                    )
                }
            }
        } catch (_: Exception) {
            // A malformed or unavailable offer list is retried at the next poll.
        }
    }

    private suspend fun refreshFiles() {
        val incoming = withContext(io) { listReceivedFiles(this@WifiDropService) }
        updateUi { copy(received = incoming) }
    }

    internal fun pair(endpoints: List<WifiDropEndpoint>, pin: String? = null) {
        if (mode != LDropTransportMode.WIFI_FAST) return
        runWork {
            bleWakePeer = null
            bleConnectionJob?.cancel()
            forgetPeer()
            updateUi {
                copy(
                    message = getString(R.string.wifi_drop_pairing),
                    diagnosticReason = WifiDropDiagnosticReason.NONE,
                    diagnosticArg = null
                )
            }
            val (endpoint, server) = withContext(io) {
                var lastFailure: Exception? = null
                for (candidate in endpoints) {
                    currentCoroutineContext().ensureActive()
                    try {
                        return@withContext candidate to client.fetchInfo(candidate.baseUrl)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        lastFailure = failure
                    }
                }
                throw lastFailure ?: IOException("No Wi-Fi Drop endpoint")
            }
            var pairing = withContext(io) { client.requestPairing(endpoint.baseUrl, deviceName, pin) }
            if (pairing.status == "pending") {
                updateUi { copy(message = getString(R.string.wifi_drop_approve_phone)) }
                val pairId = pairing.pairId ?: throw IOException("Missing pairing ID")
                pairing = withTimeoutOrNull(120_000) {
                    while (pairing.status == "pending") {
                        delay(1_000)
                        pairing = withContext(io) { client.pollPairing(endpoint.baseUrl, pairId) }
                    }
                    pairing
                } ?: throw IOException("Pairing request timed out")
            }
            if (bleWakePeer != null) return@runWork
            val token = pairing.token
            if (pairing.status == "approved" && !token.isNullOrBlank()) {
                val paired = Session(endpoint.baseUrl, server, token, client)
                session = paired
                autoAttempted.clear()
                peerRegistration = null
                updateUi {
                    copy(
                        pairedDevice = server.deviceName,
                        message = null,
                        diagnosticReason = WifiDropDiagnosticReason.NONE,
                        diagnosticArg = null
                    )
                }
                registerPeer(paired)
            } else {
                val (reason, arg, notice) = when (pairing.error) {
                    "invalid_pin" -> {
                        val remaining = pairing.remainingAttempts ?: 0
                        Triple(
                            WifiDropDiagnosticReason.WRONG_PIN,
                            remaining,
                            getString(R.string.wifi_drop_wrong_pin, remaining)
                        )
                    }
                    "too_many_attempts" -> Triple(
                        WifiDropDiagnosticReason.PIN_LOCKED,
                        null,
                        getString(R.string.wifi_drop_pin_locked)
                    )
                    else -> Triple(
                        WifiDropDiagnosticReason.PAIR_FAILED,
                        null,
                        getString(R.string.wifi_drop_pair_failed)
                    )
                }
                updateUi { copy(message = notice, diagnosticReason = reason, diagnosticArg = arg) }
            }
        }
    }

    internal fun download(offer: WifiDropOffer) {
        val paired = session ?: return
        val name = WifiDropFileSanitizer.sanitizeFileName(offer.fileName)
        runWork(name, { download(offer) }) {
            val callback = progressCallback()
            val (completed, export) = withContext(io) {
                val transfer = paired.client.downloadFileResumable(
                    paired.baseUrl, paired.token, offer.transferId, staging, receivedDir, callback
                )
                val exported = transfer.savedFile?.let {
                    runInterruptible { MediaStoreExporter.exportAndPrunePrivateCopy(this@WifiDropService, it, offer.mimeType) }
                }
                transfer to exported
            }
            updateUi { copy(offers = offers.filterNot { it.transferId == offer.transferId }) }
            finishTransfer(if (export is MediaStoreExportResult.Success) completed.copy(savedFile = null) else completed)
            if (export is MediaStoreExportResult.Failure) {
                Log.w("WifiDropService", "Received file was kept in private storage after MediaStore export failed")
                updateUi { copy(diagnosticReason = WifiDropDiagnosticReason.MEDIA_EXPORT_FAILED) }
            }
        }
    }

    internal fun decline(offer: WifiDropOffer) {
        val paired = session ?: return
        runWork {
            runInterruptible(io) { paired.client.declineOffer(paired.baseUrl, paired.token, offer.transferId) }
            updateUi { copy(offers = offers.filterNot { it.transferId == offer.transferId }) }
        }
    }

    internal fun send(file: File, mimeType: String = wifiDropMimeType(file, this), sample: Boolean = false) {
        val paired = session ?: return
        runWork(file.name, { send(file, mimeType, sample) }) {
            if (sample) withContext(io) { createSampleTestFile(sharedFilesDir) }
            upload(paired, file, mimeType)
        }
    }

    private suspend fun upload(paired: Session, file: File, mimeType: String) {
        val callback = progressCallback()
        val completed = withContext(io) {
            val key = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
            withUploadId(paired, key) { id ->
                paired.client.uploadFileResumable(paired.baseUrl, paired.token, file, mimeType, deviceName, id,
                    paired.server.chunkSize, onProgress = callback)
            }
        }
        finishTransfer(completed)
    }

    private suspend fun withUploadId(
        paired: Session, sourceKey: String, send: suspend (String) -> WifiDropResult
    ): WifiDropResult {
        val key = "${paired.baseUrl}|$sourceKey"
        val id = uploads.getString(key, null) ?: UUID.randomUUID().toString().also {
            uploads.edit().putString(key, it).apply()
        }
        return try {
            send(id).also { uploads.edit().remove(key).apply() }
        } catch (terminal: WifiDropUploadRejectedException) {
            uploads.edit().remove(key).apply()
            throw terminal
        }
    }

    private fun sendContent(paired: Session, document: PendingUpload.Document) {
        runWork(document.displayName ?: getString(R.string.wifi_drop_picker), {
            session?.let { sendContent(it, document) }
        }) {
            val name = withContext(io) {
                WifiDropFileSanitizer.sanitizeFileName(document.displayName ?: contentResolver.query(
                    document.uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                )?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "file.bin")
            }
            updateUi { copy(activeName = name) }
            val callback = progressCallback()
            val completed = withContext(io) {
                val mime = MediaStoreExporter.resolveEffectiveMimeType(name,
                    document.mimeType ?: contentResolver.getType(document.uri))
                fun openSource(): ParcelFileDescriptor.AutoCloseInputStream {
                    val descriptor = contentResolver.openFileDescriptor(document.uri, "r")
                        ?: throw IOException("Could not open the selected document")
                    return ParcelFileDescriptor.AutoCloseInputStream(descriptor)
                }
                val context = currentCoroutineContext()
                val (size, hash) = runInterruptible {
                    openSource().use { input ->
                        val length = input.channel.size()
                        if (length !in 0..MAX_FILE_SIZE) throw FileTooLargeException()
                        val digest = WifiDropCrypto.sha256Hex(input, context::ensureActive)
                        if (input.channel.position() != length) throw IOException("Selected document size changed")
                        length to digest
                    }
                }
                withUploadId(paired, "${document.uri}|$hash") { id ->
                    paired.client.uploadSeekableResumable(paired.baseUrl, paired.token, name, size, hash, mime,
                        deviceName, id, paired.server.chunkSize, callback, ::openSource)
                }
            }
            finishTransfer(completed)
        }
    }

    private fun progressCallback(): (WifiDropProgress) -> Unit {
        return { progress ->
            markActivity()
            scope.launch { if (ui.value.busy) updateUi { copy(progress = progress) } }
        }
    }

    private suspend fun finishTransfer(completed: WifiDropResult) {
        retry = null
        updateUi {
            copy(result = completed, progress = WifiDropProgress(completed.totalSize, completed.totalSize, 0.0),
                canRetry = false)
        }
        refreshFiles()
    }

    private fun runWork(name: String? = null, retryAction: (() -> Unit)? = null, work: suspend () -> Unit) {
        if (!ui.value.running || ui.value.busy) return
        val initialSession = session
        val generation = modeGeneration
        markActivity()
        retry = retryAction
        updateUi {
            copy(
                busy = true,
                activeName = name,
                progress = null,
                result = null,
                canRetry = retryAction != null,
                message = null,
                diagnosticReason = WifiDropDiagnosticReason.NONE,
                diagnosticArg = null
            )
        }
        activeWork = scope.launch {
            try {
                work()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                val (reason, notice) = when {
                    failure is WifiDropUploadRejectedException -> when (failure.status) {
                        "declined" -> WifiDropDiagnosticReason.UPLOAD_DECLINED to getString(R.string.wifi_drop_upload_declined)
                        "cancelled" -> WifiDropDiagnosticReason.UPLOAD_CANCELLED to getString(R.string.wifi_drop_upload_cancelled)
                        else -> WifiDropDiagnosticReason.TRANSFER_FAILED to getString(R.string.wifi_drop_failed)
                    }
                    failure is WifiDropHttpException && failure.statusCode == 401 -> {
                        if (session !== initialSession) return@launch
                        if (mode == LDropTransportMode.BLUETOOTH_POWER_SAVING) tunnel?.close()
                        forgetPeer()
                        WifiDropDiagnosticReason.PAIR_AGAIN to getString(R.string.wifi_drop_pair_again)
                    }
                    mode == LDropTransportMode.WIFI_FAST && networkHelper.network.value == null ->
                        WifiDropDiagnosticReason.NO_WIFI to getString(R.string.wifi_drop_disconnected)
                    failure is FileTooLargeException ->
                        WifiDropDiagnosticReason.FILE_TOO_LARGE to getString(R.string.wifi_drop_file_too_large)
                    else -> WifiDropDiagnosticReason.TRANSFER_FAILED to getString(R.string.wifi_drop_failed)
                }
                updateUi { copy(message = notice, diagnosticReason = reason, diagnosticArg = null) }
            } finally {
                if (modeGeneration == generation && active === this@WifiDropService) {
                    markActivity()
                    filesDirty.set(true)
                    updateUi { copy(busy = false) }
                }
            }
        }
    }

    private class FileTooLargeException : IOException("File exceeds the L Drop size limit")

    private data class DirectWake(
        val device: BluetoothDevice, val wake: WifiDropBleSignal.DirectBleWake,
        val expiry: Long, val isCurrent: () -> Boolean
    ) {
        @SuppressLint("MissingPermission")
        fun routeValid(): Boolean = isCurrent() &&
            runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        fun valid(): Boolean = SystemClock.elapsedRealtime() < expiry && routeValid()
    }

    companion object {
        private const val ACTION_DIRECT_BLE_TUNNEL_WAKE = "com.gw7.netbridge.wifidrop.DIRECT_BLE_TUNNEL_WAKE"
        private const val EXTRA_GRANT = "direct_grant"
        const val ACTION_BLE_TUNNEL_WAKE = "com.gw7.netbridge.wifidrop.BLE_TUNNEL_WAKE"
        const val ACTION_BLE_WAKE = "com.gw7.netbridge.wifidrop.BLE_WAKE"
        const val BLE_IDLE_TIMEOUT_MS = 45_000L
        const val MANUAL_IDLE_TIMEOUT_MS = 900_000L
        private const val PREFS = "l_drop_prefs"
        private const val MODE_KEY = "transport_mode"
        private const val EXTRA_NAME = "display_name"
        private const val EXTRA_MIME = "mime_type"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_TOKEN = "token"
        private const val ACTION_STOP = "com.gw7.netbridge.wifidrop.STOP"
        private const val ACTION_SEND_FILE = "com.gw7.netbridge.wifidrop.SEND_FILE"
        private const val ACTION_SEND_SAMPLE = "com.gw7.netbridge.wifidrop.SEND_SAMPLE"
        private const val ACTION_SEND_URI = "com.gw7.netbridge.wifidrop.SEND_URI"
        private const val EXTRA_FILE = "file"
        private const val IPV4_WAIT_MS = 2_000L
        private const val CHANNEL = "wifi-drop"
        private const val NOTIFICATION_ID = 8098
        private val io = Dispatchers.IO.limitedParallelism(1)
        private val state = MutableStateFlow(WifiDropUiState())
        internal val ui = state.asStateFlow()
        @Volatile internal var active: WifiDropService? = null
            private set

        fun transportMode(context: Context): LDropTransportMode {
            val value = context.getSharedPreferences(PREFS, MODE_PRIVATE).getString(MODE_KEY, null)
            return LDropTransportMode.entries.firstOrNull { it.name == value } ?: LDropTransportMode.BLUETOOTH_POWER_SAVING
        }

        fun saveTransportMode(context: Context, mode: LDropTransportMode) {
            context.getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(MODE_KEY, mode.name).apply()
            state.value = state.value.copy(transportMode = mode)
        }

        internal fun acceptWake(context: Context, requested: LDropTransportMode, busy: Boolean): Boolean {
            if (busy) return false
            if (transportMode(context) != requested) saveTransportMode(context, requested)
            return true
        }

        // These live only on this process's main looper. A restarted
        // service cannot recreate a valid grant from stale Intent extras.
        private var pendingDirectWake: DirectWake? = null

        private fun consumeDirectWake(grant: String?): DirectWake? {
            val pending = pendingDirectWake ?: return null
            if (grant != pending.wake.grant) return null
            pendingDirectWake = null
            return pending.takeIf { it.valid() }
        }

        internal fun startFromDirectBleTunnelWake(
            context: Context, device: BluetoothDevice, wake: WifiDropBleSignal.DirectBleWake, isCurrent: () -> Boolean
        ) {
            val pending = DirectWake(device, wake, SystemClock.elapsedRealtime() + 20_000, isCurrent)
            if (!pending.valid()) return
            pendingDirectWake = pending
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (pendingDirectWake === pending) pendingDirectWake = null
            }, 20_000)
            val intent = Intent(context, WifiDropService::class.java).setAction(ACTION_DIRECT_BLE_TUNNEL_WAKE)
                .putExtra(EXTRA_GRANT, wake.grant)
            try {
                context.startForegroundService(intent)
            } catch (failure: IllegalStateException) {
                if (pendingDirectWake === pending) pendingDirectWake = null
                Log.w("WifiDropService", "Cannot start direct Bluetooth L Drop", failure)
            } catch (failure: SecurityException) {
                if (pendingDirectWake === pending) pendingDirectWake = null
                Log.w("WifiDropService", "Direct Bluetooth L Drop permission denied", failure)
            }
        }

        fun startFromBleTunnelWake(context: Context, token: String) {
            val intent = Intent(context, WifiDropService::class.java).setAction(ACTION_BLE_TUNNEL_WAKE)
                .putExtra(EXTRA_TOKEN, token)
            try {
                context.startForegroundService(intent)
            } catch (failure: IllegalStateException) {
                Log.w("WifiDropService", "Cannot start L Drop from Bluetooth tunnel wake", failure)
            } catch (failure: SecurityException) {
                Log.w("WifiDropService", "L Drop foreground service permission denied", failure)
            }
        }

        fun startFromBleWake(context: Context, host: String, port: Int, token: String) {
            val intent = Intent(context, WifiDropService::class.java).setAction(ACTION_BLE_WAKE)
                .putExtra(EXTRA_HOST, host).putExtra(EXTRA_PORT, port).putExtra(EXTRA_TOKEN, token)
            try {
                context.startForegroundService(intent)
            } catch (_: IllegalStateException) {
                Log.w("WifiDropService", "Cannot start Wi-Fi Drop from BLE")
            } catch (_: SecurityException) {
                Log.w("WifiDropService", "Wi-Fi Drop foreground service permission denied")
            }
        }

        fun sendFileToPhone(context: Context, file: File) {
            context.startForegroundService(Intent(context, WifiDropService::class.java)
                .setAction(ACTION_SEND_FILE).putExtra(EXTRA_FILE, file.absolutePath))
        }

        fun sendSampleToPhone(context: Context) {
            context.startForegroundService(Intent(context, WifiDropService::class.java).setAction(ACTION_SEND_SAMPLE))
        }

        fun sendDocumentToPhone(context: Context, uri: Uri, displayName: String? = null, mimeType: String? = null) {
            context.startForegroundService(Intent(context, WifiDropService::class.java)
                .setAction(ACTION_SEND_URI).setData(uri).putExtra(EXTRA_NAME, displayName).putExtra(EXTRA_MIME, mimeType)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }

        fun stopFromBle(context: Context) {
            context.stopService(Intent(context, WifiDropService::class.java))
        }
    }
}
