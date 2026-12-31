import Foundation
import XCTest
#if canImport(CoreML)
import CoreML
#endif
@testable import WearProxy

final class SleepV2Tests: XCTestCase {
    func testSidecarAloneOrWithGapCannotAuthorizeNapStaging() {
        let start: Int64 = 1_800_000
        let context = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepContextV1",
            startMs: start, endMs: start + 120 * 30_000,
            values: ["version": 1, "role": 2, "preEpochs": 0, "activeEpochs": 120, "confirmation": 1],
            source: "wear", quality: "measured", timeZoneIdentifier: "Etc/UTC")
        let slots = (0..<120).map { offset -> HealthRecord in
            let at = start + Int64(offset) * 30_000
            return .init(id: UUID().uuidString.lowercased(), kind: "sleepEpoch", startMs: at, endMs: at + 30_000,
                         values: ["sessionMs": Double(start), "accSamples": 750, "motionVariance": 0],
                         source: "wear", quality: "measured")
        }
        for rows in [[context], [context] + Array(slots.dropLast()), [context] + slots] {
            let partition = SleepSessionPartition(records: rows, authorizedIDs: Set(slots.map(\.id)))
            XCTAssertEqual(partition.sessions.first?.role, .unresolved)
            XCTAssertNil(partition.sessions.first?.napInferenceMarker)
        }
        let incomplete = [context] + Array(slots.dropLast())
        let partition = SleepSessionPartition(records: incomplete, authorizedIDs: Set(incomplete.map(\.id)))
        XCTAssertEqual(partition.sessions.first?.role, .unresolved)
        XCTAssertNil(partition.sessions.first?.napInferenceMarker)
    }

    func testIncompleteTransferDoesNotRunModelAndMissingMotionStaysUnknown() throws {
        let first: Int64 = 1_800_000
        var data = Data()
        for time in stride(from: 800, through: 4800, by: 800) {
            data.append(contentsOf: [UInt8(truncatingIfNeeded: time), UInt8(time >> 8), 32, 3])
        }
        let payload = data.base64EncodedString()
        var epochs: [HealthRecord] = []
        for i in 0..<61 {
            let startMs: Int64 = first + Int64(i) * 30_000
            let endMs: Int64 = startMs + 30_000
            var values: [String: Double] = ["sessionMs": Double(first), "accSamples": 0]
            if i != 4 {
                values["accSamples"] = 750
                values["motionVariance"] = 0.01
            }
            epochs.append(HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepEpoch",
                         startMs: startMs, endMs: endMs, values: values,
                         source: "wear", quality: "measured", payloadBase64: payload))
        }
        let marker = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepSession",
                                  startMs: first, endMs: first + 61 * 30_000,
                                  values: ["epochs": 61], source: "wear", quality: "measured")
        XCTAssertEqual(try HealthWire.decodeRecords(HealthWire.records(epochs[0])), [epochs[0]])
        let blocked: CoreMLSleepStageV2.Predictor = { _ in XCTFail("Ran on incomplete data"); return nil }
        XCTAssertTrue(CoreMLSleepStageV2.stages(records: epochs, markers: [], predict: blocked).isEmpty)
        XCTAssertTrue(CoreMLSleepStageV2.stages(records: Array(epochs.dropFirst()), markers: [marker], predict: blocked).isEmpty)
        let stages = CoreMLSleepStageV2.stages(records: epochs.reversed(), markers: [marker]) { rows in
            XCTAssertEqual(rows.count, 61)
            XCTAssertEqual(rows.first?.count, SleepVariant.width)
            XCTAssertEqual(rows[4][6], 0)
            XCTAssertEqual(rows[0][7], 0.16, accuracy: 0.00001)
            return rows.map { _ in [0, 0, 0, 1] }
        }
        XCTAssertEqual(stages.count, 61)
        XCTAssertEqual(stages.filter { $0.stage == .unknown }.map(\.recordID), [epochs[4].id])
        XCTAssertEqual(stages.filter { $0.stage == .rem }.count, 60)
        XCTAssertTrue(HealthSleepExportPlan.samples(stages, includeSleepStages: true).isEmpty)
    }

    private struct Golden: Decodable {
        let contract: String
        let features: [[Float]]
    }

    private var repository: URL {
        var url = URL(fileURLWithPath: #filePath)
        for _ in 0..<6 { url.deleteLastPathComponent() }
        return url
    }

    private func reference() throws -> Golden {
        let url = repository.appendingPathComponent("ml/sleep_stage_v2/golden_vectors.json")
        return try JSONDecoder().decode(Golden.self, from: Data(contentsOf: url))
    }

    // Mirrors the integer-only synthetic input generator in sleep_stage_v2/golden.py.
    private func fixture() -> (motion: [Double?], beats: [[SleepV2Features.Beat]]) {
        let n = 64
        let motion: [Double?] = (0..<n).map { i in
            if i == 4 || i == 30 { return nil }
            return i == 6 ? 70 : Double(i * 17 % 53) / 1000
        }
        var beats = [[SleepV2Features.Beat]](repeating: [], count: n)
        var end = 0, index = 0
        while end < n * 30_000 {
            let interval = 700 + index * 37 % 211 + (end / 30_000 % 7) * 18
            end += interval
            let epoch = end / 30_000
            if epoch < n, epoch != 12, epoch != 36 || end % 30_000 < 3700 {
                beats[epoch].append(.init(seconds: Double(end) / 1000, interval: Double(interval)))
            }
            index += 1
        }
        return (motion, beats)
    }

    func testAll24ColumnsMatchPythonIncludingBeatGapsAndSpectrum() throws {
        let ref = try reference()
        XCTAssertEqual(SleepV2Features.contract, ref.contract)
        let night = fixture()
        let actual = SleepV2Features.extract(motion: night.motion, beats: night.beats)
        XCTAssertEqual(actual.count, 64)
        XCTAssertEqual(actual.count, ref.features.count)
        for (i, pair) in zip(actual, ref.features).enumerated() {
            XCTAssertEqual(pair.0.count, 24)
            XCTAssertEqual(pair.0.count, pair.1.count)
            for (j, values) in zip(pair.0, pair.1).enumerated() {
                XCTAssertEqual(values.0, values.1, accuracy: 0.00001, "epoch \(i), column \(j)")
            }
        }
        XCTAssertTrue(actual.contains { $0[23] == 1 })
        XCTAssertTrue(actual.contains { $0[9] == 0 })
        let invalid = SleepV2Features.extract(motion: [.infinity, -.infinity, -1, .nan], beats: [[],[],[],[]])
        XCTAssertTrue(invalid.allSatisfy { row in row.allSatisfy(\.isFinite) && row[2...23].allSatisfy { $0 == 0 } })
    }

    private func wireFixture(first: Int64) -> ([HealthRecord], HealthRecord) {
        let (motion, beats) = fixture()
        let epochs = motion.indices.map { i -> HealthRecord in
            var data = Data()
            for beat in beats[i] {
                let offset = Int((beat.seconds * 1000).rounded()) - i * 30_000
                let interval = Int(beat.interval)
                data.append(contentsOf: [UInt8(truncatingIfNeeded: offset), UInt8(offset >> 8),
                                         UInt8(truncatingIfNeeded: interval), UInt8(interval >> 8)])
            }
            let start = first + Int64(i) * 30_000
            var values: [String: Double] = ["sessionMs": Double(first), "accSamples": motion[i] == nil ? 0 : 750]
            values["motionVariance"] = motion[i]
            return HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepEpoch",
                         startMs: start, endMs: start + 30_000, values: values, source: "wear",
                         quality: "measured", payloadBase64: data.isEmpty ? nil : data.base64EncodedString())
        }
        return (epochs, HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepSession",
            startMs: first, endMs: first + Int64(motion.count) * 30_000,
            values: ["epochs": Double(motion.count)], source: "wear", quality: "measured"))
    }

    func testV4MasksMissingMotionAndPreservesClassOrder() throws {
        let (epochs, marker) = wireFixture(first: 3_000_000)
        let ref = try reference()
        let stages = CoreMLSleepStageV2.stages(records: epochs, markers: [marker]) { x in
            XCTAssertEqual(x.count, ref.features.count)
            for (a, b) in zip(x, ref.features) {
                for (u, v) in zip(a, b) { XCTAssertEqual(u, v, accuracy: 0.00001) }
            }
            return x.indices.map { i in (0..<4).map { $0 == i % 4 ? 1 : 0 } }
        }
        XCTAssertEqual(stages.count, 64)
        XCTAssertEqual(stages.prefix(4).map(\.stage), [.awake,.light,.deep,.rem])
        XCTAssertEqual(stages.filter { $0.stage == .unknown }.map(\.recordID),
                       [4,30].map { epochs[$0].id })
    }

    func testExplicitEmptyGapParticipatesOnlyAsUnknown() throws {
        var (epochs, marker) = wireFixture(first: 3_000_000)
        let old = epochs[4]
        epochs[4] = .init(id: old.id, kind: old.kind, startMs: old.startMs, endMs: old.endMs,
                          values: ["sessionMs": Double(marker.startMs), "accSamples": 0],
                          source: "wear", quality: "unknown")
        XCTAssertNoThrow(try epochs[4].validate())
        let stages = CoreMLSleepStageV2.stages(records: epochs, markers: [marker]) { x in
            XCTAssertEqual(x[4][6], 0)
            XCTAssertEqual(x[4][7], 0)
            return x.map { _ in [1,0,0,0] }
        }
        XCTAssertEqual(stages.count, epochs.count)
        XCTAssertEqual(stages.first { $0.recordID == old.id }?.stage, .unknown)
    }

    func testOverlapsDuplicatesMalformedRowsAndUnavailableModelReturnNoStages() {
        let (a, marker) = wireFixture(first: 3_000_000)
        let (b, overlap) = wireFixture(first: 3_030_000)
        let blocked: CoreMLSleepStageV2.Predictor = { _ in XCTFail("Should not predict"); return nil }
        XCTAssertTrue(CoreMLSleepStageV2.stages(records: a + b, markers: [marker, overlap], predict: blocked).isEmpty)
        XCTAssertTrue(CoreMLSleepStageV2.stages(records: a, markers: [marker, marker], predict: blocked).isEmpty)
        XCTAssertTrue(CoreMLSleepStageV2.stages(records: Array(a.dropFirst()) + [a[1]], markers: [marker], predict: blocked).isEmpty)
        XCTAssertTrue(CoreMLSleepStageV2.stages(records: a, markers: [marker], predict: { _ in nil }).isEmpty)
        XCTAssertTrue(CoreMLSleepStageV2.stages(records: a, markers: [marker], predict: { x in
            x.map { _ in [0,0,0,.nan] }
        }).isEmpty)
    }

    func testSettledMarkerlessNightRecoversWhileInProgressGappedOrOverlappingStayBlocked() {
        let (night, _) = wireFixture(first: 3_000_000)
        let lastEnd: Int64 = 3_000_000 + Int64(night.count) * 30_000
        let settledNow: Int64 = lastEnd + CoreMLSleepStageV2.settledGapMs
        let inProgressNow: Int64 = lastEnd + CoreMLSleepStageV2.settledGapMs - 1
        let blocked: CoreMLSleepStageV2.Predictor = { _ in XCTFail("Should not predict"); return nil }

        // In-progress (< 10 min settled), gapped, and overlapping markerless sessions stay blocked.
        XCTAssertTrue(CoreMLSleepStageV2.stages(records: night, markers: [], nowMs: inProgressNow, predict: blocked).isEmpty)
        var gapped = night
        gapped.remove(at: 10)
        XCTAssertTrue(CoreMLSleepStageV2.stages(records: gapped, markers: [], nowMs: settledNow, predict: blocked).isEmpty)
        let (overlap, _) = wireFixture(first: 3_030_000)
        XCTAssertTrue(CoreMLSleepStageV2.stages(records: night + overlap, markers: [], nowMs: settledNow, predict: blocked).isEmpty)

        // Settled (>= 10 min), strictly contiguous 60+ epoch markerless night recovers & classifies.
        let resolved = CoreMLSleepStageV2.resolvedMarkers(records: night, markers: [], nowMs: settledNow)
        XCTAssertEqual(resolved.count, 1)
        XCTAssertEqual(resolved[0].startMs, 3_000_000)
        XCTAssertEqual(resolved[0].endMs, lastEnd)
        XCTAssertNoThrow(try resolved[0].validate())
        let stages = CoreMLSleepStageV2.stages(records: night.reversed(), markers: [], nowMs: settledNow) { x in
            XCTAssertEqual(x.count, night.count)
            return x.map { _ in [0, 1, 0, 0] }
        }
        XCTAssertEqual(stages.count, night.count)
        XCTAssertEqual(stages.filter { $0.stage == .light }.count, night.count - 2)
        XCTAssertEqual(stages.filter { $0.stage == .unknown }.count, 2)
    }

    func testV4FeaturesAndEligibilityUseTheSameGridAcrossTiers() throws {
        let (rows, marker) = wireFixture(first: 1_800_000)
        let sessions = CoreMLSleepStageV2.validatedSessions(records: rows.reversed(), markers: [marker])
        let night = try XCTUnwrap(sessions.first)
        XCTAssertTrue(CoreMLSleepStageV2.validatedSessions(records: Array(rows.dropLast()), markers: [marker]).isEmpty)
        var x = SleepStageComparison.features(night)
        XCTAssertEqual(x[0][24], 0.8946931, accuracy: 0.00001)
        XCTAssertEqual(x[12][24], 0)
        XCTAssertTrue(x.allSatisfy { $0.count == 42 && $0[34...41].allSatisfy { $0 == 0 } })
        x[0][25] = 1
        x[0][34] = 1
        x[0][38] = 1
        XCTAssertTrue(SleepStageComparison.inputs(x, for: .m0)[0][7...41].allSatisfy { $0 == 0 })
        XCTAssertTrue(SleepStageComparison.inputs(x, for: .m1)[0][7...24].allSatisfy { $0 == 0 })
        XCTAssertEqual(SleepStageComparison.inputs(x, for: .m1)[0][25], 1)
        XCTAssertEqual(SleepStageComparison.inputs(x, for: .m2)[0][34], 0)
        XCTAssertEqual(SleepStageComparison.inputs(x, for: .m3)[0][34], 1)
        XCTAssertEqual(SleepStageComparison.inputs(x, for: .m3)[0][38], 0)
        XCTAssertEqual(SleepStageComparison.inputs(x, for: .m4)[0][38], 1)
        for tier in SleepVariant.allCases {
            let input = SleepStageComparison.inputs(SleepStageComparison.features(night), for: tier)
            XCTAssertEqual(input.count, 64)
            XCTAssertTrue(input.allSatisfy { $0.count == SleepVariant.width && $0.allSatisfy(\.isFinite) })
            let known = tier == .m0 ? rows.indices.filter { ![4, 30].contains($0) } : []
            XCTAssertEqual(input.indices.filter { SleepStageComparison.eligible(input[$0], for: tier) }, known)
        }
    }

    #if canImport(CoreML)
    func testV4UniversalPackageAgainstTorchScript() throws {
        let (records, marker) = wireFixture(first: 1_800_000)
        let night = try XCTUnwrap(CoreMLSleepStageV2.validatedSessions(records: records, markers: [marker]).first)
        let source = repository.appendingPathComponent("ios-app/Models/\(SleepVariant.resource).mlpackage")
        let compiled = try MLModel.compileModel(at: source)
        defer { try? FileManager.default.removeItem(at: compiled) }
        let model = try MLModel(contentsOf: compiled, configuration: CoreMLSleepStageV2.configuration())
        let features = SleepStageComparison.features(night)
        let output = try XCTUnwrap(CoreMLSleepStageClassifier.probabilities(features, model: model, width: SleepVariant.width))
        XCTAssertTrue(SleepStageComparison.validPrediction(output, count: 64))
        let expected: [Float] = [0.9303133, 0.0612851, 0.0062005, 0.0022011]
        for (actual, target) in zip(output[15], expected) {
            XCTAssertEqual(actual, target, accuracy: 0.002)
        }
    }
    #endif
}

/// Production diagnosis uses the same validation result as inference; fixtures
/// never contain real health data. Keep cases near the V2 gates.
final class SleepV2DiagnosticTests: XCTestCase {
    private let first: Int64 = 7_200_000
    private enum StubError: Error { case predictor, disk }

    private func payload() -> String {
        var bytes = Data()
        for t in stride(from: 800, through: 4800, by: 800) {
            bytes.append(contentsOf: [UInt8(truncatingIfNeeded: t), UInt8(t >> 8), 32, 3])
        }
        return bytes.base64EncodedString()
    }

    private func epoch(_ i: Int, samples: Double, variance: Double?, beats: Bool = true) -> HealthRecord {
        let at = first + Int64(i) * 30_000
        var v = ["sessionMs": Double(first), "accSamples": samples]
        if let variance { v["motionVariance"] = variance }
        return HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepEpoch",
            startMs: at, endMs: at + 30_000, values: v, source: "wear", quality: "measured",
            payloadBase64: beats ? payload() : nil)
    }

    private func marker(_ count: Int) -> HealthRecord {
        .init(id: UUID().uuidString.lowercased(), kind: "sleepSession", startMs: first,
              endMs: first + Int64(count) * 30_000, values: ["epochs": Double(count)], source: "wear", quality: "measured")
    }

    func testCompleteLongNight59And60MotionEpochsAreDifferentNotIncompleteSync() throws {
        let mark = marker(660)
        let rows = (0..<660).map { i in
            epoch(i, samples: i < 59 ? 750 : 674, variance: i < 59 ? 0.01 : nil)
        }
        let bad = CoreMLSleepStageV2.validate(records: rows, markers: [mark])
        let d = try XCTUnwrap(bad.diagnostics.first)
        XCTAssertEqual(d.reason, .insufficientMotion)
        XCTAssertEqual(d.expectedEpochs, 660)
        XCTAssertEqual(d.receivedEpochs, 660)
        XCTAssertEqual(d.validEpochs, 660)
        XCTAssertEqual(d.motionEpochs, 59)
        XCTAssertEqual(d.ibiEpochs, 660)
        XCTAssertEqual(d.jointEpochs, 59)
        XCTAssertEqual(d.longestJointGap, 601)
        XCTAssertTrue(bad.sessions.isEmpty)
        XCTAssertTrue(CoreMLSleepStageV2.inferPrimary(bad) { _ in XCTFail("Unqualified session ran the model"); return nil }.stages.isEmpty)
        var better = rows; better[59] = epoch(59, samples: 675, variance: 0)
        let pass = CoreMLSleepStageV2.validate(records: better, markers: [mark])
        XCTAssertEqual(pass.sessions.count, 1)
        XCTAssertEqual(pass.diagnostics[0].motionEpochs, 60)
        let stages = CoreMLSleepStageV2.inferPrimary(pass) { $0.map { _ in [0, 1, 0, 0] } }.stages
        XCTAssertEqual(stages.filter { $0.stage != .unknown }.count, 60)
    }

    func testMotionBoundariesAndBadVarianceDoNotFabricateCoverage() {
        let n = 64, mark = marker(n)
        let rows = (0..<n).map { i in epoch(i, samples: 750, variance: 0) }
        let cases: [(Double, Double?, Int, SleepV2DiagnosticReason)] = [
            (674, nil, 63, .ready), (675, 0, 64, .ready), (750, 0.01, 64, .ready),
            (751, 0.01, 63, .invalidEpoch), (750, nil, 63, .ready),
            (750, Double.nan, 63, .ready), (750, -1, 63, .ready)
        ]
        for (samples, variance, expectedMotion, reason) in cases {
            var candidate = rows
            candidate[30] = epoch(30, samples: samples, variance: variance)
            let audit = CoreMLSleepStageV2.validate(records: candidate, markers: [mark])
            XCTAssertEqual(audit.diagnostics[0].motionEpochs, expectedMotion)
            XCTAssertEqual(audit.diagnostics[0].reason, reason)
            XCTAssertEqual(audit.sessions.count, reason == .ready ? 1 : 0)
        }
    }

    func testDisjointMotionAndIBISupportV4StagesWithLimitedReportTiming() {
        let mark = marker(120)
        let rows = (0..<120).map { i in epoch(i, samples: i < 60 ? 750 : 0, variance: i < 60 ? 0 : nil, beats: i >= 60) }
        let audit = CoreMLSleepStageV2.validate(records: rows, markers: [mark])
        XCTAssertEqual(audit.sessions.count, 1)
        XCTAssertEqual(audit.diagnostics[0].motionEpochs, 60)
        XCTAssertEqual(audit.diagnostics[0].ibiEpochs, 60)
        XCTAssertEqual(audit.diagnostics[0].jointEpochs, 0)
        XCTAssertEqual(audit.diagnostics[0].reason, .noJointCoverage)
        let inferred = CoreMLSleepStageV2.inferPrimary(audit) { inputs in
            inputs.map { _ in [0, 1, 0, 0] }
        }
        XCTAssertEqual(inferred.stages.filter { $0.stage == .light }.count, 60)
        XCTAssertEqual(inferred.stages.filter { $0.stage == .unknown }.count, 60)
        let report = SleepNightReport(sessions: audit.sessions, runs: HealthAnalytics.chartRuns(inferred.stages))
        XCTAssertEqual(report?.signals.filter { $0 == 1 }.count, 60)
        XCTAssertEqual(report?.signals.filter { $0 == 4 }.count, 60)
        XCTAssertNil(report?.v4)

        // Even confident stage runs need measured joint signals for timing.
        let fabricated = rows.enumerated().map { i, r in
            HealthSleepStageWindow(recordID: r.id,
                start: Date(timeIntervalSince1970: Double(r.startMs) / 1000),
                end: Date(timeIntervalSince1970: Double(r.endMs) / 1000),
                stage: i < 10 || i >= 110 ? .awake : .light)
        }
        let guarded = SleepNightReport(sessions: audit.sessions, runs: HealthAnalytics.chartRuns(fabricated))
        XCTAssertNil(guarded?.v4)
    }

    func testMissingMarkerDuplicateOverlapMissingRowsAndMalformedPayloadAreDistinct() {
        let rows = (0..<60).map { epoch($0, samples: 750, variance: 0) }
        let mark = marker(60)
        XCTAssertEqual(CoreMLSleepStageV2.validate(records: rows, markers: []).diagnostics[0].reason, .missingMarker)
        XCTAssertEqual(CoreMLSleepStageV2.validate(records: rows, markers: [mark, mark]).diagnostics[0].reason, .overlap)
        let overlap = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepSession",
            startMs: first + 30_000, endMs: first + 61 * 30_000, values: ["epochs": 60], source: "wear", quality: "measured")
        XCTAssertTrue(CoreMLSleepStageV2.validate(records: rows, markers: [mark, overlap]).diagnostics.allSatisfy { $0.reason == .overlap })
        let partial = Array(rows.dropFirst())
        let missing = CoreMLSleepStageV2.validate(records: partial, markers: [mark])
        XCTAssertEqual(missing.diagnostics[0].reason, .incompleteGrid)
        XCTAssertEqual(missing.diagnostics[0].receivedEpochs, 59)
        var malformed = rows
        let r = rows[0]
        malformed[0] = .init(id: r.id, kind: r.kind, startMs: r.startMs, endMs: r.endMs, values: r.values,
                            source: r.source, quality: r.quality, payloadBase64: "AAAA")
        let rejected = CoreMLSleepStageV2.validate(records: malformed, markers: [mark])
        XCTAssertTrue(rejected.sessions.isEmpty)
        XCTAssertEqual(rejected.diagnostics[0].reason, .invalidPayload)
        XCTAssertNil(rejected.diagnostics[0].ibiEpochs)
    }

    func testHeaderOnlyHydrationReportsUnknownAndPredictorFailuresRemainDistinct() {
        let rows = (0..<60).map { epoch($0, samples: 750, variance: 0) }
        let mark = marker(60), headers = rows.map(\.withoutPayload)
        let cases: [(SleepV2Hydration, SleepV2DiagnosticReason)] = [
            (.notAttempted, .hydrationUnavailable), (.missingRow, .hydrationMissingRow),
            (.invalidPayload, .hydrationInvalidPayload), (.headerMismatch, .hydrationMismatch), (.readError, .hydrationReadError)
        ]
        for (hydration, reason) in cases {
            let rejected = CoreMLSleepStageV2.validate(records: headers, markers: [mark], hydration: [first: hydration])
            XCTAssertTrue(rejected.sessions.isEmpty)
            XCTAssertNil(rejected.diagnostics[0].ibiEpochs)
            XCTAssertNil(rejected.diagnostics[0].jointEpochs)
            XCTAssertNil(rejected.diagnostics[0].longestJointGap)
            XCTAssertEqual(rejected.diagnostics[0].reason, reason)
        }
        let valid = CoreMLSleepStageV2.validate(records: rows, markers: [mark], hydration: [first: .loaded])
        XCTAssertEqual(CoreMLSleepStageV2.inferPrimary(valid) { _ in nil }.diagnostics[0].reason, .predictorUnavailable)
        XCTAssertEqual(CoreMLSleepStageV2.inferPrimary(valid) { _ in throw StubError.predictor }.diagnostics[0].reason, .predictorError)
        XCTAssertEqual(CoreMLSleepStageV2.inferPrimary(valid) { _ in [[0, 1, 0, 0]] }.diagnostics[0].reason, .invalidPrediction)
        XCTAssertEqual(CoreMLSleepStageV2.inferPrimary(valid) { $0.map { _ in [0, 1, 0, 0] } }.diagnostics[0].reason, .ready)
    }

    func testDiskReadAndPayloadFailureNeverPublishPartialHydration() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let inbox = HealthInbox(root)
        let rows = (0..<60).map { epoch($0, samples: 750, variance: 0) }
        let mark = marker(60)
        for row in rows + [mark] { try inbox.commit(row) }
        let headers = try inbox.summaries()
        let hydrated = try inbox.dashboardHydration(headers, stillAllowed: { true })
        XCTAssertEqual(hydrated.hydration[first], .loaded)
        let last = rows[59], file = root.appendingPathComponent(last.id).appendingPathExtension("json")
        let broken = HealthRecord(id: last.id, kind: last.kind, startMs: last.startMs, endMs: last.endMs,
            values: last.values, source: last.source, quality: last.quality, payloadBase64: "AAAA")
        try HealthWire.encode(broken).write(to: file)
        let malformed = try inbox.dashboardHydration(headers, stillAllowed: { true })
        XCTAssertEqual(malformed.hydration[first], .invalidPayload)
        XCTAssertTrue(malformed.records.allSatisfy { $0.payloadBase64 == nil })
        try FileManager.default.removeItem(at: file)
        let missing = try inbox.dashboardHydration(headers, stillAllowed: { true })
        XCTAssertEqual(missing.hydration[first], .missingRow)
        XCTAssertTrue(missing.records.allSatisfy { $0.payloadBase64 == nil })
        // Inject one disk error at the same read boundary so permission/root
        // differences on CI do not affect the fixture.
        let readFailure = try inbox.dashboardHydration(headers, stillAllowed: { true }, readRecord: { id in
            if id == last.id { throw StubError.disk }
            return try inbox.record(id)
        })
        XCTAssertEqual(readFailure.hydration[first], .readError)
        XCTAssertTrue(readFailure.records.allSatisfy { $0.payloadBase64 == nil })
        var permissionChecks = 0
        let revoked = try inbox.dashboardHydration(headers, stillAllowed: {
            permissionChecks += 1; return permissionChecks < 5
        })
        XCTAssertTrue(revoked.records.allSatisfy { !$0.isSleepFeature })
        XCTAssertTrue(revoked.hydration.isEmpty)
    }
    func testV4TimingUsesMeasuredJointInputsFromTheSelectedSession() throws {
        let m = marker(120)
        let mark = HealthRecord(id: m.id, kind: m.kind, startMs: m.startMs, endMs: m.endMs,
            values: m.values.merging(["bedMs": Double(first)]) { a, _ in a }, source: m.source, quality: m.quality)
        for jointCount in [0, 60, 120] {
            let rows = (0..<120).map { i -> HealthRecord in
                let r = epoch(i, samples: 750, variance: 0, beats: i < jointCount)
                return .init(id: r.id, kind: r.kind, startMs: r.startMs, endMs: r.endMs,
                    values: r.values.merging(["hrMedianBpm": 75]) { a, _ in a },
                    source: r.source, quality: r.quality, payloadBase64: r.payloadBase64)
            }
            let validation = CoreMLSleepStageV2.validate(records: rows, markers: [mark])
            let inferred = CoreMLSleepStageV2.inferPrimary(validation) { inputs in
                inputs.indices.map { i in i < 10 || i >= 110 ? [1,0,0,0] : [0,1,0,0] }
            }
            let report = try XCTUnwrap(SleepNightReport(sessions: validation.sessions,
                runs: HealthAnalytics.chartRuns(inferred.stages)))
            XCTAssertEqual(report.signals.filter { $0 == 7 }.count, jointCount)
            XCTAssertEqual(report.signals.filter { $0 == 3 }.count, 120 - jointCount)
            XCTAssertEqual(report.timingInputMask, jointCount == 120 ? 7 : 3)
            XCTAssertNotNil(report.v4?.onset)
            XCTAssertNotNil(report.v4?.finalWake)
            XCTAssertEqual(report.v4?.latency, 5)
        }
    }

    private func withBPM(_ row: HealthRecord, bpm: Double?) -> HealthRecord {
        var values = row.values
        values["hrMedianBpm"] = bpm
        return .init(id: row.id, kind: row.kind, startMs: row.startMs, endMs: row.endMs, values: values,
                     source: row.source, quality: row.quality, payloadBase64: row.payloadBase64)
    }

    func testV4BPMAndTemperatureNumPyParity() {
        let hr: [Double?] = [60, 64, 34, 73, 68, 61, 92, 191, 80]
        let temp: [Double?] = [31, nil, 32, 34, 43, 33, 36, 35, nil]
        let rows = hr.enumerated().map { i, bpm in
            withBPM(epoch(i, samples: 750, variance: 0, beats: false), bpm: bpm)
        }
        let session = CoreMLSleepStageV2.Session(records: rows, motion: rows.map { _ in 0 },
            beats: rows.map { _ in [] }, marker: marker(rows.count), completion: .explicit)
        let x = SleepStageComparison.features(session, temperatures: temp)
        let expectedBPM: [[Float]] = [
            [-0.5714286,-0.5714286,-1.2777778,0.1052632,0,-2.0146326,0],
            [-0.2857143,-0.2857143,-0.8703704,-0.8684211,-0.9128838,0.0437204,0.0408163],
            [0,0,0,0,0,0,0], [0.3571429,0.3571429,-0.7777778,0.0789474,-1.1291409,0,1.0408163],
            [0,0,0,0,0,0,-0.4285714], [-0.5,-0.5,0,-1.6578947,0,0,-1.2857143],
            [1.7142857,1.7142857,0.1944444,-0.8947368,0.034653,-0.0577987,2.2959184],
            [0,0,0,0,0,0,0], [0.8571429,0.8571429,1.3888889,3.0526316,0,-0.0277788,-0.4897959]
        ]
        let expectedTemp: [[Float]] = [
            [-1,-1,1.125], [0,0,0], [-0.6,-0.6,-0.375], [0.2,0.2,0.75], [0,0,0],
            [-0.2,-0.2,0], [1,1,-1.125], [0.6,0.6,-0.125], [0,0,0]
        ]
        for i in x.indices {
            XCTAssertEqual(x[i][25], [2, 7].contains(i) ? 0 : 1)
            XCTAssertEqual(x[i][34], [1, 4, 8].contains(i) ? 0 : 1)
            for j in 0..<7 { XCTAssertEqual(x[i][27 + j], expectedBPM[i][j], accuracy: 0.00001) }
            for j in 0..<3 { XCTAssertEqual(x[i][35 + j], expectedTemp[i][j], accuracy: 0.00001) }
            XCTAssertTrue(x[i][38..<42].allSatisfy { $0 == 0 })
        }
        let gradient = SleepStageComparison.gradient([1, 3, .nan, 7, 11])
        XCTAssertEqual(gradient[0], 2)
        XCTAssertTrue(gradient[1].isNaN)
        XCTAssertEqual(gradient[2], 2)
        XCTAssertTrue(gradient[3].isNaN)
        XCTAssertEqual(gradient[4], 4)
        XCTAssertEqual(SleepStageComparison.gradient([.nan]), [0])
    }

    func testV4UniversalMixedEpochsAndUnavailableModel() throws {
        let mark = marker(64)
        let rows = (0..<64).map { i in
            withBPM(epoch(i, samples: i == 4 ? 0 : 750, variance: i == 4 ? nil : 0, beats: i != 1),
                    bpm: i == 3 ? nil : 75)
        }
        let temp = HealthRecord(id: UUID().uuidString.lowercased(), kind: "overnightTemperature",
            startMs: rows[1].startMs, endMs: rows[1].startMs,
            values: ["skinTempCelsius": 34, "sampleCount": 1, "ambientSampleCount": 0],
            source: "samsung", quality: "measured")
        let index = HealthAnalytics.temperatureIndex(records: [temp], scoreEligibleIDs: [temp.id])
        let validation = CoreMLSleepStageV2.validate(records: rows, markers: [mark])
        let aligned = validation.aligningTemperatures(index)
        let slots = try XCTUnwrap(aligned.sessions.first).temperatures
        XCTAssertNil(slots[0]); XCTAssertEqual(slots[1], temp); XCTAssertNil(slots[2])
        let span = HealthRecord(id: UUID().uuidString.lowercased(), kind: temp.kind,
            startMs: rows[2].startMs, endMs: rows[3].startMs, values: temp.values,
            source: temp.source, quality: temp.quality)
        let spanIndex = HealthAnalytics.temperatureIndex(records: [span], scoreEligibleIDs: [span.id])
        let spanned = try XCTUnwrap(validation.aligningTemperatures(spanIndex).sessions.first).temperatures
        XCTAssertEqual(spanned[2], span)
        XCTAssertEqual(spanned[3], span)
        XCTAssertNil(spanned[4])
        let predictor: CoreMLSleepStageV2.Predictor = { input in input.map { _ in [0,1,0,0] } }
        let universal = CoreMLSleepStageV2.inferPrimary(aligned, predictV4: { input in
            XCTAssertEqual(input[1][34], 1)
            XCTAssertEqual(input[1][9], 0)
            XCTAssertTrue(input.allSatisfy { $0[38..<42].allSatisfy { $0 == 0 } })
            return try predictor(input)
        })
        XCTAssertEqual(universal.stages.first?.stageModelVersion, CoreMLSleepStageV2.v4Label)
        XCTAssertEqual(Array(universal.v4Sessions[0].epochTier.prefix(5)), [.m2, .m1, .m2, .m0, nil])
        XCTAssertEqual(universal.stages[1].stage, .light)
        XCTAssertEqual(universal.stages[3].stage, .light)
        XCTAssertEqual(universal.stages[4].stage, .unknown)
        XCTAssertTrue(universal.stages.allSatisfy(\.isV2))

        let missingModel = CoreMLSleepStageV2.inferPrimary(validation, predictV4: { _ in nil })
        XCTAssertEqual(missingModel.diagnostics.first?.reason, .predictorUnavailable)
        XCTAssertTrue(missingModel.stages.isEmpty)
        XCTAssertTrue(missingModel.v4Sessions.isEmpty)

        let failure = CoreMLSleepStageV2.inferPrimary(validation, predictV4: { _ in throw StubError.predictor })
        XCTAssertEqual(failure.diagnostics.first?.reason, .predictorError)
        XCTAssertTrue(failure.stages.isEmpty)
        let invalidPredictions: [[[Float]]] = [
            Array(repeating: [0.2, 0.2, 0.2, 0.2], count: rows.count),
            [[1, 0, 0, .nan]]
        ]
        for invalid in invalidPredictions {
            let result = CoreMLSleepStageV2.inferPrimary(validation,
                predictV4: { _ in invalid })
            XCTAssertEqual(result.diagnostics.first?.reason, .invalidPrediction)
            XCTAssertTrue(result.stages.isEmpty)
        }

        let noBPM = rows.map { withBPM($0, bpm: nil) }
        let noBPMValidation = CoreMLSleepStageV2.validate(records: noBPM, markers: [mark])
        let motionOnly = CoreMLSleepStageV2.inferPrimary(noBPMValidation, predictV4: predictor)
        XCTAssertEqual(motionOnly.motionOnlyRatio, 1)
        XCTAssertEqual(motionOnly.stages[0].stage, .light)
        XCTAssertEqual(motionOnly.stages[4].stage, .unknown)

        var before = HealthV2NightCache(), reused = HealthV2NightCache(), after = HealthV2NightCache()
        let cold = before.infer(validation, reusing: .init(), predictV4: predictor)
        _ = reused.infer(validation, reusing: before, predictV4: { _ in XCTFail("Expected cache hit"); return nil })
        let warm = after.infer(aligned, reusing: reused, predictV4: { input in
            XCTAssertEqual(input[1][34], 1)
            return try predictor(input)
        })
        XCTAssertEqual(cold.stages.first?.stageModelVersion, CoreMLSleepStageV2.v4Label)
        XCTAssertEqual(warm.stages.first?.stageModelVersion, CoreMLSleepStageV2.v4Label)
    }

    func testSameValidationCanRetryAfterPredictorErrorWithoutNewRecords() {
        let rows = (0..<60).map { epoch($0, samples: 750, variance: 0) }
        let audit = CoreMLSleepStageV2.validate(records: rows, markers: [marker(60)])
        var firstCache = HealthV2NightCache(), secondCache = HealthV2NightCache()
        let failed = firstCache.infer(audit, reusing: .init()) { _ in throw StubError.predictor }
        XCTAssertEqual(failed.diagnostics[0].reason, .predictorError)
        let success = secondCache.infer(audit, reusing: firstCache) { inputs in inputs.map { _ in [0,1,0,0] } }
        XCTAssertEqual(success.stages.count, 60)
        XCTAssertEqual(success.diagnostics[0].reason, .ready)
    }

}
