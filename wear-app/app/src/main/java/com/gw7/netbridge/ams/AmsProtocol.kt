package com.gw7.netbridge.ams

import java.util.UUID
import kotlin.math.roundToInt

object AmsProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("89D3502B-0F36-433A-8EF4-C502AD55F8DC")
    val REMOTE_COMMAND_UUID: UUID = UUID.fromString("9B3C81D8-57B1-4A8A-B8DF-0E56F7CA51C2")
    val ENTITY_UPDATE_UUID: UUID = UUID.fromString("2F7CABCE-808D-411F-9A0C-BB92BA96C102")
    val ENTITY_ATTRIBUTE_UUID: UUID = UUID.fromString("C6B2F38C-23AB-46D8-A6AB-A3A870BBD5D7")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

object AmsEntityId {
    const val PLAYER = 0
    const val QUEUE = 1
    const val TRACK = 2
}

object AmsPlayerAttributeId {
    const val NAME = 0
    const val PLAYBACK_INFO = 1
    const val VOLUME = 2
}

object AmsTrackAttributeId {
    const val ARTIST = 0
    const val ALBUM = 1
    const val TITLE = 2
    const val DURATION = 3
}

object AmsQueueAttributeId {
    const val INDEX = 0
    const val COUNT = 1
    const val SHUFFLE_MODE = 2
    const val REPEAT_MODE = 3
}

enum class AmsShuffleMode(val id: Int) {
    OFF(0), ONE(1), ALL(2)
}

enum class AmsRepeatMode(val id: Int) {
    OFF(0), ONE(1), ALL(2)
}

object AmsRemoteCommandId {
    const val PLAY = 0
    const val PAUSE = 1
    const val TOGGLE_PLAY_PAUSE = 2
    const val NEXT_TRACK = 3
    const val PREVIOUS_TRACK = 4
    const val VOLUME_UP = 5
    const val VOLUME_DOWN = 6
    const val ADVANCE_REPEAT_MODE = 7
    const val ADVANCE_SHUFFLE_MODE = 8
    const val SKIP_FORWARD = 9
    const val SKIP_BACKWARD = 10
    const val LIKE_TRACK = 11
    const val DISLIKE_TRACK = 12
    const val BOOKMARK_TRACK = 13
}

object AmsEntityUpdateFlags {
    const val TRUNCATED = 0x01
}

enum class AmsPlaybackState(val id: Int) {
    PAUSED(0),
    PLAYING(1),
    REWINDING(2),
    FAST_FORWARDING(3);

    companion object {
        fun fromId(id: Int): AmsPlaybackState? = entries.firstOrNull { it.id == id }
    }
}

data class AmsEntityUpdateNotification(
    val entityId: Int,
    val attributeId: Int,
    val flags: Int,
    val value: String
) {
    val isTruncated: Boolean
        get() = (flags and AmsEntityUpdateFlags.TRUNCATED) != 0

    companion object {
        fun parse(payload: ByteArray): AmsEntityUpdateNotification? {
            if (payload.size < 3) return null
            val entityId = payload[0].unsigned()
            val attributeId = payload[1].unsigned()
            val flags = payload[2].unsigned()
            val value = if (payload.size == 3) {
                ""
            } else {
                payload.decodeToString(startIndex = 3, endIndex = payload.size)
            }
            return AmsEntityUpdateNotification(entityId, attributeId, flags, value)
        }
    }
}

data class AmsPlaybackInfo(
    val state: AmsPlaybackState,
    val playbackRate: Float,
    val elapsedSeconds: Double
) {
    val elapsedMs: Long
        get() = (elapsedSeconds.coerceAtLeast(0.0) * 1000.0).toLong()

    companion object {
        fun parse(raw: String): AmsPlaybackInfo? {
            val parts = raw.split(',')
            if (parts.size != 3) return null
            val stateId = parts[0].trim().toIntOrNull() ?: return null
            val state = AmsPlaybackState.fromId(stateId) ?: return null
            val rate = parts[1].trim().toFloatOrNull() ?: return null
            val elapsed = parts[2].trim().toDoubleOrNull() ?: return null
            if (!rate.isFinite() || !elapsed.isFinite()) return null
            return AmsPlaybackInfo(state, rate, elapsed.coerceAtLeast(0.0))
        }
    }
}

fun parseAmsVolumeFraction(raw: String): Float? =
    raw.trim().replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)

fun volumeFractionToStep(fraction: Float, maxSteps: Int = 16): Int =
    if (maxSteps <= 0 || fraction.isNaN()) 0 else (fraction.coerceIn(0f, 1f) * maxSteps).roundToInt()

fun parseAmsInt(raw: String): Int? = raw.trim().toIntOrNull()

fun parseAmsDurationMs(raw: String): Long {
    val seconds = raw.trim().toDoubleOrNull() ?: return 0L
    if (!seconds.isFinite() || seconds <= 0.0) return 0L
    return (seconds * 1000.0).toLong()
}

fun parseSupportedRemoteCommands(payload: ByteArray): Set<Int> {
    if (payload.isEmpty()) return emptySet()
    val result = LinkedHashSet<Int>(payload.size)
    for (byte in payload) {
        result.add(byte.unsigned())
    }
    return result
}

fun buildEntityUpdateSubscription(entityId: Int, vararg attributeIds: Int): ByteArray {
    require(entityId in 0..0xFF) { "Invalid entityId: $entityId" }
    require(attributeIds.isNotEmpty()) { "At least one attributeId is required" }
    require(attributeIds.all { it in 0..0xFF }) { "Attribute IDs must be in 0..255" }
    return ByteArray(1 + attributeIds.size).apply {
        this[0] = entityId.toByte()
        for (i in attributeIds.indices) {
            this[i + 1] = attributeIds[i].toByte()
        }
    }
}

fun buildPlayerPlaybackInfoSubscription(): ByteArray =
    buildEntityUpdateSubscription(AmsEntityId.PLAYER, AmsPlayerAttributeId.PLAYBACK_INFO)

fun buildPlayerAttributesSubscription(): ByteArray =
    buildEntityUpdateSubscription(
        AmsEntityId.PLAYER, AmsPlayerAttributeId.NAME, AmsPlayerAttributeId.PLAYBACK_INFO,
        AmsPlayerAttributeId.VOLUME
    )

fun buildQueueAttributesSubscription(): ByteArray =
    buildEntityUpdateSubscription(
        AmsEntityId.QUEUE, AmsQueueAttributeId.INDEX, AmsQueueAttributeId.COUNT,
        AmsQueueAttributeId.SHUFFLE_MODE, AmsQueueAttributeId.REPEAT_MODE
    )

fun buildTrackAttributesSubscription(): ByteArray =
    buildEntityUpdateSubscription(
        AmsEntityId.TRACK,
        AmsTrackAttributeId.ARTIST,
        AmsTrackAttributeId.ALBUM,
        AmsTrackAttributeId.TITLE,
        AmsTrackAttributeId.DURATION
    )

fun buildEntityAttributeRequest(entityId: Int, attributeId: Int): ByteArray {
    require(entityId in 0..0xFF) { "Invalid entityId: $entityId" }
    require(attributeId in 0..0xFF) { "Invalid attributeId: $attributeId" }
    return byteArrayOf(entityId.toByte(), attributeId.toByte())
}

fun buildRemoteCommand(commandId: Int): ByteArray {
    require(commandId in 0..0xFF) { "Invalid commandId: $commandId" }
    return byteArrayOf(commandId.toByte())
}

private fun Byte.unsigned(): Int = toInt() and 0xFF
