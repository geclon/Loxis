package com.gw7.netbridge.media

import android.view.accessibility.AccessibilityEvent

internal class OutgoingCallTriggerThrottle(
    private val viewClickThrottleMs: Long = 500L,
    private val windowChangeThrottleMs: Long = 1_000L
) {
    private var lastPkg: String? = null
    private var lastEventType = 0
    private var lastTriggerAt = 0L

    fun shouldTrigger(pkg: String, eventType: Int, nowMs: Long): Boolean {
        val throttleMs = when (eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> viewClickThrottleMs
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> windowChangeThrottleMs
            else -> return true
        }
        if (pkg == lastPkg && eventType == lastEventType && nowMs - lastTriggerAt < throttleMs) {
            return false
        }
        lastPkg = pkg
        lastEventType = eventType
        lastTriggerAt = nowMs
        return true
    }
}
