package com.gw7.netbridge.feature

import com.gw7.netbridge.health.sync.HealthWatchSync
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothStatusCodes
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class DispatchWindow(val canStart: () -> Boolean, val onStarted: () -> Unit = {})

/** Shares the KeepAlive GATT and serializes worker callbacks on its main looper. */
@SuppressLint("MissingPermission")
class FeatureChannel internal constructor(
    private val context: Context,
    private val handler: Handler,
    private val isActiveGatt: (BluetoothGatt) -> Boolean,
    private val canWrite: () -> Boolean,
    private val operationFinished: () -> Unit,
    supportedFeatures: Long = FeatureMask.ALL,
    private val onGattStalled: ((BluetoothGatt) -> Unit)? = null
) {
    companion object {
        internal val SERVICE: UUID = UUID.fromString("AC6E85A1-D3CF-4B2A-A915-42A71F3CB0A0")
        internal val INPUT: UUID = UUID.fromString("AC6E85A2-D3CF-4B2A-A915-42A71F3CB0A0")
        internal val OUTPUT: UUID = UUID.fromString("AC6E85A3-D3CF-4B2A-A915-42A71F3CB0A0")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
        private val RECOVERY_DELAYS_MS = longArrayOf(3_000L, 10_000L, 30_000L)
    }

    data class Connection(val connected: Boolean = false, val agreedFeatures: Long = 0)

    private enum class Phase { IDLE, WAITING_READY, ACTIVE }
    private enum class Kind { SUBSCRIBE, WRITE, ACK }

    private data class Ack(val index: Int, val frame: FeatureFrame?, val deadline: Long)
    private data class Operation(
        val gatt: BluetoothGatt,
        val target: Any,
        val kind: Kind,
        val deadline: Long,
        val ack: Ack? = null,
        var obsolete: Boolean = false
    )
    private data class Outbound(
        val type: FeatureFrameType, val payload: ByteArray, val requestId: Int, val window: DispatchWindow?
    ) {
        fun frame(sequence: Long) = FeatureFrame(FeatureHeader(type, sequence, requestId, payload.size), payload)
    }
    private data class Transfer(
        val frame: FeatureFrame,
        val deadline: Long,
        val cursor: FeatureSendCursor = FeatureSendCursor(),
        var charged: Boolean = false,
        val window: DispatchWindow? = null,
        var started: Boolean = false,
        var wide: Boolean = false,
        var firstFragmentRejected: Boolean = false
    )

    private val supportedFeatures = supportedFeatures and FeatureMask.ALL
    private val state = MutableStateFlow(Connection())
    val connection: StateFlow<Connection> = state.asStateFlow()
    internal var sessionId = 0L
        private set

    private var filterHandler: ((String, Long, ByteArray) -> ByteArray)? = null

    internal fun onNotificationFilters(handler: ((String, Long, ByteArray) -> ByteArray)?) =
        setHandler { filterHandler = handler }

    private var phoneBatteryHandler: ((Int?, Boolean?) -> Unit)? = null
    private var findHandler: ((FeatureFind) -> FeatureStatus)? = null
    private var findStopHandler: (() -> Unit)? = null
    private var dismissHandler: ((FeatureDismiss) -> FeatureStatus)? = null
    private var clipboardHandler: ((FeatureClipboard) -> FeatureStatus)? = null
    private var quietHandler: ((FeatureQuietState, Boolean) -> FeatureQuietAck)? = null

    fun onPhoneBattery(handler: ((Int?, Boolean?) -> Unit)?) = setHandler { phoneBatteryHandler = handler }
    fun onFind(handler: ((FeatureFind) -> FeatureStatus)?) = setHandler { findHandler = handler }
    fun onFindStop(handler: (() -> Unit)?) = setHandler { findStopHandler = handler }
    fun onDismiss(handler: ((FeatureDismiss) -> FeatureStatus)?) = setHandler { dismissHandler = handler }
    fun onClipboardPush(handler: ((FeatureClipboard) -> FeatureStatus)?) = setHandler { clipboardHandler = handler }

    /** The second argument is true for a request and false for a snapshot. */
    fun onQuietState(handler: ((FeatureQuietState, Boolean) -> FeatureQuietAck)?) =
        setHandler { quietHandler = handler }

    private fun setHandler(update: () -> Unit) {
        if (Looper.myLooper() == handler.looper) update() else handler.post { update() }
    }

    fun find(value: FeatureFind, completion: (FeatureStatus) -> Unit) =
        sendStatus(FeatureFrameType.FIND, value::encode, completion)

    fun findStop(completion: ((FeatureStatus) -> Unit)? = null) =
        sendEvent(FeatureFrameType.FIND_STOP, { byteArrayOf() }, completion)

    internal fun find(value: FeatureFind?, window: DispatchWindow, completion: (FeatureStatus) -> Unit) {
        if (value == null) sendEvent(FeatureFrameType.FIND_STOP, { byteArrayOf() }, { status ->
            if (status != FeatureStatus.OK) completion(status)
        }, window)
        else sendStatus(FeatureFrameType.FIND, value::encode, completion, window)
    }

    fun notification(value: FeatureNotification, completion: (FeatureStatus) -> Unit) =
        sendStatus(FeatureFrameType.NOTIFICATION, value::encode, completion)

    internal fun notification(value: FeatureNotification, window: DispatchWindow, completion: (FeatureStatus) -> Unit) =
        sendStatus(FeatureFrameType.NOTIFICATION, value::encode, completion, window)

    fun clipboardPush(value: FeatureClipboard, completion: (FeatureStatus) -> Unit) =
        sendStatus(FeatureFrameType.CLIPBOARD_PUSH, value::encode, completion)

    internal fun clipboardPush(value: FeatureClipboard, window: DispatchWindow, completion: (FeatureStatus) -> Unit) =
        sendStatus(FeatureFrameType.CLIPBOARD_PUSH, value::encode, completion, window)

    fun quietState(value: FeatureQuietState, completion: (FeatureQuietAck) -> Unit) {
        handler.post {
            sendRequest(FeatureFrameType.QUIET_STATE, value::encode,
                failure = { completion(FeatureQuietAck(it, value.quietEnabled)) },
                response = { completion(it.quietAck()) })
        }
    }

    fun quietSnapshot(value: FeatureQuietState, completion: ((FeatureStatus) -> Unit)? = null) =
        sendEvent(FeatureFrameType.QUIET_STATE, value::encode, completion)

    /** Reports success only after the iPhone accepts the GATT write. */
    fun battery(value: FeatureBattery, completion: ((FeatureStatus) -> Unit)? = null) {
        handler.post {
            val status = submit(FeatureFrameType.BATTERY, value::encode, 0, null)
            if (status == FeatureStatus.OK) {
                batteryCompletion = completion ?: {}
                Log.d("WatchBattery", "Queued: level=${value.level} status=${value.charging} externalPower=${value.externalPower}")
            } else {
                completion?.invoke(status)
            }
            pump()
        }
    }

    private val rxLimits = FeatureLimits()
    private val txLimits = FeatureLimits()
    private var fragments = FeatureFragments()
    private var rxSequence = FeatureReceiveSequence()
    private var txSequence = 1L
    private val tx = FeatureTxQueue<Outbound>()
    private var batteryCompletion: ((FeatureStatus) -> Unit)? = null
    private var nextBattery = 0L
    private val requests = FeatureRequests<(FeatureFrame?) -> Unit>()
    private var gatt: BluetoothGatt? = null
    private var input: BluetoothGattCharacteristic? = null
    private var output: BluetoothGattCharacteristic? = null
    private data class Endpoint(
        val input: BluetoothGattCharacteristic,
        val output: BluetoothGattCharacteristic
    )

    private var endpoints = emptyList<Endpoint>()
    private var endpointIndex = 0
    // If Android loses an ATT callback the GATT must be replaced before another write.
    // Carry only a preferred handle across that replacement, never characteristic objects.
    private var nextAfterStall: Pair<BluetoothDevice, Int>? = null
    private var subscribed = false
    private var pending: Operation? = null
    private var transfer: Transfer? = null
    private var ack: Ack? = null
    // An indication must be ACKed even when all eight outbound slots are occupied.
    private var deferredRequest: FeatureFrame? = null
    private var agreed = 0L
    private var attCapacity = 20
    private val supportsParts get() = agreed and FeatureMask.CLIPBOARD_PARTS != 0L
    private var phase = Phase.IDLE
    private var handshakeDeadline: Long? = null
    private var handshakeRequested = false
    private var nextAttempt = 0L
    private var recoveryStep = 0
    private var retryNotBefore = 0L
    private var lastAttTxMs = 0L
    private var attRateLimited = false
    private val wake = Runnable { pump() }
    private var receiverRegistered = false

    // Only the ATT operation already submitted can briefly hold the shared GATT.
    internal val blocksKeepAlive: Boolean
        get() = pending?.let { SystemClock.elapsedRealtime() < it.deadline } == true

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            if (gatt?.device != device) return
            if (!isBonded()) {
                subscribed = false
                resetSession()
            } else if (phase == Phase.IDLE) {
                handshakeRequested = true
            }
            pump()
        }
    }

    internal fun start() {
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        receiverRegistered = runCatching {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(bondReceiver, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(bondReceiver, filter)
        }.isSuccess
    }

    internal fun stop() {
        closeGatt()
        if (receiverRegistered) context.unregisterReceiver(bondReceiver)
        receiverRegistered = false
    }

    internal fun afterInitialKeepAlive(gatt: BluetoothGatt, mtu: Int = 23) {
        if (!isActiveGatt(gatt) || this.gatt === gatt || supportedFeatures == 0L) return
        val candidates = gatt.services.filter { it.uuid == SERVICE && it.type == BluetoothGattService.SERVICE_TYPE_PRIMARY }
            .mapNotNull(::endpointFor).sortedByDescending { it.input.instanceId }
        if (candidates.isEmpty()) return
        this.gatt = gatt
        attCapacity = (mtu - 3).coerceIn(20, 141)
        endpoints = candidates
        val preferred = nextAfterStall?.takeIf { it.first == gatt.device }?.second
        nextAfterStall = null
        selectEndpoint(candidates.indexOfFirst { it.input.instanceId == preferred }.coerceAtLeast(0))
        pump()
    }

    private fun endpointFor(service: BluetoothGattService): Endpoint? {
        val input = service.characteristics.singleOrNull { it.uuid == INPUT } ?: return null
        val output = service.characteristics.singleOrNull { it.uuid == OUTPUT } ?: return null
        if (input.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0 ||
            output.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE == 0 ||
            output.descriptors.count { it.uuid == CCCD } != 1) return null
        return Endpoint(input, output)
    }

    private fun selectEndpoint(index: Int) {
        endpointIndex = index
        input = endpoints[index].input
        output = endpoints[index].output
        subscribed = false
        handshakeRequested = true
        if (endpoints.size > 1) {
            Log.i("FeatureChannel", "Negotiating Feature GATT instance ${input?.instanceId} (${index + 1}/${endpoints.size})")
        }
    }

    internal fun servicesChanged() {
        resetSession()
        endpoints = emptyList()
        gatt = null
        input = null
        output = null
        subscribed = false
        nextAttempt = 0
        recoveryStep = 0
        pending?.let { schedule(it.deadline) }
    }

    internal fun closeGatt() {
        servicesChanged()
        pending = null
        handler.removeCallbacks(wake)
    }

    internal fun keepAliveFinished() { pump() }

    internal fun hasEndpointFor(gatt: BluetoothGatt): Boolean = this.gatt === gatt

    internal fun needsPeerCheck(gatt: BluetoothGatt): Boolean =
        this.gatt === gatt && subscribed && phase != Phase.WAITING_READY

    internal fun onPeerSessionLost(gatt: BluetoothGatt) {
        if (!needsPeerCheck(gatt) || !isActiveGatt(gatt)) return
        // Keep the CCCD and fence an outstanding ATT callback until it drains.
        // A write may already have failed while the phone was stopped.
        if (phase == Phase.ACTIVE) resetSession()
        handshakeRequested = true
        nextAttempt = 0
        recoveryStep = 0
        pump()
    }

    internal fun resumeAfterWake() {
        if (gatt == null || phase != Phase.IDLE || !handshakeRequested ||
            handshakeDeadline != null || pending != null
        ) return
        nextAttempt = 0
        pump()
    }

    internal fun descriptorWritten(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        complete(gatt, descriptor, status)
    }

    internal fun characteristicWritten(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        complete(gatt, characteristic, status)
    }

    private fun complete(gatt: BluetoothGatt, target: Any, status: Int) {
        val op = pending?.takeIf { it.gatt === gatt && it.target === target } ?: return
        pending = null
        val now = SystemClock.elapsedRealtime()
        if (!op.obsolete) {
            try {
                when {
                    now >= op.deadline -> fail(now)
                    status == BluetoothGatt.GATT_SUCCESS -> operationSucceeded(op, now)
                    FeatureLink.retryableAttStatus(status) -> {
                        if (op.ack != null) {
                            require(ack == null)
                            ack = op.ack
                        } else if (op.kind == Kind.WRITE) {
                            transfer?.let {
                                it.firstFragmentRejected =
                                    status == FeatureLink.ATT_INSUFFICIENT_RESOURCES && it.cursor.index == 0
                            }
                        }
                        retryNotBefore = now + FeatureLink.RETRY_MS
                    }
                    else -> fail(now, retry = false)
                }
            } catch (_: IllegalArgumentException) {
                fail(now, retry = false)
            }
        }
        operationFinished()
        pump()
    }

    private fun operationSucceeded(op: Operation, now: Long) {
        when (op.kind) {
            Kind.SUBSCRIBE -> {
                subscribed = true
                handshakeDeadline = now + FeatureLink.DEADLINE_MS
            }
            Kind.WRITE -> {
                val current = checkNotNull(transfer)
                current.firstFragmentRejected = false
                if (current.wide || current.cursor.advance(current.frame.header.size)) {
                    transfer = null
                    if (current.frame.header.type != FeatureFrameType.HELLO) {
                        if (current.frame.header.type == FeatureFrameType.BATTERY) {
                            val value = current.frame.battery()
                            Log.d("WatchBattery", "Sent: level=${value.level} status=${value.charging} externalPower=${value.externalPower}")
                            nextBattery = now + FeatureLink.batteryIntervalMs(agreed)
                            finishBattery(FeatureStatus.OK)
                        }
                        val id = current.frame.header.requestId
                        if (id != 0 && current.frame.header.type.reply != null) requests.sent(id, now)
                        deferredRequest?.let {
                            deferredRequest = null
                            dispatch(it)
                        }
                    }
                }
            }
            Kind.ACK -> {
                val frame = op.ack?.frame ?: return
                if (frame.header.type == FeatureFrameType.READY) {
                    phase = Phase.ACTIVE
                    handshakeDeadline = null
                    nextAttempt = 0
                    recoveryStep = 0
                    txLimits.resetBattery(FeatureLink.batteryIntervalMs(agreed))
                    state.value = Connection(true, agreed)
                    if (agreed and FeatureMask.HEALTH != 0L && isActiveGatt(op.gatt) && isBonded()) {
                        val address = runCatching { op.gatt.device.address }.getOrNull()
                        if (address != null) HealthWatchSync.connected(context,this,address) {
                            val window = DispatchWindow({ phase == Phase.ACTIVE && isActiveGatt(op.gatt) && isBonded() && HealthWatchSync.isEnabled(context) })
                            sendStatus(FeatureFrameType.HEALTH,{ byteArrayOf(0) },{},window)
                        }
                    }
                } else if (frame.header.type.reply != null && frame.header.requestId != 0 && !tx.hasRoom(transfer != null)) {
                    require(deferredRequest == null)
                    deferredRequest = frame
                } else {
                    dispatch(frame)
                }
            }
        }
    }

    internal fun changed(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        if (characteristic !== output || gatt?.let(isActiveGatt) != true || !subscribed || !isBonded()) return
        val now = SystemClock.elapsedRealtime()
        try {
            require(ack == null && !expired(now))
            val deadline = fragments.deadline ?: handshakeDeadline ?: (now + FeatureLink.TRANSFER_MS)
            val readyAckInFlight = pending?.ack?.frame?.header?.type == FeatureFrameType.READY
            val bytes = fragments.append(value, now, supportsParts) { header ->
                val allowed = if (phase == Phase.ACTIVE || readyAckInFlight) {
                    rxSequence.expects(header) && header.type.allows(fromWatch = false, mask = agreed)
                } else {
                    phase == Phase.WAITING_READY && header.type == FeatureFrameType.READY && agreed == 0L
                }
                require(allowed && rxLimits.frame(header, now))
            }
            val frame = bytes?.let(FeatureFrame::parseIncoming)
            if (frame?.header?.type == FeatureFrameType.READY) {
                agreed = FeatureNegotiation.agreed(frame.payload, supportedFeatures)
            } else if (frame != null) {
                rxSequence.advance()
            }
            ack = Ack(value.u8(0), frame, deadline)
            pump()
        } catch (_: IllegalArgumentException) {
            fail(now, retry = false)
            pump()
        }
    }

    private fun dispatch(frame: FeatureFrame) {
        val id = frame.header.requestId
        fun reply(type: FeatureFrameType, payload: ByteArray) {
            require(enqueue(type, payload, id) == FeatureStatus.OK)
        }
        when (frame.header.type) {
            FeatureFrameType.HEALTH -> {
                val address = gatt?.takeIf { phase == Phase.ACTIVE && isActiveGatt(it) && isBonded() }?.let { runCatching { it.device.address }.getOrNull() }
                val ok = address != null && HealthWatchSync.remote(context,this,address,frame.payload)
                reply(FeatureFrameType.HEALTH_REPLY,(if (ok) FeatureStatus.OK else FeatureStatus.DENIED).encode())
            }
            FeatureFrameType.FILTER_REQUEST -> {
                val peer = gatt?.takeIf { phase == Phase.ACTIVE && isActiveGatt(it) && isBonded() }?.device?.address
                val result = peer?.let { filterHandler?.invoke(it, sessionId, frame.payload) }
                reply(FeatureFrameType.FILTER_REPLY, result ?: FeatureStatus.UNAVAILABLE.encode())
            }
            FeatureFrameType.DIRECT_FILE_DROP -> {
                val current = gatt?.takeIf { phase == Phase.ACTIVE && isActiveGatt(it) && isBonded() }
                val wake = com.gw7.netbridge.wifidrop.WifiDropBleSignal.parseDirectBleWake(frame.payload)
                if (current != null && wake != null) {
                    val capturedSession = sessionId
                    com.gw7.netbridge.wifidrop.WifiDropService.startFromDirectBleTunnelWake(context, current.device, wake) {
                        phase == Phase.ACTIVE && gatt === current && isActiveGatt(current) && isBonded() &&
                            sessionId == capturedSession && agreed and FeatureMask.DIRECT_FILE_DROP != 0L
                    }
                }
            }
            FeatureFrameType.PHONE_BATTERY -> phoneBatteryHandler?.invoke(frame.phoneBattery(), frame.phoneBatteryCharging())
            FeatureFrameType.FIND -> reply(FeatureFrameType.FIND_RESULT,
                (findHandler?.invoke(frame.find()) ?: FeatureStatus.UNAVAILABLE).encode())
            FeatureFrameType.FIND_STOP -> findStopHandler?.invoke()
            FeatureFrameType.DISMISS -> reply(FeatureFrameType.DISMISS_ACK,
                (dismissHandler?.invoke(frame.dismiss()) ?: FeatureStatus.UNAVAILABLE).encode())
            FeatureFrameType.CLIPBOARD_PUSH -> {
                val clip = frame.clipboard(allowEmpty = true)
                val result = if (clip.part != null && !supportsParts) FeatureStatus.INVALID
                    else clipboardHandler?.invoke(clip) ?: FeatureStatus.UNAVAILABLE
                reply(FeatureFrameType.CLIPBOARD_ACK, result.encode())
            }
            FeatureFrameType.QUIET_STATE -> {
                val value = frame.quietState()
                val result = when {
                    value.workMode && value.sleepPowerSaving -> FeatureQuietAck(FeatureStatus.INVALID, false)
                    value.workMode && (agreed and FeatureMask.WORK_MODE) == 0L ->
                        FeatureQuietAck(FeatureStatus.UNAVAILABLE, false)
                    value.sleepPowerSaving && (agreed and FeatureMask.SLEEP_POWER_SAVING) == 0L ->
                        FeatureQuietAck(FeatureStatus.UNAVAILABLE, false)
                    else -> quietHandler?.invoke(value, id != 0)
                        ?: FeatureQuietAck(FeatureStatus.UNAVAILABLE, value.quietEnabled)
                }
                if (id != 0) reply(FeatureFrameType.QUIET_ACK, result.encode())
            }
            else -> {
                requests.expire(SystemClock.elapsedRealtime()).forEach { it(null) }
                requests.match(id, frame.header.type)?.invoke(frame)
            }
        }
    }

    private fun enqueue(type: FeatureFrameType, payload: ByteArray, id: Int, window: DispatchWindow? = null): FeatureStatus {
        if (phase != Phase.ACTIVE || txSequence > 0xffffffffL || !type.allows(fromWatch = true, mask = agreed)) {
            return FeatureStatus.UNAVAILABLE
        }
        val item = Outbound(type, payload, id, window)
        item.frame(1)
        val battery = type == FeatureFrameType.BATTERY
        if (battery && (batteryCompletion != null || SystemClock.elapsedRealtime() < nextBattery)) return FeatureStatus.BUSY
        val offered = if (type == FeatureFrameType.NOTIFICATION) {
            if (deferredRequest != null) return FeatureStatus.BUSY
            val current = transfer
            if (!tx.hasRoom(current != null) && current != null && !current.started &&
                current.frame.header.type == FeatureFrameType.NOTIFICATION
            ) {
                transfer = null
                txSequence--
                requests.remove(current.frame.header.requestId)?.invoke(null)
                tx.offer(item, inFlight = false)
            } else {
                tx.offer(item, inFlight = current != null,
                    evictMatch = { it.type == FeatureFrameType.NOTIFICATION },
                    onEvict = { requests.remove(it.requestId)?.invoke(null) })
            }
        } else {
            tx.offer(item, priority = type.response || type.finder, inFlight = transfer != null)
        }
        if (!offered) return FeatureStatus.BUSY
        return FeatureStatus.OK
    }

    private fun sendStatus(
        type: FeatureFrameType, payload: () -> ByteArray, completion: (FeatureStatus) -> Unit, window: DispatchWindow? = null
    ) {
        handler.post { sendRequest(type, payload, completion, window) { completion(it.status()) } }
    }

    private fun sendEvent(
        type: FeatureFrameType, payload: () -> ByteArray, completion: ((FeatureStatus) -> Unit)?, window: DispatchWindow? = null
    ) {
        handler.post {
            val status = submit(type, payload, 0, window)
            completion?.invoke(status)
            pump()
        }
    }

    private fun sendRequest(
        type: FeatureFrameType, payload: () -> ByteArray,
        failure: (FeatureStatus) -> Unit, window: DispatchWindow? = null, response: (FeatureFrame) -> Unit
    ) {
        val id = requests.reserve(checkNotNull(type.reply)) { frame ->
            if (frame == null) failure(FeatureStatus.FAILED) else response(frame)
        }
        if (id == null) {
            failure(FeatureStatus.BUSY)
            pump()
            return
        }
        val status = submit(type, payload, id, window)
        if (status != FeatureStatus.OK) {
            requests.remove(id)
            failure(status)
        }
        pump()
    }

    private fun submit(
        type: FeatureFrameType, payload: () -> ByteArray, id: Int, window: DispatchWindow?
    ): FeatureStatus = try {
        if (phase == Phase.IDLE && gatt != null) handshakeRequested = true
        if (window?.canStart?.invoke() == false) FeatureStatus.FAILED else enqueue(type, payload(), id, window)
    } catch (_: IllegalArgumentException) {
        FeatureStatus.INVALID
    }

    private fun pump() {
        handler.removeCallbacks(wake)
        val now = SystemClock.elapsedRealtime()
        requests.expire(now).forEach { it(null) }
        pending?.let { op ->
            if (now < op.deadline) {
                schedule(minOf(op.deadline, requests.deadline ?: Long.MAX_VALUE))
            } else if (onGattStalled != null && isActiveGatt(op.gatt)) {
                // Keep the old operation fenced until its GATT is closed. A missing callback
                // must not leave both the Feature Channel and KeepAlive blocked indefinitely.
                if (phase != Phase.ACTIVE && endpoints.size > 1 && !op.obsolete) {
                    val next = endpoints[(endpointIndex + 1) % endpoints.size]
                    nextAfterStall = op.gatt.device to next.input.instanceId
                }
                resetSession()
                Log.w("FeatureChannel", "GATT timeout: operation=${op.kind} obsolete=${op.obsolete}")
                onGattStalled.invoke(op.gatt)
            } else if (!op.obsolete) {
                fail(now)
                operationFinished()
            }
            return
        }
        val gatt = gatt ?: return
        if (!isActiveGatt(gatt) || !isBonded()) return

        discardUnsentTransfer(now)
        if (expired(now)) {
            fail(now)
            return
        }
        if (phase == Phase.IDLE && handshakeDeadline == null) {
            if (!handshakeRequested) return
            if (now < nextAttempt) { schedule(nextAttempt); return }
            // KeepAlive may still own GATT while its initial read and interval probe finish.
            if (!canWrite()) { schedule(now + FeatureLink.RETRY_MS); return }
            handshakeDeadline = now + FeatureLink.DEADLINE_MS
        }
        if (phase == Phase.ACTIVE && transfer == null) {
            while (true) {
                val item = tx.first ?: break
                tx.removeFirst()
                if (item.window?.canStart?.invoke() == false) {
                    requests.remove(item.requestId)?.invoke(null)
                    continue
                }
                if (txSequence > 0xffffffffL) {
                    fail(now)
                    return
                }
                transfer = Transfer(item.frame(txSequence), now + FeatureLink.TRANSFER_MS, window = item.window)
                txSequence++
                break
            }
        }

        val deadline = listOfNotNull(handshakeDeadline, transfer?.deadline, ack?.deadline,
            fragments.deadline, requests.deadline).minOrNull() ?: return
        schedule(deadline)
        if (now < retryNotBefore || !canWrite()) {
            schedule(minOf(deadline, maxOf(now + FeatureLink.RETRY_MS, retryNotBefore)))
            return
        }
        try {
            if (!subscribed) {
                subscribe(gatt, now, checkNotNull(handshakeDeadline), deadline)
                return
            }
            val nextAck = ack
            if (nextAck != null) {
                if (write(gatt, FeatureFragments.ack(nextAck.index), Kind.ACK, nextAck.deadline, now, nextAck)) {
                    ack = null
                } else {
                    schedule(minOf(deadline, nextRetryAt(now)))
                }
                return
            }
            if (phase == Phase.IDLE) {
                val payload = FeatureNegotiation.hello(supportedFeatures)
                val hello = FeatureFrame(FeatureHeader(FeatureFrameType.HELLO, 0, 0, payload.size), payload)
                transfer = Transfer(hello, checkNotNull(handshakeDeadline))
                phase = Phase.WAITING_READY
            }
            val current = transfer ?: return
            if (!current.charged) current.charged = txLimits.frame(current.frame.header, now)
            current.wide = supportsParts && current.frame.header.type == FeatureFrameType.CLIPBOARD_PUSH &&
                current.frame.header.size + 1 in 21..attCapacity
            val value = if (current.wide) byteArrayOf(0) + current.frame.bytes
                else FeatureFragments.value(current.frame.bytes, current.cursor.index)
            if (!current.charged || !write(gatt, value, Kind.WRITE, current.deadline, now)) {
                schedule(minOf(deadline, nextRetryAt(now)))
            } else if (!current.started) {
                current.started = true
                current.window?.onStarted?.invoke()
            }
        } catch (_: SecurityException) {
            fail(now, retry = false)
        }
    }

    private fun expired(now: Long) = listOfNotNull(handshakeDeadline, transfer?.deadline,
        fragments.deadline, ack?.deadline).any { now >= it }

    private fun discardUnsentTransfer(now: Long) {
        val current = transfer ?: return
        if (phase != Phase.ACTIVE) return
        val type = current.frame.header.type
        val cancelled = !current.started && current.window?.canStart?.invoke() == false
        val expiresUnsent = now >= current.deadline && (!current.started || current.firstFragmentRejected)
        // A rejected first write left the peer's sequence unchanged. Give a finder command the slot.
        val yieldsToFinder = current.firstFragmentRejected && !type.finder && tx.first?.type?.finder == true
        if (!cancelled && !expiresUnsent && !yieldsToFinder) return
        transfer = null
        retryNotBefore = 0
        txSequence--
        if (type == FeatureFrameType.BATTERY) {
            Log.d("WatchBattery", "Battery write deferred after GATT contention")
            finishBattery(FeatureStatus.BUSY)
        }
        requests.remove(current.frame.header.requestId)?.invoke(null)
        deferredRequest?.let {
            deferredRequest = null
            dispatch(it)
        }
    }

    private fun finishBattery(status: FeatureStatus) {
        val completion = batteryCompletion
        batteryCompletion = null
        completion?.invoke(status)
    }

    private fun nextRetryAt(now: Long): Long = if (attRateLimited) {
        attRateLimited = false
        maxOf(now + 5L, lastAttTxMs + 127L)
    } else {
        now + FeatureLink.RETRY_MS
    }

    private fun subscribe(gatt: BluetoothGatt, now: Long, opDeadline: Long, wakeDeadline: Long) {
        val output = checkNotNull(output)
        val descriptor = checkNotNull(output.getDescriptor(CCCD))
        if (!txLimits.att(2, now)) {
            attRateLimited = true
            schedule(minOf(wakeDeadline, nextRetryAt(now)))
            return
        }
        lastAttTxMs = now
        if (!gatt.setCharacteristicNotification(output, true)) {
            schedule(minOf(wakeDeadline, now + FeatureLink.RETRY_MS))
            return
        }
        val started = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
        if (started) pending = Operation(gatt, descriptor, Kind.SUBSCRIBE, opDeadline)
        else schedule(minOf(wakeDeadline, now + FeatureLink.RETRY_MS))
    }

    private fun write(gatt: BluetoothGatt, value: ByteArray, kind: Kind, deadline: Long, now: Long, ack: Ack? = null): Boolean {
        if (!txLimits.att(value.size, now, wideClipboard = kind == Kind.WRITE && transfer?.wide == true)) {
            attRateLimited = true
            return false
        }
        lastAttTxMs = now
        attRateLimited = false
        val input = checkNotNull(input)
        val started = if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeCharacteristic(input, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            input.value = value
            @Suppress("DEPRECATION")
            input.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(input)
        }
        if (started) pending = Operation(gatt, input, kind, minOf(deadline, now + FeatureLink.DEADLINE_MS), ack)
        return started
    }

    private fun schedule(at: Long) {
        handler.postDelayed(wake, (at - SystemClock.elapsedRealtime()).coerceAtLeast(1))
    }

    private fun isBonded() =
        runCatching { gatt?.device?.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)

    private fun fail(now: Long, retry: Boolean = true) {
        val tryAnotherEndpoint = phase != Phase.ACTIVE && endpoints.size > 1
        resetSession()
        val active = gatt?.takeIf(isActiveGatt) ?: return
        if (tryAnotherEndpoint) {
            output?.let { characteristic -> runCatching { active.setCharacteristicNotification(characteristic, false) } }
            val next = (endpointIndex + 1) % endpoints.size
            selectEndpoint(next)
            if (next != 0) {
                nextAttempt = now + FeatureLink.RETRY_MS
                schedule(nextAttempt)
                return
            }
        } else {
            handshakeRequested = subscribed || retry
        }
        if (!handshakeRequested) return
        nextAttempt = now + RECOVERY_DELAYS_MS[recoveryStep]
        recoveryStep = (recoveryStep + 1).coerceAtMost(RECOVERY_DELAYS_MS.lastIndex)
        schedule(nextAttempt)
    }

    private fun resetSession() {
        handler.removeCallbacks(wake)
        pending?.obsolete = true
        phase = Phase.IDLE
        agreed = 0
        sessionId++
        HealthWatchSync.disconnected(this)
        state.value = Connection()
        phoneBatteryHandler?.invoke(null, null)
        handshakeDeadline = null
        handshakeRequested = false
        transfer = null
        ack = null
        deferredRequest = null
        retryNotBefore = 0
        lastAttTxMs = 0
        attRateLimited = false
        fragments = FeatureFragments()
        rxSequence = FeatureReceiveSequence()
        txSequence = 1
        tx.clear()
        nextBattery = 0
        finishBattery(FeatureStatus.UNAVAILABLE)
        requests.clear().forEach { it(null) }
    }
}
