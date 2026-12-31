package com.gw7.netbridge

import android.app.AlarmManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.gw7.netbridge.FeatureGattTestDevice.Companion.advance
import com.gw7.netbridge.hfp.HfpAutoConnectStateMachine
import com.gw7.netbridge.hfp.HfpAutoConnectStateStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class LinkPowerTimerSchedulerTest {
    private val context = RuntimeEnvironment.getApplication()
    private val handler = Handler(Looper.getMainLooper())
    private val alarms = shadowOf(checkNotNull(context.getSystemService(AlarmManager::class.java)))
    private val events = mutableListOf<String>()
    private var interactive = true
    private val scheduler = LinkPowerTimerScheduler(
        context = context,
        handler = handler,
        isInteractive = { interactive },
        isDestroyed = { false },
        onAlarmStarted = { events.add("alarm started") },
        onAlarmFinished = { events.add("alarm finished") }
    )

    @After
    fun cancelTimers() {
        scheduler.cancelAlarms()
        handler.removeCallbacksAndMessages(null)
    }

    @Test
    fun interactiveAndShortScreenOffDelaysUseOnlyTheHandler() {
        scheduler.schedule(2_000L, Any(), Runnable { events.add("interactive") })
        assertTrue(alarms.scheduledAlarms.isEmpty())
        advance(1_999L)
        assertTrue(events.isEmpty())
        advance(1L)
        assertEquals(listOf("interactive"), events)

        interactive = false
        scheduler.schedule(999L, Any(), Runnable { events.add("short") })
        assertTrue(alarms.scheduledAlarms.isEmpty())
        advance(998L)
        assertEquals(listOf("interactive"), events)
        advance(1L)
        assertEquals(listOf("interactive", "short"), events)
    }

    @Test
    fun screenOffWakeupAlarmDispatchesOnceWithStartAndFinishCallbacks() {
        interactive = false
        val deadline = SystemClock.elapsedRealtime() + 1_000L
        scheduler.schedule(1_000L, Any(), Runnable { events.add("action") })

        val alarm = alarms.scheduledAlarms.single()
        assertEquals("NetBridge:LinkPower", alarm.tag)
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.type)
        assertEquals(deadline, alarm.triggerAtMs)

        alarms.fireAlarm(alarm)
        advance(0L)
        assertEquals(listOf("alarm started", "action", "alarm finished"), events)
        advance(1_000L)
        assertEquals(listOf("alarm started", "action", "alarm finished"), events)
    }

    @Test
    fun replacingATokenIgnoresItsStaleAlarmEvenAfterTheHandlerFires() {
        interactive = false
        val token = Any()
        scheduler.schedule(1_000L, token, Runnable { events.add("old") })
        val oldListener = checkNotNull(alarms.scheduledAlarms.single().onAlarmListener)
        scheduler.schedule(2_000L, token, Runnable { events.add("new") })
        val newListener = checkNotNull(alarms.scheduledAlarms.single().onAlarmListener)
        assertNotSame(oldListener, newListener)

        oldListener.onAlarm()
        advance(1_000L)
        assertTrue(events.isEmpty())
        assertSame(newListener, alarms.scheduledAlarms.single().onAlarmListener)
        advance(1_000L)
        newListener.onAlarm()

        assertEquals(listOf("new"), events)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test
    fun cancelRemovesAlarmAndHandlerCallbackForOneToken() {
        interactive = false
        val token = Any()
        scheduler.schedule(1_000L, token, Runnable { events.add("cancelled") })
        val listener = checkNotNull(alarms.scheduledAlarms.single().onAlarmListener)
        scheduler.schedule(2_000L, Any(), Runnable { events.add("retained") })

        scheduler.cancel(token)
        assertEquals(1, alarms.scheduledAlarms.size)
        listener.onAlarm()
        advance(1_000L)
        assertTrue(events.isEmpty())
        advance(1_000L)
        assertEquals(listOf("retained"), events)
    }

    @Test
    fun cancelAlarmsRemovesEveryAlarmAndLeavesHandlerFallbacks() {
        interactive = false
        scheduler.schedule(1_000L, Any(), Runnable { events.add("first") })
        scheduler.schedule(2_000L, Any(), Runnable { events.add("second") })
        val listeners = alarms.scheduledAlarms.map { checkNotNull(it.onAlarmListener) }

        scheduler.cancelAlarms()

        assertTrue(alarms.scheduledAlarms.isEmpty())
        listeners.forEach { it.onAlarm() }
        assertTrue(events.isEmpty())
        advance(2_000L)
        assertEquals(listOf("first", "second"), events)
    }

    @Test
    fun hfpTurboTimersUseTheHandlerBelowOneSecondAndWakeupAtOneSecond() {
        val priorBleState = BleCentralKeepAliveState.snapshot.value
        val priorHfpState = HfpAutoConnectStateStore.snapshot.value
        val controller = Robolectric.buildService(BleCentralKeepAliveService::class.java).create()
        val service = controller.get()
        try {
            val hfp = ReflectionHelpers.getField<Lazy<HfpAutoConnectStateMachine>>(
                service.hfpCalls, "hfp\$delegate"
            ).value
            val turboTimers = ReflectionHelpers.getField<TimerScheduler>(hfp, "turboTimers")
            val serviceAlarms = shadowOf(checkNotNull(service.getSystemService(AlarmManager::class.java)))
            shadowOf(checkNotNull(service.getSystemService(PowerManager::class.java))).setIsInteractive(false)

            assertSame(service.powerTimers.wakeupTimers, turboTimers)
            turboTimers.schedule(999L, Any(), Runnable { events.add("short") })
            assertTrue(serviceAlarms.scheduledAlarms.isEmpty())

            turboTimers.schedule(1_000L, Any(), Runnable { events.add("long") })
            val alarm = serviceAlarms.scheduledAlarms.single()
            assertEquals("NetBridge:LinkPower", alarm.tag)
            assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.type)
            advance(999L)
            assertEquals(listOf("short"), events)
            advance(1L)
            assertEquals(listOf("short", "long"), events)
        } finally {
            try {
                controller.destroy()
            } finally {
                BleCentralKeepAliveState.update(priorBleState)
                HfpAutoConnectStateStore.update(priorHfpState)
                WearSysProxySettingsEnforcer.resetRuntimeTypeKickGuardForTest()
            }
        }
    }
}
