import Foundation

enum EnergyScoreActivity {
    static func load(_ day: EnergyActivityDay, age: Int, history: EnergyHistory) -> EnergyActivityLoad? {
        guard (1...120).contains(age), day.date.timeIntervalSince1970.isFinite,
              day.evidence.isComplete(in: history.calendar.timeZone), day.maxActiveDurationMs >= 0,
              let next = history.dayOffset(1, from: day.date),
              next.timeIntervalSince(history.day(day.date)) == 86_400,
              day.maxActiveDurationMs <= 86_400_000 else { return nil }
        let base = Double(day.maxActiveDurationMs / 60_000) / 12
        var exercise = 0.0
        if day.policy == .baseAndExercise {
            let maximumHR = Double(220 - age)
            let threshold = 0.64 * maximumHR
            var previousEnd = history.day(day.date)
            guard day.segments.allSatisfy({ $0.start.timeIntervalSince1970.isFinite && $0.end.timeIntervalSince1970.isFinite }) else { return nil }
            for segment in day.segments.sorted(by: { $0.start < $1.start }) {
                guard segment.start >= previousEnd, segment.end > segment.start, segment.end <= next,
                      segment.heartRateBPM.isFinite, segment.heartRateBPM > 0 else { return nil }
                let q = 0.3 * (segment.heartRateBPM - threshold) / (maximumHR - threshold) + 0.1
                if q >= 0.1 { exercise += q * segment.end.timeIntervalSince(segment.start) / 60 }
                previousEnd = segment.end
            }
        }
        let total = base + exercise
        guard total.isFinite else { return nil }
        return EnergyActivityLoad(date: history.day(day.date), policy: day.policy, base: base, exercise: exercise, total: total)
    }

    static func rawScore(ratio: Double) -> Double? {
        guard ratio.isFinite else { return nil }
        return ratio >= -2.0 / 3 && ratio <= 8.0 / 3 ? max(0, 100 - 60 * abs(ratio - 1)) : 0
    }

    static func calculate(_ days: [EnergyActivityDay], age: Int?, sex: EnergyProfileSex?, history: EnergyHistory) -> EnergyActivityResult? {
        guard let age = age, let sex = sex, let yesterday = history.dayOffset(-1, from: history.target) else { return nil }
        let eligible = history.activities(days).filter { $0.maxActiveDurationMs > 0 }
        let loads = eligible.compactMap { load($0, age: age, history: history) }
        guard let last = loads.last, last.date == yesterday else { return nil }
        // Use the same chronological nonzero-active-day series for both EMAs, not fabricated zeros on gaps.
        let seed = sex == .female ? 8.95 : 10.45
        let ema7 = loads.reduce(seed) { $0 + (2.0 / 8) * ($1.total - $0) }
        let ema28 = loads.reduce(seed) { $0 + (2.0 / 29) * ($1.total - $0) }
        guard ema28.isFinite, ema28 > 0 else { return nil }
        let r1 = last.total / ema28, r7 = ema7 / ema28
        guard let s1 = rawScore(ratio: r1), let s7 = rawScore(ratio: r7),
              let b1 = EnergyScoreScale.b(s1), let b7 = EnergyScoreScale.b(s7) else { return nil }
        return EnergyActivityResult(value: (b1 + b7) / 2, loads: loads, ema7: ema7, ema28: ema28,
                                    yesterdayRatio: r1, weeklyRatio: r7, yesterdayRawScore: s1, weeklyRawScore: s7)
    }
}
