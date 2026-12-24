import Foundation

/// All times are in seconds. HealthAnalytics already supplies a sorted, non-overlapping night.
enum SleepFeatureExtractor {
    struct Column: Decodable {
        let name, key, op: String
        let clip: [Double]?
        let offset, scale, floor: Double?
    }
    struct Contract: Decodable {
        let features: [Column]
        let classes: [String]
        let ranges: [String: [Double]]
        let threshold, min_seconds: Double
        let max_windows, min_windows: Int
    }

    // Generated constant, also checked byte-for-byte against model metadata.
    static let spec = try! JSONDecoder().decode(Contract.self, from: Data(SleepFeatureSpec.json.utf8))

    private static func clean(_ value: Double?, key: String) -> Double? {
        guard let x = value, x.isFinite, let bounds = spec.ranges[key],
              x >= bounds[0], x <= bounds[1] else { return nil }
        return x
    }

    static func valid(_ w: HealthSleepFeatures) -> Bool {
        let seconds = w.end.timeIntervalSince(w.start)
        return seconds.isFinite && seconds >= spec.min_seconds &&
            (clean(w.hr, key: "hr") != nil || clean(w.motionVariance, key: "motionVariance") != nil)
    }

    static func extract(_ windows: [HealthSleepFeatures]) -> [[Float]] {
        guard let first = windows.first, let last = windows.last else { return [] }
        let span = last.start.timeIntervalSince(first.start)
        var rows = [[Float]](repeating: [], count: windows.count)
        for column in spec.features {
            let values: [Double?] = windows.enumerated().map { index, w in
                let elapsed = w.start.timeIntervalSince(first.start)
                switch column.key {
                case "hr": return clean(w.hr, key: column.key)
                case "motionVariance": return clean(w.motionVariance, key: column.key)
                case "sdnn": return clean(w.sdnn, key: column.key)
                case "rmssd": return clean(w.rmssd, key: column.key)
                case "respiratoryEstimate": return clean(w.respiratoryEstimate, key: column.key)
                case "wristTemperature": return clean(w.wristTemperature, key: column.key)
                case "elapsed": return elapsed
                case "progress": return span > 0 ? elapsed / span : 0
                case "gap": return index == 0 ? 0 : w.start.timeIntervalSince(windows[index - 1].start)
                case "duration": return w.end.timeIntervalSince(w.start)
                default: return nil
                }
            }
            let relative = column.op == "relative" || column.op == "delta"
            let sorted = relative ? values.compactMap { $0 }.sorted() : []
            func quantile(_ p: Double) -> Double {
                guard !sorted.isEmpty else { return 0 }
                let pos = Double(sorted.count - 1) * p
                let lo = Int(pos), hi = min(lo + 1, sorted.count - 1)
                return sorted[lo] + (pos - Double(lo)) * (sorted[hi] - sorted[lo])
            }
            let center = quantile(0.5)
            let denominator = max(quantile(0.75) - quantile(0.25), column.floor ?? 1)
            for (index, value) in values.enumerated() {
                guard var x = value, x.isFinite else { rows[index].append(0); continue }
                if let clip = column.clip { x = min(clip[1], max(clip[0], x)) }
                switch column.op {
                case "present": x = 1
                case "log1p": x = log1p(x)
                case "relative": x = (x - center) / denominator
                case "delta": x -= center
                case "linear": break
                default: x = 0
                }
                let result = Float((x - (column.offset ?? 0)) / (column.scale ?? 1))
                rows[index].append(result.isFinite ? result : 0)
            }
        }
        return rows
    }
}
