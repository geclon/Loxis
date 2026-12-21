package com.gw7.netbridge

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.os.Looper
import com.gw7.netbridge.ams.AmsProtocol
import com.gw7.netbridge.ams.buildQueueAttributesSubscription
import java.time.Duration
import java.util.UUID
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothGatt

@Implements(BluetoothGatt::class)
class RecordingFeatureGatt : ShadowBluetoothGatt() {
    @RealObject private lateinit var gatt: BluetoothGatt
    var busyWrites = 0
    var failedWrites = 0
    var reportWrites = true
    var mtuRequestAccepted = true
    var reportMtu = true
    var rejectQueueSubscription = false
    val descriptorStatuses = ArrayDeque<Int>()
    var refreshCount = 0
    var refreshFails = false

    @Implementation
    protected fun refresh(): Boolean {
        refreshCount++
        if (refreshFails) throw SecurityException("Refresh unavailable")
        return true
    }
    var attributeReadValue: ByteArray? = null
    val mtuRequests = mutableListOf<Int>()
    val attempts = mutableListOf<Pair<UUID, ByteArray>>()

    @Implementation
    protected override fun requestMtu(mtu: Int): Boolean {
        mtuRequests.add(mtu)
        return mtuRequestAccepted && (!reportMtu || super.requestMtu(mtu))
    }

    @Implementation
    protected fun readCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        val value = attributeReadValue ?: return super.readIncomingCharacteristic(characteristic)
        gattCallback.onCharacteristicRead(gatt, characteristic, value, BluetoothGatt.GATT_SUCCESS)
        return true
    }

    @Implementation
    protected override fun writeCharacteristic(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        writeType: Int
    ): Int {
        attempts.add(characteristic.uuid to value.copyOf())
        if (busyWrites > 0) {
            busyWrites--
            return BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY
        }
        val failed = failedWrites > 0
        if (failed) failedWrites--
        val rejected = rejectQueueSubscription && characteristic.uuid == AmsProtocol.ENTITY_UPDATE_UUID &&
            value.contentEquals(buildQueueAttributesSubscription())
        if (reportWrites) {
            val status = if (failed || rejected) BluetoothGatt.GATT_FAILURE else BluetoothGatt.GATT_SUCCESS
            gattCallback.onCharacteristicWrite(gatt, characteristic, status)
        }
        return BluetoothStatusCodes.SUCCESS
    }

    @Implementation
    protected fun writeDescriptor(descriptor: BluetoothGattDescriptor, value: ByteArray): Int {
        gattCallback.onDescriptorWrite(gatt, descriptor, descriptorStatuses.removeFirstOrNull() ?: BluetoothGatt.GATT_SUCCESS)
        return BluetoothStatusCodes.SUCCESS
    }
}

internal class FeatureGattTestDevice(
    private val service: BluetoothGattService
) {
    private val manager = checkNotNull(RuntimeEnvironment.getApplication().getSystemService(BluetoothManager::class.java))
    val device: BluetoothDevice = checkNotNull(manager.adapter).getRemoteDevice("02:00:00:00:00:01")
    private val shadowDevice = shadowOf(device).apply { setBondState(BluetoothDevice.BOND_BONDED) }
    val connections: List<BluetoothGatt> get() = shadowDevice.bluetoothGatts
    val gatt: BluetoothGatt get() = connections.last()
    val recording: RecordingFeatureGatt get() = Shadow.extract(gatt)

    fun finishConnecting() {
        recording.addDiscoverableService(service)
        service.characteristics.forEach(recording::allowCharacteristicNotification)
        recording.gattCallback.onConnectionStateChange(
            gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED
        )
        advance(0)
    }

    fun disconnect() {
        recording.gattCallback.onConnectionStateChange(gatt, 133, BluetoothProfile.STATE_DISCONNECTED)
        advance(0)
    }

    fun serviceChanged() {
        recording.gattCallback.onServiceChanged(gatt)
        advance(0)
    }

    fun notify(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        recording.gattCallback.onCharacteristicChanged(gatt, characteristic, value)
        advance(0)
    }

    companion object {
        fun advance(ms: Long) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        }
    }
}

internal fun BluetoothGattService.characteristic(
    uuid: UUID,
    properties: Int,
    cccdUuid: UUID? = null
): BluetoothGattCharacteristic = BluetoothGattCharacteristic(
    uuid, properties, BluetoothGattCharacteristic.PERMISSION_WRITE
).also { characteristic ->
    if (cccdUuid != null) {
        characteristic.addDescriptor(BluetoothGattDescriptor(cccdUuid, BluetoothGattDescriptor.PERMISSION_WRITE))
    }
    addCharacteristic(characteristic)
}
