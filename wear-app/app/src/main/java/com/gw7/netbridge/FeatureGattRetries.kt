package com.gw7.netbridge

import android.os.Handler
import android.util.Log

/** Used under the feature client's lock, including when a scheduled callback runs. */
internal class FeatureGattRetries(
    private val handler: Handler,
    private val lock: Any,
    private val tag: String,
    private val onSecurityError: () -> Unit
) {
    private var writeRetry: Runnable? = null
    private var recovery: Runnable? = null
    private var recoveryAttempts = 0

    fun write(attempt: () -> Boolean, onStarted: () -> Unit, onRejected: () -> Unit) {
        cancelWrite()
        fun tryWrite(attemptIndex: Int) {
            val started = try {
                attempt()
            } catch (_: SecurityException) {
                onSecurityError()
                return
            }
            when {
                started -> onStarted()
                attemptIndex == WRITE_DELAYS_MS.size -> {
                    Log.i(tag, "GATT write rejected after ${attemptIndex + 1} attempts")
                    onRejected()
                }
                else -> {
                    val delay = WRITE_DELAYS_MS[attemptIndex]
                    Log.i(tag, "GATT write rejected, retry in ${delay}ms")
                    val task = object : Runnable {
                        override fun run() = synchronized(lock) {
                            if (writeRetry !== this) return@synchronized
                            writeRetry = null
                            tryWrite(attemptIndex + 1)
                        }
                    }
                    writeRetry = task
                    handler.postDelayed(task, delay)
                }
            }
        }
        tryWrite(0)
    }

    fun cancelWrite() {
        writeRetry?.let(handler::removeCallbacks)
        writeRetry = null
    }

    fun recover(reconnect: () -> Unit) {
        if (recovery != null) return
        val delay = RECOVERY_DELAYS_MS.getOrNull(recoveryAttempts) ?: return
        recoveryAttempts++
        Log.i(tag, "GATT recovery attempt $recoveryAttempts in ${delay}ms")
        val task = object : Runnable {
            override fun run() = synchronized(lock) {
                if (recovery !== this) return@synchronized
                recovery = null
                reconnect()
            }
        }
        recovery = task
        handler.postDelayed(task, delay)
    }

    fun resetRecovery() {
        recovery?.let(handler::removeCallbacks)
        recovery = null
        recoveryAttempts = 0
    }

    private companion object {
        val WRITE_DELAYS_MS = longArrayOf(150L, 300L)
        val RECOVERY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L)
    }
}
