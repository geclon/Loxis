package com.gw7.netbridge.health.background

import android.os.SystemClock
import com.gw7.netbridge.BuildConfig

/** Debug-only process-local requested owner-lease durations; not hardware
 * sensor duty or attributed mAh. Tail is a subset of active, not added to it.
 * No wall timestamps, personal health data, log, wire or database fields. */
internal object NightPhaseAudit {
    internal class Lease(val at: Long)
    private var pre: Lease? = null
    private var active: Lease? = null
    private var tailAt: Long? = null
    private var preOwners = 0L
    private var activeOwners = 0L
    private var preMs = 0L
    private var activeMs = 0L
    private var tailMs = 0L

    @Synchronized fun beginPre(): Lease? {
        if (!BuildConfig.DEBUG) return null
        if (pre != null) return null
        preOwners++
        return Lease(SystemClock.elapsedRealtime()).also { pre = it }
    }
    @Synchronized fun endPre(lease: Lease?) {
        if (lease == null || pre !== lease) return
        preMs += (SystemClock.elapsedRealtime() - lease.at).coerceAtLeast(0)
        pre = null
    }
    @Synchronized fun beginActive(): Lease? {
        if (!BuildConfig.DEBUG) return null
        if (active != null) return null
        activeOwners++
        return Lease(SystemClock.elapsedRealtime()).also { active = it }
    }
    @Synchronized fun endActive(lease: Lease?) {
        if (lease == null || active !== lease) return
        setTail(false)
        activeMs += (SystemClock.elapsedRealtime() - lease.at).coerceAtLeast(0)
        active = null
    }
    @Synchronized fun setTail(awake: Boolean) {
        if (active == null) return
        val now = SystemClock.elapsedRealtime()
        if (awake) {
            if (tailAt == null) tailAt = now
        } else {
            tailAt?.let { tailMs += (now - it).coerceAtLeast(0) }
            tailAt = null
        }
    }
    @Synchronized fun snapshot(): Map<String, Long>? {
        if (!BuildConfig.DEBUG) return null
        val now = SystemClock.elapsedRealtime()
        fun current(at: Long?) = at?.let { (now - it).coerceAtLeast(0) } ?: 0L
        return mapOf("preOwners" to preOwners, "activeOwners" to activeOwners,
            "preLeaseMs" to preMs + current(pre?.at),
            "activeLeaseMs" to activeMs + current(active?.at),
            "tailMs" to tailMs + current(tailAt))
    }
    @Synchronized fun clear() {
        pre = null; active = null; tailAt = null
        preOwners = 0; activeOwners = 0; preMs = 0; activeMs = 0; tailMs = 0
    }
}
