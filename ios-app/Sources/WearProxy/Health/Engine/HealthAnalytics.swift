import Foundation

enum HealthWindowActivity: String { case still, moving, unknown }
struct HealthActivityWindow {
    let start: Date
    let end: Date
    let activity: HealthWindowActivity
}

// Replacement point for a separately evaluated local model. The supplied heuristic measures
// activity only: quiet wakefulness cannot be distinguished from sleep using sparse motion.
protocol HealthWindowClassifying {
    func activity(for record: HealthRecord) -> HealthWindowActivity
}
struct MotionWindowClassifier: HealthWindowClassifying {
    func activity(for record: HealthRecord) -> HealthWindowActivity {
        if record.kind == "sleepEpoch", (record.values["accSamples"] ?? 0) < 675 { return .unknown }
        guard let variance = record.values["motionVariance"], variance.isFinite, variance >= 0,
              record.endMs - record.startMs >= 30_000 else { return .unknown }
        // Variance of acceleration magnitude in (m/s²)². For display only; not a sleep stage.
        return variance < 0.04 ? .still : .moving
    }
}

enum HealthSleepStage: String, Sendable { case awake, light, deep, rem, unknown }
struct HealthSleepFeatures {
    let recordID: String
    let start: Date
    let end: Date
    let motionVariance: Double?
    let hr: Double?
    let sdnn: Double?
    let rmssd: Double?
    let respiratoryEstimate: Double?
    let wristTemperature: Double?
}
struct HealthSleepStageWindow: Equatable, Sendable {
    let recordID: String
    let start: Date
    let end: Date
    let stage: HealthSleepStage
    var isV2 = false
    var stageModelVersion: String? = nil
}
protocol HealthSleepStageClassifying {
    func classify(_ windows: [HealthSleepFeatures]) -> [HealthSleepStage]
}
struct HeuristicSleepStageClassifier: HealthSleepStageClassifying {
    func classify(_ windows: [HealthSleepFeatures]) -> [HealthSleepStage] {
        let paired = windows.filter { window in
            guard let hr = window.hr, hr.isFinite, hr > 0, let rmssd = window.rmssd, rmssd.isFinite, rmssd >= 0 else { return false }
            return window.end.timeIntervalSince(window.start) >= 30
        }
        func median(_ values: [Double]) -> Double? {
            let v = values.sorted(); guard !v.isEmpty else { return nil }
            return (v[(v.count-1)/2] + v[v.count/2])/2
        }
        let hrMedian = median(paired.compactMap(\.hr)), rmssdMedian = median(paired.compactMap(\.rmssd))
        return windows.map { window in
            guard window.end.timeIntervalSince(window.start) >= 30, let motion = window.motionVariance, motion.isFinite, motion >= 0, let hr = window.hr, hr.isFinite, hr > 0 else { return .unknown }
            if motion >= 0.04 { return .awake }
            guard paired.count >= 8, let baseHR = hrMedian, let baseRMSSD = rmssdMedian, baseRMSSD > 0, let rmssd = window.rmssd, rmssd.isFinite, rmssd >= 0 else { return .unknown }
            if hr <= 0.9 * baseHR && rmssd >= 1.15 * baseRMSSD { return .deep }
            if hr >= 1.05 * baseHR && rmssd <= 0.9 * baseRMSSD { return .rem }
            return .light
        }
    }
}

enum HealthSleepCompletion: String, Sendable {
    case explicit, recovered, incomplete, legacy
}

enum HealthSleepScoreReason: String, Sendable {
    case legacyCapture, missingCompletion, incompleteTransfer, multipleSessions, missingProvenance, inboxReadIncomplete
    case invalidInterval, missingBed, misalignedBed, incompleteCoverage, noSleep, unobservedOnset
}

/// Millisecond bedtime from the completion marker (or nil for automatic onset) and its fully observed scoring grid.
struct HealthSleepScoreBoundary: Sendable {
    let confirmedBed: Date
    let gridStart: Date
    let isAutomatic: Bool

    init(confirmedBed: Date, gridStart: Date, isAutomatic: Bool = false) {
        self.confirmedBed = confirmedBed
        self.gridStart = gridStart
        self.isAutomatic = isAutomatic
    }

    var hasUnobservedLeadIn: Bool { !isAutomatic && confirmedBed != gridStart }
    var adapterVersion: String {
        if isAutomatic { return "Loxis-V2-auto-onset-grid-v1" }
        return hasUnobservedLeadIn ? "Loxis-V2-first-full-bed-grid-v1" : "Loxis-V2-exact-bed-grid-v1"
    }
}

/// One authoritative score and its actual scoring interval. Comparison models
/// and coarse motion-only sessions never provide reference-score inputs.
struct HealthSleepScoreAssessment: Sendable {
    let completion: HealthSleepCompletion
    let result: SleepScoreResult?
    let reason: HealthSleepScoreReason?
    let sessionID: String?
    let start: Date?
    let end: Date?
    let observedEpochs: Int
    let expectedEpochs: Int
    let boundary: HealthSleepScoreBoundary?
    var latencyMinutes: Double? { result?.breakdown?.latencyMinutes }
    // The identity comes from the model that produced the stages.
    let stageModelVersion: String?
    var algorithmVersion: String { SleepScoreV1424.version }
    var value: Int? { result?.value }
}

/// Separate estimated wellness result for a proven observed prefix only.
struct HealthEstimatedPrefixSleepScore: Sendable {
    let value: Int
    let coverage: Double
    let missingTailMs: Int64
    let version: String
    let observedStart: Date
    let observedEnd: Date
    let expectedEnd: Date
}

/// Based on qualified recorded intervals only. No bed, wake, expected end or
/// missing-tail estimate is inferred. Never substitutes for scoreAssessment.
struct HealthRecordedStageEstimate: Sendable {
    let value: Int
    let observedStart: Date
    let observedEnd: Date
    let observedMinutes: Double
    let asleepMinutes: Double
    let coverage: Double
}

enum HealthEstimatedPrefixReason: String, Sendable {
    case missingEvidence, invalidEvidence, multipleSessions, incompleteTransfer, missingProvenance, inboxReadIncomplete
    case incompleteCoverage, missingTail, unobservedOnset, noSleep, recordedCoverage
}

struct HealthSleepCoverage {
    let observedSeconds: Double
    let expectedSeconds: Double

    init(asleepSeconds: Double, awakeSeconds: Double, expectedSeconds: Double) {
        observedSeconds = asleepSeconds + awakeSeconds
        self.expectedSeconds = expectedSeconds
    }

    var observedCoverage: Double { expectedSeconds > 0 ? min(1, observedSeconds / expectedSeconds) : 0 }
    var sufficientCoverage: Bool { observedCoverage >= 0.80 }
    var unobservedSeconds: Double { max(0, expectedSeconds - observedSeconds) }
}

/// A session-bound observation of a wake cue, not proof of delivered sensor
/// data, physiological wake time, or a complete scoreable night.
struct HealthObservedRecordingEnd: Sendable {
    enum Source: Int, Sendable { case manual = 1, behavior = 2, system = 3 }
    let date: Date
    let source: Source
}

struct HealthNightSummary {
    var observedRecordingEnd: HealthObservedRecordingEnd? = nil
    let end: Date
    let windows: [HealthActivityWindow]
    let coverageMinutes: Double
    let minSpO2: Double?
    let medianRMSSDMs: Double?
    let minHR: Double?
    let meanRespiratoryRate: Double?
    let sleepEfficiencyPercent: Double?
    let stageCoverage: HealthSleepCoverage
    let scoreAssessment: HealthSleepScoreAssessment
    // Older heuristic sleep estimate, retained only on legacy non-V2 nights.
    let legacySleepScore: Int?
    var estimatedPrefixScore: HealthEstimatedPrefixSleepScore? = nil
    var estimatedPrefixReason: HealthEstimatedPrefixReason? = nil
    var recordedStageEstimate: HealthRecordedStageEstimate? = nil
    // A presentation decision only. Never authorizes full scoring, baseline or export.
    fileprivate var isolatedRecordedStart: Int64? = nil
    var displaysIsolatedRecording: Bool { isolatedRecordedStart != nil }
    // The other recording is still real and remains separately inspectable.
    var otherObservedRecording: DateInterval? = nil
    var displayedPartialSleepScore: Int? { estimatedPrefixScore?.value ?? recordedStageEstimate?.value }
    var sleepScore: Int? { scoreAssessment.value }
    fileprivate let energySleepDay: EnergySleepDay?
    let stageWindows: [HealthSleepStageWindow]
    // Coalesced purely for plotting; independent export decisions use the original windows.
    let chartRuns: [HealthSleepStageWindow]
    let hasV2Capture: Bool
    var motionOnlyEstimate: Bool = false
    var stageModelVersion: String? {
        let labels = Set(stageWindows.filter(\.isV2).map { $0.stageModelVersion ?? CoreMLSleepStageV2.v2Label })
        return labels.isEmpty ? nil : labels.sorted().joined(separator: " / ")
    }
    var v2Diagnostics: [SleepV2SessionDiagnostic] = []
    var nightReport: SleepNightReport? = nil
    var overnightOdi: OvernightOdiAnalytics.Result? = nil
    var inferredV4Label: String? = nil
    var displayStageModelVersion: String? { inferredV4Label ?? stageModelVersion }
    fileprivate let completeForReadiness: Bool
    fileprivate let pairedValues: [(Date, Double, Double)]
    let meanSpO2: Double?
    let medianSDNNMs: Double?
    // Only measured, approved values from this selected night; distinct sources are never averaged together.
    var trendWristMedians: [String: Double] = [:]
    let medianWristCelsius: Double?
    let medianHR: Double?
    var wristDeltaCelsius: Double?
    fileprivate let pairedWindows: Int
    fileprivate let pairedMinutes: Double
    fileprivate let pairedSpan: TimeInterval
    var usableForBaseline: Bool {
        completeForReadiness && pairedWindows >= 8 && pairedMinutes >= 20 && pairedSpan >= 3 * 3600
    }
}

/// Display-only terminal recording whose duration is not measured sleep.
struct HealthUnconfirmedRecording: Identifiable {
    let start, end: Date
    let recordedEpochs, motionEpochs: Int
    struct RecordedStages {
        let asleep, awake, core, deep, rem: Double
        let coverage: Double
    }
    var estimatedStages: RecordedStages? = nil
    var id: Date { start }
    var durationMinutes: Double { Double(recordedEpochs) / 2 }
}

struct HealthDashboardSummary {
    // Experimental personal-relative index; never a clinical/readiness recommendation.
    let readiness: Int?
    let readinessIsProvisional: Bool
    let baselineNights: Int
    let latestNight: HealthNightSummary?
    let nights: [HealthNightSummary]
    let energyScore: EnergyScoreResult?
    var energyDays: [EnergyDashboardDay] = []
    var naps: [HealthNapSummary] = []
    var unconfirmedRecordings: [HealthUnconfirmedRecording] = []

    // Link notifications reuse the current snapshot; user/foreground retries
    // can rerun the model or hydration even without a new content revision.
    var hasRetryableV2Failure: Bool {
        nights.contains { night in night.v2Diagnostics.contains {
            [.hydrationReadError, .hydrationMissingRow, .hydrationMismatch, .hydrationInvalidPayload,
             .predictorError, .predictorUnavailable, .invalidPrediction].contains($0.reason)
        } }
    }
}

// Per-dashboard, in-memory cache. Stored health records are immutable by ID. Include payload
// presence because an incomplete transfer can expose only headers until its final row arrives.
// Retain stage outputs only, never raw beat data. The caller replaces this cache every snapshot.
struct HealthV2NightCache {
    private struct Entry {
        let records, markers, withBeats: Set<String>
        let stages: [HealthSleepStageWindow]
    }
    private var entries = [Int64: Entry]()
    private struct InferenceEntry {
        let records, markers, withBeats: Set<String>
        let diagnostics: [SleepV2SessionDiagnostic]
        let alignedTemperatures: [[HealthRecord?]]
        let authorization: UUID?
        let approvedCaptureIDs: Set<String>
        let featureVersion: String
        let result: CoreMLSleepStageV2.Inference
    }
    private var inferenceEntries = [Int64: InferenceEntry]()

    mutating func infer(_ validation: CoreMLSleepStageV2.Validation, reusing previous: Self,
                        authorization: UUID? = nil, scoreEligibleIDs: Set<String> = [],
                        predictV4: CoreMLSleepStageV2.Predictor = CoreMLSleepStageV2.bundledV4Prediction)
        -> CoreMLSleepStageV2.Inference {
        let sessions = validation.sessions
        let records = sessions.flatMap(\.records)
        guard let key = records.map(\.startMs).min() else { return CoreMLSleepStageV2.inferPrimary(validation, predictV4: predictV4) }
        let temperatures = sessions.map(\.temperatures)
        let featureVersion = CoreMLSleepStageV2.featureVersion
        let ids = Set(records.map(\.id)), markers = Set(sessions.map { $0.marker.id })
        let withBeats = Set(records.lazy.filter { $0.payloadBase64 != nil }.map(\.id))
        let approved = ids.union(markers).intersection(scoreEligibleIDs)
        if let hit = previous.inferenceEntries[key], hit.records == ids, hit.markers == markers,
           hit.withBeats == withBeats, hit.diagnostics == validation.diagnostics,
           hit.alignedTemperatures == temperatures, hit.authorization == authorization,
           hit.approvedCaptureIDs == approved, hit.featureVersion == featureVersion {
            inferenceEntries[key] = hit
            return hit.result
        }
        let result = CoreMLSleepStageV2.inferPrimary(validation, predictV4: predictV4)
        // Never cache failures (even when a sibling session succeeded).
        if !result.stages.isEmpty, !result.diagnostics.contains(where: {
            [.predictorUnavailable, .predictorError, .invalidPrediction].contains($0.reason)
        }) {
            inferenceEntries[key] = .init(records: ids, markers: markers, withBeats: withBeats,
                                          diagnostics: validation.diagnostics, alignedTemperatures: temperatures,
                                          authorization: authorization, approvedCaptureIDs: approved,
                                          featureVersion: featureVersion, result: result)
        }
        return result
    }

    mutating func stages(records: [HealthRecord], markers: [HealthRecord], nowMs: Int64? = nil, reusing previous: Self,
                         predict: ([HealthRecord], [HealthRecord]) -> [HealthSleepStageWindow] = {
                             CoreMLSleepStageV2.stages(records: $0, markers: $1)
                         }) -> [HealthSleepStageWindow] {
        let resolved = CoreMLSleepStageV2.resolvedMarkers(records: records, markers: markers, nowMs: nowMs)
        guard let key = records.map(\.startMs).min(), !resolved.isEmpty else { return [] }
        let ids = Set(records.map(\.id)), markerIDs = Set(resolved.map(\.id))
        let withBeats = Set(records.lazy.filter { $0.payloadBase64 != nil }.map(\.id))
        if let hit = previous.entries[key], hit.records == ids, hit.markers == markerIDs, hit.withBeats == withBeats {
            entries[key] = hit
            return hit.stages
        }
        let result = predict(records, resolved)
        if !result.isEmpty {
            entries[key] = Entry(records: ids, markers: markerIDs, withBeats: withBeats, stages: result)
        }
        return result
    }
}

struct HealthV2InferenceProvider {
    let run: (CoreMLSleepStageV2.Validation) -> CoreMLSleepStageV2.Inference
}

enum HealthAnalytics {
    static func dashboard(records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current,
                          allowMarkerlessRecovery: Bool = true,
                          classifier: any HealthWindowClassifying = MotionWindowClassifier(),
                          stageClassifier: any HealthSleepStageClassifying = HeuristicSleepStageClassifier(),
                          profile: HealthUserProfile? = nil,
                          trustedOxygenStreams: [String:String] = [:],
                          scoreEligibleIDs: Set<String> = [],
                          boundedObservationIDs: Set<String> = [],
                          hydration: [Int64: SleepV2Hydration]? = nil,
                          unreadableHeaderCount: Int = 0,
                          trendMonth: Bool = false, trendWeekTemperature: Bool = false,
                          v2Inference: HealthV2InferenceProvider? = nil,
                          v2Stages: (([HealthRecord], [HealthRecord]) -> [HealthSleepStageWindow])? = nil) -> HealthDashboardSummary {
        // Calendar noon splits overnight sessions, without breaking a night at midnight or DST.
        func nightKey(_ date: Date) -> Date {
            let day = calendar.startOfDay(for: date)
            if calendar.component(.hour, from: date) < 12 {
                return calendar.date(byAdding: .day, value: -1, to: day) ?? day
            }
            return day
        }
        // Conflicting UUID replays cannot train scores, even if a caller
        // supplied an otherwise trusted ID. Identical immutable replay is fine.
        let conflicting = Set(Dictionary(grouping: records.filter { $0.isSleepFeature || $0.kind == "sleepState" }, by: \.id)
            .filter { _, rows in guard let first = rows.first else { return false }; return rows.dropFirst().contains { $0 != first } }.keys)
        let eligibleScoreIDs = unreadableHeaderCount == 0 ? scoreEligibleIDs.subtracting(conflicting) : []
        let lower = calendar.date(byAdding: .day, value: trendMonth ? -45 : (trendWeekTemperature ? -22 : -16), to: now) ?? now
        let startMs = Int64(lower.timeIntervalSince1970 * 1000), endMs = Int64(now.timeIntervalSince1970 * 1000)
        let grantIDs = unreadableHeaderCount == 0 ? boundedObservationIDs.subtracting(conflicting) : []
        let boundaries = records.filter { $0.kind == "sleepState" && $0.startMs >= startMs && $0.endMs <= endMs }
        let wakeEvidence = Dictionary(grouping: records.filter { $0.isObservedRecordingEnd }, by: \.startMs)
        let temperatures = temperatureIndex(records: records, scoreEligibleIDs: eligibleScoreIDs, through: endMs)
        let partition = SleepSessionPartition(records: records.filter { row in
            guard let start = SleepSessionPartition.sessionStart(row), start >= max(0, startMs),
                  start <= endMs, row.endMs <= endMs else { return false }
            return row.sleepObservationEvidence.map { $0.actualStopMs <= endMs } ?? true
        }, authorizedIDs: eligibleScoreIDs)
        var partitionByNight = [Date: [SleepSessionPartition.Session]]()
        var excludedStarts = Set<Int64>()
        var napSummaries: [HealthNapSummary] = []
        var unconfirmed: [HealthUnconfirmedRecording] = []
        for session in partition.sessions {
            switch session.role {
            case .diagnostic, .nap:
                excludedStarts.insert(session.startMs)
                // A successfully released diagnostic grid can be a whole night
                // (e.g. low-battery termination). Never hide it or turn it into
                // a completed sleep session, nap, readiness or Energy input.
                if session.role == .diagnostic, session.context?.values["role"] == 0,
                   session.activeEpochs >= 60, session.markers.isEmpty {
                    let active = session.epochs.dropFirst(session.preEpochs)
                    let motion = active.filter {
                        $0.quality == "measured" && ($0.values["accSamples"] ?? 0) >= 675 &&
                        $0.values["motionVariance"] != nil
                    }.count
                    var recording = HealthUnconfirmedRecording(
                        start: session.start.addingTimeInterval(Double(session.preEpochs) * 30),
                        end: session.end, recordedEpochs: active.count, motionEpochs: motion)
                    // A terminal diagnostic is not a complete night. It may
                    // nonetheless have a usable, locally authorized captured
                    // grid. Infer only its observed intervals; never add it
                    // to confirmed sleep/energy/readiness or export.
                    if allowMarkerlessRecovery, let context = session.context,
                       hydration == nil || hydration?[session.startMs] == .loaded {
                        let marker = HealthRecord(id: context.id, kind: "sleepSession",
                            startMs: session.startMs, endMs: session.endMs,
                            values: ["epochs": Double(session.epochs.count), "preEpochs": Double(session.preEpochs)],
                            source: "wear", quality: "measured")
                        let validation = CoreMLSleepStageV2.validate(records: session.epochs, markers: [marker],
                            explicitMarkerIDs: [], hydration: hydration).aligningTemperatures(temperatures)
                        if let validated = validation.sessions.first {
                            let stages = v2Stages?(session.epochs, [marker]) ??
                                (v2Inference?.run(validation) ?? CoreMLSleepStageV2.inferPrimary(validation)).stages
                            if let estimate = recordedStageEstimate(session: validated, stageWindows: stages,
                                                                    authorizedIDs: eligibleScoreIDs).0 {
                                let byID = Dictionary(grouping: stages, by: \.recordID)
                                var awake = 0, core = 0, deep = 0, rem = 0
                                for i in session.preEpochs..<validated.records.count {
                                    let row = validated.records[i]
                                    guard let w = byID[row.id]?.first,
                                          supportsScoreEpoch(w, session: validated, index: i) else { continue }
                                    switch w.stage {
                                    case .awake: awake += 1
                                    case .light: core += 1
                                    case .deep: deep += 1
                                    case .rem: rem += 1
                                    case .unknown: break
                                    }
                                }
                                recording.estimatedStages = .init(asleep: estimate.asleepMinutes,
                                    awake: Double(awake) / 2, core: Double(core) / 2,
                                    deep: Double(deep) / 2, rem: Double(rem) / 2, coverage: estimate.coverage)
                            }
                        }
                    }
                    unconfirmed.append(recording)
                }
                if session.role == .nap, let summary = napSummary(session, temperatures: temperatures,
                    hydration: hydration, v2Inference: v2Inference, v2Stages: v2Stages) {
                    napSummaries.append(summary)
                }
            case .main, .legacy, .unresolved:
                partitionByNight[nightKey(session.start), default: []].append(session)
            }
        }

        var seen = Set<String>(), groups = [Date: [HealthRecord]]()
        var markers = [Date: [HealthRecord]]()
        var observations = [Date: [HealthRecord]]()
        var rawObservationStarts = Set<Int64>()
        for r in records where r.kind == "sleepObservationV1" {
            rawObservationStarts.insert(r.startMs) // A malformed or competing proof must not disappear in filtering.
            guard (try? r.validate()) != nil, let proof = r.sleepObservationEvidence,
                  r.startMs >= max(0, startMs), r.endMs <= endMs, proof.actualStopMs <= endMs,
                  !excludedStarts.contains(r.startMs), seen.insert(r.id).inserted else { continue }
            let date = Date(timeIntervalSince1970: Double(r.startMs) / 1000)
            observations[nightKey(date), default: []].append(r)
        }
        for r in records where ["overnightWindow", "sleepEpoch", "sleepSession"].contains(r.kind) && ["wear","samsung"].contains(r.source) {
            // An explicitly empty V2 epoch is part of the completed transfer, not an observation.
            guard r.quality == "measured" || (r.kind == "sleepEpoch" && r.quality == "unknown"),
                  (try? r.validate()) != nil, r.startMs >= max(0, startMs), r.endMs > r.startMs, r.endMs <= endMs,
                  r.endMs - r.startMs <= (r.kind == "sleepSession" ? 43_200_000 : 300_000), seen.insert(r.id).inserted else { continue }
            if let session = SleepSessionPartition.sessionStart(r), excludedStarts.contains(session) { continue }
            let start = Date(timeIntervalSince1970: Double(r.startMs) / 1000)
            if r.kind == "sleepSession" {
                markers[nightKey(start), default: []].append(r)
            } else {
                let key = r.kind == "sleepEpoch" ? r.values["sessionMs"].flatMap { Int64(exactly: $0) } : nil
                let session = key.flatMap { $0 >= startMs && $0 <= r.startMs && r.startMs - $0 < 43_200_000 ? $0 : nil }
                let date = session.map { Date(timeIntervalSince1970: Double($0) / 1000) } ?? start
                groups[nightKey(date), default: []].append(r)
            }
        }

        let keys = Set(groups.keys).union(markers.keys).union(observations.keys).union(partitionByNight.keys).sorted()
        let competingCompletionDays = Dictionary(grouping: partition.sessions.filter {
            $0.role == .main || $0.role == .legacy || $0.role == .unresolved
        }) { session -> DateComponents in
            var captureCalendar = calendar
            if let zone = session.zone { captureCalendar.timeZone = zone }
            return captureCalendar.dateComponents([.year, .month, .day], from: session.end)
        }
        let dailyCompetitors = Set(competingCompletionDays.values.filter { sessions in
            sessions.count > 1 && sessions.contains { $0.role == .main }
        }.flatMap { $0.map(\.startMs) })

        // The noon UI split is not an authorization boundary. A competing
        // session from an adjacent displayed night can overlap the proven
        // prefix or its missing tail; do not score either chosen cluster.
        let allRows = groups.values.flatMap { $0 } + markers.values.flatMap { $0 }
        let allObservations = observations.values.flatMap { $0 }
        var overlappingProofs = Set<String>()
        for observation in allObservations {
            guard let proof = observation.sleepObservationEvidence else { continue }
            let other = allRows.contains { row in
                guard row.startMs < proof.actualStopMs, row.endMs > proof.sessionMs else { return false }
                return row.kind != "sleepEpoch" || row.values["sessionMs"] != Double(proof.sessionMs)
            }
            let otherObservation = allObservations.contains { row in
                guard row.id != observation.id, let evidence = row.sleepObservationEvidence else { return false }
                return evidence.sessionMs < proof.actualStopMs && evidence.actualStopMs > proof.sessionMs
            }
            if other || otherObservation { overlappingProofs.insert(observation.id) }
        }
        let markerlessNowMs: Int64? = allowMarkerlessRecovery ? endMs : nil
        var dashboardNights: [EnergyDashboardAdapter.Night] = []
        var nights = keys.map { key in
            let sessions = partitionByNight[key] ?? []
            let sole = sessions.count == 1 ? sessions.first : nil
            let context = sole?.role == .main ? sole?.context : nil
            let ambiguous = sessions.count > 1 || sessions.contains {
                $0.isAmbiguous || dailyCompetitors.contains($0.startMs)
            }
            let unresolved = sole?.role == .unresolved
            var captureCalendar = calendar
            if let zone = sole?.zone, context != nil { captureCalendar.timeZone = zone }
            // Inspect the only two disjoint capture candidates. A third candidate
            // on either completion day, even across the noon split, is a veto.
            let pairStarts = Set(sessions.map(\.startMs))
            let mayIsolate: Bool = {
                guard allowMarkerlessRecovery, sessions.count == 2, pairStarts.isDisjoint(with: rawObservationStarts),
                      let early = sessions.min(by: { $0.startMs < $1.startMs }) else { return false }
                // A capture role is not a physiological stage: Wear also assigns
                // "main" after a manually marked bedtime or a quiet start.
                // Preserve that role, but do not select a different interval when
                // an independent ASLEEP report intersects the earlier recording.
                let states = boundaries.filter {
                    $0.isNativeSleepBoundary && $0.startMs >= early.startMs - 43_200_000 && $0.startMs <= early.endMs
                }
                let before = states.filter { $0.startMs < early.startMs }
                let lastTransition = before.map(\.startMs).max()
                guard !states.contains(where: {
                    ($0.startMs >= early.startMs || $0.startMs == lastTransition) && $0.values["asleep"] == 1
                }) else { return false }
                let validatedIDs = Set(((groups[key] ?? []) + (markers[key] ?? [])).map(\.id))
                return sessions.allSatisfy { s in
                    var cal = calendar
                    if let zone = s.zone { cal.timeZone = zone }
                    let day = cal.dateComponents([.year, .month, .day], from: s.end)
                    return !s.isAmbiguous && (s.role == .legacy || s.role == .main) &&
                        hydration?[s.startMs] == .loaded && !s.epochs.isEmpty &&
                        (s.markers + s.epochs).allSatisfy { eligibleScoreIDs.contains($0.id) && validatedIDs.contains($0.id) } &&
                        (competingCompletionDays[day] ?? []).allSatisfy { pairStarts.contains($0.startMs) }
                }
            }()
            var night = summarize(groups[key] ?? [], markers: markers[key] ?? [], observations: observations[key] ?? [],
                      overlappingProofs: overlappingProofs, nowMs: markerlessNowMs, classifier: classifier,
                      stageClassifier: stageClassifier, v2Stages: v2Stages, hydration: hydration,
                      v2Inference: v2Inference, calendar: captureCalendar, scoreEligibleIDs: eligibleScoreIDs,
                      temperatures: temperatures, inboxReadIncomplete: unreadableHeaderCount > 0,
                      originalPartitionCount: ambiguous ? max(2, sessions.count) : sessions.count,
                      captureContext: context, classificationUnresolved: unresolved, mayIsolate: mayIsolate)
            if let focus = night.isolatedRecordedStart, let other = sessions.first(where: { $0.startMs != focus }) {
                night.otherObservedRecording = DateInterval(start: other.start, end: other.end)
            }
            // Join only display metadata. Keep the independent recording endpoint
            // out of partitioning, hydration, score inputs, exports and coverage.
            if let sole, !ambiguous, !unresolved, !sole.epochs.isEmpty,
               let rows = wakeEvidence[sole.startMs], let evidence = rows.first,
               rows.allSatisfy({ $0 == evidence }), grantIDs.contains(evidence.id),
               sole.epochs.allSatisfy({ grantIDs.contains($0.id) }),
               evidence.endMs <= endMs, (try? evidence.validate()) != nil,
               !partition.sessions.contains(where: { other in
                   other.startMs != sole.startMs && other.startMs < evidence.endMs && other.endMs > sole.startMs
               }),
               let raw = evidence.values["wakeSource"].flatMap(Int.init(exactly:)),
               let source = HealthObservedRecordingEnd.Source(rawValue: raw) {
                night.observedRecordingEnd = .init(date: Date(timeIntervalSince1970: Double(evidence.endMs) / 1000),
                                                   source: source)
            }
            // A verified legacy night's embedded values remain display-only. For Samsung,
            // use the very same selected main episode and authorized minutes as the Energy adapter.
            if !night.usableForBaseline || ambiguous || unresolved { night.trendWristMedians.removeAll() }
            if !ambiguous, !unresolved, sole != nil, night.scoreAssessment.completion == .explicit,
               let day = night.energySleepDay, day.evidence.sessionID == night.scoreAssessment.sessionID,
               day.evidence.isComplete(in: captureCalendar.timeZone), day.episodes.count == 1,
               let episode = day.episodes.first, !episode.isNap,
               let rows = measuredNightMinutes(index: temperatures, start: episode.start, end: episode.end),
               let value = median(rows.compactMap { $0.values["skinTempCelsius"] }) {
                night.trendWristMedians["samsung"] = value
            }
            if let sole, !ambiguous, !unresolved, !trustedOxygenStreams.isEmpty {
                night.overnightOdi = OvernightOdiAnalytics.night(records: records, attestedStreams: trustedOxygenStreams,
                    startMs: sole.startMs, endMs: sole.endMs)
            }
            if !sessions.isEmpty {
                var evidence = night.energySleepDay
                if let sleep = evidence, let zone = sole?.zone, context != nil, !sleep.episodes.isEmpty {
                    let naps = partition.sessions.compactMap { session -> EnergySleepEpisode? in
                        guard session.zone == zone, captureCalendar.startOfDay(for: session.end) == sleep.date
                        else { return nil }
                        return session.napEpisode
                    }
                    evidence = .init(date: sleep.date, episodes: (sleep.episodes + naps).sorted { $0.start < $1.start },
                                     sleepingHR: sleep.sleepingHR, sleepingHRV: sleep.sleepingHRV, evidence: sleep.evidence)
                }
                let completions = ambiguous ? sessions : Array(sessions.prefix(1))
                let signalObservation: EnergyRecordedSignals?
                if let sole, !ambiguous, !unresolved, (observations[key] ?? []).count <= 1,
                   (observations[key] ?? []).allSatisfy({ eligibleScoreIDs.contains($0.id) && !overlappingProofs.contains($0.id) }) {
                    signalObservation = EnergyDashboardAdapter.recordedSignals(session: sole, authorizedIDs: eligibleScoreIDs,
                        validatedIDs: Set((groups[key] ?? []).map(\.id)))
                } else { signalObservation = nil }
                let bounded: EnergyBoundedObservation? = sole.flatMap { session in
                    !ambiguous && !unresolved && signalObservation != nil && hydration?[session.startMs] == .loaded &&
                    !(groups[key] ?? []).contains(where: { $0.kind == "overnightWindow" })
                        ? EnergyBoundedObservation.capture(session: session, proofs: observations[key] ?? [],
                            boundaries: boundaries, grantIDs: grantIDs, stages: night.stageWindows) : nil
                }
                // The fallback uses only the actual, quality-checked stage interval
                // already eligible for display. It is not a capture/wake confirmation.
                // Do not reinterpret incomplete or untrusted external boundary evidence.
                let stagedInterval = sole.flatMap { session -> EnergyRecordedStageInterval? in
                    guard !ambiguous, !unresolved, signalObservation != nil, hydration?[session.startMs] == .loaded,
                          (observations[key] ?? []).isEmpty else { return nil }
                    // Legacy state rows are not inputs to the duration factor. They
                    // cannot establish an original grant for a new HR comparison.
                    let hrGrant: Set<String> = boundaries.contains(where: {
                        $0.startMs >= session.startMs - 90_000 && $0.startMs <= session.endMs + 90_000 &&
                            !grantIDs.contains($0.id)
                    }) ? [] : grantIDs
                    let interval: (start: Date, end: Date, sleep: Double, observed: Double, coverage: Double)
                    let assessment = night.scoreAssessment
                    if let staged = night.recordedStageEstimate {
                        interval = (staged.observedStart, staged.observedEnd, staged.asleepMinutes,
                                    staged.observedMinutes, staged.coverage)
                    } else if assessment.completion == .explicit, let result = assessment.result,
                              result.value != nil, let minutes = result.breakdown?.timeAsleepMinutes,
                              let start = assessment.start, let end = assessment.end {
                        interval = (start, end, minutes, Double(assessment.observedEpochs) / 2, result.coverage)
                    } else { return nil }
                    return EnergyRecordedStageInterval.capture(start: interval.start, end: interval.end,
                        sleepMinutes: interval.sleep, observedMinutes: interval.observed, coverage: interval.coverage,
                        session: session, stages: night.stageWindows, scoreIDs: eligibleScoreIDs, currentGrantIDs: hrGrant)
                }
                // Never feed the isolated candidate to history or full Energy.
                // The only claim we can make here is the independently staged duration.
                let isolated = sessions.first { $0.startMs == night.isolatedRecordedStart }
                let isolatedInterval = isolated.flatMap { session -> EnergyRecordedStageInterval? in
                    guard let e = night.recordedStageEstimate else { return nil }
                    return EnergyRecordedStageInterval.capture(start: e.observedStart, end: e.observedEnd,
                        sleepMinutes: e.asleepMinutes, observedMinutes: e.observedMinutes, coverage: e.coverage,
                        session: session, stages: night.stageWindows, scoreIDs: eligibleScoreIDs, currentGrantIDs: [])
                }
                for session in completions {
                    dashboardNights.append(.init(end: session.end, zone: context != nil ? session.zone : nil,
                        sessionID: ambiguous ? nil : night.scoreAssessment.sessionID, evidence: evidence,
                        ambiguous: ambiguous, incomplete: unresolved,
                        missingCompletion: night.scoreAssessment.reason == .missingCompletion, recordedSignals: signalObservation,
                        stagedBPM: signalObservation == nil ? nil : EnergyDashboardAdapter.stagedBPM(session: session, sleep: evidence,
                                                                                                    stages: night.stageWindows), boundedObservation: bounded,
                        stagedInterval: stagedInterval, isolatedOwner: isolated?.startMs,
                        isolatedDuration: session.startMs == isolated?.startMs ? isolatedInterval : nil))
                }
            }
            return night
        }
        let energyDays = EnergyDashboardAdapter.days(now: now, viewerCalendar: calendar, profile: profile,
            nights: dashboardNights, activities: EnergyDashboardAdapter.activityDays(
                records: records, authorizedIDs: eligibleScoreIDs, through: now), historyDays: trendMonth ? 30 : 7
        ) { [nights] date, captureCalendar, authoritative in
            energyTemperature(nights: nights, index: temperatures, today: date, calendar: captureCalendar,
                              captureZone: authoritative ? captureCalendar.timeZone.identifier : nil)
        }
        guard let key = keys.last, var latest = nights.last else {
            return .init(readiness: nil, readinessIsProvisional: false, baselineNights: 0, latestNight: nil,
                         nights: [], energyScore: nil, energyDays: energyDays, naps: napSummaries, unconfirmedRecordings: unconfirmed)
        }
        let cutoff = calendar.date(byAdding: .day, value: -14, to: key) ?? key
        let prior = zip(keys.dropLast(), nights.dropLast()).filter { $0.0 >= cutoff && $0.1.usableForBaseline }.map { $0.1 }

        if let temp = latest.medianWristCelsius {
            let priorTemps = prior.compactMap(\.medianWristCelsius)
            if priorTemps.count >= 7, let base = median(priorTemps) { latest.wristDeltaCelsius = temp - base }
        }
        nights[nights.count - 1] = latest
        var readiness: Int?
        let start = latest.windows.first?.start ?? latest.end
        let midpoint = start.addingTimeInterval(latest.end.timeIntervalSince(start) / 2)
        let first = latest.pairedValues.filter { $0.0 < midpoint }, second = latest.pairedValues.filter { $0.0 >= midpoint }
        let baseHR = prior.isEmpty ? (first.count >= 4 ? median(first.map { $0.1 }) : nil) : median(prior.compactMap(\.medianHR))
        let baseSDNN = prior.isEmpty ? (first.count >= 4 ? median(first.map { $0.2 }) : nil) : median(prior.compactMap(\.medianSDNNMs))
        let recentHR = prior.isEmpty ? (second.count >= 4 ? median(second.map { $0.1 }) : nil) : latest.medianHR
        let recentSDNN = prior.isEmpty ? (second.count >= 4 ? median(second.map { $0.2 }) : nil) : latest.medianSDNNMs
        if calendar.isDate(latest.end, inSameDayAs: now), latest.usableForBaseline,
           let hr = recentHR, let sdnn = recentSDNN, let baseHR, let baseSDNN, baseHR > 0, baseSDNN > 0 {
            let hrChange = max(-1.0, min(1.0, (baseHR - hr) / (0.2 * baseHR)))
            let variabilityChange = max(-1.0, min(1.0, (sdnn - baseSDNN) / (0.4 * baseSDNN)))
            readiness = Int((50 + 25 * hrChange + 25 * variabilityChange).rounded())
        }
        return .init(readiness: readiness, readinessIsProvisional: readiness != nil && prior.count < 7,
                     baselineNights: prior.count, latestNight: latest, nights: nights,
                     energyScore: energyDays.last?.result, energyDays: energyDays, naps: napSummaries, unconfirmedRecordings: unconfirmed)
    }

    private static func napSummary(_ session: SleepSessionPartition.Session, temperatures: [Int64: HealthRecord],
                                   hydration: [Int64: SleepV2Hydration]?,
                                   v2Inference: HealthV2InferenceProvider?,
                                   v2Stages: (([HealthRecord], [HealthRecord]) -> [HealthSleepStageWindow])?) -> HealthNapSummary? {
        guard let context = session.context else { return nil }
        let interval = session.napInterval
        var windows: [HealthSleepStageWindow] = []
        if let marker = session.napInferenceMarker {
            let validation = CoreMLSleepStageV2.validate(records: session.epochs, markers: [marker],
                explicitMarkerIDs: Set(session.markers.map(\.id)), hydration: hydration).aligningTemperatures(temperatures)
            if !validation.sessions.isEmpty {
                let stages = v2Stages?(session.epochs, [marker]) ??
                    (v2Inference?.run(validation) ?? CoreMLSleepStageV2.inferPrimary(validation)).stages
                windows = stages.filter { $0.isV2 && $0.start >= interval.start && $0.end <= interval.end }
                if !windows.contains(where: { $0.stage != .unknown }) { windows = [] }
            }
        }
        let version = windows.first.map { $0.stageModelVersion ?? CoreMLSleepStageV2.v2Label }
        return .init(id: context.id, start: interval.start, end: interval.end,
                     durationMinutes: Int(interval.duration / 60), hasStages: !windows.isEmpty,
                     stageWindows: windows, stageModelVersion: version)
    }

    static func temperatureIndex(records: [HealthRecord], scoreEligibleIDs: Set<String>,
                                 through endMs: Int64 = .max) -> [Int64: HealthRecord] {
        let rows = records.filter {
            $0.isNightTemperature && scoreEligibleIDs.contains($0.id) && $0.endMs <= endMs && (try? $0.validate()) != nil
        }
        let minutes = Dictionary(grouping: rows) { $0.startMs / 60_000 }
        return minutes.compactMapValues { bucket in
            // Identical minute evidence may replay with another ID. Count it once.
            guard let first = bucket.min(by: { $0.id < $1.id }),
                  bucket.allSatisfy({ $0.startMs == first.startMs && $0.endMs == first.endMs && $0.values == first.values }),
                  let skin = first.values["skinTempCelsius"], (20...42).contains(skin) else { return nil }
            return first
        }
    }

    /// The index already rejected conflicts, invalid rows and unapproved peer IDs. Do not
    /// treat a spot or a partially covered adjacent minute as a measured whole-night value.
    private static func measuredNightMinutes(index: [Int64: HealthRecord], start: Date, end: Date) -> [HealthRecord]? {
        let lo = Int64((start.timeIntervalSince1970 * 1000).rounded())
        let hi = Int64((end.timeIntervalSince1970 * 1000).rounded())
        guard lo >= 0, hi > lo, hi - lo <= 43_200_000 else { return nil }
        let minutes = (lo / 60_000)...((hi - 1) / 60_000)
        let rows = minutes.compactMap { index[$0] }.filter { $0.startMs >= lo && $0.endMs < hi }
        return rows.count == minutes.count ? rows : nil
    }

    private static func energyTemperature(nights: [HealthNightSummary], index: [Int64: HealthRecord],
                                          today: Date, calendar: Calendar, captureZone: String?) -> EnergyTemperatureInput? {
        let sessions = nights.compactMap { night -> (EnergySleepDay, Date, Date)? in
            let score = night.scoreAssessment
            guard score.completion == .explicit, let day = night.energySleepDay,
                  day.evidence.sessionID == score.sessionID, day.episodes.count == 1,
                  day.evidence.timeZoneIdentifier == captureZone,
                  let episode = day.episodes.first, !episode.isNap else { return nil }
            return (day, episode.start, episode.end)
        }
        // The index and session dates use the same approved peer and capture calendar.
        let cutoff = calendar.date(byAdding: .day, value: -14, to: today) ?? today
        let version = "Loxis-night-wrist-temperature-v1"
        let days = Dictionary(grouping: sessions.filter { $0.0.date >= cutoff && $0.0.date <= today }) {
            calendar.startOfDay(for: $0.0.date)
        }
        let means = days.compactMapValues { sessions -> EnergyMeasuredValue? in
            guard sessions.count == 1, let (day, start, end) = sessions.first,
                  day.evidence.isComplete(in: calendar.timeZone), end > start else { return nil }
            guard let rows = measuredNightMinutes(index: index, start: start, end: end) else { return nil }
            var sum = 0.0, samples = 0.0
            for row in rows {
                guard let skin = row.values["skinTempCelsius"], let count = row.values["sampleCount"] else { return nil }
                sum += skin * count
                samples += count
            }
            guard samples > 0 else { return nil }
            return .init(value: sum / samples,
                         evidence: .init(sessionID: day.evidence.sessionID, source: "samsung", adapterVersion: version,
                                         observed: rows.count, expected: rows.count, complete: true, timeZoneIdentifier: captureZone),
                         statistic: .skinTemperatureCelsius)
        }
        guard let target = means[today] else { return nil }
        let prior = means.filter { $0.key >= cutoff && $0.key < today }.map { $0.value.value }
        guard prior.count >= 7, let baseline = median(prior) else { return nil }
        return .init(measuredMeanCelsius: target, personalBaselineCelsius: .init(
            value: baseline, evidence: .init(sessionID: target.evidence.sessionID, source: "samsung", adapterVersion: version,
                                             observed: prior.count, expected: prior.count, complete: true, timeZoneIdentifier: captureZone),
            statistic: .skinTemperatureCelsius))
    }

    // Readiness is based on measured HR and SDNN, never the model's output. Incomplete
    // transfers may display observations, but never enter the baseline or readiness score.
    private static func completeTransfers(_ capture: [HealthRecord], markers: [HealthRecord], nowMs: Int64? = nil) -> Bool {
        let resolved = CoreMLSleepStageV2.resolvedMarkers(records: capture, markers: markers, nowMs: nowMs)
        let sessions = Dictionary(grouping: capture) { $0.values["sessionMs"] ?? -1 }
        let ends = Dictionary(grouping: resolved, by: \.startMs)
        guard !sessions.isEmpty, sessions.count == ends.count else { return false }
        var lastEnd: Int64 = -1
        for key in ends.keys.sorted() {
            guard let list = ends[key], list.count == 1, let mark = list.first, key >= lastEnd,
                  let epochs = sessions[Double(key)], (60...1440).contains(epochs.count),
                  mark.values["epochs"] == Double(epochs.count),
                  mark.endMs - key == Int64(epochs.count) * 30_000 else { return false }
            for (i, epoch) in epochs.sorted(by: { $0.startMs < $1.startMs }).enumerated() {
                if epoch.startMs != key + Int64(i) * 30_000 || epoch.endMs - epoch.startMs != 30_000 { return false }
            }
            lastEnd = mark.endMs
        }
        return true
    }

    static func chartRuns(_ stages: [HealthSleepStageWindow]) -> [HealthSleepStageWindow] {
        var runs = [HealthSleepStageWindow]()
        for window in stages {
            if let last = runs.last, last.stage == window.stage, last.isV2 == window.isV2,
               last.stageModelVersion == window.stageModelVersion, last.end == window.start {
                runs[runs.count - 1] = .init(recordID: last.recordID, start: last.start, end: window.end,
                                              stage: last.stage, isV2: last.isV2, stageModelVersion: last.stageModelVersion)
            } else {
                runs.append(window)
            }
        }
        return runs
    }

    private static func relevantItems(records: [HealthRecord], markers: [HealthRecord]) -> [HealthRecord] {
        let items = (records + markers).sorted { $0.startMs < $1.startMs }
        guard !items.isEmpty else { return [] }
        var clusters: [(items: [HealthRecord], endMs: Int64)] = []
        for item in items {
            if let i = clusters.indices.last, item.startMs - clusters[i].endMs < 90 * 60 * 1000 {
                clusters[i].items.append(item)
                clusters[i].endMs = max(clusters[i].endMs, item.endMs)
            } else {
                clusters.append(([item], item.endMs))
            }
        }
        let weights = clusters.map { cluster -> Int64 in
            var total: Int64 = 0, start = cluster.items[0].startMs, end = cluster.items[0].endMs
            for item in cluster.items.dropFirst() {
                if item.startMs > end {
                    total += end - start
                    start = item.startMs; end = item.endMs
                } else {
                    end = max(end, item.endMs)
                }
            }
            return total + end - start
        }
        let primaryWeight = weights.max() ?? 0
        let hourMs: Int64 = 60 * 60 * 1000
        var kept: [HealthRecord] = []
        for (cluster, weight) in zip(clusters, weights) {
            if weight == primaryWeight || weight >= hourMs || weight * 2 >= primaryWeight {
                kept.append(contentsOf: cluster.items)
            }
        }
        return kept
    }

    private static func legacySleepScore(stageWindows: [HealthSleepStageWindow], coverageMinutes: Double,
                                   nightStart: Date) -> Int? {
        var asleep = 0.0, awake = 0.0, deep = 0.0, rem = 0.0
        var firstAsleepStart: Date?
        for window in stageWindows {
            let minutes = max(0, window.end.timeIntervalSince(window.start)) / 60
            switch window.stage {
            case .awake: awake += minutes
            case .deep:
                deep += minutes; asleep += minutes
                if firstAsleepStart == nil || window.start < (firstAsleepStart ?? window.start) { firstAsleepStart = window.start }
            case .rem:
                rem += minutes; asleep += minutes
                if firstAsleepStart == nil || window.start < (firstAsleepStart ?? window.start) { firstAsleepStart = window.start }
            case .light:
                asleep += minutes
                if firstAsleepStart == nil || window.start < (firstAsleepStart ?? window.start) { firstAsleepStart = window.start }
            case .unknown: break
            }
        }
        let classified = asleep + awake
        guard asleep > 0, classified >= 60, classified >= 0.5 * coverageMinutes, let firstAsleepStart else { return nil }
        func durationScore(_ minutes: Double) -> Double {
            if minutes < 420 { return 100 * minutes / 420 }
            if minutes <= 540 { return 100 }
            return max(60, 100 - (minutes - 540) / 6)
        }
        func restorativeScore(_ share: Double, lowerTarget: Double) -> Double {
            if share < lowerTarget { return 100 * share / lowerTarget }
            if share <= 0.25 { return 100 }
            return max(60, 100 - 100 * (share - 0.25))
        }
        let continuity = asleep / classified
        let continuityScore = continuity >= 0.90 ? 100 : max(0, min(100, 100 * (continuity - 0.50) / 0.40))
        let latency = max(0, firstAsleepStart.timeIntervalSince(nightStart) / 60)
        let latencyScore = latency <= 20 ? 100 : max(0, min(100, 100 * (80 - latency) / 60))
        let restorative = (restorativeScore(deep / asleep, lowerTarget: 0.15)
                           + restorativeScore(rem / asleep, lowerTarget: 0.20)) / 2
        let score = 0.40 * durationScore(asleep) + 0.30 * restorative
            + 0.20 * continuityScore + 0.10 * latencyScore
        return min(100, max(0, Int(score.rounded())))
    }

    /// Strict, explicit-completion adapter. For a fractional bedtime, start at
    /// the next UTC grid boundary and exclude the unobserved lead-in. The
    /// reference kernel then measures staged latency from that grid boundary.
    static func referenceSleepScore(capture: [HealthRecord], explicitMarkers: [HealthRecord],
                                    stageWindows: [HealthSleepStageWindow], recovered: Bool,
                                    hasV2: Bool, calendar: Calendar,
                                    scoreEligibleIDs: Set<String>,
                                    originalSessionCount: Int? = nil, inboxReadIncomplete: Bool = false,
                                    captureContext: HealthRecord? = nil,
                                    classificationUnresolved: Bool = false) -> (HealthSleepScoreAssessment, EnergySleepDay?) {
        let modelVersion = stageWindows.first(where: \.isV2).map { $0.stageModelVersion ?? CoreMLSleepStageV2.v2Label }
        func unavailable(_ reason: HealthSleepScoreReason, _ completion: HealthSleepCompletion,
                         marker: HealthRecord? = nil, start: Date? = nil, end: Date? = nil,
                         observed: Int = 0, expected: Int = 0,
                         result: SleepScoreResult? = nil, energyDay: EnergySleepDay? = nil,
                         boundary: HealthSleepScoreBoundary? = nil) -> (HealthSleepScoreAssessment, EnergySleepDay?) {
            (.init(completion: completion, result: result, reason: reason, sessionID: marker?.id,
                   start: start, end: end, observedEpochs: observed, expectedEpochs: expected,
                   boundary: boundary, stageModelVersion: modelVersion), energyDay)
        }
        guard hasV2 else { return unavailable(.legacyCapture, .legacy) }
        if inboxReadIncomplete { return unavailable(.inboxReadIncomplete, explicitMarkers.isEmpty ? .incomplete : .explicit) }
        // The visible chart can retain a single dominant cluster, but that
        // selection must not silently certify it as the only real session.
        // A competing session left after partitioning withholds both scores.
        if (originalSessionCount ?? explicitMarkers.count) > 1 {
            return unavailable(.multipleSessions, explicitMarkers.isEmpty ? .incomplete : .explicit)
        }
        if classificationUnresolved { return unavailable(.incompleteTransfer, .incomplete) }
        guard !explicitMarkers.isEmpty else {
            return unavailable(.missingCompletion, recovered ? .recovered : .incomplete)
        }
        guard capture.allSatisfy({ (try? $0.validate()) != nil }),
              explicitMarkers.allSatisfy({ (try? $0.validate()) != nil }),
              completeTransfers(capture, markers: explicitMarkers) else {
            return unavailable(.incompleteTransfer, .incomplete)
        }
        guard explicitMarkers.count == 1, let marker = explicitMarkers.first else {
            return unavailable(.multipleSessions, .explicit)
        }
        guard scoreEligibleIDs.contains(marker.id),
              capture.allSatisfy({ scoreEligibleIDs.contains($0.id) }) else {
            return unavailable(.missingProvenance, .explicit, marker: marker,
                               expected: capture.count)
        }
        guard let session = CoreMLSleepStageV2.validatedSessions(records: capture, markers: [marker]).first else {
            return unavailable(.incompleteCoverage, .explicit, marker: marker,
                               expected: capture.count)
        }
        let start = Date(timeIntervalSince1970: Double(marker.startMs) / 1000)
        let end = Date(timeIntervalSince1970: Double(marker.endMs) / 1000)
        let windows = Dictionary(grouping: stageWindows, by: \.recordID)
        var stages = [SleepScoreStage]()
        stages.reserveCapacity(session.records.count)
        for i in session.records.indices {
            let row = session.records[i]
            let at = Date(timeIntervalSince1970: Double(row.startMs) / 1000)
            guard let matches = windows[row.id], matches.count == 1, let window = matches.first,
                  supportsScoreEpoch(window, session: session, index: i), window.start == at,
                  window.end == at.addingTimeInterval(30) else { stages.append(.unknown); continue }
            switch window.stage {
            case .awake: stages.append(.wake)
            case .light: stages.append(.light)
            case .deep: stages.append(.deep)
            case .rem: stages.append(.rem)
            case .unknown: stages.append(.unknown)
            }
        }
        let known = stages.filter { $0 != .unknown }.count
        // Cardiac components can use complete explicitly measured active slots
        // even if there is no confirmed manual bed boundary. They carry their
        // own Loxis statistic/version and never establish full sleep duration.
        let captureZone = captureContext?.timeZoneIdentifier
        let cardiacDay = linkedSleepCardiacDay(session: session, stages: stages, calendar: calendar,
                                              captureZone: captureZone)
        let bedMs = marker.values["bedMs"].flatMap { Int64(exactly: $0) }
        let isAutoConfirmed = bedMs == nil &&
            captureContext?.values["role"] == 1 &&
            captureContext?.values["confirmation"] == 2
        let boundary: HealthSleepScoreBoundary
        let offset: Int
        let gridStart: Date
        let scoring: [SleepScoreStage]
        let observed: Int
        if let bedMs {
            guard bedMs >= marker.startMs, bedMs < marker.endMs else {
                return unavailable(.misalignedBed, .explicit, marker: marker, start: start, end: end,
                                   observed: known, expected: stages.count, energyDay: cardiacDay)
            }
            offset = Int((bedMs - marker.startMs + 29_999) / 30_000)
            gridStart = start.addingTimeInterval(Double(offset) * 30)
            boundary = HealthSleepScoreBoundary(
                confirmedBed: Date(timeIntervalSince1970: Double(bedMs) / 1000), gridStart: gridStart)
            scoring = Array(stages.dropFirst(offset))
            observed = scoring.filter { $0 != .unknown }.count
            guard !scoring.isEmpty else {
                return unavailable(.misalignedBed, .explicit, marker: marker, start: gridStart, end: end,
                                   energyDay: cardiacDay, boundary: boundary)
            }
            if boundary.hasUnobservedLeadIn, scoring.first?.isSleep == true, observed == scoring.count {
                // Onset may precede the grid start. Withhold the zero-latency
                // contribution when the first fully observed slot is already asleep.
                return unavailable(.unobservedOnset, .explicit, marker: marker, start: gridStart, end: end,
                                   observed: observed, expected: scoring.count, energyDay: cardiacDay, boundary: boundary)
            }
        } else if isAutoConfirmed {
            let pre = min(max(0, Int(marker.values["preEpochs"] ?? 0)), stages.count)
            let onsetIndex = stages.indices.dropFirst(pre).first { i in
                guard stages[i].isSleep, i + 10 <= stages.count else { return false }
                if stages[i..<(i + 10)].allSatisfy({ $0.isSleep }) { return true }
                guard i + 20 <= stages.count else { return false }
                let long = stages[i..<(i + 20)]
                return !long.contains(.unknown) && long.filter({ $0.isWake }).count <= 1
            } ?? stages.indices.prefix(pre).first { i in
                guard stages[i].isSleep, i + 10 <= stages.count else { return false }
                if stages[i..<(i + 10)].allSatisfy({ $0.isSleep }) { return true }
                guard i + 20 <= stages.count else { return false }
                let long = stages[i..<(i + 20)]
                return !long.contains(.unknown) && long.filter({ $0.isWake }).count <= 1
            }
            guard let onsetIndex, onsetIndex > 0, stages[onsetIndex - 1].isWake else {
                return unavailable(.unobservedOnset, .explicit, marker: marker, start: start, end: end,
                                   observed: known, expected: stages.count, energyDay: cardiacDay)
            }
            let searchStart = onsetIndex >= pre ? pre : 0
            guard !stages[searchStart..<onsetIndex].contains(.unknown) else {
                return unavailable(.unobservedOnset, .explicit, marker: marker, start: start, end: end,
                                   observed: known, expected: stages.count, energyDay: cardiacDay)
            }
            offset = onsetIndex >= pre ? pre : max(0, onsetIndex - 1)
            gridStart = start.addingTimeInterval(Double(offset) * 30)
            scoring = Array(stages.dropFirst(offset))
            observed = scoring.filter { $0 != .unknown }.count
            guard !scoring.isEmpty else {
                return unavailable(.invalidInterval, .explicit, marker: marker, start: gridStart, end: end,
                                   energyDay: cardiacDay)
            }
            boundary = HealthSleepScoreBoundary(
                confirmedBed: gridStart, gridStart: gridStart, isAutomatic: true)
        } else {
            return unavailable(.missingBed, .explicit, marker: marker, start: start, end: end,
                               observed: known, expected: stages.count, energyDay: cardiacDay)
        }
        let result = SleepScoreV1424.score(.init(stages: scoring, epoch: .thirtySeconds,
                                                start: gridStart, end: end, bed: gridStart, timeZone: calendar.timeZone))
        guard result.breakdown != nil, result.value != nil else {
            let reason = result.reason.flatMap { HealthSleepScoreReason(rawValue: $0.rawValue) } ?? .invalidInterval
            return unavailable(reason, .explicit, marker: marker, start: gridStart, end: end,
                               observed: observed, expected: scoring.count, result: result, energyDay: cardiacDay,
                               boundary: boundary)
        }
        let assessment = HealthSleepScoreAssessment(completion: .explicit, result: result, reason: nil,
            sessionID: marker.id, start: gridStart, end: end, observedEpochs: observed,
            expectedEpochs: scoring.count, boundary: boundary, stageModelVersion: modelVersion)

        // Legacy capture needs an overnight interval in the viewer calendar.
        // Explicit main context supplies the role, while observed boundaries remain mandatory.
        let sleepDay: EnergySleepDay?
        if let firstIndex = scoring.firstIndex(where: { $0.isSleep }),
           let lastIndex = scoring.lastIndex(where: { $0.isSleep }),
           firstIndex > 0, scoring[firstIndex - 1].isWake,
           lastIndex + 10 < scoring.count,
           scoring[(lastIndex + 1)...].allSatisfy({ $0.isWake }),
           captureContext != nil || (calendar.component(.hour, from: boundary.confirmedBed) >= 12 &&
               !calendar.isDate(boundary.confirmedBed, inSameDayAs: end)) {
            let episodeStart = gridStart.addingTimeInterval(Double(firstIndex) * 30)
            let episodeEnd = gridStart.addingTimeInterval(Double(lastIndex + 1) * 30)
            let evidence = EnergyEvidence(sessionID: marker.id, source: "wear",
                                          adapterVersion: captureZone == nil ? "Loxis-V2-stage-runs-viewer-zone-v2" : "Loxis-V2-stage-runs-capture-zone-v1",
                                          observed: observed, expected: scoring.count, complete: true, timeZoneIdentifier: captureZone)
            // Integrate each continuous classified stage run separately,
            // including internal Wake. Episode duration includes those runs.
            let episode = EnergySleepEpisode(start: episodeStart, end: episodeEnd, isNap: false,
                durationMinutes: episodeEnd.timeIntervalSince(episodeStart) / 60,
                segments: reserveStageRuns(scoring[firstIndex...lastIndex], start: episodeStart))
            let date = calendar.startOfDay(for: end)
            // Reserve integrates the actual sleep interval in its completion day.
            guard calendar.startOfDay(for: episodeEnd) == date else { return (assessment, cardiacDay) }
            let sameDay = cardiacDay?.date == date
            sleepDay = EnergySleepDay(date: date, episodes: [episode],
                sleepingHR: sameDay ? cardiacDay?.sleepingHR : nil,
                sleepingHRV: sameDay ? cardiacDay?.sleepingHRV : nil, evidence: evidence)
        } else { sleepDay = cardiacDay }
        return (assessment, sleepDay)
    }

    private static func supportsScoreEpoch(_ window: HealthSleepStageWindow, session: CoreMLSleepStageV2.Session,
                                           index: Int) -> Bool {
        guard window.isV2, session.motion[index] != nil else { return false }
        if window.stageModelVersion == nil || window.stageModelVersion == CoreMLSleepStageV2.v2Label {
            return session.beats[index].count >= 6
        }
        guard window.stageModelVersion == CoreMLSleepStageV2.v4Label ||
              [SleepVariant.m1, .m2, .m3, .m4].contains(where: { $0.modelLabel == window.stageModelVersion })
        else { return false }
        // Keep the reference score's cardiac evidence requirement for V4 stages.
        return SleepStageComparison.qualifiedBPM(session.records[index]) != nil
    }

    static func reserveStageRuns(_ stages: ArraySlice<SleepScoreStage>, start: Date) -> [DateInterval] {
        guard var stage = stages.first else { return [] }
        var runs = [DateInterval](), runStart = start
        var boundary = start
        for value in stages {
            if value != stage {
                runs.append(DateInterval(start: runStart, end: boundary))
                stage = value
                runStart = boundary
            }
            boundary = boundary.addingTimeInterval(30)
        }
        runs.append(DateInterval(start: runStart, end: boundary))
        return runs
    }

    // Loxis-only measured cardiac adapter. Actual endpoint-linked confirmed
    // IBI values, not BPM-generated intervals and not Samsung-native SHR/SHRV.
    // A scored sleeping epoch needs >=90% linked-time coverage; every expected
    // sleeping epoch must qualify, and the active capture cannot have unknown
    // stage slots. No links bridge awake slots or timing gaps.
    static func linkedSleepCardiacDay(session: CoreMLSleepStageV2.Session, stages: [SleepScoreStage],
                                      calendar: Calendar, captureZone: String? = nil) -> EnergySleepDay? {
        guard session.completion == .explicit, session.records.count == stages.count,
              session.beats.count == stages.count else { return nil }
        let marker = session.marker
        guard (try? marker.validate()) != nil,
              let pre = Int(exactly: marker.values["preEpochs"] ?? 0),
              pre >= 0, pre < stages.count,
              !stages.dropFirst(pre).contains(.unknown) else { return nil }
        let sleeping = stages.indices.filter { $0 >= pre && stages[$0].isSleep }
        // This is an overnight statistic, not a single short spot measurement.
        guard sleeping.count >= 60 else { return nil }
        var coverage = Array(repeating: Int64(0), count: stages.count)
        var prior: SleepV2Features.Beat?
        var priorSlot: Int?
        var priorLinked = false
        var intervals = 0, pairs = 0
        var intervalSum = 0.0, squaredChanges = 0.0
        for slot in pre..<stages.count {
            guard stages[slot].isSleep else {
                prior = nil; priorSlot = nil; priorLinked = false
                continue
            }
            for beat in session.beats[slot] {
                guard beat.seconds.isFinite,
                      let at = Int64(exactly: (beat.seconds * 1000).rounded()),
                      at >= Int64(slot) * 30_000, at < Int64(slot + 1) * 30_000,
                      beat.interval.isFinite, (300...2000).contains(beat.interval) else {
                    return nil
                }
                var linked = false
                if let previous = prior, let beforeSlot = priorSlot,
                   beforeSlot == slot || beforeSlot == slot - 1 {
                    let before = Int64((previous.seconds * 1000).rounded())
                    let elapsed = at - before
                    if elapsed > 0, beat.follows(previous) {
                        linked = true
                        intervals += 1
                        intervalSum += beat.interval
                        if priorLinked {
                            let change = beat.interval - previous.interval
                            pairs += 1; squaredChanges += change * change
                        }
                        // Coverage uses actual measured endpoint times (not
                        // summed IBI lengths that might overlap due jitter).
                        for k in beforeSlot...slot {
                            let lo = max(before, Int64(k) * 30_000)
                            let hi = min(at, Int64(k + 1) * 30_000)
                            if hi > lo { coverage[k] += hi - lo }
                        }
                    }
                }
                prior = beat; priorSlot = slot; priorLinked = linked
            }
        }
        let eligible = sleeping.filter { coverage[$0] >= 27_000 }.count
        guard eligible == sleeping.count, intervals > 0, intervalSum > 0 else { return nil }
        let activeCount = stages.count - pre
        let date = calendar.startOfDay(for: Date(timeIntervalSince1970: Double(marker.endMs) / 1000))
        let evidence = EnergyEvidence(sessionID: marker.id, source: "wear-ibi",
            adapterVersion: "Loxis-V2-complete-capture-v1", observed: activeCount, expected: activeCount,
            complete: true, timeZoneIdentifier: captureZone)
        func measured(_ value: Double, statistic: EnergyStatistic, version: String) -> EnergyMeasuredValue? {
            guard value.isFinite, value > 0 else { return nil }
            return EnergyMeasuredValue(value: value,
                evidence: EnergyEvidence(sessionID: marker.id, source: "wear-ibi",
                    adapterVersion: version, observed: eligible, expected: sleeping.count,
                    complete: true, timeZoneIdentifier: captureZone),
                statistic: statistic)
        }
        let hr = measured(60_000 * Double(intervals) / intervalSum,
                          statistic: .sleepingHeartRateBPM, version: "Loxis-linked-IBI-rate-v1")
        let hrv = pairs >= 20
            ? measured(sqrt(squaredChanges / Double(pairs)), statistic: .sleepingHRVMeasuredMilliseconds,
                       version: "Loxis-linked-IBI-RMSSD-v1") : nil
        return EnergySleepDay(date: date, episodes: [], sleepingHR: hr, sleepingHRV: hrv, evidence: evidence)
    }

    /// Validate the entire declared prefix, not a chosen clean subinterval.
    /// The internal marker is only an inference index: it is never persisted,
    /// used as explicit completion, or passed to scoring/export as a real marker.
    private static func observedPrefixMarker(capture: [HealthRecord], observations: [HealthRecord],
                                             explicitMarkers: [HealthRecord], originalSessionCount: Int,
                                             overlappingProofs: Set<String>, hasLegacy: Bool, scoreEligibleIDs: Set<String>,
                                             hydration: [Int64: SleepV2Hydration]?) -> (HealthRecord?, HealthEstimatedPrefixReason?) {
        guard !observations.isEmpty else { return (nil, .missingEvidence) }
        guard observations.count == 1, explicitMarkers.isEmpty, originalSessionCount == 1, !hasLegacy else {
            return (nil, .multipleSessions)
        }
        let observation = observations[0]
        guard !overlappingProofs.contains(observation.id) else { return (nil, .multipleSessions) }
        guard (try? observation.validate()) != nil, let proof = observation.sleepObservationEvidence else {
            return (nil, .invalidEvidence)
        }
        guard scoreEligibleIDs.contains(observation.id),
              capture.allSatisfy({ scoreEligibleIDs.contains($0.id) }) else { return (nil, .missingProvenance) }
        guard hydration.map({ $0[proof.sessionMs] == .loaded }) != false,
              capture.count == proof.committedEpochs,
              Set(capture.map(\.id)).count == capture.count,
              capture.allSatisfy({ (try? $0.validate()) != nil }),
              capture.sorted(by: { $0.startMs < $1.startMs }).enumerated().allSatisfy({ i, row in
                  row.kind == "sleepEpoch" && row.source == "wear" &&
                  row.values["sessionMs"] == Double(proof.sessionMs) &&
                  row.startMs == proof.sessionMs + Int64(i) * 30_000 &&
                  row.endMs == proof.sessionMs + Int64(i + 1) * 30_000
              }) else { return (nil, .incompleteTransfer) }
        let marker = HealthRecord(id: observation.id, kind: "sleepSession", startMs: proof.sessionMs,
            endMs: proof.prefixEndMs, values: ["epochs": Double(proof.committedEpochs),
            "preEpochs": Double(proof.preEpochs), "bedMs": Double(proof.bedMs)],
            source: "wear", quality: "measured")
        return (marker, nil)
    }

    private static func estimatedPrefixSleepScore(observation: HealthRecord, session: CoreMLSleepStageV2.Session,
                                          stageWindows: [HealthSleepStageWindow], calendar: Calendar)
        -> (HealthEstimatedPrefixSleepScore?, HealthEstimatedPrefixReason?) {
        guard (try? observation.validate()) != nil, let proof = observation.sleepObservationEvidence,
              session.completion == .recovered, session.marker.id == observation.id,
              session.records.count == proof.committedEpochs else { return (nil, .invalidEvidence) }
        let observedEndMs = min(proof.prefixEndMs, proof.expectedEndMs)
        let firstIndex = Int((proof.gridBedMs - proof.sessionMs) / 30_000)
        let lastIndex = Int((observedEndMs - proof.sessionMs) / 30_000)
        let missingTailMs = max(0, proof.wakeMs - observedEndMs)
        // 65 s A0 grace plus less than one epoch. Compare to the actual
        // command time, not the rounded wake grid, including its remainder.
        guard missingTailMs < 95_000 else { return (nil, .missingTail) }
        guard firstIndex >= proof.preEpochs, firstIndex >= 0, lastIndex <= session.records.count,
              lastIndex - firstIndex >= 60,
              session.motion.count == session.records.count, session.beats.count == session.records.count else {
            return (nil, .incompleteCoverage)
        }
        let matching = Dictionary(grouping: stageWindows, by: \.recordID)
        var stages = [SleepScoreStage]()
        stages.reserveCapacity(lastIndex - firstIndex)
        for i in firstIndex..<lastIndex {
            let row = session.records[i]
            let at = Date(timeIntervalSince1970: Double(row.startMs) / 1000)
            guard row.startMs == proof.sessionMs + Int64(i) * 30_000,
                  row.endMs == row.startMs + 30_000,
                  let matches = matching[row.id], matches.count == 1,
                  let window = matches.first, supportsScoreEpoch(window, session: session, index: i),
                  window.start == at, window.end == at.addingTimeInterval(30) else {
                return (nil, .incompleteCoverage)
            }
            switch window.stage {
            case .awake: stages.append(.wake)
            case .light: stages.append(.light)
            case .deep: stages.append(.deep)
            case .rem: stages.append(.rem)
            case .unknown: return (nil, .incompleteCoverage)
            }
        }
        guard proof.bedMs == proof.gridBedMs || stages.first?.isSleep != true else {
            return (nil, .unobservedOnset)
        }
        let start = Date(timeIntervalSince1970: Double(proof.gridBedMs) / 1000)
        let end = Date(timeIntervalSince1970: Double(observedEndMs) / 1000)
        let expectedEnd = Date(timeIntervalSince1970: Double(proof.expectedEndMs) / 1000)
        let result = SleepScoreV1424.score(.init(stages: stages, epoch: .thirtySeconds,
            start: start, end: end, bed: start, timeZone: calendar.timeZone))
        guard let value = result.value else { return (nil, result.reason == .noSleep ? .noSleep : .incompleteCoverage) }
        let coverage = Double(observedEndMs - proof.gridBedMs) / Double(proof.expectedEndMs - proof.gridBedMs)
        return (.init(value: value, coverage: coverage, missingTailMs: missingTailMs,
            version: "loxis-observed-prefix-v1", observedStart: start, observedEnd: end, expectedEnd: expectedEnd), nil)
    }

    /// Gate separately from strict whole-night and manually bounded prefix
    /// estimates. Only verified, hydrated 30-second model epochs count. A
    /// missing or motion-only epoch contributes to neither totals nor stages.
    private static func recordedStageEstimate(session: CoreMLSleepStageV2.Session, stageWindows: [HealthSleepStageWindow],
                                               authorizedIDs: Set<String>) -> (HealthRecordedStageEstimate?, HealthEstimatedPrefixReason?) {
        guard session.records.allSatisfy({ authorizedIDs.contains($0.id) }),
              session.completion != .explicit || authorizedIDs.contains(session.marker.id)
        else { return (nil, .missingProvenance) }
        let rows = session.records, marker = session.marker
        let pre = Int(exactly: marker.values["preEpochs"] ?? 0) ?? -1
        guard pre >= 0, pre < rows.count, rows.count == session.motion.count, rows.count == session.beats.count,
              stageWindows.count == rows.count else { return (nil, .incompleteCoverage) }
        let windows = Dictionary(grouping: stageWindows, by: \.recordID)
        guard windows.count == rows.count else { return (nil, .incompleteCoverage) }
        var first = pre
        if let bed = marker.values["bedMs"] {
            guard let ms = Int64(exactly: bed), ms >= marker.startMs, ms < marker.endMs else { return (nil, .invalidEvidence) }
            first = max(first, Int((ms - marker.startMs + 29_999) / 30_000))
        }
        guard first < rows.count else { return (nil, .incompleteCoverage) }

        var known = 0, asleep = 0, deep = 0, rem = 0
        var firstObserved: Date?, lastObserved: Date?
        for i in first..<rows.count {
            let row = rows[i]
            guard let matches = windows[row.id], matches.count == 1, let w = matches.first,
                  w.start == Date(timeIntervalSince1970: Double(row.startMs) / 1000),
                  w.end == Date(timeIntervalSince1970: Double(row.endMs) / 1000)
            else { return (nil, .incompleteCoverage) }
            guard w.stage != .unknown, supportsScoreEpoch(w, session: session, index: i) else { continue }
            known += 1
            if firstObserved == nil { firstObserved = w.start }
            lastObserved = w.end
            switch w.stage {
            case .deep: deep += 1; asleep += 1
            case .rem: rem += 1; asleep += 1
            case .light: asleep += 1
            case .awake, .unknown: break
            }
        }
        let span = rows.count - first
        // A presentation threshold over the actual capture, not a statement
        // about how much of the person's night was recorded.
        guard asleep >= 120, known * 5 >= span * 3, let start = firstObserved, let end = lastObserved,
              let value = SleepScoreV1424.recordedStageMix(deep: deep, rem: rem, asleep: asleep, observed: known)
        else { return (nil, .recordedCoverage) }
        return (.init(value: value, observedStart: start, observedEnd: end,
                      observedMinutes: Double(known) / 2, asleepMinutes: Double(asleep) / 2,
                      coverage: Double(known) / Double(span)), nil)
    }

    /// Narrow exception for a finished observation of wakefulness followed after a
    /// genuine gap by one settled, markerless sleep recording. Unknown is NOT awake:
    /// at most one unclassified edge slot is tolerated and never counted.
    private static func isolatedRecording(_ validation: CoreMLSleepStageV2.Validation?,
        stages: [HealthSleepStageWindow], captureCount: Int, explicitMarkers: [HealthRecord],
        scoreIDs: Set<String>) -> (start: Int64, estimate: HealthRecordedStageEstimate)? {
        guard let sessions = validation?.sessions.sorted(by: { $0.marker.startMs < $1.marker.startMs }),
              sessions.count == 2, let early = sessions.first, let later = sessions.last,
              early.completion == .explicit, later.completion == .recovered,
              explicitMarkers.count == 1, explicitMarkers.first == early.marker,
              later.marker.startMs - early.marker.endMs >= 90 * 60_000,
              early.records.count >= 120, early.motion.count == early.records.count,
              early.records.count + later.records.count == captureCount, stages.count == captureCount
        else { return nil }
        let byID = Dictionary(grouping: stages, by: \.recordID)
        guard byID.count == captureCount else { return nil }
        // A motion-only wake label is not a reason to choose one of two sessions.
        // Require cardiac-supported awake slots across all thirds and at least
        // a tenth of the early capture, not a single burst. This is a conservative
        // display policy, not proof that the person never slept.
        var missing = 0, cardiacSlots = 0, cardiacThirds = Set<Int>()
        for (i, r) in early.records.enumerated() {
            guard let w = byID[r.id]?.first, w.isV2, w.stageModelVersion == CoreMLSleepStageV2.v4Label,
                  w.start == Date(timeIntervalSince1970: Double(r.startMs) / 1000),
                  w.end == Date(timeIntervalSince1970: Double(r.endMs) / 1000),
                  w.stage == .awake || w.stage == .unknown else { return nil }
            if w.stage == .unknown || early.motion[i] == nil {
                guard i == 0 || i == early.records.count - 1 else { return nil }
                missing += 1
            } else if SleepStageComparison.qualifiedBPM(r) != nil || early.beats[i].count >= 6 {
                cardiacSlots += 1
                cardiacThirds.insert(min(2, i * 3 / early.records.count))
            }
        }
        guard missing <= 1, cardiacSlots * 10 >= early.records.count, cardiacThirds.count == 3 else { return nil }
        let selected = later.records.compactMap { byID[$0.id]?.first }
        guard let estimate = recordedStageEstimate(session: later, stageWindows: selected,
                                                   authorizedIDs: scoreIDs).0 else { return nil }
        return (later.marker.startMs, estimate)
    }

    private static func summarize(_ records: [HealthRecord], markers: [HealthRecord], observations: [HealthRecord],
                                  overlappingProofs: Set<String>, nowMs: Int64?,
                                  classifier: any HealthWindowClassifying,
                                  stageClassifier: any HealthSleepStageClassifying,
                                  v2Stages: (([HealthRecord], [HealthRecord]) -> [HealthSleepStageWindow])?,
                                  hydration: [Int64: SleepV2Hydration]?,
                                  v2Inference: HealthV2InferenceProvider?,
                                  calendar: Calendar, scoreEligibleIDs: Set<String>,
                                  temperatures: [Int64: HealthRecord], inboxReadIncomplete: Bool,
                                  originalPartitionCount: Int, captureContext: HealthRecord?,
                                  classificationUnresolved: Bool, mayIsolate: Bool) -> HealthNightSummary {
        // Validate the complete original night before choosing a visible
        // cluster. UI truncation may hide a genuine nap/second session, but
        // must not also hide diagnostic evidence or authorize a single-night score.
        let allCapture = records.filter { $0.kind == "sleepEpoch" }
        let originalSessionStarts = Set(allCapture.compactMap { $0.values["sessionMs"].flatMap { Int64(exactly: $0) } })
            .union(markers.map(\.startMs)).union(observations.map(\.startMs))
        let hasV2 = originalPartitionCount > 0 || !allCapture.isEmpty || !markers.isEmpty || !observations.isEmpty
        let (prefixMarker, prefixReason): (HealthRecord?, HealthEstimatedPrefixReason?) = inboxReadIncomplete
            ? (nil, .inboxReadIncomplete) : observedPrefixMarker(capture: allCapture, observations: observations,
            explicitMarkers: markers, originalSessionCount: max(originalSessionStarts.count, originalPartitionCount),
            overlappingProofs: overlappingProofs, hasLegacy: records.contains { $0.kind == "overnightWindow" },
            scoreEligibleIDs: scoreEligibleIDs, hydration: hydration)
        let allEffectiveMarkers = prefixMarker.map { [$0] } ??
            CoreMLSleepStageV2.resolvedMarkers(records: allCapture, markers: markers, nowMs: nowMs)
        let fullValidation = hasV2 ? CoreMLSleepStageV2.validate(records: allCapture, markers: allEffectiveMarkers,
            explicitMarkerIDs: Set(markers.map(\.id)), hydration: hydration) : nil
        let visibleItems = captureContext == nil ? relevantItems(records: records, markers: markers) : allCapture + markers
        var activeRecords = visibleItems.filter { $0.kind != "sleepSession" }
        var activeMarkers = visibleItems.filter { $0.kind == "sleepSession" }
        var capture = activeRecords.filter { $0.kind == "sleepEpoch" }
        let visibleIDs = Set(capture.map(\.id))
        let initialStarts = Set(fullValidation?.sessions.filter { session in
            session.records.allSatisfy { visibleIDs.contains($0.id) }
        }.map { $0.marker.startMs } ?? [])
        var visibleCaptureStarts = Set(capture.compactMap { $0.values["sessionMs"].flatMap { Int64(exactly: $0) } })
            .union(activeMarkers.map(\.startMs))
        let initialMarkers = allEffectiveMarkers.filter { visibleCaptureStarts.contains($0.startMs) }
        var validation = fullValidation?.selectingSessionStarts(initialStarts).aligningTemperatures(temperatures)
        var inference = validation.map { result -> CoreMLSleepStageV2.Inference in
            // The legacy closure is a pure test seam used by existing fixtures;
            // production consumes the same validation result for staging and coverage.
            if let v2Stages {
                return .init(stages: initialMarkers.isEmpty ? [] : v2Stages(capture, initialMarkers),
                             diagnostics: result.diagnostics)
            }
            return v2Inference?.run(result) ?? CoreMLSleepStageV2.inferPrimary(result)
        }
        let isolated = mayIsolate && !inboxReadIncomplete && observations.isEmpty &&
            originalSessionStarts.count == 2 && allCapture.count == records.count
            ? isolatedRecording(validation, stages: inference?.stages ?? [], captureCount: allCapture.count,
                                explicitMarkers: markers, scoreIDs: scoreEligibleIDs) : nil
        if let isolated, let original = inference {
            activeRecords = capture.filter { $0.values["sessionMs"] == Double(isolated.start) }
            activeMarkers = []
            capture = activeRecords
            visibleCaptureStarts = [isolated.start]
            validation = validation?.selectingSessionStarts(visibleCaptureStarts)
            let ids = Set(capture.map(\.id))
            var diagnostics = original.diagnostics
            if let updated = validation?.diagnostics, updated.count == diagnostics.count {
                for i in updated.indices { diagnostics[i].includedInVisibleChart = updated[i].includedInVisibleChart }
            }
            inference = .init(stages: original.stages.filter { ids.contains($0.recordID) }, diagnostics: diagnostics,
                v4Sessions: original.v4Sessions.filter { $0.timestamps.first == Double(isolated.start) / 1000 })
        }
        var hr = [Double](), sdnn = [Double](), temp = [Double](), oxygen = [Double]()
        var approvedTemperature: [String: [Double]] = [:]
        var features = [HealthSleepFeatures](), oxygenMin = [Double](), hrMin = [Double](), rmssd = [Double](), respiratory = [Double](), paired = [(Date, Double, Double)]()
        var windows = [HealthActivityWindow](), coverage = 0.0, pairedMinutes = 0.0, pairedCount = 0
        var pairedFirst: Date?, pairedLast: Date?
        var previousEnd: Int64 = -1
        // Keep legacy measured intervals outside V2 observations on mixed nights. Never count
        // both sampling modes for the same interval and never treat empty V2 slots as coverage.
        let observedCapture = capture.filter {
            (($0.values["accSamples"] ?? 0) >= 675 && $0.values["motionVariance"] != nil) || $0.values["hrMedianBpm"] != nil
        }.sorted { $0.startMs < $1.startMs }
        var cursor = 0
        let legacy = activeRecords.filter { $0.kind == "overnightWindow" }.sorted { $0.startMs < $1.startMs }.filter { old in
            while cursor < observedCapture.count && observedCapture[cursor].endMs <= old.startMs { cursor += 1 }
            return cursor == observedCapture.count || observedCapture[cursor].startMs >= old.endMs
        }
        for r in (legacy + observedCapture).sorted(by: { ($0.startMs, $0.endMs, $0.id) < ($1.startMs, $1.endMs, $1.id) }) {
            // Do not fill unobserved minutes or count a repeated/overlapping window twice.
            guard r.startMs >= previousEnd else { continue }
            previousEnd = r.endMs
            let start = Date(timeIntervalSince1970: Double(r.startMs) / 1000)
            let end = Date(timeIntervalSince1970: Double(r.endMs) / 1000)
            let minutes = end.timeIntervalSince(start) / 60
            func field(_ key: String, _ range: ClosedRange<Double>) -> Double? {
                guard let v = r.values[key], v.isFinite, range.contains(v) else { return nil }
                return v
            }
            let heart = field("hrMedianBpm", 1...400), variability = field("sdnnMs", 0.001...2000)
            if let heart { hr.append(heart) }
            if let variability { sdnn.append(variability) }
            if let heart, let variability, heart > 0, variability > 0 {
                paired.append((start.addingTimeInterval(end.timeIntervalSince(start)/2), heart, variability))
                pairedCount += 1
                pairedMinutes += minutes
                if pairedFirst == nil { pairedFirst = start }
                pairedLast = end
            }
            if let t = field("skinTempCelsius", 0...60) { temp.append(t) }
            if scoreEligibleIDs.contains(r.id), let t = field("skinTempCelsius", 20...42) {
                approvedTemperature[r.source, default: []].append(t)
            }
            if let p = field("spo2Percent", 1...100) { oxygen.append(p) }
            if let v = field("spo2MinPercent", 70...100) ?? field("spo2Percent", 70...100) { oxygenMin.append(v) }
            if let v = field("hrMinBpm", 20...250) { hrMin.append(v) }
            let rm = field("rmssdMs", 0...2000), resp = field("respiratoryEstimatePerMin", 6...24)
            if let rm { rmssd.append(rm) }; if let resp { respiratory.append(resp) }
            if !hasV2 { features.append(.init(recordID: r.id, start: start, end: end, motionVariance: field("motionVariance", 0...Double.greatestFiniteMagnitude), hr: heart, sdnn: variability, rmssd: rm, respiratoryEstimate: resp, wristTemperature: field("skinTempCelsius", 10...45))) }
            let activity = classifier.activity(for: r)
            windows.append(.init(start: start, end: end, activity: activity))
            if r.kind == "overnightWindow" || activity != .unknown || heart != nil { coverage += minutes }
        }
        let lastMs = max(activeRecords.map(\.endMs).max() ?? 0, activeMarkers.map(\.endMs).max() ?? 0,
                         observations.map(\.endMs).max() ?? 0)
        let end = Date(timeIntervalSince1970: Double(lastMs) / 1000)
        let classified = features.isEmpty ? [] : stageClassifier.classify(features)
        let legacyStages = features.enumerated().map { index, feature in
            HealthSleepStageWindow(recordID: feature.recordID, start: feature.start, end: feature.end, stage: index < classified.count ? classified[index] : .unknown)
        }
        let stageWindows = inference?.stages ?? legacyStages
        let observed = stageWindows.filter { $0.stage != .unknown }
        let duration = observed.reduce(0.0) { $0 + $1.end.timeIntervalSince($1.start) }
        let sleeping = observed.filter { $0.stage != .awake }.reduce(0.0) { $0 + $1.end.timeIntervalSince($1.start) }
        let nightStart = [stageWindows.map(\.start).min(), activeRecords.map {
            Date(timeIntervalSince1970: Double($0.startMs) / 1000)
        }.min()].compactMap { $0 }.min() ?? end
        // Measure the selected model grid independently of any legacy activity
        // mixed into the chart. A proven wake time can extend beyond the last slot.
        let gridProofs = observations.filter { visibleCaptureStarts.isEmpty || visibleCaptureStarts.contains($0.startMs) }
        let gridStarts = Array(visibleCaptureStarts) + gridProofs.map(\.startMs)
        let gridEnd = max((capture + activeMarkers).map(\.endMs).max() ?? 0,
                          gridProofs.compactMap { $0.sleepObservationEvidence?.wakeMs }.max() ?? 0)
        let expectedSeconds = hasV2
            ? gridStarts.min().map { Double(max(0, gridEnd - $0)) / 1000 } ?? 0
            : coverage * 60
        let stageCoverage = HealthSleepCoverage(asleepSeconds: sleeping, awakeSeconds: duration - sleeping,
                                                expectedSeconds: expectedSeconds)
        let legacyScore = hasV2 ? nil : legacySleepScore(stageWindows: stageWindows, coverageMinutes: coverage, nightStart: nightStart)
        let (scoreAssessment, energySleepDay) = referenceSleepScore(capture: allCapture,
            explicitMarkers: observations.isEmpty ? markers : [], stageWindows: stageWindows,
            recovered: markers.isEmpty && !allEffectiveMarkers.isEmpty, hasV2: hasV2, calendar: calendar,
            scoreEligibleIDs: scoreEligibleIDs, originalSessionCount: max(originalSessionStarts.count, originalPartitionCount),
            inboxReadIncomplete: inboxReadIncomplete, captureContext: captureContext,
            classificationUnresolved: classificationUnresolved)
        var estimate: HealthEstimatedPrefixSleepScore? = nil
        var estimateReason = hasV2 && markers.isEmpty ? prefixReason : nil
        if prefixMarker != nil, let observation = observations.first, let session = validation?.sessions.first {
            (estimate, estimateReason) = estimatedPrefixSleepScore(observation: observation, session: session,
                stageWindows: stageWindows, calendar: calendar)
        } else if prefixMarker != nil {
            estimateReason = .incompleteCoverage
        } else if !observations.isEmpty {
            estimateReason = prefixReason
        }
        var recordedEstimate: HealthRecordedStageEstimate? = isolated?.estimate
        // Never bypass a failed manual observation proof, a competing night,
        // locked/unreadable data, or a failed authorization check.
        if estimate == nil, observations.isEmpty, !inboxReadIncomplete, !classificationUnresolved,
           originalPartitionCount == 1, originalSessionStarts.count == 1,
           !records.contains(where: { $0.kind == "overnightWindow" }),
           let strictReason = scoreAssessment.reason,
           [.missingCompletion, .missingBed, .unobservedOnset, .incompleteCoverage].contains(strictReason),
           let sessions = validation?.sessions, sessions.count == 1, let session = sessions.first,
           session.records.count == allCapture.count {
            (recordedEstimate, estimateReason) = recordedStageEstimate(session: session, stageWindows: stageWindows,
                                                                       authorizedIDs: scoreEligibleIDs)
        }
        let runs = chartRuns(stageWindows)
        let report = validation.flatMap {
            SleepNightReport(sessions: $0.sessions, runs: runs, v4Evidence: inference?.v4Sessions ?? [])
        }
        return .init(end: max(end, Date(timeIntervalSince1970: Double(gridEnd) / 1000)),
                     windows: windows, coverageMinutes: coverage,
                     minSpO2: oxygenMin.min(), medianRMSSDMs: median(rmssd), minHR: hrMin.min(),
                     meanRespiratoryRate: respiratory.isEmpty ? nil : respiratory.reduce(0,+)/Double(respiratory.count),
                     sleepEfficiencyPercent: stageCoverage.sufficientCoverage && duration > 0 ? 100 * sleeping / duration : nil,
                     stageCoverage: stageCoverage,
                     scoreAssessment: scoreAssessment, legacySleepScore: legacyScore,
                     estimatedPrefixScore: estimate, estimatedPrefixReason: estimateReason, recordedStageEstimate: recordedEstimate,
                     isolatedRecordedStart: isolated?.start,
                     energySleepDay: energySleepDay, stageWindows: stageWindows,
                     chartRuns: runs, hasV2Capture: hasV2,
                     motionOnlyEstimate: (inference?.motionOnlyRatio ?? 0) > 0.70,
                     v2Diagnostics: inference?.diagnostics ?? [],
                     nightReport: report, inferredV4Label: inference?.v4DisplayLabel,
                     completeForReadiness: !classificationUnresolved && originalPartitionCount <= 1 && observations.isEmpty &&
                        (!hasV2 || completeTransfers(allCapture, markers: markers)), pairedValues: paired,
                     meanSpO2: oxygen.isEmpty ? nil : oxygen.reduce(0, +) / Double(oxygen.count),
                     medianSDNNMs: median(sdnn), trendWristMedians: approvedTemperature.compactMapValues { median($0) },
                     medianWristCelsius: median(temp), medianHR: median(hr),
                     wristDeltaCelsius: nil, pairedWindows: pairedCount, pairedMinutes: pairedMinutes,
                     pairedSpan: pairedLast.flatMap { last in pairedFirst.map { last.timeIntervalSince($0) } } ?? 0)
    }

    private static func median(_ values: [Double]) -> Double? {
        guard !values.isEmpty else { return nil }
        let ordered = values.sorted(), mid = ordered.count / 2
        return ordered.count % 2 == 0 ? (ordered[mid - 1] + ordered[mid]) / 2 : ordered[mid]
    }
}

extension CoreMLSleepStageV2.Inference {
    /// The model chooses a tier independently per epoch. Report the tiers that
    /// were actually fed to its postprocessor, not a device-based guess.
    var v4DisplayLabel: String? {
        CoreMLSleepStageV2.V4SessionEvidence.displayLabel(v4Sessions)
    }
}
