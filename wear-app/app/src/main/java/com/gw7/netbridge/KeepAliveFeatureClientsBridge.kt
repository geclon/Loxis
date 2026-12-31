package com.gw7.netbridge

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.FEATURE_CLIENTS_FALLBACK_DEFER_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.FEATURE_CLIENTS_FALLBACK_DELAY_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MAX_FEATURE_CLIENTS_FALLBACK_DEFERS
import com.gw7.netbridge.ams.AmsClient
import com.gw7.netbridge.ancs.AncsClient
import com.gw7.netbridge.ancs.AncsState
import com.gw7.netbridge.feature.FeatureChannel
import com.gw7.netbridge.feature.FeatureSuite
import com.gw7.netbridge.map.PbapClient
import com.gw7.netbridge.wifidrop.WifiDropRadioController
import com.gw7.netbridge.wifidrop.WifiDropService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class KeepAliveFeatureClientsBridge(
    private val context: Context,
    private val mainHandler: Handler,
    private val isDestroyed: () -> Boolean,
    private val getActiveGatt: () -> BluetoothGatt?,
    private val getConnectedDevice: () -> BluetoothDevice?,
    private val getLinkConnectedAtElapsedMs: () -> Long,
    private val isInteractive: () -> Boolean,
    private val isDeepIdle: () -> Boolean,
    private val isDiscoveryPending: () -> Boolean,
    private val canWriteOnGatt: () -> Boolean,
    private val operationFinished: () -> Unit,
    private val onGattStalled: ((BluetoothGatt) -> Unit)? = null,
    private val onPhoneBatteryRefresh: (() -> Unit)? = null
) {
    private val ancsClient by lazy { AncsClient.get(context) }
    private val contactsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var contactsJob: Job? = null
    private var contactsDevice: BluetoothDevice? = null
    private var pbapAttemptDevice: BluetoothDevice? = null
    private var nextPbapAttempt = 0L
    private val ancsPreferences by lazy { AncsClient.preferences(context) }
    private val ancsPreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isDestroyed() && featureClientsStartedForGatt && key == AncsClient.ENABLED_KEY) syncAncsWithLink()
    }
    private val amsClient by lazy { AmsClient.get(context) }
    private val amsPreferences by lazy { AmsClient.preferences(context) }
    private var retainedAmsDevice: BluetoothDevice? = null
    private val amsPreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isDestroyed() && key == AmsClient.ENABLED_KEY) {
            if (featureClientsStartedForGatt) syncAmsWithLink()
            else if (!AmsClient.isEnabled(context)) retainedAmsDevice?.let(::releaseRetainedAms)
        }
    }
    private var featureClientsStartedForGatt: Boolean = false
    private var featureClientsFallbackRunnable: Runnable? = null
    private var featureClientsFallbackDeferCount: Int = 0
    private var featureDeferredDiscovery = false

    val featureChannel: FeatureChannel by lazy {
        FeatureChannel(
            context,
            mainHandler,
            isActiveGatt = { !isDestroyed() && it === getActiveGatt() },
            canWrite = { !featureDeferredDiscovery && canWriteOnGatt() },
            operationFinished = operationFinished,
            onGattStalled = onGattStalled
        )
    }

    val blocksKeepAlive: Boolean get() = featureChannel.blocksKeepAlive
    var isStartedForGatt: Boolean
        get() = featureClientsStartedForGatt
        set(value) { featureClientsStartedForGatt = value }

    var isDiscoveryDeferred: Boolean
        get() = featureDeferredDiscovery
        set(value) { featureDeferredDiscovery = value }

    fun start(onBound: () -> Unit) {
        featureChannel.start()
        val suite = FeatureSuite.get(context)
        suite.bind(featureChannel)
        suite.setPhoneBatteryRefreshHandler(onPhoneBatteryRefresh)
        onBound()
        ancsPreferences.registerOnSharedPreferenceChangeListener(ancsPreferenceListener)
        amsPreferences.registerOnSharedPreferenceChangeListener(amsPreferenceListener)
    }

    fun cleanupStaleWifiDropRadioIfNeeded() {
        contactsScope.launch(Dispatchers.IO) {
            if (WifiDropService.active == null) {
                WifiDropRadioController(context.applicationContext).cleanupStaleAcquireIfNeeded()
            }
        }
    }

    // HFP call history shares the existing scope and is cancelled with contact work at teardown.
    fun launchInContactsScope(block: suspend CoroutineScope.() -> Unit): Job =
        contactsScope.launch(block = block)

    fun unbind() {
        val suite = FeatureSuite.get(context)
        suite.setPhoneBatteryRefreshHandler(null)
        suite.unbind(featureChannel)
    }

    fun cancelContactsScope() {
        contactsScope.cancel()
    }

    fun unregisterPreferenceListeners() {
        ancsPreferences.unregisterOnSharedPreferenceChangeListener(ancsPreferenceListener)
        amsPreferences.unregisterOnSharedPreferenceChangeListener(amsPreferenceListener)
    }

    fun stop() = featureChannel.stop()

    fun closeGatt(preserveAms: Boolean = false, resetKeepAliveLink: () -> Unit) {
        val device = getActiveGatt()?.device ?: retainedAmsDevice
        retainedAmsDevice = device?.takeIf { preserveAms && amsClient.isSubscribedTo(it) }
        featureDeferredDiscovery = false
        featureChannel.closeGatt()
        resetKeepAliveLink()
        stopContactSync()
        ancsClient.stop()
        if (retainedAmsDevice == null) amsClient.stop()
        else Log.i("KeepAliveFeatureClients", "Retaining subscribed AMS during KeepAlive recovery")
    }

    @android.annotation.SuppressLint("MissingPermission")
    fun onKeepAliveTargetSelected(device: BluetoothDevice) {
        if (runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)) {
            com.gw7.netbridge.ancs.WearNotificationHistory.selectPeer(context, device.address)
        }
        retainedAmsDevice?.takeIf { it != device }?.let(::releaseRetainedAms)
    }

    fun releaseRetainedAms(device: BluetoothDevice) {
        if (retainedAmsDevice != device) return
        retainedAmsDevice = null
        amsClient.stop()
    }

    fun servicesChanged() = featureChannel.servicesChanged()

    fun descriptorWritten(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
        featureChannel.descriptorWritten(gatt, descriptor, status)

    fun characteristicWritten(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
        featureChannel.characteristicWritten(gatt, characteristic, status)

    fun characteristicChanged(characteristic: BluetoothGattCharacteristic, payloadBytes: ByteArray) =
        featureChannel.changed(characteristic, payloadBytes)

    fun afterInitialKeepAlive(gatt: BluetoothGatt, mtu: Int = 23) = featureChannel.afterInitialKeepAlive(gatt, mtu)

    fun keepAliveFinished() = featureChannel.keepAliveFinished()

    fun requestContactSyncOnWake() {
        if (featureClientsStartedForGatt && AmsClient.isEnabled(context)) {
            getConnectedDevice()?.let(amsClient::resumeAfterWake)
        }
        if (AncsClient.isEnabled(context) && featureClientsStartedForGatt) {
            val state = ancsClient.state.value
            if (state == AncsState.ERROR || state == AncsState.UNAVAILABLE) syncAncsWithLink()
            getActiveGatt()?.device?.let(::requestContactSync)
        }
    }

    fun scheduleFallback(gatt: BluetoothGatt) {
        val task = object : Runnable {
            override fun run() {
                if (isDestroyed() || gatt !== getActiveGatt() || featureClientsFallbackRunnable !== this) return
                if (isDiscoveryPending() &&
                    featureClientsFallbackDeferCount < MAX_FEATURE_CLIENTS_FALLBACK_DEFERS
                ) {
                    featureClientsFallbackDeferCount++
                    mainHandler.postDelayed(this, FEATURE_CLIENTS_FALLBACK_DEFER_MS)
                    return
                }
                startIfNeeded(gatt)
            }
        }
        featureClientsFallbackRunnable = task
        mainHandler.postDelayed(task, FEATURE_CLIENTS_FALLBACK_DELAY_MS)
    }

    fun cancelFallback() {
        featureClientsFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        featureClientsFallbackRunnable = null
        featureClientsFallbackDeferCount = 0
    }

    fun startIfNeeded(gatt: BluetoothGatt) {
        if (isDestroyed() || gatt !== getActiveGatt() || featureClientsStartedForGatt) return
        cancelFallback()
        featureClientsStartedForGatt = true
        syncAncsWithLink()
        syncAmsWithLink()
    }

    fun syncAncsWithLink() {
        val device = getConnectedDevice()
        if (device != null && AncsClient.isEnabled(context)) {
            ancsClient.start(device, ::requestContactSync)
        } else {
            stopContactSync()
            ancsClient.stop()
        }
    }

    fun stopContactSync() {
        contactsJob?.cancel()
        contactsDevice = null
    }

    fun requestContactSync(device: BluetoothDevice) {
        if (contactsJob?.isActive == true && contactsDevice == device) return
        stopContactSync()
        contactsDevice = device
        contactsJob = contactsScope.launch {
            val contacts = ancsClient.contacts
            val address = device.address
            val stale = withContext(Dispatchers.IO) {
                val needsSync = contacts.needsSync(address)
                ancsClient.unresolvedContactNames(device).forEach { contacts.resolveRecipient(it, address) }
                needsSync
            }
            ancsClient.refreshRecipients(device)
            val now = SystemClock.elapsedRealtime()
            if (!stale || (pbapAttemptDevice == device && now < nextPbapAttempt)) return@launch
            try {
                val deferMs = KeepAliveLinkTuning.computePbapDeferMs(
                    SystemClock.elapsedRealtime(),
                    getLinkConnectedAtElapsedMs()
                )
                if (deferMs > 0L) delay(deferMs)
                if (!isInteractive() || isDeepIdle()) return@launch
                pbapAttemptDevice = device
                nextPbapAttempt = SystemClock.elapsedRealtime() + 60_000L
                val entries = PbapClient.pullContactsIfInteractive(context, device)
                if (entries == null) {
                    nextPbapAttempt = 0L
                    return@launch
                }
                withContext(Dispatchers.IO) { contacts.replace(address, entries) }
                ancsClient.refreshRecipients(device)
                Log.i("GW7Pbap", "Synced ${entries.size} contact names")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                nextPbapAttempt = SystemClock.elapsedRealtime() + 15 * 60_000L
                Log.w("GW7Pbap", "Could not sync iPhone contacts")
            }
        }
    }

    fun syncAmsWithLink() {
        val device = getConnectedDevice()
        retainedAmsDevice = null
        if (device != null && AmsClient.isEnabled(context)) amsClient.start(device)
        else amsClient.stop()
    }
}
