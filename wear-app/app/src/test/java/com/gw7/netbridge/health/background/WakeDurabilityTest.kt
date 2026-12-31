package com.gw7.netbridge.health.background

import android.content.ContentValues
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.hardware.Sensor
import android.hardware.SensorManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSensorManager
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WakeBoundaryDecisionTest {
    @Test fun repeatedWakeDoesNotMoveMonotonicEndpointOrRecordedWallWake() {
        val bed = ExplicitSleepBoundary(1_000_000_000L, 1_000L)
        val owner = ManualNightBounds(bed)
        val first = owner.latchWake(ExplicitSleepBoundary(29_800_000_000L, 29_800L))
        val repeat = owner.latchWake(ExplicitSleepBoundary(30_500_000_000L, 30_500L))
        assertSame(first, repeat)
        assertEquals(29_800_000_000L, repeat.elapsedNanos)
        assertEquals(29_800L, repeat.utcMs)
        assertSame(first, owner.wake)
        // New explicit/automatic session starts with a fresh latch.
        val newOwner = ManualNightBounds(null)
        assertEquals(30_500_000_000L,
            newOwner.latchWake(ExplicitSleepBoundary(30_500_000_000L, 30_500L)).elapsedNanos)
        assertNull(newOwner.wake)
    }

    @Test fun delayedExplicitBoundaryAndIncoherentClockNeverBecomeObservedBed() {
        val bed = ExplicitSleepBoundary(1_000_000_000L, 10_000L)
        val receipt = ExplicitSleepBoundary(3_000_000_000L, 12_000L)
        assertSame(bed, acceptedExplicitBoundary(bed, receipt))
        assertNull(acceptedExplicitBoundary(bed, receipt.copy(elapsedNanos = 3_000_000_001L)))
        assertNull(acceptedExplicitBoundary(bed, receipt.copy(utcMs = 20_000L)))
        assertNull(acceptedExplicitBoundary(bed, receipt.copy(elapsedNanos = 999_999_999L)))
        assertNull(ManualNightBounds(bed, receipt.copy(elapsedNanos = 3_000_000_001L)).bed)
        val owner = ManualNightBounds(bed, receipt, 7L)
        assertSame(bed, owner.bed)
        val stopped = owner.latchWake(ExplicitSleepBoundary(4_000_000_000L, 13_000L), evidenceAllowed = false)
        assertNull(owner.wake)
        assertSame(stopped, owner.stopBoundary)
        assertSame(stopped, owner.latchWake(ExplicitSleepBoundary(5_000_000_000L, 14_000L)))
        assertNull(owner.wake)
        assertNotEquals(owner.id, ManualNightBounds(bed, receipt, 7L).id)
    }

    @Test fun selectedStepScaleAgeDoesNotBorrowNewestBundleTimestamp() {
        val access = StepAccessScope(1, "2026-12-28", "Europe/Kyiv", 0L, "consent", "grant")
        val id = StepIdentity(access, "generation")
        val selected = StepWakeObservation(id, 115, 1000L, StepWakeScale.HARDWARE, "hardware")
        val other = StepWakeObservation(id, 105, 11_000L, StepWakeScale.WHS_DAILY, "daily")
        assertTrue(selected.isFreshAt(10_999L))
        assertTrue(selected.isFreshAt(11_000L))
        assertFalse(selected.isFreshAt(11_001L))
        assertTrue(other.isFreshAt(11_001L))
        assertEquals(11_000L, StepWakeEvidence(id, listOf(selected, other)).observedElapsedMs)
        assertFalse(selected.isFreshAt(999L))
    }

    @Test fun temperatureWaitsForGenuineLateOnBodyAndAbortsOnRevocation() = runBlocking {
        val epochs = MutableStateFlow(0L)
        val revision = MutableStateFlow(4L)
        val manual = MutableStateFlow(false)
        val contact = AtomicBoolean(false)
        val ready = async {
            awaitTemperatureContact(epochs, revision, 4L, manual) { contact.get() && it == epochs.value }
        }
        yield()
        assertFalse("unknown is not on-body", ready.isCompleted)
        contact.set(true); epochs.value = 1L
        assertEquals(1L, withTimeout(2000L) { ready.await() })
        contact.set(false); epochs.value = 2L
        val revoked = async {
            awaitTemperatureContact(epochs, revision, 4L, manual) { contact.get() && it == epochs.value }
        }
        yield(); assertFalse(revoked.isCompleted)
        revision.value = 5L
        assertNull(withTimeout(2000L) { revoked.await() })
        val busy = async {
            awaitTemperatureContact(epochs, revision, 5L, manual) { contact.get() && it == epochs.value }
        }
        yield(); assertFalse(busy.isCompleted)
        manual.value = true
        assertNull(withTimeout(2000L) { busy.await() })
    }

    @Test fun suspendedPrepPastNoonRecomputesWindowWithoutCallback() {
        val zone = ZoneId.of("Europe/Kyiv")
        val settings = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
        val noon = LocalDate.parse("2026-12-28").atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(PreEligibility.READY, preTimeEligibility(settings, noon - 10L, null, zone))
        assertEquals(10L, preCheckDelay(noon - 10L, zone))
        assertEquals(PreEligibility.OUTSIDE_WINDOW, preTimeEligibility(settings, noon + 60_000L, null, zone))
        assertTrue(preCheckDelay(noon + 60_000L, zone) in 1L..30_000L)
    }

    @Test fun staleImplicitStartsNeverDowngradeActiveButStopRemainsExplicit() {
        assertTrue(ignoreImplicitNightDowngrade(true, false, false, false))
        assertFalse(ignoreImplicitNightDowngrade(true, false, false, true))
        assertFalse(ignoreImplicitNightDowngrade(true, false, true, false))
        assertFalse(ignoreImplicitNightDowngrade(false, false, false, false))
    }

    @Test fun fastPermissionLossDoesNotWaitForThirtySecondStoreCheckOrForAcc() = runBlocking {
        val valid = AtomicBoolean(true)
        val opened = CompletableDeferred<Unit>()
        val invalidated = AtomicInteger()
        val released = AtomicInteger()
        val owner = launch {
            guardedPreparation(MutableStateFlow(false), MutableStateFlow(4L), 4L,
                allowed = { true }, checkDelay = { 30_000L },
                onInvalid = { invalidated.incrementAndGet() },
                fastAllowed = valid::get, fastCheckDelayMs = 1L) {
                try { opened.complete(Unit); awaitCancellation() }
                finally { released.incrementAndGet() }
            }
        }
        withTimeout(2000L) { opened.await() }
        valid.set(false)
        withTimeout(2000L) { owner.join() }
        assertEquals(1, invalidated.get())
        assertEquals(1, released.get())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WakeDurabilityTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val journal get() = File(context.noBackupFilesDir, "loxis-pending-wake-v1")
    private val zone = ZoneId.of("Europe/Kyiv")
    private val wake = LocalDate.parse("2026-12-28").atTime(6, 0).atZone(zone).toInstant().toEpochMilli()
    private val settings = HealthSettings(enabled = true, passive = true, overnight = true, sleepV2 = true)

    @After fun close() {
        HealthRecordStore.closeForTest(context)
        PendingPreWake.restore(context)
        PendingPreWake.revoke(PendingPreWake.generation())
        PendingPreWake.forgetProcessForTest()
    }

    private suspend fun asleepStore(): HealthRecordStore {
        val store = HealthRecordStore(context)
        store.configure(HealthSettings(), wake - 120_000)
        store.configure(settings, wake - 119_000)
        ShadowSystemClock.advanceBy(2L, TimeUnit.MINUTES)
        assertTrue(store.activity(wake - 1_000L, true, wake - 1_000L))
        return store
    }

    private fun db(): SQLiteDatabase =
        SQLiteDatabase.openDatabase(File(context.noBackupFilesDir, "loxis-health-v1.db").absolutePath,
            null, SQLiteDatabase.OPEN_READWRITE)

    private suspend fun fullQueueStillCommitsWake(rows: Boolean) {
        var store = asleepStore()
        HealthRecordStore.closeForTest(context)
        db().use { d ->
            d.beginTransaction()
            try {
                val count = if (rows) 8_191 else 1
                for (i in 0 until count) d.insertOrThrow("queue", null, ContentValues().apply {
                    put("id", "wake-test-filler-$i")
                    put("mode", "manual")
                    put("created", wake)
                    put("bytes", if (rows) 20L else 8L * 1024 * 1024)
                    put("record", "{}")
                })
                d.setTransactionSuccessful()
            } finally { d.endTransaction() }
        }
        store = HealthRecordStore(context)
        assertTrue(store.applyActivityState(wake, false, wake))
        assertFalse(store.enqueueActivityEvent(wake, false, wake))
        // Kill/recreate after local transition, before the history enqueue.
        HealthRecordStore.closeForTest(context)
        PendingPreWake.forgetProcessForTest()
        store = HealthRecordStore(context)
        assertNull(store.asleepSince())
        assertTrue(store.observedWakeSince(wake))
        assertEquals(PreEligibility.POST_WAKE, store.preEligibility(settings, wake + 31 * 60_000L, zone))
        val id = stableId("sleep:$wake:false")
        HealthRecordStore.closeForTest(context)
        db().use { d ->
            d.rawQuery("SELECT count(*) FROM seen WHERE id=?", arrayOf(id)).use {
                assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0))
            }
            d.delete("queue", "id LIKE ?", arrayOf("wake-test-filler-%"))
        }
        store = HealthRecordStore(context)
        assertTrue(store.activity(wake, false, wake + 1L))
        assertFalse(store.activity(wake, false, wake + 2L))
        assertEquals(1, store.pending(8).count { it.id == id })
    }

    @Test fun full8192RowOutboxDoesNotRollbackWakeAndRetriesExactlyOnce() = runBlocking {
        fullQueueStillCommitsWake(rows = true)
    }

    @Test fun full8MiBOutboxDoesNotRollbackWakeAndRetriesExactlyOnce() = runBlocking {
        fullQueueStillCommitsWake(rows = false)
    }

    @Test fun failedJournalWriteKeepsProcessFenceAndSqliteRemainsDurableFallback() = runBlocking {
        var store = asleepStore()
        val token = PendingPreWake.armForPersistence(context, wake)
        assertFalse(PendingPreWake.persist(token) { throw java.io.IOException("injected test failure") })
        assertSame(token, PendingPreWake.current())
        assertEquals(PreEligibility.POST_WAKE, store.preEligibility(settings, wake, zone))
        // SQLite success, not merely in-memory fence, is the survival proof.
        store.markAwake(wake, token)
        PendingPreWake.complete(token)
        HealthRecordStore.closeForTest(context)
        PendingPreWake.forgetProcessForTest()
        store = HealthRecordStore(context)
        store.settings()
        assertNull(store.asleepSince())
        assertTrue(store.observedWakeSince(wake))
        assertEquals(PreEligibility.POST_WAKE, store.preEligibility(settings, wake + 31 * 60_000L, zone))
        assertNull(PendingPreWake.current())
    }

    @Test fun processDeathAfterDurableButtonJournalBeforeSqliteStillRecoversWake() = runBlocking {
        var store = asleepStore()
        val token = PendingPreWake.armDurable(context, wake)
        assertTrue("manual command journal must precede SQL", journal.isFile)
        assertEquals(wake - 1_000L, store.asleepSince())
        // No invocation of markAwake or commit before losing the process.
        HealthRecordStore.closeForTest(context)
        PendingPreWake.forgetProcessForTest()
        store = HealthRecordStore(context)
        assertEquals(token.id, PendingPreWake.current()?.id)
        store.settings() // ordinary cold-start entry repairs the durable control
        assertNull(store.asleepSince())
        assertTrue(store.observedWakeSince(wake))
        assertEquals(PreEligibility.POST_WAKE, store.preEligibility(settings, wake + 31 * 60_000L, zone))
        assertFalse(journal.exists())
        assertNull(PendingPreWake.current())
    }

    @Test fun processDeathAfterSqliteBeforeJournalDeletePreservesNewerAsleep() = runBlocking {
        var store = asleepStore()
        val token = PendingPreWake.armDurable(context, wake)
        store.markAwake(wake, token)
        val fresh = wake + 1_000L
        assertTrue(store.activity(fresh, true, fresh))
        HealthRecordStore.closeForTest(context)
        PendingPreWake.forgetProcessForTest()
        store = HealthRecordStore(context)
        store.settings()
        assertEquals(fresh, store.asleepSince())
        assertTrue(store.scheduledNightAllowed(settings, fresh))
        assertEquals(PreEligibility.POST_WAKE, store.preEligibility(settings, fresh, zone))
        assertNull(PendingPreWake.current())
    }

    @Test fun delayedPrepAndContinuousServiceCommandsDoNotChangeAcceptedActiveState() {
        val controller = Robolectric.buildService(OvernightService::class.java).create()
        val service = controller.get()
        val field = OvernightService::class.java.getDeclaredField("night").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val requested = field.get(service) as MutableStateFlow<Boolean>
        requested.value = true
        try {
            // This is the accepted active/tail owner, with no sensor callback.
            service.onStartCommand(Intent().putExtra("pre", true).putExtra("night", false), 0, 1)
            assertTrue(requested.value)
            service.onStartCommand(Intent().putExtra("pre", false).putExtra("night", false), 0, 2)
            assertTrue(requested.value)
        } finally { controller.destroy() }
    }

    @Test fun delayedWakeFromPriorSessionCannotStopCurrentSession() {
        val controller = Robolectric.buildService(OvernightService::class.java).create()
        val service = controller.get()
        val night = OvernightService::class.java.getDeclaredField("night").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val requested = night.get(service) as MutableStateFlow<Boolean>
        val bed = ExplicitSleepBoundary(1_000_000_000L, 1000L)
        val old = ManualNightBounds(bed)
        val current = ManualNightBounds(bed)
        OvernightService::class.java.getDeclaredField("manualBounds").apply { isAccessible = true }.set(service, current)
        requested.value = true
        try {
            service.onStartCommand(Intent().setAction(OvernightService.ACTION_WAKE_NOW)
                .putExtra("loxis.health.wakeSession", old.id), 0, 1)
            assertTrue(requested.value)
            assertNull(current.stopBoundary)
            assertNull(old.stopBoundary)
        } finally { controller.destroy() }
    }

    @Test fun shortContactLossInvalidatesOldTemperatureLeaseEvenAfterReturn() {
        val manager = context.getSystemService(SensorManager::class.java)
        val shadow = Shadows.shadowOf(manager)
        val offbody = ShadowSensor.newInstance(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
        shadow.addSensor(offbody)
        val changes = AtomicInteger()
        val wrist = WristContact(context) { changes.incrementAndGet() }
        wrist.register()
        try {
            val listener = shadow.listeners.single { shadow.hasListener(it, offbody) }
            fun emit(value: Float) {
                val e = ShadowSensorManager.createSensorEvent(1, Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
                e.sensor = offbody
                e.values[0] = value
                listener.onSensorChanged(e)
            }
            assertFalse(wrist.validTemperatureContact(wrist.temperatureContactEpoch.value))
            emit(1f)
            val first = wrist.temperatureContactEpoch.value
            assertTrue(wrist.validTemperatureContact(first))
            emit(0f)
            assertFalse(wrist.validTemperatureContact(first))
            emit(1f)
            assertFalse(wrist.validTemperatureContact(first))
            assertTrue(wrist.validTemperatureContact(wrist.temperatureContactEpoch.value))
            emit(Float.NaN)
            assertFalse(wrist.validTemperatureContact(wrist.temperatureContactEpoch.value))
            assertEquals(4, changes.get())
        } finally { wrist.unregister() }
        assertFalse(wrist.validTemperatureContact(wrist.temperatureContactEpoch.value))
    }
}
