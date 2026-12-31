package com.gw7.netbridge.health.measure

import kotlin.math.*

internal object RespiratoryEstimator {
    fun estimate(intervals: List<Int?>): Double? {
        val clean = intervals.fold(mutableListOf<MutableList<Int>>(mutableListOf())) { runs, value ->
            if (value == null || value !in 300..2000) runs.add(mutableListOf()) else runs.last().add(value)
            runs
        }.maxByOrNull { it.sum() } ?: return null
        if (clean.sum() < 60_000 || clean.size < 30) return null
        val times = clean.runningFold(0.0) { total, interval -> total + interval/1000.0 }.drop(1)
        val n = ((times.last() - times.first()) * 4).toInt()
        if (n < 230) return null
        var index = 0
        val signal = DoubleArray(n) { k ->
            val t = times.first() + k/4.0
            while (index + 1 < times.lastIndex && times[index+1] < t) index++
            val fraction = (t-times[index])/(times[index+1]-times[index])
            clean[index] + fraction*(clean[index+1]-clean[index])
        }
        val center = signal.average()
        val xMean = (n-1)/2.0
        val slope = signal.indices.sumOf { (it-xMean)*(signal[it]-center) } / signal.indices.sumOf { (it-xMean).pow(2) }
        for (k in signal.indices) signal[k] = (signal[k]-center-slope*(k-xMean))*(0.5-0.5*cos(2*PI*k/(n-1)))
        val bins = (ceil(.10*n/4).toInt()..floor(.40*n/4).toInt()).map { bin ->
            val phase = 2*PI*bin/n
            val re = signal.indices.sumOf { signal[it]*cos(phase*it) }
            val im = signal.indices.sumOf { signal[it]*sin(phase*it) }
            bin to (re*re+im*im)
        }
        val median = bins.map { it.second }.sorted().let { it[it.size/2] }
        val peak = bins.maxByOrNull { it.second } ?: return null
        val total = bins.sumOf { it.second }
        return (peak.first*4.0/n*60).takeIf { peak.second > 0 && peak.second >= 3*median && peak.second >= 0.25*total }
    }
}
