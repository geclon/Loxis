package com.gw7.netbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor

internal class KeepAliveGattCallback(
    private val connector: KeepAliveBleConnector,
    private val session: KeepAliveGattSession
) : BluetoothGattCallback() {
    override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) =
        session.onPhyUpdate(gatt, txPhy, rxPhy, status)

    // Android dispatches this callback at runtime, but SDK 35 hides it from the public stubs.
    @Suppress("UNUSED_PARAMETER", "unused")
    @SuppressLint("MissingPermission")
    fun onConnectionUpdated(
        gatt: BluetoothGatt,
        interval: Int,
        latency: Int,
        timeout: Int,
        status: Int
    ) =
        session.onConnectionUpdated(gatt, interval, latency, timeout, status)

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) =
        session.onMtuChanged(gatt, mtu, status)

    @SuppressLint("MissingPermission")
    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) =
        connector.onConnectionStateChange(gatt, status, newState)

    @SuppressLint("MissingPermission")
    override fun onServiceChanged(gatt: BluetoothGatt) =
        session.onServiceChanged(gatt)

    @SuppressLint("MissingPermission")
    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) =
        session.onServicesDiscovered(gatt, status)

    @SuppressLint("MissingPermission")
    override fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        status: Int
    ) =
        session.onCharacteristicRead(gatt, characteristic, value, status)

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    @SuppressLint("MissingPermission")
    override fun onCharacteristicRead(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int
    ) =
        session.onCharacteristicRead(gatt, characteristic, characteristic.value ?: ByteArray(0), status)

    @SuppressLint("MissingPermission")
    override fun onDescriptorWrite(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        status: Int
    ) =
        session.onDescriptorWrite(gatt, descriptor, status)

    @SuppressLint("MissingPermission")
    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ) =
        session.onCharacteristicChanged(gatt, characteristic, value)

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    @SuppressLint("MissingPermission")
    override fun onCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ) =
        session.onCharacteristicChanged(gatt, characteristic, characteristic.value ?: ByteArray(0))

    @SuppressLint("MissingPermission")
    override fun onCharacteristicWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int
    ) =
        session.onCharacteristicWrite(gatt, characteristic, status)
}
