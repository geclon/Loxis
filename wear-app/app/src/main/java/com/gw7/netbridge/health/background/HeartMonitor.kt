package com.gw7.netbridge.health.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.measure.Intervals
import com.gw7.netbridge.health.measure.SamsungMeasurements
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Three-axis variance, including changes of orientation. Missing samples never imply rest. */
internal class WristMotion {
    private val mean = DoubleArray(3)
    private var sum = 0.0
    private var count = 0
    fun add(axes: List<SensorValue>) {
        if (axes.size != 3 || axes.any { it.floatValue?.isFinite() != true }) return
        count++
        for (i in mean.indices) {
            val value = axes[i].floatValue!!.toDouble()
            val delta = value - mean[i]
            mean[i] += delta/count
            sum += delta*(value - mean[i])
        }
    }
    fun still() = count >= 8 && sum/(count-1) < 0.12 && mean.sumOf { it*it } in 64.0..144.0
}

internal suspend fun stillWrist(c: Context): Boolean {
    val motion = WristMotion()
    return try {
        withTimeoutOrNull(4000) {
            PublicSensorClient(c).samples(HealthTrackers.ACCELEROMETER_CONTINUOUS).take(12).collect { motion.add(it.values) }
            motion.still()
        } == true
    } catch (_: HealthClientException) { false }
}

internal class RestAlert(private val settings: HealthSettings) {
    private var start = 0L
    private var last = -1L
    private var fired = false
    fun motion(time: Long, still: Boolean) {
        if (!still || time - last !in 1..5000) { start = time; fired = false }
        last = time
    }
    fun check(time: Long, bpm: Int): Boolean {
        if (!settings.alerts || last < 0 || time-last !in 0..35_000 || last-start < 600_000) return false
        val outside = (settings.highAlert && bpm >= settings.highBpm) || (settings.lowAlert && bpm <= settings.lowBpm)
        if (!outside) fired = false
        if (!outside || fired) return false
        fired = true
        return true
    }
}

internal class HeartMonitor(private val context: Context, private val store: HealthRecordStore, private val settings: HealthSettings) {
    private val client = HealthPlatformClient(context)
    private val alerts = RestAlert(settings)

    suspend fun stillWindow() {
        if (HealthBackground.manual.value || !stillWrist(context) || HealthBackground.manual.value || powerPaused(context)) return
        val stress = settings.stressMode == StressMode.CONTINUOUS
        withTimeoutOrNull(if (stress) 75_000 else 20_000) { collectHeart(single = true) }
    }

    suspend fun continuous() = coroutineScope {
        if (settings.alerts) launch {
            var motion = WristMotion()
            var n = 0
            try {
                PublicSensorClient(context).samples(HealthTrackers.ACCELEROMETER_CONTINUOUS, batchUs = 30_000_000).collect {
                    motion.add(it.values)
                    if (++n == 12) {
                        synchronized(alerts) { alerts.motion(it.timestampMs, motion.still()) }
                        motion = WristMotion()
                        n = 0
                    }
                }
            } catch (_: HealthClientException) { /* No rest evidence, no alerts. */ }
        }
        collectHeart(single = false)
    }

    private suspend fun collectHeart(single: Boolean) {
        val started = System.currentTimeMillis()
        val stress = settings.stressMode == StressMode.CONTINUOUS
        val hr = settings.heartRateMode != HeartRateMode.MANUAL_ONLY
        val tracker = HealthTrackers.HEART_RATE_CONTINUOUS
        val caps = client.capabilities()
        val type = if (stress && tracker !in caps.samsung && !hr) HealthTrackers.HEART_BEAT_CONTINUOUS else tracker
        val beats = mutableListOf<Int?>()
        val pulses = mutableListOf<Int>()
        var window = started
        var last = -1L
        var nextPowerCheck = started
        if (HealthBackground.manual.value) return
        client.batchesResolved(caps, type).takeWhile { batch ->
            if (HealthBackground.manual.value) return@takeWhile false
            val now = System.currentTimeMillis()
            if (now >= nextPowerCheck) {
                if (powerPaused(context) || !HealthPermissions.backgroundAllowedFor(context,type,batch.source)) return@takeWhile false
                nextPowerCheck = now + 5000
            }
            for (sample in batch.samples) {
                val t = sample.timestampMs
                if (t !in started-5000..now+5000 || t <= last) continue
                if (last >= 0 && t-last > 5000) beats.add(null)
                last = t
                if (sample.values.getOrNull(2)?.intValue != 1) { if (beats.isNotEmpty()) beats.add(null); continue }
                val bpm = sample.values.firstOrNull()?.intValue?.takeIf { it in 20..250 }
                if (hr && bpm != null && pulses.size < 512) {
                    pulses.add(bpm)
                    if (synchronized(alerts) { alerts.check(t,bpm) }) notifyAlert(bpm)
                }
                if (stress && beats.size < 512) beats.addAll(SamsungMeasurements.intervals(sample))
            }
            val end = minOf(now,last)
            if (end-window < (if (single && !stress) 15_000 else 60_000)) return@takeWhile true
            val source = batch.source.name.lowercase()
            if (pulses.size >= 3) {
                pulses.sort()
                val record = HealthRecord(stableId("monitor/hr/$window"),"heartRate",window,end,
                    mapOf("bpm" to pulses[pulses.size/2].toDouble()),source,"measured")
                if (!store.append(record,settings)) return@takeWhile false
            }
            if (stress) Intervals.analyze(beats)?.let {
                val record = HealthRecord(stableId("monitor/stress/$window"), "stress", window,end,
                    mapOf("sdnnMs" to it.sdnnMs,"rmssdMs" to it.rmssdMs),source,"unknown")
                if (!store.append(store.stressWithBaseline(record),settings)) return@takeWhile false
            }
            window = end
            pulses.clear()
            beats.clear()
            !single
        }.collect()
    }

    private fun notifyAlert(bpm: Int) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = "loxis_resting_hr"
        manager.createNotificationChannel(NotificationChannel(channel,"Resting heart rate",NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(0x4c4801,Notification.Builder(context,channel).setContentTitle("Resting heart rate · $bpm bpm")
            .setContentText("Outside your chosen range. Wellness information only.")
            .setVisibility(Notification.VISIBILITY_PRIVATE).setSmallIcon(android.R.drawable.ic_dialog_info).build())
    }
}
