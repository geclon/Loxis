import Foundation

// Inputs are caller-authorized aggregates, never raw sensor payloads or guessed values.
struct EnergyEvidence: Equatable, Sendable {
    let sessionID: String
    let source: String
    let adapterVersion: String
    let observed: Int
    let expected: Int
    let complete: Bool
    var timeZoneIdentifier: String? = nil

    func isComplete(in timeZone: TimeZone) -> Bool {
        complete && expected > 0 && observed == expected && !sessionID.isEmpty &&
        !source.isEmpty && !adapterVersion.isEmpty &&
        (timeZoneIdentifier == nil || timeZoneIdentifier == timeZone.identifier)
    }
}

enum EnergyProfileSex: String, Equatable, Sendable { case female, other }
enum EnergyStatistic: String, Equatable, Sendable {
    case sleepingHeartRateBPM
    // Caller must establish the statistic/adapter; not a generic conversion from BPM, SDNN or RMSSD.
    case sleepingHRVMeasuredMilliseconds
    case skinTemperatureCelsius
}
struct EnergyMeasuredValue: Equatable, Sendable {
    let value: Double
    let evidence: EnergyEvidence
    let statistic: EnergyStatistic

    func valid(_ expected: EnergyStatistic, in timeZone: TimeZone) -> Bool {
        statistic == expected && value.isFinite && value > 0 && evidence.isComplete(in: timeZone)
    }
}

enum EnergyActivityPolicy: String, Equatable, Sendable { case baseOnly, baseAndExercise }
struct EnergyExerciseSegment: Equatable, Sendable {
    let start: Date
    let end: Date
    let heartRateBPM: Double
}
struct EnergyActivityDay: Equatable, Sendable {
    let date: Date
    let maxActiveDurationMs: Int64
    let segments: [EnergyExerciseSegment]
    let policy: EnergyActivityPolicy
    let evidence: EnergyEvidence
}
struct EnergySleepEpisode: Equatable, Sendable {
    let start: Date
    let end: Date
    let isNap: Bool
    let durationMinutes: Double
    let segments: [DateInterval]
}
struct EnergySleepDay: Equatable, Sendable {
    let date: Date // Local date of the completed night's end, passed by the adapter.
    let episodes: [EnergySleepEpisode]
    var sleepingHR: EnergyMeasuredValue? = nil
    var sleepingHRV: EnergyMeasuredValue? = nil
    let evidence: EnergyEvidence
}
struct EnergyTemperatureInput: Equatable, Sendable {
    let measuredMeanCelsius: EnergyMeasuredValue
    let personalBaselineCelsius: EnergyMeasuredValue
}
struct EnergyScoreInput: Sendable {
    let targetDate: Date
    let timeZone: TimeZone
    let age: Int?
    let sex: EnergyProfileSex?
    var activityDays: [EnergyActivityDay] = []
    var sleepDays: [EnergySleepDay] = []
    var temperature: EnergyTemperatureInput? = nil
    // Legacy sleep records lack authoritative capture-zone provenance.
    var usesViewerTimeZone = false
    var allowsAggregate = true
}

enum EnergyUnavailableReason: String, Equatable, Sendable {
    case profileUnavailable, activityUnavailable, sleepingHRUnavailable, sleepingHRVUnavailable
    case sleepReserveUnavailable, temperatureUnavailable
}
struct EnergyActivityLoad: Equatable, Sendable {
    let date: Date
    let policy: EnergyActivityPolicy
    let base: Double
    let exercise: Double
    let total: Double
}
struct EnergyActivityResult: Equatable, Sendable {
    let value: Double
    let loads: [EnergyActivityLoad]
    let ema7: Double
    let ema28: Double
    let yesterdayRatio: Double
    let weeklyRatio: Double
    let yesterdayRawScore: Double
    let weeklyRawScore: Double
}
struct EnergySleepingResult: Equatable, Sendable {
    let value: Double
    let target: Double
    let baseline: Double
    let baselineLog: Double?
    let baselineDays: Int
    let ratio: Double
    let rawScore: Double
    let penalty: Double
    let optimalRange: ClosedRange<Double>
    // Comparator/semantics of this optional field are not established; never a score penalty.
    var stableHRTimeRate: Double? = nil
}
struct EnergySleepFactors: Equatable, Sendable {
    let averageDurationMinutes: Double
    let durationScore: Double?
    let balanceHours: Double?
    let balanceScore: Double?
    let startLocalHour: Double
    let timingScore: Double?
    // The exact regularity calculation is not established; no placeholder score.
    var regularityScore: Double? { nil }
}
struct EnergySleepReserveResult: Equatable, Sendable {
    let value: Double
    let reserve: Double
    let simulatedScore: Double
    let durationPenalty: Double
    let orderedNapDeltas: [Double]
    let baselineDays: Int
    let factors: EnergySleepFactors
}
struct EnergyTemperatureResult: Equatable, Sendable {
    let value: Double
    let ratio: Double
    let rawScore: Double
    let outerRange: ClosedRange<Double>?
    let optimalRange: ClosedRange<Double>?
}
struct EnergyScoreResult: Equatable, Sendable {
    let targetDate: Date
    let timeZoneIdentifier: String
    let usesViewerTimeZone: Bool
    let activity: EnergyActivityResult?
    let sleepingHR: EnergySleepingResult?
    let sleepingHRV: EnergySleepingResult?
    let sleepReserve: EnergySleepReserveResult?
    let temperature: EnergyTemperatureResult?
    let rawMix: Double?
    let initialScore: Double?
    let bonusScores: [Double]
    let value: Double?
    let unavailableReasons: [EnergyUnavailableReason]
    let evidence: [EnergyEvidence]
    var zoneAdapterVersion: String? { usesViewerTimeZone ? "Loxis-Energy-viewer-zone-v1" : nil }
    var temperatureIncluded: Bool { temperature != nil }
    var algorithmVersion: String { EnergyScoreEngine.algorithmVersion }
    var isComplete: Bool { value != nil }
}

enum EnergyTier: String, Equatable, Sendable {
    case excellent, good, fair, needsAttention

    init(score: Double) {
        switch score.rounded() {
        case 85...: self = .excellent
        case 75...: self = .good
        case 60...: self = .fair
        default: self = .needsAttention
        }
    }
}

enum EnergyFactorID: String, CaseIterable, Hashable, Identifiable, Sendable {
    case duration, consistency, regularity, timing, activity, hr, hrv, temperature
    var id: String { rawValue }
}

enum EnergyAvailability: String, Equatable, Sendable {
    case available, buildingBaseline, activityUnsupported, missingProfile, missingZone
    case missingEvidence, incompleteCoverage, ambiguousSession, unsupportedFactor, missingCompletion
}

struct EnergyFactorRow: Identifiable, Equatable, Sendable {
    let id: EnergyFactorID
    let score: Double?
    let tier: EnergyTier?
    let availability: EnergyAvailability
}

enum EnergyInsightKind: String, Equatable, Sendable {
    case duration, consistency, hr, hrv, activityUnsupported, buildingBaseline
    case missingProfile, missingZone, incompleteCoverage, ambiguousSession
}

struct EnergyInsight: Equatable, Sendable {
    let kind: EnergyInsightKind
    let factorID: EnergyFactorID?
}

/// Descriptive measurements, not sleep duration, a clinical interpretation, or an Energy score.
struct EnergyRecordedSignals: Equatable, Sendable {
    let windows: Int // Distinct 30-second recording windows with a real motion, HR or beat observation.
    let medianWindowBPM: Double?
}

/// A descriptive Loxis overnight index. Never persisted/exported as reference Energy or plotted with it.
struct EnergyOvernightEstimate: Equatable, Sendable {
    let value: Int
    let nights: Int
    let includesHR: Bool
    let includesHRV: Bool
    var observedCoveragePercent: Int? = nil // Observed interval coverage, not confidence.
    // Set only on the separate display estimate computed from a model-staged interval.
    // A duration-only component must never be presented as a composite energy score.
    var recordedSleepMinutes: Int? = nil
    // UI-only chart series identity; never compare different methods or factor sets.
    var chartMethod: String = "complete"
    var factorCount: Int { 1 + (includesHR ? 1 : 0) + (includesHRV ? 1 : 0) }
}

struct EnergyDashboardDay: Identifiable, Equatable, Sendable {
    let id: Date
    let timeZoneIdentifier: String?
    let result: EnergyScoreResult?
    let displayedScore: Int?
    let delta: Int?
    let tier: EnergyTier?
    let factors: [EnergyFactorRow]
    let insight: EnergyInsight?
    let availability: EnergyAvailability
    let activityDays: Int
    let sleepNights: Int
    let sleepSessionID: String?
    var recordedSignals: EnergyRecordedSignals? = nil
    var overnightEstimate: EnergyOvernightEstimate? = nil
    var recordedIntervalEstimate: EnergyOvernightEstimate? = nil
    var visibleEstimate: EnergyOvernightEstimate? {
        displayedScore == nil ? (overnightEstimate ?? recordedIntervalEstimate) : nil
    }
    // nil selects the series of full Energy Scores. A selected preliminary result
    // chooses its own series even if a different day has a full Energy Score.
    static func trendEstimate(selected: Self?, days: [Self]) -> EnergyOvernightEstimate? {
        if let sample = selected?.visibleEstimate { return sample }
        if days.contains(where: { $0.displayedScore != nil }) { return nil }
        let samples = days.compactMap { $0.visibleEstimate }
        return samples.last(where: { $0.includesHR || $0.includesHRV }) ?? samples.last
    }

    func trendValue(for series: EnergyOvernightEstimate?) -> Int? {
        guard let series else { return displayedScore }
        guard let sample = visibleEstimate, sample.chartMethod == series.chartMethod,
              sample.includesHR == series.includesHR, sample.includesHRV == series.includesHRV else { return nil }
        return sample.value
    }

    var hasPartialEvidence: Bool {
        recordedSignals != nil || factors.contains { $0.score != nil } || sleepNights > 0 || activityDays > 0
    }
}

struct HealthNapSummary: Identifiable, Equatable, Sendable {
    let id: String
    let start: Date
    let end: Date
    let durationMinutes: Int
    let hasStages: Bool
    let stageWindows: [HealthSleepStageWindow]
    let stageModelVersion: String?
}
