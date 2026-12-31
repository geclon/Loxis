package com.gw7.netbridge.health.measure

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Sample SDNN; successive differences never span a rejected or missing interval. */
internal data class IntervalSummary(
    val sdnnMs: Double,
    val rmssdMs: Double,
    val meanBpm: Double? = null, // derived from the exact same accepted beat intervals
)
internal data class IntervalDiagnosis(val kept: Int, val outliers: Int, val pairs: Int, val goodSumMs: Int)
internal object Intervals {
    private fun filterIntervals(intervals: List<Int?>): Pair<List<Int?>, Int> {
        val plausible = intervals.filterNotNull().filter { it in 300..2000 }.sorted()
        if (plausible.isEmpty()) return List(intervals.size) { null } to 0
        val center = plausible[plausible.size / 2]
        var outliers = 0
        val kept = intervals.map { raw ->
            when {
                raw == null || raw !in 300..2000 -> null
                abs(raw - center) <= center * .25 -> raw
                else -> { outliers++; null }
            }
        }
        return kept to outliers
    }

    fun diagnose(intervals: List<Int?>): IntervalDiagnosis {
        if (intervals.isEmpty()) return IntervalDiagnosis(0, 0, 0, 0)
        val (kept, outliers) = filterIntervals(intervals)
        val good = kept.filterNotNull()
        val pairs = kept.zipWithNext().count { (a, b) -> a != null && b != null }
        return IntervalDiagnosis(good.size, outliers, pairs, good.sum())
    }

    private fun evaluate(
        intervals: List<Int?>,
        minSumMs: Int,
        minCleanRatio: Double = 0.6,
        minPairs: Int = 12,
    ): Pair<Int, IntervalSummary>? {
        val (kept, _) = filterIntervals(intervals)
        val good = kept.filterNotNull()
        if (good.size < 24 || good.size < intervals.size * minCleanRatio || good.sum() < minSumMs) return null
        val mean = good.average()
        val pairs = kept.zipWithNext().mapNotNull { (a, b) -> if (a == null || b == null) null else (a - b).toDouble().pow(2) }
        if (pairs.size < minPairs) return null
        val summary = IntervalSummary(
            sqrt(good.sumOf { (it - mean).pow(2) } / (good.size - 1)),
            sqrt(pairs.average()),
            (60_000.0 / mean).takeIf { it.isFinite() && it in 30.0..200.0 },
        )
        return (good.size * 1024 + pairs.size) to summary
    }

    fun analyze(intervals: List<Int?>): IntervalSummary? {
        if (intervals.size !in 3..512) return null
        evaluate(intervals, 30_000)?.let { return it.second }
        // Real Watch7 optical captures often have 5-20 s noisy bursts at start/end while
        // still holding a clean >=20 s sub-window with >=24 beats and >=12 consecutive pairs.
        val n = intervals.size
        val nonNullPrefix = IntArray(n + 1)
        for (k in 0 until n) nonNullPrefix[k + 1] = nonNullPrefix[k] + if (intervals[k] != null) 1 else 0
        var bestScore = -1
        var best: IntervalSummary? = null
        for (i in 0 until n) {
            if (intervals[i] == null) continue
            if (nonNullPrefix[n] - nonNullPrefix[i] < 24) break
            for (j in n - 1 downTo i + 23) {
                if (intervals[j] == null) continue
                val subLen = j - i + 1
                val rawGood = nonNullPrefix[j + 1] - nonNullPrefix[i]
                if (rawGood < 24 || rawGood < subLen * .6) continue
                if (rawGood * 1024 + subLen <= bestScore) continue
                val candidate = evaluate(intervals.subList(i, j + 1), 20_000) ?: continue
                if (candidate.first > bestScore) {
                    bestScore = candidate.first
                    best = candidate.second
                }
            }
        }
        if (best != null) return best
        // Segmented Watch7 optical fallback: when 1-2 brief mid-session dips split a 60s capture
        // into <24-beat clean segments, allow full active-span analysis with >=24 clean beats,
        // >=45% clean ratio, >=20s clean IBI duration, and >=16 honest adjacent pairs.
        val firstGood = intervals.indexOfFirst { it != null }
        val lastGood = intervals.indexOfLast { it != null }
        if (firstGood < 0 || lastGood <= firstGood) return null
        return evaluate(intervals.subList(firstGood, lastGood + 1), 20_000, minCleanRatio = 0.45, minPairs = 16)?.second
    }
}

/** Configuration for the single-lead ECG SOS biquad DSP pipeline. */
internal data class EcgFilterConfig(
    val notchHz: Int = 50,
    val notchQ: Double = 30.0,
    val highPassHz: Double = 0.5,
    val lowPassHz: Double = 35.0,
    val trimStartMs: Int = 2_000,
    val trimEndMs: Int = 0,
    val alsoNotchOtherMains: Boolean = false,
)

/** Normalized Direct Form II Transposed second-order section (a0 = 1). */
internal data class Biquad(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
) {
    fun processSample(x: Double, state: DoubleArray): Double {
        val y = b0 * x + state[0]
        state[0] = b1 * x - a1 * y + state[1]
        state[1] = b2 * x - a2 * y
        return y
    }

    /** Steady-state DC gain (0 for high-pass, 1 for low-pass / notch). */
    fun dcGain(): Double {
        val denom = 1.0 + a1 + a2
        return if (abs(denom) < 1e-12) 0.0 else (b0 + b1 + b2) / denom
    }

    /** Direct Form II Transposed steady-state initial conditions matching scipy.signal.lfilter_zi. */
    fun steadyStateZi(): Pair<Double, Double> {
        val g = dcGain()
        return (g - b0) to (b2 - a2 * g)
    }
}

/** Causal single-pass biquad cascade intended only for low-latency live preview.
 * Offline exported strips always use EcgTrace's zero-phase sosFiltFilt pipeline. */
internal class EcgLiveFilter(
    sampleRateHz: Double = EcgTrace.RATE.toDouble(),
    config: EcgFilterConfig = EcgFilterConfig(),
) {
    private val sections = EcgTrace.buildSos(sampleRateHz, config)
    private val states = Array(sections.size) { DoubleArray(2) }
    private var initialized = false

    fun reset() {
        for (s in states) {
            s[0] = 0.0
            s[1] = 0.0
        }
        initialized = false
    }

    fun process(mv: Double): Double {
        if (!mv.isFinite()) return 0.0
        if (!initialized) {
            var dc = mv
            for (k in sections.indices) {
                val section = sections[k]
                val (z0, z1) = section.steadyStateZi()
                states[k][0] = z0 * dc
                states[k][1] = z1 * dc
                dc *= section.dcGain()
            }
            initialized = true
        }
        var y = mv
        for (k in sections.indices) {
            y = sections[k].processSample(y, states[k])
        }
        return y
    }
}

/** Optional, metadata-only first failure. Null fields mean the metric was unavailable. */
internal typealias EcgQualityDiagnostic = (gate: String, value: Double?, threshold: Double?) -> Unit

/** Algorithmic signal evidence only; not a medical interpretation or motion measurement. */
internal enum class EcgSignalQuality { GOOD, FAIR, POOR }

internal fun classifyEcgSignalQuality(badSqiPct: Double, bpmReliable: Boolean): EcgSignalQuality = when {
    !bpmReliable || !badSqiPct.isFinite() || badSqiPct !in 0.0..100.0 || badSqiPct > 25.0 ->
        EcgSignalQuality.POOR
    badSqiPct < 10.0 -> EcgSignalQuality.GOOD
    else -> EcgSignalQuality.FAIR
}

/** The detector fraction is derived from actual sample counts, never artifact cause. */
internal fun ecgBadSqiPct(cleanFraction: Double, totalSamples: Int): Double? {
    if (!cleanFraction.isFinite() || cleanFraction !in 0.0..1.0 || totalSamples <= 0) return null
    // Recover actual integral mask count from its ratio. Avoid floating
    // 9.9999999998 at the exactly-10%-bad classification boundary.
    val cleanSamples = (cleanFraction * totalSamples).roundToInt().coerceIn(0, totalSamples)
    return 100.0 * (totalSamples - cleanSamples) / totalSamples
}

private fun EcgQualityDiagnostic?.rejectGate(
    gate: String, value: Double? = null, threshold: Double? = null,
): Nothing? {
    // A diagnostic observer must never change the measurement verdict.
    if (this != null) runCatching { invoke(gate, value?.takeIf { it.isFinite() }, threshold?.takeIf { it.isFinite() }) }
    return null
}

/** Wellness waveform processing for an authorized, calibrated ECG source.
 * Input in mV at 250 or 500 Hz. Zero-phase 250 Hz SOS cascade:
 * 2nd-order Butterworth HP (0.5 Hz) -> Q=30 notch (50/60 Hz) -> 4th-order Butterworth LP (35 Hz).
 * No diagnosis, clinical rhythm labels or gap filling. */
internal object EcgTrace {
    const val RATE = 250
    private const val SETTLE_MS = 2_000
    private const val SQI_WINDOW_SAMPLES = RATE // 1.0 s non-overlapping windows
    private const val MAX_INPUT_MV = 30.0
    private const val GLITCH_ABS_MV = 5.0
    private const val GLITCH_JUMP_MV = 4.0
    private const val GLITCH_JUMP_FLOOR_MV = 3.5
    private const val SQI_MAX_ABS_MV = 3.0
    private const val SQI_MAX_SLEW_MV_PER_SEC = 300.0
    private const val SQI_MAX_ABS_MEAN_MV = 0.35
    private const val SQI_ABS_RMS_MV = 0.35
    private const val SQI_REL_RMS_FACTOR = 2.5
    private const val SQI_ABS_MEAN_DIFF_MV = 0.08
    private const val SQI_REL_MEAN_DIFF_FACTOR = 3.0

    data class Point(val timeMs: Long, val mv: Double, val contact: Boolean)
    data class Result(
        val littleEndianMicrovolts: ByteArray,
        val peakCount: Int,
        val startMs: Long,
        val durationSec: Int = littleEndianMicrovolts.size / (RATE * 2),
        val bpm: Double? = null,
        val cleanWindowFraction: Double = 1.0,
        val noisyWindows: Int = 0,
        val sampleRateHz: Int = RATE,
        internal val bpmSummary: EcgBpmSummary? = null,
        // Paired metadata only for new, genuinely processed native traces.
        // Historical / legacy/manual Result values keep the existing defaults.
        internal val signalQuality: EcgSignalQuality? = null,
        internal val badSqiPct: Double? = null,
    )

    /** Display-grade, not diagnostic. Accept measured samples on an already verified 500 Hz grid only. */
    fun processFull(points: List<Point>, inputHz: Int = 500, diagnostic: EcgQualityDiagnostic? = null): Result? =
        processQualifiedWindow(points, inputHz, 30, diagnostic)?.let { classifyNativeResult(it, diagnostic) }

    // The legacy 25 s format discards its real 2 s filter settle interval. Qualify all
    // candidate points using the full-rate signal gates before passing the final 27 s
    // to that path. Test both ends when they overlap; no selecting a clean slice out
    // of a failed capture. The private 27 s intermediate is never returned or exported.
    fun processQualifiedFallback(points: List<Point>, inputHz: Int, diagnostic: EcgQualityDiagnostic? = null): Result? {
        val window = 27 * 500
        if (inputHz != 500) return diagnostic.rejectGate("fallback.inputHz", inputHz.toDouble(), 500.0)
        if (points.size < window) return diagnostic.rejectGate("fallback.sampleCountMin", points.size.toDouble(), window.toDouble())
        if (points.size >= 30 * 500) return diagnostic.rejectGate("fallback.sampleCountMaxExclusive", points.size.toDouble(), 15_000.0)
        // Catch a three-second flat interval even if it spans two of the DSP's fixed
        // quality bins. Monotonic queues compute every raw window's range in O(n).
        val lo = java.util.ArrayDeque<Int>()
        val hi = java.util.ArrayDeque<Int>()
        val flatWindow = 3 * inputHz
        for (i in points.indices) {
            while (lo.isNotEmpty() && lo.first <= i - flatWindow) lo.removeFirst()
            while (hi.isNotEmpty() && hi.first <= i - flatWindow) hi.removeFirst()
            while (lo.isNotEmpty() && points[lo.last].mv >= points[i].mv) lo.removeLast()
            while (hi.isNotEmpty() && points[hi.last].mv <= points[i].mv) hi.removeLast()
            lo.addLast(i)
            hi.addLast(i)
            if (i >= flatWindow - 1) {
                val range = points[hi.first].mv - points[lo.first].mv
                if (range < .02) return diagnostic.rejectGate("fallback.flatRangeMv", range, .02)
            }
        }
        val last = points.subList(points.size - window, points.size)
        if (points.size != window && processQualifiedWindow(points.subList(0, window), inputHz, 27, diagnostic) == null) return null
        if (processQualifiedWindow(last, inputHz, 27, diagnostic) == null) return null
        return processLegacy(last, inputHz, 25,
            EcgFilterConfig(trimStartMs = SETTLE_MS, trimEndMs = 0), diagnostic, qualifiedFallback = true)
    }


    /**
     * A short, normally completed capture may retain a genuine contiguous
     * 25-second window at its original 500Hz grid. No resampling, padding,
     * joining contact windows or recovery of a failed full 30s capture.
     */
    fun processNative25(points: List<Point>, inputHz: Int = 500, diagnostic: EcgQualityDiagnostic? = null): Result? {
        val required = 25 * 500
        if (inputHz != 500) return diagnostic.rejectGate("native25.inputHz", inputHz.toDouble(), 500.0)
        if (points.size < required)
            return diagnostic.rejectGate("native25.sampleCountMin", points.size.toDouble(), required.toDouble())
        if (points.size >= 30 * 500)
            return diagnostic.rejectGate("native25.sampleCountMaxExclusive", points.size.toDouble(), 15_000.0)
        val origin = points.first().timeMs
        if (origin < 0 || origin > Long.MAX_VALUE - points.size * 2L)
            return diagnostic.rejectGate("native25.timeDomain")

        // All actual source points must be intact, even ones not retained.
        // Window choice cannot hide a lost contact, gap or hard raw artifact.
        for ((i, p) in points.withIndex()) {
            if (!p.contact) return diagnostic.rejectGate("native25.contact", 0.0, 1.0)
            if (!p.mv.isFinite() || p.mv == -9999.0) return diagnostic.rejectGate("native25.nonFinite")
            if (p.timeMs != origin + i * 2L) return diagnostic.rejectGate("native25.timeGrid", threshold = 0.0)
            if (i > 0) {
                val jump = abs(p.mv - points[i - 1].mv)
                if (jump > 5.0) return diagnostic.rejectGate("native25.jumpMv", jump, 5.0)
            }
        }

        // Retain the existing short-capture sliding raw flat-window guard.
        val lo = java.util.ArrayDeque<Int>()
        val hi = java.util.ArrayDeque<Int>()
        val flatWindow = 3 * inputHz
        for (i in points.indices) {
            while (lo.isNotEmpty() && lo.first <= i - flatWindow) lo.removeFirst()
            while (hi.isNotEmpty() && hi.first <= i - flatWindow) hi.removeFirst()
            while (lo.isNotEmpty() && points[lo.last].mv >= points[i].mv) lo.removeLast()
            while (hi.isNotEmpty() && points[hi.last].mv <= points[i].mv) hi.removeLast()
            lo.addLast(i)
            hi.addLast(i)
            if (i >= flatWindow - 1) {
                val range = points[hi.first].mv - points[lo.first].mv
                if (range < .02) return diagnostic.rejectGate("native25.flatRangeMv", range, .02)
            }
        }

        // Whole-buffer qualification still rejects actual abrupt raw faults
        // and the existing centered representability bound. In contrast, a
        // slowly displaced baseline at a discarded start/end is not proof
        // that any retained 25s ECG is clipped. The drift-quality and local
        // excursion checks below apply to each real candidate window.
        val raw = DoubleArray(points.size) { points[it].mv }
        val dc = median(raw)
        val centered = DoubleArray(raw.size) { i -> raw[i] - dc }
        centered.firstOrNull { !it.isFinite() || abs(it) > MAX_INPUT_MV }?.let {
            return diagnostic.rejectGate("native25.centeredAbsMv", abs(it), MAX_INPUT_MV)
        }
        val wholeHadExcursion = centered.any { abs(it) > GLITCH_ABS_MV }
        if (wholeHadExcursion) {
            // Preserve the original drift-exception abrupt adjacent guard,
            // without testing the slow baseline slope of a discarded edge.
            for (i in 1 until centered.size) {
                val jump = abs(centered[i] - centered[i - 1])
                if (jump > GLITCH_JUMP_MV)
                    return diagnostic.rejectGate("native25.driftAdjacentJumpMv", jump, GLITCH_JUMP_MV)
            }
        }
        for (i in 1 until centered.lastIndex) {
            val v = centered[i]
            if (abs(v) <= GLITCH_JUMP_FLOOR_MV) continue
            val left = abs(v - centered[i - 1])
            val right = abs(v - centered[i + 1])
            if (left > GLITCH_JUMP_MV && right > GLITCH_JUMP_MV)
                return diagnostic.rejectGate("native25.clippingJumpMinMv", min(left, right), GLITCH_JUMP_MV)
        }

        val slack = points.size - required
        // Prefer 1.5–2s leading and >=0.5s trailing margin when feasible;
        // otherwise reserve as much of the 0.5s trailing margin as possible.
        // Evaluate at most twelve starts (0.5s grid, exact boundaries and
        // preferred margin), never a full search of thousands of shifts.
        val preferred = min(2 * inputHz, max(0, slack - inputHz / 2))
        val starts = sortedSetOf(0, slack, preferred, max(0, slack - inputHz / 2))
        for (offset in 0..slack step inputHz / 2) starts.add(offset)
        val ordered = starts.sortedWith(compareBy<Int> { abs(it - preferred) }.thenBy { it })

        var best: Result? = null
        var bestQuality: NativeQuality? = null
        var bestOffset = -1
        data class Failure(val gate: String, val value: Double?, val threshold: Double?)
        var firstFailure: Failure? = null
        val observeFailure: EcgQualityDiagnostic? = if (diagnostic == null) null else { gate, value, threshold ->
            if (firstFailure == null) firstFailure = Failure(gate, value, threshold)
        }

        fun better(quality: NativeQuality, offset: Int): Boolean {
            val prior = bestQuality ?: return true
            val worst = quality.worstDiscardedRatio.compareTo(prior.worstDiscardedRatio)
            if (worst != 0) return worst < 0
            val aggregate = quality.aggregateDiscardedRatio.compareTo(prior.aggregateDiscardedRatio)
            if (aggregate != 0) return aggregate < 0
            val preference = abs(offset - preferred).compareTo(abs(bestOffset - preferred))
            return if (preference != 0) preference < 0 else offset < bestOffset
        }

        for (offset in ordered) {
            val actualWindow = points.subList(offset, offset + required)
            if (!qualifiesNative25Artifacts(actualWindow, inputHz, wholeHadExcursion, observeFailure)) continue
            val prepared = prepareNativeWindow(actualWindow, inputHz, 25, observeFailure) ?: continue
            // Native SQI's discarded/kept energy is a display-quality
            // criterion already in use. Never rank on peak count, BPM or
            // rhythm regularity. Skip costly evidence only for candidates
            // which cannot beat the best previously accepted one.
            if (!better(prepared.quality, offset)) continue
            val candidate = finishNativeWindow(prepared, inputHz, observeFailure) ?: continue
            best = candidate
            bestQuality = prepared.quality
            bestOffset = offset
        }
        if (best == null) {
            val failure = firstFailure
            return if (failure == null) diagnostic.rejectGate("native25.noQualifiedWindow")
                else diagnostic.rejectGate(failure.gate, failure.value, failure.threshold)
        }
        // Classify AFTER the original candidate selection. In particular a
        // POOR best window is not replaced by another window with apparent BPM.
        return classifyNativeResult(best, diagnostic)
    }

    /**
     * Exact prior short-window raw classifier, applied to the actual retained
     * interval rather than to an unrelated discarded edge. Nothing here
     * modifies the sequence fed into the existing native median + FIR DSP.
     */
    private fun qualifiesNative25Artifacts(
        points: List<Point>, inputHz: Int, wholeHadExcursion: Boolean,
        diagnostic: EcgQualityDiagnostic?,
    ): Boolean {
        val raw = DoubleArray(points.size) { points[it].mv }
        val dc = median(raw)
        val centered = DoubleArray(raw.size) { i -> raw[i] - dc }
        centered.firstOrNull { !it.isFinite() || abs(it) > MAX_INPUT_MV }?.let {
            diagnostic.rejectGate("native25.centeredAbsMv", abs(it), MAX_INPUT_MV)
            return false
        }
        val windowHadExcursion = centered.any { abs(it) > GLITCH_ABS_MV }
        // Re-centering a shorter window must not make an actual large local
        // impulse disappear inside global +/-5mV. If the whole input needed
        // local excursion evidence, keep that guard for EVERY candidate.
        // Only an actual window-global excursion needs the prior slow-trend
        // qualification; no exemption is required otherwise.
        val drift = if (wholeHadExcursion || windowHadExcursion)
            qualifiedDrift(points, inputHz, dc, centered, diagnostic, stage = "native25",
                requireSmoothDisplacement = windowHadExcursion) ?: return false
        else null
        return !containsGlitches(centered, diagnostic, drift, stage = "native25")
    }

    private data class NativeQuality(val worstDiscardedRatio: Double, val aggregateDiscardedRatio: Double)
    private data class NativePrepared(
        val originalMs: Long,
        val seconds: Int,
        val stage: String,
        val filtered: DoubleArray,
        val measuredResidual: DoubleArray,
        val bytes: ByteArray,
        val quality: NativeQuality,
    )

    private fun processQualifiedWindow(
        points: List<Point>, inputHz: Int, seconds: Int, diagnostic: EcgQualityDiagnostic?,
    ): Result? {
        val prepared = prepareNativeWindow(points, inputHz, seconds, diagnostic) ?: return null
        return finishNativeWindow(prepared, inputHz, diagnostic)
    }

    private fun prepareNativeWindow(
        points: List<Point>, inputHz: Int, seconds: Int, diagnostic: EcgQualityDiagnostic?,
    ): NativePrepared? {
        val stage = when (seconds) {
            30 -> "native30"
            25 -> "native25"
            else -> "native27"
        }
        if (inputHz != 500) return diagnostic.rejectGate("$stage.inputHz", inputHz.toDouble(), 500.0)
        if (points.size != seconds * inputHz)
            return diagnostic.rejectGate("$stage.sampleCount", points.size.toDouble(), (seconds * inputHz).toDouble())
        val origin = points.first().timeMs
        if (origin < 0 || origin > Long.MAX_VALUE - seconds * 1_000L) return diagnostic.rejectGate("$stage.timeDomain")
        for ((i, p) in points.withIndex()) {
            if (!p.contact) return diagnostic.rejectGate("$stage.contact", 0.0, 1.0)
            if (!p.mv.isFinite()) return diagnostic.rejectGate("$stage.nonFinite")
            val expected = origin + i * 2L
            if (p.timeMs != expected) return diagnostic.rejectGate("$stage.timeGrid", threshold = 0.0)
            // Do not let an extreme impulse become a plausible-looking filtered deflection.
            if (i > 0) {
                val jump = abs(p.mv - points[i - 1].mv)
                if (jump > 5.0) return diagnostic.rejectGate("$stage.jumpMv", jump, 5.0)
            }
        }

        // Estimate slow offset from half-second medians. Only the baseline is interpolated,
        // never the measured voltages. Narrow deflections have little effect on these medians.
        val block = inputHz / 2
        val medians = DoubleArray(points.size / block) { k ->
            val segment = DoubleArray(block) { points[k * block + it].mv }.also { it.sort() }
            (segment[block / 2 - 1] + segment[block / 2]) * .5
        }
        val residual = DoubleArray(points.size) { i ->
            val position = ((i - (block - 1) * .5) / block).coerceIn(0.0, medians.lastIndex.toDouble())
            val k = position.toInt()
            val offset = medians[k] + (position - k) * (medians[min(k + 1, medians.lastIndex)] - medians[k])
            points[i].mv - offset
        }
        residual.firstOrNull { !it.isFinite() || abs(it) > 32.767 }?.let {
            return diagnostic.rejectGate("$stage.centeredAbsMv", abs(it), 32.767)
        }

        // Symmetric, unity-DC-gain 35 Hz low-pass at native rate. Reflect at recording edges:
        // no phase shift, warm-up trimming, padding in the output, polarity flip or auto-gain.
        val taps = fullFir
        val radius = taps.size / 2
        val filtered = DoubleArray(points.size) { i ->
            var sum = 0.0
            for (j in taps.indices) {
                val index = i + j - radius
                val k = when {
                    index < 0 -> -index
                    index > residual.lastIndex -> 2 * residual.lastIndex - index
                    else -> index
                }
                sum += taps[j] * residual[k]
            }
            sum
        }
        val bytes = ByteBuffer.allocate(filtered.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in filtered) {
            val uv = v * 1000.0
            if (!uv.isFinite() || uv !in Short.MIN_VALUE.toDouble()..Short.MAX_VALUE.toDouble())
                return diagnostic.rejectGate("$stage.encodedAbsUv", abs(uv),
                    if (uv < 0) -Short.MIN_VALUE.toDouble() else Short.MAX_VALUE.toDouble())
            bytes.putShort(uv.roundToInt().toShort())
        }
        // Fail closed on flat sections and on sections dominated by discarded interference.
        // These display-quality gates are not rhythm or patient classifications.
        val window = 3 * inputHz
        // Native25 has a one-second tail. Validate it using a full actual
        // 3s window anchored at 22–25s; no padded samples or new threshold.
        val qualityStarts = (0..filtered.size - window step window).toMutableList()
        val finalStart = filtered.size - window
        if (qualityStarts.last() != finalStart) qualityStarts.add(finalStart)
        var worstDiscardedRatio = 0.0
        for (a in qualityStarts) {
            val sorted = filtered.copyOfRange(a, a + window).also { it.sort() }
            val range = sorted[window - 1 - window / 100] - sorted[window / 100]
            if (range < .02) return diagnostic.rejectGate("$stage.flatP98Mv", range, .02)
            var kept = 0.0
            var discarded = 0.0
            for (i in a until a + window) {
                kept += filtered[i] * filtered[i]
                val diff = residual[i] - filtered[i]
                discarded += diff * diff
            }
            if (discarded > 4 * kept)
                return diagnostic.rejectGate("$stage.discardedEnergyRatio", if (kept > 0) discarded / kept else null, 4.0)
            if (seconds == 25 && kept > 0) worstDiscardedRatio = max(worstDiscardedRatio, discarded / kept)
        }
        var totalKept = 0.0
        var totalDiscarded = 0.0
        // Aggregate actual coverage exactly once, not the overlapping tail.
        if (seconds == 25) for (i in filtered.indices) {
            totalKept += filtered[i] * filtered[i]
            val diff = residual[i] - filtered[i]
            totalDiscarded += diff * diff
        }
        val aggregate = if (totalKept > 0) totalDiscarded / totalKept else 0.0
        return NativePrepared(origin, seconds, stage, filtered, residual, bytes.array(),
            NativeQuality(worstDiscardedRatio, aggregate))
    }

    private fun finishNativeWindow(
        prepared: NativePrepared, inputHz: Int, diagnostic: EcgQualityDiagnostic?,
    ): Result? {
        // Preserve the calibrated waveform only when measured deflections support
        // an interpretable wellness trace. Rate evidence is deliberately separate.
        var cleanFraction = 1.0
        val fractionSink: ((Double) -> Unit)? = if (prepared.seconds == 27) null else ({ fraction: Double -> cleanFraction = fraction })
        val evidence = assessEvidence(prepared.filtered, inputHz, null, prepared.measuredResidual,
            prepared.stage, diagnostic, fractionSink) ?: return null
        return Result(prepared.bytes, evidence.deflectionCount, prepared.originalMs,
            durationSec = prepared.seconds, sampleRateHz = inputHz, bpm = evidence.bpm,
            cleanWindowFraction = cleanFraction,
            bpmSummary = evidence.bpmSummary.takeIf { prepared.seconds != 27 })
    }

    private fun assessEvidence(
        filtered: DoubleArray, hz: Int, cleanWindows: BooleanArray?, measured: DoubleArray,
        stage: String, diagnostic: EcgQualityDiagnostic?,
        onQualifiedFraction: ((Double) -> Unit)? = null,
    ): EcgPulseEvidence.Assessment? {
        if (diagnostic == null && onQualifiedFraction == null)
            return EcgPulseEvidence.assess(filtered, hz, cleanWindows, measured)
        var firstFailure: EcgPulseEvidence.Diagnostic? = null
        // Fixed native evidence follows the already-passed full 3s guards
        // and all-true detector profile. Adaptive evidence reports its actual
        // combined qualified-sample mask. No new SQI mask or thresholds.
        var cleanFraction = cleanWindows?.let { mask -> mask.count { it }.toDouble() / mask.size } ?: 1.0
        val result = EcgPulseEvidence.assess(filtered, hz, cleanWindows, measured, diagnostic = { event ->
            if (firstFailure == null && event.passed == false) firstFailure = event
            if (event.metric == EcgPulseEvidence.Metric.ADAPTIVE_WINDOW_FRACTION && event.passed == true)
                cleanFraction = event.value
        })
        if (result == null) {
            val failure = firstFailure
            diagnostic.rejectGate("$stage.evidence.${failure?.metric?.name ?: "unknown"}", failure?.value, failure?.threshold)
        } else onQualifiedFraction?.invoke(cleanFraction)
        return result
    }

    /** Final native admission metadata; does not participate in DSP/ranking. */
    private fun classifyNativeResult(result: Result, diagnostic: EcgQualityDiagnostic?): Result {
        val badPct = ecgBadSqiPct(result.cleanWindowFraction, result.littleEndianMicrovolts.size / 2)
        val evidence = result.bpmSummary
        // "available" in the existing estimator means enough real adjacent
        // RR intervals, clean coverage >=70%, dominant shape and in-range
        // measured estimate. Never infer reliable BPM from waveform amplitude.
        val reliable = result.bpm?.let { it.isFinite() && it in 30.0..200.0 } == true &&
            evidence != null && evidence.bpmStatus == "available" && evidence.bpmRejectReason == "none" &&
            evidence.validRrCount >= 10 && evidence.adjacentPairs >= evidence.validRrCount &&
            evidence.medianRrMs?.let { it.isFinite() && it in 250.0..2000.0 } == true
        val grade = classifyEcgSignalQuality(badPct ?: Double.NaN, reliable)
        if (grade == EcgSignalQuality.POOR) {
            val stage = if (result.durationSec == 25) "native25" else "native30"
            if (badPct == null || badPct > 25.0)
                diagnostic.rejectGate("$stage.badSqiPct", badPct, 25.0)
            else diagnostic.rejectGate("$stage.bpmRequired", 0.0, 1.0)
        }
        // The collector rejects POOR before storage. Do not expose a rate
        // from such a result; retain only existing aggregate evidence for
        // diagnostics. Historical and legacy processing never calls this.
        return result.copy(
            bpm = result.bpm.takeUnless { grade == EcgSignalQuality.POOR },
            signalQuality = grade,
            badSqiPct = badPct,
        )
    }

    private val fullFir: DoubleArray by lazy {
        val radius = 52
        val fc = 35.0 / 500.0
        val taps = DoubleArray(2 * radius + 1) { j ->
            val k = j - radius
            val sinc = if (k == 0) 2 * fc else sin(2 * PI * fc * k) / (PI * k)
            sinc * (.42 + .5 * cos(PI * k / radius) + .08 * cos(2 * PI * k / radius))
        }
        val gain = taps.sum()
        DoubleArray(taps.size) { taps[it] / gain }
    }

    internal data class SqiReport(
        val cleanWindows: BooleanArray,
        val noisyWindows: Int,
        val cleanFraction: Double,
    )

    internal fun buildSos(sampleRateHz: Double, config: EcgFilterConfig): List<Biquad> {
        require(sampleRateHz > 2.0 * config.lowPassHz && config.highPassHz > 0.0)
        require(config.notchHz in setOf(50, 60) && config.notchQ > 0.0)
        val sections = mutableListOf<Biquad>()
        // 2nd-order Butterworth high-pass (Q = 1/sqrt(2))
        sections += butterworthHighPass(config.highPassHz, sampleRateHz)
        // Configurable powerline notch (Q = 30 default)
        sections += notchBiquad(config.notchHz.toDouble(), config.notchQ, sampleRateHz)
        if (config.alsoNotchOtherMains) {
            val other = if (config.notchHz == 50) 60.0 else 50.0
            sections += notchBiquad(other, config.notchQ, sampleRateHz)
        }
        // 4th-order Butterworth low-pass = 2 cascaded 2nd-order sections
        val q1 = 1.0 / (2.0 * cos(PI / 8.0))
        val q2 = 1.0 / (2.0 * cos(3.0 * PI / 8.0))
        sections += butterworthLowPass(config.lowPassHz, q1, sampleRateHz)
        sections += butterworthLowPass(config.lowPassHz, q2, sampleRateHz)
        return sections
    }

    private fun butterworthHighPass(fc: Double, fs: Double): Biquad {
        val k = tan(PI * fc / fs)
        val q = 1.0 / sqrt(2.0)
        val norm = 1.0 + k / q + k * k
        return Biquad(
            b0 = 1.0 / norm,
            b1 = -2.0 / norm,
            b2 = 1.0 / norm,
            a1 = 2.0 * (k * k - 1.0) / norm,
            a2 = (1.0 - k / q + k * k) / norm,
        )
    }

    private fun butterworthLowPass(fc: Double, q: Double, fs: Double): Biquad {
        val k = tan(PI * fc / fs)
        val k2 = k * k
        val norm = 1.0 + k / q + k2
        return Biquad(
            b0 = k2 / norm,
            b1 = 2.0 * k2 / norm,
            b2 = k2 / norm,
            a1 = 2.0 * (k2 - 1.0) / norm,
            a2 = (1.0 - k / q + k2) / norm,
        )
    }

    private fun notchBiquad(fc: Double, q: Double, fs: Double): Biquad {
        val w0 = 2.0 * PI * fc / fs
        val cosW = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val norm = 1.0 + alpha
        return Biquad(
            b0 = 1.0 / norm,
            b1 = (-2.0 * cosW) / norm,
            b2 = 1.0 / norm,
            a1 = (-2.0 * cosW) / norm,
            a2 = (1.0 - alpha) / norm,
        )
    }

    /** Zero-phase forward-backward SOS cascade with odd reflection padding and steady-state zi. */
    internal fun sosFiltFilt(sos: List<Biquad>, input: DoubleArray, sampleRateHz: Int = RATE): DoubleArray {
        val n = input.size
        if (n == 0) return DoubleArray(0)
        if (n == 1 || sos.isEmpty()) return input.copyOf()
        val padLen = min(n - 1, max(3 * (2 * sos.size + 1), 2 * sampleRateHz))
        val buf = DoubleArray(n + 2 * padLen)
        val first = input[0]
        val last = input[n - 1]
        for (i in 0 until padLen) {
            buf[i] = 2.0 * first - input[padLen - i]
        }
        input.copyInto(buf, destinationOffset = padLen)
        for (i in 0 until padLen) {
            buf[padLen + n + i] = 2.0 * last - input[n - 2 - i]
        }
        for (section in sos) applySection(section, buf)
        buf.reverse()
        for (section in sos) applySection(section, buf)
        buf.reverse()
        return buf.copyOfRange(padLen, padLen + n)
    }

    private fun applySection(section: Biquad, buf: DoubleArray) {
        val (z0, z1) = section.steadyStateZi()
        val start = buf[0]
        val state = doubleArrayOf(z0 * start, z1 * start)
        for (i in buf.indices) {
            buf[i] = section.processSample(buf[i], state)
        }
    }

    /**
     * Local baseline evidence used only for the already-native-qualified
     * fallback. These medians describe slow displacement; they are not
     * subtracted from the SOS input or used to replace any sample.
     */
    private data class QualifiedDrift(
        val anchorStep: Int,
        val anchors: IntArray,
        val medians: DoubleArray,
    ) {
        fun rejects(sourceIndex: Int, value: Double, diagnostic: EcgQualityDiagnostic?,
                    stage: String): Boolean {
            val left = (sourceIndex / anchorStep).coerceAtMost(medians.lastIndex)
            val right = min(left + 1, medians.lastIndex)
            val direction = if (value > 0) 1.0 else -1.0
            // Both overlapping half-second medians must support a substantial
            // same-direction displacement, not just one high sample.
            val support = min(direction * medians[left], direction * medians[right])
            if (abs(value) > GLITCH_ABS_MV && support < GLITCH_JUMP_FLOOR_MV) {
                diagnostic.rejectGate("$stage.driftBaselineSupportMv", support, GLITCH_JUMP_FLOOR_MV)
                return true
            }
            val local = if (left == right) medians[left] else {
                val fraction = (sourceIndex - anchors[left]).toDouble() / (anchors[right] - anchors[left])
                medians[left] + fraction * (medians[right] - medians[left])
            }
            val residual = abs(value - local)
            if (!residual.isFinite() || residual > GLITCH_ABS_MV) {
                diagnostic.rejectGate("$stage.clippingLocalAbsMv", residual, GLITCH_ABS_MV)
                return true
            }
            return false
        }
    }

    /**
     * Qualification-only exception for a global-median offset exceeding the
     * legacy 5 mV guard. Inspect the exact already-qualified 27 s source at
     * its own sample indices, with the same DC origin as the legacy slice.
     * Robust 0.5 s medians every 0.1 s must show bounded slow displacement;
     * even an abrupt step spread by the median cannot simply explain itself.
     */
    private fun qualifiedDrift(
        points: List<Point>, inputHz: Int, dc: Double, centered: DoubleArray,
        diagnostic: EcgQualityDiagnostic?,
        stage: String = "legacy250",
        requireSmoothDisplacement: Boolean = true,
    ): QualifiedDrift? {
        // The normal native qualification permits up to a 5 mV adjacent
        // excursion. Do not excuse a clipping-like >4 mV step as drift.
        for (i in 1 until centered.size) {
            val jump = abs(centered[i] - centered[i - 1])
            if (jump > GLITCH_JUMP_MV)
                return diagnostic.rejectGate("$stage.driftAdjacentJumpMv", jump, GLITCH_JUMP_MV)
        }
        val step = inputHz / 10
        val half = inputHz / 4
        val last = points.lastIndex
        val anchors = IntArray((last + step - 1) / step + 1) { min(it * step, last) }
        val medians = DoubleArray(anchors.size) { i ->
            val from = max(0, anchors[i] - half)
            val to = min(points.size, anchors[i] + half + 1)
            median(DoubleArray(to - from) { k -> points[from + k].mv - dc })
        }
        if (medians.any { !it.isFinite() })
            return diagnostic.rejectGate("$stage.driftBaselineNonFinite")
        // Engineering bounds on the local baseline, not on ECG deflections:
        // no more than 1 mV per 100ms or 2 mV per 500ms. Overlapping windows
        // catch abrupt sub-4mV steps that might otherwise resemble DC drift.
        val maxShortChange = GLITCH_JUMP_MV / 4
        val maxLongChange = GLITCH_JUMP_MV / 2
        // With no global excursion to exempt, the reference is still useful
        // for catching a local impulse. Do not impose the drift-quality
        // slope criterion merely because re-centering removed the excursion.
        if (requireSmoothDisplacement) for (i in 1 until medians.size) {
            val change = abs(medians[i] - medians[i - 1])
            if (change > maxShortChange)
                return diagnostic.rejectGate("$stage.driftStepMv", change, maxShortChange)
            if (i >= 5) {
                val longChange = abs(medians[i] - medians[i - 5])
                if (longChange > maxLongChange)
                    return diagnostic.rejectGate("$stage.driftSlopeMv", longChange, maxLongChange)
            }
        }
        return QualifiedDrift(step, anchors, medians)
    }

    /** Reject known pre-filter glitches instead of interpolating or clamping a saved waveform. */
    private fun containsGlitches(
        centered: DoubleArray,
        diagnostic: EcgQualityDiagnostic?,
        drift: QualifiedDrift? = null,
        filterStartIdx: Int = 0,
        stage: String = "legacy250",
    ): Boolean {
        for (i in centered.indices) {
            val v = centered[i]
            if (drift != null) {
                // In this exceptional path a local excursion opposite to the
                // displaced baseline may fall inside the global +/-5 mV
                // range. Check every actual legacy input against the local
                // guard; only global-over-limit samples need displacement support.
                if (drift.rejects(filterStartIdx + i, v, diagnostic, stage)) return true
            } else if (abs(v) > GLITCH_ABS_MV) {
                diagnostic.rejectGate("$stage.clippingAbsMv", abs(v), GLITCH_ABS_MV)
                return true
            }
            // Keep the original two-sided raw jump guard independent of any
            // baseline evidence. A local reference cannot hide an impulse.
            if (i in 1 until centered.lastIndex && abs(v) > GLITCH_JUMP_FLOOR_MV) {
                val left = abs(v - centered[i - 1])
                val right = abs(v - centered[i + 1])
                if (left > GLITCH_JUMP_MV && right > GLITCH_JUMP_MV) {
                    diagnostic.rejectGate("$stage.clippingJumpMinMv", min(left, right), GLITCH_JUMP_MV)
                    return true
                }
            }
        }
        return false
    }

    /** 1-second windowed SQI screening for amplitude saturation, excessive slew, wander, and broadband noise. */
    internal fun evaluateSqi(signal: DoubleArray, windowSamples: Int = SQI_WINDOW_SAMPLES): SqiReport {
        val numWindows = max(1, signal.size / windowSamples)
        val peakAbs = DoubleArray(numWindows)
        val maxSlew = DoubleArray(numWindows)
        val meanVal = DoubleArray(numWindows)
        val rmsVal = DoubleArray(numWindows)
        val meanAbsDiff = DoubleArray(numWindows)
        for (w in 0 until numWindows) {
            val start = w * windowSamples
            val end = if (w == numWindows - 1) signal.size else min(signal.size, start + windowSamples)
            val count = end - start
            var sum = 0.0
            var sumSq = 0.0
            var pAbs = 0.0
            var slew = 0.0
            var diffSum = 0.0
            for (i in start until end) {
                val v = signal[i]
                sum += v
                sumSq += v * v
                val av = abs(v)
                if (av > pAbs) pAbs = av
                if (i > start) {
                    val dv = abs(v - signal[i - 1])
                    diffSum += dv
                    val dRate = dv * RATE
                    if (dRate > slew) slew = dRate
                }
            }
            peakAbs[w] = pAbs
            maxSlew[w] = slew
            meanVal[w] = sum / count
            rmsVal[w] = sqrt(sumSq / count)
            meanAbsDiff[w] = if (count > 1) diffSum / (count - 1) else 0.0
        }
        val medianRms = rmsVal.sorted()[numWindows / 2]
        val medianDiff = meanAbsDiff.sorted()[numWindows / 2]
        val rmsLimit = max(SQI_ABS_RMS_MV, medianRms * SQI_REL_RMS_FACTOR)
        val diffLimit = max(SQI_ABS_MEAN_DIFF_MV, medianDiff * SQI_REL_MEAN_DIFF_FACTOR)
        val clean = BooleanArray(numWindows)
        var noisy = 0
        for (w in 0 until numWindows) {
            val isNoisy = peakAbs[w] > SQI_MAX_ABS_MV ||
                maxSlew[w] > SQI_MAX_SLEW_MV_PER_SEC ||
                abs(meanVal[w]) > SQI_MAX_ABS_MEAN_MV ||
                rmsVal[w] > rmsLimit ||
                meanAbsDiff[w] > diffLimit
            clean[w] = !isNoisy
            if (isNoisy) noisy++
        }
        return SqiReport(clean, noisy, (numWindows - noisy).toDouble() / numWindows)
    }

    private fun median(values: DoubleArray): Double {
        if (values.isEmpty()) return 0.0
        val copy = values.copyOf()
        copy.sort()
        val mid = copy.size / 2
        return if (copy.size % 2 == 1) copy[mid] else 0.5 * (copy[mid - 1] + copy[mid])
    }

    fun process(
        points: List<Point>,
        inputHz: Int,
        retainedSeconds: Int = 30,
        config: EcgFilterConfig = EcgFilterConfig(trimStartMs = SETTLE_MS, trimEndMs = 0),
        diagnostic: EcgQualityDiagnostic? = null,
    ): Result? = processLegacy(points, inputHz, retainedSeconds, config, diagnostic, qualifiedFallback = false)

    // The opt-in to classify slow baseline displacement is private: only
    // processQualifiedFallback can supply it after both native windows pass.
    private fun processLegacy(
        points: List<Point>,
        inputHz: Int,
        retainedSeconds: Int,
        config: EcgFilterConfig,
        diagnostic: EcgQualityDiagnostic?,
        qualifiedFallback: Boolean,
    ): Result? {
        if (inputHz != RATE && inputHz != 2 * RATE) return diagnostic.rejectGate("legacy250.inputHz", inputHz.toDouble())
        if (retainedSeconds !in setOf(25, 30)) return diagnostic.rejectGate("legacy250.duration", retainedSeconds.toDouble())
        if (config.trimStartMs < 0 || config.trimEndMs < 0) return diagnostic.rejectGate("legacy250.config")
        if (config.trimStartMs % 1000 != 0 || config.trimEndMs % 1000 != 0) return diagnostic.rejectGate("legacy250.config")
        if (config.notchHz !in setOf(50, 60) || config.notchQ <= 0.0) return diagnostic.rejectGate("legacy250.config")
        if (config.highPassHz <= 0.0 || config.highPassHz >= config.lowPassHz || config.lowPassHz >= RATE / 2.0)
            return diagnostic.rejectGate("legacy250.config")

        val durationMs = retainedSeconds * 1000
        val totalMs = durationMs + config.trimStartMs + config.trimEndMs
        val required = totalMs / 1000 * inputHz
        if (points.size != required) return diagnostic.rejectGate("legacy250.sampleCount", points.size.toDouble(), required.toDouble())
        val period = 1000 / inputHz
        val origin = points.first().timeMs
        if (origin < 0 || origin > Long.MAX_VALUE - totalMs) return diagnostic.rejectGate("legacy250.timeDomain")
        if (points.withIndex().any { (i, p) ->
                !p.contact || !p.mv.isFinite() ||
                    abs(p.timeMs.toDouble() - (origin + i.toLong() * period).toDouble()) > period / 2.0 ||
                    (i > 0 && p.timeMs <= points[i - 1].timeMs)
            }) return diagnostic.rejectGate("legacy250.inputSample")

        // 1) Trim unstable leading/trailing edges BEFORE any filtering, keeping up to a 200 ms
        // inner guard from already-trimmed margins so sosFiltFilt boundary transients fall outside the exported strip.
        val stride = inputHz / RATE
        val startIdx = (config.trimStartMs / 1000) * inputHz
        val endIdx = points.size - (config.trimEndMs / 1000) * inputHz
        val startGuardInput = min(startIdx, 50 * stride)
        val endGuardInput = min(points.size - endIdx, 50 * stride)
        val filterStartIdx = startIdx - startGuardInput
        val filterEndIdx = endIdx + endGuardInput
        val raw = DoubleArray(filterEndIdx - filterStartIdx) { i -> points[filterStartIdx + i].mv }

        // 2) Remove constant DC electrode polarization offset using median (spike-immune).
        val dc = median(raw)
        val centered = DoubleArray(raw.size) { i -> raw[i] - dc }
        centered.firstOrNull { !it.isFinite() || abs(it) > MAX_INPUT_MV }?.let {
            return diagnostic.rejectGate("legacy250.centeredAbsMv", abs(it), MAX_INPUT_MV)
        }

        // 3) Fail closed on clipping-like glitches. A qualified fallback can
        // distinguish a smooth offset from an unexplained >5 mV local signal.
        // The classification never changes the actual sequence sent to DSP.
        val drift = if (qualifiedFallback && centered.any { abs(it) > GLITCH_ABS_MV })
            qualifiedDrift(points, inputHz, dc, centered, diagnostic) ?: return null
        else null
        if (containsGlitches(centered, diagnostic, drift, filterStartIdx)) return null

        // 4) Anti-alias FIR + decimation to 250 Hz when input is 500 Hz.
        val decimated = if (stride == 1) {
            centered
        } else {
            val radius = 12
            val weights = DoubleArray(radius * 2 + 1) { j ->
                val k = j - radius
                val fc = 95.0 / inputHz
                val lowpass = if (k == 0) 2.0 * fc else sin(2.0 * PI * fc * k) / (PI * k)
                lowpass * (0.54 + 0.46 * cos(PI * k / radius))
            }
            val norm = weights.sum()
            DoubleArray(centered.size / stride) { i ->
                weights.indices.sumOf { j ->
                    weights[j] * centered[(i * stride + j - radius).coerceIn(centered.indices)]
                } / norm
            }
        }

        // 5) Zero-phase 250 Hz SOS cascade: 2nd-order Butterworth HP -> Q=30 notch -> 4th-order Butterworth LP.
        val sos = buildSos(RATE.toDouble(), config)
        val filteredWithGuard = sosFiltFilt(sos, decimated, RATE)
        val startGuardOut = startGuardInput / stride
        val endGuardOut = endGuardInput / stride
        val filtered = filteredWithGuard.copyOfRange(startGuardOut, filteredWithGuard.size - endGuardOut)
        filtered.firstOrNull { !it.isFinite() || abs(it) > MAX_INPUT_MV }?.let {
            return diagnostic.rejectGate("legacy250.filteredAbsMv", abs(it), MAX_INPUT_MV)
        }

        // 6) Windowed SQI and measured waveform evidence from clean windows.
        val sqi = evaluateSqi(filtered, SQI_WINDOW_SAMPLES)
        fun isCleanSample(idx: Int): Boolean {
            val w = (idx / SQI_WINDOW_SAMPLES).coerceIn(0, sqi.cleanWindows.lastIndex)
            return sqi.cleanWindows[w]
        }
        val statsPool = if (sqi.noisyWindows < sqi.cleanWindows.size) {
            filtered.indices.filter(::isCleanSample).map { filtered[it] }.sorted()
        } else {
            filtered.sorted()
        }
        val lo = statsPool[statsPool.size / 100]
        val hi = statsPool[statsPool.size * 99 / 100]
        if (hi - lo < 0.02) return diagnostic.rejectGate("legacy250.flatP98Mv", hi - lo, .02)
        // Pair the exported 250 Hz positions with the corresponding actual,
        // pre-filter observations. Filter ringing is not evidence of a pulse.
        val measured = DoubleArray(filtered.size) { i -> centered[startGuardInput + i * stride] }
        val evidence = assessEvidence(filtered, RATE, sqi.cleanWindows, measured, "legacy250", diagnostic) ?: return null

        // 7) Encode the actual calibrated filtered trace without autoscaling.
        // The shared evidence gate may withhold BPM while retaining the waveform.
        val bytes = ByteBuffer.allocate(filtered.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in filtered) {
            val uv = v * 1000.0
            if (!uv.isFinite() || uv !in Short.MIN_VALUE.toDouble()..Short.MAX_VALUE.toDouble())
                return diagnostic.rejectGate("legacy250.encodedAbsUv", abs(uv),
                    if (uv < 0) -Short.MIN_VALUE.toDouble() else Short.MAX_VALUE.toDouble())
            bytes.putShort(uv.roundToInt().toShort())
        }

        return Result(
            littleEndianMicrovolts = bytes.array(),
            peakCount = evidence.deflectionCount,
            startMs = points[startIdx].timeMs,
            durationSec = retainedSeconds,
            bpm = evidence.bpm,
            cleanWindowFraction = sqi.cleanFraction,
            noisyWindows = sqi.noisyWindows,
            bpmSummary = evidence.bpmSummary,
        )
    }
}

/** Monotonic step-counter cadence for an authorized running tracker, not a sweat estimate. */
internal class RunCadence {
    private var previousCount: Long?=null
    private var previousMs: Long=0
    fun add(count: Long, elapsedMs: Long): Double? {
        if (count<0 || elapsedMs<0 || (previousCount!=null && elapsedMs<=previousMs)) return null
        val before=previousCount
        if (before!=null && count>=before && elapsedMs-previousMs<10_000) return null
        val dt=elapsedMs-previousMs
        previousCount=count;previousMs=elapsedMs
        if (before==null || count<before || dt !in 10_000..120_000) return null
        return (60_000.0*(count-before)/dt).takeIf { it in 0.0..300.0 }
    }
}
