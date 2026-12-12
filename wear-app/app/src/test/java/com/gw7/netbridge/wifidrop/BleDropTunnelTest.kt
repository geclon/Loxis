package com.gw7.netbridge.wifidrop

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class BleDropTunnelTest {
    @Test(expected = BleSysProxyUnavailableException::class)
    fun failsWithoutBluetoothNetworkBeforeCreatingADefaultSocket() {
        BleDropTunnelClient(null, "token", "watch", false, false, { error("Unexpected request") }).use { it.connect() }
    }

    @Test
    fun exchangesRequestsInBothDirectionsAndCancelsInterruptedOutboundRequest() {
        val loopback = InetAddress.getLoopbackAddress()
        val bursts = AtomicInteger()
        val secondReceived = java.util.concurrent.CountDownLatch(1)
        val inboundStarted = java.util.concurrent.CountDownLatch(1)
        val inboundInterrupted = java.util.concurrent.CountDownLatch(1)
        ServerSocket(0, 1, loopback).use { listener ->
            val phone = FutureTask(Callable {
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val peer = Peer(socket)
                    val hello = peer.receive()
                    assertEquals(LDropBleFraming.HELLO, hello.type)
                    val metadata = JSONObject(hello.payload.decodeToString())
                    assertEquals("token", metadata.getString("token"))
                    assertEquals(BLE_DROP_CHUNK_SIZE, metadata.getInt("chunkSize"))
                    assertTrue(metadata.getBoolean("hasMediaAccess"))
                    assertFalse(metadata.getBoolean("hasAllFilesAccess"))
                    peer.send(LDropBleFraming.HELLO_ACK, 0, """{"ok":true}""".encodeToByteArray())
                    val request = peer.receive()
                    assertEquals(LDropBleFraming.HTTP_REQ, request.type)
                    assertEquals(2, request.requestId)
                    assertEquals("/api/v1/transfers/offer?q=1", LDropBleFraming.decodeHttpRequest(request.payload).url)
                    peer.send(LDropBleFraming.HTTP_REQ, 1, LDropBleFraming.encodeHttpRequest(
                        "GET", "/api/v1/fs/meta?path=notes.txt", mapOf("Authorization" to "Bearer token"), ByteArray(0)))
                    val inboundResponse = peer.receive()
                    assertEquals(LDropBleFraming.HTTP_RESP, inboundResponse.type)
                    assertEquals(1, inboundResponse.requestId)
                    assertEquals(202, LDropBleFraming.decodeHttpResponse(inboundResponse.payload).statusCode)
                    peer.send(LDropBleFraming.HTTP_RESP, 2,
                        LDropBleFraming.encodeHttpResponse(200, emptyMap(), byteArrayOf(8)))
                    val blockedRequest = peer.receive()
                    assertEquals(4, blockedRequest.requestId)
                    secondReceived.countDown()
                    val cancel = peer.receive()
                    assertEquals(LDropBleFraming.CANCEL, cancel.type)
                    assertEquals(4, cancel.requestId)
                    peer.send(LDropBleFraming.HTTP_REQ, 3,
                        LDropBleFraming.encodeHttpRequest("GET", "/slow", emptyMap(), ByteArray(0)))
                    assertTrue(inboundStarted.await(5, TimeUnit.SECONDS))
                    peer.send(LDropBleFraming.CANCEL, 3, ByteArray(0))
                    assertTrue(inboundInterrupted.await(5, TimeUnit.SECONDS))
                    peer.send(LDropBleFraming.PING, 9, byteArrayOf(7))
                    val pong = peer.receive()
                    assertEquals(LDropBleFraming.PONG, pong.type)
                    assertEquals(9, pong.requestId)
                    assertArrayEquals(byteArrayOf(7), pong.payload)
                }
            })
            thread(isDaemon = true) { phone.run() }
            BleDropTunnelClient(null, "token", "watch", false, true, { request ->
                if (request.url == "/slow") {
                    inboundStarted.countDown()
                    try {
                        java.util.concurrent.CountDownLatch(1).await(10, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        inboundInterrupted.countDown()
                    }
                } else {
                    assertEquals("Bearer token", request.headers["authorization"])
                    assertEquals("/api/v1/fs/meta?path=notes.txt", request.url)
                }
                WifiWatchFileServer.InProcessResponse(202, emptyMap(), ByteArray(0))
            }, onBleTransferActive = { bursts.incrementAndGet() },
                socketFactory = { Socket(loopback, listener.localPort) }).use { client ->
                client.connect()
                val response = client.execute(HttpRequest("POST", "http://phone/api/v1/transfers/offer?q=1"))
                assertArrayEquals(byteArrayOf(8), response.body)
                // The peer observes the second request before asking the caller to interrupt it.
                val exit = FutureTask(Callable {
                    try {
                        client.execute(HttpRequest("GET", "/api/v1/fs/list"))
                        false
                    } catch (_: InterruptedIOException) {
                        Thread.currentThread().isInterrupted
                    }
                })
                val caller = thread(isDaemon = true) { exit.run() }
                assertTrue(secondReceived.await(5, TimeUnit.SECONDS))
                caller.interrupt()
                assertTrue(exit.get(5, TimeUnit.SECONDS))
                phone.get(5, TimeUnit.SECONDS)
                assertEquals(1, bursts.get())
            }
        }
    }

    private class Peer(private val socket: Socket) {
        private val reader = LDropBleFrameReader()
        private val ready = ArrayDeque<LDropBleFrame>()
        private val buffer = ByteArray(4096)
        fun receive(): LDropBleFrame {
            while (ready.isEmpty()) {
                val count = socket.getInputStream().read(buffer)
                check(count >= 0) { "Tunnel closed before the expected frame" }
                ready.addAll(reader.feed(buffer, length = count))
            }
            return ready.removeFirst()
        }

        fun send(type: Byte, id: Int, payload: ByteArray) {
            socket.getOutputStream().write(LDropBleFraming.encodeFrame(type, id, payload))
        }
    }
}
