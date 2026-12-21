package com.gw7.netbridge.feature

import android.os.SystemClock
import android.util.Log

/** Main-looper publisher. Each active session owns one receiver and at most one delayed offer. */
internal class WatchBatteryPublisher(
    private val source: WatchBatterySource,
    private val scheduler: FeatureScheduler,
    private val now: () -> Long = SystemClock::elapsedRealtime
) {
    private class Session(
        val owner: Any,
        val id: Long,
        val intervalMs: Long,
        val isCurrent: () -> Boolean,
        val send: (FeatureBattery, (FeatureStatus) -> Unit) -> Unit
    ) {
        var available = true
        var latest: FeatureBattery? = null
        var lastAccepted: FeatureBattery? = null
        var sending = false
        var retryDelayMs = INITIAL_RETRY_MS
        var waitForChange = false
        var nextOfferAt = 0L
        var cancelObservation: (() -> Unit)? = null
        var cancelOffer: (() -> Unit)? = null

        fun clearOffer() {
            cancelOffer?.invoke()
            cancelOffer = null
        }

        fun stop() {
            available = false
            clearOffer()
            cancelObservation?.invoke()
            cancelObservation = null
        }
    }

    private var session: Session? = null

    fun updateConnection(
        owner: Any,
        sessionId: Long,
        connection: FeatureChannel.Connection,
        isCurrent: () -> Boolean,
        send: (FeatureBattery, (FeatureStatus) -> Unit) -> Unit
    ) {
        if (!connection.connected || connection.agreedFeatures and FeatureMask.BATTERY == 0L) {
            disconnect()
            return
        }
        if (session?.let { it.owner === owner && it.id == sessionId } == true) return
        disconnect()
        val current = Session(owner, sessionId, FeatureLink.batteryIntervalMs(connection.agreedFeatures), isCurrent, send)
        session = current
        val cancel = source.observe { value ->
            if (isActive(current) && current.latest != value) {
                current.latest = value
                current.waitForChange = false
                offer(current)
            }
        }
        if (isActive(current)) current.cancelObservation = cancel else cancel()
    }

    fun disconnect() {
        val old = session
        session = null
        old?.stop()
    }

    private fun isActive(current: Session): Boolean =
        session === current && current.available && current.isCurrent()

    private fun offer(current: Session) {
        if (!isActive(current) || current.sending || current.waitForChange) return
        val value = current.latest ?: return
        if (value == current.lastAccepted) {
            current.clearOffer()
            current.retryDelayMs = INITIAL_RETRY_MS
            return
        }
        val delay = current.nextOfferAt - now()
        if (delay > 0) {
            if (current.cancelOffer == null) {
                current.cancelOffer = scheduler.after(delay) {
                    current.cancelOffer = null
                    offer(current)
                }
            }
            return
        }
        current.clearOffer()
        current.sending = true
        current.send(value) { status ->
            if (isActive(current)) complete(current, value, status)
        }
    }

    private fun complete(current: Session, offered: FeatureBattery, status: FeatureStatus) {
        current.sending = false
        when (status) {
            FeatureStatus.OK -> {
                current.lastAccepted = offered
                current.retryDelayMs = INITIAL_RETRY_MS
                current.nextOfferAt = now() + current.intervalMs
            }
            FeatureStatus.BUSY -> {
                current.nextOfferAt = now() + current.retryDelayMs
                current.retryDelayMs = (current.retryDelayMs * 2).coerceAtMost(MAX_RETRY_MS)
            }
            FeatureStatus.UNAVAILABLE -> current.stop()
            else -> {
                Log.w("WatchBattery", "Battery snapshot submission failed: ${status.name}")
                current.retryDelayMs = INITIAL_RETRY_MS
                current.waitForChange = true
            }
        }
        offer(current)
    }

    private companion object {
        const val INITIAL_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 30_000L
    }
}
