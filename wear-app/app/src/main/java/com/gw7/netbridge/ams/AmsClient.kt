package com.gw7.netbridge.ams

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.gw7.netbridge.ancs.AncsAppIconStore
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.diagnostics.DiagnosticSection
import com.gw7.netbridge.diagnostics.WearDiagnosticLog
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.FeatureGattRetries
import com.gw7.netbridge.LinkPowerReason
import com.gw7.netbridge.diagnostics.AmsDiagnosticReason
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AmsState(val label: String) {
    DISABLED("Disabled"),
    IDLE("Waiting for link"),
    CONNECTING("Connecting"),
    SUBSCRIBED("Subscribed"),
    UNAVAILABLE("Unavailable"),
    ERROR("Error")
}

data class AmsTrackState(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L,
    val playbackState: AmsPlaybackState = AmsPlaybackState.PAUSED,
    val playbackRate: Float = 0f,
    val elapsedMs: Long = 0L,
    val playbackInfoUpdatedAtRealtimeMs: Long = 0L,
    val supportedCommands: Set<Int> = emptySet(),
    val playerName: String = "",
    val volumeFraction: Float? = null,
    val queueIndex: Int = -1,
    val queueCount: Int = 0,
    val shuffleMode: AmsShuffleMode = AmsShuffleMode.OFF,
    val repeatMode: AmsRepeatMode = AmsRepeatMode.OFF,
    val liked: Boolean = false
) {
    val isPlaying: Boolean
        get() = playbackState == AmsPlaybackState.PLAYING

    val hasTrack: Boolean
        get() = title.isNotEmpty() || artist.isNotEmpty() || album.isNotEmpty()
}

@SuppressLint("MissingPermission")
class AmsClient private constructor(private val context: Context) {
    data class DebugQueueEntry(val id: Long, val title: String, val subtitle: String, val album: String)

    private data class DebugPlayback(
        val track: AmsTrackState,
        val preferCustomSlots: Boolean,
        val queue: List<DebugQueueEntry>?,
        val fetchCoverArt: Boolean,
        val localMode: Boolean
    )

    private enum class Phase {
        CONNECTING,
        NEGOTIATING_MTU,
        DISCOVERING,
        WAITING_FOR_SERVICE,
        REMOTE_COMMAND_CCCD,
        ENTITY_UPDATE_CCCD,
        SUBSCRIBE_PLAYER,
        SUBSCRIBE_QUEUE,
        SUBSCRIBE_TRACK,
        READY
    }

    private sealed interface GattOp {
        data class RemoteCommand(val commandId: Int, val remaining: Int) : GattOp
        data class FetchEntityAttribute(
            val entityId: Int, val attributeId: Int, val startupTitle: Boolean = false,
            val healthCheck: Boolean = false
        ) : GattOp {
            val isUrgent: Boolean
                get() = (entityId == AmsEntityId.TRACK && attributeId == AmsTrackAttributeId.TITLE) ||
                    (entityId == AmsEntityId.PLAYER &&
                        (attributeId == AmsPlayerAttributeId.NAME || attributeId == AmsPlayerAttributeId.VOLUME))
        }
    }

    private class OpFlight(val op: GattOp) {
        var waitingForRead = false
        var obsolete = false
    }

    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val retries = FeatureGattRetries(handler, lock, TAG) { close(AmsState.ERROR) }
    private val mediaSessionBridge = AmsMediaSessionBridge(
        context, client = this, appIconStore = AncsAppIconStore.get(context.applicationContext),
        onCommand = ::dispatchMediaCommand
    )
    private var debugPlayback: DebugPlayback? = null
    private val pendingOps = ArrayDeque<GattOp>()

    private val _state = MutableStateFlow(inactiveState())
    val state: StateFlow<AmsState> = _state.asStateFlow()
    private val _diagnosticReason = MutableStateFlow(
        if (isEnabled(context)) AmsDiagnosticReason.WAITING_FOR_BLE else AmsDiagnosticReason.DISABLED
    )
    val diagnosticReason: StateFlow<AmsDiagnosticReason> = _diagnosticReason.asStateFlow()

    private val _trackState = MutableStateFlow(AmsTrackState())
    val trackState: StateFlow<AmsTrackState> = _trackState.asStateFlow()

    private var linkDevice: BluetoothDevice? = null
    private var subscribedOnLink = false
    private var lastAmsActivityMs = 0L
    private val healthCheck = Runnable { synchronized(lock) { checkActiveSession() } }
    private var gatt: BluetoothGatt? = null
    private var phase: Phase? = null
        set(value) {
            if (field != value) Log.i(TAG, "phase=$field -> $value")
            field = value
        }
    private var remoteCommand: BluetoothGattCharacteristic? = null
    private var entityUpdate: BluetoothGattCharacteristic? = null
    private var entityAttribute: BluetoothGattCharacteristic? = null
    private var inFlight: OpFlight? = null
    private var pendingAttributeDrain: Runnable? = null
    private var setupTimeout: Runnable? = null
    private var mtuFallback: Runnable? = null
    private var opTimeout: Runnable? = null
    private var lastPlayerNameFetchAtMs: Long = 0L
    private var lastQueueMetadataFetchAtMs: Long? = null
    private var queueSubscriptionRejected = false
    private var pendingTrackPublish: Runnable? = null
    private var initialTitleRead: Runnable? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) =
            dispatch(connection) {
                Log.i(TAG, "connection status=$status state=$newState")
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    close(AmsState.ERROR)
                } else if (newState == BluetoothProfile.STATE_CONNECTED && phase == Phase.CONNECTING) {
                    phase = Phase.NEGOTIATING_MTU
                    if (!runCatching { connection.requestMtu(517) }.getOrDefault(false)) {
                        discover(connection)
                    } else {
                        val fallback = Runnable {
                            synchronized(lock) {
                                if (gatt === connection && phase == Phase.NEGOTIATING_MTU) discover(connection)
                            }
                        }
                        mtuFallback = fallback
                        handler.postDelayed(fallback, MTU_FALLBACK_MS)
                    }
                }
            }

        override fun onMtuChanged(connection: BluetoothGatt, mtu: Int, status: Int) = dispatch(connection) {
            if (phase == Phase.NEGOTIATING_MTU) discover(connection)
        }

        override fun onServiceChanged(connection: BluetoothGatt) = dispatch(connection) {
            if (phase == Phase.CONNECTING || phase == Phase.NEGOTIATING_MTU) return@dispatch
            Log.i(TAG, "service changed in phase=$phase")
            if (phase == Phase.WAITING_FOR_SERVICE || (phase == Phase.READY && inFlight == null)) {
                clearSession()
                discover(connection)
            } else {
                // Fence off callbacks from ATT operations using the invalidated database.
                close(AmsState.ERROR)
            }
        }

        override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) = dispatch(connection) {
            if (phase != Phase.DISCOVERING) return@dispatch
            Log.i(TAG, "discovery status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                close(AmsState.ERROR)
                return@dispatch
            }
            val service = connection.getService(AmsProtocol.SERVICE_UUID)
            val remote = service?.getCharacteristic(AmsProtocol.REMOTE_COMMAND_UUID)
            val update = service?.getCharacteristic(AmsProtocol.ENTITY_UPDATE_UUID)
            val attribute = service?.getCharacteristic(AmsProtocol.ENTITY_ATTRIBUTE_UUID)
            if (remote == null || update == null || attribute == null) {
                cancelSetupTimeout()
                phase = Phase.WAITING_FOR_SERVICE
                setState(AmsState.UNAVAILABLE)
                scheduleGattRecovery()
                return@dispatch
            }
            remoteCommand = remote
            entityUpdate = update
            entityAttribute = attribute
            phase = Phase.REMOTE_COMMAND_CCCD
            subscribeWithRetry(connection, remote)
        }

        override fun onDescriptorWrite(
            connection: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) = dispatch(connection) {
            if (descriptor.uuid != AmsProtocol.CCCD_UUID) return@dispatch
            val expectedChar = when (phase) {
                Phase.REMOTE_COMMAND_CCCD -> AmsProtocol.REMOTE_COMMAND_UUID
                Phase.ENTITY_UPDATE_CCCD -> AmsProtocol.ENTITY_UPDATE_UUID
                else -> return@dispatch
            }
            if (descriptor.characteristic?.uuid != expectedChar) return@dispatch
            Log.i(TAG, "descriptor write status=$status phase=$phase")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                retries.onCccdFailure(connection, status)
                close(AmsState.ERROR, AmsDiagnosticReason.SUBSCRIPTION_FAILED)
                return@dispatch
            }
            if (phase == Phase.REMOTE_COMMAND_CCCD) {
                phase = Phase.ENTITY_UPDATE_CCCD
                subscribeWithRetry(connection, checkNotNull(entityUpdate))
            } else {
                phase = Phase.SUBSCRIBE_PLAYER
                val payload = buildPlayerAttributesSubscription()
                setupWrite {
                    writeCharacteristicValue(connection, checkNotNull(entityUpdate), payload)
                }
            }
        }

        override fun onCharacteristicWrite(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) = dispatch(connection) {
            Log.i(TAG, "characteristic write status=$status phase=$phase")
            when (phase) {
                Phase.SUBSCRIBE_PLAYER -> {
                    if (characteristic !== entityUpdate) return@dispatch
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        close(AmsState.ERROR, AmsDiagnosticReason.SUBSCRIPTION_FAILED)
                    } else {
                        phase = Phase.SUBSCRIBE_QUEUE
                        val payload = buildQueueAttributesSubscription()
                        retries.write(
                            attempt = { writeCharacteristicValue(connection, checkNotNull(entityUpdate), payload) },
                            onStarted = {},
                            onRejected = {
                                queueSubscriptionRejected = true
                                subscribeTrack(connection)
                            }
                        )
                    }
                }
                Phase.SUBSCRIBE_QUEUE -> {
                    if (characteristic !== entityUpdate) return@dispatch
                    queueSubscriptionRejected = status != BluetoothGatt.GATT_SUCCESS
                    subscribeTrack(connection)
                }
                Phase.SUBSCRIBE_TRACK -> {
                    if (characteristic !== entityUpdate) return@dispatch
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        close(AmsState.ERROR, AmsDiagnosticReason.SUBSCRIPTION_FAILED)
                    } else {
                        cancelSetupTimeout()
                        phase = Phase.READY
                        subscribedOnLink = true
                        lastAmsActivityMs = SystemClock.elapsedRealtime()
                        retries.resetRecovery()
                        setState(AmsState.SUBSCRIBED)
                        scheduleInitialTitleRead(connection)
                        if (_trackState.value.hasTrack || _trackState.value.isPlaying) {
                            maybeRequestPlaybackMetadata()
                        }
                        drainNextOp()
                    }
                }
                Phase.READY -> {
                    val flight = inFlight ?: return@dispatch
                    when (flight.op) {
                        is GattOp.RemoteCommand -> {
                            if (characteristic !== remoteCommand) return@dispatch
                            val op = flight.op
                            clearOpFlight()
                            retries.recoverInvalidHandle(connection, status)
                            if (status != BluetoothGatt.GATT_SUCCESS) {
                                close(AmsState.ERROR)
                                return@dispatch
                            }
                            if (op.remaining > 1) {
                                pendingOps.addFirst(op.copy(remaining = op.remaining - 1))
                            }
                            drainNextOp()
                        }
                        is GattOp.FetchEntityAttribute -> {
                            if (characteristic !== entityAttribute || flight.waitingForRead) return@dispatch
                            if (retries.recoverInvalidHandle(connection, status)) {
                                close(AmsState.ERROR)
                                return@dispatch
                            }
                            if (status != BluetoothGatt.GATT_SUCCESS) {
                                failOperation(flight)
                                return@dispatch
                            }
                            flight.waitingForRead = true
                            val readStarted = connection.readCharacteristic(characteristic)
                            if (!readStarted) {
                                failOperation(flight)
                            } else {
                                armOpTimeout(flight)
                            }
                        }
                    }
                }
                else -> Unit
            }
        }

        override fun onCharacteristicRead(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                handleCharacteristicRead(connection, characteristic, value.copyOf(), status)
            }
        }

        @Deprecated("Deprecated in Android API 33")
        override fun onCharacteristicRead(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                val bytes = characteristic.value?.copyOf() ?: ByteArray(0)
                handleCharacteristicRead(connection, characteristic, bytes, status)
            }
        }

        override fun onCharacteristicChanged(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                receiveNotification(connection, characteristic, value.copyOf())
            }
        }

        @Deprecated("Deprecated in Android API 33")
        override fun onCharacteristicChanged(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            // API 33+ can dispatch both overloads for the same notification.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                characteristic.value?.copyOf()?.let { receiveNotification(connection, characteristic, it) }
            }
        }
    }

    init {
        AncsAppIconStore.get(context.applicationContext).warmDiskCacheAsync(IosAppCatalog.knownMediaBundleIds)
    }

    internal fun isSubscribedTo(device: BluetoothDevice): Boolean = synchronized(lock) {
        linkDevice == device && _state.value == AmsState.SUBSCRIBED
    }

    fun start(device: BluetoothDevice) = synchronized(lock) {
        if (!isEnabled(context)) {
            stop()
            return@synchronized
        }
        if (linkDevice == device) return@synchronized
        subscribedOnLink = false
        retries.resetRecovery()
        close(AmsState.IDLE)
        linkDevice = device
        connect(device)
    }

    internal fun resumeAfterWake(device: BluetoothDevice) = synchronized(lock) {
        if (linkDevice != device || !isEnabled(context)) return@synchronized
        mediaSessionBridge.onScreenAwake()
        if (phase == Phase.READY) {
            checkActiveSession()
            return@synchronized
        }
        if (retries.hasPendingRecovery) return@synchronized
        if (_state.value != AmsState.ERROR && _state.value != AmsState.UNAVAILABLE) return@synchronized
        retries.resetRecovery()
        close(AmsState.IDLE)
        connect(device)
    }

    private fun checkActiveSession() {
        handler.removeCallbacks(healthCheck)
        val track = _trackState.value
        if (phase != Phase.READY || !(track.hasTrack || track.isPlaying) ||
            context.getSystemService(PowerManager::class.java)?.isInteractive != true
        ) return
        val now = SystemClock.elapsedRealtime()
        val idleMs = now - lastAmsActivityMs
        if (idleMs >= AMS_HEALTH_CHECK_IDLE_MS) {
            lastAmsActivityMs = now
            enqueueAttributeFetch(
                AmsEntityId.PLAYER, AmsPlayerAttributeId.PLAYBACK_INFO,
                prioritize = true, healthCheck = true
            )
        }
        // Handler callbacks do not wake a sleeping watch. A screen wake checks again.
        handler.postDelayed(healthCheck, AMS_HEALTH_CHECK_IDLE_MS - (now - lastAmsActivityMs))
    }

    private fun connect(device: BluetoothDevice) {
        try {
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                linkDevice = null
                setState(AmsState.UNAVAILABLE)
                return
            }
            setState(AmsState.CONNECTING)
            phase = Phase.CONNECTING
            val connection = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (connection == null) {
                close(AmsState.ERROR)
            } else {
                gatt = connection
                armSetupTimeout(connection)
            }
        } catch (_: SecurityException) {
            close(AmsState.ERROR)
        } catch (_: IllegalArgumentException) {
            close(AmsState.ERROR)
        }
    }

    fun stop() = synchronized(lock) {
        subscribedOnLink = false
        linkDevice = null
        retries.resetRecovery()
        close(inactiveState())
    }

    fun sendCommand(commandId: Int): Boolean {
        if (commandId !in 0..0xFF) return false
        return synchronized(lock) { sendCommands(commandId, 1) }
    }

    private fun sendCommands(commandId: Int, count: Int): Boolean {
        if (phase != Phase.READY || gatt == null || remoteCommand == null) return false
        val firstFetch = firstPendingAttributeIndex()
        // Keep a slot available for the continuation of a command batch in flight.
        val limit = if (inFlight?.op is GattOp.RemoteCommand) MAX_PENDING_OPS - 1 else MAX_PENDING_OPS
        if (firstFetch >= limit) return false
        if (pendingOps.size >= limit) pendingOps.removeLast()
        pendingOps.add(firstFetch, GattOp.RemoteCommand(commandId, count))
        BleCentralKeepAliveService.notifyActivity(LinkPowerReason.AMS_MEDIA)
        drainNextOp()
        return phase == Phase.READY
    }

    fun adjustVolumeByStep(delta: Int): Boolean = synchronized(lock) {
        val current = currentVolumeStep()
        val target = (current.toLong() + delta).coerceIn(0L, 16L).toInt()
        if (delta != 0 && target == current) {
            val command = if (delta > 0) AmsRemoteCommandId.VOLUME_UP else AmsRemoteCommandId.VOLUME_DOWN
            return@synchronized debugPlayback != null || sendCommands(command, 1)
        }
        setTargetVolumeStep(target)
    }

    fun setTargetVolumeStep(step: Int): Boolean = synchronized(lock) {
        val target = step.coerceIn(0, 16)
        val delta = target - currentVolumeStep()
        if (delta == 0) return@synchronized true
        val command = if (delta > 0) AmsRemoteCommandId.VOLUME_UP else AmsRemoteCommandId.VOLUME_DOWN
        if (debugPlayback == null && !sendCommands(command, kotlin.math.abs(delta))) return@synchronized false
        updateDisplayedTrack { it.copy(volumeFraction = target / 16f) }
        true
    }

    private fun currentVolumeStep(): Int =
        displayedTrack().volumeFraction?.let { volumeFractionToStep(it) } ?: 8

    internal fun requestVolumeRefresh(): Boolean = synchronized(lock) {
        if (debugPlayback != null || phase != Phase.READY || gatt == null || entityAttribute == null) {
            return@synchronized false
        }
        if (inFlight?.op is GattOp.RemoteCommand || pendingOps.any { it is GattOp.RemoteCommand }) {
            return@synchronized false
        }
        val fetch = GattOp.FetchEntityAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.VOLUME)
        if (inFlight?.op == fetch) return@synchronized true
        BleCentralKeepAliveService.notifyActivity(LinkPowerReason.AMS_MEDIA)
        enqueueAttributeFetch(AmsEntityId.PLAYER, AmsPlayerAttributeId.VOLUME)
        true
    }

    internal fun reportCompanionVolume(step: Int) = synchronized(lock) {
        if (debugPlayback == null && _trackState.value.volumeFraction != step / 16f) {
            updateTrackState { it.copy(volumeFraction = step / 16f) }
        }
    }

    fun toggleLike(): Boolean = synchronized(lock) {
        val track = displayedTrack()
        val wasLiked = track.liked
        val supported = track.supportedCommands
        val likeOnly = AmsRemoteCommandId.DISLIKE_TRACK !in supported && AmsRemoteCommandId.LIKE_TRACK in supported
        val command = if (wasLiked && !likeOnly) AmsRemoteCommandId.DISLIKE_TRACK else AmsRemoteCommandId.LIKE_TRACK
        if (!acceptToggle(command)) return@synchronized false
        updateDisplayedTrack { it.copy(liked = !wasLiked) }
        true
    }

    fun toggleShuffle(): Boolean = synchronized(lock) {
        if (!acceptToggle(AmsRemoteCommandId.ADVANCE_SHUFFLE_MODE)) return@synchronized false
        updateDisplayedTrack { it.copy(shuffleMode = AmsShuffleMode.entries[(it.shuffleMode.ordinal + 1) % 3]) }
        true
    }

    fun toggleRepeat(): Boolean = synchronized(lock) {
        if (!acceptToggle(AmsRemoteCommandId.ADVANCE_REPEAT_MODE)) return@synchronized false
        updateDisplayedTrack { it.copy(repeatMode = AmsRepeatMode.entries[(it.repeatMode.ordinal + 1) % 3]) }
        true
    }

    private fun acceptToggle(command: Int): Boolean =
        debugPlayback != null || (command in displayedTrack().supportedCommands && sendCommands(command, 1))

    fun seekRelative(deltaSeconds: Int): Boolean = synchronized(lock) {
        if (deltaSeconds == 0) return@synchronized false
        val track = displayedTrack()
        if (debugPlayback != null) {
            seekToDebugPosition((track.elapsedMs + deltaSeconds.toLong() * 1000).coerceAtLeast(0))
            return@synchronized true
        }
        // AMS skip commands carry a direction byte and the player chooses the jump length.
        val command = if (deltaSeconds > 0) AmsRemoteCommandId.SKIP_FORWARD else AmsRemoteCommandId.SKIP_BACKWARD
        command in track.supportedCommands && sendCommands(command, 1)
    }

    internal fun seekToDebugPosition(positionMs: Long): Boolean = synchronized(lock) {
        if (debugPlayback == null) return@synchronized false
        updateDisplayedTrack {
            it.copy(
                elapsedMs = positionMs.coerceIn(0L, it.durationMs.takeIf { duration -> duration > 0 } ?: Long.MAX_VALUE),
                playbackInfoUpdatedAtRealtimeMs = SystemClock.elapsedRealtime()
            )
        }
        true
    }

    fun injectDebugTrackState(
        state: AmsTrackState,
        preferCustomSlots: Boolean = false,
        queueItems: List<DebugQueueEntry>? = null,
        fetchCoverArt: Boolean = true,
        localMode: Boolean = false
    ) = synchronized(lock) {
        val queue = queueItems?.filter { it.id != -1L }?.distinctBy { it.id }?.takeIf { it.isNotEmpty() }
        debugPlayback = DebugPlayback(
            if (!queue.isNullOrEmpty() && state.queueIndex !in queue.indices) state.copy(queueIndex = 0) else state,
            preferCustomSlots, queue, fetchCoverArt, localMode
        )
        publishDisplayedTrack()
    }

    fun clearDebugTrackState() = synchronized(lock) {
        if (debugPlayback == null) return@synchronized
        debugPlayback = null
        handler.post { mediaSessionBridge.release() }
        publishDisplayedTrack()
    }

    fun ingestDirectArtwork(key: String, bytes: ByteArray) {
        mediaSessionBridge.ingestDirectArtwork(key, bytes)
    }

    private fun displayedTrack(): AmsTrackState = debugPlayback?.track ?: _trackState.value

    private fun updateDisplayedTrack(transform: (AmsTrackState) -> AmsTrackState) {
        val debug = debugPlayback
        if (debug == null) {
            updateTrackState(transform = transform)
        } else {
            debugPlayback = debug.copy(track = transform(debug.track))
            publishDisplayedTrack()
        }
    }

    internal fun skipToQueueItem(id: Long): Boolean = synchronized(lock) {
        val track = displayedTrack()
        val debug = debugPlayback
        val index = debug?.queue?.indexOfFirst { it.id == id }
            ?: if (id in 0L until track.queueCount.toLong()) id.toInt() else -1
        if (index < 0 || index == track.queueIndex) return@synchronized false
        if (debug != null) {
            val entry = debug.queue?.getOrNull(index)
            updateDisplayedTrack {
                it.copy(
                    title = entry?.title ?: "Track ${index + 1} of ${track.queueCount}",
                    artist = entry?.subtitle.orEmpty(), album = entry?.album.orEmpty(), queueIndex = index,
                    elapsedMs = 0L, liked = false, playbackInfoUpdatedAtRealtimeMs = SystemClock.elapsedRealtime()
                )
            }
            return@synchronized true
        }
        if (track.queueIndex !in 0 until track.queueCount) return@synchronized false
        val difference = index - track.queueIndex
        val command = if (difference > 0) AmsRemoteCommandId.NEXT_TRACK else AmsRemoteCommandId.PREVIOUS_TRACK
        (track.supportedCommands.isEmpty() || command in track.supportedCommands) &&
            sendCommands(command, kotlin.math.abs(difference))
    }

    private fun dispatchMediaCommand(command: Int): Unit = synchronized(lock) {
        val debug = debugPlayback
        if (debug == null) {
            sendCommand(command)
        } else {
            when (command) {
                AmsRemoteCommandId.PLAY, AmsRemoteCommandId.PAUSE, AmsRemoteCommandId.TOGGLE_PLAY_PAUSE -> {
                    val playing = command == AmsRemoteCommandId.PLAY ||
                        (command == AmsRemoteCommandId.TOGGLE_PLAY_PAUSE && !debug.track.isPlaying)
                    updateDisplayedTrack {
                        it.copy(
                            playbackState = if (playing) AmsPlaybackState.PLAYING else AmsPlaybackState.PAUSED,
                            playbackRate = if (playing) 1f else 0f,
                            playbackInfoUpdatedAtRealtimeMs = SystemClock.elapsedRealtime()
                        )
                    }
                }
                AmsRemoteCommandId.NEXT_TRACK, AmsRemoteCommandId.PREVIOUS_TRACK -> {
                    val index = debug.track.queueIndex + if (command == AmsRemoteCommandId.NEXT_TRACK) 1 else -1
                    val id = if (debug.queue.isNullOrEmpty()) index.toLong() else debug.queue.getOrNull(index)?.id
                    if (id != null) skipToQueueItem(id)
                }
            }
        }
        Unit
    }

    private fun inactiveState(): AmsState =
        if (isEnabled(context)) AmsState.IDLE else AmsState.DISABLED

    private fun setState(next: AmsState, errorReason: AmsDiagnosticReason = AmsDiagnosticReason.GATT_ERROR) {
        if (_state.value != next) Log.i(TAG, "state=${_state.value} -> $next")
        _state.value = next
        _diagnosticReason.value = when (next) {
            AmsState.DISABLED -> AmsDiagnosticReason.DISABLED
            AmsState.IDLE, AmsState.CONNECTING -> AmsDiagnosticReason.WAITING_FOR_BLE
            AmsState.SUBSCRIBED -> AmsDiagnosticReason.OK
            AmsState.UNAVAILABLE -> AmsDiagnosticReason.SERVICE_UNAVAILABLE
            AmsState.ERROR -> errorReason
        }
        WearDiagnosticLog.bridgeState(DiagnosticSection.AMS, "state=$next reason=${_diagnosticReason.value}")
    }

    private fun dispatch(connection: BluetoothGatt, action: () -> Unit) {
        handler.post {
            synchronized(lock) {
                if (gatt !== connection) return@synchronized
                try {
                    action()
                } catch (_: SecurityException) {
                    close(AmsState.ERROR)
                }
            }
        }
    }

    private fun discover(connection: BluetoothGatt) {
        cancelMtuFallback()
        phase = Phase.DISCOVERING
        setState(AmsState.CONNECTING)
        armSetupTimeout(connection)
        if (!connection.discoverServices()) close(AmsState.ERROR)
    }

    private fun setupWrite(attempt: () -> Boolean) =
        retries.write(attempt, onStarted = {}, onRejected = { close(AmsState.ERROR) })

    private fun subscribeWithRetry(connection: BluetoothGatt, source: BluetoothGattCharacteristic) =
        retries.write(
            attempt = { subscribe(connection, source) },
            onStarted = {},
            onRejected = {
                retries.onCccdFailure(connection)
                close(AmsState.ERROR, AmsDiagnosticReason.SUBSCRIPTION_FAILED)
            }
        )

    private fun subscribeTrack(connection: BluetoothGatt) {
        phase = Phase.SUBSCRIBE_TRACK
        val payload = buildTrackAttributesSubscription()
        setupWrite { writeCharacteristicValue(connection, checkNotNull(entityUpdate), payload) }
    }

    private fun cancelMtuFallback() {
        mtuFallback?.let(handler::removeCallbacks)
        mtuFallback = null
    }

    @Suppress("DEPRECATION")
    private fun subscribe(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic): Boolean {
        val cccd = characteristic.getDescriptor(AmsProtocol.CCCD_UUID) ?: return false
        if (!connection.setCharacteristicNotification(characteristic, true)) return false
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            connection.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
        } else {
            cccd.setValue(value) && connection.writeDescriptor(cccd)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeCharacteristicValue(
        connection: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray
    ): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        connection.writeCharacteristic(
            characteristic,
            payload,
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        ) == BluetoothStatusCodes.SUCCESS
    } else {
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        characteristic.setValue(payload) && connection.writeCharacteristic(characteristic)
    }

    private fun receiveNotification(
        connection: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        bytes: ByteArray
    ) =
        dispatch(connection) {
            when {
                characteristic === remoteCommand -> {
                    val supported = parseSupportedRemoteCommands(bytes)
                    if (supported != _trackState.value.supportedCommands) Log.i(TAG, "supportedCommands=$supported")
                    updateTrackState { it.copy(supportedCommands = supported) }
                }
                characteristic === entityUpdate -> {
                    val update = AmsEntityUpdateNotification.parse(bytes) ?: return@dispatch
                    lastAmsActivityMs = SystemClock.elapsedRealtime()
                    if (!update.isTruncated && update.entityId == AmsEntityId.PLAYER &&
                        (update.attributeId == AmsPlayerAttributeId.NAME ||
                            update.attributeId == AmsPlayerAttributeId.PLAYBACK_INFO)
                    ) {
                        if (update.value.isEmpty()) {
                            clearPlayer()
                            return@dispatch
                        }
                    }
                    if (!update.isTruncated && update.value.isNotEmpty() &&
                        (update.entityId == AmsEntityId.TRACK ||
                            update.entityId == AmsEntityId.PLAYER &&
                            update.attributeId == AmsPlayerAttributeId.PLAYBACK_INFO)
                    ) {
                        pendingOps.removeAll { it is GattOp.FetchEntityAttribute && it.healthCheck }
                        val flight = inFlight
                        if (flight != null && (flight.op as? GattOp.FetchEntityAttribute)?.healthCheck == true) {
                            flight.obsolete = true
                        }
                    }
                    val needsFullTitle = update.isTruncated &&
                        update.entityId == AmsEntityId.TRACK && update.attributeId == AmsTrackAttributeId.TITLE
                    // Applying the title can also request PLAYER/NAME. Queue the title read first.
                    if (needsFullTitle) enqueueAttributeFetch(update.entityId, update.attributeId, prioritize = true)
                    applyAttributeValue(update.entityId, update.attributeId, update.value)
                    if (update.isTruncated && !needsFullTitle) {
                        enqueueAttributeFetch(update.entityId, update.attributeId)
                    }
                }
            }
        }

    private fun handleCharacteristicRead(
        connection: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        bytes: ByteArray,
        status: Int
    ) = dispatch(connection) {
        if (phase != Phase.READY || characteristic !== entityAttribute) return@dispatch
        val flight = inFlight ?: return@dispatch
        val op = flight.op as? GattOp.FetchEntityAttribute ?: return@dispatch
        if (!flight.waitingForRead) return@dispatch
        clearOpFlight()
        if (retries.recoverInvalidHandle(connection, status)) {
            close(AmsState.ERROR)
            return@dispatch
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            failOperation(flight)
            return@dispatch
        }
        if (!flight.obsolete && (!op.startupTitle || _trackState.value.title.isBlank())) {
            val value = bytes.decodeToString()
            if (op.healthCheck && value.isEmpty()) {
                clearPlayer()
            } else if (!op.startupTitle || value.isNotBlank()) {
                applyAttributeValue(op.entityId, op.attributeId, value)
                if (op.startupTitle && _trackState.value.playbackInfoUpdatedAtRealtimeMs == 0L) {
                    enqueueAttributeFetch(AmsEntityId.PLAYER, AmsPlayerAttributeId.PLAYBACK_INFO)
                }
            }
        }
        drainNextOp()
    }

    private fun clearPlayer() {
        handler.removeCallbacks(healthCheck)
        cancelInitialTitleRead()
        cancelAttributeDrain()
        pendingOps.removeAll { it is GattOp.FetchEntityAttribute }
        if (inFlight?.op is GattOp.FetchEntityAttribute) inFlight?.obsolete = true
        lastPlayerNameFetchAtMs = 0L
        lastQueueMetadataFetchAtMs = null
        updateTrackState { AmsTrackState(volumeFraction = it.volumeFraction, supportedCommands = it.supportedCommands) }
    }

    private fun applyAttributeValue(entityId: Int, attributeId: Int, value: String) {
        when (entityId) {
            AmsEntityId.PLAYER -> {
                when (attributeId) {
                    AmsPlayerAttributeId.NAME -> {
                        if (value.isNotBlank()) lastPlayerNameFetchAtMs = 0L
                        updateTrackState { it.copy(playerName = value) }
                    }
                    AmsPlayerAttributeId.VOLUME -> parseAmsVolumeFraction(value)?.let { fraction ->
                        if (_trackState.value.volumeFraction != fraction) {
                            Log.i(TAG, "player volume=$fraction (step=${volumeFractionToStep(fraction)})")
                            updateTrackState { it.copy(volumeFraction = fraction) }
                        }
                    }
                    AmsPlayerAttributeId.PLAYBACK_INFO -> {
                        val info = if (value.isEmpty()) AmsPlaybackInfo(AmsPlaybackState.PAUSED, 0f, 0.0)
                        else AmsPlaybackInfo.parse(value) ?: return
                        updateTrackState {
                            it.copy(
                                playbackState = info.state,
                                playbackRate = info.playbackRate,
                                elapsedMs = info.elapsedMs,
                                playbackInfoUpdatedAtRealtimeMs = SystemClock.elapsedRealtime()
                            )
                        }
                        if (info.state == AmsPlaybackState.PLAYING) maybeRequestPlaybackMetadata()
                    }
                }
            }
            AmsEntityId.QUEUE -> {
                val number = parseAmsInt(value) ?: return
                when (attributeId) {
                    AmsQueueAttributeId.INDEX -> updateTrackState(coalesce = false) {
                        val index = number.coerceAtLeast(-1)
                        it.copy(queueIndex = index, liked = it.liked && it.queueIndex == index)
                    }
                    AmsQueueAttributeId.COUNT -> {
                        if (number > 0) lastQueueMetadataFetchAtMs = null
                        updateTrackState(coalesce = false) { it.copy(queueCount = number.coerceAtLeast(0)) }
                    }
                    AmsQueueAttributeId.SHUFFLE_MODE -> AmsShuffleMode.entries.firstOrNull { it.id == number }?.let { mode ->
                        updateTrackState(coalesce = true) { it.copy(shuffleMode = mode) }
                    }
                    AmsQueueAttributeId.REPEAT_MODE -> AmsRepeatMode.entries.firstOrNull { it.id == number }?.let { mode ->
                        updateTrackState(coalesce = true) { it.copy(repeatMode = mode) }
                    }
                }
            }
            AmsEntityId.TRACK -> {
                when (attributeId) {
                    AmsTrackAttributeId.ARTIST -> {
                        updateTrackState(coalesce = true) { it.copy(artist = value) }
                    }
                    AmsTrackAttributeId.ALBUM -> {
                        updateTrackState(coalesce = true) { it.copy(album = value) }
                    }
                    AmsTrackAttributeId.TITLE -> {
                        if (value.isNotBlank()) cancelInitialTitleRead()
                        val oldTitle = _trackState.value.title
                        updateTrackState(coalesce = false) {
                            it.copy(title = value, liked = it.liked && value == it.title)
                        }
                        if (phase == Phase.READY && !queueSubscriptionRejected &&
                            oldTitle.isNotBlank() && value.isNotBlank() &&
                            !value.startsWith(oldTitle, ignoreCase = true) && !oldTitle.startsWith(value, ignoreCase = true)
                        ) {
                            requestQueueMetadata()
                        }
                    }
                    AmsTrackAttributeId.DURATION -> updateTrackState(coalesce = true) {
                        it.copy(durationMs = parseAmsDurationMs(value))
                    }
                    else -> return
                }
                if (value.isNotBlank()) maybeRequestPlaybackMetadata()
            }
        }
    }

    private fun scheduleInitialTitleRead(connection: BluetoothGatt) {
        if (_trackState.value.title.isNotBlank() || initialTitleRead != null) return
        val task = object : Runnable {
            override fun run() = synchronized(lock) {
                if (initialTitleRead !== this) return@synchronized
                initialTitleRead = null
                if (gatt === connection && phase == Phase.READY && _trackState.value.title.isBlank()) {
                    enqueueAttributeFetch(
                        AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, prioritize = true, startupTitle = true
                    )
                }
            }
        }
        initialTitleRead = task
        handler.postDelayed(task, INITIAL_TITLE_WAIT_MS)
    }

    private fun cancelInitialTitleRead() {
        initialTitleRead?.let(handler::removeCallbacks)
        initialTitleRead = null
    }

    private fun maybeRequestPlaybackMetadata() {
        maybeRequestPlayerName()
        maybeRequestQueueMetadata()
    }

    private fun maybeRequestPlayerName() {
        if (phase != Phase.READY || _trackState.value.playerName.isNotBlank()) return
        val now = SystemClock.elapsedRealtime()
        if (lastPlayerNameFetchAtMs != 0L && now - lastPlayerNameFetchAtMs < PLAYER_NAME_FETCH_COOLDOWN_MS) return
        lastPlayerNameFetchAtMs = now
        enqueueAttributeFetch(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME)
    }

    private fun maybeRequestQueueMetadata() {
        val track = _trackState.value
        if (phase != Phase.READY || queueSubscriptionRejected || track.queueCount > 0 ||
            (!track.hasTrack && !track.isPlaying)
        ) return
        val now = SystemClock.elapsedRealtime()
        val lastFetch = lastQueueMetadataFetchAtMs
        if (lastFetch != null && now - lastFetch < QUEUE_METADATA_FETCH_COOLDOWN_MS) return
        requestQueueMetadata()
    }

    private fun requestQueueMetadata() {
        lastQueueMetadataFetchAtMs = SystemClock.elapsedRealtime()
        enqueueAttributeFetch(AmsEntityId.QUEUE, AmsQueueAttributeId.INDEX)
        enqueueAttributeFetch(AmsEntityId.QUEUE, AmsQueueAttributeId.COUNT)
    }

    private fun updateTrackState(coalesce: Boolean = false, transform: (AmsTrackState) -> AmsTrackState) {
        _trackState.value = transform(_trackState.value)
        if (phase == Phase.READY && !handler.hasCallbacks(healthCheck)) {
            val track = _trackState.value
            if (track.hasTrack || track.isPlaying) handler.postDelayed(healthCheck, AMS_HEALTH_CHECK_IDLE_MS)
        }
        if (debugPlayback == null) publishDisplayedTrack(coalesce)
    }

    internal fun refreshNowBar() = mediaSessionBridge.refreshNowBar()

    private fun publishDisplayedTrack(coalesce: Boolean = false) {
        val debug = debugPlayback
        if (debug == null && coalesce) {
            if (pendingTrackPublish != null) return
            val task = Runnable {
                val snapshot = synchronized(lock) {
                    pendingTrackPublish = null
                    if (debugPlayback != null) null else _trackState.value
                }
                if (snapshot != null) mediaSessionBridge.update(snapshot)
            }
            pendingTrackPublish = task
            handler.postDelayed(task, TRACK_BURST_COALESCE_MS)
            return
        }
        cancelPendingTrackPublish()
        val live = _trackState.value
        // Preserve BLE and debug publication order when calls enter from different threads.
        handler.post {
            if (debug == null) {
                mediaSessionBridge.update(live)
            } else {
                mediaSessionBridge.update(
                    debug.track, debug.preferCustomSlots, debug.queue, debug.fetchCoverArt,
                    isDebug = true, localMode = debug.localMode
                )
            }
        }
    }

    private fun cancelPendingTrackPublish() {
        pendingTrackPublish?.let { handler.removeCallbacks(it) }
        pendingTrackPublish = null
    }

    private fun firstPendingAttributeIndex(): Int =
        pendingOps.indexOfFirst { it is GattOp.FetchEntityAttribute }.takeIf { it >= 0 } ?: pendingOps.size

    private fun enqueueAttributeFetch(
        entityId: Int, attributeId: Int, prioritize: Boolean = false, startupTitle: Boolean = false,
        healthCheck: Boolean = false
    ) {
        val fetch = GattOp.FetchEntityAttribute(entityId, attributeId, startupTitle, healthCheck)
        if (pendingOps.any { it == fetch }) return
        val limit = if (inFlight?.op is GattOp.RemoteCommand) MAX_PENDING_OPS - 1 else MAX_PENDING_OPS
        if (pendingOps.size >= limit) return
        when {
            prioritize -> pendingOps.add(firstPendingAttributeIndex(), fetch)
            fetch.isUrgent -> {
                val firstDeferred = pendingOps.indexOfFirst { it is GattOp.FetchEntityAttribute && !it.isUrgent }
                pendingOps.add(if (firstDeferred >= 0) firstDeferred else pendingOps.size, fetch)
            }
            else -> pendingOps.addLast(fetch)
        }
        if (inFlight != null) return
        val first = pendingOps.firstOrNull()
        if (first is GattOp.FetchEntityAttribute && !first.isUrgent) {
            scheduleAttributeDrain()
        } else {
            drainNextOp()
        }
    }

    private fun scheduleAttributeDrain() {
        if (pendingAttributeDrain != null) return
        // Let a title notification in the same BLE burst take the idle GATT slot.
        val task = object : Runnable {
            override fun run() = synchronized(lock) {
                if (pendingAttributeDrain !== this) return@synchronized
                pendingAttributeDrain = null
                drainNextOp()
            }
        }
        pendingAttributeDrain = task
        handler.postDelayed(task, NON_TITLE_FETCH_DELAY_MS)
    }

    private fun cancelAttributeDrain() {
        pendingAttributeDrain?.let(handler::removeCallbacks)
        pendingAttributeDrain = null
    }

    private fun drainNextOp() {
        if (phase != Phase.READY || inFlight != null) return
        if (_trackState.value.title.isNotBlank()) {
            pendingOps.removeAll { it is GattOp.FetchEntityAttribute && it.startupTitle }
        }
        val next = pendingOps.firstOrNull() ?: return
        if (pendingAttributeDrain != null && next is GattOp.FetchEntityAttribute && !next.isUrgent) return
        val connection = gatt ?: return
        val op = pendingOps.removeFirst()
        val flight = OpFlight(op)
        inFlight = flight
        retries.write(
            attempt = {
                when (op) {
                    is GattOp.RemoteCommand -> writeCharacteristicValue(
                        connection, checkNotNull(remoteCommand), buildRemoteCommand(op.commandId)
                    )
                    is GattOp.FetchEntityAttribute -> writeCharacteristicValue(
                        connection, checkNotNull(entityAttribute),
                        buildEntityAttributeRequest(op.entityId, op.attributeId)
                    )
                }
            },
            onStarted = { armOpTimeout(flight) },
            onRejected = { failOperation(flight) }
        )
    }

    private fun failOperation(flight: OpFlight) {
        if (flight.op is GattOp.RemoteCommand ||
            (flight.op is GattOp.FetchEntityAttribute && flight.op.healthCheck && !flight.obsolete)
        ) {
            close(AmsState.ERROR)
        } else {
            clearOpFlight()
            drainNextOp()
        }
    }

    private fun armSetupTimeout(connection: BluetoothGatt) {
        cancelSetupTimeout()
        val timeout = Runnable {
            synchronized(lock) {
                if (gatt === connection) {
                    Log.i(TAG, "setup timeout phase=$phase")
                    close(AmsState.ERROR)
                }
            }
        }
        setupTimeout = timeout
        handler.postDelayed(timeout, SETUP_TIMEOUT_MS)
    }

    private fun cancelSetupTimeout() {
        setupTimeout?.let { handler.removeCallbacks(it) }
        setupTimeout = null
    }

    private fun armOpTimeout(flight: OpFlight) {
        opTimeout?.let { handler.removeCallbacks(it) }
        val attributeFetch = flight.op as? GattOp.FetchEntityAttribute
        val timeout = Runnable {
            synchronized(lock) {
                if (inFlight === flight) {
                    if (attributeFetch != null) {
                        Log.i(TAG, "attribute read timeout for ${attributeFetch.entityId}/${attributeFetch.attributeId}")
                    } else {
                        Log.i(TAG, "remote command timeout")
                    }
                    failOperation(flight)
                }
            }
        }
        opTimeout = timeout
        handler.postDelayed(timeout, if (attributeFetch != null) ATTRIBUTE_OP_TIMEOUT_MS else OP_TIMEOUT_MS)
    }

    private fun clearOpFlight() {
        retries.cancelWrite()
        opTimeout?.let { handler.removeCallbacks(it) }
        opTimeout = null
        inFlight = null
    }

    private fun clearSession() {
        handler.removeCallbacks(healthCheck)
        cancelPendingTrackPublish()
        cancelInitialTitleRead()
        cancelAttributeDrain()
        lastPlayerNameFetchAtMs = 0L
        lastQueueMetadataFetchAtMs = null
        queueSubscriptionRejected = false
        clearOpFlight()
        pendingOps.clear()
        remoteCommand = null
        entityUpdate = null
        entityAttribute = null
        _trackState.value = AmsTrackState()
        if (debugPlayback == null) handler.post { mediaSessionBridge.clear() }
    }

    private fun close(nextState: AmsState, errorReason: AmsDiagnosticReason = AmsDiagnosticReason.GATT_ERROR) {
        val connection = gatt
        gatt = null
        phase = null
        handler.removeCallbacks(healthCheck)
        cancelPendingTrackPublish()
        cancelInitialTitleRead()
        cancelAttributeDrain()
        lastPlayerNameFetchAtMs = 0L
        lastQueueMetadataFetchAtMs = null
        queueSubscriptionRejected = false
        cancelMtuFallback()
        cancelSetupTimeout()
        if (connection != null) {
            runCatching { connection.disconnect() }
            runCatching { connection.close() }
        }
        clearOpFlight()
        pendingOps.clear()
        remoteCommand = null
        entityUpdate = null
        entityAttribute = null
        _trackState.value = AmsTrackState()
        if (debugPlayback == null) handler.post { mediaSessionBridge.release() }
        setState(nextState, errorReason)
        if (nextState == AmsState.ERROR) scheduleGattRecovery()
    }

    private fun scheduleGattRecovery() {
        // Allow a previously working iPhone time to republish AMS without
        // disturbing the separate KeepAlive, ANCS or proxy connections.
        retries.recover(extended = subscribedOnLink) {
            val device = linkDevice
            if (device == null || !isEnabled(context)) {
                stop()
                return@recover
            }
            if (_state.value == AmsState.ERROR || _state.value == AmsState.UNAVAILABLE) {
                if (gatt != null) close(AmsState.IDLE)
                connect(device)
            }
        }
    }

    companion object {
        private const val TAG = "AmsClient"
        const val ENABLED_KEY = "ams_enabled"
        private const val MAX_PENDING_OPS = 16
        private const val AMS_HEALTH_CHECK_IDLE_MS = 60_000L
        private const val OP_TIMEOUT_MS = 3_000L
        private const val ATTRIBUTE_OP_TIMEOUT_MS = 1_200L
        private const val SETUP_TIMEOUT_MS = 10_000L
        private const val PLAYER_NAME_FETCH_COOLDOWN_MS = 3_000L
        private const val QUEUE_METADATA_FETCH_COOLDOWN_MS = 3_000L
        private const val INITIAL_TITLE_WAIT_MS = 400L
        private const val TRACK_BURST_COALESCE_MS = 40L
        private const val NON_TITLE_FETCH_DELAY_MS = 45L
        internal const val MTU_FALLBACK_MS = 750L
        private var instance: AmsClient? = null

        fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences("ams", Context.MODE_PRIVATE)

        fun isEnabled(context: Context): Boolean =
            preferences(context).getBoolean(ENABLED_KEY, true)

        @Synchronized
        fun get(context: Context): AmsClient =
            instance ?: AmsClient(checkNotNull(context.applicationContext)).also { instance = it }
    }
}
