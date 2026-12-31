import Foundation
import XCTest
@testable import WearProxy

final class WatchBatteryAlertsTests: XCTestCase {
    private func sample(_ level: UInt8, _ state: UInt8 = 0, _ power: UInt8 = 0) throws -> FeatureBattery {
        try XCTUnwrap(FeatureBattery(Data([level, state, power])))
    }

    func testBothBatteryAlertsKeepTheEchoMarkerEvenWhenANCSShortensEitherField() {
        let marker = "\u{200B}\u{2060}"
        for event in [WatchBatteryAlerts.Event.low, .full] {
            let text = WatchBatteryAlerts.text(for: event)
            let key = event == .low ? "watch.battery.low_message" : "watch.battery.full_message"
            XCTAssertEqual(text.title, marker + LoxisL10n.tr("watch.header.wear_os"))
            XCTAssertEqual(text.body, marker + LoxisL10n.tr(key))
            for field in [text.title, text.body] {
                XCTAssertTrue(field.utf8.prefix(12).starts(with: marker.utf8))
            }
        }
    }

    func testThresholdsAndReconnectAreSilentUntilCrossing() throws {
        var alerts = WatchBatteryAlerts()
        XCTAssertNil(alerts.update(try sample(20)))
        XCTAssertNil(alerts.update(try sample(18)))
        XCTAssertNil(alerts.update(nil))
        XCTAssertNil(alerts.update(try sample(21)))
        XCTAssertEqual(alerts.update(try sample(20)), .low)
        XCTAssertNil(alerts.update(try sample(21)))
        XCTAssertNil(alerts.update(try sample(20)))
        XCTAssertNil(alerts.update(try sample(23)))
        XCTAssertEqual(alerts.update(try sample(16)), .low)
        XCTAssertNil(alerts.update(nil))
        XCTAssertNil(alerts.update(try sample(100, 2, 1)))
    }

    func testChargingAndUnknownValuesDoNotTriggerLowWarning() throws {
        var alerts = WatchBatteryAlerts()
        XCTAssertNil(alerts.update(try sample(62)))
        XCTAssertNil(alerts.update(try sample(255, 255, 255)))
        XCTAssertNil(alerts.update(try sample(18, 1, 1)))
        XCTAssertNil(alerts.update(try sample(18, 3, 1)))
        XCTAssertNil(alerts.update(try sample(18, 0, 1)))
        XCTAssertNil(alerts.update(try sample(18, 255, 255)))
        XCTAssertEqual(alerts.update(try sample(18)), .low)
        XCTAssertNil(alerts.update(try sample(17)))
    }

    func testCustomThresholdsAndEditing() throws {
        var alerts = WatchBatteryAlerts()
        XCTAssertNil(alerts.update(try sample(50), low: 25, high: 80))
        XCTAssertEqual(alerts.update(try sample(24), low: 25, high: 80), .low)
        XCTAssertEqual(alerts.update(try sample(81, 1, 1), low: 25, high: 80), .full)
        XCTAssertNil(alerts.update(try sample(81, 1, 1), low: 30, high: 75))
        XCTAssertEqual(alerts.update(try sample(85, 1, 1), low: 30, high: 85), .full)
        XCTAssertNil(alerts.update(try sample(86, 1, 1), low: 30, high: 85))
        XCTAssertNil(alerts.update(try sample(82), low: 30, high: 85))
        XCTAssertEqual(alerts.update(try sample(85, 1, 1), low: 30, high: 85), .full)
    }

    func testAdjacentLimitsAndUnknownReading() throws {
        var alerts = WatchBatteryAlerts()
        XCTAssertNil(alerts.update(try sample(41), low: 40, high: 41))
        XCTAssertEqual(alerts.update(try sample(40), low: 40, high: 41), .low)
        XCTAssertNil(alerts.update(try sample(255), low: 40, high: 41))
        XCTAssertEqual(alerts.update(try sample(41, 1, 1), low: 40, high: 41), .full)
        XCTAssertEqual(alerts.update(try sample(40), low: 40, high: 41), .low)
    }

    func testFullChargeOncePerCycle() throws {
        var alerts = WatchBatteryAlerts()
        XCTAssertNil(alerts.update(try sample(99, 1, 1)))
        XCTAssertEqual(alerts.update(try sample(100, 2, 1)), .full)
        XCTAssertNil(alerts.update(try sample(99, 1, 1)))
        XCTAssertNil(alerts.update(try sample(100, 2, 1)))
        XCTAssertNil(alerts.update(try sample(97)))
        XCTAssertNil(alerts.update(try sample(100, 0, 0)))
        XCTAssertEqual(alerts.update(try sample(100, 1, 1)), .full)
    }
}
