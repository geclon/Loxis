package com.gw7.netbridge.feature

import android.app.Notification
import com.gw7.netbridge.getStringOrFallback
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioFocusRequest
import android.os.PowerManager
import android.util.Log
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.gw7.netbridge.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.PI
import kotlin.math.sin

internal interface FindAlert {
    fun startSound(durationMs: Long): FeatureStatus
    fun startVibration(durationMs: Long): FeatureStatus
    fun show(durationMs: Long) {}
    fun retriggerVibration() {}
    fun stop()
}

internal interface FeatureScheduler {
    fun after(delayMs: Long, action: () -> Unit): () -> Unit
}

internal class HandlerFeatureScheduler(private val handler: Handler) : FeatureScheduler {
    override fun after(delayMs: Long, action: () -> Unit): () -> Unit {
        val callback = Runnable { action() }
        handler.postDelayed(callback, delayMs)
        return { handler.removeCallbacks(callback) }
    }
}

internal fun interface FindPhoneLink {
    fun send(find: FeatureFind?, window: DispatchWindow, complete: (FeatureStatus) -> Unit)
}

internal const val FIND_VIBRATION_ON_MS = 500L
internal const val FIND_VIBRATION_GAP_MS = 250L

internal class FindDeviceController(
    private val alert: FindAlert,
    private val scheduler: FeatureScheduler,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val phoneLink: () -> FindPhoneLink?
) {
    data class State(
        val incomingActive: Boolean = false,
        val phonePending: Boolean = false,
        val phoneStatus: FeatureStatus? = null,
        val vibrationStartedAtMs: Long? = null
    )

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private var lastTrigger: Long? = null
    private var stopAlert: (() -> Unit)? = null
    private var finishPhone: ((FeatureStatus) -> Unit)? = null

    fun incomingFind(find: FeatureFind): FeatureStatus {
        if (!valid(find)) return FeatureStatus.INVALID
        val now = clock()
        if (state.value.incomingActive || lastTrigger?.let { now - it < 2_000L } == true) return FeatureStatus.BUSY
        val durationMs = find.durationSec * 1_000L
        val vibrationStartedAt = if (find.mode and 2 != 0) clock() else null
        val status = try {
            val vibration = if (vibrationStartedAt != null) alert.startVibration(durationMs) else FeatureStatus.OK
            if (vibration == FeatureStatus.OK && find.mode and 1 != 0) alert.startSound(durationMs) else vibration
        } catch (_: RuntimeException) {
            FeatureStatus.FAILED
        }
        if (status != FeatureStatus.OK) {
            stopIncomingFind()
            return status
        }
        lastTrigger = now
        mutableState.update { it.copy(incomingActive = true, vibrationStartedAtMs = vibrationStartedAt) }
        stopAlert = scheduler.after(durationMs, ::stopAlertPlayback)
        alert.show(durationMs)
        return FeatureStatus.OK
    }

    fun retriggerForegroundVibrationIfActive() {
        if (state.value.vibrationStartedAtMs == null) return
        val startedAt = clock()
        alert.retriggerVibration()
        mutableState.update { it.copy(vibrationStartedAtMs = startedAt) }
    }

    fun stopIncomingFind() {
        lastTrigger = null
        stopAlertPlayback()
    }

    private fun stopAlertPlayback() {
        stopAlert?.invoke()
        stopAlert = null
        alert.stop()
        mutableState.update { it.copy(incomingActive = false, vibrationStartedAtMs = null) }
    }

    fun findPhone(mode: Int, durationSec: Int) = sendToPhone(FeatureFind(mode, durationSec))
    fun stopFindPhone() = sendToPhone(null)

    fun onDisconnected() = finishPhone?.invoke(FeatureStatus.UNAVAILABLE)

    private fun sendToPhone(find: FeatureFind?) {
        val link = phoneLink()
        if (link == null) {
            onDisconnected()
            mutableState.update { it.copy(phoneStatus = FeatureStatus.UNAVAILABLE) }
            return
        }
        if (find != null && finishPhone != null) return
        // A stop supersedes the pending UI result and cancels any start that has yet to dispatch.
        finishPhone?.invoke(FeatureStatus.FAILED)
        if (find != null && !valid(find)) {
            mutableState.update { it.copy(phoneStatus = FeatureStatus.INVALID) }
            return
        }
        mutableState.update { it.copy(phonePending = true, phoneStatus = null) }
        val deadline = clock() + 2_000L
        var done = false
        var cancelTimeout = {}
        val finish: (FeatureStatus) -> Unit = { status ->
            if (!done) {
                done = true
                cancelTimeout()
                finishPhone = null
                mutableState.update { it.copy(phonePending = false, phoneStatus = status) }
            }
        }
        finishPhone = finish
        cancelTimeout = scheduler.after(2_000) { finish(FeatureStatus.FAILED) }
        link.send(find, DispatchWindow(
            canStart = { !done && clock() < deadline },
            onStarted = {
                cancelTimeout()
                if (find == null) finish(FeatureStatus.OK)
                else cancelTimeout = scheduler.after(5_000) { finish(FeatureStatus.FAILED) }
            }
        ), finish)
    }

    private fun valid(find: FeatureFind) = find.mode in 1..3 && find.durationSec in 1..10
}

internal fun findPlaybackStream(alarmMuted: Boolean, alarmVolume: Int): Int =
    if (alarmMuted || alarmVolume == 0) AudioManager.STREAM_MUSIC else AudioManager.STREAM_ALARM

internal class AndroidFindAlert(private val context: Context) : FindAlert {
    private val alarmAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private var wakeLock: PowerManager.WakeLock? = null
    private var focus: AudioFocusRequest? = null
    private data class StreamState(val volume: Int, val muted: Boolean)
    private val originalStreams = mutableMapOf<Int, StreamState>()
    private var vibrating: Vibrator? = null

    @Suppress("DEPRECATION")
    override fun show(durationMs: Long) {
        runCatching {
            wakeLock = context.getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "NetBridge:FindWatch"
            ).apply { acquire(durationMs + 2_000L) }
        }
        val intent = Intent(context, FindWatchAlertActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        runCatching {
            val title = context.getStringOrFallback(R.string.wear_find_watch, "Find Watch")
            val channel = NotificationChannel(ALARM_CHANNEL, title, NotificationManager.IMPORTANCE_HIGH)
            channel.setBypassDnd(true)
            channel.enableVibration(true)
            channel.setSound(null, null)
            notifications.createNotificationChannel(channel)
            val pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            notifications.notify(ALARM_ID, Notification.Builder(context, ALARM_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(title)
                .setCategory(Notification.CATEGORY_ALARM)
                .setFullScreenIntent(pending, true)
                .setContentIntent(pending)
                .setTimeoutAfter(durationMs)
                .build())
        }
        runCatching { context.startActivity(intent) }
    }
    private var track: AudioTrack? = null
    private var ringtone: Ringtone? = null
    private var tone: ToneGenerator? = null

    @Suppress("DEPRECATION")
    override fun startVibration(durationMs: Long): FeatureStatus {
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            context.getSystemService(Vibrator::class.java)
        }
        if (vibrator?.hasVibrator() != true) return FeatureStatus.UNAVAILABLE
        vibrating = vibrator
        retriggerVibration()
        return FeatureStatus.OK
    }

    @Suppress("DEPRECATION")
    override fun retriggerVibration() {
        val vibrator = vibrating ?: return
        val waveform = VibrationEffect.createWaveform(
            longArrayOf(0, FIND_VIBRATION_ON_MS, FIND_VIBRATION_GAP_MS),
            intArrayOf(0, 255, 0), 0
        )
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                vibrator.vibrate(waveform, VibrationAttributes.Builder().setUsage(VibrationAttributes.USAGE_ALARM).build())
            }
        } else {
            runCatching { vibrator.vibrate(waveform, alarmAttributes) }
        }
    }

    override fun startSound(durationMs: Long): FeatureStatus {
        val alarm = AudioManager.STREAM_ALARM
        val music = AudioManager.STREAM_MUSIC
        for (stream in listOf(alarm, music)) {
            originalStreams[stream] = StreamState(audio.getStreamVolume(stream), audio.isStreamMute(stream))
        }
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(alarmAttributes).build()
        focus?.let { runCatching { audio.requestAudioFocus(it) } }

        setAudible(alarm, maxOf(audio.getStreamVolume(alarm), audio.getStreamMaxVolume(alarm) * 80 / 100))
        val stream = findPlaybackStream(audio.isStreamMute(alarm), audio.getStreamVolume(alarm))
        val attributes = if (stream == music) {
            setAudible(music, audio.getStreamMaxVolume(music) * 80 / 100)
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        } else alarmAttributes
        val audible = !audio.isStreamMute(stream) && audio.getStreamVolume(stream) > 0
        Log.i("FindDevice", "startSound stream=$stream active=$audible")
        val pcmStarted = runCatching {
            val playback = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(chime.size * Short.SIZE_BYTES)
                .build()
            track = playback
            check(playback.write(chime, 0, chime.size) == chime.size)
            check(playback.setLoopPoints(0, chime.size, -1) == AudioTrack.SUCCESS)
            playback.setVolume(1f)
            playback.play()
            playback.playState == AudioTrack.PLAYSTATE_PLAYING
        }.getOrDefault(false)
        if (pcmStarted) return FeatureStatus.OK
        runCatching { track?.release() }
        track = null

        val ringtoneStarted = runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            val alarm = RingtoneManager.getRingtone(context, uri) ?: return@runCatching false
            ringtone = alarm
            alarm.audioAttributes = attributes
            alarm.isLooping = true
            alarm.play()
            alarm.isPlaying
        }.getOrDefault(false)
        if (ringtoneStarted) return FeatureStatus.OK
        runCatching { ringtone?.stop() }
        ringtone = null

        val generator = ToneGenerator(stream, 100)
        tone = generator
        return if (generator.startTone(ToneGenerator.TONE_DTMF_0, durationMs.toInt())) {
            FeatureStatus.OK
        } else FeatureStatus.FAILED
    }

    private fun setAudible(stream: Int, volume: Int) {
        runCatching {
            audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            // Muted streams can report zero until unmuted.
            val original = originalStreams.getValue(stream)
            val unmutedVolume = audio.getStreamVolume(stream)
            if (original.muted && unmutedVolume > 0) originalStreams[stream] = original.copy(volume = unmutedVolume)
        }
        runCatching { audio.setStreamVolume(stream, volume, 0) }
    }

    override fun stop() {
        runCatching { notifications.cancel(ALARM_ID) }
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
        runCatching { vibrating?.cancel() }
        runCatching { track?.release() }
        runCatching { ringtone?.stop() }
        runCatching { tone?.release() }
        vibrating = null
        track = null
        ringtone = null
        tone = null
        for ((stream, original) in originalStreams) {
            runCatching { audio.setStreamVolume(stream, original.volume, 0) }
            runCatching {
                audio.adjustStreamVolume(stream,
                    if (original.muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
            }
        }
        originalStreams.clear()
        focus?.let { runCatching { audio.abandonAudioFocusRequest(it) } }
        focus = null
    }

    private companion object {
        const val ALARM_CHANNEL = "gw7_find_watch_alarm"
        const val ALARM_ID = 0x4757
        const val SAMPLE_RATE = 22_050
        val chime by lazy {
            ShortArray(SAMPLE_RATE) { index ->
                val time = index.toDouble() / SAMPLE_RATE
                val noteTime = time % 0.5
                val frequency = if (time < 0.5) 880.0 else 1175.0
                val envelope = minOf(noteTime / 0.015, (0.36 - noteTime) / 0.10, 1.0).coerceAtLeast(0.0)
                (28_000 * envelope * sin(2 * PI * frequency * noteTime)).toInt().toShort()
            }
        }
    }
}
