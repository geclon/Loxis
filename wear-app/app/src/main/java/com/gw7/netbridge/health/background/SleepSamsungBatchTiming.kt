package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource

/**
 * Normalizes only the *report anchor*, not any measured interval.
 *
 * Samsung HeartRateSet documents 0..4 IBIs in an ordinary report and all IBI and
 * IBI status values in the first DataPoint of a batched report (empty thereafter).
 * The total interval duration need not equal the span of the HR timestamps.
 *
 * The newest actual event timestamp is an estimated right-hand anchor, not a
 * measured per-beat timestamp. The caller must not retain endpoints before the
 * batch's first actual event. Do not substitute callback arrival time, fill
 * missing beats, or move malformed aggregate data into the previous epoch.
 */
internal object SleepSamsungBatchTiming {
    data class Result(
        val reports: List<SensorSample>,
        val packed: Boolean = false,
        val ambiguous: Boolean = false,
        val windowStartMs: Long? = null,
        val conflictedAnchors: List<Long> = emptyList(),
    )

    private fun unknown() = Result(emptyList(), ambiguous = true)

    fun resolve(samples: List<SensorSample>): Result {
        if (samples.isEmpty()) return Result(emptyList())
        if (samples.any {
                it.source != SensorSource.SAMSUNG ||
                    it.trackerType != HealthTrackers.HEART_RATE_CONTINUOUS ||
                    it.timestampMs < 0L || it.values.size < 4
            }) return unknown()

        val counts = samples.map { sample ->
            val count = sample.values[3].intValue ?: 0
            // Check the entire flattened pair layout; never clamp a truncated
            // list into an apparently complete, timed set of valid intervals.
            val slots = sample.values.size - 4
            if (count < 0 || slots % 2 != 0 || count != slots / 2) return unknown()
            count
        }

        val first = samples.first()
        val last = samples.last()
        val firstOnly = counts.first() > 0 && counts.drop(1).all { it == 0 }
        if (samples.size > 1 && firstOnly) {
            // The flattened native count cannot distinguish a NULL IBI list
            // from an empty ordinary report. A first-only list of 1..4 values
            // fits either shape; assigning it to either endpoint could move a
            // measured beat to another epoch. Withhold its uncertain timing.
            if (counts.first() <= 4) return unknown()
            // Timestamp order is evidence for the window: don't reorder an
            // aggregate's header or guess a right edge from arrival time.
            // A shared timestamp alone cannot establish a batch time span.
            if (last.timestampMs <= first.timestampMs ||
                samples.zipWithNext().any { (a, b) -> b.timestampMs < a.timestampMs }
            ) return unknown()
            return Result(
                listOf(first.copy(timestampMs = last.timestampMs)),
                packed = true,
                windowStartMs = first.timestampMs,
            )
        }

        // A bulk array outside the documented first-only layout has no reliable
        // batch end timestamp. Never feed it to the ordinary back-projector.
        if (counts.any { it > 4 }) return unknown()
        val reports = ArrayList<SensorSample>(samples.size)
        val conflicts = mutableListOf<Long>()
        for (sample in samples.sortedBy { it.timestampMs }) {
            if (conflicts.lastOrNull() == sample.timestampMs) continue
            val preceding = reports.lastOrNull()
            if (preceding?.timestampMs == sample.timestampMs) {
                // A replay of the same report is not another heartbeat.
                // Conflicting payloads at one timestamp have no independent
                // anchor; don't guess which one belongs to this interval.
                if (preceding != sample) {
                    reports.removeAt(reports.lastIndex)
                    conflicts.add(sample.timestampMs)
                }
                continue
            }
            reports.add(sample)
        }
        return Result(reports, conflictedAnchors = conflicts)
    }
}
