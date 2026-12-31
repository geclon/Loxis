import Foundation

enum EnergyScoreSleepReserve {
    private struct DatedEpisode {
        let date: Date
        let episode: EnergySleepEpisode
    }

    static func durationPenalty(minutes: Double) -> Double {
        minutes > 660 ? 30 : minutes > 600 ? 20 : minutes > 540 ? 10 : 0
    }

    static func simulatedScore(reserve: Double) -> Double { max(100 - (2880 - reserve) / 7.2, 0) }

    static func calculate(_ days: [EnergySleepDay], history: EnergyHistory) -> EnergySleepReserveResult? {
        let eligible = history.sleeps(days)
        guard let today = eligible.last, history.day(today.date) == history.target else { return nil }
        let all = eligible.flatMap { day in
            day.episodes.map { DatedEpisode(date: history.day(day.date), episode: $0) }
        }
        guard !all.isEmpty, all.allSatisfy({ valid($0, history: history) }) else { return nil }
        let ordered = all.sorted { a, b in a.date == b.date ? a.episode.start < b.episode.start : a.date < b.date }
        for pair in zip(ordered, ordered.dropFirst()) where pair.0.episode.end > pair.1.episode.start { return nil }
        let mains = ordered.filter { $0.date == history.target && !$0.episode.isNap }
        guard let firstMain = mains.first, let lastMain = mains.last else { return nil }
        let naps = ordered.filter { $0.date == history.target && $0.episode.isNap }
        // Ambiguous same-day ordering is not established; ordinary afternoon naps follow the main sleep.
        guard naps.allSatisfy({ $0.episode.start >= lastMain.episode.end }) else { return nil }
        let base = ordered.filter { $0.date != history.target || !$0.episode.isNap }
        guard let reserve = simulate(base, history: history) else { return nil }
        let raw = simulatedScore(reserve: reserve)
        let totalMainMinutes = mains.reduce(0) { $0 + $1.episode.durationMinutes }
        let penalty = durationPenalty(minutes: totalMainMinutes)
        guard let shown = EnergyScoreScale.b(max(raw - penalty, 1)) else { return nil }
        // Today's ordered naps are cumulative, preserving each signed delta of raw simulation.
        var withNaps = reserve
        var previous = raw
        var deltas: [Double] = []
        for nap in naps {
            guard let next = integrate(nap.episode.segments, from: withNaps, history: history) else { return nil }
            let score = simulatedScore(reserve: next)
            deltas.append(score - previous)
            previous = score
            withNaps = next
        }
        let durations = eligible.filter { !$0.episodes.isEmpty }.map { day in
            day.episodes.reduce(0.0) { $0 + $1.durationMinutes }
        }
        let mean = durations.reduce(0, +) / Double(durations.count)
        let balance: Double? = durations.count > 1 ? sqrt(durations.reduce(0) { sum, minutes in
            let deviation = (minutes - mean) / 60
            return sum + deviation * deviation
        } / Double(durations.count)) : nil
        let hour = history.localHour(firstMain.episode.start)
        let factors = EnergySleepFactors(averageDurationMinutes: mean, durationScore: durationFactor(mean),
                                         balanceHours: balance, balanceScore: balance.flatMap(balanceFactor),
                                         startLocalHour: hour, timingScore: timingFactor(hour))
        return EnergySleepReserveResult(value: shown, reserve: reserve, simulatedScore: raw, durationPenalty: penalty,
                                        orderedNapDeltas: deltas, baselineDays: durations.count, factors: factors)
    }

    static func durationFactor(_ minutes: Double) -> Double? {
        EnergyScoreScale.factor(minutes, intervals: [(420,480,1),(540,480,1),(360,420,2),(600,540,2),
                                                       (300,360,3),(660,600,3),(0,300,4),(1440,660,4)])
    }
    static func balanceFactor(_ hours: Double) -> Double? {
        guard hours.isFinite else { return nil }
        return EnergyScoreScale.factor(min(max(hours, 0), 12), intervals: [(1.07,0,1),(2.67,1.07,2),
                                                                         (4.81,2.67,3),(12,4.81,4)])
    }
    static func timingFactor(_ hour: Double) -> Double? {
        guard hour.isFinite, hour >= 0, hour < 24 else { return nil }
        // Report-directed intervals. The 23...24.5 and -1...0.5 branches
        // agree at midnight. The second 00:30 branch starts its own ramp.
        // Native floating-point boundary parity is unverified.
        return EnergyScoreScale.factor(hour, intervals: [(23,24.5,1),(-1,0.5,1),(0.5,2,1),(21,23,2),
                                                          (4,2,2),(20,21,3),(7,4,3),(13.5,7,4),(13.5,20,4)])
    }

    private static func valid(_ item: DatedEpisode, history: EnergyHistory) -> Bool {
        let e = item.episode
        guard e.start.timeIntervalSince1970.isFinite, e.end.timeIntervalSince1970.isFinite,
              e.end > e.start, history.day(e.end) == item.date, e.end.timeIntervalSince(e.start) <= 24 * 3600,
              e.durationMinutes.isFinite, e.durationMinutes > 0,
              abs(e.durationMinutes - e.end.timeIntervalSince(e.start) / 60) < 1e-6, !e.segments.isEmpty,
              e.segments.allSatisfy({ $0.start.timeIntervalSince1970.isFinite && $0.end.timeIntervalSince1970.isFinite }) else { return false }
        // No interpolation over missing epochs, duplicate segments or cross-session overlap.
        var cursor = e.start
        for segment in e.segments.sorted(by: { $0.start < $1.start }) {
            guard segment.start == cursor, segment.end > segment.start, segment.end <= e.end else { return false }
            cursor = segment.end
        }
        return cursor == e.end
    }

    private static func origin(for date: Date, history: EnergyHistory) -> Date? {
        guard let previous = history.dayOffset(-1, from: date) else { return nil }
        return history.calendar.date(bySettingHour: 9, minute: 15, second: 0, of: previous)
    }

    private static func simulate(_ episodes: [DatedEpisode], history: EnergyHistory) -> Double? {
        guard let first = episodes.first, var origin = origin(for: first.date, history: history) else { return nil }
        var reserve = 2654.0
        var previousDay = first.date
        for item in episodes {
            guard let gap = history.dayGap(from: previousDay, to: item.date), gap >= 0 else { return nil }
            if gap > 4 {
                guard let resetOrigin = self.origin(for: item.date, history: history) else { return nil }
                origin = resetOrigin
                reserve = 2654
            } else if gap > 1 {
                guard let shifted = history.calendar.date(byAdding: .day, value: gap - 1, to: origin) else { return nil }
                origin = shifted
            }
            if !item.episode.isNap {
                let elapsed = item.episode.start.timeIntervalSince(origin) / 60
                guard elapsed.isFinite, elapsed >= 0,
                      history.calendar.timeZone.secondsFromGMT(for: origin) == history.calendar.timeZone.secondsFromGMT(for: item.episode.start)
                else { return nil }
                reserve -= 0.5 * elapsed
            }
            guard let next = integrate(item.episode.segments, from: reserve, history: history) else { return nil }
            reserve = next
            if !item.episode.isNap { origin = item.episode.end }
            previousDay = item.date
        }
        return reserve
    }

    private static func integrate(_ segments: [DateInterval], from initial: Double, history: EnergyHistory) -> Double? {
        var reserve = initial
        for segment in segments.sorted(by: { $0.start < $1.start }) {
            guard let minutes = history.reserveMinutes(from: segment.start, to: segment.end) else { return nil }
            // 30 equally spaced nodes, 29 left-endpoint steps. Only the actual timestamp interval is integrated.
            let step = minutes / 29
            let start = history.localHour(segment.start)
            for i in 0..<29 {
                let h = start + Double(i) * step / 60 - 18
                let circadian = 0.5 * cos(4 * Double.pi * (h - 3) / 24) + cos(2 * Double.pi * h / 24)
                reserve = min(2880, reserve + step * min((2880 - reserve) * 0.0026564 - 0.55 * circadian, 4.4))
            }
            guard reserve.isFinite else { return nil }
        }
        return reserve
    }
}
