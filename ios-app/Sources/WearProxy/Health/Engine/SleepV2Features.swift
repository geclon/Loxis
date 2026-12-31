import Foundation

enum SleepV2Features {
    struct Beat {
        let seconds: Double
        let interval: Double

        func follows(_ previous: Beat) -> Bool {
            abs((seconds - previous.seconds) * 1000 - interval) <= 100
        }
    }

    // Must match the metadata produced by ml/sleep_stage_v2/features.py.
    static let contract = #"{"classes":["Wake","Light","Deep","REM"],"columns":["progress","elapsed_8h","motion_log","motion_relative","motion_5","motion_21","motion_present","beat_coverage","contiguous_coverage","cardiac_valid","ibi_relative","ibi_local","ibi_slope","ibi_low_relative","ibi_high_relative","sdnn_relative","rmssd_relative","short_long_ratio","ibi_spread_5","ibi_spread_11","change_5","spectral_balance","resp_concentration","spectral_valid"],"context":"completed night; centered windows; no causal inference","epoch_seconds":30,"gap_ms":100,"input":"features","invalid_normalized":0,"max_epochs":2880,"max_ibi_ms":2000,"max_relative":3.5,"min_acc_samples":675,"min_beats":6,"min_ibi_ms":300,"output":"stage_probs","version":"2.0"}"#

    private static func quantile(_ sorted: [Double], _ q: Double) -> Double {
        let index = Double(sorted.count - 1) * q
        let low = Int(index), high = min(low + 1, sorted.count - 1)
        return sorted[low] + (sorted[high] - sorted[low]) * (index - Double(low))
    }

    static func relative(_ values: [Double], _ floor: Double) -> [Double] {
        let good = values.filter(\.isFinite).sorted()
        guard !good.isEmpty else { return values.map { _ in 0 } }
        let center = quantile(good, 0.5)
        let scale = max(quantile(good, 0.75) - quantile(good, 0.25), floor)
        return values.map { $0.isFinite ? max(-3.5, min(3.5, ($0 - center) / scale)) : 0 }
    }

    private static func window(_ index: Int, radius: Int, count: Int) -> Range<Int> {
        max(0, index - radius)..<min(count, index + radius + 1)
    }

    static func rolling(_ values: [Double], radius: Int, spread: Bool = false) -> [Double] {
        values.indices.map { index in
            let good = values[window(index, radius: radius, count: values.count)].filter(\.isFinite)
            guard good.count >= (spread ? 3 : 1) else { return .nan }
            let mean = good.reduce(0, +) / Double(good.count)
            guard spread else { return mean }
            return sqrt(good.reduce(0) { $0 + pow($1 - mean, 2) } / Double(good.count))
        }
    }

    // motion is magnitude sample variance in (m/s²)², as in training's variance_si.
    static func extract(motion: [Double?], beats: [[Beat]]) -> [[Float]] {
        let count = motion.count
        precondition(count > 0 && count == beats.count && count <= 2880)
        let logMotion: [Double] = motion.map { value in
            guard let value, value.isFinite, value >= 0 else { return .nan }
            return log1p(min(value, 50) * 1000) / 3
        }
        var coverage = [Double](), linked = [Double](), med = [Double](), low = [Double](), high = [Double]()
        var sd = [Double](), rm = [Double](), ratio = [Double](), balance = [Double](), concentration = [Double]()
        for i in motion.indices {
            let epoch = beats[i]
            let intervals = epoch.map(\.interval).sorted()
            let adjacent = zip(epoch, epoch.dropFirst()).filter { $0.1.follows($0.0) }
            coverage.append(min(1, intervals.reduce(0, +) / 30_000))
            linked.append(min(1, adjacent.reduce(0) { $0 + $1.1.interval } / 30_000))
            if intervals.count >= 6 {
                med.append(quantile(intervals, 0.5))
                low.append(quantile(intervals, 0.1))
                high.append(quantile(intervals, 0.9))
                let mean = intervals.reduce(0, +) / Double(intervals.count)
                let deviation = sqrt(intervals.reduce(0) { $0 + pow($1 - mean, 2) } / Double(intervals.count - 1))
                sd.append(deviation)
                let changes = adjacent.count >= 5
                    ? sqrt(adjacent.reduce(0) { $0 + pow($1.1.interval - $1.0.interval, 2) } / Double(adjacent.count)) : .nan
                rm.append(changes)
                ratio.append(log((changes + 5) / (deviation + 5)))
            } else {
                med.append(.nan); low.append(.nan); high.append(.nan)
                sd.append(.nan); rm.append(.nan); ratio.append(.nan)
            }
            let (lf, peak) = spectral(beats[window(i, radius: 2, count: count)].flatMap { $0 })
            balance.append(lf); concentration.append(peak)
        }
        let smooth = rolling(med, radius: 2), local = rolling(med, radius: 10)
        let slope: [Double] = motion.indices.map { i in
            if count == 1 { return 0 }
            if i == 0 { return smooth[1] - smooth[0] }
            if i == count - 1 { return smooth[i] - smooth[i - 1] }
            return (smooth[i+1] - smooth[i-1]) / 2
        }
        let columns: [[Double]] = [
            motion.indices.map { Double($0) / Double(max(count - 1, 1)) },
            motion.indices.map { Double($0) / 960 },
            logMotion, relative(logMotion, 0.25), rolling(logMotion, radius: 2), rolling(logMotion, radius: 10),
            logMotion.map { $0.isFinite ? 1 : 0 }, coverage, linked, med.map { $0.isFinite ? 1 : 0 },
            relative(med, 45), relative(zip(med, local).map { $0.0 - $0.1 }, 25), relative(slope, 8),
            relative(low, 50), relative(high, 50), relative(sd.map(log1p), 0.25), relative(rm.map(log1p), 0.25),
            relative(ratio, 0.18), relative(rolling(med, radius: 2, spread: true).map(log1p), 0.4),
            relative(rolling(med, radius: 5, spread: true).map(log1p), 0.4),
            relative(zip(med, smooth).map { $0.0 - $0.1 }, 15), relative(balance, 0.65),
            relative(concentration, 0.12), balance.map { $0.isFinite ? 1 : 0 }
        ]
        return motion.indices.map { i in columns.map { Float($0[i].isFinite ? $0[i] : 0) } }
    }

    private static func spectral(_ beats: [Beat]) -> (Double, Double) {
        guard beats.count >= 16 else { return (.nan, .nan) }
        var left = 0, best = 0..<1
        func span(_ range: Range<Int>) -> Double { beats[range.upperBound - 1].seconds - beats[range.lowerBound].seconds }
        for right in 1...beats.count where right == beats.count || !beats[right].follows(beats[right - 1]) {
            if span(left..<right) > span(best) { best = left..<right }
            left = right
        }
        guard span(best) >= 45 else { return (.nan, .nan) }
        let start = beats[best.lowerBound].seconds, end = beats[best.upperBound - 1].seconds
        var grid = [Double](), signal = [Double]()
        var next = best.lowerBound + 1
        for time in stride(from: start, to: end, by: 0.25) {
            while next < best.upperBound - 1 && beats[next].seconds < time { next += 1 }
            let a = beats[next - 1], b = beats[next]
            grid.append(time)
            signal.append(a.interval + (b.interval - a.interval) * (time - a.seconds) / (b.seconds - a.seconds))
        }
        let mean = signal.reduce(0, +) / Double(signal.count), center = grid.reduce(0, +) / Double(grid.count)
        let centered = grid.map { $0 - center }
        let slope = zip(signal, centered).reduce(0) { $0 + ($1.0 - mean) * $1.1 }
            / centered.reduce(0) { $0 + $1 * $1 }
        for i in signal.indices {
            signal[i] = (signal[i] - mean - centered[i] * slope) *
                (0.5 - 0.5 * cos(2 * .pi * Double(i) / Double(signal.count - 1)))
        }
        let power = spectralPower(signal)
        let low = power[11..<39].reduce(0, +)
        let high = Array(power[39...102]), total = high.reduce(0, +)
        guard low > 0, total > 0, let peak = high.firstIndex(of: high.max() ?? 0) else { return (.nan, .nan) }
        return (log(low / total), high[window(peak, radius: 4, count: high.count)].reduce(0, +) / total)
    }

    private static let roots = (0..<512).map { i in
        (cos(-2 * .pi * Double(i) / 1024), sin(-2 * .pi * Double(i) / 1024))
    }

    // The training pipeline uses a 1024-point real FFT with zero padding.
    private static func spectralPower(_ signal: [Double]) -> [Double] {
        var re = signal + Array(repeating: 0.0, count: 1024 - signal.count)
        var im = Array(repeating: 0.0, count: 1024)
        var j = 0
        for i in 1..<1024 {
            var bit = 512
            while j & bit != 0 { j ^= bit; bit >>= 1 }
            j ^= bit
            if i < j { re.swapAt(i, j) }
        }
        var length = 2
        while length <= 1024 {
            let half = length / 2
            for base in stride(from: 0, to: 1024, by: length) {
                for k in 0..<half {
                    let i = base + k, j = i + half
                    let (c, s) = roots[k * 1024 / length]
                    let r = re[j] * c - im[j] * s, v = re[j] * s + im[j] * c
                    re[j] = re[i] - r; im[j] = im[i] - v
                    re[i] += r; im[i] += v
                }
            }
            length *= 2
        }
        return (0...102).map { re[$0] * re[$0] + im[$0] * im[$0] }
    }
}
