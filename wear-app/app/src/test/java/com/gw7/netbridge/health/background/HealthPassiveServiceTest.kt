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
