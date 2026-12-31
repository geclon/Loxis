import Foundation
import XCTest
@testable import WearProxy

final class OvernightOdiAnalyticsTests: XCTestCase {
    private typealias O = OvernightOdiAnalytics
    private func series(_ value: (Int) -> Double) -> [O.Point] {
        (0...4000).map { .init(ms: Int64($0 * 1000), saturation: value($0), stream: "a") }
    }
    func testAbsentAndSparseAreNotZero() {
        XCTAssertNil(O.evaluate(points: [], startMs: 0, endMs: 4_000_000))
        let sparse = series { _ in 98 }.filter { $0.ms % 30_000 == 0 }
        XCTAssertNil(O.evaluate(points: sparse, startMs: 0, endMs: 4_000_000))
    }
    func testSupportedTimeThresholdsDurationAndRecovery() throws {
        let values = series { t in
            if (320...337).contains(t) { return 95 } // 3 only
            if (809...824).contains(t) { return 89 } // both, 15 measured seconds <90%
            if (1792...1798).contains(t) { return 93 } // too short
            if t >= 3950 { return 93 } // right-censored
            return 98
        }
        let result = try XCTUnwrap(O.evaluate(points: values, startMs: 0, endMs: 4_000_000))
        let events = try XCTUnwrap(result.events)
        XCTAssertEqual(events.three, 2); XCTAssertEqual(events.four, 1)
        XCTAssertEqual(result.minimum, 89); XCTAssertEqual(result.below90, 15)
        XCTAssertEqual(result.observed, 4000); XCTAssertEqual(events.eligibleSeconds, 3880)
        XCTAssertEqual(events.odi3, 7200 / 3880.0, accuracy: 0.00001)
    }
    func testFlatCoveredSeriesIsZeroAndMixedSourceDuplicateReject() throws {
        let values = series { _ in 98 }
        let r = try XCTUnwrap(O.evaluate(points: values, startMs: 0, endMs: 4_000_000))
        XCTAssertEqual(r.events?.three, 0); XCTAssertEqual(r.events?.four, 0); XCTAssertEqual(r.below90, 0)
        XCTAssertNil(O.evaluate(points: values + [values[100]], startMs: 0, endMs: 4_000_000))
        var mixed = values
        mixed[90] = .init(ms: 90_000, saturation: 98, stream: "b")
        XCTAssertNil(O.evaluate(points: mixed, startMs: 0, endMs: 4_000_000))
    }
    func testGapCannotCompleteEvent() throws {
        let v = series { t in (400...420).contains(t) ? 91 : 98 }.filter { $0.ms < 415_000 || $0.ms > 435_000 }
        let r = try XCTUnwrap(O.evaluate(points: v, startMs: 0, endMs: 4_000_000))
        XCTAssertEqual(r.events?.three, 0); XCTAssertEqual(r.events?.four, 0)
        XCTAssertEqual(r.observed, 3978); XCTAssertEqual(r.events?.eligibleSeconds, 3738)
    }
    func testFirstMinuteCountsForMinimumT90AndMeasuredCoverageNotOdi() throws {
        let r = try XCTUnwrap(O.evaluate(points: series { $0 < 60 ? 87 : 98 }, startMs: 0, endMs: 4_000_000))
        XCTAssertEqual(r.minimum, 87); XCTAssertEqual(r.below90, 59)
        XCTAssertEqual(r.observed, 4000); XCTAssertEqual(r.fraction, 1)
        XCTAssertEqual(r.events?.eligibleSeconds, 3880); XCTAssertEqual(r.events?.three, 0)
    }
    func testFragmentedMeasuredCoverageDoesNotManufactureZeroEvents() throws {
        let v = series { _ in 97 }.filter { $0.ms % 90_000 >= 2_000 }
        let r = try XCTUnwrap(O.evaluate(points: v, startMs: 0, endMs: 4_000_000))
        XCTAssertGreaterThan(r.fraction, 0.9); XCTAssertEqual(r.minimum, 97)
        XCTAssertNil(r.events) // none of the short segments ever acquired a 2-minute baseline
    }
    func testLegacyRowsCannotAttestAContinuousDeviceByThemselves() {
        let rows = series { _ in 97 }.map { point in
            HealthRecord(id: UUID().uuidString, kind: "spo2", startMs: point.ms, endMs: point.ms,
                         values: ["percent": point.saturation], source: "wear", quality: "measured")
        }
        XCTAssertNil(O.night(records: rows, attestedStreams: [:], startMs: 0, endMs: 4_000_000))
        var proofs = Dictionary(uniqueKeysWithValues: rows.map { ($0.id, "source-a-session-1") })
        XCTAssertEqual(O.night(records: rows, attestedStreams: proofs, startMs: 0, endMs: 4_000_000)?.events?.three, 0)
        proofs[rows[100].id] = "source-b-session-2"
        XCTAssertNil(O.night(records: rows, attestedStreams: proofs, startMs: 0, endMs: 4_000_000))
    }
    func testPreRollAndAbsentTiersAreNeverGuessed() {
        var i = CoreMLSleepStageV2.Inference(stages: [], diagnostics: [])
        XCTAssertNil(i.v4DisplayLabel)
        i.v4Sessions = [.init(epochTier: [.m0, .m1, nil, .m2, .m4], timestamps: [0,30,60,90,120], preEpochs: 1)]
        XCTAssertEqual(i.v4DisplayLabel, "SleepStageNet V4 M1 (33%)")
        i.v4Sessions = [.init(epochTier: [.m3], timestamps: [0], preEpochs: 0)]
        XCTAssertEqual(i.v4DisplayLabel, "SleepStageNet V4 M3")
    }

    func testV4DisplayLabelWeightsSessionsByValidActiveEpochCount() {
        var i = CoreMLSleepStageV2.Inference(stages: [], diagnostics: [])
        i.v4Sessions = [
            .init(epochTier: [.m1, .m2, nil, .m2, .m2, .m2, .m2],
                  timestamps: [0, 30, 60, 90, 120, 150, 180], preEpochs: 1),
            .init(epochTier: [.m1], timestamps: [210], preEpochs: 0),
            .init(epochTier: [.m1, .m1], timestamps: [240, 270], preEpochs: 0),
            .init(epochTier: [.m1, .m1], timestamps: [300], preEpochs: 0),
            .init(epochTier: [.m1], timestamps: [330], preEpochs: -1),
            .init(epochTier: [.m1], timestamps: [360], preEpochs: 2)
        ]
        XCTAssertEqual(i.v4DisplayLabel, "SleepStageNet V4 M2 (63%)")
    }

    func testMixedV4DisplayLabelRoundsToAtMost99Percent() {
        var i = CoreMLSleepStageV2.Inference(stages: [], diagnostics: [])
        i.v4Sessions = [.init(epochTier: Array(repeating: .m2, count: 200) + [.m1],
                              timestamps: (0...200).map { Double($0 * 30) }, preEpochs: 0)]
        XCTAssertEqual(i.v4DisplayLabel, "SleepStageNet V4 M2 (99%)")
    }
}
