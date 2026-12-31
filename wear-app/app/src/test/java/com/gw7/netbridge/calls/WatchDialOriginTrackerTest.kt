package com.gw7.netbridge.calls

import android.view.accessibility.AccessibilityEvent
import com.gw7.netbridge.media.BezelAndOutputBridgeService
import com.gw7.netbridge.parseHfpCallToString
import org.junit.Assert.*
import org.junit.Test

class WatchDialOriginTrackerTest {
    private val tracker = WatchDialOriginTracker()

    private fun change(id: Int = 1, state: Int = 2, number: String? = null, elapsed: Long = 10,
                       interactive: Boolean = true, outgoing: Boolean? = null, active: Boolean = true) =
        tracker.onHfpCallChanged(id, state, outgoing, number, active, interactive, elapsed, 50_000 + elapsed)

    @Test fun watchCallKeepsOriginAndEmitsDelayedNumberOnce() {
        tracker.onWatchDialClicked(0)
        assertEquals(WatchDialOriginEvent(null, 50_010), change())
        assertNull(change(state = 0, interactive = false))
        assertEquals(WatchDialOriginEvent("123", 50_010), change(state = 0, number = "123", elapsed = 30_000))
        assertNull(change(state = 0, number = "123"))
        change(active = false)
        assertNull(change())
    }

    @Test fun onlyDialInitiationClicksArmTheWatch() {
        val click = AccessibilityEvent.TYPE_VIEW_CLICKED
        assertTrue(BezelAndOutputBridgeService.isWatchDialClick(click, "com.samsung.android.dialer"))
        assertTrue(BezelAndOutputBridgeService.isWatchDialClick(click, "com.samsung.android.app.contacts"))
        assertTrue(BezelAndOutputBridgeService.isWatchDialClick(click, "com.android.server.telecom"))
        assertFalse(BezelAndOutputBridgeService.isWatchDialClick(click, "com.samsung.android.incallui"))
        assertFalse(BezelAndOutputBridgeService.isWatchDialClick(
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, "com.samsung.android.dialer"
        ))
    }

    @Test fun lateClickCannotReclassifyActivePhoneCall() {
        assertNull(change())
        tracker.onWatchDialClicked(11, "123")
        assertNull(change(state = 3, elapsed = 12))
        assertNull(change(state = 0, outgoing = true, elapsed = 13))
    }

    @Test fun onlyFirstInteractiveOutgoingCallWithinWindowConsumesClick() {
        tracker.onWatchDialClicked(0, "123")
        assertNull(change(state = 4))
        assertNull(change(id = 2, interactive = false))
        assertEquals(WatchDialOriginEvent("123", 62_000), change(id = 3, state = 3, elapsed = 12_000))
        assertNull(change(id = 4, elapsed = 12_000))
        tracker.onWatchDialClicked(20_000)
        assertNull(change(id = 5, elapsed = 32_001))
    }

    @Test fun parsedCallFieldsSupportSymbolicAndNumericStates() {
        val parsed = checkNotNull(parseHfpCallToString(
            "BluetoothHeadsetClientCall{mId: -1, mState: ALERTING, mNumber: +380 97-123, mOutgoing: true}"
        ))
        assertEquals(-1, parsed.id)
        assertEquals(3, parsed.state)
        assertEquals(true, parsed.isOutgoing)
        assertEquals("+380 97-123", parsed.number)
        assertTrue(parsed.active)
        val ended = checkNotNull(parseHfpCallToString("{mId: 2, mState: 8, mNumber: , mOutgoing: false}"))
        assertEquals(false, ended.isOutgoing)
        assertNull(ended.number)
        assertFalse(ended.active)
    }
}
