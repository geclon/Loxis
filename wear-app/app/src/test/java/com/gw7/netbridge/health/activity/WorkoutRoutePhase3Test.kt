package com.gw7.netbridge.health.activity

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkoutRoutePhase3Test {
    @Test fun modesAndIndoorPrivacy() {
        assertEquals(listOf(0, 1, 2, 3, 4, 5), WorkoutMode.entries.map { it.code })
        assertFalse(WorkoutMode.INDOOR_RUN.allowsRoute)
        assertFalse(WorkoutMode.STRENGTH.allowsRoute)
        val t = WorkoutMetricsEngine(WorkoutMode.INDOOR_RUN, startWallMs = 1000)
        t.start(1000); t.beginCadence(100); t.onLocation(48.0, 22.0, null, 2000, 2000, 1100, 7.0)
        assertTrue(t.downsampledRoute().isEmpty())
    }

    @Test fun providerLossClearsStaleHeartAndNeverBridgesZones() {
        val t = WorkoutMetricsEngine(WorkoutMode.RUN, startWallMs = 1000)
        t.start(1000); t.beginCadence(0)
        val good = androidx.health.services.client.data.HeartRateAccuracy.SensorStatus.ACCURACY_HIGH
        val lost = androidx.health.services.client.data.HeartRateAccuracy.SensorStatus.NO_CONTACT
        val unreliable = androidx.health.services.client.data.HeartRateAccuracy.SensorStatus.UNRELIABLE
        fun fix(ms: Long) = t.onLocation(48.0, 22.0, null, ms+1000, ms+1000, ms, 6.0)
        t.onProviderHeartRate(120.0, good, 1000)
        t.onProviderHeartRate(155.0, lost, 1100); fix(1101)
        t.onProviderHeartRate(155.0, unreliable, 1200); fix(1201)
        t.onProviderHeartRate(150.0, good, 1050); fix(1300) // old before loss
        t.onProviderHeartRate(120.0, good, 2000); fix(2001)
        t.onProviderHrAvailability(false, 2050)
        t.onProviderHeartRate(155.0, good, 2100); fix(2101)
        t.onProviderHrAvailability(true, 4000)
        t.onProviderHeartRate(155.0, good, 3900); fix(4001)
        t.onProviderHeartRate(120.0, good, 4300)
        for (n in 1..4) t.onProviderHeartRate(120.0, good, 4300L+n*250)
        t.onProviderHeartRate(120.0, good, 90_000)
        assertEquals(listOf(null, null, null, 120, null, null), t.downsampledRoute().map { it.hrBpm })
        val snap = t.snapshot(100000L, true, WorkoutPhase.ACTIVE)
        assertEquals(120, snap.maxHrBpm); assertEquals(1L, snap.zoneSeconds.sum())
    }

    @Test fun dedicatedTrialStartsAtFirstQualifiedFixAndRetainsBoundaries() {
        val t = WorkoutMetricsEngine(WorkoutMode.RUN, startWallMs = 1000L, cooperTest = true)
        t.start(1000); t.beginCadence(0)
        fun fix(ms: Long, quality: Double = 5.0) = t.onLocation(48.0, 22.0, null, 1000+ms, 1000+ms, ms, quality)
        fix(0); t.onHeartRate(125, 2000); fix(2000, 70.0)
        assertNull(t.snapshot(3000, true, WorkoutPhase.ACTIVE).trialElapsedMs)
        for (ms in 4000L..750000L step 2000L) { t.onHeartRate(125, ms); fix(ms) }
        val snapshot = t.snapshot(751000L, true, WorkoutPhase.ACTIVE)
        assertEquals(720000L, snapshot.trialElapsedMs)
        val encoded = t.downsampledRoute(160).map { it.fixWallMs }
        assertTrue(5000L in encoded && 725000L in encoded)
        val record = t.buildRecord(751000L)
        val payload = org.json.JSONObject(String(java.util.Base64.getDecoder().decode(record.payloadBase64!!)))
        assertEquals("cooper12", payload.getString("fieldTest"))
    }

    @Test fun fieldTestNeverHidesUnobservedGapOrPoorHeartCoverage() {
        fun payload(interrupt: Boolean, missingHr: Boolean): org.json.JSONObject {
            val t = WorkoutMetricsEngine(WorkoutMode.RUN, startWallMs = 1000L, cooperTest = true)
            t.start(1000); t.beginCadence(0)
            for (ms in 0L..800000L step 2000L) {
                if (interrupt && ms in 60000L..82000L) continue
                if (!missingHr || ms < 6000L) t.onHeartRate(120, ms)
                t.onLocation(48.0, 22.0, null, ms+1000, ms+1000, ms, 4.0)
            }
            val record = t.buildRecord(802000L)
            return org.json.JSONObject(String(java.util.Base64.getDecoder().decode(record.payloadBase64!!)))
        }
        assertFalse(payload(true, false).has("fieldTest"))
        assertFalse(payload(false, true).has("fieldTest"))
    }

    @Test fun freshHrOnlyAndNeverBridgePause() {
        val t = WorkoutMetricsEngine(WorkoutMode.RUN, startWallMs = 1000)
        fun fix(ms: Long) { t.onLocation(48.0, 22.0, null, ms + 900, ms + 900, ms, 7.5) }
        fix(100); assertTrue(t.downsampledRoute().isEmpty())
        t.start(1000); t.beginCadence(100)
        t.onHeartRate(125, 200); fix(300); fix(5400)
        assertEquals(125, t.downsampledRoute()[0].hrBpm)
        assertNull(t.downsampledRoute()[1].hrBpm)
        t.pause(6500); fix(6000); assertEquals(2, t.downsampledRoute().size)
        t.resume(10000); t.beginCadence(9100)
        fix(8000); assertEquals(2, t.downsampledRoute().size)
        t.onHeartRate(154, 6000); fix(9500)
        val last = t.downsampledRoute().last()
        assertNull(last.hrBpm)
        assertEquals(10400L, last.fixWallMs)
        assertEquals(7.5, last.horizontalM!!, 0.0)
        assertNotEquals(t.downsampledRoute().first().segment, last.segment)
    }
}
