package com.gw7.netbridge.wifidrop

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.nio.file.Files
import kotlin.random.Random

@Suppress("DEPRECATION") // Legacy DNS-SD callbacks also support API 30.
class WifiDropNetworkHelper(context: Context) {
    private val app = context.applicationContext
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val currentNetwork = MutableStateFlow<Network?>(null)
    private val currentEndpoints = MutableStateFlow<List<WifiDropEndpoint>>(emptyList())
    private val currentIpAddress = MutableStateFlow<String?>(null)

    val network = currentNetwork.asStateFlow()
    val endpoints = currentEndpoints.asStateFlow()
    val watchIpAddress = currentIpAddress.asStateFlow()

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val pending = linkedMapOf<String, NsdServiceInfo>()
    private val resolved = linkedMapOf<String, WifiDropEndpoint>()
    private var resolution: NsdManager.ResolveListener? = null
    private var resolvingName: String? = null
    private val serviceCallbacks = mutableMapOf<String, NsdManager.ServiceInfoCallback>()
    private var watchRegistration: NsdManager.RegistrationListener? = null

    // Lifecycle calls and discovery state changes run on the main thread.
    fun start() {
        if (networkCallback != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post {
                    if (networkCallback !== this || currentNetwork.value == network) return@post
                    unregisterWatchService()
                    stopDiscovery()
                    currentIpAddress.value = null
                    currentNetwork.value = network
                    startDiscovery(network)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                val ip = properties.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress }?.hostAddress
                main.post {
                    if (networkCallback === this && currentNetwork.value == network) currentIpAddress.value = ip
                }
            }

            override fun onLost(network: Network) {
                main.post {
                    if (networkCallback !== this || currentNetwork.value != network) return@post
                    currentNetwork.value = null
                    currentIpAddress.value = null
                    unregisterWatchService()
                    stopDiscovery()
                }
            }
        }
        networkCallback = callback
        try {
            connectivity.requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build(),
                callback
            )
        } catch (_: RuntimeException) {
            networkCallback = null
        }
    }

    fun stop() {
        val callback = networkCallback
        networkCallback = null
        currentNetwork.value = null
        currentIpAddress.value = null
        unregisterWatchService()
        stopDiscovery()
        if (callback != null) runCatching { connectivity.unregisterNetworkCallback(callback) }
    }

    private fun startDiscovery(network: Network) {
        multicastLock = runCatching {
            wifi.createMulticastLock("LoxisDrop").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit

            override fun onStartDiscoveryFailed(type: String, code: Int) {
                main.post { if (discovery === this) stopDiscovery() }
            }

            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                main.post {
                    if (discovery !== this ||
                        service.serviceType.trimEnd('.') != WIFI_DROP_SERVICE_TYPE.trimEnd('.')
                    ) return@post
                    if (Build.VERSION.SDK_INT >= 34) {
                        trackService(service)
                    } else {
                        pending[service.serviceName] = service
                        resolveNext(this)
                    }
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                main.post {
                    if (discovery !== this) return@post
                    pending.remove(service.serviceName)
                    if (Build.VERSION.SDK_INT >= 34) untrackService(service.serviceName)
                    if (resolvingName == service.serviceName) resolvingName = null
                    resolved.remove(service.serviceName)
                    currentEndpoints.value = resolved.values.toList()
                }
            }
        }
        discovery = listener
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                nsd.discoverServices(WIFI_DROP_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, network, app.mainExecutor, listener)
            } else {
                nsd.discoverServices(WIFI_DROP_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            }
        } catch (_: RuntimeException) {
            stopDiscovery()
        }
    }

    private fun stopDiscovery() {
        val listener = discovery
        discovery = null
        pending.clear()
        resolved.clear()
        resolvingName = null
        currentEndpoints.value = emptyList()
        if (listener != null) runCatching { nsd.stopServiceDiscovery(listener) }
        if (Build.VERSION.SDK_INT >= 34) {
            serviceCallbacks.keys.toList().forEach(::untrackService)
        }
        multicastLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        multicastLock = null
    }

    @RequiresApi(34)
    private fun trackService(service: NsdServiceInfo) {
        val name = service.serviceName
        if (name in serviceCallbacks) return
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = onServiceInfoCallbackUnregistered()

            override fun onServiceInfoCallbackUnregistered() {
                if (serviceCallbacks[name] !== this) return
                serviceCallbacks.remove(name)
                resolved.remove(name)
                currentEndpoints.value = resolved.values.toList()
            }

            override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                if (serviceCallbacks[name] !== this) return
                val address = serviceInfo.hostAddresses.filterIsInstance<Inet4Address>()
                    .firstOrNull()?.hostAddress
                updateEndpoint(name, address, serviceInfo.port)
            }

            override fun onServiceLost() {
                if (serviceCallbacks[name] === this) updateEndpoint(name, null, 0)
            }
        }
        serviceCallbacks[name] = callback
        try {
            nsd.registerServiceInfoCallback(service, app.mainExecutor, callback)
        } catch (_: RuntimeException) {
            serviceCallbacks.remove(name)
        }
    }

    @RequiresApi(34)
    private fun untrackService(name: String) {
        serviceCallbacks.remove(name)?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
    }

    private fun updateEndpoint(name: String, host: String?, port: Int) {
        if (host != null && port in 1..65535) resolved[name] = WifiDropEndpoint(name, host, port)
        else resolved.remove(name)
        currentEndpoints.value = resolved.values.toList()
    }

    fun registerWatchService(port: Int, deviceName: String) {
        if (watchRegistration != null) return
        val network = currentNetwork.value ?: return
        val info = NsdServiceInfo().apply {
            serviceName = deviceName
            serviceType = WATCH_FS_SERVICE_TYPE
            this.port = port
            if (Build.VERSION.SDK_INT >= 33) this.network = network
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                main.post { if (watchRegistration === this) watchRegistration = null }
            }
        }
        watchRegistration = listener
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: RuntimeException) {
            watchRegistration = null
        }
    }

    fun unregisterWatchService() {
        val listener = watchRegistration ?: return
        watchRegistration = null
        runCatching { nsd.unregisterService(listener) }
    }

    private fun resolveNext(listener: NsdManager.DiscoveryListener) {
        if (resolution != null) return
        val service = pending.values.firstOrNull() ?: return
        val name = service.serviceName
        pending.remove(name)
        resolvingName = name
        val callback = object : NsdManager.ResolveListener {
            override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) = finish(null)

            override fun onServiceResolved(service: NsdServiceInfo) = finish(service)

            private fun finish(service: NsdServiceInfo?) {
                main.post {
                    if (resolution !== this) return@post
                    if (discovery === listener && resolvingName == name && service != null && service.port in 1..65535) {
                        updateEndpoint(name, (service.host as? Inet4Address)?.hostAddress, service.port)
                    }
                    resolution = null
                    resolvingName = null
                    discovery?.let(::resolveNext)
                }
            }
        }
        resolution = callback
        try {
            nsd.resolveService(service, callback)
        } catch (_: RuntimeException) {
            callback.onResolveFailed(service, NsdManager.FAILURE_INTERNAL_ERROR)
        }
    }
}

fun exportToMediaStoreDownloads(context: Context, sourceFile: File, mimeType: String): Uri? =
    (MediaStoreExporter.exportToMediaStore(context, sourceFile, mimeType) as? MediaStoreExportResult.Success)?.uri

internal fun listReceivedFiles(context: Context): List<WatchPickerEntry> =
    WatchFilePickerRepository(context).receivedEntries().filter { !it.isDirectory }.sortedByDescending { it.modifiedMs }

@Suppress("DEPRECATION")
fun listLocalShareableFiles(context: Context): List<File> {
    val outbox = File(context.filesDir, "loxisdrop/outbox")
    val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    val received = File(context.filesDir, "loxisdrop/received")
    return (shareableFiles(received) + shareableFiles(outbox) + shareableFiles(downloads) +
        shareableFiles(File(downloads, "LoxisDrop"))).sortedByDescending(File::lastModified)
}

private fun shareableFiles(directory: File): List<File> =
    runCatching {
        directory.listFiles { file -> file.isFile && file.canRead() && !file.name.startsWith(".loxisdrop-") &&
            file.length() <= MAX_FILE_SIZE
        }?.toList().orEmpty()
    }.getOrDefault(emptyList())

fun createSampleTestFile(dir: File): File {
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create Wi-Fi Drop outbox")
    val file = File(dir, "loxis-test-1mb.bin")
    val sampleSize = 1_048_576
    if (file.isFile && file.length() == sampleSize.toLong()) return file
    val temp = File.createTempFile(".loxisdrop-", ".tmp", dir)
    try {
        val random = Random(7)
        val buffer = ByteArray(262_144)
        temp.outputStream().use { output ->
            repeat(sampleSize / buffer.size) { output.write(random.nextBytes(buffer)) }
        }
        Files.move(temp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        return file
    } finally {
        temp.delete()
    }
}
