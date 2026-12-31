package com.gw7.netbridge.ancs

import android.app.AlarmManager
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class HistoryExpirySchedulerTest {
    @Test fun onePrivateNonWakingAlarmReplacedWithNewEarliestDeadline() {
        val app = RuntimeEnvironment.getApplication()
        val alarms = shadowOf(checkNotNull(app.getSystemService(AlarmManager::class.java)))
        val now = System.currentTimeMillis()
        HistoryExpiryScheduler.schedule(app, now + 120_000)
        HistoryExpiryScheduler.schedule(app, now + 60_000)
        val alarm = alarms.scheduledAlarms.single()
        assertEquals(AlarmManager.RTC, alarm.type)
        assertEquals(now + 60_000, alarm.triggerAtMs)
        assertEquals(HistoryExpiryScheduler.WINDOW_MS, alarm.windowLengthMs)
        assertEquals(0L, alarm.intervalMs)
        val operation = shadowOf(checkNotNull(alarm.operation))
        assertTrue(operation.isImmutable)
        assertTrue(operation.isBroadcast)
        assertEquals(HistoryExpiryReceiver::class.java.name, operation.savedIntent.component?.className)
        assertEquals(HistoryExpiryScheduler.EXPIRE, operation.savedIntent.action)
        assertNull(operation.savedIntent.extras)
        assertNull(operation.savedIntent.data)
        // Empty store/disable is idempotent and leaves no timer behind.
        HistoryExpiryScheduler.schedule(app, null)
        HistoryExpiryScheduler.schedule(app, null)
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun onlyExpiryAndPostUnlockLifecycleEventsCanRequestAReconciliation() {
        listOf(HistoryExpiryScheduler.EXPIRE, Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED).forEach {
            assertTrue(HistoryExpiryReceiver.accepts(it))
        }
        listOf(null, Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_TIME_TICK,
            Intent.ACTION_SHUTDOWN, "other").forEach {
            assertFalse(HistoryExpiryReceiver.accepts(it))
        }
    }
}
