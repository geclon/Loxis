package com.gw7.netbridge.media

import com.gw7.netbridge.ams.AmsPlaybackState
import com.gw7.netbridge.ams.AmsRemoteCommandId
import com.gw7.netbridge.ams.AmsTrackState
import com.gw7.netbridge.ams.LivePhoneBridgeRegistry

internal data class PlaybackProgress(
    val positionMs: Long,
    val durationMs: Long,
    val fraction: Float
)

internal enum class SideTransportAction {
    PREVIOUS_TRACK,
    SKIP_BACKWARD,
    NEXT_TRACK,
    SKIP_FORWARD,
    DISABLED
}

internal data class MediaPlayerControls(
    val canPlayPause: Boolean,
    val leftAction: SideTransportAction,
    val rightAction: SideTransportAction,
    val showLike: Boolean,
    val showShuffle: Boolean,
    val showRepeat: Boolean,
    val showQueue: Boolean
)

internal interface MediaPlayerDispatcher {
    fun togglePlayPause()
    fun skipPrevious()
    fun skipNext()
    fun seekRelative(deltaSeconds: Int)
    fun toggleLike()
    fun toggleShuffle()
    fun toggleRepeat()
    fun skipToQueueItem(id: Long)
}

internal object LivePhoneBridgeMediaDispatcher : MediaPlayerDispatcher {
    override fun togglePlayPause() = LivePhoneBridgeRegistry.togglePlayPause()
    override fun skipPrevious() = LivePhoneBridgeRegistry.skipPrevious()
    override fun skipNext() = LivePhoneBridgeRegistry.skipNext()
    override fun seekRelative(deltaSeconds: Int) = LivePhoneBridgeRegistry.seekRelative(deltaSeconds)
    override fun toggleLike() = LivePhoneBridgeRegistry.toggleLike()
    override fun toggleShuffle() = LivePhoneBridgeRegistry.toggleShuffle()
    override fun toggleRepeat() = LivePhoneBridgeRegistry.toggleRepeat()
    override fun skipToQueueItem(id: Long) = LivePhoneBridgeRegistry.skipToQueueItem(id)
}

internal const val SKIP_STEP_SECONDS = 10

internal fun computePlaybackProgress(track: AmsTrackState, nowRealtimeMs: Long): PlaybackProgress {
    val durationMs = track.durationMs.coerceAtLeast(0L)
    val baseElapsedMs = track.elapsedMs.coerceAtLeast(0L)
    val rate = when {
        track.playbackState == AmsPlaybackState.PAUSED -> 0f
        track.playbackRate.isFinite() && track.playbackRate != 0f -> track.playbackRate
        track.isPlaying -> 1f
        else -> 0f
    }
    val deltaMs = if (rate != 0f && track.playbackInfoUpdatedAtRealtimeMs > 0L) {
        val ageMs = (nowRealtimeMs - track.playbackInfoUpdatedAtRealtimeMs).coerceAtLeast(0L)
        (ageMs * rate).toLong()
    } else 0L
    val rawPositionMs = (baseElapsedMs + deltaMs).coerceAtLeast(0L)
    val clampedPositionMs = if (durationMs > 0L) rawPositionMs.coerceAtMost(durationMs) else rawPositionMs
    val fraction = if (durationMs > 0L) (clampedPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    return PlaybackProgress(positionMs = clampedPositionMs, durationMs = durationMs, fraction = fraction)
}

internal fun resolveMediaPlayerControls(track: AmsTrackState?, hasQueue: Boolean): MediaPlayerControls {
    if (track == null || (!track.hasTrack && !track.isPlaying && !hasQueue)) {
        return MediaPlayerControls(
            canPlayPause = false,
            leftAction = SideTransportAction.DISABLED,
            rightAction = SideTransportAction.DISABLED,
            showLike = false,
            showShuffle = false,
            showRepeat = false,
            showQueue = false
        )
    }
    val commands = track.supportedCommands
    val unknown = commands.isEmpty()
    val hasToggle = AmsRemoteCommandId.TOGGLE_PLAY_PAUSE in commands
    val playPauseCommand = if (track.isPlaying) AmsRemoteCommandId.PAUSE else AmsRemoteCommandId.PLAY
    val canPlayPause = unknown || hasToggle || playPauseCommand in commands
    val leftAction = when {
        unknown || AmsRemoteCommandId.PREVIOUS_TRACK in commands -> SideTransportAction.PREVIOUS_TRACK
        AmsRemoteCommandId.SKIP_BACKWARD in commands -> SideTransportAction.SKIP_BACKWARD
        else -> SideTransportAction.DISABLED
    }
    val rightAction = when {
        unknown || AmsRemoteCommandId.NEXT_TRACK in commands -> SideTransportAction.NEXT_TRACK
        AmsRemoteCommandId.SKIP_FORWARD in commands -> SideTransportAction.SKIP_FORWARD
        else -> SideTransportAction.DISABLED
    }
    // A like-only player can toggle twice using LIKE. A dislike-only player cannot add a like.
    val showLike = AmsRemoteCommandId.LIKE_TRACK in commands || (track.liked && AmsRemoteCommandId.DISLIKE_TRACK in commands)
    val showShuffle = AmsRemoteCommandId.ADVANCE_SHUFFLE_MODE in commands
    val showRepeat = AmsRemoteCommandId.ADVANCE_REPEAT_MODE in commands
    return MediaPlayerControls(
        canPlayPause = canPlayPause,
        leftAction = leftAction,
        rightAction = rightAction,
        showLike = showLike,
        showShuffle = showShuffle,
        showRepeat = showRepeat,
        showQueue = hasQueue
    )
}

internal fun dispatchSideAction(action: SideTransportAction, dispatcher: MediaPlayerDispatcher) {
    when (action) {
        SideTransportAction.PREVIOUS_TRACK -> dispatcher.skipPrevious()
        SideTransportAction.SKIP_BACKWARD -> dispatcher.seekRelative(-SKIP_STEP_SECONDS)
        SideTransportAction.NEXT_TRACK -> dispatcher.skipNext()
        SideTransportAction.SKIP_FORWARD -> dispatcher.seekRelative(SKIP_STEP_SECONDS)
        SideTransportAction.DISABLED -> Unit
    }
}
