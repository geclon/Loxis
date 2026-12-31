package com.gw7.netbridge.map

import com.gw7.netbridge.map.PbapClient.CallKind
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PbapCallHistoryTest {
    @Test fun retriesFromTelecomWithVCard21WhenTheCombinedBookNeedsIt() {
        val requests = mutableListOf<String>()
        val entries = PbapClient.readCallHistory(
            get = { path, parameters ->
                val format = parameters[2]
                requests += "$path:$format"
                assertArrayEquals(
                    byteArrayOf(7, 1, format, 4, 2, 0, 50, 6, 8, 0, 0, 0, 0, 0x10, 0, 0, 0x87.toByte()),
                    parameters
                )
                when {
                    path.startsWith("telecom/") -> throw ObexResponseException("GET", 0xC4)
                    format.toInt() == 1 -> throw ObexResponseException("GET", 0xC6)
                    else -> card("20261127T100000Z", ";MISSED")
                }
            },
            enterTelecom = { requests += "SETPATH telecom" },
            returnToRoot = { error("Unexpected path reset") }
        )
        assertEquals(listOf("telecom/cch.vcf:1", "SETPATH telecom", "cch.vcf:1", "cch.vcf:0"), requests)
        assertEquals(CallKind.MISSED, entries.single().kind)
    }

    @Test fun fallsBackToDirectionalBooksAndSortsByTimestamp() {
        val requests = mutableListOf<String>()
        val entries = PbapClient.readCallHistory(
            get = { path, _ ->
                requests += path
                when (path) {
                    "telecom/ich.vcf" -> card("20261127T090000Z", "")
                    "telecom/och.vcf" -> card("20261127T110000Z", "")
                    "telecom/mch.vcf" -> card("20261127T100000Z", "")
                    else -> throw ObexResponseException("GET", 0xC4)
                }
            },
            enterTelecom = { requests += "SETPATH telecom" },
            returnToRoot = { requests += "SETPATH root" }
        )
        assertEquals(listOf("telecom/cch.vcf", "SETPATH telecom", "cch.vcf", "SETPATH root",
            "telecom/ich.vcf", "telecom/och.vcf", "telecom/mch.vcf"), requests)
        assertEquals(listOf(CallKind.DIALED, CallKind.MISSED, CallKind.RECEIVED), entries.map { it.kind })
    }

    @Test fun preservesExplicitAccessErrorsAndRejectsUnparseableHistory() {
        val denied = assertThrows(ObexResponseException::class.java) {
            PbapClient.readCallHistory({ _, _ -> throw ObexResponseException("GET", 0xC3) },
                { error("Unexpected fallback") }, { error("Unexpected path reset") })
        }
        assertEquals(0xC3, denied.code)
        val invalid = assertThrows(PbapClient.HistoryException::class.java) {
            PbapClient.readCallHistory({ _, _ -> "invalid".encodeToByteArray() }, {}, {})
        }
        assertEquals(PbapClient.HistoryFailure.INVALID_RESPONSE, invalid.reason)
    }

    @Test fun triesDirectionalBooksWhenCombinedBookSucceedsWithoutUsableCalls() {
        for (combined in listOf(byteArrayOf(), "BEGIN:VCARD\nVERSION:3.0\nEND:VCARD\n".encodeToByteArray())) {
            val requests = mutableListOf<String>()
            val entries = PbapClient.readCallHistory(
                get = { path, _ ->
                    requests += path
                    when (path) {
                        "telecom/cch.vcf" -> combined
                        "telecom/mch.vcf" -> card("20261127T100000Z", "")
                        else -> byteArrayOf()
                    }
                },
                enterTelecom = { error("Unexpected relative path fallback") },
                returnToRoot = { error("Already at the root") }
            )
            assertEquals(listOf("telecom/cch.vcf", "telecom/ich.vcf", "telecom/och.vcf", "telecom/mch.vcf"), requests)
            assertEquals(CallKind.MISSED, entries.single().kind)
        }
    }

    @Test fun reportsEmptyHistoryWhenAllBooksAreEmpty() {
        val entries = PbapClient.readCallHistory(
            get = { _, _ -> byteArrayOf() },
            enterTelecom = { error("Unexpected relative path fallback") },
            returnToRoot = { error("Already at the root") }
        )
        assertEquals(emptyList<PbapClient.CallHistoryEntry>(), entries)
    }

    @Test fun readsAvailableDirectionalBooksWhenAnEarlierBookIsMissing() {
        val entries = PbapClient.readCallHistory(
            get = { path, _ ->
                when (path) {
                    "telecom/cch.vcf", "och.vcf" -> byteArrayOf()
                    "mch.vcf" -> card("20261127T100000Z", "")
                    else -> throw ObexResponseException("GET", 0xC4)
                }
            },
            enterTelecom = {},
            returnToRoot = { error("Already at the root when fallback started") }
        )
        assertEquals(CallKind.MISSED, entries.single().kind)
    }

    private fun card(timestamp: String, type: String) =
        "BEGIN:VCARD\nX-IRMC-CALL-DATETIME$type:$timestamp\nEND:VCARD\n".encodeToByteArray()

    @Test
    fun parsesCombinedHistoryWithExplicitAndBareTypes() {
        val history = """
            BEGIN:VCARD
            VERSION:3.0
            FN:Sample\, One
            TEL;TYPE=CELL:tel:+15550100
            X-IRMC-CALL-DATETIME;TYPE=RECEIVED:20261127T090000Z
            END:VCARD
            BEGIN:VCARD
            VERSION:2.1
            X-IRMC-CALL-DATETIME;DIALED:20261127T120000
            FN;ENCODING=QUOTED-PRINTABLE:Sample=20=
             Two
            TEL:+15550101
            END:VCARD
            BEGIN:VCARD
            X-IRMC-CALL-DATETIME;TYPE="VOICE,MISSED":20261127T100000Z
            END:VCARD
            BEGIN:VCARD
            X-IRMC-CALL-DATETIME;TYPE=MISSED:20260231T120000
            END:VCARD
            BEGIN:VCARD
            X-IRMC-CALL-DATETIME;TYPE=UNKNOWN:20261127T120000
            END:VCARD
        """.trimIndent()
        val entries = PbapClient.parseCallHistory(history, ZoneOffset.ofHours(2))
        assertEquals(listOf(CallKind.RECEIVED, CallKind.DIALED, CallKind.MISSED), entries.map { it.kind })
        assertEquals("Sample, One", entries[0].name)
        assertEquals("+15550100", entries[0].number)
        assertEquals("Sample Two", entries[1].name)
        assertEquals(Instant.parse("2026-11-27T09:00:00Z").toEpochMilli(), entries[0].timestampMs)
        assertEquals(Instant.parse("2026-11-27T10:00:00Z").toEpochMilli(), entries[1].timestampMs)
        assertNull(entries[2].number)
    }

    @Test
    fun fallsBackToStructuredNWhenFnIsMissingAndPrefersFnOtherwise() {
        val history = """
            BEGIN:VCARD
            VERSION:3.0
            N:Shevchenko;Taras;Hryhorovych;;
            TEL:+380501112233
            X-IRMC-CALL-DATETIME;TYPE=RECEIVED:20261127T090000Z
            END:VCARD
            BEGIN:VCARD
            VERSION:2.1
            N;ENCODING=QUOTED-PRINTABLE:=D0=9A=D0=BE=D0=B2=D0=B0=D0=BB=D1=8C;=D0=9E=D0=BB=D0=B5=D0=BD=D0=B0;;;
            FN:Olena Preferred
            TEL:+380501112244
            X-IRMC-CALL-DATETIME;TYPE=DIALED:20261127T100000Z
            END:VCARD
            BEGIN:VCARD
            VERSION:3.0
            N:;;;;
            TEL:+380501112255
            X-IRMC-CALL-DATETIME;TYPE=MISSED:20261127T110000Z
            END:VCARD
        """.trimIndent()
        val entries = PbapClient.parseCallHistory(history, ZoneOffset.UTC)
        assertEquals(3, entries.size)
        assertEquals("Taras Hryhorovych Shevchenko", entries[0].name)
        assertEquals("Olena Preferred", entries[1].name)
        assertNull(entries[2].name)
    }
}
