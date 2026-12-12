package com.gw7.netbridge

/**
 * Tracks one keep-alive read on the service's main handler. The Android read callback carries
 * the GATT instance but no request ID. An abandoned read must drain before the same GATT
 * can issue another read of this characteristic.
 */
internal class GattReadDeadline<Gatt : Any>(
    private val postDelayed: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit
) {
    private var pendingGatt: Gatt? = null
    private var deadline: Runnable? = null
    private var abandonedGatt: Gatt? = null

    val canStart: Boolean
        get() = pendingGatt == null && abandonedGatt == null

    fun awaitCallback(gatt: Gatt, onTimeout: () -> Unit) {
        check(canStart)
        val task = object : Runnable {
            override fun run() {
                if (deadline !== this) return
                abandon()
                onTimeout()
            }
        }
        pendingGatt = gatt
        deadline = task
        postDelayed(task, TIMEOUT_MS)
    }

    fun acceptCallback(gatt: Gatt): Boolean {
        if (abandonedGatt === gatt) {
            abandonedGatt = null
            return false
        }
        if (pendingGatt !== gatt) return false
        clear()
        return true
    }

    fun abandon() {
        val abandoned = pendingGatt ?: return
        clear()
        abandonedGatt = abandoned
    }

    fun clear() {
        deadline?.let(remove)
        deadline = null
        pendingGatt = null
        abandonedGatt = null
    }

    companion object {
        private const val TIMEOUT_MS = 2_000L
    }
}
