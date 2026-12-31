package com.gw7.netbridge.health.measure

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Detector-only thresholds, shared by waveform and original-event RR scans.
 * No signal is changed or normalized. A locally unqualified window is a
 * barrier for detection and RR coverage, not an interpolated ECG segment.
 */
internal class EcgDetectionProfile private constructor(
    private val size: Int,
    private val thresholds: DoubleArray,
    private val qualified: BooleanArray,
    val qualifiedFraction: Double,
    val medianWindowPeak: Double?,
) {
    private fun window(index: Int): Int =
        (((index + 1) * thresholds.size - 1) / size).coerceIn(0, thresholds.lastIndex)

    fun thresholdAt(index: Int): Double = thresholds[window(index)]

    fun qualifies(first: Int, last: Int): Boolean {
        if (first < 0 || last >= size || first > last) return false
        for (i in window(first)..window(last)) if (!qualified[i]) return false
        return true
    }

    companion object {
        fun fixed(size: Int, threshold: Double): EcgDetectionProfile =
            EcgDetectionProfile(size, doubleArrayOf(threshold), booleanArrayOf(true), 1.0, null)

        fun adaptive(signal: DoubleArray, hz: Int, cleanWindows: BooleanArray?): EcgDetectionProfile {
            // Split these 20–32 s traces into equal 3–4 s windows (no tiny
            // trailing window). Integer boundaries match window(index).
            val n = (signal.size + 4 * hz - 1) / (4 * hz)
            val peaks = DoubleArray(n)
            val noise = DoubleArray(n)
            val qualified = BooleanArray(n)
            var cleanQualifiedSamples = 0
            for (w in 0 until n) {
                val from = w * signal.size / n
                val to = (w + 1) * signal.size / n
                val levels = (from until to).filter { cleanWindows == null || cleanWindows[it / hz] }
                    .map { abs(signal[it]) }.sorted()
                if (levels.isEmpty()) continue
                peaks[w] = levels[levels.size * 99 / 100]
                noise[w] = levels[levels.size * 70 / 100]
                // The local noise/absolute-amplitude guard is NOT relaxed by
                // a large peak elsewhere in the recording.
                qualified[w] = levels.size * 10 >= (to - from) * 7 &&
                    peaks[w] >= .08 && peaks[w] >= 4.0 * noise[w]
                if (qualified[w]) cleanQualifiedSamples += levels.size
            }
            val eligiblePeaks = peaks.indices.filter { qualified[it] }.map { peaks[it] }.sorted()
            val median = if (eligiblePeaks.isEmpty()) null else
                (eligiblePeaks[(eligiblePeaks.size - 1) / 2] + eligiblePeaks[eligiblePeaks.size / 2]) * .5
            val thresholds = DoubleArray(n) { i ->
                max(.08, max(.55 * min(peaks[i], median ?: peaks[i]), 3.0 * noise[i]))
            }
            return EcgDetectionProfile(signal.size, thresholds, qualified,
                cleanQualifiedSamples.toDouble() / signal.size, median)
        }
    }
}
