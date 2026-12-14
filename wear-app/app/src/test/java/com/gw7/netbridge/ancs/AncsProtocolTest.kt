package com.gw7.netbridge.ancs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AncsProtocolTest {
    @Test
    fun parsesUnsignedNotificationSourceFieldsAndAllFlags() {
        val event = checkNotNull(AncsNotificationEvent.parse(bytes(0, 0x1F, 11, 0xFE, 0x78, 0x56, 0x34, 0xF2)))
        assertEquals(AncsEventId.ADDED, event.eventId)
        assertEquals(0xF2345678L, event.uid)
        assertEquals(AncsCategoryId.ENTERTAINMENT.id, event.categoryId)
        assertEquals(254, event.categoryCount)
        assertEquals(0x1F, event.eventFlags.bits)
        assertTrue(event.eventFlags.has(AncsEventFlags.SILENT))
        assertTrue(event.eventFlags.has(AncsEventFlags.IMPORTANT))
        assertTrue(event.eventFlags.has(AncsEventFlags.PRE_EXISTING))
        assertTrue(event.eventFlags.has(AncsEventFlags.POSITIVE_ACTION))
        assertTrue(event.eventFlags.has(AncsEventFlags.NEGATIVE_ACTION))
    }

    @Test
    fun parsesModifiedAndRemovedAndPreservesReservedCategoryBytes() {
        val modified = checkNotNull(AncsNotificationEvent.parse(bytes(1, 0x04, 0xFF, 0, 0, 0, 0, 0)))
        assertEquals(AncsEventId.MODIFIED, modified.eventId)
        assertEquals(0xFF, modified.categoryId)
        assertTrue(modified.eventFlags.has(AncsEventFlags.PRE_EXISTING))
        assertFalse(modified.eventFlags.has(AncsEventFlags.SILENT))
        assertEquals(0L, modified.uid)

        val removed = checkNotNull(AncsNotificationEvent.parse(bytes(2, 0, 0, 0, 0xFF, 0xFF, 0xFF, 0xFF)))
        assertEquals(AncsEventId.REMOVED, removed.eventId)
        assertEquals(0xFFFFFFFFL, removed.uid)
    }

    @Test
    fun rejectsShortNotificationSourceAndUnknownEventId() {
        assertNull(AncsNotificationEvent.parse(ByteArray(7)))
        assertNull(AncsNotificationEvent.parse(bytes(3, 0, 0, 0, 0, 0, 0, 0)))
        assertNull(AncsNotificationEvent.parse(bytes(0xFF, 0, 0, 0, 0, 0, 0, 0)))
    }

    @Test
    fun encodesNotificationAttributesCommandWithLittleEndianUidAndLimits() {
        assertArrayEquals(
            bytes(0, 0x78, 0x56, 0x34, 0xF2, 0, 1, 0, 1, 2, 0, 1, 3, 0, 4),
            buildGetNotificationAttributesCommand(0xF2345678L)
        )
        assertArrayEquals(
            bytes(0, 1, 0, 0, 0, 0, 1, 0x34, 0x12, 2, 0, 1, 3, 0xFF, 0xFF),
            buildGetNotificationAttributesCommand(1, 0x1234, 0xFFFF)
        )
        assertThrows(IllegalArgumentException::class.java) { buildGetNotificationAttributesCommand(-1) }
        assertThrows(IllegalArgumentException::class.java) { buildGetNotificationAttributesCommand(0x100000000L) }
        assertThrows(IllegalArgumentException::class.java) { buildGetNotificationAttributesCommand(1, 65536) }
    }

    @Test
    fun encodesAppAttributesCommandWithUtf8IdentifierAndTerminator() {
        assertArrayEquals(
            bytes(1, 0xD1, 0x97, 0, 0),
            buildGetAppAttributesCommand("ї")
        )
        assertThrows(IllegalArgumentException::class.java) { buildGetAppAttributesCommand("a\u0000b") }
    }

    @Test
    fun encodesPositiveAndNegativeActionsWithLittleEndianUnsignedUid() {
        assertArrayEquals(
            bytes(2, 0x78, 0x56, 0x34, 0x12, 0),
            buildPerformNotificationActionCommand(0x12345678L, AncsProtocol.ACTION_ID_POSITIVE)
        )
        assertArrayEquals(
            bytes(2, 0x78, 0x56, 0x34, 0xF2, 1),
            buildPerformNotificationActionCommand(0xF2345678L, AncsProtocol.ACTION_ID_NEGATIVE)
        )
    }

    @Test
    fun rejectsOutOfRangeActionUidsAndIds() {
        assertThrows(IllegalArgumentException::class.java) { buildPerformNotificationActionCommand(-1L, 0) }
        assertThrows(IllegalArgumentException::class.java) { buildPerformNotificationActionCommand(0x1_0000_0000L, 0) }
        assertThrows(IllegalArgumentException::class.java) { buildPerformNotificationActionCommand(1L, -1) }
        assertThrows(IllegalArgumentException::class.java) { buildPerformNotificationActionCommand(1L, 2) }
    }

    @Test
    fun phoneDismissRequiresNegativeActionAndExcludesIncomingCalls() {
        val negative = AncsEventFlags(AncsEventFlags.NEGATIVE_ACTION or AncsEventFlags.SILENT)
        assertTrue(canDismissOnPhone(negative, AncsCategoryId.EMAIL.id))
        assertFalse(canDismissOnPhone(AncsEventFlags(AncsEventFlags.POSITIVE_ACTION), AncsCategoryId.EMAIL.id))
        assertFalse(canDismissOnPhone(negative, AncsCategoryId.INCOMING_CALL.id))
    }

    @Test
    fun extractsPreferredItunesArtworkAndUnescapesSlashes() {
        val response = """
            {"resultCount":1,"results":[
                {"artworkUrl60":"https://example.com/60.png","artworkUrl100":"https:\/\/example.com\/100.png"}
            ]}
        """.trimIndent()
        assertEquals("https://example.com/100.png", extractItunesArtworkUrl(response))
    }

    @Test
    fun fallsBackToItunesArtwork60() {
        val response = """{"results":[{"artworkUrl60":"https://example.com/60.png"}]}"""
        assertEquals("https://example.com/60.png", extractItunesArtworkUrl(response))
    }

    @Test
    fun ignoresEmptyAndMalformedItunesResults() {
        assertNull(extractItunesArtworkUrl("""{"resultCount":0,"results":[]}"""))
        assertNull(extractItunesArtworkUrl("""{"results":[{}]}"""))
        assertNull(extractItunesArtworkUrl("""{"results":[{"artworkUrl100":"https://example.com/100.png"}]"""))
        assertNull(extractItunesArtworkUrl("""{"results":[{"artworkUrl100":"https:\q/example.com"}]}"""))
        assertNull(extractItunesArtworkUrl("""{"results":[{"artworkUrl100":"https://example.com/100.png",}]}"""))
    }

    @Test
    fun assemblesNotificationAcrossEveryByteBoundaryIncludingUkrainianUtf8() {
        val assembler = AncsDataSourceAssembler()
        val uid = 0xF2345678L
        val response = bytes(0, 0x78, 0x56, 0x34, 0xF2) +
            tuple(0, "com.example.news") + tuple(1, "Київ") + tuple(3, "Привіт, Україно! 🇺🇦")
        assembler.expectNotificationAttributes(uid, listOf(0, 1, 3))
        for (index in 0 until response.lastIndex) {
            assertEquals(ParseResult.Incomplete, assembler.feed(byteArrayOf(response[index])))
        }
        assertEquals(
            ParseResult.NotificationAttributes(uid, "com.example.news", "Київ", "Привіт, Україно! 🇺🇦"),
            assembler.feed(byteArrayOf(response.last()))
        )
        assertTrue(assembler.feed(response) is ParseResult.Error)
    }

    @Test
    fun acceptsLongCyrillicTitleAndSubtitleAndMessageWithHigherLimits() {
        val assembler = AncsDataSourceAssembler()
        val uid = 77L
        val title = "Я".repeat(60) // 120 UTF-8 bytes (> 64 old limit, <= 256)
        val subtitle = "Брат"
        val message = "Ї".repeat(200) // 400 UTF-8 bytes (> 256 old limit, <= 1024)
        val response = bytes(0, uid.toInt(), 0, 0, 0) +
            tuple(AncsProtocol.APP_IDENTIFIER, "com.apple.MobileSMS") +
            tuple(AncsProtocol.TITLE, title) +
            tuple(AncsProtocol.SUBTITLE, subtitle) +
            tuple(AncsProtocol.MESSAGE, message)
        assembler.expectNotificationAttributes(uid, AncsProtocol.NOTIFICATION_ATTRIBUTE_IDS)
        assertEquals(
            ParseResult.NotificationAttributes(uid, "com.apple.MobileSMS", title, message, subtitle),
            assembler.feed(response)
        )
    }

    @Test
    fun acceptsEmptyAttributesAndAFragmentEndingAtAnEmptyTupleHeader() {
        val assembler = AncsDataSourceAssembler()
        assembler.expectNotificationAttributes(1, listOf(0, 1, 3))
        assertEquals(ParseResult.Incomplete, assembler.feed(bytes(0, 1, 0, 0, 0) + tuple(0, "")))
        assertEquals(
            ParseResult.NotificationAttributes(1, "", "", ""),
            assembler.feed(tuple(1, "") + tuple(3, ""))
        )
    }

    @Test
    fun resetsAfterUidOrCommandMismatchAndAcceptsTheNextExpectedResponse() {
        val assembler = AncsDataSourceAssembler()
        assembler.expectNotificationAttributes(1, listOf(0))
        assertEquals(ParseResult.Incomplete, assembler.feed(bytes(0)))
        assertTrue(assembler.feed(bytes(2, 0, 0, 0)) is ParseResult.Error)
        val response = bytes(0, 1, 0, 0, 0) + tuple(0, "app")
        assertTrue(assembler.feed(response) is ParseResult.Error)

        assembler.expectNotificationAttributes(1, listOf(0))
        assertTrue(assembler.feed(bytes(1)) is ParseResult.Error)
        assembler.expectNotificationAttributes(1, listOf(0))
        assertEquals(ParseResult.NotificationAttributes(1, "app", "", ""), assembler.feed(response))
    }

    @Test
    fun rejectsAnOversizedAttributeFromItsLengthHeaderAndResets() {
        val assembler = AncsDataSourceAssembler()
        assembler.expectNotificationAttributes(1, listOf(1), maxTitleLength = 4)
        assertEquals(ParseResult.Incomplete, assembler.feed(bytes(0, 1, 0, 0, 0, 1, 5)))
        assertTrue(assembler.feed(bytes(0)) is ParseResult.Error)
        assertTrue(assembler.feed(bytes(0, 1, 0, 0, 0) + tuple(1, "1234")) is ParseResult.Error)

        val message = "я".repeat(128)
        assembler.expectNotificationAttributes(1, listOf(3))
        assertEquals(
            ParseResult.NotificationAttributes(1, "", "", message),
            assembler.feed(bytes(0, 1, 0, 0, 0) + tuple(3, message))
        )
    }

    @Test
    fun rejectsWrongAttributeOrderAndTrailingBytes() {
        val assembler = AncsDataSourceAssembler()
        val prefix = bytes(0, 1, 0, 0, 0)
        assembler.expectNotificationAttributes(1, listOf(0, 1))
        assertTrue(assembler.feed(prefix + tuple(1, "")) is ParseResult.Error)
        assembler.expectNotificationAttributes(1, listOf(0))
        assertTrue(assembler.feed(prefix + tuple(0, "") + bytes(0)) is ParseResult.Error)
    }

    @Test
    fun assemblesAppAttributesAcrossIdentifierAndTupleFragments() {
        val assembler = AncsDataSourceAssembler()
        val appId = "com.example.ї"
        val prefix = bytes(1) + appId.encodeToByteArray() + bytes(0)
        val name = tuple(0, "Новини")
        assembler.expectAppAttributes(appId, listOf(0))
        assertEquals(ParseResult.Incomplete, assembler.feed(prefix.copyOf(prefix.size - 2)))
        assertEquals(ParseResult.Incomplete, assembler.feed(prefix.takeLast(2).toByteArray() + name.copyOf(4)))
        assertEquals(ParseResult.AppAttributes(appId, "Новини"), assembler.feed(name.copyOfRange(4, name.size)))
    }

    @Test
    fun rejectsWrongAppIdentifierAndClearsIncompleteStateOnReset() {
        val assembler = AncsDataSourceAssembler()
        assembler.expectAppAttributes("app", listOf(0))
        assertTrue(assembler.feed(bytes(1) + "app.other".encodeToByteArray() + bytes(0)) is ParseResult.Error)
        assembler.expectAppAttributes("app", listOf(0))
        assertEquals(ParseResult.Incomplete, assembler.feed(bytes(1)))
        assembler.reset()
        val responseBody = "app".encodeToByteArray() + bytes(0) + tuple(0, "")
        assertTrue(assembler.feed(responseBody) is ParseResult.Error)
        assembler.expectAppAttributes("app", listOf(0))
        assertEquals(ParseResult.AppAttributes("app", ""), assembler.feed(bytes(1) + responseBody))
    }

    private fun tuple(id: Int, value: String): ByteArray {
        val encoded = value.encodeToByteArray()
        return bytes(id, encoded.size, encoded.size shr 8) + encoded
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
}
