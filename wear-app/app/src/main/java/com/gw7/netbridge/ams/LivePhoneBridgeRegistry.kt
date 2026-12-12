package com.gw7.netbridge.ams

import android.os.Handler
import android.os.Looper
import org.json.JSONException
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object LivePhoneBridgeRegistry {
    data class State(val track: AmsTrackState? = null, val volumeStep: Int = 8, val localMode: Boolean = false) {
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
        localMode: Boolean
    ) {
        bridge = owner
        state.value = State(track, volumeStep, localMode)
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
