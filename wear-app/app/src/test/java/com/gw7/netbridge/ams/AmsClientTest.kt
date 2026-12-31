package com.gw7.netbridge.ams

import android.Manifest
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.os.PowerManager
import com.gw7.netbridge.BleCentralKeepAliveService.Companion.KEEPALIVE_SERVICE_UUID
import com.gw7.netbridge.FeatureGattTestDevice
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.RecordingFeatureGatt
import com.gw7.netbridge.characteristic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [RecordingFeatureGatt::class])
class AmsClientTest {
    private val app = RuntimeEnvironment.getApplication()
    private val client = AmsClient.get(app)
    private val bridge = ReflectionHelpers.getField<AmsMediaSessionBridge>(client, "mediaSessionBridge")
    private val originalStore = ReflectionHelpers.getField<Any?>(bridge, "appIconStore")
    private val originalCovers = ReflectionHelpers.getField<CoverArtEngine>(bridge, "coverArt")
    private val service = BluetoothGattService(AmsProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
    private val phone = FeatureGattTestDevice(service)

    @Before
    fun setUp() {
        // GATT tests run without an Android manifest. Keep media lookup callbacks
        // independent of live downloads and the device-only FileProvider.
        ReflectionHelpers.setField(bridge, "appIconStore", null)
        ReflectionHelpers.setField(bridge, "coverArt", CoverArtEngine(app, Executor { it.run() }) {
            throw java.io.IOException("No external artwork in GATT tests")
        })
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val notifyWrite = BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_WRITE
        service.characteristic(AmsProtocol.REMOTE_COMMAND_UUID, notifyWrite, AmsProtocol.CCCD_UUID)
        service.characteristic(AmsProtocol.ENTITY_UPDATE_UUID, notifyWrite, AmsProtocol.CCCD_UUID)
        service.characteristic(AmsProtocol.ENTITY_ATTRIBUTE_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_READ)
        client.start(phone.device)
        phone.recording.attributeReadValue = ByteArray(0)
    }

    @After
    fun stop() {
        try {
            client.clearDebugTrackState()
            client.stop()
            advance(0)
        } finally {
            ReflectionHelpers.setField(bridge, "coverArt", originalCovers)
            ReflectionHelpers.setField(bridge, "appIconStore", originalStore)
        }
    }

    @Test
    fun invalidCommandHandleStillRecoversWhenRefreshIsUnavailable() {
        phone.recording.refreshFails = true
        phone.recording.descriptorStatuses.add(1)
        phone.finishConnecting()
        assertEquals(AmsState.ERROR, client.state.value)
        assertEquals(1, phone.recording.refreshCount)
        advance(2_000)
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
    }

    @Test
    fun repeatedDescriptorFailuresAcrossSubscriptionsRefreshBeforeReconnecting() {
        phone.recording.descriptorStatuses.add(133)
        phone.finishConnecting()
        assertEquals(AmsState.ERROR, client.state.value)
        assertEquals(0, phone.recording.refreshCount)
        advance(2_000)
        phone.recording.descriptorStatuses.addAll(listOf(BluetoothGatt.GATT_SUCCESS, 133))
        phone.finishConnecting()
        assertEquals(AmsState.ERROR, client.state.value)
        assertEquals(1, phone.recording.refreshCount)
        advance(5_000)
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
    }

    @Test
    fun waitsForMtuThenFallsBackAndIgnoresLateCallback() {
        phone.recording.reportMtu = false
        phone.finishConnecting()
        assertEquals(listOf(517), phone.recording.mtuRequests)
        advance(AmsClient.MTU_FALLBACK_MS - 1)
        assertTrue(phone.recording.attempts.isEmpty())
        advance(1)
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        phone.recording.gattCallback.onMtuChanged(phone.gatt, 517, BluetoothGatt.GATT_SUCCESS)
        advance(0)
        assertEquals(3, phone.recording.attempts.size)
    }

    @Test
    fun rejectedMtuAndOptionalQueueStillSubscribeToTracks() {
        phone.recording.mtuRequestAccepted = false
        phone.recording.rejectQueueSubscription = true
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        assertEquals(
            listOf(buildPlayerAttributesSubscription(), buildQueueAttributesSubscription(), buildTrackAttributesSubscription())
                .map { it.toList() },
            phone.recording.attempts.map { it.second.toList() }
        )
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "Music")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Song")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Next song")
        advance(45)
        assertTrue(attributeRequests().isEmpty())
    }

    @Test
    fun readsPlayerNameVolumeAndQueueAttributes() {
        phone.finishConnecting()
        val update = checkNotNull(service.getCharacteristic(AmsProtocol.ENTITY_UPDATE_UUID))
        fun notify(entity: Int, attribute: Int, value: String, flags: Int = 0) {
            phone.notify(update, byteArrayOf(entity.toByte(), attribute.toByte(), flags.toByte()) + value.encodeToByteArray())
        }
        phone.recording.attributeReadValue = "YouTube Music".encodeToByteArray()
        notify(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "YouTube", AmsEntityUpdateFlags.TRUNCATED)
        notify(AmsEntityId.PLAYER, AmsPlayerAttributeId.VOLUME, "0.62")
        notify(AmsEntityId.QUEUE, AmsQueueAttributeId.INDEX, "2")
        notify(AmsEntityId.QUEUE, AmsQueueAttributeId.COUNT, "5")
        notify(AmsEntityId.QUEUE, AmsQueueAttributeId.SHUFFLE_MODE, "2")
        notify(AmsEntityId.QUEUE, AmsQueueAttributeId.REPEAT_MODE, "1")
        val track = client.trackState.value
        assertEquals("YouTube Music", track.playerName)
        assertEquals(10, volumeFractionToStep(checkNotNull(track.volumeFraction)))
        assertEquals(2, track.queueIndex)
        assertEquals(5, track.queueCount)
        assertEquals(AmsShuffleMode.ALL, track.shuffleMode)
        assertEquals(AmsRepeatMode.ONE, track.repeatMode)
        assertTrue(client.adjustVolumeByStep(2))
        advance(0)
        assertEquals(12, volumeFractionToStep(checkNotNull(client.trackState.value.volumeFraction)))
        assertEquals(
            List(2) { AmsRemoteCommandId.VOLUME_UP.toByte() },
            phone.recording.attempts.filter { it.first == AmsProtocol.REMOTE_COMMAND_UUID }.map { it.second.single() }
        )
    }

    @Test
    fun disconnectedDebugPlaybackKeepsBleTrackStateIndependent() {
        client.stop()
        val queue = listOf(
            AmsClient.DebugQueueEntry(10L, "First", "Artist", "Album"),
            AmsClient.DebugQueueEntry(20L, "Second", "Artist", "Album")
        )
        client.injectDebugTrackState(AmsTrackState(title = "First"), queueItems = queue, fetchCoverArt = false)
        advance(0)
        assertTrue(LivePhoneBridgeRegistry.isPhoneSessionActive())
        assertTrue(client.skipToQueueItem(20L))
        advance(0)
        assertEquals("Second", LivePhoneBridgeRegistry.observeState.value.track?.title)
        assertEquals(AmsTrackState(), client.trackState.value)
        assertEquals(AmsState.IDLE, client.state.value)
        client.clearDebugTrackState()
        advance(0)
        assertFalse(LivePhoneBridgeRegistry.isPhoneSessionActive())
    }

    @Test
    fun retriesBusySubscriptionAndRemoteCommandWithoutReconnecting() {
        phone.recording.busyWrites = 2
        phone.finishConnecting()
        assertEquals(AmsState.CONNECTING, client.state.value)
        advance(449)
        assertEquals(AmsState.CONNECTING, client.state.value)
        advance(1)
        assertEquals(AmsState.SUBSCRIBED, client.state.value)

        phone.recording.busyWrites = 2
        assertTrue(client.sendCommand(AmsRemoteCommandId.VOLUME_UP))
        advance(450)
        val commands = phone.recording.attempts.filter { it.first == AmsProtocol.REMOTE_COMMAND_UUID }
        assertEquals(List(3) { AmsRemoteCommandId.VOLUME_UP.toByte() }, commands.map { it.second.single() })
        assertEquals(1, phone.connections.size)
    }

    @Test
    fun sendsVolumeCommandsWithNoAdvertisedCommands() {
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        assertTrue(client.trackState.value.supportedCommands.isEmpty())

        assertTrue(client.sendCommand(AmsRemoteCommandId.VOLUME_UP))
        assertTrue(client.sendCommand(AmsRemoteCommandId.VOLUME_DOWN))
        advance(0)

        val commands = phone.recording.attempts.filter { it.first == AmsProtocol.REMOTE_COMMAND_UUID }
        assertEquals(
            listOf(AmsRemoteCommandId.VOLUME_UP.toByte(), AmsRemoteCommandId.VOLUME_DOWN.toByte()),
            commands.map { it.second.single() }
        )
    }

    @Test
    fun sendsOneVolumeCommandAtEachClampedEndpoint() {
        phone.finishConnecting()
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.VOLUME, "1")
        assertTrue(client.adjustVolumeByStep(1))
        advance(0)
        assertEquals(1f, client.trackState.value.volumeFraction)

        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.VOLUME, "0")
        assertTrue(client.adjustVolumeByStep(-1))
        advance(0)
        assertEquals(0f, client.trackState.value.volumeFraction)

        val commands = phone.recording.attempts.filter { it.first == AmsProtocol.REMOTE_COMMAND_UUID }
        assertEquals(
            listOf(AmsRemoteCommandId.VOLUME_UP.toByte(), AmsRemoteCommandId.VOLUME_DOWN.toByte()),
            commands.map { it.second.single() }
        )
    }

    @Test
    fun togglesLikeOffWithOnlyLikeCommandAdvertised() {
        phone.finishConnecting()
        val remote = checkNotNull(service.getCharacteristic(AmsProtocol.REMOTE_COMMAND_UUID))
        val like = AmsRemoteCommandId.LIKE_TRACK.toByte()
        phone.notify(remote, byteArrayOf(like))
        assertEquals(setOf(AmsRemoteCommandId.LIKE_TRACK), client.trackState.value.supportedCommands)

        assertTrue(client.toggleLike())
        advance(0)
        assertTrue(client.trackState.value.liked)
        assertTrue(client.toggleLike())
        advance(0)
        assertFalse(client.trackState.value.liked)

        val commands = phone.recording.attempts.filter { it.first == AmsProtocol.REMOTE_COMMAND_UUID }
        assertEquals(listOf(like, like), commands.map { it.second.single() })
    }

    @Test
    fun bootstrapsPausedTitleWithoutWaitingForATrackChange() {
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        phone.recording.attributeReadValue = "Already paused".encodeToByteArray()

        advance(399)
        assertTrue(client.trackState.value.title.isEmpty())
        advance(1)

        assertEquals("Already paused", client.trackState.value.title)
        val titleRequest = buildEntityAttributeRequest(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE).toList()
        assertEquals(titleRequest, attributeRequests().first())
    }

    @Test
    fun initialTitleNotificationSkipsTheStartupRead() {
        phone.finishConnecting()
        val update = checkNotNull(service.getCharacteristic(AmsProtocol.ENTITY_UPDATE_UUID))
        phone.notify(update, byteArrayOf(AmsEntityId.TRACK.toByte(), AmsTrackAttributeId.TITLE.toByte(), 0) +
            "Already playing".encodeToByteArray())
        advance(500)

        assertEquals("Already playing", client.trackState.value.title)
        val titleRequest = buildEntityAttributeRequest(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE).toList()
        assertTrue(titleRequest !in attributeRequests())
    }

    @Test
    fun missingAmsServiceRetriesOnTheSameKeepAliveLinkThenStops() {
        fun discoverWithoutAms() {
            val gatt = phone.gatt
            phone.recording.addDiscoverableService(
                BluetoothGattService(KEEPALIVE_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            )
            phone.recording.gattCallback.onConnectionStateChange(
                gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED
            )
            advance(0)
            assertEquals(AmsState.UNAVAILABLE, client.state.value)
        }

        val initialConnectionCount = phone.connections.size
        discoverWithoutAms()
        for ((index, delay) in listOf(2_000L, 5_000L, 15_000L).withIndex()) {
            advance(delay)
            assertEquals(initialConnectionCount + index + 1, phone.connections.size)
            discoverWithoutAms()
        }
        advance(20_000)
        assertEquals(initialConnectionCount + 3, phone.connections.size)
        assertEquals(AmsState.UNAVAILABLE, client.state.value)
        client.resumeAfterWake(phone.device)
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
    }

    @Test
    fun invalidRemoteHandleAfterPlaybackRestartsOnlyAmsWithoutReplayingCommand() {
        phone.finishConnecting()
        phone.recording.reportWrites = false
        assertTrue(client.sendCommand(AmsRemoteCommandId.NEXT_TRACK))
        val remote = checkNotNull(service.getCharacteristic(AmsProtocol.REMOTE_COMMAND_UUID))
        phone.recording.gattCallback.onCharacteristicWrite(phone.gatt, remote, 1)
        advance(0)
        assertEquals(AmsState.ERROR, client.state.value)
        assertEquals(1, phone.recording.refreshCount)
        advance(2_000)
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        assertFalse(phone.recording.attempts.any { it.first == AmsProtocol.REMOTE_COMMAND_UUID })
    }

    @Test
    fun lostWorkingAmsRetriesAfterShortBackoffWithoutRestartingKeepAlive() {
        phone.finishConnecting()
        phone.disconnect()
        for (delay in listOf(2_000L, 5_000L, 15_000L)) {
            advance(delay)
            phone.disconnect()
        }
        val attempts = phone.connections.size
        client.resumeAfterWake(phone.device)
        advance(59_999)
        assertEquals(attempts, phone.connections.size)
        advance(1)
        assertEquals(attempts + 1, phone.connections.size)
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
    }

    @Test
    fun removingPlayerClearsStaleTrackButPauseKeepsItAndNextTrackWorks() {
        phone.finishConnecting()
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "Spotify")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Old song")
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.PLAYBACK_INFO, "0,0,12")
        advance(3_100)
        assertEquals("Old song", client.trackState.value.title)
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "")
        advance(3_100)
        assertFalse(client.trackState.value.hasTrack)
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "New song")
        assertEquals("New song", client.trackState.value.title)
    }

    @Test
    fun idlePlaybackCheckWhileInteractiveKeepsPauseAndClearsAnEmptyPlayer() {
        val power = checkNotNull(app.getSystemService(PowerManager::class.java))
        shadowOf(power).setIsInteractive(true)
        phone.finishConnecting()
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "Spotify")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Paused song")
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.PLAYBACK_INFO, "0,0,12")
        advance(1_000)
        phone.recording.attempts.clear()
        phone.recording.attributeReadValue = "0,0,12".encodeToByteArray()
        advance(60_000)
        val playback = buildEntityAttributeRequest(AmsEntityId.PLAYER, AmsPlayerAttributeId.PLAYBACK_INFO).toList()
        assertEquals(listOf(playback), attributeRequests())
        assertEquals("Paused song", client.trackState.value.title)

        phone.recording.attributeReadValue = ByteArray(0)
        advance(60_000)
        assertEquals(listOf(playback, playback), attributeRequests())
        assertFalse(client.trackState.value.hasTrack)
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        advance(60_000)
        assertEquals(listOf(playback, playback), attributeRequests())
    }

    @Test
    fun newTrackNotificationWinsOverAnEmptyInFlightPlaybackCheck() {
        val power = checkNotNull(app.getSystemService(PowerManager::class.java))
        shadowOf(power).setIsInteractive(true)
        phone.finishConnecting()
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "Spotify")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Old song")
        advance(1_000)
        phone.recording.attempts.clear()
        phone.recording.attributeReadValue = null
        advance(59_100)
        assertEquals(
            listOf(buildEntityAttributeRequest(AmsEntityId.PLAYER, AmsPlayerAttributeId.PLAYBACK_INFO).toList()),
            attributeRequests()
        )

        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "New song")
        completeAttributeRead("")
        assertEquals("New song", client.trackState.value.title)
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
    }

    @Test
    fun sleepingWatchSkipsCheckAndWakeRecoversAnUnresponsiveAmsConnection() {
        val power = checkNotNull(app.getSystemService(PowerManager::class.java))
        shadowOf(power).setIsInteractive(false)
        phone.finishConnecting()
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "Spotify")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Old song")
        advance(1_000)
        phone.recording.attempts.clear()
        phone.recording.reportWrites = false

        advance(120_000)
        assertTrue(attributeRequests().isEmpty())
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        shadowOf(power).setIsInteractive(true)
        client.resumeAfterWake(phone.device)
        advance(1_500)
        assertEquals(AmsState.ERROR, client.state.value)
        assertFalse(client.trackState.value.hasTrack)
        advance(2_000)
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        assertFalse(phone.recording.attempts.any { it.first == AmsProtocol.REMOTE_COMMAND_UUID })
    }

    @Test
    fun recoversFromErrorAndStopCancelsPendingRecovery() {
        phone.finishConnecting()
        phone.disconnect()
        assertEquals(AmsState.ERROR, client.state.value)
        advance(1_999)
        assertEquals(1, phone.connections.size)
        advance(1)
        assertEquals(2, phone.connections.size)
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        phone.disconnect()
        client.stop()
        advance(20_000)
        assertEquals(2, phone.connections.size)
        assertEquals(AmsState.IDLE, client.state.value)
    }

    @Test
    fun serviceChangeDuringSubscriptionCancelsStaleWritesAndResubscribes() {
        val original = phone.recording
        original.busyWrites = 1
        phone.finishConnecting()
        assertEquals(1, original.attempts.size)
        phone.serviceChanged()
        advance(2_000)
        assertEquals(1, original.attempts.size)
        assertEquals(2, phone.connections.size)
        phone.finishConnecting()
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
    }

    @Test
    fun activelyFetchesPlayerNameWhenTrackArrivesWithoutBranding() {
        phone.finishConnecting()
        val update = checkNotNull(service.getCharacteristic(AmsProtocol.ENTITY_UPDATE_UUID))
        phone.recording.attributeReadValue = "YouTube Music".encodeToByteArray()
        phone.notify(update, byteArrayOf(AmsEntityId.TRACK.toByte(), AmsTrackAttributeId.TITLE.toByte(), 0) + "Goth".encodeToByteArray())
        assertTrue(
            phone.recording.attempts.any {
                it.first == AmsProtocol.ENTITY_ATTRIBUTE_UUID &&
                    it.second.contentEquals(buildEntityAttributeRequest(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME))
            }
        )
        assertEquals("YouTube Music", client.trackState.value.playerName)
    }

    @Test
    fun activelyFetchesQueueIndexAndCountAfterPlayerNameAndResetsCooldownOnPositiveCount() {
        phone.finishConnecting()
        phone.recording.attributeReadValue = null
        val name = buildEntityAttributeRequest(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME).toList()
        val index = buildEntityAttributeRequest(AmsEntityId.QUEUE, AmsQueueAttributeId.INDEX).toList()
        val count = buildEntityAttributeRequest(AmsEntityId.QUEUE, AmsQueueAttributeId.COUNT).toList()
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.PLAYBACK_INFO, "1,1.0,0.0")
        assertEquals(listOf(name), attributeRequests())

        completeAttributeRead("Music")
        assertEquals(listOf(name, index), attributeRequests())
        completeAttributeRead("2")
        assertEquals(listOf(name, index, count), attributeRequests())
        completeAttributeRead("0")
        assertEquals(2, client.trackState.value.queueIndex)
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "First song")

        advance(2_999)
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "First song")
        assertEquals(listOf(name, index, count), attributeRequests())
        advance(1)
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.ARTIST, "Artist")
        advance(50)
        completeAttributeRead("3")
        completeAttributeRead("7")
        assertEquals(listOf(name, index, count, index, count), attributeRequests())
        assertEquals(3, client.trackState.value.queueIndex)
        assertEquals(7, client.trackState.value.queueCount)

        notifyAttribute(AmsEntityId.QUEUE, AmsQueueAttributeId.COUNT, "0")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Next song")
        advance(50)
        assertEquals(listOf(name, index, count, index, count, index), attributeRequests())
    }

    @Test
    fun refreshesKnownQueueIndexAndCountAfterTitleChanges() {
        phone.finishConnecting()
        phone.recording.attributeReadValue = null
        val index = buildEntityAttributeRequest(AmsEntityId.QUEUE, AmsQueueAttributeId.INDEX).toList()
        val count = buildEntityAttributeRequest(AmsEntityId.QUEUE, AmsQueueAttributeId.COUNT).toList()
        fun displayedTrack() = checkNotNull(LivePhoneBridgeRegistry.observeState.value.track)

        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "YouTube Music")
        notifyAttribute(AmsEntityId.QUEUE, AmsQueueAttributeId.COUNT, "79")
        notifyAttribute(AmsEntityId.QUEUE, AmsQueueAttributeId.INDEX, "77")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "First Song")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "First Song (Live)")
        advance(45)
        assertTrue(attributeRequests().isEmpty())

        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Second Song")
        assertEquals("Second Song", displayedTrack().title)
        assertEquals(77, displayedTrack().queueIndex)
        advance(45)
        assertEquals(listOf(index), attributeRequests())

        completeAttributeRead("78")
        assertEquals(78, displayedTrack().queueIndex)
        assertEquals(listOf(index, count), attributeRequests())
        completeAttributeRead("80")
        assertEquals(80, displayedTrack().queueCount)
    }

    @Test
    fun truncatedTitleTakesIdleGattSlotBeforeQueueAndOtherTrackAttributes() {
        phone.finishConnecting()
        phone.recording.attributeReadValue = null
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "YouTube Music")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Current song")
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.ARTIST, "Artist prefix", AmsEntityUpdateFlags.TRUNCATED)
        advance(5)
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.ALBUM, "Album prefix", AmsEntityUpdateFlags.TRUNCATED)
        advance(5)
        assertTrue(attributeRequests().isEmpty())

        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "New title prefix", AmsEntityUpdateFlags.TRUNCATED)
        val title = buildEntityAttributeRequest(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE).toList()
        assertEquals(listOf(title), attributeRequests())
        assertEquals("New title prefix", client.trackState.value.title)

        completeAttributeRead("New title prefix expanded")
        assertEquals("New title prefix expanded", client.trackState.value.title)
        advance(34)
        assertEquals(listOf(title), attributeRequests())
        advance(1)
        assertEquals(listOf(title, buildEntityAttributeRequest(AmsEntityId.QUEUE, AmsQueueAttributeId.INDEX).toList()),
            attributeRequests())
    }

    @Test
    fun attributeTimeoutKeepsConnectionAndDrainsRemoteCommandsInOrderBeforeFetches() {
        phone.finishConnecting()
        phone.recording.attributeReadValue = null
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Song")
        assertTrue(client.sendCommand(AmsRemoteCommandId.NEXT_TRACK))
        assertTrue(client.sendCommand(AmsRemoteCommandId.PAUSE))
        advance(1_199)
        assertEquals(listOf(AmsProtocol.ENTITY_ATTRIBUTE_UUID), phone.recording.attempts.drop(3).map { it.first })

        advance(1)
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        assertEquals(listOf(AmsProtocol.ENTITY_ATTRIBUTE_UUID, AmsProtocol.REMOTE_COMMAND_UUID,
            AmsProtocol.REMOTE_COMMAND_UUID, AmsProtocol.ENTITY_ATTRIBUTE_UUID),
            phone.recording.attempts.drop(3).map { it.first })
        assertEquals(listOf(AmsRemoteCommandId.NEXT_TRACK.toByte(), AmsRemoteCommandId.PAUSE.toByte()),
            phone.recording.attempts.filter { it.first == AmsProtocol.REMOTE_COMMAND_UUID }.map { it.second.single() })

        completeAttributeRead("4")
        completeAttributeRead("8")
        advance(5_000)
        assertEquals(AmsState.SUBSCRIBED, client.state.value)
        assertEquals(1, phone.connections.size)
        assertEquals(4, client.trackState.value.queueIndex)
        assertEquals(8, client.trackState.value.queueCount)
    }

    @Test
    fun ignoresQueueItemSkipsWhenPhoneDoesNotReportQueueCount() {
        phone.finishConnecting()
        assertFalse(client.skipToQueueItem(0L))
        assertFalse(client.skipToQueueItem(2L))
        assertFalse(client.skipToQueueItem(Long.MAX_VALUE))
        advance(0)
        assertTrue(phone.recording.attempts.none { it.first == AmsProtocol.REMOTE_COMMAND_UUID })
    }

    @Test
    fun coalescesArtistAndAlbumButPublishesTitleAndQueuePositionImmediately() {
        phone.finishConnecting()
        val update = checkNotNull(service.getCharacteristic(AmsProtocol.ENTITY_UPDATE_UUID))
        fun notify(entity: Int, attribute: Int, value: String) {
            phone.notify(update, byteArrayOf(entity.toByte(), attribute.toByte(), 0) + value.encodeToByteArray())
        }
        fun displayedTrack() = checkNotNull(LivePhoneBridgeRegistry.observeState.value.track)

        notify(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "YouTube Music")
        notify(AmsEntityId.TRACK, AmsTrackAttributeId.ARTIST, "Old artist")
        notify(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Old song")
        notify(AmsEntityId.QUEUE, AmsQueueAttributeId.INDEX, "2")
        assertEquals(2, displayedTrack().queueIndex)
        notify(AmsEntityId.QUEUE, AmsQueueAttributeId.COUNT, "5")
        assertEquals(5, displayedTrack().queueCount)
        notify(AmsEntityId.TRACK, AmsTrackAttributeId.ARTIST, "New artist")
        advance(39)

        assertEquals("New artist", client.trackState.value.artist)
        assertEquals("Old artist", displayedTrack().artist)
        assertEquals("Old song", displayedTrack().title)
        notify(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "New song")
        assertEquals("New song", displayedTrack().title)
        assertEquals("New artist", displayedTrack().artist)
        assertEquals(2, displayedTrack().queueIndex)

        notify(AmsEntityId.TRACK, AmsTrackAttributeId.ALBUM, "New album")
        advance(39)
        assertEquals("", displayedTrack().album)
        advance(1)
        assertEquals("New album", displayedTrack().album)
    }

    @Test
    fun publishesTruncatedTitleAndReadsItBeforeQueuedArtistAlbumAndPlayerName() {
        phone.finishConnecting()
        notifyAttribute(AmsEntityId.QUEUE, AmsQueueAttributeId.COUNT, "5")
        val update = checkNotNull(service.getCharacteristic(AmsProtocol.ENTITY_UPDATE_UUID))
        fun notifyTruncated(attribute: Int, prefix: String) {
            val header = byteArrayOf(
                AmsEntityId.TRACK.toByte(), attribute.toByte(), AmsEntityUpdateFlags.TRUNCATED.toByte()
            )
            phone.notify(update, header + prefix.encodeToByteArray())
        }

        // Keep the remote command in flight while the attribute fetches queue up.
        phone.recording.busyWrites = 1
        assertTrue(client.sendCommand(AmsRemoteCommandId.NEXT_TRACK))
        notifyTruncated(AmsTrackAttributeId.ARTIST, "Artist prefix")
        notifyTruncated(AmsTrackAttributeId.ALBUM, "Album prefix")
        notifyTruncated(AmsTrackAttributeId.TITLE, "Song prefix")
        notifyTruncated(AmsTrackAttributeId.TITLE, "Song prefix")

        assertEquals("Song prefix", client.trackState.value.title)
        assertEquals("Song prefix", LivePhoneBridgeRegistry.observeState.value.track?.title)
        assertTrue(phone.recording.attempts.none { it.first == AmsProtocol.ENTITY_ATTRIBUTE_UUID })

        phone.recording.attributeReadValue = "Song prefix expanded".encodeToByteArray()
        advance(150)
        val requests = phone.recording.attempts.filter { it.first == AmsProtocol.ENTITY_ATTRIBUTE_UUID }
        assertEquals(
            listOf(
                buildEntityAttributeRequest(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE),
                buildEntityAttributeRequest(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME),
                buildEntityAttributeRequest(AmsEntityId.TRACK, AmsTrackAttributeId.ARTIST),
                buildEntityAttributeRequest(AmsEntityId.TRACK, AmsTrackAttributeId.ALBUM)
            ).map { it.toList() },
            requests.map { it.second.toList() }
        )
        assertEquals("Song prefix expanded", client.trackState.value.title)
    }

    @Test
    fun requestVolumeRefreshFetchesPlayerVolumeUrgentlyAndDeduplicates() {
        phone.finishConnecting()
        notifyAttribute(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, "Song")
        notifyAttribute(AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, "Music")
        advance(45)
        val baselineRequests = attributeRequests().size

        // Request volume refresh: sent immediately (no 45ms deferred delay) and parses comma decimals.
        phone.recording.attributeReadValue = "0,75".encodeToByteArray()
        assertTrue(client.requestVolumeRefresh())
        val volRequest = buildEntityAttributeRequest(AmsEntityId.PLAYER, AmsPlayerAttributeId.VOLUME).toList()
        assertEquals(baselineRequests + 1, attributeRequests().size)
        assertEquals(volRequest, attributeRequests().last())
        advance(0)
        assertEquals(0.75f, client.trackState.value.volumeFraction)
        assertEquals(12, LivePhoneBridgeRegistry.observeState.value.volumeStep)

        // Deduplicate while a volume read is still in flight.
        phone.recording.attributeReadValue = null
        assertTrue(client.requestVolumeRefresh())
        assertEquals(baselineRequests + 2, attributeRequests().size)
        assertTrue(client.requestVolumeRefresh())
        assertEquals(baselineRequests + 2, attributeRequests().size)
        completeAttributeRead("0.75")
        assertEquals(12, LivePhoneBridgeRegistry.observeState.value.volumeStep)

        // Never compete with an active/queued RemoteCommand.
        phone.recording.busyWrites = 1
        assertTrue(client.sendCommand(AmsRemoteCommandId.VOLUME_UP))
        assertFalse(client.requestVolumeRefresh())
    }

    private fun attributeRequests(): List<List<Byte>> = phone.recording.attempts
        .filter { it.first == AmsProtocol.ENTITY_ATTRIBUTE_UUID }.map { it.second.toList() }

    private fun notifyAttribute(entity: Int, attribute: Int, value: String, flags: Int = 0) {
        val update = checkNotNull(service.getCharacteristic(AmsProtocol.ENTITY_UPDATE_UUID))
        phone.notify(update, byteArrayOf(entity.toByte(), attribute.toByte(), flags.toByte()) + value.encodeToByteArray())
    }

    private fun completeAttributeRead(value: String) {
        val attribute = checkNotNull(service.getCharacteristic(AmsProtocol.ENTITY_ATTRIBUTE_UUID))
        phone.recording.gattCallback.onCharacteristicRead(phone.gatt, attribute, value.encodeToByteArray(), BluetoothGatt.GATT_SUCCESS)
        advance(0)
    }
}
