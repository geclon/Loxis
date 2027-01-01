package com.gw7.netbridge.feature

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException

object FeatureMask {
    const val BATTERY = 0x01L
    const val FIND_WATCH = 0x02L
    const val FIND_PHONE = 0x04L
    const val NOTIFICATIONS = 0x08L
    const val CLIPBOARD = 0x10L
    const val QUIET_MODE = 0x20L
    const val WORK_MODE = 0x40L
    const val SLEEP_POWER_SAVING = 0x80L
    const val CLIPBOARD_PARTS = 0x100L
    const val PHONE_BATTERY = 0x200L
    const val NOTIFICATION_FILTERS = 0x400L
    const val PHONE_BATTERY_STATE = 0x2000L
    const val HEALTH = 0x10000L
    const val DIRECT_FILE_DROP = 0x20000L
    const val FAST_WATCH_BATTERY = 0x8000L
    const val ALL = 0x1ffL or PHONE_BATTERY or NOTIFICATION_FILTERS or PHONE_BATTERY_STATE or FAST_WATCH_BATTERY or HEALTH or DIRECT_FILE_DROP
}

enum class FeatureStatus(val wire: Int) {
    OK(0), INVALID(1), BUSY(2), DENIED(3), UNAVAILABLE(4), NOT_FOUND(5), FAILED(6);

    companion object {
        internal fun parse(wire: Int) = entries.firstOrNull { it.wire == wire }
            ?: throw IllegalArgumentException("Unknown feature status")
    }
}

enum class FeatureFrameType(
    val wire: Int,
    val lengths: IntRange,
    val response: Boolean = false
) {
    HELLO(1, 6..6), READY(2, 5..5, true), BATTERY(0x10, 3..3),
    FIND(0x20, 2..2), FIND_RESULT(0x21, 1..1, true), FIND_STOP(0x22, 0..0),
    NOTIFICATION(0x30, 8..128), NOTIFICATION_ACK(0x31, 1..1, true),
    DISMISS(0x32, 4..4), DISMISS_ACK(0x33, 1..1, true),
    CLIPBOARD_PUSH(0x40, 3..128), CLIPBOARD_ACK(0x41, 1..1, true),
    QUIET_STATE(0x50, 4..4), QUIET_ACK(0x51, 2..2, true),
    FILTER_REQUEST(0x34, 7..8), FILTER_REPLY(0x35, 1..128, true),
    HEALTH(0x60, 1..123), HEALTH_REPLY(0x61, 1..1, true),
    PHONE_BATTERY(0x11, 1..2), DIRECT_FILE_DROP(0x62, 1..128);

    val handshake: Boolean get() = this == HELLO || this == READY
    internal val finder: Boolean get() = this == FIND || this == FIND_RESULT || this == FIND_STOP

    internal val reply: FeatureFrameType? get() = when (this) {
        FIND -> FIND_RESULT
        NOTIFICATION -> NOTIFICATION_ACK
        DISMISS -> DISMISS_ACK
        CLIPBOARD_PUSH -> CLIPBOARD_ACK
        HEALTH -> HEALTH_REPLY
        FILTER_REQUEST -> FILTER_REPLY
        QUIET_STATE -> QUIET_ACK
        else -> null
    }

    internal fun allows(fromWatch: Boolean, mask: Long): Boolean {
        val required = when (this) {
            HELLO -> return fromWatch
            READY -> return !fromWatch
            BATTERY -> if (fromWatch) FeatureMask.BATTERY else return false
            PHONE_BATTERY -> if (!fromWatch) FeatureMask.PHONE_BATTERY else return false
            FIND, FIND_STOP -> if (fromWatch) FeatureMask.FIND_PHONE else FeatureMask.FIND_WATCH
            FIND_RESULT -> if (fromWatch) FeatureMask.FIND_WATCH else FeatureMask.FIND_PHONE
            NOTIFICATION, DISMISS_ACK -> if (fromWatch) FeatureMask.NOTIFICATIONS else return false
            FILTER_REQUEST -> if (!fromWatch) FeatureMask.NOTIFICATION_FILTERS else return false
            FILTER_REPLY -> if (fromWatch) FeatureMask.NOTIFICATION_FILTERS else return false
            DISMISS, NOTIFICATION_ACK -> if (!fromWatch) FeatureMask.NOTIFICATIONS else return false
            CLIPBOARD_PUSH, CLIPBOARD_ACK -> FeatureMask.CLIPBOARD
            HEALTH, HEALTH_REPLY -> FeatureMask.HEALTH
            DIRECT_FILE_DROP -> if (!fromWatch) FeatureMask.DIRECT_FILE_DROP else return false
            QUIET_STATE, QUIET_ACK -> FeatureMask.QUIET_MODE
        }
        return mask and required != 0L
    }
}

internal fun ByteArray.u8(offset: Int) = this[offset].toInt() and 255
internal fun ByteArray.le(offset: Int, count: Int): Long =
    (0 until count).fold(0L) { value, index -> value or (u8(offset + index).toLong() shl (index * 8)) }
internal fun littleEndian(value: Long, count: Int) = ByteArray(count) { (value ushr (it * 8)).toByte() }
private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

data class FeatureHeader(
    val type: FeatureFrameType,
    val sequence: Long,
    val requestId: Int,
    val payloadLength: Int
) {
    init {
        require(sequence in (if (type.handshake) 0L..0L else 1L..0xffffffffL))
        require(payloadLength in type.lengths)
        require(requestId in when (type) {
            FeatureFrameType.HELLO, FeatureFrameType.READY, FeatureFrameType.BATTERY,
            FeatureFrameType.PHONE_BATTERY, FeatureFrameType.FIND_STOP, FeatureFrameType.DIRECT_FILE_DROP -> 0..0
            FeatureFrameType.QUIET_STATE -> 0..65535
            else -> 1..65535
        })
    }

    val size: Int get() = 12 + payloadLength
    val bytes: ByteArray get() = bytes(1, type.wire, if (type.response) 2 else 0, 0) +
        littleEndian(sequence, 4) + littleEndian(requestId.toLong(), 2) + littleEndian(payloadLength.toLong(), 2)

    companion object {
        fun parse(bytes: ByteArray, offset: Int = 0): FeatureHeader {
            require(offset >= 0 && bytes.size - offset >= 12)
            val type = FeatureFrameType.entries.firstOrNull { it.wire == bytes.u8(offset + 1) }
                ?: throw IllegalArgumentException("Unknown feature type")
            require(bytes.u8(offset) == 1 && bytes.u8(offset + 3) == 0)
            require(bytes.u8(offset + 2) == if (type.response) 2 else 0)
            return FeatureHeader(type, bytes.le(offset + 4, 4), bytes.le(offset + 8, 2).toInt(),
                bytes.le(offset + 10, 2).toInt())
        }
    }
}

data class FeatureFind(val mode: Int, val durationSec: Int)
data class FeatureBattery(val level: Int?, val charging: Int, val externalPower: Boolean?)
data class FeatureNotification(val notificationId: Long, val category: Int, val source: String?, val summary: String?)
data class FeatureDismiss(val notificationId: Long)
data class FeatureClipboard(val text: String, val part: ClipboardPart? = null) {
    companion object {
        const val LEGACY = 125
        const val MAX_BYTES = 8 * 1024
        const val PART_BYTES = 119

        fun parts(text: String, id: Long): List<FeatureClipboard> {
            require(text.length in 1..MAX_BYTES)
            val bytes = encodeUtf8(text)
            require(bytes.size <= MAX_BYTES)
            if (bytes.size <= LEGACY) return listOf(FeatureClipboard(text))
            return (bytes.indices step PART_BYTES).map { offset ->
                FeatureClipboard("", ClipboardPart(id, bytes.size, offset,
                    bytes.copyOfRange(offset, minOf(bytes.size, offset + PART_BYTES))))
            }
        }
    }
}

// Wire format 1: id (u32 LE), total and offset (u16 LE), then up to 119 raw UTF-8 bytes.
// A scalar can cross a part boundary. Decode only the complete, ordered transfer.
class ClipboardPart(val id: Long, val total: Int, val offset: Int, val data: ByteArray) {
    init {
        require(id in 1..0xffffffffL && total in 126..FeatureClipboard.MAX_BYTES)
        require(offset in 0 until total && offset % FeatureClipboard.PART_BYTES == 0)
        require(data.size == minOf(FeatureClipboard.PART_BYTES, total - offset))
    }
}

internal class ClipboardAssembly {
    private var id = 0L
    private var buffer = ByteArray(0)
    private var written = 0
    private var deadline = 0L

    fun clear() {
        buffer = ByteArray(0)
        written = 0
        id = 0
        deadline = 0
    }

    fun append(value: FeatureClipboard, now: Long): String? {
        val part = value.part ?: run {
            clear()
            require(value.text.isNotEmpty())
            return value.text
        }
        if (part.offset == 0) {
            clear()
            id = part.id
            buffer = ByteArray(part.total)
        }
        require(id == part.id && buffer.size == part.total && written == part.offset &&
            (written == 0 || now < deadline))
        part.data.copyInto(buffer, written)
        written += part.data.size
        deadline = now + 20_000
        if (written != part.total) return null
        val bytes = buffer
        clear()
        return decodeUtf8(bytes, 0, bytes.size)
    }
}
data class FeatureQuietState(
    val quietEnabled: Boolean, val focusStatus: Int, val source: Int,
    val applyWatchDnd: Boolean = false, val shortcutTriggered: Boolean = false,
    val workMode: Boolean = false,
    val sleepPowerSaving: Boolean = false
)
data class FeatureQuietAck(val status: FeatureStatus, val effectiveQuietEnabled: Boolean)

class FeatureFrame private constructor(val header: FeatureHeader, payload: ByteArray, incoming: Boolean) {
    constructor(header: FeatureHeader, payload: ByteArray) : this(header, payload, incoming = false)

    private val body = payload.copyOf()
    val payload: ByteArray get() = body.copyOf()

    init {
        require(body.size == header.payloadLength)
        validate(incoming)
    }

    val bytes: ByteArray get() = header.bytes + body

    fun find() = FeatureFind(body.u8(0), body.u8(1))
    fun phoneBattery(): Int? = body.u8(0).takeUnless { it == 255 }
    fun phoneBatteryCharging(): Boolean? = if (body.size >= 2) {
        body.u8(1).let { if (it == 255) null else it == 1 || it == 2 }
    } else null
    fun battery() = FeatureBattery(body.u8(0).takeUnless { it == 255 }, body.u8(1),
        body.u8(2).takeUnless { it == 255 }?.let { it == 1 })
    fun notification(): FeatureNotification {
        val sourceLength = body.u8(6)
        val summaryLength = body.u8(7)
        val flags = body.u8(5)
        require(flags in 0..3 && sourceLength <= 24 && summaryLength <= 96 &&
            8 + sourceLength + summaryLength == body.size &&
            (flags and 1 != 0 || sourceLength == 0) && (flags and 2 != 0 || summaryLength == 0))
        return FeatureNotification(body.le(0, 4), body.u8(4),
            if (flags and 1 != 0) decodeUtf8(body, 8, sourceLength) else null,
            if (flags and 2 != 0) decodeUtf8(body, 8 + sourceLength, summaryLength) else null)
    }
    fun dismiss() = FeatureDismiss(body.le(0, 4))
    fun clipboard(): FeatureClipboard = clipboard(allowEmpty = false)

    internal fun clipboard(allowEmpty: Boolean): FeatureClipboard {
        if (body.u8(0) == 1) {
            require(body.size >= 10)
            return FeatureClipboard("", ClipboardPart(body.le(1, 4), body.le(5, 2).toInt(),
                body.le(7, 2).toInt(), body.copyOfRange(9, body.size)))
        }
        val length = body.le(1, 2).toInt()
        require(body.u8(0) == 0 && length in (if (allowEmpty) 0 else 1)..125 && length + 3 == body.size)
        return FeatureClipboard(decodeUtf8(body, 3, length))
    }
    fun quietState() = FeatureQuietState(body.u8(0) == 1, body.u8(1), body.u8(2),
        body.u8(3) and 1 != 0, body.u8(3) and 2 != 0, body.u8(3) and 4 != 0, body.u8(3) and 8 != 0)
    fun quietAck() = FeatureQuietAck(status(), body.u8(1) == 1)
    fun status() = FeatureStatus.parse(body.u8(0))

    private fun validate(incoming: Boolean) {
        when (header.type) {
            FeatureFrameType.HELLO -> require(body.le(0, 2) and 1L != 0L)
            FeatureFrameType.READY -> require(body.u8(0) == 1 && body.le(1, 4) != 0L)
            FeatureFrameType.BATTERY -> require((body.u8(0) in 0..100 || body.u8(0) == 255) &&
                (body.u8(1) in 0..3 || body.u8(1) == 255) &&
                (body.u8(2) in 0..1 || body.u8(2) == 255))
            FeatureFrameType.PHONE_BATTERY -> require(
                (body.u8(0) in 0..100 || body.u8(0) == 255) &&
                    (body.size == 1 || body.u8(1) in 0..2 || body.u8(1) == 255)
            )
            // A well-formed command with invalid parameters can receive an INVALID reply.
            FeatureFrameType.FIND -> if (!incoming) require(body.u8(0) in 1..3 && body.u8(1) in 1..10)
            FeatureFrameType.FILTER_REQUEST -> if (!incoming) require(NotificationFilterSync.validRequest(body))
            FeatureFrameType.FILTER_REPLY -> NotificationFilterSync.validateReply(body)
            FeatureFrameType.HEALTH, FeatureFrameType.FIND_STOP, FeatureFrameType.DIRECT_FILE_DROP -> Unit
            FeatureFrameType.NOTIFICATION -> require(notification().notificationId != 0L && body.u8(4) in 0..4)
            FeatureFrameType.DISMISS -> require(dismiss().notificationId != 0L)
            FeatureFrameType.CLIPBOARD_PUSH -> { clipboard(allowEmpty = incoming) }
            FeatureFrameType.QUIET_STATE -> require(body.u8(0) in 0..1 && body.u8(1) in 0..2 &&
                body.u8(2) in 0..3 && body.u8(3) in 0..15)
            FeatureFrameType.QUIET_ACK -> { status(); require(body.u8(1) in 0..1) }
            else -> { status() }
        }
    }

    companion object {
        fun parse(bytes: ByteArray): FeatureFrame = parse(bytes, incoming = false)

        internal fun parseIncoming(bytes: ByteArray): FeatureFrame = parse(bytes, incoming = true)

        private fun parse(bytes: ByteArray, incoming: Boolean): FeatureFrame {
            val header = FeatureHeader.parse(bytes)
            require(bytes.size == header.size)
            return FeatureFrame(header, bytes.copyOfRange(12, bytes.size), incoming)
        }
    }
}

internal fun FeatureFind.encode(): ByteArray {
    require(mode in 1..3 && durationSec in 1..10)
    return bytes(mode, durationSec)
}
internal fun FeatureBattery.encode(): ByteArray {
    require((level == null || level in 0..100) && (charging in 0..3 || charging == 255))
    return bytes(level ?: 255, charging, externalPower?.let { if (it) 1 else 0 } ?: 255)
}
internal fun FeatureNotification.encode(): ByteArray {
    require(notificationId in 1..0xffffffffL && category in 0..4)
    val from = source?.let(::encodeUtf8) ?: byteArrayOf()
    val message = summary?.let(::encodeUtf8) ?: byteArrayOf()
    require(from.size <= 24 && message.size <= 96)
    val flags = (if (source != null) 1 else 0) or (if (summary != null) 2 else 0)
    return littleEndian(notificationId, 4) + bytes(category, flags, from.size, message.size) + from + message
}
internal fun FeatureClipboard.encode(): ByteArray {
    part?.let {
        return bytes(1) + littleEndian(it.id, 4) + littleEndian(it.total.toLong(), 2) +
            littleEndian(it.offset.toLong(), 2) + it.data
    }
    val value = encodeUtf8(text)
    require(value.size in 1..125)
    return bytes(0) + littleEndian(value.size.toLong(), 2) + value
}
internal fun FeatureQuietState.encode(): ByteArray {
    require(focusStatus in 0..2 && source in 0..3)
    return bytes(if (quietEnabled) 1 else 0, focusStatus, source,
        (if (applyWatchDnd) 1 else 0) or (if (shortcutTriggered) 2 else 0) or (if (workMode) 4 else 0) or
            (if (sleepPowerSaving) 8 else 0))
}
internal fun FeatureQuietAck.encode() = bytes(status.wire, if (effectiveQuietEnabled) 1 else 0)
internal fun FeatureStatus.encode() = bytes(wire)

internal fun decodeUtf8(bytes: ByteArray, offset: Int, length: Int) = try {
    Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes, offset, length)).toString()
} catch (error: CharacterCodingException) {
    throw IllegalArgumentException("Invalid UTF-8", error)
}

private fun encodeUtf8(text: String) = try {
    val buffer = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text))
    ByteArray(buffer.remaining()).also { buffer.get(it) }
} catch (error: CharacterCodingException) {
    throw IllegalArgumentException("Invalid Unicode text", error)
}

object FeatureNegotiation {
    fun hello(supported: Long, versions: Int = 1): ByteArray {
        require(versions in 0..65535 && supported in 0..0xffffffffL)
        return littleEndian(versions.toLong(), 2) + littleEndian(supported, 4)
    }

    fun ready(hello: ByteArray, supported: Long): ByteArray {
        require(hello.size == 6 && hello.le(0, 2) and 1L != 0L)
        val agreed = hello.le(2, 4) and supported and FeatureMask.ALL
        require(agreed != 0L)
        return bytes(1) + littleEndian(agreed, 4)
    }

    fun agreed(ready: ByteArray, offered: Long): Long {
        require(ready.size == 5 && ready.u8(0) == 1)
        return ready.le(1, 4).also { require(it != 0L && it and (offered and FeatureMask.ALL) == it) }
    }
}

class FeatureReceiveSequence {
    var next = 1L
        private set

    fun expects(header: FeatureHeader) = !header.type.handshake && header.sequence == next
    fun advance() { next++ }
}

internal object FeatureLink {
    const val ATT_INSUFFICIENT_RESOURCES = 0x11
    const val RETRY_MS = 250L
    const val DEADLINE_MS = 6_000L
    const val REQUEST_MS = 5_000L
    const val TRANSFER_MS = 6_000L
    const val BATTERY_INTERVAL_MS = 30_000L
    const val FAST_BATTERY_INTERVAL_MS = 3_000L

    fun batteryIntervalMs(agreed: Long) =
        if (agreed and FeatureMask.FAST_WATCH_BATTERY != 0L) FAST_BATTERY_INTERVAL_MS else BATTERY_INTERVAL_MS

    fun retryableAttStatus(status: Int) = status == ATT_INSUFFICIENT_RESOURCES || status == 0x84
}

class FeatureFragments {
    var deadline: Long? = null
        private set
    private var frame = ByteArray(0)
    private var index = 0
    private var written = 0

    fun append(value: ByteArray, now: Long, admit: (FeatureHeader) -> Unit): ByteArray? =
        append(value, now, false, admit)

    fun append(value: ByteArray, now: Long, wideClipboard: Boolean, admit: (FeatureHeader) -> Unit): ByteArray? {
        if (wideClipboard && index == 0 && value.size in 21..141 && value.u8(0) == 0) {
            val header = FeatureHeader.parse(value, 1)
            require(header.type == FeatureFrameType.CLIPBOARD_PUSH && value.size == header.size + 1)
            admit(header)
            return value.copyOfRange(1, value.size)
        }
        require(index <= 7 && value.size in 2..20 && value[0].toInt() == index)
        if (index == 0) {
            val header = FeatureHeader.parse(value, 1)
            require(value.size == 1 + minOf(19, header.size))
            admit(header)
            frame = ByteArray(header.size)
            deadline = now + FeatureLink.TRANSFER_MS
        }
        require(now < checkNotNull(deadline) && value.size == 1 + minOf(19, frame.size - written))
        value.copyInto(frame, written, 1)
        written += value.size - 1
        index++
        if (written != frame.size) return null
        val complete = frame
        frame = ByteArray(0)
        deadline = null
        index = 0
        written = 0
        return complete
    }

    companion object {
        fun value(frame: ByteArray, index: Int): ByteArray {
            require(index in 0..7 && index * 19 < frame.size)
            val start = index * 19
            return byteArrayOf(index.toByte()) + frame.copyOfRange(start, minOf(start + 19, frame.size))
        }

        fun ack(index: Int): ByteArray {
            require(index in 0..7)
            return byteArrayOf(0xff.toByte(), index.toByte())
        }
    }
}

internal class FeatureBucket(private val capacity: Double, private val rate: Double) {
    private var tokens = capacity
    private var updated: Long? = null

    fun allows(amount: Int, now: Long): Boolean {
        updated?.let { tokens = minOf(capacity, tokens + (now - it).coerceAtLeast(0L) * rate / 1000) }
        updated = now
        return tokens + 1e-9 >= amount
    }

    fun consume(amount: Int) {
        tokens = (tokens - amount).coerceAtLeast(0.0)
    }
}

class FeatureLimits {
    private val overallFrames = FeatureBucket(8.0, 6.0)
    private val overallBytes = FeatureBucket(768.0, 512.0)
    private val handshakeFrames = FeatureBucket(4.0, 1.0)
    private val handshakeBytes = FeatureBucket(256.0, 64.0)
    private var batteryFrames = FeatureBucket(1.0, 1.0 / 30)
    private var batteryBytes = FeatureBucket(15.0, 15.0 / 30)
    private val operations = FeatureBucket(1.0, 8.0)
    private val valueBytes = FeatureBucket(20.0, 160.0)

    fun resetBattery(intervalMs: Long) {
        val interval = intervalMs / 1000.0
        batteryFrames = FeatureBucket(1.0, 1.0 / interval)
        batteryBytes = FeatureBucket(15.0, 15.0 / interval)
    }

    fun frame(header: FeatureHeader, now: Long): Boolean {
        val battery = header.type == FeatureFrameType.BATTERY
        val costs = arrayOf(overallFrames to 1, overallBytes to header.size)
        return when {
            battery -> take(*costs, batteryFrames to 1, batteryBytes to header.size, now = now)
            header.type.handshake -> take(*costs, handshakeFrames to 1, handshakeBytes to header.size, now = now)
            else -> take(*costs, now = now)
        }
    }

    // The frame bucket still accounts for every payload byte.
    fun att(size: Int, now: Long, wideClipboard: Boolean = false) =
        take(operations to 1, valueBytes to (if (wideClipboard) minOf(20, size) else size), now = now)

    private fun take(vararg costs: Pair<FeatureBucket, Int>, now: Long): Boolean {
        if (!costs.all { (bucket, amount) -> bucket.allows(amount, now) }) return false
        costs.forEach { (bucket, amount) -> bucket.consume(amount) }
        return true
    }
}

internal class FeatureSendCursor {
    var index = 0
        private set

    fun advance(frameSize: Int): Boolean {
        index++
        return index * 19 >= frameSize
    }
}

internal class FeatureTxQueue<T> {
    private val items = ArrayDeque<T>()
    private var priorityCount = 0
    val first: T? get() = items.firstOrNull()

    fun hasRoom(inFlight: Boolean) = items.size + (if (inFlight) 1 else 0) < 8

    fun offer(
        item: T,
        priority: Boolean = false,
        inFlight: Boolean = false,
        evictMatch: ((T) -> Boolean)? = null,
        onEvict: ((T) -> Unit)? = null
    ): Boolean {
        if (!hasRoom(inFlight)) {
            val index = items.indexOfFirst(evictMatch ?: return false)
            if (index < 0) return false
            val evicted = items.removeAt(index)
            if (index < priorityCount) priorityCount--
            onEvict?.invoke(evicted)
        }
        if (priority) {
            items.add(priorityCount, item)
            priorityCount++
        } else {
            items.addLast(item)
        }
        return true
    }

    fun removeFirst() {
        items.removeFirst()
        if (priorityCount > 0) priorityCount--
    }

    fun clear() {
        items.clear()
        priorityCount = 0
    }
}

internal class FeatureRequests<T> {
    data class Pending<T>(val reply: FeatureFrameType, val completion: T, var deadline: Long? = null)
    private val pending = mutableMapOf<Int, Pending<T>>()
    private var next = 1
    val deadline: Long? get() = pending.values.mapNotNull { it.deadline }.minOrNull()

    fun reserve(reply: FeatureFrameType, completion: T): Int? {
        repeat(65535) {
            val id = next
            next = if (next == 65535) 1 else next + 1
            if (pending.putIfAbsent(id, Pending(reply, completion)) == null) return id
        }
        return null
    }

    fun sent(id: Int, now: Long) { pending[id]?.deadline = now + FeatureLink.REQUEST_MS }
    fun remove(id: Int): T? = pending.remove(id)?.completion
    fun match(id: Int, reply: FeatureFrameType): T? {
        val request = pending[id] ?: return null
        return if (request.reply == reply && request.deadline != null) remove(id) else null
    }

    fun expire(now: Long): List<T> = pending.filterValues { it.deadline?.let { end -> now >= end } == true }
        .keys.mapNotNull(::remove)

    fun clear(): List<T> = pending.values.map { it.completion }.also { pending.clear(); next = 1 }
}
