package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.measure.SamsungMeasurements

/** Flush scheduling only. Never constitutes coverage, a terminal ACK or a sleep feature. */
internal class NightNativeHeartDelivery {
    private var began: Long? = null
    private var lastHr: Long? = null
    private var lastIbi: Long? = null

    fun reset() { began = null; lastHr = null; lastIbi = null }

    // Caller supplies only a single, structurally validated ordinary report
    // from the active Samsung registration. Expired, uncertain, packed and
    // mixed callbacks explicitly reset this bounded proof instead.
    fun observe(report: SensorSample, now: Long) {
        val time = report.timestampMs
        val bpm = report.values.firstOrNull()?.intValue
        if (now - time !in 0..2_000L || report.values.getOrNull(2)?.intValue != 1 ||
            bpm == null || bpm !in 35..190) { reset(); return }
        val prior = lastHr
        // Out-of-order/replayed callbacks cannot extend a live stream. Don't
        // let a same-time conflicting payload restart a run on this reading.
        if (prior != null && time <= prior) { reset(); return }
        if (prior == null || time - prior > 2_000L ||
            lastIbi?.let { time - it <= 4_000L } != true) reset()
        lastHr = time
        if (SamsungMeasurements.intervals(report).any { it != null }) {
            lastIbi = time
            if (began == null) began = time
        }
    }

    fun covers(now: Long, intervalMs: Long): Boolean {
        val start = began ?: return false
        val latest = lastHr ?: return false
        val ibi = lastIbi ?: return false
        // A normal ~1-Hz registration can start one/two ticks after registration.
        return intervalMs >= 4_000L && now - latest in 0..2_000L && now - ibi in 0..4_000L &&
            now - start >= intervalMs - 2_000L
    }
}
