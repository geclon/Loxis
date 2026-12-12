package com.gw7.netbridge.feature

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal class ClipboardController(
    private val context: Context,
    private val supportsParts: () -> Boolean = { false },
    private val sender: () -> ((FeatureClipboard, (FeatureStatus) -> Unit) -> Unit)?
) {
    data class State(
        val receivedText: String? = null,
        val sending: Boolean = false,
        val sendStatus: FeatureStatus? = null,
        val limitExceeded: Int? = null,
        val cancelled: Boolean = false,
        val completed: Int = 0,
        val count: Int = 0
    )

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private val clipboard get() = context.getSystemService(ClipboardManager::class.java)
    private var request = 0L
    private val incoming = ClipboardAssembly()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val expire = Runnable { incoming.clear() }

    private fun clearPartial() {
        handler.removeCallbacks(expire)
        incoming.clear()
    }

    fun sendFromClipboard() {
        if (state.value.sending) return
        if (sender() == null) {
            report(FeatureStatus.UNAVAILABLE)
            return
        }
        val text: CharSequence? = try {
            val manager = clipboard ?: return report(FeatureStatus.UNAVAILABLE)
            val clip = manager.primaryClip
            if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text else null
        } catch (_: RuntimeException) {
            return report(FeatureStatus.UNAVAILABLE)
        }
        sendText(text?.toString().orEmpty())
    }

    fun sendText(text: CharSequence) {
        if (state.value.sending) return
        val send = sender() ?: return report(FeatureStatus.UNAVAILABLE)
        val limit = if (supportsParts()) FeatureClipboard.MAX_BYTES else FeatureClipboard.LEGACY
        if (text.length > limit || text.toString().toByteArray().size > limit) {
            return report(FeatureStatus.INVALID, limit)
        }
        if (text.isBlank()) return report(FeatureStatus.INVALID)
        val parts = try {
            FeatureClipboard.parts(text.toString(), kotlin.random.Random.nextLong(1L, 0x100000000L))
        } catch (_: IllegalArgumentException) { return report(FeatureStatus.INVALID) }
        val id = ++request
        mutableState.update { it.copy(sending = true, sendStatus = null, cancelled = false, limitExceeded = null,
            completed = 0, count = parts.size) }
        fun next(index: Int) {
            if (request != id) return
            send(parts[index]) { status ->
                if (id == request) {
                    if (status != FeatureStatus.OK || index == parts.lastIndex) {
                        report(status)
                    } else {
                        mutableState.update { it.copy(completed = index + 1) }
                        next(index + 1)
                    }
                }
            }
        }
        next(0)
    }

    fun cancel() {
        if (!state.value.sending) return
        request++
        mutableState.update { it.copy(sending = false, cancelled = true) }
    }

    fun onDisconnected() {
        clearPartial()
        if (state.value.sending) {
            request++
            report(FeatureStatus.UNAVAILABLE)
        }
    }

    fun receive(value: FeatureClipboard): FeatureStatus {
        val text = try {
            incoming.append(value, android.os.SystemClock.elapsedRealtime())
        } catch (_: IllegalArgumentException) {
            clearPartial()
            return FeatureStatus.INVALID
        }
        handler.removeCallbacks(expire)
        if (text == null) handler.postDelayed(expire, 20_000)
        else mutableState.update { it.copy(receivedText = text) }
        return FeatureStatus.OK
    }

    fun copyReceivedToClipboard(): FeatureStatus {
        val text = state.value.receivedText ?: return FeatureStatus.NOT_FOUND
        return try {
            val manager = clipboard ?: return FeatureStatus.UNAVAILABLE
            manager.setPrimaryClip(ClipData.newPlainText(null, text))
            FeatureStatus.OK
        } catch (_: RuntimeException) {
            FeatureStatus.UNAVAILABLE
        }
    }

    fun clearReceived() {
        clearPartial()
        mutableState.update { it.copy(receivedText = null) }
    }

    private fun report(status: FeatureStatus, limit: Int? = null) {
        mutableState.update { it.copy(sending = false, sendStatus = status, cancelled = false, limitExceeded = limit) }
    }
}
