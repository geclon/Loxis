package com.gw7.netbridge.health.measure

import kotlin.math.abs

/** Attempt-local aggregate rate evidence; not a clinical classification. */
internal data class EcgBpmSummary(
    val bpmStatus: String,
    val bpmRejectReason: String,
    val candidates: Int,
    val sqiKept: Int,
    val polarityMorphKept: Int,
    val adjacentPairs: Int,
    val validRrCount: Int,
    val medianRrMs: Double?,
    val rrSpreadPct: Double?,
    val dominantPolarityRatio: Double?,
)

/** Only genuine waveform candidates admitted by the existing SQI gates. */
internal data class EcgBpmCandidate(
    val apex: Int,
    val polarity: Double,
    val width: Int,
    val shape: DoubleArray,
    val waveformSupported: Boolean,
)

/**
 * Optional wellness rate for a waveform that has ALREADY passed SQI.
 * No rate decision modifies, repairs, removes or rescales waveform samples.
 *
 * Revisit original threshold excursions before the width/flank/raw checks.
 * A distinct rejected candidate remains an adjacency barrier. Otherwise
 * discarding an artifact between two pulses could create a false RR.
 */
internal object EcgBpmEstimator {
    data class Estimate(val bpm: Double?, val summary: EcgBpmSummary)
    private data class Group(
        val apex: Int,
        val polarity: Double,
        val clean: Boolean,
        val candidate: EcgBpmCandidate?,
    )

    private const val MIN_INTERVALS = 10
    private const val MIN_RATIO = .70
    private const val TEMPLATE_CORRELATION = .70
    private const val LONG_RR_FACTOR = 1.55

    /**
     * The input is the same centered filtered signal and detector profile
     * used by EcgPulseEvidence. Groups retain actual sample indices only,
     * including rejected candidates and noisy-window barriers.
     */
    fun estimate(
        signal: DoubleArray,
        hz: Int,
        profile: EcgDetectionProfile,
        cleanWindows: BooleanArray?,
        waveform: List<EcgBpmCandidate>,
        secondaryBarriers: Set<Int> = emptySet(),
    ): Estimate {
        fun cleanSpan(first: Int, last: Int): Boolean {
            if (!profile.qualifies(first, last)) return false
            if (cleanWindows == null) return true
            for (w in first / hz..last / hz) if (!cleanWindows[w]) return false
            return true
        }
        val flank = hz * 120 / 1000
        val byApex = waveform.associateBy { it.apex }
        val groups = ArrayList<Group>()

        // Group same-deflection components within the existing 120 ms
        // anchored neighborhood. A group can supply a rate candidate only
        // when exactly one original SQI-admitted event is present in it.
        var groupStart = -1
        var strongestApex = -1
        var strongest = -1.0
        var match: EcgBpmCandidate? = null
        var matches = 0
        var containsSecondaryBarrier = false
        fun finishGroup() {
            if (groupStart < 0) return
            val candidate = match?.takeIf { matches == 1 && !containsSecondaryBarrier }
            val apex = candidate?.apex ?: strongestApex
            val polarity = candidate?.polarity ?: if (signal[apex] > 0.0) 1.0 else -1.0
            groups.add(Group(apex, polarity, cleanSpan(apex - flank, apex + flank), candidate))
            groupStart = -1
            strongestApex = -1
            strongest = -1.0
            match = null
            matches = 0
            containsSecondaryBarrier = false
        }

        var i = 0
        while (i < signal.size) {
            if (abs(signal[i]) < profile.thresholdAt(i)) { i++; continue }
            val clean = cleanSpan(i, i)
            val polarity = if (signal[i] > 0.0) 1.0 else -1.0
            var apex = i
            // Split at the actual SQI boundary just like the original scan,
            // while retaining noisy runs as barriers rather than evidence.
            while (i < signal.size && cleanSpan(i, i) == clean && polarity * signal[i] >= profile.thresholdAt(i)) {
                if (polarity * signal[i] > polarity * signal[apex]) apex = i
                i++
            }
            if (groupStart >= 0 && (apex - groupStart) * 1000 > 120 * hz) finishGroup()
            if (groupStart < 0) groupStart = apex
            val prominence = abs(signal[apex])
            if (prominence > strongest) {
                strongest = prominence
                strongestApex = apex
            }
            if (apex in secondaryBarriers) containsSecondaryBarrier = true
            byApex[apex]?.let { candidate ->
                match = candidate
                matches++
            }
        }
        finishGroup()

        val cleanGroups = groups.filter { it.clean }
        val positive = cleanGroups.count { it.polarity > 0.0 }
        val negative = cleanGroups.size - positive
        val dominantPolarity = if (positive >= negative) 1.0 else -1.0
        val ratio = if (cleanGroups.isEmpty()) null
            else maxOf(positive, negative).toDouble() / cleanGroups.size
        var morphologyKept = 0
        var adjacentPairs = 0
        var validRrCount = 0
        var medianRrMs: Double? = null
        var spreadPct: Double? = null

        fun result(bpm: Double?, reason: String): Estimate = Estimate(bpm, EcgBpmSummary(
            bpmStatus = if (bpm == null) "withheld" else "available",
            bpmRejectReason = reason,
            candidates = groups.size,
            sqiKept = cleanGroups.size,
            polarityMorphKept = morphologyKept,
            adjacentPairs = adjacentPairs,
            validRrCount = validRrCount,
            medianRrMs = medianRrMs,
            rrSpreadPct = spreadPct,
            dominantPolarityRatio = ratio,
        ))

        if (cleanGroups.size < MIN_INTERVALS + 1)
            return result(null, "insufficient_clean_candidates")
        if (ratio == null || ratio < MIN_RATIO) return result(null, "dominant_polarity")

        val eligible = cleanGroups.mapNotNull { it.candidate }.filter {
            it.waveformSupported && it.width * 1000 <= 130 * hz &&
                it.polarity == dominantPolarity
        }
        // A representative recurring shape must agree with >=70% of ALL
        // clean original groups, not merely a conveniently filtered subset.
        // Normalized shape vectors are only evidence, never exported voltages.
        fun similar(a: EcgBpmCandidate, b: EcgBpmCandidate): Boolean {
            var correlation = 0.0
            for (k in a.shape.indices) correlation += a.shape[k] * b.shape[k]
            return correlation >= TEMPLATE_CORRELATION
        }
        var dominant = emptyList<EcgBpmCandidate>()
        for (template in eligible) {
            val matching = eligible.filter { similar(template, it) }
            if (matching.size > dominant.size) dominant = matching
        }
        morphologyKept = dominant.size
        if (morphologyKept * 10 < cleanGroups.size * 7)
            return result(null, "dominant_morphology")
        val kept = dominant.mapTo(HashSet()) { it.apex }

        // Do not zip the filtered/kept subset. Visit each ORIGINAL adjacent
        // pair exactly once; rejected groups and dirty spans block the pair.
        val plausibleRr = ArrayList<Double>()
        for (k in 1 until groups.size) {
            val a = groups[k - 1]
            val b = groups[k]
            if (a.apex !in kept || b.apex !in kept || !cleanSpan(a.apex, b.apex)) continue
            adjacentPairs++
            val rr = (b.apex - a.apex) * 1000.0 / hz
            if (rr in 250.0..2000.0) plausibleRr.add(rr)
        }

        validRrCount = plausibleRr.size
        if (adjacentPairs < MIN_INTERVALS) return result(null, "insufficient_adjacent_pairs")
        if (plausibleRr.size < MIN_INTERVALS) return result(null, "insufficient_valid_rr")

        val firstMedian = median(plausibleRr.sorted())
        // Long missed/invalid intervals do not become a rate by halving
        // them or inventing intervening deflections. Exclude their duration.
        val validRr = plausibleRr.filter { it <= LONG_RR_FACTOR * firstMedian }.sorted()
        validRrCount = validRr.size
        if (validRr.size < MIN_INTERVALS) return result(null, "insufficient_valid_rr")

        val med = median(validRr)
        medianRrMs = med
        val p10 = validRr[(validRr.size - 1) / 10]
        val p90 = validRr[(validRr.size - 1) * 9 / 10]
        spreadPct = 100.0 * (p90 - p10) / med
        // These intervals are disjoint actual original pairs. Their summed
        // duration is measured coverage, not interpolated/restored coverage.
        if (validRr.sum() < signal.size * 1000.0 / hz * MIN_RATIO)
            return result(null, "insufficient_coverage")

        val bpm = 60_000.0 / med
        // Preserve the existing wire ranges. Do not clamp an estimate to a
        // plausible-looking number just to make it representable.
        val maximum = if (hz == 500) 200.0 else 220.0
        if (!bpm.isFinite() || bpm !in 30.0..maximum) return result(null, "rate_out_of_range")
        return result(bpm, "none")
    }

    private fun median(sorted: List<Double>): Double =
        (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) * .5
}
