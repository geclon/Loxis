import Foundation
import XCTest
@testable import WearProxy
#if canImport(PDFKit)
import PDFKit
#endif

final class HealthEngineTests: XCTestCase {
    private let now = Date(timeIntervalSince1970: 1_735_718_400) // Fixed reference; synthetic data only.
    private var utc: Calendar {
        var c = Calendar(identifier: .gregorian); c.timeZone = TimeZone(secondsFromGMT: 0)!; return c
    }

    private func record(_ kind: String, _ values: [String: Double], id: String = UUID().uuidString.lowercased(),
                        start: Int64 = 100_000, end: Int64 = 160_000,
                        source: String = "wear", quality: String = "measured", payload: String? = nil) -> HealthRecord {
        HealthRecord(id: id, kind: kind, startMs: start, endMs: end, values: values,
                     source: source, quality: quality, payloadBase64: payload)
    }

    func testExportIsAllowlistedAndUsesStablePerMetricIDs() {
        let id = UUID().uuidString.lowercased()
        let bia = record("bia", ["bodyFatPercent": 24, "leanMassKg": 61], id: id)
        let pair = HealthExportPlan.samples(bia)
        XCTAssertEqual(pair.map(\.metric), [.bodyFatFraction, .leanMassKg])
        XCTAssertEqual(pair[0].value, 0.24, accuracy: 1e-9)
        XCTAssertEqual(Set(pair.map(\.syncID)).count, 2)
        XCTAssertEqual(pair, HealthExportPlan.samples(bia))
        for (kind, key) in [("overnightWindow", "sdnnMs"), ("skinTemp", "celsius"),
                            ("sleepState", "asleep"), ("respiratoryRate", "respiratoryEstimatePerMin"),
                            ("calories", "kcal"), ("hrv", "rmssdMs")] {
            XCTAssertTrue(HealthExportPlan.samples(record(kind, [key: 1])).isEmpty)
        }
        XCTAssertTrue(HealthExportPlan.samples(record("hrv", ["sdnnMs": 30], quality: "estimated")).isEmpty)
        XCTAssertTrue(HealthExportPlan.samples(record("hrv", ["sdnnMs": 30], source: "manual")).isEmpty)
        XCTAssertTrue(HealthExportPlan.samples(record("hrv", ["sdnnMs": .nan])).isEmpty)
        XCTAssertTrue(HealthExportPlan.samples(record("heartRate", ["bpm": 70], id: "fake")).isEmpty)
        XCTAssertTrue(HealthExportPlan.samples(record("heartRate", ["bpm": 70]), now: .distantPast).isEmpty)
    }

    func testPerMetricPermissionGateAndRetryDedup() {
        let bia = record("bia", ["bodyFatPercent": 24, "leanMassKg": 61])
        var selection = HealthExportSelection()
        XCTAssertEqual(selection.select(bia, allowing: { $0 == .bodyFatFraction }).map(\.metric), [.bodyFatFraction])
        XCTAssertTrue(selection.select(bia, allowing: { _ in false }).isEmpty)
        XCTAssertEqual(selection.select(bia, allowing: { _ in true }).map(\.metric), [.leanMassKg])
        XCTAssertTrue(selection.select(bia, allowing: { _ in true }).isEmpty)
        XCTAssertEqual(selection.skipped, 6)
    }

    func testExportIntervalUnitsAndMindfulDuration() throws {
        let plan: [(String, String, Double, HealthExportMetric, Double)] = [
            ("steps", "steps", 23, .steps, 23), ("floors", "floors", 2, .floors, 2),
            ("spo2", "percent", 98, .oxygenFraction, 0.98), ("hrv", "sdnnMs", 44, .sdnnMs, 44),
            ("heartRate", "bpm", 70, .heartRateBPM, 70)]
        for (kind, key, raw, metric, value) in plan {
            let sample = try XCTUnwrap(HealthExportPlan.samples(record(kind, [key: raw])).first)
            XCTAssertEqual(sample.metric, metric); XCTAssertEqual(sample.value, value, accuracy: 1e-9)
        }
        XCTAssertTrue(HealthExportPlan.samples(record("distance", ["meters": 140])).isEmpty)
        XCTAssertEqual(HealthExportPlan.samples(record("distance", ["meters": 140, "walkingRunning": 1])).first?.metric,
                       .walkingRunningMeters)
        XCTAssertTrue(HealthExportPlan.samples(record("calories", ["kcal": 120, "includesBmr": 1])).isEmpty)
        XCTAssertEqual(HealthExportPlan.samples(record("calories", ["kcal": 120, "includesBmr": 0])).first?.metric,
                       .activeEnergyKcal)
        XCTAssertEqual(HealthExportPlan.samples(record("calories", ["kcal": 80, "active": 1])).first?.metric,
                       .activeEnergyKcal)
        XCTAssertTrue(HealthExportPlan.samples(record("steps", ["steps": 23], end: 100_000)).isEmpty)
        XCTAssertEqual(HealthExportPlan.samples(record("breathing", ["durationSec": 60], source: "manual")).first?.metric,
                       .mindfulSession)
        XCTAssertTrue(HealthExportPlan.samples(record("breathing", ["durationSec": 300], source: "manual")).isEmpty)
    }

    private func night(_ daysBack: Int, hr: Double = 65, sdnn: Double = 45, temp: Double = 33) -> [HealthRecord] {
        let day = utc.date(byAdding: .day, value: -daysBack, to: utc.startOfDay(for: now))!
        return (0..<8).map { i in
            let start = Int64(day.timeIntervalSince1970 * 1000) + Int64(i * 30 * 60 * 1000)
            return record("overnightWindow", ["hrMedianBpm": hr, "sdnnMs": sdnn, "spo2Percent": 97,
                                              "skinTempCelsius": temp, "motionVariance": i.isMultiple(of: 2) ? 0.01 : 0.20],
                          start: start, end: start + 180_000)
        }
    }

    func testNightWindowsPreserveDutyCycleGapsAndProvisionalReadiness() throws {
        let entries = night(0)
        let summary = HealthAnalytics.dashboard(records: entries + entries, now: now, calendar: utc)
        let night = try XCTUnwrap(summary.latestNight)
        XCTAssertEqual(night.coverageMinutes, 24, accuracy: 1e-6)
        XCTAssertEqual(night.windows.count, 8)
        XCTAssertEqual(night.windows[0].activity, .still)
        XCTAssertEqual(night.windows[1].activity, .moving)
        XCTAssertEqual(night.meanSpO2, 97)
        XCTAssertEqual(summary.readiness, 50)
        XCTAssertTrue(summary.readinessIsProvisional)
        XCTAssertEqual(night.stageWindows.count, 8)
        XCTAssertNil(night.wristDeltaCelsius)
    }

    func testReadinessRequiresRecentDistinctNightsAndComparableCoverage() throws {
        let baseline = (1...7).flatMap { night($0) }
        let list = night(0) + baseline
        let neutral = HealthAnalytics.dashboard(records: list, now: now, calendar: utc)
        XCTAssertEqual(neutral.readiness, 50); XCTAssertEqual(neutral.baselineNights, 7)
        let changed = HealthAnalytics.dashboard(records: night(0, hr: 75, sdnn: 33, temp: 34) + baseline,
                                                now: now, calendar: utc)
        XCTAssertLessThan(try XCTUnwrap(changed.readiness), 50)
        XCTAssertEqual(try XCTUnwrap(changed.latestNight?.wristDeltaCelsius), 1, accuracy: 1e-6)
        XCTAssertNil(HealthAnalytics.dashboard(records: Array(night(0).prefix(2)) + baseline,
                                               now: now, calendar: utc).readiness)
        XCTAssertNil(HealthAnalytics.dashboard(records: baseline, now: now, calendar: utc).readiness)
        XCTAssertTrue(HealthAnalytics.dashboard(records: night(0) + (15...21).flatMap { night($0) },
                                               now: now, calendar: utc).readinessIsProvisional)
    }

    func testMissingMotionAndRejectedFieldsStayUnknown() throws {
        let dateMs = Int64(now.timeIntervalSince1970 * 1000)
        let w = record("overnightWindow", ["hrMedianBpm": 9999, "spo2Percent": 140],
                       start: dateMs - 120_000, end: dateMs)
        let data = HealthAnalytics.dashboard(records: [w], now: now, calendar: utc)
        XCTAssertEqual(data.latestNight?.windows.first?.activity, .unknown)
        XCTAssertEqual(data.latestNight?.stageWindows.first?.stage, .unknown)
        XCTAssertNil(data.latestNight?.meanSpO2); XCTAssertNil(data.latestNight?.medianHR)
        XCTAssertNil(data.readiness)
    }

    func testNoonGroupingAcrossDSTAndOverlapRejection() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        let first = try XCTUnwrap(calendar.date(from: DateComponents(year: 2025, month: 3, day: 8, hour: 23, minute: 55)))
        let second = try XCTUnwrap(calendar.date(from: DateComponents(year: 2025, month: 3, day: 9, hour: 3, minute: 5)))
        let now = try XCTUnwrap(calendar.date(from: DateComponents(year: 2025, month: 3, day: 9, hour: 12)))
        func window(_ date: Date) -> HealthRecord {
            let start = Int64(date.timeIntervalSince1970 * 1000)
            return record("overnightWindow", ["hrMedianBpm": 65, "sdnnMs": 45, "motionVariance": 0.01], start: start, end: start+180_000)
        }
        let a = window(first), b = window(second), overlap = window(first.addingTimeInterval(60))
        let summary = HealthAnalytics.dashboard(records: [a,b,a,overlap], now: now, calendar: calendar)
        XCTAssertEqual(summary.nights.count,1)
        let night = try XCTUnwrap(summary.latestNight)
        XCTAssertEqual(night.coverageMinutes,6,accuracy:0.00001)
        XCTAssertEqual(night.stageWindows.map(\.recordID),[a.id,b.id])
        XCTAssertNil(summary.readiness)
    }

    func testInjectedStagesAndNightMetrics() throws {
        struct Fixed: HealthSleepStageClassifying {
            func classify(_ windows: [HealthSleepFeatures]) -> [HealthSleepStage] {
                let stages: [HealthSleepStage] = [.awake, .light, .deep, .rem, .unknown]
                return windows.indices.map { stages[$0 % 5] }
            }
        }
        let records = night(0).enumerated().map { index, entry in
            record(entry.kind, entry.values.merging(["spo2MinPercent": Double(93-index), "hrMinBpm": Double(60-index), "rmssdMs": Double(20+index), "respiratoryEstimatePerMin": 15]) { _, new in new }, id: entry.id, start: entry.startMs, end: entry.endMs)
        }
        let summary = HealthAnalytics.dashboard(records: records, now: now, calendar: utc, stageClassifier: Fixed())
        let night = try XCTUnwrap(summary.latestNight)
        XCTAssertEqual(night.minSpO2, 86)
        XCTAssertEqual(night.minHR, 53)
        XCTAssertEqual(night.medianRMSSDMs, 23.5)
        XCTAssertEqual(night.meanRespiratoryRate, 15)
        XCTAssertEqual(night.stageWindows.count, 8)
        XCTAssertEqual(night.stageWindows[4].stage, .unknown)
        XCTAssertEqual(try XCTUnwrap(night.sleepEfficiencyPercent), 500.0/7.0, accuracy: 0.0001)
    }

    func testSixPriorNightsRemainProvisional() {
        let summary = HealthAnalytics.dashboard(records: night(0) + (1...6).flatMap { night($0) }, now: now, calendar: utc)
        XCTAssertEqual(summary.readiness, 50)
        XCTAssertTrue(summary.readinessIsProvisional)
        XCTAssertEqual(summary.baselineNights, 6)
    }

    func testSleepExportOptInAndStableIdentifiers() {
        let stages: [HealthSleepStage] = [.awake, .light, .deep, .rem, .unknown]
        let windows = stages.enumerated().map { index, stage in
            HealthSleepStageWindow(recordID: UUID().uuidString.lowercased(), start: now.addingTimeInterval(Double(index*60-600)), end: now.addingTimeInterval(Double(index*60-540)), stage: stage)
        }
        XCTAssertTrue(HealthSleepExportPlan.samples(windows).isEmpty)
        let export = HealthSleepExportPlan.samples(windows, includeSleepStages: true, now: now)
        XCTAssertEqual(export.count, 4)
        XCTAssertEqual(export.map(\.window.stage), [.awake,.light,.deep,.rem])
        XCTAssertEqual(export.map(\.syncID), HealthSleepExportPlan.samples(windows, includeSleepStages: true, now: now).map(\.syncID))
    }

    func testSleepExportRejectsOverlapFutureAndDuplicateUUIDs() {
        let id = UUID().uuidString.lowercased()
        let a = HealthSleepStageWindow(recordID: id, start: now.addingTimeInterval(-120), end: now.addingTimeInterval(-60), stage: .light)
        let overlapping = HealthSleepStageWindow(recordID: UUID().uuidString.lowercased(), start: now.addingTimeInterval(-90), end: now.addingTimeInterval(-30), stage: .deep)
        let duplicate = HealthSleepStageWindow(recordID: id, start: now.addingTimeInterval(-60), end: now, stage: .rem)
        let future = HealthSleepStageWindow(recordID: UUID().uuidString.lowercased(), start: now, end: now.addingTimeInterval(60), stage: .awake)
        let result = HealthSleepExportPlan.samples([a, overlapping, duplicate, future], includeSleepStages: true, now: now)
        XCTAssertEqual(result.count, 1)
        XCTAssertEqual(result.first?.window.recordID, id)
    }

    private func v2Fixture(count: Int) -> (rows: [HealthRecord], marker: HealthRecord) {
        let nowMs = Int64(now.timeIntervalSince1970 * 1000)
        let start = (nowMs / 30_000 - Int64(count + 1)) * 30_000
        var bytes = Data(), time = 0
        for i in 0..<32 {
            let ibi = i.isMultiple(of: 2) ? 780 : 820
            time += ibi
            bytes.append(contentsOf: [UInt8(truncatingIfNeeded: time), UInt8(time >> 8),
                                      UInt8(truncatingIfNeeded: ibi), UInt8(ibi >> 8)])
        }
        let payload = bytes.base64EncodedString()
        let rows = (0..<count).map { i in
            let slot = start + Int64(i) * 30_000
            return record("sleepEpoch", ["sessionMs": Double(start), "accSamples": 750, "motionVariance": 0.01,
                                         "hrMedianBpm": 75, "hrMinBpm": 60_000.0/820, "sdnnMs": 20.32],
                          start: slot, end: slot + 30_000, payload: payload)
        }
        return (rows, record("sleepSession", ["epochs": Double(count)], start: start, end: start + Int64(count) * 30_000))
    }

    func testIncompleteV2NightPreservesLegacyMeasurementsButNeverProducesLegacyStagesOrReadiness() throws {
        let data = v2Fixture(count: 362)
        let oldStart = data.marker.startMs - 300_000
        let outside = record("overnightWindow", ["spo2Percent": 97, "motionVariance": 0.02],
                             start: oldStart, end: oldStart + 180_000)
        let overlap = record("overnightWindow", ["spo2Percent": 81], start: data.marker.startMs, end: data.marker.startMs + 300_000)
        // One middle epoch is missing even though both measured coverage and apparent span exceed the readiness thresholds.
        var partial = data.rows; partial.remove(at: 20)
        let summary = HealthAnalytics.dashboard(records: partial + [overlap, outside, data.marker], now: now, calendar: utc)
        let night = try XCTUnwrap(summary.latestNight)
        XCTAssertTrue(night.hasV2Capture)
        XCTAssertTrue(night.stageWindows.isEmpty)
        XCTAssertEqual(night.coverageMinutes, 183.5, accuracy: 0.00001)
        XCTAssertEqual(night.meanSpO2, 97)
        XCTAssertNil(summary.readiness)
        XCTAssertNil(night.sleepEfficiencyPercent)
    }

    func testCompleteV2ReadinessUsesObservedPairsNotModelPredictions() throws {
        let fixture = v2Fixture(count: 362)
        let output = HealthAnalytics.dashboard(records: fixture.rows + [fixture.marker], now: now, calendar: utc,
                                              v2Stages: { _, _ in [] })  // Bundled model unavailable.
        let night = try XCTUnwrap(output.latestNight)
        XCTAssertEqual(night.coverageMinutes, 181)
        XCTAssertTrue(night.stageWindows.isEmpty)
        XCTAssertNil(night.sleepEfficiencyPercent)
        XCTAssertEqual(output.readiness, 50)
        XCTAssertTrue(output.readinessIsProvisional)
    }

    func testV2StageChartMergesOnlyTouchingEqualStagesAndKeepsRawWindowsOutOfExport() throws {
        let fixture = v2Fixture(count: 61)
        let output = HealthAnalytics.dashboard(records: fixture.rows + [fixture.marker], now: now, calendar: utc) { rows, markers in
            XCTAssertEqual(markers.map(\.id), [fixture.marker.id])
            return rows.enumerated().map { index, record in
                .init(recordID: record.id, start: Date(timeIntervalSince1970: Double(record.startMs) / 1000),
                      end: Date(timeIntervalSince1970: Double(record.endMs) / 1000),
                      stage: index == 19 ? .unknown : (index < 40 ? .light : .awake), isV2: true)
            }
        }
        let night = try XCTUnwrap(output.latestNight)
        XCTAssertEqual(night.stageWindows.count, 61)
        XCTAssertEqual(night.chartRuns.map(\.stage), [.light, .unknown, .light, .awake])
        XCTAssertEqual(try XCTUnwrap(night.sleepEfficiencyPercent), 100.0 * 39 / 60, accuracy: 0.00001)
        XCTAssertTrue(HealthSleepExportPlan.samples(night.stageWindows, includeSleepStages: true, now: now).isEmpty)
        XCTAssertTrue(HealthExportPlan.samples(fixture.rows[0], now: now).isEmpty)
        XCTAssertTrue(HealthExportPlan.samples(fixture.marker, now: now).isEmpty)
    }

    func testSettledMarkerless5h13mNightComputesStagesSleepScoreAndReadiness() throws {
        // 626 epochs = 5h 13m, matching Watch7 overnight shutdown before sleepSession emission.
        let count = 626
        let nowMs = Int64(now.timeIntervalSince1970 * 1000)
        let start = (nowMs / 30_000 - Int64(count + 25)) * 30_000 // ended 12.5 min ago (>= 10 min settled)
        var bytes = Data(), time = 0
        for i in 0..<32 {
            let ibi = i.isMultiple(of: 2) ? 780 : 820
            time += ibi
            bytes.append(contentsOf: [UInt8(truncatingIfNeeded: time), UInt8(time >> 8),
                                      UInt8(truncatingIfNeeded: ibi), UInt8(ibi >> 8)])
        }
        let payload = bytes.base64EncodedString()
        let rows = (0..<count).map { i -> HealthRecord in
            let slot = start + Int64(i) * 30_000
            return record("sleepEpoch", ["sessionMs": Double(start), "accSamples": 750, "motionVariance": 0.01,
                                         "hrMedianBpm": 62, "hrMinBpm": 58, "sdnnMs": 42],
                          start: slot, end: slot + 30_000, payload: payload)
        }
        let summary = HealthAnalytics.dashboard(records: rows, now: now, calendar: utc) { epochs, markers in
            XCTAssertEqual(markers.count, 1)
            XCTAssertEqual(markers[0].startMs, start)
            XCTAssertEqual(markers[0].values["epochs"], Double(count))
            return epochs.enumerated().map { index, epoch in
                let stage: HealthSleepStage = index < 20 ? .awake : (index % 5 == 0 ? .deep : (index % 5 == 1 ? .rem : .light))
                return .init(recordID: epoch.id, start: Date(timeIntervalSince1970: Double(epoch.startMs) / 1000),
                             end: Date(timeIntervalSince1970: Double(epoch.endMs) / 1000), stage: stage, isV2: true)
            }
        }
        let night = try XCTUnwrap(summary.latestNight)
        XCTAssertTrue(night.hasV2Capture)
        XCTAssertEqual(night.stageWindows.count, count)
        XCTAssertNotNil(night.sleepScore)
        XCTAssertEqual(summary.readiness, 50)
        XCTAssertTrue(summary.readinessIsProvisional)

        // Removing a single epoch keeps the markerless night incomplete (no stages, no score, no readiness).
        var gapped = rows
        gapped.remove(at: 300)
        let incomplete = HealthAnalytics.dashboard(records: gapped, now: now, calendar: utc) { _, _ in
            XCTFail("Gapped markerless night must not predict")
            return []
        }
        XCTAssertTrue(try XCTUnwrap(incomplete.latestNight).stageWindows.isEmpty)
        XCTAssertNil(incomplete.latestNight?.sleepScore)
        XCTAssertNil(incomplete.readiness)

        // When allowMarkerlessRecovery is false (active or failed pull), even a contiguous markerless night stays blocked.
        let blocked = HealthAnalytics.dashboard(records: rows, now: now, calendar: utc, allowMarkerlessRecovery: false) { _, _ in
            XCTFail("Unfinished/failed pull must not classify markerless night")
            return []
        }
        XCTAssertTrue(try XCTUnwrap(blocked.latestNight).stageWindows.isEmpty)
        XCTAssertNil(blocked.latestNight?.sleepScore)
        XCTAssertNil(blocked.readiness)
    }

    func testMarkerOnlyNeverStagesLegacyData() throws {
        let fixture = v2Fixture(count: 61)
        let blank = try XCTUnwrap(HealthAnalytics.dashboard(records: [fixture.marker], now: now, calendar: utc).latestNight)
        XCTAssertTrue(blank.hasV2Capture)
        XCTAssertEqual(blank.coverageMinutes, 0)
        XCTAssertEqual(blank.end.timeIntervalSince1970, Double(fixture.marker.endMs) / 1000)
        XCTAssertTrue(blank.chartRuns.isEmpty)
        let mixed = try XCTUnwrap(HealthAnalytics.dashboard(records: night(0) + [fixture.marker], now: now, calendar: utc).latestNight)
        XCTAssertTrue(mixed.hasV2Capture)
        XCTAssertEqual(mixed.coverageMinutes, 24, accuracy: 0.00001)
        XCTAssertTrue(mixed.stageWindows.isEmpty)
    }

    func testV2CacheReusesOnlyIdenticalImmutableRecordsAndPayloadPresence() {
        let fixture = v2Fixture(count: 61), row = fixture.rows[0]
        let stage = HealthSleepStageWindow(recordID: row.id, start: now.addingTimeInterval(-30), end: now, stage: .light, isV2: true)
        var first = HealthV2NightCache(), second = HealthV2NightCache(), third = HealthV2NightCache(), calls = 0
        let predictor: ([HealthRecord], [HealthRecord]) -> [HealthSleepStageWindow] = { _, _ in calls += 1; return [stage] }
        _ = first.stages(records: fixture.rows, markers: [fixture.marker], reusing: .init(), predict: predictor)
        _ = second.stages(records: fixture.rows.reversed(), markers: [fixture.marker], reusing: first, predict: predictor)
        XCTAssertEqual(calls, 1)
        let header = record(row.kind, row.values, id: row.id, start: row.startMs, end: row.endMs)
        _ = third.stages(records: [header] + fixture.rows.dropFirst(), markers: [fixture.marker], reusing: second, predict: predictor)
        XCTAssertEqual(calls, 2)
    }

    private func ecg(seconds: Int) -> HealthRecord {
        var bytes = Data()
        for _ in 0..<(250 * seconds / 2) { bytes.append(contentsOf: [0xE8, 0x03, 0x18, 0xFC]) }
        return record("ecg", ["sampleRateHz": 250, "durationSec": Double(seconds)],
                      end: 100_000 + Int64(seconds * 1000), payload: bytes.base64EncodedString())
    }

    func testTraceDecodingChecksEndiannessAndRejectsMismatches() throws {
        let trace = try ECGTrace(record: ecg(seconds: 30))
        XCTAssertEqual(trace.samples.count, 7_500)
        XCTAssertEqual(try ECGTrace(record: ecg(seconds: 25)).samples.count, 6_250)
        XCTAssertEqual(Array(trace.samples.prefix(2)), [1_000, -1_000])
        let values = ["sampleRateHz": 250.0, "durationSec": 30.0]
        for payload in ["AQ==", "AQI=", "not base64"] {
            XCTAssertThrowsError(try ECGTrace(record: record("ecg", values, payload: payload)))
        }
        XCTAssertThrowsError(try ECGTrace(record: record("ecg", values, quality: "unknown", payload: ecg(seconds: 30).payloadBase64)))
    }

    private func sleepSummaryWithStages(_ stages: [HealthSleepStage], minutesPerWindow: Int = 5) -> HealthDashboardSummary {
        let stepMs = Int64(minutesPerWindow * 60_000)
        let startMs = Int64(now.timeIntervalSince1970 * 1000) - Int64(stages.count) * stepMs
        let records = stages.indices.map { i in
            let s = startMs + Int64(i) * stepMs
            return record("overnightWindow", ["hrMedianBpm": 60, "sdnnMs": 45, "motionVariance": 0.01], start: s, end: s + stepMs)
        }
        struct FixedClassifier: HealthSleepStageClassifying {
            let stages: [HealthSleepStage]
            func classify(_ windows: [HealthSleepFeatures]) -> [HealthSleepStage] { stages }
        }
        return HealthAnalytics.dashboard(records: records, now: now, calendar: utc, stageClassifier: FixedClassifier(stages: stages))
    }

    func testDisjointMorningSessionDoesNotStretchOvernightSpan() throws {
        let day = try XCTUnwrap(utc.date(from: DateComponents(year: 2025, month: 1, day: 2)))
        let overnightStart = Int64(day.addingTimeInterval(2 * 3600 + 17 * 60).timeIntervalSince1970 * 1000)
        let overnightEnd = overnightStart + 285 * 60_000
        let morningStart = Int64(day.addingTimeInterval(9 * 3600 + 59 * 60).timeIntervalSince1970 * 1000)
        let checkNow = day.addingTimeInterval(12 * 3600)
        func windows(from start: Int64, count: Int, minutes: Int) -> [HealthRecord] {
            let step = Int64(minutes * 60_000)
            return (0..<count).map { i in
                let s = start + Int64(i) * step
                return record("overnightWindow", ["hrMedianBpm": 58, "sdnnMs": 42, "motionVariance": 0.01], start: s, end: s + step)
            }
        }
        let rows = windows(from: overnightStart, count: 57, minutes: 5) + windows(from: morningStart, count: 7, minutes: 4)
        let night = try XCTUnwrap(HealthAnalytics.dashboard(records: rows, now: checkNow, calendar: utc).latestNight)
        XCTAssertEqual(night.end.timeIntervalSince1970, Double(overnightEnd) / 1000, accuracy: 0.01)
        XCTAssertEqual(night.coverageMinutes, 285, accuracy: 0.01)
    }

    func testWeightedSleepScoreDistinguishesHealthyShortAndSparseNights() throws {
        let healthyStages: [HealthSleepStage] =
            Array(repeating: .awake, count: 2) +
            Array(repeating: .deep, count: 18) +
            Array(repeating: .rem, count: 20) +
            Array(repeating: .light, count: 56) // 8h total: 470m asleep, 10m awake
        let healthy = try XCTUnwrap(sleepSummaryWithStages(healthyStages, minutesPerWindow: 5).latestNight)
        let healthyScore = try XCTUnwrap(healthy.sleepScore)
        XCTAssertTrue((85...100).contains(healthyScore), "Expected healthy score 85..100, got \(healthyScore)")

        let shortStages: [HealthSleepStage] =
            Array(repeating: .awake, count: 2) +
            Array(repeating: .deep, count: 8) +
            Array(repeating: .rem, count: 8) +
            Array(repeating: .light, count: 30) // 3h 50m total
        let shortNight = try XCTUnwrap(sleepSummaryWithStages(shortStages, minutesPerWindow: 5).latestNight)
        let shortScore = try XCTUnwrap(shortNight.sleepScore)
        XCTAssertLessThan(shortScore, healthyScore)

        let sparseStages: [HealthSleepStage] =
            Array(repeating: .deep, count: 2) +
            Array(repeating: .light, count: 4) +
            Array(repeating: .awake, count: 1) +
            Array(repeating: .unknown, count: 55) // 35m classified out of 310m coverage
        let sparse = try XCTUnwrap(sleepSummaryWithStages(sparseStages, minutesPerWindow: 5).latestNight)
        XCTAssertNil(sparse.sleepScore)
    }

    #if canImport(CoreGraphics) && canImport(CoreText) && canImport(PDFKit)
    func testWellnessPDFHasPhysicalScalePaginationAndDisclaimerOnEachPage() throws {
        let data = try ECGWellnessPDF.make(record: ecg(seconds: 36))
        let document = try XCTUnwrap(PDFDocument(data: data))
        XCTAssertEqual(document.pageCount, 2)
        for i in 0..<document.pageCount {
            let page = try XCTUnwrap(document.page(at: i))
            let text = try XCTUnwrap(page.string)
            XCTAssertTrue(text.contains("25 mm/s")); XCTAssertTrue(text.contains("10 mm/mV"))
            XCTAssertTrue(text.contains("does not diagnose AFib"))
            XCTAssertEqual(page.bounds(for: .mediaBox).width / ECGWellnessPDF.pointsPerMM, 210, accuracy: 0.1)
        }
    }
    #endif
}
