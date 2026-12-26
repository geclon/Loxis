package com.gw7.netbridge.health.background

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class HealthRecordStoreTest {
    private lateinit var ctx:Context
    private lateinit var store:HealthRecordStore
    private val t=System.currentTimeMillis()-600_000L
    @Before fun setUp() {
        ctx=RuntimeEnvironment.getApplication()
        store=HealthRecordStore(ctx)
        runBlocking { store.configure(HealthSettings(),t) }
    }
    @After fun close()=HealthRecordStore.closeForTest(ctx)
    private fun record(n:Int)=HealthRecord(stableId("test$n"),"heartRate",t+n,t+n,mapOf("bpm" to 60.0),"wear","measured")

    @Test fun modeStorageAndLegacyConsent() = runBlocking {
        val legacy = org.json.JSONObject().put("on",true).put("passive",false).put("night",true)
            .put("raw",false).put("start",23).put("end",7).put("active",3).put("rest",12)
        val old = HealthSettings.fromJson(legacy)
        assertEquals(HeartRateMode.MANUAL_ONLY,old.heartRateMode)
        assertFalse(old.sleepSpo2)
        assertFalse(old.sleepV2)
        assertFalse(HealthSettings.fromJson(legacy.put("sleepV2", "true")).sleepV2)
        assertTrue(old.sleepSkinTemp && old.insideSchedule(2))
        for (hr in HeartRateMode.entries) for (stress in StressMode.entries) {
            val current = old.copy(heartRateMode=hr,stressMode=stress,sleepSpo2=true,sleepSkinTemp=false,
                highBpm=135,lowBpm=45,highAlert=true)
            store.configure(current,t)
            assertEquals(current,store.settings())
        }
    }

    @Test fun sleepV2IsLocalOptInAndEachNewConsentRejectsEarlierSessions() = runBlocking {
        val start = t - t % 30_000 + 30_000
        val legacy = HealthSettings(enabled = true, overnight = true, rawPpg = true)
        val v2 = legacy.copy(sleepV2 = true)
        fun epoch(origin: Long, at: Long = origin) = HealthRecord(stableId("epoch/$at"), "sleepEpoch", at, at + 30_000,
            mapOf("sessionMs" to origin.toDouble(), "accSamples" to 0.0), "wear", "unknown")
        val raw = HealthRecord(stableId("raw"), "ppg", start, start, emptyMap(), "wear", "measured", "AA==")
        store.configure(legacy, start)
        assertTrue(store.append(raw))
        assertFalse(store.append(epoch(start)))
        store.configure(v2, start + 30_000)
        assertEquals(v2, store.settings())
        assertFalse(store.append(raw.copy(startMs = start + 30_000, endMs = start + 30_000)))
        assertFalse(store.append(epoch(start, start + 30_000), v2))
        val saved = epoch(start + 30_000)
        assertTrue(store.append(saved, v2))
        val marker = HealthRecord(stableId("end"), "sleepSession", saved.startMs, saved.endMs,
            mapOf("epochs" to 1.0), "wear", "measured")
        assertTrue(store.append(marker, v2))
        assertEquals(listOf(raw), store.pending(8, includeSleepV2 = false))
        assertEquals(listOf(saved, marker), store.pending(8, includeRaw = false))
        store.configure(legacy, start + 60_000)
        assertEquals(listOf(raw), store.pending(8))
        store.configure(v2, start + 90_000)
        assertFalse(store.append(epoch(start + 30_000, start + 120_000), v2))
        assertFalse(store.append(marker, v2))
        val fresh = epoch(start + 90_000)
        assertTrue(store.append(fresh, v2))
        store.pauseNight(Long.MAX_VALUE)
        assertFalse(store.append(epoch(start + 90_000, start + 120_000), v2))
        store.clear()
        assertTrue(store.pending(8).isEmpty())
        assertFalse(store.append(fresh, v2))
        assertTrue(store.settings().sleepV2)
        store.configure(v2.copy(overnight = false), start + 150_000)
        assertFalse(store.settings().sleepV2)
        store.configure(HealthSettings(), start + 180_000)
        assertFalse(store.settings().enabled)
    }

    @Test fun onlyAnExplicitWakeObservedDuringSessionCanCompleteAnAutomaticNight() = runBlocking {
        store.configure(HealthSettings(enabled = true, overnight = true, sleepV2 = true), t)
        assertFalse(store.observedWakeSince(t))
        store.activity(t + 1, true, t + 1)
        assertEquals(t + 1, store.asleepSince())
        store.activity(t + 2, null, t + 2)
        assertNull(store.asleepSince())
        assertFalse(store.observedWakeSince(t))
        store.activity(t + 3, false, t + 3)
        assertTrue(store.observedWakeSince(t))
        assertFalse(store.observedWakeSince(t + 4))
        store.clear()
        assertFalse(store.observedWakeSince(t))
    }

    @Test fun fullEpochBudgetReservesSpaceForLegacyReadingsAndEndMarker() = runBlocking {
        val start = t - t % 30_000
        val cfg = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
        store.configure(cfg, start - 30_000)
        assertTrue(store.append(record(1)))
        HealthRecordStore.closeForTest(ctx)
        SQLiteDatabase.openDatabase(File(ctx.noBackupFilesDir,"loxis-health-v1.db").absolutePath,
            null,SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE queue SET bytes=? WHERE id=?", arrayOf(7*1024*1024, record(1).id))
        }
        store = HealthRecordStore(ctx)
        val epoch = HealthRecord(stableId("capped"), "sleepEpoch", start, start + 30_000,
            mapOf("sessionMs" to start.toDouble(), "accSamples" to 0.0), "wear", "unknown")
        assertFalse(store.append(epoch, cfg))
        assertTrue(store.append(record(2)))
        assertTrue(store.append(HealthRecord(stableId("marker"), "sleepSession", start - 30_000, start,
            mapOf("epochs" to 1.0), "wear", "measured"), cfg))
    }

    @Test fun profileRequiresConsentAndIsErased() = runBlocking {
        val profile = com.gw7.netbridge.health.sync.HealthUserProfile(170.0,65.0,"female",33)
        assertFalse(store.saveProfile(profile)); assertNull(store.profile())
        store.configure(HealthSettings(enabled=true),t)
        assertTrue(store.saveProfile(profile)); assertEquals(profile,store.profile())
        HealthRecordStore.closeForTest(ctx); store=HealthRecordStore(ctx)
        assertEquals(profile,store.profile())
        store.deleteProfile(); assertNull(store.profile())
        assertTrue(store.saveProfile(profile)); store.clear(); assertNull(store.profile())
        assertTrue(store.saveProfile(profile)); store.configure(HealthSettings(),t+10); assertNull(store.profile())
        assertFalse(store.saveProfile(profile))
        store.configure(HealthSettings(enabled=true),t+20)
        assertFalse(store.saveProfile(profile,t))
        assertNull(store.profile())
    }
    @Test fun corruptRowDoesNotBlockFollowingVitals() = runBlocking {
        store.configure(HealthSettings(enabled=true),t)
        store.append(record(1))
        store.append(record(2))
        HealthRecordStore.closeForTest(ctx)
        SQLiteDatabase.openDatabase(File(ctx.noBackupFilesDir,"loxis-health-v1.db").absolutePath,null,SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE queue SET record='{' WHERE id=?",arrayOf(record(1).id))
        }
        store=HealthRecordStore(ctx)
        assertEquals(listOf(record(2)),store.pending(1))
    }

    @Test fun masterOffIsDefaultAndRevocationPurges()=runBlocking {
        assertFalse(store.settings().enabled); assertFalse(store.append(record(1)))
        store.configure(HealthSettings(enabled=true),t)
        assertTrue(store.append(record(1))); assertTrue(store.append(record(1)))
        assertFalse(store.append(record(1).copy(values=mapOf("bpm" to 61.0))))
        assertEquals(1,store.pending(10).size)
        store.configure(HealthSettings(),t+2)
        store.configure(HealthSettings(enabled=true),t+3)
        assertTrue(store.pending(10).isEmpty())
        assertFalse(store.append(record(1)))
    }
    @Test fun boundedAcknowledgementSurvivesReopenAndInterruptedTransaction()=runBlocking {
        store.configure(HealthSettings(enabled=true),t)
        assertTrue(store.append(record(1))); assertTrue(store.append(record(2)))
        store.acknowledge(listOf(record(1).id,stableId("notHere")))
        HealthRecordStore.closeForTest(ctx)
        val db=SQLiteDatabase.openDatabase(File(ctx.noBackupFilesDir,"loxis-health-v1.db").absolutePath,null,SQLiteDatabase.OPEN_READWRITE)
        db.beginTransaction()
        try { db.delete("queue",null,null) } finally { db.endTransaction(); db.close() } // uncommitted delete
        store=HealthRecordStore(ctx)
        assertEquals(listOf(record(2)),store.pending(1))
    }
    @Test fun duplicatePassiveBatchesAndMinuteThinningAcrossRestart()=runBlocking {
        store.configure(HealthSettings(enabled=true,passive=true),t)
        val batch=listOf(PassivePoint("h1","heartRate",t,t,70.0),PassivePoint("h2","heartRate",t+1000,t+1000,73.0),
            PassivePoint("h3","heartRate",t+60_000,t+60_000,72.0))
        store.ingest(batch,t+60_001)
        assertEquals(2,store.pending(10).size)
        store.acknowledge(store.pending(10).map { it.id })
        HealthRecordStore.closeForTest(ctx); store=HealthRecordStore(ctx)
        store.ingest(batch,t+62_000); assertTrue(store.pending(10).isEmpty())
    }
    @Test fun dailySnapshotsAreDifferencedAndNeverCreditedAcrossMidnightOrReset()=runBlocking {
        store.configure(HealthSettings(enabled=true,passive=true),t)
        fun day(n:Int,v:Double,date:String)=PassivePoint("s$n","steps",t-10_000,t+n,v,true,date)
        val batch=listOf(day(1,720.0,"A"),day(80,756.0,"A"),day(85,750.0,"A"),day(87,755.0,"A"),day(89,756.0,"A"),day(90,15.0,"B"))
        store.ingest(batch,t+100)
        val rows = store.pending(10)
        assertEquals(756.0 + 15,rows.sumOf { it.values.getValue("steps") },0.0)
        store.ingest(batch,t+200); assertEquals(rows,store.pending(10))
    }
    @Test fun switchingDailyAndIntervalRegistrationsDoesNotReplayActivity()=runBlocking {
        store.configure(HealthSettings(enabled=true,passive=true),t)
        store.ingest(listOf(PassivePoint("before","steps",t,t+60,10.0,day="A"),
            PassivePoint("baseline","steps",t,t+80,1010.0,true,"A"),
            PassivePoint("delta","steps",t,t+90,1020.0,true,"A")),t+100)
        store.ingest(listOf(PassivePoint("overlap","steps",t+80,t+91,11.0),
            PassivePoint("later","steps",t+90,t+100,6.0,day="A")),t+110)
        assertEquals(1026.0,store.pending(10).sumOf { it.values.getValue("steps") },0.0)
    }
    @Test fun stepsSurviveAckRestartAndOverlapsUntilRevocation() = runBlocking {
        val now = System.currentTimeMillis()
        val day = java.time.LocalDate.now().toString()
        val settings = HealthSettings(enabled=true, passive=true)
        store.configure(settings,now-100)
        val initial = PassivePoint("first","steps",now-200,now-50,720.0,true,day)
        store.ingest(listOf(initial),now)
        assertEquals(720.0,store.pending(1).single().values.getValue("steps"),0.0)
        store.acknowledge(store.pending(1).map { it.id })
        HealthRecordStore.closeForTest(ctx)
        store=HealthRecordStore(ctx)
        assertEquals(720,store.todaySteps())
        val delta = PassivePoint("delta","steps",now-50,now-10,5.0,false,day)
        store.ingest(listOf(initial,delta,initial.copy(id="next",end=now,value=727.0)),now)
        assertEquals(727,store.todaySteps())
        assertEquals(7.0,store.pending(10).sumOf { it.values.getValue("steps") },0.0)
        store.configure(settings.copy(passive=false),now)
        assertEquals(0,store.todaySteps())
        assertTrue(store.pending(10).isEmpty())
    }
    @Test fun firstAuthoritativeSnapshotRepairsAnInflatedLegacyStepTotal() = runBlocking {
        val day = java.time.LocalDate.now().toString()
        store.configure(HealthSettings.samsungDefaults(),t)
        store.ingest(listOf(PassivePoint("legacy","steps",t,t+10,360.0,day=day)),t+10)
        store.acknowledge(store.pending(1).map { it.id })
        store.ingest(listOf(PassivePoint("snapshot","steps",t-100,t+20,178.0,true,day)),t+20)
        assertEquals(178,store.todaySteps())
        assertEquals(mapOf("steps" to 0.0,"dailyTotal" to 178.0),store.pending(1).single().values)
    }

    @Test fun dailyAnchorSurvivesSettingsChangesAndNeverSwallowsTheTrailingInterval() = runBlocking {
        val day = java.time.LocalDate.now().toString()
        val settings = HealthSettings.samsungDefaults()
        store.configure(settings,t)
        store.ingest(listOf(PassivePoint("old-delta","steps",t,t+10,178.0,day=day)),t+10)
        store.acknowledge(store.pending(1).map { it.id })
        store.configure(settings.copy(heartRateMode=HeartRateMode.MANUAL_ONLY, overnight=false),t+11)
        assertEquals(178,store.todaySteps())
        // Equal first cumulative value must still send an anchor for phones with legacy history.
        val snapshot=PassivePoint("anchor","steps",t-100,t+20,178.0,true,day)
        val after=PassivePoint("after","steps",t+20,t+30,4.0,day=day)
        assertTrue(store.ingest(listOf(after,snapshot),t+31))
        val rows=store.pending(10)
        assertEquals(2,rows.size)
        assertEquals(mapOf("steps" to 0.0,"dailyTotal" to 178.0),rows.single { "dailyTotal" in it.values }.values)
        assertEquals(mapOf("steps" to 4.0),rows.single { "dailyTotal" !in it.values }.values)
        assertEquals(182,store.todaySteps())
        assertFalse(store.ingest(listOf(snapshot,after),t+32))
        HealthRecordStore.closeForTest(ctx); store=HealthRecordStore(ctx)
        assertEquals(182,store.todaySteps())
        assertFalse(store.ingest(listOf(snapshot.copy(id="same-total",end=t+40,value=182.0)),t+41))
        assertTrue(store.ingest(listOf(snapshot.copy(id="new-total",end=t+50,value=184.0)),t+51))
        assertEquals(mapOf("steps" to 2.0,"dailyTotal" to 184.0),store.pending(10).maxBy { it.endMs }.values)
    }

    @Test fun staleSleepUpdatesCannotRearmAndPauseIsDurable()=runBlocking {
        store.configure(HealthSettings(enabled=true,overnight=true),t)
        store.activity(t+3,true,t+10)
        store.activity(t+5,false,t+10)
        store.activity(t+4,true,t+10)
        assertNull(store.asleepSince()); assertTrue(store.pending(10).isEmpty())
        store.pauseNight(t+600); assertTrue(store.paused(t+300)); assertFalse(store.paused(t+600))
    }

    private val noon get() = java.time.LocalDate.now().atTime(12,0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    private fun grantActivity() = org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication())
        .grantPermissions(android.Manifest.permission.ACTIVITY_RECOGNITION)
    private fun daily(at: Long, count: Int, boot: Int) = PassivePoint("daily/$boot/$at/$count","steps",
        at-3600_000L,at,count.toDouble(),true,
        java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString(),bootSeq=boot)

    @Test fun hardwareAnchorSurvivesRestartAndLaggedDailyCatchupDoesNotDoubleCount() = runBlocking {
        val n = noon
        grantActivity()
        store.configure(HealthSettings(enabled=true,passive=true),n)
        suspend fun shot(at: Long, h: Long) = store.ingestHardwareSteps(HardwareSteps(n+at,10,h),n+at)
        assertFalse(shot(5,1000))  // A boot-relative counter alone isn't today's total.
        store.ingest(listOf(daily(n+10,686,10)),n+99)
        assertFalse(shot(100,2000)) // A late first hardware observation cannot fill the unknown gap.
        assertEquals(686,store.todaySteps())
        store.acknowledge(store.pending(2).map { it.id })
        HealthRecordStore.closeForTest(ctx); store=HealthRecordStore(ctx)
        assertTrue(shot(120,2027))
        val hardware = store.pending(1).single()
        assertEquals(mapOf("steps" to 27.0,"dailyTotal" to 713.0),hardware.values)
        assertEquals(n+100,hardware.startMs)
        assertEquals(n+120,hardware.endMs)
        assertFalse(store.ingest(listOf(daily(n+110,710,10)),n+130))
        assertFalse(shot(132,2027))
        // A newer provider endpoint can still predate the last hardware refresh. Its extra
        // provider-confirmed steps are not stale and must not be lost to the output cursor.
        assertTrue(store.ingest(listOf(daily(n+115,720,10)),n+140))
        val correction = store.pending(8).single { it.values["dailyTotal"] == 720.0 }
        assertEquals(correction.endMs,correction.startMs)
        assertFalse(shot(141,2030))
        assertTrue(shot(145,2032))
        assertEquals(722,store.todaySteps())
        val raw = PassivePoint("trailing","steps",n+145,n+149,3.0,day=daily(n,0,10).day)
        assertTrue(store.ingest(listOf(raw),n+150))
        assertFalse(shot(151,2035))
        assertFalse(shot(148,2031)) // out of order, not a counter reset
        assertEquals(725,store.todaySteps())
        assertEquals(39.0,store.pending(16).sumOf { it.values.getValue("steps") },0.0)
    }

    @Test fun stepAnchorNeedsANewBaselineAfterRebootResetAndLocalMidnight() = runBlocking {
        grantActivity()
        val n = noon
        val midnight = java.time.LocalDate.now().atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        store.configure(HealthSettings(enabled=true,passive=true),midnight-10_000)
        suspend fun shot(at: Long, boot: Int, h: Long) = store.ingestHardwareSteps(HardwareSteps(at,boot,h),at)
        store.ingest(listOf(daily(midnight-400,500,3)),midnight-300)
        assertFalse(shot(midnight-200,3,1000))
        assertTrue(shot(midnight-100,3,1010))
        assertFalse(shot(midnight+1,3,1050))
        assertEquals(0,store.todaySteps())
        store.ingest(listOf(daily(n+1,30,3)),n+1)
        assertFalse(shot(n+2,3,2000))
        assertTrue(shot(n+3,3,2002))
        assertFalse(shot(n+4,4,3000))
        store.ingest(listOf(daily(n+5,32,4)),n+5)
        assertFalse(shot(n+6,4,3001))
        assertTrue(shot(n+7,4,3004))
        assertEquals(35,store.todaySteps())
        assertFalse(shot(n+8,4,2))
        assertFalse(shot(n+9,4,7))
        store.ingest(listOf(daily(n+6,33,4)),n+10) // batched before reset
        assertFalse(shot(n+11,4,8))
        store.ingest(listOf(daily(n+12,36,4)),n+13)
        assertFalse(shot(n+14,4,10))
        assertTrue(shot(n+15,4,13))
        assertEquals(39,store.todaySteps())
    }

    @Test fun noProjectionAcrossStaleSamplesPermissionLossOrPassiveOptOut() = runBlocking {
        grantActivity()
        val n = noon
        val settings = HealthSettings(enabled=true,passive=true)
        store.configure(settings,n)
        store.ingest(listOf(daily(n+1,42,2)),n+1)
        assertFalse(store.ingestHardwareSteps(HardwareSteps(n+2,2,1000),n+2))
        assertFalse(store.ingestHardwareSteps(HardwareSteps(n+3,2,1040),n+20_000))
        assertFalse(store.ingestHardwareSteps(HardwareSteps(n+4,-1,2000),n+4))
        val app = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(app).denyPermissions(android.Manifest.permission.ACTIVITY_RECOGNITION)
        assertFalse(store.ingestHardwareSteps(HardwareSteps(n+5,2,1050),n+5))
        grantActivity()
        assertFalse(store.ingestHardwareSteps(HardwareSteps(n+6,2,2000),n+6))
        assertEquals(42,store.todaySteps())
        store.configure(settings.copy(passive=false),n+7)
        store.configure(settings,n+8)
        assertFalse(store.ingestHardwareSteps(HardwareSteps(n+9,2,3000),n+9))
        assertTrue(store.pending(8).isEmpty())
        assertNull(store.observedStepsToday())
        store.ingest(listOf(daily(n+10,0,2)),n+10)
        assertEquals(0,store.observedStepsToday())
    }

    @Test fun revisedDailySnapshotAtSameTimestampKeepsHigherTotal() = runBlocking {
        val day = java.time.LocalDate.now().toString()
        store.configure(HealthSettings.samsungDefaults(), t)
        val first = PassivePoint("steps-485", "steps", t - 100, t + 50, 485.0, true, day)
        val revised = PassivePoint("steps-512", "steps", t - 100, t + 50, 512.0, true, day)
        assertTrue(store.ingest(listOf(first, revised), t + 60))
        assertEquals(512, store.todaySteps())
        val rows = store.pending(10)
        assertEquals(1, rows.size)
        assertEquals(512.0, rows.single().values.getValue("dailyTotal"), 0.0)
    }

    @Test fun firstOfDayDailyCaloriesAndDistanceEmitWithoutDoubleCounting() = runBlocking {
        val day = java.time.LocalDate.now().toString()
        store.configure(HealthSettings.samsungDefaults(), t)
        val c1 = PassivePoint("cal-1", "calories", t - 10_000, t + 10, 1450.0, true, day)
        val c2 = PassivePoint("cal-2", "calories", t - 10_000, t + 20, 1480.0, true, day)
        val d1 = PassivePoint("dist-1", "distance", t - 10_000, t + 10, 1200.0, true, day)
        assertTrue(store.ingest(listOf(c1, c2, d1), t + 30))
        val rows = store.pending(10)
        assertEquals(1480.0, rows.filter { it.kind == "calories" }.sumOf { it.values.getValue("kcal") }, 0.001)
        assertEquals(1200.0, rows.filter { it.kind == "distance" }.sumOf { it.values.getValue("meters") }, 0.001)
    }

    @Test fun walModeAppendBatchAndAcknowledgePeerBatch() = runBlocking {
        store.configure(HealthSettings(enabled = true), t)
        val batch = (1..5).map { record(it) }
        assertTrue(store.appendBatch(batch, notify = false))
        assertEquals(5, store.pending(10).size)
        val mode = SQLiteDatabase.openDatabase(
            File(ctx.noBackupFilesDir, "loxis-health-v1.db").absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY
        ).use { db ->
            db.rawQuery("PRAGMA journal_mode", null).use { c -> check(c.moveToFirst()); c.getString(0) }
        }
        assertEquals("wal", mode.lowercase())
        store.acknowledgePeerBatch("phone", batch.take(3).map { it.id }, "0123456789abcdef0123456789abcdef")
        assertEquals("0123456789abcdef0123456789abcdef", store.lastAcknowledgedBatch("phone"))
        assertNull(store.lastAcknowledgedBatch("other"))
        assertEquals(batch.drop(3).map { it.id }, store.pending(10).map { it.id })
    }

    @Test fun appendBatchRollsBackAtomicallyOnMidBatchFailure() = runBlocking {
        store.configure(HealthSettings(enabled = true), t)
        val valid = record(10)
        // Sleep epoch fails when sleepV2 is disabled; whole batch must roll back.
        val rejected = HealthRecord(
            stableId("bad-epoch"),
            "sleepEpoch",
            t - t % 30_000,
            t - t % 30_000 + 30_000,
            mapOf("sessionMs" to (t - t % 30_000).toDouble(), "accSamples" to 0.0),
            "wear",
            "unknown"
        )
        assertFalse(store.appendBatch(listOf(valid, rejected), notify = false))
        assertTrue(store.pending(10).isEmpty())
    }
}
