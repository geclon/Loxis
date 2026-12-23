package com.gw7.netbridge.health.background

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile

/** User-visible bounded capture. Sensor flows (and hence listeners) are cancelled between cycles.
 * Health Services does the idle sleep detection; no always-on movement polling. */
class OvernightService : Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var runner:Job?=null
    private var stopping=false
    override fun onBind(intent:Intent?):IBinder?=null

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val notifications=getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL,"Loxis Health",NotificationManager.IMPORTANCE_LOW))
        val stop=PendingIntent.getService(this,410,Intent(this,OvernightService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification=Notification.Builder(this,CHANNEL).setContentTitle("Loxis Health")
            .setContentText("Overnight monitoring is on").setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .addAction(Notification.Action.Builder(null,"Pause for 12 hours",stop).build()).build()
        try { startForeground(NOTIFICATION,notification) } catch(_:RuntimeException) {
            stopSelf(); return START_NOT_STICKY
        }
        running=true
        if(intent?.action==STOP && !stopping) {
            stopping=true
            val prev=runner; runner=null; prev?.cancel()
            scope.launch {
                try { HealthRecordStore(this@OvernightService).pauseNight(System.currentTimeMillis()+12*60*60_000L) }
                finally { stopSelf() }
            }
        } else if(!stopping && runner?.isActive!=true) {
            runner=scope.launch {
                try { withContext(Dispatchers.Default) { monitor() } }
                catch(e:CancellationException){ throw e }
                catch(_:Exception) { /* stop on storage, provider, or permission errors */ }
                finally { if(!stopping) stopSelf() }
            }
        }
        return START_NOT_STICKY
    }
    private suspend fun monitor() {
        val store=HealthRecordStore(this)
        val start=SystemClock.elapsedRealtime()
        val client=HealthPlatformClient(this)
        while(currentCoroutineContext().isActive && SystemClock.elapsedRealtime()-start < 12*60*60_000L) {
            val config=store.settings()
            if(!HealthBackground.shouldRun(this,config,store,System.currentTimeMillis())) return
            val cycle=DutyCycle(config.activeMinutes*60_000L,config.restMinutes*60_000L)
            val elapsed=SystemClock.elapsedRealtime()-start
            val rest=cycle.toNextActive(elapsed)
            if(rest>0) { delay(rest); continue }
            val caps=client.getSupportedHealthTrackerTypes()
            val wanted=listOf("HEART_RATE_CONTINUOUS","HEART_BEAT_CONTINUOUS","ACCELEROMETER_CONTINUOUS",
                "SKIN_TEMPERATURE_CONTINUOUS","SPO2_ON_DEMAND") + if(config.rawPpg) listOf("PPG_CONTINUOUS") else emptyList()
            val available=wanted.filter { it in caps }
            if(available.isEmpty()) return
            val duration=cycle.remainingActive(SystemClock.elapsedRealtime()-start)
            if(duration<=0) continue
            val beganElapsed=SystemClock.elapsedRealtime()
            val started=System.currentTimeMillis()
            val windows=mutableMapOf<Long,OvernightWindow>()
            // Keep a hard timeout at the OS level even if delivery or cancellation stalls.
            val lock=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Loxis:HealthWindow")
            try {
                lock.acquire(duration+2000)
                withTimeoutOrNull(duration) {
                    coroutineScope {
                        available.forEach { tracker -> launch {
                            // Stop an on-demand oxygen listener at its first valid outcome instead of
                            // restarting it over the whole active phase.
                            client.samples(tracker).takeWhile { sample ->
                                val t=sample.timestampMs
                                if(t in started..(System.currentTimeMillis()+1000) && t-started<=duration+1000) {
                                    synchronized(windows) { windows.getOrPut(bucket(t)) {
                                        OvernightWindow(bucket(t),config.rawPpg,"HEART_BEAT_CONTINUOUS" in available)
                                    }.add(sample) }
                                }
                                !(tracker=="SPO2_ON_DEMAND" && sample.values.getOrNull(0)?.intValue==2 &&
                                    (sample.values.getOrNull(1)?.intValue ?: 0) in 70..100)
                            }.collect()
                        } }
                    }
                }
            } finally { if(lock.isHeld) lock.release() }
            val records=synchronized(windows) { windows.values.flatMap { it.records() } }
            if(!HealthBackground.shouldRun(this,store.settings(),store,System.currentTimeMillis())) return
            for(record in records) if(!store.append(record)) return
            // Even providers which complete immediately must not trigger a tight restart loop.
            val spent=SystemClock.elapsedRealtime()-beganElapsed
            if(spent<duration) delay(duration-spent)
        }
    }
    override fun onDestroy() { running=false; stopping=true; scope.cancel(); stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy() }
    companion object { @Volatile internal var running:Boolean=false; private set
        private const val CHANNEL="loxis_health_overnight"; private const val STOP="loxis.health.PAUSE_NIGHT"; private const val NOTIFICATION=0x4c4800 }
}
