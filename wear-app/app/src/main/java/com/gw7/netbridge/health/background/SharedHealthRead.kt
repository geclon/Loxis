package com.gw7.netbridge.health.background

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A bounded operation with a shared result; timestamp is the measurement time, not receipt time.
 * The injected scope owns only in-flight work. A departing waiter cannot cancel other waiters;
 * cancelling the last waiter cancels the operation and preserves its cleanup barrier. */
internal class SharedHealthRead<K : Any, V : Any>(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val ttlMs: Long,
    private val failureBackoffMs: Long = 0L,
) {
    data class Reading<V>(val value: V, val observedElapsedMs: Long)
    private class Flight<K, V>(val key: K) {
        lateinit var job: Deferred<Reading<V>?>
        var waiters = 0
        val admissions = mutableMapOf<Any, () -> Boolean>()
        var retiring = false
    }
    private val lock = Any()
    private var active: Flight<K, V>? = null
    private var cached: Pair<K, Reading<V>>? = null
    private var failed: Pair<K, Long>? = null

    private fun fresh(value: Reading<V>, now: Long) = now - value.observedElapsedMs in 0L until ttlMs

    suspend fun read(key: K, allowed: () -> Boolean = { true },
        perform: suspend (() -> Boolean) -> Reading<V>?): V? {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!allowed()) return null
            val ticket = Any()
            val flight = synchronized(lock) {
                val now = clock()
                cached?.takeIf { it.first == key && fresh(it.second, now) }?.let { return it.second.value }
                failed?.takeIf { it.first == key && now - it.second in 0L until failureBackoffMs }?.let { return null }
                val existing = active
                val f = existing ?: Flight<K, V>(key).also { created ->
                    active = created
                    created.job = scope.async(start = CoroutineStart.LAZY) {
                        // Only same-key waiters can authorize physical work. Evaluate guards
                        // outside the monitor; a retired periodic request cannot cancel an
                        // overlapping valid manual/sync waiter or authorize a new sensor shot.
                        val eligible = {
                            val guards = synchronized(lock) { created.admissions.values.toList() }
                            guards.any { runCatching { it() }.getOrDefault(false) }
                        }
                        val result = try { if (eligible()) perform(eligible) else null }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        currentCoroutineContext().ensureActive()
                        val eligibleAtCompletion = eligible()
                        synchronized(lock) {
                            val completedAt = clock()
                            if (eligibleAtCompletion && result != null && fresh(result, completedAt)) {
                                cached = key to result
                                failed = null
                            } else if (eligibleAtCompletion) {
                                cached = null
                                failed = key to completedAt
                            }
                        }
                        result
                    }
                    created.job.invokeOnCompletion {
                        synchronized(lock) { if (active === created) active = null }
                    }
                }
                if (!f.retiring) {
                    f.waiters++
                    if (f.key == key) f.admissions[ticket] = allowed
                }
                f to f.retiring
            }
            val (running, retiring) = flight
            if (retiring) {
                running.job.join()
                continue
            }
            val result = try {
                running.job.start()
                running.job.await()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            } finally {
                val cancel = synchronized(lock) {
                    running.waiters--
                    running.admissions.remove(ticket)
                    (running.waiters == 0 && !running.job.isCompleted).also {
                        if (it) running.retiring = true
                    }
                }
                if (cancel) running.job.cancel()
            }
            if (running.key == key) return result?.takeIf { allowed() && fresh(it, clock()) }?.value
            // Scope changed while old IO was finishing: never run two physical operations
            // concurrently and never give a caller a result from another identity.
        }
    }
}


/** HS acknowledgement does not certify that a new record exists. Its callback may perform SQL,
 * but must not wait for this same operation or make a second pre/post-flush sensor request. */
internal class PassiveFlushRequests<K : Any>(scope: CoroutineScope, private val clock: () -> Long) {
    private val reads = SharedHealthRead<K, Boolean>(scope,clock,ttlMs=2_000L,failureBackoffMs=500L)
    private val insideProvider = java.util.concurrent.atomic.AtomicBoolean(false)
    fun inProviderFlush(): Boolean = insideProvider.get()

    suspend fun request(key: K, stillAllowed: suspend () -> Boolean,
        flushProvider: suspend (() -> Boolean) -> Boolean, refreshCounter: suspend (() -> Boolean) -> Unit,
        allowed: () -> Boolean = { true }): Boolean {
        if (!allowed() || !stillAllowed()) return false
        val done = reads.read(key,allowed) { eligible ->
            if (!eligible() || !stillAllowed() || !eligible()) return@read null
            insideProvider.set(true)
            val completed = try { flushProvider(eligible) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            finally { insideProvider.set(false) }
            if (!eligible() || !stillAllowed() || !eligible()) return@read null
            // Only after the HS Future: a callback may already have created an anchor.
            // The callback is independent of the HS flight once inProviderFlush is false.
            try { refreshCounter(eligible) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Independent HS completion is still meaningful. */ }
            if (!completed || !eligible() || !stillAllowed()) return@read null
            SharedHealthRead.Reading(true,clock())
        }
        return done == true && allowed() && stillAllowed() && allowed()
    }
}
