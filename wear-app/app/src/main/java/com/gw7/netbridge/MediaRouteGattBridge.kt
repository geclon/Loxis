package com.gw7.netbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.os.Handler
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.CCCD_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.MEDIA_ROUTE_STATE_CHAR_UUID
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.TARGET_MTU_BYTES
import com.gw7.netbridge.ams.LivePhoneBridgeRegistry

internal class MediaRouteGattBridge(
    private val mainHandler: Handler,
    private val isDestroyed: () -> Boolean,
    private val getActiveGatt: () -> BluetoothGatt?,
    private val getNegotiatedMtu: () -> Int,
    private val canStartGattOp: () -> Boolean,
    private val onOpFinishedOrCleared: () -> Unit,
    private val resumeDeferredProbe: () -> Unit
) {
    private enum class RouteGattOp { MTU, CCCD, READ }
    private class RouteGattLink(
        val gatt: BluetoothGatt,
        val state: BluetoothGattCharacteristic
    ) {
        var setup: RouteGattOp? = RouteGattOp.MTU
    }
    @Volatile private var routeLink: RouteGattLink? = null
    private var routeGattOp: RouteGattOp? = null
    private val routePump = Runnable { pump() }
    private val routeTimeout = Runnable {
        if (routeGattOp == RouteGattOp.MTU) finishOp(RouteGattOp.MTU)
        else {
            clear()
            resumeDeferredProbe()
        }
    }

    val isBusy: Boolean get() = routeGattOp != null
    val hasLink: Boolean get() = routeLink != null

    fun prepare(gatt: BluetoothGatt, service: BluetoothGattService?) {
        if (routeLink != null || service == null) return
        val state = service.getCharacteristic(MEDIA_ROUTE_STATE_CHAR_UUID) ?: return
        routeLink = RouteGattLink(gatt, state).apply {
            if (getNegotiatedMtu() >= 247) setup = RouteGattOp.CCCD
        }
        schedulePump()
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun pump() {
        mainHandler.removeCallbacks(routePump)
        val link = routeLink ?: return
        if (isDestroyed() || getActiveGatt() !== link.gatt || isBusy) return
        if (link.setup == RouteGattOp.MTU && getNegotiatedMtu() >= 247) link.setup = RouteGattOp.CCCD
        val operation = link.setup ?: return
        if (!canStartGattOp()) return

        val started = try {
            when (operation) {
                RouteGattOp.MTU -> link.gatt.requestMtu(TARGET_MTU_BYTES)
                RouteGattOp.CCCD -> subscribeMediaRoute(link)
                RouteGattOp.READ -> link.gatt.readCharacteristic(link.state)
            }
        } catch (_: SecurityException) {
            false
        }
        routeGattOp = operation
        if (started) mainHandler.postDelayed(routeTimeout, 1_500L)
        else finishOp(operation)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun subscribeMediaRoute(link: RouteGattLink): Boolean {
        val state = link.state
        val descriptor = state.getDescriptor(CCCD_UUID) ?: return false
        if (!link.gatt.setCharacteristicNotification(state, true)) return false
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            link.gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            descriptor.value = value
            link.gatt.writeDescriptor(descriptor)
        }
    }

    fun schedulePump() {
        mainHandler.post(routePump)
    }

    fun onMtuChanged(gatt: BluetoothGatt) {
        if (gatt === routeLink?.gatt) finishOp(RouteGattOp.MTU)
    }

    fun onDescriptorWrite(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        characteristic: BluetoothGattCharacteristic? = descriptor.characteristic
    ): Boolean {
        if (gatt !== getActiveGatt() || descriptor.uuid != CCCD_UUID || characteristic !== routeLink?.state) {
            return false
        }
        finishOp(RouteGattOp.CCCD)
        return true
    }

    fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        valueCopy: ByteArray,
        status: Int
    ): Boolean {
        if (gatt !== getActiveGatt() || characteristic !== routeLink?.state) return false
        if (status == BluetoothGatt.GATT_SUCCESS) {
            LivePhoneBridgeRegistry.reportCompanionVolume(valueCopy.toString(Charsets.UTF_8))
        }
        finishOp(RouteGattOp.READ)
        return true
    }

    fun onCharacteristicChanged(
        characteristic: BluetoothGattCharacteristic,
        payloadBytes: ByteArray
    ): Boolean {
        if (characteristic !== routeLink?.state) return false
        LivePhoneBridgeRegistry.reportCompanionVolume(payloadBytes.toString(Charsets.UTF_8))
        return true
    }

    private fun finishOp(operation: RouteGattOp) {
        if (routeGattOp != operation) return
        mainHandler.removeCallbacks(routeTimeout)
        routeGattOp = null
        routeLink?.setup = when (operation) {
            RouteGattOp.MTU -> RouteGattOp.CCCD
            RouteGattOp.CCCD -> RouteGattOp.READ
            RouteGattOp.READ -> null
        }
        onOpFinishedOrCleared()
        resumeDeferredProbe()
        schedulePump()
    }

    // Service rediscovery and teardown clear the route without restarting a deferred probe.
    fun clear() {
        routeLink = null
        routeGattOp = null
        mainHandler.removeCallbacks(routeTimeout)
        mainHandler.removeCallbacks(routePump)
        onOpFinishedOrCleared()
    }
}
