import XCTest
@testable import HealthWidgetSnapshotCore

final class WatchChargePresentationTests: XCTestCase {
    typealias Reading = WatchChargePresentation

    func testStaleAlsoRemovesChargeState() {
        let reading = Reading(level: 76, isCharging: true, chargingStatus: 1, externalPower: true, stale: true)
        XCTAssertNil(reading.level)
        XCTAssertNil(reading.power)
        XCTAssertEqual(reading.accent, .neutral)
    }

    func testMissingAndOutOfRangeNeverBecomeZeroOrFull() {
        for level in [nil, -1, 101] as [Int?] {
            let reading = Reading(level: level, isCharging: false, chargingStatus: nil, externalPower: nil, stale: false)
            XCTAssertNil(reading.level)
            XCTAssertNil(reading.power)
            XCTAssertEqual(reading.accent, .neutral)
        }
        for (level, accent) in [(0, Reading.Accent.critical), (10, .critical), (11, .low), (20, .low), (21, .normal), (100, .normal)] {
            let reading = Reading(level: level, isCharging: false, chargingStatus: 0, externalPower: false, stale: false)
            XCTAssertEqual(reading.level, level)
            XCTAssertEqual(reading.power, .onBattery)
            XCTAssertEqual(reading.accent, accent)
        }
    }

    func testPowerUsesReportedFlagsAndSupportsLegacyPayloads() {
        func reading(_ charging: Bool, _ status: UInt8?, _ plugged: Bool?) -> Reading {
            Reading(level: nil, isCharging: charging, chargingStatus: status, externalPower: plugged, stale: false)
        }
        XCTAssertEqual(reading(true, nil, nil).power, .charging)
        XCTAssertEqual(reading(false, 2, true).power, .full)
        XCTAssertEqual(reading(false, 3, true).power, .paused)
        XCTAssertEqual(reading(false, 255, true).power, .onCharger)
        XCTAssertEqual(reading(false, 0, false).power, .onBattery)
        XCTAssertNil(reading(false, 0, nil).power)
        XCTAssertNil(reading(false, 2, false).power)
        XCTAssertNil(reading(true, 1, false).power)
    }
}
