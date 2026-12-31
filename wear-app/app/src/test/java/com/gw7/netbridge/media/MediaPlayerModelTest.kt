package com.gw7.netbridge.media

import com.gw7.netbridge.ams.AmsPlaybackState
import com.gw7.netbridge.ams.AmsRemoteCommandId
import com.gw7.netbridge.ams.AmsTrackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPlayerModelTest {
    @Test
    fun advancesPlayingProgressAndClampsBounds() {
        val track = AmsTrackState(
            title = "Song",
            durationMs = 120_000L,
            playbackState = AmsPlaybackState.PLAYING,
            playbackRate = 1f,
            elapsedMs = 30_000L,
            playbackInfoUpdatedAtRealtimeMs = 1_000L
        )
        val mid = computePlaybackProgress(track, nowRealtimeMs = 16_000L)
        assertEquals(45_000L, mid.positionMs)
        assertEquals(120_000L, mid.durationMs)
        assertEquals(0.375f, mid.fraction, 0.0001f)

        val faster = computePlaybackProgress(track.copy(playbackRate = 1.5f), nowRealtimeMs = 11_000L)
        assertEquals(45_000L, faster.positionMs)

        val clamped = computePlaybackProgress(track, nowRealtimeMs = 500_000L)
        assertEquals(120_000L, clamped.positionMs)
        assertEquals(1f, clamped.fraction, 0.0001f)

        val clockSkew = computePlaybackProgress(track, nowRealtimeMs = 500L)
        assertEquals(30_000L, clockSkew.positionMs)
    }

    @Test
    fun keepsPausedAndZeroDurationProgressSafe() {
        val paused = AmsTrackState(
            title = "Song",
            durationMs = 100_000L,
            playbackState = AmsPlaybackState.PAUSED,
            playbackRate = 1f,
            elapsedMs = 25_000L,
            playbackInfoUpdatedAtRealtimeMs = 1_000L
        )
        val progress = computePlaybackProgress(paused, nowRealtimeMs = 50_000L)
        assertEquals(25_000L, progress.positionMs)
        assertEquals(0.25f, progress.fraction, 0.0001f)

        val unknownDuration = computePlaybackProgress(
            paused.copy(durationMs = 0L, playbackState = AmsPlaybackState.PLAYING, playbackInfoUpdatedAtRealtimeMs = 0L),
            nowRealtimeMs = 50_000L
        )
        assertEquals(25_000L, unknownDuration.positionMs)
        assertEquals(0f, unknownDuration.fraction, 0.0001f)
    }

    @Test
    fun resolvesControlsForUnknownPodcastFullAndEmptyStates() {
        val empty = resolveMediaPlayerControls(track = null, hasQueue = false)
        assertFalse(empty.canPlayPause)
        assertEquals(SideTransportAction.DISABLED, empty.leftAction)
        assertEquals(SideTransportAction.DISABLED, empty.rightAction)
        assertFalse(empty.showQueue)

        val unknown = resolveMediaPlayerControls(AmsTrackState(title = "Song"), hasQueue = false)
        assertTrue(unknown.canPlayPause)
        assertEquals(SideTransportAction.PREVIOUS_TRACK, unknown.leftAction)
        assertEquals(SideTransportAction.NEXT_TRACK, unknown.rightAction)
        assertFalse(unknown.showLike)
        assertFalse(unknown.showShuffle)
        assertFalse(unknown.showRepeat)
        assertFalse(unknown.showQueue)

        val podcast = resolveMediaPlayerControls(
            AmsTrackState(
                title = "Episode",
                supportedCommands = setOf(
                    AmsRemoteCommandId.PLAY,
                    AmsRemoteCommandId.PAUSE,
                    AmsRemoteCommandId.SKIP_BACKWARD,
                    AmsRemoteCommandId.SKIP_FORWARD
                )
            ),
            hasQueue = false
        )
        assertTrue(podcast.canPlayPause)
        assertEquals(SideTransportAction.SKIP_BACKWARD, podcast.leftAction)
        assertEquals(SideTransportAction.SKIP_FORWARD, podcast.rightAction)

        val full = resolveMediaPlayerControls(
            AmsTrackState(
                title = "Track",
                supportedCommands = setOf(
                    AmsRemoteCommandId.TOGGLE_PLAY_PAUSE,
                    AmsRemoteCommandId.NEXT_TRACK,
                    AmsRemoteCommandId.PREVIOUS_TRACK,
                    AmsRemoteCommandId.LIKE_TRACK,
                    AmsRemoteCommandId.ADVANCE_SHUFFLE_MODE,
                    AmsRemoteCommandId.ADVANCE_REPEAT_MODE
                )
            ),
            hasQueue = true
        )
        assertTrue(full.showLike)
        assertTrue(full.showShuffle)
        assertTrue(full.showRepeat)
        assertTrue(full.showQueue)
    }

    @Test
    fun playPauseTracksTheActionCurrentlyShown() {
        val paused = AmsTrackState(title = "Episode", playbackState = AmsPlaybackState.PAUSED)
        val playing = paused.copy(playbackState = AmsPlaybackState.PLAYING)
        fun enabled(track: AmsTrackState, command: Int) =
            resolveMediaPlayerControls(track.copy(supportedCommands = setOf(command)), false).canPlayPause

        assertFalse(enabled(paused, AmsRemoteCommandId.PAUSE))
        assertFalse(enabled(playing, AmsRemoteCommandId.PLAY))
        assertTrue(enabled(paused, AmsRemoteCommandId.PLAY))
        assertTrue(enabled(playing, AmsRemoteCommandId.PAUSE))
        assertTrue(enabled(paused, AmsRemoteCommandId.TOGGLE_PLAY_PAUSE))
        assertTrue(enabled(playing, AmsRemoteCommandId.TOGGLE_PLAY_PAUSE))
    }

    @Test
    fun likeActionRespectsStateWithOneSidedCapabilities() {
        fun offered(liked: Boolean, command: Int) = resolveMediaPlayerControls(
            AmsTrackState(title = "Episode", liked = liked, supportedCommands = setOf(command)), false
        ).showLike

        assertFalse(offered(false, AmsRemoteCommandId.DISLIKE_TRACK))
        assertTrue(offered(true, AmsRemoteCommandId.DISLIKE_TRACK))
        assertTrue(offered(false, AmsRemoteCommandId.LIKE_TRACK))
        assertTrue(offered(true, AmsRemoteCommandId.LIKE_TRACK))
    }

    @Test
    fun dispatchesExpectedSideTransportCommands() {
        val calls = mutableListOf<String>()
        val dispatcher = object : MediaPlayerDispatcher {
            override fun togglePlayPause() { calls.add("toggle") }
            override fun skipPrevious() { calls.add("prev") }
            override fun skipNext() { calls.add("next") }
            override fun seekRelative(deltaSeconds: Int) { calls.add("seek:$deltaSeconds") }
            override fun toggleLike() { calls.add("like") }
            override fun toggleShuffle() { calls.add("shuffle") }
            override fun toggleRepeat() { calls.add("repeat") }
            override fun skipToQueueItem(id: Long) { calls.add("queue:$id") }
        }

        dispatchSideAction(SideTransportAction.PREVIOUS_TRACK, dispatcher)
        dispatchSideAction(SideTransportAction.SKIP_BACKWARD, dispatcher)
        dispatchSideAction(SideTransportAction.NEXT_TRACK, dispatcher)
        dispatchSideAction(SideTransportAction.SKIP_FORWARD, dispatcher)
        dispatchSideAction(SideTransportAction.DISABLED, dispatcher)

        assertEquals(listOf("prev", "seek:-10", "next", "seek:10"), calls)
    }
}
