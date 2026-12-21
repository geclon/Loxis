package com.gw7.netbridge.hfp

import java.util.concurrent.Executor

/** Owner-thread inputs, with optional accessory commands serialized alongside HFP call operations. */
internal class HfpBatteryReporter(private val worker: Executor) {
    private class Link(val session: HfpProfileSession, val address: String) {
        // Accessed only on the worker. A rejected command can retry on the next battery change.
        var sent: Int? = null
        var unsupported = false
    }

    @Volatile private var link: Link? = null
    private var level: Int? = null

    fun connected(session: HfpProfileSession, address: String) {
        val current = link
        if (current?.session === session && current.address == address) return
        link = Link(session, address)
        report()
    }

    fun disconnect() {
        link = null
    }

    fun update(percent: Int) {
        if (percent !in 0..100) return
        // IPHONEACCEV uses 0..9 for the ten steps displayed as 10%..100%.
        level = ((percent + 5) / 10 - 1).coerceIn(0, 9)
        report()
    }

    private fun report() {
        val target = link ?: return
        val value = level ?: return
        worker.execute {
            if (link !== target || target.unsupported || target.sent == value) return@execute
            try {
                if (target.session.reportBattery(target.address, value, initialize = target.sent == null)) {
                    target.sent = value
                }
            } catch (_: Exception) {
                // Optional vendor commands are restricted on some watches. Leave calls running.
                target.unsupported = true
            } catch (_: LinkageError) {
                target.unsupported = true
            }
        }
    }
}
