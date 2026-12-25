package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.*

internal object SamsungMeasurements {
    // SemHrSensorParam.Accuracy.NORMAL is 0. ERROR (-1) and missing (500)
    // both break adjacency, even if the corresponding interval looks plausible.
    private const val NORMAL_IBI = 0
    private fun pairs(sample: SensorSample): List<Pair<Int?, Int?>> {
        val v = sample.values
        val status = v.getOrNull(2)?.intValue
        if (v.size < 4 || (status != 1 && status != 0)) return emptyList()
        val count = (v[3].intValue ?: 0).coerceIn(0, (v.size - 4) / 2)
        return List(count) { k -> v[4+2*k].intValue to v[5+2*k].intValue }
    }
    fun intervals(sample: SensorSample) = pairs(sample).map { (ibi, accuracy) ->
        ibi?.takeIf { it in 300..2000 && accuracy == NORMAL_IBI }
    }
    fun timedIntervals(batch: SensorBatch): List<Pair<Long, Int?>> {
        var endpoint = batch.samples.lastOrNull()?.timestampMs ?: return emptyList()
        val raw = batch.samples.flatMap(::pairs)
        val reversed = mutableListOf<Pair<Long,Int?>>()
        for ((interval,status) in raw.asReversed()) {
            if (interval == null || interval !in 300..2000) { reversed.add(endpoint to null); break }
            reversed.add(endpoint to interval.takeIf { status == NORMAL_IBI })
            endpoint -= interval
        }
        return reversed.asReversed()
    }
    fun bodyFraction(sample: SensorSample): Float? {
        val raw = sample.values.getOrNull(9)?.floatValue?.takeIf { it in 0f..100f } ?: return null
        return if (raw <= 1f) raw else raw / 100f
    }

    private fun bodyStatus(sample: SensorSample) =
        sample.values.getOrNull(if (sample.trackerType == HealthTrackers.BIA_ON_DEMAND) 0 else 8)?.intValue

    // Contact-quality screen for the terminal BIA packet; not a clinical classification.
    private fun plausibleBodyContact(sample: SensorSample): Boolean {
        fun value(index: Int) = sample.values.getOrNull(index)?.floatValue?.toDouble() ?: Double.NaN
        return value(10) in 100.0..5000.0 && value(11) in -5.0..25.0 && value(1) in 2.0..75.0
    }

    fun bodyHint(sample: SensorSample): String = when (bodyStatus(sample)) {
        0 -> if (sample.trackerType == HealthTrackers.BIA_ON_DEMAND &&
            (bodyFraction(sample) ?: 0f) >= .99f && !plausibleBodyContact(sample))
            "Check finger and wrist contact, then try again" else "Hold still with arms apart"
        4, 10 -> "Snug the strap against your wrist"
        7, 8, 9 -> "Rest one finger on each button"
        11 -> "Moisten dry fingertips slightly"
        14 -> "Keep your hands apart"
        15 -> "Touch the buttons only, not the case"
        13, 17 -> "Keep arms off your sides and hold still"
        18 -> "Check your profile and retry"
        else -> "Check wrist and finger contact"
    }

    // Public SweatLossSet.STATUS: a failed estimate is feedback, never a measurement.
    fun sweatIssue(sample: SensorSample): String? {
        if (sample.trackerType != HealthTrackers.SWEAT_LOSS) return null
        val status = sample.values.getOrNull(1)?.intValue ?: return "Missing sweat estimate status. Nothing was saved."
        return when {
            status == 0 -> null
            status == -4 -> "Another app took over the sweat tracker. End its workout before retrying."
            status < 0 -> "The watch could not read the run. Check wrist contact and try again."
            status and 1 != 0 -> "The watch recorded less than 5 minutes of running."
            status and 2 != 0 -> "The watch did not record enough running distance or activity for an estimate."
            status and 4 != 0 -> "The sweat estimate was below the watch's 100 mL reporting threshold."
            status and 8 != 0 -> "Too many heart rate readings were missing. Check wrist contact before the next run."
            status and 16 != 0 -> "Too many cadence readings were missing during the run."
            status and 32 != 0 -> "The sweat tracker did not initialize. End other workouts and try again."
            status and 64 != 0 -> "Average cadence did not meet the watch's running threshold."
            else -> "The watch could not estimate sweat loss for this run."
        }
    }

    fun terminal(sample: SensorSample): Map<String, Double>? {
        fun i(n: Int) = sample.values.getOrNull(n)?.intValue
        fun f(n: Int) = sample.values.getOrNull(n)?.floatValue?.toDouble()?.takeIf { it.isFinite() }
        return when (sample.trackerType) {
            HealthTrackers.SPO2_ON_DEMAND -> {
                val status = i(0)
                val percent = i(1)
                val bpm = i(2)
                val accuracy = i(3)
                if (status != 2 || percent == null || percent !in 70..100) return null
                // Reject explicit error accuracy or severely low (<85%) readings without a locked heart rate.
                if (accuracy != null && accuracy < 0) return null
                if (percent < 85 && bpm != null && bpm !in 20..250) return null
                buildMap {
                    put("percent", percent.toDouble())
                    bpm?.takeIf { it in 20..250 }?.let { put("bpm", it.toDouble()) }
                    accuracy?.let { put("accuracy", it.toDouble()) }
                }
            }
            HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS, HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND -> if (i(2) == 0 && f(0)?.let { it in 10.0..45.0 } == true) buildMap {
                put("celsius",f(0)!!); f(1)?.let { put("ambientCelsius",it) }
            } else null
            HealthTrackers.BIA_ON_DEMAND -> {
                if (bodyStatus(sample) != 0 || (bodyFraction(sample) ?: return null) < .99f) return null
                if (!plausibleBodyContact(sample)) return null
                val fields = listOf("bodyFatPercent", "bodyFatMassKg", "totalBodyWaterLiters", "skeletalMusclePercent", "skeletalMuscleMassKg", "bmrKcal", "fatFreePercent", "leanMassKg", "impedanceOhm", "impedanceDegrees")
                val values = listOf(1,2,3,4,5,6,7,8,10,11).map { f(it) ?: return null }
                if (values.take(9).any { it < 0 } || listOf(0,3,6).any { values[it] > 100 } || listOf(2,4,5,7,8).any { values[it] <= 0 }) return null
                fields.zip(values).toMap()
            }
            HealthTrackers.MFBIA_ON_DEMAND, HealthTrackers.MF_BIA_ON_DEMAND -> {
                if (bodyStatus(sample) != 0 || (bodyFraction(sample) ?: return null) < .99f) return null
                buildMap { listOf(5,10,50,250).forEachIndexed { k, hz ->
                    put("impedance${hz}KOhm", f(k*2)?.takeIf { it > 0 } ?: return null)
                    put("impedance${hz}KDegrees", f(k*2+1) ?: return null)
                } }
            }
            HealthTrackers.SWEAT_LOSS -> if (i(1) == 0) f(0)?.takeIf { it >= 100.0 }?.let { mapOf("sweatLossMl" to it) } else null
            else -> null
        }
    }
}

/** Reconstructs contiguous beat timestamps from real Samsung HEART_RATE_CONTINUOUS reports.
 * Never fabricates IBIs from BPM or bridges across bad accuracy, missing beats, or gaps > 2 s. */
internal class SamsungBeatSequencer {
    private var lastBeatTime: Long? = null
    private var lastReportTime: Long? = null

    fun process(sample: SensorSample): List<Pair<Long, Int>> {
        if (sample.source != SensorSource.SAMSUNG || sample.trackerType != HealthTrackers.HEART_RATE_CONTINUOUS) {
            return emptyList()
        }
        val v = sample.values
        if (v.size < 4) { breakChain(); return emptyList() }
        val reportTs = sample.timestampMs
        val prevReport = lastReportTime
        if (prevReport != null && reportTs < prevReport) return emptyList()
        if (prevReport != null && reportTs - prevReport > MAX_REPORT_GAP_MS) lastBeatTime = null
        lastReportTime = reportTs

        val flag = v[2].intValue ?: run { breakChain(); return emptyList() }
        if (flag != 0 && flag != 1) { breakChain(); return emptyList() }

        val count = (v[3].intValue ?: 0).coerceIn(0, (v.size - 4) / 2)
        if (count == 0) { lastBeatTime = null; return emptyList() }
        val pairs = List(count) { k -> v[4 + 2 * k].intValue to v[5 + 2 * k].intValue }

        val hasInvalid = pairs.any { (ibi, acc) -> ibi == null || ibi !in 300..2000 || acc != NORMAL_IBI }
        val prevBeat = lastBeatTime
        if (!hasInvalid && prevBeat != null) {
            val valid = pairs.map { (ibi, _) -> requireNotNull(ibi) }
            val stepped = ArrayList<Pair<Long, Int>>(valid.size)
            var t = prevBeat
            for (ibi in valid) {
                t += ibi
                stepped.add(t to ibi)
            }
            if (t <= reportTs && reportTs - t <= MAX_DRIFT_MS) {
                lastBeatTime = t
                return stepped
            }
        }

        // Back-project valid beats from reportTs. Any invalid beat breaks the chain;
        // beats before an un-timed invalid beat (outside 300..2000) are not assigned guessed times.
        val out = ArrayList<Pair<Long, Int>>(pairs.size)
        var cursor = reportTs
        var sawBreak = false
        for (i in pairs.indices.reversed()) {
            val (ibi, acc) = pairs[i]
            if (ibi == null || ibi !in 300..2000) {
                sawBreak = true
                break
            }
            if (acc != NORMAL_IBI) {
                sawBreak = true
                cursor -= ibi
                continue
            }
            out.add(cursor to ibi)
            cursor -= ibi
        }
        out.reverse()
        lastBeatTime = if (pairs.last().let { (ibi, acc) -> ibi != null && ibi in 300..2000 && acc == NORMAL_IBI }) {
            reportTs
        } else {
            null
        }
        if (sawBreak && out.isEmpty()) lastBeatTime = null
        return out
    }

    private fun breakChain() {
        lastBeatTime = null
    }

    companion object {
        private const val NORMAL_IBI = 0
        private const val MAX_REPORT_GAP_MS = 2_000L
        private const val MAX_DRIFT_MS = 1_500L
    }
}

internal class EcgContactCollector {
    var contact = false
        private set
    private val points = ArrayList<EcgTrace.Point>(15_000)
    val count get() = points.size
    private var packet = -1L
    private var gapMs = 0L

    fun add(sample: SensorSample) {
        val lead = sample.values.getOrNull(2)?.intValue ?: return
        if (lead > 0) {
            contact = false
            points.clear()
            gapMs = 0
            packet = -1
            return
        }
        if (lead == 0) contact = true
        if (!contact || count >= 15_000) return
        val mv = sample.values.firstOrNull()?.floatValue?.takeIf { it.isFinite() } ?: return
        val max = sample.values.getOrNull(4)?.floatValue
        val min = sample.values.getOrNull(5)?.floatValue
        if (max != null && min != null && max != -1f && max.isFinite() && min.isFinite() &&
            max > min && (mv >= max || mv <= min)) return

        // Sequence numbers wrap and may skip. Anchor each new packet, then step at 500 Hz.
        val next = points.lastOrNull()?.timeMs?.plus(2) ?: sample.timestampMs
        val time = if (sample.timestampMs > packet) maxOf(next, sample.timestampMs) else next
        packet = maxOf(packet, sample.timestampMs)
        gapMs += time - next
        points.add(EcgTrace.Point(time, mv.toDouble(), true))
    }
    fun result(): EcgTrace.Result? {
        if (count < 13_500 || gapMs > 100) return null
        // Retain measured voltages only. Remove bounded packet jitter on the fixed-rate export grid.
        val start = points[count - 13_500].timeMs
        val grid = points.takeLast(13_500).mapIndexed { i, point -> point.copy(timeMs = start + i * 2L) }
        return EcgTrace.process(grid, 500, 25)
    }
}
