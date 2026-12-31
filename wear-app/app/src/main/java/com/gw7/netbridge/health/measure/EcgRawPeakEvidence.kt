package com.gw7.netbridge.health.measure

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Local raw corroboration of a candidate on the aligned, calibrated signal.
 * These are disposable quality metrics only. No measured point is filled,
 * rescaled, replaced or exported by this helper; indices refer to the nominal
 * sample grid, not to independently measured hardware timestamps.
 */
internal object EcgRawPeakEvidence {
    private data class RunEvidence(val accepted: Boolean, val bestRun: Int)

    /**
     * Keep the original two-flank evidence path intact. A more conservative
     * local linear baseline check may rescue a candidate only when requested,
     * and only on actual samples with a supported, aligned excursion.
     */
    fun supports(
        measured: DoubleArray, apex: Int, polarity: Double, prominence: Double, hz: Int,
        reportBestRun: ((Int) -> Unit)? = null,
        allowLocalRecovery: Boolean = true,
    ): Boolean {
        if (!validDomain(measured, apex, polarity, hz) || !prominence.isFinite() || prominence <= 0.0) {
            reportBestRun?.invoke(0)
            return false
        }
        val floor = max(.035, .25 * prominence)
        val required = max(2, hz * 8 / 1000)
        val original = originalSupport(measured, apex, polarity, hz, floor, required)
        if (original.accepted || !allowLocalRecovery) {
            reportBestRun?.invoke(original.bestRun)
            return original.accepted
        }

        val local = localSupport(measured, apex, polarity, hz, floor, required)
        reportBestRun?.invoke(max(original.bestRun, local.bestRun))
        return local.accepted
    }

    private fun validDomain(measured: DoubleArray, apex: Int, polarity: Double, hz: Int): Boolean {
        if (hz != 250 && hz != 500 || polarity != 1.0 && polarity != -1.0) return false
        val outer = hz * 120 / 1000
        return apex in outer until measured.size - outer
    }

    /** Original wide-flank support: use the same samples, floor and run. */
    private fun originalSupport(
        measured: DoubleArray, apex: Int, polarity: Double, hz: Int,
        floor: Double, required: Int,
    ): RunEvidence {
        val outer = hz * 120 / 1000
        val inner = hz * 70 / 1000
        val search = hz * 30 / 1000
        val left = median(measured, apex - outer, apex - inner)
        val right = median(measured, apex + inner, apex + outer + 1)
        var run = 0
        var bestRun = 0
        for (i in apex - search..apex + search) {
            val v = measured[i]
            val fromLeft = polarity * (v - left)
            val fromRight = polarity * (v - right)
            if (fromLeft.isFinite() && fromRight.isFinite() && fromLeft >= floor && fromRight >= floor) {
                if (++run >= required) return RunEvidence(true, run)
                bestRun = max(bestRun, run)
            } else run = 0
        }
        return RunEvidence(false, bestRun)
    }

    private data class LocalBaseline(
        val leftStart: Int, val leftEnd: Int,
        val rightStart: Int, val rightEnd: Int,
        val left: Double, val right: Double,
    ) {
        private val leftCenter = (leftStart + leftEnd - 1) * .5
        private val rightCenter = (rightStart + rightEnd - 1) * .5
        val slope = (right - left) / (rightCenter - leftCenter) // mV / sample
        fun at(i: Int) = left + (i - leftCenter) * slope
    }

    /** Near, disjoint robust references at approximately -60..-40 and +40..+60 ms. */
    private fun baseline(measured: DoubleArray, apex: Int, hz: Int): LocalBaseline? {
        val outer = hz * 60 / 1000
        val inner = hz * 40 / 1000
        val leftStart = apex - outer
        val leftEnd = apex - inner + 1
        val rightStart = apex + inner
        val rightEnd = apex + outer + 1
        if (leftStart < 0 || rightEnd > measured.size) return null
        val left = median(measured, leftStart, leftEnd)
        val right = median(measured, rightStart, rightEnd)
        return if (left.isFinite() && right.isFinite()) LocalBaseline(
            leftStart, leftEnd, rightStart, rightEnd, left, right,
        ) else null
    }

    private fun localSupport(
        measured: DoubleArray, apex: Int, polarity: Double, hz: Int,
        floor: Double, required: Int,
    ): RunEvidence {
        val line = baseline(measured, apex, hz) ?: return RunEvidence(false, 0)
        val outer = hz * 60 / 1000
        val inner = hz * 40 / 1000
        val search = hz * 30 / 1000
        if (!line.slope.isFinite() || (apex - outer..apex + outer).any {
                !measured[it].isFinite() || !(measured[it] - line.at(it)).isFinite()
            }) return RunEvidence(false, 0)

        // A fitted line must be a small, supported local trend; it must not
        // manufacture an apparent sharp excursion from two unrelated levels.
        if (abs(line.slope) * hz * .008 > floor * .5) return RunEvidence(false, 0)
        // Use actual phase-matched 20ms differences in the wider disjoint
        // 40..80ms side brackets, not two adjacent 10ms median halves:
        // the latter inadvertently compare opposite phases of 50Hz mains.
        // The +/-40..60ms median baseline itself stays unchanged.
        val slopeSpan = hz * 20 / 1000
        if (abs(line.right - line.left) > floor &&
            (!supportsSlope(measured, line.leftStart - slopeSpan, line.leftEnd, line.slope, floor, slopeSpan) ||
                !supportsSlope(measured, line.rightStart, line.rightEnd + slopeSpan, line.slope, floor, slopeSpan))) {
            return RunEvidence(false, 0)
        }

        val flankResiduals = ((line.leftStart until line.leftEnd).toList() +
            (line.rightStart until line.rightEnd).toList())
            .map { abs(measured[it] - line.at(it)) }.sorted()
        val flankNoise = flankResiduals[flankResiduals.size / 2]
        val flankTail = flankResiduals[(flankResiduals.size - 1) * 9 / 10]
        if (flankNoise > floor * .5 || flankTail > floor) return RunEvidence(false, 0)

        // Only evaluate evidence at real indices; the line is a reference,
        // never replacement or interpolation of any ECG sample.
        fun signed(i: Int) = polarity * (measured[i] - line.at(i))
        var i = apex - search
        var bestRun = 0
        val alignment = hz * 15 / 1000
        while (i <= apex + search) {
            if (signed(i) < floor) { i++; continue }
            val start = i
            var peakIndex = i
            while (i <= apex + search && signed(i) >= floor) {
                if (signed(i) > signed(peakIndex)) peakIndex = i
                i++
            }
            val count = i - start
            bestRun = max(bestRun, count)
            val peak = signed(peakIndex)
            if (count < required || abs(peakIndex - apex) > alignment ||
                peak < 4.0 * flankNoise) continue

            // The additional rescue path requires a bilateral, multipoint
            // raw shape, not an isolated sample or a high-frequency half wave.
            val half = max(floor, .5 * peak)
            var left = peakIndex
            var right = peakIndex
            while (left > apex - inner && signed(left - 1) >= half) left--
            while (right < apex + inner && signed(right + 1) >= half) right++
            if ((right - left) * 1000 < 8 * hz) continue
            val quiet = max(floor, .4 * peak)
            if ((apex - outer until left).none { abs(signed(it)) <= quiet } ||
                (right + 1..apex + outer).none { abs(signed(it)) <= quiet }) continue

            // Real multiphasic deflections may have a component on either
            // side; repeated alternating comparable lobes are ambiguous.
            var lastSign = 0
            var transitions = 0
            for (k in apex - inner..apex + inner) {
                val value = signed(k)
                if (abs(value) < half) continue
                val sign = if (value > 0) 1 else -1
                if (lastSign != 0 && lastSign != sign) transitions++
                lastSign = sign
            }
            if (transitions > 2) continue
            return RunEvidence(true, bestRun)
        }
        return RunEvidence(false, bestRun)
    }

    private fun supportsSlope(
        measured: DoubleArray, first: Int, end: Int, slope: Double, floor: Double,
        step: Int,
    ): Boolean {
        if (step <= 0 || first < 0 || end > measured.size || end - first <= step) return false
        val differences = DoubleArray(end - first - step) { k ->
            measured[first + k + step] - measured[first + k]
        }
        if (differences.any { !it.isFinite() }) return false
        val observed = median(differences, 0, differences.size)
        val expected = slope * step
        return observed.isFinite() && expected * observed > 0 &&
            abs(observed) >= .25 * abs(expected) &&
            abs(observed - expected) <= max(floor * .5, .5 * abs(expected))
    }

    /**
     * Supporting morphology metric in mV/s. Use the lesser of robust rising and
     * falling slopes over actual 8ms intervals around the aligned index, not a
     * single extreme difference. Unknown or non-bilateral evidence is null.
     */
    fun bilateralSlew(measured: DoubleArray, apex: Int, polarity: Double, hz: Int): Double? {
        if (!validDomain(measured, apex, polarity, hz)) return null
        val line = baseline(measured, apex, hz) ?: return null
        val search = hz * 30 / 1000
        val step = max(2, hz * 8 / 1000)
        fun value(i: Int) = median(measured, i - 1, i + 2)
        fun slope(i: Int): Double = polarity *
            (value(i + step) - value(i) - line.slope * step) * hz / step
        val rise = (apex - search..apex - step).map { slope(it) }.sorted()
        val fall = (apex..apex + search - step).map { -slope(it) }.sorted()
        if (rise.isEmpty() || fall.isEmpty() || (rise + fall).any { !it.isFinite() }) return null
        val bilateral = min(rise[(rise.size - 1) * 3 / 4], fall[(fall.size - 1) * 3 / 4])
        return bilateral.takeIf { it > 0.0 }
    }

    private fun median(measured: DoubleArray, first: Int, end: Int): Double {
        val values = measured.copyOfRange(first, end).also { it.sort() }
        return values[(values.size - 1) / 2] * .5 + values[values.size / 2] * .5
    }
}
