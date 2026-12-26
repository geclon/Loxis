import Foundation
import XCTest
#if canImport(CoreML)
import CoreML
#endif
@testable import WearProxy

final class SleepV2Tests: XCTestCase {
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
            XCTAssertEqual(rows.first?.count, 24)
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
        let features, probabilities: [[Float]]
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

    func testMasksMissingMeasurementsAndPreservesClassOrder() throws {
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
                       [4,12,30,36].map { epochs[$0].id })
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
        XCTAssertEqual(stages.filter { $0.stage == .light }.count, night.count - 4)
        XCTAssertEqual(stages.filter { $0.stage == .unknown }.count, 4)
    }

    #if canImport(CoreML)
    func testActualV2PackageCompilesAndMatchesReference() throws {
        let source = repository.appendingPathComponent("ios-app/Models/LoxisSleepStageNetV2.mlpackage")
        let compiled = try MLModel.compileModel(at: source)
        defer { try? FileManager.default.removeItem(at: compiled) }
        let model = try MLModel(contentsOf: compiled, configuration: CoreMLSleepStageV2.configuration())
        XCTAssertTrue(CoreMLSleepStageV2.compatible(model))
        let ref = try reference()
        let night = fixture()
        let x = SleepV2Features.extract(motion: night.motion, beats: night.beats)
        let y = try XCTUnwrap(CoreMLSleepStageClassifier.probabilities(x, model: model, width: 24))
        XCTAssertEqual(y.count, ref.probabilities.count)
        for (a, b) in zip(y, ref.probabilities) {
            XCTAssertEqual(a.count, 4)
            XCTAssertTrue(a.allSatisfy { $0.isFinite && (0...1).contains($0) })
            XCTAssertEqual(a.reduce(0, +), 1, accuracy: 0.001)
            for (u, v) in zip(a, b) { XCTAssertEqual(u, v, accuracy: 0.001) }
        }
    }
    #endif
}
