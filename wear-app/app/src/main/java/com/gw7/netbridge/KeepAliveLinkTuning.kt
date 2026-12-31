package com.gw7.netbridge

import android.bluetooth.le.ScanSettings

/**
 * Pure, JVM-testable helpers for KeepAlive scan, service discovery, and PBAP timing.
 */
internal object KeepAliveLinkTuning {
    fun isIphoneFallback(target: CompanionTarget, candidate: CompanionTargetResolver.Candidate): Boolean =
        !candidate.audio && (target.source == CompanionMacSource.COMPANION_ADDRESS || candidate.phoneScore >= 2)

    fun shouldRefreshGattCache(
        hasKeepAliveChar: Boolean,
        hasIntervalChar: Boolean,
        serviceCount: Int = 1,
        attempt: Int = 1,
        alreadyRefreshed: Boolean = false,
        maxRetries: Int = BleCentralKeepAliveService.MAX_DISCOVER_RETRIES
    ): Boolean {
        if (hasKeepAliveChar && hasIntervalChar) return false
        if (alreadyRefreshed || attempt >= maxRetries) return false
        return serviceCount > 0 || attempt >= 1
    }

    fun discoverRetryDelayMs(attempt: Int): Long =
        when (attempt) {
            1 -> 800L
            2 -> 1_500L
            3 -> 2_500L
            else -> 4_000L
        }

    fun remainingPostRefreshDelayMs(allowedAtMs: Long, nowMs: Long): Long =
        if (allowedAtMs > nowMs) allowedAtMs - nowMs else 0L

    fun computeInitialScanMode(isScreenInteractive: Boolean, forceHighPriority: Boolean): Int =
        if (forceHighPriority || isScreenInteractive) {
            ScanSettings.SCAN_MODE_LOW_LATENCY
        } else {
            ScanSettings.SCAN_MODE_LOW_POWER
        }

    fun computeInitialScanTimeoutMs(isScreenInteractive: Boolean, forceHighPriority: Boolean): Long =
        if (forceHighPriority || isScreenInteractive) {
            BleCentralKeepAliveService.SCAN_TIMEOUT_MS
        } else {
            BleCentralKeepAliveService.SCREEN_OFF_SCAN_TIMEOUT_MS
        }

    fun shouldPreferGattServerFallbackBeforeScan(isScreenInteractive: Boolean, forceHighPriority: Boolean): Boolean =
        !isScreenInteractive && !forceHighPriority

    fun computePbapDeferMs(
        nowMs: Long,
        linkConnectedAtMs: Long,
        minDeferMs: Long = BleCentralKeepAliveService.PBAP_POST_CONNECT_DEFER_MS
    ): Long {
        if (linkConnectedAtMs <= 0L) return 0L
        val elapsedMs = nowMs - linkConnectedAtMs
        return if (elapsedMs >= minDeferMs) 0L else minDeferMs - elapsedMs
    }
}
