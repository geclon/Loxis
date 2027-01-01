import Foundation

enum EnergyDashboardAdapter {
    struct Night {
        let end: Date
        let zone: TimeZone?
        let sessionID: String?
        let evidence: EnergySleepDay?
        let ambiguous: Bool
        var incomplete = false
        var missingCompletion = false
        var recordedSignals: EnergyRecordedSignals? = nil
        // Median of actual watch BPM during staged sleep. Compare only with this identical statistic.
        var stagedBPM: Double? = nil
        var boundedObservation: EnergyBoundedObservation? = nil
        var stagedInterval: EnergyRecordedStageInterval? = nil
        // Shared identity for the two original candidates. Only the staged one
        // carries a duration and neither is eligible as a baseline sample.
        var isolatedOwner: Int64? = nil
        var isolatedDuration: EnergyRecordedStageInterval? = nil
    }

    /// Report only what was actually captured, even if the watch cannot prove a full night.
    /// The partition already deduplicates exact replays and checks overlapping sessions.
    /// Never mix partial peer grants or infer sleep/coverage from time between samples.
    static func recordedSignals(session: SleepSessionPartition.Session, authorizedIDs: Set<String>,
                                validatedIDs: Set<String>) -> EnergyRecordedSignals? {
        guard !session.isAmbiguous, session.role == .main || session.role == .legacy,
              !session.epochs.isEmpty, session.markers.count <= 1,
              session.markers.allSatisfy({ authorizedIDs.contains($0.id) }),
              session.epochs.allSatisfy({ $0.source == "wear" && authorizedIDs.contains($0.id) &&
                  validatedIDs.contains($0.id) }) else { return nil }
        var starts = Set<Int64>(), windows = 0, rates: [Double] = []
        // Do not treat two row IDs for the same window as independent samples.
        for row in session.epochs {
            guard starts.insert(row.startMs).inserted else { return nil }
            guard row.quality == "measured" else { continue }
            let hr = row.values["hrMedianBpm"]
            guard row.values["motionVariance"] != nil || hr != nil || row.payloadBase64 != nil
            else { continue }
            windows += 1
            if let hr { rates.append(hr) }
        }
        guard windows > 0 else { return nil }
        // A solitary measurement is not a representative recording median.
        rates.sort()
        let n = rates.count
        let median = n >= 3 ? (rates[(n - 1) / 2] + rates[n / 2]) / 2 : nil
        return .init(windows: windows, medianWindowBPM: median)
    }

    /// A watch need not provide inter-beat intervals to report real BPM. Use the
    /// complete, authorized, already validated capture only for a descriptive overnight index;
    /// never pass this alternative statistic into the full reference or its trend.
    static func stagedBPM(session: SleepSessionPartition.Session, sleep: EnergySleepDay?,
                          stages: [HealthSleepStageWindow]) -> Double? {
        guard session.role == .main, !session.isAmbiguous, let zone = session.zone,
              let sleep, sleep.evidence.isComplete(in: zone), sleep.evidence.timeZoneIdentifier == zone.identifier,
              let main = sleep.episodes.first(where: { !$0.isNap }), session.markers.count == 1,
              session.markers.first?.id == sleep.evidence.sessionID else { return nil }
        let asleep = stages.filter { $0.isV2 && $0.start >= main.start && $0.end <= main.end &&
            [.light, .deep, .rem].contains($0.stage) }
        // Require at least an hour of staged sleep, HR in at least half of its windows,
        // and observations in each third: one spot reading is not a sleeping-HR estimate.
        guard asleep.count >= 120, Set(asleep.map(\.recordID)).count == asleep.count else { return nil }
        let epochs = Dictionary(grouping: session.epochs, by: \.id)
        var rates = [Double](), thirds = Set<Int>()
        let duration = main.end.timeIntervalSince(main.start)
        guard duration > 0 else { return nil }
        for window in asleep {
            guard let rows = epochs[window.recordID], rows.count == 1, let row = rows.first,
                  row.source == "wear", row.quality == "measured",
                  window.start == Date(timeIntervalSince1970: Double(row.startMs) / 1000),
                  window.end == Date(timeIntervalSince1970: Double(row.endMs) / 1000),
                  let value = row.values["hrMedianBpm"], (30...200).contains(value) else { continue }
            rates.append(value)
            thirds.insert(min(2, Int(3 * window.start.timeIntervalSince(main.start) / duration)))
        }
        guard rates.count * 2 >= asleep.count, thirds.count == 3 else { return nil }
        rates.sort()
        return (rates[(rates.count - 1) / 2] + rates[rates.count / 2]) / 2
    }

    static func activityDays(records: [HealthRecord], authorizedIDs: Set<String>, through now: Date) -> [EnergyActivityDay] {
        let endMs = now.timeIntervalSince1970 * 1000
        return records.compactMap { row in
            guard row.kind == "activityDayV1", Double(row.endMs) <= endMs, authorizedIDs.contains(row.id),
                  (try? row.validate()) != nil, let zone = row.timeZoneIdentifier,
                  let duration = row.values["maxActiveDurationMs"].flatMap({ Int64(exactly: $0) }),
                  let span = Int(exactly: row.endMs - row.startMs) else { return nil }
            return .init(date: Date(timeIntervalSince1970: Double(row.startMs) / 1000),
                         maxActiveDurationMs: duration, segments: [], policy: .baseOnly,
                         evidence: .init(sessionID: row.id, source: "wear-verified-activity",
                             adapterVersion: "activityDayV1", observed: span, expected: span,
                             complete: true, timeZoneIdentifier: zone))
        }
    }

    static func days(now: Date, viewerCalendar: Calendar, profile: HealthUserProfile?,
                     nights: [Night], activities: [EnergyActivityDay], historyDays: Int = 7,
                     temperature: (Date, Calendar, Bool) -> EnergyTemperatureInput?) -> [EnergyDashboardDay] {
        let nights = nights.filter { $0.end <= now }
        let latestZone = nights.filter { $0.zone != nil }.max { $0.end < $1.end }?.zone
        let activityZone = activities.max { $0.date < $1.date }?.evidence.timeZoneIdentifier
            .flatMap(TimeZone.init(identifier:))
        var axis = Calendar(identifier: .gregorian)
        axis.timeZone = latestZone ?? activityZone ?? viewerCalendar.timeZone
        let today = axis.startOfDay(for: now)
        let profile = profile.flatMap { $0.valid ? $0 : nil }
        let sex: EnergyProfileSex? = profile.flatMap {
            $0.sex == "female" ? .female : ($0.sex == "male" ? .other : nil)
        }
        // Group by the capture's civil date so travel cannot shift a record to
        // a different day merely because the phone displays a different zone.
        let nightsByDate = Dictionary(grouping: nights) {
            civilDay($0.end, in: $0.zone ?? viewerCalendar.timeZone)
        }
        var result: [EnergyDashboardDay] = []
        for offset in (1 - min(30, max(1, historyDays)))...0 {
            guard let axisDate = axis.date(byAdding: .day, value: offset, to: today) else { continue }
            let key = civilDay(axisDate, in: axis.timeZone)
            let candidates = nightsByDate[key] ?? []
            let target = candidates.count == 1 ? candidates.first : nil
            let ambiguous = candidates.count > 1 || target?.ambiguous == true
            let zone = target?.zone
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = zone ?? (target == nil ? axis.timeZone : viewerCalendar.timeZone)
            guard let date = calendar.date(from: key),
                  let history = EnergyHistory(targetDate: date, timeZone: calendar.timeZone),
                  let firstSleep = history.dayOffset(-6, from: date),
                  let firstActivity = history.dayOffset(-28, from: date),
                  let end = history.dayOffset(1, from: date) else { continue }

            let sleepWindow = nights.compactMap { night -> EnergySleepDay? in
                guard !night.ambiguous, let evidence = night.evidence,
                      night.zone == zone,
                      nightsByDate[civilDay(night.end, in: night.zone ?? viewerCalendar.timeZone)]?.count == 1,
                      evidence.date >= firstSleep, evidence.date < end else { return nil }
                return evidence
            }
            let activityWindow = activities.filter {
                $0.date >= firstActivity && $0.date < date &&
                    $0.evidence.timeZoneIdentifier == calendar.timeZone.identifier
            }
            // Viewer-zone estimates may provide independent factors but do not train
            // the confirmed capture-zone baseline.
            let sleepCount = zone == nil ? 0 : history.sleeps(sleepWindow).count
            let activityCount = history.activities(activityWindow).count
            // An unrelated zone, a replay conflict or an old day cannot establish that
            // usable active-duration history exists for the selected target.
            let hasActivity = activityCount > 0
            var strict: EnergyScoreInput?
            if let zone, let profile, let sex, !ambiguous {
                strict = EnergyAuthorizedHistoryAdapter.prepare(targetDate: date, captureTimeZone: zone,
                    age: profile.age, sex: sex, activities: activityWindow, sleeps: sleepWindow,
                    authorizedSessionIDs: Set((activityWindow.map(\.evidence) + sleepWindow.map(\.evidence)).map(\.sessionID)))
            }
            var input = strict ?? EnergyScoreInput(targetDate: date, timeZone: calendar.timeZone,
                age: profile?.age, sex: sex, activityDays: activityWindow, sleepDays: sleepWindow,
                usesViewerTimeZone: zone == nil, allowsAggregate: false)
            if !ambiguous { input.temperature = temperature(date, calendar, zone != nil) }
            let output = EnergyScoreEngine.calculate(input)
            let displayed = output.value.map { Int($0.rounded()) }
            let estimate: EnergyOvernightEstimate?
            if displayed == nil, !ambiguous, target?.missingCompletion == false, target?.incomplete == false,
               let zone, let targetID = target?.sessionID {
                let completed = Dictionary(grouping: nights.filter {
                    $0.zone == zone && !$0.ambiguous && !$0.incomplete && !$0.missingCompletion && $0.sessionID != nil
                }, by: { $0.sessionID ?? "" })
                estimate = overnightEstimate(sleepDays: sleepWindow, history: history, zone: zone, targetID: targetID,
                                             completed: completed, age: profile?.age, sex: sex)
            } else if displayed == nil, !ambiguous, target?.missingCompletion == true, target?.incomplete == false,
                      let observed = target?.boundedObservation,
                      civilDay(Date(timeIntervalSince1970: Double(observed.endMs) / 1000),
                               in: calendar.timeZone) == key {
                var history: [EnergyBoundedObservation] = []
                for back in 1...6 {
                    guard let previous = calendar.date(byAdding: .day, value: -back, to: date),
                          let prior = nightsByDate[civilDay(previous, in: calendar.timeZone)], prior.count == 1,
                          let night = prior.first, !night.ambiguous, !night.incomplete, night.zone == zone,
                          let sample = night.boundedObservation, sample.method == observed.method,
                          civilDay(Date(timeIntervalSince1970: Double(sample.endMs) / 1000), in: calendar.timeZone) ==
                            civilDay(previous, in: calendar.timeZone) else { break }
                    history.append(sample)
                }
                estimate = observed.estimate(previousNewestFirst: history)
            } else { estimate = nil }
            // No interpolation or population average. Missing dates simply have no
            // sample; ambiguous dates are excluded entirely. Compare only one
            // session per civil day and similarly timed/long observed intervals.
            let intervalEstimate: EnergyOvernightEstimate?
            if displayed == nil, estimate == nil, !ambiguous, let target, !target.incomplete,
               let current = target.stagedInterval,
               civilDay(current.end, in: calendar.timeZone) == key {
                let earlier: [EnergyRecordedStageInterval] = (1...6).compactMap { back in
                    guard let date = calendar.date(byAdding: .day, value: -back, to: date) else { return nil }
                    let previousKey = civilDay(date, in: calendar.timeZone)
                    guard let candidates = nightsByDate[previousKey], candidates.count == 1, let previous = candidates.first,
                          !previous.ambiguous, !previous.incomplete, previous.zone == target.zone,
                          let sample = previous.stagedInterval, civilDay(sample.end, in: calendar.timeZone) == previousKey,
                          abs(current.end.timeIntervalSince(sample.end) - Double(back) * 86_400) <= 4 * 3600
                    else { return nil }
                    return sample
                }
                intervalEstimate = current.estimate(previous: earlier)
            } else if displayed == nil, estimate == nil, !ambiguous, target?.incomplete == false,
                      let sample = target?.boundedObservation,
                      civilDay(Date(timeIntervalSince1970: Double(sample.endMs) / 1000), in: calendar.timeZone) == key,
                      let score = EnergyScoreSleepReserve.durationFactor(sample.stagedSleepMinutes) {
                // A newly bounded interval can show the duration component before
                // there are prior nights for an actual personal HR comparison.
                intervalEstimate = .init(value: Int(score.rounded()), nights: 1, includesHR: false, includesHRV: false,
                    observedCoveragePercent: sample.coveredPercent, recordedSleepMinutes: Int(sample.stagedSleepMinutes.rounded()),
                    chartMethod: "bounded.duration." + sample.method.rawValue)
            } else if displayed == nil, estimate == nil, ambiguous,
                      let owner = candidates.first?.isolatedOwner,
                      candidates.allSatisfy({ $0.isolatedOwner == owner && $0.ambiguous && !$0.incomplete }),
                      candidates.compactMap(\.isolatedDuration).count == 1,
                      let sample = candidates.compactMap(\.isolatedDuration).first,
                      civilDay(sample.end, in: calendar.timeZone) == key {
                intervalEstimate = sample.estimate(previous: [])
            } else { intervalEstimate = nil }
            let availability: EnergyAvailability
            if displayed != nil { availability = .available }
            else if ambiguous { availability = .ambiguousSession }
            else if candidates.isEmpty { availability = .missingEvidence }
            else if target?.missingCompletion == true { availability = .missingCompletion }
            else if target?.incomplete == true { availability = .incompleteCoverage }
            else if !hasActivity { availability = .activityUnsupported }
            else if zone == nil { availability = .missingZone }
            else if sex == nil { availability = .missingProfile }
            else if output.sleepReserve == nil || output.sleepingHR == nil || output.sleepingHRV == nil {
                availability = .incompleteCoverage
            } else if activityCount < 28 || sleepCount < 7 { availability = .buildingBaseline }
            else { availability = .incompleteCoverage }

            let factors = factors(output, availability: availability, hasActivity: hasActivity)
            let delta: Int?
            if let displayed, let previous = result.last, let priorScore = previous.displayedScore,
               let zone, previous.timeZoneIdentifier == zone.identifier,
               calendar.date(byAdding: .day, value: 1, to: previous.id) == date,
               zone.secondsFromGMT(for: previous.id) == zone.secondsFromGMT(for: date) {
                delta = displayed - priorScore
            } else { delta = nil }

            result.append(.init(id: date, timeZoneIdentifier: zone?.identifier, result: output,
                displayedScore: displayed, delta: delta, tier: displayed.map { EnergyTier(score: Double($0)) },
                factors: factors, insight: insight(availability, factors: factors), availability: availability,
                activityDays: activityCount, sleepNights: sleepCount, sleepSessionID: target?.sessionID,
                recordedSignals: ambiguous ? nil : target?.recordedSignals, overnightEstimate: estimate,
                recordedIntervalEstimate: intervalEstimate))
        }
        return result
    }

    /// Reuse the reference *component* scales, not its aggregate. Three consecutive complete
    /// nights (including today) avoid one-day demographic priors. This UI-only, nonvalidated
    /// sub-index cannot claim unmeasured daytime activity, temperature, or a nap bonus.
    private static func overnightEstimate(sleepDays: [EnergySleepDay], history: EnergyHistory,
                                          zone: TimeZone, targetID: String, completed: [String: [Night]],
                                          age: Int?, sex: EnergyProfileSex?) -> EnergyOvernightEstimate? {
        let candidates = history.sleeps(sleepDays)
        guard let target = candidates.last, target.evidence.sessionID == targetID,
              target.date == history.target else { return nil }
        // A missing or unverifiable older night ends the recent baseline rather than
        // contaminating it. Walk backwards only through contiguous matching nights.
        var suffix: [EnergySleepDay] = []
        var expected = history.target
        for day in candidates.reversed() {
            guard day.date == expected, completed[day.evidence.sessionID]?.count == 1,
                  day.evidence.timeZoneIdentifier == zone.identifier, day.evidence.isComplete(in: zone),
                  day.evidence.source == target.evidence.source, day.evidence.adapterVersion == target.evidence.adapterVersion,
                  day.episodes.filter({ !$0.isNap }).count == 1,
                  history.dayOffset(1, from: day.date)?.timeIntervalSince(day.date) == 86_400,
                  let previous = history.dayOffset(-1, from: day.date) else { break }
            suffix.append(day)
            expected = previous
        }
        let nights = Array(suffix.reversed())
        guard nights.count >= 3 else { return nil }
        // Recalculate from the eligible suffix; the full/reference result and its
        // factors retain exactly the history they used before.
        let result = EnergyScoreEngine.calculate(EnergyScoreInput(targetDate: history.target, timeZone: zone,
            age: age, sex: sex, sleepDays: nights, usesViewerTimeZone: false, allowsAggregate: false))
        guard !result.usesViewerTimeZone,
              let sleep = result.sleepReserve, sleep.baselineDays == nights.count,
              let sleepRaw = EnergyScoreScale.d(sleep.value) else { return nil }
        let stagedRates = completed.compactMapValues { entries in
            entries.count == 1 ? entries.first?.stagedBPM : nil
        }
        func eligible(_ factor: EnergySleepingResult?, key: KeyPath<EnergySleepDay, EnergyMeasuredValue?>,
                      statistic: EnergyStatistic) -> Double? {
            guard let factor, factor.baselineDays >= 3, let current = target[keyPath: key] else { return nil }
            let observations = nights.compactMap { day -> EnergyMeasuredValue? in
                guard let v = day[keyPath: key] else { return nil }
                return v.evidence.sessionID == day.evidence.sessionID && v.evidence.timeZoneIdentifier == zone.identifier &&
                    v.evidence.source == current.evidence.source && v.evidence.adapterVersion == current.evidence.adapterVersion &&
                    v.valid(statistic, in: zone) ? v : nil
            }
            guard observations.count == factor.baselineDays, observations.last == current else { return nil }
            return EnergyScoreScale.d(factor.value)
        }
        var usedStagedBPM = false
        var hr = eligible(result.sleepingHR, key: \.sleepingHR, statistic: .sleepingHeartRateBPM)
        if hr == nil, let current = stagedRates[targetID] {
            let values = nights.compactMap { stagedRates[$0.evidence.sessionID] }
            if values.count >= 3, values.allSatisfy({ (30...200).contains($0) }) {
                let baseline = values.reduce(0, +) / Double(values.count)
                if let raw = EnergyScoreSleeping.rawHR(ratio: current / baseline) {
                    hr = EnergyScoreScale.b(raw).flatMap(EnergyScoreScale.d)
                    usedStagedBPM = hr != nil
                }
            }
        }
        let hrv = eligible(result.sleepingHRV, key: \.sleepingHRV, statistic: .sleepingHRVMeasuredMilliseconds)
        guard hr != nil || hrv != nil else { return nil }
        var weight = 37.0, weighted = 37 * sleepRaw
        if let hr { weighted += 31 * hr; weight += 31 }
        if let hrv { weighted += 13 * hrv; weight += 13 }
        let raw = weighted / weight
        guard let value = EnergyScoreScale.b(min(100, raw)) else { return nil }
        return .init(value: Int(value.rounded()), nights: nights.count, includesHR: hr != nil, includesHRV: hrv != nil,
                     chartMethod: usedStagedBPM ? "complete.stagedBPM" : "complete")
    }

    private static func civilDay(_ date: Date, in zone: TimeZone) -> DateComponents {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar.dateComponents([.year, .month, .day], from: date)
    }

    private static func factors(_ result: EnergyScoreResult, availability: EnergyAvailability,
                                hasActivity: Bool) -> [EnergyFactorRow] {
        let sleep = result.sleepReserve?.factors
        let partial: [EnergyFactorID: Double?] = [
            .duration: sleep?.durationScore, .consistency: sleep?.balanceScore, .timing: sleep?.timingScore,
            .activity: result.activity?.value, .hr: result.sleepingHR?.value, .hrv: result.sleepingHRV?.value,
            .temperature: result.temperature?.value
        ]
        let scores = partial.compactMapValues { $0 }
        return EnergyFactorID.allCases.map { factor in
            let score = scores[factor]
            let reason: EnergyAvailability
            if score != nil { reason = .available }
            else if factor == .regularity { reason = .unsupportedFactor }
            else if factor == .activity && !hasActivity { reason = .activityUnsupported }
            else if availability == .ambiguousSession && factor != .activity { reason = .ambiguousSession }
            else if factor == .consistency && result.sleepReserve != nil { reason = .buildingBaseline }
            else if factor == .activity && availability == .missingProfile { reason = .missingProfile }
            else if factor == .activity && availability == .missingZone { reason = .missingZone }
            else if availability == .buildingBaseline { reason = .buildingBaseline }
            else if factor == .temperature { reason = .missingEvidence }
            else { reason = availability == .missingEvidence ? .missingEvidence : .incompleteCoverage }
            return .init(id: factor, score: score, tier: score.map(EnergyTier.init(score:)), availability: reason)
        }
    }

    private static func insight(_ availability: EnergyAvailability, factors: [EnergyFactorRow]) -> EnergyInsight? {
        if availability == .available {
            let kinds: [EnergyFactorID: EnergyInsightKind] = [.duration: .duration, .consistency: .consistency, .hr: .hr, .hrv: .hrv]
            guard let factor = factors.filter({ $0.score != nil && kinds[$0.id] != nil })
                .min(by: { ($0.score ?? 100) < ($1.score ?? 100) }), let kind = kinds[factor.id] else { return nil }
            return .init(kind: kind, factorID: factor.id)
        }
        let kind = EnergyInsightKind(rawValue: availability.rawValue)
        return kind.map { .init(kind: $0, factorID: $0 == .activityUnsupported ? .activity : nil) }
    }
}
