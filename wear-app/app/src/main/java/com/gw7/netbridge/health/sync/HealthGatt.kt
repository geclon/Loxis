package com.gw7.netbridge.health.sync

import android.bluetooth.BluetoothGattCharacteristic as Ch
import android.bluetooth.BluetoothGattService
import java.util.UUID

internal object HealthGatt {
    val serviceId:UUID=UUID.fromString("c20c1c98-416d-49d4-beca-8af667cab701")
    val mailbox:UUID=UUID.fromString("c20c1c98-416d-49d4-beca-8af667cab702")
    fun service()=BluetoothGattService(serviceId,BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
        // No plaintext, Just Works, notifications, descriptors, advertising or connection of our own.
        addCharacteristic(Ch(mailbox,Ch.PROPERTY_READ or Ch.PROPERTY_WRITE,
            Ch.PERMISSION_READ_ENCRYPTED_MITM or Ch.PERMISSION_WRITE_ENCRYPTED_MITM))
    }
}
