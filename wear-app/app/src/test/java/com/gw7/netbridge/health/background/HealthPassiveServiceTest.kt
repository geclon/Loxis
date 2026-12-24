package com.gw7.netbridge.health.background

import android.Manifest
import android.app.Application
import androidx.health.services.client.data.UserActivityInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Instant

/** Drive the actual Health Services callback, without real health data or service registration. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34])
class HealthPassiveServiceTest {
    @Test fun bothCalorieFeedsMarkTotalBurnAndKeepDailySnapshotBoundaries() = runBlocking {
        val app:Application=RuntimeEnvironment.getApplication()
        val store=HealthRecordStore(app)
        val t=System.currentTimeMillis()-1000
        try {
            store.configure(HealthSettings(),t)
            store.configure(HealthSettings(enabled=true,passive=true),t)
            val points=listOf(PassivePoint("c1","calories",t,t+10,4.0),
                PassivePoint("c2","calories",t,t+20,320.0,true,"A"),
                PassivePoint("c3","calories",t,t+30,325.0,true,"A"))
            assertTrue(store.ingest(points,t+100))
            val rows=store.pending(8)
            assertEquals(9.0,rows.sumOf { it.values.getValue("kcal") },0.0)
            assertTrue(rows.all { it.values["includesBmr"]==1.0 })
        } finally { HealthRecordStore.closeForTest(app) }
    }

    @Test fun hardwareDecoderUsesEventTimeAndRejectsStaleFractionalOrUnknownBootSamples() {
        assertEquals(HardwareSteps(18_000,8,1234),StepCounterSnapshot.decode(1234f,1_000_000_000,3_000_000_000,20_000,8))
        assertNull(StepCounterSnapshot.decode(1234f,1,12_000_000_000,20_000,8))
        assertNull(StepCounterSnapshot.decode(1234f,2,1,20_000,8))
        assertNull(StepCounterSnapshot.decode(1234f,1,2,20_000,-1))
        for (v in listOf(-1f,Float.NaN,Float.POSITIVE_INFINITY,16_777_216f,12.5f))
            assertNull(StepCounterSnapshot.decode(v,1,2,20_000,8))
    }

    @Test fun realDailyIntervalCallbackKeepsRevisedCountersWithoutAHardwareSensor() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val service = Robolectric.buildService(HealthPassiveService::class.java).create().get()
        val store = HealthRecordStore(app)
        val now = System.currentTimeMillis()
        try {
            store.configure(HealthSettings(),now-60_000)
            store.configure(HealthSettings(enabled=true,passive=true),now-60_000)
            shadowOf(app).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
            val end = java.time.Duration.ofMillis(android.os.SystemClock.elapsedRealtime())
            val start = java.time.Duration.ZERO
            val batch = androidx.health.services.client.data.DataPointContainer(listOf(
                androidx.health.services.client.data.IntervalDataPoint(androidx.health.services.client.data.DataType.STEPS_DAILY,686L,start,end),
                androidx.health.services.client.data.IntervalDataPoint(androidx.health.services.client.data.DataType.STEPS_DAILY,713L,start,end)))
            service.onNewDataPointsReceived(batch)
            assertEquals(713,store.todaySteps())
            assertEquals(713.0,store.pending(10).sumOf { it.values.getValue("steps") },0.0)
            service.onNewDataPointsReceived(batch)
            assertEquals(713.0,store.pending(10).sumOf { it.values.getValue("steps") },0.0)
        } finally { HealthRecordStore.closeForTest(app); service.onDestroy() }
    }

    @Test fun sleepCallbackRequiresCurrentOptInAndActivityPermission()=runBlocking {
        val app:Application=RuntimeEnvironment.getApplication()
        val now=System.currentTimeMillis()
        val service=Robolectric.buildService(HealthPassiveService::class.java).create().get()
        val store=HealthRecordStore(app)
        try {
            store.configure(HealthSettings(),now-100)
            shadowOf(app).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
            val event=UserActivityInfo.createAsleepState(Instant.ofEpochMilli(now))
            service.onUserActivityInfoReceived(event)
            assertTrue(store.pending(5).isEmpty())
            store.configure(HealthSettings(enabled=true,passive=true),now-50)
            service.onUserActivityInfoReceived(event); service.onUserActivityInfoReceived(event)
            val record=store.pending(5).single()
            assertEquals("sleepState",record.kind); assertEquals(mapOf("asleep" to 1.0),record.values)
            shadowOf(app).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
            service.onUserActivityInfoReceived(UserActivityInfo.createPassiveActivityState(Instant.ofEpochMilli(now+1)))
            assertEquals(1,store.pending(5).size)
        } finally { HealthRecordStore.closeForTest(app); service.onDestroy() }
    }
}
