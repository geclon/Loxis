import Foundation

// No new persistence or retention. Rebuild the bounded history from authorized, complete aggregates.
struct EnergyHistory {
    let target: Date
    let calendar: Calendar

    init?(targetDate: Date, timeZone: TimeZone) {
        guard targetDate.timeIntervalSince1970.isFinite else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let year = calendar.component(.year, from: targetDate)
        guard (1900...2300).contains(year) else { return nil }
        self.calendar = calendar
        target = calendar.startOfDay(for: targetDate)
    }

    func activities(_ observations: [EnergyActivityDay]) -> [EnergyActivityDay] {
        let eligible = observations.filter { $0.evidence.isComplete(in: calendar.timeZone) }
        return unique(eligible, date: { $0.date }, startOffset: -28, endOffset: -1)
    }

    func sleeps(_ observations: [EnergySleepDay]) -> [EnergySleepDay] {
        let eligible = observations.filter { $0.evidence.isComplete(in: calendar.timeZone) }
        return unique(eligible, date: { $0.date }, startOffset: -6, endOffset: 0)
    }

    func day(_ date: Date) -> Date { calendar.startOfDay(for: date) }
    func dayOffset(_ count: Int, from date: Date) -> Date? {
        calendar.date(byAdding: .day, value: count, to: day(date))
    }
    func dayGap(from a: Date, to b: Date) -> Int? {
        calendar.dateComponents([.day], from: day(a), to: day(b)).day
    }
    func localHour(_ date: Date) -> Double {
        let clock = calendar.dateComponents([.hour, .minute], from: date)
        return Double(clock.hour ?? 0) + Double(clock.minute ?? 0) / 60
    }

    // Distinct elapsed and wall-clock durations during a DST/zone transition have not been validated
    // for this reserve algorithm. Withhold the reserve rather than guess or stretch the signal.
    func reserveMinutes(from start: Date, to end: Date) -> Double? {
        guard start.timeIntervalSince1970.isFinite, end.timeIntervalSince1970.isFinite,
              end >= start, let days = dayGap(from: start, to: end), days >= 0,
              calendar.timeZone.secondsFromGMT(for: start) == calendar.timeZone.secondsFromGMT(for: end)
        else { return nil }
        let minutes = Double(days) * 1440 + (localHour(end) - localHour(start)) * 60
        return minutes.isFinite && minutes >= -1e-9 ? max(0, minutes) : nil
    }

    private func unique<T: Equatable>(_ items: [T], date: (T) -> Date,
                                      startOffset: Int, endOffset: Int) -> [T] {
        guard let first = dayOffset(startOffset, from: target),
              let last = dayOffset(endOffset, from: target),
              let end = dayOffset(1, from: last) else { return [] }
        var byDay: [Date: T] = [:]
        var conflicts = Set<Date>()
        for item in items {
            let timestamp = date(item)
            guard timestamp.timeIntervalSince1970.isFinite, timestamp >= first, timestamp < end else { continue }
            let key = day(timestamp)
            if let previous = byDay[key], previous != item {
                conflicts.insert(key)
            } else {
                byDay[key] = item
            }
        }
        // Identical sync replay contributes once; incompatible updates are not selected by arrival order.
        return byDay.keys.sorted().compactMap { key in conflicts.contains(key) ? nil : byDay[key] }
    }
}


/// Pure preparation for an explicitly authorized provider of
/// complete local-day activity and sleep aggregates. It consumes identifiers
/// already certified by that provider's consent/provenance ledger; it neither
/// reads HealthKit nor grants access.
enum EnergyAuthorizedHistoryAdapter {
    static let version = "loxis-authorized-history-v1"
    static func prepare(targetDate: Date, captureTimeZone: TimeZone, age: Int, sex: EnergyProfileSex,
                        activities: [EnergyActivityDay], sleeps: [EnergySleepDay],
                        authorizedSessionIDs: Set<String>) -> EnergyScoreInput? {
        guard (1...120).contains(age),
              let history = EnergyHistory(targetDate: targetDate, timeZone: captureTimeZone) else { return nil }
        func eligible(_ evidence: EnergyEvidence) -> Bool {
            evidence.timeZoneIdentifier == captureTimeZone.identifier &&
                evidence.isComplete(in: captureTimeZone) && authorizedSessionIDs.contains(evidence.sessionID)
        }
        func fullLocalDay(_ date: Date) -> Bool {
            guard date == history.day(date),
                  let next = history.dayOffset(1, from: date) else { return false }
            // This reference implementation has no validated 23/25 h-day
            // semantics. No guessing a zone or stretching an observed day.
            return next.timeIntervalSince(date) == 86_400
        }
        // Replayed identical rows are safe; contradictory/day-mixed records
        // remain rejected by EnergyHistory's unique day mapping.
        guard activities.allSatisfy({ eligible($0.evidence) && fullLocalDay($0.date) }),
              sleeps.allSatisfy({ day in
                  guard eligible(day.evidence), fullLocalDay(day.date),
                        day.episodes.filter({ !$0.isNap }).count == 1,
                        let hr = day.sleepingHR, let hrv = day.sleepingHRV,
                        eligible(hr.evidence), eligible(hrv.evidence),
                        hr.evidence.sessionID == day.evidence.sessionID,
                        hrv.evidence.sessionID == day.evidence.sessionID else { return false }
                  return hr.valid(.sleepingHeartRateBPM, in: captureTimeZone) &&
                      hrv.valid(.sleepingHRVMeasuredMilliseconds, in: captureTimeZone)
              }) else { return nil }
        let a = history.activities(activities), n = history.sleeps(sleeps)
        guard a.count == 28, n.count == 7,
              a.map(\.date) == (-28 ... -1).compactMap({ history.dayOffset($0, from: history.target) }),
              n.map(\.date) == (-6 ... 0).compactMap({ history.dayOffset($0, from: history.target) }),
              let firstActivity = a.first, let firstNight = n.first,
              a.allSatisfy({ $0.evidence.source == firstActivity.evidence.source &&
                  $0.evidence.adapterVersion == firstActivity.evidence.adapterVersion && $0.policy == firstActivity.policy }),
              n.allSatisfy({ $0.evidence.source == firstNight.evidence.source &&
                  $0.evidence.adapterVersion == firstNight.evidence.adapterVersion &&
                  $0.sleepingHR?.evidence.source == firstNight.sleepingHR?.evidence.source &&
                  $0.sleepingHR?.evidence.adapterVersion == firstNight.sleepingHR?.evidence.adapterVersion &&
                  $0.sleepingHRV?.evidence.source == firstNight.sleepingHRV?.evidence.source &&
                  $0.sleepingHRV?.evidence.adapterVersion == firstNight.sleepingHRV?.evidence.adapterVersion })
        else { return nil }
        // A completed but genuinely inactive day is a real zero; a missing
        // day or unknown exercise contribution is never inferred. The engine
        // itself validates exercise segments, sleep episode boundaries and
        // the reference-required nonzero yesterday before returning a score.
        return EnergyScoreInput(targetDate: history.target, timeZone: captureTimeZone,
            age: age, sex: sex, activityDays: a, sleepDays: n, usesViewerTimeZone: false)
    }
}
