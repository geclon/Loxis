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
class NightStoreConsentTest {
    private lateinit var ctx: Context
    private lateinit var store: HealthRecordStore
    private val start = ((System.currentTimeMillis()-600_000L)/30_000L)*30_000L
    private val config = HealthSettings(enabled=true, overnight=true, sleepV2=true, nightTemperature=true)
    @Before fun setup() {
        ctx=RuntimeEnvironment.getApplication()
        store=HealthRecordStore(ctx)
        runBlocking { store.configure(HealthSettings(),start-60_000L); store.configure(config,start-30_000L) }
    }
    @After fun close() = HealthRecordStore.closeForTest(ctx)
    private fun epoch(at:Long) = HealthRecord(stableId("night/$at"),"sleepEpoch",at,at+30_000L,
        mapOf("sessionMs" to start.toDouble(),"accSamples" to 0.0),"wear","unknown")
    @Test fun revisionAndBatchFailureCannotCreateMarkerOrPartialTransaction() = runBlocking {
        val rev=HealthBackground.consentRevision.value
        val good=epoch(start)
        val marker=HealthRecord(stableId("night/end"),"sleepSession",start,start+60_000L,mapOf("epochs" to 2.0),"wear","measured")
        assertFalse(store.appendNightBatch(listOf(good,marker),config,rev+1,false))
        assertFalse(store.appendNightBatch(listOf(good,epoch(start-60_000L),marker),config,rev,false))
        assertTrue(store.pending(8).isEmpty())
        assertTrue(store.appendNightBatch(listOf(good,epoch(start+30_000L),marker),config,rev,false))
        assertEquals(3,store.pending(8).size)
    }
    @Test fun staleOrLateTerminalGateRollsBackEvenAfterRowsWereInserted() = runBlocking {
        val rev = HealthBackground.consentRevision.value
        val end = HealthRecord(stableId("night/end"), "sleepSession", start, start+30_000L,
            mapOf("epochs" to 1.0), "wear", "measured")
        var checks = 0
        assertFalse(store.appendNightBatch(listOf(epoch(start), end), config, rev, false) { ++checks == 1 })
        assertEquals(2, checks)
        assertTrue(store.pending(8).isEmpty())
        assertFalse(store.appendNightBatch(listOf(epoch(start), end), config, rev, false) { false })
        assertTrue(store.pending(8).isEmpty())
    }

    @Test fun prefixOrActiveGroupCannotPartiallyPersistIfGateChangesDuringInsert() = runBlocking {
        val rev = HealthBackground.consentRevision.value
        val prefix = (0..1).map { epoch(start + it * 30_000L) }
        val group = (2..11).map { epoch(start + it * 30_000L) }
        var checks = 0
        assertFalse(store.appendNightBatch(prefix, config, rev, false) { ++checks == 1 })
        assertEquals(2, checks)
        assertTrue(store.pending(64).isEmpty())
        assertTrue(store.appendNightBatch(prefix, config, rev, false))
        for (invalidateBeforeInsert in listOf(true, false)) {
            checks = 0
            assertFalse(store.appendNightBatch(group, config, rev, false) {
                !invalidateBeforeInsert && ++checks == 1
            })
            assertEquals(prefix, store.pending(64))
        }
        assertTrue(store.appendNightBatch(group, config, rev, false))
        assertEquals(prefix + group, store.pending(64))
    }

    @Test fun observedPrefixIsDistinctAndFinalWriterRevocationRollsBack() = runBlocking {
        val rev = HealthBackground.consentRevision.value
        val prefixEnd = start+30_000L
        val actualStop = start+120_000L
        // Small schema-valid fixture; the capture helper separately requires
        // >=60 active slots before it will mint this kind of evidence.
        val proof = HealthRecord(stableId("night/proof"),"sleepObservationV1",start,prefixEnd,
            mapOf("version" to 1.0,"incomplete" to 1.0,"reason" to 1.0,"profile" to 0.0,
                "sessionMs" to start.toDouble(),"preEpochs" to 0.0,"bedMs" to start.toDouble(),
                "wakeMs" to actualStop.toDouble(),"wakeSource" to 1.0,"actualStopMs" to actualStop.toDouble(),
                "prefixEndMs" to prefixEnd.toDouble(),"committedEpochs" to 1.0,
                "expectedEndMs" to actualStop.toDouble()),"wear","unknown")
        assertFalse(store.append(proof))
        assertFalse(store.appendNightBatch(listOf(epoch(start),proof),config,rev,false))
        var checks = 0
        assertFalse(store.appendNightBatch(listOf(epoch(start),proof),config,rev,true) { ++checks == 1 })
        assertEquals(2,checks)
        assertTrue(store.pending(8).isEmpty())
        val strict=HealthRecord(stableId("night/end"),"sleepSession",start,prefixEnd,
            mapOf("epochs" to 1.0),"wear","measured")
        assertFalse(store.appendNightBatch(listOf(epoch(start),strict,proof),config,rev,true))
        assertTrue(store.pending(8).isEmpty())
        assertTrue(store.appendNightBatch(listOf(epoch(start),proof),config,rev,true))
        val file=File(ctx.noBackupFilesDir,"loxis-health-v1.db")
        SQLiteDatabase.openDatabase(file.absolutePath,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT count(*) FROM queue WHERE mode='sleepV2'",null).use { c ->
                c.moveToFirst();assertEquals(2,c.getInt(0))
            }
        }
    }

    private fun localCount():Int {
        val file=File(ctx.noBackupFilesDir,"loxis-health-v1.db")
        return SQLiteDatabase.openDatabase(file.absolutePath,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT count(*) FROM queue WHERE mode='nightAux'",null).use { c -> c.moveToFirst(); c.getInt(0) }
        }
    }
    @Test fun temperatureIsLocalOnlyAndRevocationPurgesIt() = runBlocking {
        val rev=HealthBackground.consentRevision.value
        val t=(start/60_000L)*60_000L+30_000L
        val row=HealthRecord(stableId("night/temp"),"overnightTemperature",t,t,
            mapOf("skinTempCelsius" to 33.2,"sampleCount" to 1.0,"ambientSampleCount" to 0.0),"samsung","measured")
        assertFalse(store.append(row))
        var checks = 0
        assertFalse(store.appendNightAuxiliary(listOf(row), config, rev) { ++checks == 1 })
        assertEquals(2, checks)
        assertEquals(0, localCount())
        assertFalse(store.appendNightAuxiliary(listOf(row), config, rev) { false })
        assertEquals(0, localCount())
        assertTrue(store.appendNightAuxiliary(listOf(row),config,rev))
        assertEquals(1,localCount())
        assertTrue(store.pending(64).isEmpty())
        store.acknowledgePeer("testPeer",row.id)
        assertEquals(1,localCount())
        store.configure(config.copy(sleepV2=false),start+120_000L)
        assertFalse(store.settings().nightTemperature)
        assertEquals(0,localCount())
        assertFalse(store.appendNightAuxiliary(listOf(row),config,rev))
    }

    @Test fun sharingStartsAtWatchConsentAndOnlyAuthorizedPeerAcksReachTheAuxiliaryPartition() = runBlocking {
        val revision = HealthBackground.consentRevision.value
        val consent = start + 120_000L
        fun temperature(at: Long) = HealthRecord(stableId("temperature/$at"), "overnightTemperature", at, at,
            mapOf("skinTempCelsius" to 34.1, "sampleCount" to 1.0, "ambientSampleCount" to 0.0,
                "providerStatus" to 0.0), "samsung", "measured")
        val old = temperature(start)
        val preConsent = temperature(consent - 1)
        val current = temperature(consent)
        val next = temperature(consent + 1)
        val shared = config.copy(shareNightTemperature = true)
        assertTrue(store.appendNightAuxiliary(listOf(old), config, revision))
        store.configure(shared, consent)
        assertTrue(store.appendNightAuxiliary(listOf(preConsent, current, next), shared, revision))
        assertTrue(store.pending(64).isEmpty())
        assertEquals(listOf(current.id, next.id), store.pending(64, includeNightTemperature = true).map { it.id })
        assertTrue(store.pending(64, includeNightTemperature = true).none { "providerStatus" in it.values })
        assertFalse(store.acknowledgePeer("phone", old.id, includeNightTemperature = true))
        assertFalse(store.acknowledgePeer("phone", current.id))
        assertFalse(store.acknowledgePeer("phone", current.id, includeNightTemperature = true) { false })
        assertTrue(store.acknowledgePeer("phone", current.id, includeNightTemperature = true))
        assertTrue(store.acknowledgePeerBatch("phone", listOf(next.id), "digest", includeNightTemperature = true))
        assertTrue(store.pending(64, includeNightTemperature = true).isEmpty())
        assertTrue(store.appendNightAuxiliary(listOf(temperature(consent + 2)), shared, revision))
        store.configure(config, consent + 3)
        assertFalse(store.acknowledgePeer("phone", temperature(consent + 2).id, includeNightTemperature = true))
        assertEquals(2, localCount())
        store.configure(config.copy(nightTemperature = false), consent + 4)
        assertEquals(0, localCount())
    }


    @Test fun staleProvisionalWakeAfterRegrant() = runBlocking {
        val wake = start + 30_000L
        val token = PendingPreWake.armProvisional(ctx, wake, java.util.UUID.randomUUID().toString(), start)
        store.configure(config.copy(sleepV2 = false), wake + 1)
        store.configure(config, wake + 2)
        val newer = wake + 3
        assertTrue(store.applyActivityState(newer, true, newer))
        store.markAwake(wake, token)
        PendingPreWake.forgetProcessForTest()
        val reopened = HealthRecordStore(ctx)
        reopened.recoverPendingWake()
        assertEquals(newer, reopened.asleepSince())
        assertFalse(reopened.holdingWake(newer))
        assertNull(PendingPreWake.current())
    }

}
