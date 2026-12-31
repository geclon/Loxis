package com.gw7.netbridge.health.sensors

import android.content.Context
import com.gw7.netbridge.health.background.HealthRecordStore
import com.gw7.netbridge.health.background.HealthSettings
import com.gw7.netbridge.health.ipc.HealthCapabilities
import com.gw7.netbridge.health.ipc.HealthClientException
import com.gw7.netbridge.health.ipc.HealthFailure
import com.gw7.netbridge.health.ipc.HealthPlatformClient
import com.gw7.netbridge.health.ipc.HealthTrackers
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorSource
import com.gw7.netbridge.health.ipc.SensorValue
import com.gw7.netbridge.health.sync.HealthWire
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PpgOnDemandSessionTest {
    private lateinit var ctx: Context
    private lateinit var store: HealthRecordStore

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        PpgOnDemandSession.setConsent(ctx, false)
        store = HealthRecordStore(ctx)
        runBlocking { store.configure(HealthSettings(), 1_000_000L) }
    }

    @After
    fun tearDown() {
        PpgOnDemandSession.setConsent(ctx, false)
        HealthRecordStore.closeForTest(ctx)
    }

    @Test
    fun collectorPacks15Sec25HzGreenRedIrWithin24KbWireCap() {
        val collector = PpgOnDemandCollector(targetDurationSec = 15)
        val totalFrames = 15 * 25
        for (i in 0 until totalFrames + 20) {
            val sample = SensorSample(
                trackerType = HealthTrackers.PPG_ON_DEMAND,
                timestampMs = 1_700_000_000_000L + i * 40L,
                values = listOf(
                    SensorValue(intValue = 100_000 + i),
                    SensorValue(intValue = 80_000 + i),
                    SensorValue(intValue = 90_000 + i),
                ),
                source = SensorSource.SAMSUNG,
            )
            collector.addSample(sample)
        }
        assertEquals(totalFrames, collector.frameCount)
        assertTrue(collector.isComplete)

        val record = collector.buildRecord()
        assertEquals("ppg", record.kind)
        assertEquals("samsung", record.source)
        assertEquals("measured", record.quality)
        assertEquals(15.0, record.values["durationSec"])
        assertEquals(25.0, record.values["sampleRateHz"])
        assertEquals(totalFrames.toDouble(), record.values["frames"])
        assertEquals(3.0, record.values["channels"])
        assertEquals(1.0, record.values["onDemand"])

        val b64 = record.payloadBase64!!
        assertTrue(b64.length <= PpgOnDemandCollector.MAX_BASE64_CHARS)
        val rawBytes = Base64.getDecoder().decode(b64)
        assertTrue(rawBytes.size <= PpgOnDemandCollector.MAX_BINARY_BYTES)

        val encoded = HealthWire.encodeRecord(record)
        assertEquals(record, HealthWire.decodeRecord(encoded))
    }

    @Test
    fun resolveTrackerPrefersOnDemandAndFallsBackToContinuousOnlyIfAbsent() {
        val both = HealthCapabilities(
            samsung = setOf(HealthTrackers.PPG_ON_DEMAND, HealthTrackers.PPG_CONTINUOUS),
            public = emptySet(),
        )
        assertEquals(HealthTrackers.PPG_ON_DEMAND, PpgOnDemandSession.resolveTracker(both))

        val continuousOnly = HealthCapabilities(
            samsung = setOf(HealthTrackers.PPG_CONTINUOUS),
            public = emptySet(),
        )
        assertEquals(HealthTrackers.PPG_CONTINUOUS, PpgOnDemandSession.resolveTracker(continuousOnly))

        val none = HealthCapabilities(samsung = setOf(HealthTrackers.HEART_RATE_CONTINUOUS), public = emptySet())
        assertNull(PpgOnDemandSession.resolveTracker(none))
    }

    @Test
    fun runRequiresExplicitConsentAndHealthEnabled() = runBlocking {
        val client = HealthPlatformClient(ctx)
        assertFalse(PpgOnDemandSession.hasConsent(ctx))

        val noConsent = runCatching {
            PpgOnDemandSession.run(ctx, client, store)
        }.exceptionOrNull() as? HealthClientException
        assertEquals(HealthFailure.PERMISSION_DENIED, noConsent?.reason)

        PpgOnDemandSession.setConsent(ctx, true)
        val disabledHealth = runCatching {
            PpgOnDemandSession.run(ctx, client, store)
        }.exceptionOrNull() as? HealthClientException
        assertEquals(HealthFailure.PERMISSION_DENIED, disabledHealth?.reason)
    }
}
