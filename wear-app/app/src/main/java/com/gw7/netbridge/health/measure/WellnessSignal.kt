package com.gw7.netbridge.health.measure

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Sample SDNN; successive differences never span a rejected or missing interval. */
internal data class IntervalSummary(val sdnnMs: Double, val rmssdMs: Double)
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
        val summary = IntervalSummary(sqrt(good.sumOf { (it - mean).pow(2) } / (good.size - 1)), sqrt(pairs.average()))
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

/** Wellness waveform processing for an authorized, calibrated ECG source.
 * Input in mV at 250 or 500 Hz. No diagnosis, clinical rhythm labels or gap filling. */
internal object EcgTrace {
    const val RATE = 250
    private const val SETTLE_MS = 2_000
    data class Point(val timeMs: Long, val mv: Double, val contact: Boolean)
    data class Result(val littleEndianMicrovolts: ByteArray, val peakCount: Int, val startMs: Long, val durationSec: Int = littleEndianMicrovolts.size / (RATE * 2))

    fun process(points: List<Point>, inputHz: Int, retainedSeconds: Int = 30): Result? {
        if (inputHz != RATE && inputHz != 2*RATE) return null
        if (retainedSeconds !in setOf(25, 30)) return null
        val durationMs = retainedSeconds * 1000
        val required = (durationMs + SETTLE_MS) / 1000 * inputHz
        if (points.size != required) return null
        val period = 1000 / inputHz
        val origin = points.first().timeMs
        if (origin < 0 || origin > Long.MAX_VALUE - (durationMs + SETTLE_MS)) return null
        if (points.withIndex().any { (i,p) ->
                !p.contact || !p.mv.isFinite() ||
                    abs(p.timeMs.toDouble() - (origin + i.toLong()*period).toDouble()) > period/2.0 ||
                    (i > 0 && p.timeMs <= points[i-1].timeMs)
            }) return null
        val stride = inputHz / RATE
        // Centered FIR before decimation suppresses energy above the output Nyquist frequency.
        val radius = 12
        val weights = DoubleArray(radius*2+1) { j ->
            val k = j-radius
            val fc = 95.0/inputHz
            val lowpass = if (k == 0) 2*fc else sin(2*PI*fc*k)/(PI*k)
            lowpass * (.54 + .46*cos(PI*k/radius))
        }
        val norm = weights.sum()
        val x = DoubleArray(points.size/stride) { i ->
            weights.indices.sumOf { j -> weights[j]*points[(i*stride+j-radius).coerceIn(points.indices)].mv }/norm
        }
        // Subtract a centered one-second moving mean. Both notches run forward and backward.
        val sum = DoubleArray(x.size+1)
        for (i in x.indices) sum[i+1] = sum[i]+x[i]
        for (i in x.indices) {
            val a=max(0,i-RATE/2); val b=min(x.size,i+RATE/2+1)
            x[i] -= (sum[b]-sum[a])/(b-a)
        }
        if (x.any { !it.isFinite() || abs(it) > 30.0 }) return null
        for (hz in listOf(50,60)) {
            notch(x,hz); x.reverse(); notch(x,hz); x.reverse()
        }
        val trimmed=x.copyOfRange(SETTLE_MS/1000*RATE,x.size)
        val sorted=trimmed.sorted()
        val lo=sorted[sorted.size/100]; val hi=sorted[sorted.size*99/100]
        if (hi-lo < .02) return null // insufficient dynamic range; never normalize noise to a "beat"
        val polarity=if (-lo>hi) -1 else 1
        // Detect display markers using peaks in the chosen orientation; retain the original lead polarity in the export.
        val threshold=max(hi,-lo)*.60
        var peaks=0
        var last=-RATE
        val bytes=ByteBuffer.allocate(trimmed.size*2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in trimmed.indices) {
            val v=trimmed[i]*1000
            if (!v.isFinite() || v !in Short.MIN_VALUE.toDouble()..Short.MAX_VALUE.toDouble()) return null
            bytes.putShort(v.roundToInt().toShort())
            if (i in 1 until trimmed.lastIndex && i-last>=RATE/4 &&
                trimmed[i]*polarity>threshold && trimmed[i]*polarity>trimmed[i-1]*polarity &&
                trimmed[i]*polarity>=trimmed[i+1]*polarity) { peaks++;last=i }
        }
        return Result(bytes.array(),peaks,points[SETTLE_MS/1000*inputHz].timeMs)
    }

    private fun notch(x: DoubleArray, hz: Int) {
        val w=2*PI*hz/RATE; val a=sin(w)/(2*25)
        val b0=1/(1+a); val b1=-2*cos(w)/(1+a); val a2=(1-a)/(1+a)
        var x1=x[0];var x2=x[0];var y1=x[0];var y2=x[0]
        for (i in x.indices) {
            val v=x[i]; val y=b0*v+b1*x1+b0*x2-b1*y1-a2*y2
            x[i]=y;x2=x1;x1=v;y2=y1;y1=y
        }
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
