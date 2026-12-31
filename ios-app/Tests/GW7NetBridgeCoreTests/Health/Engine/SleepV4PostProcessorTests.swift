import Foundation
import XCTest
@testable import WearProxy

final class SleepV4PostProcessorTests: XCTestCase {
    private let wake: [Float] = [1, 0, 0, 0]
    private let core: [Float] = [0, 1, 0, 0]
    private let rem: [Float] = [0, 0, 0, 1]
    private let startMs: Int64 = 1_800_000

    func testFeatureContractForFiveHours() throws {
        // A magnitude variance of 0.01 g² has already been converted on the watch.
        let varianceSI = 0.01 * 9.81 * 9.81
        let records = (0..<600).map { epoch($0, bpm: true, variance: varianceSI) }
        let session = try XCTUnwrap(CoreMLSleepStageV2.validatedSessions(records: records,
                                                                        markers: [marker(600)]).first)
        let v2 = SleepV2Features.extract(motion: session.motion, beats: session.beats)
        let v4 = SleepStageComparison.features(session)
        XCTAssertEqual(try XCTUnwrap(session.motion[0]), varianceSI, accuracy: 1e-10)
        XCTAssertEqual(v4.count, 600)
        XCTAssertTrue(v4.allSatisfy { $0.count == 42 })
        for i in [0, 300, 599] {
            XCTAssertEqual(Array(v4[i].prefix(24)), v2[i])
            XCTAssertEqual(v4[i][0], Float(i) / 599, accuracy: 1e-6)
            XCTAssertEqual(v4[i][1], Float(i) / 960, accuracy: 1e-6)
            XCTAssertEqual(v4[i][2], Float(log1p(varianceSI * 1000) / 3), accuracy: 1e-6)
            XCTAssertEqual(v4[i][6], 1)
        }
        XCTAssertEqual(Array(SleepV2Features.extract(motion: [varianceSI], beats: [[]])[0].prefix(2)), [0, 0])
        XCTAssertEqual(SleepV4PostProcessor.Channel.allCases.map(\.rawValue), [0, 1, 2, 3])
        for (channel, expected) in [HealthSleepStage.awake, .light, .deep, .rem].enumerated() {
            var row = [Float](repeating: 0, count: 4)
            row[channel] = 1
            XCTAssertEqual(try decode([row], [.m2]).stages, [expected])
        }
    }

    func testCascadeRunsOneFullNightPassThroughSensorDropouts() throws {
        let records = (0..<120).map { i in
            epoch(i, bpm: i % 4 != 0, ibi: i % 4 >= 2, variance: i == 119 ? nil : 0)
        }
        let validation = CoreMLSleepStageV2.validate(records: records, markers: [marker(120)])
        let temperatures = Dictionary(uniqueKeysWithValues: stride(from: 1, to: records.count, by: 2).map { i in
            let timestamp = records[i].startMs
            return (timestamp / 60_000, HealthRecord(id: UUID().uuidString.lowercased(), kind: "overnightTemperature",
                startMs: timestamp, endMs: timestamp, values: ["skinTempCelsius": 34, "sampleCount": 1,
                                                               "ambientSampleCount": 0],
                source: "samsung", quality: "measured"))
        })
        var predictions = 0
        let result = CoreMLSleepStageV2.inferPrimary(validation.aligningTemperatures(temperatures), predictV4: { features in
            predictions += 1
            XCTAssertEqual(features.count, 120)
            XCTAssertTrue(features.allSatisfy { $0.count == 42 && $0[38] == 0 })
            XCTAssertEqual(features.filter { $0[9] == 1 }.count, 60)
            XCTAssertEqual(features.filter { $0[34] == 1 }.count, 60)
            XCTAssertEqual(features[1][9], 0)
            XCTAssertEqual(features[1][34], 1)
            XCTAssertFalse(SleepStageComparison.eligible(features[2], for: .m3))
            XCTAssertTrue(SleepStageComparison.eligible(features[2], for: .m2))
            XCTAssertEqual(SleepStageComparison.inputs(features, for: .m2)[3][34], 0)
            var eda = features[3]
            XCTAssertEqual(SleepEpochTier(features: eda), .m3)
            XCTAssertFalse(SleepStageComparison.eligible(eda, for: .m4))
            eda[38] = 1
            XCTAssertEqual(SleepEpochTier(features: eda), .m4)
            XCTAssertTrue(SleepStageComparison.eligible(eda, for: .m4))
            return features.map { _ in self.core }
        })
        let evidence = try XCTUnwrap(result.v4Sessions.first)
        XCTAssertEqual(predictions, 1)
        XCTAssertEqual(evidence.timestamps, records.map { Double($0.startMs) / 1000 })
        XCTAssertEqual(Array(evidence.epochTier.prefix(8)), [.m0, .m1, .m2, .m3, .m0, .m1, .m2, .m3])
        XCTAssertNil(evidence.epochTier[119])
        XCTAssertEqual(result.stages.count, 120)
        XCTAssertTrue(result.stages.dropLast().allSatisfy { $0.stage == .light && $0.isV2 })
        XCTAssertEqual(result.stages.last?.stage, .unknown)
        XCTAssertTrue(HealthSleepExportPlan.samples(result.stages, includeSleepStages: true).isEmpty)
    }

    func testOnsetUsesFirstContinuousTenEpochRunAndFallsBackForShortNights() throws {
        let rows = [core, wake] + Array(repeating: core, count: 19)
        var tiers = rows.map { _ in Optional(SleepEpochTier.m2) }
        tiers[10] = nil
        XCTAssertEqual(try decode(rows, tiers).sleepOnsetTimestamp, 330)
        let gapTimes: [TimeInterval] = (0..<10).map { Double($0 * 30 + ($0 >= 5 ? 30 : 0)) }
        let interrupted = Array(repeating: core, count: 10) + [wake] + Array(repeating: core, count: 10)
        let interruptedTimes = gapTimes + (11..<22).map { Double($0 * 30) }
        XCTAssertEqual(try decode(interrupted, interrupted.map { _ in .m2 }, times: interruptedTimes)
            .sleepOnsetTimestamp, 360)
        XCTAssertEqual(try decode([wake, core, rem], [.m1, .m1, .m1]).sleepOnsetTimestamp, 30)
        XCTAssertNil(try decode([core, wake], [nil, .m2]).sleepOnsetTimestamp)
    }

    func testTierCalibrationAtOnsetAndLateInTheNight() {
        let zero = [0.0, 0, 0, 0]
        let calibrate = SleepV4PostProcessor.calibrated
        for tier in [SleepEpochTier.m2, .m3, .m4] {
            XCTAssertEqual(calibrate(zero, tier, 0), [0, 0, -0.25, 0])
            XCTAssertEqual(calibrate(zero, tier, 4), [0, 0, -0.25, 0])
            XCTAssertEqual(calibrate(zero, tier, 6)[2], -0.65, accuracy: 1e-9)
        }
        XCTAssertEqual(calibrate(zero, .m1, 4), zero)
        XCTAssertEqual(calibrate(zero, .m1, 6), [0, 0, -0.30, 0])
        XCTAssertEqual(calibrate(zero, .m0, 1), [-0.20, 0, 0, 0])
        XCTAssertEqual(calibrate(zero, .m0, 2), [-0.20, 0, 0, 0.275])
        XCTAssertEqual(calibrate(zero, .m0, 4.5), [-0.20, 0, 0, 0.55])
        XCTAssertEqual(calibrate(zero, .m0, 6.5), [-0.20, 0, -0.30, 0.55])
        let marginalDeep: [Float] = [0, 0.35, 0.65, 0]
        XCTAssertEqual(try? decode([core, marginalDeep], [.m2, .m2], times: [0.0, 5.0 * 3600.0]).stages,
                       [.light, .deep])
        XCTAssertEqual(try? decode([core, marginalDeep], [.m2, .m2], times: [0.0, 6.0 * 3600.0]).stages,
                       [.light, .light])
    }

    func testGapOverNinetyAndUnknownSplitViterbi() throws {
        let deep: [Float] = [0.01, 0.37, 0.61, 0.01]
        XCTAssertEqual(try decode([wake, deep], [.m1, .m1], times: [0, 90]).stages, [.awake, .light])
        XCTAssertEqual(try decode([wake, deep], [.m1, .m1], times: [0, 91]).stages, [.awake, .deep])
        XCTAssertEqual(try decode([wake, rem, deep], [.m1, nil, .m1]).stages, [.awake, .unknown, .deep])
    }

    func testTransitionPresetsSuppressWakeFlickerAndDeepJumps() throws {
        let flicker: [Float] = [0.6, 0.05, 0, 0.35]
        let deep: [Float] = [0.01, 0.30, 0.60, 0.09]
        let remOrDeep: [Float] = [0.01, 0.01, 0.60, 0.38]
        for tier in [SleepEpochTier.m1, .m0] {
            XCTAssertEqual(try decode([rem, flicker, rem], [tier, tier, tier]).stages, [.rem, .rem, .rem])
            XCTAssertEqual(try decode([wake, deep], [tier, tier]).stages, [.awake, .light])
            XCTAssertEqual(try decode([rem, remOrDeep], [tier, tier]).stages, [.rem, .rem])
        }
        let remOrCore: [Float] = [0.01, 0.18, 0.01, 0.80]
        XCTAssertEqual(try decode([core, remOrCore], [.m0, .m1]).stages, [.light, .light])
        XCTAssertEqual(try decode([core, remOrCore], [.m0, .m0]).stages, [.light, .rem])
    }

    func testInvalidProbabilityValuesAreSafelyFloored() throws {
        let result = try decode([[.nan, -.infinity, -1, 0.8], [.infinity, 0.9, -1, .nan]], [.m2, .m2])
        XCTAssertEqual(result.stages, [.rem, .light])
        XCTAssertEqual(result.sleepOnsetTimestamp, 0)
        XCTAssertNil(SleepV4PostProcessor.process(stageProbs: [[1, 0]], epochTiers: [.m0], timestamps: [0]))
    }

    func testSummaryMotionOnlyThresholdExcludesPreCaptureAndUnknownEpochs() throws {
        for count in [69, 70, 71] {
            let mark = marker(120, pre: 10)
            let records = (0..<120).map { i in
                epoch(i, bpm: i >= 10 + count, variance: i < 110 ? 0 : nil)
            }
            let summary = HealthAnalytics.dashboard(records: records + [mark],
                now: Date(timeIntervalSince1970: Double(mark.endMs) / 1000 + 60),
                v2Inference: .init(run: { validation in
                    let result = CoreMLSleepStageV2.inferPrimary(validation, predictV4: { features in
                        features.map { _ in self.core }
                    })
                    XCTAssertEqual(result.motionOnlyRatio, Double(count) / 100, accuracy: 1e-9)
                    return result
                }))
            let night = try XCTUnwrap(summary.latestNight)
            XCTAssertEqual(night.motionOnlyEstimate, count > 70)
            XCTAssertEqual(night.stageModelVersion, CoreMLSleepStageV2.v4Label)
        }
    }

    func testTimingFallsBackToM1AtFiftyEightPercentIBICoverage() throws {
        let mark = marker(200)
        for missingBPM in [0, 20, 21] {
            let records = (0..<200).map { i in
                epoch(i, bpm: !(35..<(35 + missingBPM)).contains(i), ibi: i < 116)
            }
            let validation = CoreMLSleepStageV2.validate(records: records, markers: [mark])
            XCTAssertEqual(validation.sessions.count, 1)
            let inferred = CoreMLSleepStageV2.inferPrimary(validation) { input in
                input.indices.map { i in i < 10 || i >= 190 ? self.wake : self.core }
            }
            let report = try XCTUnwrap(SleepNightReport(sessions: validation.sessions,
                runs: HealthAnalytics.chartRuns(inferred.stages), v4Evidence: inferred.v4Sessions))
            if missingBPM <= 20 {
                XCTAssertNil(report.estimatedTiming)
                XCTAssertEqual(report.timingInputMask, 3)
                XCTAssertEqual(report.v4?.onset, Date(timeIntervalSince1970: 2100))
                XCTAssertEqual(report.v4?.finalWake, Date(timeIntervalSince1970: 7500))
            } else {
                XCTAssertNil(report.timingInputMask)
                XCTAssertNil(report.v4)
                XCTAssertEqual(report.estimatedTiming?.onset, Date(timeIntervalSince1970: 2100))
                XCTAssertEqual(report.estimatedTiming?.finalWake, Date(timeIntervalSince1970: 7500))
                XCTAssertNil(report.estimatedTiming?.latency)
                XCTAssertNil(report.estimatedTiming?.score)
            }
        }
    }

    func testEstimatedTimingRequiresTenConsecutiveSleepingEpochs() throws {
        let records = (0..<60).map { epoch($0, bpm: false) }
        let sessions = CoreMLSleepStageV2.validatedSessions(records: records, markers: [marker(60)])
        let stages: [HealthSleepStage] = records.indices.map { i in
            i == 0 || i == 10 || i >= 26 ? .awake : .light
        }
        let report = try estimatedReport(sessions: sessions, records: records, stages: stages)
        XCTAssertNil(report.v4)
        XCTAssertNil(report.timingInputMask)
        XCTAssertEqual(report.estimatedTiming?.onset, Date(timeIntervalSince1970: 2130))
        XCTAssertEqual(report.estimatedTiming?.finalWake, Date(timeIntervalSince1970: 2580))
    }

    func testEstimatedTimingTreatsMissingMotionTierAndRunsAsUnknown() throws {
        let records = (0..<64).map { epoch($0, bpm: false, variance: $0 == 10 ? nil : 0) }
        let sessions = CoreMLSleepStageV2.validatedSessions(records: records, markers: [marker(64)])
        let stages: [HealthSleepStage] = records.indices.map { $0 == 0 || $0 >= 45 ? .awake : .light }
        var tiers = records.map { _ in Optional(SleepEpochTier.m0) }
        tiers[20] = nil
        tiers[63] = nil
        let report = try estimatedReport(sessions: sessions, records: records, stages: stages,
                                         tiers: tiers, omitted: [30])
        XCTAssertNil(report.v4)
        XCTAssertNil(report.timingInputMask)
        XCTAssertNil(report.estimatedTiming?.onset)
        XCTAssertEqual(report.estimatedTiming?.asleepBy, Date(timeIntervalSince1970: 2730))
        XCTAssertNil(report.estimatedTiming?.finalWake)
    }

    func testRecoveredEstimatedTimingRequiresMatchingEvidence() throws {
        let records = (0..<60).map { epoch($0, bpm: false) }
        let validation = CoreMLSleepStageV2.validate(records: records, markers: [],
            nowMs: marker(60).endMs + CoreMLSleepStageV2.settledGapMs)
        let inferred = CoreMLSleepStageV2.inferPrimary(validation) { input in
            input.indices.map { $0 < 10 ? self.wake : self.core }
        }
        let evidence = try XCTUnwrap(inferred.v4Sessions.first)
        let runs = HealthAnalytics.chartRuns(inferred.stages)
        func report(_ rows: [CoreMLSleepStageV2.V4SessionEvidence]) throws -> SleepNightReport {
            try XCTUnwrap(SleepNightReport(sessions: validation.sessions, runs: runs, v4Evidence: rows))
        }
        let recovered = try report([evidence])
        XCTAssertEqual(recovered.completion, .recovered)
        XCTAssertNil(recovered.v4)
        XCTAssertNil(recovered.timingInputMask)
        XCTAssertEqual(recovered.estimatedTiming?.onset, Date(timeIntervalSince1970: 2100))
        XCTAssertNil(recovered.estimatedTiming?.finalWake)
        XCTAssertNil(recovered.estimatedTiming?.latency)
        XCTAssertNil(recovered.estimatedTiming?.score)
        XCTAssertNil(try report([]).estimatedTiming)
        XCTAssertNil(try report([evidence, evidence]).estimatedTiming)
        XCTAssertNil(try report([.init(epochTier: evidence.epochTier,
            timestamps: evidence.timestamps.map { $0 + 30 }, preEpochs: evidence.preEpochs)]).estimatedTiming)
        XCTAssertNil(try report([.init(epochTier: Array(evidence.epochTier.dropLast()),
            timestamps: evidence.timestamps, preEpochs: evidence.preEpochs)]).estimatedTiming)
        XCTAssertNil(try report([.init(epochTier: evidence.epochTier,
            timestamps: evidence.timestamps, preEpochs: 1)]).estimatedTiming)
    }

    private func estimatedReport(sessions: [CoreMLSleepStageV2.Session], records: [HealthRecord],
                                 stages: [HealthSleepStage], tiers: [SleepEpochTier?]? = nil,
                                 omitted: Set<Int> = []) throws -> SleepNightReport {
        let timestamps = records.map { Double($0.startMs) / 1000 }
        let runs: [HealthSleepStageWindow] = records.indices.filter { !omitted.contains($0) }.map { i in
            .init(recordID: records[i].id, start: Date(timeIntervalSince1970: timestamps[i]),
                  end: Date(timeIntervalSince1970: Double(records[i].endMs) / 1000),
                  stage: stages[i], isV2: true, stageModelVersion: CoreMLSleepStageV2.v4Label)
        }
        return try XCTUnwrap(SleepNightReport(sessions: sessions, runs: runs,
            v4Evidence: [.init(epochTier: tiers ?? records.map { _ in .m0 }, timestamps: timestamps, preEpochs: 0)]))
    }

    private func decode(_ rows: [[Float]], _ tiers: [SleepEpochTier?],
                        times: [TimeInterval]? = nil) throws -> SleepV4PostProcessor.Result {
        try XCTUnwrap(SleepV4PostProcessor.process(stageProbs: rows, epochTiers: tiers,
            timestamps: times ?? rows.indices.map { Double($0 * 30) }))
    }

    private func epoch(_ index: Int, bpm: Bool, ibi: Bool = false, variance: Double? = 0) -> HealthRecord {
        let at = startMs + Int64(index) * 30_000
        var values: [String: Double] = ["sessionMs": Double(startMs), "accSamples": variance == nil ? 0 : 750]
        values["motionVariance"] = variance
        if bpm { values["hrMedianBpm"] = 75 }
        var payload = Data()
        if ibi {
            for time in stride(from: 800, through: 4800, by: 800) {
                payload.append(contentsOf: [UInt8(truncatingIfNeeded: time), UInt8(time >> 8), 32, 3])
            }
        }
        return .init(id: UUID().uuidString.lowercased(), kind: "sleepEpoch", startMs: at, endMs: at + 30_000,
                     values: values, source: "wear", quality: "measured",
                     payloadBase64: ibi ? payload.base64EncodedString() : nil)
    }

    private func marker(_ count: Int, pre: Int = 0) -> HealthRecord {
        .init(id: UUID().uuidString.lowercased(), kind: "sleepSession", startMs: startMs,
              endMs: startMs + Int64(count) * 30_000,
              values: ["epochs": Double(count), "preEpochs": Double(pre), "bedMs": Double(startMs)],
              source: "wear", quality: "measured")
    }
}
