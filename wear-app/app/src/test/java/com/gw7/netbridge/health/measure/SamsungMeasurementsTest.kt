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
}
