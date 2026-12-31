package com.gw7.netbridge.feature

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.gw7.netbridge.ancs.AncsNotificationStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Main-thread sources. A valid peer BAS sample outranks the rounded UIKit fallback. */
internal class PhoneBatteryLevels(
    private val clockMs: () -> Long = {
        runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
    },
    private val staleGattMs: Long = STALE_GATT_MS
) {
    private val selected = MutableStateFlow<Int?>(null)
    val value = selected.asStateFlow()
    private val chargingState = MutableStateFlow(false)
    val isCharging = chargingState.asStateFlow()
    private var gatt: Int? = null
    private var gattUpdatedAtMs: Long = 0L
    private var companionLevel: Int? = null

    fun fromGatt(percent: Int?) {
        val valid = percent?.takeIf { it in 0..100 }
        gatt = valid
        gattUpdatedAtMs = if (valid != null) clockMs() else 0L
        selected.value = gatt ?: companionLevel
    }

    fun fromCompanion(percent: Int?, charging: Boolean? = null) {
        companionLevel = percent?.takeIf { it in 0..100 }
        when {
            charging != null -> chargingState.value = charging
            companionLevel == null -> chargingState.value = false
        }
        val currentGatt = gatt
        val currentCompanion = companionLevel
        if (currentGatt != null && currentCompanion != null &&
            kotlin.math.abs(currentGatt - currentCompanion) > 5 &&
            clockMs() - gattUpdatedAtMs >= staleGattMs
        ) {
            gatt = null
            gattUpdatedAtMs = 0L
        }
        selected.value = gatt ?: companionLevel
    }

    fun clear() {
        companionLevel = null
        chargingState.value = false
        fromGatt(null)
    }

    companion object {
        const val STALE_GATT_MS = 90_000L
    }
}

internal class FeatureSuite private constructor(context: Context) {
    private var channel: FeatureChannel? = null
    private var connectionObserver: Job? = null
    private val scheduler = HandlerFeatureScheduler(Handler(Looper.getMainLooper()))
    private val battery = WatchBatteryPublisher(AndroidWatchBatterySource(context), scheduler)

    private val filterStore = AncsNotificationStore.get(context)
    private var filterSession = -1L
    private var filterPeer: String? = null
    private val filterSync = NotificationFilterSync({ filterStore.notificationRules.value },
        filterStore::setNotificationFilters, filterStore::setAppAllowed, filterStore::revision)

    private val levels = PhoneBatteryLevels()
    val phoneBattery = levels.value
    val phoneBatteryCharging = levels.isCharging
    val batteryAlerts = com.gw7.netbridge.battery.IphoneBatteryAlerts(context)

    private var phoneBatteryRefreshHandler: (() -> Unit)? = null

    fun setPhoneBatteryRefreshHandler(handler: (() -> Unit)?) {
        phoneBatteryRefreshHandler = handler
    }

    fun requestPhoneBatteryRefresh() {
        phoneBatteryRefreshHandler?.invoke()
    }

    fun updatePhoneBatteryFromGatt(level: Int?) {
        levels.fromGatt(level)
        // Invalidating GATT may reveal a cached companion value. It is not a new reading.
        batteryAlerts.accept(level)
    }

    val find = FindDeviceController(AndroidFindAlert(context), scheduler,
        phoneLink = {
            channelFor(FeatureMask.FIND_PHONE)?.let { link ->
                val session = link.sessionId
                FindPhoneLink { command, window, complete ->
                    link.find(command, DispatchWindow(
                        canStart = { channel === link && session == link.sessionId && window.canStart() },
                        onStarted = window.onStarted
                    ), complete)
                }
            }
        })
    val clipboard = ClipboardController(context, supportsParts = {
        channelFor(FeatureMask.CLIPBOARD_PARTS) != null
    }) { clipboardSender() }
    val quiet = QuietModeController(context, sendSnapshot = { channelFor(FeatureMask.QUIET_MODE)?.quietSnapshot(it) }) {
        channelFor(FeatureMask.QUIET_MODE)?.let { it::quietState }
    }
    val notifications = WatchNotificationForwarder(context, session = {
        channelFor(FeatureMask.NOTIFICATIONS)?.let { WatchNotificationForwarder.Session(it, it.sessionId, it::notification) }
    })

    fun bind(link: FeatureChannel) {
        if (channel === link) return
        channel?.let(::unbind)
        channel = link
        link.onPhoneBattery { level, charging ->
            if (channel === link) {
                levels.fromCompanion(level, charging)
                batteryAlerts.accept(phoneBattery.value)
                if (level != null) requestPhoneBatteryRefresh()
            }
        }
        link.onNotificationFilters { address, session, request ->
            if (channelFor(FeatureMask.NOTIFICATION_FILTERS) !== link) FeatureStatus.UNAVAILABLE.encode()
            else filterStore.forSelectedPhone(address) {
                if (session != filterSession || address != filterPeer) {
                    filterSync.clear()
                    filterSession = session
                    filterPeer = address
                }
                filterSync.handle(request)
            } ?: FeatureStatus.UNAVAILABLE.encode()
        }
        link.onFind(find::incomingFind)
        link.onFindStop(find::stopIncomingFind)
        link.onDismiss(notifications::dismiss)
        link.onClipboardPush(clipboard::receive)
        link.onQuietState(quiet::receive)
        quiet.startObservingDnd()
        connectionObserver = CoroutineScope(Dispatchers.Main.immediate).launch {
            link.connection.collect { state ->
                notifications.refreshSession()
                if (!state.connected) {
                    disconnected()
                } else if (state.agreedFeatures and FeatureMask.QUIET_MODE != 0L) {
                    link.quietSnapshot(quiet.snapshot(source = 0))
                }
                val sessionId = link.sessionId
                battery.updateConnection(link, sessionId, state, isCurrent = {
                    channelFor(FeatureMask.BATTERY) === link && link.sessionId == sessionId
                }, send = link::battery)
            }
        }
    }

    fun unbind(link: FeatureChannel) {
        if (channel !== link) return
        connectionObserver?.cancel()
        connectionObserver = null
        channel = null
        battery.disconnect()
        link.onNotificationFilters(null)
        link.onPhoneBattery(null)
        levels.clear()
        batteryAlerts.accept(null)
        quiet.stopObservingDnd()
        link.onFind(null)
        link.onFindStop(null)
        link.onDismiss(null)
        link.onClipboardPush(null)
        link.onQuietState(null)
        notifications.refreshSession()
        disconnected()
    }

    private fun disconnected() {
        filterSync.clear()
        filterPeer = null
        filterSession = -1L
        find.stopIncomingFind()
        find.onDisconnected()
        clipboard.onDisconnected()
        quiet.onDisconnected()
    }

    private fun channelFor(mask: Long): FeatureChannel? = channel?.takeIf {
        val connection = it.connection.value
        connection.connected && connection.agreedFeatures and mask != 0L
    }

    private fun clipboardSender(): ((FeatureClipboard, (FeatureStatus) -> Unit) -> Unit)? {
        val link = channelFor(FeatureMask.CLIPBOARD) ?: return null
        val session = link.sessionId
        return { value, complete ->
            link.clipboardPush(value, DispatchWindow({ channel === link && session == link.sessionId }), complete)
        }
    }

    companion object {
        private var instance: FeatureSuite? = null

        @Synchronized
        fun get(context: Context): FeatureSuite = instance ?: FeatureSuite(context.applicationContext).also { instance = it }
    }
}
