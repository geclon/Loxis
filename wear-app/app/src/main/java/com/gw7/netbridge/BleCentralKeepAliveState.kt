package com.gw7.netbridge

import com.gw7.netbridge.diagnostics.BleDiagnosticReason
import com.gw7.netbridge.diagnostics.DiagnosticSection
import com.gw7.netbridge.diagnostics.WearDiagnosticLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BleCentralKeepAliveSnapshot(
    val state: BleCentralRoleState = BleCentralRoleState.DISCONNECTED,
    val targetMac: String? = null,
    val targetSource: CompanionMacSource? = null,
    val lastStatus: Int? = null,
    val errorNote: String? = null,
    val reason: BleDiagnosticReason = BleDiagnosticReason.NONE,
    val running: Boolean = false,
    val gear: LinkPowerGear = LinkPowerGear.INTERACTIVE_BALANCED,
    val isAdaptiveActive: Boolean = false,
    val observedIntervalMs: Float? = null,
    val observedLatency: Int? = null,
    val keepAliveNotificationsEnabled: Boolean = false,
    val controlsReady: Boolean = false,
    val controlsConnectedAt: Long? = null,
    val lastLinkFailure: BleDiagnosticReason = BleDiagnosticReason.NONE,
    val lastLinkStatus: Int? = null
)

object BleCentralKeepAliveState {
    private val _snapshot = MutableStateFlow(BleCentralKeepAliveSnapshot())
    val snapshot: StateFlow<BleCentralKeepAliveSnapshot> = _snapshot.asStateFlow()

    internal fun update(snapshot: BleCentralKeepAliveSnapshot) {
        val before = _snapshot.value
        _snapshot.value = snapshot
        // High-rate telemetry can update the snapshot without creating a diagnostic event.
        if (before.state == snapshot.state && before.reason == snapshot.reason &&
            before.running == snapshot.running && before.controlsReady == snapshot.controlsReady &&
            before.keepAliveNotificationsEnabled == snapshot.keepAliveNotificationsEnabled &&
            before.gear == snapshot.gear && before.isAdaptiveActive == snapshot.isAdaptiveActive &&
            before.lastLinkFailure == snapshot.lastLinkFailure && before.lastLinkStatus == snapshot.lastLinkStatus
        ) return
        WearDiagnosticLog.bridgeState(
            DiagnosticSection.BLE,
            "state=${snapshot.state} reason=${snapshot.reason} running=${snapshot.running} " +
                "controlsReady=${snapshot.controlsReady} keepAliveNotifications=${snapshot.keepAliveNotificationsEnabled} " +
                "gear=${snapshot.gear} adaptive=${snapshot.isAdaptiveActive} " +
                "lastLinkFailure=${snapshot.lastLinkFailure} lastLinkStatus=${snapshot.lastLinkStatus}"
        )
    }
}
