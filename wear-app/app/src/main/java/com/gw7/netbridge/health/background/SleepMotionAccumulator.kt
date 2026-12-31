package com.gw7.netbridge.health.background

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Measures coverage on a 30 s epoch's 25 Hz grid. An occupied slot must have
 * its own distinct, valid observed timestamp close to that slot. Small
 * boundary jitter must not turn two real 25 Hz samples into one occupied slot.
 * Dense bursts cannot count as many remote slots, and gaps stay gaps.
 *
 * Additional observations may improve an occupied slot's mean axes, just as
 * before; they never create observations at unmeasured times. Both coverage
 * and variance are based on measured axes (not interpolated magnitudes).
 */
internal class SleepMotionAccumulator(private val start: Long) {
    private companion object {
        const val PERIOD_MS = 40
        const val SLOT_COUNT = 750
        const val EPOCH_MS = PERIOD_MS * SLOT_COUNT
        // Only the adjacent slot's near edge is eligible for reassignment.
        const val CENTER_SLOP_MS = 30
        // Adjacent representatives must not both be drawn from a short burst.
        const val MIN_REPRESENTATIVE_SPACING_MS = 24
        const val MAX_POINTS_PER_BIN = 32
    }

    private data class Point(val offset: Int, val x: Float, val y: Float, val z: Float)
    // Avoid a list allocation for every 40ms slot. A bit represents a distinct
    // observed millisecond within that slot and enforces the existing input cap.
    private val observed = ArrayList<Point>(SLOT_COUNT)
    private val timestampMask = LongArray(SLOT_COUNT)
    private var inOrder = true
    private var qualified: Boolean? = null

    fun add(timestampMs: Long, x: Float, y: Float, z: Float) {
        if (timestampMs < start) return
        val delta = timestampMs - start
        if (delta !in 0 until EPOCH_MS.toLong()) return
        if (x !in -200f..200f || y !in -200f..200f || z !in -200f..200f) return
        val offset = delta.toInt()
        val bin = offset / PERIOD_MS
        val mask = 1L shl (offset % PERIOD_MS)
        val oldMask = timestampMask[bin]
        // One observed sensor timestamp is one observation, even if replayed.
        if ((oldMask and mask) != 0L || java.lang.Long.bitCount(oldMask) >= MAX_POINTS_PER_BIN) return
        timestampMask[bin] = oldMask or mask
        qualified = null
        if (observed.isNotEmpty() && offset < observed.last().offset) inOrder = false
        observed.add(Point(offset, x, y, z))
    }

    // A raw event count is only a cheap negative test: duplicates and bursts
    // never satisfy the existing measured grid coverage rule.
    fun hasQualifiedCoverage(): Boolean = observed.size >= 675 &&
        (qualified ?: (magnitudes().size >= 675).also { qualified = it })

    fun rawMagnitudes(add: (Double) -> Unit) {
        for (point in observed) {
            val x = point.x.toDouble()
            val y = point.y.toDouble()
            val z = point.z.toDouble()
            add(sqrt(x * x + y * y + z * z))
        }
    }

    private fun center(bin: Int): Int = bin * PERIOD_MS + PERIOD_MS / 2

    /** Non-destructive: snapshotting a partial epoch does not consume its data. */
    fun magnitudes(): List<Double> {
        val occupied = BooleanArray(SLOT_COUNT)
        val chosen = LongArray(SLOT_COUNT)
        val ordered = if (inOrder) observed else observed.sortedBy { it.offset }
        val count = IntArray(SLOT_COUNT)
        val sx = DoubleArray(SLOT_COUNT)
        val sy = DoubleArray(SLOT_COUNT)
        val sz = DoubleArray(SLOT_COUNT)
        fun accumulate(bin: Int, point: Point) {
            count[bin]++
            sx[bin] += point.x.toDouble()
            sy[bin] += point.y.toDouble()
            sz[bin] += point.z.toDouble()
        }

        var nextSlot = 0
        var lastRepresentative = -MIN_REPRESENTATIVE_SPACING_MS
        // Ordered greedy matching uses the earliest eligible actual sample and
        // slot. Each slot center is within a fixed distance of its representative.
        // It neither redistributes timestamps across a gap nor fills from repeats.
        for (point in ordered) {
            if (point.offset - lastRepresentative < MIN_REPRESENTATIVE_SPACING_MS) continue
            while (nextSlot < SLOT_COUNT && center(nextSlot) < point.offset - CENTER_SLOP_MS) nextSlot++
            if (nextSlot == SLOT_COUNT) break
            if (center(nextSlot) > point.offset + CENTER_SLOP_MS) continue
            occupied[nextSlot] = true
            val sourceBin = point.offset / PERIOD_MS
            chosen[sourceBin] = chosen[sourceBin] or (1L shl (point.offset % PERIOD_MS))
            accumulate(nextSlot, point)
            lastRepresentative = point.offset
            nextSlot++
        }

        // Preserve averaging for faster streams without counting oversampling
        // as coverage. Prefer the original time bin if it was occupied; otherwise
        // at most an adjacent already measured slot is eligible.
        for (point in ordered) {
            val bin = point.offset / PERIOD_MS
            if ((chosen[bin] and (1L shl (point.offset % PERIOD_MS))) != 0L) continue
            if (occupied[bin]) {
                accumulate(bin, point)
                continue
            }
            var best = -1
            var distance = CENTER_SLOP_MS + 1
            for (candidate in maxOf(0, bin - 1)..minOf(SLOT_COUNT - 1, bin + 1)) {
                val d = abs(point.offset - center(candidate))
                if (occupied[candidate] && d < distance) {
                    best = candidate
                    distance = d
                }
            }
            if (best >= 0) accumulate(best, point)
        }
        return occupied.indices.filter { occupied[it] }.map { bin ->
            sqrt(sx[bin] * sx[bin] + sy[bin] * sy[bin] + sz[bin] * sz[bin]) / count[bin]
        }
    }
}
