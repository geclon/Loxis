package com.gw7.netbridge

enum class LinkPowerGear(val wire: Int, val androidPriority: Int) {
    ACTIVE_BURST(0, 1), // BluetoothGatt.CONNECTION_PRIORITY_HIGH
    INTERACTIVE_BALANCED(1, 0), // BluetoothGatt.CONNECTION_PRIORITY_BALANCED
    DOZE_SLEEP(2, 2) // BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
}

enum class LinkPowerType(val wire: Int, internal val bodySize: Int) {
    HELLO(1, 1), CAPS(2, 1), INTENT(3, 1), ACK(4, 2), OBS(5, 8), WAKE(6, 1)
}

enum class LinkPowerReason(val wire: Int) {
    INIT(0), SCREEN_ON(1), SCREEN_OFF(2), DOZE_IDLE(3), V1_TRAFFIC(4), ANCS(5), AMS_MEDIA(6),
    CLASSIC_RFCOMM(7), CALL(8), USER_ACTION(9), IDLE_TIMEOUT(10), RECOVERY_FALLBACK(11), ROLLBACK(12)
}

enum class LinkPowerAckResult(val wire: Int) {
    ACCEPTED(0), REJECTED_EPOCH(1), REJECTED_UNSUPPORTED(2), BUSY(3)
}

sealed class LinkPowerBody(val type: LinkPowerType) {
    data class Hello(val flags: Int) : LinkPowerBody(LinkPowerType.HELLO)
    data class Caps(val flags: Int) : LinkPowerBody(LinkPowerType.CAPS)
    data class Intent(val reason: LinkPowerReason) : LinkPowerBody(LinkPowerType.INTENT)
    data class Ack(val ackedType: LinkPowerType, val result: LinkPowerAckResult) : LinkPowerBody(LinkPowerType.ACK)
    data class Obs(
        val source: Int,
        val status: Int,
        val intervalUnits: Int,
        val peripheralLatency: Int,
        val timeoutUnits: Int
    ) : LinkPowerBody(LinkPowerType.OBS)
    data class Wake(val reason: LinkPowerReason) : LinkPowerBody(LinkPowerType.WAKE)
}

data class LinkPowerFrame(val gear: LinkPowerGear, val epoch: Long, val seq: Int, val body: LinkPowerBody) {
    val magic: Byte get() = LinkPowerProtocol.MAGIC
    val version: Byte get() = LinkPowerProtocol.VERSION
    val type: LinkPowerType get() = body.type
}

object LinkPowerProtocol {
    const val MAGIC: Byte = -41
    const val VERSION: Byte = 1
    const val HEADER_SIZE = 10

    const val FLAG_ADAPTIVE_CONTROL_V1 = 0x01
    const val FLAG_RAW_OBSERVATION = 0x02
    const val FLAG_ADAPTIVE_BALANCED = 0x04
    const val FLAG_ADAPTIVE_SLEEP = 0x08
    const val FLAG_SLEEP_HIGH_LATENCY = 0x10
    internal const val FLAG_FEATURE_REPROBE = 0x20

    const val OBS_SOURCE_UNKNOWN = 0
    const val OBS_SOURCE_CONNECTION_UPDATED = 1
    const val OBS_SOURCE_RTT = 2
    const val UNKNOWN_LATENCY = 0xffff

    fun encode(frame: LinkPowerFrame): ByteArray {
        require(frame.epoch in 1..0xffffffffL)
        require(frame.seq in 0..0xffff)
        require(frame.type != LinkPowerType.WAKE || frame.gear == LinkPowerGear.ACTIVE_BURST)

        return ByteArray(HEADER_SIZE + frame.type.bodySize).apply {
            this[0] = frame.magic
            this[1] = frame.version
            this[2] = frame.type.wire.toByte()
            this[3] = frame.gear.wire.toByte()
            writeU32LE(this, 4, frame.epoch)
            writeU16LE(this, 8, frame.seq)
            when (val body = frame.body) {
                is LinkPowerBody.Hello -> this[10] = wireByte(body.flags)
                is LinkPowerBody.Caps -> this[10] = wireByte(body.flags)
                is LinkPowerBody.Intent -> this[10] = body.reason.wire.toByte()
                is LinkPowerBody.Ack -> {
                    this[10] = body.ackedType.wire.toByte()
                    this[11] = body.result.wire.toByte()
                }
                is LinkPowerBody.Obs -> {
                    require(body.source in OBS_SOURCE_UNKNOWN..OBS_SOURCE_RTT)
                    this[10] = wireByte(body.source)
                    this[11] = wireByte(body.status)
                    writeU16LE(this, 12, body.intervalUnits)
                    writeU16LE(this, 14, body.peripheralLatency)
                    writeU16LE(this, 16, body.timeoutUnits)
                }
                is LinkPowerBody.Wake -> this[10] = body.reason.wire.toByte()
            }
        }
    }

    fun decode(bytes: ByteArray): LinkPowerFrame? {
        if (bytes.size < HEADER_SIZE || bytes[0] != MAGIC || bytes[1] != VERSION) return null
        val type = LinkPowerType.entries.firstOrNull { it.wire == readU8(bytes, 2) } ?: return null
        if (bytes.size != HEADER_SIZE + type.bodySize) return null
        val gear = LinkPowerGear.entries.firstOrNull { it.wire == readU8(bytes, 3) } ?: return null
        val epoch = readU32LE(bytes, 4)
        if (epoch == 0L) return null
        val first = readU8(bytes, 10)
        val body = when (type) {
            LinkPowerType.HELLO -> LinkPowerBody.Hello(first)
            LinkPowerType.CAPS -> LinkPowerBody.Caps(first)
            LinkPowerType.INTENT -> LinkPowerBody.Intent(readReason(first) ?: return null)
            LinkPowerType.ACK -> LinkPowerBody.Ack(
                LinkPowerType.entries.firstOrNull { it.wire == first } ?: return null,
                LinkPowerAckResult.entries.firstOrNull { it.wire == readU8(bytes, 11) } ?: return null
            )
            LinkPowerType.OBS -> {
                if (first !in OBS_SOURCE_UNKNOWN..OBS_SOURCE_RTT) return null
                LinkPowerBody.Obs(
                    first, readU8(bytes, 11), readU16LE(bytes, 12), readU16LE(bytes, 14), readU16LE(bytes, 16)
                )
            }
            LinkPowerType.WAKE -> {
                if (gear != LinkPowerGear.ACTIVE_BURST) return null
                LinkPowerBody.Wake(readReason(first) ?: return null)
            }
        }
        return LinkPowerFrame(gear, epoch, readU16LE(bytes, 8), body)
    }

    private fun readReason(wire: Int) = LinkPowerReason.entries.firstOrNull { it.wire == wire }

    private fun wireByte(value: Int): Byte {
        require(value in 0..0xff)
        return value.toByte()
    }

    private fun readU8(bytes: ByteArray, offset: Int) = bytes[offset].toInt() and 0xff

    fun readU16LE(bytes: ByteArray, offset: Int): Int =
        readU8(bytes, offset) or (readU8(bytes, offset + 1) shl 8)

    fun writeU16LE(bytes: ByteArray, offset: Int, value: Int) {
        require(value in 0..0xffff)
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
    }

    fun readU32LE(bytes: ByteArray, offset: Int): Long =
        readU16LE(bytes, offset).toLong() or (readU16LE(bytes, offset + 2).toLong() shl 16)

    fun writeU32LE(bytes: ByteArray, offset: Int, value: Long) {
        require(value in 0..0xffffffffL)
        writeU16LE(bytes, offset, (value and 0xffff).toInt())
        writeU16LE(bytes, offset + 2, (value ushr 16).toInt())
    }
}
