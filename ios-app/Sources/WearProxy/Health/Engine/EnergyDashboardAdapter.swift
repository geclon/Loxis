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
            let hasActivity = activities.contains {
                guard let id = $0.evidence.timeZoneIdentifier, let captureZone = TimeZone(identifier: id) else { return false }
                var capture = Calendar(identifier: .gregorian)
                capture.timeZone = captureZone
                guard let completed = capture.date(byAdding: .day, value: 1, to: $0.date), completed <= now else { return false }
                return completed <= date || civilDay(completed, in: captureZone) == key
            }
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
                activityDays: activityCount, sleepNights: sleepCount, sleepSessionID: target?.sessionID))
        }
        return result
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
