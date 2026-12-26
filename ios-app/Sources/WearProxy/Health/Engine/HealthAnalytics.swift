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
        if record.kind == "sleepEpoch", (record.values["accSamples"] ?? 0) < 675 { return .unknown }
        guard let variance = record.values["motionVariance"], variance.isFinite, variance >= 0,
              record.endMs - record.startMs >= 30_000 else { return .unknown }
        // Variance of acceleration magnitude in (m/s²)². For display only; not a sleep stage.
        return variance < 0.04 ? .still : .moving
    }
}

enum HealthSleepStage: String, Sendable { case awake, light, deep, rem, unknown }
struct HealthSleepFeatures {
    let recordID: String
    let start: Date
    let end: Date
    let motionVariance: Double?
    let hr: Double?
    let sdnn: Double?
    let rmssd: Double?
    let respiratoryEstimate: Double?
    let wristTemperature: Double?
}
struct HealthSleepStageWindow {
    let recordID: String
    let start: Date
    let end: Date
    let stage: HealthSleepStage
    var isV2 = false
}
protocol HealthSleepStageClassifying {
    func classify(_ windows: [HealthSleepFeatures]) -> [HealthSleepStage]
}
struct HeuristicSleepStageClassifier: HealthSleepStageClassifying {
    func classify(_ windows: [HealthSleepFeatures]) -> [HealthSleepStage] {
        let paired = windows.filter { window in
            guard let hr = window.hr, hr.isFinite, hr > 0, let rmssd = window.rmssd, rmssd.isFinite, rmssd >= 0 else { return false }
            return window.end.timeIntervalSince(window.start) >= 30
        }
        func median(_ values: [Double]) -> Double? {
            let v = values.sorted(); guard !v.isEmpty else { return nil }
            return (v[(v.count-1)/2] + v[v.count/2])/2
        }
        let hrMedian = median(paired.compactMap(\.hr)), rmssdMedian = median(paired.compactMap(\.rmssd))
        return windows.map { window in
            guard window.end.timeIntervalSince(window.start) >= 30, let motion = window.motionVariance, motion.isFinite, motion >= 0, let hr = window.hr, hr.isFinite, hr > 0 else { return .unknown }
            if motion >= 0.04 { return .awake }
            guard paired.count >= 8, let baseHR = hrMedian, let baseRMSSD = rmssdMedian, baseRMSSD > 0, let rmssd = window.rmssd, rmssd.isFinite, rmssd >= 0 else { return .unknown }
            if hr <= 0.9 * baseHR && rmssd >= 1.15 * baseRMSSD { return .deep }
            if hr >= 1.05 * baseHR && rmssd <= 0.9 * baseRMSSD { return .rem }
            return .light
        }
    }
}

struct HealthNightSummary {
    let end: Date
    let windows: [HealthActivityWindow]
    let coverageMinutes: Double
    let minSpO2: Double?
    let medianRMSSDMs: Double?
    let minHR: Double?
    let meanRespiratoryRate: Double?
    let sleepEfficiencyPercent: Double?
    let sleepScore: Int?
    let stageWindows: [HealthSleepStageWindow]
    // Coalesced purely for plotting; independent export decisions use the original windows.
    let chartRuns: [HealthSleepStageWindow]
    let hasV2Capture: Bool
    fileprivate let completeForReadiness: Bool
    fileprivate let pairedValues: [(Date, Double, Double)]
    let meanSpO2: Double?
    let medianSDNNMs: Double?
    let medianWristCelsius: Double?
    let medianHR: Double?
    var wristDeltaCelsius: Double?
    fileprivate let pairedWindows: Int
    fileprivate let pairedMinutes: Double
    fileprivate let pairedSpan: TimeInterval
    fileprivate var usableForBaseline: Bool {
        completeForReadiness && pairedWindows >= 8 && pairedMinutes >= 20 && pairedSpan >= 3 * 3600
    }
}

struct HealthDashboardSummary {
    // Experimental personal-relative index; never a clinical/readiness recommendation.
    let readiness: Int?
    let readinessIsProvisional: Bool
    let baselineNights: Int
    let latestNight: HealthNightSummary?
    let nights: [HealthNightSummary]
}

// Per-dashboard, in-memory cache. Stored health records are immutable by ID. Include payload
// presence because an incomplete transfer can expose only headers until its final row arrives.
// Retain stage outputs only, never raw beat data. The caller replaces this cache every snapshot.
struct HealthV2NightCache {
    private struct Entry {
        let records, markers, withBeats: Set<String>
        let stages: [HealthSleepStageWindow]
    }
    private var entries = [Int64: Entry]()

    mutating func stages(records: [HealthRecord], markers: [HealthRecord], nowMs: Int64? = nil, reusing previous: Self,
                         predict: ([HealthRecord], [HealthRecord]) -> [HealthSleepStageWindow] = {
                             CoreMLSleepStageV2.stages(records: $0, markers: $1)
                         }) -> [HealthSleepStageWindow] {
        let resolved = CoreMLSleepStageV2.resolvedMarkers(records: records, markers: markers, nowMs: nowMs)
        guard let key = records.map(\.startMs).min(), !resolved.isEmpty else { return [] }
        let ids = Set(records.map(\.id)), markerIDs = Set(resolved.map(\.id))
        let withBeats = Set(records.lazy.filter { $0.payloadBase64 != nil }.map(\.id))
        if let hit = previous.entries[key], hit.records == ids, hit.markers == markerIDs, hit.withBeats == withBeats {
            entries[key] = hit
            return hit.stages
        }
        let result = predict(records, resolved)
        if !result.isEmpty {
            entries[key] = Entry(records: ids, markers: markerIDs, withBeats: withBeats, stages: result)
        }
        return result
    }
}

enum HealthAnalytics {
    static func dashboard(records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current,
                          allowMarkerlessRecovery: Bool = true,
                          classifier: any HealthWindowClassifying = MotionWindowClassifier(),
                          stageClassifier: any HealthSleepStageClassifying = CoreMLSleepStageClassifier(),
                          v2Stages: (([HealthRecord], [HealthRecord]) -> [HealthSleepStageWindow])? = nil) -> HealthDashboardSummary {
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
        var markers = [Date: [HealthRecord]]()
        for r in records where ["overnightWindow", "sleepEpoch", "sleepSession"].contains(r.kind) && ["wear","samsung"].contains(r.source) {
            // An explicitly empty V2 epoch is part of the completed transfer, not an observation.
            guard r.quality == "measured" || (r.kind == "sleepEpoch" && r.quality == "unknown"),
                  (try? r.validate()) != nil, r.startMs >= max(0, startMs), r.endMs > r.startMs, r.endMs <= endMs,
                  r.endMs - r.startMs <= (r.kind == "sleepSession" ? 43_200_000 : 300_000), seen.insert(r.id).inserted else { continue }
            let start = Date(timeIntervalSince1970: Double(r.startMs) / 1000)
            if r.kind == "sleepSession" {
                markers[nightKey(start), default: []].append(r)
            } else {
                let key = r.kind == "sleepEpoch" ? r.values["sessionMs"].flatMap { Int64(exactly: $0) } : nil
                let session = key.flatMap { $0 >= startMs && $0 <= r.startMs && r.startMs - $0 < 43_200_000 ? $0 : nil }
                let date = session.map { Date(timeIntervalSince1970: Double($0) / 1000) } ?? start
                groups[nightKey(date), default: []].append(r)
            }
        }

        let keys = Set(groups.keys).union(markers.keys).sorted()
        let markerlessNowMs: Int64? = allowMarkerlessRecovery ? endMs : nil
        let stageRunner: ([HealthRecord], [HealthRecord]) -> [HealthSleepStageWindow] = v2Stages ?? { epochs, marks in
            CoreMLSleepStageV2.stages(records: epochs, markers: marks, nowMs: markerlessNowMs)
        }
        var nights = keys.map { key in
            summarize(groups[key] ?? [], markers: markers[key] ?? [], nowMs: markerlessNowMs, classifier: classifier,
                      stageClassifier: stageClassifier, v2Stages: stageRunner)
        }
        guard let key = keys.last, var latest = nights.last else {
            return .init(readiness: nil, readinessIsProvisional: false, baselineNights: 0, latestNight: nil, nights: [])
        }
        let cutoff = calendar.date(byAdding: .day, value: -14, to: key) ?? key
        let prior = zip(keys.dropLast(), nights.dropLast()).filter { $0.0 >= cutoff && $0.1.usableForBaseline }.map { $0.1 }

        if let temp = latest.medianWristCelsius {
            let priorTemps = prior.compactMap(\.medianWristCelsius)
            if priorTemps.count >= 7, let base = median(priorTemps) { latest.wristDeltaCelsius = temp - base }
        }
        nights[nights.count - 1] = latest
        var readiness: Int?
        let start = latest.windows.first?.start ?? latest.end
        let midpoint = start.addingTimeInterval(latest.end.timeIntervalSince(start) / 2)
        let first = latest.pairedValues.filter { $0.0 < midpoint }, second = latest.pairedValues.filter { $0.0 >= midpoint }
        let baseHR = prior.isEmpty ? (first.count >= 4 ? median(first.map { $0.1 }) : nil) : median(prior.compactMap(\.medianHR))
        let baseSDNN = prior.isEmpty ? (first.count >= 4 ? median(first.map { $0.2 }) : nil) : median(prior.compactMap(\.medianSDNNMs))
        let recentHR = prior.isEmpty ? (second.count >= 4 ? median(second.map { $0.1 }) : nil) : latest.medianHR
        let recentSDNN = prior.isEmpty ? (second.count >= 4 ? median(second.map { $0.2 }) : nil) : latest.medianSDNNMs
        if calendar.isDate(latest.end, inSameDayAs: now), latest.usableForBaseline,
           let hr = recentHR, let sdnn = recentSDNN, let baseHR, let baseSDNN, baseHR > 0, baseSDNN > 0 {
            let hrChange = max(-1.0, min(1.0, (baseHR - hr) / (0.2 * baseHR)))
            let variabilityChange = max(-1.0, min(1.0, (sdnn - baseSDNN) / (0.4 * baseSDNN)))
            readiness = Int((50 + 25 * hrChange + 25 * variabilityChange).rounded())
        }
        return .init(readiness: readiness, readinessIsProvisional: readiness != nil && prior.count < 7, baselineNights: prior.count, latestNight: latest, nights: nights)
    }

    // Readiness is based on measured HR and SDNN, never the model's output. Incomplete
    // transfers may display observations, but never enter the baseline or readiness score.
    private static func completeTransfers(_ capture: [HealthRecord], markers: [HealthRecord], nowMs: Int64? = nil) -> Bool {
        let resolved = CoreMLSleepStageV2.resolvedMarkers(records: capture, markers: markers, nowMs: nowMs)
        let sessions = Dictionary(grouping: capture) { $0.values["sessionMs"] ?? -1 }
        let ends = Dictionary(grouping: resolved, by: \.startMs)
        guard !sessions.isEmpty, sessions.count == ends.count else { return false }
        var lastEnd: Int64 = -1
        for key in ends.keys.sorted() {
            guard let list = ends[key], list.count == 1, let mark = list.first, key >= lastEnd,
                  let epochs = sessions[Double(key)], (60...1440).contains(epochs.count),
                  mark.values["epochs"] == Double(epochs.count),
                  mark.endMs - key == Int64(epochs.count) * 30_000 else { return false }
            for (i, epoch) in epochs.sorted(by: { $0.startMs < $1.startMs }).enumerated() {
                if epoch.startMs != key + Int64(i) * 30_000 || epoch.endMs - epoch.startMs != 30_000 { return false }
            }
            lastEnd = mark.endMs
        }
        return true
    }

    private static func chartRuns(_ stages: [HealthSleepStageWindow]) -> [HealthSleepStageWindow] {
        var runs = [HealthSleepStageWindow]()
        for window in stages {
            if let last = runs.last, last.stage == window.stage, last.isV2 == window.isV2, last.end == window.start {
                runs[runs.count - 1] = .init(recordID: last.recordID, start: last.start, end: window.end,
                                              stage: last.stage, isV2: last.isV2)
            } else {
                runs.append(window)
            }
        }
        return runs
    }

    private static func relevantItems(records: [HealthRecord], markers: [HealthRecord]) -> [HealthRecord] {
        let items = (records + markers).sorted { $0.startMs < $1.startMs }
        guard !items.isEmpty else { return [] }
        var clusters: [(items: [HealthRecord], endMs: Int64)] = []
        for item in items {
            if var cluster = clusters.last, item.startMs - cluster.endMs < 90 * 60 * 1000 {
                cluster.items.append(item)
                cluster.endMs = max(cluster.endMs, item.endMs)
                clusters[clusters.count - 1] = cluster
            } else {
                clusters.append(([item], item.endMs))
            }
        }
        let weights = clusters.map { cluster -> Int64 in
            var total: Int64 = 0, start = cluster.items[0].startMs, end = cluster.items[0].endMs
            for item in cluster.items.dropFirst() {
                if item.startMs > end {
                    total += end - start
                    start = item.startMs; end = item.endMs
                } else {
                    end = max(end, item.endMs)
                }
            }
            return total + end - start
        }
        let primaryWeight = weights.max() ?? 0
        let hourMs: Int64 = 60 * 60 * 1000
        var kept: [HealthRecord] = []
        for (cluster, weight) in zip(clusters, weights) {
            if weight == primaryWeight || weight >= hourMs || weight * 2 >= primaryWeight {
                kept.append(contentsOf: cluster.items)
            }
        }
        return kept
    }

    private static func sleepScore(stageWindows: [HealthSleepStageWindow], coverageMinutes: Double,
                                   nightStart: Date) -> Int? {
        var asleep = 0.0, awake = 0.0, deep = 0.0, rem = 0.0
        var firstAsleepStart: Date?
        for window in stageWindows {
            let minutes = max(0, window.end.timeIntervalSince(window.start)) / 60
            switch window.stage {
            case .awake: awake += minutes
            case .deep:
                deep += minutes; asleep += minutes
                if firstAsleepStart == nil || window.start < (firstAsleepStart ?? window.start) { firstAsleepStart = window.start }
            case .rem:
                rem += minutes; asleep += minutes
                if firstAsleepStart == nil || window.start < (firstAsleepStart ?? window.start) { firstAsleepStart = window.start }
            case .light:
                asleep += minutes
                if firstAsleepStart == nil || window.start < (firstAsleepStart ?? window.start) { firstAsleepStart = window.start }
            case .unknown: break
            }
        }
        let classified = asleep + awake
        guard asleep > 0, classified >= 60, classified >= 0.5 * coverageMinutes, let firstAsleepStart else { return nil }
        func durationScore(_ minutes: Double) -> Double {
            if minutes < 420 { return 100 * minutes / 420 }
            if minutes <= 540 { return 100 }
            return max(60, 100 - (minutes - 540) / 6)
        }
        func restorativeScore(_ share: Double, lowerTarget: Double) -> Double {
            if share < lowerTarget { return 100 * share / lowerTarget }
            if share <= 0.25 { return 100 }
            return max(60, 100 - 100 * (share - 0.25))
        }
        let continuity = asleep / classified
        let continuityScore = continuity >= 0.90 ? 100 : max(0, min(100, 100 * (continuity - 0.50) / 0.40))
        let latency = max(0, firstAsleepStart.timeIntervalSince(nightStart) / 60)
        let latencyScore = latency <= 20 ? 100 : max(0, min(100, 100 * (80 - latency) / 60))
        let restorative = (restorativeScore(deep / asleep, lowerTarget: 0.15)
                           + restorativeScore(rem / asleep, lowerTarget: 0.20)) / 2
        let score = 0.40 * durationScore(asleep) + 0.30 * restorative
            + 0.20 * continuityScore + 0.10 * latencyScore
        return min(100, max(0, Int(score.rounded())))
    }

    private static func summarize(_ records: [HealthRecord], markers: [HealthRecord], nowMs: Int64?,
                                  classifier: any HealthWindowClassifying,
                                  stageClassifier: any HealthSleepStageClassifying,
                                  v2Stages: ([HealthRecord], [HealthRecord]) -> [HealthSleepStageWindow]) -> HealthNightSummary {
        let visibleItems = relevantItems(records: records, markers: markers)
        let activeRecords = visibleItems.filter { $0.kind != "sleepSession" }
        let activeMarkers = visibleItems.filter { $0.kind == "sleepSession" }
        var hr = [Double](), sdnn = [Double](), temp = [Double](), oxygen = [Double]()
        var features = [HealthSleepFeatures](), oxygenMin = [Double](), hrMin = [Double](), rmssd = [Double](), respiratory = [Double](), paired = [(Date, Double, Double)]()
        var windows = [HealthActivityWindow](), coverage = 0.0, pairedMinutes = 0.0, pairedCount = 0
        var pairedFirst: Date?, pairedLast: Date?
        var previousEnd: Int64 = -1
        let capture = activeRecords.filter { $0.kind == "sleepEpoch" }
        let hasV2 = !capture.isEmpty || !activeMarkers.isEmpty
        // Keep legacy measured intervals outside V2 observations on mixed nights. Never count
        // both sampling modes for the same interval and never treat empty V2 slots as coverage.
        let observedCapture = capture.filter {
            (($0.values["accSamples"] ?? 0) >= 675 && $0.values["motionVariance"] != nil) || $0.values["hrMedianBpm"] != nil
        }.sorted { $0.startMs < $1.startMs }
        var cursor = 0
        let legacy = activeRecords.filter { $0.kind == "overnightWindow" }.sorted { $0.startMs < $1.startMs }.filter { old in
            while cursor < observedCapture.count && observedCapture[cursor].endMs <= old.startMs { cursor += 1 }
            return cursor == observedCapture.count || observedCapture[cursor].startMs >= old.endMs
        }
        for r in (legacy + observedCapture).sorted(by: { ($0.startMs, $0.endMs, $0.id) < ($1.startMs, $1.endMs, $1.id) }) {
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
                paired.append((start.addingTimeInterval(end.timeIntervalSince(start)/2), heart, variability))
                pairedCount += 1
                pairedMinutes += minutes
                if pairedFirst == nil { pairedFirst = start }
                pairedLast = end
            }
            if let t = field("skinTempCelsius", 0...60) { temp.append(t) }
            if let p = field("spo2Percent", 1...100) { oxygen.append(p) }
            if let v = field("spo2MinPercent", 70...100) ?? field("spo2Percent", 70...100) { oxygenMin.append(v) }
            if let v = field("hrMinBpm", 20...250) { hrMin.append(v) }
            let rm = field("rmssdMs", 0...2000), resp = field("respiratoryEstimatePerMin", 6...24)
            if let rm { rmssd.append(rm) }; if let resp { respiratory.append(resp) }
            if !hasV2 { features.append(.init(recordID: r.id, start: start, end: end, motionVariance: field("motionVariance", 0...Double.greatestFiniteMagnitude), hr: heart, sdnn: variability, rmssd: rm, respiratoryEstimate: resp, wristTemperature: field("skinTempCelsius", 10...45))) }
            let activity = classifier.activity(for: r)
            windows.append(.init(start: start, end: end, activity: activity))
            if r.kind == "overnightWindow" || activity != .unknown || heart != nil { coverage += minutes }
        }
        let lastMs = max(activeRecords.map(\.endMs).max() ?? 0, activeMarkers.map(\.endMs).max() ?? 0)
        let end = Date(timeIntervalSince1970: Double(lastMs) / 1000)
        let classified = features.isEmpty ? [] : stageClassifier.classify(features)
        let legacyStages = features.enumerated().map { index, feature in
            HealthSleepStageWindow(recordID: feature.recordID, start: feature.start, end: feature.end, stage: index < classified.count ? classified[index] : .unknown)
        }
        let effectiveMarkers = CoreMLSleepStageV2.resolvedMarkers(records: capture, markers: activeMarkers, nowMs: nowMs)
        let stageWindows = !hasV2 ? legacyStages : (effectiveMarkers.isEmpty ? [] : v2Stages(capture, effectiveMarkers))
        let observed = stageWindows.filter { $0.stage != .unknown }
        let duration = observed.reduce(0.0) { $0 + $1.end.timeIntervalSince($1.start) }
        let sleeping = observed.filter { $0.stage != .awake }.reduce(0.0) { $0 + $1.end.timeIntervalSince($1.start) }
        let nightStart = [stageWindows.map(\.start).min(), activeRecords.map {
            Date(timeIntervalSince1970: Double($0.startMs) / 1000)
        }.min()].compactMap { $0 }.min() ?? end
        let score = sleepScore(stageWindows: stageWindows, coverageMinutes: coverage, nightStart: nightStart)
        return .init(end: end, windows: windows, coverageMinutes: coverage,
                     minSpO2: oxygenMin.min(), medianRMSSDMs: median(rmssd), minHR: hrMin.min(),
                     meanRespiratoryRate: respiratory.isEmpty ? nil : respiratory.reduce(0,+)/Double(respiratory.count),
                     sleepEfficiencyPercent: duration > 0 ? 100 * sleeping / duration : nil, sleepScore: score, stageWindows: stageWindows,
                     chartRuns: chartRuns(stageWindows), hasV2Capture: hasV2,
                     completeForReadiness: !hasV2 || completeTransfers(capture, markers: effectiveMarkers, nowMs: nowMs), pairedValues: paired,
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
