import Foundation

/// Wellness-only indices, not AHI, diagnosis or severity. These engineering coverage
/// gates deliberately prefer "insufficient" to extrapolating an overnight series.
enum OvernightOdiAnalytics {
    struct Point: Equatable, Sendable {
        let ms: Int64
        let saturation: Double
        let stream: String  // authenticated acquisition stream, not a brand
    }
    struct Result: Equatable, Sendable {
        let observed: Double
        let fraction: Double
        let minimum: Double
        let below90: Double
        let events: Events?
    }
    struct Events: Equatable, Sendable {
        let eligibleSeconds: Double
        let three: Int
        let four: Int
        var odi3: Double { Double(three) * 3600 / eligibleSeconds }
        var odi4: Double { Double(four) * 3600 / eligibleSeconds }
    }
    private struct Drop {
        let threshold: Double
        var baseline: Double?
        var onset: Int64 = 0
        var recovering: Int64?
        var sustained = false
        var count = 0
        init(_ threshold: Double) { self.threshold = threshold }
        mutating func step(_ v: Double, _ t: Int64, reference: Double) {
            guard let base = baseline else {
                if reference - v >= threshold { baseline = reference; onset = t }
                return
            }
            if base - v >= threshold {
                recovering = nil
                if t - onset >= 10_000 { sustained = true }
            } else if !sustained {
                baseline = nil
            } else if v >= base - 1 {
                if let r = recovering {
                    if t - r >= 5_000 {
                        count += 1; baseline = nil; sustained = false; recovering = nil
                    }
                } else { recovering = t }
            } else { recovering = nil }
        }
    }

    /// Caller supplies *only* calibrated, timed, continuous measurements, never
    /// a nightly/window aggregate or a spot reading expanded into a duration.
    static func evaluate(points: [Point], startMs: Int64, endMs: Int64) -> Result? {
        guard startMs >= 0, endMs > startMs, endMs - startMs <= 24*3_600_000 else { return nil }
        let sorted = points.filter { $0.ms >= startMs && $0.ms <= endMs }.sorted { $0.ms < $1.ms }
        guard let stream = sorted.first?.stream, !stream.isEmpty,
              sorted.allSatisfy({ $0.stream == stream && $0.saturation.isFinite && (1...100).contains($0.saturation) }) else { return nil }
        var observed = 0.0, eligible = 0.0, below = 0.0, minValue = Double.infinity
        var counts3 = 0, counts4 = 0
        var d3 = Drop(3), d4 = Drop(4), segment = 0, head = 0
        // Sliding percentile histogram (0.1 percentage-point bins). Update on
        // insert/expiry, retaining the median bin and count beneath it.
        var hist = [Int](repeating: 0, count: 1001), mid = 0, lower = 0, n = 0
        func bin(_ x: Double) -> Int { Int((10*x).rounded()) }
        func add(_ b: Int, _ change: Int) {
            hist[b] += change; n += change
            if b < mid { lower += change }
        }
        for i in sorted.indices {
            let p = sorted[i]
            // A measured point can establish a minimum, never duration across a gap.
            minValue = min(minValue, p.saturation)
            if i > 0 {
                let dt = p.ms - sorted[i-1].ms
                if dt == 0 { return nil } // source provides no proof of distinct samples
                if dt > 2_000 {
                    counts3 += d3.count; counts4 += d4.count
                    d3 = Drop(3); d4 = Drop(4); head = i; segment = i
                    hist = [Int](repeating: 0, count: 1001); mid = 0; lower = 0; n = 0
                }
            }
            while head < i && p.ms - sorted[head].ms > 120_000 {
                add(bin(sorted[head].saturation), -1); head += 1
            }
            // Adjacent measured samples support duration even during baseline warmup.
            if i > segment {
                let previous = sorted[i-1]
                let dt = Double(p.ms - previous.ms) / 1000
                observed += dt
                // Supported time only: no inferred crossing time, no gap bridging.
                if previous.saturation < 90 && p.saturation < 90 { below += dt }
            }
            if i > segment && sorted[i-1].ms - sorted[segment].ms >= 120_000 && n > 0 {
                eligible += Double(p.ms - sorted[i-1].ms) / 1000
                let target = (n-1)/2
                while mid > 0 && lower > target { mid -= 1; lower -= hist[mid] }
                while mid < 1000 && lower + hist[mid] <= target { lower += hist[mid]; mid += 1 }
                let ref = Double(mid) / 10
                d3.step(p.saturation, p.ms, reference: ref)
                d4.step(p.saturation, p.ms, reference: ref)
            }
            add(bin(p.saturation), 1)
        }
        let window = Double(endMs - startMs) / 1000
        let fraction = observed / window
        guard observed >= 3600, fraction >= 0.80, minValue.isFinite else { return nil }
        // Many short segments can have good measured coverage but no usable ODI baseline.
        let events: Events? = eligible >= 3600 && eligible / window >= 0.80
            ? .init(eligibleSeconds: eligible, three: counts3 + d3.count, four: counts4 + d4.count) : nil
        return .init(observed: observed, fraction: fraction, minimum: minValue, below90: below, events: events)
    }
}

extension OvernightOdiAnalytics {
    /// Only the trusted local acquisition layer may attest the continuous stream
    /// for a row (device + acquisition session). A source brand, row ID or package
    /// field supplied on a wire is not such proof. Test50 only supplies spot and
    /// aggregate values: the default empty attestation cannot generate an index.
    static func night(records: [HealthRecord], attestedStreams: [String:String],
                      startMs: Int64, endMs: Int64) -> Result? {
        guard !attestedStreams.isEmpty else { return nil }
        let oxygen = records.filter { $0.kind == "spo2" && $0.startMs >= startMs && $0.startMs <= endMs }
        var points = [Point]()
        var provider: String?
        for row in oxygen {
            guard let stream = attestedStreams[row.id], !stream.isEmpty,
                  provider == nil || provider == row.source,
                  ["samsung", "wear"].contains(row.source), row.quality == "measured",
                  row.startMs == row.endMs, row.values.count == 1, row.payloadBase64 == nil,
                  let value = row.values["percent"] else { return nil }
            provider = row.source
            points.append(.init(ms: row.startMs, saturation: value, stream: stream))
        }
        return evaluate(points: points, startMs: startMs, endMs: endMs)
    }
}
