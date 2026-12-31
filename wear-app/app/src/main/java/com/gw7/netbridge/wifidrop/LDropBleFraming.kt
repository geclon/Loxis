package com.gw7.netbridge.wifidrop

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer

const val BLE_DROP_LOOPBACK_HOST = "198.18.0.254"
const val BLE_DROP_LOOPBACK_PORT = 8098
const val BLE_DROP_CHUNK_SIZE = 32_768
const val BLE_DROP_MAX_FRAME_PAYLOAD = 524_288
private const val HEADER_SIZE = 12

data class LDropBleFrame(val type: Byte, val requestId: Int, val payload: ByteArray)

object LDropBleFraming {
    const val HELLO: Byte = 1
    const val HELLO_ACK: Byte = 2
    const val HTTP_REQ: Byte = 3
    const val HTTP_RESP: Byte = 4
    const val CANCEL: Byte = 5
    const val PING: Byte = 6
    const val PONG: Byte = 7

    fun encodeFrame(type: Byte, requestId: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        if (payload.size > BLE_DROP_MAX_FRAME_PAYLOAD) throw IOException("BLE Drop frame payload is too large")
        return ByteBuffer.allocate(HEADER_SIZE + payload.size)
            .put('L'.code.toByte()).put('D'.code.toByte()).put(1).put(type)
            .putInt(requestId).putInt(payload.size).put(payload).array()
    }

    fun encodeHttpRequest(method: String, target: String, headers: Map<String, String>, body: ByteArray): ByteArray =
        encodeHttp(JSONObject().put("method", method).put("target", target).put("headers", JSONObject(headers)), body)

    fun decodeHttpRequest(payload: ByteArray): HttpRequest = decodeHttp(payload) { meta, body ->
        HttpRequest(meta.getString("method"), meta.getString("target"), headers(meta), body)
    }

    fun encodeHttpResponse(statusCode: Int, headers: Map<String, String>, body: ByteArray): ByteArray =
        encodeHttp(JSONObject().put("statusCode", statusCode).put("headers", JSONObject(headers)), body)

    fun decodeHttpResponse(payload: ByteArray): HttpResponse = decodeHttp(payload) { meta, body ->
        HttpResponse(meta.getInt("statusCode"), headers(meta), body)
    }

    private fun headers(meta: JSONObject): Map<String, String> = meta.getJSONObject("headers").let { headers ->
        headers.keys().asSequence().associateWith { headers.getString(it) }
    }

    private fun encodeHttp(meta: JSONObject, body: ByteArray): ByteArray {
        val json = meta.toString().encodeToByteArray()
        if (4L + json.size + body.size > BLE_DROP_MAX_FRAME_PAYLOAD) throw IOException("BLE Drop HTTP payload is too large")
        return ByteBuffer.allocate(4 + json.size + body.size).putInt(json.size).put(json).put(body).array()
    }

    private inline fun <T> decodeHttp(payload: ByteArray, decode: (JSONObject, ByteArray) -> T): T {
        if (payload.size !in 4..BLE_DROP_MAX_FRAME_PAYLOAD) throw IOException("Invalid BLE Drop HTTP payload size")
        val length = ByteBuffer.wrap(payload).int
        if (length !in 1..payload.size - 4) throw IOException("Invalid BLE Drop HTTP metadata size")
        return try {
            decode(JSONObject(payload.decodeToString(4, 4 + length, throwOnInvalidSequence = true)),
                payload.copyOfRange(4 + length, payload.size))
        } catch (failure: JSONException) {
            throw IOException("Invalid BLE Drop HTTP metadata", failure)
        }
    }
}

class LDropBleFrameReader {
    private val header = ByteBuffer.allocate(HEADER_SIZE)
    private var body: ByteBuffer? = null
    private var type: Byte = 0
    private var requestId = 0

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): List<LDropBleFrame> {
        val input = ByteBuffer.wrap(bytes, offset, length)
        return buildList {
            while (input.hasRemaining()) {
                if (body == null) {
                    copy(input, header)
                    if (header.hasRemaining()) break
                    header.flip()
                    if (header.get() != 'L'.code.toByte() || header.get() != 'D'.code.toByte() ||
                        header.get() != 1.toByte()) throw IOException("Invalid BLE Drop frame magic or version")
                    type = header.get()
                    requestId = header.int
                    val payloadSize = header.int
                    if (payloadSize !in 0..BLE_DROP_MAX_FRAME_PAYLOAD) throw IOException("Invalid BLE Drop frame payload size")
                    header.clear()
                    body = ByteBuffer.allocate(payloadSize)
                }
                val payload = checkNotNull(body)
                copy(input, payload)
                if (!payload.hasRemaining()) {
                    add(LDropBleFrame(type, requestId, payload.array()))
                    body = null
                }
            }
        }
    }

    private fun copy(source: ByteBuffer, destination: ByteBuffer) {
        val limit = source.limit()
        source.limit(source.position() + minOf(source.remaining(), destination.remaining()))
        destination.put(source)
        source.limit(limit)
    }
}
