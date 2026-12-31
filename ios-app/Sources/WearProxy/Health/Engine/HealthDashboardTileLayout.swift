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

    /// Signed points per second; faster at the edge, smoothly zero outside it.
    static func dragScrollVelocity(position: Double, top: Double, bottom: Double) -> Double {
        guard position.isFinite, top.isFinite, bottom.isFinite, bottom > top else { return 0 }
        let zone = min(72, (bottom - top) / 3)
        let above = max(0, min(1, (top + zone - position) / zone))
        let below = max(0, min(1, (position - bottom + zone) / zone))
        return 620 * (below * below - above * above)
    }

    /// Per-display-frame motion, clamped to actual content bounds. A delayed
    /// frame must not cause a jump, and a short document has no scroll distance.
    static func scrollOffset(current: Double, velocity: Double, elapsed: Double,
                             minimum: Double, maximum: Double) -> Double {
        guard current.isFinite, velocity.isFinite, elapsed.isFinite, minimum.isFinite,
              maximum.isFinite, elapsed > 0 else { return current }
        return min(max(minimum, maximum), max(minimum, current + velocity * min(elapsed, 0.05)))
    }

    /// Resolve from layout coordinates, not an individual tile's possibly stale
    /// global position. Holding in the dashboard header can reach the first slot.
    static func hoveredTile(point: CGPoint, frames: [String: CGRect], visible: [String]) -> String? {
        guard point.x.isFinite, point.y.isFinite,
              let first = visible.first, let last = visible.last,
              let firstFrame = frames[first], let lastFrame = frames[last] else { return nil }
        let width = frames.values.map(\.maxX).max() ?? 0
        guard point.x >= -6, point.x <= width + 6 else { return nil }
        if point.y < firstFrame.minY { return first }
        if point.y > lastFrame.maxY { return last }
        return visible.first { frames[$0]?.contains(point) == true }
            ?? visible.first { frames[$0]?.insetBy(dx: -6, dy: -6).contains(point) == true }
    }

    /// Do not swap back just because the displaced tile's animation crossed the finger.
    /// Crossing the original slot boundary deliberately permits reversing adjacent tiles.
    static func mayInsert(at point: CGPoint, after last: CGPoint?, previousSlot: CGRect?) -> Bool {
        guard let last else { return true }
        if previousSlot?.insetBy(dx: -2, dy: -2).contains(point) == true { return false }
        return hypot(point.x - last.x, point.y - last.y) >= 8
    }

    static func orderMoving(_ source: String, onto target: String, in order: [String]) -> [String] {
        guard let from = order.firstIndex(of: source), let to = order.firstIndex(of: target),
              from != to else { return order }
        var result = order
        result.remove(at: from)
        result.insert(source, at: to)
        return result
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
