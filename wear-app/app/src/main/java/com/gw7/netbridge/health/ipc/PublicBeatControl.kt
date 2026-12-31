package com.gw7.netbridge.health.ipc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** Terminal Android SensorManager flush for one SleepV2 heartbeat registration. */
internal class PublicBeatControl {
    internal val ready = CompletableDeferred<Unit>()
    internal val request = CompletableDeferred<Unit>()
    internal val flushed = CompletableDeferred<Boolean>()

    // The caller must also join the normally closed sensor collector.
    suspend fun finish(): Boolean {
        request.complete(Unit)
        return try {
            flushed.await()
        } catch (e: CancellationException) {
            flushed.complete(false)
            throw e
        }
    }
}
