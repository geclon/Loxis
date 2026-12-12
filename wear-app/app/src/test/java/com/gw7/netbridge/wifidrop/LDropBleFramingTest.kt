package com.gw7.netbridge.wifidrop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LDropBleFramingTest {
    @Test
    fun readsSplitAndCoalescedFramesIncludingEmptyPayload() {
        val ping = LDropBleFraming.encodeFrame(LDropBleFraming.PING, 0x10203040)
        assertArrayEquals(byteArrayOf(76, 68, 1, 6, 16, 32, 48, 64, 0, 0, 0, 0), ping)
        val body = ByteArray(BLE_DROP_CHUNK_SIZE) { it.toByte() }
        val response = LDropBleFraming.encodeFrame(LDropBleFraming.HTTP_RESP, 2, body)
        val reader = LDropBleFrameReader()
        val frames = (ping + response + ping).asList().chunked(71).flatMap { reader.feed(it.toByteArray()) }
        assertEquals(listOf(0x10203040, 2, 0x10203040), frames.map { it.requestId })
        assertArrayEquals(body, frames[1].payload)
    }

    @Test
    fun preservesHttpTargetHeadersAndBinaryBody() {
        val body = byteArrayOf(0, -1, 17, 9)
        val headers = mapOf("X-Transfer-Offset" to "10")
        val req = LDropBleFraming.decodeHttpRequest(
            LDropBleFraming.encodeHttpRequest("PUT", "/api/v1/fs/upload/chunk?transferId=abc", headers, body))
        assertEquals("PUT", req.method)
        assertEquals("/api/v1/fs/upload/chunk?transferId=abc", req.url)
        assertEquals("10", req.headers["x-transfer-offset"])
        assertArrayEquals(body, req.body)
        val response = LDropBleFraming.decodeHttpResponse(LDropBleFraming.encodeHttpResponse(409, headers, body))
        assertEquals(409, response.statusCode)
        assertEquals("10", response.headers["X-Transfer-Offset"])
        assertArrayEquals(body, response.body)
    }

    @Test(expected = IOException::class)
    fun rejectsBadMagic() {
        LDropBleFrameReader().feed(LDropBleFraming.encodeFrame(LDropBleFraming.PING, 0).apply { this[0] = 0 })
    }

    @Test(expected = IOException::class)
    fun rejectsBadVersion() {
        LDropBleFrameReader().feed(LDropBleFraming.encodeFrame(LDropBleFraming.PING, 0).apply { this[2] = 2 })
    }

    @Test(expected = IOException::class)
    fun rejectsOversizeBeforeAllocatingPayload() {
        val header = LDropBleFraming.encodeFrame(LDropBleFraming.PING, 0)
        ByteBuffer.wrap(header).putInt(8, BLE_DROP_MAX_FRAME_PAYLOAD + 1)
        LDropBleFrameReader().feed(header)
    }
}
