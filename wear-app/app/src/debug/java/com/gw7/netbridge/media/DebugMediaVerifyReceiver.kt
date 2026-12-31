package com.gw7.netbridge.media

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.gw7.netbridge.ams.AmsClient
import com.gw7.netbridge.ams.AmsPlaybackState
import com.gw7.netbridge.ams.AmsRemoteCommandId
import com.gw7.netbridge.ams.AmsTrackState
import com.gw7.netbridge.ams.LivePhoneBridgeRegistry

class DebugMediaVerifyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.loxis.wear.DEBUG_MEDIA_VERIFY") return
        when (val command = intent.getStringExtra("cmd")) {
            "inject_track" -> inject(context, intent)
            "open_player" -> open(context, LoxisMediaPlayerActivity::class.java)
            "open_volume" -> open(context, NetBridgeVolumeOverlayActivity::class.java)
            "adjust_volume" -> LivePhoneBridgeRegistry.adjustVolume(intent.number("delta", 0).coerceIn(-16L, 16L).toInt())
            "clear" -> AmsClient.get(context).clearDebugTrackState()
            else -> Log.w(TAG, "Unknown debug media command: $command")
        }
    }

    private fun inject(context: Context, intent: Intent) {
        val playing = intent.flag("playing", true)
        val duration = intent.number("durationMs", 180_000L).coerceAtLeast(0L)
        val queueCount = intent.number("queueCount", 0).coerceIn(0L, 200L).toInt()
        val customSlots = intent.flag("customSlots", false)
        val commands = buildSet {
            addAll(listOf(AmsRemoteCommandId.PLAY, AmsRemoteCommandId.PAUSE, AmsRemoteCommandId.TOGGLE_PLAY_PAUSE,
                AmsRemoteCommandId.VOLUME_UP, AmsRemoteCommandId.VOLUME_DOWN))
            if (customSlots) {
                add(AmsRemoteCommandId.LIKE_TRACK)
                add(AmsRemoteCommandId.DISLIKE_TRACK)
                add(AmsRemoteCommandId.ADVANCE_SHUFFLE_MODE)
            } else {
                add(AmsRemoteCommandId.NEXT_TRACK)
                add(AmsRemoteCommandId.PREVIOUS_TRACK)
            }
        }
        val track = AmsTrackState(
            title = intent.getStringExtra("title") ?: "Verification Track",
            artist = intent.getStringExtra("artist") ?: "Loxis",
            album = intent.getStringExtra("album") ?: "Verification",
            playerName = intent.getStringExtra("player") ?: "Music",
            durationMs = duration,
            elapsedMs = intent.number("positionMs", 0).coerceIn(0L, duration),
            playbackState = if (playing) AmsPlaybackState.PLAYING else AmsPlaybackState.PAUSED,
            playbackRate = if (playing) 1f else 0f,
            playbackInfoUpdatedAtRealtimeMs = SystemClock.elapsedRealtime(),
            supportedCommands = commands,
            volumeFraction = intent.number("volume", 8).coerceIn(0L, 16L).toFloat() / 16f,
            queueCount = queueCount,
            queueIndex = if (queueCount == 0) -1 else intent.number("queueIndex", 0).coerceIn(0L, queueCount - 1L).toInt()
        )
        AmsClient.get(context).injectDebugTrackState(
            track, preferCustomSlots = customSlots, fetchCoverArt = intent.flag("fetchCoverArt", false),
            localMode = intent.flag("localMode", false)
        )
    }

    @Suppress("DEPRECATION")
    private fun Intent.number(key: String, fallback: Long): Long =
        extras?.get(key)?.toString()?.toLongOrNull() ?: fallback

    @Suppress("DEPRECATION")
    private fun Intent.flag(key: String, fallback: Boolean): Boolean =
        extras?.get(key)?.toString()?.lowercase()?.toBooleanStrictOrNull() ?: fallback

    private fun open(context: Context, activity: Class<*>) {
        runCatching {
            context.startActivity(Intent(context, activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }.onFailure { Log.w(TAG, "Could not open ${activity.simpleName}", it) }
    }

    private companion object {
        const val TAG = "NetBridgeMediaVerify"
    }
}
