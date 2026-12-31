package com.gw7.netbridge.health.sensors

import org.junit.Assert.*
import org.junit.Test

class WorkoutPublicSensorTest {
    @Test fun offBodyDecodesOnlyDocumentedValues() {
        assertEquals(false, OffBodySensor.decode(0f))
        assertEquals(true, OffBodySensor.decode(1f))
        for (v in listOf(null, 2f, -1f, Float.NaN)) assertNull(OffBodySensor.decode(v))
    }

    @Test fun stableOffBodyWarningAndRecovery() {
        val warning = WristContactWarning()
        warning.accept(false, 1_000L)
        assertFalse(warning.active(3_999L))
        warning.accept(true, 3_999L)
        assertFalse(warning.active(4_000L))
        warning.accept(false, 5_000L)
        assertTrue(warning.active(8_000L))
        warning.accept(true, 4_999L) // reordered, cannot clear
        assertTrue(warning.active(8_001L))
        warning.accept(null, 8_002L)
        assertFalse(warning.active(20_000L))
    }

    @Test fun detectorCadenceRequiresFreshEvidenceAndResetsAtPause() {
        val cadence = RollingStepCadence()
        cadence.reset(1_000L)
        cadence.accept(false, 900L, 1) // predates start
        cadence.accept(false, 1_000L, 1)
        cadence.accept(false, 1_500L, 1)
        assertNull(cadence.stepsPerMinute(1_500L))
        cadence.accept(false, 2_000L, 1)
        cadence.accept(false, 2_000L, 1) // duplicate
        assertEquals(120, cadence.stepsPerMinute(2_000L))
        assertNull(cadence.stepsPerMinute(5_001L))
        cadence.reset(9_000L)
        cadence.accept(false, 8_999L, 1)
        cadence.accept(false, 9_000L, 1)
        cadence.accept(false, 9_500L, 1)
        assertNull(cadence.stepsPerMinute(9_500L))
        cadence.accept(false, 10_000L, 1)
        assertEquals(120, cadence.stepsPerMinute(10_000L))
    }

    @Test fun hardwareCounterUsesOnlyDifferencesAndRejectsReset() {
        val cadence = RollingStepCadence()
        cadence.reset(100L)
        cadence.accept(true, 100L, 5_000)
        assertNull(cadence.stepsPerMinute(100L))
        cadence.accept(true, 1_100L, 5_002)
        assertEquals(120, cadence.stepsPerMinute(1_100L))
        cadence.accept(true, 3_000L, 5_002) // repeated unchanged total
        assertNull(cadence.stepsPerMinute(4_101L))
        cadence.accept(true, 5_000L, 7)
        assertNull(cadence.stepsPerMinute(5_000L))
        cadence.accept(true, 6_000L, 9)
        assertEquals(120, cadence.stepsPerMinute(6_000L))
        cadence.accept(false, 7_000L, 1)
        assertNull(cadence.stepsPerMinute(7_000L))
        cadence.accept(false, 7_001L, 1)
        cadence.accept(false, 7_002L, 1)
        assertNull(cadence.stepsPerMinute(7_002L))
    }
}
