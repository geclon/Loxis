package com.gw7.netbridge.health.ipc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal enum class NightTerminalOutcome { STRICT, AMBIGUOUS_ACK, FAILED }

/** Registration-scoped native HR or accelerometer flush controller. ACK alone is not a drain;
 * the caller requests finish within its shared stop deadline and joins the
 * normal batch collector before finalizing. */
internal class SamsungNightHrControl(val mayFlush: () -> Boolean = { true }) {
    internal val flushAction = CompletableDeferred<suspend () -> Boolean>()
    internal val finishRequest = CompletableDeferred<Unit>()
    internal val flushed = CompletableDeferred<NightTerminalOutcome>()
    internal val closedNormally = CompletableDeferred<Boolean>()
    suspend fun flush(): Boolean = withTimeoutOrNull(2_000L) {
        if (!mayFlush()) false else flushAction.await().invoke()
    } == true
    suspend fun finish(): NightTerminalOutcome {
        finishRequest.complete(Unit)
        return try {
            val outcome = flushed.await()
            if (outcome == NightTerminalOutcome.FAILED || !closedNormally.await()) NightTerminalOutcome.FAILED
            else outcome
        } catch (e: CancellationException) {
            flushed.complete(NightTerminalOutcome.FAILED)
            throw e
        }
    }
}
