package com.gw7.netbridge.map

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class PbapVcardParserTest {
    @Test
    fun decodesV21QuotedPrintableAndPrefersMobilePhoneOverEmail() {
        val card = listOf(
            "BEGIN:VCARD", "VERSION:2.1", "FN;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:=D0=9E=D0=BB=",
            "=D0=B5=D0=BD=D0=B0", "EMAIL;INTERNET:olena@example.com", "TEL;HOME:+1 202 555 0102",
            "item1.TEL;CELL;VOICE:\u202A+1 202 555-0103\u202C", "END:VCARD"
        ).joinToString("\r\n")
        assertEquals(mapOf("олена" to RecipientHandle.Phone("+12025550103")), PbapClient.parseVcards(card))
        assertEquals(
            mapOf("олена" to RecipientHandle.Email("olena@example.com")),
            PbapClient.parseVcards(card.lineSequence().filterNot { it.contains("TEL") }.joinToString("\r\n"))
        )
    }

    @Test
    fun unfoldsV30AndResolvesNameVariantsAndNicknames() {
        val card = "BEGIN:VCARD\r\nVERSION:3.0\r\nN:Lovelace;Ada;;;\r\nFN:Ada Love\r\n\tlace\r\n" +
            "NICKNAME:Enchantress,Count\n ess\nitem1.EMAIL;TYPE=INTERNET:ada@example.org\nEND:VCARD\n"
        val handle = RecipientHandle.Email("ada@example.org")
        assertEquals(
            mapOf("ada lovelace" to handle, "lovelace ada" to handle, "enchantress" to handle, "countess" to handle),
            PbapClient.parseVcards(card)
        )
    }

    @Test
    fun normalizesDirectRecipientHandles() {
        assertEquals(
            RecipientHandle.Phone("+12025550103"),
            PbapContactStore.resolveDirectHandle("\u202A+1\u00A0202 555-0103\u202C", "US")
        )
        assertEquals(
            RecipientHandle.Phone("+12025550103"),
            PbapContactStore.resolveDirectHandle("(202) 555-0103", "US")
        )
        assertNull(PbapContactStore.resolveDirectHandle("+123456", "US"))
        assertNull(PbapContactStore.resolveDirectHandle("025550103", "US"))
        assertEquals(
            RecipientHandle.Email("name+tag@example.com"),
            PbapContactStore.resolveDirectHandle("\u2066Name <mailto:name+tag@example.com>\u2069", "US")
        )
        assertNull(PbapContactStore.resolveDirectHandle("123456", "US"))
        assertNull(PbapContactStore.resolveDirectHandle("Ada Lovelace", "US"))
    }

    @Test
    fun fallsBackToCleanedLocalNumberInPbapVcardsForUnknownRegion() {
        val card = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:Local Friend\r\nTEL;TYPE=CELL:(050) 123-4567\r\nEND:VCARD\r\n"
        assertEquals(
            mapOf("local friend" to RecipientHandle.Phone("0501234567")),
            PbapClient.parseVcards(card, countryIso = "ZZ")
        )
    }

    @Test
    fun savesAndReloadsContactsForTheSyncedPhone() {
        val context = RuntimeEnvironment.getApplication()
        val phone = "00:11:22:33:44:55"
        val recipient = RecipientHandle.Phone("+12025550103")
        val file = File(context.filesDir, "pbap_contacts_cache.json")
        try {
            val first = PbapContactStore(context)
            assertTrue(first.needsSync(phone))
            first.replace(phone, mapOf("олена" to recipient))
            assertTrue(file.isFile)
            val reopened = PbapContactStore(context)
            assertEquals(recipient, reopened.resolveRecipient(" \u200EОЛЕНА ", phone))
            assertFalse(reopened.needsSync(phone))
            assertNull(reopened.resolveRecipient("Олена", "11:22:33:44:55:66"))
        } finally {
            file.delete()
        }
    }
}
