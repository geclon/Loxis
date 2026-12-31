package com.gw7.netbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.feature.FeatureChannel
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.CCCD_RETRY_DELAY_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.CCCD_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.DISCOVERY_TIMEOUT_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_CHAR_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_INTERVAL_CHAR_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_SERVICE_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MAX_CCCD_RETRIES
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MAX_DISCOVER_RETRIES
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.POST_REFRESH_DISCOVER_RETRY_DELAY_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TAG

@SuppressLint("MissingPermission")
internal fun KeepAliveGattSession.onServiceChanged(gatt: BluetoothGatt) {
    host.mainHandler.post {
        // Initial discovery will fetch the latest database once MTU negotiation settles.
        if (host.destroyed || gatt !== host.bleConnector.activeGatt || !discoveryStartedForGatt) return@post
        Log.i(TAG, "onServiceChanged for ${gatt.device?.address}; re-discovering services")
        val wasSubscribed = keepAliveSubscribedForGatt
        val discoveryPending = discoveryInFlightForGatt || rediscoverAfterInFlightDiscovery
        val pendingDiscoveryTimeoutAtMs = discoveryTimeoutAtMs
        phoneBattery.invalidate()
        host.featureClients.servicesChanged()
        resetKeepAliveSetup()
        host.publishSnapshot(running = true)
        host.powerLink.powerGovernor.onGattServicesChanged()
        host.mediaRoute.clear()
        cancelDiscoverAndCccdRetries()
        discoverRetryCount = 0
        cccdRetryCount = 0
        if (wasSubscribed) {
            gattCacheRefreshedForGatt = false
            probeRediscoveryTriggeredForGatt = false
        }
        host.intervalProber.cancelAllTimers()
        host.intervalProber.inconclusiveReprobeCount = 0
        keepAliveRead.abandon()
        scheduleAbandonedReadDrainTimeout(gatt)
        host.intervalProber.resetState(resetInitialFlag = true)
        if (discoveryPending) {
            // Drain the old callback within the original discovery deadline.
            rediscoverAfterInFlightDiscovery = true
            scheduleDiscoveryTimeout(gatt, pendingDiscoveryTimeoutAtMs)
        } else if (host.powerLink.isWriting) {
            host.powerLink.rediscoverAfterIntervalWrite = true
        } else {
            startServiceDiscovery(gatt)
        }
    }
}

@SuppressLint("MissingPermission")
internal fun KeepAliveGattSession.onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
    host.mainHandler.post {
        if (host.destroyed || gatt !== host.bleConnector.activeGatt) return@post
        if (!discoveryInFlightForGatt && !rediscoverAfterInFlightDiscovery) return@post
        cancelDiscoveryTimeout()
        discoveryInFlightForGatt = false
        if (rediscoverAfterInFlightDiscovery) {
            rediscoverAfterInFlightDiscovery = false
            startServiceDiscovery(gatt)
            return@post
        }
        if (keepAliveSubscribedForGatt) return@post
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "onServicesDiscovered status=$status for ${gatt.device?.address}")
            scheduleDiscoverServicesRetry(gatt, "status=$status")
            return@post
        }
        val services = gatt.services
        val featureCount = services.count { it.uuid == FeatureChannel.SERVICE }
        val basPresent = services.any { it.uuid == PhoneBatteryGattSource.SERVICE }
        Log.i(TAG, "Feature GATT services=$featureCount, basPresent=$basPresent, discovery retry=$discoverRetryCount")
        val matchingServiceCount = services.count { it.uuid == KEEPALIVE_SERVICE_UUID }
        val service = findValidKeepAliveService(gatt)
        val keepAliveChar = service?.getCharacteristic(KEEPALIVE_CHAR_UUID)
        val intervalChar = service?.getCharacteristic(KEEPALIVE_INTERVAL_CHAR_UUID)
        // iOS can expose its system services before Loxis publishes the controls.
        // A Service Changed indication is not guaranteed to arrive on this connection.
        if (matchingServiceCount == 0 && services.any {
                it.uuid == com.gw7.netbridge.ancs.AncsProtocol.SERVICE_UUID ||
                    it.uuid == com.gw7.netbridge.ams.AmsProtocol.SERVICE_UUID
            }
        ) {
            systemServicesOnly = true
            host.featureClients.startIfNeeded(gatt)
            if (discoverRetryCount >= 1 && !gattCacheRefreshedForGatt && isBondedPeer(gatt)) {
                Log.w(
                    TAG,
                    "System-only services after retry=$discoverRetryCount (services=${services.size}); invoking BluetoothGatt.refresh()"
                )
                gattCacheRefreshedForGatt = true
                if (refreshGattCache(gatt, TAG)) {
                    postRefreshDiscoveryAllowedAtMs =
                        SystemClock.elapsedRealtime() + POST_REFRESH_DISCOVER_RETRY_DELAY_MS
                }
            }
            if (isBondedPeer(gatt)) {
                if (discoverRetryCount < MAX_DISCOVER_RETRIES) {
                    scheduleDiscoverServicesRetry(gatt, "Waiting for Loxis controls", systemOnly = true)
                } else if (discoverRetryRunnable == null) {
                    // Keep probing slowly instead of permanently stalling after retry 4/4.
                    val task = Runnable {
                        discoverRetryRunnable = null
                        if (host.destroyed || gatt !== host.bleConnector.activeGatt ||
                            !systemServicesOnly || !isBondedPeer(gatt)) return@Runnable
                        Log.i(TAG, "Slow re-discovery for Loxis controls (systemOnly)")
                        startServiceDiscovery(gatt)
                    }
                    discoverRetryRunnable = task
                    host.mainHandler.postDelayed(task, 60_000L)
                }
            }
            return@post
        }
        if (systemServicesOnly) {
            systemServicesOnly = false
            discoverRetryCount = 0
        }
        if (keepAliveChar != null && intervalChar != null) {
            probeRediscoveryTriggeredForGatt = false
            pendingProbeRediscoveryForGatt = false
        }
        Log.i(
            TAG,
            "Services discovered for ${gatt.device?.address} " +
                "(state=${host.stateMachine.state}, fallback=${host.bleConnector.activeIsFallback}, duplicateKeepAlive=$matchingServiceCount); " +
                "keepAliveChar=${keepAliveChar != null}, intervalChar=${intervalChar != null}"
        )
        if (KeepAliveLinkTuning.shouldRefreshGattCache(
                keepAliveChar != null,
                intervalChar != null,
                serviceCount = services.size,
                attempt = discoverRetryCount,
                alreadyRefreshed = gattCacheRefreshedForGatt,
                maxRetries = MAX_DISCOVER_RETRIES
            )
        ) {
            Log.w(
                TAG,
                "Missing KeepAlive characteristic " +
                    "(keepAliveChar=${keepAliveChar != null}, intervalChar=${intervalChar != null}, " +
                    "services=${services.size}); invoking BluetoothGatt.refresh()"
            )
            // Spend the one refresh attempt even if the platform call fails.
            gattCacheRefreshedForGatt = true
            if (refreshGattCache(gatt, TAG)) {
                postRefreshDiscoveryAllowedAtMs =
                    SystemClock.elapsedRealtime() + POST_REFRESH_DISCOVER_RETRY_DELAY_MS
            }
        }
        if (keepAliveChar == null || (intervalChar == null && discoverRetryCount < MAX_DISCOVER_RETRIES)) {
            scheduleDiscoverServicesRetry(
                gatt,
                if (keepAliveChar == null) "keepAliveChar == null" else "intervalChar == null"
            )
            return@post
        }
        // A restored KeepAlive may be visible before iOS finishes adding the command service.
        // Only delay a previously capable peer once, then allow KeepAlive to proceed.
        if (featureCount == 0 && discoverRetryCount == 0 && host.linkMonitor.connectedAt != null) {
            scheduleDiscoverServicesRetry(gatt, "Waiting for Feature GATT after reconnect")
            return@post
        }
        discoverRetryCount = 0
        cancelDiscoverRetryOnly()
        cccdRetryCount = 0
        keepAliveIntervalCharacteristicForGatt = intervalChar
        if (keepAliveChar.getDescriptor(CCCD_UUID) == null) {
            finishKeepAliveSetup(gatt, keepAliveChar, cccdSubscribed = false)
        } else if (!subscribeToKeepAliveNotifications(gatt, keepAliveChar)) {
            scheduleCccdWriteRetry(gatt, keepAliveChar, -1)
        }
        host.powerLink.flushPendingKeepAliveIntervalWrite(gatt)
    }
}

internal fun refreshGattCache(gatt: BluetoothGatt, tag: String): Boolean {
    return try {
        val refreshMethod = gatt.javaClass.getMethod("refresh")
        val result = refreshMethod.invoke(gatt) as? Boolean ?: false
        Log.i(tag, "BluetoothGatt.refresh() invoked -> $result")
        result
    } catch (e: Exception) {
        Log.w(tag, "BluetoothGatt.refresh() invocation failed: ${e.message}")
        false
    }
}

internal fun KeepAliveGattSession.beginInitialServiceDiscoveryIfNeeded(gatt: BluetoothGatt) {
    if (host.destroyed || gatt !== host.bleConnector.activeGatt || discoveryStartedForGatt) return
    cancelMtuFallback()
    discoveryStartedForGatt = true
    startServiceDiscovery(gatt)
}

@SuppressLint("MissingPermission")
internal fun KeepAliveGattSession.startServiceDiscovery(gatt: BluetoothGatt): Boolean {
    if (host.destroyed || gatt !== host.bleConnector.activeGatt || discoveryInFlightForGatt ||
        rediscoverAfterInFlightDiscovery || pendingKeepAliveCccdDescriptor != null ||
        host.powerLink.isWriting || discoverRetryRunnable != null || deferredDiscoveryRunnable != null
    ) return false
    if (host.featureClients.blocksKeepAlive || phoneBattery.isBusy) {
        host.featureClients.isDiscoveryDeferred = true
        return false
    }
    val remainingMs = KeepAliveLinkTuning.remainingPostRefreshDelayMs(
        postRefreshDiscoveryAllowedAtMs, SystemClock.elapsedRealtime()
    )
    if (remainingMs > 0L) {
        val task = Runnable {
            deferredDiscoveryRunnable = null
            startServiceDiscovery(gatt)
        }
        deferredDiscoveryRunnable = task
        host.mainHandler.postDelayed(task, remainingMs)
        return false
    }
    phoneBattery.invalidate()
    keepAliveIntervalCharacteristicForGatt = null
    val ok = try {
        gatt.discoverServices()
    } catch (se: SecurityException) {
        Log.w(TAG, "discoverServices failed: ${se.message}")
        false
    }
    discoveryInFlightForGatt = ok
    if (ok) {
        scheduleDiscoveryTimeout(gatt)
    } else {
        scheduleDiscoverServicesRetry(gatt, "discoverServices() returned false")
    }
    return ok
}

internal fun KeepAliveGattSession.scheduleDiscoveryTimeout(
    gatt: BluetoothGatt,
    timeoutAtMs: Long = SystemClock.uptimeMillis() + DISCOVERY_TIMEOUT_MS,
    allowSuspendExtension: Boolean = true,
) {
    cancelDiscoveryTimeout()
    val scheduledAtElapsedMs = SystemClock.elapsedRealtime()
    val task = Runnable {
        discoveryTimeoutRunnable = null
        discoveryTimeoutAtMs = 0L
        if (host.destroyed || gatt !== host.bleConnector.activeGatt ||
            (!discoveryInFlightForGatt && !rediscoverAfterInFlightDiscovery)
        ) return@Runnable
        // If uptime lagged behind elapsedRealtime across deep suspend, grant one fresh window
        // (once only, never looping) instead of tearing down an already-recovering link on wake.
        val elapsedSinceSchedule = SystemClock.elapsedRealtime() - scheduledAtElapsedMs
        if (allowSuspendExtension && elapsedSinceSchedule > DISCOVERY_TIMEOUT_MS * 2) {
            Log.i(TAG, "Discovery timer woke after suspend (${elapsedSinceSchedule}ms); granting fresh ${DISCOVERY_TIMEOUT_MS}ms window")
            scheduleDiscoveryTimeout(gatt, allowSuspendExtension = false)
            return@Runnable
        }
        Log.w(TAG, "Service discovery timed out after ${DISCOVERY_TIMEOUT_MS}ms for ${gatt.device?.address}")
        host.bleConnector.reconnectAfterGattSetupFailure("Service discovery timed out")
    }
    discoveryTimeoutRunnable = task
    discoveryTimeoutAtMs = timeoutAtMs
    host.mainHandler.postAtTime(task, timeoutAtMs)
}

internal fun KeepAliveGattSession.cancelDiscoveryTimeout() {
    discoveryTimeoutRunnable?.let { host.mainHandler.removeCallbacks(it) }
    discoveryTimeoutRunnable = null
    discoveryTimeoutAtMs = 0L
}

internal fun KeepAliveGattSession.scheduleDiscoverServicesRetry(
    gatt: BluetoothGatt, reason: String, systemOnly: Boolean = false
) {
    if (host.destroyed || gatt !== host.bleConnector.activeGatt || discoverRetryRunnable != null) return
    if (discoverRetryCount >= MAX_DISCOVER_RETRIES) {
        Log.w(
            TAG,
            "Service discovery exhausted $MAX_DISCOVER_RETRIES retries ($reason) for ${gatt.device?.address}"
        )
        host.bleConnector.reconnectAfterGattSetupFailure("Service discovery failed")
        return
    }
    discoverRetryCount++
    val attempt = discoverRetryCount
    val task = Runnable {
        discoverRetryRunnable = null
        if (host.destroyed || gatt !== host.bleConnector.activeGatt ||
            (systemOnly && (!systemServicesOnly || !isBondedPeer(gatt)))) return@Runnable
        Log.i(
            TAG,
            "Retrying discoverServices() attempt $attempt/$MAX_DISCOVER_RETRIES ($reason)"
        )
        startServiceDiscovery(gatt)
    }
    discoverRetryRunnable = task
    val delayMs = maxOf(
        if (systemOnly) 2_000L shl (attempt - 1) else KeepAliveLinkTuning.discoverRetryDelayMs(attempt),
        KeepAliveLinkTuning.remainingPostRefreshDelayMs(postRefreshDiscoveryAllowedAtMs, SystemClock.elapsedRealtime())
    )
    host.mainHandler.postDelayed(task, delayMs)
}

internal fun KeepAliveGattSession.scheduleCccdWriteRetry(
    gatt: BluetoothGatt,
    characteristic: BluetoothGattCharacteristic,
    status: Int
) {
    if (host.destroyed || gatt !== host.bleConnector.activeGatt) return
    if (cccdRetryCount >= MAX_CCCD_RETRIES) {
        if (status == 129) {
            Log.w(TAG, "KeepAlive CCCD transport failed after retries (status=129); replacing GATT")
            host.bleConnector.reconnectAfterGattSetupFailure("KeepAlive CCCD status 129")
            return
        }
        Log.w(
            TAG,
            "CCCD writeDescriptor exhausted $MAX_CCCD_RETRIES retries (last status=$status); reading characteristic anyway"
        )
        finishKeepAliveSetup(gatt, characteristic, cccdSubscribed = false)
        return
    }
    cccdRetryCount++
    val attempt = cccdRetryCount
    cccdRetryRunnable?.let { host.mainHandler.removeCallbacks(it) }
    val task = Runnable {
        cccdRetryRunnable = null
        if (host.destroyed || gatt !== host.bleConnector.activeGatt) return@Runnable
        Log.i(
            TAG,
            "Retrying CCCD writeDescriptor attempt $attempt/$MAX_CCCD_RETRIES (prev status=$status)"
        )
        val started = subscribeToKeepAliveNotifications(gatt, characteristic)
        if (!started) {
            scheduleCccdWriteRetry(gatt, characteristic, -1)
        }
    }
    cccdRetryRunnable = task
    host.mainHandler.postDelayed(task, CCCD_RETRY_DELAY_MS)
}

@SuppressLint("MissingPermission")
internal fun KeepAliveGattSession.subscribeToKeepAliveNotifications(
    gatt: BluetoothGatt,
    characteristic: BluetoothGattCharacteristic
): Boolean {
    if (host.destroyed || gatt !== host.bleConnector.activeGatt) return false
    val notifySet = try {
        gatt.setCharacteristicNotification(characteristic, true)
    } catch (se: SecurityException) {
        Log.w(TAG, "setCharacteristicNotification failed: ${se.message}")
        false
    }
    val cccd = characteristic.getDescriptor(CCCD_UUID)
    if (cccd == null) {
        Log.w(TAG, "KeepAlive CCCD ($CCCD_UUID) not found; setNotify=$notifySet")
        return false
    }
    if (!notifySet) return false
    val writeStarted = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val rc = gatt.writeDescriptor(
                cccd,
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            )
            if (rc != BluetoothStatusCodes.SUCCESS) {
                Log.w(TAG, "writeDescriptor(CCCD) returned statusCode=$rc")
            }
            rc == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(cccd)
        }
    } catch (se: SecurityException) {
        Log.w(TAG, "writeDescriptor(CCCD) failed: ${se.message}")
        false
    }
    Log.i(
        TAG,
        "KeepAlive subscription requested (state=${host.stateMachine.state}, " +
            "setNotify=$notifySet, cccdWriteStarted=$writeStarted)"
    )
    if (writeStarted) awaitCccdWrite(gatt, cccd)
    return writeStarted
}

internal fun KeepAliveGattSession.cancelDiscoverAndCccdRetries() {
    cancelDiscoverRetryOnly()
    deferredDiscoveryRunnable?.let { host.mainHandler.removeCallbacks(it) }
    deferredDiscoveryRunnable = null
    cancelDiscoveryTimeout()
    cancelCccdRetry()
}

internal fun KeepAliveGattSession.cancelDiscoverRetryOnly() {
    discoverRetryRunnable?.let { host.mainHandler.removeCallbacks(it) }
    discoverRetryRunnable = null
}

internal fun KeepAliveGattSession.cancelCccdRetry() {
    cccdRetryRunnable?.let { host.mainHandler.removeCallbacks(it) }
    cccdRetryRunnable = null
}
