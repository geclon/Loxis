package com.gw7.netbridge.map

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object PbapClient {
    private val target = UUID.fromString("796135F0-F0C5-11D8-0966-0800200C9A66")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<Map<String, RecipientHandle>>>()
    private class ScreenOff : CancellationException("Screen turned off before PBAP connection")

    suspend fun pullContacts(
        context: Context,
        deviceMacOverride: String? = null,
        preferredDevice: BluetoothDevice? = null,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): Map<String, RecipientHandle> = checkNotNull(
        pullContacts(context, deviceMacOverride, preferredDevice, timeoutMs, requireInteractive = false)
    )

    suspend fun pullContactsIfInteractive(
        context: Context,
        preferredDevice: BluetoothDevice
    ): Map<String, RecipientHandle>? =
        pullContacts(context, null, preferredDevice, DEFAULT_TIMEOUT_MS, requireInteractive = true)

    private suspend fun pullContacts(
        context: Context,
        deviceMacOverride: String?,
        preferredDevice: BluetoothDevice?,
        timeoutMs: Long,
        requireInteractive: Boolean
    ): Map<String, RecipientHandle>? {
        val app = context.applicationContext ?: context
        fun screenOff() = requireInteractive && app.getSystemService(PowerManager::class.java)?.isInteractive == false
        fun checkInteractive() {
            if (screenOff()) throw ScreenOff()
        }
        val device = withContext(Dispatchers.IO) {
            ClassicIphoneLocator.find(app, preferredDevice, deviceMacOverride, ClassicIphoneLocator.PBAP_PSE)
        }
        if (screenOff()) return null
        if (device == null) throw IOException("No bonded iPhone available for Bluetooth")
        val address = device.address.uppercase()
        return try {
            val countryIso = detectDefaultCountryIso(app)
            coalescePull(address, retryScreenOff = !requireInteractive) {
                val phonebook = pullPhonebook(app, device, address, "telecom/pb.vcf", -1, timeoutMs, ::checkInteractive)
                withContext(Dispatchers.Default) { parseVcards(phonebook.decodeToString(), countryIso) }
            }
        } catch (_: ScreenOff) {
            null
        }
    }

    enum class CallKind { RECEIVED, DIALED, MISSED }

    data class CallHistoryEntry(
        val timestampMs: Long, val kind: CallKind, val name: String?, val number: String?
    )

    enum class HistoryFailure { NO_BOND, BLUETOOTH, TIMEOUT, OBEX, INVALID_RESPONSE, STORAGE }

    class HistoryException(val reason: HistoryFailure, val response: ObexResponseException? = null) :
        IOException(reason.name)

    suspend fun pullCallHistoryIfInteractive(
        context: Context, preferredDevice: BluetoothDevice? = null
    ): List<CallHistoryEntry>? = withContext(Dispatchers.IO) {
        val app = context.applicationContext ?: context
        val pullContext = currentCoroutineContext()
        fun checkInteractive() {
            pullContext.ensureActive()
            if (app.getSystemService(PowerManager::class.java)?.isInteractive != true) throw ScreenOff()
        }
        try {
            checkInteractive()
            val device = ClassicIphoneLocator.find(app, preferredDevice, null, ClassicIphoneLocator.PBAP_PSE)
                ?: throw HistoryException(HistoryFailure.NO_BOND)
            ClassicIphoneLocator.withObex(
                app, ClassicIphoneLocator.PBAP_PSE, target, SystemClock.elapsedRealtime() + DEFAULT_TIMEOUT_MS,
                device, device.address.uppercase(), beforeRfcommConnect = ::checkInteractive
            ) { client ->
                readCallHistory(
                    get = { path, params ->
                        checkInteractive()
                        client.get("x-bt/phonebook", path, params)
                    },
                    enterTelecom = {
                        checkInteractive()
                        client.setPath(null)
                        client.setPath("telecom")
                    },
                    returnToRoot = {
                        checkInteractive()
                        client.setPath(null)
                    }
                ).also { checkInteractive() }
            }
        } catch (_: ScreenOff) {
            null
        } catch (e: HistoryException) {
            throw e
        } catch (e: ObexResponseException) {
            throw HistoryException(HistoryFailure.OBEX, e)
        } catch (_: SocketTimeoutException) {
            throw HistoryException(HistoryFailure.TIMEOUT)
        } catch (_: IOException) {
            throw HistoryException(HistoryFailure.BLUETOOTH)
        } catch (_: SecurityException) {
            throw HistoryException(HistoryFailure.BLUETOOTH)
        }
    }

    internal fun readCallHistory(
        get: (String, ByteArray) -> ByteArray, enterTelecom: () -> Unit, returnToRoot: () -> Unit
    ): List<CallHistoryEntry> {
        fun canTryAnotherRequest(error: ObexResponseException) =
            error.code in setOf(0xC0, 0xC4, 0xC6, 0xCF, 0xD1)

        var relative = false
        fun read(book: String, kind: CallKind? = null): List<CallHistoryEntry> {
            fun pull(path: String): ByteArray = try {
                get(path, callHistoryParameters(format = 1))
            } catch (e: ObexResponseException) {
                if (!canTryAnotherRequest(e) || e.code == 0xC4) throw e
                get(path, callHistoryParameters(format = 0))
            }
            val bytes = if (relative) pull("$book.vcf") else try {
                pull("telecom/$book.vcf")
            } catch (e: ObexResponseException) {
                if (!canTryAnotherRequest(e)) throw e
                try {
                    enterTelecom()
                    relative = true
                } catch (pathError: ObexResponseException) {
                    if (!canTryAnotherRequest(pathError)) throw pathError
                    throw e
                }
                pull("$book.vcf")
            }
            val text = bytes.decodeToString().trim()
            val entries = parseCallHistory(text, defaultKind = kind)
            if (text.isNotEmpty() && entries.isEmpty()) throw HistoryException(HistoryFailure.INVALID_RESPONSE)
            return entries
        }
        var invalidCombined: HistoryException? = null
        val combined = try {
            read("cch")
        } catch (e: HistoryException) {
            if (e.reason != HistoryFailure.INVALID_RESPONSE) throw e
            invalidCombined = e
            null
        } catch (e: ObexResponseException) {
            if (!canTryAnotherRequest(e)) throw e
            null
        }
        val entries = if (!combined.isNullOrEmpty()) {
            combined
        } else {
            if (relative) {
                returnToRoot()
                relative = false
            }
            var missingBook: ObexResponseException? = null
            val directional = listOf("ich" to CallKind.RECEIVED, "och" to CallKind.DIALED, "mch" to CallKind.MISSED)
                .mapNotNull { (book, kind) ->
                    try {
                        read(book, kind)
                    } catch (e: ObexResponseException) {
                        if (e.operation != "GET" || e.code != 0xC4) throw e
                        missingBook = e
                        null
                    }
                }
            val calls = directional.flatten()
            if (calls.isEmpty()) invalidCombined?.let { throw it }
            if (combined == null && directional.isEmpty()) missingBook?.let { throw it }
            calls
        }
        return entries.distinct().sortedByDescending { it.timestampMs }.take(CALL_HISTORY_LIMIT)
    }

    private suspend fun pullPhonebook(
        app: Context, device: BluetoothDevice, address: String, path: String, limit: Int,
        timeoutMs: Long, checkInteractive: () -> Unit
    ): ByteArray {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        checkInteractive()
        return ClassicIphoneLocator.withObex(
            app, ClassicIphoneLocator.PBAP_PSE, target, deadline, device, address,
            beforeRfcommConnect = checkInteractive
        ) { client ->
            fun pull(format: Byte): ByteArray {
                checkInteractive()
                return client.get("x-bt/phonebook", path, phonebookParameters(format, limit))
            }
            val v3 = try {
                pull(1)
            } catch (_: ObexResponseException) {
                return@withObex pull(0)
            }
            if (limit == -1 && v3.isEmpty()) pull(0) else v3
        }
    }

    private val callTime = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", java.util.Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)

    private fun phonebookParameters(format: Byte, limit: Int) =
        byteArrayOf(0x07, 1, format, 0x04, 2, (limit shr 8).toByte(), limit.toByte())

    private fun callHistoryParameters(format: Byte): ByteArray {
        // PBAP PropertySelector bits for VERSION, FN, N, TEL and X-IRMC-CALL-DATETIME.
        val properties = byteArrayOf(0x06, 8, 0, 0, 0, 0, 0x10, 0, 0, 0x87.toByte())
        return phonebookParameters(format, CALL_HISTORY_LIMIT) + properties
    }

    fun parseCallHistory(
        text: String, localZone: ZoneId = ZoneId.systemDefault(), defaultKind: CallKind? = null
    ): List<CallHistoryEntry> =
        buildList {
            var inCard = false
            var fullName: String? = null
            var structuredName: String? = null
            var number: String? = null
            var date: Long? = null
            var kind: CallKind? = null
            for (line in unfold(text)) {
                val key = line.substringBefore(':')
                val field = key.substringBefore(';').substringAfterLast('.').uppercase()
                var value = line.substringAfter(':', "")
                if (field == "BEGIN" && value.equals("VCARD", true)) {
                    inCard = true
                    fullName = null
                    structuredName = null
                    number = null
                    date = null
                    kind = null
                    continue
                }
                if (!inCard) continue
                if (key.contains("ENCODING=QUOTED-PRINTABLE", true)) value = decodeQuotedPrintable(value)
                when (field) {
                    "FN" -> fullName = unescape(value).trim().takeIf(String::isNotEmpty)
                    "N" -> {
                        val parts = splitVcard(value, ';')
                        val family = parts.getOrNull(0)?.trim().orEmpty()
                        val given = parts.getOrNull(1)?.trim().orEmpty()
                        val middle = parts.getOrNull(2)?.trim().orEmpty()
                        structuredName = listOf(given, middle, family)
                            .filter(String::isNotBlank)
                            .joinToString(" ")
                            .takeIf(String::isNotEmpty)
                    }
                    "TEL" -> if (number == null) {
                        number = unescape(value).trim().removePrefix("tel:").takeIf(String::isNotEmpty)
                    }
                    "X-IRMC-CALL-DATETIME" -> {
                        val types = key.substringAfter(';', "").split(';').flatMap {
                            it.substringAfter('=', it).trim().trim('"').split(',')
                        }
                        kind = CallKind.entries.firstOrNull { type ->
                            types.any { it.trim().equals(type.name, true) }
                        }
                        date = try {
                            val utc = value.endsWith('Z', true)
                            val time = LocalDateTime.parse(if (utc) value.dropLast(1) else value, callTime)
                            time.atZone(if (utc) ZoneOffset.UTC else localZone).toInstant().toEpochMilli()
                        } catch (_: DateTimeParseException) { null }
                    }
                    "END" -> if (value.equals("VCARD", true)) {
                        inCard = false
                        val timestamp = date ?: continue
                        val direction = kind ?: defaultKind ?: continue
                        add(CallHistoryEntry(timestamp, direction, fullName ?: structuredName, number))
                    }
                }
            }
        }

    internal suspend fun coalescePull(
        mac: String,
        retryScreenOff: Boolean = false,
        pull: suspend () -> Map<String, RecipientHandle>
    ): Map<String, RecipientHandle> {
        val key = mac.uppercase()
        while (true) {
            val candidate = scope.async(start = CoroutineStart.LAZY) { pull() }
            val existing = inFlight.putIfAbsent(key, candidate)
            if (existing != null) {
                candidate.cancel()
            } else {
                candidate.invokeOnCompletion { inFlight.remove(key, candidate) }
                candidate.start()
            }
            val active = existing ?: candidate
            try {
                return active.await()
            } catch (e: ScreenOff) {
                inFlight.remove(key, active)
                if (!retryScreenOff) throw e
            }
        }
    }

    private const val DEFAULT_TIMEOUT_MS = 30_000L
    private const val CALL_HISTORY_LIMIT = 50

    fun parseVcards(
        vcfText: String,
        countryIso: String? = detectDefaultCountryIso()
    ): Map<String, RecipientHandle> {
        val contacts = mutableMapOf<String, RecipientHandle>()
        val ambiguous = mutableSetOf<String>()
        val names = mutableSetOf<String>()
        var inCard = false
        var best: RecipientHandle? = null
        var rank = 0
        for (line in unfold(vcfText)) {
            val key = line.substringBefore(':')
            val field = key.substringBefore(';').substringAfterLast('.').uppercase()
            var value = line.substringAfter(':', "")
            if (field == "BEGIN" && value.equals("VCARD", true)) {
                inCard = true
                names.clear()
                best = null
                rank = 0
                continue
            }
            if (!inCard) continue
            if (key.contains("ENCODING=QUOTED-PRINTABLE", true)) value = decodeQuotedPrintable(value)
            when (field) {
                "FN" -> names += unescape(value)
                "N" -> {
                    val parts = splitVcard(value, ';')
                    val family = parts[0]
                    val given = parts.getOrNull(1).orEmpty()
                    val middle = parts.getOrNull(2).orEmpty()
                    val first = listOf(given, middle).filter(String::isNotBlank).joinToString(" ")
                    names += listOf(given, family).filter(String::isNotBlank).joinToString(" ")
                    names += listOf(family, given).filter(String::isNotBlank).joinToString(" ")
                    names += listOf(first, family).filter(String::isNotBlank).joinToString(" ")
                }
                "NICKNAME" -> names += splitVcard(value, ',')
                "TEL", "EMAIL" -> {
                    val address = unescape(value)
                    val handle = if (field == "EMAIL") {
                        validEmail(address)
                    } else {
                        normalizePbapPhone(address, countryIso)?.let { RecipientHandle.Phone(it) }
                    }
                    val candidateRank = when {
                        field == "TEL" && handle is RecipientHandle.Phone && handle.number.startsWith('+') ->
                            if (mobileType.containsMatchIn(key)) 4 else 3
                        field == "TEL" && handle is RecipientHandle.Phone -> 2
                        field == "EMAIL" && handle is RecipientHandle.Email -> 1
                        else -> 0
                    }
                    if (candidateRank > rank) {
                        rank = candidateRank
                        best = handle
                    }
                }
                "END" -> if (value.equals("VCARD", true)) {
                    inCard = false
                    val handle = best ?: continue
                    for (name in names.map { PbapContactStore.normalizeName(it) }) {
                        if (name.isEmpty() || name in ambiguous) continue
                        val previous = contacts.put(name, handle)
                        if (previous != null && previous != handle) {
                            contacts.remove(name)
                            ambiguous += name
                        }
                    }
                }
            }
        }
        return contacts
    }

    private val mobileType = Regex("(?:[;=,\"])(?:CELL|MOBILE)(?=[;,\"]|$)", RegexOption.IGNORE_CASE)
    private val escape = Regex("\\\\([\\\\;,nN])")

    private fun unfold(text: String): Sequence<String> = sequence {
        var current = StringBuilder()
        var quotedPrintable = false
        for (line in text.lineSequence()) {
            val folded = line.startsWith(' ') || line.startsWith('\t')
            if (quotedPrintable && current.endsWith('=')) {
                current.setLength(current.length - 1)
                current.append(if (folded) line.drop(1) else line)
            } else if (folded) {
                current.append(line.drop(1))
            } else {
                if (current.isNotEmpty()) yield(current.toString())
                current = StringBuilder(line)
                quotedPrintable = line.substringBefore(':').contains("ENCODING=QUOTED-PRINTABLE", true)
            }
        }
        if (current.isNotEmpty()) yield(current.toString())
    }

    private fun decodeQuotedPrintable(text: String): String {
        val input = text.encodeToByteArray()
        val output = ByteArrayOutputStream(input.size)
        var offset = 0
        while (offset < input.size) {
            if (input[offset] == '='.code.toByte() && offset + 2 < input.size) {
                val high = input[offset + 1].toInt().toChar().digitToIntOrNull(16)
                val low = input[offset + 2].toInt().toChar().digitToIntOrNull(16)
                if (high != null && low != null) {
                    output.write(high * 16 + low)
                    offset += 3
                    continue
                }
            }
            output.write(input[offset++].toInt())
        }
        return output.toByteArray().decodeToString()
    }

    private fun splitVcard(value: String, delimiter: Char): List<String> = buildList {
        var start = 0
        var escaped = false
        value.forEachIndexed { i, char ->
            if (char == delimiter && !escaped) {
                add(unescape(value.substring(start, i)))
                start = i + 1
            }
            escaped = char == '\\' && !escaped
        }
        add(unescape(value.substring(start)))
    }

    private fun unescape(value: String) = escape.replace(value) {
        val escaped = it.groupValues[1]
        if (escaped.equals("n", true)) "\n" else escaped
    }
}
