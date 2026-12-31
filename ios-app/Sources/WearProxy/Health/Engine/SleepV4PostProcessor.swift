import Foundation

enum SleepEpochTier: Int, Sendable {
    case m0 = 0, m1 = 1, m2 = 2, m3 = 3, m4 = 4

    init?(features: [Float]) {
        guard features.count == 42, features[6] == 1 else { return nil }
        if features[25] != 1 { self = .m0 }
        else if features[9] != 1 { self = .m1 }
        else if features[34] != 1 { self = .m2 }
        else { self = features[38] == 1 ? .m4 : .m3 }
    }
}

enum SleepV4PostProcessor {
    // stage_probs is [1, T, 4] in the export's training class order.
    enum Channel: Int, CaseIterable {
        case wake = 0, core = 1, deep = 2, rem = 3
    }

    static let stages: [HealthSleepStage] = [.awake, .light, .deep, .rem]

    struct Result {
        let stages: [HealthSleepStage]
        let sleepOnsetTimestamp: TimeInterval?
    }

    private static let standard: [[Double]] = [
        [-0.25, -1.20, -4.50, -3.50],
        [-2.20, -0.05, -1.80, -1.80],
        [-2.80, -1.50, -0.05, -2.50],
        [-2.40, -1.60, -4.50, -0.05]
    ]

    private static let inertial: [[Double]] = [
        [-0.30, -1.00, -4.50, -3.50],
        [-2.80, -0.05, -1.80, -1.40],
        [-3.00, -1.50, -0.05, -2.50],
        [-3.00, -2.00, -4.50, -0.05]
    ]

    static func process(stageProbs: [[Float]], epochTiers: [SleepEpochTier?],
                        timestamps: [TimeInterval]) -> Result? {
        guard stageProbs.count == epochTiers.count, stageProbs.count == timestamps.count,
              stageProbs.allSatisfy({ $0.count == stages.count }) else { return nil }
        let valid = stageProbs.indices.filter { epochTiers[$0] != nil && timestamps[$0].isFinite }
        let safeProbs = stageProbs.map { $0.map { $0.isFinite && $0 >= 0 ? $0 : 0 } }
        let onset = sleepOnset(safeProbs, valid: valid, timestamps: timestamps)
        let transitions = valid.filter { epochTiers[$0] == .m0 }.count * 2 > valid.count ? inertial : standard
        var decoded = stageProbs.map { _ in HealthSleepStage.unknown }
        var segmentStart = 0
        while segmentStart < valid.count {
            var segmentEnd = segmentStart + 1
            while segmentEnd < valid.count {
                let previous = valid[segmentEnd - 1], current = valid[segmentEnd]
                let gap = timestamps[current] - timestamps[previous]
                guard current == previous + 1, gap > 0, gap <= 90 else { break }
                segmentEnd += 1
            }
            let segment = valid[segmentStart..<segmentEnd]
            let emissions = segment.map { index in
                let hours = onset.map { max(0, (timestamps[index] - $0) / 3600) } ?? 0
                let logP = safeProbs[index].map { log(max(Double($0), 1e-6)) }
                return calibrated(logP, tier: epochTiers[index]!, hours: hours)
            }
            for (index, channel) in zip(segment, decode(emissions, transitions: transitions)) {
                decoded[index] = stages[channel]
            }
            segmentStart = segmentEnd
        }
        return .init(stages: decoded, sleepOnsetTimestamp: onset)
    }

    private static func sleepOnset(_ probabilities: [[Float]], valid: [Int],
                                   timestamps: [TimeInterval]) -> TimeInterval? {
        var firstNonWake: TimeInterval?
        var runLength = 0, runStart: TimeInterval = 0
        var previous: Int?
        for index in valid {
            let timestamp = timestamps[index]
            if let previous, index != previous + 1 || timestamp - timestamps[previous] != 30 { runLength = 0 }
            previous = index
            let row = probabilities[index]
            guard row.firstIndex(of: row.max()!) != Channel.wake.rawValue else {
                runLength = 0
                continue
            }
            if firstNonWake == nil { firstNonWake = timestamp }
            if runLength == 0 { runStart = timestamp }
            runLength += 1
            if runLength == 10 { return runStart }
        }
        return firstNonWake
    }

    static func calibrated(_ logP: [Double], tier: SleepEpochTier, hours: Double) -> [Double] {
        var result = logP
        let deep = Channel.deep.rawValue
        switch tier {
        case .m2, .m3, .m4:
            result[deep] -= 0.25 + 0.20 * max(0, hours - 4)
        case .m1:
            result[deep] -= 0.15 * max(0, hours - 4)
        case .m0:
            result[deep] -= 0.15 * max(0, hours - 4.5)
            result[Channel.rem.rawValue] += 0.55 * min(1, max(0, (hours - 1) / 2))
            result[Channel.wake.rawValue] -= 0.20
        }
        return result
    }

    private static func decode(_ emissions: [[Double]], transitions: [[Double]]) -> [Int] {
        let channels = stages.indices
        var scores = emissions[0]
        var previousChannels = emissions.map { _ in channels.map { _ in 0 } }
        for t in emissions.indices.dropFirst() {
            let priorScores = scores
            for to in channels {
                var best = 0
                var bestScore = priorScores[0] + transitions[0][to]
                for from in channels.dropFirst() {
                    let score = priorScores[from] + transitions[from][to]
                    if score > bestScore {
                        best = from
                        bestScore = score
                    }
                }
                scores[to] = emissions[t][to] + bestScore
                previousChannels[t][to] = best
            }
        }
        var path = emissions.map { _ in 0 }
        var channel = scores.firstIndex(of: scores.max()!)!
        for t in emissions.indices.reversed() {
            path[t] = channel
            channel = previousChannels[t][channel]
        }
        return path
    }
}
