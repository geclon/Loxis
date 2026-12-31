package com.gw7.netbridge.health.background

import java.util.UUID
import android.os.SystemClock
import com.gw7.netbridge.BuildConfig

/** A delivery names a single persisted occurrence, never "whatever is due now". */
internal data class StillClock(val elapsed: Long, val wall: Long, val boot: Int)

internal data class StillDue(
    val generation: String,
    val createdElapsed: Long,
    val dueElapsed: Long,
    val dueWall: Long,
    val boot: Int,
    val jobId: Int,
) {
    fun sameBoot(clock: StillClock) = boot == clock.boot && clock.elapsed >= createdElapsed
    fun delay(clock: StillClock): Long =
        (if (sameBoot(clock)) dueElapsed - clock.elapsed else dueWall - clock.wall)
            .coerceIn(0L, (dueElapsed - createdElapsed).coerceIn(0L, HealthBackground.STILL_INTERVAL_MS))
    fun canClaim(generation: String?, clock: StillClock) =
        generation == this.generation && sameBoot(clock) && clock.elapsed >= dueElapsed

    fun encode() = listOf(generation, createdElapsed, dueElapsed, dueWall, boot, jobId).joinToString("|")

    companion object {
        fun create(clock: StillClock, delay: Long, jobId: Int): StillDue {
            val bounded = delay.coerceIn(0L, HealthBackground.STILL_INTERVAL_MS)
            return StillDue(UUID.randomUUID().toString(), clock.elapsed, clock.elapsed + bounded,
                clock.wall + bounded, clock.boot, jobId)
        }

        fun decode(value: String?): StillDue? = runCatching {
            val p = value?.split('|') ?: return@runCatching null
            require(p.size == 6)
            require(UUID.fromString(p[0]).toString() == p[0])
            StillDue(p[0], p[1].toLong(), p[2].toLong(), p[3].toLong(), p[4].toInt(), p[5].toInt())
                .also { require(it.createdElapsed >= 0L && it.dueElapsed - it.createdElapsed in 0L..HealthBackground.STILL_INTERVAL_MS) }
        }.getOrNull()
    }
}


/** Debugger-only counters for paired battery trials. No samples, peer IDs, per-session
 * timestamps, preferences, logs or wire fields. Durations are code intervals, not mAh. */
internal object StillAudit {
    private val totals = mutableMapOf<String, Long>()
    @Synchronized fun count(key: String, amount: Long = 1L) {
        if (BuildConfig.DEBUG) totals[key] = (totals[key] ?: 0L) + amount
    }
    @Synchronized fun snapshot(): Map<String, Long> = totals.toMap()
    @Synchronized fun clear() { totals.clear() }

    suspend fun <T> measure(name: String, block: suspend () -> T): T {
        if (!BuildConfig.DEBUG) return block()
        val start = SystemClock.elapsedRealtime()
        count(name + "Requests")
        try { return block() }
        finally { count(name + "WaitMs", (SystemClock.elapsedRealtime() - start).coerceAtLeast(0L)) }
    }
}


/** The alarm API confirms submission by returning normally; the job API additionally
 * has an explicit RESULT_SUCCESS. Neither means a guaranteed Doze delivery time. */
internal data class StillArmed(val alarm: Boolean, val job: Boolean) {
    val accepted get() = alarm || job
}
internal fun armStillChannels(alarm: () -> Boolean, job: () -> Boolean) = StillArmed(
    runCatching { alarm() }.getOrDefault(false),
    runCatching { job() }.getOrDefault(false)
)

/** Local configure entry revokes still work immediately, before waiting for SQLite or
 * the settings mutex. Multiple concurrent configure requests remain fenced until all end. */
internal class StillConfigFence {
    private var revision = 0L
    private var pending = 0
    @Synchronized fun begin() { pending++; revision++ }
    @Synchronized fun end() { check(pending > 0); pending--; revision++ }
    @Synchronized fun snapshot(): Long? = revision.takeIf { pending == 0 }
    @Synchronized fun valid(token: Long) = pending == 0 && token == revision
}

internal data class StillOwner(val generation: String, val revision: Long, val configToken: Long)
