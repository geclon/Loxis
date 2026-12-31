import Foundation
import XCTest
@testable import WearProxy

final class HealthDashboardTileLayoutTests: XCTestCase {
    typealias Layout = HealthDashboardTileLayout

    private func isolatedDefaults(_ body: (UserDefaults) -> Void) {
        let suite = "loxis-tiles-tests-" + UUID().uuidString
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        body(defaults)
    }

    func testExistingOrderSurvivesMigrationWithoutDuplicatingStandaloneCards() {
        isolatedDefaults { prefs in
            prefs.set(["ecg", "daylight", "steps", "ecg", "retired"], forKey: Layout.legacyOrderKey)
            prefs.set(["ecg", "retired"], forKey: Layout.wideKey)
            XCTAssertEqual(Layout.readOrder(defaults: prefs), ["ecg", "daylight", "steps", "energy", "workouts"])
            XCTAssertEqual(Layout.readWide(defaults: prefs), ["ecg"])
            // No writes when only reading; v1 is still available to older app versions.
            XCTAssertNil(prefs.object(forKey: Layout.orderKey))
        }
    }

    func testExplicitlyHiddenTilesStayHiddenAfterRelaunchIncludingEmptyGrid() {
        isolatedDefaults { prefs in
            prefs.set(["steps", "sleep"], forKey: Layout.legacyOrderKey)
            prefs.set(["steps", "steps", "unknown"], forKey: Layout.orderKey)
            XCTAssertEqual(Layout.readOrder(defaults: prefs), ["steps"])
            prefs.set([String](), forKey: Layout.orderKey)
            XCTAssertEqual(Layout.readOrder(defaults: prefs), [])
        }
    }

    func testNewLayoutHasOneOfEachAndLegacyCompactChoicesDoNotChange() {
        isolatedDefaults { prefs in
            XCTAssertEqual(Layout.readOrder(defaults: prefs), Layout.defaultOrder)
            XCTAssertEqual(Set(Layout.defaultOrder).count, Layout.defaultOrder.count)
            XCTAssertTrue(Set(Layout.defaultOrder).isSubset(of: Set(Layout.allKinds)))
            XCTAssertEqual(Layout.readWide(defaults: prefs), ["heartRate", "sleep"])
            prefs.set(["heartRate", "sleep"], forKey: Layout.legacyOrderKey)
            XCTAssertEqual(Layout.readWide(defaults: prefs), [])
            prefs.set(["steps"], forKey: Layout.wideKey)
            XCTAssertEqual(Layout.readWide(defaults: prefs), ["steps"])
        }
    }

    func testRowPackingNeverSplitsExpandedCardAndNeverLosesOrReordersTiles() {
        let kinds = ["steps", "heartRate", "energy", "sleep", "workouts", "hrv"]
        let wide: Set<String> = ["heartRate", "workouts"]
        let rows = Layout.rows(visible: kinds, expanded: wide, singleColumn: false)
        XCTAssertEqual(rows, [["steps"], ["heartRate"], ["energy", "sleep"], ["workouts"], ["hrv"]])
        XCTAssertEqual(rows.flatMap { $0 }, kinds)
        XCTAssertEqual(Layout.rows(visible: kinds, expanded: wide, singleColumn: true), kinds.map { [$0] })
        XCTAssertEqual(Layout.rows(visible: [], expanded: wide, singleColumn: false), [])
    }
}
