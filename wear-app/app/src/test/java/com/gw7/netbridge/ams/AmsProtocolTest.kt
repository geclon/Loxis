package com.gw7.netbridge.ams

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AmsProtocolTest {
    @Test
    fun buildsFullPlayerAndQueueSubscriptions() {
        assertArrayEquals(byteArrayOf(0, 0, 1, 2), buildPlayerAttributesSubscription())
        assertArrayEquals(byteArrayOf(1, 0, 1, 2, 3), buildQueueAttributesSubscription())
    }

    @Test
    fun parsesClampsAndQuantizesVolumeAndQueueIntegers() {
        assertEquals(0.62f, checkNotNull(parseAmsVolumeFraction(" 0.62 ")), 0f)
        assertEquals(0f, checkNotNull(parseAmsVolumeFraction("-0.1")), 0f)
        assertEquals(1f, checkNotNull(parseAmsVolumeFraction("1.1")), 0f)
        assertNull(parseAmsVolumeFraction("NaN"))
        assertNull(parseAmsVolumeFraction("Infinity"))
        assertEquals(10, volumeFractionToStep(0.62f))
        assertEquals(16, volumeFractionToStep(1f))
        assertEquals(7, parseAmsInt(" 7 "))
        assertNull(parseAmsInt("2147483648"))
    }
    @Test
    fun parsesEntityUpdateWithUtf8AndTruncatedFlag() {
        val title = "Океан Ельзи — Обійми 🇺🇦"
        val payload = bytes(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE, AmsEntityUpdateFlags.TRUNCATED) +
            title.encodeToByteArray()

        val update = checkNotNull(AmsEntityUpdateNotification.parse(payload))
        assertEquals(AmsEntityId.TRACK, update.entityId)
        assertEquals(AmsTrackAttributeId.TITLE, update.attributeId)
        assertEquals(AmsEntityUpdateFlags.TRUNCATED, update.flags)
        assertTrue(update.isTruncated)
        assertEquals(title, update.value)
    }

    @Test
    fun parsesEntityUpdateWithEmptyValueAndNonTruncatedFlag() {
        val payload = bytes(AmsEntityId.TRACK, AmsTrackAttributeId.ALBUM, 0x00)
        val update = checkNotNull(AmsEntityUpdateNotification.parse(payload))
        assertEquals(AmsEntityId.TRACK, update.entityId)
        assertEquals(AmsTrackAttributeId.ALBUM, update.attributeId)
        assertEquals(0, update.flags)
        assertFalse(update.isTruncated)
        assertEquals("", update.value)
    }

    @Test
    fun rejectsShortEntityUpdatePayloads() {
        assertNull(AmsEntityUpdateNotification.parse(ByteArray(0)))
        assertNull(AmsEntityUpdateNotification.parse(bytes(0x02)))
        assertNull(AmsEntityUpdateNotification.parse(bytes(0x02, 0x01)))
    }

    @Test
    fun parsesAllPlaybackInfoStatesAndValues() {
        val playing = checkNotNull(AmsPlaybackInfo.parse("1,1.0,42.5"))
        assertEquals(AmsPlaybackState.PLAYING, playing.state)
        assertEquals(1.0f, playing.playbackRate, 0.0001f)
        assertEquals(42.5, playing.elapsedSeconds, 0.0001)
        assertEquals(42_500L, playing.elapsedMs)

        val paused = checkNotNull(AmsPlaybackInfo.parse("0,0.0,0"))
        assertEquals(AmsPlaybackState.PAUSED, paused.state)
        assertEquals(0.0f, paused.playbackRate, 0.0001f)
        assertEquals(0L, paused.elapsedMs)

        val rewinding = checkNotNull(AmsPlaybackInfo.parse("2,-2.0,15.25"))
        assertEquals(AmsPlaybackState.REWINDING, rewinding.state)
        assertEquals(-2.0f, rewinding.playbackRate, 0.0001f)
        assertEquals(15_250L, rewinding.elapsedMs)

        val fastForwarding = checkNotNull(AmsPlaybackInfo.parse("3,2.0,99.9"))
        assertEquals(AmsPlaybackState.FAST_FORWARDING, fastForwarding.state)
        assertEquals(2.0f, fastForwarding.playbackRate, 0.0001f)
        assertEquals(99_900L, fastForwarding.elapsedMs)
    }

    @Test
    fun clampsNegativeElapsedTimeAndRejectsMalformedPlaybackInfo() {
        val negative = checkNotNull(AmsPlaybackInfo.parse("1,1.0,-3.5"))
        assertEquals(0.0, negative.elapsedSeconds, 0.0001)
        assertEquals(0L, negative.elapsedMs)

        assertNull(AmsPlaybackInfo.parse(""))
        assertNull(AmsPlaybackInfo.parse("1,1.0"))
        assertNull(AmsPlaybackInfo.parse("1,1.0,10,extra"))
        assertNull(AmsPlaybackInfo.parse("4,1.0,10"))
        assertNull(AmsPlaybackInfo.parse("-1,1.0,10"))
        assertNull(AmsPlaybackInfo.parse("1,NaN,10"))
        assertNull(AmsPlaybackInfo.parse("1,1.0,Infinity"))
        assertNull(AmsPlaybackInfo.parse("abc,1.0,10"))
    }

    @Test
    fun parsesTrackDurationMs() {
        assertEquals(215_420L, parseAmsDurationMs("215.42"))
        assertEquals(180_000L, parseAmsDurationMs("180"))
        assertEquals(0L, parseAmsDurationMs("0"))
        assertEquals(0L, parseAmsDurationMs("-5.0"))
        assertEquals(0L, parseAmsDurationMs(""))
        assertEquals(0L, parseAmsDurationMs("NaN"))
        assertEquals(0L, parseAmsDurationMs("invalid"))
    }

    @Test
    fun parsesSupportedRemoteCommandsIncludingEmptyAndHighUnsignedBytes() {
        assertEquals(emptySet<Int>(), parseSupportedRemoteCommands(ByteArray(0)))
        assertEquals(
            setOf(
                AmsRemoteCommandId.PLAY,
                AmsRemoteCommandId.PAUSE,
                AmsRemoteCommandId.TOGGLE_PLAY_PAUSE,
                AmsRemoteCommandId.NEXT_TRACK,
                AmsRemoteCommandId.PREVIOUS_TRACK,
                AmsRemoteCommandId.VOLUME_UP,
                AmsRemoteCommandId.VOLUME_DOWN
            ),
            parseSupportedRemoteCommands(bytes(0, 1, 2, 3, 4, 5, 6, 3))
        )
        assertEquals(setOf(0xFF, 0x0A), parseSupportedRemoteCommands(bytes(0xFF, 0x0A)))
    }

    @Test
    fun encodesEntityUpdateSubscriptionsAndEntityAttributeRequest() {
        assertArrayEquals(bytes(0x00, 0x01), buildPlayerPlaybackInfoSubscription())
        assertArrayEquals(bytes(0x02, 0x00, 0x01, 0x02, 0x03), buildTrackAttributesSubscription())
        assertArrayEquals(bytes(0x02, 0x02), buildEntityAttributeRequest(AmsEntityId.TRACK, AmsTrackAttributeId.TITLE))

        assertThrows(IllegalArgumentException::class.java) { buildEntityUpdateSubscription(AmsEntityId.TRACK) }
        assertThrows(IllegalArgumentException::class.java) { buildEntityUpdateSubscription(256, 0) }
        assertThrows(IllegalArgumentException::class.java) { buildEntityUpdateSubscription(0, -1) }
        assertThrows(IllegalArgumentException::class.java) { buildEntityAttributeRequest(-1, 0) }
        assertThrows(IllegalArgumentException::class.java) { buildEntityAttributeRequest(0, 256) }
    }

    @Test
    fun encodesRemoteCommandsAndValidatesRange() {
        assertArrayEquals(bytes(0x00), buildRemoteCommand(AmsRemoteCommandId.PLAY))
        assertArrayEquals(bytes(0x01), buildRemoteCommand(AmsRemoteCommandId.PAUSE))
        assertArrayEquals(bytes(0x02), buildRemoteCommand(AmsRemoteCommandId.TOGGLE_PLAY_PAUSE))
        assertArrayEquals(bytes(0x03), buildRemoteCommand(AmsRemoteCommandId.NEXT_TRACK))
        assertArrayEquals(bytes(0x04), buildRemoteCommand(AmsRemoteCommandId.PREVIOUS_TRACK))
        assertArrayEquals(bytes(0x05), buildRemoteCommand(AmsRemoteCommandId.VOLUME_UP))
        assertArrayEquals(bytes(0x06), buildRemoteCommand(AmsRemoteCommandId.VOLUME_DOWN))

        assertThrows(IllegalArgumentException::class.java) { buildRemoteCommand(-1) }
        assertThrows(IllegalArgumentException::class.java) { buildRemoteCommand(256) }
    }

    @Test
    fun exposesStandardAppleMediaServiceUuids() {
        assertEquals("89d3502b-0f36-433a-8ef4-c502ad55f8dc", AmsProtocol.SERVICE_UUID.toString())
        assertEquals("9b3c81d8-57b1-4a8a-b8df-0e56f7ca51c2", AmsProtocol.REMOTE_COMMAND_UUID.toString())
        assertEquals("2f7cabce-808d-411f-9a0c-bb92ba96c102", AmsProtocol.ENTITY_UPDATE_UUID.toString())
        assertEquals("c6b2f38c-23ab-46d8-a6ab-a3a870bbd5d7", AmsProtocol.ENTITY_ATTRIBUTE_UUID.toString())
        assertEquals("00002902-0000-1000-8000-00805f9b34fb", AmsProtocol.CCCD_UUID.toString())
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}
