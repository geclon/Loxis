package com.gw7.netbridge.health.measure

import com.gw7.netbridge.R
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.ipc.SensorValue
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EcgLocalizedFailureTest {
    private val context = RuntimeEnvironment.getApplication()
    private fun message(reason: Int) =
        context.getString(reason) + " " + context.getString(R.string.health_feature_ecg_nothing_saved)

    private fun SensorSample.slot(index: Int, value: SensorValue) =
        copy(values = values.toMutableList().also { it[index] = value })

    private fun locked(): EcgContactCollector = EcgContactCollector(context = context).also { c ->
        repeat(1250) { c.add(ecgPoint(it)) }
        assertTrue(c.locked)
    }

    @Test fun acquisitionTextMatchesActualWaitingStateAndIsReused() {
        val c = EcgContactCollector(context = context)
        assertEquals(message(R.string.wear_measure_ecg_acquire_contact), c.acquisitionTimeoutMessage)
        assertSame(c.acquisitionTimeoutMessage, c.acquisitionTimeoutMessage)
        c.add(ecgPoint(0).slot(0, SensorValue(floatValue = -9999f)))
        assertEquals(message(R.string.wear_measure_ecg_acquire_voltage), c.acquisitionTimeoutMessage)
        assertSame(c.acquisitionTimeoutMessage, c.acquisitionTimeoutMessage)
        c.add(ecgPoint(10))
        assertEquals(message(R.string.wear_measure_ecg_acquire_signal), c.acquisitionTimeoutMessage)
        assertSame(c.acquisitionTimeoutMessage, c.acquisitionTimeoutMessage)
    }

    @Test fun leadOffAbruptSignalAndTimingRemainDistinctTerminalFailures() {
        val contact = locked()
        contact.add(ecgPoint(1250).slot(2, SensorValue(intValue = 5)))
        assertEquals(EcgDiagCause.LEAD_OFF, contact.lastDiagCause)
        assertEquals(message(R.string.wear_measure_ecg_contact_lost), contact.issue)
        assertNull(contact.finishAvailable())

        val abrupt = locked()
        abrupt.add(ecgPoint(1250).slot(0, SensorValue(floatValue = -2.8f)))
        abrupt.add(ecgPoint(1251).slot(0, SensorValue(floatValue = 2.8f)))
        assertEquals(EcgDiagCause.SIGNAL_INTERRUPTED, abrupt.lastDiagCause)
        assertEquals(message(R.string.wear_measure_ecg_signal_interrupted), abrupt.issue)
        assertNull(abrupt.finishAvailable())

        val timing = locked()
        val point = ecgPoint(1250)
        timing.add(point.copy(timestampMs = point.timestampMs + 5_000L))
        assertEquals(EcgDiagCause.TIMING, timing.lastDiagCause)
        assertEquals(message(R.string.wear_measure_ecg_timing_interrupted), timing.issue)
        assertNull(timing.finishAvailable())
    }
}
