package com.gw7.netbridge.calls

internal data class WatchDialOriginEvent(val number: String?, val timestampMs: Long)

internal class WatchDialOriginTracker {
    private var armedAtElapsedMs: Long? = null
    private var armedNumber: String? = null
    private val activeCallIds = mutableSetOf<Int>()
    private val awaitingNumber = mutableMapOf<Int, Long>()

    fun onWatchDialClicked(elapsedMs: Long, number: String? = null) {
        armedAtElapsedMs = elapsedMs
        armedNumber = number
    }

    fun forgetCall(callId: Int) {
        activeCallIds.remove(callId)
        awaitingNumber.remove(callId)
    }

    fun onHfpCallChanged(
        callId: Int, state: Int?, isOutgoing: Boolean?, number: String?, active: Boolean,
        isInteractive: Boolean, elapsedMs: Long, wallClockMs: Long
    ): WatchDialOriginEvent? {
        if (!active) {
            forgetCall(callId)
            return null
        }
        val knownNumber = number?.takeIf(String::isNotBlank)
        if (!activeCallIds.add(callId)) {
            if (knownNumber == null) return null
            val originalTime = awaitingNumber.remove(callId) ?: return null
            return WatchDialOriginEvent(knownNumber, originalTime)
        }
        val armedAt = armedAtElapsedMs ?: return null
        val outgoing = isOutgoing == true || state == HFP_CALL_DIALING || state == HFP_CALL_ALERTING
        if (!outgoing || !isInteractive || elapsedMs - armedAt !in 0..WATCH_DIAL_ARM_WINDOW_MS) return null

        val resolved = knownNumber ?: armedNumber?.takeIf(String::isNotBlank)
        armedAtElapsedMs = null
        armedNumber = null
        if (resolved == null) awaitingNumber[callId] = wallClockMs
        return WatchDialOriginEvent(resolved, wallClockMs)
    }

    companion object {
        const val WATCH_DIAL_ARM_WINDOW_MS = 12_000L
        const val HFP_CALL_DIALING = 2
        const val HFP_CALL_ALERTING = 3
    }
}
