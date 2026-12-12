package com.gw7.netbridge

import android.os.Parcelable
import com.gw7.netbridge.calls.WatchDialOriginTracker

internal data class ParsedHfpCall(val id: Int, val state: Int?, val isOutgoing: Boolean?, val number: String?) {
    val active get() = state != HFP_CALL_TERMINATED && state != HFP_CALL_DISCONNECTED
}

private const val HFP_CALL_TERMINATED = 7
private const val HFP_CALL_DISCONNECTED = 8
private val hfpCallIdPattern = Regex("""\bmId:\s*(-?\d+)""")
private val hfpCallStatePattern = Regex("""\bmState:\s*([A-Z_]+|\d+)\b""")
private val hfpOutgoingPattern = Regex("""\bm(?:Is)?Outgoing:\s*(true|false)\b""")
private val hfpNumberPattern = Regex("""\bmNumber:\s*([^,}]*)""")
private val hfpStates = mapOf(
    "ACTIVE" to 0, "HELD" to 1, "DIALING" to WatchDialOriginTracker.HFP_CALL_DIALING,
    "ALERTING" to WatchDialOriginTracker.HFP_CALL_ALERTING, "INCOMING" to 4, "WAITING" to 5,
    "HELD_BY_RESPONSE_AND_HOLD" to 6, "TERMINATED" to HFP_CALL_TERMINATED, "DISCONNECTED" to HFP_CALL_DISCONNECTED
)

internal fun parseHfpCallToString(text: String): ParsedHfpCall? {
    val id = hfpCallIdPattern.find(text)?.groupValues?.get(1)?.toIntOrNull() ?: return null
    val state = hfpCallStatePattern.find(text)?.groupValues?.get(1) ?: return null
    val outgoing = hfpOutgoingPattern.find(text)?.groupValues?.get(1)?.toBoolean()
    val number = hfpNumberPattern.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.any(Char::isDigit) }
    return ParsedHfpCall(id, state.toIntOrNull() ?: hfpStates[state], outgoing, number)
}

internal fun readHfpCall(call: Parcelable): ParsedHfpCall? {
    fun getter(name: String) = runCatching { call.javaClass.getMethod(name).invoke(call) }.getOrNull()
    val fallback by lazy { parseHfpCallToString(call.toString()) }
    val id = getter("getId") as? Int ?: fallback?.id ?: return null
    val reflectedState = getter("getState") as? Int
    if (reflectedState == null && fallback == null) return null
    val state = reflectedState ?: fallback?.state
    val outgoing = getter("isOutgoing") as? Boolean ?: fallback?.isOutgoing
    val number = (getter("getNumber") as? String)?.takeIf(String::isNotBlank) ?: fallback?.number
    return ParsedHfpCall(id, state, outgoing, number)
}
