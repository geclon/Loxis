#if canImport(CoreBluetooth)
import CoreBluetooth
import Foundation
import XCTest
@testable import WearProxy

final class WearSysProxyAclRenegotiationControllerTests: XCTestCase {
    private func makeManager() throws -> WearSysProxyManager {
        let suiteName = "test.aclRenegotiation.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        manager.start()
        addTeardownBlock {
            manager.stop()
            _ = manager.snapshotBleStateForTesting()
            defaults.removePersistentDomain(forName: suiteName)
        }
        return manager
    }

    func testWatchCentralOnlyWindowTimingAndTeardownPredicate() throws {
        let manager = try makeManager()
        let t0 = Date(timeIntervalSince1970: 2_000)

        manager.onBleQueue {
            XCTAssertFalse(manager.acl.isWatchCentralOnlyWindowActive(now: t0))
            XCTAssertFalse(manager.acl.shouldBypassCentralSearchForWatchCentral(now: t0))
            XCTAssertFalse(manager.acl.isAclResetTeardownWindowActive(now: t0))

            let deadline = manager.acl.beginWatchCentralOnlyWindow(duration: 10, now: t0)
            XCTAssertEqual(deadline.timeIntervalSince1970, 2_010, accuracy: 0.001)
            XCTAssertEqual(manager.acl.remainingWatchCentralOnlySeconds(now: t0.addingTimeInterval(3.5)), 6.5, accuracy: 0.001)
            XCTAssertTrue(manager.acl.isWatchCentralOnlyWindowActive(now: t0.addingTimeInterval(3.5)))
            XCTAssertTrue(manager.acl.shouldBypassCentralSearchForWatchCentral(now: t0.addingTimeInterval(3.5)))

            // With publishedPSM == 0 inside window, teardown guard stays active.
            manager.l2cap.publishedPSM = 0
            XCTAssertTrue(manager.acl.isAclResetTeardownWindowActive(now: t0.addingTimeInterval(3.5)))

            // Once L2CAP PSM is published, teardown window closes while Watch-Central grace remains.
            manager.l2cap.publishedPSM = 192
            XCTAssertFalse(manager.acl.isAclResetTeardownWindowActive(now: t0.addingTimeInterval(3.5)))

            manager.acl.clearWatchCentralOnlyWindow()
            XCTAssertEqual(manager.acl.remainingWatchCentralOnlySeconds(now: t0), 0, accuracy: 0.001)
            XCTAssertFalse(manager.acl.isWatchCentralOnlyWindowActive(now: t0))
        }
    }

    func testPostTeardownBufferedHelloAndIntervalReplayInExactOrder() throws {
        let manager = try makeManager()
        let peer = UUID()
        var sentFrames: [LinkPowerFrame] = []
        var intervalDuringCaps: [Int?] = []
        manager.setAdaptiveTestingTransport { frame, id in
            XCTAssertEqual(id, peer)
            sentFrames.append(frame)
            intervalDuringCaps.append(manager.keepAlive.currentBleIntervalMs)
            return true
        }
        manager.seedActiveBleStateForTesting(psm: 0x42)

        let flags: LinkPowerFlags = [.adaptiveControlV1, .rawObservation, .adaptiveBalanced]
        let hello = LinkPowerFrame(gear: .activeBurst, epoch: 77, seq: 1, payload: .hello(flags))

        manager.onBleQueue {
            manager.acl.isAclResetTeardownInProgress = true
            manager.acl.aclResetTeardownTimer = nil
            XCTAssertTrue(manager.acl.isAwaitingAclResetRestart)

            XCTAssertNil(manager.keepAlive.handleKeepAliveIntervalWriteData(hello.encode(), peerID: peer))
            XCTAssertEqual(manager.keepAlive.handleKeepAliveIntervalWriteData(Data("15".utf8), peerID: peer), 15)
            XCTAssertNil(manager.keepAlive.currentBleIntervalMs)
            XCTAssertTrue(sentFrames.isEmpty)

            manager.acl.performAclResetRestartStep()

            XCTAssertFalse(manager.acl.isAclResetTeardownInProgress)
            XCTAssertNil(manager.acl.pendingHelloAfterTeardown)
            XCTAssertNil(manager.acl.pendingIntervalDataAfterTeardown)
            XCTAssertEqual(sentFrames.map(\.payload), [.caps(flags)])
            XCTAssertEqual(intervalDuringCaps, [nil])
            XCTAssertEqual(manager.keepAlive.currentBleIntervalMs, 15)
        }
    }
}
#endif
