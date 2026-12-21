package com.gw7.netbridge

import android.bluetooth.BluetoothGatt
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
    private var triedCacheRefresh = false
    private var cccdFailures = 0

    // Refresh while the failing client is still registered. Reconnect then
    // rediscovers all handles. Don't keep invalidating the shared GATT cache.
    fun onCccdFailure(connection: BluetoothGatt, status: Int? = null) {
        if (triedCacheRefresh) return
        cccdFailures++
        if (status != GATT_INVALID_HANDLE && cccdFailures < 2) return
        refreshOnce(connection)
    }

    fun recoverInvalidHandle(connection: BluetoothGatt, status: Int): Boolean {
        if (status != GATT_INVALID_HANDLE) return false
        refreshOnce(connection)
        return true
    }

    private fun refreshOnce(connection: BluetoothGatt) {
        if (triedCacheRefresh) return
        triedCacheRefresh = true
        refreshGattCache(connection, tag)
    }

    fun write(attempt: () -> Boolean, onStarted: () -> Unit, onRejected: () -> Unit) = write(true, attempt, onStarted, onRejected)

    fun write(retryRejected: Boolean, attempt: () -> Boolean, onStarted: () -> Unit, onRejected: () -> Unit) {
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
                !retryRejected || attemptIndex == WRITE_DELAYS_MS.size -> {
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

    val hasPendingRecovery: Boolean get() = recovery != null

    fun recover(extended: Boolean = false, reconnect: () -> Unit) {
        if (recovery != null) return
        val delays = if (extended) EXTENDED_RECOVERY_DELAYS_MS else RECOVERY_DELAYS_MS
        val delay = delays.getOrNull(recoveryAttempts) ?: return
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

    fun cancelRecovery() {
        recovery?.let(handler::removeCallbacks)
        recovery = null
    }

    fun resetRecovery() {
        cancelRecovery()
        recoveryAttempts = 0
        triedCacheRefresh = false
        cccdFailures = 0
    }

    private companion object {
        const val GATT_INVALID_HANDLE = 0x01
        val WRITE_DELAYS_MS = longArrayOf(150L, 300L)
        val RECOVERY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 15_000L)
        val EXTENDED_RECOVERY_DELAYS_MS = RECOVERY_DELAYS_MS + longArrayOf(60_000L, 180_000L, 300_000L)
    }
}
