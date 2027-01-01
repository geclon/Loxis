package com.gw7.netbridge.diagnostics

import android.content.Context
import android.database.ContentObserver
import android.net.NetworkCapabilities
import android.provider.Settings
import androidx.annotation.StringRes
import com.gw7.netbridge.BleCentralKeepAliveSnapshot
import com.gw7.netbridge.BleCentralRoleState
import com.gw7.netbridge.R
import com.gw7.netbridge.SysProxyEnforcerStatus
import com.gw7.netbridge.ams.AmsState
import com.gw7.netbridge.ancs.AncsState
import com.gw7.netbridge.hfp.HfpAutoConnectSnapshot
import com.gw7.netbridge.hfp.HfpAutoConnectState
import com.gw7.netbridge.media.BezelAndOutputBridgeService
import com.gw7.netbridge.ui.LinkTone

enum class HfpDiagnosticReason {
    NONE,
    DISABLED,
    SYSPROXY_HFP_OFF,
    MISSING_BLUETOOTH_CONNECT,
    NO_CLASSIC_BOND,
    POLICY_FORBIDDEN,
    API_UNAVAILABLE,
    PROXY_BIND_FAILED,
    CONNECT_VERIFY_TIMEOUT,
    CLASSIC_REJECTED_BY_PHONE,
    RETRY_LIMIT_REACHED,
    TURBO_DISCONNECT_UNAVAILABLE,
    TURBO_DISCONNECT_UNVERIFIED,
    WAITING_FOR_BLE
}

enum class BleDiagnosticReason {
    NONE,
    MISSING_BLUETOOTH_CONNECT,
    BLUETOOTH_OFF,
    MISSING_BLUETOOTH_SCAN,
    NO_COMPANION_ADDRESS,
    SCAN_TIMEOUT,
    SCAN_FAILED,
    SCANNER_UNAVAILABLE,
    FALLBACK_MODE,
    CONNECT_TIMEOUT,
    GATT_DISCONNECTED,
    GATT_SETUP_FAILED
}

enum class SysProxyDiagnosticReason {
    OK,
    MISSING_WRITE_SECURE_SETTINGS,
    SETTINGS_PENDING,
    HFP_DISABLED_IN_SYSPROXY,
    WRITE_ERROR
}

enum class AncsDiagnosticReason {
    OK,
    DISABLED,
    WAITING_FOR_BLE,
    MISSING_POST_NOTIFICATIONS,
    SERVICE_UNAVAILABLE,
    SUBSCRIPTION_FAILED,
    GATT_ERROR
}

enum class AmsDiagnosticReason {
    OK,
    DISABLED,
    WAITING_FOR_BLE,
    MISSING_POST_NOTIFICATIONS,
    SERVICE_UNAVAILABLE,
    SUBSCRIPTION_FAILED,
    GATT_ERROR
}

enum class WifiDropDiagnosticReason {
    NONE,
    NO_WIFI,
    WRONG_PIN,
    PIN_LOCKED,
    PAIR_FAILED,
    PAIR_AGAIN,
    FILE_TOO_LARGE,
    STORAGE_ACCESS_RESTRICTED,
    SERVER_START_FAILED,
    UPLOAD_DECLINED,
    UPLOAD_CANCELLED,
    BLE_SYSPROXY_UNAVAILABLE,
    MEDIA_EXPORT_FAILED,
    TRANSFER_FAILED
}

enum class ContactsCallsDiagnosticReason {
    NONE,
    MISSING_CONTACTS_PERMISSION,
    MISSING_CALL_LOG_PERMISSION,
    MISSING_BLUETOOTH_CONNECT,
    PBAP_NO_BOND,
    PBAP_BLUETOOTH_ERROR,
    PBAP_TIMEOUT,
    PBAP_OBEX_REJECTED,
    PBAP_INVALID_RESPONSE,
    PBAP_STORAGE_ERROR,
    CALL_LOG_ACCESS_DENIED,
    CALL_LOG_QUERY_FAILED,
    CALL_LOG_INSERT_FAILED
}

data class DiagnosticStrings(
    @StringRes val titleRes: Int,
    @StringRes val hintRes: Int? = null
)

object WearDiagnostics {
    fun hfpStrings(reason: HfpDiagnosticReason): DiagnosticStrings = when (reason) {
        HfpDiagnosticReason.NONE -> DiagnosticStrings(R.string.diag_hfp_ok_connected)
        HfpDiagnosticReason.DISABLED -> DiagnosticStrings(R.string.diag_hfp_disabled_title, R.string.diag_hfp_disabled_hint)
        HfpDiagnosticReason.SYSPROXY_HFP_OFF -> DiagnosticStrings(R.string.diag_hfp_sysproxy_off_title, R.string.diag_hfp_sysproxy_off_hint)
        HfpDiagnosticReason.MISSING_BLUETOOTH_CONNECT -> DiagnosticStrings(R.string.diag_hfp_missing_connect_title, R.string.diag_hfp_missing_connect_hint)
        HfpDiagnosticReason.NO_CLASSIC_BOND -> DiagnosticStrings(R.string.diag_hfp_no_bond_title, R.string.diag_hfp_no_bond_hint)
        HfpDiagnosticReason.POLICY_FORBIDDEN -> DiagnosticStrings(R.string.diag_hfp_policy_forbidden_title, R.string.diag_hfp_policy_forbidden_hint)
        HfpDiagnosticReason.API_UNAVAILABLE -> DiagnosticStrings(R.string.diag_hfp_api_unavailable_title, R.string.diag_hfp_api_unavailable_hint)
        HfpDiagnosticReason.PROXY_BIND_FAILED -> DiagnosticStrings(R.string.diag_hfp_proxy_bind_failed_title, R.string.diag_hfp_proxy_bind_failed_hint)
        HfpDiagnosticReason.CONNECT_VERIFY_TIMEOUT -> DiagnosticStrings(R.string.diag_hfp_verify_timeout_title, R.string.diag_hfp_verify_timeout_hint)
        HfpDiagnosticReason.CLASSIC_REJECTED_BY_PHONE -> DiagnosticStrings(R.string.diag_hfp_classic_rejected_title, R.string.diag_hfp_classic_rejected_hint)
        HfpDiagnosticReason.RETRY_LIMIT_REACHED -> DiagnosticStrings(R.string.diag_hfp_retry_limit_title, R.string.diag_hfp_retry_limit_hint)
        HfpDiagnosticReason.TURBO_DISCONNECT_UNAVAILABLE -> DiagnosticStrings(R.string.diag_hfp_turbo_disconnect_unavailable_title, R.string.diag_hfp_turbo_disconnect_unavailable_hint)
        HfpDiagnosticReason.TURBO_DISCONNECT_UNVERIFIED -> DiagnosticStrings(R.string.diag_hfp_turbo_disconnect_unverified_title, R.string.diag_hfp_turbo_disconnect_unverified_hint)
        HfpDiagnosticReason.WAITING_FOR_BLE -> DiagnosticStrings(R.string.diag_hfp_waiting_ble_title, R.string.diag_hfp_waiting_ble_hint)
    }

    internal fun hfpStateLabelRes(state: HfpAutoConnectState): Int = when (state) {
        HfpAutoConnectState.DISABLED -> R.string.diag_hfp_disabled_title
        HfpAutoConnectState.IDLE -> R.string.diag_hfp_waiting_ble_title
        HfpAutoConnectState.NO_CLASSIC_BOND -> R.string.diag_hfp_no_bond_title
        HfpAutoConnectState.PROXY_CONNECTING,
        HfpAutoConnectState.CONNECTING -> R.string.diag_hfp_connecting
        HfpAutoConnectState.CONNECTED -> R.string.diag_hfp_ok_connected
        HfpAutoConnectState.DISCONNECTING -> R.string.diag_hfp_disconnecting
        HfpAutoConnectState.TURBO_IDLE -> R.string.diag_hfp_turbo_standby
        HfpAutoConnectState.DISCONNECTED -> R.string.diag_hfp_disconnected
        HfpAutoConnectState.API_UNAVAILABLE -> R.string.diag_hfp_api_unavailable_title
        HfpAutoConnectState.PERMISSION_DENIED -> R.string.diag_hfp_missing_connect_title
        HfpAutoConnectState.POLICY_FORBIDDEN -> R.string.diag_hfp_policy_forbidden_title
    }

    fun bleStrings(reason: BleDiagnosticReason): DiagnosticStrings = when (reason) {
        BleDiagnosticReason.NONE -> DiagnosticStrings(R.string.wear_ble_ready)
        BleDiagnosticReason.MISSING_BLUETOOTH_CONNECT -> DiagnosticStrings(R.string.diag_ble_missing_connect_title, R.string.diag_ble_missing_connect_hint)
        BleDiagnosticReason.BLUETOOTH_OFF -> DiagnosticStrings(R.string.diag_ble_off_title, R.string.diag_ble_off_hint)
        BleDiagnosticReason.MISSING_BLUETOOTH_SCAN -> DiagnosticStrings(R.string.diag_ble_missing_scan_title, R.string.diag_ble_missing_scan_hint)
        BleDiagnosticReason.NO_COMPANION_ADDRESS -> DiagnosticStrings(R.string.diag_ble_no_companion_title, R.string.diag_ble_no_companion_hint)
        BleDiagnosticReason.SCAN_TIMEOUT -> DiagnosticStrings(R.string.diag_ble_scan_timeout_title, R.string.diag_ble_scan_timeout_hint)
        BleDiagnosticReason.SCAN_FAILED -> DiagnosticStrings(R.string.diag_ble_scan_failed_title, R.string.diag_ble_scan_failed_hint)
        BleDiagnosticReason.SCANNER_UNAVAILABLE -> DiagnosticStrings(R.string.diag_ble_scanner_unavailable_title, R.string.diag_ble_scanner_unavailable_hint)
        BleDiagnosticReason.FALLBACK_MODE -> DiagnosticStrings(R.string.diag_ble_fallback_title, R.string.diag_ble_fallback_hint)
        BleDiagnosticReason.CONNECT_TIMEOUT -> DiagnosticStrings(R.string.diag_ble_connect_timeout_title, R.string.diag_ble_connect_timeout_hint)
        BleDiagnosticReason.GATT_DISCONNECTED -> DiagnosticStrings(R.string.diag_ble_gatt_disconnected_title, R.string.diag_ble_gatt_disconnected_hint)
        BleDiagnosticReason.GATT_SETUP_FAILED -> DiagnosticStrings(R.string.diag_ble_gatt_setup_failed_title, R.string.diag_ble_gatt_setup_failed_hint)
    }

    fun sysProxyStrings(reason: SysProxyDiagnosticReason): DiagnosticStrings = when (reason) {
        SysProxyDiagnosticReason.OK -> DiagnosticStrings(R.string.diag_sysproxy_ok_title)
        SysProxyDiagnosticReason.MISSING_WRITE_SECURE_SETTINGS -> DiagnosticStrings(R.string.diag_sysproxy_missing_wss_title, R.string.diag_sysproxy_missing_wss_hint)
        SysProxyDiagnosticReason.SETTINGS_PENDING -> DiagnosticStrings(R.string.diag_sysproxy_pending_title, R.string.diag_sysproxy_pending_hint)
        SysProxyDiagnosticReason.HFP_DISABLED_IN_SYSPROXY -> DiagnosticStrings(R.string.diag_sysproxy_hfp_off_title, R.string.diag_sysproxy_hfp_off_hint)
        SysProxyDiagnosticReason.WRITE_ERROR -> DiagnosticStrings(R.string.diag_sysproxy_write_error_title, R.string.diag_sysproxy_write_error_hint)
    }

    fun ancsStrings(reason: AncsDiagnosticReason): DiagnosticStrings = when (reason) {
        AncsDiagnosticReason.OK -> DiagnosticStrings(R.string.diag_ancs_ok)
        AncsDiagnosticReason.DISABLED -> DiagnosticStrings(R.string.diag_ancs_disabled)
        AncsDiagnosticReason.WAITING_FOR_BLE -> DiagnosticStrings(R.string.diag_ancs_waiting_ble)
        AncsDiagnosticReason.MISSING_POST_NOTIFICATIONS -> DiagnosticStrings(R.string.diag_ancs_missing_post_notifications_title, R.string.diag_ancs_missing_post_notifications_hint)
        AncsDiagnosticReason.SERVICE_UNAVAILABLE -> DiagnosticStrings(R.string.diag_ancs_unavailable_title, R.string.diag_ancs_unavailable_hint)
        AncsDiagnosticReason.SUBSCRIPTION_FAILED -> DiagnosticStrings(R.string.diag_ancs_subscription_failed_title, R.string.diag_ancs_subscription_failed_hint)
        AncsDiagnosticReason.GATT_ERROR -> DiagnosticStrings(R.string.diag_ancs_gatt_error_title, R.string.diag_ancs_gatt_error_hint)
    }

    fun amsStrings(reason: AmsDiagnosticReason): DiagnosticStrings = when (reason) {
        AmsDiagnosticReason.OK -> DiagnosticStrings(R.string.diag_ams_ok)
        AmsDiagnosticReason.DISABLED -> DiagnosticStrings(R.string.diag_ams_disabled)
        AmsDiagnosticReason.WAITING_FOR_BLE -> DiagnosticStrings(R.string.diag_ams_waiting_ble)
        AmsDiagnosticReason.MISSING_POST_NOTIFICATIONS -> DiagnosticStrings(R.string.diag_ams_missing_post_notifications_title, R.string.diag_ams_missing_post_notifications_hint)
        AmsDiagnosticReason.SERVICE_UNAVAILABLE -> DiagnosticStrings(R.string.diag_ams_unavailable_title, R.string.diag_ams_unavailable_hint)
        AmsDiagnosticReason.SUBSCRIPTION_FAILED -> DiagnosticStrings(R.string.diag_ams_subscription_failed_title, R.string.diag_ams_subscription_failed_hint)
        AmsDiagnosticReason.GATT_ERROR -> DiagnosticStrings(R.string.diag_ams_gatt_error_title, R.string.diag_ams_gatt_error_hint)
    }

    fun wifiDropStrings(reason: WifiDropDiagnosticReason): DiagnosticStrings = when (reason) {
        WifiDropDiagnosticReason.NONE -> DiagnosticStrings(R.string.wifi_drop_summary)
        WifiDropDiagnosticReason.NO_WIFI -> DiagnosticStrings(R.string.wifi_drop_disconnected, R.string.diag_wifidrop_no_wifi_hint)
        WifiDropDiagnosticReason.WRONG_PIN -> DiagnosticStrings(R.string.wifi_drop_wrong_pin, R.string.diag_wifidrop_wrong_pin_hint)
        WifiDropDiagnosticReason.PIN_LOCKED -> DiagnosticStrings(R.string.wifi_drop_pin_locked, R.string.diag_wifidrop_pin_locked_hint)
        WifiDropDiagnosticReason.PAIR_FAILED -> DiagnosticStrings(R.string.wifi_drop_pair_failed, R.string.diag_wifidrop_pair_failed_hint)
        WifiDropDiagnosticReason.PAIR_AGAIN -> DiagnosticStrings(R.string.wifi_drop_pair_again, R.string.diag_wifidrop_pair_again_hint)
        WifiDropDiagnosticReason.FILE_TOO_LARGE -> DiagnosticStrings(R.string.wifi_drop_file_too_large, R.string.diag_wifidrop_file_too_large_hint)
        WifiDropDiagnosticReason.STORAGE_ACCESS_RESTRICTED -> DiagnosticStrings(R.string.wifi_drop_all_files, R.string.wifi_drop_storage_restricted_hint)
        WifiDropDiagnosticReason.SERVER_START_FAILED -> DiagnosticStrings(R.string.wifi_drop_server_failed, R.string.diag_wifidrop_server_failed_hint)
        WifiDropDiagnosticReason.UPLOAD_DECLINED -> DiagnosticStrings(R.string.wifi_drop_upload_declined, R.string.diag_wifidrop_upload_declined_hint)
        WifiDropDiagnosticReason.UPLOAD_CANCELLED -> DiagnosticStrings(R.string.wifi_drop_upload_cancelled, R.string.diag_wifidrop_upload_cancelled_hint)
        WifiDropDiagnosticReason.BLE_SYSPROXY_UNAVAILABLE -> DiagnosticStrings(R.string.l_drop_ble_unavailable, R.string.diag_wifidrop_ble_unavailable_hint)
        WifiDropDiagnosticReason.MEDIA_EXPORT_FAILED -> DiagnosticStrings(R.string.l_drop_media_export_failed, R.string.diag_wifidrop_media_export_failed_hint)
        WifiDropDiagnosticReason.TRANSFER_FAILED -> DiagnosticStrings(R.string.wifi_drop_failed, R.string.diag_wifidrop_transfer_failed_hint)
    }

    fun contactsCallsStrings(reason: ContactsCallsDiagnosticReason): DiagnosticStrings = when (reason) {
        ContactsCallsDiagnosticReason.NONE -> DiagnosticStrings(R.string.wear_contacts)
        ContactsCallsDiagnosticReason.MISSING_CONTACTS_PERMISSION -> DiagnosticStrings(R.string.diag_contacts_missing_perm_title, R.string.diag_contacts_missing_perm_hint)
        ContactsCallsDiagnosticReason.MISSING_CALL_LOG_PERMISSION -> DiagnosticStrings(R.string.diag_call_log_missing_perm_title, R.string.diag_call_log_missing_perm_hint)
        ContactsCallsDiagnosticReason.MISSING_BLUETOOTH_CONNECT -> DiagnosticStrings(R.string.diag_pbap_missing_bt_title, R.string.diag_pbap_missing_bt_hint)
        ContactsCallsDiagnosticReason.PBAP_NO_BOND -> DiagnosticStrings(R.string.diag_pbap_no_bond_title, R.string.diag_pbap_no_bond_hint)
        ContactsCallsDiagnosticReason.PBAP_BLUETOOTH_ERROR -> DiagnosticStrings(R.string.diag_pbap_bt_error_title, R.string.diag_pbap_bt_error_hint)
        ContactsCallsDiagnosticReason.PBAP_TIMEOUT -> DiagnosticStrings(R.string.diag_pbap_timeout_title, R.string.diag_pbap_timeout_hint)
        ContactsCallsDiagnosticReason.PBAP_OBEX_REJECTED -> DiagnosticStrings(R.string.diag_pbap_obex_rejected_title, R.string.diag_pbap_obex_rejected_hint)
        ContactsCallsDiagnosticReason.PBAP_INVALID_RESPONSE -> DiagnosticStrings(R.string.diag_pbap_invalid_response_title, R.string.diag_pbap_invalid_response_hint)
        ContactsCallsDiagnosticReason.PBAP_STORAGE_ERROR -> DiagnosticStrings(R.string.diag_pbap_storage_error_title, R.string.diag_pbap_storage_error_hint)
        ContactsCallsDiagnosticReason.CALL_LOG_ACCESS_DENIED -> DiagnosticStrings(R.string.diag_call_log_denied_title, R.string.diag_call_log_denied_hint)
        ContactsCallsDiagnosticReason.CALL_LOG_QUERY_FAILED -> DiagnosticStrings(R.string.diag_call_log_query_failed_title, R.string.diag_call_log_query_failed_hint)
        ContactsCallsDiagnosticReason.CALL_LOG_INSERT_FAILED -> DiagnosticStrings(R.string.diag_call_log_insert_failed_title, R.string.diag_call_log_insert_failed_hint)
    }

    fun resolveSysProxyReason(status: SysProxyEnforcerStatus?): SysProxyDiagnosticReason? {
        if (status == null) return null
        return when {
            !status.hasWriteSecureSettings -> SysProxyDiagnosticReason.MISSING_WRITE_SECURE_SETTINGS
            status.writeError != null -> SysProxyDiagnosticReason.WRITE_ERROR
            !status.disableHfp && !status.isHfpEnabled -> SysProxyDiagnosticReason.HFP_DISABLED_IN_SYSPROXY
            !status.isAllApplied -> SysProxyDiagnosticReason.SETTINGS_PENDING
            else -> SysProxyDiagnosticReason.OK
        }
    }

    fun resolveAncsReason(
        enabled: Boolean,
        state: AncsState,
        clientReason: AncsDiagnosticReason,
        canPostNotifications: Boolean
    ): AncsDiagnosticReason = when {
        !enabled -> AncsDiagnosticReason.DISABLED
        !canPostNotifications -> AncsDiagnosticReason.MISSING_POST_NOTIFICATIONS
        state == AncsState.UNAVAILABLE -> AncsDiagnosticReason.SERVICE_UNAVAILABLE
        state == AncsState.ERROR -> if (clientReason == AncsDiagnosticReason.SUBSCRIPTION_FAILED) {
            AncsDiagnosticReason.SUBSCRIPTION_FAILED
        } else {
            AncsDiagnosticReason.GATT_ERROR
        }
        state == AncsState.SUBSCRIBED -> AncsDiagnosticReason.OK
        else -> AncsDiagnosticReason.WAITING_FOR_BLE
    }

    fun resolveAmsReason(
        enabled: Boolean,
        state: AmsState,
        clientReason: AmsDiagnosticReason,
        canPostNotifications: Boolean
    ): AmsDiagnosticReason = when {
        !enabled -> AmsDiagnosticReason.DISABLED
        !canPostNotifications -> AmsDiagnosticReason.MISSING_POST_NOTIFICATIONS
        state == AmsState.UNAVAILABLE -> AmsDiagnosticReason.SERVICE_UNAVAILABLE
        state == AmsState.ERROR -> if (clientReason == AmsDiagnosticReason.SUBSCRIPTION_FAILED) {
            AmsDiagnosticReason.SUBSCRIPTION_FAILED
        } else {
            AmsDiagnosticReason.GATT_ERROR
        }
        state == AmsState.SUBSCRIBED -> AmsDiagnosticReason.OK
        else -> AmsDiagnosticReason.WAITING_FOR_BLE
    }

    fun resolveBleReason(
        snapshot: BleCentralKeepAliveSnapshot,
        hasBluetoothConnect: Boolean,
        hasBluetoothScan: Boolean,
        hasCompanionAddress: Boolean
    ): BleDiagnosticReason = when {
        !hasBluetoothConnect -> BleDiagnosticReason.MISSING_BLUETOOTH_CONNECT
        snapshot.reason == BleDiagnosticReason.BLUETOOTH_OFF -> BleDiagnosticReason.BLUETOOTH_OFF
        !hasCompanionAddress && !snapshot.running && snapshot.state == BleCentralRoleState.DISCONNECTED ->
            BleDiagnosticReason.NO_COMPANION_ADDRESS
        snapshot.state == BleCentralRoleState.CONNECTED_FALLBACK && snapshot.keepAliveNotificationsEnabled ->
            BleDiagnosticReason.NONE
        !hasBluetoothScan && snapshot.state != BleCentralRoleState.CONNECTED_15MS ->
            if (snapshot.state == BleCentralRoleState.CONNECTED_FALLBACK) BleDiagnosticReason.FALLBACK_MODE
            else BleDiagnosticReason.MISSING_BLUETOOTH_SCAN
        snapshot.state == BleCentralRoleState.CONNECTED_FALLBACK -> BleDiagnosticReason.FALLBACK_MODE
        snapshot.state == BleCentralRoleState.CONNECTED_15MS -> BleDiagnosticReason.NONE
        else -> snapshot.reason
    }

    internal fun resolveHfpReason(
        enabled: Boolean,
        hasBluetoothConnect: Boolean,
        sysProxyHfpEnabled: Boolean?,
        serviceRunning: Boolean,
        snapshot: HfpAutoConnectSnapshot
    ): HfpDiagnosticReason = when {
        !enabled -> HfpDiagnosticReason.DISABLED
        !hasBluetoothConnect -> HfpDiagnosticReason.MISSING_BLUETOOTH_CONNECT
        !serviceRunning && sysProxyHfpEnabled == false -> HfpDiagnosticReason.SYSPROXY_HFP_OFF
        !serviceRunning -> HfpDiagnosticReason.WAITING_FOR_BLE
        snapshot.reason != HfpDiagnosticReason.NONE -> snapshot.reason
        else -> when (snapshot.state) {
            HfpAutoConnectState.DISABLED -> HfpDiagnosticReason.DISABLED
            HfpAutoConnectState.IDLE -> HfpDiagnosticReason.WAITING_FOR_BLE
            HfpAutoConnectState.NO_CLASSIC_BOND -> HfpDiagnosticReason.NO_CLASSIC_BOND
            HfpAutoConnectState.PERMISSION_DENIED -> HfpDiagnosticReason.MISSING_BLUETOOTH_CONNECT
            HfpAutoConnectState.POLICY_FORBIDDEN -> HfpDiagnosticReason.POLICY_FORBIDDEN
            HfpAutoConnectState.API_UNAVAILABLE -> HfpDiagnosticReason.API_UNAVAILABLE
            HfpAutoConnectState.CONNECTED,
            HfpAutoConnectState.CONNECTING,
            HfpAutoConnectState.PROXY_CONNECTING,
            HfpAutoConnectState.DISCONNECTING,
            HfpAutoConnectState.TURBO_IDLE,
            HfpAutoConnectState.DISCONNECTED -> HfpDiagnosticReason.NONE
        }
    }

    internal fun isSysProxyNetwork(caps: NetworkCapabilities?): Boolean =
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) == true &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)

    internal fun isValidatedSysProxy(caps: NetworkCapabilities?): Boolean =
        isSysProxyNetwork(caps) && caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

    internal data class LinkStatus(
        @StringRes val title: Int,
        val tone: LinkTone,
        val bleConnected: Boolean,
        val channelClosed: Boolean
    ) {
        @StringRes
        fun networkDetail(checking: Boolean, networkPresent: Boolean): Int = when {
            checking && tone == LinkTone.Joining -> R.string.wear_internet_checking
            networkPresent -> R.string.wear_internet_unverified
            else -> R.string.wear_sysproxy_closed
        }
    }

    internal fun linkStatus(
        snapshot: BleCentralKeepAliveSnapshot,
        bleReason: BleDiagnosticReason,
        sysProxyReason: SysProxyDiagnosticReason?,
        hasBluetoothConnect: Boolean,
        sysProxyNetworkConnected: Boolean
    ): LinkStatus {
        val localReady = hasBluetoothConnect && snapshot.controlsReady
        val connected = localReady || snapshot.state == BleCentralRoleState.CONNECTED_15MS ||
            snapshot.state == BleCentralRoleState.CONNECTED_FALLBACK
        val closed = hasBluetoothConnect && connected && !sysProxyNetworkConnected
        val joining = isBleJoiningUi(snapshot, bleReason)
        val title = when {
            sysProxyNetworkConnected -> R.string.wear_link_ready
            !hasBluetoothConnect -> R.string.wear_ble_access
            localReady -> R.string.wear_bluetooth_connected
            closed -> R.string.wear_bluetooth_connected
            joining -> R.string.wear_ble_joining
            else -> R.string.wear_ble_offline
        }
        val tone = when {
            sysProxyNetworkConnected || localReady -> LinkTone.Ready
            !hasBluetoothConnect || sysProxyReason == SysProxyDiagnosticReason.MISSING_WRITE_SECURE_SETTINGS ||
                sysProxyReason == SysProxyDiagnosticReason.WRITE_ERROR -> LinkTone.Attention
            bleReason != BleDiagnosticReason.NONE && bleReason != BleDiagnosticReason.FALLBACK_MODE -> LinkTone.Attention
            closed || joining -> LinkTone.Joining
            else -> LinkTone.Idle
        }
        return LinkStatus(title, tone, connected, closed)
    }

    fun isBleJoiningUi(snapshot: BleCentralKeepAliveSnapshot, bleReason: BleDiagnosticReason): Boolean =
        (snapshot.state == BleCentralRoleState.SCANNING || snapshot.state == BleCentralRoleState.CONNECTING) &&
            (bleReason == BleDiagnosticReason.NONE || bleReason == BleDiagnosticReason.FALLBACK_MODE)

    fun shouldWarnMissingAccessibility(
        hfpEnabled: Boolean,
        autoTurboEnabled: Boolean,
        amsEnabled: Boolean = false,
        accessibilityEnabled: Boolean
    ): Boolean = ((hfpEnabled && autoTurboEnabled) || amsEnabled) && !accessibilityEnabled
}

object WearAccessibilityDiagnostics {
    fun isServiceEnabled(
        accessibilityEnabledSetting: Int,
        enabledServicesRaw: String?,
        packageName: String,
        serviceClassName: String
    ): Boolean {
        if (accessibilityEnabledSetting != 1 || enabledServicesRaw.isNullOrBlank()) return false
        val entries = enabledServicesRaw.split(':')
        for (rawEntry in entries) {
            val entry = rawEntry.trim()
            val slashIndex = entry.indexOf('/')
            if (slashIndex <= 0 || slashIndex >= entry.lastIndex) continue
            val entryPackage = entry.substring(0, slashIndex)
            val entryClass = entry.substring(slashIndex + 1)
            if (entryPackage != packageName) continue
            if (entryClass == serviceClassName ||
                (entryClass.startsWith(".") && serviceClassName == "$packageName$entryClass")
            ) {
                return true
            }
        }
        return false
    }

    internal fun observeBridgeSettings(context: Context, observer: ContentObserver) {
        for (key in listOf(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, Settings.Secure.ACCESSIBILITY_ENABLED)) {
            context.contentResolver.registerContentObserver(Settings.Secure.getUriFor(key), false, observer)
        }
    }

    fun isBezelBridgeEnabled(context: Context): Boolean = runCatching {
        val resolver = context.contentResolver
        val enabled = Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        val services = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        isServiceEnabled(enabled, services, context.packageName, BezelAndOutputBridgeService::class.java.name)
    }.getOrDefault(false)
}
