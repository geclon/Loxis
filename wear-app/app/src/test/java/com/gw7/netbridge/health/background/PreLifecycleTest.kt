package com.gw7.netbridge.health.background

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.PublicSensorClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSensorManager
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.TimeUnit
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private val auto = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
private val kyiv = ZoneId.of("Europe/Kyiv")
private fun instant(zone: ZoneId, date: String, hour: Int, minute: Int = 0) =
    LocalDate.parse(date).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

class PreLifecycleTest {
    @Test fun autoPostWakeSuppressesEveryMorningTickUntilNextEvening() {
        val wake = instant(kyiv, "2026-12-28", 6)
        for ((hour, minute) in listOf(6 to 0, 6 to 31, 7 to 18, 11 to 59, 12 to 0, 19 to 59)) {
            assertEquals(PreEligibility.POST_WAKE, preTimeEligibility(auto,
                instant(kyiv, "2026-12-28", hour, minute), wake, kyiv))
        }
        assertEquals(PreEligibility.READY, preTimeEligibility(auto, instant(kyiv, "2026-12-28", 20), wake, kyiv))
        // An actual wake exactly on a window start does not re-arm that window.
        val evening = instant(kyiv, "2026-12-28", 20)
        assertEquals(instant(kyiv, "2026-12-29", 20), nextPreWindowAfterWake(auto, evening, kyiv))
    }

    @Test fun scheduledSuppressionRecomputesNewWindowOnScheduleAndZoneChanges() {
        val wake = instant(kyiv, "2026-12-28", 6)
        val schedule = auto.copy(scheduleStartHour = 22, scheduleEndHour = 7)
        assertEquals(instant(kyiv, "2026-12-28", 21), nextPreWindowAfterWake(schedule, wake, kyiv))
        assertEquals(PreEligibility.POST_WAKE, preTimeEligibility(schedule, instant(kyiv, "2026-12-28", 20, 59), wake, kyiv))
        val revised = schedule.copy(scheduleStartHour = 23)
        assertEquals(instant(kyiv, "2026-12-28", 22), nextPreWindowAfterWake(revised, wake, kyiv))
        val newZone = ZoneId.of("America/New_York")
        val localWake = java.time.Instant.ofEpochMilli(wake).atZone(newZone)
        val day = if (localWake.hour < 20) localWake.toLocalDate() else localWake.toLocalDate().plusDays(1)
        assertEquals(day.atTime(20, 0).atZone(newZone).toInstant().toEpochMilli(),
            nextPreWindowAfterWake(auto, wake, newZone))
        assertEquals(PreEligibility.POST_WAKE, preTimeEligibility(auto, wake - 1000, wake, kyiv))
    }

    @Test fun dstSkippedAndRepeatedHourDoNotCreateAnExtraPrepWindow() {
        val zone = ZoneId.of("Europe/Berlin")
        val schedule = auto.copy(scheduleStartHour = 3, scheduleEndHour = 7)
        val springWake = instant(zone, "2026-03-29", 0, 30)
        assertEquals(instant(zone, "2026-03-30", 2), nextPreWindowAfterWake(schedule, springWake, zone))
        val secondFold = LocalDateTime.parse("2026-10-25T02:15:00").atZone(zone).withLaterOffsetAtOverlap()
            .toInstant().toEpochMilli()
        assertEquals(instant(zone, "2026-10-26", 2), nextPreWindowAfterWake(schedule, secondFold, zone))
    }

    @Test fun permissionPowerOrWindowLossClosesTheOwnerWithoutCallbacks() = runBlocking {
        val manual = MutableStateFlow(false)
        val rev = MutableStateFlow(2L)
        val allowed = AtomicBoolean(true)
        val opened = CompletableDeferred<Unit>()
        val released = AtomicInteger()
        val discarded = AtomicInteger()
        val job = launch {
            guardedPreparation(manual, rev, 2L, { allowed.get() }, { 1L }, { discarded.incrementAndGet() }) {
                try { opened.complete(Unit); awaitCancellation() }
                finally { released.incrementAndGet() }
            }
        }
        withTimeout(2000L) { opened.await() }
        allowed.set(false)
        withTimeout(2000L) { job.join() }
        assertEquals(1, released.get())
        assertEquals(1, discarded.get())
    }

    @Test fun shortActiveWakeTailStillRequiresTwentyMinutesAndResetsOnSleep() {
        val tail = NightTail()
        assertFalse(tail.finished(0L, true))
        assertFalse(tail.finished(19 * 60_000L, true))
        assertFalse(tail.finished(19 * 60_000L + 1, false))
        assertFalse(tail.finished(20 * 60_000L, true))
        assertTrue(tail.finished(40 * 60_000L, true))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PreLifecycleStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @After fun close() = HealthRecordStore.closeForTest(context)

    @Test fun wakePersistsAcrossReopenAllowsFreshAsleepButNotReplayOrPrep() = runBlocking {
        val wake = instant(kyiv, "2026-12-28", 6)
        val store = HealthRecordStore(context)
        store.configure(auto, wake - 120_000)
        store.activity(wake - 1000, true, wake - 1000)
        store.activity(wake, false, wake)
        store.markAwake(wake)
        HealthRecordStore.closeForTest(context)
        val reopened = HealthRecordStore(context)
        val later = wake + 31 * 60_000L
        assertEquals(PreEligibility.POST_WAKE, reopened.preEligibility(auto, later, kyiv))
        reopened.activity(wake - 1, true, wake + 10)
        assertNull(reopened.asleepSince())
        val fresh = wake + 1000
        reopened.activity(fresh, true, fresh)
        assertEquals(fresh, reopened.asleepSince())
        assertFalse(reopened.holdingWake(fresh))
        reopened.markAwake(wake) // stale async finalizer cannot overwrite fresh ASLEEP
        assertEquals(fresh, reopened.asleepSince())
        assertEquals(PreEligibility.POST_WAKE, reopened.preEligibility(auto, fresh, kyiv))
        assertEquals(PreEligibility.READY, reopened.preEligibility(auto, instant(kyiv, "2026-12-28", 20), kyiv))
        reopened.clear()
        assertEquals(PreEligibility.READY, reopened.preEligibility(auto, later, kyiv))
    }

    @Test fun observedWakeAfterUnknownIsEvidenceButUnknownAloneNeverSuppressesPrep() = runBlocking {
        val wake = instant(kyiv, "2026-12-28", 6)
        val store = HealthRecordStore(context)
        store.configure(auto, wake - 10)
        store.activity(wake - 2, true, wake - 2)
        store.activity(wake - 1, null, wake - 1)
        assertEquals(PreEligibility.READY, store.preEligibility(auto, wake - 1, kyiv))
        store.activity(wake, false, wake)
        assertEquals(PreEligibility.POST_WAKE, store.preEligibility(auto, wake, kyiv))
    }

    @Test fun silentRealAccelAndOffbodyAreBothRemovedOnManualOrConsentChange() = runBlocking {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val shadow = Shadows.shadowOf(manager)
        shadow.addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
        shadow.addSensor(ShadowSensor.newInstance(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT))
        for (manualStop in listOf(true, false)) {
            val manual = MutableStateFlow(false)
            val revision = MutableStateFlow(2L)
            val wrist = WristContact(context) {}
            val flushCalls = AtomicInteger()
            val discarded = AtomicInteger()
            val client = PublicSensorClient(context) { _, _ -> flushCalls.incrementAndGet(); true }
            val owner = launch {
                wrist.register()
                try {
                    guardedPreparation(manual, revision, 2L, { true }, { 30_000L }, { discarded.incrementAndGet() }) {
                        client.samples(HealthTrackers.ACCELEROMETER_CONTINUOUS,
                            batchUs = 180_000_000, accelerometerPeriodUs = 40_000).collect {}
                    }
                } finally { wrist.unregister() }
            }
            withTimeout(5000L) {
                while (shadow.listeners.size < 2) delay(1)
            }
            if (manualStop) manual.value = true else revision.value = 3L
            withTimeout(5000L) { owner.join() }
            assertTrue(shadow.listeners.isEmpty())
            assertEquals(1, discarded.get())
            assertEquals(0, flushCalls.get())
        }
    }
    @Test fun pendingManualWakeBlocksNewServiceUntilDurableStoreAndAllowsOnlyNewSleepEvidence() = runBlocking {
        ShadowSystemClock.advanceBy(2, TimeUnit.MINUTES)
        val wake = instant(kyiv, "2026-12-28", 6)
        val store = HealthRecordStore(context)
        store.configure(auto, wake - 120_000)
        store.activity(wake - 1000, true, wake - 1000)
        assertTrue(store.scheduledNightAllowed(auto, wake))
        // Simulate the synchronous button signal with markAwake still blocked
        // behind unrelated SQLite work, and a different service/store instance.
        val token = PendingPreWake.arm(wake)
        try {
            val restartedServiceStore = HealthRecordStore(context)
            assertEquals(PreEligibility.POST_WAKE, restartedServiceStore.preEligibility(auto, wake, kyiv))
            assertFalse(restartedServiceStore.scheduledNightAllowed(auto, wake))
            restartedServiceStore.activity(wake - 1000, true, wake)
            assertFalse(restartedServiceStore.scheduledNightAllowed(auto, wake))
            val fresh = wake + 1000
            restartedServiceStore.activity(fresh, true, fresh)
            assertTrue(restartedServiceStore.scheduledNightAllowed(auto, fresh))
            assertEquals(PreEligibility.POST_WAKE, restartedServiceStore.preEligibility(auto, fresh, kyiv))
            // An old wake transaction may finish after the new true event.
            store.markAwake(token.at, token)
            PendingPreWake.complete(token)
            assertEquals(fresh, restartedServiceStore.asleepSince())
            assertTrue(restartedServiceStore.scheduledNightAllowed(auto, fresh))
            assertEquals(PreEligibility.POST_WAKE, restartedServiceStore.preEligibility(auto, fresh, kyiv))
            val second = PendingPreWake.arm(fresh + 500)
            try {
                PendingPreWake.complete(token) // delayed old ack cannot retire this token
                assertSame(second, PendingPreWake.current())
                assertFalse(restartedServiceStore.scheduledNightAllowed(auto, fresh + 500))
                store.markAwake(second.at, second)
                PendingPreWake.complete(second)
                assertNull(restartedServiceStore.asleepSince())
                assertEquals(PreEligibility.POST_WAKE, restartedServiceStore.preEligibility(auto, fresh + 500, kyiv))
            } finally { PendingPreWake.complete(second) }
        } finally { PendingPreWake.complete(token) }
    }

    @Test fun scheduledNapConsentDoesNotChangePreWindowOrArriveFromPhone() = runBlocking {
        val scheduled = auto.copy(scheduleStartHour = 22, scheduleEndHour = 7)
        val nap = scheduled.copy(daytimeNaps = true)
        val now = instant(kyiv, "2026-12-29", 14)
        val store = HealthRecordStore(context)
        store.configure(nap, now - 60_000L)
        assertTrue(nap.daytimeNapAllowed(14))
        assertFalse(nap.daytimeNapAllowed(22))
        assertFalse(scheduled.daytimeNapAllowed(14))
        assertFalse(nap.withWatchConsent(scheduled).daytimeNaps)
        assertTrue(scheduled.withWatchConsent(nap).daytimeNaps)
        assertFalse(HealthSettings.fromJson(nap.json().apply { remove("daytimeNaps") }).daytimeNaps)
        assertEquals(preTimeEligibility(scheduled, now, null, kyiv), store.preEligibility(nap, now, kyiv))
        assertFalse(store.scheduledNightAllowed(nap, now))
    }

    @Test fun durableRevocationRetiresOnlyItsGenerationAndReleaseCannotMakeOldSnapshotCurrent() = runBlocking {
        val wake = instant(kyiv, "2026-12-28", 6)
        val store = HealthRecordStore(context)
        store.configure(auto, wake - 1)
        val before = PendingPreWake.generation()
        val old = PendingPreWake.arm(wake)
        try {
            val armed = PendingPreWake.generation()
            store.configure(auto.copy(overnight = false), wake + 2)
            assertNull(PendingPreWake.current())
            assertNotSame(armed, PendingPreWake.generation())
            assertNotSame(before, PendingPreWake.generation())
            store.configure(auto, wake + 3)
            val fresh = PendingPreWake.arm(wake + 4)
            try {
                store.markAwake(old.at, old)
                PendingPreWake.complete(old)
                assertSame(fresh, PendingPreWake.current())
                assertEquals(PreEligibility.POST_WAKE, store.preEligibility(auto, wake + 5, kyiv))
            } finally { PendingPreWake.complete(fresh) }
        } finally { PendingPreWake.complete(old) }
    }

    @Test fun offbodyTransitionCancelsSilentPrepAndUnregistersBothListeners() = runBlocking {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val shadow = Shadows.shadowOf(manager)
        val offbody = ShadowSensor.newInstance(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
        shadow.addSensor(offbody)
        shadow.addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
        lateinit var owner: Job
        lateinit var wrist: WristContact
        wrist = WristContact(context) { if (wrist.onBody == false) owner.cancel() }
        owner = launch {
            wrist.register()
            try {
                guardedPreparation(MutableStateFlow(false), MutableStateFlow(2L), 2L,
                    { true }, { 30_000L }, {}) {
                    PublicSensorClient(context).samples(HealthTrackers.ACCELEROMETER_CONTINUOUS).collect {}
                }
            } finally { wrist.unregister() }
        }
        withTimeout(5000L) { while (shadow.listeners.size < 2) delay(1) }
        val listener = shadow.listeners.single { shadow.hasListener(it, offbody) }
        val event = ShadowSensorManager.createSensorEvent(1, Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
        event.sensor = offbody
        event.values[0] = 0f
        listener.onSensorChanged(event)
        withTimeout(5000L) { owner.join() }
        assertTrue(shadow.listeners.isEmpty())
    }

    @Test fun debugPhaseCountersSeparatePrepActiveAndTailAndIgnoreOldLeaseAfterClear() {
        NightPhaseAudit.clear()
        if (NightPhaseAudit.snapshot() == null) return // release has no diagnostics
        val p = NightPhaseAudit.beginPre()
        ShadowSystemClock.advanceBy(90, TimeUnit.SECONDS)
        NightPhaseAudit.endPre(p)
        val a = NightPhaseAudit.beginActive()
        ShadowSystemClock.advanceBy(200, TimeUnit.SECONDS)
        NightPhaseAudit.setTail(true)
        ShadowSystemClock.advanceBy(20, TimeUnit.SECONDS)
        NightPhaseAudit.setTail(true)
        ShadowSystemClock.advanceBy(10, TimeUnit.SECONDS)
        NightPhaseAudit.setTail(false)
        NightPhaseAudit.endActive(a)
        val counters = requireNotNull(NightPhaseAudit.snapshot())
        assertEquals(90_000L, counters["preLeaseMs"])
        assertEquals(230_000L, counters["activeLeaseMs"])
        assertEquals(30_000L, counters["tailMs"])
        NightPhaseAudit.clear()
        NightPhaseAudit.endActive(a)
        assertEquals(0L, NightPhaseAudit.snapshot()?.get("activeLeaseMs"))
    }

}
