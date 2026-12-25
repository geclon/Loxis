package com.gw7.netbridge.health.background

import java.util.Base64
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.measure.RespiratoryEstimator
import com.gw7.netbridge.health.sync.HealthRecord
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** Conceptual elapsed time only: no repeating alarms and no wakelock in the rest phase. */
internal data class DutyCycle(val activeMs:Long,val restMs:Long) {
    init { require(activeMs>0 && restMs>0) }
    fun remainingActive(elapsed:Long):Long {
        require(elapsed>=0); return (activeMs-elapsed%(activeMs+restMs)).coerceAtLeast(0)
    }
    fun toNextActive(elapsed:Long):Long {
        require(elapsed>=0); val phase=elapsed%(activeMs+restMs)
        return if(phase<activeMs) 0 else activeMs+restMs-phase
    }
}

private fun List<Double>.median():Double {
    val a=sorted(); val i=a.size/2
    return if(a.size%2==1) a[i] else (a[i-1]+a[i])/2
}

/** One observed capture window. Respiratory estimates use contiguous measured beat intervals.
 * Missing features are omitted. */
internal class OvernightWindow(private val window:Long,private val withRaw:Boolean,private val beatSensor:Boolean) {
    private var samsung = false
    private var first=Long.MAX_VALUE; private var last=Long.MIN_VALUE
    private val hr=ArrayList<Double>(); private val temp=ArrayList<Double>(); private val oxy=ArrayList<Double>()
    private val respiration = mutableListOf<Int?>()
    private val ibi=ArrayList<Double>(); private var prevIbi:Double?=null
    private var lastBeat=0L; private var diffs=0; private var sqDiff=0.0
    private var motionCount=0; private var motionMean=0.0; private var m2=0.0
    private val raw=ArrayList<IntArray>(); private val rawTime=ArrayList<Long>()
    private fun beat(t:Long,ms:Int?,ok:Boolean) {
        if(ms==null || ms !in 300..2000 || !ok || ibi.size>=1024 || t <= lastBeat) { prevIbi=null; respiration.add(null); return }
        val v=ms.toDouble()
        if(ibi.size>=5 && abs(v-ibi.takeLast(5).median())>0.25*ibi.takeLast(5).median()) { prevIbi=null; respiration.add(null); return }
        if (lastBeat > 0 && abs(t-lastBeat-ms)>100) { prevIbi=null; respiration.add(null) }
        respiration.add(ms)
        ibi.add(v)
        if(t-lastBeat in 0..2_500) prevIbi?.let { val d=v-it; sqDiff+=d*d; diffs++ }
        prevIbi=v; lastBeat=t
    }

    fun addBeat(t: Long, interval: Int?, source: SensorSource) {
        if (bucket(t) != window) return
        val before = ibi.size
        beat(t, interval, interval != null)
        if (ibi.size != before) { if (source == SensorSource.SAMSUNG) samsung = true; first = minOf(first,t); last = maxOf(last,t) }
    }

    fun add(s:SensorSample) {
        val t=s.timestampMs; if(t<0 || bucket(t)!=window) return
        fun i(n:Int)=s.values.getOrNull(n)?.intValue
        fun f(n:Int)=s.values.getOrNull(n)?.floatValue?.toDouble()?.takeIf { it.isFinite() }
        var accepted=false
        when(s.trackerType) {
            "HEART_RATE_CONTINUOUS","HEART_BEAT_CONTINUOUS" -> {
                if(i(2)!=1) { prevIbi=null; return }
                val bpm=i(0)
                if(bpm!=null && bpm in 20..250 && hr.size<2048) { hr.add(bpm.toDouble()); accepted=true }
                if(s.source == SensorSource.WEAR && (!beatSensor || s.trackerType=="HEART_BEAT_CONTINUOUS")) {
                    val n=i(3) ?: 0
                    if(n in 1..32 && s.values.size>=4+2*n) {
                        val old=ibi.size
                        for(k in 0 until n) beat(t,i(4+2*k),i(5+2*k)==0)
                        accepted=accepted || ibi.size>old
                    }
                }
            }
            "ACCELEROMETER_CONTINUOUS" -> {
                // Samsung axes use the documented integer scale; public axes already use SI.
                fun axis(n: Int) = if (s.source == SensorSource.SAMSUNG) i(n)?.takeIf { it in -16384..16384 }?.let { it * 9.81 / (16383.75 / 4.0) } else f(n)
                val x=axis(0) ?: return; val y=axis(1) ?: return; val z=axis(2) ?: return
                val mag=sqrt(x*x+y*y+z*z)
                if(mag<=200 && motionCount<65_536) {
                    motionCount++; val d=mag-motionMean; motionMean+=d/motionCount
                    m2+=d*(mag-motionMean); accepted=true
                }
            }
            "SKIN_TEMPERATURE_CONTINUOUS", "SKIN_TEMPERATURE_ON_DEMAND" -> {
                val v=f(0) ?: return
                if(i(2)==0 && v in 10.0..45.0 && temp.size<1024) { temp.add(v); accepted=true }
            }
            "SPO2_ON_DEMAND" -> {
                val v = com.gw7.netbridge.health.measure.SamsungMeasurements.terminal(s)?.get("percent") ?: return
                if (oxy.size < 64) { oxy.add(v); accepted = true }
            }
            "PPG_CONTINUOUS" -> {
                if(!withRaw || raw.size>=512 || i(1)!=0 || i(3)!=0 || i(5)!=0) return
                val g=i(0) ?: return; val r=i(2) ?: return; val ir=i(4) ?: return
                raw.add(intArrayOf(g,r,ir)); rawTime.add(t)
                if (s.source == SensorSource.SAMSUNG) samsung = true
            }
        }
        if(accepted) { if (s.source == SensorSource.SAMSUNG) samsung = true; first=minOf(first,t); last=maxOf(last,t) }
    }

    fun drainRaw(): List<HealthRecord> = buildList {
        raw.indices.sortedBy { rawTime[it] }.chunked(512).forEach { indexes ->
            val buf=ByteBuffer.allocate(indexes.size*20).order(ByteOrder.LITTLE_ENDIAN)
            indexes.forEach { j -> buf.putLong(rawTime[j]); raw[j].forEach { buf.putInt(it) } }
            val a=rawTime[indexes.first()]; val b=rawTime[indexes.last()]
            add(HealthRecord(stableId("ppg/$a/$b"),"ppg",a,b,
                mapOf("encodingVersion" to 1.0,"frames" to indexes.size.toDouble()),if (samsung) "samsung" else "wear","measured",
                Base64.getEncoder().encodeToString(buf.array())))
        }
        raw.clear(); rawTime.clear()
    }
    fun fullRaw() = raw.size >= 512
    fun records():List<HealthRecord> = buildList {
        val values=mutableMapOf<String,Double>()
        if(hr.isNotEmpty()) { values["hrMinBpm"]=hr.minOrNull()!!; values["hrMedianBpm"]=hr.median() }
        if(ibi.size>=20 && last-first>=20_000) {
            val mean=ibi.average()
            values["sdnnMs"]=sqrt(ibi.sumOf { (it-mean)*(it-mean) }/(ibi.size-1))
            if(diffs>=19) values["rmssdMs"]=sqrt(sqDiff/diffs)
        }
        RespiratoryEstimator.estimate(respiration)?.let { values["respiratoryEstimatePerMin"] = it }
        if(motionCount>=2) values["motionVariance"]=(m2/(motionCount-1)).coerceAtLeast(0.0)
        if(temp.isNotEmpty()) values["skinTempCelsius"]=temp.median()
        if(oxy.isNotEmpty()) { values["spo2Percent"]=oxy.median(); values["spo2MinPercent"]=oxy.min() }
        if(values.isNotEmpty()) add(HealthRecord(stableId("night/$first/$last"),"overnightWindow",first,last,
            values,if (samsung) "samsung" else "wear","measured"))
        addAll(drainRaw())
    }
}
