package com.gw7.netbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GattReadDeadlineTest {
    private val scheduled = linkedMapOf<Runnable, Long>()
    private val read = GattReadDeadline<Any>(
        postDelayed = { task, delayMs -> scheduled[task] = delayMs },
        remove = { task -> scheduled.remove(task) }
    )

    @Test
    fun missingCallbackExpiresOnceAndDiscardsLateResponse() {
        val gatt = Any()
        var timeouts = 0
        read.awaitCallback(gatt) { timeouts++ }

        val (deadline, delayMs) = scheduled.entries.single()
        assertEquals(2_000L, delayMs)
        assertFalse(read.canStart)
        deadline.run()
        deadline.run()

        assertEquals(1, timeouts)
        assertTrue(scheduled.isEmpty())
        assertFalse(read.canStart)
        assertFalse(read.acceptCallback(gatt))
        assertTrue(read.canStart)

        read.awaitCallback(gatt) { timeouts++ }
        deadline.run()
        assertTrue(read.acceptCallback(gatt))
        assertEquals(1, timeouts)
    }

    @Test
    fun callbackCancelsDeadlineWithoutAffectingNextSample() {
        val gatt = Any()
        var timeouts = 0
        read.awaitCallback(gatt) { timeouts++ }
        val oldDeadline = scheduled.keys.single()

        assertTrue(read.acceptCallback(gatt))
        assertTrue(scheduled.isEmpty())
        read.awaitCallback(gatt) { timeouts++ }

        oldDeadline.run()
        assertFalse(read.canStart)
        assertEquals(1, scheduled.size)
        assertTrue(read.acceptCallback(gatt))
        assertEquals(0, timeouts)
    }

    @Test
    fun stoppingWithReadInFlightIsolatesReplacementGatt() {
        val oldGatt = Any()
        val newGatt = Any()
        var timeouts = 0
        read.awaitCallback(oldGatt) { timeouts++ }
        val oldDeadline = scheduled.keys.single()

        read.clear()
        assertTrue(read.canStart)
        assertTrue(scheduled.isEmpty())
        read.awaitCallback(newGatt) { timeouts++ }

        oldDeadline.run()
        assertFalse(read.acceptCallback(oldGatt))
        assertFalse(read.canStart)
        assertEquals(1, scheduled.size)
        assertTrue(read.acceptCallback(newGatt))
        assertEquals(0, timeouts)
    }

    @Test
    fun rediscoveryOnSameGattDiscardsOutstandingRead() {
        val gatt = Any()
        var timeouts = 0
        read.awaitCallback(gatt) { timeouts++ }
        val oldDeadline = scheduled.keys.single()

        read.abandon()
        assertTrue(scheduled.isEmpty())
        oldDeadline.run()
        assertEquals(0, timeouts)
        assertFalse(read.canStart)
        assertFalse(read.acceptCallback(gatt))
        assertTrue(read.canStart)
    }

    @Test
    fun newGattCanReadEvenIfTimedOutCallbackNeverArrives() {
        val oldGatt = Any()
        val newGatt = Any()
        var timeouts = 0
        read.awaitCallback(oldGatt) { timeouts++ }
        scheduled.keys.single().run()

        read.clear()
        assertTrue(read.canStart)
        read.awaitCallback(newGatt) { timeouts++ }
        assertTrue(read.acceptCallback(newGatt))
        assertEquals(1, timeouts)
    }
}
