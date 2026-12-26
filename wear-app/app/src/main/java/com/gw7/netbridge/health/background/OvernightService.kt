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
import com.gw7.netbridge.health.sync.HealthWatchSync
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import com.gw7.netbridge.health.ipc.*
import android.content.BroadcastReceiver
import android.content.IntentFilter
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.measure.SamsungMeasurements

/** Corroborated automatic wake detector. Enforces >= 60 epochs (30 min) minimum,
 * distinct unlocked screen-on sessions, safe midnight step re-baselining, and
 * rejects isolated motion or locked 20s notification glances. */
internal class WakeDetector(
    private val minEpochs: Int = 60,
    private val screenHoldMs: Long = 20_000L,
    private val windowMs: Long = 180_000L,
    private val stepDeltaThreshold: Int = 15,
    private val highMotionThreshold: Double = 0.25,
    private val highMotionEpochsRequired: Int = 3,
) {
    private var capturedEpochs = 0
    private var baselineSteps: Int? = null
    private var screenOnAt: Long? = null
    private var lastScreenOnAt: Long = -1L
    private var unlockedThisScreenOn = false
    private val unlockedSessions = ArrayDeque<Long>()
    private var highMotionStreak = 0

    fun reset(initialSteps: Int? = null) {
        capturedEpochs = 0
        baselineSteps = initialSteps
        screenOnAt = null
        lastScreenOnAt = -1L
        unlockedThisScreenOn = false
        unlockedSessions.clear()
        highMotionStreak = 0
    }

    fun onScreenOn(nowElapsed: Long) {
        screenOnAt = nowElapsed
        lastScreenOnAt = nowElapsed
        unlockedThisScreenOn = false
    }

    fun onScreenOff() {
        screenOnAt = null
        unlockedThisScreenOn = false
    }

    /** Returns true when unlocked session triggers wake (>= 2 distinct unlocked sessions in 3 min,
     * sustained >= 20s unlocked hold, or >= 3 high-motion epochs corroborated by this unlock). */
    fun onUserPresent(nowElapsed: Long): Boolean {
        val started = screenOnAt ?: return false
        if (unlockedThisScreenOn) return false
        unlockedThisScreenOn = true
        unlockedSessions.addLast(nowElapsed)
        while (unlockedSessions.isNotEmpty() && nowElapsed - unlockedSessions.first() > windowMs) {
            unlockedSessions.removeFirst()
        }
        if (capturedEpochs < minEpochs) return false
        return unlockedSessions.size >= 2 ||
            (nowElapsed - started >= screenHoldMs) ||
            highMotionStreak >= highMotionEpochsRequired
    }

    /** Called when screen stays on for screenHoldMs; wakes only if unlocked during this screen-on. */
    fun onScreenHoldElapsed(startedAt: Long): Boolean =
        capturedEpochs >= minEpochs && screenOnAt == startedAt && unlockedThisScreenOn

    /** Returns true if sustained high motion (>= 3 epochs) is corroborated by a recent screen-on. */
    fun onEpoch(count: Int, motionVariance: Double?, nowElapsed: Long): Boolean {
        capturedEpochs = count
        if (motionVariance != null) {
            if (motionVariance >= highMotionThreshold) highMotionStreak++ else highMotionStreak = 0
        }
        if (capturedEpochs < minEpochs || highMotionStreak < highMotionEpochsRequired) return false
        return lastScreenOnAt >= 0L && nowElapsed - lastScreenOnAt <= windowMs
    }

    /** Midnight-safe step check: re-baselines lazily if baseline is null or counter decreased. */
    fun onSteps(currentSteps: Int?, epochs: Int = capturedEpochs): Boolean {
        capturedEpochs = maxOf(capturedEpochs, epochs)
        val current = currentSteps ?: return false
        val base = baselineSteps
        if (base == null || current < base) {
            baselineSteps = current
            return false
        }
        return capturedEpochs >= minEpochs && (current - base) >= stepDeltaThreshold
    }
}

/** User-visible bounded capture. Sensor flows (and hence listeners) are cancelled between cycles.
 * Health Services does the idle sleep detection; no always-on movement polling. */
class OvernightService : Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var runner:Job?=null
    private var stopping=false
    private var gracefulStopJob: Job? = null
    @Volatile private var userOrPowerStop=false
    @Volatile private var lowBatteryStop=false
    @Volatile private var manualWake=false
    @Volatile private var autoWakeTriggered=false
    @Volatile private var sleepV2Active=false
    private val wakeDetector = WakeDetector()
    private val wakeLock = Any()
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)
    private var screenOnJob: Job? = null
    private val night = MutableStateFlow(false)

    private fun requestGracefulExit(timeoutMs: Long = 3_500L) {
        wakeChannel.trySend(Unit)
        if (runner?.isActive != true) { stopSelf(); return }
        if (gracefulStopJob?.isActive == true) return
        gracefulStopJob = scope.launch {
            delay(timeoutMs)
            runner?.cancel()
            stopSelf()
        }
    }

    private fun triggerAutoWake() {
        if (autoWakeTriggered || manualWake || userOrPowerStop) return
        autoWakeTriggered = true
        wakeChannel.trySend(Unit)
        scope.launch(Dispatchers.IO) {
            runCatching {
                val now = System.currentTimeMillis()
                HealthRecordStore(this@OvernightService).activity(now, false, now)
            }
        }
        requestGracefulExit()
    }

    private val power = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED, Intent.ACTION_BATTERY_CHANGED -> {
                    if (powerPaused(context)) {
                        if (sleepV2Active) {
                            lowBatteryStop = true
                            requestGracefulExit()
                        } else {
                            userOrPowerStop = true
                            runner?.cancel()
                            stopSelf()
                        }
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (!sleepV2Active) return
                    val nowElapsed = SystemClock.elapsedRealtime()
                    synchronized(wakeLock) { wakeDetector.onScreenOn(nowElapsed) }
                    screenOnJob?.cancel()
                    screenOnJob = scope.launch {
                        delay(20_000L)
                        val shouldWake = synchronized(wakeLock) { sleepV2Active && wakeDetector.onScreenHoldElapsed(nowElapsed) }
                        if (shouldWake) triggerAutoWake()
                    }
                    scope.launch(Dispatchers.IO) { checkStepWake(-1) }
                }
                Intent.ACTION_USER_PRESENT -> {
                    if (!sleepV2Active) return
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val shouldWake = synchronized(wakeLock) { wakeDetector.onUserPresent(nowElapsed) }
                    if (shouldWake) {
                        triggerAutoWake()
                        return
                    }
                    scope.launch(Dispatchers.IO) { checkStepWake(-1) }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    synchronized(wakeLock) { wakeDetector.onScreenOff() }
                    screenOnJob?.cancel()
                    screenOnJob = null
                }
            }
        }
    }

    private suspend fun checkStepWake(epochs: Int) {
        if (autoWakeTriggered || manualWake || userOrPowerStop) return
        runCatching {
            val app = applicationContext
            if (HealthBackground.activityGranted(app)) {
                HealthBackground.flushPassive(app)
                val current = HealthRecordStore(app).observedStepsToday()
                val shouldWake = synchronized(wakeLock) {
                    if (epochs >= 0) wakeDetector.onSteps(current, epochs) else wakeDetector.onSteps(current)
                }
                if (shouldWake) triggerAutoWake()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        registerReceiver(power, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED).apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        })
    }
    override fun onBind(intent:Intent?):IBinder?=null

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val action = intent?.action
        if (action == STOP) userOrPowerStop=true
        if (action == ACTION_WAKE_NOW) {
            manualWake = true
            wakeChannel.trySend(Unit)
            scope.launch(Dispatchers.IO) {
                runCatching {
                    val now = System.currentTimeMillis()
                    HealthRecordStore(this@OvernightService).activity(now, false, now)
                }
            }
            requestGracefulExit()
            return START_NOT_STICKY
        }
        night.value = intent?.getBooleanExtra("night",false) == true
        val notifications=getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL,"Loxis Health",NotificationManager.IMPORTANCE_LOW))
        val wakeIntent = PendingIntent.getService(this, 411, Intent(this, OvernightService::class.java).setAction(ACTION_WAKE_NOW),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop=PendingIntent.getService(this,410,Intent(this,OvernightService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder = Notification.Builder(this,CHANNEL).setContentTitle("Loxis Health")
            .setContentText(if (night.value) "Sleep tracking is on" else "Continuous heart rate is on").setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setSmallIcon(android.R.drawable.ic_menu_recent_history)
        if (night.value) {
            builder.addAction(Notification.Action.Builder(null, "I'm awake", wakeIntent).build())
        }
        val notification = builder.addAction(Notification.Action.Builder(null,"Pause for 12 hours",stop).build()).build()
        try { startForeground(NOTIFICATION,notification) } catch(_:RuntimeException) {
            stopSelf(); return START_NOT_STICKY
        }
        running=true
        sleeping=night.value
        if(action==STOP && !stopping) {
            stopping=true
            val prev=runner; runner=null; prev?.cancel()
            scope.launch {
                try { HealthRecordStore(this@OvernightService).pauseNight(System.currentTimeMillis()+12*60*60_000L) }
                finally { stopSelf() }
            }
        } else if(!stopping && runner?.isActive!=true) {
            runner=scope.launch {
                try {
                    withContext(Dispatchers.Default) {
                        val store = HealthRecordStore(this@OvernightService)
                        combine(HealthBackground.manual, night) { manual, asleep -> manual to asleep }
                            .collectLatest { (manual, asleep) ->
                                if (!manual) HealthBackground.backgroundSession {
                                    val config = store.settings()
                                    if (!powerPaused(this@OvernightService) && !store.paused(System.currentTimeMillis())) {
                                        if (asleep) monitor()
                                        else if (config.continuous) HeartMonitor(this@OvernightService,store,config).continuous()
                                    }
                                    if (!HealthBackground.manual.value) stopSelf()
                                }
                            }
                    }
                }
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
        val settings = store.settings()
        if (settings.sleepV2) {
            // V2 never falls through to raw/legacy routes; after natural wake run throttled SpO2/temp spots if due.
            sleepV2Active = true
            sleeping = true
            val initialSteps = runCatching { store.observedStepsToday() }.getOrNull()
            synchronized(wakeLock) { wakeDetector.reset(initialSteps) }
            try {
                SleepV2Capture(
                    context = this,
                    store = store,
                    client = client,
                    config = settings,
                    stopRequested = { userOrPowerStop },
                    gracefulStopRequested = { lowBatteryStop || manualWake || autoWakeTriggered },
                    wakeChannel = wakeChannel,
                    onEpochCaptured = { count, variance ->
                        val shouldWake = synchronized(wakeLock) {
                            wakeDetector.onEpoch(count, variance, SystemClock.elapsedRealtime())
                        }
                        if (shouldWake) triggerAutoWake()
                    },
                    onCheckStepWake = ::checkStepWake,
                ).run()
            } finally {
                sleepV2Active = false
            }
            if (!userOrPowerStop && !lowBatteryStop && !HealthBackground.manual.value && !powerPaused(this) &&
                !store.paused(System.currentTimeMillis()) && store.settings() == settings) {
                HeartMonitor(this, store, settings).capturePeriodicSpots(checkStillForSpo2 = true)
            }
            return
        }
        while(currentCoroutineContext().isActive && !HealthBackground.manual.value && SystemClock.elapsedRealtime()-start < 12*60*60_000L) {
            val config=store.settings()
            if(config.sleepV2 || !HealthBackground.shouldRun(this,config,store,System.currentTimeMillis())) return
            val cycle=DutyCycle(120_000L,780_000L)
            val elapsed=SystemClock.elapsedRealtime()-start
            val rest=cycle.toNextActive(elapsed)
            if(rest>0) { delay(rest); continue }
            val capabilities=client.capabilities()
            val caps=capabilities.all
            val wanted = buildList {
                add(HealthTrackers.HEART_RATE_CONTINUOUS)
                if (HealthTrackers.HEART_RATE_CONTINUOUS !in capabilities.samsung) add(HealthTrackers.HEART_BEAT_CONTINUOUS)
                add(HealthTrackers.ACCELEROMETER_CONTINUOUS)
                if (config.sleepSkinTemp) add(HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS)
                if (config.rawPpg) add(HealthTrackers.PPG_CONTINUOUS)
            }
            fun permitted(tracker: String) = tracker in caps && HealthPermissions.backgroundAllowedFor(
                this,tracker,if (tracker in capabilities.samsung) SensorSource.SAMSUNG else SensorSource.WEAR)
            val available = wanted.filter(::permitted)
            val oxygen = config.sleepSpo2 && permitted(HealthTrackers.SPO2_ON_DEMAND)
            val temperature = config.sleepSkinTemp && HealthTrackers.SKIN_TEMPERATURE_CONTINUOUS !in available &&
                permitted(HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND)
            if (available.isEmpty() && !oxygen && !temperature) return
            val duration=cycle.remainingActive(SystemClock.elapsedRealtime()-start)
            if(duration<=0) continue
            val beganElapsed=SystemClock.elapsedRealtime()
            val started=System.currentTimeMillis()
            val windows=mutableMapOf<Long,OvernightWindow>()
            // Keep a hard timeout at the OS level even if delivery or cancellation stalls.
            val lock=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"Loxis:HealthWindow")
            try {
                lock.acquire(duration+65_000)
                coroutineScope {
                    var lastSamsungBeat = 0L
                    val jobs = available.map { tracker -> launch {
                        if (HealthBackground.manual.value) return@launch
                        client.batchesResolved(capabilities,tracker).takeWhile { !HealthBackground.manual.value }.collect { batch ->
                            if (!com.gw7.netbridge.health.ipc.HealthPermissions.backgroundAllowedFor(this@OvernightService,tracker,batch.source)) throw com.gw7.netbridge.health.ipc.HealthClientException(com.gw7.netbridge.health.ipc.HealthFailure.PERMISSION_DENIED,"Background sensor permission revoked")
                            val chunks = mutableListOf<com.gw7.netbridge.health.sync.HealthRecord>()
                            synchronized(windows) {
                                fun window(t: Long) = windows.getOrPut(bucket(t)) { OvernightWindow(bucket(t),config.rawPpg,"HEART_BEAT_CONTINUOUS" in available) }
                                if (batch.source == SensorSource.SAMSUNG && tracker == "HEART_RATE_CONTINUOUS") {
                                    val ordered = SamsungMeasurements.timedIntervals(batch)
                                    for ((time, interval) in ordered) {
                                        if (time !in started..System.currentTimeMillis()+1000 || time <= lastSamsungBeat) continue
                                        window(time).addBeat(time, interval, batch.source)
                                        if (interval != null) lastSamsungBeat = time
                                    }
                                }
                                for (sample in batch.samples) {
                                    val t = sample.timestampMs
                                    if (t !in started..System.currentTimeMillis()+1000 || t-started > duration+2000) continue
                                    val accumulator = window(t)
                                    accumulator.add(sample)
                                    if (accumulator.fullRaw()) chunks.addAll(accumulator.drainRaw())
                                }
                            }
                            for (chunk in chunks) if (!store.append(chunk)) throw CancellationException("Raw recording stopped")
                        }
                    } }
                    try {
                        if (available.isNotEmpty()) delay(duration)
                        if (!HealthBackground.manual.value) withTimeoutOrNull(2000) { coroutineScope {
                            available.filter { it in capabilities.samsung && it.endsWith("CONTINUOUS") }.forEach { tracker -> launch { client.flush(tracker) } }
                        } }
                    } finally { jobs.forEach { it.cancel() }; jobs.joinAll() }
                }
                if (HealthBackground.manual.value) return
                // Release continuous registrations before starting an exclusive spot tracker.
                suspend fun spot(type: String, timeout: Long) {
                    if (HealthBackground.manual.value || !permitted(type) || powerPaused(this) || store.settings() != config) return
                    val sample = try {
                        withTimeoutOrNull(timeout) {
                            client.samples(type).first { SamsungMeasurements.terminal(it) != null }
                        }
                    } catch (e: HealthClientException) {
                        if (e.reason == HealthFailure.SDK_POLICY_ERROR) throw e
                        null
                    } ?: return
                    val now = System.currentTimeMillis()
                    if (HealthBackground.manual.value || !permitted(type) || sample.timestampMs !in started-5000..now+5000) return
                    windows.getOrPut(bucket(now)) { OvernightWindow(bucket(now),false,false) }.add(sample.copy(timestampMs=now))
                }
                if (!HealthBackground.manual.value && oxygen && stillWrist(this)) spot(HealthTrackers.SPO2_ON_DEMAND,35_000)
                if (temperature) spot(HealthTrackers.SKIN_TEMPERATURE_ON_DEMAND,20_000)
            } finally { if(lock.isHeld) lock.release() }
            if (HealthBackground.manual.value) return
            if (available.any { !com.gw7.netbridge.health.ipc.HealthPermissions.backgroundAllowedFor(this,it,if (it in capabilities.samsung) SensorSource.SAMSUNG else SensorSource.WEAR) }) return
            val records=synchronized(windows) { windows.values.flatMap { it.records() } }
            if(store.settings() != config || !HealthBackground.shouldRun(this,config,store,System.currentTimeMillis())) return
            for(record in records) if(!store.append(record,config)) return
            // Even providers which complete immediately must not trigger a tight restart loop.
            val spent=SystemClock.elapsedRealtime()-beganElapsed
            if(spent<duration) delay(duration-spent)
        }
    }
    override fun onDestroy() {
        unregisterReceiver(power)
        screenOnJob?.cancel()
        gracefulStopJob?.cancel()
        sleepV2Active = false
        sleeping = false
        running = false
        stopping = true
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    companion object {
        @Volatile internal var running:Boolean=false; private set
        @Volatile var sleeping:Boolean=false; private set
        const val ACTION_WAKE_NOW = "loxis.health.WAKE_NOW"
        private const val CHANNEL="loxis_health_overnight"
        private const val STOP="loxis.health.PAUSE_NIGHT"
        private const val NOTIFICATION=0x4c4800
    }
}
