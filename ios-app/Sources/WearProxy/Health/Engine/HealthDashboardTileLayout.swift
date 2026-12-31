import Foundation

/// Presentation preferences only. Never use watch measurements or account identifiers here.
enum HealthDashboardTileLayout {
    static let allKinds = [
        "steps", "heartRate", "sleep", "bia", "spo2", "hrv", "stress", "skinTemp",
        "ecg", "breathing", "mfbia", "sweatLoss", "distance", "calories", "floors",
        "daylight", "energy", "workouts"
    ]
    static let defaultOrder = [
        "steps", "spo2", "heartRate", "sleep", "bia", "hrv", "skinTemp", "ecg", "breathing",
        "energy", "workouts", "daylight"
    ]
    static let orderKey = "loxis_health_dashboard_tiles_v2"
    static let wideKey = "loxis_health_vitals_wide_v1"
    static let defaultWide: Set<String> = ["heartRate", "sleep"]
    static let legacyOrderKey = "loxis_health_vitals_order_v1"

    /// Once v2 is saved, an empty list is intentional. Before that, migrate in memory:
    /// retain old order (including removed metrics) and append the former stand-alone
    /// sections exactly once. Do not reset the independent per-tile width preferences.
    static func readOrder(defaults: UserDefaults) -> [String] {
        if let current = defaults.stringArray(forKey: orderKey) { return known(current) }
        guard let legacy = defaults.stringArray(forKey: legacyOrderKey), !legacy.isEmpty
        else { return defaultOrder }
        return known(legacy + ["energy", "workouts", "daylight"])
    }

    static func readWide(defaults: UserDefaults) -> Set<String> {
        if let wide = defaults.stringArray(forKey: wideKey) { return Set(known(wide)) }
        return defaults.object(forKey: legacyOrderKey) == nil
            ? defaultWide : []
    }

    private static func known(_ values: [String]) -> [String] {
        var seen = Set<String>()
        return values.filter { allKinds.contains($0) && seen.insert($0).inserted }
    }

    static func rows(visible: [String], expanded: Set<String>, singleColumn: Bool) -> [[String]] {
        var result: [[String]] = []
        var first: String?
        for kind in visible {
            if singleColumn || expanded.contains(kind) {
                if let pending = first { result.append([pending]); first = nil }
                result.append([kind])
            } else if let pending = first {
                result.append([pending, kind]); first = nil
            } else { first = kind }
        }
        if let first { result.append([first]) }
        return result
    }
}
