import Foundation
import XCTest
@testable import WearProxy

final class ECGSignalQualityWireTests: XCTestCase {
    private let id = "00000000-0000-4000-8000-000000000045"

    private func trace(seconds: Int = 25, hz: Int = 500,
                       metadata: [String: Double], source: String = "samsung",
                       quality: String = "measured", kind: String = "ecg") -> HealthRecord {
        // Synthetic bytes, identical between grading tests. Never include real health data.
        let payload = Data(repeating: 0xFF, count: seconds * hz * 2).base64EncodedString()
        let start = Int64.max - 30_000
        return HealthRecord(id: id, kind: kind, startMs: start, endMs: start + Int64(seconds * 1_000),
                            values: ["sampleRateHz": Double(hz), "durationSec": Double(seconds)]
                                .merging(metadata) { _, new in new },
                            source: source, quality: quality, payloadBase64: payload)
    }

    private struct Envelope: Encodable {
        let records: [HealthRecord]
        let type = "records"
        let v = 1
    }

    func testGoodAndFairNativeMetadataPreservesExactSamplesAndWireBounds() throws {
        let fixtures: [(Double, Double, ECGSignalQuality)] = [
            (4, 0, .good), (0, 0, .good), (9.999_999, 0, .good),
            (15, 1, .fair), (10, 1, .fair), (25, 1, .fair)
        ]
        for seconds in [25, 30] {
            let legacy = trace(seconds: seconds, metadata: ["bpm": 72])
            let oldSamples = try ECGTrace(record: legacy).samples
            for (percent, code, grade) in fixtures {
                let r = trace(seconds: seconds, metadata: ["bpm": 72, "signalQuality": code, "badSqiPct": percent])
                XCTAssertEqual(r.ecgSignalQuality, grade)
                XCTAssertEqual(r.ecgBadSqiPct, percent)
                XCTAssertEqual(r.ecgBPM, 72)
                XCTAssertEqual(r.payloadBase64, legacy.payloadBase64)

                let data = try HealthWire.records(r)
                XCTAssertLessThan(data.count, HealthWire.maxBytes)
                XCTAssertEqual(try HealthWire.decodeRecords(data), [r])
                XCTAssertEqual(try XCTUnwrap(r.payloadBase64.flatMap { Data(base64Encoded: $0) }).count,
                               seconds * 500 * 2)
                XCTAssertNoThrow(try r.withoutPayload.validate(headerOnly: true))
                XCTAssertThrowsError(try r.withoutPayload.validate())
                XCTAssertEqual(r.withoutPayload.ecgSignalQuality, grade)
                XCTAssertEqual(r.withoutPayload.ecgBadSqiPct, percent)
                let decoded = try ECGTrace(record: r)
                XCTAssertEqual(decoded.rate, 500)
                XCTAssertEqual(decoded.duration, Double(seconds))
                XCTAssertEqual(decoded.samples, oldSamples)
                XCTAssertEqual(decoded.samples.count, seconds * 500)
                XCTAssertEqual(decoded.signalQuality, grade)
                XCTAssertEqual(decoded.badSqiPct, percent)
                XCTAssertEqual(decoded.bpm, 72)
            }
        }
    }

    func testPoorAndInconsistentMetadataRejectedBeforeRenderingOrSync() throws {
        let invalid: [[String: Double]] = [
            ["bpm": 72, "signalQuality": 2, "badSqiPct": 32],
            ["bpm": 72, "signalQuality": 2, "badSqiPct": 4], // poor also means no reliable BPM
            ["bpm": 72, "signalQuality": 0, "badSqiPct": 10],
            ["bpm": 72, "signalQuality": 1, "badSqiPct": 9.999],
            ["bpm": 72, "signalQuality": 1, "badSqiPct": 25.000_001],
            ["bpm": 72, "signalQuality": 0, "badSqiPct": -0.001],
            ["bpm": 72, "signalQuality": 1, "badSqiPct": 100.001],
            ["bpm": 72, "signalQuality": -1, "badSqiPct": 4],
            ["bpm": 72, "signalQuality": 0.5, "badSqiPct": 4],
            ["bpm": 72, "signalQuality": 3, "badSqiPct": 4],
            ["bpm": 72, "signalQuality": 0],
            ["bpm": 72, "badSqiPct": 4],
            ["signalQuality": 0, "badSqiPct": 4],
            ["heartRateBpm": 72, "signalQuality": 0, "badSqiPct": 4],
            ["bpm": 29.999, "signalQuality": 0, "badSqiPct": 4],
            ["bpm": 200.001, "signalQuality": 1, "badSqiPct": 15]
        ]
        for metadata in invalid {
            let r = trace(metadata: metadata)
            XCTAssertNil(r.ecgBPM, "An invalid grade must never surface its BPM.")
            XCTAssertThrowsError(try r.validate())
            XCTAssertThrowsError(try r.withoutPayload.validate(headerOnly: true))
            XCTAssertThrowsError(try HealthWire.records(r))
            // The incoming envelope must independently reject malformed grades.
            XCTAssertThrowsError(try HealthWire.decodeRecords(HealthWire.encode(Envelope(records: [r]))))
            XCTAssertThrowsError(try ECGTrace(record: r))
        }
        for metadata in [
            ["bpm": 72.0, "signalQuality": 0.0, "badSqiPct": Double.nan],
            ["bpm": 72.0, "signalQuality": Double.infinity, "badSqiPct": 4.0],
            ["bpm": Double.nan, "signalQuality": 0.0, "badSqiPct": 4.0]
        ] {
            let r = trace(metadata: metadata)
            XCTAssertNil(r.ecgBPM)
            XCTAssertThrowsError(try r.validate())
        }

        let validPair = ["bpm": 72.0, "signalQuality": 1.0, "badSqiPct": 15.0]
        for row in [
            trace(hz: 250, metadata: validPair),
            trace(metadata: validPair, kind: "ppg"),
            trace(metadata: validPair, source: "manual"),
            trace(metadata: validPair, quality: "estimated")
        ] {
            XCTAssertNil(row.ecgBPM)
            XCTAssertThrowsError(try row.validate())
        }
    }

    func testHistoricalNativeAndLegacy250HaveUnknownQualityWithoutLosingRate() throws {
        for (hz, seconds, metadata) in [
            (500, 25, ["bpm": 72.0]),
            (500, 30, ["bpm": 72.0]),
            (250, 25, ["heartRateBpm": 72.0]),
            (250, 30, ["bpm": 72.0])
        ] {
            let r = trace(seconds: seconds, hz: hz, metadata: metadata)
            XCTAssertEqual(try HealthWire.decodeRecords(HealthWire.records(r)), [r])
            XCTAssertNil(r.ecgSignalQuality)
            XCTAssertNil(r.ecgBadSqiPct)
            XCTAssertEqual(r.ecgSignalQualityLabel, LoxisL10n.tr("health.ecg.quality.unknown"))
            let loaded = try ECGTrace(record: r)
            XCTAssertNil(loaded.signalQuality)
            XCTAssertNil(loaded.badSqiPct)
            XCTAssertEqual(loaded.bpm, 72)
        }
        let noHistoricalRate = trace(metadata: [:])
        XCTAssertNoThrow(try noHistoricalRate.validate())
        XCTAssertNil(try ECGTrace(record: noHistoricalRate).bpm)
        XCTAssertNil(noHistoricalRate.ecgSignalQuality)
    }

    func testFairNativeMetadataSurvivesFragmentedTransferAndColdDurableRead() throws {
        let r = trace(metadata: ["bpm": 72, "signalQuality": 1, "badSqiPct": 15])
        let data = try HealthWire.records(r)
        var cursor = HealthReadCursor()
        for offset in stride(from: 0, to: data.count, by: 176) {
            let hi = min(data.count, offset + 176)
            var frame = Data([1, UInt8(truncatingIfNeeded: offset), UInt8(offset >> 8),
                              UInt8(truncatingIfNeeded: data.count), UInt8(data.count >> 8)])
            frame.append(data[offset..<hi])
            XCTAssertEqual(try cursor.accept(frame), hi == data.count)
        }
        XCTAssertEqual(cursor.buffer, data)

        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let peer = UUID(), sync = HealthPhoneSync(defaults: defaults, root: root)
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        let saved = expectation(description: "Fair native trace and grade durably delivered")
        sync.receive(cursor.buffer, from: peer) { result in
            XCTAssertEqual(result, .saved(r.id)); saved.fulfill()
        }
        wait(for: [saved], timeout: 5)
        let cold = HealthPhoneSync(defaults: defaults, root: root)
        cold.connected(peer)
        XCTAssertEqual(try cold.summaries(), [r.withoutPayload])
        let loaded = try XCTUnwrap(cold.record(id: r.id))
        XCTAssertEqual(loaded, r)
        XCTAssertEqual(loaded.ecgSignalQuality, .fair)
        XCTAssertEqual(loaded.ecgBadSqiPct, 15)
        XCTAssertEqual(loaded.ecgBPM, 72)
        XCTAssertEqual(try ECGTrace(record: loaded).samples.count, 12_500)
    }

    func testAllSevenQualityLocalizationsResolve() throws {
        let keys = ["good", "fair", "poor", "unknown", "summary", "title", "bad_windows", "bad_windows_title"]
        for lang in ["en", "uk", "de", "es", "fr", "pl", "nl"] {
            for suffix in keys {
                let value = try XCTUnwrap(LoxisL10n.localizedString(forKey: "health.ecg.quality." + suffix,
                                                                 language: lang))
                XCTAssertFalse(value.isEmpty)
                if suffix == "summary" || suffix == "bad_windows" { XCTAssertTrue(value.contains("%@")) }
            }
        }
        XCTAssertEqual(ECGSignalQuality.good.label, "Good")
        XCTAssertEqual(ECGSignalQuality.fair.label, "Fair")
        XCTAssertEqual(ECGSignalQuality.poor.label, "Poor")
        XCTAssertEqual(LoxisL10n.localizedString(forKey: "health.ecg.quality.fair", language: "en"),
                       "Fair (artifacts)")
    }
}
