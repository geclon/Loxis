package com.gw7.netbridge.health.measure

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

/**
 * Test-only, RAM-only inspection of explicitly supplied complete arrays and
 * original ordered detector observations. It NEVER detects or reconstructs
 * peaks from aggregate logs. If exact detector observations are unavailable,
 * leave them absent; the table cannot establish those facts.
 *
 * All times are relative to filtered[0]. No file I/O, Android logging,
 * persistence, dates, or patient identifiers. Not a clinical classifier.
 */
internal object EcgOfflinePeakDiagnostics {
    enum class RrDecision {
        KEPT, TOO_SHORT, TOO_LONG, REJECTED_ENDPOINT, DIRTY_SPAN, NOT_EVALUATED, UNKNOWN
    }

    enum class RawSupportMethod { FAR_FLANK_MEDIANS, LOCAL_LINEAR_RECOVERY, NOT_EVALUATED, UNKNOWN }

    data class RawSupport(
        val passed: Boolean?,
        val localLeftBaselineMv: Double? = null,
        val localRightBaselineMv: Double? = null,
        val bestConsecutiveSamples: Int? = null,
        val requiredConsecutiveSamples: Int? = null,
        // Optional detector-observed support position in the supplied raw array,
        // not a guessed apex or timestamp reconstructed from an interval.
        val actualSupportIndex: Int? = null,
        val method: RawSupportMethod = RawSupportMethod.UNKNOWN,
        val supportSampleRateHz: Int? = null,
        val detectorBilateralSlewMvPerSec: Double? = null,
    )

    data class ObservedPeak(
        val filteredIndex: Int,
        val sqiKept: Boolean?,
        val polarityMorphKept: Boolean?,
        val rawSupported: RawSupport?,
        val rrFromPrevious: RrDecision = RrDecision.UNKNOWN,
    )

    data class PairRow(
        val tPrevMs: Double,
        val tCurrMs: Double,
        val dtMs: Double,
        val previousMv: Double,
        val currentMv: Double,
        val previousLocalSlopeMvPerSec: Double?,
        val currentLocalSlopeMvPerSec: Double?,
        val previousSqiKept: Boolean?,
        val currentSqiKept: Boolean?,
        val previousMorphKept: Boolean?,
        val currentMorphKept: Boolean?,
        val detectorRrDecision: RrDecision,
    )

    data class RawRow(
        val tMs: Double,
        val filteredIndex: Int,
        val expectedRawIndex: Int,
        val actualSupportIndex: Int?,
        val supportAlignmentMs: Double?,
        val alignedMeasuredMv: Double,
        val exactLeftBaselineMv: Double?,
        val exactRightBaselineMv: Double?,
        val bestConsecutiveSamples: Int?,
        val requiredConsecutiveSamples: Int?,
        val detectorRawSupported: Boolean?,
        val detectorSupportMethod: RawSupportMethod,
        val detectorSupportSampleRateHz: Int?,
        val detectorBilateralSlewMvPerSec: Double?,
        // Descriptive local projections, not thresholds used by the detector.
        val descriptive50HzAmplitudeMv: Double?,
    )

    data class Tables(val shortPairs: List<PairRow>, val rawSupport: List<RawRow>)

    /**
     * [rawStartIndex] must be supplied by the caller from the actual filtering
     * path: it is the original measured index corresponding to filtered[0].
     * The mapping is exact at native500 or legacy250 (stride=1 or 2).
     * [peaks] are all ORIGINAL ordered detector groups, including rejected ones.
     * In particular, do not pass just the kept subset or bridge SQI barriers.
     */
    fun tables(
        filtered: DoubleArray,
        filteredHz: Int,
        measured: DoubleArray,
        measuredHz: Int,
        rawStartIndex: Int,
        peaks: List<ObservedPeak>,
        shortMs: Double = 300.0,
    ): Tables {
        require(filteredHz in setOf(250, 500) && measuredHz in setOf(250, 500))
        require(measuredHz % filteredHz == 0 && rawStartIndex >= 0)
        require(filtered.isNotEmpty() && filtered.size <= 32 * filteredHz)
        require(measured.isNotEmpty() && measured.size <= 33 * measuredHz)
        require(filtered.all { it.isFinite() } && measured.all { it.isFinite() })
        require(shortMs.isFinite() && shortMs in 0.0..2000.0)
        val stride = measuredHz / filteredHz
        require(rawStartIndex.toLong() + (filtered.lastIndex.toLong() * stride) < measured.size)
        require(peaks.all { it.filteredIndex in filtered.indices })
        require(peaks.zipWithNext().all { (a, b) -> a.filteredIndex < b.filteredIndex })
        require(peaks.all {
            it.rawSupported?.actualSupportIndex?.let { index -> index in measured.indices } ?: true
        })
        fun t(index: Int) = index * 1000.0 / filteredHz
        fun slope(index: Int): Double? {
            // Descriptive max adjacent slew over ±40ms; not an extra SQI gate.
            val r = filteredHz * 40 / 1000
            val a = index - r
            val b = index + r
            if (a < 0 || b >= filtered.size || a >= b) return null
            return (a + 1..b).maxOf { abs(filtered[it] - filtered[it - 1]) * filteredHz }
        }
        val pairs = peaks.zipWithNext().mapNotNull { (a, b) ->
            val dt = t(b.filteredIndex - a.filteredIndex)
            if (dt >= shortMs) null else PairRow(
                t(a.filteredIndex), t(b.filteredIndex), dt,
                filtered[a.filteredIndex], filtered[b.filteredIndex],
                slope(a.filteredIndex), slope(b.filteredIndex),
                a.sqiKept, b.sqiKept, a.polarityMorphKept, b.polarityMorphKept,
                b.rrFromPrevious,
            )
        }
        val support = peaks.map { peak ->
            val expected = rawStartIndex + peak.filteredIndex * stride
            val observed = peak.rawSupported
            RawRow(
                tMs = t(peak.filteredIndex),
                filteredIndex = peak.filteredIndex,
                expectedRawIndex = expected,
                actualSupportIndex = observed?.actualSupportIndex,
                supportAlignmentMs = observed?.actualSupportIndex?.let {
                    (it - expected) * 1000.0 / measuredHz
                },
                alignedMeasuredMv = measured[expected],
                exactLeftBaselineMv = observed?.localLeftBaselineMv,
                exactRightBaselineMv = observed?.localRightBaselineMv,
                bestConsecutiveSamples = observed?.bestConsecutiveSamples,
                requiredConsecutiveSamples = observed?.requiredConsecutiveSamples,
                detectorRawSupported = observed?.passed,
                detectorSupportMethod = observed?.method ?: RawSupportMethod.UNKNOWN,
                detectorSupportSampleRateHz = observed?.supportSampleRateHz,
                detectorBilateralSlewMvPerSec = observed?.detectorBilateralSlewMvPerSec,
                descriptive50HzAmplitudeMv = local50Hz(measured, expected, measuredHz),
            )
        }
        return Tables(pairs, support)
    }

    /** 200ms (ten full 50Hz cycles), mean-removed sinusoidal projection. */
    private fun local50Hz(measured: DoubleArray, index: Int, hz: Int): Double? {
        val n = hz / 5
        val first = index - n / 2
        if (first < 0 || first + n > measured.size) return null
        val mean = (first until first + n).sumOf { measured[it] } / n
        var x = 0.0
        var y = 0.0
        for (i in 0 until n) {
            val centered = measured[first + i] - mean
            val phase = 2.0 * PI * 50.0 * i / hz
            x += centered * cos(phase)
            y += centered * sin(phase)
        }
        return 2.0 * sqrt(x * x + y * y) / n
    }
}

class EcgOfflinePeakDiagnosticsTest {
    @Test fun shortPairsUseOriginalAdjacencyAndExactRawMapping() {
        // Synthetic illustration of the table contract only: not a replay of
        // a device reading and not proof that the detector found these peaks.
        val filtered = DoubleArray(500) { 0.01 * it }
        val measured = DoubleArray(1020) { 146.0 + .2 * sin(2 * PI * 50 * it / 500.0) }
        val first = EcgOfflinePeakDiagnostics.ObservedPeak(
            50, true, true,
            EcgOfflinePeakDiagnostics.RawSupport(true, 145.9, 146.1, 5, 4, 122,
                EcgOfflinePeakDiagnostics.RawSupportMethod.FAR_FLANK_MEDIANS, 500, 42.0),
        )
        val rejected = EcgOfflinePeakDiagnostics.ObservedPeak(
            85, false, false,
            EcgOfflinePeakDiagnostics.RawSupport(false, 146.0, 146.0, 1, 4),
            EcgOfflinePeakDiagnostics.RrDecision.REJECTED_ENDPOINT,
        )
        val third = EcgOfflinePeakDiagnostics.ObservedPeak(
            120, true, true, null,
            EcgOfflinePeakDiagnostics.RrDecision.REJECTED_ENDPOINT,
        )
        val tables = EcgOfflinePeakDiagnostics.tables(
            filtered, 250, measured, 500, rawStartIndex = 20,
            peaks = listOf(first, rejected, third), shortMs = 300.0,
        )
        assertEquals(2, tables.shortPairs.size)
        assertEquals(200.0, tables.shortPairs[0].tPrevMs, 0.0)
        assertEquals(340.0, tables.shortPairs[0].tCurrMs, 0.0)
        assertEquals(140.0, tables.shortPairs[0].dtMs, 0.0)
        assertEquals(340.0, tables.shortPairs[1].tPrevMs, 0.0)
        assertEquals(480.0, tables.shortPairs[1].tCurrMs, 0.0)
        // Never join first to third by deleting a rejected intermediate group.
        assertEquals(false, tables.shortPairs[0].currentSqiKept)
        assertEquals(EcgOfflinePeakDiagnostics.RrDecision.REJECTED_ENDPOINT,
            tables.shortPairs[1].detectorRrDecision)
        assertEquals(filtered[50], tables.shortPairs[0].previousMv, 0.0)
        assertEquals(2.5, tables.shortPairs[0].previousLocalSlopeMvPerSec!!, .000001)
        val raw = tables.rawSupport.first()
        assertEquals(120, raw.expectedRawIndex)
        assertEquals(122, raw.actualSupportIndex)
        assertEquals(4.0, raw.supportAlignmentMs!!, 0.0)
        assertEquals(145.9, raw.exactLeftBaselineMv!!, 0.0)
        assertEquals(5, raw.bestConsecutiveSamples)
        assertEquals(4, raw.requiredConsecutiveSamples)
        assertEquals(EcgOfflinePeakDiagnostics.RawSupportMethod.FAR_FLANK_MEDIANS, raw.detectorSupportMethod)
        assertEquals(500, raw.detectorSupportSampleRateHz)
        assertEquals(42.0, raw.detectorBilateralSlewMvPerSec!!, 0.0)
        assertEquals(.2, raw.descriptive50HzAmplitudeMv!!, .000001)
        // Missing actual detector evidence is explicitly unknown, not a guess.
        assertNull(tables.rawSupport.last().detectorRawSupported)
        assertNull(tables.rawSupport.last().exactLeftBaselineMv)
        assertNull(tables.rawSupport.last().actualSupportIndex)
    }

    @Test fun absentObservationsCannotProduceAPeakTableOrLeakToAttemptSummary() {
        val tables = EcgOfflinePeakDiagnostics.tables(
            DoubleArray(500), 500, DoubleArray(500), 500, rawStartIndex = 0, peaks = emptyList(),
        )
        assertTrue(tables.shortPairs.isEmpty())
        assertTrue(tables.rawSupport.isEmpty())
        val summary = EcgAttemptDiagnostics(0L).summary(1_000L, EcgDiagCause.UNKNOWN, null, null)
        assertFalse(summary.contains("tPrevMs"))
        assertFalse(summary.contains("actualSupportIndex"))
        assertFalse(summary.contains("descriptive50HzAmplitudeMv"))
        assertFalse(summary.contains("["))
        assertFalse(summary.contains("\n"))
        assertTrue(summary.length <= 1024)
        assertThrows(IllegalArgumentException::class.java) {
            EcgOfflinePeakDiagnostics.tables(
                DoubleArray(500), 250, DoubleArray(500), 500, rawStartIndex = 20, peaks = emptyList(),
            )
        }
    }
}
