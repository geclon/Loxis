package com.gw7.netbridge.health.ipc

import android.hardware.SensorManager
import org.junit.Assert.*
import org.junit.Test

class PublicSensorDecoderTest {
    private val hr = HealthTrackers.HEART_RATE_CONTINUOUS
    private val beat = HealthTrackers.HEART_BEAT_CONTINUOUS
    private val accel = HealthTrackers.ACCELEROMETER_CONTINUOUS
    private val high = SensorManager.SENSOR_STATUS_ACCURACY_HIGH

    @Test fun permissionsFollowBothRuntimeAndTargetAndNeverRequestVendorAccess() {
        val legacy = setOf("android.permission.BODY_SENSORS")
        val granular = setOf("android.permission.health.READ_HEART_RATE")
        assertEquals(legacy, HealthPermissions.requiredFor(hr, 35, 36))
        assertEquals(legacy, HealthPermissions.requiredFor(hr, 36, 30))
        assertEquals(granular, HealthPermissions.requiredFor(hr, 36, 36))
        assertEquals(granular, HealthPermissions.requiredFor(beat, 37, 37))
        assertTrue(HealthPermissions.requiredFor(accel, 36, 36, SensorSource.WEAR).isEmpty())
        assertEquals(setOf("android.permission.ACTIVITY_RECOGNITION"), HealthPermissions.requiredFor(accel, 36, 36))
        assertEquals(setOf(HealthPermissions.ADDITIONAL), HealthPermissions.requiredFor(HealthTrackers.ECG_ON_DEMAND, 36, 36))
    }

    @Test fun heartRateIsMeasuredAndNeverFabricatesBeatIntervals() {
        val decoder = SampleDecoder(hr, 1_000_000L, 12345L)
        val result = decoder.decode(4_000_000L, 5_000_000L, high, floatArrayOf(64.6f))!!
        assertEquals(12348L, result.timestampMs)
        assertEquals(hr, result.trackerType)
        assertEquals(listOf(65, null, 1, 0), result.values.map { it.intValue })
    }

    @Test fun invalidHeartValuesNoContactAndUnreliableDataAreIgnored() {
        val decoder = SampleDecoder(hr, 0, 1L)
        listOf(Float.NaN, Float.POSITIVE_INFINITY, -2f, 0f, 10000f).forEachIndexed { i, v ->
            assertNull(decoder.decode(i.toLong(), 100, high, floatArrayOf(v)))
        }
        for (accuracy in -1..0) assertNull(decoder.decode(12L + accuracy, 100, accuracy, floatArrayOf(60f)))
        assertNull(decoder.decode(30, 100, high, floatArrayOf()))
    }

    @Test fun publicSpotReportsContactLossWithoutInventingBpmAndIgnoresCachedOrReorderedEvents() {
        val d = SampleDecoder(hr, 1_000_000, 100, reportHeartLoss=true)
        fun at(ms: Long, accuracy: Int, bpm: Float) = d.decode(ms*1_000_000, 20_000_000, accuracy, floatArrayOf(bpm))
        assertNull(at(0, high, 80f))
        assertEquals(80, at(5, high, 80f)!!.values.first().intValue)
        for ((ms, status, bpm) in listOf(Triple(6L, -1, 80f), Triple(7L, 0, 80f), Triple(8L, high, Float.NaN),
            Triple(9L, high, 280f))) {
            val loss = at(ms, status, bpm)!!
            assertNull(loss.values.first().intValue)
            assertNotEquals(1, loss.values[2].intValue)
        }
        assertNull(at(7, high, 85f))
        assertNull(at(9, high, 72f)) // equal tick cannot revive contact
        assertNull(at(9, -1, 85f)!!.values.first().intValue)
        assertEquals(71, at(10, high, 71f)!!.values.first().intValue)
    }

    @Test fun accelerometerPreservesSIUnitsAndDiscardsMalformedSamples() {
        val decoder = SampleDecoder(accel, 0, 0)
        assertNull(decoder.decode(0, 3, high, floatArrayOf(0f, 1f)))
        assertNull(decoder.decode(1, 3, high, floatArrayOf(0f, Float.NaN, 1f)))
        assertEquals(listOf(1.5f, -3f, 9.8f), decoder.decode(2, 3, high, floatArrayOf(1.5f, -3f, 9.8f))!!.values.map { it.floatValue })
    }

    @Test fun filteredBeatPeaksResetContinuityAndOnlyYieldMeasuredIntervals() {
        val decoder = SampleDecoder(beat, 0L, 100L)
        fun at(ms: Int, confidence: Float = 1f, status: Int = 0): SensorSample? {
            val t = ms.toLong() * 1_000_000
            return decoder.decode(t, t, status, floatArrayOf(confidence))
        }
        assertNull(at(0))
        assertEquals(listOf(null, null, 1, 1, 816, 0), at(816)!!.values.map { it.intValue })
        assertNull(at(1600, .1f))
        assertNull(at(2450)) // do not bridge the rejected peak
        assertNull(at(3250, 1f, SensorManager.SENSOR_STATUS_NO_CONTACT))
        assertNull(at(4000))
        assertNull(at(6500)) // gap too wide
        assertEquals(810, at(7310)!!.values[4].intValue)
        decoder.onAccuracyChanged(SensorManager.SENSOR_STATUS_NO_CONTACT)
        assertNull(at(8100))
    }

    @Test fun excludesCachedFutureAndReorderedEvents() {
        val decoder = SampleDecoder(accel, 100, 10)
        fun at(t: Long) = decoder.decode(t, 150, high, floatArrayOf(1f, 2f, 3f))
        assertNull(at(99))
        assertNull(at(200))
        assertNotNull(at(120))
        assertNull(at(120))
        assertNull(at(110))
        assertNotNull(at(130))
    }
}