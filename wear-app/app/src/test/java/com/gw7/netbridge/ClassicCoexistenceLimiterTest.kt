package com.gw7.netbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClassicCoexistenceLimiterTest {
    @Test
    fun overlappingObexAndHfpKeepTheCeilingUntilBothRelease() {
        val changes = mutableListOf<Boolean>()
        val limiter = ClassicCoexistenceLimiter { changes += it }
        val obex = Any()
        val hfp = Any()

        limiter.acquire(obex)
        limiter.acquire(hfp)
        limiter.acquire(hfp)
        limiter.release(obex)
        limiter.release(obex)
        assertTrue(limiter.isActive)
        assertEquals(listOf(true), changes)

        limiter.release(hfp)
        limiter.release(hfp)
        assertFalse(limiter.isActive)
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun clearingOldHoldersMakesTheirLateReleaseHarmless() {
        val changes = mutableListOf<Boolean>()
        val limiter = ClassicCoexistenceLimiter { changes += it }
        val old = Any()
        val next = Any()
        limiter.acquire(old)
        limiter.clear()
        limiter.acquire(next)
        limiter.release(old)
        assertTrue(limiter.isActive)
        limiter.release(next)
        assertFalse(limiter.isActive)
        assertEquals(listOf(true, false, true, false), changes)
    }
}
