package com.gw7.netbridge.ams

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import org.json.JSONException
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object LivePhoneBridgeRegistry {
    data class State(
        val track: AmsTrackState? = null,
        val volumeStep: Int = 8,
        val localMode: Boolean = false,
        val artwork: Bitmap? = null,
        val artworkIsReal: Boolean = false,
        val appIcon: Bitmap? = null,
        val branding: IosAppBranding? = null,
        val paletteStart: Int? = null,
        val paletteEnd: Int? = null,
        val queue: List<AmsClient.DebugQueueEntry> = emptyList(),
        val activeQueueItemId: Long = -1L
    ) {
        val active: Boolean get() = track != null
    }

    private val main = Handler(Looper.getMainLooper())
    private var bridge: AmsMediaSessionBridge? = null // Accessed only on the main thread.
    private val state = MutableStateFlow(State())
    val observeState: StateFlow<State> = state.asStateFlow()

    fun isPhoneSessionActive(): Boolean = state.value.let { it.active && !it.localMode }
    fun adjustVolume(delta: Int) = dispatch { it.adjustVolume(delta) }
    fun setVolumeStep(step: Int) = dispatch { it.setVolumeStep(step) }
    fun requestVolumeRefresh() = dispatch { it.requestVolumeRefresh() }
    fun play() = dispatch { it.play() }
    fun pause() = dispatch { it.pause() }
    fun togglePlayPause() = dispatch { it.togglePlayPause() }
    fun skipNext() = dispatch { it.skipNext() }
    fun skipPrevious() = dispatch { it.skipPrevious() }
    fun seekRelative(deltaSeconds: Int) = dispatch { it.seekRelative(deltaSeconds) }
    fun toggleLike() = dispatch { it.toggleLike() }
    fun toggleShuffle() = dispatch { it.toggleShuffle() }
    fun toggleRepeat() = dispatch { it.toggleRepeat() }
    fun skipToQueueItem(id: Long) = dispatch { it.skipToQueueItem(id) }
    internal fun reportCompanionVolume(json: String) {
        val fraction = try { JSONObject(json).optDouble("vol") } catch (_: JSONException) { return }
        if (fraction.isFinite()) {
            val step = volumeFractionToStep(fraction.coerceIn(0.0, 1.0).toFloat())
            dispatch { it.reportCompanionVolume(step) }
        }
    }

    internal fun publish(
        owner: AmsMediaSessionBridge,
        track: AmsTrackState,
        volumeStep: Int,
        localMode: Boolean,
        artwork: Bitmap? = null,
        artworkIsReal: Boolean = false,
        appIcon: Bitmap? = null,
        branding: IosAppBranding? = null,
        paletteStart: Int? = null,
        paletteEnd: Int? = null,
        queue: List<AmsClient.DebugQueueEntry> = emptyList(),
        activeQueueItemId: Long = -1L
    ) {
        bridge = owner
        state.value = State(
            track = track,
            volumeStep = volumeStep,
            localMode = localMode,
            artwork = artwork,
            artworkIsReal = artworkIsReal,
            appIcon = appIcon,
            branding = branding,
            paletteStart = paletteStart,
            paletteEnd = paletteEnd,
            queue = queue,
            activeQueueItemId = activeQueueItemId
        )
    }

    internal fun clear(owner: AmsMediaSessionBridge) {
        if (bridge !== owner) return
        bridge = null
        state.value = State()
    }

    private fun dispatch(command: (AmsMediaSessionBridge) -> Unit) {
        if (Looper.myLooper() == main.looper) bridge?.let(command) else main.post { bridge?.let(command) }
    }
}
