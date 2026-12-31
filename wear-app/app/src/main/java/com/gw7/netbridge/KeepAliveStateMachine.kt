package com.gw7.netbridge

enum class BleCentralRoleState(val displayText: String) {
    DISCONNECTED("Disconnected"),
    SCANNING("Scanning BLE"),
    CONNECTING("Connecting"),
    CONNECTED_15MS("Connected 15ms role"),
    CONNECTED_FALLBACK("Connected (GATT fallback)")
}

sealed class KeepAliveAction {
    data class RequestHighPriorityAndConnected(
        val mac: String,
        val isFallback: Boolean = false
    ) : KeepAliveAction()
    data class CloseAndRetryAfter(val delayMs: Long, val errorStatus: Int) : KeepAliveAction()
}

/**
 * Pure state machine governing BLE Central keep-alive transitions and error backoff.
 * Uses raw Bluetooth profile/GATT integer constants so unit tests run on the JVM.
 */
class KeepAliveStateMachine {
    var state: BleCentralRoleState = BleCentralRoleState.DISCONNECTED
        private set
    var consecutiveErrors: Int = 0
        private set
    var consecutiveGattSetupFailures: Int = 0
        private set
    var rapidDropStreak: Int = 0
        private set
    var lastStatus: Int? = null
        private set

    fun onScanStarted(): BleCentralRoleState {
        state = BleCentralRoleState.SCANNING
        return state
    }

    fun onConnectInitiated(): BleCentralRoleState {
        state = BleCentralRoleState.CONNECTING
        return state
    }

    fun onScanTimeoutOrFailed(isScreenInteractive: Boolean = true): Long {
        consecutiveErrors++
        state = BleCentralRoleState.DISCONNECTED
        return computeBackoffMs(consecutiveErrors, isScreenInteractive = isScreenInteractive)
    }

    fun onConnectTimeout(isScreenInteractive: Boolean = true): Long {
        consecutiveErrors++
        state = BleCentralRoleState.DISCONNECTED
        return computeBackoffMs(consecutiveErrors, isScreenInteractive = isScreenInteractive)
    }

    fun onGattSetupFailure(isScreenInteractive: Boolean = true): Long {
        consecutiveGattSetupFailures++
        consecutiveErrors = maxOf(consecutiveErrors, consecutiveGattSetupFailures)
        state = BleCentralRoleState.DISCONNECTED
        return computeBackoffMs(consecutiveGattSetupFailures, isScreenInteractive = isScreenInteractive)
    }

    fun onGattSetupSucceeded() {
        consecutiveGattSetupFailures = 0
    }

    fun onConnectionStateChange(
        mac: String,
        status: Int,
        newState: Int,
        isFallback: Boolean = false,
        isScreenInteractive: Boolean = true
    ): KeepAliveAction {
        lastStatus = status
        return when (newState) {
            PROFILE_STATE_CONNECTED -> {
                if (status == GATT_SUCCESS) {
                    consecutiveErrors = 0
                    state = if (isFallback) {
                        BleCentralRoleState.CONNECTED_FALLBACK
                    } else {
                        BleCentralRoleState.CONNECTED_15MS
                    }
                    KeepAliveAction.RequestHighPriorityAndConnected(mac, isFallback)
                } else {
                    consecutiveErrors++
                    state = BleCentralRoleState.DISCONNECTED
                    KeepAliveAction.CloseAndRetryAfter(
                        computeBackoffMs(consecutiveErrors, isScreenInteractive = isScreenInteractive),
                        status
                    )
                }
            }
            PROFILE_STATE_DISCONNECTED -> {
                val wasConnected = state == BleCentralRoleState.CONNECTED_15MS ||
                    state == BleCentralRoleState.CONNECTED_FALLBACK
                state = BleCentralRoleState.DISCONNECTED
                if (status == GATT_SUCCESS) {
                    consecutiveErrors = 0
                    onConnectionSettled()
                    KeepAliveAction.CloseAndRetryAfter(CLEAN_DISCONNECT_RETRY_MS, status)
                } else if ((status == 8 || status == 19) && wasConnected && rapidDropStreak == 0) {
                    rapidDropStreak = 1
                    consecutiveErrors = maxOf(consecutiveErrors + 1, 1)
                    KeepAliveAction.CloseAndRetryAfter(FAST_LINK_DROP_RETRY_MS, status)
                } else {
                    rapidDropStreak++
                    consecutiveErrors = maxOf(consecutiveErrors + 1, rapidDropStreak)
                    KeepAliveAction.CloseAndRetryAfter(
                        computeBackoffMs(consecutiveErrors, isScreenInteractive = isScreenInteractive),
                        status
                    )
                }
            }
            else -> KeepAliveAction.CloseAndRetryAfter(BASE_BACKOFF_MS, status)
        }
    }

    fun shouldScheduleUpgradeScan(): Boolean = state == BleCentralRoleState.CONNECTED_FALLBACK

    fun onConnectionSettled() {
        rapidDropStreak = 0
    }

    fun onResetNotification(): Long {
        onConnectionSettled()
        consecutiveErrors = 0
        consecutiveGattSetupFailures = 0
        lastStatus = GATT_SUCCESS
        state = BleCentralRoleState.DISCONNECTED
        return RESET_RECONNECT_DELAY_MS
    }

    fun onStopped() {
        onConnectionSettled()
        consecutiveErrors = 0
        consecutiveGattSetupFailures = 0
        state = BleCentralRoleState.DISCONNECTED
    }

    companion object {
        const val GATT_SUCCESS = 0
        const val PROFILE_STATE_DISCONNECTED = 0
        const val PROFILE_STATE_CONNECTED = 2
        const val CLEAN_DISCONNECT_RETRY_MS = 1_000L
        const val FAST_LINK_DROP_RETRY_MS = 1_500L
        const val RESET_RECONNECT_DELAY_MS = 2_200L
        const val BASE_BACKOFF_MS = 5_000L
        const val MAX_BACKOFF_MS = 30_000L
        const val MAX_SCREEN_OFF_BACKOFF_MS = 300_000L
        const val RESET_PAYLOAD = "RESET"
        const val PROBE_PAYLOAD = "PROBE"
        const val CALL_ACTIVE_PAYLOAD = "CALL:1"
        const val CALL_INACTIVE_PAYLOAD = "CALL:0"

        fun isCallActivePayload(payload: ByteArray?): Boolean =
            payload?.toString(Charsets.UTF_8) == CALL_ACTIVE_PAYLOAD

        fun isCallInactivePayload(payload: ByteArray?): Boolean =
            payload?.toString(Charsets.UTF_8) == CALL_INACTIVE_PAYLOAD

        fun isResetPayload(payload: ByteArray?): Boolean {
            if (payload == null) return false
            return payload.toString(Charsets.UTF_8) == RESET_PAYLOAD
        }

        fun isProbePayload(payload: ByteArray?): Boolean {
            if (payload == null) return false
            return payload.toString(Charsets.UTF_8) == PROBE_PAYLOAD
        }

        fun computeBackoffMs(consecutiveErrors: Int, isScreenInteractive: Boolean = true): Long {
            val capMs = if (isScreenInteractive) MAX_BACKOFF_MS else MAX_SCREEN_OFF_BACKOFF_MS
            val maxShift = if (isScreenInteractive) 4 else 6
            if (consecutiveErrors <= 1) return BASE_BACKOFF_MS
            val shift = (consecutiveErrors - 1).coerceAtMost(maxShift)
            return (BASE_BACKOFF_MS shl shift).coerceAtMost(capMs)
        }
    }
}
