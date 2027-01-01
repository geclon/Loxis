package com.gw7.netbridge.ancs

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
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.gw7.netbridge.diagnostics.DiagnosticSection
import com.gw7.netbridge.diagnostics.WearDiagnosticLog
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.FeatureGattRetries
import com.gw7.netbridge.LinkPowerReason
import com.gw7.netbridge.R
import com.gw7.netbridge.diagnostics.AncsDiagnosticReason
import com.gw7.netbridge.getStringOrFallback
import com.gw7.netbridge.feature.WATCH_NOTIFICATION_ECHO_MARKER
import com.gw7.netbridge.map.PbapContactStore
import com.gw7.netbridge.map.RecipientHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AncsState(val label: String) {
    DISABLED("Disabled"), IDLE("Waiting for link"), CONNECTING("Connecting"),
    SUBSCRIBED("Subscribed"), UNAVAILABLE("Unavailable"), ERROR("Error")
}

@SuppressLint("MissingPermission")
internal class AncsClient private constructor(private val context: Context) {
    private enum class Phase { CONNECTING, DISCOVERING, WAITING_FOR_SERVICE, DATA_CCCD, NOTIFICATION_CCCD, READY }

    private sealed interface Request {
        val uid: Long? get() = null

        data class Notification(
            val event: AncsNotificationEvent,
            val alertOnFirstPost: Boolean,
            val receivedAtMillis: Long = System.currentTimeMillis(),
            val receivedElapsedMillis: Long = android.os.SystemClock.elapsedRealtime()
        ) : Request {
            override val uid: Long get() = event.uid
        }
        data class App(val appId: String) : Request
        data class Action(val tap: AncsTap, val clear: SwipeClear? = null) : Request {
            override val uid get() = tap.key.uid
            val actionId get() = tap.kind
        }
    }

    private data class SwipeClear(val peer: String, val member: AncsNotificationPoster.SwipeMember)

    private class Flight(val request: Request, val responseRetry: Boolean) {
        var obsolete = false
        var writeStarted = false
        var writeAcknowledged = false
        var response: ParseResult? = null
    }

    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val retries = FeatureGattRetries(handler, lock, TAG) { close(AncsState.ERROR) }
    val contacts = PbapContactStore(context)
    private val poster = AncsNotificationPoster(context) { title, recipient ->
        contacts.resolveContactPhoto(title, recipient)
    }
    private val iconStore = AncsAppIconStore.get(context)
    private val actionScope = AncsActionScope()
    private val policy = AncsNotificationStore.get(context)
    private val historySession = AncsHistorySession()
    private fun historyRemove(peer: String?, id: String) {
        if (peer != null) WearNotificationHistory.remove(context, peer, id)
    }

    /** Only return an actual selected bonded ANCS phone. After disconnect, offline reading is
     * allowed for the saved consenting peer only while Android still confirms its bond. */
    fun historyPeer(): String? = synchronized(lock) {
        try {
            val current = gatt?.device
            if (current != null) {
                return@synchronized current.address.takeIf {
                    phase == Phase.READY && current.bondState == BluetoothDevice.BOND_BONDED &&
                        policy.rulesForPhone(it) != null
                }?.uppercase(java.util.Locale.ROOT)
            }
            val saved = WearNotificationHistory.selectedPeer(context) ?: return@synchronized null
            // Do not confuse Bluetooth being disabled with removing a bond.
            val adapter = context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter
                ?: return@synchronized null
            if (!adapter.isEnabled) return@synchronized null
            when (adapter.getRemoteDevice(saved).bondState) {
                BluetoothDevice.BOND_BONDED -> saved
                BluetoothDevice.BOND_NONE -> { WearNotificationHistory.forget(context, saved); null }
                else -> null
            }
        } catch (_: SecurityException) { null } catch (_: IllegalArgumentException) { null }
    }
    private data class PolicySubject(val app: String, val event: AncsNotificationEvent)
    private val policySubjects = object : LinkedHashMap<Long, PolicySubject>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, PolicySubject>?) = size > 512
    }
    private var policyJob: Job? = null
    // Contains timestamps only; cleared on disconnect/eviction/removal.
    private val eventTimes = object : LinkedHashMap<Long, AncsEventTime>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, AncsEventTime>?) = size > 512
    }

    private val assembler = AncsDataSourceAssembler()
    private val pending = ArrayDeque<Request>()
    private val userDismissedUids = LinkedHashSet<Long>()
    private val appNames = object : LinkedHashMap<String, String>(MAX_APP_NAMES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_APP_NAMES
    }

    private val _state = MutableStateFlow(inactiveState())
    val state = _state.asStateFlow()
    private val _diagnosticReason = MutableStateFlow(
        if (isEnabled(context)) AncsDiagnosticReason.WAITING_FOR_BLE else AncsDiagnosticReason.DISABLED
    )
    val diagnosticReason = _diagnosticReason.asStateFlow()
    private val _activeNotificationCount = MutableStateFlow(0)
    val activeNotificationCount = _activeNotificationCount.asStateFlow()

    private var linkDevice: BluetoothDevice? = null
    private var onContactsNeeded: ((BluetoothDevice) -> Unit)? = null
    private var gatt: BluetoothGatt? = null
    private var phase: Phase? = null
        set(value) {
            if (field != value) Log.i(TAG, "phase=$field -> $value")
            field = value
        }
    private var controlPoint: BluetoothGattCharacteristic? = null
    private var notificationSource: BluetoothGattCharacteristic? = null
    private var dataSource: BluetoothGattCharacteristic? = null
    private var inFlight: Flight? = null
    private var setupTimeout: Runnable? = null
    private var serviceRediscovery: Runnable? = null
    private var serviceRediscoveryAttempts = 0
    private var requestTimeout: Runnable? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(connection: BluetoothGatt, status: Int, newState: Int) =
            dispatch(connection) {
                Log.i(TAG, "connection status=$status state=$newState")
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    close(AncsState.ERROR)
                } else if (newState == BluetoothProfile.STATE_CONNECTED && phase == Phase.CONNECTING) {
                    discover(connection)
                }
            }

        override fun onServiceChanged(connection: BluetoothGatt) = dispatch(connection) {
            if (phase == Phase.CONNECTING) return@dispatch
            Log.i(TAG, "service changed in phase=$phase")
            if (phase == Phase.WAITING_FOR_SERVICE || (phase == Phase.READY && inFlight == null)) {
                clearSession()
                discover(connection)
            } else {
                // Fence off callbacks from ATT operations using the invalidated database.
                close(AncsState.ERROR)
            }
        }

        override fun onServicesDiscovered(connection: BluetoothGatt, status: Int) = dispatch(connection) {
            if (phase != Phase.DISCOVERING) return@dispatch
            Log.i(TAG, "discovery status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                close(AncsState.ERROR)
                return@dispatch
            }
            val service = connection.getService(AncsProtocol.SERVICE_UUID)
            val source = service?.getCharacteristic(AncsProtocol.NOTIFICATION_SOURCE_UUID)
            val point = service?.getCharacteristic(AncsProtocol.CONTROL_POINT_UUID)
            val data = service?.getCharacteristic(AncsProtocol.DATA_SOURCE_UUID)
            if (source == null || point == null || data == null) {
                cancelSetupTimeout()
                phase = Phase.WAITING_FOR_SERVICE
                setState(AncsState.UNAVAILABLE)
                scheduleServiceRediscovery(connection)
                return@dispatch
            }
            cancelServiceRediscovery()
            serviceRediscoveryAttempts = 0
            notificationSource = source
            dataSource = data
            controlPoint = point
            phase = Phase.DATA_CCCD
            subscribeWithRetry(connection, data)
        }

        override fun onDescriptorWrite(connection: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            dispatch(connection) {
                if (descriptor.uuid != AncsProtocol.CCCD_UUID) return@dispatch
                val expectedSource = when (phase) {
                    Phase.DATA_CCCD -> AncsProtocol.DATA_SOURCE_UUID
                    Phase.NOTIFICATION_CCCD -> AncsProtocol.NOTIFICATION_SOURCE_UUID
                    else -> return@dispatch
                }
                if (descriptor.characteristic?.uuid != expectedSource) return@dispatch
                Log.i(TAG, "descriptor write status=$status phase=$phase")
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    retries.onCccdFailure(connection, status)
                    close(AncsState.ERROR, AncsDiagnosticReason.SUBSCRIPTION_FAILED)
                } else if (phase == Phase.DATA_CCCD) {
                    phase = Phase.NOTIFICATION_CCCD
                    subscribeWithRetry(connection, checkNotNull(notificationSource))
                } else {
                    cancelSetupTimeout()
                    actionScope.reset()
                    policy.selectPhone(connection.device.address)
                    if (runCatching { connection.device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)) {
                        WearNotificationHistory.selectPeer(context, connection.device.address)
                    }
                    phase = Phase.READY
                    observeCurrentPolicy(connection)
                    retries.resetRecovery()
                    setState(AncsState.SUBSCRIBED)
                    onContactsNeeded?.invoke(connection.device)
                    sendNextRequest()
                }
            }

        override fun onCharacteristicChanged(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                receive(connection, characteristic, value.copyOf())
            }
        }

        @Deprecated("Deprecated in Android API 33")
        override fun onCharacteristicChanged(connection: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            // API 33+ can dispatch both overloads for the same notification.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                characteristic.value?.copyOf()?.let { receive(connection, characteristic, it) }
            }
        }

        override fun onCharacteristicWrite(
            connection: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) = dispatch(connection) {
            if (characteristic !== controlPoint || phase != Phase.READY) return@dispatch
            val flight = inFlight ?: return@dispatch
            if (!flight.writeStarted) return@dispatch
            Log.i(TAG, "control point write status=$status")
            if (flight.request is Request.Action && flight.request.clear == null &&
                status == BluetoothGatt.GATT_SUCCESS && actionScope.current(flight.request.tap.key)) {
                android.widget.Toast.makeText(context,
                    context.getStringOrFallback(R.string.ancs_action_sent, "Sent to iPhone"),
                    android.widget.Toast.LENGTH_SHORT).show()
            }
            if (flight.request is Request.Action || status != BluetoothGatt.GATT_SUCCESS) {
                finishRequest(flight, null, retryResponse = status != BluetoothGatt.GATT_SUCCESS)
            } else {
                flight.writeAcknowledged = true
                flight.response?.let { finishRequest(flight, it) }
            }
        }
    }

    fun start(device: BluetoothDevice, onContactsNeeded: ((BluetoothDevice) -> Unit)? = null) = synchronized(lock) {
        if (!isEnabled(context)) {
            stop()
            return@synchronized
        }
        this.onContactsNeeded = onContactsNeeded
        if (linkDevice == device && gatt != null &&
            _state.value != AncsState.ERROR && _state.value != AncsState.UNAVAILABLE
        ) return@synchronized
        if (linkDevice == device) retries.cancelRecovery() else retries.resetRecovery()
        close(AncsState.IDLE)
        linkDevice = device
        connect(device)
    }

    private fun connect(device: BluetoothDevice) {
        try {
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                linkDevice = null
                setState(AncsState.UNAVAILABLE)
                return
            }
            setState(AncsState.CONNECTING)
            phase = Phase.CONNECTING
            val connection = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (connection == null) {
                close(AncsState.ERROR)
            } else {
                gatt = connection
                armSetupTimeout(connection)
            }
        } catch (_: SecurityException) {
            close(AncsState.ERROR)
        } catch (_: IllegalArgumentException) {
            close(AncsState.ERROR)
        }
    }

    fun stop() = synchronized(lock) {
        linkDevice = null
        onContactsNeeded = null
        retries.resetRecovery()
        close(inactiveState())
    }

    fun currentPhone(): BluetoothDevice? = synchronized(lock) { linkDevice }

    fun unresolvedContactNames(device: BluetoothDevice): List<String> = synchronized(lock) {
        if (linkDevice == device) poster.unresolvedSenders() else emptyList()
    }

    fun refreshRecipients(device: BluetoothDevice) = synchronized(lock) {
        if (linkDevice == device) poster.refreshRecipients { contacts.cachedRecipient(it, device.address) }
    }

    fun postDebugImessage(uid: Long, sender: String, message: String, appName: String, recipient: RecipientHandle?) =
        postDebugNotification(
            uid = uid,
            bundleId = AncsNotificationPoster.IMESSAGE,
            appName = appName,
            sender = sender,
            message = message,
            categoryId = AncsCategoryId.SOCIAL.id,
            recipient = recipient
        )

    fun postDebugNotification(
        uid: Long,
        bundleId: String,
        appName: String,
        sender: String,
        message: String,
        categoryId: Int = AncsCategoryId.SOCIAL.id,
        recipient: RecipientHandle? = null
    ) = synchronized(lock) {
        val flags = AncsEventFlags(AncsEventFlags.NEGATIVE_ACTION or AncsEventFlags.POSITIVE_ACTION)
        val event = AncsNotificationEvent(AncsEventId.ADDED, flags, categoryId, 1, uid)
        val cachedIcon = iconStore.getCachedIcon(bundleId)
        val resolvedRecipient = if (bundleId == AncsNotificationPoster.IMESSAGE) {
            recipient ?: contacts.cachedRecipient(sender, linkDevice?.address)
        } else {
            recipient
        }
        poster.postOrUpdate(
            event = event,
            appId = bundleId,
            appDisplayName = appName,
            title = sender,
            message = message,
            cachedIcon = cachedIcon,
            recipient = resolvedRecipient
        )
        _activeNotificationCount.value = poster.activeCount
    }

    fun replyTarget(uid: Long, token: String): Pair<AncsNotificationPoster.ReplyTarget, BluetoothDevice?>? = synchronized(lock) {
        poster.replyTarget(uid, token)?.let { it to linkDevice }
    }

    fun completeReply(token: String, text: String, failure: String?) = synchronized(lock) {
        poster.completeReply(token, text, failure)
    }

    private fun observeCurrentPolicy(connection: BluetoothGatt) {
        policyJob?.cancel()
        policyJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            policy.notificationRules.collect {
                synchronized(lock) {
                    if (gatt !== connection || phase != Phase.READY) return@synchronized
                    val current = policy.rulesForPhone(connection.device.address) ?: return@synchronized
                    val revoked = policySubjects.filterValues { (app, event) ->
                        !current.allows(event.categoryId, event.eventFlags, app)
                    }.keys.toList()
                    for (uid in revoked) {
                        historySession.forget(uid) { historyRemove(connection.device.address, it) }
                        policySubjects.remove(uid)
                        actionScope.forget(uid)
                        pending.removeAll { it.uid == uid }
                        obsoleteAttributes(uid)
                        if (uid !in userDismissedUids) poster.cancel(uid)
                        TelegramWearBridge.remove(uid)
                    }
                    if (revoked.isNotEmpty()) {
                        _activeNotificationCount.value = poster.activeCount
                        sendNextRequest()
                    }
                }
            }
        }
    }

    private fun eligible(tap: AncsTap): AncsNotificationPoster.Offered? {
        if (!isEnabled(context) || phase != Phase.READY || !actionScope.current(tap.key)) return null
        val offered = poster.offered(tap) ?: return null
        val peer = try { gatt?.device?.address } catch (_: SecurityException) { null } ?: return null
        val rules = policy.rulesForPhone(peer) ?: return null
        return offered.takeIf { tap.kind == AncsTap.LOCAL || rules.allows(it.category, it.flags, it.appId) }
    }

    // The card no longer exists at dispatch time. Its immutable snapshot is valid only
    // for the same live peer, policy subject and unconsumed notification revision.
    private fun eligibleClear(clear: SwipeClear): Boolean {
        val member = clear.member
        if (!isEnabled(context) || phase != Phase.READY || !actionScope.current(member.key) ||
            !isSwipeClearAction(member.appId, member.category, member.flags, member.negativeLabel)) return false
        val device = gatt?.device ?: return false
        if (!runCatching { device.address == clear.peer && device.bondState == BluetoothDevice.BOND_BONDED }
                .getOrDefault(false)) return false
        val subject = policySubjects[member.key.uid] ?: return false
        return subject.app == member.appId && subject.event.categoryId == member.category &&
            subject.event.eventFlags == member.flags &&
            policy.rulesForPhone(clear.peer)?.allows(member.category, member.flags, member.appId) == true
    }

    fun confirmationLabel(tap: AncsTap): String? = synchronized(lock) {
        eligible(tap)?.takeUnless { it.call }?.label
    }

    fun handleTap(tap: AncsTap, confirmed: Boolean): Boolean = synchronized(lock) {
        val offered = eligible(tap) ?: return@synchronized false
        if (tap.kind == AncsTap.LOCAL) {
            val dismissed = poster.onUserDismissedAll(tap.key.uid)
            val peer = runCatching { gatt?.device?.address }.getOrNull()
            for (member in dismissed) {
                // A newer ADDED can already be reading attributes for a reused numeric UID.
                // Hiding an older member must not suppress that replacement.
                if (!actionScope.current(member.key)) continue
                val uid = member.key.uid
                eventTimes.remove(uid)
                userDismissedUids.add(uid)
                pending.removeAll { it.uid == uid }
                obsoleteAttributes(uid)
                val clear = peer?.let { SwipeClear(it, member) }
                val negative = AncsTap(member.key, AncsProtocol.ACTION_ID_NEGATIVE)
                if (clear != null && eligibleClear(clear) && makePendingRoom() && actionScope.reserve(negative)) {
                    pending.addFirst(Request.Action(negative, clear))
                } else {
                    actionScope.forget(uid)
                    policySubjects.remove(uid)
                }
            }
            while (userDismissedUids.size > AncsNotificationPoster.MAX_ACTIVE + TelegramWearBridge.MAX_EVENTS)
                userDismissedUids.remove(userDismissedUids.first())
            _activeNotificationCount.value = poster.activeCount
            sendNextRequest()
            return@synchronized dismissed.isNotEmpty()
        }
        if ((!offered.call && !confirmed) || !makePendingRoom() || !actionScope.reserve(tap)) return@synchronized false
        pending.addFirst(Request.Action(tap))
        sendNextRequest()
        true
    }

    private fun inactiveState() = if (isEnabled(context)) AncsState.IDLE else AncsState.DISABLED

    private fun setState(next: AncsState, errorReason: AncsDiagnosticReason = AncsDiagnosticReason.GATT_ERROR) {
        if (_state.value != next) Log.i(TAG, "state=${_state.value} -> $next")
        _state.value = next
        _diagnosticReason.value = when (next) {
            AncsState.DISABLED -> AncsDiagnosticReason.DISABLED
            AncsState.IDLE, AncsState.CONNECTING -> AncsDiagnosticReason.WAITING_FOR_BLE
            AncsState.SUBSCRIBED -> AncsDiagnosticReason.OK
            AncsState.UNAVAILABLE -> AncsDiagnosticReason.SERVICE_UNAVAILABLE
            AncsState.ERROR -> errorReason
        }
        WearDiagnosticLog.bridgeState(DiagnosticSection.ANCS, "state=$next reason=${_diagnosticReason.value}")
    }

    private fun dispatch(connection: BluetoothGatt, action: () -> Unit) {
        handler.post {
            synchronized(lock) {
                if (gatt !== connection) return@synchronized
                try {
                    action()
                } catch (_: SecurityException) {
                    close(AncsState.ERROR)
                }
            }
        }
    }

    private fun discover(connection: BluetoothGatt) {
        phase = Phase.DISCOVERING
        setState(AncsState.CONNECTING)
        armSetupTimeout(connection)
        if (!connection.discoverServices()) close(AncsState.ERROR)
    }

    private fun scheduleServiceRediscovery(connection: BluetoothGatt) {
        val delay = SERVICE_REDISCOVERY_DELAYS_MS.getOrNull(serviceRediscoveryAttempts) ?: return
        val task = object : Runnable {
            override fun run() = synchronized(lock) {
                if (serviceRediscovery !== this || gatt !== connection || phase != Phase.WAITING_FOR_SERVICE) {
                    return@synchronized
                }
                serviceRediscovery = null
                serviceRediscoveryAttempts++
                try {
                    discover(connection)
                } catch (_: SecurityException) {
                    close(AncsState.ERROR)
                }
            }
        }
        serviceRediscovery = task
        handler.postDelayed(task, delay)
    }

    private fun cancelServiceRediscovery() {
        serviceRediscovery?.let(handler::removeCallbacks)
        serviceRediscovery = null
    }

    private fun subscribeWithRetry(connection: BluetoothGatt, source: BluetoothGattCharacteristic) =
        retries.write(
            attempt = { subscribe(connection, source) },
            onStarted = {},
            onRejected = {
                retries.onCccdFailure(connection)
                close(AncsState.ERROR, AncsDiagnosticReason.SUBSCRIPTION_FAILED)
            }
        )

    @Suppress("DEPRECATION")
    private fun subscribe(connection: BluetoothGatt, source: BluetoothGattCharacteristic): Boolean {
        val cccd = source.getDescriptor(AncsProtocol.CCCD_UUID) ?: return false
        if (!connection.setCharacteristicNotification(source, true)) return false
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            connection.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
        } else {
            cccd.setValue(value) && connection.writeDescriptor(cccd)
        }
    }

    private fun receive(
        connection: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        bytes: ByteArray
    ) = dispatch(connection) {
        when {
            characteristic === notificationSource -> {
                if (phase == Phase.NOTIFICATION_CCCD || phase == Phase.READY) {
                    AncsNotificationEvent.parse(bytes)?.let(::handleEvent)
                }
            }
            characteristic === dataSource -> {
                val flight = inFlight ?: return@dispatch
                if (!flight.writeStarted || flight.request is Request.Action || flight.response != null) return@dispatch
                val result = assembler.feed(bytes, ignoreMismatchedPrefix = true)
                if (result != ParseResult.Incomplete) {
                    flight.response = result
                    if (flight.writeAcknowledged) finishRequest(flight, result)
                }
            }
        }
    }

    private fun handleEvent(event: AncsNotificationEvent) {
        val historyPeer = gatt?.device?.let { phone ->
            phone.address.takeIf { phase == Phase.READY && runCatching {
                phone.bondState == BluetoothDevice.BOND_BONDED
            }.getOrDefault(false) && policy.rulesForPhone(it) != null }
        }
        val consent = historyPeer?.let { WearNotificationHistory.consentToken(context, it) }
        historySession.receive(event, System.currentTimeMillis(), consent) { historyRemove(historyPeer, it) }
        // Repeated Removed is a no-op; do not cancel an unrelated reused Android notification ID.
        if (event.eventId == AncsEventId.REMOVED && actionScope.key(event.uid) == null &&
            policySubjects[event.uid] == null && event.uid !in userDismissedUids) return
        policySubjects.remove(event.uid)
        val isIncomingCall = event.categoryId == AncsCategoryId.INCOMING_CALL.id
        BleCentralKeepAliveService.notifyActivity(if (isIncomingCall) LinkPowerReason.CALL else LinkPowerReason.ANCS)
        if (event.eventId == AncsEventId.REMOVED) {
            BleCentralKeepAliveService.notifyIncomingCallRemoved(event.uid)
        } else if (isIncomingCall && !event.eventFlags.has(AncsEventFlags.PRE_EXISTING)) {
            BleCentralKeepAliveService.notifyIncomingCall(event.uid)
        }
        if (isIncomingCall || event.categoryId == AncsCategoryId.MISSED_CALL.id) {
            com.gw7.netbridge.calls.CallEventLogStore.get(context).recordFromAncs(event)
        }
        Log.i(TAG, "eventId=${event.eventId.id} flags=${event.eventFlags.bits} categoryId=${event.categoryId}")
        val alertOnFirstPost = if (event.eventId == AncsEventId.MODIFIED &&
            !event.eventFlags.has(AncsEventFlags.SILENT) && !event.eventFlags.has(AncsEventFlags.PRE_EXISTING)
        ) {
            val current = inFlight?.request as? Request.Notification
            (current != null && current.uid == event.uid && current.alertOnFirstPost) ||
                pending.any { it is Request.Notification && it.uid == event.uid && it.alertOnFirstPost }
        } else {
            event.shouldAlert
        }
        pending.removeAll { it.uid == event.uid }
        if (event.eventId == AncsEventId.REMOVED) {
            actionScope.forget(event.uid)
            eventTimes.remove(event.uid)
        } else {
            actionScope.advance(event.uid)
            if (event.eventId == AncsEventId.ADDED) eventTimes.remove(event.uid)
            // Invalidate the displayed preview and old labels immediately, even if reading fails.
            if (event.eventId == AncsEventId.MODIFIED) {
                poster.invalidateRevision(event.uid)
                TelegramWearBridge.remove(event.uid)
                _activeNotificationCount.value = poster.activeCount
            }
        }
        obsoleteAttributes(event.uid)
        val alreadyHidden = event.eventId != AncsEventId.MODIFIED && userDismissedUids.remove(event.uid)
        if (event.eventId == AncsEventId.REMOVED) {
            TelegramWearBridge.remove(event.uid)
            // A successful clear echoes Removed. Its local mirror was already discarded;
            // a raw UID fallback here could collide with an unrelated conversation card.
            if (!alreadyHidden) poster.cancel(event.uid)
            _activeNotificationCount.value = poster.activeCount
            sendNextRequest()
            return
        }
        if (event.uid !in userDismissedUids) {
            poster.updateDismissibility(event)
            val preExisting = event.eventFlags.has(AncsEventFlags.PRE_EXISTING)
            if (makePendingRoom(allowEvictLive = !preExisting)) {
                val firstLowerPriority = pending.indexOfFirst {
                    it is Request.App ||
                        (!preExisting && it is Request.Notification && it.event.eventFlags.has(AncsEventFlags.PRE_EXISTING))
                }
                val index = if (firstLowerPriority == -1) pending.size else firstLowerPriority
                pending.add(index, Request.Notification(event, alertOnFirstPost))
            } else {
                Log.i(TAG, "notification queue full")
            }
        }
        sendNextRequest()
    }

    private fun obsoleteAttributes(uid: Long) {
        val flight = inFlight ?: return
        if (flight.request.uid != uid || flight.request !is Request.Notification) return
        if (flight.writeStarted) flight.obsolete = true
        else clearFlight()
    }

    private fun makePendingRoom(allowEvictLive: Boolean = true): Boolean {
        if (pending.size < MAX_PENDING) return true
        val optional = pending.indexOfFirst { it is Request.App }
        val replay = pending.indexOfFirst {
            it is Request.Notification && it.event.eventFlags.has(AncsEventFlags.PRE_EXISTING)
        }
        val index = when {
            optional != -1 -> optional
            replay != -1 -> replay
            allowEvictLive -> pending.indexOfFirst { it is Request.Notification }
            else -> -1
        }
        if (index == -1) return false
        pending.removeAt(index)
        Log.i(TAG, "evicted queued request at capacity")
        return true
    }

    private fun sendNextRequest() {
        if (phase != Phase.READY || inFlight != null) return
        val request = pending.removeFirstOrNull() ?: return
        sendRequest(request, responseRetry = false)
    }

    private fun sendRequest(request: Request, responseRetry: Boolean) {
        val connection = checkNotNull(gatt)
        val point = checkNotNull(controlPoint)
        val command = when (request) {
            is Request.Notification -> {
                val uid = request.event.uid
                // A malformed/unsupported extended read gets only the existing one retry, using the base fields.
                val ids = AncsProtocol.notificationAttributeIds(request.event.eventFlags, legacy = responseRetry)
                assembler.expectNotificationAttributes(uid, ids)
                buildGetNotificationAttributesCommand(uid, requestedAttrIds = ids)
            }
            is Request.App -> {
                assembler.expectAppAttributes(request.appId, AncsProtocol.APP_ATTRIBUTE_IDS)
                buildGetAppAttributesCommand(request.appId)
            }
            is Request.Action -> buildPerformNotificationActionCommand(request.uid, request.actionId)
        }
        val flight = Flight(request, responseRetry)
        inFlight = flight
        retries.write(
            retryRejected = request !is Request.Action,
            attempt = {
                val allowed = request !is Request.Action ||
                    (gatt === connection && (request.clear?.let(::eligibleClear) ?: (eligible(request.tap) != null)) &&
                        actionScope.consume(request.tap))
                allowed && writeControlPoint(connection, point, command)
            },
            onStarted = {
                flight.writeStarted = true
                val timeout = Runnable {
                    synchronized(lock) {
                        if (inFlight !== flight) return@synchronized
                        Log.i(
                            TAG,
                            "request timeout acknowledged=${flight.writeAcknowledged} " +
                                "partial=${assembler.hasPartialResponse} retry=${flight.responseRetry}"
                        )
                        // An outstanding ATT write cannot be matched to a later write callback.
                        if (!flight.writeAcknowledged) close(AncsState.ERROR)
                        else finishRequest(flight, null, retryResponse = true)
                    }
                }
                requestTimeout = timeout
                handler.postDelayed(timeout, REQUEST_TIMEOUT_MS)
            },
            onRejected = { finishRequest(flight, null) }
        )
    }

    @Suppress("DEPRECATION")
    private fun writeControlPoint(
        connection: BluetoothGatt,
        point: BluetoothGattCharacteristic,
        command: ByteArray
    ): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        connection.writeCharacteristic(point, command, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
            BluetoothStatusCodes.SUCCESS
    } else {
        point.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        point.setValue(command) && connection.writeCharacteristic(point)
    }

    private fun finishRequest(flight: Flight, result: ParseResult?, retryResponse: Boolean = false) {
        clearFlight()
        if (!flight.obsolete) {
            if (result is ParseResult.Error) Log.i(TAG, "malformed data source response")
            if (flight.request is Request.Notification && !flight.responseRetry &&
                (retryResponse || result is ParseResult.Error)
            ) {
                Log.i(TAG, "retrying notification attributes")
                sendRequest(flight.request, responseRetry = true)
                return
            }
            complete(flight.request, result)
        }
        sendNextRequest()
    }

    private fun complete(request: Request, result: ParseResult?) {
        when (request) {
            is Request.Notification -> {
                if (result !is ParseResult.NotificationAttributes) return
                val peer = gatt?.device?.address ?: return
                val evt = request.event
                if (actionScope.key(evt.uid) == null || !isEnabled(context)) return
                val rules = policy.rulesForPhone(peer) ?: return
                val echo = isWatchNotificationEcho(result)
                val allowed = !echo && rules.allows(evt.categoryId, evt.eventFlags, result.appId)
                if (!echo) policy.observeApp(result.appId, phoneAddress = peer)
                if (allowed) policySubjects[evt.uid] = PolicySubject(result.appId, evt)
                if (!allowed ||
                    result.appId == TelegramWearBridge.IOS_BUNDLE && TelegramWearBridge.suppressIfInstalled(
                        context, request.event.uid, result.title, result.message
                    )
                ) {
                    historySession.forget(evt.uid) { historyRemove(peer, it) }
                    poster.cancel(request.event.uid)
                    _activeNotificationCount.value = poster.activeCount
                    return
                }
                val cachedName = appNames[result.appId]
                post(request, result, cachedName.orEmpty())
                if (cachedName == null && canFetchAppName(result.appId) && pending.size < MAX_PENDING &&
                    pending.none { it is Request.App && it.appId == result.appId }
                ) {
                    pending.addLast(Request.App(result.appId))
                }
            }
            is Request.App -> {
                val name = (result as? ParseResult.AppAttributes)?.displayName
                appNames[request.appId] = name.orEmpty()
                if (!name.isNullOrBlank()) {
                    gatt?.device?.address?.let { policy.observeApp(request.appId, name, it) }
                    poster.updateAppNameIfActive(request.appId, name)
                }
            }
            is Request.Action -> if (request.clear != null && actionScope.current(request.tap.key)) {
                actionScope.forget(request.uid)
                policySubjects.remove(request.uid)
            }
        }
    }

    private fun canFetchAppName(appId: String): Boolean =
        appId.isNotEmpty() && '\u0000' !in appId && appId.encodeToByteArray().size <= MAX_ATT_VALUE_LENGTH - 3

    private fun isWatchNotificationEcho(attributes: ParseResult.NotificationAttributes): Boolean =
        attributes.appId.equals("com.gw7.netbridge", ignoreCase = true) ||
            attributes.appId.equals("com.loxis.app", ignoreCase = true) ||
            WATCH_NOTIFICATION_ECHO_MARKER in attributes.message ||
            WATCH_NOTIFICATION_ECHO_MARKER in attributes.title ||
            (attributes.appId.contains("livecontainer", ignoreCase = true) &&
                attributes.message in WATCH_NOTIFICATION_DEFAULT_BODIES)

    private fun post(
        request: Request.Notification,
        attributes: ParseResult.NotificationAttributes,
        appName: String
    ) {
        val appId = attributes.appId
        val key = actionScope.key(request.uid) ?: return
        val time = eventTimes[request.uid]?.updated(attributes.date) ?:
            AncsEventTime.from(attributes.date, request.receivedAtMillis, request.receivedElapsedMillis)
        eventTimes[request.uid] = time
        val rules = gatt?.device?.address?.let(policy::rulesForPhone) ?: return
        val silent = rules.options.respectWatchDnd && !isProtectedAncsCall(request.event.categoryId) &&
            runCatching { context.getSystemService(android.app.NotificationManager::class.java)?.currentInterruptionFilter }
                .getOrNull() in setOf(android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                    android.app.NotificationManager.INTERRUPTION_FILTER_NONE, android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS)

        val cachedIcon = iconStore.getCachedIcon(appId)
        val recipient = if (appId == AncsNotificationPoster.IMESSAGE) {
            contacts.cachedRecipient(attributes.title, linkDevice?.address)
        } else null
        val posted = poster.postOrUpdate(
            request.event, appId, appName, attributes.title, attributes.message, cachedIcon,
            request.alertOnFirstPost && !silent, recipient, subtitle = attributes.subtitle,
            actionKey = key, positiveActionLabel = attributes.positiveActionLabel,
            negativeActionLabel = attributes.negativeActionLabel, eventTime = time
        )
        _activeNotificationCount.value = poster.activeCount
        val history = historySession.ticket(request.uid)
        if (history != null) {
            val peer = gatt?.device?.address
            if (!posted) historySession.forget(request.uid) { historyRemove(peer, it) }
            else if (peer != null && actionScope.current(key) &&
                runCatching { gatt?.device?.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)) {
                policy.forSelectedPhone(peer) {
                    val e = request.event
                    if (policy.rulesForPhone(peer)?.allows(e.categoryId, e.eventFlags, appId) == true) {
                        // ANCS Date is a local timestamp with no offset. This history explicitly
                        // displays watch receipt time; a Modify never starts a fresh 48h window.
                        WearNotificationHistory.record(context, peer, history.id, appId, e.categoryId,
                            history.receivedAt, e.eventFlags.bits, history.consent)
                    }
                }
            }
        }
        if (!posted) {
            Log.w(TAG, "Dropped ANCS notification (canPost=${AncsNotificationPoster.canPostNotifications(context)})")
        } else if (cachedIcon == null) {
            iconStore.fetchIconAsync(appId) { bitmap ->
                synchronized(lock) {
                    val now = gatt?.device?.address?.let(policy::rulesForPhone)
                    if (isEnabled(context) && actionScope.current(key) &&
                        now?.allows(request.event.categoryId, request.event.eventFlags, appId) == true)
                        poster.updateIconIfActive(appId, bitmap)
                }
            }
        }
    }

    private fun armSetupTimeout(connection: BluetoothGatt) {
        cancelSetupTimeout()
        val timeout = Runnable {
            synchronized(lock) {
                if (gatt === connection) {
                    Log.i(TAG, "setup timeout phase=$phase")
                    close(AncsState.ERROR)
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

    private fun clearFlight() {
        retries.cancelWrite()
        requestTimeout?.let { handler.removeCallbacks(it) }
        requestTimeout = null
        inFlight = null
        assembler.reset()
    }

    private fun clearSession() {
        cancelServiceRediscovery()
        BleCentralKeepAliveService.notifyAncsSessionEnded()
        clearFlight()
        pending.clear()
        actionScope.reset()
        policyJob?.cancel()
        policyJob = null
        policySubjects.clear()
        historySession.reset()
        eventTimes.clear()
        userDismissedUids.clear()
        appNames.clear()
        TelegramWearBridge.clear()
        controlPoint = null
        notificationSource = null
        dataSource = null
        poster.cancelAllForSession()
        _activeNotificationCount.value = 0
    }

    private fun close(nextState: AncsState, errorReason: AncsDiagnosticReason = AncsDiagnosticReason.GATT_ERROR) {
        val connection = gatt
        gatt = null
        phase = null
        serviceRediscoveryAttempts = 0
        cancelSetupTimeout()
        if (connection != null) {
            // Close even if the connect permission was revoked before disconnect.
            runCatching { connection.disconnect() }
            runCatching { connection.close() }
        }
        clearSession()
        setState(nextState, errorReason)
        if (nextState == AncsState.ERROR) {
            retries.recover {
                val device = linkDevice
                if (device != null && isEnabled(context)) connect(device)
                else stop()
            }
        }
    }

    companion object {
        private const val TAG = "AncsClient"
        const val ENABLED_KEY = "ancs_enabled"
        private const val MAX_PENDING = 128
        private const val MAX_APP_NAMES = 64
        private const val MAX_ATT_VALUE_LENGTH = 512
        private const val REQUEST_TIMEOUT_MS = 3_000L
        private const val SETUP_TIMEOUT_MS = 10_000L
        private val SERVICE_REDISCOVERY_DELAYS_MS = longArrayOf(3_000L, 8_000L)
        private val WATCH_NOTIFICATION_DEFAULT_BODIES = setOf(
            // en
            "New notification on Watch",
            "New message on Watch",
            "Call notification on Watch",
            "Alarm went off on Watch",
            "New health notification on Watch",
            // uk
            "Нове сповіщення на Watch",
            "Нове повідомлення на Watch",
            "Сповіщення про дзвінок на Watch",
            "Спрацював будильник на Watch",
            "Нове сповіщення про здоров’я на Watch",
            // de
            "Neue Benachrichtigung auf der Watch",
            "Neue Nachricht auf der Watch",
            "Anrufbenachrichtigung auf der Watch",
            "Wecker auf der Watch ausgelöst",
            "Neue Gesundheitsbenachrichtigung auf der Watch",
            // es
            "Nueva notificación en el Watch",
            "Nuevo mensaje en el Watch",
            "Notificación de llamada en el Watch",
            "Alarma activada en el Watch",
            "Nueva notificación de salud en el Watch",
            // fr
            "Nouvelle notification sur la Watch",
            "Nouveau message sur la Watch",
            "Notification d'appel sur la Watch",
            "Alarme déclenchée sur la Watch",
            "Nouvelle notification Santé sur la Watch",
            // pl
            "Nowe powiadomienie na zegarku",
            "Nowa wiadomość na zegarku",
            "Powiadomienie o połączeniu na zegarku",
            "Alarm włączył się na zegarku",
            "Nowe powiadomienie o zdrowiu na zegarku"
        )
        private var instance: AncsClient? = null

        fun preferences(context: Context): SharedPreferences =
            context.getSharedPreferences("ancs", Context.MODE_PRIVATE)

        fun isEnabled(context: Context): Boolean = preferences(context).getBoolean(ENABLED_KEY, true)

        @Synchronized
        fun get(context: Context): AncsClient =
            instance ?: AncsClient(checkNotNull(context.applicationContext)).also { instance = it }

        internal fun createForTest(context: Context): AncsClient = AncsClient(context)
    }
}
