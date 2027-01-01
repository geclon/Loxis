package com.gw7.netbridge.hfp

import com.gw7.netbridge.diagnostics.DiagnosticSection
import com.gw7.netbridge.diagnostics.WearDiagnosticLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object HfpAutoConnectStateStore {
    private val state = MutableStateFlow(HfpAutoConnectSnapshot())
    val snapshot: StateFlow<HfpAutoConnectSnapshot> = state.asStateFlow()

    fun update(snapshot: HfpAutoConnectSnapshot) {
        val before = state.value
        state.value = snapshot
        if (before.state == snapshot.state && before.reason == snapshot.reason) return
        WearDiagnosticLog.bridgeState(DiagnosticSection.HFP, "state=${snapshot.state} reason=${snapshot.reason}")
    }
}
