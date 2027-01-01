import CoreBluetooth
import XCTest
@testable import WearProxy

final class BurstLatencyRetryTests: XCTestCase {
    private let peer = UUID()
    private let epoch: UInt32 = 123
    private var requests: [WearSysProxyManager.DesiredLatencyTier] = []

    private func makeManager() throws -> WearSysProxyManager {
        let suiteName = "test.burstLatencyRetry.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let manager = WearSysProxyManager(
            userDefaults: defaults, onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in }, onLog: { _ in }
        )
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        manager.setAdaptiveTestingTransport { _, _ in true }
        manager.setKeepAliveResetTestingTransport { _ in
            XCTFail("Adaptive latency updates must never send RESET")
            return true
        }
        manager.setLatencyRequestTestingTransport { [weak self] tier, peer in
            XCTAssertEqual(peer, self?.peer)
            self?.requests.append(tier)
        }
        manager.start()
        addTeardownBlock {
            manager.stop()
            _ = manager.snapshotBleStateForTesting()
            defaults.removePersistentDomain(forName: suiteName)
        }
        send(.hello([.adaptiveControlV1, .rawObservation, .adaptiveBalanced]), to: manager, seq: 1)
        return manager
    }

    private func send(
        _ payload: LinkPowerFrame.Payload, to manager: WearSysProxyManager, seq: UInt16,
        gear: LinkPowerGear = .activeBurst, epoch: UInt32? = nil
    ) {
        let frame = LinkPowerFrame(gear: gear, epoch: epoch ?? self.epoch, seq: seq, payload: payload)
        _ = manager.reportKeepAliveIntervalForTesting(frame.encode(), peerID: peer)
    }

    private func observation(units: UInt16, latency: UInt16 = 0, status: UInt8 = 0) -> LinkPowerFrame.Payload {
        .obs(.init(source: .onConnectionUpdated, status: status, intervalUnits: units,
                   peripheralLatency: latency, timeoutUnits: 400))
    }

    private func exhaustLatencyRetriesOnSlowLink(_ manager: WearSysProxyManager) {
        send(observation(units: 24), to: manager, seq: 2)
        for _ in 0..<3 { manager.runBurstLatencyRetryForTesting() }
    }

    func testRejectedUpdatesDoNotResetAnUnmeasuredLinkAfterWake() throws {
        let manager = try makeManager()
        manager.seedActiveBleStateForTesting(psm: 192)
        let before = manager.snapshotBleStateForTesting()
        let reset = expectation(description: "Rejected updates must keep the current ACL")
        reset.isInverted = true
        manager.setOnAclResetStepForTesting { _, _ in reset.fulfill() }
        send(.intent(.screenOff), to: manager, seq: 2, gear: .interactiveBalanced)
        send(observation(units: 96), to: manager, seq: 3, gear: .interactiveBalanced)
        send(.intent(.screenOn), to: manager, seq: 4)
        for seq in UInt16(5)...7 {
            send(observation(units: 0, status: 26), to: manager, seq: seq)
            manager.runBurstLatencyRetryForTesting()
        }
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
        wait(for: [reset], timeout: 0.35)
        let after = manager.snapshotBleStateForTesting()
        XCTAssertEqual(after.sessionGeneration, before.sessionGeneration)
        XCTAssertEqual(after.publishedPSM, before.publishedPSM)
    }

    func testV1WakesReassertLowLatencyAtFiveSecondsAfterFastRetriesUntilConfirmed() throws {
        let manager = try makeManager()
        XCTAssertEqual(requests, [.low])

        send(observation(units: 24), to: manager, seq: 2)
        send(.intent(.v1Traffic), to: manager, seq: 3)
        XCTAssertEqual(requests, [.low])
        for _ in 0..<2 {
            XCTAssertEqual(manager.pendingBurstLatencyRetryDelayForTesting(), .milliseconds(1_250))
            manager.runBurstLatencyRetryForTesting()
        }
        manager.notifyV1Activity(refreshActiveBurst: true)
        XCTAssertEqual(manager.pendingBurstLatencyRetryDelayForTesting(), .milliseconds(1_250))
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests, [.low, .low, .low, .low])
        XCTAssertEqual(manager.pendingBurstLatencyRetryDelayForTesting(), .seconds(5))

        manager.notifyV1Activity(refreshActiveBurst: true)
        XCTAssertEqual(manager.pendingBurstLatencyRetryDelayForTesting(), .seconds(5))
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests, Array(repeating: .low, count: 5))
        XCTAssertEqual(manager.pendingBurstLatencyRetryDelayForTesting(), .seconds(5))
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests.count, 6)
        XCTAssertNil(manager.pendingBurstLatencyRetryDelayForTesting())

        manager.notifyV1Activity(refreshActiveBurst: true)
        XCTAssertEqual(manager.pendingBurstLatencyRetryDelayForTesting(), .seconds(5))
        send(observation(units: 12, latency: 2), to: manager, seq: 4)
        XCTAssertEqual(manager.pendingBurstLatencyRetryDelayForTesting(), .seconds(5))
        send(observation(units: 12), to: manager, seq: 5)
        XCTAssertNil(manager.pendingBurstLatencyRetryDelayForTesting())
        manager.notifyV1Activity(refreshActiveBurst: true)
        manager.runBurstLatencyRetryForTesting()
        XCTAssertNil(manager.pendingBurstLatencyRetryDelayForTesting())
        XCTAssertEqual(requests.count, 6)
    }

    func testExhaustedLatencyRetriesKeepSlowLinkOpen() throws {
        let manager = try makeManager()
        manager.seedActiveBleStateForTesting(psm: 192)
        let before = manager.snapshotBleStateForTesting()
        let reset = expectation(description: "Slow link must stay connected")
        reset.isInverted = true
        manager.setOnAclResetStepForTesting { _, _ in reset.fulfill() }
        exhaustLatencyRetriesOnSlowLink(manager)
        XCTAssertNil(manager.pendingBurstLatencyRetryDelayForTesting())
        XCTAssertEqual(requests, [.low, .low, .low, .low])
        wait(for: [reset], timeout: 0.35)
        let after = manager.snapshotBleStateForTesting()
        XCTAssertEqual(after.sessionGeneration, before.sessionGeneration)
        XCTAssertEqual(after.publishedPSM, before.publishedPSM)
        XCTAssertEqual(manager.currentBleIntervalMs, 30)
        send(observation(units: 12), to: manager, seq: 3)
        XCTAssertEqual(manager.currentBleIntervalMs, 15)
    }

    func testPhoneCallNotificationWaitsForPendingRollbackAndReset() throws {
        let manager = try makeManager()
        manager.seedActiveBleStateForTesting(psm: 0x42)
        manager.setAclResetDelaysForTesting(teardown: 30, restart: 31)
        var canSendRollback = false
        var canSendReset = false
        var deliveries: [String] = []
        manager.setAdaptiveTestingTransport { frame, _ in
            guard frame.payload == .wake(.rollback) else { return true }
            if canSendRollback { deliveries.append("rollback") }
            return canSendRollback
        }
        manager.setKeepAliveResetTestingTransport { payload in
            if canSendReset { deliveries.append(String(decoding: payload, as: UTF8.self)) }
            return canSendReset
        }
        manager.setPhoneCallTestingTransport { payload in
            deliveries.append(String(decoding: payload, as: UTF8.self))
            return true
        }
        manager.renegotiateWatchCentral15ms()
        XCTAssertTrue(manager.snapshotBleStateForTesting().pendingKeepAliveResetNotify)
        manager.simulatePhoneCallCountForTesting(1)

        manager.simulateSubscribersReadyForTesting()
        XCTAssertTrue(deliveries.isEmpty)

        canSendRollback = true
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(deliveries, ["rollback"])
        XCTAssertTrue(manager.snapshotBleStateForTesting().pendingKeepAliveResetNotify)

        canSendReset = true
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(deliveries, ["rollback", "RESET", "CALL:1"])
        XCTAssertFalse(manager.snapshotBleStateForTesting().pendingKeepAliveResetNotify)
    }

    func testPhoneCallNotificationDoesNotSendDuringDisconnectedAclResetInterval() throws {
        let manager = try makeManager()
        var deliveries: [String] = []
        manager.setPhoneCallTestingTransport { payload in
            deliveries.append(String(decoding: payload, as: UTF8.self))
            return true
        }
        // After the physical teardown, the timer is gone but reset is still in progress.
        manager.onBleQueue {
            manager.acl.isAclResetTeardownInProgress = true
            XCTAssertTrue(manager.acl.isAwaitingAclResetRestart)
        }
        manager.simulatePhoneCallCountForTesting(1)
        manager.simulateSubscribersReadyForTesting()
        XCTAssertTrue(deliveries.isEmpty)
        manager.onBleQueue {
            manager.acl.isAclResetTeardownInProgress = false
        }
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(deliveries, ["CALL:1"])
    }

    func testPeripheralRejectionDoesNotResetConfirmedFastLink() throws {
        let manager = try makeManager()
        let reset = expectation(description: "Confirmed fast link must not reset")
        reset.isInverted = true
        manager.setKeepAliveResetTestingTransport { _ in
            reset.fulfill()
            return true
        }
        send(observation(units: 12), to: manager, seq: 2)
        send(observation(units: 0, status: 26), to: manager, seq: 3)
        XCTAssertNil(manager.pendingBurstLatencyRetryDelayForTesting())
        send(.hello([.adaptiveControlV1, .rawObservation, .adaptiveBalanced]), to: manager, seq: 1, epoch: epoch + 1)
        send(observation(units: 0, status: 26), to: manager, seq: 2, epoch: epoch + 1)
        XCTAssertNil(manager.pendingBurstLatencyRetryDelayForTesting())
        wait(for: [reset], timeout: 0.35)
    }

    func testFailedObservationReassertsUntilFastIntervalAndZeroLatencyAreConfirmed() throws {
        let manager = try makeManager()

        send(observation(units: 0, status: 26), to: manager, seq: 2)
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests, [.low, .low])

        send(observation(units: 12, latency: 2), to: manager, seq: 3)
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests, [.low, .low, .low])

        send(observation(units: 12), to: manager, seq: 4)
        send(observation(units: 24), to: manager, seq: 3)
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests, [.low, .low, .low])

        send(observation(units: 24), to: manager, seq: 5)
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests, [.low, .low, .low, .low])
    }

    func testV1WakeAfterDownshiftRetriesWithoutNewObservation() throws {
        let manager = try makeManager()
        send(observation(units: 12), to: manager, seq: 2)
        XCTAssertNil(manager.pendingBurstLatencyRetryDelayForTesting())

        send(.intent(.screenOff), to: manager, seq: 3, gear: .interactiveBalanced)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .interactiveBalanced)
        manager.notifyV1Activity(refreshActiveBurst: true)

        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
        XCTAssertEqual(manager.pendingBurstLatencyRetryDelayForTesting(), .milliseconds(1_250))
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests, [.low, .low])
    }

    func testDownshiftAndNewEpochCancelPendingBurstReassertion() throws {
        let manager = try makeManager()

        send(observation(units: 24), to: manager, seq: 2)
        send(.intent(.screenOff), to: manager, seq: 3, gear: .interactiveBalanced)
        send(observation(units: 24), to: manager, seq: 4)
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests, [.low])

        send(.intent(.screenOn), to: manager, seq: 5)
        // The last controller observation can already establish slow parameters on upshift.
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests, [.low, .low])

        send(.hello([.adaptiveControlV1, .rawObservation]), to: manager, seq: 1, epoch: epoch + 1)
        manager.runBurstLatencyRetryForTesting()
        XCTAssertEqual(requests, [.low, .low])
    }
}
