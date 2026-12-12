package com.gw7.netbridge

import com.gw7.netbridge.diagnostics.BleDiagnosticReason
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
        _snapshot.value = snapshot
    }
}
