import Foundation

enum HealthWindowActivity: String { case still, moving, unknown }
struct HealthActivityWindow {
    let start: Date
    let end: Date
    let activity: HealthWindowActivity
}

// Replacement point for a separately evaluated local model. The supplied heuristic measures
// activity only: quiet wakefulness cannot be distinguished from sleep using sparse motion.
protocol HealthWindowClassifying {
    func activity(for record: HealthRecord) -> HealthWindowActivity
}
struct MotionWindowClassifier: HealthWindowClassifying {
    func activity(for record: HealthRecord) -> HealthWindowActivity {
        guard let variance = record.values["motionVariance"], variance.isFinite, variance >= 0,
              record.endMs - record.startMs >= 30_000 else { return .unknown }
        // Variance of acceleration magnitude in (m/s²)². For display only; not a sleep stage.
        return variance < 0.04 ? .still : .moving
    }
}

struct HealthNightSummary {
    let end: Date
    let windows: [HealthActivityWindow]
    let coverageMinutes: Double
    let meanSpO2: Double?
    let medianSDNNMs: Double?
    let medianWristCelsius: Double?
    let medianHR: Double?
    var wristDeltaCelsius: Double?
    fileprivate let pairedWindows: Int
    fileprivate let pairedMinutes: Double
    fileprivate let pairedSpan: TimeInterval
    fileprivate var usableForBaseline: Bool {
        pairedWindows >= 8 && pairedMinutes >= 20 && pairedSpan >= 3 * 3600
    }
}

struct HealthDashboardSummary {
    // Experimental personal-relative index; never a clinical/readiness recommendation.
    let readiness: Int?
    let baselineNights: Int
    let latestNight: HealthNightSummary?
    let nights: [HealthNightSummary]
}

enum HealthAnalytics {
    static func dashboard(records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current,
                          classifier: any HealthWindowClassifying = MotionWindowClassifier()) -> HealthDashboardSummary {
        // Calendar noon splits overnight sessions, without breaking a night at midnight or DST.
        func nightKey(_ date: Date) -> Date {
            let day = calendar.startOfDay(for: date)
            if calendar.component(.hour, from: date) < 12 {
                return calendar.date(byAdding: .day, value: -1, to: day) ?? day
            }
            return day
        }
        let lower = calendar.date(byAdding: .day, value: -16, to: now) ?? now
        let startMs = Int64(lower.timeIntervalSince1970 * 1000), endMs = Int64(now.timeIntervalSince1970 * 1000)
        var seen = Set<String>(), groups = [Date: [HealthRecord]]()
        for r in records where r.kind == "overnightWindow" && ["wear","samsung"].contains(r.source) && r.quality == "measured" {
            guard (try? r.validate()) != nil, r.startMs >= max(0, startMs), r.endMs > r.startMs, r.endMs <= endMs,
                  r.endMs - r.startMs <= 300_000, seen.insert(r.id).inserted else { continue }
            let start = Date(timeIntervalSince1970: Double(r.startMs) / 1000)
            groups[nightKey(start), default: []].append(r)
        }

        let keys = groups.keys.sorted()
        var nights = keys.compactMap { groups[$0].flatMap { summarize($0, classifier: classifier) } }
        guard let key = keys.last, var latest = nights.last else {
            return .init(readiness: nil, baselineNights: 0, latestNight: nil, nights: [])
        }
        let cutoff = calendar.date(byAdding: .day, value: -14, to: key) ?? key
        let prior = zip(keys.dropLast(), nights.dropLast()).filter { $0.0 >= cutoff && $0.1.usableForBaseline }.map { $0.1 }

        if let temp = latest.medianWristCelsius {
            let priorTemps = prior.compactMap(\.medianWristCelsius)
            if priorTemps.count >= 7, let base = median(priorTemps) { latest.wristDeltaCelsius = temp - base }
        }
        nights[nights.count - 1] = latest
        var readiness: Int?
        if calendar.isDate(latest.end, inSameDayAs: now), latest.usableForBaseline, prior.count >= 7,
           let hr = latest.medianHR, let sdnn = latest.medianSDNNMs,
           let baseHR = median(prior.compactMap(\.medianHR)), let baseSDNN = median(prior.compactMap(\.medianSDNNMs)),
           baseHR > 0, baseSDNN > 0 {
            // Neutral is 50 (own recent baseline). No invented sleep duration, stages, breathing,
            // activity load or temperature penalty; missing data is never converted to zero.
            let hrChange = max(-1.0, min(1.0, (baseHR - hr) / (0.2 * baseHR)))
            let variabilityChange = max(-1.0, min(1.0, (sdnn - baseSDNN) / (0.4 * baseSDNN)))
            readiness = Int((50 + 25 * hrChange + 25 * variabilityChange).rounded())
        }
        return .init(readiness: readiness, baselineNights: prior.count, latestNight: latest, nights: nights)
    }

    private static func summarize(_ records: [HealthRecord], classifier: any HealthWindowClassifying) -> HealthNightSummary? {
        var hr = [Double](), sdnn = [Double](), temp = [Double](), oxygen = [Double]()
        var windows = [HealthActivityWindow](), coverage = 0.0, pairedMinutes = 0.0, pairedCount = 0
        var pairedFirst: Date?, pairedLast: Date?
        var previousEnd: Int64 = -1
        for r in records.sorted(by: { ($0.startMs, $0.endMs, $0.id) < ($1.startMs, $1.endMs, $1.id) }) {
            // Do not fill unobserved minutes or count a repeated/overlapping window twice.
            guard r.startMs >= previousEnd else { continue }
            previousEnd = r.endMs
            let start = Date(timeIntervalSince1970: Double(r.startMs) / 1000)
            let end = Date(timeIntervalSince1970: Double(r.endMs) / 1000)
            let minutes = end.timeIntervalSince(start) / 60
            func field(_ key: String, _ range: ClosedRange<Double>) -> Double? {
                guard let v = r.values[key], v.isFinite, range.contains(v) else { return nil }
                return v
            }
            let heart = field("hrMedianBpm", 1...400), variability = field("sdnnMs", 0.001...2000)
            if let heart { hr.append(heart) }
            if let variability { sdnn.append(variability) }
            if let heart, let variability, heart > 0, variability > 0 {
                pairedCount += 1
                pairedMinutes += minutes
                if pairedFirst == nil { pairedFirst = start }
                pairedLast = end
            }
            if let t = field("skinTempCelsius", 0...60) { temp.append(t) }
            if let p = field("spo2Percent", 1...100) { oxygen.append(p) }
            windows.append(.init(start: start, end: end, activity: classifier.activity(for: r)))
            coverage += minutes
        }
        guard let last = windows.last else { return nil }
        return .init(end: last.end, windows: windows, coverageMinutes: coverage,
                     meanSpO2: oxygen.isEmpty ? nil : oxygen.reduce(0, +) / Double(oxygen.count),
                     medianSDNNMs: median(sdnn), medianWristCelsius: median(temp), medianHR: median(hr),
                     wristDeltaCelsius: nil, pairedWindows: pairedCount, pairedMinutes: pairedMinutes,
                     pairedSpan: pairedLast.flatMap { last in pairedFirst.map { last.timeIntervalSince($0) } } ?? 0)
    }

    private static func median(_ values: [Double]) -> Double? {
        guard !values.isEmpty else { return nil }
        let ordered = values.sorted(), mid = ordered.count / 2
        return ordered.count % 2 == 0 ? (ordered[mid - 1] + ordered[mid]) / 2 : ordered[mid]
    }
}
