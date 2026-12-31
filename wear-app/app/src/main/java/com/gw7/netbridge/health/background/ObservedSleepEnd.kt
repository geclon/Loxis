package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.sync.HealthRecord
import com.gw7.netbridge.health.sync.HealthWire

/** An observed wake from this live owner is useful even when terminal sensor
 * buffers cannot be proven empty. Never infer a wake from capture stop alone. */
internal fun observedSleepEndRecord(session: Long, activeStart: Long, stop: Long, state: SleepV2State,
                                    manualAt: Long?, behaviorAt: Long?, whsAt: Long?): HealthRecord? {
    if (session < 0 || session % EPOCH_MS != 0L || activeStart < session ||
        stop <= activeStart || stop - session > 1440L * EPOCH_MS + EPOCH_MS - 1) return null
    fun valid(at: Long?) = at?.takeIf { it > activeStart && it <= stop }
    val event = when (state) {
        SleepV2State.GRACEFUL_END -> valid(manualAt)?.takeIf { it == stop }?.let { 1 to it }
        SleepV2State.NATURAL_END -> valid(whsAt)?.let { 3 to it } ?: valid(behaviorAt)?.let { 2 to it }
        else -> null
    } ?: return null
    return HealthRecord(stableId("sleepV2/$session/wakeObservedV1"), HealthWire.SLEEP_END_OBSERVED_V1,
        session, event.second, mapOf("version" to 1.0, "wakeSource" to event.first.toDouble()), "wear", "measured")
}
