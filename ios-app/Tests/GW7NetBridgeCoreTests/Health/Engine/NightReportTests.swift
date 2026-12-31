import XCTest
@testable import WearProxy

final class NightReportTests: XCTestCase {
    private let start = Date(timeIntervalSince1970: 1_799_999_970)
    private func many(_ s: HealthSleepStage, _ n: Int) -> [HealthSleepStage] { Array(repeating: s, count: n) }

    func testLongestSessionBadgeUsesMatchingEpochTiersNotNightUnionOrPreroll() throws {
        func session(_ start: Int64, _ count: Int, pre: Int) -> CoreMLSleepStageV2.Session {
            let rows = (0..<count).map { index -> HealthRecord in
                let ms = start + Int64(index) * 30_000
                return HealthRecord(id: "r-\(ms)", kind: "sleepEpoch", startMs: ms, endMs: ms+30_000,
                                    values: [:], source: "wear", quality: "measured")
            }
            let marker = HealthRecord(id: "s-\(start)", kind: "sleepSession", startMs: start,
                endMs: start + Int64(count) * 30_000, values: ["preEpochs": Double(pre)], source: "wear", quality: "measured")
            return .init(records: rows, motion: Array(repeating: nil, count: count),
                         beats: Array(repeating: [], count: count), marker: marker, completion: .explicit)
        }
        let long = session(0, 4, pre: 1), short = session(180_000, 2, pre: 0)
        typealias E = CoreMLSleepStageV2.V4SessionEvidence
        let a = E(epochTier: [.m0, .m2, nil, .m2], timestamps: [0, 30, 60, 90], preEpochs: 1)
        let b = E(epochTier: [.m3, .m3], timestamps: [180, 210], preEpochs: 0)
        let historical = HealthSleepStageWindow(recordID: "r-30000", start: Date(timeIntervalSince1970: 30),
            end: Date(timeIntervalSince1970: 120), stage: .light, isV2: true, stageModelVersion: CoreMLSleepStageV2.v4Label)
        func report(_ evidence: [E]) throws -> SleepNightReport {
            try XCTUnwrap(SleepNightReport(sessions: [short, long], runs: [historical], v4Evidence: evidence))
        }
        XCTAssertEqual(E.displayLabel([b, a]), "SleepStageNet V4 M2 (50%)")
        XCTAssertEqual(try report([b, a]).modelLabel, "SleepStageNet V4 M2")
        let mixed = E(epochTier: [.m0, .m4, .m2, nil], timestamps: a.timestamps, preEpochs: 1)
        XCTAssertEqual(try report([b, mixed]).modelLabel, "SleepStageNet V4 M2 (50%)")
        let shifted = E(epochTier: a.epochTier, timestamps: [30, 60, 90, 120], preEpochs: 1)
        XCTAssertEqual(try report([shifted]).modelLabel, CoreMLSleepStageV2.v4Label)
        XCTAssertEqual(try report([b]).modelLabel, CoreMLSleepStageV2.v4Label)
        XCTAssertEqual(try report([a, mixed]).modelLabel, CoreMLSleepStageV2.v4Label)
    }

    // A single missing sensor epoch can destroy the only five-minute sleep run
    // even though the night's aggregate sensor coverage is well above 90%.
    func testTimingFallsBackWhenSufficientCoverageDoesNotEstablishOnset() throws {
        let stages = many(.awake, 10) + many(.light, 10) + many(.awake, 100)
        let missingIBI = try timingReport(stages: stages, missingIBI: [15])
        XCTAssertEqual(missingIBI.timingInputMask, 3)
        XCTAssertEqual(missingIBI.v4?.onset, start.addingTimeInterval(300))
        XCTAssertNil(missingIBI.estimatedTiming)

        let missingPulse = try timingReport(stages: stages, missingPulse: [15], missingIBI: [15])
        XCTAssertNil(missingPulse.timingInputMask)
        XCTAssertNil(missingPulse.v4)
        XCTAssertEqual(missingPulse.estimatedTiming?.onset, start.addingTimeInterval(300))
        XCTAssertEqual(missingPulse.estimatedTiming?.finalWake, start.addingTimeInterval(600))
        XCTAssertNil(missingPulse.estimatedTiming?.latency)
        XCTAssertNil(missingPulse.estimatedTiming?.score)
    }

    func testLegacyPrerollDoesNotCountAsActiveSleepWithoutBedMarker() throws {
        let stages = many(.light, 12) + many(.awake, 10) + many(.light, 20) + many(.awake, 78)
        let preOnly = many(.light, 12) + many(.awake, 108)
        let all = Set(stages.indices)
        for missing in [Set<Int>(), all] {
            let report = try timingReport(stages: stages, pre: 12, missingPulse: missing, missingIBI: missing)
            let timing = try XCTUnwrap(missing.isEmpty ? report.v4 : report.estimatedTiming)
            XCTAssertEqual(timing.onset, start.addingTimeInterval(22 * 30))
            XCTAssertEqual(timing.asleepBy, start.addingTimeInterval(22 * 30))
            XCTAssertNil(timing.latency) // An active recording boundary is not a bedtime.
            XCTAssertNil(timing.score)

            let empty = try timingReport(stages: preOnly, pre: 12, missingPulse: missing, missingIBI: missing)
            XCTAssertNil(empty.v4)
            XCTAssertNil(empty.estimatedTiming)
        }
    }

    func testPrerollPreservesProvenBedMarkerAndPartialEpoch() throws {
        let stages = many(.light, 12) + many(.awake, 10) + many(.light, 20) + many(.awake, 78)
        let bed = start.addingTimeInterval(12 * 30 + 15)
        let report = try timingReport(stages: stages, pre: 12, bed: bed)
        XCTAssertEqual(report.v4?.onset, start.addingTimeInterval(22 * 30))
        XCTAssertEqual(report.v4?.latency, 4.75)
        XCTAssertNil(report.v4?.score)
    }

    private func timingReport(stages: [HealthSleepStage], pre: Int = 0, bed: Date? = nil,
                              missingPulse: Set<Int> = [], missingIBI: Set<Int> = []) throws -> SleepNightReport {
        let startMs = Int64(start.timeIntervalSince1970 * 1000)
        let records: [HealthRecord] = stages.indices.map { i in
            let ms = startMs + Int64(i) * 30_000
            var values: [String: Double] = ["sessionMs": Double(startMs), "accSamples": 750, "motionVariance": 0.02]
            if !missingPulse.contains(i) { values["hrMedianBpm"] = 60 }
            return .init(id: "r-\(ms)", kind: "sleepEpoch", startMs: ms, endMs: ms + 30_000,
                         values: values, source: "wear", quality: "measured")
        }
        var markerValues = ["epochs": Double(stages.count), "preEpochs": Double(pre)]
        markerValues["bedMs"] = bed.map { $0.timeIntervalSince1970 * 1000 }
        let marker = HealthRecord(id: "s-\(startMs)", kind: "sleepSession", startMs: startMs,
            endMs: startMs + Int64(stages.count) * 30_000, values: markerValues, source: "wear", quality: "measured")
        let beats: [[SleepV2Features.Beat]] = stages.indices.map { i in
            missingIBI.contains(i) ? [] : (1...6).map { .init(seconds: Double(i * 30 + $0), interval: 1000) }
        }
        let session = CoreMLSleepStageV2.Session(records: records, motion: Array(repeating: 0.02, count: stages.count),
            beats: beats, marker: marker, completion: .explicit)
        let runs: [HealthSleepStageWindow] = records.indices.map { i in
            .init(recordID: records[i].id, start: start.addingTimeInterval(Double(i * 30)),
                  end: start.addingTimeInterval(Double((i + 1) * 30)), stage: stages[i],
                  isV2: true, stageModelVersion: CoreMLSleepStageV2.v4Label)
        }
        let tiers: [SleepEpochTier?] = records.indices.map { i in
            missingPulse.contains(i) ? .m0 : (missingIBI.contains(i) ? .m1 : .m3)
        }
        return try XCTUnwrap(SleepNightReport(sessions: [session], runs: runs,
            v4Evidence: [.init(epochTier: tiers, timestamps: records.map { Double($0.startMs) / 1000 }, preEpochs: pre)]))
    }

    func testSustainedOnsetAndReturnToSleep() {
        var stages = many(.awake, 60) + many(.light, 90)
        stages += many(.awake, 12) + many(.deep, 60) + many(.awake, 10)
        let report = SleepBoundaries(start: start, stages: stages, bed: start)
        XCTAssertEqual(report.onset, start.addingTimeInterval(1800))
        XCTAssertEqual(report.latency, 30)
        XCTAssertEqual(report.finalWake, start.addingTimeInterval(222 * 30))
        XCTAssertNotNil(report.score)
    }
    func testUnknownCannotConfirmBoundary() {
        let stages = many(.light, 9) + [.unknown] + many(.deep, 20) + many(.awake, 9)
        let r = SleepBoundaries(start: start, stages: stages)
        XCTAssertNil(r.onset)
        XCTAssertNotNil(r.asleepBy)
        XCTAssertNil(r.finalWake)
        XCTAssertNil(r.latency)
        XCTAssertNil(r.score)
        XCTAssertNil(SleepBoundaries(start: start, stages: many(.light, 9)).asleepBy)
        XCTAssertNil(SleepBoundaries(start: start, stages: many(.awake, 30)).onset)
    }
    func testUnknownAfterBedWithholdsLatencyAndFullReferenceScore() {
        let stages = many(.awake, 10) + many(.unknown, 20) + [.awake]
            + many(.light, 160) + many(.awake, 10)
        // Bedtime falls halfway through the last missing epoch.
        let bed = start.addingTimeInterval(29 * 30 + 15)
        let report = SleepBoundaries(start: start, stages: stages, bed: bed)
        XCTAssertNil(report.onset)
        XCTAssertEqual(report.asleepBy, start.addingTimeInterval(31 * 30))
        XCTAssertNil(report.latency)
        XCTAssertNil(report.score)
        XCTAssertNil(SleepBoundaries(start: start, stages: stages).score)

        // The same missing interval ends exactly at this later bedtime.
        let later = SleepBoundaries(start: start, stages: stages, bed: start.addingTimeInterval(30 * 30))
        XCTAssertEqual(later.latency, 0.5)
        XCTAssertNotNil(later.score)
    }

    func testBedBeforeRecordingWithholdsLatency() {
        let stages = many(.awake, 30) + many(.light, 160) + many(.awake, 10)
        let report = SleepBoundaries(start: start, stages: stages, bed: start.addingTimeInterval(-15))
        XCTAssertNil(report.onset)
        XCTAssertEqual(report.asleepBy, start.addingTimeInterval(30 * 30))
        XCTAssertNil(report.latency)
        XCTAssertNil(report.score)
        XCTAssertNil(SleepBoundaries(start: start, stages: stages).score)
        XCTAssertEqual(SleepBoundaries(start: start, stages: stages, bed: start).latency, 15)
    }

    func testUnknownTailCannotBeFinalWakeEvenAfterTenAwakeEpochs() {
        let stages = many(.awake, 10) + many(.light, 100) + many(.awake, 10) + many(.unknown, 10)
        let report = SleepBoundaries(start: start, stages: stages, bed: start)
        XCTAssertNotNil(report.onset)
        XCTAssertNil(report.finalWake)
        let returnedToSleep = stages + many(.deep, 20) + many(.awake, 10)
        XCTAssertEqual(SleepBoundaries(start: start, stages: returnedToSleep, bed: start).finalWake,
                       start.addingTimeInterval(Double(returnedToSleep.count - 10) * 30))
    }

    func testDisplayOnlySleepRateUsesQualifiedDirectOrActuallyDerivedIBIAndActualSpan() throws {
        let origin: Int64 = 1_800_000
        func epoch(_ i: Int, bins: Double?, bpm: Double, payload: String? = nil) -> HealthRecord {
            var values: [String: Double] = ["sessionMs": Double(origin), "accSamples": 750, "motionVariance": 0.02,
                                            "hrMedianBpm": bpm]
            values["hrBins"] = bins
            let start = origin + Int64(i) * 30_000
            return .init(id: UUID().uuidString.lowercased(), kind: "sleepEpoch", startMs: start,
                         endMs: start + 30_000, values: values, source: "wear", quality: "measured", payloadBase64: payload)
        }
        let direct = epoch(1, bins: 2, bpm: 60)
        var data = Data()
        for time in stride(from: 800, through: 4800, by: 800) {
            data.append(contentsOf: [UInt8(truncatingIfNeeded: time), UInt8(time >> 8), 32, 3])
        }
        let measuredIBI = epoch(2, bins: nil, bpm: 90, payload: data.base64EncodedString())
        let oldUnknown = epoch(4, bins: nil, bpm: 80)
        let directOnly = try XCTUnwrap(SleepHeartRateDisplay.records(headers: [direct], hydrated: [], existing: []).first)
        XCTAssertEqual(SleepHeartRateDisplay.provenance(directOnly), .direct)
        XCTAssertEqual(directOnly.startMs, direct.startMs)
        XCTAssertEqual(directOnly.endMs, direct.endMs)
        XCTAssertEqual(directOnly.quality, "estimated")
        XCTAssertTrue(HealthExportPlan.samples(directOnly).isEmpty)
        let derived = try XCTUnwrap(SleepHeartRateDisplay.records(headers: [measuredIBI.withoutPayload],
            hydrated: [measuredIBI], existing: []).first)
        XCTAssertEqual(derived.values["bpm"], 75)
        XCTAssertEqual(SleepHeartRateDisplay.provenance(derived), .derived)
        let noHydration = try XCTUnwrap(SleepHeartRateDisplay.records(headers: [measuredIBI.withoutPayload],
            hydrated: [], existing: []).first)
        XCTAssertEqual(SleepHeartRateDisplay.provenance(noHydration), .unknown)
        XCTAssertEqual(noHydration.values["bpm"], 90)
        let mixed = try XCTUnwrap(SleepHeartRateDisplay.records(headers: [direct, measuredIBI.withoutPayload, oldUnknown],
            hydrated: [measuredIBI], existing: []).first)
        XCTAssertEqual(SleepHeartRateDisplay.provenance(mixed), .mixed)
        XCTAssertEqual(mixed.startMs, direct.startMs)
        XCTAssertEqual(mixed.endMs, oldUnknown.endMs)
        XCTAssertEqual(mixed.values["sleepHREpochs"], 3)
        XCTAssertEqual(mixed.values["bpm"], 75)
        XCTAssertTrue(HealthExportPlan.samples(mixed).isEmpty)
    }

    func testWire() throws {
        let m = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepSession",
            startMs: 30000, endMs: 3630000, values: ["epochs":120, "batteryStart":99, "batteryEnd":78,
            "motionHz":25, "preEpochs":30, "lockMs":5678, "batchMs":30000, "bedMs":930000],
            source:"wear",quality:"measured")
        XCTAssertNoThrow(try m.validate())
        XCTAssertEqual(HealthReadCursor.rewind(raw:false,writeCapacity:182,sleepV2:true,nightStats:true),Data([3,18,185,0]))
        XCTAssertEqual(HealthReadCursor.rewind(raw:false,writeCapacity:182,nightStats:true),Data([3,0,185,0]))
    }
}
