package com.gw7.netbridge.health.background

import androidx.health.services.client.data.DataType
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class PassiveElevationLedgerTest {
    private val zone = ZoneId.of("UTC")
    private val day = "2026-12-29"
    private val midnight = Instant.parse("2026-12-29T00:00:00Z").toEpochMilli()
    private fun put(old: PassiveElevationLedger?, daily: Boolean, a: Long, b: Long, meters: Double,
        authorized: Boolean = true, scope: String = "scope", today: String = day, tz: ZoneId = zone,
        elapsedEndMs: Long = 100_000L+b) =
        PassiveElevationLedger.update(old, scope, today, tz, daily, midnight+a, midnight+b, meters, authorized, elapsedEndMs)

    @Test fun dailySnapshotNotSummedAndFractionsPreserved() {
        val initial = put(null,true,0,1000,3.25)!!
        assertEquals(3.25,initial.observedMeters!!,0.0)
        val updated = put(initial,true,0,2000,3.75)!!
        assertEquals(3.75,updated.observedMeters!!,0.0)
        assertNull(put(updated,true,0,2000,3.75))
        assertNull(put(updated,true,0,3000,2.0))
        assertEquals(updated,PassiveElevationLedger.decode(updated.encode()))
    }

    @Test fun unprovenHistoryIsBaselineOnly() {
        val baseline = put(null,true,-10_000,1000,50.0, false)!!
        assertNull(baseline.observedMeters)
        assertEquals(baseline,PassiveElevationLedger.decode(baseline.encode()))
        val next = put(baseline,true,-10_000,2000,51.5, false)!!
        assertEquals(1.5,next.observedMeters!!,0.0)
        val freshGrant = put(next,true,-10_000,3000,53.0,false,scope="new")!!
        assertNull(freshGrant.observedMeters)
    }

    @Test fun intervalsRejectReplayOverlapAndCrossDay() {
        val first = put(null,false,0,1000,2.5)!!
        assertNull(put(first,false,500,1500,5.0))
        assertNull(put(first,false,0,1000,2.5))
        val next = put(first,false,1000,2000,3.25)!!
        assertEquals(5.75,next.observedMeters!!,0.0)
        assertNull(put(next,false,-1000,1000,3.0))
        assertNull(put(next,false,2000,2000,5.0))
        assertNull(put(next,false,2000,3000,Double.NaN))
        val tomorrow = put(next,false,86_400_000,86_401_000,1.25,today="2026-12-30")!!
        assertEquals(1.25,tomorrow.observedMeters!!,0.0)
        val shifted = put(next,false,2000,3000,4.0,scope="shifted",tz=ZoneId.of("Europe/Kyiv"))!!
        assertEquals(4.0,shifted.observedMeters!!,0.0)
    }

    @Test fun wallClockCorrectionCannotReplayOrDropRealIntervals() {
        val first = put(null,false,2000,3000,2.5,elapsedEndMs=10_000)!!
        // Identical sensor interval with a shifted wall clock remains a duplicate.
        assertNull(put(first,false,4000,5000,2.5,elapsedEndMs=10_000))
        // New packet after a backward wall offset overlaps in wall time but not in boot time.
        val next = put(first,false,1000,2000,1.25,elapsedEndMs=11_000)!!
        assertEquals(3.75,next.observedMeters!!,0.0)
        assertEquals(11_000L,next.endElapsedMs)
        assertNull(put(next,false,3000,5000,5.0,elapsedEndMs=12_000)) // real overlap
        val daily = put(null,true,0,1000,15.0,elapsedEndMs=20_000)!!
        assertNull(put(daily,true,0,2000,15.0,elapsedEndMs=20_000))
        assertEquals(16.0,put(daily,true,0,900,16.0,elapsedEndMs=21_000)!!.observedMeters!!,0.0)
    }

    @Test fun routeChangeCannotMixDailyAndDeltaAndNeverExports() {
        val first = put(null,false,0,1000,2.5)!!
        val switched = put(first,true,0,2000,2.5,false)!!
        assertNull(switched.observedMeters)
        assertEquals(setOf("elevationGain:daily"),passiveRegistrationKinds(setOf(DataType.ELEVATION_GAIN_DAILY)))
        assertEquals(setOf("elevationGain:delta"),passiveRegistrationKinds(setOf(DataType.ELEVATION_GAIN)))
        assertTrue(passiveRecords(listOf(PassivePoint("sample","elevationGain",midnight,midnight+1000,3.0))).isEmpty())
    }
}
