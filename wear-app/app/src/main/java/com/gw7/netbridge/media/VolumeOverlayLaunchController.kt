package com.gw7.netbridge.media

/**
 * Dismisses Samsung's remote Phone volume window with a single Back action, kicks off an
 * immediate AMS volume refresh, and launches [NetBridgeVolumeOverlayActivity] as soon as the
 * dismiss completes or after a short safety ceiling.
 */
internal class VolumeOverlayLaunchController(
    private val host: Host
) {
    internal enum class State {
        IDLE,
        DISMISSING_REMOTE
    }

    internal interface Host {
        fun nowMs(): Long
        fun postDelayed(delayMs: Long, task: Runnable)
        fun removeCallbacks(task: Runnable)
        fun isPhoneSessionActive(): Boolean
        fun isWatchMusicActive(): Boolean
        fun isOverlayActive(): Boolean
        fun lastOverlayClosedAtMs(): Long
        fun requestPhoneVolumeRefresh()
        fun performBack(): Boolean
        fun launchOverlay()
        fun log(message: String) = Unit
    }

    internal var state: State = State.IDLE
        private set

    private val launchOverlayTask: Runnable = Runnable {
        if (state != State.DISMISSING_REMOTE) return@Runnable
        completeLaunch()
    }

    fun onWindowStateChanged(packageName: String, className: String?) {
        if (packageName == SAMSUNG_PLAYER && className == VOLUME_ACTIVITY) {
            if (state != State.IDLE) return
            if (!host.isPhoneSessionActive() || host.isWatchMusicActive() || host.isOverlayActive()) return
            val sinceClosed = host.nowMs() - host.lastOverlayClosedAtMs()
            if (sinceClosed < REOPEN_COOLDOWN_MS) {
                host.log("Ignoring REMOTE volume within cooldown (${sinceClosed}ms)")
                return
            }

            host.requestPhoneVolumeRefresh()
            state = State.DISMISSING_REMOTE
            host.performBack()
            host.postDelayed(REMOTE_DISMISS_MAX_WAIT_MS, launchOverlayTask)
            host.log("Dismissing REMOTE VolumeControlActivity for NetBridgeVolumeOverlayActivity")
            return
        }

        if (state == State.DISMISSING_REMOTE) {
            host.removeCallbacks(launchOverlayTask)
            completeLaunch()
        }
    }

    fun destroy() {
        host.removeCallbacks(launchOverlayTask)
        state = State.IDLE
    }

    private fun completeLaunch() {
        state = State.IDLE
        if (host.isPhoneSessionActive() && !host.isWatchMusicActive() && !host.isOverlayActive()) {
            host.launchOverlay()
        }
    }

    internal companion object {
        const val SAMSUNG_PLAYER = "com.samsung.android.mediacontroller"
        const val VOLUME_ACTIVITY = "$SAMSUNG_PLAYER.view.volume.VolumeControlActivity"
        const val REOPEN_COOLDOWN_MS = 250L
        const val REMOTE_DISMISS_MAX_WAIT_MS = 120L
    }
}
