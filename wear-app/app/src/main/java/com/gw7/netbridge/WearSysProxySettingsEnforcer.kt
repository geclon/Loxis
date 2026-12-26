package com.gw7.netbridge

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Snapshot of the native Wear SysProxy-related `Settings.Global` flags.
 */
data class SysProxyEnforcerStatus(
    val runtimeType: Int?,
    val forceBleMode: Int?,
    val bluetoothDisabledProfiles: Long?,
    val userHfpClientSetting: Int?,
    val hasWriteSecureSettings: Boolean,
    val changedCount: Int = 0,
    val writeError: String? = null,
    val pairedDeviceOsType: Int? = null,
    val disableHfp: Boolean = false,
    val expectedPairedDeviceOsType: Int = WearSysProxySettingsEnforcer.expectedPairedOsType()
) {
    val isRuntimeTypeOk: Boolean
        get() = runtimeType == WearSysProxySettingsEnforcer.TARGET_RUNTIME_TYPE

    val isForceBleOk: Boolean
        get() = forceBleMode == WearSysProxySettingsEnforcer.TARGET_FORCE_BLE_MODE

    val isHfpProfileDisabled: Boolean
        get() = ((bluetoothDisabledProfiles ?: 0L) and WearSysProxySettingsEnforcer.HFP_PROFILE_BIT) != 0L

    val isUserHfpClientDisabled: Boolean
        get() = userHfpClientSetting == WearSysProxySettingsEnforcer.TARGET_USER_HFP_CLIENT

    val isHfpEnabled: Boolean
        get() = !isHfpProfileDisabled && !isUserHfpClientDisabled

    val isPairedOsTypeOk: Boolean
        get() = pairedDeviceOsType == expectedPairedDeviceOsType

    val isAllApplied: Boolean
        get() = isRuntimeTypeOk && isForceBleOk && isPairedOsTypeOk &&
            (if (disableHfp) isHfpProfileDisabled && isUserHfpClientDisabled else isHfpEnabled)
}

/**
 * Abstraction over `Settings.Global` access for deterministic unit testing.
 */
internal interface GlobalSettingsStore {
    fun getString(key: String): String?
    fun putInt(key: String, value: Int): Boolean
    fun putLong(key: String, value: Long): Boolean
}

internal sealed interface CompanionAddressState {
    data class Found(val address: String) : CompanionAddressState
    data object Missing : CompanionAddressState
    data object Unreadable : CompanionAddressState
}

internal class ContentResolverGlobalSettingsStore(
    private val resolver: ContentResolver
) : GlobalSettingsStore {
    override fun getString(key: String): String? {
        Settings.Global.getString(resolver, key)?.let { return it }
        // Robolectric's ShadowSettings keeps separate Object entries for putInt/putLong vs putString.
        return try {
            Settings.Global.getInt(resolver, key).toString()
        } catch (_: Settings.SettingNotFoundException) {
            try {
                Settings.Global.getLong(resolver, key).toString()
            } catch (_: Settings.SettingNotFoundException) {
                null
            }
        }
    }

    override fun putInt(key: String, value: Int): Boolean = Settings.Global.putInt(resolver, key, value)

    override fun putLong(key: String, value: Long): Boolean = Settings.Global.putLong(resolver, key, value)
}

/**
 * Idempotently enforces the native Wear SysProxy `Settings.Global` flags so BLE SysProxy
 * survives watch reboots and GMS/Wear OS Comms resets without requiring ADB over PC.
 *
 * Direct-boot safe: touches only `Settings.Global` via [ContentResolver] and never reads CE storage.
 */
object WearSysProxySettingsEnforcer {
    private const val TAG = "SysProxyEnforcer"

    const val KEY_RUNTIME_TYPE = "wear_connectivity_runtime_type"
    const val TARGET_RUNTIME_TYPE = 3
    const val RECOVERY_KICK_RUNTIME_TYPE = 2
    internal const val BOOT_RECOVERY_KICK_RUNTIME_TYPE = 0

    private val runtimeTypeKickInProgress = AtomicBoolean(false)

    const val KEY_FORCE_BLE_MODE = "wear_sysproxy_force_ble_mode"
    const val TARGET_FORCE_BLE_MODE = 1

    const val KEY_BLUETOOTH_DISABLED_PROFILES = "bluetooth_disabled_profiles"
    const val HFP_PROFILE_BIT = 0x10000L // 65536 (disables Classic BT HFP profile)

    const val KEY_USER_HFP_CLIENT_SETTING = "user_hfp_client_setting"
    const val TARGET_USER_HFP_CLIENT = 0
    const val TARGET_USER_HFP_CLIENT_ENABLED = 1

    const val KEY_COMPANION_ADDRESS = "companion_address"
    const val KEY_SETUP_SKIPPED = "setup_skipped"
    const val KEY_PAIRED_DEVICE_OS_TYPE = "paired_device_os_type"
    const val PAIRED_OS_TYPE_ANDROID = 1
    const val PAIRED_OS_TYPE_IOS = 2

    // Wear OS 3 selects BLE SysProxy from the companion OS type.
    internal fun expectedPairedOsType(sdk: Int = Build.VERSION.SDK_INT): Int =
        if (sdk <= Build.VERSION_CODES.R) PAIRED_OS_TYPE_IOS else PAIRED_OS_TYPE_ANDROID

    fun hasWriteSecureSettingsPermission(context: Context): Boolean {
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun setSetupSkipped(context: Context, skipped: Boolean): Boolean =
        setSetupSkipped(
            ContentResolverGlobalSettingsStore(context.contentResolver),
            hasWriteSecureSettingsPermission(context),
            skipped
        )

    internal fun setSetupSkipped(store: GlobalSettingsStore, hasPermission: Boolean, skipped: Boolean): Boolean {
        val target = if (skipped) 1 else 0
        if (safeGetInt(store, KEY_SETUP_SKIPPED) == target) return true
        val wrote = hasPermission && try {
            store.putInt(KEY_SETUP_SKIPPED, target)
        } catch (_: SecurityException) {
            false
        }
        safeLogInfo("Set setup_skipped=$target -> $wrote")
        return wrote
    }

    fun isRuntimeTypeKickInProgress(): Boolean = runtimeTypeKickInProgress.get()

    internal fun resetRuntimeTypeKickGuardForTest() {
        runtimeTypeKickInProgress.set(false)
    }

    fun computeTargetDisabledProfiles(current: Long, disableHfp: Boolean = false): Long =
        if (disableHfp) current or HFP_PROFILE_BIT else current and HFP_PROFILE_BIT.inv()

    fun readStatus(context: Context, disableHfp: Boolean = false): SysProxyEnforcerStatus {
        return readStatus(
            store = ContentResolverGlobalSettingsStore(context.contentResolver),
            hasPermission = hasWriteSecureSettingsPermission(context),
            disableHfp = disableHfp
        )
    }

    /**
     * Checks each target setting and writes ONLY values that differ from the desired state.
     * Idempotent writes avoid self-retriggering [SysProxySettingsJobService]'s `TriggerContentUri`.
     */
    fun ensureApplied(context: Context, disableHfp: Boolean = false): SysProxyEnforcerStatus {
        return ensureApplied(
            store = ContentResolverGlobalSettingsStore(context.contentResolver),
            hasPermission = hasWriteSecureSettingsPermission(context),
            disableHfp = disableHfp
        )
    }

    fun beginSysProxySocketSwitchRecovery(
        context: Context,
        disableHfp: Boolean = false,
        afterBoot: Boolean = false
    ): Boolean {
        return beginSysProxySocketSwitchRecovery(
            store = ContentResolverGlobalSettingsStore(context.contentResolver),
            hasPermission = hasWriteSecureSettingsPermission(context),
            disableHfp = disableHfp,
            afterBoot = afterBoot
        )
    }

    fun finishSysProxySocketSwitchRecovery(
        context: Context,
        disableHfp: Boolean = false
    ): SysProxyEnforcerStatus {
        return finishSysProxySocketSwitchRecovery(
            store = ContentResolverGlobalSettingsStore(context.contentResolver),
            hasPermission = hasWriteSecureSettingsPermission(context),
            disableHfp = disableHfp
        )
    }

    internal fun beginSysProxySocketSwitchRecovery(
        store: GlobalSettingsStore,
        hasPermission: Boolean,
        disableHfp: Boolean = false,
        afterBoot: Boolean = false
    ): Boolean {
        if (!runtimeTypeKickInProgress.compareAndSet(false, true)) {
            return false
        }
        val status = ensureApplied(store, hasPermission, disableHfp)
        if (!status.hasWriteSecureSettings || !status.isForceBleOk || !status.isPairedOsTypeOk || status.writeError != null) {
            runtimeTypeKickInProgress.set(false)
            safeLogWarn(
                "Refusing SysProxy socket-switch recovery kick: hasPerm=${status.hasWriteSecureSettings}, " +
                    "forceBle=${status.isForceBleOk}, pairedOs=${status.isPairedOsTypeOk}, writeError=${status.writeError}"
            )
            return false
        }
        val kickType = if (afterBoot) BOOT_RECOVERY_KICK_RUNTIME_TYPE else RECOVERY_KICK_RUNTIME_TYPE
        val wrote = try {
            store.putInt(KEY_RUNTIME_TYPE, kickType)
        } catch (se: SecurityException) {
            safeLogWarn("SecurityException starting SysProxy recovery kick: ${se.message}")
            false
        }
        if (!wrote) {
            runtimeTypeKickInProgress.set(false)
            return false
        }
        safeLogInfo("Started SysProxy socket-switch recovery kick ($KEY_RUNTIME_TYPE -> $kickType)")
        return true
    }

    internal fun finishSysProxySocketSwitchRecovery(
        store: GlobalSettingsStore,
        hasPermission: Boolean,
        disableHfp: Boolean = false
    ): SysProxyEnforcerStatus {
        return try {
            ensureApplied(store, hasPermission, disableHfp).also {
                safeLogInfo(
                    "Finished SysProxy socket-switch recovery kick ($KEY_RUNTIME_TYPE -> $TARGET_RUNTIME_TYPE)"
                )
            }
        } finally {
            runtimeTypeKickInProgress.set(false)
        }
    }

    internal fun readStatus(
        store: GlobalSettingsStore,
        hasPermission: Boolean,
        disableHfp: Boolean = false
    ): SysProxyEnforcerStatus {
        val runtimeType = safeGetInt(store, KEY_RUNTIME_TYPE)
        val forceBleMode = safeGetInt(store, KEY_FORCE_BLE_MODE)
        val disabledProfiles = safeGetLong(store, KEY_BLUETOOTH_DISABLED_PROFILES)
        val userHfpClient = safeGetInt(store, KEY_USER_HFP_CLIENT_SETTING)
        val pairedDeviceOsType = safeGetInt(store, KEY_PAIRED_DEVICE_OS_TYPE)
        return SysProxyEnforcerStatus(
            runtimeType = runtimeType,
            forceBleMode = forceBleMode,
            bluetoothDisabledProfiles = disabledProfiles,
            userHfpClientSetting = userHfpClient,
            hasWriteSecureSettings = hasPermission,
            pairedDeviceOsType = pairedDeviceOsType,
            disableHfp = disableHfp
        )
    }

    internal fun ensureApplied(
        store: GlobalSettingsStore,
        hasPermission: Boolean,
        disableHfp: Boolean = false
    ): SysProxyEnforcerStatus {
        var changed = 0
        var writeError: String? = null

        val hfpTarget = if (disableHfp) TARGET_USER_HFP_CLIENT else TARGET_USER_HFP_CLIENT_ENABLED
        val intTargets = listOf(
            KEY_RUNTIME_TYPE to TARGET_RUNTIME_TYPE,
            KEY_FORCE_BLE_MODE to TARGET_FORCE_BLE_MODE,
            KEY_PAIRED_DEVICE_OS_TYPE to expectedPairedOsType(),
            KEY_USER_HFP_CLIENT_SETTING to hfpTarget
        )

        for ((key, target) in intTargets) {
            val current = safeGetInt(store, key)
            if (key == KEY_USER_HFP_CLIENT_SETTING && !disableHfp && current != TARGET_USER_HFP_CLIENT) continue
            if (current != target) {
                try {
                    if (store.putInt(key, target)) {
                        changed++
                        safeLogInfo("Updated $key: $current -> $target")
                    }
                } catch (se: SecurityException) {
                    writeError = se.message ?: "WRITE_SECURE_SETTINGS required"
                    safeLogWarn("SecurityException writing $key: $writeError")
                }
            }
        }

        val currentProfiles = safeGetLong(store, KEY_BLUETOOTH_DISABLED_PROFILES)
        val targetProfiles = computeTargetDisabledProfiles(currentProfiles ?: 0L, disableHfp)
        if ((currentProfiles ?: 0L) != targetProfiles) {
            try {
                if (store.putLong(KEY_BLUETOOTH_DISABLED_PROFILES, targetProfiles)) {
                    changed++
                    safeLogInfo("Updated $KEY_BLUETOOTH_DISABLED_PROFILES: $currentProfiles -> $targetProfiles")
                }
            } catch (se: SecurityException) {
                writeError = se.message ?: "WRITE_SECURE_SETTINGS required"
                safeLogWarn("SecurityException writing $KEY_BLUETOOTH_DISABLED_PROFILES: $writeError")
            }
        }

        return readStatus(store, hasPermission, disableHfp).copy(
            changedCount = changed,
            writeError = writeError
        )
    }

    internal fun readCompanionAddressRaw(store: GlobalSettingsStore): String? =
        (readCompanionAddressState(store) as? CompanionAddressState.Found)?.address

    internal fun readCompanionAddressState(store: GlobalSettingsStore): CompanionAddressState = try {
        store.getString(KEY_COMPANION_ADDRESS)?.let { CompanionAddressState.Found(it) }
            ?: CompanionAddressState.Missing
    } catch (se: SecurityException) {
        safeLogWarn("SecurityException reading $KEY_COMPANION_ADDRESS: ${se.message}")
        CompanionAddressState.Unreadable
    }

    internal fun readPairedDeviceOsType(store: GlobalSettingsStore): Int? {
        return safeGetInt(store, KEY_PAIRED_DEVICE_OS_TYPE)
    }

    internal fun safeGetInt(store: GlobalSettingsStore, key: String): Int? {
        return try {
            store.getString(key)?.trim()?.toIntOrNull()
        } catch (se: SecurityException) {
            safeLogWarn("SecurityException reading $key: ${se.message}")
            null
        }
    }

    private fun safeGetLong(store: GlobalSettingsStore, key: String): Long? {
        return try {
            store.getString(key)?.trim()?.toLongOrNull()
        } catch (se: SecurityException) {
            safeLogWarn("SecurityException reading $key: ${se.message}")
            null
        }
    }

    private fun safeLogInfo(message: String) {
        try {
            Log.i(TAG, message)
        } catch (_: RuntimeException) {
            // Ignored in pure JVM unit tests where android.util.Log is unmocked.
        }
    }

    private fun safeLogWarn(message: String) {
        try {
            Log.w(TAG, message)
        } catch (_: RuntimeException) {
            // Ignored in pure JVM unit tests where android.util.Log is unmocked.
        }
    }
}
