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
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.FeatureGattRetries
import com.gw7.netbridge.LinkPowerReason
import com.gw7.netbridge.diagnostics.AncsDiagnosticReason
import com.gw7.netbridge.feature.WATCH_NOTIFICATION_ECHO_MARKER
import com.gw7.netbridge.map.PbapContactStore
import com.gw7.netbridge.map.RecipientHandle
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
            val alertOnFirstPost: Boolean
        ) : Request {
            override val uid: Long get() = event.uid
        }
        data class App(val appId: String) : Request
        data class Action(override val uid: Long, val actionId: Int, val requiresDismissible: Boolean = true) : Request
    }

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
            setupWrite { subscribe(connection, data) }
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
                    close(AncsState.ERROR, AncsDiagnosticReason.SUBSCRIPTION_FAILED)
                } else if (phase == Phase.DATA_CCCD) {
                    phase = Phase.NOTIFICATION_CCCD
                    setupWrite { subscribe(connection, checkNotNull(notificationSource)) }
                } else {
                    cancelSetupTimeout()
                    phase = Phase.READY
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
        retries.resetRecovery()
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

    fun dismissOnPhone(uid: Long) = synchronized(lock) {
        val dismissed = poster.onUserDismissedAll(uid)
        if (dismissed.isEmpty()) return@synchronized
        _activeNotificationCount.value = poster.activeCount
        for ((targetUid, dismissible) in dismissed) {
            queueDismissal(targetUid, dismissible, requiresDismissible = true)
        }
    }

    fun acceptOnPhone(uid: Long) = synchronized(lock) {
        if (!poster.onCallAccepted(uid)) return@synchronized
        _activeNotificationCount.value = poster.activeCount
        pending.removeAll { it.uid == uid }
        obsoleteAttributes(uid)
        if (phase == Phase.READY && gatt != null) {
            if (!makePendingRoom()) pending.removeLast()
            pending.addFirst(Request.Action(uid, AncsProtocol.ACTION_ID_POSITIVE, requiresDismissible = false))
        }
        sendNextRequest()
    }

    fun performNegativeAction(uid: Long) = synchronized(lock) {
        if (uid !in 0..0xFFFF_FFFFL || phase != Phase.READY || gatt == null || uid in userDismissedUids) {
            return@synchronized
        }
        queueDismissal(uid, sendAction = true, requiresDismissible = false)
    }

    private fun queueDismissal(uid: Long, sendAction: Boolean, requiresDismissible: Boolean) {
        userDismissedUids.add(uid)
        if (userDismissedUids.size > AncsNotificationPoster.MAX_ACTIVE + TelegramWearBridge.MAX_EVENTS) {
            userDismissedUids.remove(userDismissedUids.first())
        }
        pending.removeAll { it.uid == uid }
        obsoleteAttributes(uid)
        if (sendAction && phase == Phase.READY && gatt != null) {
            if (!makePendingRoom()) pending.removeLast()
            pending.addFirst(Request.Action(uid, AncsProtocol.ACTION_ID_NEGATIVE, requiresDismissible))
        }
        sendNextRequest()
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

    private fun setupWrite(attempt: () -> Boolean) =
        retries.write(attempt, onStarted = {}, onRejected = { close(AncsState.ERROR) })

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
        val stillDismissible = event.eventId == AncsEventId.MODIFIED &&
            event.eventFlags.has(AncsEventFlags.NEGATIVE_ACTION)
        val alertOnFirstPost = if (event.eventId == AncsEventId.MODIFIED &&
            !event.eventFlags.has(AncsEventFlags.SILENT) && !event.eventFlags.has(AncsEventFlags.PRE_EXISTING)
        ) {
            val current = inFlight?.request as? Request.Notification
            (current != null && current.uid == event.uid && current.alertOnFirstPost) ||
                pending.any { it is Request.Notification && it.uid == event.uid && it.alertOnFirstPost }
        } else {
            event.shouldAlert
        }
        pending.removeAll {
            it.uid == event.uid && (it !is Request.Action ||
                event.eventId != AncsEventId.MODIFIED || (it.requiresDismissible && !stillDismissible))
        }
        obsoleteAttributes(event.uid)
        if (event.eventId != AncsEventId.MODIFIED) userDismissedUids.remove(event.uid)
        if (event.eventId == AncsEventId.REMOVED) {
            TelegramWearBridge.remove(event.uid)
            poster.cancel(event.uid)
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
                assembler.expectNotificationAttributes(uid, AncsProtocol.NOTIFICATION_ATTRIBUTE_IDS)
                buildGetNotificationAttributesCommand(uid)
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
            attempt = { writeControlPoint(connection, point, command) },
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
                if (isWatchNotificationEcho(result) ||
                    result.appId == TelegramWearBridge.IOS_BUNDLE && TelegramWearBridge.suppressIfInstalled(
                        context, request.event.uid, result.title, result.message
                    )
                ) {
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
                if (name != null) poster.updateAppNameIfActive(request.appId, name)
            }
            is Request.Action -> Unit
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
        val cachedIcon = iconStore.getCachedIcon(appId)
        val recipient = if (appId == AncsNotificationPoster.IMESSAGE) {
            contacts.cachedRecipient(attributes.title, linkDevice?.address)
        } else null
        val posted = poster.postOrUpdate(
            request.event, appId, appName, attributes.title, attributes.message, cachedIcon,
            request.alertOnFirstPost, recipient, subtitle = attributes.subtitle
        )
        _activeNotificationCount.value = poster.activeCount
        if (!posted) {
            Log.w(TAG, "Dropped ANCS notification for appId=$appId (canPost=${AncsNotificationPoster.canPostNotifications(context)})")
        } else if (cachedIcon == null) {
            iconStore.fetchIconAsync(appId) { bitmap ->
                synchronized(lock) { poster.updateIconIfActive(appId, bitmap) }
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
