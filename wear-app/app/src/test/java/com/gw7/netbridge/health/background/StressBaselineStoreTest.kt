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
@Config(sdk = [34])
class StressBaselineStoreTest {
    private lateinit var ctx: Context
    private lateinit var store: HealthRecordStore
    private val t = System.currentTimeMillis() - 2 * 86_400_000L
    private val settings = HealthSettings(enabled = true, stressMode = StressMode.CONTINUOUS)

    @Before fun setUp() = runBlocking {
        ctx = RuntimeEnvironment.getApplication()
        store = HealthRecordStore(ctx)
        store.configure(HealthSettings(), t)
        store.configure(settings, t)
    }

    @After fun close() = HealthRecordStore.closeForTest(ctx)

    private fun record(i: Int, source: String = "wear", bpm: Double? = 70.0, rmssd: Double = 40.0): HealthRecord {
        val start = t + i * 120_000L
        val values = mutableMapOf("rmssdMs" to rmssd, "sdnnMs" to 30.0)
        bpm?.let { values["stressIbiMeanBpm"] = it }
        return HealthRecord(stableId("stress-test/$source/$i"), "stress", start, start + 30_000L,
            values, source, "unknown")
    }

    @Test fun pendingPairBaselineIsManualAndSurvivesAckAndReopen() = runBlocking {
        // Legacy automatic background still updates the old key, never the paired one.
        repeat(10) { i ->
            val monitor = store.stressWithBaseline(record(i, bpm = null))
            assertEquals(0.0, monitor.values["stressBaselinePairs"]!!, 0.0)
            assertEquals(1.0, monitor.values["stressAutomaticHrvOnly"]!!, 0.0)
            assertEquals("unknown", monitor.quality)
            assertNull(monitor.values["stressIndexV2"])
            assertTrue(store.append(monitor, settings))
        }
        repeat(7) { i ->
            val manual = store.stressWithBaseline(record(20 + i), manual = true)
            assertEquals(i.toDouble(), manual.values["stressBaselinePairs"]!!, 0.0)
            assertEquals("unknown", manual.quality)
            assertNull(manual.values["stressAutomaticHrvOnly"])
            assertNull(manual.values["stressIndexV2"])
            assertNull(manual.values["variabilityRelativePercent"])
            assertTrue(store.append(manual))
            assertTrue(store.append(manual)) // same queued record/ID must not count twice
        }
        store.acknowledge(store.pending(128).map { it.id })
        HealthRecordStore.closeForTest(ctx)
        store = HealthRecordStore(ctx)
        val new = store.stressWithBaseline(record(40, bpm = 100.0, rmssd = 15.0), manual = true)
        assertEquals(7.0, new.values["stressBaselinePairs"]!!, 0.0)
        assertEquals(100.0, new.values["stressIndexV2"]!!, 0.0)
        assertEquals("estimated", new.quality)
        assertNull(new.values["stressAutomaticHrvOnly"])
        assertTrue(store.append(new))
        assertEquals(8.0, store.stressWithBaseline(record(41), manual = true).values["stressBaselinePairs"]!!, 0.0)
        assertNull(store.stressWithBaseline(record(41, source = "samsung"), manual = true).values["stressIndexV2"])
    }

    private fun comparisonKeys(): Set<String> =
        SQLiteDatabase.openDatabase(File(ctx.noBackupFilesDir, "loxis-health-v1.db").absolutePath,
            null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT k FROM kv WHERE k IN ('hrv.baseline.v1','stress.baseline.v2')", null).use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
        }

    @Test fun clearAndDisableEraseBothComparisonHistories() = runBlocking {
        for (i in 1..7) assertTrue(store.append(store.stressWithBaseline(record(i), manual = true)))
        assertNotNull(store.stressWithBaseline(record(9), manual = true).values["stressIndexV2"])
        assertEquals(setOf("hrv.baseline.v1", "stress.baseline.v2"), comparisonKeys())
        store.clear()
        assertTrue(comparisonKeys().isEmpty())
        // Old buffered records cannot populate the wiped baseline.
        assertFalse(store.append(store.stressWithBaseline(record(9), manual = true)))
        store.configure(HealthSettings(), t + 43_000_000L)
        store.configure(settings, t + 44_000_000L)
        // New consent window is deliberately much later than the old comparison sessions.
        val r = record(500)
        val pending = store.stressWithBaseline(r, manual = true)
        assertEquals(0.0, pending.values["stressBaselinePairs"]!!, 0.0)
        assertNull(pending.values["stressIndexV2"])
        assertTrue(store.append(pending))
        assertEquals(setOf("hrv.baseline.v1", "stress.baseline.v2"), comparisonKeys())
        store.configure(HealthSettings(), t + 45_000_000L)
        assertTrue(comparisonKeys().isEmpty())
        store.configure(settings, t + 46_000_000L)
        val further = store.stressWithBaseline(record(501), manual = true)
        assertEquals(0.0, further.values["stressBaselinePairs"]!!, 0.0)
        assertNull(further.values["stressIndexV2"])
    }

    @Test fun automaticHrvIsExplicitAndCannotTrainTheManualBaseline() = runBlocking {
        // Even if an automatic caller accidentally includes a pair or derived score,
        // it cannot publish an index or teach the manual model.
        for (i in 1..7) {
            val raw = record(i).let { r -> r.copy(values = r.values + mapOf(
                "stressIndexV2" to 65.0, "stressBaselinePairs" to 7.0, "variabilityRelativePercent" to 10.0)) }
            val automatic = store.stressWithBaseline(raw)
            assertEquals(1.0, automatic.values["stressAutomaticHrvOnly"]!!, 0.0)
            assertEquals(0.0, automatic.values["stressBaselinePairs"]!!, 0.0)
            assertEquals(0.0, automatic.values["baselineSessions"]!!, 0.0)
            assertEquals("unknown", automatic.quality)
            assertNull(automatic.values["stressIndexV2"])
            assertNull(automatic.values["variabilityRelativePercent"])
            assertNull(automatic.values["stressIbiMeanBpm"])
            // Defense in depth: a mislabeled append without monitoring settings still
            // cannot train while the explicit automatic-only flag is present.
            assertTrue(store.append(automatic.copy(values = automatic.values + ("stressIbiMeanBpm" to 70.0))))
        }
        val rawManual = record(10).let { r -> r.copy(values = r.values + ("stressAutomaticHrvOnly" to 1.0)) }
        val manual = store.stressWithBaseline(rawManual, manual = true)
        assertNull(manual.values["stressAutomaticHrvOnly"])
        assertEquals(0.0, manual.values["stressBaselinePairs"]!!, 0.0)
        assertNull(manual.values["stressIndexV2"])
        assertTrue(store.append(manual))
        assertEquals(1.0, store.stressWithBaseline(record(11), manual = true).values["stressBaselinePairs"]!!, 0.0)
    }

    @Test fun absentOrBadFeatureAndMonitoringAppendNeverTrainManualComparison() = runBlocking {
        for (i in 1..7) {
            val absent = store.stressWithBaseline(record(i, bpm = null), manual = true)
            assertNull(absent.values["stressIndexV2"])
            assertTrue(store.append(absent))
            val unusable = store.stressWithBaseline(record(i + 10, rmssd = 0.0), manual = true)
            assertNull(unusable.values["stressIndexV2"])
            assertTrue(store.append(unusable))
            // Even an accidental usable pair through the monitoring API is excluded.
            val background = store.stressWithBaseline(record(i + 20), manual = true)
            assertTrue(store.append(background, settings))
            val fabricated = store.stressWithBaseline(record(i + 30).copy(quality = "estimated"), manual = true)
            assertNull(fabricated.values["stressIbiMeanBpm"])
            assertTrue(store.append(fabricated))
        }
        val manual = store.stressWithBaseline(record(50), manual = true)
        assertEquals(0.0, manual.values["stressBaselinePairs"]!!, 0.0)
        assertEquals("unknown", manual.quality)
        assertNull(manual.values["stressIndexV2"])
    }
}
