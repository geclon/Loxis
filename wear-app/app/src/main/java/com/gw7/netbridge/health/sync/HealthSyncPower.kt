package com.gw7.netbridge.health.sync

/** A passive refresh belongs to the authenticated external request, never to a queue refill. */
internal class HealthFlushGate(private val cooldownMs: Long = 15_000L) {
    private var lastStart: Long? = null
    private var inFlight: Any? = null
    // In-memory aggregate only; useful to prove that internal page refills never request sensors.
    var requests = 0L
        private set

    fun begin(now: Long): Any? {
        requests++
        if (inFlight != null || lastStart?.let { now - it in 0L until cooldownMs } == true) return null
        lastStart = now
        return Any().also { inFlight = it }
    }

    fun finish(ticket: Any) {
        if (inFlight === ticket) inFlight = null
    }
}

/** Only an actual automatic notification is deferred; local records remain durable and readable.
 * All calls are serialized by the current HealthWatchSync generation. No periodic timer is needed
 * without pending work. A stalled client cannot suppress subsequent notifications indefinitely. */
internal class HealthAnnouncementGate(private val pullIdleMs: Long = 30_000L) {
    var pending = false
        private set
    private var lastProgress: Long? = null
    private var retryAt = 0L
    private var failures = 0

    fun changed() { pending = true }
    fun progress(now: Long) { lastProgress = now }
    fun endPull() { lastProgress = null }
    fun clearPending() { pending = false; queried() }
    fun reset() { clearPending(); endPull() }
    fun queried() { retryAt = 0L; failures = 0 }
    fun queryFailed(now: Long) {
        pending = true
        // A failed SQL query is not an empty queue. Keep the dirty bit, but do not
        // start sensor flushes or extra wake alarms; this timer runs only while awake.
        failures = (failures + 1).coerceAtMost(6)
        retryAt = now + minOf(30_000L, 1_000L shl (failures - 1))
    }

    fun active(now: Long): Boolean = lastProgress?.let { now - it in 0L until pullIdleMs } == true

    // Null means no work; positive means wait for quiet or backoff; zero means query the queue.
    fun waitMs(now: Long): Long? {
        if (!pending) return null
        val pullWait = if (active(now)) pullIdleMs - (now - lastProgress!!) else 0L
        val retryWait = (retryAt - now).coerceIn(0L, 30_000L)
        return maxOf(pullWait, retryWait)
    }

    fun takeReady(now: Long): Boolean {
        if (waitMs(now) != 0L) return false
        pending = false
        return true
    }
}

/** Only actual new contiguous bytes count as transfer progress, not repeated Read Blob,
 * already delivered frames, cursor resets or a reconnecting client's repeated request.
 * A bounded journal is cleared after a genuinely committed ACK/skip or generation change;
 * if the cap is exhausted, still serve valid frames but never claim new power progress. */
internal class HealthEnvelopeProgress(private val cap: Int = 64) {
    private val sentThrough = mutableMapOf<String, Int>()
    fun delivered(key: String, start: Int, end: Int): Boolean {
        if (start < 0 || end <= start) return false
        val prior = sentThrough[key] ?: 0
        if (start > prior || end <= prior || (key !in sentThrough && sentThrough.size >= cap)) return false
        sentThrough[key] = end
        return true
    }
    fun clear() = sentThrough.clear()
}

internal enum class HealthControlOutcome(val accepted: Boolean, val progress: Boolean) {
    REJECTED(false, false), REPLAY(true, false), PROGRESS(true, true)
}

internal data class HealthLeaseOwner(val epoch: Long, val peer: String)

/** Pure policy for the health-only wake lease; callers admit/validate ATT operations first.
 * Active, successful transfer progress can extend the lease indefinitely, but there is no
 * additional wake alarm and no retention after quiet, EOF, peer change or invalidation. */
internal class HealthTransferLease {
    companion object {
        const val IDLE_MS = 2_000L
        const val WATCHDOG_MS = 15_000L
        private const val REFRESH_MS = 10_000L
    }

    data class Progress(val ticket: Long, val replace: Boolean, val acquire: Boolean, val signal: Boolean)

    var owner: HealthLeaseOwner? = null
        private set
    private var serial = 0L
    private var lastProgress = 0L
    private var lastAcquire: Long? = null
    private var lastSignal: Long? = null

    fun progress(key: HealthLeaseOwner, now: Long, held: Boolean): Progress {
        val replace = owner != null && owner != key
        if (owner != key) {
            release()
            owner = key
        }
        lastProgress = now
        val acquire = replace || !held || lastAcquire?.let { now - it !in 0L until REFRESH_MS } != false
        val signal = lastSignal?.let { now - it !in 0L until IDLE_MS } != false
        if (acquire) lastAcquire = now
        if (signal) lastSignal = now
        return Progress(++serial, replace, acquire, signal)
    }

    /** Only the current idle ticket can release its own lease; return null for a stale callback. */
    fun untilIdle(ticket: Long, now: Long): Long? =
        if (owner == null || ticket != serial) null else (IDLE_MS - (now - lastProgress)).coerceIn(0L, IDLE_MS)

    fun release() {
        owner = null
        lastAcquire = null
        lastSignal = null
    }
}
