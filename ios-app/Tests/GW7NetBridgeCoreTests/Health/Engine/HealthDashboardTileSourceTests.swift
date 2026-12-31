import Foundation
import XCTest
@testable import WearProxy

final class HealthDashboardTileSourceTests: XCTestCase {
    private let now = Date(timeIntervalSince1970: 1_790_000_000)
    private var calendar: Calendar {
        var result = Calendar(identifier: .gregorian)
        result.timeZone = TimeZone(secondsFromGMT: 0)!
        return result
    }

    private func record(_ kind: String, _ source: String, _ values: [String: Double],
                        secondsAgo: Int, importID: String? = nil) -> HealthRecord {
        let end = Int64(now.timeIntervalSince1970 - Double(secondsAgo)) * 1000
        return HealthRecord(id: UUID().uuidString, kind: kind, startMs: end - 10_000,
                            endMs: end, values: values, source: source, quality: "measured",
                            importSourceID: importID)
    }

    func testWearHeroAndRangeUseSameSourceDespiteNewerImportedAndSamsungReadings() throws {
        let a = record("heartRate", "wear", ["bpm": 62], secondsAgo: 90)
        let b = record("heartRate", "wear", ["bpm": 80], secondsAgo: 60)
        let apple = record("heartRate", "appleHealthImport", ["bpm": 151], secondsAgo: 10, importID: "A")
        let samsung = record("heartRate", "samsung", ["bpm": 130], secondsAgo: 20)
        let file = record("heartRate", "fileImport", ["bpm": 101], secondsAgo: 5, importID: "F")
        let selection = try XCTUnwrap(HealthDashboardTileSources.select(kind: "heartRate",
            in: [apple, file, a, samsung, b], now: now, calendar: calendar))
        XCTAssertEqual(selection.identity.family, "wear")
        let values = selection.records.compactMap { $0.values["bpm"] }
        XCTAssertEqual(values, [62, 80])
        XCTAssertEqual(values.min(), 62)
        XCTAssertEqual(values.max(), 80)
        XCTAssertEqual(selection.records.max { $0.endMs < $1.endMs }?.id, b.id)
    }

    func testFallbackKeepsIndependentImportDevicesSeparate() throws {
        let a = record("spo2", "appleHealthImport", ["percent": 91], secondsAgo: 15, importID: "A")
        let b = record("spo2", "appleHealthImport", ["percent": 97], secondsAgo: 5, importID: "B")
        let c = record("spo2", "appleHealthImport", ["percent": 98], secondsAgo: 20, importID: "B")
        let emptyWear = record("spo2", "wear", [:], secondsAgo: 2)
        let selection = try XCTUnwrap(HealthDashboardTileSources.select(kind: "spo2",
            in: [a, b, c, emptyWear], now: now, calendar: calendar))
        XCTAssertEqual(selection.identity.family, "appleHealthImport")
        XCTAssertEqual(selection.identity.importID, "B")
        XCTAssertEqual(selection.records.map(\.id), [b.id, c.id])
        XCTAssertTrue(selection.label.hasSuffix(" " + 2.formatted()))
    }

    func testStepsFallbackUsesOnlySameSourceAndDoesNotMixSupplementaryDistance() throws {
        let oldWear = record("steps", "wear", ["steps": 350], secondsAgo: 90_000)
        let wearDistance = record("distance", "wear", ["meters": 50], secondsAgo: 20)
        let appleSteps = record("steps", "appleHealthImport", ["steps": 100], secondsAgo: 20, importID: "A")
        let appleDistance = record("distance", "appleHealthImport", ["meters": 75], secondsAgo: 20, importID: "A")
        let otherApple = record("steps", "appleHealthImport", ["steps": 700], secondsAgo: 30, importID: "B")
        let selection = try XCTUnwrap(HealthDashboardTileSources.select(kind: "steps",
            in: [oldWear, wearDistance, appleSteps, appleDistance, otherApple], now: now, calendar: calendar))
        XCTAssertEqual(selection.identity.importID, "A")
        XCTAssertEqual(HealthDailyTotals.todayTotal(for: "steps", in: selection.records, now: now, calendar: calendar)?.value, 100)
        XCTAssertEqual(HealthDailyTotals.todayTotal(for: "distance", in: selection.records, now: now, calendar: calendar)?.value, 75)
    }
}
