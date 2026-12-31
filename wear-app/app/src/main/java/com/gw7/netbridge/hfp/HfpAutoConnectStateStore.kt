package com.gw7.netbridge.hfp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object HfpAutoConnectStateStore {
    private val state = MutableStateFlow(HfpAutoConnectSnapshot())
    val snapshot: StateFlow<HfpAutoConnectSnapshot> = state.asStateFlow()

    fun update(snapshot: HfpAutoConnectSnapshot) {
        state.value = snapshot
    }
}
