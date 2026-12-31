package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.sync.HealthRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShortWakeRecoveryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val config = HealthSettings(enabled = true, overnight = true, sleepV2 = true)
    private val zone = ZoneId.of("Europe/Kyiv")

    @Test fun crashReleasesUncommittedFence() = runBlocking {
        val wake = java.time.Instant.parse("2026-12-29T20:23:00Z").toEpochMilli()
        val store = HealthRecordStore(context)
        val asleep = wake - 500L
        store.configure(config, wake - 60_000L)
        assertTrue(store.applyActivityState(asleep, true, asleep))
        val token = PendingPreWake.armProvisional(context, wake, UUID.randomUUID().toString(), asleep)
        assertEquals(PreEligibility.POST_WAKE, store.preEligibility(config, wake, zone))
        assertFalse(store.holdingWake(wake))
        HealthRecordStore.closeForTest(context)
        PendingPreWake.forgetProcessForTest()

        val restored = HealthRecordStore(context)
        assertEquals(token.sessionId, PendingPreWake.current()?.sessionId)
        assertTrue(PendingPreWake.current()?.provisional == true)
        assertEquals(PreEligibility.READY, restored.preEligibility(config, wake, zone))
        assertFalse(restored.holdingWake(wake))
        assertNull(restored.asleepSince())
        assertNull(PendingPreWake.current())
        assertTrue(restored.applyActivityState(wake - 100L, true, wake))
        assertNull("Delayed asleep callback cannot re-open a stopped session", restored.asleepSince())
        assertTrue(restored.applyActivityState(wake + 500L, true, wake + 500L))
        assertEquals(wake + 500L, restored.asleepSince())
    }

    @Test fun automaticNapDoesNotPromoteWakeHoldAndAllowsAfternoonRestart() = runBlocking {
        val zone = ZoneId.of("Europe/Kyiv")
        val morningWake = java.time.ZonedDateTime.of(2026, 12, 29, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
        val afternoonStart = java.time.ZonedDateTime.of(2026, 12, 29, 14, 0, 0, 0, zone).toInstant().toEpochMilli()
        val store = HealthRecordStore(context)
        val revision = HealthBackground.consentRevision.value
        store.configure(config, morningWake - 60_000L)
        store.markAwake(morningWake)
        assertTrue(store.applyActivityState(afternoonStart, true, afternoonStart))
        assertEquals(afternoonStart, store.asleepSince())

        // Automatic daytime nap (140 epochs = 70 min) must not promote wakeHoldUntil / preWakeAt.
        val classification = sleepCaptureContext(140, nap = false, confirmation = 2, eligibleEnd = true,
            zone = zone.id, autoNap = true)
        assertEquals(2, classification.role)
        val recentEnd = System.currentTimeMillis() / 30_000L * 30_000L
        val recentStart = recentEnd - 140 * 30_000L
        val recentSidecar = classification.record(recentStart, recentEnd, 0, 140)
        val recentMarker = HealthRecord(stableId("test/autonap/marker/$recentStart"), "sleepSession",
            recentStart, recentEnd, mapOf("epochs" to 140.0, "preEpochs" to 0.0), "wear", "measured")
        val recentEpoch = HealthRecord(stableId("test/autonap/last/$recentStart"), "sleepEpoch",
            recentEnd - 30_000L, recentEnd,
            mapOf("sessionMs" to recentStart.toDouble(), "accSamples" to 0.0), "wear", "unknown")
        store.configure(HealthSettings(), recentStart - 2_000L)
        store.configure(config, recentStart - 1_000L)
        val recentToken = PendingPreWake.armProvisional(context, recentEnd, UUID.randomUUID().toString(), recentStart)
        assertTrue(store.appendNightBatch(listOf(recentEpoch, recentMarker, recentSidecar), config, revision, wake = recentToken))
        PendingPreWake.forgetProcessForTest()
        val reopened = HealthRecordStore(context)
        reopened.recoverPendingWake()
        assertFalse("Automatic nap must not hold wake", reopened.holdingWake(recentEnd))
        assertNull(PendingPreWake.current())
        assertTrue(reopened.pending(10, includeEnergyContext = true).contains(recentSidecar))
    }

    @Test fun earlyDaytimeWakeRequiresCorroborationAndKeepsEarliestCutoff() {
        val wake = WakeDetector(minEpochs = 0)
        wake.onScreenOn(1_000L)
        assertFalse(wake.onScreenHoldElapsed(1_000L))
        assertFalse(wake.onUserPresent(2_000L))
        assertTrue(wake.onScreenHoldElapsed(1_000L))
        val cutoff = DaytimeWakeCutoff()
        assertNull(cutoff.observe(900L, 1_000L, 25_000L))
        assertEquals(23_000L, cutoff.observe(23_000L, 1_000L, 25_000L))
        assertEquals(12_000L, cutoff.observe(12_000L, 1_000L, 25_000L))
        assertEquals(12_000L, cutoff.observe(24_000L, 1_000L, 25_000L))
        assertEquals(0, sleepCaptureContext(0, false, 2, true, zone.id, autoNap = true).role)
    }

    @Test fun wakeDuringBatchWriteCanFinalizeItsPreWakePrefix() = runBlocking {
        val start = 1_800_000_000_000L
        val end = start + 2 * EPOCH_MS
        var now = start
        var wake: Long? = null
        val rows = mutableListOf<HealthRecord>()
        captureSleepEpochs(
            grid = SleepEpochGrid(start), now = { now },
            state = { if (wake != null) SleepV2State.NATURAL_END else SleepV2State.ACTIVE },
            samples = { kotlinx.coroutines.flow.flow { kotlinx.coroutines.awaitCancellation() } },
            append = { error("Expected a batch") }, waitMs = { now += it; kotlinx.coroutines.yield() },
            appendBatch = { batch, notify ->
                if (!notify) {
                    wake = end + 1_000L
                    false
                } else rows.addAll(batch)
            },
            batchFlushEpochs = 3, daytimeStopAt = { wake },
        )
        assertEquals(2, rows.count { it.kind == "sleepEpoch" })
        assertEquals(end, rows.single { it.kind == "sleepSession" }.endMs)
    }

    @Test fun onlyConfirmedMainPromotesWake() = runBlocking {
        val end = System.currentTimeMillis() / 30_000L * 30_000L
        val store = HealthRecordStore(context)
        val revision = HealthBackground.consentRevision.value
        for ((active, nap, confirmation) in listOf(Triple(59, false, 1), Triple(60, true, 1),
            Triple(60, false, 0), Triple(60, false, 1))) {
            val pre = 2
            val start = end - (active + pre) * 30_000L
            store.configure(HealthSettings(), start - 2_000L)
            store.configure(config, start - 1_000L)
            val token = PendingPreWake.armProvisional(context, end, UUID.randomUUID().toString(), start)
            val classification = sleepCaptureContext(active, nap, confirmation, true, zone.id)
            val sidecar = classification.record(start, end, pre, active)
            val marker = HealthRecord(stableId("test/marker/$start"), "sleepSession", start, end,
                mapOf("epochs" to (active + pre).toDouble(), "preEpochs" to pre.toDouble()),
                "wear", "measured")
            val finalEpoch = HealthRecord(stableId("test/last/$start"), "sleepEpoch", end - 30_000L, end,
                mapOf("sessionMs" to start.toDouble(), "accSamples" to 0.0), "wear", "unknown")
            val rows = listOf(finalEpoch) + (if (active >= 60 && classification.role != 0) listOf(marker) else emptyList()) + sidecar
            if (classification.role == 1) {
                var checks = 0
                assertFalse(store.appendNightBatch(rows, config, revision, wake = token) { ++checks == 1 })
                assertFalse(store.holdingWake(end))
                assertTrue(store.pending(10, includeEnergyContext = true).isEmpty())
            }
            assertTrue(store.appendNightBatch(rows, config, revision, wake = token))
            PendingPreWake.forgetProcessForTest()
            val reopened = HealthRecordStore(context)
            reopened.recoverPendingWake()
            assertEquals(classification.role == 1, reopened.holdingWake(end))
            assertNull(PendingPreWake.current())
            assertTrue(reopened.pending(10, includeEnergyContext = true).contains(sidecar))
        }
    }
}
