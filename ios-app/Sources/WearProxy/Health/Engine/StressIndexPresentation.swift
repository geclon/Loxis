import Foundation

/// Presentation of the watch's relative wellness estimate, not a stress diagnosis.
/// V2's index is already calculated on the watch; never reconstruct it from partial inputs.
struct StressIndexPresentation {
    enum Method: Equatable {
        case pairedV2
        case legacyRMSSD

        var caption: String {
            switch self {
            case .pairedV2: return LoxisL10n.tr("health.feature.stress_hr_hrv")
            case .legacyRMSSD: return LoxisL10n.tr("health.feature.stress_legacy_rmssd")
            }
        }
        var trendUnit: String {
            switch self {
            case .pairedV2: return LoxisL10n.tr("health.stress.trend.paired")
            case .legacyRMSSD: return LoxisL10n.tr("health.stress.trend.legacy")
            }
        }
    }

    enum Status: Equatable {
        case scored(Int)
        case buildingBaseline(Int)
        case noReliablePair
        case noBaseline
        case automaticHRV
        case invalid
    }

    let method: Method
    let status: Status
    let rmssdMs: Double?
    let sdnnMs: Double?
    let ibiMeanBpm: Double?
    let baselineCount: Int?
    let source: String
    let quality: String
    let declaresAutomatic: Bool

    static let minimumSessions = 7
    private static let automaticKey = "stressAutomaticHrvOnly"
    private static let v2Keys = ["stressIndexV2", "stressBaselinePairs", "stressIbiMeanBpm"]

    init(_ record: HealthRecord) {
        let values = record.values
        source = record.source
        quality = record.quality
        let sensorSource = record.kind == "stress" && ["wear", "samsung"].contains(record.source)
        let auto = values[Self.automaticKey] != nil
        declaresAutomatic = auto
        let hasV2 = auto || Self.v2Keys.contains { values[$0] != nil }
        method = hasV2 ? .pairedV2 : .legacyRMSSD
        let rmssd = sensorSource ? Self.bounded(values["rmssdMs"], 0...1700) : nil
        rmssdMs = rmssd
        sdnnMs = sensorSource ? Self.bounded(values["sdnnMs"], 0...1700) : nil
        let pulse = hasV2 && sensorSource ? Self.bounded(values["stressIbiMeanBpm"], 30...200) : nil
        ibiMeanBpm = pulse
        let countKey = hasV2 ? "stressBaselinePairs" : "baselineSessions"
        let count = sensorSource ? Self.integer(values[countKey], 0...30) : nil
        baselineCount = count

        guard sensorSource else { status = .invalid; return }
        if auto {
            // Continuous background collection is HRV only. Even a partially declared or
            // contradictory automatic record must never enter a manual or legacy index.
            guard values[Self.automaticKey] == 1, record.quality == "unknown",
                  values["stressIndexV2"] == nil, values["stressIbiMeanBpm"] == nil,
                  values["variabilityRelativePercent"] == nil, count == 0,
                  values["baselineSessions"] == 0, record.payloadBase64 == nil,
                  (values["rmssdMs"] == nil || rmssd != nil),
                  (values["sdnnMs"] == nil || sdnnMs != nil), rmssd != nil || sdnnMs != nil else {
                status = .invalid; return
            }
            status = .automaticHRV
            return
        }
        if hasV2 {
            // Mirror the watch's quality-qualified session span; do not promote a spot reading.
            let validSpan = record.startMs >= 0 && record.endMs >= record.startMs &&
                (20_000...120_000).contains(record.endMs - record.startMs) && record.payloadBase64 == nil
            // A partial, malformed or mismatched V2 declaration cannot turn into a legacy score.
            guard let count, values["stressIbiMeanBpm"] == nil || pulse != nil else {
                status = .invalid; return
            }
            if let declared = values["stressIndexV2"] {
                guard let score = Self.integer(declared, 0...100), score % 5 == 0,
                      count >= Self.minimumSessions, record.quality == "estimated",
                      let rmssd, rmssd > 0, pulse != nil, validSpan else {
                    status = .invalid; return
                }
                status = .scored(score)
            } else {
                guard record.quality == "unknown" else { status = .invalid; return }
                if let rmssd, rmssd > 0, pulse != nil, validSpan, count < Self.minimumSessions {
                    status = .buildingBaseline(count)
                } else {
                    status = .noReliablePair
                }
            }
        } else {
            guard let rmssd, rmssd > 0 else { status = .noReliablePair; return }
            if let delta = values["variabilityRelativePercent"] {
                guard delta.isFinite, delta > -100, let count, count >= Self.minimumSessions,
                      record.quality == "estimated" else { status = .invalid; return }
                // Legacy display only: 100 / (1 + current RMSSD / historical median).
                // Round once, to five-point steps; the result is strictly bounded by the formula.
                let ratio = 1 + delta / 100
                let steps = (20 / (1 + ratio)).rounded()
                status = .scored(5 * Int(steps))
            } else if let count, count < Self.minimumSessions {
                status = .buildingBaseline(count)
            } else {
                status = .noBaseline
            }
        }
    }

    private static func bounded(_ value: Double?, _ range: ClosedRange<Double>) -> Double? {
        guard let value, value.isFinite, range.contains(value) else { return nil }
        return value
    }

    private static func integer(_ value: Double?, _ range: ClosedRange<Double>) -> Int? {
        guard let value = bounded(value, range), value.rounded() == value else { return nil }
        return Int(value)
    }

    var score: Int? {
        if case .scored(let score) = status { return score }
        return nil
    }

    static func zone(for score: Int) -> String {
        // Relative zones, not medical severity categories. A personal median maps near 50.
        switch score {
        case 0...20: return LoxisL10n.tr("health.feature.stress_much_lower")
        case 21...40: return LoxisL10n.tr("health.feature.stress_lower")
        case 41...60: return LoxisL10n.tr("health.feature.stress_near_baseline")
        default: return LoxisL10n.tr("health.feature.stress_higher")
        }
    }

    private static func number(_ value: Double) -> String {
        value.formatted(.number.precision(.fractionLength(0...1)))
    }

    var valueText: String {
        if status == .automaticHRV {
            if let rmssdMs { return Self.number(rmssdMs) + " " + LoxisL10n.tr("health.unit.ms") + " RMSSD" }
            if let sdnnMs { return Self.number(sdnnMs) + " " + LoxisL10n.tr("health.unit.ms") + " SDNN" }
        }
        return score.map { "≈\($0)/100" } ?? LoxisL10n.tr("health.feature.stress_no_estimate")
    }

    var caption: String {
        switch status {
        case .scored(let score): return "\(Self.zone(for: score)) · \(method.caption)"
        case .buildingBaseline(let count):
            return method == .pairedV2 ? LoxisL10n.tr("health.feature.stress_v2_baseline", count.formatted()) : LoxisL10n.tr("health.feature.stress_old_baseline", count.formatted())
        case .noReliablePair: return method == .pairedV2 ? LoxisL10n.tr("health.feature.stress_no_pair") : LoxisL10n.tr("health.feature.stress_no_rmssd")
        case .noBaseline: return LoxisL10n.tr("health.feature.stress_no_baseline")
        case .automaticHRV: return LoxisL10n.tr("health.feature.stress_automatic_no_index")
        case .invalid: return LoxisL10n.tr("health.feature.stress_index_unavailable")
        }
    }

    static var explanation: String { LoxisL10n.tr("health.feature.stress_explanation") }

    var snapshotValueText: String { declaresAutomatic ? LoxisL10n.tr("health.feature.no_manual_reading") : valueText }

    var snapshotCaption: String {
        if declaresAutomatic { return caption }
        return "\(snapshotHeading) · \(caption)"
    }
    var snapshotHeading: String {
        if declaresAutomatic { return status == .automaticHRV ? LoxisL10n.tr("health.feature.stress_latest_auto") : LoxisL10n.tr("health.feature.stress_latest_unclassified") }
        return method == .pairedV2 ? LoxisL10n.tr("health.feature.stress_latest_manual") : LoxisL10n.tr("health.feature.stress_latest_earlier")
    }

    /// All detail views share these rows and avoid dumping malformed V2 fields as measurements.
    var detailRows: [(label: String, value: String)] {
        let sourceName: String
        switch source {
        case "wear": sourceName = LoxisL10n.tr("health.stress.source.wear")
        case "samsung": sourceName = LoxisL10n.tr("health.stress.source.samsung")
        default: sourceName = LoxisL10n.tr("health.ecg.quality.unknown")
        }
        let qualityName: String
        switch quality {
        case "estimated": qualityName = LoxisL10n.tr("health.stress.quality.estimated")
        case "measured": qualityName = LoxisL10n.tr("health.stress.quality.measured")
        default: qualityName = LoxisL10n.tr("health.ecg.quality.unknown")
        }

        var rows: [(label: String, value: String)] = [
            (LoxisL10n.tr("health.stress.status"), caption),
            (LoxisL10n.tr("health.trend.source"), sourceName),
            (LoxisL10n.tr("health.stress.record_quality"), qualityName)
        ]
        if !declaresAutomatic {
            rows.insert((LoxisL10n.tr(method == .pairedV2 ? "health.stress.index.paired" : "health.stress.index.legacy"), valueText), at: 0)
        }
        if !declaresAutomatic, let count = baselineCount {
            rows.append((LoxisL10n.tr(method == .pairedV2 ? "health.stress.baseline.paired" : "health.stress.baseline.legacy"), count.formatted()))
        }
        if !declaresAutomatic, let pulse = ibiMeanBpm {
            rows.append((LoxisL10n.tr("health.stress.hr_from_beats"), Self.number(pulse) + " " + LoxisL10n.tr("health.unit.bpm")))
        }
        if let rmssdMs { rows.append((LoxisL10n.tr("health.stress.rmssd"), Self.number(rmssdMs) + " " + LoxisL10n.tr("health.unit.ms"))) }
        if let sdnnMs { rows.append((LoxisL10n.tr("health.stress.sdnn"), Self.number(sdnnMs) + " " + LoxisL10n.tr("health.unit.ms"))) }
        return rows
    }

    /// Do not mix legacy and paired indexes, sources or non-scored sessions into one range.
    static func comparableScores(_ records: [HealthRecord]) -> (method: Method, scores: [Int])? {
        guard let first = records.first else { return nil }
        let reference = Self(first)
        var scores: [Int] = []
        for record in records {
            let reading = Self(record)
            guard reading.source == reference.source, reading.method == reference.method, let score = reading.score else { return nil }
            scores.append(score)
        }
        return (reference.method, scores)
    }

    static func historySummary(_ records: [HealthRecord]) -> String {
        if let group = comparableScores(records), let lo = group.scores.min(), let hi = group.scores.max() {
            let range = lo == hi ? "≈\(lo)/100" : "≈\(lo)–\(hi)/100"
            return "\(range) · \(LoxisL10n.tr(group.method == .pairedV2 ? "health.stress.history.paired" : "health.stress.history.legacy"))"
        }
        if !records.isEmpty, records.allSatisfy({ Self($0).status == .automaticHRV }) {
            return LoxisL10n.tr("health.stress.history.auto", records.count.formatted())
        }
        return LoxisL10n.tr("health.stress.history.readings", records.count.formatted())
    }

    private static func newestFirst(_ records: [HealthRecord]) -> [HealthRecord] {
        records.filter { $0.kind == "stress" }.sorted {
            ($0.endMs, $0.startMs, $0.id) > ($1.endMs, $1.startMs, $1.id)
        }
    }

    static func latestRecord(_ records: [HealthRecord]) -> HealthRecord? {
        let sorted = newestFirst(records)
        // Prefer a confirmed manual V2 record. Pre-marker records are legacy with
        // unknown acquisition mode. Automatic declarations, even malformed ones,
        // cannot displace a manual index.
        return sorted.first { !Self($0).declaresAutomatic && Self($0).method == .pairedV2 }
            ?? sorted.first { !Self($0).declaresAutomatic }
            ?? sorted.first
    }

    /// Only comparable, valid readings immediately preceding the latest reading.
    /// An unscored/mismatched reading breaks the series rather than inventing continuity.
    static func latestTrend(_ records: [HealthRecord], limit: Int = 16) -> (values: [Double], unit: String) {
        let sorted = newestFirst(records).filter { !Self($0).declaresAutomatic }
        guard let latest = latestRecord(sorted),
              let start = sorted.firstIndex(where: { $0.id == latest.id }) else { return ([], "") }
        let reference = Self(latest)
        var scores: [Double] = []
        for record in sorted[start...].prefix(max(0, limit)) {
            let reading = Self(record)
            guard reading.source == reference.source, reading.method == reference.method, let score = reading.score else { break }
            scores.append(Double(score))
        }
        return (Array(scores.reversed()), reference.method.trendUnit)
    }
}
