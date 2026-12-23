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

    func testNightWindowsNeverFillDutyCycleGapsOrClaimSleepStages() throws {
        let entries = night(0)
        let summary = HealthAnalytics.dashboard(records: entries + entries, now: now, calendar: utc)
        let night = try XCTUnwrap(summary.latestNight)
        XCTAssertEqual(night.coverageMinutes, 24, accuracy: 1e-6)
        XCTAssertEqual(night.windows.count, 8)
        XCTAssertEqual(night.windows[0].activity, .still)
        XCTAssertEqual(night.windows[1].activity, .moving)
        XCTAssertEqual(night.meanSpO2, 97)
        XCTAssertNil(summary.readiness)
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
        XCTAssertNil(HealthAnalytics.dashboard(records: night(0) + (15...21).flatMap { night($0) },
                                               now: now, calendar: utc).readiness)
    }

    func testMissingMotionAndRejectedFieldsStayUnknown() throws {
        let dateMs = Int64(now.timeIntervalSince1970 * 1000)
        let w = record("overnightWindow", ["hrMedianBpm": 9999, "spo2Percent": 140],
                       start: dateMs - 120_000, end: dateMs)
        let data = HealthAnalytics.dashboard(records: [w], now: now, calendar: utc)
        XCTAssertEqual(data.latestNight?.windows.first?.activity, .unknown)
        XCTAssertNil(data.latestNight?.meanSpO2); XCTAssertNil(data.latestNight?.medianHR)
        XCTAssertNil(data.readiness)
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
        XCTAssertEqual(Array(trace.samples.prefix(2)), [1_000, -1_000])
        let values = ["sampleRateHz": 250.0, "durationSec": 30.0]
        for payload in ["AQ==", "AQI=", "not base64"] {
            XCTAssertThrowsError(try ECGTrace(record: record("ecg", values, payload: payload)))
        }
        XCTAssertThrowsError(try ECGTrace(record: record("ecg", values, quality: "unknown", payload: ecg(seconds: 30).payloadBase64)))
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
