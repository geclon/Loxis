package com.gw7.netbridge

/**
 * Classifies the active BLE connection interval from controller units or, when no controller
 * update arrives, from GATT read RTTs collected after warmup.
 */
internal object KeepAliveIntervalCalculator {
    const val INTERVAL_15MS = "15"
    const val INTERVAL_30MS = "30"
    // 15ms BLE link reads take 1-2 connection events (~15-30ms RTT); 30ms link reads take ~45-60+ms RTT.
    const val RTT_THRESHOLD_MS = 38L
    const val PROBE_WARMUP_COUNT = 1
    const val PROBE_SAMPLE_COUNT = 5
    const val MAX_INTERVAL_15MS_UNITS = 16
    const val PROBE_30MS_MIN_RTT_MS = 52L
    const val PROBE_30MS_MAX_MEDIAN_MS = 120L
    const val SETTLE_REPROBE_DELAY_MS = 3_000L
    const val CONGESTED_REPROBE_DELAY_MS = 5_000L
    const val MAX_INCONCLUSIVE_REPROBES = 3

    fun intervalUnitsToMs(intervalUnits: Int): Int =
        if (intervalUnits <= 0) 0 else (intervalUnits * 5 + 2) / 4

    fun classifyIntervalFromUnits(intervalUnits: Int): String? = when {
        intervalUnits <= 0 -> null
        intervalUnits <= MAX_INTERVAL_15MS_UNITS -> INTERVAL_15MS
        else -> INTERVAL_30MS
    }

    fun classifySettledProbeSamples(samplesMs: List<Long>): String? {
        if (samplesMs.size < 3) return null
        val sorted = samplesMs.sorted()
        val minMs = sorted[0]
        val secondMinMs = sorted[1]
        val medianMs = computeMedianMs(sorted)!!
        return when {
            secondMinMs <= RTT_THRESHOLD_MS -> INTERVAL_15MS
            minMs >= PROBE_30MS_MIN_RTT_MS && medianMs <= PROBE_30MS_MAX_MEDIAN_MS -> INTERVAL_30MS
            else -> null
        }
    }

    fun computeMedianMs(samplesMs: List<Long>): Long? {
        if (samplesMs.isEmpty()) return null
        val sorted = samplesMs.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2L
        }
    }

    fun classifyIntervalFromRttMs(medianRttMs: Long): String {
        return if (medianRttMs < RTT_THRESHOLD_MS) INTERVAL_15MS else INTERVAL_30MS
    }

    fun classifyIntervalFromSamplesMs(samplesMs: List<Long>): String? {
        val medianMs = computeMedianMs(samplesMs) ?: return null
        return classifyIntervalFromRttMs(medianMs)
    }
}
