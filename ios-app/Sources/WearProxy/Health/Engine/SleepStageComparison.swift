import Foundation

enum SleepVariant: String, CaseIterable, Sendable {
    case m0 = "V4 · M0"
    case m1 = "V4 · M1"
    case m2 = "V4 · M2"
    case m3 = "V4 · M3"
    case m4 = "V4 · M4"

    var modelLabel: String { "SleepStageNet " + rawValue }

    static let resource = "LoxisSleepStageNetV4_Universal"
    static let width = 42
}

enum SleepStageComparison {
    // Calibration from quality.json. The fitted RMSSD uses all consecutive
    // differences in this epoch, unlike the gap-filtered HRV feature in V2.
    static func quality(_ beats: [SleepV2Features.Beat]) -> Double {
        guard beats.count >= 6 else { return 0 }
        let intervals = beats.map(\.interval)
        let sum = intervals.reduce(0, +)
        let mean = sum / Double(intervals.count)
        let divisor = Double(intervals.count - 1)
        let sd = sqrt(intervals.reduce(0.0) { $0 + pow($1 - mean, 2) } / divisor)
        var squared = 0.0
        for i in 1..<intervals.count { squared += pow(intervals[i] - intervals[i - 1], 2) }
        let logit = 23.386522027118755 + 0.5309368458466295 * min(1, sum / 30_000)
            - 2.1095346708181926 * log1p(sd) - 2.97038977333798 * log1p(sqrt(squared / divisor))
        return 1 / (1 + exp(-logit))
    }

    static func features(_ session: CoreMLSleepStageV2.Session, temperatures: [Double?] = []) -> [[Float]] {
        let base = SleepV2Features.extract(motion: session.motion, beats: session.beats)
        let hr = session.records.map { qualifiedBPM($0) ?? .nan }
        let temp = base.indices.map { i -> Double in
            guard temperatures.indices.contains(i), let value = temperatures[i],
                  (20...42).contains(value) else { return .nan }
            return value
        }
        let smooth = SleepV2Features.rolling(hr, radius: 2)
        let local = SleepV2Features.rolling(hr, radius: 10)
        let relative = SleepV2Features.relative
        let bpm = [
            relative(hr, 4.0), relative(zip(hr, local).map { $0.0 - $0.1 }, 2.5),
            relative(smooth, 4.0), relative(gradient(smooth), 0.8),
            relative(SleepV2Features.rolling(hr, radius: 2, spread: true).map(log1p), 0.35),
            relative(SleepV2Features.rolling(hr, radius: 5, spread: true).map(log1p), 0.35),
            relative(zip(hr, smooth).map { $0.0 - $0.1 }, 1.5)
        ]
        let tempSmooth = SleepV2Features.rolling(temp, radius: 2)
        let tempLocal = SleepV2Features.rolling(temp, radius: 10)
        let thermal = [
            relative(temp, 0.35), relative(zip(temp, tempLocal).map { $0.0 - $0.1 }, 0.15),
            relative(gradient(tempSmooth), 0.05)
        ]
        return base.indices.map { i in
            var row = base[i]
            row.append(Float(quality(session.beats[i])))
            row += Array(repeating: Float(0), count: 17)
            if hr[i].isFinite {
                row[25] = 1
                let bins = Set(session.beats[i].map { Int($0.seconds / 5) })
                row[26] = Float(session.records[i].values["hrBins"] ?? Double(min(6, bins.count))) / 6
                for j in bpm.indices { row[27 + j] = Float(bpm[j][i]) }
            }
            if temp[i].isFinite {
                row[34] = 1
                for j in thermal.indices { row[35 + j] = Float(thermal[j][i]) }
            }
            // Watch7 has no EDA input. Its mask and three feature columns stay zero.
            return row
        }
    }

    static func qualifiedBPM(_ record: HealthRecord) -> Double? {
        record.values["hrMedianBpm"].flatMap { (35...190).contains($0) ? $0 : nil }
    }

    static func gradient(_ values: [Double]) -> [Double] {
        guard values.count > 1 else { return values.map { _ in 0 } }
        return values.indices.map { i in
            let left = max(0, i - 1), right = min(values.count - 1, i + 1)
            return (values[right] - values[left]) / Double(right - left)
        }
    }

    static func validPrediction(_ rows: [[Float]], count: Int) -> Bool {
        rows.count == count && rows.allSatisfy { row in
            row.count == 4 && row.allSatisfy { $0.isFinite && (0...1).contains($0) }
                && abs(row.reduce(0, +) - 1) <= 0.005
        }
    }

    static func inputs(_ rows: [[Float]], for variant: SleepVariant) -> [[Float]] {
        let last: Int
        switch variant {
        case .m0: last = 7
        case .m1, .m2: last = 34
        case .m3: last = 38
        case .m4: last = SleepVariant.width
        }
        return rows.map { source in
            var row = source
            if variant == .m1 { for j in 7..<25 { row[j] = 0 } }
            for j in last..<SleepVariant.width { row[j] = 0 }
            return row
        }
    }

    /// Gate each displayed epoch on the fields actually supplied to this
    /// variant. A centered model window may predict confidently despite an
    /// absent local signal; that prediction is not an observed sleep stage.
    static func eligible(_ row: [Float], for variant: SleepVariant) -> Bool {
        guard row.count == SleepVariant.width, row[6] == 1 else { return false }
        switch variant {
        case .m0: return true
        case .m1: return row[25] == 1
        case .m2: return row[25] == 1 && row[9] == 1
        case .m3: return row[25] == 1 && row[9] == 1 && row[34] == 1
        case .m4: return row[25] == 1 && row[9] == 1 && row[34] == 1 && row[38] == 1
        }
    }
}
