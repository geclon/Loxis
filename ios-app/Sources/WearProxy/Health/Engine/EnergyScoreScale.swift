import Foundation

enum EnergyScoreScale {
    private static let raw = [1.0, 70, 80, 90, 100]
    private static let shown = [1.0, 60, 75, 85, 100]

    static func b(_ value: Double) -> Double? { map(value, from: raw, to: shown) }
    static func d(_ value: Double) -> Double? { map(value, from: shown, to: raw) }

    private static func map(_ value: Double, from: [Double], to: [Double]) -> Double? {
        guard value.isFinite, value != -1, value <= 100 else { return nil }
        if value < 1 { return 1 }
        for i in 0..<(from.count - 1) where value >= from[i] && value <= from[i + 1] {
            return interpolate(value, from: from[i], to: from[i + 1], low: to[i], high: to[i + 1])
        }
        return nil
    }

    static func interpolate(_ value: Double, from start: Double, to end: Double,
                            low: Double, high: Double) -> Double {
        if start == end { return (low + high) / 2 }
        return low + (high - low) * ((value - start) / (end - start))
    }

    // Order and direction are material: the first inclusive interval wins.
    static func factor(_ value: Double, intervals: [(Double, Double, Int)]) -> Double? {
        guard value.isFinite else { return nil }
        for (start, end, level) in intervals where value >= min(start, end) && value <= max(start, end) {
            let band: (Double, Double)
            switch level {
            case 1: band = (90, 100)
            case 2: band = (80, 90)
            case 3: band = (70, 80)
            case 4: band = (0, 70)
            default: return nil
            }
            return b(interpolate(value, from: start, to: end, low: band.0, high: band.1))
        }
        return nil
    }
}
