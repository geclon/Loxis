package com.gw7.netbridge.map

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.SystemClock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.SAXParserFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal sealed interface RecipientHandle {
    data class Phone(val number: String) : RecipientHandle
    data class Email(val address: String) : RecipientHandle
}

private val bidiMarks = Regex("[\u061C\u200E\u200F\u202A-\u202E\u2066-\u2069\uFEFF]")
private val phoneSeparators = Regex("[\\p{Z}\\p{Pd} \\t().\\[\\]{}]")
private val phoneWithCountryCode = Regex("[1-9][0-9]{6,14}")
private val ukrainianLocal = Regex("0[3-9][0-9]{8}")
private val ukrainianInternational = Regex("380[3-9][0-9]{8}")
private val comparablePhone = Regex("\\+?[0-9]{9,17}")
private val emailAddress = Regex("[A-Za-z0-9.!#%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")

private fun unwrapAddress(raw: String, scheme: String): String {
    val cleaned = raw.replace(bidiMarks, "").trim()
    val address = if (cleaned.endsWith('>') && '<' in cleaned) {
        cleaned.substringAfterLast('<').dropLast(1).trim()
    } else {
        cleaned
    }
    return if (address.startsWith(scheme, ignoreCase = true)) address.drop(scheme.length).trim() else address
}

private fun compactPhone(raw: String) = unwrapAddress(raw, "tel:").replace(phoneSeparators, "")

internal fun normalizeE164(raw: String): String? {
    val number = compactPhone(raw)
    return when {
        number.startsWith('+') && phoneWithCountryCode.matches(number.drop(1)) -> number
        number.startsWith("00") && phoneWithCountryCode.matches(number.drop(2)) -> "+${number.drop(2)}"
        ukrainianLocal.matches(number) -> "+380${number.drop(1)}"
        ukrainianInternational.matches(number) -> "+$number"
        else -> null
    }
}

internal fun validEmail(raw: String): RecipientHandle.Email? =
    unwrapAddress(raw, "mailto:").takeIf(emailAddress::matches)?.let { RecipientHandle.Email(it) }

private fun validPhone(raw: String): RecipientHandle.Phone? =
    normalizeE164(raw)?.let { RecipientHandle.Phone(it) }

internal object MapMasClient {
    internal val target = UUID.fromString("BB582B40-420C-11DB-B0DE-0800200C9A66")
    private val pushParams = byteArrayOf(0x14, 1, 1, 0x0B, 1, 0, 0x0D, 1, 1)
    private val listingParams = byteArrayOf(0x01, 2, 0x00, 0x0A)
    private val messageParams = byteArrayOf(0x0A, 1, 0x00, 0x14, 1, 0x01)
    private val replyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repliesByActionId = ConcurrentHashMap<String, Deferred<Result<Unit>>>()

    private fun RecipientHandle?.validated(): RecipientHandle? = when (this) {
        is RecipientHandle.Email -> validEmail(address)
        is RecipientHandle.Phone -> validPhone(number)
        null -> null
    }

    fun buildBMessage(recipient: RecipientHandle, replyText: String): ByteArray {
        val property = when (val handle = requireNotNull(recipient.validated()) { "Invalid MAP recipient" }) {
            is RecipientHandle.Phone -> "TEL:${handle.number}"
            is RecipientHandle.Email -> "EMAIL:${handle.address}"
        }
        val reply = replyText.replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n")
        val message = "BEGIN:MSG\r\n$reply\r\nEND:MSG\r\n"
        val prefix = listOf(
            "BEGIN:BMSG", "VERSION:1.0", "STATUS:READ", "TYPE:SMS_GSM", "FOLDER:telecom/msg/outbox",
            "BEGIN:VCARD", "VERSION:2.1", "N:", "END:VCARD",
            "BEGIN:BENV", "BEGIN:VCARD", "VERSION:2.1", "N:", property, "END:VCARD",
            "BEGIN:BBODY", "CHARSET:UTF-8", "LENGTH:${message.encodeToByteArray().size}"
        ).joinToString("\r\n", postfix = "\r\n")
        return (prefix + message + "END:BBODY\r\nEND:BENV\r\nEND:BMSG\r\n").encodeToByteArray()
    }

    suspend fun pushMessage(
        context: Context,
        recipient: RecipientHandle? = null,
        replyText: String,
        deviceMacOverride: String? = null,
        preferredDevice: BluetoothDevice? = null,
        senderName: String? = null,
        messageSnippet: String? = null,
        actionId: String = UUID.randomUUID().toString(),
        onCompleted: (Result<Unit>) -> Unit = {}
    ): Result<Unit> = oncePerReply(actionId) {
        val deadline = SystemClock.elapsedRealtime() + REPLY_TIMEOUT_MS
        runCatching {
            if (senderName.isNullOrBlank() && messageSnippet.isNullOrBlank()) {
                requireNotNull(recipient.validated()) { "Invalid MAP recipient" }
            }
            ClassicIphoneLocator.withObex(
                context, ClassicIphoneLocator.MAP_MSE, target, deadline, preferredDevice, deviceMacOverride
            ) { client ->
                pushInSession(client, recipient, replyText, senderName, messageSnippet)
            }
        }.also(onCompleted)
    }

    internal suspend fun oncePerReply(actionId: String, push: suspend () -> Result<Unit>): Result<Unit> {
        val candidate = replyScope.async(start = CoroutineStart.LAZY) { push() }
        val existing = repliesByActionId.putIfAbsent(actionId, candidate)
        if (existing != null) {
            candidate.cancel()
            return existing.await()
        }
        candidate.invokeOnCompletion {
            // A late redelivery must reuse even a failed or ambiguous PUT outcome.
            replyScope.launch {
                delay(REPLY_DEDUP_MS)
                repliesByActionId.remove(actionId, candidate)
            }
        }
        candidate.start()
        return candidate.await()
    }

    internal fun pushInSession(
        client: ObexClient,
        recipient: RecipientHandle?,
        replyText: String,
        senderName: String?,
        messageSnippet: String?
    ) {
        val cached = recipient.validated()
        val resolved = try {
            resolveFromInbox(client, senderName, messageSnippet)
        } catch (e: ObexResponseException) {
            cached ?: throw e
        } catch (e: SAXException) {
            cached ?: throw e
        }
        val handle = requireNotNull(resolved.validated() ?: cached) { "Invalid MAP recipient" }
        client.openMessageFolder()
        client.setPath("outbox")
        client.put("x-bt/message", "", pushParams, buildBMessage(handle, replyText))
    }

    private fun ObexClient.openMessageFolder() {
        setPath(null)
        setPath("telecom")
        setPath("msg")
    }

    private fun resolveFromInbox(client: ObexClient, senderName: String?, messageSnippet: String?): RecipientHandle? {
        val sender = PbapContactStore.normalizeName(senderName.orEmpty())
        val snippet = PbapContactStore.normalizeName(messageSnippet.orEmpty())
        if (sender.isEmpty() && snippet.isEmpty()) return null
        client.openMessageFolder()
        val listing = client.get("x-bt/MAP-msg-listing", "inbox", listingParams)
        val message = matchingMessage(listing, sender, snippet) ?: return null
        val address = message.address.orEmpty()
        val handle = validEmail(address) ?: validPhone(address)
        if (handle != null) return handle
        val messageId = message.handle?.takeIf(String::isNotBlank) ?: return null
        client.setPath("inbox")
        return originator(client.get("x-bt/message", messageId, messageParams).decodeToString())
    }

    private data class InboxMessage(val handle: String?, val address: String?, val datetime: String, val matchCount: Int)

    private fun addressMatches(sender: String, address: String): Boolean {
        val senderEmail = validEmail(sender)
        if (senderEmail != null) return senderEmail.address.equals(validEmail(address)?.address, ignoreCase = true)
        val senderPhone = compactPhone(sender)
        val listedPhone = compactPhone(address)
        return comparablePhone.matches(senderPhone) && comparablePhone.matches(listedPhone) &&
            senderPhone.takeLast(9) == listedPhone.takeLast(9)
    }

    private fun matchingMessage(listing: ByteArray, sender: String, snippet: String): InboxMessage? {
        var newest: InboxMessage? = null
        val parser = SAXParserFactory.newInstance().newSAXParser()
        parser.parse(listing.inputStream(), object : DefaultHandler() {
            private var inListing = false

            override fun resolveEntity(publicId: String?, systemId: String?) = InputSource("".reader())

            override fun startElement(uri: String?, localName: String?, name: String, attrs: Attributes) {
                if (name == "MAP-msg-listing") inListing = true
                if (!inListing || name != "msg") return
                val rawName = attrs.getValue("sender_name").orEmpty()
                val nameKey = PbapContactStore.normalizeName(rawName)
                val address = attrs.getValue("sender_addressing")
                val senderMatches = sender.isNotEmpty() && (
                    nameKey == sender || (sender.length >= 3 && nameKey.contains(sender)) ||
                        addressMatches(sender, address.orEmpty())
                    )
                val subject = PbapContactStore.normalizeName(attrs.getValue("subject").orEmpty())
                val subjectMatches = subject.isNotEmpty() && snippet.isNotEmpty() && (
                    subject.contains(snippet) || snippet.contains(subject) ||
                        (snippet.length >= 10 && subject.contains(snippet.take(10)))
                    )
                if (!senderMatches && !subjectMatches) return
                if (!senderMatches && sender.isNotEmpty() && rawName.isNotBlank() &&
                    minOf(subject.length, snippet.length) < 6
                ) return
                val datetime = attrs.getValue("datetime").orEmpty()
                val matchCount = if (senderMatches && subjectMatches) 2 else 1
                val previous = newest
                if (previous == null || matchCount > previous.matchCount ||
                    (matchCount == previous.matchCount && datetime > previous.datetime)
                ) {
                    newest = InboxMessage(attrs.getValue("handle"), address, datetime, matchCount)
                }
            }

            override fun endElement(uri: String?, localName: String?, name: String) {
                if (name == "MAP-msg-listing") inListing = false
            }
        })
        return newest
    }

    private fun originator(bMessage: String): RecipientHandle? {
        val lines = bMessage.replace(Regex("\\r?\\n[ \\t]"), "").lineSequence().map(String::trim)
            .takeWhile { !it.equals("BEGIN:BENV", ignoreCase = true) }
            .dropWhile { !it.equals("BEGIN:VCARD", ignoreCase = true) }.drop(1)
            .takeWhile { !it.equals("END:VCARD", ignoreCase = true) }
        var phone: RecipientHandle.Phone? = null
        for (line in lines) {
            val value = line.substringAfter(':', "")
            when (line.substringBefore(':').substringBefore(';').substringAfterLast('.').uppercase()) {
                "EMAIL" -> validEmail(value)?.let { return it }
                "TEL" -> if (phone == null) phone = validPhone(value)
            }
        }
        return phone
    }

    private const val REPLY_TIMEOUT_MS = 15_000L
    private const val REPLY_DEDUP_MS = 5 * 60_000L
}
