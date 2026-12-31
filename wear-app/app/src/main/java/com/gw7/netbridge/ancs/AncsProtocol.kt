package com.gw7.netbridge.ancs

import java.util.UUID

object AncsProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
    val NOTIFICATION_SOURCE_UUID: UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD")
    val CONTROL_POINT_UUID: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9")
    val DATA_SOURCE_UUID: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    internal const val GET_NOTIFICATION_ATTRIBUTES = 0
    internal const val GET_APP_ATTRIBUTES = 1
    internal const val PERFORM_NOTIFICATION_ACTION = 2
    internal const val ACTION_ID_POSITIVE = 0
    internal const val ACTION_ID_NEGATIVE = 1
    internal const val APP_IDENTIFIER = 0
    internal const val TITLE = 1
    internal const val SUBTITLE = 2
    internal const val MESSAGE = 3
    internal const val DATE = 5
    internal const val POSITIVE_ACTION_LABEL = 6
    internal const val NEGATIVE_ACTION_LABEL = 7
    internal const val MAX_DATE_BYTES = 15
    internal const val MAX_ACTION_LABEL_BYTES = 256
    internal const val DISPLAY_NAME = 0
    internal const val DEFAULT_TITLE_LENGTH = 256
    internal const val DEFAULT_SUBTITLE_LENGTH = 256
    internal const val DEFAULT_MESSAGE_LENGTH = 1024
    internal val NOTIFICATION_ATTRIBUTE_IDS = listOf(APP_IDENTIFIER, TITLE, SUBTITLE, MESSAGE)
    internal fun notificationAttributeIds(flags: AncsEventFlags, legacy: Boolean = false): List<Int> =
        if (legacy) NOTIFICATION_ATTRIBUTE_IDS else buildList {
            addAll(NOTIFICATION_ATTRIBUTE_IDS)
            add(DATE)
            if (flags.has(AncsEventFlags.POSITIVE_ACTION)) add(POSITIVE_ACTION_LABEL)
            if (flags.has(AncsEventFlags.NEGATIVE_ACTION)) add(NEGATIVE_ACTION_LABEL)
        }

    internal val APP_ATTRIBUTE_IDS = listOf(DISPLAY_NAME)
}

enum class AncsEventId(val id: Int) {
    ADDED(0), MODIFIED(1), REMOVED(2)
}

@JvmInline
value class AncsEventFlags(val bits: Int) {
    fun has(flag: Int): Boolean = bits and flag != 0

    companion object {
        const val SILENT = 0x01
        const val IMPORTANT = 0x02
        const val PRE_EXISTING = 0x04
        const val POSITIVE_ACTION = 0x08
        const val NEGATIVE_ACTION = 0x10
    }
}

enum class AncsCategoryId(val id: Int) {
    OTHER(0), INCOMING_CALL(1), MISSED_CALL(2), VOICEMAIL(3), SOCIAL(4), SCHEDULE(5),
    EMAIL(6), NEWS(7), HEALTH_AND_FITNESS(8), BUSINESS_AND_FINANCE(9), LOCATION(10),
    ENTERTAINMENT(11)
}

data class AncsNotificationEvent(
    val eventId: AncsEventId,
    val eventFlags: AncsEventFlags,
    // Preserve reserved category IDs as received from the provider.
    val categoryId: Int,
    val categoryCount: Int,
    val uid: Long
) {
    internal val shouldAlert: Boolean
        get() = eventId == AncsEventId.ADDED &&
            !eventFlags.has(AncsEventFlags.SILENT) && !eventFlags.has(AncsEventFlags.PRE_EXISTING)

    companion object {
        fun parse(payload: ByteArray): AncsNotificationEvent? {
            if (payload.size < 8) return null
            val eventId = AncsEventId.entries.getOrNull(payload[0].unsigned()) ?: return null
            return AncsNotificationEvent(
                eventId,
                AncsEventFlags(payload[1].unsigned()),
                payload[2].unsigned(),
                payload[3].unsigned(),
                (0..3).fold(0L) { uid, i -> uid or (payload[4 + i].unsigned().toLong() shl (8 * i)) }
            )
        }
    }
}

fun buildGetNotificationAttributesCommand(
    uid: Long,
    maxTitleLength: Int = AncsProtocol.DEFAULT_TITLE_LENGTH,
    maxMessageLength: Int = AncsProtocol.DEFAULT_MESSAGE_LENGTH,
    maxSubtitleLength: Int = AncsProtocol.DEFAULT_SUBTITLE_LENGTH,
    requestedAttrIds: List<Int> = AncsProtocol.NOTIFICATION_ATTRIBUTE_IDS
): ByteArray {
    checkLengths(maxTitleLength, maxSubtitleLength, maxMessageLength)
    require(requestedAttrIds.isNotEmpty() && requestedAttrIds.distinct() == requestedAttrIds)
    return notificationPrefix(uid) + buildList<Byte> {
        for (id in requestedAttrIds) {
            val max = when (id) {
                AncsProtocol.TITLE -> maxTitleLength
                AncsProtocol.SUBTITLE -> maxSubtitleLength
                AncsProtocol.MESSAGE -> maxMessageLength
                AncsProtocol.APP_IDENTIFIER, AncsProtocol.DATE,
                AncsProtocol.POSITIVE_ACTION_LABEL, AncsProtocol.NEGATIVE_ACTION_LABEL -> null
                else -> throw IllegalArgumentException("Unsupported notification attribute")
            }
            add(id.toByte())
            if (max != null) { add(max.toByte()); add((max ushr 8).toByte()) }
        }
    }.toByteArray()
}

fun buildGetAppAttributesCommand(appId: String): ByteArray =
    appPrefix(appId) + AncsProtocol.DISPLAY_NAME.toByte()

fun buildPerformNotificationActionCommand(uid: Long, actionId: Int): ByteArray {
    require(actionId in AncsProtocol.ACTION_ID_POSITIVE..AncsProtocol.ACTION_ID_NEGATIVE)
    return notificationPrefix(uid, AncsProtocol.PERFORM_NOTIFICATION_ACTION) + actionId.toByte()
}

fun canDismissOnPhone(eventFlags: AncsEventFlags, categoryId: Int): Boolean =
    eventFlags.has(AncsEventFlags.NEGATIVE_ACTION) && categoryId != AncsCategoryId.INCOMING_CALL.id

// ANCS has no generic remove command. Bare localized verbs which can mean delete,
// reject or dismiss an alarm are deliberately not inferred to mean clear notification.
// Match the phone's actual label, independent of the watch's display language.
private val swipeClearLabels = setOf(
    "clear", "clear notification", "dismiss notification",
    "очистити", "очистити сповіщення", "прибрати сповіщення",
    "benachrichtigung entfernen", "mitteilung entfernen",
    "borrar notificación", "quitar notificación", "descartar notificación",
    "effacer la notification", "masquer la notification",
    "wyczyść powiadomienie", "usuń powiadomienie",
    "wis melding", "melding wissen", "melding verwijderen"
)

internal fun isSwipeClearAction(appId: String, category: Int, flags: AncsEventFlags, negativeLabel: String?) =
    appId.isNotBlank() && !isProtectedAncsCall(category) && canDismissOnPhone(flags, category) &&
        category != AncsCategoryId.VOICEMAIL.id &&
        negativeLabel?.lowercase(java.util.Locale.ROOT) in swipeClearLabels

private fun notificationPrefix(uid: Long, commandId: Int = AncsProtocol.GET_NOTIFICATION_ATTRIBUTES): ByteArray {
    require(uid in 0..0xFFFF_FFFFL)
    return byteArrayOf(
        commandId.toByte(),
        uid.toByte(), (uid shr 8).toByte(), (uid shr 16).toByte(), (uid shr 24).toByte()
    )
}

private fun appPrefix(appId: String): ByteArray {
    require(appId.isNotEmpty() && '\u0000' !in appId)
    return byteArrayOf(AncsProtocol.GET_APP_ATTRIBUTES.toByte()) + appId.encodeToByteArray() + 0.toByte()
}

private fun checkLengths(title: Int, subtitle: Int, message: Int) {
    require(title in 0..0xFFFF && subtitle in 0..0xFFFF && message in 0..0xFFFF)
}

private fun Byte.unsigned(): Int = toInt() and 0xFF

sealed interface ParseResult {
    data object Incomplete : ParseResult
    data class NotificationAttributes(
        val uid: Long,
        val appId: String,
        val title: String,
        val message: String,
        val subtitle: String = "",
        val date: String = "",
        val positiveActionLabel: String = "",
        val negativeActionLabel: String = ""
    ) : ParseResult
    data class AppAttributes(val appId: String, val displayName: String) : ParseResult
    data class Error(val reason: String) : ParseResult
}

class AncsDataSourceAssembler {
    private class Response(
        val prefix: ByteArray,
        val attributeIds: List<Int>,
        val lengthLimits: Map<Int, Int>,
        val complete: (Map<Int, String>) -> ParseResult
    ) {
        val attributes = mutableMapOf<Int, String>()
        val tupleHeader = ByteArray(3)
        var prefixOffset = 0
        var headerOffset = 0
        var valueOffset = 0
        var value: ByteArray? = null
    }

    private var response: Response? = null
    val hasPartialResponse: Boolean get() = (response?.prefixOffset ?: 0) > 0

    fun expectNotificationAttributes(
        uid: Long,
        requestedAttrIds: List<Int>,
        maxTitleLength: Int = AncsProtocol.DEFAULT_TITLE_LENGTH,
        maxMessageLength: Int = AncsProtocol.DEFAULT_MESSAGE_LENGTH,
        maxSubtitleLength: Int = AncsProtocol.DEFAULT_SUBTITLE_LENGTH
    ) {
        checkLengths(maxTitleLength, maxSubtitleLength, maxMessageLength)
        response = Response(
            notificationPrefix(uid),
            checkedIds(requestedAttrIds),
            mapOf(
                AncsProtocol.TITLE to maxTitleLength,
                AncsProtocol.SUBTITLE to maxSubtitleLength,
                AncsProtocol.MESSAGE to maxMessageLength,
                AncsProtocol.APP_IDENTIFIER to 512,
                AncsProtocol.DATE to AncsProtocol.MAX_DATE_BYTES,
                AncsProtocol.POSITIVE_ACTION_LABEL to AncsProtocol.MAX_ACTION_LABEL_BYTES,
                AncsProtocol.NEGATIVE_ACTION_LABEL to AncsProtocol.MAX_ACTION_LABEL_BYTES
            )
        ) { fields ->
            ParseResult.NotificationAttributes(
                uid, fields[AncsProtocol.APP_IDENTIFIER].orEmpty(),
                fields[AncsProtocol.TITLE].orEmpty(), fields[AncsProtocol.MESSAGE].orEmpty(),
                fields[AncsProtocol.SUBTITLE].orEmpty(), fields[AncsProtocol.DATE].orEmpty(),
                fields[AncsProtocol.POSITIVE_ACTION_LABEL].orEmpty(), fields[AncsProtocol.NEGATIVE_ACTION_LABEL].orEmpty()
            )
        }
    }

    fun expectAppAttributes(appId: String, requestedAttrIds: List<Int>) {
        response = Response(appPrefix(appId), checkedIds(requestedAttrIds), mapOf(AncsProtocol.DISPLAY_NAME to 512)) { fields ->
            ParseResult.AppAttributes(appId, fields[AncsProtocol.DISPLAY_NAME].orEmpty())
        }
    }

    fun feed(chunk: ByteArray, ignoreMismatchedPrefix: Boolean = false): ParseResult {
        val current = response ?: return ParseResult.Error("No expected response")
        var offset = 0
        while (current.prefixOffset < current.prefix.size && offset < chunk.size) {
            if (current.prefix[current.prefixOffset] != chunk[offset++]) {
                if (ignoreMismatchedPrefix) {
                    // A timed-out request may still send fragments while the next request is pending.
                    val hadPrefixFragment = current.prefixOffset > 0 && offset == 1
                    current.prefixOffset = 0
                    if (hadPrefixFragment) return feed(chunk, ignoreMismatchedPrefix = true)
                    return ParseResult.Incomplete
                }
                return fail("Response command or identifier mismatch")
            }
            current.prefixOffset++
        }
        while (offset < chunk.size) {
            val id = current.attributeIds[current.attributes.size]
            while (current.headerOffset < current.tupleHeader.size && offset < chunk.size) {
                current.tupleHeader[current.headerOffset++] = chunk[offset++]
            }
            if (current.headerOffset < current.tupleHeader.size) break
            val value = current.value ?: run {
                val (attribute, low, high) = current.tupleHeader
                if (attribute.unsigned() != id) return fail("Unexpected attribute ID")
                val length = low.unsigned() or (high.unsigned() shl 8)
                if (length > (current.lengthLimits[id] ?: 0xFFFF)) {
                    return fail("Attribute length exceeds requested maximum")
                }
                ByteArray(length).also { current.value = it }
            }
            val count = minOf(value.size - current.valueOffset, chunk.size - offset)
            chunk.copyInto(value, current.valueOffset, offset, offset + count)
            current.valueOffset += count
            offset += count
            if (current.valueOffset < value.size) break

            current.attributes[id] = if (id == AncsProtocol.DATE || id == AncsProtocol.POSITIVE_ACTION_LABEL ||
                id == AncsProtocol.NEGATIVE_ACTION_LABEL
            ) {
                try { value.decodeToString(throwOnInvalidSequence = true) }
                catch (_: java.nio.charset.CharacterCodingException) { return fail("Invalid UTF-8 attribute") }
            } else value.decodeToString()
            current.headerOffset = 0
            current.valueOffset = 0
            current.value = null
            if (current.attributes.size == current.attributeIds.size) {
                if (offset != chunk.size) return fail("Unexpected trailing bytes")
                reset()
                return current.complete(current.attributes)
            }
        }
        return ParseResult.Incomplete
    }

    fun reset() {
        response = null
    }

    private fun fail(reason: String): ParseResult.Error {
        reset()
        return ParseResult.Error(reason)
    }

    private fun checkedIds(ids: List<Int>): List<Int> {
        require(ids.isNotEmpty() && ids.all { it in 0..0xFF } && ids.distinct().size == ids.size)
        return ids.toList()
    }
}
