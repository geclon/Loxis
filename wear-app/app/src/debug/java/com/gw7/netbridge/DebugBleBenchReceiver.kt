package com.gw7.netbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class DebugBleBenchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val appContext = context.applicationContext
        val downBytes = intent.byteCount("downBytes", 2_097_152)
        val upBytes = intent.byteCount("upBytes", 524_288)
        val downUrlRaw = intent.getStringExtra("downUrl") ?: "https://speed.cloudflare.com/__down"
        val upUrlRaw = intent.getStringExtra("upUrl") ?: "https://speed.cloudflare.com/__up"
        val probeHost = intent.getStringExtra("probeHost") ?: "www.google.com"
        val delayStartMs = intent.longCount("delayStartMs", 0L)

        lateinit var job: Job
        job = benchScope.launch(start = CoroutineStart.LAZY) {
            val powerManager = appContext.getSystemService(PowerManager::class.java)
            val wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
            try {
                if (delayStartMs > 0L) {
                    Log.i(TAG, "Waiting $delayStartMs ms before starting benchmark")
                    delay(delayStartMs)
                }

                val connectivity = checkNotNull(appContext.getSystemService(ConnectivityManager::class.java))
                val btNetwork = findBluetoothNetwork(connectivity)
                if (btNetwork == null) {
                    Log.e(TAG, "No Bluetooth network available. Benchmark aborted.")
                    return@launch
                }

                val downUri = Uri.parse(downUrlRaw).buildUpon()
                    .appendQueryParameter("bytes", downBytes.toString())
                    .build()
                val downUrl = URL(downUri.toString())
                val upUrl = URL(upUrlRaw)
                val activeTransports = describeActiveTransports(connectivity)

                Log.i(
                    TAG,
                    "Starting on Bluetooth network $btNetwork (activeTransports=$activeTransports, " +
                        "downBytes=$downBytes, upBytes=$upBytes, probeHost=$probeHost)"
                )
                download(btNetwork, downUrl, "Downlink")
                upload(btNetwork, upUrl, upBytes)
                measureLoadedLatency(btNetwork, downUrl, probeHost)
                Log.i(TAG, "Benchmark completed")
            } catch (e: CancellationException) {
                Log.i(TAG, "Bluetooth benchmark cancelled")
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Bluetooth benchmark failed", e)
            } finally {
                activeJob.compareAndSet(job, null)
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                }
            }
        }
        activeJob.getAndSet(job)?.cancel()
        job.start()
    }

    private fun describeActiveTransports(connectivity: ConnectivityManager): String {
        val active = connectivity.activeNetwork ?: return "NONE"
        val caps = connectivity.getNetworkCapabilities(active) ?: return "NONE"
        val transports = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("WIFI")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("BLUETOOTH")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("CELLULAR")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ETHERNET")
        }
        return if (transports.isEmpty()) "OTHER" else transports.joinToString("+")
    }

    @Suppress("DEPRECATION")
    private fun findBluetoothNetwork(connectivity: ConnectivityManager): Network? {
        // The Bluetooth network may be available while Wi-Fi is the default.
        val candidates = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks
        return candidates.distinct().firstOrNull { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@firstOrNull false
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }

    private suspend fun download(network: Network, url: URL, stage: String, onFirstByte: () -> Unit = {}) {
        val startedAt = SystemClock.elapsedRealtimeNanos()
        val dnsStart = SystemClock.elapsedRealtimeNanos()
        network.getAllByName(url.host)
        val dnsMs = elapsedMs(dnsStart)

        val httpStart = SystemClock.elapsedRealtimeNanos()
        network.withHttpConnection(url) { connection ->
            connection.requireHttpSuccess()
            connection.inputStream.use { input ->
                if (input.read() == -1) throw IOException("$stage response body was empty")
                val ttfbMs = elapsedMs(httpStart)
                val bodyStart = SystemClock.elapsedRealtimeNanos()
                onFirstByte()
                val buffer = ByteArray(BUFFER_BYTES)
                var bytes = 1L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count == -1) break
                    bytes += count
                }
                val transferMs = elapsedMs(bodyStart)
                val totalMs = elapsedMs(startedAt)
                val transferKbPerSec = bytes / transferMs.coerceAtLeast(0.001)
                logThroughput(
                    stage,
                    bytes,
                    totalMs,
                    "DNS=${metric(dnsMs)} ms, TTFB=${metric(ttfbMs)} ms, " +
                        "transfer=${metric(transferKbPerSec)} KB/s (${metric(transferKbPerSec * 0.008)} Mbps)"
                )
            }
        }
    }

    private suspend fun upload(network: Network, url: URL, bytes: Int) {
        val startedAt = SystemClock.elapsedRealtimeNanos()
        network.withHttpConnection(url, readTimeoutMs = UPLOAD_READ_TIMEOUT_MS) { connection ->
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setFixedLengthStreamingMode(bytes)
            connection.outputStream.use { output ->
                val buffer = ByteArray(BUFFER_BYTES)
                var remaining = bytes
                while (remaining > 0) {
                    currentCoroutineContext().ensureActive()
                    val count = minOf(remaining, buffer.size)
                    output.write(buffer, 0, count)
                    remaining -= count
                }
            }
            connection.requireHttpSuccess()
            logThroughput("Uplink", bytes.toLong(), elapsedMs(startedAt), "includes HTTP acknowledgement")
        }
    }

    private suspend fun measureLoadedLatency(network: Network, url: URL, probeHost: String) = coroutineScope {
        val firstByte = CompletableDeferred<Unit>()
        val bulk = async { download(network, url, "Latency background download") { firstByte.complete(Unit) } }
        firstByte.await()

        val dnsSamples = mutableListOf<Double>()
        val httpsSamples = mutableListOf<Double>()
        val probeUrl = URL("https://www.google.com/generate_204")
        repeat(PROBE_COUNT) { index ->
            val dnsStart = SystemClock.elapsedRealtimeNanos()
            network.getByName(probeHost)
            val dnsMs = elapsedMs(dnsStart)
            val httpsStart = SystemClock.elapsedRealtimeNanos()
            val httpsMs = network.withHttpConnection(probeUrl) { connection ->
                val status = connection.responseCode
                // HTTP 204 has no body, so response-header arrival is the TTFB measurement.
                val ttfbMs = elapsedMs(httpsStart)
                if (status != HttpURLConnection.HTTP_NO_CONTENT) throw IOException("HTTPS probe returned HTTP $status")
                ttfbMs
            }
            val underLoad = !bulk.isCompleted
            Log.i(
                TAG,
                "Probe ${index + 1}/$PROBE_COUNT: DNS=${metric(dnsMs)} ms, " +
                    "HTTPS TTFB=${metric(httpsMs)} ms, underLoad=$underLoad"
            )
            if (underLoad) {
                dnsSamples.add(dnsMs)
                httpsSamples.add(httpsMs)
            }
        }
        bulk.await()
        if (dnsSamples.size < PROBE_COUNT) {
            Log.w(TAG, "Background download ended early (${dnsSamples.size}/$PROBE_COUNT pairs under load)")
        }
        if (dnsSamples.isNotEmpty()) {
            Log.i(
                TAG,
                "Loaded latency (${dnsSamples.size} pairs): DNS ${latencyStats(dnsSamples)}, " +
                    "HTTPS TTFB ${latencyStats(httpsSamples)}"
            )
        }
    }

    private inline fun <T> Network.withHttpConnection(
        url: URL,
        readTimeoutMs: Int = IO_TIMEOUT_MS,
        use: (HttpURLConnection) -> T
    ): T {
        require(url.protocol == "https" || url.protocol == "http") { "Expected HTTP(S) URL: $url" }
        val connection = openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = IO_TIMEOUT_MS
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept-Encoding", "identity")
            return use(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun HttpURLConnection.requireHttpSuccess() {
        val status = responseCode
        if (status !in 200..299) throw IOException("HTTP $status from ${url.host}")
    }

    @Suppress("DEPRECATION")
    private fun Intent.byteCount(key: String, default: Int): Int {
        val raw = extras?.get(key) ?: return default
        val bytes = raw.toString().toIntOrNull()
        require(bytes != null && bytes > 0) { "$key must be a positive byte count" }
        return bytes
    }

    @Suppress("DEPRECATION")
    private fun Intent.longCount(key: String, default: Long): Long {
        val raw = extras?.get(key) ?: return default
        val value = raw.toString().toLongOrNull()
        require(value != null && value >= 0L) { "$key must be a non-negative integer" }
        return value
    }

    private fun logThroughput(stage: String, bytes: Long, elapsedMs: Double, detail: String) {
        val kbPerSecond = bytes / elapsedMs.coerceAtLeast(0.001)
        Log.i(TAG, "$stage: $bytes bytes in ${metric(elapsedMs)} ms, ${metric(kbPerSecond)} KB/s, " +
            "${metric(kbPerSecond * 0.008)} Mbps ($detail)")
    }

    private fun latencyStats(samples: List<Double>): String {
        val sorted = samples.sorted()
        val p50 = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
        return "p50=${metric(p50)} ms, max=${metric(sorted.last())} ms"
    }

    private fun metric(value: Double): String = String.format(Locale.US, "%.2f", value)

    private fun elapsedMs(startedAt: Long): Double = (SystemClock.elapsedRealtimeNanos() - startedAt) / 1_000_000.0

    private companion object {
        const val ACTION = "com.loxis.wear.DEBUG_BLE_BENCH"
        const val TAG = "GW7BleBench"
        const val WAKE_LOCK_TAG = "Loxis:DebugBleBench"
        const val WAKE_LOCK_TIMEOUT_MS = 240_000L
        const val BUFFER_BYTES = 16_384
        const val IO_TIMEOUT_MS = 20_000
        const val UPLOAD_READ_TIMEOUT_MS = 60_000
        const val PROBE_COUNT = 5
        val benchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val activeJob = AtomicReference<Job?>(null)
    }
}
