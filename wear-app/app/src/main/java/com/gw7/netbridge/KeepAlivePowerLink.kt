package com.gw7.netbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.INTERVAL_WRITE_RETRY_DELAY_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_INTERVAL_CHAR_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_WRITE_TIMEOUT_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MAX_INTERVAL_WRITE_RETRIES
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MAX_POWER_CONTROL_WRITE_RETRIES
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.POWER_CONTROL_WRITE_RETRY_DELAY_MS
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TAG
import com.gw7.netbridge.feature.FeatureChannel

internal class KeepAlivePowerLink(private val host: BleCentralKeepAliveService) {
    internal var pendingIntervalWrite: String? = null
    private class PowerControlWrite(val frame: LinkPowerFrame) {
        var attempts = 0
    }

    private val powerControlsByFrame = mutableMapOf<LinkPowerFrame, PowerControlWrite>()
    private val pendingPowerControls = ArrayDeque<PowerControlWrite>()
    private var pendingPowerObservation: LinkPowerFrame? = null
    private var pendingDropWake: ByteArray? = null
    private val powerControlRetryToken = Any()
    private data class KeepAliveWrite(
        val characteristic: BluetoothGattCharacteristic,
        val legacyInterval: String?,
        val powerControl: PowerControlWrite?
    )
    private var inFlightIntervalWrite: KeepAliveWrite? = null
    private var intervalWriteDeadline: Runnable? = null
    internal var rediscoverAfterIntervalWrite = false
    private var intervalWriteRetryCount = 0
    private var intervalWriteRetryRunnable: Runnable? = null
    internal var verifiedIntervalForGatt: String? = null

    internal val powerGovernor = LinkPowerGovernor(
        GattPriorityRequester(::requestGattPriority),
        LinkPowerFrameSender(::queueLinkPowerFrame),
        TimeProvider(SystemClock::elapsedRealtime),
        host.powerTimers,
        waitForWriteAttempt = true,
        onLegacyFallback = ::restoreLegacyIntervalReport,
        onPeerSessionLost = {
            host.bleConnector.activeGatt?.let { host.featureClients.featureChannel.onPeerSessionLost(it) }
        },
        onStateChanged = host::publishPowerState
    )

    @SuppressLint("MissingPermission")
    private fun requestGattPriority(priority: Int): Boolean = try {
        host.bleConnector.activeGatt?.requestConnectionPriority(priority) == true
    } catch (error: SecurityException) {
        Log.w(TAG, "Could not request GATT connection priority $priority", error)
        false
    }

    fun resetWrites() {
        intervalWriteRetryRunnable?.let { host.mainHandler.removeCallbacks(it) }
        intervalWriteRetryRunnable = null
        pendingIntervalWrite = null
        pendingPowerControls.clear()
        powerControlsByFrame.clear()
        pendingPowerObservation = null
        pendingDropWake = null
        host.mainHandler.removeCallbacksAndMessages(powerControlRetryToken)
        intervalWriteRetryCount = 0
    }

    fun cancelLegacyWrite() {
        intervalWriteRetryRunnable?.let { host.mainHandler.removeCallbacks(it) }
        intervalWriteRetryRunnable = null
        pendingIntervalWrite = null
    }

    val isWriting get() = inFlightIntervalWrite != null
    fun isPowerIdleForWakeLock() = !isWriting && pendingPowerControls.isEmpty() &&
        pendingPowerObservation == null && !powerGovernor.hasPendingPowerTransition

    @SuppressLint("MissingPermission")
    fun onCharacteristicWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int
    ) {
        val charUuid = characteristic.uuid
        host.mainHandler.post {
            if (host.destroyed || gatt !== host.bleConnector.activeGatt) return@post
            if (charUuid == FeatureChannel.INPUT) {
                host.featureClients.characteristicWritten(gatt, characteristic, status)
                return@post
            }
            val completed = inFlightIntervalWrite ?: return@post
            if (charUuid != KEEPALIVE_INTERVAL_CHAR_UUID || characteristic !== completed.characteristic) {
                return@post
            }
            clearInFlightKeepAliveWrite()
            if (rediscoverAfterIntervalWrite) {
                rediscoverAfterIntervalWrite = false
                host.gattSession.startServiceDiscovery(gatt)
                return@post
            }
            Log.i(TAG, "KeepAlive write (7A1F0012) completed with status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                completed.powerControl?.let { retryPowerControl(gatt, it) }
            }
            if (completed.legacyInterval != null && !powerGovernor.isAdaptiveActive) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    intervalWriteRetryCount = 0
                } else {
                    scheduleIntervalWriteRetry(gatt, pendingIntervalWrite ?: completed.legacyInterval)
                }
            }
            host.gattSession.resumePendingKeepAliveSetupRead(gatt)
            flushPendingKeepAliveIntervalWrite(gatt)
            host.releasePowerTransitionWakeLockIfIdle()
            host.intervalProber.resumeDeferredProbe()
            if (host.mediaRoute.hasLink) host.mediaRoute.schedulePump()
            host.featureClients.keepAliveFinished()
        }
    }

    internal fun queueDropWake(gatt: BluetoothGatt, payload: ByteArray) {
        if (host.destroyed || gatt !== host.bleConnector.activeGatt) return
        pendingDropWake = payload
        flushPendingKeepAliveIntervalWrite(gatt)
    }

    internal fun queueOrWriteKeepAliveInterval(gatt: BluetoothGatt, intervalStr: String) {
        if (host.destroyed || gatt !== host.bleConnector.activeGatt || powerGovernor.isAdaptiveActive) return
        pendingIntervalWrite = intervalStr
        flushPendingKeepAliveIntervalWrite(gatt)
    }

    private fun restoreLegacyIntervalReport() {
        val gatt = host.bleConnector.activeGatt ?: return
        verifiedIntervalForGatt = null
        queueOrWriteKeepAliveInterval(gatt, KeepAliveIntervalCalculator.INTERVAL_15MS)
    }

    private fun queueLinkPowerFrame(frame: LinkPowerFrame) {
        if (frame.type == LinkPowerType.OBS) {
            pendingPowerObservation = frame
        } else {
            powerControlsByFrame.keys.removeAll { !powerGovernor.isFrameCurrent(it) }
            // An ACK timeout retransmits the same epoch/sequence and shares its GATT retry budget.
            val control = powerControlsByFrame.getOrPut(frame) { PowerControlWrite(frame) }
            if (control !in pendingPowerControls) pendingPowerControls.addLast(control)
        }
        host.bleConnector.activeGatt?.let(::flushPendingKeepAliveIntervalWrite)
    }

    @SuppressLint("MissingPermission")
    internal fun flushPendingKeepAliveIntervalWrite(gatt: BluetoothGatt) {
        if (host.destroyed || gatt !== host.bleConnector.activeGatt || !host.gattSession.keepAliveSubscribedForGatt) return
        if (inFlightIntervalWrite != null || !host.gattSession.keepAliveRead.canStart || host.intervalProber.probeInProgress || host.featureClients.blocksKeepAlive ||
            host.gattSession.phoneBattery.isBusy ||
            host.gattSession.pendingKeepAliveCccdDescriptor != null || host.gattSession.cccdRetryRunnable != null ||
            host.mediaRoute.isBusy || host.gattSession.discoveryInFlightForGatt || rediscoverAfterIntervalWrite
        ) return
        val intervalChar = host.gattSession.keepAliveIntervalCharacteristicForGatt ?: return
        var observation: LinkPowerFrame? = null
        val powerControl = if (host.gattSession.keepAliveSubscribedViaCccdForGatt) {
            pendingPowerControls.removeAll { !powerGovernor.isFrameCurrent(it.frame) }
            val nextControl = pendingPowerControls.firstOrNull()
            val nextObservation = pendingPowerObservation?.takeIf(powerGovernor::isFrameCurrent)
            if (nextObservation != null && (nextControl == null || nextObservation.seq < nextControl.frame.seq)) {
                pendingPowerObservation = null
                observation = nextObservation
                null
            } else {
                pendingPowerControls.removeFirstOrNull()
            }
        } else null
        if (powerControl != null) {
            if (powerControl.attempts > MAX_POWER_CONTROL_WRITE_RETRIES) {
                powerGovernor.onFrameWriteFailed(powerControl.frame, retriesExhausted = true)
                host.mainHandler.post { flushPendingKeepAliveIntervalWrite(gatt) }
                return
            }
            powerControl.attempts++
        }
        val frame = powerControl?.frame ?: observation

        val legacy = if (frame == null && !powerGovernor.isAdaptiveActive && intervalWriteRetryRunnable == null) {
            pendingIntervalWrite.also { pendingIntervalWrite = null }
        } else null
        // Drop shares the interval characteristic, so its completion must use the same GATT slot.
        val dropWake = if (frame == null && legacy == null) pendingDropWake.also { pendingDropWake = null } else null
        val payload = frame?.let(LinkPowerProtocol::encode) ?: legacy?.toByteArray(Charsets.US_ASCII) ?: dropWake ?: return
        frame?.let(powerGovernor::onFrameWriteAttempted)
        val writeStarted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val rc = gatt.writeCharacteristic(
                    intervalChar,
                    payload,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                )
                if (rc != BluetoothStatusCodes.SUCCESS) {
                    Log.w(TAG, "writeCharacteristic(7A1F0012) returned statusCode=$rc")
                }
                rc == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                intervalChar.value = payload
                @Suppress("DEPRECATION")
                intervalChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(intervalChar)
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "writeCharacteristic(7A1F0012) failed: ${se.message}")
            false
        }
        Log.d(TAG, "writeCharacteristic(7A1F0012, ${frame?.type ?: legacy ?: "L Drop wake"}) started=$writeStarted")
        if (writeStarted) {
            val write = KeepAliveWrite(intervalChar, legacy, powerControl)
            inFlightIntervalWrite = write
            val timeout = Runnable {
                if (!host.destroyed && gatt === host.bleConnector.activeGatt && inFlightIntervalWrite === write) {
                    host.bleConnector.reconnectAfterGattSetupFailure("KeepAlive write timed out")
                }
            }
            intervalWriteDeadline = timeout
            host.mainHandler.postDelayed(timeout, KEEPALIVE_WRITE_TIMEOUT_MS)
        } else if (legacy != null) {
            scheduleIntervalWriteRetry(gatt, legacy)
        } else {
            powerControl?.let { retryPowerControl(gatt, it) }
            host.mainHandler.post { flushPendingKeepAliveIntervalWrite(gatt) }
        }
    }

    private fun retryPowerControl(gatt: BluetoothGatt, control: PowerControlWrite) {
        // While GATT was busy, the ACK timeout may already have queued this frame again.
        if (!powerGovernor.isFrameCurrent(control.frame) || control in pendingPowerControls ||
            powerControlsByFrame[control.frame] !== control
        ) return
        val attempt = control.attempts
        val retriesExhausted = attempt > MAX_POWER_CONTROL_WRITE_RETRIES
        powerGovernor.onFrameWriteFailed(control.frame, retriesExhausted)
        if (retriesExhausted) return
        host.mainHandler.postDelayed({
            if (!host.destroyed && gatt === host.bleConnector.activeGatt && powerGovernor.isFrameCurrent(control.frame) &&
                powerControlsByFrame[control.frame] === control && control.attempts == attempt &&
                control !in pendingPowerControls
            ) {
                pendingPowerControls.addFirst(control)
                flushPendingKeepAliveIntervalWrite(gatt)
            }
        }, powerControlRetryToken, POWER_CONTROL_WRITE_RETRY_DELAY_MS)
    }

    internal fun clearInFlightKeepAliveWrite() {
        intervalWriteDeadline?.let { host.mainHandler.removeCallbacks(it) }
        intervalWriteDeadline = null
        inFlightIntervalWrite = null
    }

    private fun scheduleIntervalWriteRetry(gatt: BluetoothGatt, intervalStr: String) {
        if (intervalWriteRetryCount >= MAX_INTERVAL_WRITE_RETRIES) {
            Log.w(TAG, "KeepAlive interval write exhausted $MAX_INTERVAL_WRITE_RETRIES retries")
            pendingIntervalWrite = null
            intervalWriteRetryCount = 0
            if (host.mediaRoute.hasLink) host.mediaRoute.schedulePump()
            return
        }
        pendingIntervalWrite = intervalStr
        intervalWriteRetryCount++
        val task = Runnable {
            intervalWriteRetryRunnable = null
            flushPendingKeepAliveIntervalWrite(gatt)
        }
        intervalWriteRetryRunnable = task
        host.mainHandler.postDelayed(task, INTERVAL_WRITE_RETRY_DELAY_MS)
    }
}
