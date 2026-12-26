import Foundation
#if canImport(CoreML)
import CoreML
#endif

enum CoreMLSleepStageV2 {
    typealias Predictor = CoreMLSleepStageClassifier.Predictor
    private static let classes: [HealthSleepStage] = [.awake, .light, .deep, .rem]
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

    static func stages(records: [HealthRecord], markers: [HealthRecord], nowMs: Int64? = nil,
                       predict: Predictor = bundledPrediction) -> [HealthSleepStageWindow] {
        // A finished marker describes one exact UTC grid. Conflicting markers (including
        // identical starts) make the affected time interval ambiguous, not two nights.
        let effective = resolvedMarkers(records: records, markers: markers, nowMs: nowMs)
        let valid = effective.filter { marker in
            guard marker.kind == "sleepSession", marker.source == "wear", marker.quality == "measured",
                  marker.startMs >= 0, marker.startMs % epoch == 0, marker.endMs > marker.startMs else { return false }
            let span = marker.endMs - marker.startMs
            return span % epoch == 0 && (60...1440).contains(span / epoch) &&
                marker.values["epochs"] == Double(span / epoch)
        }.sorted { ($0.startMs, $0.endMs) < ($1.startMs, $1.endMs) }
        let sessions = Dictionary(grouping: records) { $0.values["sessionMs"] }
        var result = [HealthSleepStageWindow]()
        var latestEnd: Int64 = -1
        for (offset, marker) in valid.enumerated() {
            let first = marker.startMs, span = marker.endMs - first
            let overlaps = first < latestEnd || (offset + 1 < valid.count && valid[offset + 1].startMs < marker.endMs)
            latestEnd = max(latestEnd, marker.endMs)
            guard !overlaps, let group = sessions[Double(first)], group.count == Int(span / epoch) else { continue }
            let ordered = group.sorted { $0.startMs < $1.startMs }
            var motion = [Double?](), beats = [[SleepV2Features.Beat]]()
            for (index, record) in ordered.enumerated() {
                guard record.kind == "sleepEpoch", record.source == "wear",
                      record.startMs == first + Int64(index) * epoch,
                      record.endMs == first + Int64(index + 1) * epoch,
                      let samples = record.values["accSamples"], samples.rounded() == samples,
                      (0...750).contains(samples),
                      record.quality == "measured" ||
                          (record.quality == "unknown" && samples == 0 && record.payloadBase64 == nil &&
                           record.values.count == 2),
                      let decoded = decode(record.payloadBase64, epochIndex: index) else { break }
                let value = record.values["motionVariance"]
                motion.append(samples >= 675 ? value.flatMap { $0.isFinite && $0 >= 0 ? $0 : nil } : nil)
                beats.append(decoded)
            }
            guard motion.count == ordered.count, motion.compactMap({ $0 }).count >= 60 else { continue }
            // Unlike the offline benchmark, show no label for motion-only or beat-only slots.
            let observed = motion.indices.map { motion[$0] != nil && beats[$0].count >= 6 }
            guard observed.contains(true) else { continue }
            let inputs = SleepV2Features.extract(motion: motion, beats: beats)
            guard let rows = try? predict(inputs), rows.count == ordered.count,
                  rows.allSatisfy({ row in
                      row.count == 4 && row.allSatisfy { $0.isFinite && (0...1).contains($0) } &&
                          abs(row.reduce(0, +) - 1) < 0.005
                  }) else { continue }
            for (index, record) in ordered.enumerated() {
                let row = rows[index]
                let best = row.firstIndex(of: row.max() ?? 0) ?? 0
                result.append(HealthSleepStageWindow(recordID: record.id,
                    start: Date(timeIntervalSince1970: Double(record.startMs) / 1000),
                    end: Date(timeIntervalSince1970: Double(record.endMs) / 1000),
                    stage: observed[index] ? classes[best] : .unknown, isV2: true))
            }
        }
        return result
    }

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

    static func bundledPrediction(_ features: [[Float]]) throws -> [[Float]]? {
        #if canImport(CoreML)
        guard let model = bundled else { return nil }
        return try CoreMLSleepStageClassifier.probabilities(features, model: model, width: 24)
        #else
        return nil
        #endif
    }

    #if canImport(CoreML)
    private static let bundled: MLModel? = {
        guard let url = Bundle.main.url(forResource: "LoxisSleepStageNetV2", withExtension: "mlmodelc"),
              let model = try? MLModel(contentsOf: url, configuration: configuration()),
              compatible(model) else { return nil }
        return model
    }()

    // Use the CPU's predictable float32 execution path for this small flexible-shape
    // mixed-precision model; no dependence on a GPU or Neural Engine being available.
    static func configuration() -> MLModelConfiguration {
        let config = MLModelConfiguration()
        config.computeUnits = .cpuOnly
        return config
    }

    static func compatible(_ model: MLModel) -> Bool {
        let description = model.modelDescription
        guard let metadata = description.metadata[.creatorDefinedKey] as? [String: String],
              metadata["feature_spec.json"] == SleepV2Features.contract,
              description.inputDescriptionsByName.count == 1, description.outputDescriptionsByName.count == 1,
              let input = description.inputDescriptionsByName["features"]?.multiArrayConstraint,
              input.dataType == .float32, input.shape.count == 3, input.shape[0].intValue == 1,
              (1...2880).contains(input.shape[1].intValue), input.shape[2].intValue == 24,
              description.outputDescriptionsByName["stage_probs"]?.multiArrayConstraint?.dataType == .float32
        else { return false }
        return true
    }
    #endif
}
