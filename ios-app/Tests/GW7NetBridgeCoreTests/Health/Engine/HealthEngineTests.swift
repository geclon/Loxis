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

    func testHealthKitExcludesValidMetadataAndExperimentalNapStages() throws {
        let day = HealthRecord(id: UUID().uuidString.lowercased(), kind: "activityDayV1", startMs: 0, endMs: 86_400_000,
            values: ["version": 1, "provider": 1, "policy": 0, "maxActiveDurationMs": 600_000,
                     "observedMs": 86_400_000, "expectedMs": 86_400_000, "complete": 1],
            source: "wear", quality: "measured", timeZoneIdentifier: "Etc/UTC")
        let nap = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepContextV1", startMs: 0, endMs: 3_600_000,
            values: ["version": 1, "role": 2, "preEpochs": 0, "activeEpochs": 120, "confirmation": 1],
            source: "wear", quality: "measured", timeZoneIdentifier: "Etc/UTC")
        for row in [day, nap] {
            try row.validate()
            XCTAssertTrue(row.isSleepFeature)
            XCTAssertTrue(HealthExportPlan.samples(row).isEmpty)
        }
        let start = Date(timeIntervalSince1970: 0)
        let window = HealthSleepStageWindow(recordID: nap.id, start: start,
            end: start.addingTimeInterval(30), stage: .rem, isV2: true)
        XCTAssertTrue(HealthSleepExportPlan.samples([window], includeSleepStages: true).isEmpty)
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
        XCTAssertEqual(selection.unauthorizedCount, 2)
        XCTAssertEqual(selection.duplicateCount, 4)
        XCTAssertEqual(selection.notExportableCount, 0)
    }

    func testExportReportBreakdownAndPermissionBlockedMessage() {
        var selection = HealthExportSelection()
        let hr = record("heartRate", ["bpm": 72])
        let stress = record("stress", ["rmssdMs": 42], quality: "unknown")
        let temp = record("skinTemp", ["celsius": 33.4])
        XCTAssertTrue(selection.select(hr, allowing: { _ in false }).isEmpty)
        XCTAssertTrue(selection.select(stress, allowing: { _ in true }).isEmpty)
        XCTAssertTrue(selection.select(temp, allowing: { _ in true }).isEmpty)

        let blocked = HealthExportReport(
            submitted: 0,
            skipped: selection.skipped,
            unauthorizedCount: selection.unauthorizedCount,
            notExportableCount: selection.notExportableCount,
            duplicateCount: selection.duplicateCount
        )
        XCTAssertTrue(blocked.permissionBlocked)
        XCTAssertEqual(blocked.unauthorizedCount, 1)
        XCTAssertEqual(blocked.notExportableCount, 2)
        XCTAssertEqual(blocked.statusSummary, LoxisL10n.tr("health.feature.export_summary_pending_local",
                                                          1.formatted(), 2.formatted()))

        let localOnly = HealthExportReport(submitted: 0, skipped: 2, unauthorizedCount: 0, notExportableCount: 2, duplicateCount: 0)
        XCTAssertFalse(localOnly.permissionBlocked)
        XCTAssertEqual(localOnly.statusSummary, LoxisL10n.tr("health.feature.export_summary_local_only", 2.formatted()))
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

    func testSleepStageCoverageBoundariesAndPartialDecemberNight() throws {
        for (observed, sufficient) in [(7999.0, false), (8000.0, true), (10_000.0, true)] {
            let coverage = HealthSleepCoverage(asleepSeconds: observed - 100, awakeSeconds: 100,
                                               expectedSeconds: 10_000)
            XCTAssertEqual(coverage.observedCoverage, observed / 10_000, accuracy: 0.000001)
            XCTAssertEqual(coverage.sufficientCoverage, sufficient)
        }
        let fixture = v2Fixture(count: 200)
        for observedEpochs in [111, 159, 160, 200] {
            let result = HealthAnalytics.dashboard(records: fixture.rows + [fixture.marker], now: now, calendar: utc) { rows, _ in
                rows.enumerated().map { i, row in
                    .init(recordID: row.id, start: Date(timeIntervalSince1970: Double(row.startMs) / 1000),
                          end: Date(timeIntervalSince1970: Double(row.endMs) / 1000),
                          stage: i >= observedEpochs ? .unknown : (i < 8 ? .awake : .light), isV2: true,
                          stageModelVersion: SleepVariant.m2.modelLabel)
                }
            }
            let night = try XCTUnwrap(result.latestNight)
            XCTAssertEqual(night.stageCoverage.expectedSeconds, 6000)
            XCTAssertEqual(night.stageCoverage.observedCoverage, Double(observedEpochs) / 200, accuracy: 0.000001)
            XCTAssertEqual(night.stageCoverage.unobservedSeconds, Double(200 - observedEpochs) * 30)
            if observedEpochs < 160 { XCTAssertNil(night.sleepEfficiencyPercent) }
            else { XCTAssertNotNil(night.sleepEfficiencyPercent) }
            XCTAssertTrue(HealthSleepExportPlan.samples(night.stageWindows, includeSleepStages: true, now: now).isEmpty)
        }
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

    func testSettledMarkerless5h13mNightDisplaysStagesWithoutCompletionScores() throws {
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
        XCTAssertNil(night.sleepScore)
        XCTAssertEqual(night.scoreAssessment.completion, .recovered)
        XCTAssertNil(summary.readiness)
        XCTAssertFalse(summary.readinessIsProvisional)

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

    private func ecg500(seconds: Int = 30, _ value: (Int) -> Int16) -> HealthRecord {
        var bytes = Data()
        for i in 0..<(seconds * 500) {
            let word = UInt16(bitPattern: value(i))
            bytes.append(UInt8(truncatingIfNeeded: word))
            bytes.append(UInt8(truncatingIfNeeded: word >> 8))
        }
        return record("ecg", ["sampleRateHz": 500, "durationSec": Double(seconds), "bpm": 68],
                      end: 100_000 + Int64(seconds * 1000), payload: bytes.base64EncodedString())
    }

    func testFullRateECGPreservesEverySampleAndHalfOpenStripTimes() throws {
        let full = ecg500 { Int16($0 - 7_500) }
        XCTAssertEqual(full.payloadBase64?.utf8.count, 40_000)
        let trace = try ECGTrace(record: full)
        XCTAssertEqual(trace.bpm, 68)
        XCTAssertEqual(try XCTUnwrap(trace.processingDescription), LoxisL10n.tr("health.feature.ecg_pdf_filtered"))
        XCTAssertEqual(trace.samples, (0..<15_000).map { Int16($0 - 7_500) })
        for (t, indices) in [(0, 0..<5_000), (10, 5_000..<10_000), (20, 10_000..<15_000)] {
            XCTAssertEqual(trace.sampleRange(from: Double(t), to: Double(t + 10)), indices)
        }
        XCTAssertEqual(Double(trace.samples.count - 1) / trace.rate, 29.998, accuracy: 0.000001)
        let legacy = try ECGTrace(record: ecg(seconds: 25))
        XCTAssertEqual(legacy.sampleRange(from: 20, to: 30), 5_000..<6_250)
        XCTAssertNil(legacy.bpm)
        XCTAssertNil(legacy.processingDescription)
    }

    func testNative25ECGPreservesExactly12500SamplesAndFinalFiveSecondStrip() throws {
        let native = ecg500(seconds: 25) { Int16($0 - 6_250) }
        let trace = try ECGTrace(record: native)
        XCTAssertEqual(native.payloadBase64?.utf8.count, 33_336)
        XCTAssertEqual(native.endMs - native.startMs, 25_000)
        XCTAssertEqual(trace.rate, 500)
        XCTAssertEqual(trace.duration, 25)
        XCTAssertEqual(trace.bpm, 68)
        XCTAssertEqual(trace.samples, (0..<12_500).map { Int16($0 - 6_250) })
        XCTAssertEqual(trace.sampleRange(from: 0, to: 10), 0..<5_000)
        XCTAssertEqual(trace.sampleRange(from: 10, to: 20), 5_000..<10_000)
        XCTAssertEqual(trace.sampleRange(from: 20, to: 30), 10_000..<12_500)
        XCTAssertEqual(trace.sampleRange(from: 25, to: 30), 12_500..<12_500)
        XCTAssertEqual(Double(trace.samples.count - 1) / trace.rate, 24.998, accuracy: 0.000001)
        XCTAssertEqual(try XCTUnwrap(trace.processingDescription), LoxisL10n.tr("health.feature.ecg_pdf_filtered"))

        let noRate = HealthRecord(id: native.id, kind: native.kind, startMs: native.startMs, endMs: native.endMs,
                                  values: ["sampleRateHz": 500, "durationSec": 25], source: native.source,
                                  quality: native.quality, payloadBase64: native.payloadBase64)
        XCTAssertNil(try ECGTrace(record: noRate).bpm)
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

    func testLegacySleepEstimateStillDistinguishesHealthyShortAndSparseNights() throws {
        let healthyStages: [HealthSleepStage] =
            Array(repeating: .awake, count: 2) +
            Array(repeating: .deep, count: 18) +
            Array(repeating: .rem, count: 20) +
            Array(repeating: .light, count: 56) // 8h total: 470m asleep, 10m awake
        let healthy = try XCTUnwrap(sleepSummaryWithStages(healthyStages, minutesPerWindow: 5).latestNight)
        let healthyScore = try XCTUnwrap(healthy.legacySleepScore)
        XCTAssertTrue((85...100).contains(healthyScore), "Expected healthy score 85..100, got \(healthyScore)")

        let shortStages: [HealthSleepStage] =
            Array(repeating: .awake, count: 2) +
            Array(repeating: .deep, count: 8) +
            Array(repeating: .rem, count: 8) +
            Array(repeating: .light, count: 30) // 3h 50m total
        let shortNight = try XCTUnwrap(sleepSummaryWithStages(shortStages, minutesPerWindow: 5).latestNight)
        let shortScore = try XCTUnwrap(shortNight.legacySleepScore)
        XCTAssertLessThan(shortScore, healthyScore)

        let sparseStages: [HealthSleepStage] =
            Array(repeating: .deep, count: 2) +
            Array(repeating: .light, count: 4) +
            Array(repeating: .awake, count: 1) +
            Array(repeating: .unknown, count: 55) // 35m classified out of 310m coverage
        let sparse = try XCTUnwrap(sleepSummaryWithStages(sparseStages, minutesPerWindow: 5).latestNight)
        XCTAssertNil(sparse.legacySleepScore)
        XCTAssertNil(healthy.sleepScore) // legacy estimates are never the new reference score
    }

    #if canImport(CoreGraphics) && canImport(CoreText) && canImport(PDFKit)
    func testPDFPlacesRawTraceAtPhysicalTimeAndVoltageAcrossThreeRows() throws {
        let input = ecg500 { i in
            switch i {
            case 500..<1_000: return 1_000       // 1...2 s, +1 mV
            case 6_000..<6_500: return -1_000    // 12...13 s, -1 mV
            case 13_500..<14_000: return 500     // 27...28 s, +0.5 mV
            default: return 0
            }
        }
        let data = try ECGWellnessPDF.make(record: input)
        let document = try XCTUnwrap(PDFDocument(data: data))
        XCTAssertEqual(document.pageCount, 1)
        let page = try XCTUnwrap(document.page(at: 0))
        let text = try XCTUnwrap(page.string)
        for label in ["500 Hz", "68 bpm", "30.00 s", "reference",
                      LoxisL10n.tr("health.feature.ecg_pdf_print"), LoxisL10n.tr("health.feature.ecg_pdf_filtered")] {
            XCTAssertTrue(text.contains(label), label)
        }
        let pdf = try XCTUnwrap(page.pageRef)
        let mm = CGFloat(72.0 / 25.4)
        XCTAssertEqual(pdf.getBoxRect(.mediaBox).height / mm, 210, accuracy: 0.1)
        // Render a tiny window around a point on the exported page, not a copy of the path math.
        func ink(x: CGFloat, y: CGFloat) throws -> UInt8 {
            let g = try XCTUnwrap(CGContext(data: nil, width: 9, height: 9, bitsPerComponent: 8, bytesPerRow: 16,
                                            space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue))
            g.setFillColor(gray: 1, alpha: 1); g.fill(CGRect(x: 0, y: 0, width: 9, height: 9))
            g.translateBy(x: 4.5, y: 4.5); g.scaleBy(x: 8, y: 8); g.translateBy(x: -x * mm, y: -y * mm)
            g.drawPDFPage(pdf)
            return try XCTUnwrap(g.data).assumingMemoryBound(to: UInt8.self)[4 * g.bytesPerRow + 4]
        }
        // Physical mm in PDF coordinates. Baselines are 151, 100 and 49 mm from bottom.
        let probes: [(CGFloat, CGFloat, CGFloat)] = [(61.5, 161, 151), (86.5, 90, 100), (211.5, 54, 49)]
        for (x, signalY, baselineY) in probes {
            XCTAssertLessThan(try ink(x: x, y: signalY), 100)
            XCTAssertGreaterThan(try ink(x: x, y: baselineY), 140)
        }
    }

    func testNative25PDFUsesTrueHeaderAndCalibratedFinalFiveSecondStrip() throws {
        let input = ecg500(seconds: 25) { i in
            switch i {
            case 500..<1_000: return 1_000       // 1...2 s, +1 mV
            case 6_000..<6_500: return -1_000    // 12...13 s, -1 mV
            case 11_000..<11_500: return 500    // 22...23 s, +.5 mV
            default: return 0
            }
        }
        let document = try XCTUnwrap(PDFDocument(data: ECGWellnessPDF.make(record: input)))
        XCTAssertEqual(document.pageCount, 1)
        let page = try XCTUnwrap(document.page(at: 0)), text = try XCTUnwrap(page.string)
        for label in ["25.00 s", "500 Hz", "68 bpm", "25 mm/s", "10 mm/mV", "25 s",
                      LoxisL10n.tr("health.feature.ecg_pdf_filtered"), LoxisL10n.tr("health.feature.ecg_pdf_disclaimer"),
                      LoxisL10n.tr("health.feature.ecg_pdf_print")] {
            XCTAssertTrue(text.contains(label), label)
        }
        XCTAssertFalse(text.contains("30.00 s"))
        XCTAssertFalse(text.contains("26 s"))

        let pdf = try XCTUnwrap(page.pageRef), mm = CGFloat(72.0 / 25.4)
        func ink(x: CGFloat, y: CGFloat) throws -> UInt8 {
            let g = try XCTUnwrap(CGContext(data: nil, width: 9, height: 9, bitsPerComponent: 8, bytesPerRow: 16,
                                            space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue))
            g.setFillColor(gray: 1, alpha: 1); g.fill(CGRect(x: 0, y: 0, width: 9, height: 9))
            g.translateBy(x: 4.5, y: 4.5); g.scaleBy(x: 8, y: 8); g.translateBy(x: -x * mm, y: -y * mm)
            g.drawPDFPage(pdf)
            return try XCTUnwrap(g.data).assumingMemoryBound(to: UInt8.self)[4 * g.bytesPerRow + 4]
        }
        XCTAssertEqual(pdf.getBoxRect(.mediaBox).width / mm, 297, accuracy: 0.1)
        // 22.5s is 2.5s into the final strip, i.e. 62.5mm from its left
        // edge. The 0.5mV deflection is 5mm above the 49mm baseline.
        XCTAssertLessThan(try ink(x: 86.5, y: 54), 100)
        XCTAssertGreaterThan(try ink(x: 86.5, y: 49), 140)
        // The remaining grid has no fabricated samples after 25s.
        XCTAssertGreaterThan(try ink(x: 186.5, y: 49), 140)
    }

    func testPDFBriefExcursionsStayOnOneSheetWithExplicitVisualClipping() throws {
        let data = try ECGWellnessPDF.make(record: ecg500 { $0 == 500 ? 2_001 : ($0 == 501 ? -2_001 : 0) })
        let document = try XCTUnwrap(PDFDocument(data: data))
        XCTAssertEqual(document.pageCount, 1)
        let text = try XCTUnwrap(document.page(at: 0)?.string)
        let range = LoxisL10n.tr("health.feature.ecg_pdf_voltage_values", "-2.001", "+2.001")
        XCTAssertTrue(text.contains(LoxisL10n.tr("health.feature.ecg_pdf_clipped", range)))
        XCTAssertTrue(text.contains("-2.001"))
        XCTAssertTrue(text.contains("+2.001"))
    }

    func testWellnessPDFHasPhysicalScalePaginationAndDisclaimerOnEachPage() throws {
        let data = try ECGWellnessPDF.make(record: ecg(seconds: 36))
        let document = try XCTUnwrap(PDFDocument(data: data))
        XCTAssertEqual(document.pageCount, 2)
        for i in 0..<document.pageCount {
            let page = try XCTUnwrap(document.page(at: i))
            let text = try XCTUnwrap(page.string)
            XCTAssertTrue(text.contains("25 mm/s")); XCTAssertTrue(text.contains("10 mm/mV"))
            XCTAssertTrue(text.contains(LoxisL10n.tr("health.feature.ecg_pdf_disclaimer")))
            XCTAssertEqual(page.bounds(for: .mediaBox).width / ECGWellnessPDF.pointsPerMM, 297, accuracy: 0.1)
        }
    }
    #endif
}

extension HealthEngineTests {
    func testReadinessCanExistWith59MotionEpochsAndDiagnosticExplainsAwaitingV2() throws {
        let fixture = v2Fixture(count: 660)
        let changed = fixture.rows.enumerated().map { index, row -> HealthRecord in
            var values = row.values
            if index >= 59 { values["accSamples"] = 674; values.removeValue(forKey: "motionVariance") }
            if index >= 516 {
                values.removeValue(forKey: "hrMedianBpm")
                values.removeValue(forKey: "hrMinBpm")
                values.removeValue(forKey: "sdnnMs")
            }
            return .init(id: row.id, kind: row.kind, startMs: row.startMs, endMs: row.endMs, values: values,
                         source: row.source, quality: row.quality,
                         payloadBase64: index < 516 ? row.payloadBase64 : nil)
        }
        let summary = HealthAnalytics.dashboard(records: changed + [fixture.marker], now: now, calendar: utc)
        let night = try XCTUnwrap(summary.latestNight)
        XCTAssertNotNil(summary.readiness)
        XCTAssertEqual(night.coverageMinutes, 258, accuracy: 0.0001)
        XCTAssertTrue(night.stageWindows.isEmpty)
        XCTAssertNil(night.sleepScore)
        XCTAssertEqual(night.v2Diagnostics.first?.motionEpochs, 59)
        XCTAssertEqual(night.v2Diagnostics.first?.reason, .insufficientMotion)
        XCTAssertNil(night.nightReport)
    }
}


extension HealthEngineTests {
    func testAllNightDiagnosticsRetainShortSeparateV2SessionsBeforeVisibleClusterSelection() throws {
        let day = try XCTUnwrap(utc.date(from: DateComponents(year: 2025, month: 1, day: 2)))
        let mainStart = Int64(day.addingTimeInterval(-4 * 3600).timeIntervalSince1970 * 1000)
        let mainEnd = mainStart + 8 * 3_600_000
        let checkNow = day.addingTimeInterval(11 * 3600)
        func session(_ start: Int64, minutes: Int) -> ([HealthRecord], HealthRecord) {
            let template = v2Fixture(count: minutes * 2)
            let rows = template.rows.enumerated().map { i, source in
                let at = start + Int64(i) * 30_000
                return record("sleepEpoch", source.values.merging(["sessionMs": Double(start)]) { _, new in new },
                              start: at, end: at + 30_000, payload: source.payloadBase64)
            }
            let marker = record("sleepSession", ["epochs": Double(rows.count), "bedMs": Double(start)],
                                start: start, end: start + Int64(rows.count) * 30_000)
            return (rows, marker)
        }
        let (main, mainMark) = session(mainStart, minutes: 480)
        for duration in [30, 59, 60] {
            for gap in [89, 90] {
                let (short, shortMark) = session(mainEnd + Int64(gap) * 60_000, minutes: duration)
                let all = main + short + [mainMark, shortMark]
                let dashboard = HealthAnalytics.dashboard(records: all, now: checkNow, calendar: utc,
                    scoreEligibleIDs: Set(all.map(\.id))) { rows, _ in
                    rows.map { r in
                        .init(recordID: r.id, start: Date(timeIntervalSince1970: Double(r.startMs) / 1000),
                              end: Date(timeIntervalSince1970: Double(r.endMs) / 1000), stage: .light, isV2: true)
                    }
                }
                let night = try XCTUnwrap(dashboard.latestNight)
                XCTAssertEqual(night.v2Diagnostics.count, 2, "\(duration) min, gap \(gap)")
                XCTAssertEqual(night.v2Diagnostics.map(\.expectedEpochs), [960, duration * 2])
                XCTAssertEqual(night.scoreAssessment.reason, .multipleSessions)
                XCTAssertNil(night.sleepScore)
                XCTAssertNil(dashboard.energyScore?.value)
                let visible = gap < 90 || duration >= 60
                XCTAssertEqual(night.v2Diagnostics.last?.includedInVisibleChart, visible)
                XCTAssertEqual(night.stageWindows.count, 960 + (visible ? duration * 2 : 0))
                XCTAssertEqual(night.nightReport?.signals.count, 960)
                XCTAssertEqual(night.nightReport?.multiple, visible)
            }
        }

        // A long visible legacy cluster may not erase a separate genuine V2
        // session or present a legacy stage estimate as this night's score.
        let legacy = (0..<96).map { i in
            let at = mainStart + Int64(i) * 300_000
            return record("overnightWindow", ["motionVariance": 0.01, "hrMedianBpm": 60],
                          start: at, end: at + 300_000)
        }
        let (v2, mark) = session(mainEnd + 90 * 60_000, minutes: 30)
        let mixed = try XCTUnwrap(HealthAnalytics.dashboard(records: legacy + v2 + [mark],
            now: checkNow, calendar: utc, scoreEligibleIDs: Set((v2 + [mark]).map(\.id))).latestNight)
        XCTAssertTrue(mixed.hasV2Capture)
        XCTAssertEqual(mixed.v2Diagnostics.count, 1)
        XCTAssertEqual(mixed.v2Diagnostics.first?.motionEpochs, 60)
        XCTAssertNil(mixed.sleepScore)
        XCTAssertNil(mixed.legacySleepScore)
        XCTAssertTrue(mixed.stageWindows.isEmpty)
    }
}
