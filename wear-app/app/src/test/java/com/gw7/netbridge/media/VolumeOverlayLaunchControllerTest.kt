package com.gw7.netbridge.media

import com.gw7.netbridge.media.VolumeOverlayLaunchController.Companion.REMOTE_DISMISS_MAX_WAIT_MS
import com.gw7.netbridge.media.VolumeOverlayLaunchController.Companion.REOPEN_COOLDOWN_MS
import com.gw7.netbridge.media.VolumeOverlayLaunchController.Companion.SAMSUNG_PLAYER
import com.gw7.netbridge.media.VolumeOverlayLaunchController.Companion.VOLUME_ACTIVITY
import com.gw7.netbridge.media.VolumeOverlayLaunchController.State
import org.junit.Assert.assertEquals
import org.junit.Test

class VolumeOverlayLaunchControllerTest {
    private class ScheduledTask(val runAtMs: Long, val task: Runnable)

    private class FakeHost : VolumeOverlayLaunchController.Host {
        var now: Long = 10_000L
        var phoneSessionActive: Boolean = true
        var watchMusicActive: Boolean = false
        var overlayActive: Boolean = false
        var lastOverlayClosedAt: Long = 0L

        var refreshCount = 0
        var performBackCount = 0
        var launchOverlayCount = 0
        private val scheduled = mutableListOf<ScheduledTask>()

        override fun nowMs(): Long = now

        override fun postDelayed(delayMs: Long, task: Runnable) {
            scheduled.add(ScheduledTask(now + delayMs, task))
        }

        override fun removeCallbacks(task: Runnable) {
            scheduled.removeAll { it.task === task }
        }

        override fun isPhoneSessionActive(): Boolean = phoneSessionActive
        override fun isWatchMusicActive(): Boolean = watchMusicActive
        override fun isOverlayActive(): Boolean = overlayActive
        override fun lastOverlayClosedAtMs(): Long = lastOverlayClosedAt

        override fun requestPhoneVolumeRefresh() {
            refreshCount++
        }

        override fun performBack(): Boolean {
            performBackCount++
            return true
        }

        override fun launchOverlay() {
            launchOverlayCount++
        }

        fun advanceBy(ms: Long) {
            val target = now + ms
            while (true) {
                val next = scheduled.filter { it.runAtMs <= target }.minByOrNull { it.runAtMs } ?: break
                scheduled.remove(next)
                now = next.runAtMs
                next.task.run()
            }
            now = target
        }
    }

    @Test
    fun sendsSingleBackRequestsRefreshAndLaunchesPromptlyOnDismiss() {
        val host = FakeHost()
        val controller = VolumeOverlayLaunchController(host)

        controller.onWindowStateChanged(SAMSUNG_PLAYER, VOLUME_ACTIVITY)
        assertEquals(State.DISMISSING_REMOTE, controller.state)
        assertEquals(1, host.refreshCount)
        assertEquals(1, host.performBackCount)
        assertEquals(0, host.launchOverlayCount)

        // Dismiss event arrives -> launches immediately and cancels timeout ceiling.
        host.advanceBy(30L)
        controller.onWindowStateChanged(SAMSUNG_PLAYER, MEDIA_CONTROL_ACTIVITY)
        assertEquals(State.IDLE, controller.state)
        assertEquals(1, host.launchOverlayCount)
        assertEquals(1, host.performBackCount)

        // Safety ceiling must not double-launch or send a second Back.
        host.advanceBy(500L)
        assertEquals(1, host.launchOverlayCount)
        assertEquals(1, host.performBackCount)
    }

    @Test
    fun launchesAfterSafetyCeilingWhenNoIntermediateWindowEventArrives() {
        val host = FakeHost()
        val controller = VolumeOverlayLaunchController(host)

        controller.onWindowStateChanged(SAMSUNG_PLAYER, VOLUME_ACTIVITY)
        assertEquals(State.DISMISSING_REMOTE, controller.state)

        host.advanceBy(REMOTE_DISMISS_MAX_WAIT_MS - 1L)
        assertEquals(0, host.launchOverlayCount)

        host.advanceBy(1L)
        assertEquals(State.IDLE, controller.state)
        assertEquals(1, host.launchOverlayCount)
        assertEquals(1, host.performBackCount)
    }

    @Test
    fun enforcesShortCooldownAndAllowsRapidReopenAfterClose() {
        val host = FakeHost().apply {
            now = 20_000L
            lastOverlayClosedAt = 19_900L
        }
        val controller = VolumeOverlayLaunchController(host)

        // Only 100ms since close -> blocked by 250ms cooldown.
        controller.onWindowStateChanged(SAMSUNG_PLAYER, VOLUME_ACTIVITY)
        assertEquals(State.IDLE, controller.state)
        assertEquals(0, host.performBackCount)

        // 300ms since close -> allowed immediately.
        host.advanceBy(200L)
        assertEquals(20_200L - host.lastOverlayClosedAt, 300L)
        assertEquals(250L, REOPEN_COOLDOWN_MS)
        controller.onWindowStateChanged(SAMSUNG_PLAYER, VOLUME_ACTIVITY)
        assertEquals(State.DISMISSING_REMOTE, controller.state)
        assertEquals(1, host.performBackCount)
    }

    @Test
    fun ignoresWhenOverlayActiveOrPhoneInactiveOrWatchMusicActive() {
        val host = FakeHost()
        val controller = VolumeOverlayLaunchController(host)

        host.overlayActive = true
        controller.onWindowStateChanged(SAMSUNG_PLAYER, VOLUME_ACTIVITY)
        assertEquals(State.IDLE, controller.state)

        host.overlayActive = false
        host.phoneSessionActive = false
        controller.onWindowStateChanged(SAMSUNG_PLAYER, VOLUME_ACTIVITY)
        assertEquals(State.IDLE, controller.state)

        host.phoneSessionActive = true
        host.watchMusicActive = true
        controller.onWindowStateChanged(SAMSUNG_PLAYER, VOLUME_ACTIVITY)
        assertEquals(State.IDLE, controller.state)

        assertEquals(0, host.performBackCount)
        assertEquals(0, host.launchOverlayCount)
    }

    @Test
    fun sysUiDismissAlsoTriggersImmediateOverlayLaunch() {
        val host = FakeHost()
        val controller = VolumeOverlayLaunchController(host)

        controller.onWindowStateChanged(SAMSUNG_PLAYER, VOLUME_ACTIVITY)
        controller.onWindowStateChanged("com.samsung.android.wearable.sysui", "SysUiActivity")

        assertEquals(State.IDLE, controller.state)
        assertEquals(1, host.launchOverlayCount)
        assertEquals(1, host.performBackCount)
    }

    private companion object {
        const val MEDIA_CONTROL_ACTIVITY = "$SAMSUNG_PLAYER.view.control.MediaControlActivity"
    }
}
