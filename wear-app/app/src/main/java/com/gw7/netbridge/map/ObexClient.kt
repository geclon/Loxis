package com.gw7.netbridge.map

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.UUID

internal class ObexResponseException(val operation: String, val code: Int) :
    IOException("OBEX $operation failed (0x${code.toString(16)})")

internal class ObexClient(input: InputStream, private val output: OutputStream) {
    private data class Packet(val code: Int, val payload: ByteArray)
    private data class Header(val id: Int, val value: ByteArray)

    private val input = DataInputStream(input)
    private var localMax = 0
    private var packetLimit = 0
    private var connectionId = byteArrayOf()

    fun connect(targetUuid: ByteArray, localMaxPacket: Int = 0x4000) {
        check(packetLimit == 0)
        require(targetUuid.size == 16 && localMaxPacket in 255..65535)
        localMax = localMaxPacket
        val response = exchange(0x80, byteArrayOf(0x10, 0) + uint16(localMax) + header(0x46, targetUuid))
        expect("CONNECT", response, OK)
        if (response.payload.size < 4) throw IOException("Short OBEX CONNECT response")
        val peerMax = readUInt16(response.payload, 2)
        if (peerMax < 255) throw IOException("Invalid OBEX peer packet limit: $peerMax")
        connectionId = headers(response.payload, 4).firstOrNull { it.id == CONNECTION_ID }
            ?.let { byteArrayOf(CONNECTION_ID.toByte()) + it.value } ?: byteArrayOf()
        packetLimit = minOf(localMax, peerMax)
    }

    fun setPath(folderName: String?, flags: Byte = 0x02) {
        check(packetLimit > 0)
        expect("SETPATH", exchange(0x85, byteArrayOf(flags, 0) + connectionId + name(folderName.orEmpty())), OK)
    }

    fun put(type: String, name: String, appParams: ByteArray, payload: ByteArray) {
        check(packetLimit > 0)
        var prefix = requestHeaders(type, name, appParams)
        var offset = 0
        while (true) {
            val capacity = packetLimit - 6 - prefix.size
            if (capacity < 0 || (capacity == 0 && offset < payload.size)) {
                expect("PUT", exchange(0x02, prefix), CONTINUE)
                prefix = connectionId
                continue
            }
            val count = minOf(capacity, payload.size - offset)
            val end = offset + count
            val final = end == payload.size
            val body = header(if (final) END_OF_BODY else BODY, payload.copyOfRange(offset, end))
            val response = exchange(if (final) 0x82 else 0x02, prefix + body)
            expect("PUT", response, if (final) OK else CONTINUE)
            if (final) return
            offset = end
            prefix = connectionId
        }
    }

    fun get(type: String, name: String, appParams: ByteArray): ByteArray {
        check(packetLimit > 0)
        val body = ByteArrayOutputStream()
        var request = requestHeaders(type, name, appParams)
        repeat(MAX_GET_PACKETS) {
            val response = exchange(0x83, request)
            if (response.code != CONTINUE) expect("GET", response, OK)
            for ((id, value) in headers(response.payload, 0)) {
                if (id == BODY || id == END_OF_BODY) {
                    if (value.size > MAX_GET_BYTES - body.size()) throw IOException("OBEX GET body too large")
                    body.write(value)
                }
            }
            if (response.code == OK) return body.toByteArray()
            request = connectionId
        }
        throw IOException("Too many OBEX GET packets")
    }

    fun disconnect() {
        if (packetLimit == 0) return
        try {
            expect("DISCONNECT", exchange(0x81, connectionId), OK)
        } finally {
            packetLimit = 0
            connectionId = byteArrayOf()
        }
    }

    private fun requestHeaders(type: String, name: String, appParams: ByteArray): ByteArray =
        connectionId + header(0x42, type.trimEnd('\u0000').encodeToByteArray() + byteArrayOf(0)) +
            name(name) + if (appParams.isEmpty()) byteArrayOf() else header(0x4C, appParams)

    private fun exchange(opcode: Int, payload: ByteArray): Packet {
        val size = payload.size + 3
        if (size > (if (packetLimit == 0) localMax else packetLimit)) {
            throw IOException("OBEX request exceeds packet limit")
        }
        output.write(byteArrayOf(opcode.toByte()) + uint16(size) + payload)
        output.flush()
        val code = input.readUnsignedByte()
        val length = input.readUnsignedShort()
        if (length !in 3..localMax) throw IOException("Invalid OBEX packet length: $length")
        val data = ByteArray(length - 3)
        input.readFully(data)
        return Packet(code, data)
    }

    private fun headers(data: ByteArray, start: Int): List<Header> = buildList {
        var offset = start
        while (offset < data.size) {
            val id = data[offset].toInt() and 0xFF
            val variable = id ushr 6 < 2
            val prefixSize = if (variable) 3 else 1
            val remaining = data.size - offset
            if (remaining < prefixSize) throw IOException("Truncated OBEX header")
            val length = if (variable) readUInt16(data, offset + 1) else if (id ushr 6 == 2) 2 else 5
            if (length !in prefixSize..remaining) throw IOException("Invalid OBEX header length: $length")
            add(Header(id, data.copyOfRange(offset + prefixSize, offset + length)))
            offset += length
        }
    }

    private fun expect(operation: String, response: Packet, expected: Int) {
        if (response.code != expected) throw ObexResponseException(operation, response.code)
    }

    companion object {
        private const val CONTINUE = 0x90
        private const val OK = 0xA0
        private const val CONNECTION_ID = 0xCB
        private const val BODY = 0x48
        private const val END_OF_BODY = 0x49
        private const val MAX_GET_BYTES = 16 * 1024 * 1024
        private const val MAX_GET_PACKETS = 65_536

        private fun name(value: String) = header(
            0x01, if (value.isEmpty()) byteArrayOf() else (value + '\u0000').toByteArray(Charsets.UTF_16BE)
        )

        private fun header(id: Int, value: ByteArray) =
            byteArrayOf(id.toByte()) + uint16(value.size + 3) + value

        private fun uint16(value: Int): ByteArray {
            require(value in 0..65535)
            return byteArrayOf((value ushr 8).toByte(), value.toByte())
        }

        private fun readUInt16(bytes: ByteArray, offset: Int) =
            ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
    }
}

internal fun UUID.toObexBytes(): ByteArray = ByteBuffer.allocate(16)
    .putLong(mostSignificantBits).putLong(leastSignificantBits).array()
