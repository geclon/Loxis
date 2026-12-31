package com.gw7.netbridge.health.background

import kotlin.math.roundToInt

/**
 * Independent, experimental wellness estimate, NOT Samsung's score. Both features must
 * come from the same quality-qualified window of real intervals. An observation is a
 * manual stress session, not an instantaneous heart-rate reading or an overnight epoch.
 */
internal object StressBaseline {
    const val MIN_PAIRS = 7
    const val MAX_PAIRS_PER_SOURCE = 30
    private const val HISTORY_MS = 14L * 86_400_000L

    data class Observation(
        val id: String,
        val startMs: Long,
        val endMs: Long,
        val source: String,
        val bpm: Double,
        val rmssdMs: Double,
    )

    data class Assessment(
        val pairs: Int,
        val score: Double? = null,
        val relativeRmssdPercent: Double? = null,
    )

    // Range guards are representation/signal-quality checks, NOT clinical ranges.
    // The capture uses real 300–2000 ms intervals and at least 20 seconds of good data.
    private fun valid(o: Observation): Boolean =
        o.id.isNotBlank() && o.source in setOf("wear", "samsung") &&
            o.startMs >= 0 && o.endMs > o.startMs &&
            o.endMs - o.startMs in 20_000L..120_000L &&
            o.bpm.isFinite() && o.bpm in 30.0..200.0 &&
            o.rmssdMs.isFinite() && o.rmssdMs > 0 && o.rmssdMs <= 1700.0

    private fun overlaps(a: Observation, b: Observation): Boolean =
        a.source == b.source && a.startMs < b.endMs && b.startMs < a.endMs

    /** Retain only distinct, non-overlapping sessions within the bounded recent history.
     * Ordered by measured time; late delivery cannot crowd out recent sessions.
     */
    fun retained(history: List<Observation>, now: Long): List<Observation> {
        if (now < 0) return emptyList()
        val seen = hashSetOf<String>()
        val distinct = mutableListOf<Observation>()
        history.asSequence()
            .filter { valid(it) && it.startMs >= now - HISTORY_MS && it.endMs <= now }
            .sortedWith(compareBy<Observation>({ it.endMs }, { it.startMs }, { it.id }))
            .forEach { o ->
                if (seen.add(o.id) && distinct.none { overlaps(it, o) }) distinct.add(o)
            }
        return distinct.groupBy { it.source }.values
            .flatMap { it.takeLast(MAX_PAIRS_PER_SOURCE) }
            .sortedWith(compareBy({ it.endMs }, { it.startMs }, { it.id }))
    }

    /** Called only after a consent-checked manual record has been appended successfully. */
    fun remember(history: List<Observation>, current: Observation, now: Long): List<Observation> {
        val prior = retained(history, now)
        if (!valid(current) || now < 0 || current.startMs < now - HISTORY_MS || current.endMs > now ||
            prior.any { it.id == current.id || overlaps(it, current) }) return prior
        return retained(prior + current, now)
    }

    /** Rank the current HR and inverse RMSSD against prior same-source pairs. Mid-ranks
     * preserve 50 for a flat personal history; rounding prevents false precision.
     * No default score, imputed feature, mixed-source or self/future comparison.
     */
    fun assess(current: Observation?, history: List<Observation>, now: Long): Assessment {
        if (current == null || !valid(current) || now < 0 || current.endMs > now ||
            current.startMs < now - HISTORY_MS) return Assessment(0)
        val prior = retained(history, now).filter {
            it.source == current.source && it.id != current.id && it.endMs <= current.startMs
        }
        if (prior.size < MIN_PAIRS) return Assessment(prior.size)

        fun percentile(value: Double, samples: List<Double>): Double =
            (samples.count { it < value } + samples.count { it == value } * .5) / samples.size

        val hrRank = percentile(current.bpm, prior.map { it.bpm })
        val rmssd = prior.map { it.rmssdMs }.sorted()
        val hrvStressRank = 1.0 - percentile(current.rmssdMs, rmssd)
        val score = ((hrRank + hrvStressRank) * 10.0).roundToInt().coerceIn(0, 20) * 5.0
        val median = (rmssd[(rmssd.size - 1) / 2] + rmssd[rmssd.size / 2]) * .5
        val relative = (100.0 * (current.rmssdMs / median - 1.0)).takeIf { it.isFinite() }
        return Assessment(prior.size, score, relative)
    }
}
