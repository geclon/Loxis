package com.gw7.netbridge.health.measure

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Conservative signal-evidence gate for measured single-lead wellness traces.
 * This is neither a rhythm classifier nor clinical ECG quality validation.
 * The waveform is never altered by this score. Candidate shapes are compared
 * solely to decide whether enough repeated deflections are supported.
 */
internal object EcgPulseEvidence {
    data class Assessment(val deflectionCount: Int, val bpm: Double?, val bpmSummary: EcgBpmSummary? = null)

    /** Controlled aggregate diagnostics, emitted only for an explicitly supplied local sink. */
    enum class Metric {
        INPUT_VALID, CLEAN_WINDOW_COUNT, CLEAN_WINDOW_FRACTION, CLEAN_SAMPLE_COUNT,
        AMPLITUDE_P99, AMPLITUDE_CONTRAST, FILTERED_CANDIDATES, WIDTH_SUPPORTED,
        FLANK_SUPPORTED, RAW_SUPPORTED, RAW_REQUIRED_RUN, EVENT_COUNT_MIN,
        EVENT_COUNT_MAX, SHORT_GAP_RATIO, SHAPE_SUPPORTED_COUNT, SHAPE_SUPPORTED_FRACTION,
        COVERAGE_START_MS, COVERAGE_END_MS, MAX_GAP_MS, ACCEPTED,
        ADAPTIVE_WINDOW_FRACTION, ADAPTIVE_MEDIAN_P99, SECONDARY_SUPPRESSED,
    }
    data class Diagnostic(
        val metric: Metric,
        val value: Double,
        val threshold: Double? = null,
        val passed: Boolean? = null,
    )
    private data class Deflection(
        val apex: Int,
        val polarity: Double,
        val prominence: Double,
        val width: Int,
        val shape: DoubleArray,
    )

    /**
     * [measured] must be unfiltered actual observations aligned to [filtered]
     * (at 250Hz they may be every second original 500Hz reading, never a
     * filtered or synthesized value). A filtered impulse alone is not evidence.
     * [cleanWindows] marks consecutive one-second quality bins, if available.
     */
    fun assess(
        filtered: DoubleArray,
        sampleRateHz: Int,
        cleanWindows: BooleanArray? = null,
        measured: DoubleArray,
        diagnostic: ((Diagnostic) -> Unit)? = null,
    ): Assessment? {
        // Diagnostics are best effort and cannot change the measurement verdict.
        // No points, peak positions, waveform payload or rate are sent to the sink.
        fun report(metric: Metric, value: Double, threshold: Double? = null, passed: Boolean? = null) {
            if (diagnostic != null && value.isFinite() && (threshold == null || threshold.isFinite()))
                runCatching { diagnostic(Diagnostic(metric, value, threshold, passed)) }
        }
        val hz = sampleRateHz
        if (hz != 250 && hz != 500 || filtered.size !in 20 * hz..32 * hz ||
            filtered.size % hz != 0 || measured.size != filtered.size ||
            filtered.any { !it.isFinite() || abs(it) > 32.768 } || measured.any { !it.isFinite() }) {
            report(Metric.INPUT_VALID, 0.0, 1.0, false)
            return null
        }
        val seconds = filtered.size / hz
        if (cleanWindows != null) {
            if (cleanWindows.size != seconds) {
                report(Metric.CLEAN_WINDOW_COUNT, cleanWindows.size.toDouble(), seconds.toDouble(), false)
                return null
            }
            val cleanCount = cleanWindows.count { it }
            val cleanEnough = cleanCount * 10 >= seconds * 7
            report(Metric.CLEAN_WINDOW_FRACTION, cleanCount.toDouble() / seconds, .7, cleanEnough)
            if (!cleanEnough) return null
        }
        fun cleanSpan(first: Int, last: Int): Boolean {
            if (first < 0 || last >= filtered.size || first > last) return false
            if (cleanWindows == null) return true
            for (w in first / hz..last / hz) if (!cleanWindows[w]) return false
            return true
        }

        val pool = filtered.indices.filter { cleanSpan(it, it) }.map { filtered[it] }.sorted()
        if (pool.isEmpty()) {
            report(Metric.CLEAN_SAMPLE_COUNT, 0.0, 1.0, false)
            return null
        }
        val center = (pool[(pool.size - 1) / 2] + pool[pool.size / 2]) * .5
        val x = DoubleArray(filtered.size) { filtered[it] - center }
        val levels = pool.map { abs(it - center) }.sorted()
        val peak = levels[levels.size * 99 / 100]
        val noise = levels[levels.size * 70 / 100]
        // A few outliers and a smooth broad oscillation do not establish ECG.
        report(Metric.AMPLITUDE_P99, peak, .08, peak >= .08)
        if (peak < .08) return null
        report(Metric.AMPLITUDE_CONTRAST, peak, 4.0 * noise, peak >= 4.0 * noise)
        if (peak < 4.0 * noise) return null
        val threshold = max(.08, max(.55 * peak, 3.0 * noise))

        // Preserve the existing detector exactly for already-accepted traces.
        // Keep legacy diagnostics ephemeral; a successful adaptive attempt
        // must not inherit a failed legacy verdict.
        val oldDiagnostics = if (diagnostic == null) null else ArrayList<Diagnostic>()
        val oldSink: ((Diagnostic) -> Unit)? = oldDiagnostics?.let { list -> { event -> list.add(event); Unit } }
        val legacy = detectCandidates(x, measured, hz, cleanWindows,
            EcgDetectionProfile.fixed(x.size, threshold), adaptive = false, diagnostic = oldSink)
        if (legacy != null) {
            if (diagnostic != null) oldDiagnostics?.forEach { event -> runCatching { diagnostic(event) } }
            return legacy
        }

        val profile = EcgDetectionProfile.adaptive(x, hz, cleanWindows)
        val enoughWindows = profile.qualifiedFraction >= .70
        report(Metric.ADAPTIVE_WINDOW_FRACTION, profile.qualifiedFraction, .70, enoughWindows)
        if (!enoughWindows) return null
        profile.medianWindowPeak?.let { report(Metric.ADAPTIVE_MEDIAN_P99, it) }
        return detectCandidates(x, measured, hz, cleanWindows, profile, adaptive = true, diagnostic = diagnostic)
    }

    private fun detectCandidates(
        x: DoubleArray,
        measured: DoubleArray,
        hz: Int,
        cleanWindows: BooleanArray?,
        profile: EcgDetectionProfile,
        adaptive: Boolean,
        diagnostic: ((Diagnostic) -> Unit)?,
    ): Assessment? {
        fun report(metric: Metric, value: Double, threshold: Double? = null, passed: Boolean? = null) {
            if (diagnostic != null && value.isFinite() && (threshold == null || threshold.isFinite()))
                runCatching { diagnostic(Diagnostic(metric, value, threshold, passed)) }
        }
        fun cleanSpan(first: Int, last: Int): Boolean {
            if (!profile.qualifies(first, last)) return false
            if (cleanWindows == null) return true
            for (w in first / hz..last / hz) if (!cleanWindows[w]) return false
            return true
        }
        val seconds = x.size / hz
        val radius = hz * 80 / 1000
        val flank = hz * 120 / 1000
        val candidates = ArrayList<Deflection>()
        // Counts are maintained only for an opted-in diagnostic. No extra signal
        // arrays, per-candidate messages or persisted diagnostics are needed.
        var filteredRuns = 0
        var widthPass = 0
        var flankPass = 0
        var rawPass = 0
        var bestRawRun = 0
        val rawRunSink: ((Int) -> Unit)? = if (diagnostic == null) null else { run ->
            bestRawRun = max(bestRawRun, run)
        }
        var i = 0
        while (i < x.size) {
            if (!cleanSpan(i, i) || abs(x[i]) < profile.thresholdAt(i)) { i++; continue }
            val polarity = if (x[i] > 0.0) 1.0 else -1.0
            var apex = i
            // Find the highest point of this same-sign above-threshold run.
            while (i < x.size && cleanSpan(i, i) && polarity * x[i] >= profile.thresholdAt(i)) {
                if (polarity * x[i] > polarity * x[apex]) apex = i
                i++
            }
            if (diagnostic != null) filteredRuns++
            if (!cleanSpan(apex - flank, apex + flank)) continue
            val prominence = polarity * x[apex]
            val half = prominence * .5
            var left = apex
            var right = apex
            while (left > 0 && polarity * x[left - 1] >= half) left--
            while (right + 1 < x.size && polarity * x[right + 1] >= half) right++
            val width = right - left + 1
            // Rises and returns on both sides, not a long plateau or one-sided
            // electrode step. Allow a broader deflection for the trace than BPM.
            if (width * 1000 !in 12 * hz..160 * hz ||
                left <= apex - flank || right >= apex + flank) continue
            val before = apex - left + 1
            val after = right - apex + 1
            if (max(before, after) > 4 * min(before, after) + 1) continue
            if (diagnostic != null) widthPass++
            val quiet = max(.04, .4 * prominence)
            if ((apex - flank until left).none { abs(x[it]) <= quiet } ||
                (right + 1..apex + flank).none { abs(x[it]) <= quiet }) continue
            if (diagnostic != null) flankPass++
            if (!EcgRawPeakEvidence.supports(measured, apex, polarity, prominence, hz, rawRunSink,
                    allowLocalRecovery = adaptive)) continue
            if (diagnostic != null) rawPass++

            // Center and normalize a disposable short comparison vector only.
            // Do not use this vector for waveform storage or amplitude rendering.
            val shape = DoubleArray(2 * radius + 1) { k -> polarity * x[apex - radius + k] }
            val mean = shape.average()
            var normSquared = 0.0
            for (k in shape.indices) {
                shape[k] -= mean
                normSquared += shape[k] * shape[k]
            }
            if (!normSquared.isFinite() || normSquared <= 0.0) continue
            val norm = sqrt(normSquared)
            for (k in shape.indices) shape[k] /= norm
            candidates.add(Deflection(apex, polarity, prominence, width, shape))
        }

        // Group neighboring components of one deflection (including opposite-
        // polarity Q/S-like components), not entire repeating trains of noise.
        val events = ArrayList<Deflection>()
        var clusterStart = -1
        for (candidate in candidates) {
            if (events.isNotEmpty() && (candidate.apex - clusterStart) * 1000 <= 120 * hz) {
                if (candidate.prominence > events.last().prominence) events[events.lastIndex] = candidate
            } else {
                events.add(candidate)
                clusterStart = candidate.apex
            }
        }
        if (diagnostic != null) {
            report(Metric.FILTERED_CANDIDATES, filteredRuns.toDouble())
            report(Metric.WIDTH_SUPPORTED, widthPass.toDouble())
            report(Metric.FLANK_SUPPORTED, flankPass.toDouble())
            report(Metric.RAW_SUPPORTED, rawPass.toDouble())
            if (flankPass > 0) report(Metric.RAW_REQUIRED_RUN, bestRawRun.toDouble(),
                max(2, hz * 8 / 1000).toDouble())
        }
        if (events.size < 10) {
            // A stage with fewer than ten surviving candidates necessarily
            // cannot supply ten qualified events. Report the decisive reason.
            if (diagnostic != null) {
                val (metric, count) = when {
                    filteredRuns < 10 -> Metric.FILTERED_CANDIDATES to filteredRuns
                    widthPass < 10 -> Metric.WIDTH_SUPPORTED to widthPass
                    flankPass < 10 -> Metric.FLANK_SUPPORTED to flankPass
                    rawPass < 10 -> Metric.RAW_SUPPORTED to rawPass
                    else -> Metric.EVENT_COUNT_MIN to events.size
                }
                report(metric, count.toDouble(), 10.0, false)
            }
            return null
        }
        if (events.size > 4 * seconds) {
            report(Metric.EVENT_COUNT_MAX, events.size.toDouble(), (4 * seconds).toDouble(), false)
            return null
        }
        // Do not convert a high-density sequence into apparent beats by selecting
        // every second/third peak. Isolated close events leave rate uncertain.
        var shortGapCount = events.zipWithNext().count { (a, b) -> (b.apex - a.apex) * 1000 < 250 * hz }
        val secondaryBarriers = if (adaptive && shortGapCount * 10 > events.size - 1)
            probableSecondaryWaves(events, x, measured, hz) else emptySet()
        if (secondaryBarriers.isNotEmpty()) {
            // This is evidence cleanup only; actual waveform bytes are unchanged.
            // Secondary excursions remain explicit ORIGINAL RR adjacency barriers.
            events.removeAll { it.apex in secondaryBarriers }
            report(Metric.SECONDARY_SUPPRESSED, secondaryBarriers.size.toDouble())
            if (events.size < 10) {
                report(Metric.EVENT_COUNT_MIN, events.size.toDouble(), 10.0, false)
                return null
            }
            shortGapCount = events.zipWithNext().count { (a, b) -> (b.apex - a.apex) * 1000 < 250 * hz }
        }
        val shortGapsOk = shortGapCount * 10 <= events.size - 1
        report(Metric.SHORT_GAP_RATIO, shortGapCount.toDouble() / (events.size - 1), .10, shortGapsOk)
        if (!shortGapsOk) return null

        // More than one recurring local shape can support an irregular trace.
        // Each accepted deflection must agree with at least three others; this
        // prevents a few unrelated sharp artifacts from supporting a recording.
        val agreeing = IntArray(events.size)
        for (a in events.indices) for (b in a + 1 until events.size) {
            val p = events[a].shape
            val q = events[b].shape
            var correlation = 0.0
            for (k in p.indices) correlation += p[k] * q[k]
            if (correlation >= .70) { agreeing[a]++; agreeing[b]++ }
        }
        val supported = events.indices.filter { agreeing[it] >= 3 }.map { events[it] }
        report(Metric.SHAPE_SUPPORTED_COUNT, supported.size.toDouble(), 10.0, supported.size >= 10)
        if (supported.size < 10) return null
        val enoughSupport = supported.size * 10 >= events.size * 7
        report(Metric.SHAPE_SUPPORTED_FRACTION, supported.size.toDouble() / events.size, .70, enoughSupport)
        if (!enoughSupport) return null
        val startGap = supported.first().apex
        report(Metric.COVERAGE_START_MS, startGap * 1000.0 / hz, 3000.0, startGap <= 3 * hz)
        if (startGap > 3 * hz) return null
        val endGap = x.lastIndex - supported.last().apex
        report(Metric.COVERAGE_END_MS, endGap * 1000.0 / hz, 3000.0, endGap <= 3 * hz)
        if (endGap > 3 * hz) return null
        val longGap = supported.zipWithNext().any { (a, b) -> b.apex - a.apex > 4 * hz }
        if (diagnostic != null) {
            val maxGap = supported.zipWithNext().maxOf { (a, b) -> b.apex - a.apex }
            report(Metric.MAX_GAP_MS, maxGap * 1000.0 / hz, 4000.0, !longGap)
        }
        if (longGap) return null

        // Waveform verdict remains exactly as above. The optional rate
        // estimator revisits original candidate adjacency, including rejected
        // distinct excursions, without modifying the accepted signal.
        val estimate = EcgBpmEstimator.estimate(x, hz, profile, cleanWindows,
            events.mapIndexed { index, event ->
                EcgBpmCandidate(event.apex, event.polarity, event.width, event.shape, agreeing[index] >= 3)
            }, secondaryBarriers)
        report(Metric.ACCEPTED, 1.0, 1.0, true)
        return Assessment(supported.size, estimate.bpm, estimate.summary)
    }

    /**
     * Conservative probable-secondary-wave evidence, not a clinical T-wave
     * label. Only repeated slower/broader excursions in a clear main-wave
     * context can be omitted from the short-gap evidence. Uniform rapid or
     * ambiguous trains are left intact. RR never bridges these omissions.
     */
    private fun probableSecondaryWaves(
        events: List<Deflection>, filtered: DoubleArray, measured: DoubleArray, hz: Int,
    ): Set<Int> {
        data class PairEvidence(val primary: Deflection, val secondary: Deflection, val gap: Int)
        fun correlation(a: Deflection, b: Deflection): Double {
            var c = 0.0
            for (i in a.shape.indices) c += a.shape[i] * b.shape[i]
            return c
        }
        fun sameShape(a: Deflection, b: Deflection): Boolean =
            a.polarity == b.polarity && correlation(a, b) >= .70
        fun recurringPrimary(p: Deflection): Boolean =
            events.count { it !== p && sameShape(p, it) } >= 3

        val possible = ArrayList<PairEvidence>()
        for (i in 0 until events.size - 2) {
            val a = events[i]
            val b = events[i + 1]
            val next = events[i + 2]
            val gap = b.apex - a.apex
            // Only the disputed <250ms gap is considered. A true rapid
            // cadence (especially two comparable shapes) stays ambiguous.
            if (gap * 1000 !in 200 * hz until 250 * hz ||
                a.width * 1000 > 130 * hz || b.width * 1000 < 40 * hz ||
                b.width * 2 < a.width * 3 ||
                // Normalized brief template correlation can stay high despite
                // a twofold difference in duration. Width is independent
                // morphology evidence, still requiring bilateral slew below.
                (correlation(a, b) >= .70 && b.width < 2 * a.width) ||
                !recurringPrimary(a) || !sameShape(a, next)) continue
            val following = next.apex - b.apex
            if (following * 1000 < 250 * hz || following * 2 < gap * 3) continue

            // Independent actual-sample corroboration and robust filtered
            // bilateral slope; a single derivative/noise spike is not enough.
            val af = EcgRawPeakEvidence.bilateralSlew(filtered, a.apex, a.polarity, hz) ?: continue
            val bf = EcgRawPeakEvidence.bilateralSlew(filtered, b.apex, b.polarity, hz) ?: continue
            val ar = EcgRawPeakEvidence.bilateralSlew(measured, a.apex, a.polarity, hz) ?: continue
            val br = EcgRawPeakEvidence.bilateralSlew(measured, b.apex, b.polarity, hz) ?: continue
            if (af <= 0.0 || ar <= 0.0 || bf >= .5 * af || br >= .5 * ar) continue
            possible.add(PairEvidence(a, b, gap))
        }
        val recurring = possible.filter { p ->
            possible.count { q ->
                abs(p.gap - q.gap) * 1000 <= 40 * hz &&
                    sameShape(p.primary, q.primary) && sameShape(p.secondary, q.secondary)
            } >= 3
        }
        val primaries = recurring.mapTo(HashSet()) { it.primary.apex }
        val secondaries = recurring.mapTo(HashSet()) { it.secondary.apex }
        // Conflicting roles are ambiguous, never silently collapsed.
        return recurring.filter { it.primary.apex !in secondaries && it.secondary.apex !in primaries }
            .mapTo(HashSet()) { it.secondary.apex }
    }
}