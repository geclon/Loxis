package com.gw7.netbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.os.Build
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.ABANDONED_READ_DRAIN_TIMEOUT_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.CCCD_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.CONNECTION_SETTLE_STREAK_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_CHAR_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_INTERVAL_CHAR_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_SERVICE_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MAX_INITIAL_SETUP_READ_TIMEOUTS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MTU_NEGOTIATION_TIMEOUT_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TAG
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TARGET_MTU_BYTES
import com.gw7.netbridge.feature.FeatureChannel
import com.gw7.netbridge.feature.FeatureSuite
import com.gw7.netbridge.wifidrop.WifiDropBleSignal
import com.gw7.netbridge.wifidrop.WifiDropService

internal class KeepAliveGattSession(internal val host: BleCentralKeepAliveService) {
    internal val keepAliveRead = GattReadDeadline<BluetoothGatt>(
        postDelayed = { task, delayMs -> host.mainHandler.postDelayed(task, delayMs) },
        remove = { task -> host.mainHandler.removeCallbacks(task) }
    )
    internal val phoneBattery = PhoneBatteryGattSource(
        handler = host.mainHandler,
        activeGatt = { if (host.destroyed) null else host.bleConnector.activeGatt },
        canStartGattOp = {
            !host.featureClients.isDiscoveryDeferred && !host.featureClients.blocksKeepAlive &&
                host.powerLink.isPowerIdleForWakeLock() && canWriteFeatureChannel()
        },
        updateLevel = { FeatureSuite.get(host).updatePhoneBatteryFromGatt(it) },
        onOpFinished = {
            resumeDeferredDiscoveryOrSetup()
            host.featureClients.keepAliveFinished()
        },
        isInteractive = host::isInteractive,
        attTimeoutMs = 4_000L,
        maxDeferrals = 30
    )

    internal var discoverRetryRunnable: Runnable? = null
    internal var deferredDiscoveryRunnable: Runnable? = null
    internal var discoveryTimeoutRunnable: Runnable? = null
    internal var discoveryTimeoutAtMs: Long = 0L
    internal var discoverRetryCount: Int = 0
    internal var cccdRetryRunnable: Runnable? = null
    internal var cccdRetryCount: Int = 0
    internal var negotiatedMtuForGatt: Int = 23
    internal var discoveryStartedForGatt: Boolean = false
    internal var discoveryInFlightForGatt = false
    internal var rediscoverAfterInFlightDiscovery = false
    internal var probeRediscoveryTriggeredForGatt: Boolean = false
    internal var pendingProbeRediscoveryForGatt: Boolean = false
    internal var gattCacheRefreshedForGatt: Boolean = false
    internal var postRefreshDiscoveryAllowedAtMs: Long = 0L
    internal var keepAliveSubscribedForGatt = false
    internal var keepAliveSubscribedViaCccdForGatt = false
    internal var awaitingInitialSetupReadForGatt = false
    internal var initialSetupReadTimeoutCount: Int = 0
    internal fun canStartMediaRouteGattOp(): Boolean =
        keepAliveRead.canStart && !host.intervalProber.probeInProgress && !host.powerLink.isWriting &&
            !host.featureClients.blocksKeepAlive && !phoneBattery.isBusy &&
            pendingKeepAliveCccdDescriptor == null && !discoveryInFlightForGatt

    internal fun canWriteFeatureChannel(): Boolean =
        keepAliveSubscribedForGatt && !discoveryInFlightForGatt &&
            discoverRetryRunnable == null && deferredDiscoveryRunnable == null &&
            pendingKeepAliveCccdDescriptor == null && cccdRetryRunnable == null &&
            keepAliveRead.canStart && !awaitingInitialSetupReadForGatt &&
            pendingKeepAliveSetupRead == null && !host.intervalProber.probeInProgress && !host.intervalProber.pendingProbeOnFinish &&
            !host.powerLink.isWriting && !host.mediaRoute.isBusy && !phoneBattery.isBusy

    internal fun resumeDeferredDiscoveryOrSetup() {
        val gatt = host.bleConnector.activeGatt ?: return
        if (host.destroyed) return
        if (host.featureClients.isDiscoveryDeferred) {
            host.featureClients.isDiscoveryDeferred = false
            startServiceDiscovery(gatt)
            return
        }
        resumePendingKeepAliveSetupRead(gatt)
        host.powerLink.flushPendingKeepAliveIntervalWrite(gatt)
        host.intervalProber.resumeDeferredProbe()
        if (host.mediaRoute.hasLink) host.mediaRoute.schedulePump()
        phoneBattery.onGattIdle()
    }

    internal var pendingKeepAliveCccdDescriptor: BluetoothGattDescriptor? = null
    private var cccdTimeout: Runnable? = null

    internal fun awaitCccdWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor) {
        clearCccdWrite()
        pendingKeepAliveCccdDescriptor = descriptor
        val task = Runnable {
            if (host.destroyed || gatt !== host.bleConnector.activeGatt ||
                pendingKeepAliveCccdDescriptor !== descriptor) return@Runnable
            Log.w(TAG, "KeepAlive CCCD write timed out; replacing stalled GATT")
            host.bleConnector.reconnectAfterGattSetupFailure("KeepAlive subscription timed out")
        }
        cccdTimeout = task
        host.mainHandler.postDelayed(task, BleCentralKeepAliveService.DISCOVERY_TIMEOUT_MS)
    }

    private fun clearCccdWrite() {
        cccdTimeout?.let { host.mainHandler.removeCallbacks(it) }
        cccdTimeout = null
        pendingKeepAliveCccdDescriptor = null
    }

    internal var keepAliveIntervalCharacteristicForGatt: BluetoothGattCharacteristic? = null
    internal var pendingKeepAliveSetupRead: BluetoothGattCharacteristic? = null
    private var abandonedReadDrainRunnable: Runnable? = null
    private var stableStreakRunnable: Runnable? = null
    private var mtuFallbackRunnable: Runnable? = null
    private var wakeRediscoveryAttempted = false

    internal var systemServicesOnly = false

    @SuppressLint("MissingPermission")
    internal fun isBondedPeer(gatt: BluetoothGatt): Boolean =
        runCatching { gatt.device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)

    fun resumeAfterWake(gatt: BluetoothGatt) {
        if (!keepAliveSubscribedForGatt) {
            // After the finite retry window, recheck the parked link once per wake,
            // without disconnecting ANCS or AMS or starting another retry burst.
            if (systemServicesOnly && isBondedPeer(gatt)) startServiceDiscovery(gatt)
            return
        }
        val features = host.featureClients.featureChannel
        val missingKnownFeature = host.linkMonitor.connectedAt != null && !features.hasEndpointFor(gatt)
        if (!wakeRediscoveryAttempted && canWriteFeatureChannel() &&
            (!keepAliveSubscribedViaCccdForGatt || missingKnownFeature)
        ) {
            wakeRediscoveryAttempted = true
            onServiceChanged(gatt)
        } else {
            features.resumeAfterWake()
        }
    }

    fun canStartProbeRead() = !awaitingInitialSetupReadForGatt && !host.mediaRoute.isBusy &&
        !host.featureClients.blocksKeepAlive && !phoneBattery.isBusy &&
        keepAliveRead.canStart && !host.powerLink.isWriting &&
        pendingKeepAliveCccdDescriptor == null && cccdRetryRunnable == null && !discoveryInFlightForGatt

    fun abandonLegacyRead(gatt: BluetoothGatt, probeInProgress: Boolean) {
        host.powerLink.cancelLegacyWrite()
        pendingProbeRediscoveryForGatt = false
        if (awaitingInitialSetupReadForGatt || probeInProgress) {
            keepAliveRead.abandon()
            scheduleAbandonedReadDrainTimeout(gatt)
        }
        awaitingInitialSetupReadForGatt = false
        pendingKeepAliveSetupRead = null
    }

    fun onInitialReadRetryExhausted() {
        pendingProbeRediscoveryForGatt = false
        pendingKeepAliveSetupRead = null
        if (awaitingInitialSetupReadForGatt) {
            host.bleConnector.reconnectAfterGattSetupFailure("Initial KeepAlive read failed")
        }
    }

    fun isPowerIdleForWakeLock() = host.powerLink.isPowerIdleForWakeLock()

    fun isSetupBusyForFeatureClientsFallback() =
        discoveryInFlightForGatt || mtuFallbackRunnable != null || rediscoverAfterInFlightDiscovery ||
            discoverRetryRunnable != null || deferredDiscoveryRunnable != null

    @SuppressLint("MissingPermission")
    fun onGattConnected(gatt: BluetoothGatt): Boolean {
        val interactive = host.isInteractive()
        val deepIdle = host.isDeepIdle()
        host.powerLink.powerGovernor.onLinkEstablished(interactive, deepIdle, host.classicCoexistence.isActive)
        host.hfpCalls.onBluetoothStateChanged(true)
        host.hfpCalls.onPowerState(interactive, deepIdle)
        host.hfpCalls.onBleConnected()
        host.intervalProber.scheduleSettledIntervalReprobe(gatt)
        requestPreferredPhy2M(gatt)
        discoverRetryCount = 0
        cccdRetryCount = 0
        cancelDiscoverAndCccdRetries()

        val mtuRequested = try {
            gatt.requestMtu(TARGET_MTU_BYTES)
        } catch (e: Exception) {
            Log.w(TAG, "requestMtu($TARGET_MTU_BYTES) failed", e)
            false
        }
        if (mtuRequested) {
            scheduleMtuFallback(gatt)
        } else {
            beginInitialServiceDiscoveryIfNeeded(gatt)
        }
        return mtuRequested
    }

    fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
        host.mainHandler.post {
            if (host.destroyed || gatt !== host.bleConnector.activeGatt) return@post
            Log.i(
                TAG,
                "PHY updated for ${gatt.device?.address}: txPhy=$txPhy, rxPhy=$rxPhy, status=$status"
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun onConnectionUpdated(
        gatt: BluetoothGatt,
        interval: Int,
        latency: Int,
        timeout: Int,
        status: Int
    ) {
        host.mainHandler.post {
            if (host.destroyed || gatt !== host.bleConnector.activeGatt) return@post
            val intervalMs = KeepAliveIntervalCalculator.intervalUnitsToMs(interval)
            Log.i(
                TAG,
                "Connection updated for ${gatt.device?.address}: interval=$interval (${intervalMs}ms), " +
                    "latency=$latency, timeout=$timeout, status=$status"
            )
            if (host.powerLink.powerGovernor.onKeepAliveConnectionUpdate(interval, latency, timeout, status)) {
                host.releasePowerTransitionWakeLockIfIdle()
                return@post
            }
            host.releasePowerTransitionWakeLockIfIdle()
            if (status == BluetoothGatt.GATT_SUCCESS && interval > 0) {
                val classified = KeepAliveIntervalCalculator.classifyIntervalFromUnits(interval)
                    ?: return@post
                host.powerLink.verifiedIntervalForGatt = classified
                if (host.intervalProber.probeInProgress) {
                    keepAliveRead.abandon()
                    scheduleAbandonedReadDrainTimeout(gatt)
                }
                host.intervalProber.resetState(resetInitialFlag = false)
                host.intervalProber.pendingProbeOnFinish = false
                if (!awaitingInitialSetupReadForGatt) host.intervalProber.probeRetryCount = 0
                host.intervalProber.inconclusiveReprobeCount = 0
                host.intervalProber.cancelSettledIntervalReprobe()
                host.intervalProber.cancelProbeRetry()
                host.intervalProber.cancelInconclusiveIntervalReprobe()
                resumePendingKeepAliveSetupRead(gatt)
                host.powerLink.queueOrWriteKeepAliveInterval(gatt, classified)
            } else {
                host.powerLink.verifiedIntervalForGatt = null
                Log.w(TAG, "Connection interval update failed or was invalid (status=$status, interval=$interval)")
                host.intervalProber.scheduleSettledIntervalReprobe(gatt)
            }
        }
    }

    fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        host.mainHandler.post {
            host.mediaRoute.onMtuChanged(gatt)
            if (host.destroyed || gatt !== host.bleConnector.activeGatt) return@post
            cancelMtuFallback()
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtuForGatt = mtu
            }
            Log.i(
                TAG,
                "MTU changed for ${gatt.device?.address}: mtu=$mtu, status=$status"
            )
            if (status == BluetoothGatt.GATT_SUCCESS && discoveryStartedForGatt &&
                !keepAliveSubscribedForGatt && !discoveryInFlightForGatt &&
                !rediscoverAfterInFlightDiscovery && pendingKeepAliveCccdDescriptor == null &&
                discoverRetryRunnable == null && deferredDiscoveryRunnable == null && cccdRetryRunnable == null
            ) {
                discoverRetryCount = 0
                startServiceDiscovery(gatt)
            } else {
                beginInitialServiceDiscoveryIfNeeded(gatt)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun onDescriptorWrite(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        status: Int
    ) {
        val descriptorUuid = descriptor.uuid
        val characteristic = descriptor.characteristic
        val charUuid = characteristic?.uuid
        host.mainHandler.post {
            if (host.destroyed || gatt !== host.bleConnector.activeGatt) return@post
            if (phoneBattery.onDescriptorWrite(gatt, descriptor, status)) return@post
            if (descriptorUuid == CCCD_UUID && charUuid == FeatureChannel.OUTPUT) {
                host.featureClients.descriptorWritten(gatt, descriptor, status)
                return@post
            }
            if (host.mediaRoute.onDescriptorWrite(gatt, descriptor, characteristic)) return@post
            if (descriptorUuid == CCCD_UUID && charUuid == KEEPALIVE_CHAR_UUID &&
                pendingKeepAliveCccdDescriptor === descriptor
            ) {
                clearCccdWrite()
                Log.i(
                    TAG,
                    "KeepAlive CCCD write completed (status=$status, state=${host.stateMachine.state})"
                )
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    cccdRetryCount = 0
                    cccdRetryRunnable?.let { host.mainHandler.removeCallbacks(it) }
                    cccdRetryRunnable = null
                    finishKeepAliveSetup(gatt, characteristic, cccdSubscribed = true)
                } else {
                    scheduleCccdWriteRetry(gatt, characteristic, status)
                }
                host.powerLink.flushPendingKeepAliveIntervalWrite(gatt)
            }
        }
    }

    fun findValidKeepAliveService(gatt: BluetoothGatt): BluetoothGattService? {
        val matchingServices = gatt.services.filter { it.uuid == KEEPALIVE_SERVICE_UUID }
        if (matchingServices.isEmpty()) return null
        val fullyValid = matchingServices.filter { svc ->
            svc.getCharacteristic(KEEPALIVE_CHAR_UUID) != null &&
            svc.getCharacteristic(KEEPALIVE_INTERVAL_CHAR_UUID) != null
        }
        if (fullyValid.isNotEmpty()) {
            return fullyValid.last()
        }
        val withKeepAliveChar = matchingServices.filter { svc ->
            svc.getCharacteristic(KEEPALIVE_CHAR_UUID) != null
        }
        return withKeepAliveChar.lastOrNull() ?: matchingServices.last()
    }

    @SuppressLint("MissingPermission")
    private fun requestPreferredPhy2M(gatt: BluetoothGatt) {
        try {
            gatt.setPreferredPhy(
                BluetoothDevice.PHY_LE_2M_MASK,
                BluetoothDevice.PHY_LE_2M_MASK,
                BluetoothDevice.PHY_OPTION_NO_PREFERRED
            )
        } catch (se: SecurityException) {
            Log.w(TAG, "setPreferredPhy(LE 2M) failed", se)
        }
    }

    internal fun resetLinkTuning() {
        phoneBattery.clear()
        cancelMtuFallback()
        host.featureClients.cancelFallback()
        host.powerLink.powerGovernor.onDisconnected()
        host.powerLink.clearInFlightKeepAliveWrite()
        host.powerLink.rediscoverAfterIntervalWrite = false
        negotiatedMtuForGatt = 23
        discoveryStartedForGatt = false
        systemServicesOnly = false
        wakeRediscoveryAttempted = false
        probeRediscoveryTriggeredForGatt = false
        gattCacheRefreshedForGatt = false
        postRefreshDiscoveryAllowedAtMs = 0L
        resetKeepAliveSetup()
        cancelAbandonedReadDrainTimeout()
        host.powerLink.verifiedIntervalForGatt = null
        host.intervalProber.inconclusiveReprobeCount = 0
        host.featureClients.isStartedForGatt = false
        host.bleConnector.linkConnectedAtElapsedMs = 0L
        host.releasePowerTransitionWakeLockIfIdle()
    }

    internal fun resetKeepAliveSetup() {
        cancelDiscoveryTimeout()
        discoveryInFlightForGatt = false
        rediscoverAfterInFlightDiscovery = false
        pendingProbeRediscoveryForGatt = false
        keepAliveSubscribedForGatt = false
        keepAliveSubscribedViaCccdForGatt = false
        awaitingInitialSetupReadForGatt = false
        initialSetupReadTimeoutCount = 0
        clearCccdWrite()
        keepAliveIntervalCharacteristicForGatt = null
        pendingKeepAliveSetupRead = null
        stableStreakRunnable?.let { host.mainHandler.removeCallbacks(it) }
        stableStreakRunnable = null
        host.powerLink.resetWrites()
    }

    private fun scheduleMtuFallback(gatt: BluetoothGatt) {
        val task = Runnable { beginInitialServiceDiscoveryIfNeeded(gatt) }
        mtuFallbackRunnable = task
        // The Watch can finish MTU exchange >3s after an ACL reset. Starting
        // discovery while that exchange is outstanding loses its callback.
        val delay = if (host.linkMonitor.connectedAt != null) 4_500L else MTU_NEGOTIATION_TIMEOUT_MS
        host.mainHandler.postDelayed(task, delay)
    }

    internal fun cancelMtuFallback() {
        mtuFallbackRunnable?.let { host.mainHandler.removeCallbacks(it) }
        mtuFallbackRunnable = null
    }

    internal fun finishKeepAliveSetup(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        cccdSubscribed: Boolean
    ) {
        keepAliveSubscribedForGatt = true
        keepAliveSubscribedViaCccdForGatt = cccdSubscribed
        if (cccdSubscribed) {
            host.bleConnector.onKeepAliveSubscribed(gatt)
        } else {
            val text = host.getStringOrFallback(
                R.string.wear_fgs_connected_fallback, "Connected (fallback) %1\$s", host.bleConnector.activeTargetMac.orEmpty()
            )
            host.updateNotification(text, immediate = true)
        }
        val verified = host.powerLink.verifiedIntervalForGatt
        val needsInitialRead = !keepAliveSubscribedViaCccdForGatt || verified == null
        awaitingInitialSetupReadForGatt = needsInitialRead
        if (!needsInitialRead) host.stateMachine.onGattSetupSucceeded()
        host.featureClients.startIfNeeded(gatt)
        host.mediaRoute.prepare(gatt, characteristic.service)
        if (verified != null && !host.powerLink.powerGovernor.isAdaptiveActive) host.powerLink.pendingIntervalWrite = verified
        host.powerLink.flushPendingKeepAliveIntervalWrite(gatt)
        if (needsInitialRead) {
            readKeepAliveCharacteristic(gatt, characteristic)
        }
        host.featureClients.afterInitialKeepAlive(gatt, negotiatedMtuForGatt)
        phoneBattery.prepare(gatt)

        stableStreakRunnable?.let { host.mainHandler.removeCallbacks(it) }
        val settled = Runnable {
            stableStreakRunnable = null
            if (!host.destroyed && gatt === host.bleConnector.activeGatt && keepAliveSubscribedForGatt) {
                host.stateMachine.onConnectionSettled()
                phoneBattery.prepare(gatt)
            }
        }
        stableStreakRunnable = settled
        host.mainHandler.postDelayed(settled, CONNECTION_SETTLE_STREAK_MS)
    }

    internal fun resumePendingKeepAliveSetupRead(gatt: BluetoothGatt) {
        val characteristic = pendingKeepAliveSetupRead ?: return
        readKeepAliveCharacteristic(gatt, characteristic)
    }

    @SuppressLint("MissingPermission")
    private fun readKeepAliveCharacteristic(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ) {
        if (host.destroyed || gatt !== host.bleConnector.activeGatt) return
        pendingKeepAliveSetupRead = characteristic
        if (!keepAliveRead.canStart || host.powerLink.isWriting || host.mediaRoute.isBusy ||
            host.featureClients.blocksKeepAlive || phoneBattery.isBusy
        ) return
        pendingKeepAliveSetupRead = null
        val readStarted = try {
            @Suppress("DEPRECATION")
            gatt.readCharacteristic(characteristic)
        } catch (se: SecurityException) {
            Log.w(TAG, "readCharacteristic failed: ${se.message}")
            false
        }
        Log.d(TAG, "readCharacteristic(7A1F0011) started=$readStarted")
        if (readStarted) {
            awaitKeepAliveRead(gatt)
        } else {
            pendingKeepAliveSetupRead = characteristic
            host.intervalProber.scheduleIntervalProbeRetry(gatt, "initial readCharacteristic returned false")
        }
    }

    internal fun scheduleAbandonedReadDrainTimeout(gatt: BluetoothGatt) {
        if (keepAliveRead.canStart || abandonedReadDrainRunnable != null) return
        val task = Runnable {
            abandonedReadDrainRunnable = null
            if (host.destroyed || gatt !== host.bleConnector.activeGatt || keepAliveRead.canStart) return@Runnable
            Log.w(TAG, "Abandoned KeepAlive read did not drain within ${ABANDONED_READ_DRAIN_TIMEOUT_MS}ms")
            host.bleConnector.reconnectAfterGattSetupFailure("KeepAlive read stalled")
        }
        abandonedReadDrainRunnable = task
        host.mainHandler.postDelayed(task, ABANDONED_READ_DRAIN_TIMEOUT_MS)
    }

    private fun cancelAbandonedReadDrainTimeout() {
        abandonedReadDrainRunnable?.let { host.mainHandler.removeCallbacks(it) }
        abandonedReadDrainRunnable = null
    }

    @SuppressLint("MissingPermission")
    internal fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        rawValue: ByteArray,
        status: Int
    ) {
        val readCompletedNanos = System.nanoTime()
        val valueCopy = rawValue.copyOf()
        val charUuid = characteristic.uuid
        host.mainHandler.post {
            if (host.destroyed || gatt !== host.bleConnector.activeGatt) return@post
            if (phoneBattery.onCharacteristicRead(gatt, characteristic, valueCopy, status)) return@post
            if (host.mediaRoute.onCharacteristicRead(gatt, characteristic, valueCopy, status)) return@post
            if (charUuid != KEEPALIVE_CHAR_UUID) return@post
            val accepted = keepAliveRead.acceptCallback(gatt)
            if (keepAliveRead.canStart) {
                cancelAbandonedReadDrainTimeout()
                resumePendingKeepAliveSetupRead(gatt)
                if (!pendingProbeRediscoveryForGatt) host.powerLink.flushPendingKeepAliveIntervalWrite(gatt)
            }
            if (host.mediaRoute.hasLink) host.mediaRoute.schedulePump()
            if (accepted && awaitingInitialSetupReadForGatt) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    pendingKeepAliveSetupRead = characteristic
                    host.intervalProber.scheduleIntervalProbeRetry(gatt, "initial read status=$status")
                    return@post
                }
                awaitingInitialSetupReadForGatt = false
                initialSetupReadTimeoutCount = 0
                host.intervalProber.probeRetryCount = 0
                host.intervalProber.cancelProbeRetry()
                host.stateMachine.onGattSetupSucceeded()
            }
            if (keepAliveRead.canStart && !awaitingInitialSetupReadForGatt && pendingProbeRediscoveryForGatt) {
                pendingProbeRediscoveryForGatt = false
                handleProbeNotification(gatt)
                return@post
            }
            if (!accepted) {
                if (keepAliveRead.canStart) host.intervalProber.resumeDeferredProbe()
                return@post
            }
            if (host.intervalProber.onProbeReadResult(gatt, characteristic, status, readCompletedNanos)) return@post

            Log.d(
                TAG,
                "KeepAlive read status=$status len=${valueCopy.size} state=${host.stateMachine.state}"
            )
            if (host.intervalProber.pendingProbeOnFinish) {
                host.intervalProber.resumeDeferredProbe()
            } else if (status == BluetoothGatt.GATT_SUCCESS &&
                !host.intervalProber.initialProbeStartedForGatt && host.powerLink.verifiedIntervalForGatt == null
            ) {
                host.intervalProber.startIntervalRttProbe(gatt, characteristic)
            }
        }
    }

    internal fun awaitKeepAliveRead(gatt: BluetoothGatt) {
        keepAliveRead.awaitCallback(gatt) {
            if (host.destroyed || gatt !== host.bleConnector.activeGatt) return@awaitCallback
            Log.w(TAG, "KeepAlive read timed out; discarding RTT samples and waiting for the stale callback")
            if (awaitingInitialSetupReadForGatt) {
                initialSetupReadTimeoutCount++
                if (initialSetupReadTimeoutCount >= MAX_INITIAL_SETUP_READ_TIMEOUTS) {
                    host.bleConnector.reconnectAfterGattSetupFailure("Initial KeepAlive read timed out")
                    return@awaitCallback
                }
                pendingKeepAliveSetupRead =
                    findValidKeepAliveService(gatt)?.getCharacteristic(KEEPALIVE_CHAR_UUID)
            }
            scheduleAbandonedReadDrainTimeout(gatt)
            host.intervalProber.cancelSettledIntervalReprobe()
            host.intervalProber.cancelProbeRetry()
            host.intervalProber.resetState(resetInitialFlag = !awaitingInitialSetupReadForGatt)
        }
    }

    @SuppressLint("MissingPermission")
    internal fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        rawValue: ByteArray
    ) {
        val payloadBytes = rawValue.copyOf()
        val charUuid = characteristic.uuid
        host.mainHandler.post {
            if (host.destroyed || gatt !== host.bleConnector.activeGatt) return@post
            if (phoneBattery.onCharacteristicChanged(gatt, characteristic, payloadBytes)) return@post
            if (charUuid == FeatureChannel.OUTPUT) {
                host.featureClients.characteristicChanged(characteristic, payloadBytes)
                return@post
            }
            if (host.mediaRoute.onCharacteristicChanged(characteristic, payloadBytes)) return@post
            if (charUuid != KEEPALIVE_CHAR_UUID) return@post

            if (ProxyPsmSignal.hasPrefix(payloadBytes)) {
                if (characteristic.service?.uuid == KEEPALIVE_SERVICE_UUID) {
                    ProxyPsmSignal.receive(host, gatt.device, payloadBytes)
                }
                return@post
            }

            if (WifiDropBleSignal.hasPrefix(payloadBytes)) {
                WifiDropBleSignal.parseBleWake(payloadBytes)?.let { wake ->
                    Log.i(TAG, "iPhone requested L Drop Bluetooth tunnel wake")
                    WifiDropService.startFromBleTunnelWake(host.applicationContext, wake.token)
                    return@post
                }
                WifiDropBleSignal.parseWake(payloadBytes)?.let { wake ->
                    Log.i(TAG, "iPhone requested Wi-Fi Drop wake (port=${wake.port})")
                    WifiDropService.startFromBleWake(host.applicationContext, wake.host, wake.port, wake.token)
                    return@post
                }
                if (WifiDropBleSignal.isSleep(payloadBytes)) {
                    Log.i(TAG, "iPhone requested Wi-Fi Drop sleep (WFD:0)")
                    WifiDropService.stopFromBle(host.applicationContext)
                }
                return@post
            }

            val summary = if (payloadBytes.firstOrNull() == LinkPowerProtocol.MAGIC) {
                val frame = LinkPowerProtocol.decode(payloadBytes)
                if (frame != null) {
                    "0xD7 ${frame.type} gear=${frame.gear} epoch=0x${frame.epoch.toString(16)} seq=${frame.seq} ${frame.body}"
                } else {
                    "0xD7 malformed [${payloadBytes.joinToString(" ") { "%02x".format(it) }}]"
                }
            } else {
                "'${payloadBytes.toString(Charsets.UTF_8)}'"
            }
            Log.i(
                TAG,
                "KeepAlive notification from ${gatt.device?.address}: $summary (len=${payloadBytes.size})"
            )
            val wasAdaptive = host.powerLink.powerGovernor.isAdaptiveActive
            when {
                KeepAliveStateMachine.isCallActivePayload(payloadBytes) -> {
                    Log.i(TAG, "iPhone CallKit call active (CALL:1)")
                    host.powerLink.powerGovernor.notifyActivity(LinkPowerReason.CALL)
                    host.hfpCalls.onPhoneCallStateChanged(true)
                }
                KeepAliveStateMachine.isCallInactivePayload(payloadBytes) -> {
                    Log.i(TAG, "iPhone CallKit call ended (CALL:0)")
                    host.hfpCalls.onPhoneCallStateChanged(false)
                }
            }
            host.powerLink.powerGovernor.handleKeepAlivePayload(
                payloadBytes,
                onReset = { host.bleConnector.onResetNotification(gatt) },
                onProbe = { handleProbeNotification(gatt) }
            )
            if (!wasAdaptive && host.powerLink.powerGovernor.isAdaptiveActive) host.intervalProber.stopLegacyProbes(gatt)
            host.releasePowerTransitionWakeLockIfIdle()
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleProbeNotification(gatt: BluetoothGatt) {
        if (host.destroyed || gatt !== host.bleConnector.activeGatt) return
        if (discoveryInFlightForGatt || rediscoverAfterInFlightDiscovery ||
            discoverRetryRunnable != null || deferredDiscoveryRunnable != null ||
            pendingKeepAliveCccdDescriptor != null || cccdRetryRunnable != null
        ) {
            Log.d(TAG, "Ignoring PROBE while discovery or CCCD setup is pending")
            return
        }
        val governor = host.powerLink.powerGovernor
        // A retry during renegotiation must not start an RTT probe or rediscover services.
        if (governor.isRenegotiating) return
        val checkFeatures = host.featureClients.featureChannel.needsPeerCheck(gatt)
        if (governor.isAdaptiveActive) {
            // PROBE also refreshes legacy intervals. Verify the epoch before dropping controls.
            if (checkFeatures) governor.verifyPeerEpoch()
            return
        }
        if (governor.onPeerProbe(checkFeatures)) {
            Log.i(TAG, "Received PROBE from ${gatt.device?.address}; renegotiating adaptive power epoch")
            return
        }
        val service = findValidKeepAliveService(gatt)
        val keepAliveChar = service?.getCharacteristic(KEEPALIVE_CHAR_UUID)
        val intervalChar = service?.getCharacteristic(KEEPALIVE_INTERVAL_CHAR_UUID)
        if (intervalChar == null || keepAliveChar == null) {
            if (probeRediscoveryTriggeredForGatt) {
                Log.d(TAG, "Ignoring PROBE with missing characteristic after PROBE already triggered rediscovery")
                return
            }
            if (awaitingInitialSetupReadForGatt || !keepAliveRead.canStart || pendingKeepAliveSetupRead != null) {
                pendingProbeRediscoveryForGatt = true
                Log.d(TAG, "Deferring PROBE rediscovery until the initial KeepAlive read completes")
                return
            }
            probeRediscoveryTriggeredForGatt = true
            Log.i(
                TAG,
                "Received PROBE from ${gatt.device?.address} with missing characteristic " +
                    "(keepAliveChar=${keepAliveChar != null}, intervalChar=${intervalChar != null}); " +
                    "rediscovering services"
            )
            host.intervalProber.resetState(resetInitialFlag = false)
            host.intervalProber.initialProbeStartedForGatt = false
            if (keepAliveSubscribedForGatt) gattCacheRefreshedForGatt = false
            keepAliveSubscribedForGatt = false
            keepAliveSubscribedViaCccdForGatt = false
            discoverRetryCount = 0
            phoneBattery.invalidate()
            host.mediaRoute.clear()
            startServiceDiscovery(gatt)
            return
        }
        if (awaitingInitialSetupReadForGatt) {
            host.intervalProber.pendingProbeOnFinish = true
            Log.d(TAG, "Deferring PROBE until the initial KeepAlive read completes")
            return
        }
        if (host.intervalProber.probeInProgress) {
            host.intervalProber.pendingProbeOnFinish = true
            Log.i(
                TAG,
                "Received PROBE from ${gatt.device?.address} while RTT probe already in progress; will ensure completion"
            )
            return
        }
        host.intervalProber.probeRetryCount = 0
        host.intervalProber.cancelProbeRetry()
        Log.i(
            TAG,
            "Received PROBE from ${gatt.device?.address}; checking connection interval"
        )
        host.intervalProber.startIntervalRttProbe(gatt, keepAliveChar)
    }

    fun requestPhoneWiFiDropWake(): Boolean = requestPhoneDropWake(WifiDropBleSignal.encodeWakeRequest())

    fun requestPhoneBleDropWake(): Boolean = requestPhoneDropWake(WifiDropBleSignal.encodeBleWakeRequest())

    private fun requestPhoneDropWake(payload: ByteArray): Boolean {
        val gatt = host.bleConnector.activeGatt ?: return false
        host.runOnMain { host.powerLink.queueDropWake(gatt, payload) }
        return true
    }

    fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
        host.powerLink.onCharacteristicWrite(gatt, characteristic, status)
}
