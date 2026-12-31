package com.gw7.netbridge.health.background

import android.Manifest
import android.app.AlarmManager
import android.app.job.JobScheduler
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.BatteryManager
import android.provider.Settings
import com.gw7.netbridge.health.ipc.HealthTrackers
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.TimeUnit

class StillScheduleClockTest {
    @Test fun stillAlarmTypeFollowsOvernightSleep() {
        assertEquals(AlarmManager.ELAPSED_REALTIME, HealthBackground.stillAlarmType(true))
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, HealthBackground.stillAlarmType(false))
    }

    @Test fun wallChangesDoNotAdvanceOrDelayMonotonicDue() {
        val start = StillClock(1000L, 1_000_000L, 7)
        val plan = StillDue.create(start, 600_000L, 4)
        assertEquals(plan, StillDue.decode(plan.encode()))
        val wallForward = StillClock(1010L, 50_000_000L, 7)
        val wallBack = StillClock(1010L, 1L, 7)
        assertEquals(599_990L, plan.delay(wallForward))
        assertEquals(plan.delay(wallForward), plan.delay(wallBack))
        assertFalse(plan.canClaim(plan.generation, wallForward))
        assertTrue(plan.canClaim(plan.generation, wallBack.copy(elapsed=601_000L)))
        assertFalse(plan.canClaim("stale", wallBack.copy(elapsed=601_000L)))
    }

    @Test fun rebootUsesWallOnlyForBoundedRecoveryAndOldDeliveryCannotClaim() {
        val start = StillClock(1000L, 10_000_000L, 1)
        val plan = StillDue.create(start, 120_000L, 4)
        val reboot = StillClock(10L, 10_030_000L, 2)
        assertEquals(90_000L, plan.delay(reboot))
        assertFalse(plan.canClaim(plan.generation, reboot.copy(elapsed=200_000L)))
        assertEquals(0L, plan.delay(reboot.copy(wall=11_000_000L)))
        assertEquals(120_000L, plan.delay(reboot.copy(wall=0L)))
        assertNull(StillDue.decode("incomplete"))
    }

    @Test fun independentSensorRoutesDoNotOpenMotionForUnsupportedOrDeniedRequests() {
        val hr = HealthTrackers.HEART_RATE_CONTINUOUS
        val beat = HealthTrackers.HEART_BEAT_CONTINUOUS
        val acc = HealthTrackers.ACCELEROMETER_CONTINUOUS
        val both = HealthSettings(enabled=true, stressMode=StressMode.CONTINUOUS)
        val stressOnly = both.copy(heartRateMode=HeartRateMode.MANUAL_ONLY)
        assertEquals(StillRoutes(emptySet(), StillResult.UNAVAILABLE), stillRoutes(stressOnly, setOf(hr, acc)) { true })
        assertEquals(StillRoutes(emptySet(), StillResult.UNAVAILABLE), stillRoutes(both, setOf(hr, beat)) { true })
        assertEquals(StillRoutes(emptySet(), StillResult.PERMISSION), stillRoutes(both, setOf(hr, beat, acc)) { it == acc })
        assertEquals(StillRoutes(setOf(hr), null), stillRoutes(both, setOf(hr, acc)) { true })
        assertEquals(StillRoutes(setOf(beat), null), stillRoutes(both, setOf(hr, beat, acc)) { it != hr })
        assertEquals(StillRoutes(setOf(hr), null), stillRoutes(both, setOf(hr, beat, acc)) { it != beat })
        assertEquals(StillRoutes(emptySet(), StillResult.INTERRUPTED),
            stillRoutes(both.copy(enabled=false), setOf(hr, beat, acc)) { true })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class StillScheduleGenerationTest {
    private val app = RuntimeEnvironment.getApplication()
    private val settings = HealthSettings(enabled=true)
    private val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
    private val jobs = app.getSystemService(JobScheduler::class.java)

    private fun prepare(): StillDue {
        HealthBackground.ensureStillScheduled(app, HealthSettings())
        HealthBackground.ensureStillScheduled(app, settings)
        return checkNotNull(HealthBackground.readStillPlan(app))
    }

    private fun assertCurrent(plan: StillDue) {
        assertEquals(plan, HealthBackground.readStillPlan(app))
        assertEquals(1, alarms.scheduledAlarms.size)
        val intent = shadowOf(checkNotNull(alarms.scheduledAlarms.single().operation)).savedIntent
        assertEquals(plan.generation, intent.getStringExtra(HealthBackground.EXTRA_STILL_GENERATION))
        assertEquals("loxis-health://still/${plan.generation}", intent.data.toString())
        assertEquals(plan.generation, jobs.getPendingJob(plan.jobId)?.extras?.getString(HealthBackground.EXTRA_STILL_GENERATION))
    }

    @Test fun enteringAndLeavingSleepRearmAlarmWithoutChangingDueOrGeneration() {
        val first = prepare()
        assertEquals(first.generation, HealthBackground.claimStill(app, first.generation))
        val next = checkNotNull(HealthBackground.readStillPlan(app))
        val trigger = alarms.scheduledAlarms.single().triggerAtTime
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarms.scheduledAlarms.single().type)

        // An active night stops the still alarm from waking the watch.
        HealthBackground.rearmStillAlarmForSleepState(app) { true }
        assertCurrent(next)
        assertEquals(AlarmManager.ELAPSED_REALTIME, alarms.scheduledAlarms.single().type)
        assertEquals(trigger, alarms.scheduledAlarms.single().triggerAtTime)

        // Waking restores the normal daytime delivery guarantee.
        HealthBackground.rearmStillAlarmForSleepState(app) { false }
        assertCurrent(next)
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarms.scheduledAlarms.single().type)
        assertEquals(trigger, alarms.scheduledAlarms.single().triggerAtTime)
        assertTrue(HealthBackground.claimStillCapture(app, first.generation))
    }

    @Test fun sleepTransitionDoesNotResurrectCanceledStillOccurrence() {
        prepare()
        HealthBackground.ensureStillScheduled(app, HealthSettings())
        HealthBackground.rearmStillAlarmForSleepState(app) { true }
        HealthBackground.rearmStillAlarmForSleepState(app) { false }
        assertNull(HealthBackground.readStillPlan(app))
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun alarmWinsAndOldJobOrDuplicateCannotChangeFuturePlan() {
        val first = prepare()
        val originalIntent = shadowOf(checkNotNull(alarms.scheduledAlarms.single().operation)).savedIntent
        assertEquals(first.generation, HealthBackground.claimStill(app, first.generation))
        val next = checkNotNull(HealthBackground.readStillPlan(app))
        assertNotEquals(first.generation, next.generation)
        assertEquals(first.generation, originalIntent.getStringExtra(HealthBackground.EXTRA_STILL_GENERATION))
        assertFalse(HealthBackground.shouldRetryJob(app, first.jobId, first.generation))
        assertFalse(HealthBackground.beginJobDelivery(app, first.jobId, first.generation))
        assertNull(HealthBackground.claimStill(app, first.generation, first.jobId))
        assertNull(HealthBackground.claimStill(app, first.generation))
        assertTrue(HealthBackground.claimStillCapture(app, first.generation))
        assertFalse(HealthBackground.claimStillCapture(app, first.generation))
        assertCurrent(next)
        HealthBackground.reportStill(app, first.generation, StillResult.SYSTEM)
        assertFalse(HealthBackground.claimStillCapture(app, first.generation))
        assertCurrent(next)
    }

    @Test fun jobWinsAndRetrySurvivesEnsureAndStaleTenMinuteDelivery() {
        val first = prepare()
        assertTrue(HealthBackground.beginJobDelivery(app, first.jobId, first.generation))
        assertFalse(HealthBackground.beginJobDelivery(app, first.jobId, first.generation))
        HealthBackground.ensureStillScheduled(app, settings)
        assertCurrent(first)
        assertEquals(first.generation, HealthBackground.claimStill(app, first.generation, first.jobId))
        val ordinary = checkNotNull(HealthBackground.readStillPlan(app))
        assertNull(HealthBackground.claimStill(app, first.generation))
        HealthBackground.finishStillDispatch(first.jobId)
        HealthBackground.endJobDelivery(first.jobId, first.generation)
        assertTrue(HealthBackground.claimStillCapture(app, first.generation))
        HealthBackground.reportStill(app, first.generation, StillResult.NOT_STILL)
        val retry = checkNotNull(HealthBackground.readStillPlan(app))
        assertEquals(120_000L, retry.dueElapsed - retry.createdElapsed)
        assertNotEquals(ordinary.generation, retry.generation)
        HealthBackground.ensureStillScheduled(app, settings)
        assertCurrent(retry)
        assertNull(HealthBackground.claimStill(app, retry.generation))
        ShadowSystemClock.advanceBy(120_000L, TimeUnit.MILLISECONDS)
        assertEquals(retry.generation, HealthBackground.claimStill(app, retry.generation))
        val afterRetry = checkNotNull(HealthBackground.readStillPlan(app))
        assertNull(HealthBackground.claimStill(app, ordinary.generation, ordinary.jobId))
        assertCurrent(afterRetry)
        assertFalse(HealthBackground.claimStillCapture(app, first.generation))
    }

    @Test fun canceledOrStaleGenerationCannotClaimAfterReenableAndPassiveThrottleSurvives() {
        val first = prepare()
        val prefs = app.getSharedPreferences("loxis_health_sched_v1", Context.MODE_PRIVATE)
        prefs.edit().putLong("lastPassiveFlushMs", 12345L).commit()
        HealthBackground.ensureStillScheduled(app, HealthSettings())
        assertNull(HealthBackground.readStillPlan(app))
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertEquals(12345L, prefs.getLong("lastPassiveFlushMs", 0L))
        HealthBackground.ensureStillScheduled(app, settings)
        val next = checkNotNull(HealthBackground.readStillPlan(app))
        assertNotEquals(first.generation, next.generation)
        assertNull(HealthBackground.claimStill(app, first.generation))
        assertCurrent(next)
    }

    @Test fun bootRebasesPendingOccurrenceAndInvalidatesQueuedDelivery() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        val first = prepare()
        assertEquals(first.generation, HealthBackground.claimStill(app, first.generation))
        val old = checkNotNull(HealthBackground.readStillPlan(app))
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 8)
        HealthBackground.boot(app, reboot=true)
        assertNull(HealthBackground.claimStill(app, old.generation, old.jobId))
        assertFalse(HealthBackground.claimStillCapture(app, first.generation))
        HealthBackground.ensureStillScheduled(app, settings)
        val next = checkNotNull(HealthBackground.readStillPlan(app))
        assertNotEquals(old.generation, next.generation)
        assertCurrent(next)
    }

    @Test fun unsupportedStressOnlyStartsNeitherSensorNorWakeLock() = runBlocking {
        val config = settings.copy(heartRateMode=HeartRateMode.MANUAL_ONLY, stressMode=StressMode.CONTINUOUS)
        val store = HealthRecordStore(app)
        store.configure(config, System.currentTimeMillis())
        shadowOf(app).grantPermissions(Manifest.permission.BODY_SENSORS, "android.permission.BODY_SENSORS_BACKGROUND")
        shadowOf(app.getSystemService(BatteryManager::class.java)).setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 90)
        val sensor = shadowOf(app.getSystemService(SensorManager::class.java))
        sensor.addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
        sensor.addSensor(ShadowSensor.newInstance(Sensor.TYPE_HEART_RATE))
        val before = ShadowPowerManager.getLatestWakeLock()
        try {
            assertEquals(StillResult.UNAVAILABLE, HeartMonitor(app, store, config).stillWindow())
            assertSame(before, ShadowPowerManager.getLatestWakeLock())
            assertTrue(sensor.listeners.isEmpty())
        } finally { store.configure(HealthSettings(), System.currentTimeMillis()) }
    }

    @Test fun revokeDuringSilentCollectionCancelsWithinExistingPollBound() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val revoked = java.util.concurrent.atomic.AtomicBoolean(false)
        val work = launch {
            HealthBackground.interruptibleStillWindow({ !revoked.get() }) {
                entered.complete(Unit)
                try { awaitCancellation() } finally { released.complete(Unit) }
            }
        }
        withTimeout(3_000L) {
            entered.await()
            revoked.set(true)
            released.await()
            work.join()
        }
    }
}
