package com.gw7.netbridge

/** Main-thread tokens keep the Classic priority ceiling active across overlapping operations. */
internal class ClassicCoexistenceLimiter(private val onActiveChanged: (Boolean) -> Unit) {
    private val holders = mutableSetOf<Any>()
    val isActive: Boolean get() = holders.isNotEmpty()

    fun acquire(token: Any) {
        if (holders.add(token) && holders.size == 1) onActiveChanged(true)
    }

    fun release(token: Any) {
        if (holders.remove(token) && holders.isEmpty()) onActiveChanged(false)
    }

    fun clear() {
        if (holders.isEmpty()) return
        holders.clear()
        onActiveChanged(false)
    }
}
