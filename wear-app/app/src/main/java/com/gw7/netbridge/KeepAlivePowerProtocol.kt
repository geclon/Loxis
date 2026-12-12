package com.gw7.netbridge

internal fun LinkPowerGovernor.handleKeepAlivePayload(
    payload: ByteArray,
    onReset: () -> Unit,
    onProbe: () -> Unit
) {
    when {
        payload.firstOrNull() == LinkPowerProtocol.MAGIC -> LinkPowerProtocol.decode(payload)?.let(::onFrame)
        KeepAliveStateMachine.isResetPayload(payload) -> onReset()
        !isAdaptiveActive && KeepAliveStateMachine.isProbePayload(payload) -> onProbe()
    }
}

internal fun LinkPowerGovernor.onKeepAliveConnectionUpdate(
    interval: Int,
    latency: Int,
    timeout: Int,
    status: Int
): Boolean {
    val adaptive = isAdaptiveActive
    onConnectionUpdated(interval, latency, timeout, status)
    return adaptive || (status == 0 && interval in 1..0xffff && shouldSuppressLegacyInterval(interval))
}
