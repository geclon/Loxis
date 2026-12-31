import Foundation

/// Display-source selection on an already authorized dashboard snapshot. The source
/// identifier is private bookkeeping, never shown as an import hash/account ID.
enum HealthDashboardTileSources {
    struct Identity: Hashable {
        let family: String
        let importID: String?
        let account: String?

        init(_ row: HealthRecord) {
            family = row.source
            importID = row.importSourceID
            account = row.googleAccountNamespace
        }

        var labelKey: String {
            switch family {
            case "wear": return "health.trend.wear"
            case "samsung": return "health.trend.samsung"
            case "appleHealthImport": return "health.trend.apple"
            case "fileImport": return "health.trend.file"
            case "googleHealth": return "health.trend.google"
            case "sleep": return "health.feature.sleep"
            case "stress": return "health.vital.stress"
            case "manual": return "health.feature.stress_latest_manual"
            case "estimated": return "health.history.estimated"
            default: return "health.trend.loxis"
            }
        }

        var sortKey: String { family + ":" + (importID ?? "") + ":" + (account ?? "") }
    }

    struct Selection {
        let identity: Identity
        /// Same-source records, including valid supplementary metrics; do not apply
        /// these to an unrelated tile with an independently chosen source.
        let records: [HealthRecord]
        let label: String
    }

    private static let dailyKinds: Set<String> = ["steps", "distance", "calories", "floors", "daylight"]

    static func select(kind: String, in records: [HealthRecord], now: Date = Date(),
                       calendar: Calendar = .current) -> Selection? {
        let valid = records.filter { $0.kind == kind && $0.startMs <= $0.endMs &&
            usable($0) }
        let groups = Dictionary(grouping: valid, by: Identity.init)
        guard !groups.isEmpty else { return nil }

        // A historical Wear counter must not mask today's real fallback activity.
        // For point readings, prefer the valid Wear history whenever available.
        let current = dailyKinds.contains(kind) ? groups.filter {
            HealthDailyTotals.todayTotal(for: kind, in: $0.value, now: now, calendar: calendar) != nil
        } : groups
        var candidates = current.isEmpty ? groups : current
        if kind == "stress" {
            let scored = candidates.filter { group in
                StressIndexPresentation.latestRecord(group.value).map { StressIndexPresentation($0).score != nil } ?? false
            }
            if !scored.isEmpty { candidates = scored }
        }
        let ranked = candidates.sorted { lhs, rhs in
            let a = lhs.key.family == "wear", b = rhs.key.family == "wear"
            if a != b { return a }
            let la = lhs.value.map(\.endMs).max() ?? 0, lb = rhs.value.map(\.endMs).max() ?? 0
            return la == lb ? lhs.key.sortKey < rhs.key.sortKey : la > lb
        }
        guard let chosen = ranked.first?.key else { return nil }
        let peers = groups.keys.filter { $0.family == chosen.family }.sorted { $0.sortKey < $1.sortKey }
        let suffix = peers.count > 1 ? " " + ((peers.firstIndex(of: chosen) ?? 0) + 1).formatted() : ""
        return Selection(identity: chosen,
                         records: records.filter { Identity($0) == chosen && ($0.kind != kind || usable($0)) },
                         label: LoxisL10n.tr(chosen.labelKey) + suffix)
    }

    /// Guard the primary reading; the point record may still carry a genuine
    /// non-measured/low-quality value and retain its existing quality warning.
    private static func usable(_ row: HealthRecord) -> Bool {
        let keys: [String]
        switch row.kind {
        case "steps": keys = ["dailyTotal", "steps"]
        case "heartRate", "restingHeartRate": keys = ["bpm"]
        case "spo2": keys = ["percent"]
        case "skinTemp": keys = ["celsius"]
        case "bia": keys = ["bodyFatPercent"]
        case "hrv": keys = ["rmssdMs", "sdnnMs"]
        case "ecg", "breathing": keys = ["durationSec"]
        case "mfbia": keys = ["impedance50KOhm"]
        case "distance": keys = ["meters", "dailyTotal"]
        case "calories": keys = ["kcal", "dailyTotal"]
        case "floors": keys = ["floors", "dailyTotal"]
        case "daylight": keys = ["daylightMinutes", "dailyTotal"]
        case "sweatLoss": keys = ["sweatLossMl"]
        case "stress": return true // preserves manual/no-index/automatic semantics
        default: return false
        }
        return keys.contains { key in
            guard let value = row.values[key], value.isFinite else { return false }
            switch row.kind {
            case "heartRate", "restingHeartRate", "hrv", "ecg", "breathing", "mfbia": return value > 0
            case "spo2": return value > 0 && value <= 100
            default: return value >= 0 || row.kind == "skinTemp"
            }
        }
    }
}
