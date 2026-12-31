package com.gw7.netbridge.health.background

import android.Manifest
import android.app.AlarmManager
import android.app.job.JobScheduler
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.BatteryManager
import com.gw7.netbridge.R
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class StillRepairPolicyTest {
    @Test fun eitherAcceptedChannelIsEnoughAndBothFailuresAreVisible() {
        assertEquals(StillArmed(false,true), armStillChannels({ error("alarm rejected") }, { true }))
        assertEquals(StillArmed(true,false), armStillChannels({ true }, { false }))
        assertEquals(StillArmed(false,false), armStillChannels({ error("alarm rejected") }, { false }))
        assertFalse(armStillChannels({ false }, { error("job rejected") }).accepted)
    }

    @Test fun configFenceRejectsOldOwnersAtEntryEvenBeforeAnySqlAndOverlappingRevoke() {
        val fence = StillConfigFence()
        val previous = checkNotNull(fence.snapshot())
        fence.begin()
        assertFalse(fence.valid(previous))
        assertNull(fence.snapshot())
        fence.begin()
        fence.end()
        assertNull(fence.snapshot())
        fence.end()
        assertFalse(fence.valid(previous))
        assertTrue(fence.valid(checkNotNull(fence.snapshot())))
    }

    @Test fun fastRevokeCancelsSilentSamplerEvenWhileSlowPolicyCheckIsBlocked() = runBlocking {
        val sampling = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val slowWaiting = CompletableDeferred<Unit>()
        val fast = AtomicBoolean(true)
        var calls = 0
        val work = launch {
            HealthBackground.interruptibleStillWindow({
                if (++calls == 1) true else {
                    slowWaiting.complete(Unit)
                    awaitCancellation()
                }
            }, fastContinue = { fast.get() }) {
                sampling.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
        }
        withTimeout(5000L) {
            sampling.await(); slowWaiting.await()
            fast.set(false)
            stopped.await()
            work.join()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class StillRepairConsentTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val store = HealthRecordStore(ctx)
    private val settings = HealthSettings(enabled=true,passive=true,stressMode=StressMode.CONTINUOUS)
    private val now = System.currentTimeMillis()
    private val jobs = ctx.getSystemService(JobScheduler::class.java)
    private val alarms = shadowOf(ctx.getSystemService(AlarmManager::class.java))
    private val prefs = ctx.getSharedPreferences("loxis_health_sched_v1",Context.MODE_PRIVATE)
    private val routineJob = 0x4c48002

    @Before fun start() = runBlocking {
        HealthBackground.ensureStillScheduled(ctx,HealthSettings())
        store.configure(HealthSettings(),now-60000L)
        store.configure(settings,now-60000L)
        shadowOf(ctx).grantPermissions(Manifest.permission.BODY_SENSORS,
            "android.permission.BODY_SENSORS_BACKGROUND",Manifest.permission.ACTIVITY_RECOGNITION)
        shadowOf(ctx.getSystemService(BatteryManager::class.java)).setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY,90)
    }
    @After fun close() = runBlocking {
        HealthBackground.ensureStillScheduled(ctx, HealthSettings())
        store.configure(HealthSettings(),System.currentTimeMillis())
        HealthRecordStore.closeForTest(ctx)
    }

    private fun prepare(): StillDue {
        HealthBackground.ensureStillScheduled(ctx,settings)
        assertTrue(checkNotNull(jobs.getPendingJob(routineJob)).isPersisted)
        return checkNotNull(HealthBackground.readStillPlan(ctx))
    }
    private fun assertArmed(plan: StillDue) {
        assertEquals(plan, HealthBackground.readStillPlan(ctx))
        assertEquals(plan.generation,prefs.getString("stillArmedGeneration",null))
        assertNull(prefs.getString("stillDeliveryFailure",null))
        assertEquals(plan.generation,jobs.getPendingJob(plan.jobId)?.extras?.getString(HealthBackground.EXTRA_STILL_GENERATION))
        assertEquals(1,alarms.scheduledAlarms.size)
    }

    @Test fun routineWhsRepairRetriesTransientFailureAndReusesHealthyRegistration() = runBlocking {
        android.provider.Settings.Global.putInt(ctx.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 1)
        val config = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
        store.configure(config, now - 60_000L)
        val capabilities = androidx.health.services.client.data.PassiveMonitoringCapabilities(
            emptySet(), emptySet(), emptySet(),
            setOf(androidx.health.services.client.data.UserActivityState.USER_ACTIVITY_ASLEEP))
        val type = androidx.health.services.client.PassiveMonitoringClient::class.java
        var attempts = 0
        var registrations = 0
        val provider = java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            when (method.name) {
                "getCapabilitiesAsync" -> if (++attempts == 1)
                    com.google.common.util.concurrent.Futures.immediateFailedFuture<Any>(IllegalStateException("transient"))
                    else com.google.common.util.concurrent.Futures.immediateFuture(capabilities)
                "setPassiveListenerServiceAsync" -> {
                    registrations++
                    com.google.common.util.concurrent.Futures.immediateVoidFuture()
                }
                "clearPassiveListenerServiceAsync" -> com.google.common.util.concurrent.Futures.immediateVoidFuture()
                else -> error("Unexpected passive client call: ${method.name}")
            }
        } as androidx.health.services.client.PassiveMonitoringClient

        HealthBackground.reconcile(ctx, repairOnly = true) { provider }
        assertFalse(store.hasCurrentActivityRegistration())
        HealthBackground.reconcile(ctx, repairOnly = true) { provider }
        assertTrue("The second repair should confirm a registration", store.hasCurrentActivityRegistration())
        HealthBackground.reconcile(ctx, repairOnly = true) { error("Healthy registration should be reused") }
        assertEquals(2, attempts)
        assertEquals(1, registrations)
    }

    @Test fun staleCandidateCompletionCannotRegisterAReceiverOrChangeTheStillSchedule() {
        val plan = prepare()
        val revision = HealthBackground.consentRevision.value
        val generation = StillNapOwner.generation()
        StillNapOwner.reset(SleepReason.NO_ACTIVITY_GRANT)
        assertFalse(StillNapOwner.observe(ctx, generation, revision, true, true, null) { true })
        assertFalse(StillNapOwner.observe(ctx, StillNapOwner.generation(), revision, true, true, null) { false })
        assertArmed(plan)
    }

    @Test fun bothChannelsFailNoSensorClaimRoutineRepairKeepsDueAndDropsStale() {
        val first=prepare()
        assertNull(HealthBackground.claimStill(ctx,first.generation,fault={ StillArmed(false,false) }))
        val unarmed=checkNotNull(HealthBackground.readStillPlan(ctx))
        assertEquals(600_000L,unarmed.dueElapsed-unarmed.createdElapsed)
        assertNull(prefs.getString("stillArmedGeneration",null))
        assertEquals(ctx.getString(R.string.hw_check_delayed), checkNotNull(HealthBackground.lastStillCheck(ctx)).second)
        assertFalse(HealthBackground.claimStillCapture(ctx,first.generation))
        assertNull(HealthBackground.claimStill(ctx,first.generation,first.jobId))
        HealthBackground.ensureStillScheduled(ctx,settings,repairOnly=true)
        assertArmed(unarmed)
    }

    @Test fun simulatedKillAfterCommitBeforeArmRepairRestoresSuccessorWithoutClaimingOld() {
        val first=prepare()
        val killed = try {
            HealthBackground.claimStill(ctx,first.generation,fault={ throw AssertionError("simulated process death") })
            false
        } catch (e: AssertionError) { e.message == "simulated process death" }
        assertTrue(killed)
        val durable=checkNotNull(HealthBackground.readStillPlan(ctx))
        assertNotEquals(first.generation,durable.generation)
        assertNull(prefs.getString("stillArmedGeneration",null))
        assertTrue(checkNotNull(jobs.getPendingJob(routineJob)).isPersisted)
        assertNull(HealthBackground.currentStillOwner(ctx,first.generation))
        assertNull(HealthBackground.claimStill(ctx,first.generation))
        HealthBackground.ensureStillScheduled(ctx,settings,repairOnly=true)
        assertArmed(durable)
    }

    @Test fun explicitRetryAndRoutineRepairDoNotSlideTwoMinuteNotStillDeadline() {
        val first=prepare()
        assertEquals(first.generation,HealthBackground.claimStill(ctx,first.generation))
        val normal=checkNotNull(HealthBackground.readStillPlan(ctx))
        HealthBackground.reportStill(ctx,first.generation,StillResult.NOT_STILL,fault={ StillArmed(false,false) })
        val retry=checkNotNull(HealthBackground.readStillPlan(ctx))
        assertEquals(120_000L,retry.dueElapsed-retry.createdElapsed)
        assertNotEquals(normal.generation,retry.generation)
        assertNull(HealthBackground.claimStill(ctx,normal.generation,normal.jobId))
        HealthBackground.ensureStillScheduled(ctx,settings)
        assertArmed(retry)
        HealthBackground.ensureStillScheduled(ctx,settings,repairOnly=true)
        assertArmed(retry)
    }

    private val bootJob = 0x4c48001
    private val stillFallbackIds = listOf(0x4c48004, 0x4c48005)
    private val manualOnly = HealthSettings(enabled=true,heartRateMode=HeartRateMode.MANUAL_ONLY)
    private val stillOnly = HealthSettings(enabled=true)

    private suspend fun resetSchedule(config: HealthSettings) {
        store.configure(config,System.currentTimeMillis()-60_000L)
        HealthBackground.ensureStillScheduled(ctx,config)
    }

    // Pause the actual BOOT/SCHEDULE job after its durable settings read, outside
    // the config mutex. A real configure must be able to publish before it resumes.
    private suspend fun pausedJob(id: Int, expected: HealthSettings, change: suspend () -> Unit) = coroutineScope {
        val read = CompletableDeferred<HealthSettings>()
        val release = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) {
            HealthBackground.runJob(ctx,id,afterScheduleRead = {
                read.complete(it)
                release.await()
            })
        }
        try {
            assertEquals(expected,withTimeout(5_000L) { read.await() })
            change()
        } finally {
            release.complete(Unit)
            withTimeout(10_000L) { job.join() }
        }
    }

    private fun assertOneCurrentPair(plan: StillDue) {
        assertArmed(plan)
        assertEquals(1,stillFallbackIds.count { jobs.getPendingJob(it) != null })
        assertTrue(checkNotNull(jobs.getPendingJob(routineJob)).isPersisted)
    }

    @Test fun staleBootManualOnlyAndStaleRoutineDisabledCannotCancelNewSchedule() = runBlocking {
        for ((id,old) in listOf(bootJob to manualOnly,routineJob to HealthSettings())) {
            resetSchedule(old)
            var current: StillDue? = null
            pausedJob(id,old) {
                HealthBackground.configure(ctx,stillOnly)
                current = checkNotNull(HealthBackground.readStillPlan(ctx))
                // Establish the ordinary ten-minute successor using the real claim.
                assertEquals(current!!.generation,HealthBackground.claimStill(ctx,current!!.generation))
                current = checkNotNull(HealthBackground.readStillPlan(ctx))
                assertEquals(600_000L,current!!.dueElapsed-current!!.createdElapsed)
                assertOneCurrentPair(current!!)
            }
            assertOneCurrentPair(checkNotNull(current))
        }
    }

    @Test fun staleBootAndRoutineCannotResurrectDisabledOrManualOnlySchedule() = runBlocking {
        for ((id,next) in listOf(bootJob to HealthSettings(),routineJob to manualOnly)) {
            resetSchedule(stillOnly)
            pausedJob(id,stillOnly) {
                HealthBackground.configure(ctx,next)
                assertNull(HealthBackground.readStillPlan(ctx))
                assertTrue(alarms.scheduledAlarms.isEmpty())
            }
            assertNull(HealthBackground.readStillPlan(ctx))
            assertTrue(alarms.scheduledAlarms.isEmpty())
            assertTrue(stillFallbackIds.none { jobs.getPendingJob(it)!=null })
            assertNull(jobs.getPendingJob(routineJob))
        }
    }

    @Test fun staleJobAndReconfigurePreserveExactNotStillRetryGenerationAndTwoMinuteDue() = runBlocking {
        for (id in listOf(bootJob,routineJob)) {
            resetSchedule(manualOnly)
            var retry: StillDue? = null
            pausedJob(id,manualOnly) {
                HealthBackground.configure(ctx,stillOnly)
                val first=checkNotNull(HealthBackground.readStillPlan(ctx))
                assertEquals(first.generation,HealthBackground.claimStill(ctx,first.generation))
                HealthBackground.reportStill(ctx,first.generation,StillResult.NOT_STILL)
                retry=checkNotNull(HealthBackground.readStillPlan(ctx))
                assertEquals(120_000L,retry!!.dueElapsed-retry!!.createdElapsed)
                HealthBackground.configure(ctx,stillOnly.copy(stressMode=StressMode.CONTINUOUS))
                assertOneCurrentPair(retry!!)
            }
            assertOneCurrentPair(checkNotNull(retry))
        }
    }

    @Test fun overlappingDisableAndManualConfigureRetainPendingProviderReconciliation() = runBlocking {
        resetSchedule(stillOnly)
        val disabledPublished=CompletableDeferred<Unit>()
        val resumeDisable=CompletableDeferred<Unit>()
        val manualRequestedReconcile=AtomicBoolean(false)
        val disabling=launch {
            HealthBackground.configure(ctx,HealthSettings(),
                afterPublication={ disabledPublished.complete(Unit); resumeDisable.await() },
                onReconcile={})
        }
        try {
            withTimeout(5_000L) { disabledPublished.await() }
            assertFalse(store.settings().enabled)
            HealthBackground.configure(ctx,manualOnly,afterPublication={},
                onReconcile={ manualRequestedReconcile.set(true) })
            assertTrue("the latest manual-only configure owes cleanup from the earlier disable",
                manualRequestedReconcile.get())
            assertNull(HealthBackground.readStillPlan(ctx))
            assertNull(jobs.getPendingJob(routineJob))
        } finally { resumeDisable.complete(Unit); disabling.join() }
    }

    private fun record(kind:String): HealthRecord = if (kind=="stress")
        HealthRecord(stableId("still/test/stress"),"stress",now-30000L,now-1000L,
            mapOf("rmssdMs" to 40.0,"sdnnMs" to 30.0),"wear","unknown")
        else HealthRecord(stableId("still/test/hr"),"heartRate",now-1000L,now-1000L,mapOf("bpm" to 65.0),"wear","measured")

    private fun baselineExists(): Boolean =
        SQLiteDatabase.openDatabase(File(ctx.noBackupFilesDir,"loxis-health-v1.db").absolutePath,null,SQLiteDatabase.OPEN_READONLY).use {
            it.rawQuery("SELECT k FROM kv WHERE k='hrv.baseline.v1'",null).use { c -> c.moveToFirst() }
        }

    @Test fun revokeBeforeOrAfterInsertRollsBackBothRecordAndBaseline() = runBlocking {
        val revision=HealthBackground.consentRevision.value
        val stress=store.stressWithBaseline(record("stress"))
        for (row in listOf(record("heartRate"),stress)) {
            assertFalse(store.appendStill(row,settings,revision) { false })
            var checks=0
            assertFalse(store.appendStill(row,settings,revision) { ++checks <= 2 })
            assertEquals(3,checks)
            assertTrue(store.pending(10).isEmpty())
            assertFalse(baselineExists())
        }
        assertFalse(store.appendStill(stress,settings,revision+1) { true })
        shadowOf(ctx).denyPermissions(Manifest.permission.BODY_SENSORS)
        assertFalse(store.appendStill(stress,settings,revision) { true })
        assertFalse(baselineExists())
        shadowOf(ctx).grantPermissions(Manifest.permission.BODY_SENSORS)
        assertTrue(store.appendStill(stress,settings,revision) { true })
        assertEquals(listOf(stress),store.pending(10))
        assertTrue(baselineExists())
    }

    @Test fun queuedStillWriterCannotCommitAfterConfigFenceRevokedWhileSqlWasBlocked() = runBlocking {
        val revision=HealthBackground.consentRevision.value
        val stress=store.stressWithBaseline(record("stress"))
        val locked=CompletableDeferred<Unit>()
        val release=CountDownLatch(1)
        val blocker=launch(Dispatchers.IO) {
            SQLiteDatabase.openDatabase(File(ctx.noBackupFilesDir,"loxis-health-v1.db").absolutePath,null,SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.beginTransaction()
                try { locked.complete(Unit); check(release.await(5,TimeUnit.SECONDS)) }
                finally { db.endTransaction() }
            }
        }
        val token=checkNotNull(HealthBackground.stillConfigFence.snapshot())
        val passed=CompletableDeferred<Unit>()
        val enterSql=CountDownLatch(1)
        try {
            withTimeout(5000L) {
                locked.await()
                val writer=async(Dispatchers.IO) {
                    store.appendStill(stress,settings,revision) {
                        val valid = HealthBackground.stillConfigFence.valid(token)
                        if (passed.complete(Unit)) {
                            // Preserve the pre-revocation answer while the writer queues.
                            // Open the SQL gate after the blocker has released its lock.
                            check(enterSql.await(5, TimeUnit.SECONDS))
                        }
                        valid
                    }
                }
                passed.await()
                HealthBackground.stillConfigFence.begin()
                try {
                    release.countDown()
                    blocker.join()
                    enterSql.countDown()
                    assertFalse(writer.await())
                } finally {
                    enterSql.countDown()
                    HealthBackground.stillConfigFence.end()
                }
            }
        } finally {
            release.countDown()
            enterSql.countDown()
            blocker.join()
        }
        assertTrue(store.pending(10).isEmpty())
        assertFalse(baselineExists())
    }

    @Test fun blockedPeriodicFlushDoesNotHoldConfigurationMutexAndRevokeInvalidatesGuard() = runBlocking {
        val first=prepare()
        shadowOf(ctx.getSystemService(BatteryManager::class.java)).setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY,10)
        val entered=CompletableDeferred<()->Boolean>()
        val release=CompletableDeferred<Unit>()
        val dispatch=launch {
            HealthBackground.runStillCheck(ctx,first.generation,periodicFlush={ _,_,allowed ->
                entered.complete(allowed)
                release.await()
                allowed()
            })
        }
        try {
            val allowed=withTimeout(5000L){ entered.await() }
            assertTrue(allowed())
            val revoke=launch { HealthBackground.configure(ctx,HealthSettings()) }
            try {
                withTimeout(5000L) {
                    while (store.settings().enabled) delay(10)
                    assertFalse(allowed())
                }
            } finally { release.complete(Unit); revoke.join() }
        } finally { release.complete(Unit); dispatch.join() }
        assertTrue(store.pending(10).isEmpty())
    }
}
