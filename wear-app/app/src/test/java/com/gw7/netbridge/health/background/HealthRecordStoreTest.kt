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
        assertTrue(old.sleepSkinTemp && old.insideSchedule(2))
        for (hr in HeartRateMode.entries) for (stress in StressMode.entries) {
            val current = old.copy(heartRateMode=hr,stressMode=stress,sleepSpo2=true,sleepSkinTemp=false,
                highBpm=135,lowBpm=45,highAlert=true)
            store.configure(current,t)
            assertEquals(current,store.settings())
        }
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
        val r=store.pending(10).single()
        assertEquals(t+1,r.startMs); assertEquals(t+80,r.endMs)
        assertEquals(36.0,r.values.getValue("steps"),0.0)
        store.ingest(batch,t+200); assertEquals(1,store.pending(10).size)
    }
    @Test fun switchingDailyAndIntervalRegistrationsDoesNotReplayActivity()=runBlocking {
        store.configure(HealthSettings(enabled=true,passive=true),t)
        store.ingest(listOf(PassivePoint("before","steps",t,t+60,10.0),
            PassivePoint("baseline","steps",t,t+80,1010.0,true,"A"),
            PassivePoint("delta","steps",t,t+90,1020.0,true,"A")),t+100)
        store.ingest(listOf(PassivePoint("overlap","steps",t+80,t+91,11.0),
            PassivePoint("later","steps",t+90,t+100,6.0)),t+110)
        assertEquals(26.0,store.pending(10).sumOf { it.values.getValue("steps") },0.0)
    }
    @Test fun staleSleepUpdatesCannotRearmAndPauseIsDurable()=runBlocking {
        store.configure(HealthSettings(enabled=true,overnight=true),t)
        store.activity(t+3,true,t+10)
        store.activity(t+5,false,t+10)
        store.activity(t+4,true,t+10)
        assertNull(store.asleepSince()); assertTrue(store.pending(10).isEmpty())
        store.pauseNight(t+600); assertTrue(store.paused(t+300)); assertFalse(store.paused(t+600))
    }
}
