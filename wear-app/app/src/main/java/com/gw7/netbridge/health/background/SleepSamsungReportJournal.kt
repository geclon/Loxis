package com.gw7.netbridge.health.background

import com.gw7.netbridge.health.ipc.HealthClientException
import com.gw7.netbridge.health.ipc.HealthFailure
import com.gw7.netbridge.health.ipc.SensorSample
import com.gw7.netbridge.health.measure.SamsungBeatSequencer
import com.gw7.netbridge.health.measure.SamsungMeasurements
import java.util.TreeMap
import java.util.TreeSet

/** One registration's ordinary HR reports, guarded by the epoch grid's monitor. */
internal class SleepSamsungReportJournal(private val capacity: Int) {
    private class Entry(val sample: SensorSample?, val earliestBeat: Long = Long.MAX_VALUE) {
        var breakAfter = false
        var checkpoint: SamsungBeatSequencer.Checkpoint? = null
        var beats: List<Pair<Long, Int>> = emptyList()
    }

    private val entries = TreeMap<Long, Entry>()
    // Independently timed packed reports must remain provisional until their
    // affected epoch is sealed. A conflicting overlap is a sticky unknown
    // region, never a second set of independently measured beat positions.
    private class PackedEntry(
        val end: Long,
        val sample: SensorSample?,
        val beats: List<Pair<Long, Int>>,
    ) {
        // A packet consumes its entire retained interval payload budget,
        // even if only a few endpoints fit its declared time window.
        val weight = sample?.let { maxOf(1, it.values.size / 2) } ?: 1
    }
    private val packedWindows = TreeMap<Long, PackedEntry>()
    private var packedWeight = 0
    private data class FuturePacked(val first: Long, val report: SensorSample, val retainedFrom: Long) {
        val weight = maxOf(1, report.values.size / 2)
    }
    // Hub event time may be slightly ahead of the local monotonic clock.
    // Such a packet cannot erase ordinary evidence or another packet until
    // its actual anchor is confirmed by elapsed time and the stop cutoff.
    private val futurePacked = mutableListOf<FuturePacked>()
    private var futureWeight = 0
    private var retentionFloor = Long.MIN_VALUE

    // Frozen report identities live until their open endpoints are sealed.
    // The already-emitted epoch is never changed, but a conflicting replay
    // can still retract this report's remaining endpoints and dependent chain.
    private class FrozenReport(val sample: SensorSample?, val beats: List<Pair<Long, Int>>)
    private val frozenReports = TreeMap<Long, FrozenReport>()
    private var prefix: SamsungBeatSequencer.Checkpoint? = null
    private var frozenThrough = -1L
    // Endpoint conflicts are independent of the acquisition anchor. Keep
    // open tombstones across freeze/replay, bounded by the same journal cap.
    private val endpointConflicts = TreeSet<Long>()

    private fun used() = entries.size + frozenReports.size + packedWeight + futureWeight + endpointConflicts.size
    private fun requireBudget(extra: Int) {
        if (extra > capacity - used())
            throw HealthClientException(HealthFailure.SENSOR_UNAVAILABLE, "Sleep HR report backlog exceeded")
    }
    private fun checkPackedBudget() {
        check(packedWeight >= 0 && packedWeight == packedWindows.values.sumOf { it.weight })
        check(futureWeight >= 0 && futureWeight == futurePacked.sumOf { it.weight })
        check(used() <= capacity)
    }
    internal fun weightForTest(): Int { checkPackedBudget(); return used() }
    private fun removePacked(key: Long) {
        packedWindows.remove(key)?.let { packedWeight -= it.weight }
        checkPackedBudget()
    }

    private fun prune(retainedFrom: Long, epochStart: Long) {
        retentionFloor = maxOf(retentionFloor, retainedFrom)
        // Keep the preceding 2 s so an interval crossing a discarded beat
        // cannot form a misleading link across the immediately preceding slot.
        endpointConflicts.headSet(epochStart - 2_000L, false).clear()
        // A fully sealed packet can still conflict with a later packet
        // crossing the edge. Retain its bounded window identity through
        // acquisition retention, not merely until the UI slot is emitted.
        while (true) {
            val first = packedWindows.firstEntry() ?: break
            if (first.value.end >= minOf(retentionFloor, epochStart)) break
            removePacked(first.key)
        }
    }

    private fun invalidateFrozen(from: Long, sequencer: SamsungBeatSequencer) {
        for (key in frozenReports.tailMap(from).keys.toList())
            frozenReports[key] = FrozenReport(null, emptyList())
        prefix = null
        entries.firstEntry()?.key?.let { replay(it, sequencer) } ?: sequencer.reset()
    }

    fun writableFrom(epochStart: Long): Long = maxOf(epochStart, frozenThrough + 1)

    private fun inPackedWindow(time: Long): Boolean = packedWindows.floorEntry(time)?.value?.let { time <= it.end } == true

    private fun store(time: Long, entry: Entry) {
        if (!entries.containsKey(time)) requireBudget(1)
        entries[time] = entry
    }

    private fun replay(from: Long, sequencer: SamsungBeatSequencer, onEntry: (Entry) -> Unit = {}) {
        val preceding = entries.lowerEntry(from)
        sequencer.restore(if (preceding != null) preceding.value.checkpoint else prefix)
        for (entry in entries.tailMap(from).values) {
            val sample = entry.sample
            if (sample == null) sequencer.reset()
            else entry.beats = sequencer.process(sample)
            if (entry.breakAfter) sequencer.reset()
            entry.checkpoint = sequencer.checkpoint()
            onEntry(entry)
        }
    }

    fun add(
        reports: List<SensorSample>, sequencer: SamsungBeatSequencer,
        epochStart: Long, retainedFrom: Long, end: Long, rejected: (Long, Long) -> Unit,
    ): Boolean {
        prune(retainedFrom, epochStart)
        val writableAnchor = writableFrom(epochStart)
        val earliestAnchor = maxOf(writableAnchor, retainedFrom)
        val earliestBeat = maxOf(epochStart, retainedFrom)
        val inserted = HashSet<Entry>()
        var changedAt = Long.MAX_VALUE
        var conflict = false
        for (sample in reports) {
            val time = sample.timestampMs
            if (time >= end) continue
            val frozen = frozenReports[time]
            if (frozen != null) {
                if (time >= retainedFrom && frozen.sample != null && frozen.sample != sample) {
                    invalidateFrozen(time, sequencer)
                    conflict = true
                }
                continue
            }
            if (inPackedWindow(time)) continue
            if (time < earliestAnchor) {
                for (interval in SamsungMeasurements.intervals(sample)) if (interval != null) rejected(time, writableAnchor)
                continue
            }
            val prior = entries[time]
            if (prior != null) {
                if (prior.sample == null || prior.sample == sample) continue
                // Keep a tombstone for this anchor. A subsequent replay of either
                // payload cannot turn an uncertain timestamp into a second beat.
                store(time, Entry(null))
                conflict = true
            } else {
                val entry = Entry(sample, earliestBeat)
                store(time, entry)
                inserted.add(entry)
            }
            changedAt = minOf(changedAt, time)
        }
        if (changedAt != Long.MAX_VALUE) replay(changedAt, sequencer) { entry ->
            if (entry in inserted) for ((time, _) in entry.beats) if (time < entry.earliestBeat) rejected(time, epochStart)
        }
        return conflict
    }

    fun breakAt(times: List<Long>, sequencer: SamsungBeatSequencer, first: Long, end: Long) {
        var changedAt = Long.MAX_VALUE
        for (time in times) {
            if (time !in first until end) continue
            val frozen = frozenReports[time]
            if (frozen != null) {
                if (frozen.sample != null) invalidateFrozen(time, sequencer)
                continue
            }
            if (time < writableFrom(first) || (entries.containsKey(time) && entries[time]?.sample == null)) continue
            store(time, Entry(null))
            changedAt = minOf(changedAt, time)
        }
        if (changedAt != Long.MAX_VALUE) replay(changedAt, sequencer)
    }

    fun breakAfterTail() {
        val last = entries.lastEntry()?.value
        if (last == null) prefix = null
        else {
            last.breakAfter = true
            last.checkpoint = null
        }
    }

    /** Add a validated packed report in event time. Identity/overlap uses
     * its actual untrimmed event window; retention and the writable grid only
     * control which individual endpoints may contribute. */
    fun packed(
        first: Long, report: SensorSample, sequencer: SamsungBeatSequencer,
        epochStart: Long, retainedFrom: Long, actualStop: Long, exportEnd: Long,
        confirmedNow: Long,
        rejected: (Long, Long) -> Unit,
    ): Boolean {
        prune(retainedFrom, epochStart)
        val last = report.timestampMs
        if (first > last || last >= actualStop) return false
        if (last > confirmedNow) {
            if (futurePacked.any { it.first == first && it.report == report }) return false
            val pending = FuturePacked(first, report, retainedFrom)
            requireBudget(pending.weight)
            futurePacked.add(pending)
            futureWeight += pending.weight
            checkPackedBudget()
            return false
        }
        return confirmPacked(first, report, sequencer, epochStart, retainedFrom, actualStop, exportEnd, rejected)
    }

    fun confirmThrough(
        confirmedNow: Long, sequencer: SamsungBeatSequencer, epochStart: Long,
        retainedFrom: Long, actualStop: Long, exportEnd: Long,
        rejected: (Long, Long) -> Unit,
    ): Int {
        prune(retainedFrom, epochStart)
        var conflicts = 0
        val ready = futurePacked.filter { it.report.timestampMs <= confirmedNow || it.report.timestampMs >= actualStop }
            .sortedBy { it.report.timestampMs }
        for (pending in ready) {
            futurePacked.remove(pending)
            futureWeight -= pending.weight
            checkPackedBudget()
            if (pending.report.timestampMs < actualStop &&
                confirmPacked(pending.first, pending.report, sequencer, epochStart,
                    pending.retainedFrom, actualStop, exportEnd, rejected)) conflicts++
        }
        return conflicts
    }

    private fun confirmPacked(
        first: Long, report: SensorSample, sequencer: SamsungBeatSequencer,
        epochStart: Long, retainedFrom: Long, actualStop: Long, exportEnd: Long,
        rejected: (Long, Long) -> Unit,
    ): Boolean {
        val last = report.timestampMs
        if (first > last || last >= actualStop) return false
        val writableAnchor = writableFrom(epochStart)
        val earliest = maxOf(writableAnchor, retainedFrom)
        val exact = packedWindows[first]
        if (exact != null && exact.sample == report && exact.end == last) return false
        // Retain a sealed window inside the bounded retention horizon regardless
        // of whether its overlapping successor has arrived yet. Expired windows
        // are not conflict evidence in either arrival order.
        if (last < retentionFloor) {
            for ((time, _) in SamsungBeatSequencer().process(report))
                if (time >= first) rejected(time, writableAnchor)
            return false
        }

        // Overlap is not proof of a second independent acquisition. Merge
        // transitively overlapping intervals and discard both candidate lists.
        // Keeping the tombstone also makes all replays of either order inert.
        var start = first
        var end = last
        var conflict = false
        val preceding = packedWindows.floorEntry(start)
        if (preceding != null && preceding.value.end >= start) {
            start = preceding.key
            end = maxOf(end, preceding.value.end)
            removePacked(start)
            conflict = true
        }
        while (true) {
            val following = packedWindows.ceilingEntry(start) ?: break
            if (following.key > end) break
            end = maxOf(end, following.value.end)
            removePacked(following.key)
            conflict = true
        }
        val beats = if (conflict) emptyList() else SamsungBeatSequencer().process(report).filter { (time, _) ->
            if (time < first) false
            else if (time < earliest) { rejected(time, writableAnchor); false }
            else time < exportEnd
        }
        val entry = PackedEntry(end, report.takeUnless { conflict }, beats)
        requireBudget(entry.weight)
        packedWindows[start] = entry
        packedWeight += entry.weight
        checkPackedBudget()
        frozenReports.entries.firstOrNull { (anchor, frozen) ->
            anchor in start..end || frozen.beats.any { (time, _) -> time in start..end }
        }?.key?.let { invalidateFrozen(it, sequencer) }
        // An ordinary callback within an independently timed packed window
        // cannot provide another clock. Preserve the preceding frozen prefix.
        val a = maxOf(start, earliest)
        if (a <= end) {
            entries.subMap(a, true, end, true).clear()
            store(a, Entry(null))
            store(end, Entry(null))
            replay(a, sequencer)
        }
        return conflict
    }

    fun seal(start: Long, edge: Long, actualStop: Long, exportEnd: Long, commit: (Long, Int) -> Unit): Int {
        // Resolve conflicts on the event-time replay, *before* any contributor
        // is frozen or removed. Identical measured pairs are inert; different
        // IBI values for the same endpoint have no defensible winner.
        val candidates = TreeMap<Long, Int>()
        val conflicts = HashSet<Long>()
        fun candidate(time: Long, interval: Int) {
            if (time !in start until exportEnd) return
            val prior = candidates.putIfAbsent(time, interval)
            if (prior != null && prior != interval) conflicts.add(time)
        }
        for ((anchor, frozen) in frozenReports) {
            if (anchor >= actualStop) continue
            for ((time, interval) in frozen.beats)
                if (!inPackedWindow(time)) candidate(time, interval)
        }
        for ((anchor, entry) in entries) {
            if (anchor >= actualStop) break
            for ((time, interval) in entry.beats)
                if (time >= entry.earliestBeat && !inPackedWindow(time)) candidate(time, interval)
        }
        for ((_, packed) in packedWindows) {
            if (packed.end >= actualStop) continue
            for ((time, interval) in packed.beats) candidate(time, interval)
        }
        val newConflicts = conflicts.filter { it !in endpointConflicts }
        requireBudget(newConflicts.size)
        endpointConflicts.addAll(newConflicts)
        // No stitch through an unresolved endpoint, including a conflict in
        // the previous slot. The retained 2 s covers the longest admitted IBI.
        fun safe(time: Long, interval: Int): Boolean = time !in endpointConflicts &&
            endpointConflicts.higher(time - interval)?.let { it >= time } != false
        // Exactly one output per endpoint, not putIfAbsent on contradictory
        // report lists. Already committed epochs are never revisited.
        for ((time, interval) in candidates.headMap(edge, false))
            if (safe(time, interval)) commit(time, interval)
        // A report after the edge can have projected a measured interval into
        // the epoch being sealed. Its actual acquisition anchor can lie in the
        // partial (not exported) terminal epoch, but never at/after actualStop.
        var freeze = edge - 1
        val until = minOf(actualStop, edge + ORDINARY_LOOKBACK_MS)
        if (until > edge) {
            for ((anchor, entry) in entries.subMap(edge, true, until, false)) {
                if (entry.beats.any { (time, _) ->
                        time >= maxOf(start, entry.earliestBeat) && time < edge && !inPackedWindow(time)
                    }) freeze = anchor
            }
        }
        // Retain still-open carry from earlier frozen report identities.
        // Resolved endpoints were already committed exactly once above.
        // Keep each frozen identity through its acquisition anchor.
        val previous = frozenReports.entries.toList()
        for ((anchor, frozen) in previous) {
            if (anchor < edge) frozenReports.remove(anchor)
            else frozenReports[anchor] = FrozenReport(frozen.sample, frozen.beats.filter { it.first >= edge })
        }
        while (true) {
            val first = entries.firstEntry() ?: break
            if (first.key > freeze) break
            val entry = first.value
            entries.pollFirstEntry()
            prefix = entry.checkpoint
            val valid = entry.beats.filter { (time, _) ->
                time in maxOf(start, entry.earliestBeat) until exportEnd && !inPackedWindow(time)
            }
            if (first.key >= edge)
                frozenReports[first.key] = FrozenReport(entry.sample, valid.filter { it.first >= edge })
        }
        frozenThrough = maxOf(frozenThrough, freeze)
        endpointConflicts.headSet(edge - 2_000L, false).clear()
        checkPackedBudget()
        return newConflicts.size
    }

    private companion object {
        // Ordinary reports carry at most four intervals. Their first endpoint
        // can precede the report by 3 * 2 s plus the sequencer's 1.5 s drift.
        const val ORDINARY_LOOKBACK_MS = 7_500L
    }
}
