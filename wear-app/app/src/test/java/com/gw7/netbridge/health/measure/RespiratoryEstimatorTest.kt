package com.gw7.netbridge.health.measure

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class RespiratoryEstimatorTest {
    @Test fun modulationAndCoverage() {
        var time = 0.0
        val intervals = List(100) {
            val interval = (1000 + 100*sin(2*PI*.25*time)).roundToInt()
            time += interval/1000.0
            interval
        }
        assertEquals(15.0,RespiratoryEstimator.estimate(intervals)!!,1.0)
        assertNull(RespiratoryEstimator.estimate(intervals.take(20)))
        assertNull(RespiratoryEstimator.estimate(List(90) { 1000 }))
        val random = kotlin.random.Random(123)
        assertNull(RespiratoryEstimator.estimate(List(200) { random.nextInt(800,1201) }))
    }
}
