import Foundation

struct EnergyScoreMix: Sendable {
    let raw: Double
    let initial: Double
    let bonusScores: [Double] // Cumulative displayed scores after each ordered delta.
    let value: Double
}

enum EnergyScoreEngine {
    // Wellness estimate using confirmed numeric kernels; not a clinical or vendor-validated equivalence claim.
    static let algorithmVersion = "loxis-energy-v1"

    static func mix(activity: Double?, sleepingHR: Double?, sleepingHRV: Double?, sleepReserve: Double?,
                    temperature: Double?, orderedNapDeltas: [Double]) -> EnergyScoreMix? {
        guard let a = activity.flatMap(EnergyScoreScale.d), let h = sleepingHR.flatMap(EnergyScoreScale.d),
              let hv = sleepingHRV.flatMap(EnergyScoreScale.d), let s = sleepReserve.flatMap(EnergyScoreScale.d),
              orderedNapDeltas.allSatisfy({ $0.isFinite }) else { return nil }
        let weighted: Double
        if let temperature = temperature {
            guard let t = EnergyScoreScale.d(temperature) else { return nil }
            weighted = 0.17 * a + 0.27 * h + 0.12 * hv + 0.33 * s + 0.11 * t
        } else {
            weighted = 0.19 * a + 0.31 * h + 0.13 * hv + 0.37 * s
        }
        // Valid mapped components cannot mathematically exceed 100; avoid a binary round-off overflow.
        let raw = min(weighted, 100)
        guard let initial = EnergyScoreScale.b(raw) else { return nil }
        var score = initial
        var bonuses: [Double] = []
        for delta in orderedNapDeltas {
            let x = min(max(delta, 0), 10)
            let bonus = min(max((1 - exp(-0.5 * x)) * 5 * log10(101 - score), 0), 10)
            score = min(100, score + bonus)
            bonuses.append(score)
        }
        return EnergyScoreMix(raw: raw, initial: initial, bonusScores: bonuses, value: score)
    }

    static func calculate(_ input: EnergyScoreInput) -> EnergyScoreResult {
        let history = EnergyHistory(targetDate: input.targetDate, timeZone: input.timeZone)
        let activity = history.flatMap { EnergyScoreActivity.calculate(input.activityDays, age: input.age, sex: input.sex, history: $0) }
        let hr = history.flatMap { EnergyScoreSleeping.hr(input.sleepDays, age: input.age, sex: input.sex, history: $0) }
        let hrv = history.flatMap { EnergyScoreSleeping.hrv(input.sleepDays, age: input.age, sex: input.sex, history: $0) }
        let sleep = history.flatMap { EnergyScoreSleepReserve.calculate(input.sleepDays, history: $0) }
        let temperature = history.flatMap { history -> EnergyTemperatureResult? in
            guard let measurement = input.temperature,
                  let target = history.sleeps(input.sleepDays).last, history.day(target.date) == history.target,
                  measurement.measuredMeanCelsius.evidence.sessionID == target.evidence.sessionID else { return nil }
            return EnergyScoreTemperature.calculate(measurement, timeZone: history.calendar.timeZone)
        }
        var reasons: [EnergyUnavailableReason] = []
        if input.age.map({ (1...120).contains($0) }) != true || input.sex == nil { reasons.append(.profileUnavailable) }
        if activity == nil { reasons.append(.activityUnavailable) }
        if hr == nil { reasons.append(.sleepingHRUnavailable) }
        if hrv == nil { reasons.append(.sleepingHRVUnavailable) }
        if sleep == nil { reasons.append(.sleepReserveUnavailable) }
        if temperature == nil { reasons.append(.temperatureUnavailable) }
        var evidence: [EnergyEvidence] = []
        func add(_ observation: EnergyEvidence) {
            if !evidence.contains(observation) { evidence.append(observation) }
        }
        if let history = history {
            if let activity = activity {
                let usedDays = Set(activity.loads.map(\.date))
                for day in history.activities(input.activityDays) where usedDays.contains(history.day(day.date)) {
                    add(day.evidence)
                }
            }
            if sleep != nil || hr != nil || hrv != nil {
                let nights = history.sleeps(input.sleepDays)
                let target = nights.last
                for day in nights {
                    if sleep != nil && !day.episodes.isEmpty { add(day.evidence) }
                    if hr != nil, let value = day.sleepingHR, let targetValue = target?.sleepingHR,
                       value.valid(.sleepingHeartRateBPM, in: input.timeZone), value.evidence.sessionID == day.evidence.sessionID,
                       value.evidence.source == targetValue.evidence.source, value.evidence.adapterVersion == targetValue.evidence.adapterVersion {
                        add(day.evidence); add(value.evidence)
                    }
                    if hrv != nil, let value = day.sleepingHRV, let targetValue = target?.sleepingHRV,
                       value.valid(.sleepingHRVMeasuredMilliseconds, in: input.timeZone), value.evidence.sessionID == day.evidence.sessionID,
                       value.evidence.source == targetValue.evidence.source, value.evidence.adapterVersion == targetValue.evidence.adapterVersion {
                        add(day.evidence); add(value.evidence)
                    }
                }
            }
            if temperature != nil, let measurements = input.temperature {
                add(measurements.measuredMeanCelsius.evidence)
                add(measurements.personalBaselineCelsius.evidence)
            }
        }
        // Local-day attribution and reserve timing need the actual capture
        // zone. Missing provenance is a viewer-zone estimate even when every
        // numeric component happens to be present; never emit an aggregate
        // as though those observations were authoritatively zoned.
        let viewerEstimate = input.usesViewerTimeZone || evidence.contains { $0.timeZoneIdentifier == nil }
        let mixed = viewerEstimate || !input.allowsAggregate ? nil : mix(activity: activity?.value, sleepingHR: hr?.value, sleepingHRV: hrv?.value,
                        sleepReserve: sleep?.value, temperature: temperature?.value, orderedNapDeltas: sleep?.orderedNapDeltas ?? [])
        return EnergyScoreResult(targetDate: history?.target ?? input.targetDate, timeZoneIdentifier: input.timeZone.identifier,
                                 usesViewerTimeZone: viewerEstimate, activity: activity, sleepingHR: hr, sleepingHRV: hrv, sleepReserve: sleep,
                                 temperature: temperature, rawMix: mixed?.raw, initialScore: mixed?.initial,
                                 bonusScores: mixed?.bonusScores ?? [], value: mixed?.value,
                                 unavailableReasons: reasons, evidence: evidence)
    }
}
