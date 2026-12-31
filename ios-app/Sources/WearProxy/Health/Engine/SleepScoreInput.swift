import Foundation

/// Semantic stage labels; the classifier's output index is NOT a reference stage code.
enum SleepScoreStage: Equatable, Sendable {
    case deep, light, wake, rem, confirmedWake, unknown

    init(referenceCode: Int) {
        switch referenceCode {
        case 0: self = .deep
        case 1: self = .light
        case 2: self = .wake
        case 3: self = .rem
        case 5: self = .confirmedWake
        default: self = .unknown
        }
    }

    var isSleep: Bool {
        switch self {
        case .deep, .light, .rem: return true
        case .wake, .confirmedWake, .unknown: return false
        }
    }

    var isWake: Bool { self == .wake || self == .confirmedWake }
}

enum SleepScoreEpoch: Sendable {
    case thirtySeconds
    /// Only for actual one-minute observations; never duplicate a 30-second stage.
    case oneMinute

    var seconds: TimeInterval {
        switch self {
        case .thirtySeconds: return 30
        case .oneMinute: return 60
        }
    }
}

/// The caller supplies a verified, complete scoring interval, not the capture
/// interval. Slots describe adjacent UTC [start,end) epochs without interpolation.
/// A non-nil bed is evidence of the start boundary, not a guessed capture start.
struct SleepScoreInput: Sendable {
    let stages: [SleepScoreStage]
    let epoch: SleepScoreEpoch
    let start: Date
    let end: Date
    let bed: Date?
    let timeZone: TimeZone

    private var hasValidGrid: Bool {
        let expectedSeconds = Double(stages.count) * epoch.seconds
        return !stages.isEmpty
            && start.timeIntervalSinceReferenceDate.isFinite
            && end.timeIntervalSinceReferenceDate.isFinite
            && expectedSeconds.isFinite
            && end > start
            && start.addingTimeInterval(expectedSeconds) == end
            && end.timeIntervalSince(start) == expectedSeconds
    }

    /// A malformed grid has no demonstrable coverage denominator.
    var coverage: Double {
        guard hasValidGrid else { return 0 }
        return Double(stages.filter { $0 != .unknown }.count) / Double(stages.count)
    }

    var unavailableReason: SleepScoreUnavailableReason? {
        guard hasValidGrid else { return .invalidInterval }
        guard let bed, bed.timeIntervalSinceReferenceDate.isFinite else {
            return .missingBed
        }
        guard bed == start else { return .misalignedBed }
        guard !stages.contains(.unknown) else { return .incompleteCoverage }
        guard stages.contains(where: { $0.isSleep }) else { return .noSleep }
        return nil
    }
}

enum SleepScoreUnavailableReason: String, Equatable, Sendable {
    case invalidInterval, missingBed, misalignedBed, incompleteCoverage, noSleep
}

struct SleepScoreBreakdown: Equatable, Sendable {
    let timeAsleepMinutes: Double
    let deepMinutes: Double
    let lightMinutes: Double
    let remMinutes: Double
    /// Wake after first observed sleep, including a terminal wake run.
    let wakeMinutes: Double
    /// Closed post-onset wake runs of at least 3 minutes, excluding terminal runs.
    let longWakeMinutes: Double
    let latencyMinutes: Double
    /// Percentage, not a fractional value.
    let efficiency: Double
    let durationScore, deepScore, remScore, wakeScore, latencyScore: Double
    let durationContribution, deepContribution, remContribution, wakeContribution, latencyContribution: Int
}

struct SleepScoreResult: Equatable, Sendable {
    let value: Int?
    let breakdown: SleepScoreBreakdown?
    let reason: SleepScoreUnavailableReason?
    let coverage: Double
    let version: String
}

struct NapScoreResult: Equatable, Sendable {
    let value: Int?
    let reason: SleepScoreUnavailableReason?
    let coverage: Double
    let version: String
}
