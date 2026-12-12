package com.gw7.netbridge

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

    /**
     * Resolves the iPhone target MAC in priority order:
     * 1. `companion_address` from `Settings.Global` if valid and `paired_device_os_type == 2` (iOS).
     * 2. Fallback to bonded devices: matching `companion_address` if present, else first valid bonded MAC.
     */
    fun resolveTarget(
        companionAddressRaw: String?,
        pairedDeviceOsType: Int?,
        bondedMacs: Iterable<String?>
    ): CompanionTarget? {
        val companionMac = normalizeValidMac(companionAddressRaw)
        if (companionMac != null && pairedDeviceOsType == WearSysProxySettingsEnforcer.PAIRED_OS_TYPE_IOS) {
            return CompanionTarget(companionMac, CompanionMacSource.COMPANION_ADDRESS)
        }

        val validBonded = bondedMacs.mapNotNull { normalizeValidMac(it) }
        if (validBonded.isEmpty()) return null

        if (companionMac != null && validBonded.contains(companionMac)) {
            return CompanionTarget(companionMac, CompanionMacSource.BONDED_DEVICE)
        }
        return CompanionTarget(validBonded.first(), CompanionMacSource.BONDED_DEVICE)
    }

    internal fun resolveTarget(
        store: GlobalSettingsStore,
        bondedMacs: Iterable<String?>
    ): CompanionTarget? {
        val companionRaw = WearSysProxySettingsEnforcer.readCompanionAddressRaw(store)
        val osType = WearSysProxySettingsEnforcer.readPairedDeviceOsType(store)
        return resolveTarget(companionRaw, osType, bondedMacs)
    }
}
