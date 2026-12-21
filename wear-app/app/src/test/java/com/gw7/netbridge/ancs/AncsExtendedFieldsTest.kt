package com.gw7.netbridge.ancs

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class AncsExtendedFieldsTest {
    private val base = listOf(0, 1, 2, 3)
    private val header = byteArrayOf(0, 9, 0, 0, 0)
    private fun tuple(id: Int, value: String): ByteArray {
        val bytes = value.encodeToByteArray()
        return byteArrayOf(id.toByte(), bytes.size.toByte(), (bytes.size ushr 8).toByte()) + bytes
    }

    @Test fun flagMatrixEncodesExactBytesWithoutLengthsForDateOrLabels() {
        for ((mask, extra) in listOf(0 to listOf(5), 8 to listOf(5, 6), 16 to listOf(5, 7), 24 to listOf(5, 6, 7))) {
            val ids = AncsProtocol.notificationAttributeIds(AncsEventFlags(mask))
            assertEquals(base + extra, ids)
            assertArrayEquals(buildGetNotificationAttributesCommand(9) + extra.map(Int::toByte).toByteArray(),
                buildGetNotificationAttributesCommand(9, requestedAttrIds = ids))
            assertEquals(base, AncsProtocol.notificationAttributeIds(AncsEventFlags(mask), legacy = true))
        }
    }

    @Test fun everyTwoPartSplitOfExtendedResponseAndEmptyLabel() {
        val ids = base + listOf(5, 6, 7)
        val date = "20240229T193001"
        val label = "\u0412\u0456\u0434\u043a\u0440\u0438\u0442\u0438"
        val wire = header + tuple(0,"app") + tuple(1,"") + tuple(2,"") + tuple(3,"body") +
            tuple(5,date) + tuple(6,label) + tuple(7,"")
        for (split in 0 until wire.size) {
            val a = AncsDataSourceAssembler()
            a.expectNotificationAttributes(9, ids)
            assertEquals(ParseResult.Incomplete, a.feed(wire.copyOfRange(0,split)))
            assertEquals(ParseResult.NotificationAttributes(9,"app","","body","",date,label,""),
                a.feed(wire.copyOfRange(split, wire.size)))
        }
    }

    @Test fun rejectsOversizedHeadersAndIllFormedUtf8BeforePresentingLabel() {
        val a = AncsDataSourceAssembler()
        for ((id,length) in listOf(5 to 16,6 to 257,7 to 257)) {
            a.expectNotificationAttributes(9, listOf(id))
            assertTrue(a.feed(header + byteArrayOf(id.toByte(),length.toByte(),(length ushr 8).toByte())) is ParseResult.Error)
        }
        a.expectNotificationAttributes(9,listOf(7))
        assertTrue(a.feed(header + byteArrayOf(7,1,0,0x80.toByte())) is ParseResult.Error)
    }

    @Test fun dateRequiresCalendarValidityKnownZoneAndNoLargePositiveSkew() {
        val at = Instant.parse("2024-02-29T20:00:00Z").toEpochMilli()
        val zone = ZoneOffset.UTC
        for (invalid in listOf("20240230T200000", "20240229T240000", "00000229T120000", "20240229 200000", "20240229T200060")) {
            assertEquals(AncsEventTime.Reliability.MALFORMED, AncsEventTime.from(invalid, at, 23, zone).reliability)
        }
        assertEquals(AncsEventTime.Reliability.MISSING, AncsEventTime.from("",at,23).reliability)
        val unsourced = AncsEventTime.from("20240229T200000", at, 23)
        assertNotNull(unsourced.phoneLocal)
        assertNull(unsourced.sourceEpochMillis)
        val reliable = unsourced.updated("20240229T200000", zone)
        assertEquals(at, reliable.sourceEpochMillis)
        assertEquals(reliable, reliable.updated("bad"))
        assertEquals(23L, reliable.receivedElapsedMillis)
        assertEquals(AncsEventTime.Reliability.CLOCK_SKEW, AncsEventTime.from("20240229T200501", at, 23, zone).reliability)
        for (dst in listOf("20240331T023000","20241027T023000")) {
            assertEquals(AncsEventTime.Reliability.AMBIGUOUS, AncsEventTime.from(dst,at,23, ZoneId.of("Europe/Berlin")).reliability)
        }
    }
}
