package com.gw7.netbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.util.Base64

/** KeepAlive notification: ASCII "PSM:" followed by WearProxyProtobuf.encodeProxyConfig. */
internal object ProxyPsmSignal {
    private const val TAG = "ProxyPsmSignal"
    private const val KEY = "cw_proxy_l2cap_psm"
    private val prefix = "PSM:".encodeToByteArray()

    fun usesSettingsOnPlatform(sdk: Int = Build.VERSION.SDK_INT): Boolean = sdk >= 37

    fun hasPrefix(bytes: ByteArray): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it] }

    // Accept the three positive int32 fields sent by Loxis and Wear OS's optional
    // int64 timestamp. Reject unknown fields, duplicates and overflow.
    internal fun settingValue(bytes: ByteArray): String? {
        if (!hasPrefix(bytes)) return null
        var pos = prefix.size
        fun field(tag: Int, maxBytes: Int = 5): Long? {
            if (bytes.getOrNull(pos++)?.toInt() != tag) return null
            var value = 0L
            repeat(maxBytes) { index ->
                val octet = bytes.getOrNull(pos++)?.toInt()?.and(0xff) ?: return null
                value = value or ((octet and 0x7f).toLong() shl (index * 7))
                if (octet < 128) {
                    if ((maxBytes == 5 && value > Int.MAX_VALUE) ||
                        (index != 0 && octet == 0)
                    ) return null
                    return value
                }
            }
            return null
        }
        val psm = field(0x08) ?: return null
        val pingSeconds = field(0x10) ?: return null
        val change = field(0x18) ?: return null
        if (pos < bytes.size && field(0x20, maxBytes = 9) == null) return null
        // Dynamic LE_PSM. WearBluetoothMediator converts seconds to signed int milliseconds.
        if (psm !in 0x80L..0xffL || pingSeconds !in 1L..(Int.MAX_VALUE / 1000).toLong() ||
            change == 0L || pos != bytes.size
        ) return null
        // Standard padded Base64 without line breaks (Android Base64.NO_WRAP).
        return Base64.getEncoder().encodeToString(bytes.copyOfRange(prefix.size, pos))
    }

    @SuppressLint("MissingPermission")
    fun receive(context: Context, peer: BluetoothDevice, bytes: ByteArray, sdk: Int = Build.VERSION.SDK_INT) {
        if (sdk < 36) return
        val value = settingValue(bytes)
        if (value == null) {
            Log.w(TAG, "Invalid ProxyConfig")
            return
        }
        try {
            if (peer.bondState != BluetoothDevice.BOND_BONDED || CompanionTargetResolver.describe(peer).audio) {
                Log.w(TAG, "Ignoring PSM from unbonded peer or audio accessory")
                return
            }
            if (!WearSysProxySettingsEnforcer.hasWriteSecureSettingsPermission(context)) {
                Log.w(TAG, "WRITE_SECURE_SETTINGS required for SysProxy")
                return
            }
            val resolver = context.contentResolver
            if (Settings.Secure.getString(resolver, KEY) == value) return
            if (Settings.Secure.putString(resolver, KEY, value)) {
                Log.i(TAG, "Updated $KEY via KeepAlive")
            } else {
                Log.w(TAG, "Settings.Secure rejected $KEY")
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Permission denied updating $KEY", e)
        }
    }
}
