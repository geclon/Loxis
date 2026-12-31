package com.gw7.netbridge

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.os.Handler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class WatchBatteryServerTest {
    @Test
    fun bondedClientReadsLatestPercentAndControlsItsOwnSubscription() {
        val context = RuntimeEnvironment.getApplication()
        val manager = checkNotNull(context.getSystemService(BluetoothManager::class.java))
        val phone = manager.adapter.getRemoteDevice("02:00:00:00:00:AF")
        shadowOf(phone).setBondState(BluetoothDevice.BOND_BONDED)
        val battery = WatchBatteryServer(context)
        val handler = ReflectionHelpers.getField<Handler>(battery, "handler")
        fun flush() {
            val task = FutureTask { Unit }
            handler.post(task)
            task.get(10, TimeUnit.SECONDS)
        }
        try {
            battery.update(76)
            battery.start(manager)
            flush()
            val session = ReflectionHelpers.getField<Any>(battery, "current")
            val server = ReflectionHelpers.getField<BluetoothGattServer>(session, "server")
            val shadow = shadowOf(server)
            val callback = shadow.gattServerCallback
            val service = server.services.single()
            val level = service.characteristics.single()
            val cccd = level.descriptors.single()
            callback.onServiceAdded(0, service)
            callback.onCharacteristicReadRequest(phone, 1, 0, level)
            battery.update(75)
            callback.onCharacteristicReadRequest(phone, 2, 0, level)
            callback.onDescriptorReadRequest(phone, 3, 0, cccd)
            flush()
            assertArrayEquals(byteArrayOf(76), shadow.responses[0])
            assertArrayEquals(byteArrayOf(75), shadow.responses[1])
            assertArrayEquals(byteArrayOf(0, 0), shadow.responses[2])
            for ((write, expected) in listOf(2 to 0, 1 to 1, 0 to 0)) {
                shadow.clearResponses()
                callback.onDescriptorWriteRequest(phone, 4, cccd, false, false, 0, byteArrayOf(write.toByte(), 0))
                callback.onDescriptorReadRequest(phone, 5, 0, cccd)
                flush()
                assertArrayEquals(byteArrayOf(expected.toByte(), 0), shadow.responses.single())
            }
            shadow.clearResponses()
            battery.stop()
            callback.onCharacteristicReadRequest(phone, 6, 0, level)
            flush()
            assertEquals(true, shadow.isClosed)
            assertEquals(0, shadow.responses.size)
        } finally {
            battery.destroy()
        }
    }

    @Test
    fun scalesWatchReadingsWithoutReportingInvalidDataAsEmpty() {
        assertEquals(0, watchBatteryPercent(0, 100))
        assertEquals(100, watchBatteryPercent(200, 200))
        assertEquals(67, watchBatteryPercent(2, 3))
        assertNull(watchBatteryPercent(-1, 100))
        assertNull(watchBatteryPercent(101, 100))
        assertNull(watchBatteryPercent(0, 0))
    }

    @Test
    fun exposesEncryptedBatteryLevelAndNotificationConfiguration() {
        val service = WatchBatteryServer.batteryService()
        assertEquals(BluetoothGattService.SERVICE_TYPE_PRIMARY, service.type)
        assertEquals(UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"), service.uuid)
        val level = service.characteristics.single()
        assertEquals(UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb"), level.uuid)
        assertEquals(BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED, level.permissions)
        assertEquals(BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY, level.properties)
        val cccd = level.descriptors.single()
        assertEquals(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), cccd.uuid)
        assertEquals(BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED, cccd.permissions)
    }
}
