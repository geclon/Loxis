package com.gw7.netbridge.health.activity

import com.gw7.netbridge.health.sync.HealthWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WorkoutMetricsEngineTest {

    @Test
    fun liveCadenceAndWristWarningRespectPauseAndCycling() {
        val engine = WorkoutMetricsEngine(WorkoutMode.WALK, startWallMs = 1000L)
        engine.start(1000L)
        engine.beginCadence(200L)
        for (at in listOf(200L, 700L, 1200L)) engine.onStepEvent(false, at, 1)
        assertEquals(120, engine.snapshot(2000L, false, WorkoutPhase.ACTIVE, elapsedMs = 1200L).cadenceSpm)
        engine.onWristChange(false, 1300L)
        assertTrue(engine.snapshot(5000L, false, WorkoutPhase.ACTIVE, elapsedMs = 4300L).offBodyWarning)
        engine.pause(5000L)
        engine.onStepEvent(false, 4500L, 1)
        assertEquals(null, engine.snapshot(5000L, false, WorkoutPhase.PAUSED, elapsedMs = 4500L).cadenceSpm)
        engine.onWristChange(true, 4600L)
        assertTrue(!engine.snapshot(5100L, false, WorkoutPhase.PAUSED, elapsedMs = 4600L).offBodyWarning)
        engine.resume(5200L)
        engine.beginCadence(4700L)
        engine.onStepEvent(false, 4600L, 1)
        engine.onStepEvent(false, 4700L, 1)
        engine.onStepEvent(false, 5200L, 1)
        assertEquals(null, engine.snapshot(6000L, false, WorkoutPhase.ACTIVE, elapsedMs = 5200L).cadenceSpm)

        val cycle = WorkoutMetricsEngine(WorkoutMode.CYCLE, startWallMs = 1000L)
        cycle.start(1000L)
        cycle.beginCadence(200L)
        for (at in listOf(200L, 700L, 1200L)) cycle.onStepEvent(false, at, 1)
        assertEquals(null, cycle.snapshot(2000L, false, WorkoutPhase.ACTIVE, elapsedMs = 1200L).cadenceSpm)
    }

    @Test
    fun pauseResumeZonesSplitsAndWireValidation() {
        val start = 1_770_000_000_000L
        val engine = WorkoutMetricsEngine(WorkoutMode.RUN, userAge = 30, startWallMs = start) // maxHr = 190
        engine.start(start)

        // 5 minutes active, HR in Z3 (70-80% of 190 => 133..151 bpm)
        engine.beginCadence(0L)
        engine.onHeartRate(140, 1_000L)
        engine.onHeartRate(145, 11_000L)
        engine.onElevationGain(12.5)
        engine.onDistanceTotal(1_050.0, start + 300_000L)

        // Pause for 60s
        engine.pause(start + 300_000L)
        engine.onDistanceTotal(1_500.0, start + 330_000L) // ignored while paused
        engine.resume(start + 360_000L)

        engine.beginCadence(360_000L)
        engine.onHeartRate(175, 370_000L)
        assertEquals(0L, engine.snapshot(start + 370_000L, true, WorkoutPhase.ACTIVE).zoneSeconds[4])
        engine.onHeartRate(175, 380_000L) // Z5 (>=90% of 190 = 171)
        engine.onStepsTotal(1450)
        engine.onCaloriesTotal(110.0)
        engine.onSweatLoss(320.0)

        val record = engine.buildRecord(start + 420_000L) // 360s active, 420s wall
        HealthWire.validate(record)

        assertEquals(HealthWire.WORKOUT_SESSION_V1, record.kind)
        assertEquals(1.0, record.values["workoutType"]!!, 0.0)
        assertEquals(360_000.0, record.values["activeDurationMs"]!!, 0.0)
        assertEquals(360.0, record.values["durationSec"]!!, 0.0)
        assertEquals(1_050.0, record.values["distanceMeters"]!!, 0.0)
        assertEquals(12.5, record.values["elevationGainMeters"]!!, 0.0)
        assertEquals(320.0, record.values["sweatLossMl"]!!, 0.0)
        assertEquals(10.0, record.values["zone3Sec"]!!, 0.0)
        assertEquals(10.0, record.values["zone5Sec"]!!, 0.0)

        val payloadJson = org.json.JSONObject(String(Base64.getDecoder().decode(record.payloadBase64!!), Charsets.UTF_8))
        val split = payloadJson.getJSONArray("splits").getJSONObject(0)
        assertEquals(1, split.getInt("km"))
        assertEquals(300.0, split.getDouble("durationSec"), 0.0)
        assertEquals(143.0, split.getDouble("avgHrBpm"), 0.0)
        assertEquals(12.5, split.getDouble("elevationDeltaM"), 0.0)
    }

    @Test
    fun cumulativeProviderExcludesPauseAndDoesNotAddGpsTwice() {
        val start = 1_770_000_000_000L
        val engine = WorkoutMetricsEngine(WorkoutMode.WALK, startWallMs=start)
        engine.useProviderDistance()
        engine.start(start)
        engine.beginCadence(1_000L)
        engine.onDistanceTotal(100.0,start+1000)
        engine.onStepsTotal(120)
        engine.onCaloriesTotal(10.0)
        engine.onDistanceDelta(100.0,start+1000) // GPS route only
        engine.pause(start+2000)
        engine.onDistanceTotal(140.0,start+3000)
        engine.onStepsTotal(170)
        engine.onCaloriesTotal(14.0)
        val paused = engine.snapshot(start+3000,false,WorkoutPhase.PAUSED)
        assertEquals(100.0,paused.distanceMeters,0.0)
        assertEquals(120,paused.steps)
        assertEquals(10.0,paused.caloriesKcal,0.0)
        engine.resume(start+4000)
        engine.beginCadence(5_000L)
        assertTrue(!engine.acceptsLocationAt(4_999L))
        assertTrue(engine.acceptsLocationAt(5_000L))
        // Delayed provider paused data updates only the cursors.
        engine.onDistanceTotal(140.0,start+4100,providerActive=false)
        engine.onStepsTotal(170,providerActive=false)
        engine.onCaloriesTotal(14.0,providerActive=false)
        engine.onDistanceTotal(150.0,start+5000)
        engine.onStepsTotal(182)
        engine.onCaloriesTotal(15.0)
        // Replay and lower counts cannot inflate the active total.
        engine.onDistanceTotal(150.0,start+5050)
        engine.onStepsTotal(181)
        engine.onCaloriesTotal(15.0)
        val resumed = engine.snapshot(start+5000,false,WorkoutPhase.ACTIVE)
        assertEquals(110.0,resumed.distanceMeters,0.0)
        assertEquals(132,resumed.steps)
        assertEquals(11.0,resumed.caloriesKcal,0.0)
        assertTrue(resumed.splits.isEmpty())
        // 990m active, not 1030m; paused motion cannot trigger an early split.
        engine.onDistanceTotal(1030.0,start+10_000)
        assertTrue(engine.snapshot(start+10_000,false,WorkoutPhase.ACTIVE).splits.isEmpty())
        engine.onDistanceTotal(1040.0,start+11_000)
        val final = engine.snapshot(start+11_000,false,WorkoutPhase.ACTIVE)
        assertEquals(1000.0,final.distanceMeters,0.0)
        assertEquals(1,final.splits.size)
        assertEquals(9,final.splits.single().durationSec)
    }

    @Test
    fun providerHeldDuringPauseAndFallbackGpsDoNotLoseOrInventDistance() {
        val start = 1_770_000_000_000L
        val engine = WorkoutMetricsEngine(WorkoutMode.WALK, startWallMs=start)
        engine.useProviderDistance()
        engine.start(start)
        engine.onDistanceTotal(100.0,start+1000)
        engine.pause(start+2000)
        engine.resume(start+3000)
        // A provider that truly pauses may emit no updates during the pause.
        engine.onDistanceTotal(110.0,start+4000)
        assertEquals(110.0,engine.snapshot(start+4000,false,WorkoutPhase.ACTIVE).distanceMeters,0.0)

        val gps = WorkoutMetricsEngine(WorkoutMode.WALK,startWallMs=start)
        gps.start(start)
        val firstSegment = gps.activeSegment()
        gps.onDistanceDelta(100.0,start+1000)
        gps.pause(start+2000)
        assertEquals(null,gps.activeSegment())
        gps.onDistanceDelta(40.0,start+2500)
        gps.resume(start+3000)
        assertTrue(firstSegment != gps.activeSegment())
        gps.onDistanceDelta(10.0,start+4000)
        assertEquals(110.0,gps.snapshot(start+4000,false,WorkoutPhase.ACTIVE).distanceMeters,0.0)
    }

    @Test
    fun downsamplesLargeGpsTrackWithinWirePayloadCap() {
        val start = 1_770_000_000_000L
        val engine = WorkoutMetricsEngine(WorkoutMode.CYCLE, userAge = 35, startWallMs = start)
        engine.start(start)
        for (i in 0 until 1_200) {
            engine.onLocation(
                lat = 50.45 + i * 0.0001,
                lon = 30.52 + i * 0.0001,
                altM = 150.0 + (i % 20),
                nowMs = start + i * 1_000L
            )
        }
        val record = engine.buildRecord(start + 1_200_000L)
        HealthWire.validate(record)

        val gpsCount = record.values["gpsPoints"]!!.toInt()
        assertTrue(gpsCount <= WorkoutMetricsEngine.MAX_ROUTE_POINTS)
        val rawBytes = Base64.getDecoder().decode(record.payloadBase64!!)
        assertTrue(rawBytes.size <= WorkoutMetricsEngine.MAX_PAYLOAD_BYTES)
    }
}
