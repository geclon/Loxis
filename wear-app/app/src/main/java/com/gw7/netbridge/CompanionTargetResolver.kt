package com.gw7.netbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import com.gw7.netbridge.ams.AmsProtocol
import com.gw7.netbridge.ancs.AncsProtocol
import java.util.UUID

enum class CompanionMacSource {
    COMPANION_ADDRESS,
    BONDED_DEVICE,
    BLE_SCAN_CENTRAL,
    GATT_SERVER_FALLBACK
}

data class CompanionTarget(
    val mac: String,
    val source: CompanionMacSource
)

/**
 * Pure, JVM-testable companion MAC parser and selector.
 */
object CompanionTargetResolver {
    private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
    private const val ZERO_MAC = "00:00:00:00:00:00"
    private const val BROADCAST_MAC = "FF:FF:FF:FF:FF:FF"

    fun normalizeValidMac(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (!MAC_REGEX.matches(trimmed)) return null
        val upper = trimmed.uppercase()
        if (upper == ZERO_MAC || upper == BROADCAST_MAC) return null
        return upper
    }

    private val appleServices = setOf(
        AncsProtocol.SERVICE_UUID, AmsProtocol.SERVICE_UUID,
        UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
    )
    private val headsetServices = setOf(
        UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb"), // A2DP sink
        UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb")  // HFP hands-free unit
    )

    data class Candidate(
        val address: String,
        val deviceClass: Int? = null,
        val services: List<UUID> = emptyList(),
        val name: String? = null,
        val activeBleLink: Boolean = false
    ) {
        // BluetoothClass.deviceClass already strips the service bits from e.g. 0x7A020C.
        private val major = deviceClass?.and(0x1f00)
        val audio = major == BluetoothClass.Device.Major.AUDIO_VIDEO ||
            (major != BluetoothClass.Device.Major.PHONE && services.any { it in headsetServices })
        val phoneScore = when {
            services.any { it in appleServices } -> 3
            name.orEmpty().contains("iPhone", ignoreCase = true) -> 2
            major == BluetoothClass.Device.Major.PHONE -> 1
            else -> 0
        }
    }

    @SuppressLint("MissingPermission")
    internal fun describe(device: BluetoothDevice) = Candidate(
        device.address, device.bluetoothClass?.deviceClass, device.uuids.orEmpty().map { it.uuid }, device.name
    )

    // Prefer phone identity before activity, then use the configured address to break ties.
    fun resolveTarget(
        companionAddressRaw: String?,
        pairedDeviceOsType: Int?,
        candidates: Iterable<Candidate>
    ): CompanionTarget? {
        val companionMac = normalizeValidMac(companionAddressRaw)
        val valid = candidates.mapNotNull { device ->
            normalizeValidMac(device.address)?.let { it to device }
        }.toMap()
        val configured = valid[companionMac]
        val eligible = valid.entries.filter { !it.value.audio }
        // Mode 2 is forced on Wear OS 3 even if the address still points to an old Android phone.
        val hasBetterAppleEvidence = eligible.any {
            it.value.phoneScore >= 2 && it.value.phoneScore > (configured?.phoneScore ?: 0)
        }
        if (companionMac != null && pairedDeviceOsType == WearSysProxySettingsEnforcer.PAIRED_OS_TYPE_IOS &&
            configured?.audio != true && !hasBetterAppleEvidence
        ) {
            return CompanionTarget(companionMac, CompanionMacSource.COMPANION_ADDRESS)
        }

        val rank = compareBy<Map.Entry<String, Candidate>>(
            { it.value.phoneScore },
            { it.value.activeBleLink },
            { it.key == companionMac }
        )
        val best = eligible.maxWithOrNull(rank) ?: return null
        val match = eligible.singleOrNull { rank.compare(it, best) == 0 } ?: return null
        return CompanionTarget(match.key, CompanionMacSource.BONDED_DEVICE)
    }

    internal fun resolveTarget(
        store: GlobalSettingsStore,
        candidates: Iterable<Candidate>
    ): CompanionTarget? {
        val companionRaw = WearSysProxySettingsEnforcer.readCompanionAddressRaw(store)
        val osType = WearSysProxySettingsEnforcer.readPairedDeviceOsType(store)
        return resolveTarget(companionRaw, osType, candidates)
    }
}
