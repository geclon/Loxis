package com.gw7.netbridge.ancs

import android.Manifest
import android.content.Intent
import android.bluetooth.BluetoothDevice
import android.app.NotificationManager
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import com.gw7.netbridge.FeatureGattTestDevice
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.RecordingFeatureGatt
import com.gw7.netbridge.characteristic
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [RecordingFeatureGatt::class])
class AncsSwipeDismissTest {
    private val app = RuntimeEnvironment.getApplication()
    private val client = AncsClient.get(app)
    private val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private val service = BluetoothGattService(AncsProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
    private val phone = FeatureGattTestDevice(service)
    private val source = service.characteristic(
        AncsProtocol.NOTIFICATION_SOURCE_UUID, BluetoothGattCharacteristic.PROPERTY_NOTIFY, AncsProtocol.CCCD_UUID
    )
    private val data = service.characteristic(
        AncsProtocol.DATA_SOURCE_UUID, BluetoothGattCharacteristic.PROPERTY_NOTIFY, AncsProtocol.CCCD_UUID
    )

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
        service.characteristic(AncsProtocol.CONTROL_POINT_UUID, BluetoothGattCharacteristic.PROPERTY_WRITE)
        client.start(phone.device)
        phone.finishConnecting()
        assertEquals(AncsState.SUBSCRIBED, client.state.value)
    }

    @After
    fun stop() = client.stop()

    private val mail = "com.example.mail"

    /** Return the posted card's own PendingIntent, not a test-generated action. */
    private fun publish(uid: Int, appId: String = mail, sender: String = "Sender", label: String? = "Clear",
                        category: Int = AncsCategoryId.EMAIL.id, extraFlags: Int = 0): Intent {
        val flags = extraFlags or (if (label != null) AncsEventFlags.NEGATIVE_ACTION else 0)
        event(0, uid, flags, category)
        answer(uid, appId, sender, label, flags)
        val notificationId = if (appId == AncsNotificationPoster.IMESSAGE)
            AncsNotificationPoster.threadNotificationId(appId, sender) else uid
        val card = manager.activeNotifications.single { it.id == notificationId }.notification
        val intent = shadowOf(checkNotNull(card.deleteIntent)).savedIntent
        assertEquals(AncsDismissReceiver::class.java.name, checkNotNull(intent.component).className)
        return intent
    }

    private fun uidBytes(uid: Int) =
        byteArrayOf(uid.toByte(), (uid ushr 8).toByte(), (uid ushr 16).toByte(), (uid ushr 24).toByte())

    private fun event(type: Int, uid: Int, flags: Int = 0, category: Int = AncsCategoryId.EMAIL.id) =
        phone.notify(source, byteArrayOf(type.toByte(), flags.toByte(), category.toByte(), 1) + uidBytes(uid))

    private fun answer(uid: Int, appId: String, sender: String, label: String?, flags: Int) {
        fun field(id: Int, value: String): ByteArray {
            val bytes = value.encodeToByteArray()
            return byteArrayOf(id.toByte(), bytes.size.toByte(), 0) + bytes
        }
        var reply = byteArrayOf(0) + uidBytes(uid) + field(0, appId) + field(1, sender) +
            field(2, "") + field(3, "Test message") + field(5, "")
        if (flags and AncsEventFlags.POSITIVE_ACTION != 0) reply += field(6, "Continue")
        if (label != null) reply += field(7, label)
        phone.notify(data, reply)
        if (phone.recording.attempts.last().second.first().toInt() == 1) {
            phone.notify(data, byteArrayOf(1) + appId.encodeToByteArray() + byteArrayOf(0) + field(0, "Test app"))
        }
    }

    private fun swipe(intent: Intent) {
        // Config.NONE: deliver the real deleteIntent to the production receiver explicitly.
        AncsDismissReceiver().onReceive(app, intent)
        advance(0)
    }

    private fun assertCleared(vararg uids: Int) {
        val writes = phone.recording.attempts.filter { it.first == AncsProtocol.CONTROL_POINT_UUID && it.second[0].toInt() == 2 }
            .map { it.second }.sortedBy { it[1].toInt() }
        assertEquals("ANCS clear write count", uids.size, writes.size)
        for ((uid, command) in uids.sorted().zip(writes)) {
            assertArrayEquals(byteArrayOf(2) + uidBytes(uid) + byteArrayOf(1), command)
        }
    }

    @Test fun swipeOfOfferedClearReachesIPhoneOnce() {
        val intent = publish(42)
        swipe(intent)
        assertEquals(0, client.activeNotificationCount.value)
        assertCleared(42)
        swipe(intent)
        assertCleared(42)
    }

    @Test fun callsUnsafeVerbsAndAbsentNegativeActionStayLocal() {
        listOf("Delete", "Clear history", "Clear all", "Видалити", "Decline", "Dismiss", null).forEachIndexed { i, verb ->
            swipe(publish(i + 1, label = verb, extraFlags = AncsEventFlags.POSITIVE_ACTION))
        }
        for (cat in listOf(AncsCategoryId.INCOMING_CALL, AncsCategoryId.MISSED_CALL, AncsCategoryId.VOICEMAIL)) {
            swipe(publish(20 + cat.id, category = cat.id))
        }
        assertEquals(0, client.activeNotificationCount.value)
        assertCleared()
    }

    @Test fun swipingCurrentThreadClearsOnlyItsExplicitlyEligibleMembers() {
        val messenger = AncsNotificationPoster.IMESSAGE
        val stale = publish(1, messenger, "Alice")
        publish(2, messenger, "Alice", label = "Delete message")
        val current = publish(3, messenger, "Alice", label = "Очистити")
        publish(4, messenger, "Bob")
        swipe(stale)
        assertCleared()
        swipe(current)
        assertCleared(1, 3)
        assertEquals(1, client.activeNotificationCount.value)
        swipe(current)
        assertCleared(1, 3)
    }

    @Test fun queuedClearIsCancelledOnModificationRemovalFilterChangeAndReconnect() {
        val current = (1..4).map { publish(it, appId = "com.example.app$it") }
        event(0, 88) // Hold subsequent actions behind an outstanding attributes read.
        current.forEach(::swipe)
        assertCleared()
        event(1, 1, AncsEventFlags.NEGATIVE_ACTION)
        event(2, 2)
        check(AncsNotificationStore.get(app).setAppAllowed("com.example.app3", false))
        advance(0)
        answer(88, mail, "Blocker", null, 0)
        assertCleared(4)
        val fifth = publish(5)
        event(0, 89)
        swipe(fifth)
        phone.disconnect()
        advance(2_000)
        phone.finishConnecting()
        publish(5)
        swipe(fifth)
        assertCleared() // The newly connected GATT has its own recording.
    }

    @Test fun duplicateAddedUidInGroupedCardDoesNotSuppressTheReplacement() {
        val m = AncsNotificationPoster.IMESSAGE
        publish(1, m, "Alice")
        val current = publish(2, m, "Alice")
        event(0, 1, AncsEventFlags.NEGATIVE_ACTION)
        swipe(current)
        answer(1, m, "Bob", "Clear", AncsEventFlags.NEGATIVE_ACTION)
        assertCleared(2)
        assertEquals(1, client.activeNotificationCount.value)
    }

    @Test fun noLongerBondedPeerDoesNotReceiveQueuedClear() {
        val n = publish(42)
        event(0, 88)
        swipe(n)
        shadowOf(phone.device).setBondState(BluetoothDevice.BOND_NONE)
        answer(88, mail, "Blocker", null, 0)
        assertCleared()
    }

    @Test fun phoneRemovedEchoDoesNotCancelAnotherConversationWithTheSameNumericAndroidId() {
        val m = AncsNotificationPoster.IMESSAGE
        val bobAndroidId = AncsNotificationPoster.threadNotificationId(m, "Bob")
        publish(9, m, "Bob")
        val alice = publish(bobAndroidId, m, "Alice")
        swipe(alice)
        assertCleared(bobAndroidId)
        event(2, bobAndroidId)
        assertEquals(1, client.activeNotificationCount.value)
        check(manager.activeNotifications.any { it.id == bobAndroidId && it.tag == "gw7_ancs" })
    }

    @Test fun clearLabelIsExactAndNotTheWatchLocale() {
        val flags = AncsEventFlags(AncsEventFlags.NEGATIVE_ACTION)
        listOf("Clear", "Очистити", "Dismiss Notification", "Mitteilung entfernen", "Borrar notificación",
               "Effacer la notification", "Wyczyść powiadomienie").forEach { check(isSwipeClearAction(mail, 6, flags, it)) }
        listOf("clear all", "Clear history", "Clear!", "Clear\u202e", "Remove", "Delete", "Borrar",
               "Видалити", "Löschen", "Supprimer", "Usuń").forEach { check(!isSwipeClearAction(mail, 6, flags, it)) }
        check(!isSwipeClearAction("", 6, flags, "Clear"))
        check(!isSwipeClearAction(mail, 6, AncsEventFlags(0), "Clear"))
    }
}
