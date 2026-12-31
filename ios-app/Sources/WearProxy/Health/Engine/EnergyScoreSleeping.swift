import Foundation

enum EnergyScoreSleeping {
    static func rawHR(ratio r: Double) -> Double? {
        guard r.isFinite else { return nil }
        switch r {
        case 0.1..<0.9: return 100 * r - 10
        case 0.9..<0.95: return 190 - 100 * r
        case 0.95..<1.1: return 285 - 200 * r
        case 1.1..<1.75: return 175 - 100 * r
        default: return 0
        }
    }

    static func rawHRV(ratio r: Double) -> Double? {
        guard r.isFinite else { return nil }
        if r >= 0.75 && r < 1 { return 400 * r - 300 }
        if r >= 1 && r <= Double(Float(1.66666663)) { return max(0, 250 - 150 * r) }
        return 0
    }

    static func hrPrior(age: Int, sex: EnergyProfileSex) -> Double? {
        guard (1...120).contains(age) else { return nil }
        if sex == .female { return age < 40 ? 77.5 : age < 60 ? 74.5 : 73.5 }
        return age < 60 ? 72 : 70.5
    }

    static func hrvPrior(age: Int, sex: EnergyProfileSex) -> Double? {
        guard (1...120).contains(age) else { return nil }
        let index = age < 35 ? 0 : age < 45 ? 1 : age < 55 ? 2 : age < 65 ? 3 : 4
        let priors = sex == .female ? [3.76, 3.57, 3.27, 3.06, 2.95] : [3.68, 3.47, 3.14, 2.99, 2.95]
        return priors[index]
    }

    static func hr(_ days: [EnergySleepDay], age: Int?, sex: EnergyProfileSex?, history: EnergyHistory) -> EnergySleepingResult? {
        guard let values = measurements(days, key: \.sleepingHR, statistic: .sleepingHeartRateBPM, history: history),
              let target = values.last else { return nil }
        let baseline: Double
        if values.count == 1 {
            guard let age = age, let sex = sex, let prior = hrPrior(age: age, sex: sex) else { return nil }
            baseline = (0.75 * prior + target) / 2
        } else {
            baseline = values.reduce(0, +) / Double(values.count)
        }
        guard baseline.isFinite, baseline > 0, let raw = rawHR(ratio: target / baseline),
              let score = EnergyScoreScale.b(raw) else { return nil }
        return EnergySleepingResult(value: score, target: target, baseline: baseline, baselineLog: nil,
                                    baselineDays: values.count, ratio: target / baseline, rawScore: raw,
                                    penalty: 0, optimalRange: (0.9 * baseline)...(0.975 * baseline))
    }

    static func hrv(_ days: [EnergySleepDay], age: Int?, sex: EnergyProfileSex?, history: EnergyHistory) -> EnergySleepingResult? {
        guard let values = measurements(days, key: \.sleepingHRV, statistic: .sleepingHRVMeasuredMilliseconds, history: history),
              let target = values.last else { return nil }
        let baselineLog: Double
        if values.count == 1 {
            guard let age = age, let sex = sex, let prior = hrvPrior(age: age, sex: sex) else { return nil }
            baselineLog = (log(target) + prior) / 2
        } else {
            baselineLog = values.reduce(0) { $0 + log($1) } / Double(values.count)
        }
        let baseline = exp(baselineLog)
        guard baselineLog.isFinite, baselineLog != 0, baseline.isFinite, baseline > 0,
              let raw = rawHRV(ratio: log(target) / baselineLog) else { return nil }
        // Exactly one eligible observation per local day; >1 therefore proves a previous day.
        let penalty = values.count > 1 && baselineLog < log(19.0) ? 20.0 : 0
        guard let score = EnergyScoreScale.b(max(raw - penalty, 0)) else { return nil }
        let a = exp(0.975 * baselineLog), b = exp(1.0666667 * baselineLog)
        guard a.isFinite, b.isFinite else { return nil }
        return EnergySleepingResult(value: score, target: target, baseline: baseline, baselineLog: baselineLog,
                                    baselineDays: values.count, ratio: log(target) / baselineLog, rawScore: raw,
                                    penalty: penalty, optimalRange: min(a, b)...max(a, b))
    }

    private static func measurements(_ days: [EnergySleepDay], key: KeyPath<EnergySleepDay, EnergyMeasuredValue?>,
                                     statistic: EnergyStatistic, history: EnergyHistory) -> [Double]? {
        let eligible = history.sleeps(days)
        guard let today = eligible.last, history.day(today.date) == history.target,
              let target = today[keyPath: key], target.valid(statistic, in: history.calendar.timeZone),
              target.evidence.sessionID == today.evidence.sessionID else { return nil }
        return eligible.compactMap { day in
            guard let observation = day[keyPath: key], observation.valid(statistic, in: history.calendar.timeZone),
                  observation.evidence.sessionID == day.evidence.sessionID,
                  observation.evidence.source == target.evidence.source,
                  observation.evidence.adapterVersion == target.evidence.adapterVersion else { return nil }
            return observation.value
        }
    }
}

enum EnergyScoreTemperature {
    static func rawScore(ratio r: Double) -> Double? {
        guard r.isFinite else { return nil }
        if r >= 0.8 && r <= 1 { return 495 * r - 395 }
        if r > 1 && r <= Double(Float(1.1594202518)) { return max(0, 721 - 621 * r) }
        return 0
    }

    static func calculate(_ input: EnergyTemperatureInput?, timeZone: TimeZone) -> EnergyTemperatureResult? {
        guard let input = input else { return nil }
        let observed = input.measuredMeanCelsius, baseline = input.personalBaselineCelsius
        guard observed.valid(.skinTemperatureCelsius, in: timeZone), baseline.valid(.skinTemperatureCelsius, in: timeZone),
              (20...42).contains(observed.value), (20...42).contains(baseline.value),
              observed.evidence.source == baseline.evidence.source,
              observed.evidence.adapterVersion == baseline.evidence.adapterVersion else { return nil }
        let ratio = observed.value / baseline.value
        guard let raw = rawScore(ratio: ratio), let value = roundedScore(raw: raw) else { return nil }
        let outer = reference(rawScore: 1, baseline: baseline.value, bounds: 20...42, inner: false)
        let optimal = outer.flatMap { range -> ClosedRange<Double>? in
            guard range.upperBound - range.lowerBound >= 0.03 else { return nil }
            return reference(rawScore: 90, baseline: baseline.value,
                             bounds: (range.lowerBound + 0.01)...(range.upperBound - 0.01), inner: true)
        }
        return EnergyTemperatureResult(value: value, ratio: ratio,
                                       rawScore: raw, outerRange: outer, optimalRange: optimal)
    }

    static func roundedScore(raw: Double) -> Double? {
        EnergyScoreScale.b(raw).map { ($0 * 10).rounded(.toNearestOrEven) / 10 }
    }

    // Preserve the defined inverse and rounding; never expose out-of-bounds or inverted ranges.
    static func reference(rawScore: Double, baseline: Double, bounds: ClosedRange<Double>, inner: Bool) -> ClosedRange<Double>? {
        guard rawScore.isFinite, (0...100).contains(rawScore), baseline.isFinite, baseline > 0,
              bounds.upperBound - bounds.lowerBound >= 0.01 else { return nil }
        func clamp(_ x: Double, _ minValue: Double, _ maxValue: Double) -> Double { min(max(x, minValue), maxValue) }
        let low = max(bounds.lowerBound, clamp((rawScore + 395) * baseline / 495, 20, 42))
        let high = min(bounds.upperBound, clamp((721 - rawScore) * baseline / 621, 20, 42))
        let rule: FloatingPointRoundingRule = inner ? .down : .toNearestOrEven
        let roundedLow = (low * 10).rounded(rule) / 10
        let roundedHigh = (max(high, low + 0.01) * 10).rounded(rule) / 10
        let l = clamp(roundedLow, bounds.lowerBound, bounds.upperBound - 0.01)
        let h = clamp(max(roundedHigh, l + 0.01), l + 0.01, bounds.upperBound)
        return l...h
    }
}
