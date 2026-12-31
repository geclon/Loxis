import Foundation
import XCTest
@testable import WearProxy

final class StressIndexPresentationTests: XCTestCase {
    private func record(_ values: [String: Double], source: String = "samsung",
                        quality: String = "estimated", kind: String = "stress",
                        end: Int64 = 60_000, id: String = "a") -> HealthRecord {
        HealthRecord(id: id, kind: kind, startMs: end - 60_000, endMs: end,
                     values: values, source: source, quality: quality)
    }

    private let v2: [String: Double] = [
        "stressIndexV2": 55, "stressBaselinePairs": 7, "stressIbiMeanBpm": 72,
        "rmssdMs": 38, "sdnnMs": 42,
        // Legacy compatibility fields cannot replace or change the paired index.
        "baselineSessions": 18, "variabilityRelativePercent": -50
    ]
    private let legacy: [String: Double] = [
        "rmssdMs": 38, "sdnnMs": 42, "baselineSessions": 7, "variabilityRelativePercent": 0
    ]

    func testAuthoritativeV2EstimateAndRawMetricDetails() {
        let reading = StressIndexPresentation(record(v2))
        XCTAssertEqual(reading.method, .pairedV2)
        XCTAssertEqual(reading.status, .scored(55))
        XCTAssertEqual(reading.valueText, "≈55/100")
        XCTAssertEqual(reading.rmssdMs, 38)
        XCTAssertEqual(reading.ibiMeanBpm, 72)
        XCTAssertEqual(reading.baselineCount, 7)
        XCTAssertTrue(reading.caption.contains(LoxisL10n.tr("health.feature.stress_hr_hrv")))
        let rows = Dictionary(uniqueKeysWithValues: reading.detailRows.map { ($0.label, $0.value) })
        XCTAssertEqual(rows[LoxisL10n.tr("health.trend.source")], LoxisL10n.tr("health.stress.source.samsung"))
        XCTAssertEqual(rows[LoxisL10n.tr("health.stress.record_quality")], LoxisL10n.tr("health.stress.quality.estimated"))
        XCTAssertEqual(rows[LoxisL10n.tr("health.stress.hr_from_beats")], 72.0.formatted(.number.precision(.fractionLength(0...1))) + " " + LoxisL10n.tr("health.unit.bpm"))
        XCTAssertEqual(rows[LoxisL10n.tr("health.stress.rmssd")], 38.0.formatted(.number.precision(.fractionLength(0...1))) + " " + LoxisL10n.tr("health.unit.ms"))
        XCTAssertNil(rows["variabilityRelativePercent"])
    }

    func testLegacyRMSSDOnlyRetainsHistoricalRounding() {
        let reading = StressIndexPresentation(record(legacy, source: "wear"))
        XCTAssertEqual(reading.method, .legacyRMSSD)
        XCTAssertEqual(reading.status, .scored(50))
        XCTAssertNil(reading.ibiMeanBpm)
        XCTAssertTrue(reading.caption.contains(LoxisL10n.tr("health.feature.stress_legacy_rmssd")))
        var values = legacy
        values["variabilityRelativePercent"] = 60
        XCTAssertEqual(StressIndexPresentation(record(values)).score, 40)
        values["variabilityRelativePercent"] = 220
        XCTAssertEqual(StressIndexPresentation(record(values)).score, 25)
        // Half-way rounding between 10 and 15; use an exactly representable ratio.
        values["variabilityRelativePercent"] = 600
        XCTAssertEqual(StressIndexPresentation(record(values)).score, 15)
    }

    func testPendingAndUnpairedNeverUseLegacyScore() {
        var pending = v2
        pending.removeValue(forKey: "stressIndexV2")
        pending["stressBaselinePairs"] = 6
        let reading = StressIndexPresentation(record(pending, quality: "unknown"))
        XCTAssertEqual(reading.status, .buildingBaseline(6))
        XCTAssertEqual(reading.caption, LoxisL10n.tr("health.feature.stress_v2_baseline", 6.formatted()))
        XCTAssertNil(reading.score)
        pending["stressBaselinePairs"] = 7
        XCTAssertEqual(StressIndexPresentation(record(pending, quality: "unknown")).status, .noReliablePair)
        pending["stressBaselinePairs"] = 2
        pending.removeValue(forKey: "stressIbiMeanBpm")
        XCTAssertEqual(StressIndexPresentation(record(pending, quality: "unknown")).status, .noReliablePair)
        XCTAssertEqual(StressIndexPresentation(record(pending)).status, .invalid)
    }

    func testMalformedDeclaredV2CannotFallBack() {
        let malformed: [(String, Double)] = [
            ("stressBaselinePairs", 6.0), ("stressBaselinePairs", 7.5), ("stressBaselinePairs", 31),
            ("stressIndexV2", -5), ("stressIndexV2", 105), ("stressIndexV2", 52), ("stressIndexV2", .nan),
            ("stressIbiMeanBpm", 29), ("stressIbiMeanBpm", 201), ("stressIbiMeanBpm", .infinity),
            ("rmssdMs", 0), ("rmssdMs", 1701), ("rmssdMs", .nan)
        ]
        for (key, value) in malformed {
            var values = v2
            values[key] = value
            let reading = StressIndexPresentation(record(values))
            XCTAssertEqual(reading.status, .invalid, key)
            XCTAssertNil(reading.score, key)
            XCTAssertEqual(reading.valueText, LoxisL10n.tr("health.feature.stress_no_estimate"))
        }
        for key in ["stressBaselinePairs", "stressIbiMeanBpm", "rmssdMs"] {
            var values = v2
            values.removeValue(forKey: key)
            XCTAssertNil(StressIndexPresentation(record(values)).score, key)
        }
        XCTAssertNil(StressIndexPresentation(record(v2, source: "manual")).score)
        XCTAssertNil(StressIndexPresentation(record(v2, quality: "measured")).score)
        XCTAssertNil(StressIndexPresentation(record(v2, kind: "hrv")).score)
        let invalidDurations: [Int64] = [-1, 0, 19_999, 120_001]
        for duration in invalidDurations {
            let short = HealthRecord(id: "test", kind: "stress", startMs: 100_000, endMs: 100_000 + duration,
                                     values: v2, source: "wear", quality: "estimated")
            XCTAssertNil(StressIndexPresentation(short).score)
        }
        var partial = legacy
        partial["stressIbiMeanBpm"] = 72
        XCTAssertNil(StressIndexPresentation(record(partial)).score)
    }

    func testScoresAndZonesAtBoundaries() {
        let zones = [
            0: "health.feature.stress_much_lower", 20: "health.feature.stress_much_lower",
            25: "health.feature.stress_lower", 40: "health.feature.stress_lower",
            45: "health.feature.stress_near_baseline", 50: "health.feature.stress_near_baseline",
            60: "health.feature.stress_near_baseline", 65: "health.feature.stress_higher", 100: "health.feature.stress_higher"
        ]
        for (score, zone) in zones {
            var values = v2
            values["stressIndexV2"] = Double(score)
            values["stressBaselinePairs"] = 30
            values["stressIbiMeanBpm"] = score == 0 ? 30 : 200
            let reading = StressIndexPresentation(record(values))
            XCTAssertEqual(reading.score, score)
            XCTAssertTrue(reading.caption.hasPrefix(LoxisL10n.tr(zone)))
        }
    }

    func testLegacyMalformedAndZeroHRV() {
        var values = legacy
        values["baselineSessions"] = .infinity
        XCTAssertNil(StressIndexPresentation(record(values)).score)
        values = legacy
        values["variabilityRelativePercent"] = -100
        XCTAssertNil(StressIndexPresentation(record(values)).score)
        values = legacy
        values["rmssdMs"] = 0
        let zero = StressIndexPresentation(record(values))
        XCTAssertNil(zero.score)
        XCTAssertEqual(zero.rmssdMs, 0)
        values = ["rmssdMs": 38, "baselineSessions": 3]
        XCTAssertEqual(StressIndexPresentation(record(values, quality: "unknown")).status, .buildingBaseline(3))
    }

    func testHistoryRangeAndTrendDoNotMixSourcesMethodsOrBridgeInvalidReadings() {
        var values = v2
        values["stressIndexV2"] = 35
        let first = record(values, end: 60_000, id: "first")
        let second = record(v2, end: 120_000, id: "second")
        XCTAssertEqual(StressIndexPresentation.historySummary([second, first]), "≈35–55/100 · " + LoxisL10n.tr("health.stress.history.paired"))
        XCTAssertEqual(StressIndexPresentation.latestTrend([second, first]).values, [35, 55])
        XCTAssertEqual(StressIndexPresentation.latestTrend([first, second]).unit, LoxisL10n.tr("health.stress.trend.paired"))
        let old = record(legacy, end: 90_000, id: "old")
        XCTAssertEqual(StressIndexPresentation.historySummary([first, old, second]), LoxisL10n.tr("health.stress.history.readings", "3"))
        XCTAssertEqual(StressIndexPresentation.latestTrend([old, first, second]).values, [55])
        let otherSource = record(values, source: "wear", end: 90_000, id: "different")
        XCTAssertNil(StressIndexPresentation.comparableScores([first, otherSource, second]))
        XCTAssertEqual(StressIndexPresentation.latestTrend([otherSource, second, first]).values, [55])
        let waiting = record(["rmssdMs": 25, "stressBaselinePairs": 0], quality: "unknown", end: 180_000, id: "waiting")
        XCTAssertTrue(StressIndexPresentation.latestTrend([first, second, waiting]).values.isEmpty)
        XCTAssertEqual(StressIndexPresentation.historySummary([old]), "≈50/100 · " + LoxisL10n.tr("health.stress.history.legacy"))
        XCTAssertEqual(StressIndexPresentation.latestTrend([old]).unit, LoxisL10n.tr("health.stress.trend.legacy"))
    }

    func testTiedTimestampsChooseSameRecordForTileAndTrend() {
        let a = record(v2, id: "a")
        let b = record(legacy, id: "b")
        for input in [[a, b], [b, a]] {
            XCTAssertEqual(StressIndexPresentation.latestRecord(input)?.id, "a")
            XCTAssertEqual(StressIndexPresentation.latestTrend(input).values, [55])
            XCTAssertEqual(StressIndexPresentation.latestTrend(input).unit, LoxisL10n.tr("health.stress.trend.paired"))
        }
        var other = v2
        other["stressIndexV2"] = 45
        let c = record(other, id: "c")
        XCTAssertEqual(StressIndexPresentation.latestRecord([c, a])?.id, "c")
        XCTAssertEqual(StressIndexPresentation.latestTrend([c, a]).values, [55, 45])
    }

    private let automatic: [String: Double] = [
        "stressAutomaticHrvOnly": 1, "stressBaselinePairs": 0, "baselineSessions": 0,
        "rmssdMs": 23, "sdnnMs": 31
    ]

    func testAutomaticHRVOnlyIsPreservedWithoutAnIndex() {
        let row = StressIndexPresentation(record(automatic, quality: "unknown"))
        XCTAssertEqual(row.status, .automaticHRV)
        XCTAssertNil(row.score)
        XCTAssertEqual(row.caption, LoxisL10n.tr("health.feature.stress_automatic_no_index"))
        XCTAssertEqual(row.snapshotValueText, LoxisL10n.tr("health.feature.no_manual_reading"))
        XCTAssertTrue(row.valueText.hasSuffix(LoxisL10n.tr("health.unit.ms") + " RMSSD"))
        XCTAssertEqual(row.rmssdMs, 23)
        XCTAssertFalse(row.detailRows.contains { $0.label == LoxisL10n.tr("health.stress.index.paired") || $0.label == LoxisL10n.tr("health.stress.index.legacy") })
        XCTAssertEqual(StressIndexPresentation.historySummary([record(automatic, quality: "unknown")]), LoxisL10n.tr("health.stress.history.auto", "1"))
        XCTAssertTrue(StressIndexPresentation.latestTrend([record(automatic, quality: "unknown")]).values.isEmpty)
    }

    func testAutomaticUpdatesDoNotDisplaceManualTileOrPolluteManualTrend() {
        let manual = record(v2, end: 120_000, id: "manual")
        let earlier = record(v2, end: 60_000, id: "earlier")
        let between = record(automatic, quality: "unknown", end: 90_000, id: "between")
        let newer = record(automatic, quality: "unknown", end: 180_000, id: "newer")
        let records = [newer, between, manual, earlier]
        XCTAssertEqual(StressIndexPresentation.latestRecord(records)?.id, "manual")
        XCTAssertEqual(StressIndexPresentation.latestTrend(records).values, [55, 55])
        XCTAssertTrue(StressIndexPresentation(manual).snapshotCaption.hasPrefix(LoxisL10n.tr("health.feature.stress_latest_manual")))
        let old = record(legacy, end: 180_000, id: "old")
        XCTAssertEqual(StressIndexPresentation.latestRecord([old, manual])?.id, "manual")
        XCTAssertTrue(StressIndexPresentation(old).snapshotCaption.hasPrefix(LoxisL10n.tr("health.feature.stress_latest_earlier")))
        XCTAssertEqual(StressIndexPresentation.latestRecord([old, newer])?.id, "old")
    }

    func testMalformedAutomaticMarkerFailsClosedWithoutReplacingManual() {
        let manual = record(v2, end: 120_000, id: "manual")
        var wrong = v2
        wrong["stressAutomaticHrvOnly"] = 0
        var contradictory = v2
        contradictory["stressAutomaticHrvOnly"] = 1
        for values in [wrong, contradictory, automatic.merging(["stressAutomaticHrvOnly": .nan], uniquingKeysWith: { _, new in new })] {
            let bad = record(values, quality: "unknown", end: 180_000, id: "bad")
            let invalid = StressIndexPresentation(bad)
            XCTAssertEqual(invalid.status, .invalid)
            XCTAssertNil(invalid.score)
            XCTAssertEqual(StressIndexPresentation.latestRecord([bad, manual])?.id, "manual")
            XCTAssertEqual(StressIndexPresentation.latestTrend([bad, manual]).values, [55])
        }
        XCTAssertEqual(StressIndexPresentation(record(automatic, quality: "estimated")).status, .invalid)
    }
}
