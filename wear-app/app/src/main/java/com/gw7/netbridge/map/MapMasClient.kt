package com.gw7.netbridge.map

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.SystemClock
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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

internal fun RecipientHandle.isStrictImessageHandle(): Boolean = when (this) {
    is RecipientHandle.Email -> true
    is RecipientHandle.Phone -> number.startsWith('+')
}

private val bidiMarks = Regex("[\u061C\u200E\u200F\u202A-\u202E\u2066-\u2069\uFEFF]")
private val phoneSeparators = Regex("[\\p{Z}\\p{Pd} \\t().\\[\\]{}]")
private val phoneWithCountryCode = Regex("[1-9][0-9]{6,14}")
private val e164Phone = Regex("\\+[1-9][0-9]{6,14}")
private val dialableLocalPhone = Regex("[0-9]{7,15}")
private val asciiCountryIso = Regex("[A-Za-z]{2}")
private val emailAddress = Regex("[A-Za-z0-9.!#%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")

private data class CountryDialRule(
    val callingCode: String,
    val trunkPrefix: String? = null,
    val nationalLengths: IntRange,
    val allowLeadingZeroNational: Boolean = false,
    val nationalPrefixPattern: Regex? = null
)

private val countryDialRules: Map<String, CountryDialRule> = mapOf(
    "US" to CountryDialRule("1", null, 10..10, nationalPrefixPattern = Regex("[2-9].*")),
    "CA" to CountryDialRule("1", null, 10..10, nationalPrefixPattern = Regex("[2-9].*")),
    "UA" to CountryDialRule("380", "0", 9..9, nationalPrefixPattern = Regex("[3-9].*")),
    "GB" to CountryDialRule("44", "0", 9..10),
    "DE" to CountryDialRule("49", "0", 6..12),
    "FR" to CountryDialRule("33", "0", 9..9),
    "ES" to CountryDialRule("34", null, 9..9),
    "PL" to CountryDialRule("48", null, 9..9),
    "IT" to CountryDialRule("39", null, 8..11, allowLeadingZeroNational = true),
    "NL" to CountryDialRule("31", "0", 9..9),
    "BE" to CountryDialRule("32", "0", 8..9),
    "AT" to CountryDialRule("43", "0", 7..12),
    "CH" to CountryDialRule("41", "0", 9..9),
    "CZ" to CountryDialRule("420", null, 9..9),
    "SK" to CountryDialRule("421", "0", 9..9),
    "RO" to CountryDialRule("40", "0", 9..9),
    "HU" to CountryDialRule("36", "06", 8..9),
    "PT" to CountryDialRule("351", null, 9..9),
    "SE" to CountryDialRule("46", "0", 7..10),
    "NO" to CountryDialRule("47", null, 8..8),
    "DK" to CountryDialRule("45", null, 8..8),
    "FI" to CountryDialRule("358", "0", 7..10),
    "IE" to CountryDialRule("353", "0", 7..9),
    "GR" to CountryDialRule("30", null, 10..10),
    "BG" to CountryDialRule("359", "0", 8..9),
    "HR" to CountryDialRule("385", "0", 8..9),
    "LT" to CountryDialRule("370", "8", 8..8),
    "LV" to CountryDialRule("371", null, 8..8),
    "EE" to CountryDialRule("372", null, 7..8),
    "AE" to CountryDialRule("971", "0", 8..9),
    "SA" to CountryDialRule("966", "0", 9..9),
    "IL" to CountryDialRule("972", "0", 8..9),
    "TR" to CountryDialRule("90", "0", 10..10),
    "AU" to CountryDialRule("61", "0", 9..9),
    "NZ" to CountryDialRule("64", "0", 8..10),
    "JP" to CountryDialRule("81", "0", 9..10),
    "KR" to CountryDialRule("82", "0", 9..10),
    "IN" to CountryDialRule("91", "0", 10..10),
    "BR" to CountryDialRule("55", "0", 10..11),
    "MX" to CountryDialRule("52", null, 10..10),
    "SG" to CountryDialRule("65", null, 8..8),
    "HK" to CountryDialRule("852", null, 8..8),
    "TW" to CountryDialRule("886", "0", 8..9),
    "CN" to CountryDialRule("86", "0", 10..11)
)

private fun normalizeIsoCode(raw: String?): String? =
    raw?.trim()?.takeIf(asciiCountryIso::matches)?.uppercase(Locale.ROOT)

internal fun detectDefaultCountryIso(context: Context? = null): String? {
    if (context != null) {
        val telephony = runCatching { context.getSystemService(TelephonyManager::class.java) }.getOrNull()
        normalizeIsoCode(runCatching { telephony?.networkCountryIso }.getOrNull())?.let { return it }
        normalizeIsoCode(runCatching { telephony?.simCountryIso }.getOrNull())?.let { return it }
    }
    // Wi-Fi watches set to English UI keep en_US locale; timezone gives actual region (e.g. Europe/Kyiv -> UA).
    normalizeIsoCode(
        runCatching { android.icu.util.TimeZone.getRegion(java.util.TimeZone.getDefault().id) }.getOrNull()
    )?.let { return it }
    return normalizeIsoCode(Locale.getDefault().country)
}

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

private fun normalizeByRule(number: String, iso: String): String? {
    val rule = countryDialRules[iso] ?: return null
    if (!number.all(Char::isDigit)) return null
    if (number.startsWith(rule.callingCode)) {
        val national = number.drop(rule.callingCode.length)
        if (national.length in rule.nationalLengths &&
            (rule.allowLeadingZeroNational || national.firstOrNull() != '0') &&
            (rule.nationalPrefixPattern == null || rule.nationalPrefixPattern.matches(national)) &&
            phoneWithCountryCode.matches(number)
        ) {
            return "+$number"
        }
    }
    val trunk = rule.trunkPrefix
    if (trunk != null && number.startsWith(trunk)) {
        val national = number.drop(trunk.length)
        if (national.length in rule.nationalLengths &&
            national.firstOrNull() != '0' &&
            (rule.nationalPrefixPattern == null || rule.nationalPrefixPattern.matches(national))
        ) {
            val e164 = "+${rule.callingCode}$national"
            if (e164Phone.matches(e164)) return e164
        }
    }
    if (trunk == null &&
        number.length in rule.nationalLengths &&
        (rule.allowLeadingZeroNational || number.firstOrNull() != '0') &&
        (rule.nationalPrefixPattern == null || rule.nationalPrefixPattern.matches(number))
    ) {
        val e164 = "+${rule.callingCode}$number"
        if (e164Phone.matches(e164)) return e164
    }
    return null
}

internal fun normalizeE164(raw: String, countryIso: String? = detectDefaultCountryIso()): String? {
    val number = compactPhone(raw)
    if (number.startsWith('+') && phoneWithCountryCode.matches(number.drop(1))) return number
    if (number.startsWith("00") && phoneWithCountryCode.matches(number.drop(2))) return "+${number.drop(2)}"
    val iso = normalizeIsoCode(countryIso)
    if (iso in setOf("US", "CA") && number.startsWith("011") && phoneWithCountryCode.matches(number.drop(3))) {
        return "+${number.drop(3)}"
    }
    if (iso != null) {
        normalizeByRule(number, iso)?.let { return it }
    }
    if (number.all(Char::isDigit)) {
        for ((ruleIso, rule) in countryDialRules) {
            if (ruleIso == iso || rule.callingCode.length < 2) continue
            if (number.startsWith(rule.callingCode)) {
                val national = number.drop(rule.callingCode.length)
                if (national.length in rule.nationalLengths &&
                    (rule.allowLeadingZeroNational || national.firstOrNull() != '0') &&
                    (rule.nationalPrefixPattern == null || rule.nationalPrefixPattern.matches(national)) &&
                    phoneWithCountryCode.matches(number)
                ) {
                    return "+$number"
                }
            }
        }
    }
    if (iso != null && iso !in countryDialRules && number.all(Char::isDigit)) {
        // Android's libphonenumber wrapper handles territories outside our built-in table.
        val formatted = runCatching { PhoneNumberUtils.formatNumberToE164(number, iso) }.getOrNull()
        if (formatted != null && e164Phone.matches(formatted)) return formatted
    }
    return null
}

internal fun normalizePbapPhone(raw: String, countryIso: String? = detectDefaultCountryIso()): String? {
    normalizeE164(raw, countryIso)?.let { return it }
    val number = compactPhone(raw)
    return number.takeIf { dialableLocalPhone.matches(it) && !it.startsWith("00") }
}

internal fun validEmail(raw: String): RecipientHandle.Email? =
    unwrapAddress(raw, "mailto:").takeIf(emailAddress::matches)?.let { RecipientHandle.Email(it) }

private fun validPhone(
    raw: String,
    countryIso: String? = detectDefaultCountryIso(),
    allowLocalFallback: Boolean = false
): RecipientHandle.Phone? {
    val normalized = if (allowLocalFallback) {
        normalizePbapPhone(raw, countryIso)
    } else {
        normalizeE164(raw, countryIso)
    }
    return normalized?.let { RecipientHandle.Phone(it) }
}

internal object MapMasClient {
    internal val target = UUID.fromString("BB582B40-420C-11DB-B0DE-0800200C9A66")
    private val pushParams = byteArrayOf(0x14, 1, 1, 0x0B, 1, 0, 0x0D, 1, 1)
    private val listingParams = byteArrayOf(0x01, 2, 0x00, 0x0A)
    private val messageParams = byteArrayOf(0x0A, 1, 0x00, 0x14, 1, 0x01)
    private val replyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val repliesByActionId = ConcurrentHashMap<String, Deferred<Result<Unit>>>()

    private val comparablePhone = Regex("\\+?[0-9]{9,17}")

    private fun RecipientHandle?.validated(
        countryIso: String? = detectDefaultCountryIso(),
        allowLocalFallback: Boolean = false
    ): RecipientHandle? = when (this) {
        is RecipientHandle.Email -> validEmail(address)
        is RecipientHandle.Phone -> validPhone(number, countryIso, allowLocalFallback)
        null -> null
    }

    fun buildBMessage(
        recipient: RecipientHandle,
        replyText: String,
        countryIso: String? = detectDefaultCountryIso()
    ): ByteArray {
        val property = when (
            val handle = requireNotNull(recipient.validated(countryIso, allowLocalFallback = true)) { "Invalid MAP recipient" }
        ) {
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
    ): Result<Unit> = oncePerReplyTracked(actionId) { markPutStarted ->
        val deadline = SystemClock.elapsedRealtime() + REPLY_TIMEOUT_MS
        val countryIso = detectDefaultCountryIso(context)
        runCatching {
            if (senderName.isNullOrBlank() && messageSnippet.isNullOrBlank()) {
                requireNotNull(recipient.validated(countryIso, allowLocalFallback = true)) { "Invalid MAP recipient" }
            }
            ClassicIphoneLocator.withObex(
                context, ClassicIphoneLocator.MAP_MSE, target, deadline, preferredDevice, deviceMacOverride
            ) { client ->
                pushInSession(client, recipient, replyText, senderName, messageSnippet, countryIso, onBeforePut = markPutStarted)
            }
        }.also(onCompleted)
    }

    internal suspend fun oncePerReply(actionId: String, push: suspend () -> Result<Unit>): Result<Unit> =
        oncePerReplyTracked(actionId) { markPutStarted ->
            markPutStarted()
            push()
        }

    internal suspend fun oncePerReplyTracked(
        actionId: String,
        push: suspend (markPutStarted: () -> Unit) -> Result<Unit>
    ): Result<Unit> {
        val putStarted = AtomicBoolean(false)
        val outcome = AtomicReference<Result<Unit>?>(null)
        val candidate = replyScope.async(start = CoroutineStart.LAZY) {
            push { putStarted.set(true) }.also { outcome.set(it) }
        }
        val existing = repliesByActionId.putIfAbsent(actionId, candidate)
        if (existing != null) {
            candidate.cancel()
            return existing.await()
        }
        candidate.invokeOnCompletion { cause ->
            val result = outcome.get()
            // Only deduplicate after PUT starts; pre-PUT failures can safely retry immediately.
            if (!putStarted.get() && (cause != null || result?.isFailure == true)) {
                repliesByActionId.remove(actionId, candidate)
                return@invokeOnCompletion
            }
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
        messageSnippet: String?,
        countryIso: String? = detectDefaultCountryIso(),
        onBeforePut: () -> Unit = {}
    ) {
        val cached = recipient.validated(countryIso, allowLocalFallback = true)
        // A notification with an explicit address already identifies the reply target.
        val direct = senderName?.let { PbapContactStore.resolveDirectHandle(it, countryIso) }
        val resolved = direct ?: try {
            resolveFromInbox(client, senderName, messageSnippet, countryIso)
        } catch (e: ObexResponseException) {
            cached ?: throw e
        } catch (e: SAXException) {
            cached ?: throw e
        }?.validated(countryIso, allowLocalFallback = true)
        val handle = requireNotNull(
            resolved?.takeIf { it.isStrictImessageHandle() }
                ?: cached?.takeIf { it.isStrictImessageHandle() }
                ?: resolved
                ?: cached
        ) { "Invalid MAP recipient" }
        client.openMessageFolder()
        client.setPath("outbox")
        val payload = buildBMessage(handle, replyText, countryIso)
        onBeforePut()
        client.put("x-bt/message", "", pushParams, payload)
    }

    private fun ObexClient.openMessageFolder() {
        setPath(null)
        setPath("telecom")
        setPath("msg")
    }

    private fun resolveFromInbox(
        client: ObexClient,
        senderName: String?,
        messageSnippet: String?,
        countryIso: String?
    ): RecipientHandle? {
        val sender = PbapContactStore.normalizeName(senderName.orEmpty())
        val snippet = PbapContactStore.normalizeName(messageSnippet.orEmpty())
        if (sender.isEmpty()) return null
        client.openMessageFolder()
        val listing = client.get("x-bt/MAP-msg-listing", "inbox", listingParams)
        val message = matchingMessage(listing, sender, snippet, countryIso) ?: return null
        val address = message.address.orEmpty()
        val strictAddress = validEmail(address) ?: validPhone(address, countryIso, allowLocalFallback = false)
        if (strictAddress != null) return strictAddress
        val messageId = message.handle?.takeIf(String::isNotBlank)
        if (messageId != null) {
            client.setPath("inbox")
            originator(client.get("x-bt/message", messageId, messageParams).decodeToString(), countryIso)?.let { return it }
        }
        return validPhone(address, countryIso, allowLocalFallback = true)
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

    private fun matchingMessage(listing: ByteArray, sender: String, snippet: String, countryIso: String?): InboxMessage? {
        var newest: InboxMessage? = null
        val addresses = mutableSetOf<RecipientHandle>()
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
                val senderMatches = nameKey == sender ||
                    (sender.length >= 3 && " $nameKey ".contains(" $sender ")) ||
                    addressMatches(sender, address.orEmpty())
                if (!senderMatches) return
                val subject = PbapContactStore.normalizeName(attrs.getValue("subject").orEmpty())
                val subjectMatches = subject.isNotEmpty() && snippet.isNotEmpty() && (
                    subject.contains(snippet) || snippet.contains(subject) ||
                        (snippet.length >= 10 && subject.contains(snippet.take(10)))
                    )
                val datetime = attrs.getValue("datetime").orEmpty()
                val matchCount = if (subjectMatches) 2 else 1
                val previous = newest
                if (previous != null && matchCount < previous.matchCount) return
                if (previous == null || matchCount > previous.matchCount) addresses.clear()
                val listed = address.orEmpty()
                val handle = validEmail(listed.lowercase(Locale.ROOT))
                    ?: validPhone(listed, countryIso, allowLocalFallback = true)
                if (handle != null) addresses.add(handle)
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
        require(addresses.size <= 1) { "Ambiguous MAP sender" }
        return newest
    }

    private fun originator(bMessage: String, countryIso: String?): RecipientHandle? {
        val lines = bMessage.replace(Regex("\\r?\\n[ \\t]"), "").lineSequence().map(String::trim)
            .takeWhile { !it.equals("BEGIN:BENV", ignoreCase = true) }
            .dropWhile { !it.equals("BEGIN:VCARD", ignoreCase = true) }.drop(1)
            .takeWhile { !it.equals("END:VCARD", ignoreCase = true) }
        var strictPhone: RecipientHandle.Phone? = null
        var localPhone: RecipientHandle.Phone? = null
        var email: RecipientHandle.Email? = null
        for (line in lines) {
            val value = line.substringAfter(':', "")
            when (line.substringBefore(':').substringBefore(';').substringAfterLast('.').uppercase()) {
                "TEL" -> {
                    if (strictPhone == null) strictPhone = validPhone(value, countryIso, allowLocalFallback = false)
                    if (localPhone == null) localPhone = validPhone(value, countryIso, allowLocalFallback = true)
                }
                "EMAIL" -> if (email == null) email = validEmail(value)
            }
        }
        return strictPhone ?: email ?: localPhone
    }

    private const val REPLY_TIMEOUT_MS = 28_000L
    private const val REPLY_DEDUP_MS = 5 * 60_000L
}
