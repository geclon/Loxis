package com.gw7.netbridge.wifidrop

import android.bluetooth.BluetoothSocket
import android.net.ConnectivityManager
import android.net.Network
import com.gw7.netbridge.diagnostics.WearDiagnostics
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class BleSysProxyUnavailableException(message: String) : IOException(message)

@Suppress("DEPRECATION")
internal fun findSysProxyBluetoothNetwork(connectivityManager: ConnectivityManager): Network? =
    connectivityManager.allNetworks.firstOrNull { network ->
        WearDiagnostics.isSysProxyNetwork(connectivityManager.getNetworkCapabilities(network))
    }

class BleDropTunnelClient(
    private val connectivityManager: ConnectivityManager?,
    private val token: String,
    private val deviceName: String,
    private val hasAllFilesAccess: Boolean,
    private val hasMediaAccess: Boolean,
    private val inProcessRequestHandler: (HttpRequest) -> WifiWatchFileServer.InProcessResponse,
    private val onActivity: () -> Unit = {},
    private val onBleTransferActive: () -> Unit = {},
    private val socketFactory: (() -> Socket)? = null,
    private val directSocketFactory: (() -> BluetoothSocket)? = null,
    private val directGrant: String? = null
) : WifiDropHttpTransport, AutoCloseable {
    private val closed = AtomicBoolean()
    private val started = AtomicBoolean()
    private val handshake = CompletableFuture<String?>()
    private val nextId = AtomicInteger(2)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<HttpResponse>>()
    private val inbound = ConcurrentHashMap<Int, FutureTask<Unit>>()
    private val workers = ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, ArrayBlockingQueue(8))
    private val outbound = ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS, ArrayBlockingQueue(16))
    private val writeLock = Any()
    private val directWriteDeadline = if (directSocketFactory != null)
        ScheduledThreadPoolExecutor(1) { task -> Thread(task, "L Drop direct write deadline").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true } else null
    private val lastBurst = AtomicLong(Long.MIN_VALUE)
    @Volatile private var socket: Socket? = null
    @Volatile private var directSocket: BluetoothSocket? = null

    val isConnected: Boolean
        get() = handshake.isDone && !handshake.isCompletedExceptionally && !closed.get()

    fun connect(): String? {
        if (!started.compareAndSet(false, true) || closed.get()) throw IOException("BLE Drop tunnel cannot be started")
        try {
            val input: InputStream
            if (directSocketFactory != null) {
                require(!directGrant.isNullOrBlank())
                val connection = directSocketFactory.invoke()
                directSocket = connection
                if (closed.get()) { connection.close(); throw IOException("BLE Drop tunnel is closed") }
                val pending = AtomicBoolean(true)
                // BluetoothSocket.connect() is blocking and has no timeout
                // overload. close() interrupts it even on a stuck platform call.
                val watchdog = thread(name = "L Drop direct connect deadline", isDaemon = true) {
                    try {
                        Thread.sleep(8_000)
                        if (pending.compareAndSet(true, false)) runCatching { connection.close() }
                    } catch (_: InterruptedException) { }
                }
                try {
                    connection.connect()
                    if (!pending.compareAndSet(true, false) || closed.get()) throw IOException("BLE Drop direct connect timed out")
                } finally {
                    pending.set(false)
                    watchdog.interrupt()
                }
                input = connection.inputStream
            } else {
                val connection = socketFactory?.invoke() ?: run {
                    val network = connectivityManager?.let(::findSysProxyBluetoothNetwork)
                        ?: throw BleSysProxyUnavailableException("Bluetooth SysProxy network is unavailable")
                    network.socketFactory.createSocket()
                }
                socket = connection
                if (closed.get()) { connection.close(); throw IOException("BLE Drop tunnel is closed") }
                connection.tcpNoDelay = true
                if (!connection.isConnected) {
                    connection.connect(InetSocketAddress(InetAddress.getByName(BLE_DROP_LOOPBACK_HOST), BLE_DROP_LOOPBACK_PORT), 8_000)
                }
                input = connection.getInputStream()
            }
            thread(name = "L Drop BLE reader", isDaemon = true) { readLoop(input) }
            val hello = JSONObject().put("token", token).put("deviceName", deviceName)
                .put("hasAllFilesAccess", hasAllFilesAccess).put("hasMediaAccess", hasMediaAccess)
                .put("chunkSize", BLE_DROP_CHUNK_SIZE)
            if (directGrant != null) hello.put("directGrant", directGrant)
            send(LDropBleFraming.HELLO, 0, hello.toString().encodeToByteArray())
            return await(handshake, 8)
        } catch (failure: Exception) {
            close()
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("BLE Drop handshake interrupted")
            }
            if (failure is TimeoutException) throw IOException("BLE Drop handshake timed out", failure)
            throw failure
        }
    }

    override fun execute(request: HttpRequest): HttpResponse {
        if (!isConnected) throw IOException("BLE Drop tunnel is disconnected")
        val url = URI(request.url)
        val target = if (url.isAbsolute) url.rawPath + (url.rawQuery?.let { "?$it" } ?: "") else request.url
        val payload = LDropBleFraming.encodeHttpRequest(request.method, target, request.headers, request.body ?: ByteArray(0))
        val id = nextId.getAndUpdate { if (it == Int.MAX_VALUE - 1) 2 else it + 2 }
        val future = CompletableFuture<HttpResponse>()
        pending[id] = future
        var sent = false
        try {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            queueOutbound(LDropBleFraming.HTTP_REQ, id, payload)
            sent = true
            traffic(request.method, target)
            return await(future, 30).also { traffic(request.method, target) }
        } catch (_: InterruptedException) {
            if (sent) runCatching { queueOutbound(LDropBleFraming.CANCEL, id) }
            Thread.currentThread().interrupt()
            throw InterruptedIOException("BLE Drop request interrupted")
        } catch (failure: TimeoutException) {
            if (sent) runCatching { queueOutbound(LDropBleFraming.CANCEL, id) }
            throw IOException("BLE Drop request timed out", failure)
        } finally {
            pending.remove(id, future)
        }
    }

    private fun <T> await(future: CompletableFuture<T>, seconds: Long): T =
        try {
            future.get(seconds, TimeUnit.SECONDS)
        } catch (failure: ExecutionException) {
            throw IOException("BLE Drop peer disconnected or rejected the request", failure.cause)
        }

    private fun queueOutbound(type: Byte, id: Int, payload: ByteArray = ByteArray(0)) {
        try {
            // Keep the request and its cancellation ordered without blocking the interrupted caller.
            outbound.execute {
                try {
                    send(type, id, payload)
                } catch (_: IOException) {
                    close()
                }
            }
        } catch (failure: RejectedExecutionException) {
            close()
            throw IOException("BLE Drop outbound queue is unavailable", failure)
        }
    }

    private fun send(type: Byte, id: Int, body: ByteArray = ByteArray(0)) {
        val frame = LDropBleFraming.encodeFrame(type, id, body)
        synchronized(writeLock) {
            if (closed.get()) throw IOException("BLE Drop tunnel is closed")
            val output = directSocket?.outputStream ?: socket?.getOutputStream() ?: throw IOException("BLE Drop socket is unavailable")
            val deadline = directWriteDeadline?.schedule({ close() }, 15, TimeUnit.SECONDS)
            try {
                output.write(frame)
                output.flush()
            } finally { deadline?.cancel(false) }
        }
    }

    private fun readLoop(input: InputStream) {
        try {
            val reader = LDropBleFrameReader()
            val buffer = ByteArray(BLE_DROP_CHUNK_SIZE)
            while (!closed.get()) {
                val count = input.read(buffer)
                if (count == -1) break
                reader.feed(buffer, length = count).forEach(::dispatch)
            }
        } catch (failure: Exception) {
            handshake.completeExceptionally(failure)
        } finally {
            close()
        }
    }

    private fun dispatch(frame: LDropBleFrame) {
        if (frame.type == LDropBleFraming.HELLO_ACK) {
            val ack = JSONObject(frame.payload.decodeToString())
            if (!ack.optBoolean("ok")) throw IOException("BLE Drop handshake rejected")
            handshake.complete(ack.optString("deviceName").takeIf { it.isNotBlank() })
            return
        }
        if (!isConnected) throw IOException("BLE Drop traffic received before handshake")
        when (frame.type) {
            LDropBleFraming.HTTP_RESP -> pending[frame.requestId]?.complete(LDropBleFraming.decodeHttpResponse(frame.payload))
            LDropBleFraming.HTTP_REQ -> submit(frame)
            LDropBleFraming.CANCEL -> inbound.remove(frame.requestId)?.let {
                it.cancel(true)
                workers.remove(it)
            }
            LDropBleFraming.PING -> send(LDropBleFraming.PONG, frame.requestId, frame.payload)
        }
    }

    private fun submit(frame: LDropBleFrame) {
        // The phone owns the odd request IDs, independently of the watch's outbound requests.
        if (frame.requestId and 1 == 0) throw IOException("Invalid inbound BLE Drop request ID")
        val request = LDropBleFraming.decodeHttpRequest(frame.payload)
        lateinit var task: FutureTask<Unit>
        task = object : FutureTask<Unit>({
            try {
                traffic(request.method, request.url)
                val response = inProcessRequestHandler(request)
                if (!task.isCancelled && !Thread.currentThread().isInterrupted) {
                    val payload = try {
                        LDropBleFraming.encodeHttpResponse(response.status, response.headers, response.body)
                    } catch (_: IOException) {
                        LDropBleFraming.encodeHttpResponse(413, emptyMap(), ByteArray(0))
                    }
                    send(LDropBleFraming.HTTP_RESP, frame.requestId, payload)
                    traffic(request.method, request.url)
                }
            } catch (_: IOException) {
                if (!task.isCancelled && !Thread.currentThread().isInterrupted) close()
            }
        }, Unit) {
            override fun done() {
                inbound.remove(frame.requestId, this)
            }
        }
        if (inbound.putIfAbsent(frame.requestId, task) != null) return
        try {
            workers.execute(task)
        } catch (_: RejectedExecutionException) {
            task.cancel(false)
            send(LDropBleFraming.HTTP_RESP, frame.requestId, LDropBleFraming.encodeHttpResponse(503, emptyMap(), ByteArray(0)))
        }
    }

    private fun traffic(method: String, target: String) {
        // Periodic offer discovery must not keep the session or the power governor active.
        val path = target.substringBefore('?')
        if (method == "GET" && (path.endsWith("/offers") || path.endsWith("/info"))) return
        onActivity()
        val now = System.nanoTime()
        val previous = lastBurst.get()
        if ((previous == Long.MIN_VALUE || now - previous >= TimeUnit.SECONDS.toNanos(3)) &&
            lastBurst.compareAndSet(previous, now) && !closed.get()) onBleTransferActive()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket?.close() }
        runCatching { directSocket?.close() }
        val failure = IOException("BLE Drop tunnel closed")
        handshake.completeExceptionally(failure)
        pending.values.forEach { it.completeExceptionally(failure) }
        inbound.values.forEach { it.cancel(true) }
        workers.shutdownNow()
        outbound.shutdownNow()
        directWriteDeadline?.shutdownNow()
    }
}
