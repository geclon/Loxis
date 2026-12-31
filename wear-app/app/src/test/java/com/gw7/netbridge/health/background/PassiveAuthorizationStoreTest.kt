package com.gw7.netbridge.health.background

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import com.gw7.netbridge.health.ipc.*
import com.gw7.netbridge.health.sync.HealthWire
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class PassiveAuthorizationStoreTest {
    private lateinit var app:Context
    private lateinit var store:HealthRecordStore
    private lateinit var previousZone:TimeZone
    private val boot=9
    private var wallOffset = 0L
    private fun wall() = wallOffset + SystemClock.elapsedRealtime()
    @Before fun setup() {
        previousZone=TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        app=RuntimeEnvironment.getApplication()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        Settings.Global.putInt(app.contentResolver,Settings.Global.BOOT_COUNT,boot)
        ShadowSystemClock.advanceBy(3L,TimeUnit.MINUTES)
        wallOffset = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        store=HealthRecordStore(app, ::wall)
        runBlocking { store.configure(HealthSettings(),System.currentTimeMillis()-10_000L) }
    }
    @After fun close() {
        HealthRecordStore.closeForTest(app)
        TimeZone.setDefault(previousZone)
    }
    private suspend fun configureAndRegister(settings:HealthSettings,activity:Boolean, routes:Set<String>) {
        store.configure(settings,System.currentTimeMillis()-10_000L)
        register(activity,routes)
    }
    private suspend fun register(activity:Boolean,routes:Set<String>) {
        val token=store.beginPassiveRegistration()!!
        assertTrue(store.commitPassiveRegistration(token,activity,routes.isNotEmpty(),routes,SystemClock.elapsedRealtime()))
    }
    private suspend fun activityAuth(previous:ActivityEventAuthorization?=null,
        replay:Boolean=false, kind: ActivityTransitionKind = ActivityTransitionKind.ASLEEP):ActivityEventAuthorization? {
        val receiptElapsed=SystemClock.elapsedRealtime()
        // Frozen Robolectric elapsed time must not be paired with two independently
        // sampled host wall times. A new event occurs exactly at this receipt;
        // later events/replays retain the first event's simulated boot mapping.
        val receiptWall=wall()
        val at=if(replay) requireNotNull(previous).at else receiptWall
        return store.captureActivityAuthorization(at,receiptWall,receiptElapsed,boot,"UTC",
            ActivityGrantFence.current(app)!!,HealthBackground.consentRevision.value,kind)
    }
    private suspend fun callbackAuth(anchor:PassiveCallbackAuthorization?=null):PassiveCallbackAuthorization {
        val elapsed=SystemClock.elapsedRealtime()
        // Advancing Robolectric elapsed time does not advance java.lang.System's host wall clock.
        // Unless testing clock discontinuity, model both receipt clocks from the same boot mapping.
        val wall=anchor?.let { it.receiptWall+(elapsed-it.receiptElapsed) } ?: System.currentTimeMillis()
        return store.capturePassiveAuthorization(wall,elapsed,boot,"UTC",
            ActivityGrantFence.current(app)!!,HealthBackground.consentRevision.value)!!
    }
    private fun point(auth:PassiveCallbackAuthorization, kind:String, daily:Boolean,start:Long,end:Long,count:Double):PassivePoint {
        val offset=auth.receiptWall-auth.receiptElapsed
        val day=Instant.ofEpochMilli(offset+end).atZone(ZoneId.of("UTC")).toLocalDate().toString()
        return PassivePoint("$kind/$daily/$start/$end/$count",kind,offset+start,offset+end,count,daily,day,
            bootSeq=boot,captureZone="UTC",elapsedEndMs=end)
    }

    @Test fun authorizedOvernightWithoutPassiveAndReplayCannotBecomeNewStart() = runBlocking {
        val settings=HealthSettings(enabled=true,overnight=true,sleepV2=true)
        configureAndRegister(settings,true,emptySet())
        val auth=activityAuth()!!
        val at=auth.at
        assertTrue(store.applyActivityState(at,true,at,auth))
        assertFalse(store.enqueueActivityEvent(at,true,at,auth))
        assertTrue(store.scheduledNightAllowed(settings,at,requireAuthorizedActivity=true))
        assertFalse(store.applyActivityState(at,true,at,auth))
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        register(true,emptySet())
        assertNull(activityAuth(auth,replay=true)) // previous registration's replay
        assertFalse(store.scheduledNightAllowed(settings,System.currentTimeMillis(),requireAuthorizedActivity=true))
        val renewed=activityAuth(auth)!!
        val fresh=renewed.at
        assertTrue(store.applyActivityState(fresh,true,fresh,renewed))
        assertTrue(store.scheduledNightAllowed(settings,fresh,requireAuthorizedActivity=true))
    }

    @Test fun delayedAsleepSeparatesWriterDeadlineFromOngoingProofAndRetry() = runBlocking {
        val settings = HealthSettings(enabled = true, passive = true, overnight = true, sleepV2 = true)
        val routes = setOf("steps:daily")
        configureAndRegister(settings, true, routes)
        assertTrue(store.matchingCurrentPassiveRegistration(true, routes))
        assertFalse(store.matchingCurrentPassiveRegistration(false, routes))
        assertFalse(store.matchingCurrentPassiveRegistration(true, emptySet()))
        val event = wall()
        ShadowSystemClock.advanceBy(60L, TimeUnit.MINUTES)
        val receipt = wall()
        val auth = store.captureActivityAuthorization(event, receipt, SystemClock.elapsedRealtime(), boot,
            "UTC", ActivityGrantFence.current(app)!!, HealthBackground.consentRevision.value,
            ActivityTransitionKind.ASLEEP)!!
        assertFalse(store.applyActivityState(event, false, receipt, auth))
        ShadowSystemClock.advanceBy(10L, TimeUnit.MINUTES)
        assertTrue(store.applyActivityState(event, true, receipt, auth))
        assertTrue(store.enqueueActivityEvent(event, true, receipt, auth))
        assertTrue(store.scheduledNightAllowed(settings, wall(), requireAuthorizedActivity = true))
        assertEquals(event, store.verifiedAsleepSince())
        val expired = activityAuth()!!
        ShadowSystemClock.advanceBy(20L, TimeUnit.MINUTES)
        assertTrue(store.scheduledNightAllowed(settings, wall(), requireAuthorizedActivity = true))
        ShadowSystemClock.advanceBy(1L, TimeUnit.MILLISECONDS)
        assertFalse(store.scheduledNightAllowed(settings, wall(), requireAuthorizedActivity = true))
        assertFalse(store.applyActivityState(expired.at, true, expired.at, expired))
        assertFalse(store.enqueueActivityEvent(expired.at, true, expired.at, expired))
        assertEquals(event, store.verifiedAsleepSince())
        ShadowSystemClock.advanceBy(ACTIVE_ASLEEP_MAX_MS - (wall() - event) - 1, TimeUnit.MILLISECONDS)
        assertEquals(event, store.verifiedAsleepSince())
        ShadowSystemClock.advanceBy(1, TimeUnit.MILLISECONDS)
        assertNull(store.verifiedAsleepSince())
        ActivityGrantFence.invalidate()
        assertFalse(store.matchingCurrentPassiveRegistration(true, routes))
        assertNull(store.verifiedAsleepSince())
    }

    @Test fun backdatedWakeUsesCurrentRegistrationGrantAndClock() = runBlocking {
        val settings = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
        configureAndRegister(settings, true, emptySet())
        val asleep = activityAuth()!!
        assertTrue(store.applyActivityState(asleep.at, true, wall(), asleep))
        val beforeRegistration = asleep.registration.beganWall - 1
        ShadowSystemClock.advanceBy(1L, TimeUnit.MINUTES)
        val wake = wall()
        ShadowSystemClock.advanceBy(25L, TimeUnit.MINUTES)
        suspend fun authorize(at: Long, receipt: Long = wall(), kind: ActivityTransitionKind = ActivityTransitionKind.AWAKE) =
            store.captureActivityAuthorization(at, receipt, SystemClock.elapsedRealtime(), boot, "UTC",
                ActivityGrantFence.current(app)!!, HealthBackground.consentRevision.value, kind)
        assertNull(authorize(beforeRegistration))
        assertNull(authorize(wake, wall() + 6_000L))
        assertNull(authorize(wake, kind = ActivityTransitionKind.UNKNOWN))
        val auth = authorize(wake)!!
        assertTrue(store.applyActivityState(wake, false, wall(), auth))
        assertTrue(store.observedWakeSince(wake))
        ShadowSystemClock.advanceBy(35 * 60_000L + 1, TimeUnit.MILLISECONDS)
        assertNull(authorize(wake))
    }

    @Test fun authorizedUnknownDrainsB3AndDurablySuppressesMorningPreparation() = runBlocking {
        exerciseOvernightUnknown(SleepV2State.NATURAL_END)
    }

    @Test fun shortUnknownInterruptsOvernight() = runBlocking {
        exerciseOvernightUnknown(SleepV2State.INTERRUPTED, wakeDelay = 29 * 60_000L)
    }

    @Test fun permissionLossDuringUnknownTailInterruptsOvernight() = runBlocking {
        exerciseOvernightUnknown(SleepV2State.INTERRUPTED) {
            Shadows.shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
            ActivityGrantFence.invalidate()
        }
    }

    @Test fun consentChangeDuringUnknownTailInterruptsOvernight() = runBlocking {
        exerciseOvernightUnknown(SleepV2State.INTERRUPTED) { store.configure(HealthSettings(), wall()) }
    }

    private suspend fun exerciseOvernightUnknown(
        expectedEnd: SleepV2State, wakeDelay: Long = 35 * 60_000L, invalidate: (suspend () -> Unit)? = null,
    ) {
        val zone = ZoneId.of("UTC")
        val start = Instant.ofEpochMilli(System.currentTimeMillis()).atZone(zone).toLocalDate()
            .minusDays(1).atTime(6, 0).atZone(zone).toInstant().toEpochMilli()
        wallOffset = start - SystemClock.elapsedRealtime()
        val settings = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
        store.configure(settings, start - EPOCH_MS)
        register(true, emptySet())
        val asleep = activityAuth()!!
        assertTrue(store.applyActivityState(asleep.at, true, wall(), asleep))
        val revision = HealthBackground.consentRevision.value
        val state = OvernightSleepState(start, scheduled = false, earlyStart = false)
        val diagnostics = SleepDiagnostics()
        val grid = SleepEpochGrid(start, policy = NightCapturePolicy(NightHrProfile.B3), diagnostics = diagnostics)
        val hr = SamsungNightHrControl()
        val wake = start + wakeDelay
        var receivedWake = false
        var invalidated = false
        var finalized = false
        captureSleepEpochs(
            grid = grid, now = ::wall,
            state = {
                state.state(wall(), store.asleepSince() != null, null,
                    store::observedWakeSince, store::observedUnknownAfterSleepSince)
            },
            samples = { flow { awaitCancellation() } },
            append = { error("Expected a batched write") },
            waitMs = { delay ->
                ShadowSystemClock.advanceBy(delay, TimeUnit.MILLISECONDS)
                if (!receivedWake && wall() >= wake) {
                    assertEquals(wake, wall())
                    val unknown = activityAuth(kind = ActivityTransitionKind.UNKNOWN)!!
                    assertTrue(store.applyActivityState(unknown.at, null, wall(), unknown))
                    assertEquals(wake, store.observedUnknownAfterSleepSince(start))
                    assertEquals(PreEligibility.READY, store.preEligibility(settings, wall(), zone))
                    receivedWake = true
                }
                if (invalidate != null && !invalidated && wall() >= wake + EPOCH_MS) {
                    invalidate()
                    assertNull(store.observedUnknownAfterSleepSince(start))
                    invalidated = true
                }
                yield()
            },
            beatTracker = HealthTrackers.HEART_RATE_CONTINUOUS,
            beatSource = SensorSource.SAMSUNG,
            samsungBatches = flow {
                hr.finishRequest.await()
                val tracker = HealthTrackers.HEART_RATE_CONTINUOUS
                val sample = SensorSample(tracker, wall() - 1_000L,
                    listOf(70, 0, 1, 1, 900, 0).map { SensorValue(intValue = it) }, SensorSource.SAMSUNG)
                emit(SensorBatch(tracker, SensorSource.SAMSUNG, listOf(sample)))
                hr.flushed.complete(NightTerminalOutcome.STRICT)
                hr.closedNormally.complete(true)
            },
            nightHr = hr,
            appendBatch = { rows, notify -> store.appendNightBatch(rows, settings, revision, notify) },
            appendTerminal = { rows, notify, allowed ->
                store.appendNightBatch(rows, settings, revision, notify,
                    unknownWakeAt = state.unknownWakeAt, mayCommit = allowed)
            },
            captureContext = { epochs, end ->
                sleepCaptureContext(epochs, nap = false, confirmation = 2,
                    eligibleEnd = end == SleepV2State.NATURAL_END, zone = zone.id)
            },
            onFinalized = { finalized = true },
        )
        assertEquals(expectedEnd, diagnostics.endState)
        assertTrue(receivedWake)
        assertEquals(invalidate != null, invalidated)
        val rows = store.pending(128, includeEnergyContext = true)
        val confirmed = expectedEnd == SleepV2State.NATURAL_END
        assertEquals(confirmed, finalized)
        assertEquals(confirmed, hr.finishRequest.isCompleted)
        if (confirmed) {
            val session = rows.single { it.kind == "sleepSession" }
            assertEquals(wake + 20 * 60_000L, session.endMs)
            val context = rows.single { it.kind == HealthWire.SLEEP_CONTEXT_V1 }
            assertEquals(zone.id, context.timeZoneIdentifier)
            assertEquals(1.0, context.values.getValue("role"), 0.0)
            assertEquals(2.0, context.values.getValue("confirmation"), 0.0)
            assertEquals(70.0, rows.single { it.kind == "sleepEpoch" && it.endMs == session.endMs }
                .values.getValue("hrMedianBpm"), 0.0)
            HealthRecordStore.closeForTest(app)
            store = HealthRecordStore(app, ::wall)
            assertEquals(PreEligibility.POST_WAKE, store.preEligibility(settings, wall(), zone))
        } else {
            assertTrue(rows.none { it.kind == "sleepSession" || it.kind == HealthWire.SLEEP_CONTEXT_V1 })
        }
    }

    @Test fun scheduledDaytimeStartsRequireWatchConsentAndProofEvenWithPendingWake() = runBlocking {
        val settings = HealthSettings(enabled = true, overnight = true, sleepV2 = true,
            scheduleStartHour = 22, scheduleEndHour = 7, daytimeNaps = true)
        val afternoon = Instant.parse("2026-12-29T14:00:00Z").toEpochMilli()
        wallOffset = afternoon - SystemClock.elapsedRealtime()
        store.configure(settings, wall() - 60_000L)
        assertNull(store.automaticSleepMode(settings, afternoon, requireAuthorizedActivity = false))
        register(true, emptySet())
        val auth = activityAuth()!!
        ShadowSystemClock.advanceBy(15L, TimeUnit.MINUTES)
        val delivered = store.captureActivityAuthorization(auth.at, wall(), SystemClock.elapsedRealtime(),
            boot, "UTC", ActivityGrantFence.current(app)!!, HealthBackground.consentRevision.value,
            ActivityTransitionKind.ASLEEP)!!
        assertTrue(store.applyActivityState(auth.at, true, wall(), delivered))
        assertEquals(AutomaticSleepMode.WHS_DAYTIME_NAP, store.automaticSleepMode(settings, wall()))
        val pending = PendingPreWake.armProvisional(app, wall(), "daytime-fixture", auth.at)
        assertNull(store.automaticSleepMode(settings, wall()))
        store.releaseProvisionalWake(pending)
        assertNull(store.automaticSleepMode(settings, wall()))
        ShadowSystemClock.advanceBy(1L, TimeUnit.SECONDS)
        val next = activityAuth()!!
        assertTrue(store.applyActivityState(next.at, true, wall(), next))
        assertEquals(AutomaticSleepMode.WHS_DAYTIME_NAP, store.automaticSleepMode(settings, wall()))
        ActivityGrantFence.invalidate()
        assertNull(store.automaticSleepMode(settings, wall()))
        assertEquals(AutomaticSleepMode.SCHEDULED_NIGHT,
            store.automaticSleepMode(settings, Instant.parse("2026-12-29T22:00:00Z").toEpochMilli()))
    }

    @Test fun firstVerifiedWakeSurvivesLaterActivityWritesAndDatabaseReopen() = runBlocking {
        val settings = HealthSettings(enabled = true, overnight = true, sleepV2 = true, daytimeNaps = true)
        configureAndRegister(settings, true, emptySet())
        suspend fun write(kind: ActivityTransitionKind): Long {
            val auth = activityAuth(kind = kind)!!
            assertTrue(store.applyActivityState(auth.at, kind.asleep, wall(), auth))
            ShadowSystemClock.advanceBy(1L, TimeUnit.SECONDS)
            return auth.at
        }
        val asleep = write(ActivityTransitionKind.ASLEEP)
        assertTrue(store.beginDaytimeSleepCapture(asleep))
        assertEquals(HealthRecordStore.DaytimeSleepState(true, null), store.daytimeSleepState(asleep))
        write(ActivityTransitionKind.UNKNOWN)
        assertEquals(HealthRecordStore.DaytimeSleepState(false, null), store.daytimeSleepState(asleep))
        val wake = write(ActivityTransitionKind.AWAKE)
        write(ActivityTransitionKind.AWAKE)
        val nextSleep = write(ActivityTransitionKind.ASLEEP)
        write(ActivityTransitionKind.AWAKE)
        val latestSleep = write(ActivityTransitionKind.ASLEEP)
        HealthRecordStore.closeForTest(app)
        store = HealthRecordStore(app, ::wall)
        assertEquals(HealthRecordStore.DaytimeSleepState(false, wake), store.daytimeSleepState(asleep))
        assertFalse(store.beginDaytimeSleepCapture(nextSleep))
        assertTrue(store.beginDaytimeSleepCapture(latestSleep))
        assertEquals(HealthRecordStore.DaytimeSleepState(true, null), store.daytimeSleepState(latestSleep))
        assertEquals(HealthRecordStore.DaytimeSleepState(false, null), store.daytimeSleepState(asleep))
    }

    @Test fun observationReceiptUsesFirstAwakeForThisCapturedEpisodeNotLatestState() = runBlocking {
        configureAndRegister(HealthSettings(enabled=true, overnight=true, sleepV2=true), true, emptySet())
        suspend fun write(kind: ActivityTransitionKind): Long {
            ShadowSystemClock.advanceBy(1L, TimeUnit.SECONDS)
            val auth = activityAuth(kind=kind)!!
            assertTrue(store.applyActivityState(auth.at, kind.asleep, wall(), auth))
            return auth.at
        }
        val asleep = write(ActivityTransitionKind.ASLEEP)
        assertTrue(store.beginDaytimeSleepCapture(asleep))
        write(ActivityTransitionKind.UNKNOWN)
        assertNull(store.verifiedWakeAtSince(asleep, asleep))
        val first = write(ActivityTransitionKind.AWAKE)
        write(ActivityTransitionKind.AWAKE)
        write(ActivityTransitionKind.UNKNOWN)
        assertEquals(first, store.verifiedWakeAtSince(asleep, asleep))
        assertNull(store.verifiedWakeAtSince(asleep, asleep-1))
        assertNull(store.verifiedWakeAtSince(first, asleep))
        val next = write(ActivityTransitionKind.ASLEEP)
        assertTrue(store.beginDaytimeSleepCapture(next))
        assertNull(store.verifiedWakeAtSince(asleep, asleep))
        assertNull(store.verifiedWakeAtSince(asleep, next))
    }

    @Test fun newAsleepCannotSubstituteForThePinnedGeneration() = runBlocking {
        configureAndRegister(HealthSettings(enabled = true, overnight = true, sleepV2 = true), true, emptySet())
        val admitted = activityAuth()!!
        assertTrue(store.applyActivityState(admitted.at, true, wall(), admitted))
        assertTrue(store.beginDaytimeSleepCapture(admitted.at))
        ShadowSystemClock.advanceBy(1L, TimeUnit.SECONDS)
        val newer = activityAuth()!!
        assertTrue(store.applyActivityState(newer.at, true, wall(), newer))
        assertEquals(newer.at, store.verifiedAsleepSince())
        assertEquals(HealthRecordStore.DaytimeSleepState(false, null), store.daytimeSleepState(admitted.at))
    }

    @Test fun accessRetiredAfterCaptureAndDuringBothWriterMutationsRollsBack() = runBlocking {
        val settings=HealthSettings(enabled=true,passive=true,overnight=true,sleepV2=true)
        val routes=setOf("steps:daily")
        configureAndRegister(settings,true,routes)
        val old=activityAuth()!!
        val at=old.at
        ActivityGrantFence.invalidate() // revoke/grant observed while waiting for writer
        assertFalse(store.applyActivityState(at,true,at,old))
        assertFalse(store.enqueueActivityEvent(at,true,at,old))
        assertNull(store.asleepSince())
        register(true,routes)
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        val next=activityAuth(old)!!
        val t=next.at
        var calls=0
        assertFalse(store.applyActivityState(t,true,t,next,mayCommit={
            if(++calls==2) ActivityGrantFence.invalidate()
            true
        }))
        assertNull(store.asleepSince())
        assertTrue(store.pending(10).isEmpty())
        register(true,routes)
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        val latest=activityAuth(next)!!
        val t2=latest.at
        assertTrue(store.applyActivityState(t2,true,t2,latest))
        calls=0
        assertFalse(store.enqueueActivityEvent(t2,true,t2,latest,mayCommit={
            if(++calls==2) ActivityGrantFence.invalidate()
            true
        }))
        assertTrue(store.pending(10).isEmpty())
        // Next authorized transition succeeds, with its own generation.
        register(true,routes)
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        val valid=activityAuth(latest)!!
        val t3=valid.at
        assertTrue(store.applyActivityState(t3,true,t3,valid))
        assertTrue(store.enqueueActivityEvent(t3,true,t3,valid))
        assertFalse(store.enqueueActivityEvent(t3,true,t3,valid))
    }

    @Test fun runtimeGrantWithDeniedAppOpCannotAuthorizeRegistrationOrEvent() = runBlocking {
        val settings=HealthSettings(enabled=true,passive=true,overnight=true)
        configureAndRegister(settings,true,setOf("steps:daily"))
        val auth=activityAuth()!!
        val at=auth.at
        val op=AppOpsManager.permissionToOp(Manifest.permission.ACTIVITY_RECOGNITION)
        if (op==null) {
            // The documented null mapping path has no AppOp to set in this test SDK.
            assertTrue(activityGrantAllowed(true,null,null))
            return@runBlocking
        }
        val ops=app.getSystemService(AppOpsManager::class.java)
        Shadows.shadowOf(ops).setMode(op,app.applicationInfo.uid,app.packageName,AppOpsManager.MODE_IGNORED)
        assertEquals(PackageManager.PERMISSION_GRANTED,app.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION))
        assertNull(ActivityGrantFence.current(app))
        assertNull(store.beginPassiveRegistration())
        assertFalse(store.applyActivityState(at,true,at,auth))
        assertFalse(store.enqueueActivityEvent(at,true,at,auth))
        Shadows.shadowOf(ops).setMode(op,app.applicationInfo.uid,app.packageName,AppOpsManager.MODE_ALLOWED)
    }

    @Test fun authorizedCalorieDayCarriesAbsoluteAndNonoverlappingLegacyDeltaAtRealEndpoint() = runBlocking {
        val midnight = Instant.now().atZone(ZoneId.of("UTC")).toLocalDate().atStartOfDay(ZoneId.of("UTC"))
            .toInstant().toEpochMilli()
        wallOffset = midnight - 10_000L - SystemClock.elapsedRealtime()
        store.configure(HealthSettings(enabled=true,passive=true),wall())
        register(false,setOf("calories:daily"))
        ShadowSystemClock.advanceBy(15L,TimeUnit.SECONDS)
        fun stamp() = SystemClock.elapsedRealtime()
        suspend fun ingest(value:Double, origin:Long=midnight-1):HealthRecordStore.PassiveIngestResult {
            val auth = store.capturePassiveAuthorization(wall(),stamp(),boot,"UTC",
                ActivityGrantFence.current(app)!!, HealthBackground.consentRevision.value)!!
            // Split wall/elapsed clock reads can place the midnight start a millisecond early.
            val data=point(auth,"calories",true,origin-wallOffset,stamp(),value)
            return store.ingestPassive(listOf(data),auth.receiptWall,expectedCallback=auth)
        }
        assertEquals(1,ingest(10.25).calorieRecords)
        assertEquals(0,ingest(10.25).calorieRecords)
        ShadowSystemClock.advanceBy(20L,TimeUnit.SECONDS)
        assertEquals(1,ingest(12.50).calorieRecords)
        assertEquals(1,ingest(12.75).calorieRecords) // fractional same-endpoint correction
        val rows=store.pending(20).sortedBy { it.endMs }
        val first=rows.single { it.values["dailyTotal"] == 10.25 }
        assertEquals(first.endMs,first.startMs)
        assertEquals(12.75,rows.sumOf { it.values.getValue("kcal") },0.0)
        assertEquals(12.75,rows.maxOf { it.values.getValue("dailyTotal") },0.0)
        assertTrue(rows.all { it.kind=="calories" && it.values["includesBmr"]==1.0 &&
            it.values["dailyUtcOffsetMinutes"]==0.0 })
        ShadowSystemClock.advanceBy(2L,TimeUnit.SECONDS)
        val changedOrigin=midnight+10_000
        assertEquals(0,ingest(600.0,changedOrigin).calorieRecords)
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        assertEquals(1,ingest(601.0,changedOrigin).calorieRecords)
        assertEquals(mapOf("kcal" to 1.0,"includesBmr" to 1.0),
            store.pending(20).maxBy { it.endMs }.values)
    }

    @Test fun midnightBeforeBootSeedsOnlyBaselineThenTransfersAuthorizedDaytimeDifferences() = runBlocking {
        val midnight = Instant.now().atZone(ZoneId.of("UTC")).toLocalDate().atStartOfDay(ZoneId.of("UTC"))
            .toInstant().toEpochMilli() - 86_400_000L
        // Boot during the day; the WHS daily period started before uptime zero.
        wallOffset=midnight + 14*3600_000L - SystemClock.elapsedRealtime()
        store.configure(HealthSettings(enabled=true,passive=true),wall())
        register(false,setOf("calories:daily","distance:delta"))
        suspend fun auth()=store.capturePassiveAuthorization(wall(),SystemClock.elapsedRealtime(),boot,
            "UTC",ActivityGrantFence.current(app)!!,HealthBackground.consentRevision.value)!!
        fun cal(a:PassiveCallbackAuthorization,v:Double)=point(a,"calories",true,midnight-wallOffset,a.receiptElapsed,v)
        val initial=auth(); val first = cal(initial,1020.0)
        assertTrue(first.start < wallOffset)
        val bad = first.copy(id="not-midnight",start=first.start - 600_000L)
        val raw = point(initial,"distance",false,midnight-wallOffset,initial.receiptElapsed,100.0)
        val base=store.ingestPassive(listOf(bad,raw,first),wall(),expectedCallback=initial)
        assertEquals(1,base.rejectedCalories)
        // A correction at the baseline endpoint may revise the pre-grant portion.
        assertEquals(0,store.ingestPassive(listOf(cal(initial,1020.5)),wall(),expectedCallback=initial).calorieRecords)
        assertTrue(store.pending(10).isEmpty())
        ShadowSystemClock.advanceBy(5L,TimeUnit.SECONDS)
        register(false,setOf("calories:daily","distance:delta")) // new token, same authorization history
        ShadowSystemClock.advanceBy(5L,TimeUnit.SECONDS)
        val current=auth()
        assertNotEquals(initial.registration!!.token,current.registration!!.token)
        assertEquals(initial.registration!!.historyFrom,current.registration!!.historyFrom)
        assertEquals(1,store.ingestPassive(listOf(cal(current,1022.0)),wall(),expectedCallback=current).calorieRecords)
        val row=store.pending(10).single()
        assertEquals(mapOf("kcal" to 1.5,"includesBmr" to 1.0),row.values)
        assertEquals(first.end,row.startMs)
        // Access changed between two readings: do not export the unknown gap.
        ActivityGrantFence.invalidate()
        val newGrant=auth()
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        val after=auth()
        assertNotEquals(newGrant.access.grantToken,initial.access.grantToken)
        assertEquals(0,store.ingestPassive(listOf(cal(after,1400.0)),wall(),expectedCallback=after).calorieRecords)
        assertEquals(1,store.pending(10).size)
    }

    @Test fun coldContinuityGapRetainsFreshDailyOnlyAndMarksCoverageLoss() = runBlocking {
        val routes=setOf("steps:daily","distance:delta")
        configureAndRegister(HealthSettings(enabled=true,passive=true),false,routes)
        val initial=callbackAuth()
        val before=initial.receiptElapsed
        // This case models a grant gap, not a wall-clock change. Cross the grant boundary
        // without making the subsequent registration appear to have a different boot clock.
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        ActivityGrantFence.invalidate() // cold/unknown access continuity, persisted registration only
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        val auth=callbackAuth(initial)
        val old=point(auth,"distance",false,before-1000,before,10.0)
        val newer=point(auth,"distance",false,auth.receiptElapsed-500,auth.receiptElapsed,5.0)
        val daily=point(auth,"steps",true,0,auth.receiptElapsed,151.0)
        val result=store.ingestPassive(listOf(old,newer,daily),auth.receiptWall,expectedCallback=auth)
        assertTrue(result.storedRecords); assertFalse(result.needsStepCalibration)
        assertEquals(151,store.observedStepsToday())
        assertNull(store.observedStepEvidence())
        assertNull(store.stepSnapshotIdentity(requireCurrentRegistration=true))
        val rows=store.pending(10)
        assertTrue(rows.all { it.kind=="steps" && it.startMs==it.endMs })
        val coverage=store.passiveCoverage(auth.access.day,"UTC")
        assertEquals(2L,coverage.droppedPointAttempts)
        assertEquals(1L,coverage.recoveredDailyAggregates)
        assertFalse(coverage.completeForEnergy)
        assertTrue(PassiveCoverageReason.COLD_CONTINUITY_UNPROVEN in coverage.reasons)
        assertTrue(PassiveCoverageReason.PRE_GRANT_HISTORY in coverage.reasons)
        // A new confirmed registration restores fresh calibration only after a new endpoint.
        register(false,routes)
        ShadowSystemClock.advanceBy(1L,TimeUnit.SECONDS)
        val fresh=callbackAuth(initial)
        val next=point(fresh,"steps",true,0,fresh.receiptElapsed,151.0)
        assertTrue(store.ingestPassive(listOf(next),fresh.receiptWall,expectedCallback=fresh).needsStepCalibration)
        assertNotNull(store.stepSnapshotIdentity(requireCurrentRegistration=true))
    }

    @Test fun selectedHardwareClaimCannotBorrowFreshDailyTimestampAtWriter() = runBlocking {
        configureAndRegister(HealthSettings(enabled=true,passive=true),false,setOf("steps:daily"))
        val auth=callbackAuth()
        assertTrue(store.ingestPassive(listOf(point(auth,"steps",true,0,auth.receiptElapsed,100.0)),
            auth.receiptWall,expectedCallback=auth).needsStepCalibration)
        val id=store.stepSnapshotIdentity(requireCurrentRegistration=true)!!
        assertTrue(store.acceptHardwareStepSnapshot(HardwareSteps(auth.receiptWall,boot,1000),
            auth.receiptWall,id,auth.receiptElapsed,requireCurrentRegistration=true))
        ShadowSystemClock.advanceBy(8L,TimeUnit.SECONDS)
        val next=callbackAuth(auth)
        assertTrue(store.acceptHardwareStepSnapshot(HardwareSteps(next.receiptWall,boot,1015),
            next.receiptWall,id,next.receiptElapsed,requireCurrentRegistration=true))
        val claim=store.observedStepEvidence()!!.observations.single { it.scale==StepWakeScale.HARDWARE }
        ShadowSystemClock.advanceBy(9999L,TimeUnit.MILLISECONDS)
        assertNotNull(store.confirmStepWake(claim))
        ShadowSystemClock.advanceBy(1L,TimeUnit.MILLISECONDS)
        assertNotNull(store.confirmStepWake(claim))
        ShadowSystemClock.advanceBy(1L,TimeUnit.MILLISECONDS)
        val third=callbackAuth(auth)
        store.ingestPassive(listOf(point(third,"steps",true,0,third.receiptElapsed,115.0)),
            third.receiptWall,expectedCallback=third)
        val whs=requireNotNull(store.observedStepEvidence()).observations.single()
        assertEquals(StepWakeScale.WHS_DAILY,whs.scale)
        assertEquals(third.receiptElapsed,whs.observedElapsedMs) // WHS is fresh, raw claim isn't.
        assertNull(store.confirmStepWake(claim))
    }

    @Test fun sameWallLocalConsentChangeCannotReusePreviouslyAuthorizedActivity() = runBlocking {
        val settings=HealthSettings(enabled=true,passive=true,overnight=true,sleepV2=true)
        configureAndRegister(settings,true,setOf("steps:daily"))
        val auth=activityAuth()!!
        val at=auth.at
        // Integral configure writer invalidates whsRegistration/whsConsentGeneration,
        // not just the wall timestamp which may be identical in both transactions.
        store.configure(settings.copy(passive=false,overnight=false),at)
        store.configure(settings,at)
        assertFalse(store.applyActivityState(at,true,at,auth))
        assertFalse(store.enqueueActivityEvent(at,true,at,auth))
        assertNull(store.asleepSince())
    }

    @Test fun fullPassiveOutboxDoesNotUndoAuthorizedNewSleepState() = runBlocking {
        val settings=HealthSettings(enabled=true,passive=true,overnight=true,sleepV2=true)
        configureAndRegister(settings,true,setOf("steps:daily"))
        HealthRecordStore.closeForTest(app)
        SQLiteDatabase.openDatabase(File(app.noBackupFilesDir,"loxis-health-v1.db").absolutePath,
            null,SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.insertOrThrow("queue",null,ContentValues().apply {
                put("id","fixture-full"); put("mode","manual"); put("created",System.currentTimeMillis())
                put("bytes",8L*1024*1024); put("record","{}")
            })
        }
        store=HealthRecordStore(app, ::wall)
        val auth=activityAuth()!!
        val at=auth.at
        assertTrue(store.applyActivityState(at,true,at,auth))
        assertFalse(store.enqueueActivityEvent(at,true,at,auth))
        assertEquals(at,store.asleepSince())
        assertTrue(store.scheduledNightAllowed(settings,at,requireAuthorizedActivity=true))
    }

    @Test fun coverageMetadataPrunesToAtMostSixtyFourDayZoneEntries() = runBlocking {
        configureAndRegister(HealthSettings(enabled=true,passive=true),false,setOf("steps:daily"))
        HealthRecordStore.closeForTest(app)
        val path=File(app.noBackupFilesDir,"loxis-health-v1.db").absolutePath
        SQLiteDatabase.openDatabase(path,null,SQLiteDatabase.OPEN_READWRITE).use { db ->
            for(i in 0 until 80) db.execSQL("INSERT INTO kv(k,v) VALUES(?,?)",
                arrayOf("day:passiveCoverage:2000-01-01:fixture-$i","{}"))
        }
        store=HealthRecordStore(app)
        val auth=callbackAuth()
        // Unregistered route: record only loss metadata and prune old summaries.
        val bad=point(auth,"distance",false,auth.receiptElapsed-100L,auth.receiptElapsed,2.0)
        assertFalse(store.ingestPassive(listOf(bad),auth.receiptWall,expectedCallback=auth).storedRecords)
        HealthRecordStore.closeForTest(app)
        SQLiteDatabase.openDatabase(path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT count(*) FROM kv WHERE k LIKE 'day:passiveCoverage:%'",null).use {
                assertTrue(it.moveToFirst()); assertEquals(64,it.getInt(0))
            }
        }
        store=HealthRecordStore(app)
        assertEquals(1L,store.passiveCoverage(auth.access.day,"UTC").droppedPointAttempts)
    }
}
