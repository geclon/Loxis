package com.gw7.netbridge.media

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.ams.LivePhoneBridgeRegistry

class BezelAndOutputBridgeService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val outgoingCallTriggerThrottle = OutgoingCallTriggerThrottle()

    private val launchController by lazy {
        VolumeOverlayLaunchController(object : VolumeOverlayLaunchController.Host {
            override fun nowMs(): Long = SystemClock.uptimeMillis()

            override fun postDelayed(delayMs: Long, task: Runnable) {
                mainHandler.postDelayed(task, delayMs)
            }

            override fun removeCallbacks(task: Runnable) {
                mainHandler.removeCallbacks(task)
            }

            override fun isPhoneSessionActive(): Boolean = LivePhoneBridgeRegistry.isPhoneSessionActive()

            override fun isWatchMusicActive(): Boolean =
                getSystemService(AudioManager::class.java)?.isMusicActive == true

            override fun isOverlayActive(): Boolean = overlayActive

            override fun lastOverlayClosedAtMs(): Long = lastOverlayClosedAt

            override fun requestPhoneVolumeRefresh() {
                LivePhoneBridgeRegistry.requestVolumeRefresh()
            }

            override fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

            override fun launchOverlay() {
                runCatching {
                    startActivity(Intent(this@BezelAndOutputBridgeService, NetBridgeVolumeOverlayActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_NO_ANIMATION or
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        )
                    })
                }.onFailure { Log.w(TAG, "Failed to launch volume overlay", it) }
            }

            override fun log(message: String) {
                Log.d(TAG, message)
            }
        })
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        val windowChanged = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (isWatchDialClick(event.eventType, pkg)) {
            BleCentralKeepAliveService.notifyWatchDialClicked(pkg)
        }
        if (pkg in CALL_TRIGGER_PACKAGES &&
            (windowChanged || event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED)
        ) {
            if (windowChanged) {
                launchController.onWindowStateChanged(pkg, event.className?.toString())
            }
            if (outgoingCallTriggerThrottle.shouldTrigger(pkg, event.eventType, SystemClock.uptimeMillis())) {
                BleCentralKeepAliveService.notifyOutgoingCallUiActivity(pkg)
            }
            return
        }
        if (!windowChanged) return

        val activity = event.className?.toString()
        launchController.onWindowStateChanged(pkg, activity)
        if (pkg == SAMSUNG_PLAYER && activity == REMOTE_AUDIO_DEVICE_ACTIVITY) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            try {
                startActivity(Intent("com.android.settings.panel.action.MEDIA_OUTPUT").apply {
                    putExtra("com.android.settings.panel.extra.PACKAGE_NAME", packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: ActivityNotFoundException) {
                // Some watch builds do not expose the Android output panel.
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        launchController.destroy()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        launchController.destroy()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "BezelVolumeBridge"
        private val WATCH_DIAL_INIT_PACKAGES = setOf(
            "com.samsung.android.dialer", "com.samsung.android.app.contacts", "com.android.server.telecom"
        )
        internal fun isWatchDialClick(eventType: Int, pkg: String) =
            eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && pkg in WATCH_DIAL_INIT_PACKAGES

        private val CALL_TRIGGER_PACKAGES = setOf(
            "com.samsung.android.dialer",
            "com.samsung.android.app.contacts",
            "com.samsung.android.incallui",
            "com.android.server.telecom"
        )
        private const val SAMSUNG_PLAYER = VolumeOverlayLaunchController.SAMSUNG_PLAYER
        private const val REMOTE_AUDIO_DEVICE_ACTIVITY = "$SAMSUNG_PLAYER.view.outputdevice.RemoteAudioDeviceActivity"
        @Volatile private var overlayActive = false
        @Volatile private var lastOverlayClosedAt = -VolumeOverlayLaunchController.REOPEN_COOLDOWN_MS

        fun notifyOverlayState(active: Boolean) {
            if (!active) lastOverlayClosedAt = SystemClock.uptimeMillis()
            overlayActive = active
        }
    }
}
