package com.gw7.netbridge.health.background

import com.gw7.netbridge.BuildConfig
import com.gw7.netbridge.health.sync.HealthRecord
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.abs

/** Debugger only. One process-local summary; no source samples, dates, logs or wire fields in the summary.
 * Only durable active epochs count. Pre-sleep motion history has no HR denominator. */
internal class NightCaptureAudit {
    private var epochs = 0
    private var motion = 0
    private var ibi = 0
    private var joint = 0
    private var gap = 0
    private var longest = 0
    var attempts = 0
    var acknowledged = 0
    var drain: Boolean? = null
    private var marker = false
    private var linkedMs = 0L
    private var linkedEpochs = 0
    private var linkedJointEpochs = 0
    private var linkedGap = 0
    private var longestLinkedGap = 0
    // One previous slot is sufficient to account for a genuine linked
    // interval crossing its edge. No raw payload is retained or logged.
    private class LinkedSlot(
        val end: Long, val hasMotion: Boolean, val lastOffset: Int?,
        var covered: Int,
    )
    private var pendingLink: LinkedSlot? = null

    private fun decodedEndpoints(row: HealthRecord): List<Pair<Int, Int>> {
        if (row.quality != "measured" || row.endMs - row.startMs != 30_000L) return emptyList()
        val payload = row.payloadBase64 ?: return emptyList()
        // Reject malformed/oversized payloads rather than counting them as linked evidence.
        val decoded = runCatching { Base64.getDecoder().decode(payload) }.getOrNull() ?: return emptyList()
        if (decoded.size !in 4..512 || decoded.size % 4 != 0) return emptyList()
        val bytes = ByteBuffer.wrap(decoded).order(ByteOrder.LITTLE_ENDIAN)
        var previous = -1
        val result = ArrayList<Pair<Int, Int>>(decoded.size / 4)
        while (bytes.hasRemaining()) {
            val offset = bytes.short.toInt() and 0xffff
            val ibi = bytes.short.toInt() and 0xffff
            if (offset !in 0..29_999 || offset <= previous || ibi !in 300..2000) return emptyList()
            result.add(offset to ibi)
            previous = offset
        }
        return result
    }

    private fun qualified(slot: LinkedSlot) = slot.covered >= 27_000
    private fun finishLink(slot: LinkedSlot) {
        linkedMs += slot.covered
        if (qualified(slot)) linkedEpochs++
        if (qualified(slot) && slot.hasMotion) {
            linkedJointEpochs++
            linkedGap = 0
        } else longestLinkedGap = maxOf(longestLinkedGap, ++linkedGap)
    }

    private fun link(row: HealthRecord) {
        val points = decodedEndpoints(row)
        var coverage = points.zipWithNext().sumOf { (a, b) ->
            val dt = b.first - a.first
            if (abs(dt - b.second) <= 100) dt else 0
        }
        pendingLink?.let { previous ->
            val last = previous.lastOffset
            val first = points.firstOrNull()
            if (previous.end == row.startMs && last != null && first != null &&
                abs(30_000 - last + first.first - first.second) <= 100) {
                previous.covered += 30_000 - last
                coverage += first.first
            }
            finishLink(previous)
        }
        val motion = row.values["motionVariance"]
        val samples = row.values["accSamples"]
        pendingLink = LinkedSlot(row.endMs,
            samples != null && samples in 675.0..750.0 && samples % 1.0 == 0.0 &&
                motion != null && motion.isFinite() && motion >= 0.0,
            points.lastOrNull()?.first, coverage)
    }

    fun committed(rows: List<HealthRecord>) {
        for (record in rows) {
            if (record.kind == "sleepSession") marker = true
            if (record.kind != "sleepEpoch") continue
            link(record)
            epochs++
            val hasMotion = record.values.containsKey("motionVariance")
            val hasIbi = !record.payloadBase64.isNullOrEmpty()
            if (hasMotion) motion++
            if (hasIbi) ibi++
            if (hasMotion && hasIbi) {
                joint++
                gap = 0
            } else longest = maxOf(longest, ++gap)
        }
    }

    fun summary(grid: SleepEpochGrid, expected: Int, held: Long, batchUs: Int): Map<String, Long> {
        val last = pendingLink
        val lastQualified = last != null && qualified(last)
        val lastJoint = lastQualified && last?.hasMotion == true
        val missing = maxOf(0, expected - epochs)
        val pendingGap = if (lastJoint) 0 else linkedGap + if (last != null) 1 else 0
        // Evaluate the pending slot without mutating anything: repeated
        // debugger reads are idempotent, and missing durable slots stay gaps.
        return mapOf(
        "expected" to expected.toLong(), "durable" to epochs.toLong(), "motion" to motion.toLong(),
        "anyIbi" to ibi.toLong(), "motionAndAnyIbi" to joint.toLong(),
        "longestGapEpochs" to maxOf(longest, gap + missing).toLong(),
        "linkedIbiMs" to linkedMs + (last?.covered ?: 0),
        "linkedIbiExpectedMs" to expected.toLong() * 30_000L,
        "linkedIbiEpochs90Pct" to (linkedEpochs + if (lastQualified) 1 else 0).toLong(),
        "motionAndLinkedIbi90Pct" to (linkedJointEpochs + if (lastJoint) 1 else 0).toLong(),
        "longestLinkedJointGapEpochs" to maxOf(longestLinkedGap, pendingGap + missing).toLong(),
        "hrPoints" to grid.receivedHrPoints.toLong(), "maxHrLagMs" to grid.maxHrLagMs,
        "expiredIbi" to grid.expiredIbi.toLong(), "lateIbi" to grid.lateIbi.toLong(),
        "expiredMotion" to grid.expiredMotion.toLong(), "ambiguous" to grid.ambiguousIbiBatches.toLong(),
        "periodicRequests" to attempts.toLong(), "periodicSuccess" to acknowledged.toLong(),
        "drain" to when (drain) { null -> -1L; true -> 1L; false -> 0L },
        "marker" to if (marker) 1L else 0L, "writeLockMs" to held, "batchUs" to batchUs.toLong()
        )
    }

    companion object {
        private var active: NightCaptureAudit? = null
        @Volatile var last: Map<String, Long>? = null
            private set
        @Synchronized fun clear() { active = null; last = null }
        @Synchronized fun begin(): NightCaptureAudit? {
            if (!BuildConfig.DEBUG) return null
            clear()
            return NightCaptureAudit().also { active = it }
        }
        @Synchronized fun end(audit: NightCaptureAudit, summary: Map<String, Long>?) {
            if (active !== audit) return
            active = null
            last = summary
        }
    }
}
