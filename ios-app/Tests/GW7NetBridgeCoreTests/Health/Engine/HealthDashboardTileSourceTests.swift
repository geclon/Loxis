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

    func testNightTemperatureTileUsesOnlyAuthorizedNonconflictingMinute() throws {
        let minute = (Int64(now.timeIntervalSince1970) / 60 - 2) * 60_000
        func night(_ value: Double, start: Int64, count: Double = 2, source: String = "samsung",
                   id: String = UUID().uuidString.lowercased()) -> HealthRecord {
            .init(id: id, kind: "overnightTemperature", startMs: start, endMs: start + 8_000,
                  values: ["skinTempCelsius": value, "sampleCount": count, "ambientSampleCount": 0],
                  source: source, quality: "measured")
        }
        let prior = night(33.0, start: minute - 60_000)
        let latest = night(34.5, start: minute)
        let wrongSource = night(36.0, start: minute + 60_000, source: "wear")
        let unapproved = night(37.0, start: minute + 60_000)
        let future = night(38.0, start: minute + 180_000)
        let manual = record("skinTemp", "samsung", ["celsius": 32.9], secondsAgo: 500)
        let rows = [future, wrongSource, manual, latest, unapproved, prior]
        let ids: Set<String> = [prior.id, latest.id, wrongSource.id, future.id]
        func reading(_ rows: [HealthRecord], ids: Set<String>, authorized: Bool = true,
                     unreadable: Int = 0) -> HealthNightTemperatureTileReading? {
            HealthNightTemperatureTileReading.latestAuthorized(in: rows, scoreEligibleIDs: ids,
                authorized: authorized, unreadableHeaders: unreadable, now: now)
        }
        let result = try XCTUnwrap(reading(rows, ids: ids))
        XCTAssertEqual(result.celsius, 34.5)
        XCTAssertEqual(result.start, Date(timeIntervalSince1970: Double(latest.startMs) / 1000))
        XCTAssertEqual(result.end, Date(timeIntervalSince1970: Double(latest.endMs) / 1000))
        XCTAssertEqual(result.sampleCount, 2)
        XCTAssertTrue(result.isNewer(than: Date(timeIntervalSince1970: Double(manual.endMs) / 1000)))
        XCTAssertTrue(result.isNewer(than: nil))
        XCTAssertFalse(result.isNewer(than: result.end))
        XCTAssertFalse(result.isNewer(than: now))
        XCTAssertNil(reading(rows, ids: ids, authorized: false))
        XCTAssertNil(reading(rows, ids: ids, unreadable: 1))
        XCTAssertNil(reading(rows, ids: []))
        XCTAssertEqual(reading(rows + [latest], ids: ids), result)
        let conflicting = night(35.0, start: minute)
        XCTAssertEqual(reading(rows + [conflicting], ids: ids.union([conflicting.id]))?.celsius, 33.0)
        let conflictingID = night(35.0, start: minute + 1_000, id: latest.id)
        XCTAssertEqual(reading(rows + [conflictingID], ids: ids)?.celsius, 33.0)

        // The spot selector and absolute trend continue to use only the spot
        // record, not an inserted/relabelled night aggregate.
        let spot = try XCTUnwrap(HealthDashboardTileSources.select(kind: "skinTemp", in: rows))
        XCTAssertEqual(spot.records.filter { $0.kind == "skinTemp" }.map(\.id), [manual.id])
        let series = HealthTrendSeries.observations(records: rows, nights: [], energy: [],
                                                    metric: .wristTemp, now: now, calendar: calendar)
        XCTAssertEqual(series.map(\.value), [32.9])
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
    func testWHSCalorieCounterReconcilesWithIntervalsInDashboardAndChart() throws {
        let midnight = Int64(calendar.startOfDay(for: now).timeIntervalSince1970) * 1000
        func cal(_ a: Int64, _ b: Int64, _ values: [String:Double], _ source: String = "wear") -> HealthRecord {
            .init(id: UUID().uuidString.lowercased(), kind: "calories", startMs: midnight + a, endMs: midnight + b,
                  values: values, source: source, quality: "estimated")
        }
        let yesterday = cal(-70_000, -10_000, ["kcal": 515, "includesBmr": 1])
        let prior = cal(0, 60_000, ["kcal": 12, "includesBmr": 1])
        let absolute = cal(-3_600_000, 120_000, ["kcal": 75, "dailyTotal": 400, "includesBmr": 1, "dailyUtcOffsetMinutes": 0])
        let received = try XCTUnwrap(HealthWire.decodeRecords(try HealthWire.records(absolute)).first)
        XCTAssertEqual(received, absolute)
        let latest = cal(120_000, 180_000, ["kcal": 15, "includesBmr": 1])
        let active = cal(180_000, 240_000, ["kcal": 50, "active": 1])
        let unknown = cal(240_000, 300_000, ["kcal": 800])
        let sourceB = cal(300_000, 360_000, ["kcal": 900, "includesBmr": 1], "samsung")
        let rows = [latest, yesterday, active, sourceB, prior, received, unknown, received, latest]
        let selected = try XCTUnwrap(HealthDashboardTileSources.select(kind: "calories", in: rows, now: now, calendar: calendar))
        XCTAssertEqual(selected.identity.family, "wear")
        let total = try XCTUnwrap(HealthDailyTotals.todayTotal(for: "calories", in: selected.records, now: now, calendar: calendar))
        XCTAssertEqual(total.value, 415)
        XCTAssertEqual(total.lastDate, Date(timeIntervalSince1970: Double(latest.endMs) / 1000))
        XCTAssertEqual(HealthDailyTotals.calorieTotal(on: now, in: rows, asOf: now, calendar: calendar)?.includesBMR, true)
        let yesterdayDate = calendar.date(byAdding: .day, value: -1, to: now)!
        XCTAssertEqual(HealthDailyTotals.calorieTotal(on: yesterdayDate, in: rows, asOf: now, calendar: calendar)?.value, 515)
        let observations = HealthTrendSeries.observations(records: rows, nights: [], energy: [], metric: .totalKcal, now: now, calendar: calendar)
        let slots = HealthTrendSeries.slots(observations, metric: .totalKcal, source: "wear", period: .week, now: now, calendar: calendar)
        XCTAssertEqual(slots.compactMap(\.value), [515, 415])
        XCTAssertEqual(HealthDailyTotals.calorieTileTrend(in: rows, now: now, calendar: calendar), [515, 415])
        XCTAssertTrue(HealthDailyTotals.calorieTileTrend(in: [yesterday], now: now, calendar: calendar).isEmpty)
        let otherBasis = cal(-70_000, -10_000, ["kcal": 201, "active": 1])
        let otherSource = cal(-70_000, -10_000, ["kcal": 202, "includesBmr": 1], "samsung")
        let dayBeforeGap = cal(-86_470_000, -86_410_000, ["kcal": 203, "includesBmr": 1])
        for previous in [otherBasis, otherSource, dayBeforeGap] {
            XCTAssertEqual(HealthDailyTotals.calorieTileTrend(in: [previous, received, latest], now: now,
                                                              calendar: calendar), [415])
        }
    }

    func testWatchCalorieCaptureDateAfterTravelAndFutureRowsAreNotToday() throws {
        let midnight = calendar.startOfDay(for: now)
        let endpoint = midnight.addingTimeInterval(1800)
        func snapshot(at date: Date, offset: Double) -> HealthRecord {
            let ms = Int64(date.timeIntervalSince1970 * 1000)
            return .init(id: UUID().uuidString, kind: "calories", startMs: ms, endMs: ms,
                         values: ["kcal": 250, "dailyTotal": 250, "includesBmr": 1, "dailyUtcOffsetMinutes": offset],
                         source: "wear", quality: "estimated")
        }
        let previousWatchDay = snapshot(at: endpoint, offset: -300)
        let future = snapshot(at: now.addingTimeInterval(300), offset: 0)
        let invalid = snapshot(at: endpoint, offset: 900)
        let rows = [previousWatchDay, invalid, future]
        let yesterday = try XCTUnwrap(calendar.date(byAdding: .day, value: -1, to: midnight))
        XCTAssertNil(HealthDailyTotals.todayTotal(for: "calories", in: rows, now: now, calendar: calendar))
        XCTAssertEqual(HealthDailyTotals.calorieTotal(on: yesterday, in: rows, asOf: now, calendar: calendar)?.value, 250)
        let obs = HealthTrendSeries.observations(records: rows, nights: [], energy: [], metric: .totalKcal, now: now, calendar: calendar)
        XCTAssertEqual(HealthTrendSeries.slots(obs, metric: .totalKcal, source: "wear", period: .week, now: now, calendar: calendar)
            .filter { $0.value != nil }.map(\.id), [yesterday])
        XCTAssertTrue(HealthTrendSeries.visibleSources(obs, metric: .totalKcal, period: .day, now: now, calendar: calendar).isEmpty)
    }

    func testConflictingCalorieReplayIsNotSummedOrChosenByArrivalOrder() {
        let original = record("calories", "wear", ["kcal": 40, "includesBmr": 1], secondsAgo: 80)
        let conflict = HealthRecord(id: original.id, kind: "calories", startMs: original.startMs, endMs: original.endMs,
                                    values: ["kcal": 90, "includesBmr": 1], source: "wear", quality: "measured")
        for rows in [[original, conflict], [conflict, original]] {
            XCTAssertNil(HealthDailyTotals.todayTotal(for: "calories", in: rows, now: now, calendar: calendar))
        }
    }

    func testNoCalorieCounterInventedFromLegacyOrActiveRows() throws {
        let previousDay = record("calories", "wear", ["kcal": 300, "includesBmr": 1], secondsAgo: 90_000)
        let active = record("calories", "wear", ["kcal": 25, "includesBmr": 0, "dailyTotal": 800], secondsAgo: 60)
        XCTAssertNil(HealthDailyTotals.todayTotal(for: "calories", in: [previousDay], now: now, calendar: calendar))
        let reading = try XCTUnwrap(HealthDailyTotals.calorieTotal(on: now, in: [active, previousDay], asOf: now, calendar: calendar))
        XCTAssertEqual(reading.value, 25)
        XCTAssertFalse(reading.includesBMR)
        let zero = record("calories", "wear", ["kcal": 0, "dailyTotal": 0, "includesBmr": 1], secondsAgo: 60)
        XCTAssertEqual(HealthDailyTotals.todayTotal(for: "calories", in: [zero], now: now, calendar: calendar)?.value, 0)
    }

}
