package com.gw7.netbridge.map

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class MapBMessageAndObexTest {
    // Synthetic zero-filled subscriber number for Ukrainian local and international formats.
    @Test
    fun concurrentContactPullsShareOneOperationPerBondedAddress() = runBlocking {
        withTimeout(5_000) {
            val pulls = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val contacts = mapOf("mama" to RecipientHandle.Phone("+380300000000"))
            val first = async {
                PbapClient.coalescePull("AA:BB:CC:DD:EE:FF") {
                    pulls.incrementAndGet()
                    started.complete(Unit)
                    release.await()
                    contacts
                }
            }
            started.await()
            val duplicate = async(start = CoroutineStart.UNDISPATCHED) {
                PbapClient.coalescePull("aa:bb:cc:dd:ee:ff") {
                    error("A second phonebook pull was started")
                }
            }
            val otherPeer = PbapClient.coalescePull("AA:BB:CC:DD:EE:01") { emptyMap() }
            assertTrue(otherPeer.isEmpty())
            release.complete(Unit)
            assertEquals(contacts, first.await())
            assertEquals(contacts, duplicate.await())
            assertEquals(1, pulls.get())
        }
    }

    @Test
    fun duplicateReplyActionSharesAnAmbiguousPutButAnotherActionCanSendTheSameText() = runBlocking {
        withTimeout(5_000) {
            val actionId = UUID.randomUUID().toString()
            val pushes = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val failure = IOException("PUT result unknown")
            val first = async {
                MapMasClient.oncePerReply(actionId) {
                    pushes.incrementAndGet()
                    started.complete(Unit)
                    release.await()
                    Result.failure(failure)
                }
            }
            started.await()
            val duplicate = async(start = CoroutineStart.UNDISPATCHED) {
                MapMasClient.oncePerReply(actionId) { error("Duplicate PUT was started") }
            }
            release.complete(Unit)
            assertEquals(failure, first.await().exceptionOrNull())
            assertEquals(failure, duplicate.await().exceptionOrNull())
            assertEquals(failure, MapMasClient.oncePerReply(actionId) { error("Ambiguous PUT was retried") }.exceptionOrNull())
            val next = MapMasClient.oncePerReply(UUID.randomUUID().toString()) {
                pushes.incrementAndGet()
                Result.success(Unit)
            }
            assertTrue(next.isSuccess)
            assertEquals(2, pushes.get())

            val prePutActionId = UUID.randomUUID().toString()
            val prePutAttempts = AtomicInteger()
            val prePutFailure = IOException("RFCOMM connect failed before PUT")
            val firstAttempt = MapMasClient.oncePerReplyTracked(prePutActionId) { _ ->
                prePutAttempts.incrementAndGet()
                Result.failure(prePutFailure)
            }
            assertEquals(prePutFailure, firstAttempt.exceptionOrNull())
            val retryAttempt = MapMasClient.oncePerReplyTracked(prePutActionId) { markPut ->
                markPut()
                prePutAttempts.incrementAndGet()
                Result.success(Unit)
            }
            assertTrue(retryAttempt.isSuccess)
            assertEquals(2, prePutAttempts.get())
        }
    }

    @Test
    fun normalizesInternationalAndLocalNumbersAndRejectsInvalidRecipientsBeforePut() {
        assertEquals("+380300000000", normalizeE164("030 000-00-00", countryIso = "UA"))
        assertEquals("+380300000000", normalizeE164("\u200E380 [30] 000.00.00", countryIso = "UA"))
        assertEquals("+12025550123", normalizeE164("+1 (202) 555–0123", countryIso = "UA"))
        assertEquals("+12025550123", normalizeE164("\u2066TeL: 00 1 (202) 555–0123\u2069", countryIso = "UA"))
        assertEquals("+12025550123", normalizeE164("(202) 555-0123", countryIso = "US"))
        assertEquals("+12025550123", normalizeE164("12025550123", countryIso = "US"))
        assertEquals("+12025550123", normalizeE164("011 1 202 555 0123", countryIso = "US"))
        assertEquals("+4915123456789", normalizeE164("0151 23456789", countryIso = "DE"))
        assertEquals("+48501234567", normalizeE164("501 234 567", countryIso = "PL"))
        assertEquals("+447911123456", normalizeE164("07911 123456", countryIso = "GB"))
        assertEquals("+971501234567", normalizeE164("050 123 4567", countryIso = "AE"))
        assertEquals("+380300000000", normalizeE164("380300000000", countryIso = "US"))
        assertEquals("0501234567", normalizePbapPhone("050 123 4567", countryIso = "ZZ"))
        assertNull(normalizeE164("300000000", countryIso = "UA"))
        assertNull(normalizeE164("12025550123", countryIso = "UA"))
        assertNull(normalizeE164("0201234567", countryIso = "UA"))
        assertNull(normalizeE164("380201234567", countryIso = "UA"))
        assertNull(normalizeE164("+123456", countryIso = "US"))
        assertNull(normalizeE164("+0123456789", countryIso = "US"))
        assertNull(normalizeE164("+1234567890123456", countryIso = "US"))
        val invalid = RecipientHandle.Phone("MAMA")
        assertThrows(IllegalArgumentException::class.java) { MapMasClient.buildBMessage(invalid, "Hi") }
        assertThrows(IllegalArgumentException::class.java) {
            MapMasClient.buildBMessage(RecipientHandle.Email("name@localhost"), "Hi")
        }
        val output = ByteArrayOutputStream()
        val client = ObexClient(ByteArrayInputStream(connectResponse()), output)
        client.connect(ByteArray(16))
        val before = output.size()
        assertThrows(IllegalArgumentException::class.java) {
            MapMasClient.pushInSession(client, invalid, "Hi", null, null)
        }
        assertEquals(before, output.size())
    }

    @Test
    fun resolvesNewestMatchingInboxOriginatorVcardInPreferenceToCachedPhone() {
        val listing = """
            <?xml version="1.0"?>
            <MAP-msg-listing version="1.0">
              <msg handle="10" subject="Tea &amp; cake" datetime="20261020T120000" sender_name="MAMA" sender_addressing="+380300000000" type="SMS_GSM" reception_status="complete"/>
              <msg handle="11" subject="Tea &amp; cake" datetime="20261020T130000" sender_name="Mama Example" sender_addressing="MAMA" type="SMS_GSM" reception_status="complete"/>
              <msg handle="12" subject="Work" datetime="20261020T140000" sender_name="Someone else" sender_addressing="other@example.com" type="SMS_GSM" reception_status="complete"/>
              <msg handle="13" subject="Unrelated" datetime="20261020T150000" sender_name="Mama" sender_addressing="+380300000000"/>
            </MAP-msg-listing>
        """.trimIndent()
        val message = """
            BEGIN:BMSG
            BEGIN:VCARD
            TEL:tel:+380300000000
            item1.EMAIL;TYPE=INTERNET:Mama <MAILTO:mama@example.com>
            END:VCARD
            BEGIN:BENV
            BEGIN:VCARD
            EMAIL:watch@example.com
            END:VCARD
        """.trimIndent()
        val output = ByteArrayOutputStream()
        val responses = connectResponse() + paths(3) + responseBody(listing) + paths(1) +
            responseBody(message) + paths(4) + packet(0xA0)
        val client = ObexClient(ByteArrayInputStream(responses), output)
        client.connect(ByteArray(16))
        MapMasClient.pushInSession(
            client, RecipientHandle.Phone("030 000-00-00"), "Hi", "mama", "tea & cake after dinner tomorrow?",
            countryIso = "UA"
        )

        val wire = DataInputStream(ByteArrayInputStream(output.toByteArray()))
        fun read(opcode: Int): ByteArray {
            assertEquals(opcode, wire.readUnsignedByte())
            return ByteArray(wire.readUnsignedShort() - 3).also(wire::readFully)
        }
        read(0x80)
        for (folder in listOf("", "telecom", "msg")) assertArrayEquals(path(folder), read(0x85))
        assertArrayEquals(
            getHeaders("x-bt/MAP-msg-listing", "inbox", bytes(0x01, 2, 0, 10)), read(0x83)
        )
        assertArrayEquals(path("inbox"), read(0x85))
        assertArrayEquals(
            getHeaders("x-bt/message", "11", bytes(0x0A, 1, 0, 0x14, 1, 1)), read(0x83)
        )
        for (folder in listOf("", "telecom", "msg", "outbox")) assertArrayEquals(path(folder), read(0x85))
        val payload = read(0x82).decodeToString()
        assertTrue(payload.contains("\r\nTEL:+380300000000\r\n"))
        assertFalse(payload.contains("EMAIL:"))
        assertEquals(0, wire.available())
    }

    @Test
    fun usesInboxSenderAddressWithoutLookingUpVcardOrRequiringCachedRecipient() {
        val listing = """
            <MAP-msg-listing version="1.0">
              <msg handle="11" subject="New message: Tea &amp; cake" sender_name="Mama" sender_addressing="Mama &lt;MAILTO:mama@example.com&gt;"/>
            </MAP-msg-listing>
        """.trimIndent()
        val output = ByteArrayOutputStream()
        val responses = connectResponse() + paths(3) + responseBody(listing) + paths(4) + packet(0xA0)
        val client = ObexClient(ByteArrayInputStream(responses), output)
        client.connect(ByteArray(16))
        MapMasClient.pushInSession(client, null, "Hi", "Mama", null)
        val wire = output.toByteArray().decodeToString()
        assertTrue(wire.contains("\r\nEMAIL:mama@example.com\r\n"))
        assertFalse(wire.contains("TEL:"))
    }

    @Test
    fun sendsToExplicitEmailWithoutConsultingInbox() {
        val output = ByteArrayOutputStream()
        val responses = connectResponse() + paths(4) + packet(0xA0)
        val client = ObexClient(ByteArrayInputStream(responses), output)
        client.connect(ByteArray(16))
        MapMasClient.pushInSession(
            client, RecipientHandle.Email("test@example.invalid"), "Hello", "abtest@example.invalid", "Same subject"
        )
        val wire = output.toByteArray().decodeToString()
        assertTrue(wire.contains("\r\nEMAIL:abtest@example.invalid\r\n"))
        assertTrue(wire.contains("\r\nHello\r\n"))
        assertFalse(wire.contains("x-bt/MAP-msg-listing"))
    }

    @Test
    fun ignoresNewerSubjectMatchWhenSenderDiffers() {
        val listing = """
            <MAP-msg-listing version="1.0">
              <msg handle="11" datetime="20261020T120000" sender_name="Mama" sender_addressing="abtest@example.invalid"/>
              <msg handle="12" datetime="20261020T130000" sender_name="Mamamia" subject="Same subject" sender_addressing="test@example.invalid"/>
            </MAP-msg-listing>
        """.trimIndent()
        val output = ByteArrayOutputStream()
        val responses = connectResponse() + paths(3) + responseBody(listing) + paths(4) + packet(0xA0)
        val client = ObexClient(ByteArrayInputStream(responses), output)
        client.connect(ByteArray(16))
        MapMasClient.pushInSession(client, null, "Hello", "Mama", "Same subject")
        assertTrue(output.toByteArray().decodeToString().contains("\r\nEMAIL:abtest@example.invalid\r\n"))
    }

    @Test
    fun rejectsEqualMatchesWithTheSameNameAndDifferentAddresses() {
        val listing = """
            <MAP-msg-listing version="1.0">
              <msg handle="11" datetime="20261020T120000" sender_name="Mama" sender_addressing="abtest@example.invalid"/>
              <msg handle="12" datetime="20261020T130000" sender_name="Mama" sender_addressing="test@example.invalid"/>
            </MAP-msg-listing>
        """.trimIndent()
        val responses = connectResponse() + paths(3) + responseBody(listing)
        val client = ObexClient(ByteArrayInputStream(responses), ByteArrayOutputStream())
        client.connect(ByteArray(16))
        val failure = runCatching {
            MapMasClient.pushInSession(client, RecipientHandle.Email("abtest@example.invalid"), "Hello", "Mama", null)
        }.exceptionOrNull()
        assertEquals("Ambiguous MAP sender", failure?.message)
    }

    @Test
    fun matchesPhoneAddressByLastNineDigitsAndSkipsShortSubjectFromAnotherSender() {
        val listing = """
            <MAP-msg-listing version="1.0">
              <msg handle="11" datetime="20261020T120000" sender_name="Mama" sender_addressing="tel:+380300000000"/>
              <msg handle="12" datetime="20261020T130000" subject="Ok" sender_name="Work" sender_addressing="work@example.com"/>
            </MAP-msg-listing>
        """.trimIndent()
        val output = ByteArrayOutputStream()
        val responses = connectResponse() + paths(3) + responseBody(listing) + paths(4) + packet(0xA0)
        val client = ObexClient(ByteArrayInputStream(responses), output)
        client.connect(ByteArray(16))
        MapMasClient.pushInSession(client, null, "Hi", "300000000", "Ok")
        assertTrue(output.toByteArray().decodeToString().contains("\r\nTEL:+380300000000\r\n"))
    }

    @Test
    fun retriesRfcommWithBackoffAndCapsEachAttemptAtTheRemainingDeadline() {
        var now = 0L
        val sleeps = mutableListOf<Long>()
        val deadlines = mutableListOf<Long>()
        val connected = ClassicIphoneLocator.retryRfcomm(15_000L, { now }, { delay ->
            sleeps += delay
            now += delay
        }) { deadline ->
            deadlines += deadline
            if (deadlines.size <= 2) {
                now = deadline
                throw IOException("Connection rejected")
            }
            "connected"
        }
        assertEquals("connected", connected)
        assertEquals(listOf(750L, 1_400L), sleeps)
        assertEquals(listOf(5_000L, 10_750L, 15_000L), deadlines)
    }

    @Test
    fun skipsRfcommRetryWhenTheDeadlineCannotAccommodateBackoff() {
        var now = 0L
        val rejected = IOException("Connection rejected")
        val failure = assertThrows(IOException::class.java) {
            ClassicIphoneLocator.retryRfcomm(5_600L, { now }, { error("Backoff should not start") }) { deadline ->
                now = deadline
                throw rejected
            }
        }
        assertEquals(rejected, failure)
    }

    @Test
    fun stopsAfterTruncatedListingResponseWithCachedRecipient() {
        val responses = connectResponse() + paths(3) + bytes(0xA0, 0, 4)
        val output = ByteArrayOutputStream()
        val client = ObexClient(ByteArrayInputStream(responses), output)
        client.connect(ByteArray(16))
        assertThrows(EOFException::class.java) {
            MapMasClient.pushInSession(client, RecipientHandle.Phone("+380300000000"), "Hi", "mama", null)
        }
        val requests = DataInputStream(ByteArrayInputStream(output.toByteArray()))
        for (opcode in listOf(0x80, 0x85, 0x85, 0x85, 0x83)) {
            assertEquals(opcode, requests.readUnsignedByte())
            requests.skipBytes(requests.readUnsignedShort() - 3)
        }
        assertEquals(0, requests.available())
    }

    @Test
    fun usesValidCachedRecipientWhenListingFails() {
        val output = ByteArrayOutputStream()
        val responses = connectResponse() + paths(3) + packet(0xC4) + paths(4) + packet(0xA0)
        val client = ObexClient(ByteArrayInputStream(responses), output)
        client.connect(ByteArray(16))
        MapMasClient.pushInSession(
            client, RecipientHandle.Phone("030 000-00-00"), "Hi", "mama", null, countryIso = "UA"
        )
        assertTrue(output.toByteArray().decodeToString().contains("\r\nTEL:+380300000000\r\n"))
    }

    @Test
    fun prefersOriginatorOrCachedE164OverLocalInboxFallbackWhenLocaleDiffers() {
        val listing = """
            <?xml version="1.0"?>
            <MAP-msg-listing version="1.0">
              <msg handle="11" datetime="20261020T130000" sender_name="Mama" sender_addressing="0300000000"/>
            </MAP-msg-listing>
        """.trimIndent()
        val messageWithEmail = """
            BEGIN:BMSG
            BEGIN:VCARD
            TEL:0300000000
            EMAIL:mama@icloud.com
            END:VCARD
            BEGIN:BENV
        """.trimIndent()
        val emailOut = ByteArrayOutputStream()
        val emailClient = ObexClient(
            ByteArrayInputStream(
                connectResponse() + paths(3) + responseBody(listing) + paths(1) +
                    responseBody(messageWithEmail) + paths(4) + packet(0xA0)
            ),
            emailOut
        )
        emailClient.connect(ByteArray(16))
        MapMasClient.pushInSession(
            emailClient, RecipientHandle.Phone("+380300000000"), "Hi", "mama", null, countryIso = "US"
        )
        assertTrue(emailOut.toByteArray().decodeToString().contains("\r\nEMAIL:mama@icloud.com\r\n"))

        val messageWithoutStrict = """
            BEGIN:BMSG
            BEGIN:VCARD
            TEL:0300000000
            END:VCARD
            BEGIN:BENV
        """.trimIndent()
        val cachedOut = ByteArrayOutputStream()
        val cachedClient = ObexClient(
            ByteArrayInputStream(
                connectResponse() + paths(3) + responseBody(listing) + paths(1) +
                    responseBody(messageWithoutStrict) + paths(4) + packet(0xA0)
            ),
            cachedOut
        )
        cachedClient.connect(ByteArray(16))
        MapMasClient.pushInSession(
            cachedClient, RecipientHandle.Phone("+380300000000"), "Hi", "mama", null, countryIso = "US"
        )
        assertTrue(cachedOut.toByteArray().decodeToString().contains("\r\nTEL:+380300000000\r\n"))
    }

    @Test
    fun encodesExactCrlfAndUtf8LengthForPhoneAndEmail() {
        val text = "Привіт 👋"
        val block = "BEGIN:MSG\r\n$text\r\nЗвідси\r\nз годинника\r\n!\r\nEND:MSG\r\n"
        val expected = listOf(
            "BEGIN:BMSG", "VERSION:1.0", "STATUS:READ", "TYPE:SMS_GSM", "FOLDER:telecom/msg/outbox",
            "BEGIN:VCARD", "VERSION:2.1", "N:", "END:VCARD", "BEGIN:BENV",
            "BEGIN:VCARD", "VERSION:2.1", "N:", "TEL:+380300000000", "END:VCARD",
            "BEGIN:BBODY", "CHARSET:UTF-8", "LENGTH:${block.encodeToByteArray().size}"
        ).joinToString("\r\n", postfix = "\r\n") + block + "END:BBODY\r\nEND:BENV\r\nEND:BMSG\r\n"
        val raw = "$text\rЗвідси\nз годинника\r\n!"
        val phone = MapMasClient.buildBMessage(RecipientHandle.Phone("+380300000000"), raw)
        assertArrayEquals(expected.encodeToByteArray(), phone)
        assertFalse(phone.decodeToString().contains("EMAIL:"))
        val email = MapMasClient.buildBMessage(RecipientHandle.Email("user@example.com"), raw)
        assertArrayEquals(expected.replace("TEL:+380300000000", "EMAIL:user@example.com").encodeToByteArray(), email)
        assertFalse(email.decodeToString().contains("TEL:"))
        assertTrue(block.encodeToByteArray().size > block.length)
    }

    @Test
    fun framesSessionAndChunksPutAndGetAcrossPartialReads() {
        val target = ByteArray(16) { it.toByte() }
        val connectionId = bytes(0xCB, 1, 2, 3, 4)
        val replies = packet(0xA0, bytes(0x10, 0, 0, 255) + header(0x4A, target) + connectionId) +
            packet(0xA0) + packet(0xA0) +
            packet(0x90) + packet(0x90) + packet(0xA0) +
            packet(0x90, header(0x48, bytes(11, 12))) +
            packet(0xA0, header(0x49, bytes(13, 14))) + packet(0xA0)
        val input = object : ByteArrayInputStream(replies) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 1))
        }
        val requests = ByteArrayOutputStream()
        val client = ObexClient(input, requests)
        val params = bytes(0x14, 1, 1, 0x0B, 1, 0, 0x0D, 1, 1)
        val data = ByteArray(600) { it.toByte() }
        client.connect(target)
        client.setPath(null)
        client.setPath("telecom")
        client.put("x-bt/message\u0000", "", params, data)
        assertArrayEquals(bytes(11, 12, 13, 14), client.get("x-bt/phonebook", "telecom/pb.vcf", bytes(7, 1, 1)))
        client.disconnect()
        assertEquals(0, input.available())

        val wire = DataInputStream(ByteArrayInputStream(requests.toByteArray()))
        fun read(opcode: Int): ByteArray {
            assertEquals(opcode, wire.readUnsignedByte())
            return ByteArray(wire.readUnsignedShort() - 3).also { wire.readFully(it) }
        }
        assertArrayEquals(bytes(0x10, 0, 0x40, 0) + header(0x46, target), read(0x80))
        assertArrayEquals(bytes(2, 0) + connectionId + bytes(1, 0, 3), read(0x85))
        assertArrayEquals(bytes(2, 0) + connectionId + name("telecom"), read(0x85))
        val putHeaders = connectionId + header(0x42, "x-bt/message\u0000".encodeToByteArray()) +
            bytes(1, 0, 3) + header(0x4C, params)
        val firstCapacity = 255 - 6 - putHeaders.size
        val secondEnd = firstCapacity + 255 - 6 - connectionId.size
        assertArrayEquals(putHeaders + header(0x48, data.copyOfRange(0, firstCapacity)), read(0x02))
        assertArrayEquals(connectionId + header(0x48, data.copyOfRange(firstCapacity, secondEnd)), read(0x02))
        assertArrayEquals(connectionId + header(0x49, data.copyOfRange(secondEnd, data.size)), read(0x82))
        assertArrayEquals(
            connectionId + header(0x42, "x-bt/phonebook\u0000".encodeToByteArray()) +
                name("telecom/pb.vcf") + header(0x4C, bytes(7, 1, 1)), read(0x83)
        )
        assertArrayEquals(connectionId, read(0x83))
        assertArrayEquals(connectionId, read(0x81))
        assertEquals(0, wire.available())
    }

    @Test
    fun rejectsATruncatedResponse() {
        val client = ObexClient(ByteArrayInputStream(bytes(0xA0, 0, 7, 0x10)), ByteArrayOutputStream())
        assertThrows(EOFException::class.java) { client.connect(ByteArray(16)) }
    }

    private fun name(text: String) = header(0x01, "$text\u0000".toByteArray(Charsets.UTF_16BE))
    private fun path(folder: String) = bytes(2, 0) + if (folder.isEmpty()) bytes(1, 0, 3) else name(folder)
    private fun connectResponse() = packet(0xA0, bytes(0x10, 0, 0x40, 0))
    private fun paths(count: Int) = ByteArrayOutputStream().apply {
        repeat(count) { write(packet(0xA0)) }
    }.toByteArray()
    private fun responseBody(body: String) = packet(0xA0, header(0x49, body.encodeToByteArray()))
    private fun getHeaders(type: String, name: String, params: ByteArray) =
        header(0x42, "$type\u0000".encodeToByteArray()) + name(name) + header(0x4C, params)
    private fun packet(opcode: Int, body: ByteArray = byteArrayOf()) = header(opcode, body)
    private fun header(id: Int, data: ByteArray): ByteArray {
        val size = data.size + 3
        return bytes(id, size ushr 8, size and 0xFF) + data
    }
    private fun bytes(vararg data: Int) = ByteArray(data.size) { data[it].toByte() }
}
