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
    func testEdgeSpeedIsContinuousAndBoundedInBothDirections() {
        XCTAssertEqual(Layout.dragScrollVelocity(position: 300, top: 100, bottom: 600), 0)
        XCTAssertEqual(Layout.dragScrollVelocity(position: 100, top: 100, bottom: 600), -620)
        XCTAssertEqual(Layout.dragScrollVelocity(position: 600, top: 100, bottom: 600), 620)
        XCTAssertLessThan(Layout.dragScrollVelocity(position: 120, top: 100, bottom: 600),
                          Layout.dragScrollVelocity(position: 160, top: 100, bottom: 600))
        XCTAssertEqual(Layout.dragScrollVelocity(position: 700, top: 100, bottom: 600), 620)
        XCTAssertEqual(Layout.dragScrollVelocity(position: .nan, top: 100, bottom: 600), 0)
        XCTAssertEqual(Layout.dragScrollVelocity(position: 100, top: 100, bottom: 100), 0)
    }

    func testHoldingDragAtEitherEdgeReachesActualScrollLimitAt60And120Hz() {
        for hz in [60, 120] {
            var y = 700.0
            for _ in 0..<(hz * 3) {
                y = Layout.scrollOffset(current: y, velocity: -620, elapsed: 1 / Double(hz), minimum: -47, maximum: 1500)
            }
            XCTAssertEqual(y, -47)
            for _ in 0..<(hz * 3) {
                y = Layout.scrollOffset(current: y, velocity: 620, elapsed: 1 / Double(hz), minimum: -47, maximum: 1500)
            }
            XCTAssertEqual(y, 1500)
        }
        XCTAssertEqual(Layout.scrollOffset(current: 10, velocity: 100, elapsed: 3, minimum: 0, maximum: 1000), 15)
        XCTAssertEqual(Layout.scrollOffset(current: 0, velocity: 100, elapsed: 0.01, minimum: 0, maximum: -100), 0)
    }

    func testViewportDropCanSelectFirstOrLastTileOutsideGridButNotBesideIt() {
        let order = ["steps", "hrv", "sleep"]
        let frames = ["steps": CGRect(x: 0, y: 0, width: 100, height: 80),
                      "hrv": CGRect(x: 112, y: 0, width: 100, height: 80),
                      "sleep": CGRect(x: 0, y: 92, width: 212, height: 100)]
        func target(_ x: CGFloat, _ y: CGFloat) -> String? {
            Layout.hoveredTile(point: CGPoint(x: x, y: y), frames: frames, visible: order)
        }
        XCTAssertEqual(target(150, -90), "steps")
        XCTAssertEqual(target(80, 500), "sleep")
        XCTAssertEqual(target(130, 40), "hrv")
        XCTAssertEqual(target(50, 91), "sleep")
        XCTAssertNil(target(-20, -90))
        XCTAssertNil(target(250, 500))
    }

    func testReorderDoesNotBounceOnReflowButAllowsAdjacentSwapBack() {
        let slot = CGRect(x: 112, y: 0, width: 100, height: 80)
        let last = CGPoint(x: 125, y: 30)
        XCTAssertTrue(Layout.mayInsert(at: last, after: nil, previousSlot: nil))
        XCTAssertFalse(Layout.mayInsert(at: last, after: last, previousSlot: slot))
        XCTAssertFalse(Layout.mayInsert(at: CGPoint(x: 145, y: 40), after: last, previousSlot: slot))
        XCTAssertTrue(Layout.mayInsert(at: CGPoint(x: 80, y: 34), after: last, previousSlot: slot))
    }

    func testMovingToFirstLastAndAcrossHiddenTilePreservesOtherOrder() {
        let order = ["steps", "hrv", "energy", "sleep"]
        XCTAssertEqual(Layout.orderMoving("sleep", onto: "steps", in: order), ["sleep", "steps", "hrv", "energy"])
        XCTAssertEqual(Layout.orderMoving("steps", onto: "sleep", in: order), ["hrv", "energy", "sleep", "steps"])
        XCTAssertEqual(Layout.orderMoving("steps", onto: "energy", in: order), ["hrv", "energy", "steps", "sleep"])
        XCTAssertEqual(Layout.orderMoving("unknown", onto: "sleep", in: order), order)
        XCTAssertEqual(Layout.orderMoving("hrv", onto: "hrv", in: order), order)
    }
}
