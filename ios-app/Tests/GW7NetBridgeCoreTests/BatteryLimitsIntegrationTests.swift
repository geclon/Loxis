import Foundation
import XCTest
@testable import WearProxy

final class BatteryLimitsIntegrationTests: XCTestCase {

    private let suite = UUID().uuidString
    private lazy var defaults = UserDefaults(suiteName: suite)!
    private typealias AlertEvent = WatchBatteryAlerts.Event

    override func tearDown() {
        defaults.removePersistentDomain(forName: suite)
        super.tearDown()
    }

    private var marker: String { "\u{200B}\u{2060}" }

    func testDefaultLevelsWhenNothingPersisted() {
        let levels = WatchBatteryAlerts.storedLevels(defaults: defaults)
        XCTAssertEqual(levels.low, 20)
        XCTAssertEqual(levels.high, 100)
        XCTAssertLessThan(levels.low, levels.high)
    }

    func testPersistedCustomLevelsRoundTrip() {
        defaults.set(15, forKey: WatchBatteryAlerts.lowLevelKey)
        defaults.set(60, forKey: WatchBatteryAlerts.highLevelKey)

        let levels = WatchBatteryAlerts.storedLevels(defaults: defaults)
        XCTAssertEqual(levels.low, 15)
        XCTAssertEqual(levels.high, 60)
    }

    func testInvalidPairIsClamped() {
        defaults.set(0, forKey: WatchBatteryAlerts.lowLevelKey)
        defaults.set(0, forKey: WatchBatteryAlerts.highLevelKey)

        let levels = WatchBatteryAlerts.storedLevels(defaults: defaults)
        XCTAssertEqual(levels.low, 1)
        XCTAssertGreaterThanOrEqual(levels.low, 1)
        XCTAssertLessThanOrEqual(levels.low, 99)
        XCTAssertGreaterThan(levels.high, levels.low)
        XCTAssertLessThanOrEqual(levels.high, 100)
    }

    func testHighBelowLowIsClampedAboveLow() {
        defaults.set(80, forKey: WatchBatteryAlerts.lowLevelKey)
        defaults.set(10, forKey: WatchBatteryAlerts.highLevelKey)

        let levels = WatchBatteryAlerts.storedLevels(defaults: defaults)
        XCTAssertEqual(levels.low, 80)
        XCTAssertGreaterThan(levels.high, levels.low)
        XCTAssertLessThanOrEqual(levels.high, 100)
    }

    func testLowTextUsesSelectedLowThreshold() {
        let text = WatchBatteryAlerts.text(for: AlertEvent.low, low: 15, high: 60)
        XCTAssertTrue(text.body.hasPrefix(marker))
        XCTAssertTrue(text.body.contains("15"))
        XCTAssertFalse(text.body.contains("60"))
    }

    func testFullTextUsesSelectedHighThreshold() {
        let text = WatchBatteryAlerts.text(for: AlertEvent.full, low: 15, high: 60)
        XCTAssertTrue(text.body.hasPrefix(marker))
        XCTAssertTrue(text.body.contains("60"))
    }

    func testTextsUseStoredLevelsAfterReadingThem() {
        defaults.set(12, forKey: WatchBatteryAlerts.lowLevelKey)
        defaults.set(88, forKey: WatchBatteryAlerts.highLevelKey)
        let levels = WatchBatteryAlerts.storedLevels(defaults: defaults)

        let lowText = WatchBatteryAlerts.text(for: AlertEvent.low, low: levels.low, high: levels.high)
        let fullText = WatchBatteryAlerts.text(for: AlertEvent.full, low: levels.low, high: levels.high)

        XCTAssertTrue(lowText.body.hasPrefix(marker))
        XCTAssertTrue(fullText.body.hasPrefix(marker))
        XCTAssertTrue(lowText.body.contains("12"))
        XCTAssertTrue(fullText.body.contains("88"))
    }
}
