package com.gw7.netbridge.battery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatteryCrossingsTest {
    private val d = BatteryLimits()

    @Test
    fun firstSampleIsSilent() {
        for (level in listOf(0, 20, 21, 100)) assertNull(BatteryCrossings().update(level, d))
    }

    @Test
    fun reconnectAfterNullIsSilent() {
        val c = BatteryCrossings()
        c.update(21, d)
        assertEquals(BatteryAlert.LOW, c.update(20, d))
        assertNull(c.update(null, d))
        assertNull(c.update(20, d))
    }

    @Test
    fun lowCrossingIsInclusive() {
        val c = BatteryCrossings()
        c.update(21, d)
        assertEquals(BatteryAlert.LOW, c.update(20, d))
    }

    @Test
    fun highCrossingIsInclusive() {
        val c = BatteryCrossings()
        c.update(99, d)
        assertEquals(BatteryAlert.HIGH, c.update(100, d))
    }

    @Test
    fun jumpsAcrossThresholdsAlert() {
        val c = BatteryCrossings()
        c.update(21, d)
        assertEquals(BatteryAlert.LOW, c.update(0, d))
        val h = BatteryCrossings()
        h.update(99, d)
        assertEquals(BatteryAlert.HIGH, h.update(100, d))
    }

    @Test(expected = IllegalArgumentException::class)
    fun equalLimitsAreRejected() {
        BatteryLimits(40, 40)
    }

    @Test
    fun customLimitsAreUsed() {
        val l = BatteryLimits(10, 30)
        val c = BatteryCrossings()
        c.update(11, l)
        assertEquals(BatteryAlert.LOW, c.update(10, l))
        val h = BatteryCrossings()
        h.update(29, l)
        assertEquals(BatteryAlert.HIGH, h.update(30, l))
    }

    @Test
    fun nearAdjacentLimitsWork() {
        val l = BatteryLimits(1, 2)
        val c = BatteryCrossings()
        c.update(2, l)
        assertNull(c.update(2, l))
        assertEquals(BatteryAlert.LOW, c.update(1, l))
        assertEquals(BatteryAlert.HIGH, c.update(2, l))
    }

    @Test
    fun repeatRequiresRecoveryOfThree() {
        val c = BatteryCrossings()
        c.update(21, d)
        assertEquals(BatteryAlert.LOW, c.update(20, d))
        assertNull(c.update(20, d))
        assertNull(c.update(22, d))
        assertNull(c.update(20, d))
        assertNull(c.update(23, d))
        assertEquals(BatteryAlert.LOW, c.update(20, d))
        assertEquals(BatteryAlert.HIGH, c.update(100, d))
        assertNull(c.update(98, d))
        assertNull(c.update(100, d))
        assertNull(c.update(97, d))
        assertEquals(BatteryAlert.HIGH, c.update(100, d))
    }

    @Test
    fun oppositeThresholdOverridesRecovery() {
        val c = BatteryCrossings()
        c.update(21, d)
        assertEquals(BatteryAlert.LOW, c.update(20, d))
        assertNull(c.update(50, d))
        assertEquals(BatteryAlert.HIGH, c.update(100, d))
    }

    @Test
    fun invalidLevelsAreIgnored() {
        val c = BatteryCrossings()
        c.update(21, d)
        assertNull(c.update(-1, d))
        assertNull(c.update(101, d))
        assertEquals(BatteryAlert.HIGH, c.update(100, d))
    }
}
