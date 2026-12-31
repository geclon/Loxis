package com.gw7.netbridge.feature

import android.app.Notification
import android.app.NotificationManager
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.service.notification.StatusBarNotification
import com.gw7.netbridge.FeatureGattTestDevice
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.RecordingFeatureGatt
import com.gw7.netbridge.ancs.AncsCategoryId
import com.gw7.netbridge.ancs.AncsEventFlags
import com.gw7.netbridge.ancs.AncsEventId
import com.gw7.netbridge.ancs.AncsNotificationEvent
import com.gw7.netbridge.ancs.AncsNotificationPoster
import com.gw7.netbridge.characteristic
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class FeatureControllersTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test fun incomingFindRetainsCooldownAfterExpiryAndClearsItOnExplicitStop() {
        val time = TestTime()
        val alert = TestAlert()
        val find = FindDeviceController(alert, time, { time.now }) { null }
        assertEquals(FeatureStatus.INVALID, find.incomingFind(FeatureFind(0, 1)))
        assertEquals(FeatureStatus.INVALID, find.incomingFind(FeatureFind(1, 11)))
        assertTrue(alert.calls.isEmpty())
        assertEquals(FeatureStatus.OK, find.incomingFind(FeatureFind(1, 1)))
        assertEquals(listOf("sound"), alert.calls)
        assertTrue(find.state.value.incomingActive)
        assertEquals(FeatureStatus.BUSY, find.incomingFind(FeatureFind(2, 1)))
        time.advance(999)
        assertTrue(find.state.value.incomingActive)
        time.advance(1)
        assertFalse(find.state.value.incomingActive)
        time.advance(999)
        assertEquals(FeatureStatus.BUSY, find.incomingFind(FeatureFind(2, 1)))
        time.advance(1)
        assertEquals(FeatureStatus.OK, find.incomingFind(FeatureFind(2, 1)))
        find.stopIncomingFind()
        assertEquals(listOf("sound", "stop", "vibration", "stop"), alert.calls)
        assertEquals(FeatureStatus.OK, find.incomingFind(FeatureFind(3, 1)))
    }

    @Test fun foregroundFindRetriggersOnlyWhileActiveAndWhenModeIncludesVibration() {
        val time = TestTime()
        val alert = TestAlert()
        val find = FindDeviceController(alert, time, { time.now }) { null }
        find.retriggerForegroundVibrationIfActive()
        assertEquals(FeatureStatus.OK, find.incomingFind(FeatureFind(1, 1)))
        assertNull(find.state.value.vibrationStartedAtMs)
        find.retriggerForegroundVibrationIfActive()
        assertEquals(0, alert.calls.count { it == "retrigger" })
        find.stopIncomingFind()
        assertEquals(FeatureStatus.OK, find.incomingFind(FeatureFind(3, 1)))
        assertEquals(time.now, find.state.value.vibrationStartedAtMs)
        time.advance(125)
        find.retriggerForegroundVibrationIfActive()
        assertEquals(1, alert.calls.count { it == "retrigger" })
        assertEquals(time.now, find.state.value.vibrationStartedAtMs)
        time.advance(875)
        assertNull(find.state.value.vibrationStartedAtMs)
        find.retriggerForegroundVibrationIfActive()
        assertEquals(1, alert.calls.count { it == "retrigger" })
    }

    @Test fun findUsesMediaForMutedOrZeroVolumeAlarm() {
        val music = android.media.AudioManager.STREAM_MUSIC
        val alarm = android.media.AudioManager.STREAM_ALARM
        assertEquals(music, findPlaybackStream(alarmMuted = true, alarmVolume = 4))
        assertEquals(music, findPlaybackStream(alarmMuted = false, alarmVolume = 0))
        assertEquals(alarm, findPlaybackStream(alarmMuted = false, alarmVolume = 3))
    }

    @Test fun incomingFindStopsPartialAlertWithoutDowngrading() {
        val time = TestTime()
        val alert = TestAlert(sound = FeatureStatus.FAILED)
        val find = FindDeviceController(alert, time, { time.now }) { null }
        assertEquals(FeatureStatus.FAILED, find.incomingFind(FeatureFind(3, 10)))
        assertEquals(listOf("vibration", "sound", "stop"), alert.calls)
        assertFalse(find.state.value.incomingActive)
        alert.calls.clear()
        alert.vibration = FeatureStatus.UNAVAILABLE
        assertEquals(FeatureStatus.UNAVAILABLE, find.incomingFind(FeatureFind(3, 10)))
        assertEquals(listOf("vibration", "stop"), alert.calls)
        alert.sound = FeatureStatus.OK
        assertEquals(FeatureStatus.OK, find.incomingFind(FeatureFind(1, 1)))
    }

    @Test fun outgoingFindBoundsDispatchAndResponseAndIgnoresLateResults() {
        val time = TestTime()
        val commands = mutableListOf<PhoneCommand>()
        var available = false
        val find = FindDeviceController(TestAlert(), time, { time.now }) {
            if (available) FindPhoneLink { request, window, complete ->
                commands.add(PhoneCommand(request, window, complete))
            } else null
        }
        find.findPhone(3, 5)
        assertEquals(FeatureStatus.UNAVAILABLE, find.state.value.phoneStatus)
        find.stopFindPhone()
        assertEquals(FeatureStatus.UNAVAILABLE, find.state.value.phoneStatus)
        available = true
        find.findPhone(3, 0)
        assertEquals(FeatureStatus.INVALID, find.state.value.phoneStatus)
        find.findPhone(3, 5)
        val queued = commands.single()
        time.advance(1_999)
        assertTrue(queued.window.canStart())
        assertTrue(find.state.value.phonePending)
        time.advance(1)
        assertFalse(queued.window.canStart())
        assertEquals(FeatureStatus.FAILED, find.state.value.phoneStatus)

        find.findPhone(2, 4)
        val dispatched = commands.last()
        time.advance(1_999)
        dispatched.window.onStarted()
        time.advance(4_999)
        assertTrue(find.state.value.phonePending)
        time.advance(1)
        assertEquals(FeatureStatus.FAILED, find.state.value.phoneStatus)
        dispatched.complete(FeatureStatus.OK)
        assertEquals(FeatureStatus.FAILED, find.state.value.phoneStatus)

        find.findPhone(2, 4)
        val superseded = commands.last()
        find.stopFindPhone()
        assertFalse(superseded.window.canStart())
        assertNull(commands.last().find)
        commands.last().window.onStarted()
        assertEquals(FeatureStatus.OK, find.state.value.phoneStatus)
        assertFalse(find.state.value.phonePending)
        find.findPhone(1, 1)
        find.onDisconnected()
        assertFalse(commands.last().window.canStart())
        assertEquals(FeatureStatus.UNAVAILABLE, find.state.value.phoneStatus)
    }

    @Test fun longClipboardCommitsOnlyAfterFinalAckAndCancelsBetweenParts() {
        var completion: ((FeatureStatus) -> Unit)? = null
        val packets = mutableListOf<FeatureClipboard>()
        val bridge = ClipboardController(context, supportsParts = { true }) {
            { packet, ack -> packets.add(packet); completion = ack }
        }
        val text = "ї".repeat(59) + "🌍" + "a".repeat(800)
        bridge.sendText(text)
        assertEquals(1, packets.size)
        bridge.cancel()
        completion!!(FeatureStatus.OK)
        assertEquals(1, packets.size)
        assertTrue(bridge.state.value.cancelled)
        packets.clear()
        bridge.sendText(text)
        bridge.receive(FeatureClipboard("previous"))
        repeat(bridge.state.value.count) {
            assertEquals("previous", bridge.state.value.receivedText)
            assertEquals(FeatureStatus.OK, bridge.receive(packets[it]))
            completion!!(FeatureStatus.OK)
        }
        assertEquals(text, bridge.state.value.receivedText)
        assertEquals(FeatureStatus.OK, bridge.state.value.sendStatus)
        bridge.receive(packets.first())
        bridge.onDisconnected()
        assertEquals(FeatureStatus.INVALID, bridge.receive(packets[1]))
        bridge.sendText("a".repeat(8193))
        assertEquals(8192, bridge.state.value.limitExceeded)
    }

    @Test fun clipboardIsManualUtf8BoundedAndDoesNotLogOrAutoCopy() {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(null, "clip-private-original"))
        var available = false
        var payload: FeatureClipboard? = null
        var complete: ((FeatureStatus) -> Unit)? = null
        val controller = ClipboardController(context) {
            if (available) { value, ack -> payload = value; complete = ack } else null
        }
        controller.sendFromClipboard()
        assertEquals(FeatureStatus.UNAVAILABLE, controller.state.value.sendStatus)
        available = true
        controller.sendText(" \n ")
        assertEquals(FeatureStatus.INVALID, controller.state.value.sendStatus)
        assertNull(payload)
        controller.sendText("a".repeat(121) + "🧭é")
        assertNull(payload)
        assertEquals(125, controller.state.value.limitExceeded)
        controller.sendText("a".repeat(121) + "🧭")
        assertEquals(125, payload!!.text.toByteArray().size)
        assertTrue(payload!!.text.endsWith("🧭"))
        assertTrue(controller.state.value.sending)
        complete!!(FeatureStatus.OK)
        assertEquals(FeatureStatus.OK, controller.state.value.sendStatus)
        controller.sendFromClipboard()
        assertEquals("clip-private-original", payload!!.text)
        controller.onDisconnected()
        complete!!(FeatureStatus.OK)
        assertEquals(FeatureStatus.UNAVAILABLE, controller.state.value.sendStatus)
        assertEquals(FeatureStatus.INVALID, controller.receive(FeatureClipboard("")))
        assertEquals(FeatureStatus.OK, controller.receive(FeatureClipboard("clip-private-received")))
        assertEquals("clip-private-original", clipboard.primaryClip!!.getItemAt(0).text)
        assertEquals(FeatureStatus.OK, controller.copyReceivedToClipboard())
        assertEquals("clip-private-received", clipboard.primaryClip!!.getItemAt(0).text)
        controller.clearReceived()
        assertNull(controller.state.value.receivedText)
        assertEquals(FeatureStatus.NOT_FOUND, controller.copyReceivedToClipboard())
        assertNoLogs("clip-private-")
    }

    @Test fun forwardingRequiresOptInAndConsentAndFiltersEchoesAndSystemApps() {
        val relay = TestForwarding()
        install(THIRD_PARTY, "notify-private-label" + "🧭".repeat(5))
        install("org.telegram.messenger", "Telegram")
        install("sample.system", "System", ApplicationInfo.FLAG_SYSTEM)
        install("com.samsung.android.wear.system", "Watch system")
        install(HEALTH, "Samsung Health", ApplicationInfo.FLAG_SYSTEM)
        val forwarder = relay.forwarder
        forwarder.onPosted(notification(HEALTH))
        assertTrue(relay.sent.isEmpty())
        forwarder.setEnabled(true)
        forwarder.setAllApps(true)
        val extras = Bundle().apply {
            putBundle("customDisplayBundle", Bundle().apply { putString("customPanel", "com.gw7.netbridge.ancs:test") })
        }
        listOf(
            notification(context.packageName), notification("com.android.shell"), notification("sample.system"),
            notification("com.samsung.android.wear.system"), notification(HEALTH),
            notification("org.telegram.messenger"),
            notification(tag = "gw7_ancs"), notification(tag = "gw7_ancs_summary"),
            notification(flags = Notification.FLAG_ONGOING_EVENT),
            notification(flags = Notification.FLAG_FOREGROUND_SERVICE),
            notification(flags = Notification.FLAG_NO_CLEAR),
            notification(extras = Bundle().apply { putBoolean(Notification.EXTRA_SHOW_CHRONOMETER, true) }),
            notification(extras = Bundle().apply { putInt(Notification.EXTRA_PROGRESS_MAX, 100) }),
            notification(flags = Notification.FLAG_GROUP_SUMMARY),
            notification(category = Notification.CATEGORY_TRANSPORT),
            notification(style = Notification.MediaStyle()),
            notification(title = "Title$WATCH_NOTIFICATION_ECHO_MARKER"),
            notification(text = "Body$WATCH_NOTIFICATION_ECHO_MARKER"),
            notification(extras = Bundle().apply { putString(Notification.EXTRA_MEDIA_SESSION, "marker") }),
            notification(extras = extras)
        ).forEach(forwarder::onPosted)
        assertTrue(relay.sent.isEmpty())

        forwarder.setSamsungHealth(true)
        forwarder.onPosted(notification(HEALTH, category = Notification.CATEGORY_REMINDER))
        val metadata = relay.sent.single()
        assertEquals(4, metadata.category)
        assertNull(metadata.source)
        assertNull(metadata.summary)
        assertArrayEquals(byteArrayOf(0, 0, 0), metadata.encode().copyOfRange(5, 8))
        forwarder.setShareContent(true)
        forwarder.onPosted(notification("org.telegram.messenger"))
        assertEquals(1, relay.sent.size)
        forwarder.onPosted(notification())
        val content = relay.sent.last()
        assertEquals(1, content.category)
        assertTrue(content.source!!.startsWith("notify-private-label"))
        assertTrue(content.summary!!.startsWith("notify-private-summary"))
        assertTrue(content.summary.none { it.code < 32 || it.code == 127 })
        assertTrue(content.source.toByteArray().size <= 24)
        assertTrue(content.summary.toByteArray().size <= 96)
        assertTrue(content.encode().size <= 128)
        assertEquals(forwarder.settings.value, relay.newForwarder().settings.value)
        assertNoLogs("notify-private-")
    }

    @Test fun forwardingRedactsLinksAndCodesFromSharedContent() {
        val relay = TestForwarding()
        val forwarder = relay.forwarder
        val linkedApp = "sample.linked"
        install(linkedApp, "Calendar https://private.example.com/source")
        install(THIRD_PARTY, "www.private.org/source")
        forwarder.setEnabled(true)
        forwarder.setAllApps(true)
        forwarder.setShareContent(true)

        val longPrefix = "x".repeat(85) + " "
        val cases = listOf(
            "Open https://example.com/path?token=private" to "Open [redacted]",
            "Open HTTP://localhost:8000/private" to "Open [redacted]",
            "Open www.example.com/path" to "Open [redacted]",
            "Open example.com/path sub.domain.org bit.ly/xyz" to "Open [redacted] [redacted] [redacted]",
            longPrefix + "a-long-domain.example.com/private" to longPrefix + "[redacted]",
            "Numbers 1234 12345 123456 1234567 12345678" to "Numbers [redacted] [redacted] [redacted] [redacted] [redacted]",
            "Numbers 123-456 and 123 456" to "Numbers [redacted] and [redacted]",
            "Your OTP is 7Z9X" to null,
            "Your code is AB12CD" to null,
            "Код: AB12CD" to null,
            "PIN 9A2B" to null,
            "Verification code: A1B2" to null,
            "2FA token: A7" to null,
            "Passcode 12" to null,
            " (123-456) https://example.com " to null,
            "Meeting at 3pm in room B" to "Meeting at 3pm in room B",
            "Reached daily step goal" to "Reached daily step goal",
            "Code pushed to branch" to "Code pushed to branch",
            "2FA enabled" to "2FA enabled"
        )
        for ((text, expected) in cases) {
            val card = notification(text = text)
            forwarder.onRemoved(card.key)
            forwarder.onPosted(card)
            assertEquals(text, expected, relay.sent.last().summary)
            assertNull(relay.sent.last().source)
        }
        forwarder.onRemoved(notification().key)
        forwarder.onPosted(notification(linkedApp, text = "Calendar reminder"))
        assertEquals("Calendar [redacted]", relay.sent.last().source)
        forwarder.onPosted(notification(id = 10, title = "Verification code", text = "AB12CD"))
        assertNull(relay.sent.last().summary)
        forwarder.onPosted(notification(title = "Код підтвердження", text = "7K9M2P"))
        assertNull(relay.sent.last().summary)
        forwarder.onPosted(notification(id = 11, title = "Code pushed", text = "Merged PR"))
        assertEquals("Merged PR", relay.sent.last().summary)
    }

    @Test fun forwardingSeparatesHealthAndAlarmsAndFallsBackThroughBlankText() {
        val relay = TestForwarding()
        val forwarder = relay.forwarder
        install(THIRD_PARTY, "Calendar")
        forwarder.setEnabled(true)
        forwarder.setSamsungHealth(true)
        forwarder.setAllApps(true)
        forwarder.setShareContent(true)
        forwarder.onPosted(notification(HEALTH, category = Notification.CATEGORY_REMINDER, title = "", text = " "))
        assertEquals(4, relay.sent.single().category)
        assertNull(relay.sent.single().summary)
        val extras = Bundle().apply {
            putString(Notification.EXTRA_BIG_TEXT, "  Big  ")
            putString(Notification.EXTRA_SUB_TEXT, "  Sub  ")
        }
        forwarder.onPosted(notification(category = Notification.CATEGORY_ALARM, text = " ", extras = extras))
        assertEquals(3, relay.sent.last().category)
        assertEquals("Big", relay.sent.last().summary)
        extras.putString(Notification.EXTRA_BIG_TEXT, " ")
        forwarder.onPosted(notification(id = 2, category = Notification.CATEGORY_EVENT, text = "", extras = extras))
        assertEquals(0, relay.sent.last().category)
        assertEquals("Sub", relay.sent.last().summary)
        forwarder.onPosted(notification(id = 3, category = Notification.CATEGORY_REMINDER, title = " Title ", text = ""))
        assertEquals(0, relay.sent.last().category)
        assertEquals("Title", relay.sent.last().summary)
    }

    @Test fun suppressedUpdatesPreserveDismissAndAllowChangedContentAfterCooldown() {
        val relay = TestForwarding()
        val forwarder = relay.forwarder
        install(THIRD_PARTY, "Calendar")
        forwarder.setEnabled(true)
        forwarder.setAllApps(true)
        forwarder.setShareContent(true)
        val cancelled = mutableListOf<String>()
        forwarder.registerListener(Any()) { cancelled.add(it) }
        val first = notification(text = "First")
        forwarder.onPosted(first)
        relay.time = 119_999
        forwarder.onPosted(notification(text = "Changed"))
        relay.time = 120_000
        forwarder.onPosted(first)
        forwarder.onPosted(notification(flags = Notification.FLAG_ONLY_ALERT_ONCE, text = "Changed"))
        assertEquals(FeatureStatus.OK, forwarder.dismiss(FeatureDismiss(relay.sent.single().notificationId)))
        assertEquals(listOf(first.key), cancelled)
        forwarder.onPosted(first)
        relay.time += 120_000
        forwarder.onPosted(notification(text = "Replacement"))
        assertEquals(3, relay.sent.size)
        assertEquals("Replacement", relay.sent.last().summary)
    }

    @Test fun healthCooldownSurvivesRemovalAndAllowsDistinctTitles() {
        val relay = TestForwarding()
        val forwarder = relay.forwarder
        forwarder.setEnabled(true)
        forwarder.setSamsungHealth(true)
        forwarder.setShareContent(true)
        val walk = notification(HEALTH, title = "Walking")
        forwarder.onPosted(walk)
        relay.time = 130_000
        forwarder.onPosted(notification(HEALTH, category = Notification.CATEGORY_ALARM, title = "Other", text = "Updated"))
        assertEquals(1, relay.sent.size)
        forwarder.onRemoved(walk.key)
        relay.time = 179_999
        forwarder.onPosted(walk)
        forwarder.onPosted(notification(HEALTH, id = 2, title = "Walking"))
        forwarder.onPosted(notification(HEALTH, title = " "))
        assertEquals(1, relay.sent.size)
        forwarder.onPosted(notification(HEALTH, title = "Heart rate"))
        assertEquals(2, relay.sent.size)
        forwarder.onRemoved(walk.key)
        relay.time = 180_000
        forwarder.onPosted(walk)
        assertEquals(3, relay.sent.size)
        val blank = notification(HEALTH, id = 3, title = "")
        forwarder.onPosted(blank)
        forwarder.onRemoved(blank.key)
        forwarder.onPosted(notification(HEALTH, id = 4, title = " "))
        assertEquals(4, relay.sent.size)
    }

    @Test fun notificationDispatchExpiresBeforeDismissMapping() {
        val relay = TestForwarding()
        val forwarder = relay.forwarder
        forwarder.setEnabled(true)
        forwarder.setSamsungHealth(true)
        relay.dispatchImmediately = false
        val cancelled = mutableListOf<String>()
        forwarder.registerListener(Any()) { cancelled.add(it) }
        val dispatched = notification(HEALTH, id = 2)
        forwarder.onPosted(notification(HEALTH, id = 1))
        forwarder.onPosted(dispatched)
        forwarder.onPosted(notification(HEALTH, id = 3))
        val (queuedWindow, dispatchedWindow, expiringWindow) = relay.windows
        val (queued, started, expired) = relay.sent.map { FeatureDismiss(it.notificationId) }

        relay.time = 9_999
        assertTrue(queuedWindow.canStart())
        assertTrue(dispatchedWindow.canStart())
        dispatchedWindow.onStarted()
        expiringWindow.onStarted()
        relay.time = 10_000
        assertFalse(queuedWindow.canStart())
        assertEquals(FeatureStatus.NOT_FOUND, forwarder.dismiss(queued))
        relay.time = 599_999
        assertEquals(FeatureStatus.OK, forwarder.dismiss(started))
        relay.time = 600_000
        assertEquals(FeatureStatus.NOT_FOUND, forwarder.dismiss(expired))
        assertEquals(listOf(dispatched.key), cancelled)
    }

    @Test fun forwardingExpiresEvictsAndResetsIssuedIdsPerSession() {
        val relay = TestForwarding()
        val forwarder = relay.forwarder
        forwarder.setEnabled(true)
        forwarder.setSamsungHealth(true)
        val cancelled = mutableListOf<String>()
        val listener = Any()
        forwarder.registerListener(listener) { cancelled.add(it) }
        val first = notification(HEALTH, id = 0)
        forwarder.onPosted(first)
        val firstId = relay.sent.last().notificationId
        repeat(32) { forwarder.onPosted(notification(HEALTH, id = it + 1)) }
        assertEquals(FeatureStatus.NOT_FOUND, forwarder.dismiss(FeatureDismiss(firstId)))

        val lastId = relay.sent.last().notificationId
        assertEquals(FeatureStatus.OK, forwarder.dismiss(FeatureDismiss(lastId)))
        assertEquals(listOf(notification(HEALTH, id = 32).key), cancelled)
        assertEquals(FeatureStatus.NOT_FOUND, forwarder.dismiss(FeatureDismiss(lastId)))
        relay.time = 600_000
        assertEquals(FeatureStatus.NOT_FOUND, forwarder.dismiss(FeatureDismiss(lastId - 1)))

        val removed = notification(HEALTH, id = 33)
        forwarder.onPosted(removed)
        forwarder.onRemoved(removed.key)
        assertEquals(FeatureStatus.NOT_FOUND, forwarder.dismiss(FeatureDismiss(relay.sent.last().notificationId)))
        repeat(990) { forwarder.onPosted(notification(HEALTH, id = it + 34)) }
        assertEquals(1_024, relay.sent.size)
        forwarder.onPosted(notification(HEALTH, id = 1025))
        assertEquals(1_024, relay.sent.size)

        relay.generation++
        assertEquals(FeatureStatus.NOT_FOUND, forwarder.dismiss(FeatureDismiss(relay.sent.last().notificationId)))
        relay.nextId = 1L
        forwarder.onPosted(notification(HEALTH, id = 1025))
        assertEquals(1L, relay.sent.last().notificationId)
        forwarder.unregisterListener(listener)
        assertEquals(FeatureStatus.NOT_FOUND, forwarder.dismiss(FeatureDismiss(1)))
    }

    @Test fun forwardingRevokesQueuedContentAndNeverReusesIssuedIdsWithinSession() {
        val relay = TestForwarding()
        val forwarder = relay.forwarder
        forwarder.setEnabled(true)
        forwarder.setSamsungHealth(true)
        forwarder.setShareContent(true)
        relay.dispatchImmediately = false
        forwarder.onPosted(notification(HEALTH))
        val firstId = relay.sent.single().notificationId
        assertTrue(relay.windows.single().canStart())
        forwarder.setShareContent(false)
        assertFalse(relay.windows.single().canStart())
        relay.nextId = firstId
        forwarder.onPosted(notification(HEALTH, id = 2))
        assertNotEquals(firstId, relay.sent.last().notificationId)
        assertNull(relay.sent.last().summary)
    }

    @Test fun quietSyncsAndFallsBackToBridgeWithoutPolicyAccess() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val shadow = shadowOf(manager)
        shadow.setNotificationPolicyAccessGranted(true)
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        shadow.setNotificationPolicyAccessGranted(false)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS)
        var request: FeatureQuietState? = null
        var respond: ((FeatureQuietAck) -> Unit)? = null
        val quiet = QuietModeController(context) {
            { value, completion -> request = value; respond = completion }
        }
        val received = FeatureQuietState(true, 2, 1, applyWatchDnd = true)
        assertEquals(FeatureQuietAck(FeatureStatus.OK, true), quiet.receive(received))
        assertEquals(2, quiet.state.value.phoneFocusStatus)
        assertEquals(1, quiet.snapshot().focusStatus)
        assertFalse(quiet.state.value.dndAccessGranted)
        assertEquals(1, Settings.Global.getInt(context.contentResolver, "zen_mode"))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, manager.currentInterruptionFilter)
        quiet.setQuietEnabled(false)
        assertEquals(0, Settings.Global.getInt(context.contentResolver, "zen_mode"))
        assertEquals(FeatureQuietState(false, 1, 1), request)
        assertTrue(quiet.state.value.syncing)
        respond!!(FeatureQuietAck(FeatureStatus.OK, true))
        assertTrue(quiet.state.value.quietEnabled)
        assertFalse(quiet.state.value.syncing)
        shadow.setNotificationPolicyAccessGranted(true)
        quiet.receive(received)
        assertEquals(2, quiet.snapshot().focusStatus)
        assertTrue(quiet.state.value.dndAccessGranted)
        assertEquals(NotificationManager.INTERRUPTION_FILTER_PRIORITY, manager.currentInterruptionFilter)
        quiet.receive(received.copy(quietEnabled = false))
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, manager.currentInterruptionFilter)
    }

    @Test fun workModeRestoresSoundAfterReconnectAndPreservesExistingVibration() {
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        val work = FeatureQuietState(true, 0, 3, shortcutTriggered = true, workMode = true)
        val quiet = QuietModeController(context) { null }
        audio.ringerMode = android.media.AudioManager.RINGER_MODE_NORMAL
        assertEquals(FeatureStatus.OK, quiet.receive(work).status)
        assertEquals(android.media.AudioManager.RINGER_MODE_VIBRATE, audio.ringerMode)
        assertEquals(FeatureStatus.OK, quiet.receive(work).status)
        val reconnected = QuietModeController(context) { null }
        assertEquals(FeatureStatus.OK, reconnected.receive(work.copy(quietEnabled = false)).status)
        assertEquals(android.media.AudioManager.RINGER_MODE_NORMAL, audio.ringerMode)

        audio.ringerMode = android.media.AudioManager.RINGER_MODE_VIBRATE
        reconnected.receive(work)
        reconnected.receive(work.copy(quietEnabled = false))
        assertEquals(android.media.AudioManager.RINGER_MODE_VIBRATE, audio.ringerMode)
        assertFalse(reconnected.state.value.quietEnabled)
    }

    @Test fun workModeReappliesVibrationWhenWatchSoundChangedDuringPreviousSession() {
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        val work = FeatureQuietState(true, 0, 3, shortcutTriggered = true, workMode = true)
        val quiet = QuietModeController(context) { null }
        audio.ringerMode = android.media.AudioManager.RINGER_MODE_NORMAL
        assertEquals(FeatureStatus.OK, quiet.receive(work).status)
        assertEquals(android.media.AudioManager.RINGER_MODE_VIBRATE, audio.ringerMode)

        audio.ringerMode = android.media.AudioManager.RINGER_MODE_NORMAL
        val restarted = QuietModeController(context) { null }
        assertEquals(FeatureStatus.OK, restarted.receive(work).status)
        assertEquals(android.media.AudioManager.RINGER_MODE_VIBRATE, audio.ringerMode)
        assertEquals(FeatureStatus.OK, restarted.receive(work.copy(quietEnabled = false)).status)
        assertEquals(android.media.AudioManager.RINGER_MODE_NORMAL, audio.ringerMode)
    }

    @Test fun sleepPowerSavingRestoresOnlyChangesMadeByBridge() {
        val resolver = context.contentResolver
        val setting = "low_power"
        val command = FeatureQuietState(true, 0, 3, shortcutTriggered = true, sleepPowerSaving = true)
        val quiet = QuietModeController(context) { null }
        android.provider.Settings.Global.putInt(resolver, setting, 0)
        assertEquals(FeatureStatus.INVALID, quiet.receive(command, isRequest = false).status)
        assertEquals(0, android.provider.Settings.Global.getInt(resolver, setting))
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        power.setIsPowerSaveMode(false)
        assertEquals(FeatureQuietAck(FeatureStatus.BUSY, false), quiet.receive(command))
        power.setIsPowerSaveMode(true)
        assertEquals(FeatureQuietAck(FeatureStatus.OK, true), quiet.receive(command))
        assertEquals(1, android.provider.Settings.Global.getInt(resolver, setting))
        assertFalse(quiet.state.value.quietEnabled)

        val restarted = QuietModeController(context) { null }
        val off = command.copy(quietEnabled = false)
        assertEquals(FeatureQuietAck(FeatureStatus.BUSY, true), restarted.receive(off))
        power.setIsPowerSaveMode(false)
        assertEquals(FeatureQuietAck(FeatureStatus.OK, false), restarted.receive(off))
        assertEquals(0, android.provider.Settings.Global.getInt(resolver, setting))

        android.provider.Settings.Global.putInt(resolver, setting, 1)
        power.setIsPowerSaveMode(true)
        assertEquals(FeatureStatus.OK, restarted.receive(command).status)
        assertEquals(FeatureQuietAck(FeatureStatus.DENIED, true), restarted.receive(off))
        assertEquals(1, android.provider.Settings.Global.getInt(resolver, setting))
    }

    @Test fun manualSleepOffRestoresTouchAndBezelAndReleasesOwnership() {
        val resolver = context.contentResolver
        val prefs = context.getSharedPreferences("sleep_power_saving", Context.MODE_PRIVATE)
        val controller = SleepPowerSavingController(context)
        val wake = listOf("ambient_touch_to_wake", "setting_wake_by_turning_bezel")
        Settings.Global.putInt(resolver, "low_power", 0)
        wake.forEach { Settings.Global.putInt(resolver, it, 1) }
        controller.startObserving()
        try {
            assertEquals(FeatureStatus.OK, controller.setEnabled(true))
            wake.forEach { assertEquals(0, Settings.Global.getInt(resolver, it)) }
            Settings.Global.putInt(resolver, "low_power", 0)
            resolver.notifyChange(Settings.Global.getUriFor("low_power"), null)
            advance(500)
            wake.forEach {
                assertEquals(1, Settings.Global.getInt(resolver, it))
                assertFalse(prefs.contains("saved_$it"))
            }
            assertFalse(prefs.getBoolean("owns_change", true))
            Settings.Global.putInt(resolver, "low_power", 1)
            assertEquals(FeatureStatus.DENIED, controller.setEnabled(false))
            assertEquals(1, Settings.Global.getInt(resolver, "low_power"))
        } finally {
            controller.stopObserving()
        }
    }

    @Test fun serviceRestartRepairsPriorManualOffButLeavesAnActiveSleepSessionAlone() {
        val resolver = context.contentResolver
        val touch = "ambient_touch_to_wake"
        Settings.Global.putInt(resolver, "low_power", 0)
        Settings.Global.putInt(resolver, touch, 1)
        assertEquals(FeatureStatus.OK, SleepPowerSavingController(context).setEnabled(true))
        val restarted = SleepPowerSavingController(context)
        restarted.startObserving()
        assertEquals(0, Settings.Global.getInt(resolver, touch))
        restarted.stopObserving()
        Settings.Global.putInt(resolver, "low_power", 0)
        advance(500)
        assertEquals(0, Settings.Global.getInt(resolver, touch))
        val upgraded = SleepPowerSavingController(context)
        upgraded.startObserving()
        assertEquals(1, Settings.Global.getInt(resolver, touch))
        assertEquals(0, Settings.Global.getInt(resolver, "low_power"))
        upgraded.stopObserving()
    }

    @Test fun sleepPowerSavingSnapshotsAndRestoresAllSamsungSettingsAcrossRestart() {
        val resolver = context.contentResolver
        val prefs = context.getSharedPreferences("sleep_power_saving", Context.MODE_PRIVATE)
        val targets = mapOf("ambient_tilt_to_wake" to 0, "ambient_touch_to_wake" to 0,
            "setting_wake_by_turning_bezel" to 0, "restricted_device_performance" to 1,
            "low_power_back_data_off" to 1)
        val original = 2
        targets.keys.forEach { Settings.Global.putInt(resolver, it, original) }
        val controller = SleepPowerSavingController(context)
        Settings.Global.putInt(resolver, "low_power", 1)
        assertEquals(FeatureStatus.OK, controller.setEnabled(true))
        assertTrue(prefs.all.isEmpty())
        targets.keys.forEach { assertEquals(original, Settings.Global.getInt(resolver, it)) }

        Settings.Global.putInt(resolver, "low_power", 0)
        assertEquals(FeatureStatus.OK, controller.setEnabled(true))
        targets.forEach { (key, target) ->
            assertEquals(target, Settings.Global.getInt(resolver, key))
            assertEquals(original, prefs.getInt("saved_$key", -1))
        }
        Settings.Global.putInt(resolver, "ambient_tilt_to_wake", 3)
        val restarted = SleepPowerSavingController(context)
        assertEquals(FeatureStatus.OK, restarted.setEnabled(true))
        assertEquals(0, Settings.Global.getInt(resolver, "ambient_tilt_to_wake"))
        assertEquals(FeatureStatus.OK, restarted.setEnabled(false))
        targets.keys.forEach {
            assertEquals(original, Settings.Global.getInt(resolver, it))
            assertFalse(prefs.contains("saved_$it"))
        }
        assertEquals(0, Settings.Global.getInt(resolver, "low_power"))
        assertFalse(prefs.getBoolean("owns_change", true))
    }

    @Test fun sleepPowerSavingRetriesFailedSettingsRestoreAfterRestart() {
        val resolver = context.contentResolver
        val tilt = "ambient_tilt_to_wake"
        val touch = "ambient_touch_to_wake"
        val prefs = context.getSharedPreferences("sleep_power_saving", Context.MODE_PRIVATE)
        Settings.Global.putInt(resolver, "low_power", 0)
        Settings.Global.putInt(resolver, tilt, 1)
        Settings.Global.putInt(resolver, touch, 1)
        val controller = SleepPowerSavingController(context) { key, value ->
            !(key == tilt && value == 1) && Settings.Global.putInt(resolver, key, value)
        }

        assertEquals(FeatureStatus.OK, controller.setEnabled(true))
        assertEquals(FeatureStatus.FAILED, controller.setEnabled(false))
        assertEquals(0, Settings.Global.getInt(resolver, "low_power"))
        assertEquals(0, Settings.Global.getInt(resolver, tilt))
        assertEquals(1, Settings.Global.getInt(resolver, touch))
        assertEquals(1, prefs.getInt("saved_$tilt", -1))
        assertFalse(prefs.contains("saved_$touch"))
        assertFalse(prefs.getBoolean("owns_change", true))
        assertTrue(org.robolectric.shadows.ShadowLog.getLogsForTag("SleepPowerSaving").any {
            it.msg.contains("Failed to restore $tilt")
        })

        assertEquals(FeatureStatus.OK, SleepPowerSavingController(context).setEnabled(false))
        assertEquals(1, Settings.Global.getInt(resolver, tilt))
        assertFalse(prefs.contains("saved_$tilt"))
        assertFalse(prefs.getBoolean("owns_change", true))
    }

    @Test fun sleepPowerSavingSkipsMissingNonIntegerAndAlreadyMatchingSettings() {
        val resolver = context.contentResolver
        val prefs = context.getSharedPreferences("sleep_power_saving", Context.MODE_PRIVATE)
        val controller = SleepPowerSavingController(context)
        Settings.Global.putInt(resolver, "low_power", 0)
        Settings.Global.putInt(resolver, "restricted_device_performance", 1)
        Settings.Global.putString(resolver, "ambient_touch_to_wake", "vendor")
        assertEquals(FeatureStatus.OK, controller.setEnabled(true))
        assertEquals(setOf("owns_change"), prefs.all.keys)
        assertEquals(-1, Settings.Global.getInt(resolver, "ambient_tilt_to_wake", -1))
        assertEquals("vendor", Settings.Global.getString(resolver, "ambient_touch_to_wake"))
        Settings.Global.putInt(resolver, "restricted_device_performance", 0)
        assertEquals(FeatureStatus.OK, controller.setEnabled(false))
        assertEquals(0, Settings.Global.getInt(resolver, "restricted_device_performance"))
    }

    @Test fun quickPanelDndChangesPublishWatchSnapshotsWhileObserving() {
        val manager = context.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationPolicyAccessGranted(true)
        val snapshots = mutableListOf<FeatureQuietState>()
        val quiet = QuietModeController(context, sendSnapshot = { snapshots.add(it) }) { null }
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        quiet.startObservingDnd()
        try {
            manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            context.sendBroadcast(Intent(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED))
            advance(0)
            assertTrue(quiet.state.value.quietEnabled)
            assertEquals(listOf(FeatureQuietState(true, 2, source = 2)), snapshots)
            manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            context.sendBroadcast(Intent(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED))
            advance(0)
            assertFalse(quiet.state.value.quietEnabled)
            assertEquals(FeatureQuietState(false, 1, source = 2), snapshots.last())
        } finally {
            quiet.stopObservingDnd()
        }
    }

    @Test fun quietReconnectSnapshotAdoptsPhoneStateOnlyWhenIdleAndDoesNotApplyDnd() {
        val manager = context.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationPolicyAccessGranted(true)
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        var respond: ((FeatureQuietAck) -> Unit)? = null
        val quiet = QuietModeController(context) { { _, completion -> respond = completion } }
        val snapshot = FeatureQuietState(true, 2, source = 0, applyWatchDnd = true)

        assertEquals(FeatureQuietAck(FeatureStatus.OK, true), quiet.receive(snapshot, isRequest = false))
        assertTrue(quiet.state.value.quietEnabled)
        assertEquals(2, quiet.state.value.phoneFocusStatus)
        assertEquals(1, quiet.state.value.watchFocusStatus)
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL, manager.currentInterruptionFilter)
        assertEquals(2, quiet.snapshot().source)

        quiet.setQuietEnabled(false)
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
        assertEquals(FeatureQuietAck(FeatureStatus.OK, false),
            quiet.receive(snapshot.copy(focusStatus = 1), isRequest = false))
        assertFalse(quiet.state.value.quietEnabled)
        assertTrue(quiet.state.value.syncing)
        assertNull(quiet.state.value.syncStatus)
        assertEquals(1, quiet.state.value.phoneFocusStatus)
        assertEquals(2, quiet.state.value.watchFocusStatus)
        respond!!(FeatureQuietAck(FeatureStatus.OK, false))
        assertFalse(quiet.state.value.syncing)
        assertEquals(FeatureStatus.OK, quiet.state.value.syncStatus)
    }

    @Test fun quietAncsStillPostsAndTracksNotificationsOnSilentChannel() {
        val quiet = FeatureSuite.get(context).quiet
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions("android.permission.POST_NOTIFICATIONS")
        quiet.setQuietEnabled(true)
        try {
            val poster = AncsNotificationPoster(context)
            val event = AncsNotificationEvent(AncsEventId.ADDED, AncsEventFlags(0), AncsCategoryId.OTHER.id, 1, 91)
            assertTrue(poster.postOrUpdate(event, "sample.ios", "Example", "Title", "Content", null,
                alertOnFirstPost = true))
            assertEquals(1, poster.activeCount)
            val manager = context.getSystemService(NotificationManager::class.java)
            val posted = manager.activeNotifications
            assertEquals(2, posted.size)
            assertTrue(posted.all { it.notification.channelId == "gw7_ancs_silent" })
            assertEquals(Notification.GROUP_ALERT_SUMMARY, posted.first { it.tag == "gw7_ancs" }.notification.groupAlertBehavior)
            assertEquals(Notification.GROUP_ALERT_CHILDREN,
                posted.first { it.tag == "gw7_ancs_summary" }.notification.groupAlertBehavior)
        } finally {
            quiet.setQuietEnabled(false)
        }
    }

    @Test fun structurallyValidInvalidCommandsCanReachControllersWithoutRelaxingPublicFrameParsing() {
        fun frame(type: FeatureFrameType, vararg bytes: Byte): ByteArray =
            FeatureHeader(type, 1, 1, bytes.size).bytes + bytes
        val find = frame(FeatureFrameType.FIND, 0, 11)
        val clipboard = frame(FeatureFrameType.CLIPBOARD_PUSH, 0, 0, 0)
        assertThrows(IllegalArgumentException::class.java) { FeatureFrame.parse(find) }
        assertThrows(IllegalArgumentException::class.java) { FeatureFrame.parse(clipboard) }
        assertEquals(FeatureFind(0, 11), FeatureFrame.parseIncoming(find).find())
        assertEquals("", FeatureFrame.parseIncoming(clipboard).clipboard(allowEmpty = true).text)
    }

    @Test
    @Config(shadows = [RecordingFeatureGatt::class])
    fun suiteNegotiatesQuietSnapshotAndDropsTimedOutFindWithoutSkippingASequence() {
        val service = BluetoothGattService(FeatureChannel.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.characteristic(FeatureChannel.INPUT, BluetoothGattCharacteristic.PROPERTY_WRITE)
        val output = service.characteristic(FeatureChannel.OUTPUT, BluetoothGattCharacteristic.PROPERTY_INDICATE,
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        val gatt = ShadowBluetoothGatt.newInstance(FeatureGattTestDevice(service).device)
        val recording = Shadow.extract<RecordingFeatureGatt>(gatt)
        val handler = Handler(Looper.getMainLooper())
        var canWrite = true
        val channel = FeatureChannel(context, handler, { it === gatt }, { canWrite }, {})
        recording.gattCallback = object : BluetoothGattCallback() {
            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                handler.post { channel.descriptorWritten(gatt, descriptor, status) }
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                handler.post { channel.characteristicWritten(gatt, characteristic, status) }
            }
        }
        recording.addDiscoverableService(service)
        recording.allowCharacteristicNotification(output)
        gatt.discoverServices()
        val suite = FeatureSuite.get(context)
        suite.bind(channel)
        try {
            suite.clipboard.sendText("unagreed")
            assertEquals(FeatureStatus.UNAVAILABLE, suite.clipboard.state.value.sendStatus)
            channel.afterInitialKeepAlive(gatt)
            advance(300)
            val mask = FeatureMask.QUIET_MODE or FeatureMask.FIND_PHONE or FeatureMask.FIND_WATCH
            val ready = FeatureNegotiation.ready(FeatureNegotiation.hello(FeatureMask.ALL), mask)
            val frame = FeatureFrame(FeatureHeader(FeatureFrameType.READY, 0, 0, ready.size), ready)
            channel.changed(output, FeatureFragments.value(frame.bytes, 0))
            advance(500)
            fun applicationFrames() = recording.attempts.map { it.second }.filter { it.u8(0) == 0 }
                .map { FeatureFrame.parse(it.copyOfRange(1, it.size)) }.filterNot { it.header.type.handshake }
            val snapshot = applicationFrames().single()
            assertEquals(FeatureFrameType.QUIET_STATE, snapshot.header.type)
            assertEquals(0, snapshot.header.requestId)
            assertEquals(suite.quiet.snapshot(source = 0), snapshot.quietState())

            val phoneSnapshot = FeatureQuietState(true, 2, source = 0).encode()
            val quietFrame = FeatureFrame(FeatureHeader(FeatureFrameType.QUIET_STATE, 1, 0, phoneSnapshot.size), phoneSnapshot)
            channel.changed(output, FeatureFragments.value(quietFrame.bytes, 0))
            advance(300)
            assertTrue(suite.quiet.state.value.quietEnabled)
            assertEquals(2, suite.quiet.state.value.phoneFocusStatus)
            assertEquals(1, applicationFrames().size)

            canWrite = false
            suite.find.findPhone(3, 1)
            advance(2_000)
            assertEquals(FeatureStatus.FAILED, suite.find.state.value.phoneStatus)
            canWrite = true
            suite.find.stopFindPhone()
            advance(300)
            assertEquals(FeatureStatus.OK, suite.find.state.value.phoneStatus)
            assertEquals(listOf(FeatureFrameType.QUIET_STATE, FeatureFrameType.FIND_STOP),
                applicationFrames().map { it.header.type })
            assertEquals(listOf(1L, 2L), applicationFrames().map { it.header.sequence })

            val badFind = FeatureHeader(FeatureFrameType.FIND, 2, 42, 2).bytes + byteArrayOf(0, 11)
            channel.changed(output, FeatureFragments.value(badFind, 0))
            advance(500)
            val invalid = applicationFrames().last()
            assertEquals(FeatureFrameType.FIND_RESULT, invalid.header.type)
            assertEquals(42, invalid.header.requestId)
            assertEquals(FeatureStatus.INVALID, invalid.status())
        } finally {
            suite.unbind(channel)
            channel.closeGatt()
        }
    }

    private fun install(pkg: String, label: String, flags: Int = 0) {
        shadowOf(context.packageManager).installPackage(PackageInfo().apply {
            packageName = pkg
            applicationInfo = ApplicationInfo().apply {
                packageName = pkg
                nonLocalizedLabel = label
                this.flags = flags
            }
        })
    }

    private fun notification(
        pkg: String = THIRD_PARTY,
        id: Int = 1,
        tag: String? = null,
        flags: Int = 0,
        category: String = Notification.CATEGORY_MESSAGE,
        style: Notification.Style? = null,
        extras: Bundle = Bundle(),
        title: String = if (pkg == HEALTH) "Health card $id" else "notify-private-title",
        text: String = "notify-private-summary\n\u0000\u007f" + "🧭".repeat(30)
    ): StatusBarNotification {
        val notification = Notification.Builder(context, "test")
            .setCategory(category).setStyle(style).addExtras(extras)
            .setContentTitle(title)
            .setContentText(text).build()
        notification.flags = notification.flags or flags
        return StatusBarNotification(pkg, pkg, id, tag, 42, 42, 0, notification, Process.myUserHandle(), 0L)
    }

    private fun assertNoLogs(marker: String) {
        assertFalse(ShadowLog.getLogs().any { marker in it.msg.orEmpty() })
    }

    private inner class TestForwarding {
        val sent = mutableListOf<FeatureNotification>()
        val windows = mutableListOf<DispatchWindow>()
        var generation = 0L
        var nextId = 1L
        var time = 0L
        var dispatchImmediately = true
        val forwarder = newForwarder()

        fun newForwarder() = WatchNotificationForwarder(context, session = {
            WatchNotificationForwarder.Session(this, generation) { value, window, complete ->
                sent.add(value)
                windows.add(window)
                if (dispatchImmediately) {
                    assertTrue(window.canStart())
                    window.onStarted()
                    complete(FeatureStatus.OK)
                }
            }
        }, clock = { time }, randomId = { nextId++ })
    }

    private class TestTime : FeatureScheduler {
        var now = 0L
        private val tasks = mutableListOf<Pair<Long, () -> Unit>>()

        override fun after(delayMs: Long, action: () -> Unit): () -> Unit {
            val task = now + delayMs to action
            tasks.add(task)
            return { tasks.remove(task) }
        }

        fun advance(millis: Long) {
            val target = now + millis
            while (true) {
                val task = tasks.filter { it.first <= target }.minByOrNull { it.first } ?: break
                tasks.remove(task)
                now = task.first
                task.second()
            }
            now = target
        }
    }

    private class TestAlert(
        var sound: FeatureStatus = FeatureStatus.OK,
        var vibration: FeatureStatus = FeatureStatus.OK
    ) : FindAlert {
        val calls = mutableListOf<String>()
        override fun startSound(durationMs: Long) = sound.also { calls.add("sound") }
        override fun startVibration(durationMs: Long) = vibration.also { calls.add("vibration") }
        override fun retriggerVibration() { calls.add("retrigger") }
        override fun stop() { calls.add("stop") }
    }

    private data class PhoneCommand(
        val find: FeatureFind?, val window: DispatchWindow, val complete: (FeatureStatus) -> Unit
    )

    private companion object {
        const val THIRD_PARTY = "sample.thirdparty"
        const val HEALTH = "com.sec.android.app.shealth"
    }
}
