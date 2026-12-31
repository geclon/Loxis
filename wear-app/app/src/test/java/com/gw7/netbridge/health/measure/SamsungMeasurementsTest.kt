package com.gw7.netbridge.health.measure

import com.gw7.netbridge.health.ipc.*
import org.junit.Assert.*
import org.junit.Test

class SamsungMeasurementsTest {
    private fun body(ohm: Float, angle: Float, fat: Float = 44.9f) = SensorSample(
        HealthTrackers.BIA_ON_DEMAND, 1000,
        listOf(SensorValue(intValue = 0)) + listOf(fat, 15f, 40f, 35f, 22f, 1500f, 76f, 50f,
            100f, ohm, angle).map { SensorValue(floatValue = it) }
    )

    @Test fun singleFrequencyDoesNotEnableMultiFrequencyOrUsePublicSensorNames() {
        assertFalse(HealthCapabilities(setOf(HealthTrackers.BIA_ON_DEMAND), emptySet()).hasMultiFrequencyBia)
        assertFalse(HealthCapabilities(emptySet(), setOf(HealthTrackers.MF_BIA_ON_DEMAND)).hasMultiFrequencyBia)
        assertTrue(HealthCapabilities(setOf(HealthTrackers.MF_BIA_ON_DEMAND), emptySet()).hasMultiFrequencyBia)
    }

    @Test fun runNeedsBothMeasuredDistanceAndDurationAndDoesNotReplayIntervals() {
        val run = SweatRunMetrics()
        assertFalse(run.status(600_000, null).canFinish)
        assertTrue(run.status(600_000, null).text.contains("waiting for distance"))
        run.interval(1, 10, 1500.0)
        run.interval(1, 10, 1500.0)
        run.interval(5, 15, 600.0)
        run.interval(10, 12, Double.NaN)
        assertFalse(run.status(600_000, 125).canFinish)
        run.interval(10, 20, 500.0)
        assertFalse(run.status(299_999, 125).canFinish)
        val ready = run.status(300_000, 125)
        assertTrue(ready.canFinish)
        assertTrue(ready.text.contains("125 steps/min"))
        val total = SweatRunMetrics()
        total.total(1000.0); total.total(1000.0); total.total(Double.POSITIVE_INFINITY)
        assertFalse(total.status(300_000, null).canFinish)
        total.total(2000.0)
        assertTrue(total.status(300_000, null).canFinish)
    }

    @Test fun onlySuccessfulReportableSweatEstimateCanBeSaved() {
        fun sample(ml: Float, status: Int?) = SensorSample(HealthTrackers.SWEAT_LOSS, 1000,
            listOf(SensorValue(floatValue = ml), SensorValue(intValue = status)))
        for (bad in listOf(sample(500f, 4), sample(500f, null), sample(99f, 0), sample(Float.NaN, 0))) {
            assertNull(SamsungMeasurements.terminal(bad))
        }
        assertTrue(SamsungMeasurements.sweatIssue(sample(0f, 8))!!.contains("heart rate"))
        assertTrue(SamsungMeasurements.sweatIssue(sample(0f, 16))!!.contains("cadence"))
        assertNull(SamsungMeasurements.sweatIssue(sample(105f, 0)))
        assertEquals(mapOf("sweatLossMl" to 105.0), SamsungMeasurements.terminal(sample(105f, 0)))
    }

    @Test fun rejectsOpenCircuitAndRequiresEachPlausibilityCheck() {
        val open = body(68992.9f, 44.1f)
        assertNull(SamsungMeasurements.terminal(open))
        assertTrue(SamsungMeasurements.bodyHint(open).contains("contact"))
        for (s in listOf(body(68992.9f, 6.5f), body(550f, 44.1f), body(99f, 0f),
            body(550f, -6f), body(550f, 6.5f, 1f), body(550f, 6.5f, 76f))) {
            assertNull(SamsungMeasurements.terminal(s))
        }
        assertEquals(550.0, SamsungMeasurements.terminal(body(550f, 6.5f))!!.getValue("impedanceOhm"), 0.0)
    }

    @Test fun spo2RejectsFloorClampAndLowAccuracyWhileKeepingValidReadings() {
        fun spo2(status: Int, pct: Int, bpm: Int, acc: Int?) = SensorSample(
            HealthTrackers.SPO2_ON_DEMAND, 1_000,
            buildList {
                add(SensorValue(intValue = status))
                add(SensorValue(intValue = pct))
                add(SensorValue(intValue = bpm))
                if (acc != null) add(SensorValue(intValue = acc))
            },
            SensorSource.SAMSUNG,
        )
        // Watch7 failure screenshots: 70% acc=0 (floor clamp), 84% acc=0, 87% acc=0 -> rejected.
        assertNull(SamsungMeasurements.terminal(spo2(2, 70, 67, 0)))
        assertNull(SamsungMeasurements.terminal(spo2(2, 70, 67, 1)))
        assertNull(SamsungMeasurements.terminal(spo2(2, 84, 72, 0)))
        assertNull(SamsungMeasurements.terminal(spo2(2, 87, 72, 0)))
        assertNull(SamsungMeasurements.terminal(spo2(2, 83, 72, null)))
        assertNull(SamsungMeasurements.terminal(spo2(2, 83, 0, 1)))
        // Valid high-accuracy reading and normal reading without HR/acc=0 at >=88% are kept.
        assertEquals(96.0, SamsungMeasurements.terminal(spo2(2, 96, 68, 1))!!.getValue("percent"), 0.0)
        assertEquals(95.0, SamsungMeasurements.terminal(spo2(2, 95, 0, 0))!!.getValue("percent"), 0.0)
        assertEquals(83.0, SamsungMeasurements.terminal(spo2(2, 83, 72, 1))!!.getValue("percent"), 0.0)
    }
}
