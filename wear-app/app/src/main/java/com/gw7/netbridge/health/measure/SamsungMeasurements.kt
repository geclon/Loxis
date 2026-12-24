package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.*

internal object SamsungMeasurements {
    fun intervals(sample: SensorSample): List<Int?> {
        val v = sample.values
        val count = v.getOrNull(3)?.intValue ?: return emptyList()
        if (count !in 0..512 || v.size < 4 + count * 2) return listOf(null)
        return List(count) { k -> v[4+2*k].intValue?.takeIf { it in 300..2000 && v[5+2*k].intValue == 0 } }
    }
    fun timedIntervals(batch: SensorBatch): List<Pair<Long, Int?>> {
        var endpoint = batch.samples.lastOrNull()?.timestampMs ?: return emptyList()
        val raw = batch.samples.flatMap { sample ->
            val count = sample.values.getOrNull(3)?.intValue ?: 0
            if (count !in 0..512 || sample.values.size < 4 + 2*count) listOf(null to null)
            else List(count) { k -> sample.values[4+2*k].intValue to sample.values[5+2*k].intValue }
        }
        val reversed = mutableListOf<Pair<Long,Int?>>()
        for ((interval,status) in raw.asReversed()) {
            if (interval == null || interval !in 300..2000) { reversed.add(endpoint to null); break }
            reversed.add(endpoint to interval.takeIf { status == 0 })
            endpoint -= interval
        }
        return reversed.asReversed()
    }
    fun terminal(sample: SensorSample): Map<String, Double>? {
        fun i(n: Int) = sample.values.getOrNull(n)?.intValue
        fun f(n: Int) = sample.values.getOrNull(n)?.floatValue?.toDouble()?.takeIf { it.isFinite() }
        return when (sample.trackerType) {
            HealthTrackers.SPO2_ON_DEMAND -> if (i(0) == 2 && i(1)?.let { it in 70..100 } == true) buildMap {
                put("percent", i(1)!!.toDouble()); i(2)?.takeIf { it in 20..250 }?.let { put("bpm",it.toDouble()) }; i(3)?.let { put("accuracy",it.toDouble()) }
            } else null
            HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND -> if (i(2) == 0 && f(0)?.let { it in 10.0..45.0 } == true) buildMap {
                put("celsius",f(0)!!); f(1)?.let { put("ambientCelsius",it) }
            } else null
            HealthTrackers.BIA_ON_DEMAND -> {
                if (i(0) != 0) return null
                val fields = listOf("bodyFatPercent", "bodyFatMassKg", "totalBodyWaterLiters", "skeletalMusclePercent", "skeletalMuscleMassKg", "bmrKcal", "fatFreePercent", "leanMassKg", "impedanceOhm", "impedanceDegrees")
                val values = listOf(1,2,3,4,5,6,7,8,10,11).map { f(it) ?: return null }
                if (values.take(9).any { it < 0 } || listOf(0,3,6).any { values[it] > 100 } || listOf(2,4,5,7,8).any { values[it] <= 0 }) return null
                fields.zip(values).toMap()
            }
            HealthTrackers.MFBIA_ON_DEMAND, HealthTrackers.MF_BIA_ON_DEMAND -> {
                if (i(8) != 0) return null
                buildMap { listOf(5,10,50,250).forEachIndexed { k, hz ->
                    put("impedance${hz}KOhm", f(k*2)?.takeIf { it > 0 } ?: return null)
                    put("impedance${hz}KDegrees", f(k*2+1) ?: return null)
                } }
            }
            HealthTrackers.SWEAT_LOSS -> if (i(1) == 0) f(0)?.takeIf { it > 0 }?.let { mapOf("sweatLossMl" to it) } else null
            else -> null
        }
    }
}

internal class EcgContactCollector {
    private var contact = false
    private var sequence: Int? = null
    private val points = mutableListOf<EcgTrace.Point>()
    fun add(sample: SensorSample) {
        val lead = sample.values.getOrNull(2)?.intValue ?: return reset()
        when (lead) {
            0 -> contact = true
            -1 -> Unit
            else -> return reset()
        }
        if (!contact) return
        if (lead != -1) {
            val seq = sample.values.getOrNull(3)?.intValue ?: return reset()
            if (seq !in 0..255) return reset()
            if (sequence?.let { (it + 1) % 256 != seq } == true) points.clear()
            sequence = seq
        }
        val mv = sample.values.firstOrNull()?.floatValue?.toDouble()?.takeIf { it.isFinite() } ?: return reset()
        val max = sample.values.getOrNull(4)?.floatValue
        val min = sample.values.getOrNull(5)?.floatValue
        if (max != null && min != null && max.isFinite() && min.isFinite() && max > min && (mv >= max || mv <= min)) return reset()
        if (points.lastOrNull()?.let { sample.timestampMs - it.timeMs !in 1..3 } == true) points.clear()
        points.add(EcgTrace.Point(sample.timestampMs, mv, true))
    }
    private fun reset() { contact = false; sequence = null; points.clear() }
    fun result(): EcgTrace.Result? = if (points.size >= 13_500) EcgTrace.process(points.take(13_500), 500, 25) else null
}
