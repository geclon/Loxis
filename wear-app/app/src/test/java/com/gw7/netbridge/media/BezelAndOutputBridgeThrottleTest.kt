package com.gw7.netbridge.media

import android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED
import android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BezelAndOutputBridgeThrottleTest {
    private val throttle = OutgoingCallTriggerThrottle()

    @Test
    fun packageTransitionsTriggerImmediately() {
        assertTrue(throttle.shouldTrigger(CONTACTS, TYPE_WINDOW_STATE_CHANGED, 0L))
        assertTrue(throttle.shouldTrigger(DIALER, TYPE_WINDOW_STATE_CHANGED, 1L))
        assertTrue(throttle.shouldTrigger(IN_CALL, TYPE_WINDOW_STATE_CHANGED, 2L))
        assertTrue(throttle.shouldTrigger(CONTACTS, TYPE_WINDOW_STATE_CHANGED, 3L))
    }

    @Test
    fun eventTypeTransitionsTriggerImmediatelyInTheSamePackage() {
        assertTrue(throttle.shouldTrigger(DIALER, TYPE_WINDOW_STATE_CHANGED, 0L))
        assertTrue(throttle.shouldTrigger(DIALER, TYPE_VIEW_CLICKED, 1L))
        assertTrue(throttle.shouldTrigger(DIALER, TYPE_WINDOW_STATE_CHANGED, 2L))
        assertFalse(throttle.shouldTrigger(DIALER, TYPE_WINDOW_STATE_CHANGED, 3L))
    }

    @Test
    fun repeatedEventsUseTheCooldownForTheirEventType() {
        assertTrue(throttle.shouldTrigger(DIALER, TYPE_VIEW_CLICKED, 0L))
        assertFalse(throttle.shouldTrigger(DIALER, TYPE_VIEW_CLICKED, 499L))
        assertTrue(throttle.shouldTrigger(DIALER, TYPE_VIEW_CLICKED, 500L))
        assertFalse(throttle.shouldTrigger(DIALER, TYPE_VIEW_CLICKED, 501L))

        assertTrue(throttle.shouldTrigger(DIALER, TYPE_WINDOW_STATE_CHANGED, 502L))
        assertFalse(throttle.shouldTrigger(DIALER, TYPE_WINDOW_STATE_CHANGED, 1_501L))
        assertTrue(throttle.shouldTrigger(DIALER, TYPE_WINDOW_STATE_CHANGED, 1_502L))
    }

    private companion object {
        const val CONTACTS = "com.samsung.android.app.contacts"
        const val DIALER = "com.samsung.android.dialer"
        const val IN_CALL = "com.samsung.android.incallui"
    }
}
