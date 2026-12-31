package com.gw7.netbridge.hfp

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.gw7.netbridge.CompanionAddressState
import com.gw7.netbridge.BuildConfig
import com.gw7.netbridge.map.ClassicIphoneLocator
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.Executor
import java.util.concurrent.Executors

@SuppressLint("MissingPermission")
internal class HfpProfileReflectionAdapter(
    private val context: Context,
    private val preferredDevice: () -> BluetoothDevice?,
    private val companionAddress: () -> CompanionAddressState,
    private val unverifiedGattPeer: () -> BluetoothDevice?,
    private val isBluetoothOn: () -> Boolean,
    private val cleanupWorker: Executor = proxyCleanupWorker,
    private val requestProfileProxy: (BluetoothAdapter, BluetoothProfile.ServiceListener) -> Boolean =
        { adapter, listener -> adapter.getProfileProxy(context, listener, HEADSET_CLIENT_PROFILE) },
    private val closeProfileProxy: (BluetoothAdapter, BluetoothProfile) -> Unit =
        { adapter, proxy -> adapter.closeProfileProxy(HEADSET_CLIENT_PROFILE, proxy) }
) : HfpProfile {
    // Late deliveries must still be closed after the service removes its own Handler callbacks.
    private val callbacks = Handler(Looper.getMainLooper())
    @Volatile private var request: ProxyRequest? = null

    @Volatile
    override var session: HfpProfileSession? = null
        private set

    override fun targetLookup(): () -> String? {
        val preferred = preferredDevice()
        val weakPeer = unverifiedGattPeer()
        return {
            bluetoothOperation("HFP target lookup") {
                ClassicIphoneLocator.findHfp(
                    adapter(context).bondedDevices.orEmpty(), preferred, companionAddress(), weakPeer
                )?.address
            }
        }
    }

    override fun prepareBind(onReady: () -> Unit, onLost: (Boolean) -> Unit): () -> Boolean {
        check(request == null)
        val registration = ProxyRequest(
            callbacks, cleanupWorker, closeProfileProxy,
            onReady = { proxy ->
                session = proxy
                onReady()
            },
            onLost = { onLost(isBluetoothOn()) }
        )
        request = registration
        // Registration can block indefinitely. Capture only inputs that can outlive the adapter.
        val appContext = context
        val requestProxy = requestProfileProxy
        return {
            bluetoothOperation("HFP profile registration") {
                val adapter = adapter(appContext)
                registration.isAttached && requestProxy(adapter, registration.listener(adapter))
            }
        }
    }

    override fun close(onApiUnavailable: (() -> Unit)?) {
        // A pending platform registration can only be closed once it delivers a proxy.
        val registration = request
        request = null
        session = null
        registration?.detach(onApiUnavailable)
    }

    internal class BoundProxy(val adapter: BluetoothAdapter, val proxy: BluetoothProfile) :
        HfpProfileSession {

        // Every profile operation is serialized on the HFP worker.
        private val isSamsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        private val connectMethod by lazy { findMethod("connect", BluetoothDevice::class.java) }
        private val disconnectMethod by lazy { findMethod("disconnect", BluetoothDevice::class.java) }
        // Android 17 blocks getCurrentCalls. The coordinator already monitors call and
        // audio broadcasts, ANCS and AudioManager, so skip the optional snapshot there.
        private val currentCalls by lazy {
            if (Build.VERSION.SDK_INT < 37) findMethod("getCurrentCalls", BluetoothDevice::class.java) else null
        }
        private var currentCallsBlocked = false
        private val clccMethod by lazy {
            optionalProfileOperation { findMethod("sendAtClccCommand", BluetoothDevice::class.java) }
        }
        private var clccBlocked = false
        private val vendorCommand by lazy {
            optionalProfileOperation {
                findMethod("sendVendorAtCommand", BluetoothDevice::class.java, Integer.TYPE, String::class.java)
            }
        }
        private var vendorProbeBlocked = false

        override fun probe(address: String): Boolean =
            connectionState(address) == BluetoothProfile.STATE_CONNECTED

        private fun probeSamsung(device: BluetoothDevice): Boolean? {
            clccMethod?.takeUnless { clccBlocked }?.let { method ->
                optionalProfileOperation { invokeBoolean(method, device) }?.let { return it }
                clccBlocked = true
            }
            if (!vendorProbeBlocked) {
                val vendor = vendorCommand ?: return null
                optionalProfileOperation { invokeBoolean(vendor, device, 0, "+CLCC") }?.let { return it }
                vendorProbeBlocked = true
            }
            return null
        }

        override fun reportBattery(address: String, level: Int, initialize: Boolean): Boolean {
            val method = vendorCommand ?: throw HfpApiUnavailableException("HFP battery reporting unavailable")
            val device = adapter.getRemoteDevice(address)
            // Android adds the AT prefix. Apple is the command vendor, not the accessory vendor.
            if (initialize) {
                val vendor = if (isSamsung) "0075" else "0000"
                // Wear OS exposes no Bluetooth product ID. Advertise battery reporting only.
                val revision = BuildConfig.VERSION_CODE.toString(16).padStart(4, '0')
                if (!invokeBoolean(method, device, APPLE, "+XAPL=$vendor-0000-$revision,2")) {
                    Log.w(TAG, "HFP battery negotiation rejected by Bluetooth stack")
                    return false
                }
            }
            return invokeBoolean(method, device, APPLE, "+IPHONEACCEV=1,1,$level").also {
                Log.i(TAG, "HFP battery report queued=$it")
            }
        }

        override fun connect(address: String): Boolean = bluetoothOperation("HFP connect") {
            val method = requireConnectMethod()
            invokeBoolean(method, adapter.getRemoteDevice(address)).also { result ->
                Log.i(TAG, "HFP connect($address) -> $result")
            }
        }

        override fun disconnect(address: String): Boolean = bluetoothOperation("HFP disconnect") {
            val method = disconnectMethod
            val result = if (method == null) {
                Log.w(TAG, "HFP disconnect method unavailable")
                false
            } else {
                invokeBoolean(method, adapter.getRemoteDevice(address))
            }
            Log.i(TAG, "HFP disconnect($address) -> $result")
            result
        }

        override fun connectionState(address: String): Int = bluetoothOperation("HFP connection state") {
            requireConnectMethod()
            val device = adapter.getRemoteDevice(address)
            if (isSamsung) {
                probeSamsung(device)?.let { connected ->
                    Log.i(TAG, "HFP probe($address) -> $connected")
                    return@bluetoothOperation if (connected) BluetoothProfile.STATE_CONNECTED
                    else BluetoothProfile.STATE_DISCONNECTED
                }
            }
            val deviceState = optionalProfileOperation { proxy.getConnectionState(device) }
            if (deviceState != null) return@bluetoothOperation deviceState

            val connectedDevices = optionalProfileOperation { proxy.connectedDevices }.orEmpty()
            if (connectedDevices.isNotEmpty()) {
                return@bluetoothOperation if (device in connectedDevices) BluetoothProfile.STATE_CONNECTED
                else BluetoothProfile.STATE_DISCONNECTED
            }
            adapter.getProfileConnectionState(HEADSET_CLIENT_PROFILE)
        }

        override fun hasActiveCalls(address: String): Boolean {
            if (currentCallsBlocked) return false
            return try {
                val method = currentCalls ?: return false
                val calls = method.invoke(proxy, adapter.getRemoteDevice(address))
                (calls as? Collection<*>)?.isNotEmpty() == true
            } catch (error: InvocationTargetException) {
                when (error.targetException) {
                    is SecurityException, is LinkageError -> currentCallsBlocked = true
                }
                false
            } catch (_: SecurityException) {
                currentCallsBlocked = true
                false
            } catch (_: IllegalAccessException) {
                currentCallsBlocked = true
                false
            } catch (_: RuntimeException) {
                false
            } catch (_: LinkageError) {
                currentCallsBlocked = true
                false
            }
        }

        private fun requireConnectMethod(): Method =
            connectMethod ?: throw HfpApiUnavailableException("HFP connect unavailable")

        private inline fun <T> optionalProfileOperation(action: () -> T): T? = try {
            action()
        } catch (_: SecurityException) {
            null
        } catch (_: LinkageError) {
            null
        } catch (error: HfpApiUnavailableException) {
            if (error.cause !is ReflectiveOperationException && error.cause !is LinkageError) throw error
            null
        }

        private fun findMethod(name: String, vararg parameters: Class<*>): Method? = try {
            proxy.javaClass.getMethod(name, *parameters)
        } catch (_: NoSuchMethodException) {
            null
        } catch (_: LinkageError) {
            null
        }

        private fun invokeBoolean(method: Method, vararg arguments: Any): Boolean =
            bluetoothOperation(method.name) {
                method.invoke(proxy, *arguments) as? Boolean
                    ?: throw HfpApiUnavailableException("Unexpected HFP method result")
            }
    }

    private class ProxyRequest(
        private val callbacks: Handler,
        private val cleanupWorker: Executor,
        private val closeProfileProxy: (BluetoothAdapter, BluetoothProfile) -> Unit,
        @Volatile private var onReady: ((BoundProxy) -> Unit)?,
        private var onLost: (() -> Unit)?
    ) {
        private var deliveredProxy: BoundProxy? = null
        val isAttached: Boolean get() = onReady != null

        fun listener(adapter: BluetoothAdapter): BluetoothProfile.ServiceListener =
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile == HEADSET_CLIENT_PROFILE) callbacks.post { deliver(adapter, proxy) }
                }

                override fun onServiceDisconnected(profile: Int) {
                    if (profile == HEADSET_CLIENT_PROFILE) callbacks.post { onLost?.invoke() }
                }
            }

        private fun deliver(adapter: BluetoothAdapter, proxy: BluetoothProfile) {
            val previous = deliveredProxy
            if (previous?.proxy === proxy) return
            val delivered = BoundProxy(adapter, proxy)
            if (previous == null) deliveredProxy = delivered
            val notify = onReady
            if (notify == null || previous != null) {
                closeProxy(delivered)
            } else {
                Log.i(TAG, "HFP profile proxy connected (${proxy.javaClass.simpleName})")
                notify(delivered)
            }
        }

        fun detach(onApiUnavailable: (() -> Unit)?) {
            onReady = null
            onLost = null
            deliveredProxy?.let { closeProxy(it, onApiUnavailable) }
        }

        private fun closeProxy(delivered: BoundProxy, onApiUnavailable: (() -> Unit)? = null) {
            cleanupWorker.execute {
                try {
                    closeProfileProxy(delivered.adapter, delivered.proxy)
                } catch (error: Exception) {
                    Log.w(TAG, "Could not close HFP profile proxy", error)
                } catch (error: LinkageError) {
                    Log.w(TAG, "HFP profile cleanup unavailable", error)
                    onApiUnavailable?.let { report -> callbacks.post { report() } }
                }
            }
        }
    }

    private companion object {
        const val HEADSET_CLIENT_PROFILE = 16
        const val APPLE = 0x004C
        const val TAG = "HfpProfileAdapter"

        val proxyCleanupWorker: Executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "HFP proxy cleanup").apply { isDaemon = true }
        }

        fun adapter(context: Context): BluetoothAdapter =
            context.getSystemService(BluetoothManager::class.java)?.adapter
                ?: throw HfpApiUnavailableException("Bluetooth adapter unavailable")

        inline fun <T> bluetoothOperation(operation: String, action: () -> T): T = try {
            action()
        } catch (error: Exception) {
            val cause = if (error is InvocationTargetException) error.targetException ?: error else error
            Log.w(TAG, "$operation failed: ${cause.javaClass.simpleName}: ${cause.message}", cause)
            throw when (cause) {
                is LinkageError, is ReflectiveOperationException ->
                    HfpApiUnavailableException("$operation unavailable", cause)
                is Exception -> cause
                else -> HfpApiUnavailableException("$operation failed", cause)
            }
        } catch (error: LinkageError) {
            Log.w(TAG, "$operation linkage error: ${error.message}", error)
            throw HfpApiUnavailableException("$operation unavailable", error)
        }
    }
}
