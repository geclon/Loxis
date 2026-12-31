import Foundation
#if canImport(CoreML)
import CoreML
#endif

/// Aggregate-only diagnostics. A nil count means the corresponding evidence
/// was unavailable, not that the watch measured zero. No raw samples, values
/// or record identifiers are retained in the UI diagnostic.
enum SleepV2Hydration: String, Sendable {
    case loaded, notAttempted, missingRow, invalidPayload, headerMismatch, readError
}

enum SleepV2DiagnosticReason: String, Sendable {
    case ready, missingMarker, invalidMarker, overlap, incompleteGrid, invalidEpoch
    case hydrationUnavailable, hydrationMissingRow, hydrationInvalidPayload, hydrationMismatch, hydrationReadError
    case invalidPayload, insufficientMotion, noJointCoverage, predictorUnavailable, predictorError, invalidPrediction
}

struct SleepV2SessionDiagnostic: Equatable, Sendable {
    let completion: HealthSleepCompletion
    let expectedEpochs: Int?
    let receivedEpochs: Int
    let validEpochs: Int
    let motionEpochs: Int
    let ibiEpochs: Int?
    let jointEpochs: Int?
    /// Longest span in the expected grid without jointly qualified ACC/IBI.
    let longestJointGap: Int?
    var reason: SleepV2DiagnosticReason
    // nil means not a structurally eligible comparison session; otherwise
    // describes only the chart visibility policy, never signal validity.
    var includedInVisibleChart: Bool? = nil
}

enum CoreMLSleepStageV2 {
    typealias Predictor = CoreMLSleepStageClassifier.Predictor
    static let epoch: Int64 = 30_000
    static let settledGapMs: Int64 = 10 * 60_000

    private static func syntheticMarkerID(sessionMs: Int64, count: Int) -> String {
        let s = UInt64(bitPattern: sessionMs)
        let c = UInt64(count)
        return String(format: "51ee0000-%04x-4%03x-8%03x-%012llx",
                      UInt32((c >> 12) & 0xffff), UInt32(c & 0xfff), UInt32((s >> 48) & 0xfff), s & 0xffffffffffff)
    }

    /// Preserves all explicit `sleepSession` markers (analyzed immediately with zero delay).
    /// When `nowMs` is supplied, also synthesizes in-memory markers for settled (`>= 10 min`),
    /// strictly contiguous, non-overlapping markerless `sleepEpoch` sessions (`60...1440` epochs)
    /// so nights cut short by low-battery shutdown still recover and classify cleanly.
    static func resolvedMarkers(records: [HealthRecord], markers: [HealthRecord], nowMs: Int64?) -> [HealthRecord] {
        let explicit = markers.filter { $0.kind == "sleepSession" }
        guard let nowMs else { return explicit }
        let explicitStarts = Set(explicit.map(\.startMs))
        let explicitSpans = explicit.map { ($0.startMs, $0.endMs) }
        let sessions = Dictionary(grouping: records.filter { $0.kind == "sleepEpoch" && $0.source == "wear" }) {
            $0.values["sessionMs"].flatMap { Int64(exactly: $0) }
        }
        // Track all session spans (including short or not-yet-settled sessions) so an
        // overlapping sibling prevents synthesizing a marker for an ambiguous interval.
        let allSessionSpans: [(session: Int64, start: Int64, end: Int64)] = sessions.compactMap { session, group in
            guard let sessionMs = session, let minStart = group.map(\.startMs).min(),
                  let maxEnd = group.map(\.endMs).max() else { return nil }
            return (sessionMs, minStart, maxEnd)
        }
        var candidates = [(start: Int64, end: Int64, count: Int)]()
        for (session, group) in sessions {
            guard let sessionMs = session, sessionMs >= 0, sessionMs % epoch == 0,
                  !explicitStarts.contains(sessionMs),
                  (60...1440).contains(group.count) else { continue }
            let ordered = group.sorted { $0.startMs < $1.startMs }
            let contiguous = ordered.enumerated().allSatisfy { index, record in
                record.startMs == sessionMs + Int64(index) * epoch &&
                record.endMs == sessionMs + Int64(index + 1) * epoch &&
                (record.quality == "measured" ||
                    (record.quality == "unknown" && record.values["accSamples"] == 0 &&
                     record.payloadBase64 == nil && record.values.count == 2))
            }
            guard contiguous else { continue }
            let endMs = sessionMs + Int64(ordered.count) * epoch
            guard nowMs - endMs >= settledGapMs else { continue }
            let overlapsExplicit = explicitSpans.contains { sessionMs < $0.1 && $0.0 < endMs }
            let overlapsOtherSession = allSessionSpans.contains { $0.session != sessionMs && sessionMs < $0.end && $0.start < endMs }
            guard !overlapsExplicit, !overlapsOtherSession else { continue }
            candidates.append((sessionMs, endMs, ordered.count))
        }
        candidates.sort { ($0.start, $0.end) < ($1.start, $1.end) }
        var synthesized = [HealthRecord]()
        var latestEnd: Int64 = -1
        for (offset, candidate) in candidates.enumerated() {
            let overlaps = candidate.start < latestEnd ||
                (offset + 1 < candidates.count && candidates[offset + 1].start < candidate.end)
            latestEnd = max(latestEnd, candidate.end)
            guard !overlaps else { continue }
            synthesized.append(HealthRecord(
                id: syntheticMarkerID(sessionMs: candidate.start, count: candidate.count),
                kind: "sleepSession",
                startMs: candidate.start,
                endMs: candidate.end,
                values: ["epochs": Double(candidate.count)],
                source: "wear",
                quality: "measured"
            ))
        }
        return explicit + synthesized
    }

    struct Session {
        let records: [HealthRecord]
        let motion: [Double?]
        let beats: [[SleepV2Features.Beat]]
        let marker: HealthRecord
        let completion: HealthSleepCompletion
        var temperatures: [HealthRecord?] = []
    }

    struct Validation {
        let sessions: [Session]
        let diagnostics: [SleepV2SessionDiagnostic]
        fileprivate let diagnosticIndices: [Int]

        func aligningTemperatures(_ index: [Int64: HealthRecord]) -> Validation {
            let aligned = sessions.map { session in
                var session = session
                session.temperatures = session.records.map { slot in
                    guard let temperature = index[slot.startMs / 60_000],
                          temperature.startMs < slot.endMs, temperature.endMs >= slot.startMs else { return nil }
                    return temperature
                }
                return session
            }
            return .init(sessions: aligned, diagnostics: diagnostics, diagnosticIndices: diagnosticIndices)
        }

        /// Visibility policy is separate from evidence validation. Keep every
        /// session diagnostic even if a shorter cluster is not plotted.
        func selectingSessionStarts(_ starts: Set<Int64>) -> Validation {
            var annotated = diagnostics
            let selected = zip(sessions, diagnosticIndices).filter { session, index in
                let visible = starts.contains(session.marker.startMs)
                annotated[index].includedInVisibleChart = visible
                return visible
            }
            return .init(sessions: selected.map { $0.0 }, diagnostics: annotated,
                         diagnosticIndices: selected.map { $0.1 })
        }
    }

    struct V4SessionEvidence {
        let epochTier: [SleepEpochTier?]
        let timestamps: [TimeInterval]
        let preEpochs: Int
    }

    struct Inference {
        var stages: [HealthSleepStageWindow]
        var diagnostics: [SleepV2SessionDiagnostic]
        var v4Sessions: [V4SessionEvidence] = []

        var motionOnlyRatio: Double {
            let active = v4Sessions.flatMap { $0.epochTier.dropFirst($0.preEpochs).compactMap { $0 } }
            guard !active.isEmpty else { return 0 }
            return Double(active.filter { $0 == .m0 }.count) / Double(active.count)
        }
    }

    static func validatedSessions(records: [HealthRecord], markers: [HealthRecord], nowMs: Int64? = nil,
                                  explicitMarkerIDs: Set<String>? = nil) -> [Session] {
        validate(records: records, markers: markers, nowMs: nowMs, explicitMarkerIDs: explicitMarkerIDs).sessions
    }

    /// One pass handles gates and counts even when no session is accepted. A
    /// supplied hydration map means these are inbox data: only .loaded proves
    /// a nil payload really represents no recorded beats. Direct full-record
    /// callers (fixtures and local pure computations) omit the map.
    static func validate(records: [HealthRecord], markers: [HealthRecord], nowMs: Int64? = nil,
                         explicitMarkerIDs: Set<String>? = nil,
                         hydration: [Int64: SleepV2Hydration]? = nil) -> Validation {
        let genuineIDs = explicitMarkerIDs ?? Set(markers.filter { $0.kind == "sleepSession" }.map(\.id))
        let effective = resolvedMarkers(records: records, markers: markers, nowMs: nowMs)
        let valid = effective.filter { marker in
            guard marker.kind == "sleepSession", marker.source == "wear", marker.quality == "measured",
                  marker.startMs >= 0, marker.startMs % epoch == 0, marker.endMs > marker.startMs else { return false }
            let span = marker.endMs - marker.startMs
            return span % epoch == 0 && (60...1440).contains(span / epoch) &&
                marker.values["epochs"] == Double(span / epoch)
        }.sorted { ($0.startMs, $0.endMs) < ($1.startMs, $1.endMs) }
        let groups = Dictionary(grouping: records) { $0.values["sessionMs"].flatMap { Int64(exactly: $0) } }
        let byStart = Dictionary(grouping: effective, by: \.startMs)
        var accepted = [Session](), diagnostics = [SleepV2SessionDiagnostic](), indices = [Int]()
        var rejectedOverlap = Set<String>()
        var latestEnd: Int64 = -1
        for (offset, marker) in valid.enumerated() {
            if marker.startMs < latestEnd || (offset + 1 < valid.count && valid[offset + 1].startMs < marker.endMs) {
                rejectedOverlap.insert(marker.id)
            }
            latestEnd = max(latestEnd, marker.endMs)
        }
        let starts = Set(groups.keys.compactMap { $0 }).union(byStart.keys).sorted()
        // Do not accept ambiguous duplicate markers, even identical replays.
        for first in starts {
            let group = groups[first] ?? []
            let candidates = byStart[first] ?? []
            let marker = candidates.count == 1 ? candidates.first : nil
            let validMarker = marker.flatMap { m in valid.first(where: { $0 == m }) }
            let expected = validMarker.map { Int(($0.endMs - $0.startMs) / epoch) }
            let completion: HealthSleepCompletion = marker.map {
                genuineIDs.contains($0.id) ? .explicit : .recovered
            } ?? .incomplete
            let hyd = hydration.map { $0[first] ?? .notAttempted }
            let knowsPayload = hyd == nil || hyd == .loaded
            let ordered = group.sorted { $0.startMs < $1.startMs }
            // Count only unique, exact slots; never count duplicate rows as coverage.
            let slots = Dictionary(grouping: ordered) { $0.startMs }
            let bound = expected ?? min(1440, max(0, ordered.compactMap { r -> Int? in
                guard first >= 0, r.startMs >= first, r.startMs - first < 1440 * epoch else { return nil }
                return Int((r.startMs - first) / epoch) + 1
            }.max() ?? 0))
            var motion = [Double?](repeating: nil, count: bound)
            var beats = [[SleepV2Features.Beat]](repeating: [], count: bound)
            var validCount = 0, malformedPayload = false
            for (at, rows) in slots {
                guard rows.count == 1, let record = rows.first,
                      at >= first, first >= 0, first % epoch == 0,
                      at - first < Int64(bound) * epoch, (at - first) % epoch == 0,
                      record.kind == "sleepEpoch", record.source == "wear",
                      record.endMs > at, record.endMs - at == epoch,
                      let samples = record.values["accSamples"], samples.rounded() == samples,
                      (0...750).contains(samples),
                      record.quality == "measured" ||
                          (record.quality == "unknown" && samples == 0 && record.payloadBase64 == nil &&
                           record.values.count == 2) else { continue }
                let index = Int((at - first) / epoch)
                // Both Watch accelerometer sources reach SleepEpoch in m/s?.
                // The wire value is sample variance of the magnitude in (m/s?)?.
                let value = record.values["motionVariance"]
                motion[index] = samples >= 675 ? value.flatMap { $0.isFinite && $0 >= 0 ? $0 : nil } : nil
                if knowsPayload {
                    guard let decoded = decode(record.payloadBase64, epochIndex: index) else {
                        malformedPayload = true
                        continue
                    }
                    beats[index] = decoded
                }
                validCount += 1
            }
            let motionCount = motion.compactMap { $0 }.count
            let ibiCount = knowsPayload && !malformedPayload ? beats.filter { $0.count >= 6 }.count : nil
            let joint = motion.indices.map { motion[$0] != nil && beats[$0].count >= 6 }
            let jointCount = ibiCount == nil ? nil : joint.filter { $0 }.count
            var gap = 0, longest = 0
            for observed in joint { gap = observed ? 0 : gap + 1; longest = max(longest, gap) }
            let reason: SleepV2DiagnosticReason
            if candidates.count > 1 || (marker.map { rejectedOverlap.contains($0.id) } ?? false) { reason = .overlap }
            else if candidates.isEmpty { reason = .missingMarker }
            else if validMarker == nil { reason = .invalidMarker }
            else if expected.map({ ordered.count != $0 }) != false || slots.count != ordered.count ||
                ordered.enumerated().contains(where: { i, r in r.startMs != first + Int64(i) * epoch }) { reason = .incompleteGrid }
            else if malformedPayload { reason = .invalidPayload }
            else if validCount != ordered.count { reason = .invalidEpoch }
            else if hyd == .missingRow { reason = .hydrationMissingRow }
            else if hyd == .invalidPayload { reason = .hydrationInvalidPayload }
            else if hyd == .headerMismatch { reason = .hydrationMismatch }
            else if hyd == .readError { reason = .hydrationReadError }
            else if hyd == .notAttempted { reason = .hydrationUnavailable }
            else if motionCount < 60 { reason = .insufficientMotion }
            else if jointCount == 0 { reason = .noJointCoverage }
            else { reason = .ready }
            // V4 also accepts motion-only sessions with valid, hydrated grids.
            if reason == .ready || reason == .noJointCoverage, let marker = validMarker {
                indices.append(diagnostics.count)
                accepted.append(Session(records: ordered, motion: motion, beats: beats, marker: marker,
                                        completion: completion))
            }
            diagnostics.append(.init(completion: completion, expectedEpochs: expected, receivedEpochs: ordered.count,
                    validEpochs: validCount, motionEpochs: motionCount, ibiEpochs: ibiCount, jointEpochs: jointCount,
                    longestJointGap: expected != nil && jointCount != nil ? longest : nil, reason: reason))
        }
        if let ungrouped = groups[nil], !ungrouped.isEmpty {
            diagnostics.append(.init(completion: .incomplete, expectedEpochs: nil, receivedEpochs: ungrouped.count,
                    validEpochs: 0, motionEpochs: 0, ibiEpochs: nil, jointEpochs: nil, longestJointGap: nil, reason: .invalidEpoch))
        }
        return Validation(sessions: accepted, diagnostics: diagnostics, diagnosticIndices: indices)
    }

    static func stages(records: [HealthRecord], markers: [HealthRecord], nowMs: Int64? = nil,
                       predict: Predictor = bundledV4Prediction) -> [HealthSleepStageWindow] {
        inferPrimary(validate(records: records, markers: markers, nowMs: nowMs), predictV4: predict).stages
    }

    static let featureVersion = "V4-Universal-42-Cascade"
    static let v2Label = "SleepStageNet V2"
    static let v4Label = "SleepStageNet V4 Universal"

    private enum V4PredictionError: Error {
        case invalidOutput
    }

    static func inferPrimary(_ validation: Validation, predictV4: Predictor = bundledV4Prediction) -> Inference {
        var inference = Inference(stages: [], diagnostics: validation.diagnostics)
        for (session, index) in zip(validation.sessions, validation.diagnosticIndices) {
            let features = SleepStageComparison.features(session,
                temperatures: session.temperatures.map { $0?.values["skinTempCelsius"] })
            let epochTier = features.map(SleepEpochTier.init(features:))
            let timestamps = session.records.map { Double($0.startMs) / 1000 }
            let rows: [[Float]]?
            do {
                // The model gates each optional sensor independently. The tier
                // selects calibration without masking another measured signal.
                rows = try predictV4(features)
            } catch V4PredictionError.invalidOutput {
                inference.diagnostics[index].reason = .invalidPrediction
                continue
            } catch {
                inference.diagnostics[index].reason = .predictorError
                continue
            }
            guard let rows else {
                inference.diagnostics[index].reason = .predictorUnavailable
                continue
            }
            guard SleepStageComparison.validPrediction(rows, count: features.count),
                  let decoded = SleepV4PostProcessor.process(stageProbs: rows, epochTiers: epochTier,
                                                             timestamps: timestamps) else {
                inference.diagnostics[index].reason = .invalidPrediction
                continue
            }
            inference.diagnostics[index].reason = .ready
            let pre = Int(exactly: session.marker.values["preEpochs"] ?? 0) ?? 0
            inference.v4Sessions.append(.init(epochTier: epochTier, timestamps: timestamps,
                                             preEpochs: min(max(0, pre), epochTier.count)))
            for (i, record) in session.records.enumerated() {
                inference.stages.append(.init(recordID: record.id,
                    start: Date(timeIntervalSince1970: timestamps[i]),
                    end: Date(timeIntervalSince1970: Double(record.endMs) / 1000),
                    stage: decoded.stages[i], isV2: true, stageModelVersion: v4Label))
            }
        }
        return inference
    }

    static func bundledV4Prediction(_ features: [[Float]]) throws -> [[Float]]? {
        #if canImport(CoreML)
        guard let model = bundledV4 else { return nil }
        guard let rows = try CoreMLSleepStageClassifier.probabilities(features, model: model, width: SleepVariant.width)
        else { throw V4PredictionError.invalidOutput }
        return rows
        #else
        return nil
        #endif
    }

    #if canImport(CoreML)
    private static let bundledV4: MLModel? = {
        guard let url = Bundle.main.url(forResource: SleepVariant.resource, withExtension: "mlmodelc")
        else { return nil }
        return try? MLModel(contentsOf: url, configuration: configuration())
    }()
    #endif

    private static func decode(_ payload: String?, epochIndex: Int) -> [SleepV2Features.Beat]? {
        guard let payload else { return [] }
        guard let data = Data(base64Encoded: payload), (4...512).contains(data.count), data.count % 4 == 0 else { return nil }
        let bytes = [UInt8](data)
        var beats = [SleepV2Features.Beat]()
        var previous = -1
        for i in stride(from: 0, to: bytes.count, by: 4) {
            let time = Int(bytes[i]) | Int(bytes[i + 1]) << 8
            let ibi = Int(bytes[i + 2]) | Int(bytes[i + 3]) << 8
            guard time > previous, time < Int(epoch), (300...2000).contains(ibi) else { return nil }
            beats.append(.init(seconds: Double(epochIndex * Int(epoch) + time) / 1000, interval: Double(ibi)))
            previous = time
        }
        return beats
    }

    #if canImport(CoreML)
    // Use the CPU's predictable float32 execution path for this small flexible-shape
    // mixed-precision model; no dependence on a GPU or Neural Engine being available.
    static func configuration() -> MLModelConfiguration {
        let config = MLModelConfiguration()
        config.computeUnits = .cpuOnly
        return config
    }

    #endif
}
