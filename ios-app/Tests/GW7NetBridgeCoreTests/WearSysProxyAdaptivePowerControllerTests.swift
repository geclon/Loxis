#if canImport(CoreBluetooth)
import CoreBluetooth
import Foundation
import XCTest
@testable import WearProxy

final class WearSysProxyAdaptivePowerControllerTests: XCTestCase {
    private let peer = UUID()
    private let allFlags: LinkPowerFlags = [
        .adaptiveControlV1, .rawObservation, .adaptiveBalanced, .adaptiveSleep, .sleepHighLatency
    ]

    private func makeManager() throws -> WearSysProxyManager {
        let suiteName = "test.adaptiveController.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        manager.setLatencyRequestTestingTransport { _, _ in }
        manager.start()
        addTeardownBlock {
            manager.stop()
            _ = manager.snapshotBleStateForTesting()
            defaults.removePersistentDomain(forName: suiteName)
        }
        return manager
    }

    private func frame(
        _ payload: LinkPowerFrame.Payload,
        gear: LinkPowerGear = .activeBurst,
        epoch: UInt32 = 123,
        seq: UInt16
    ) -> LinkPowerFrame {
        LinkPowerFrame(gear: gear, epoch: epoch, seq: seq, payload: payload)
    }

    func testSerialSequenceWrapAroundAcceptsForwardAndRejectsBackward() throws {
        let manager = try makeManager()
        var sent: [LinkPowerFrame] = []
        manager.setAdaptiveTestingTransport { frame, _ in
            sent.append(frame)
            return true
        }

        manager.onBleQueue {
            manager.adaptive.handleAdaptiveFrame(frame(.hello(allFlags), seq: .max), from: peer, central: nil)
            manager.adaptive.handleAdaptiveFrame(
                frame(.intent(.screenOff), gear: .interactiveBalanced, seq: 0),
                from: peer,
                central: nil
            )
            manager.adaptive.handleAdaptiveFrame(
                frame(.intent(.dozeIdle), gear: .dozeSleep, seq: 1),
                from: peer,
                central: nil
            )
            // Duplicate seq 0 must not be treated as forward wrap; it receives .busy.
            manager.adaptive.handleAdaptiveFrame(
                frame(.intent(.screenOn), gear: .activeBurst, seq: 0),
                from: peer,
                central: nil
            )
            // Half-space behind seq=1 (1 &- 0x8001 == 0x8000) is out-of-order and rejected as .busy.
            manager.adaptive.handleAdaptiveFrame(
                frame(.intent(.screenOn), gear: .activeBurst, seq: 0x8001),
                from: peer,
                central: nil
            )
        }

        XCTAssertEqual(sent.count, 5)
        XCTAssertEqual(sent[0].type, .caps)
        XCTAssertEqual(sent[1].payload, .ack(ackedType: .intent, result: .accepted))
        XCTAssertEqual(sent[2].payload, .ack(ackedType: .intent, result: .accepted))
        XCTAssertEqual(sent[3].payload, .ack(ackedType: .intent, result: .busy))
        XCTAssertEqual(sent[4].payload, .ack(ackedType: .intent, result: .busy))
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .dozeSleep)
    }

    func testBoundedAdaptiveNotificationQueueReservesFinalSlotForWake() throws {
        let manager = try makeManager()
        var allowNotify = true
        manager.setAdaptiveTestingTransport { _, _ in allowNotify }

        manager.onBleQueue {
            manager.adaptive.handleAdaptiveFrame(frame(.hello(allFlags), seq: 1), from: peer, central: nil)
            allowNotify = false
            for i in 0..<35 {
                manager.adaptive.sendAdaptiveNotification(
                    .caps(allFlags),
                    epoch: 123,
                    to: peer,
                    central: nil,
                    seq: UInt16(10 + i)
                )
            }
            XCTAssertEqual(manager.adaptive.pendingAdaptiveNotifications.count, 31)
            XCTAssertTrue(manager.adaptive.pendingAdaptiveNotifications.allSatisfy { $0.frame.type == .caps })

            manager.adaptive.sendAdaptiveNotification(.wake(.v1Traffic), epoch: 123, to: peer, central: nil)
            XCTAssertEqual(manager.adaptive.pendingAdaptiveNotifications.count, 32)
            XCTAssertEqual(manager.adaptive.pendingAdaptiveNotifications.last?.frame.type, .wake)

            // Queue is full at 32; additional wake does not exceed capacity.
            manager.adaptive.sendAdaptiveNotification(.wake(.userAction), epoch: 123, to: peer, central: nil)
            XCTAssertEqual(manager.adaptive.pendingAdaptiveNotifications.count, 32)
        }
    }

    func testRollbackSupersedesQueuedNotificationsAndPreservesRollbackOnReset() throws {
        let manager = try makeManager()
        var allowNotify = true
        manager.setAdaptiveTestingTransport { _, _ in allowNotify }

        manager.onBleQueue {
            manager.adaptive.handleAdaptiveFrame(frame(.hello(allFlags), seq: 1), from: peer, central: nil)
            allowNotify = false
            manager.adaptive.sendAdaptiveNotification(.caps(allFlags), epoch: 123, to: peer, central: nil, seq: 2)
            manager.adaptive.sendAdaptiveNotification(.caps(allFlags), epoch: 123, to: peer, central: nil, seq: 3)
            XCTAssertEqual(manager.adaptive.pendingAdaptiveNotifications.count, 2)

            manager.adaptive.sendAdaptiveRollback(to: peer, central: nil)
            manager.adaptive.resetAdaptivePower(preserveRollback: true)

            XCTAssertEqual(manager.adaptive.pendingAdaptiveNotifications.count, 1)
            let queued = manager.adaptive.pendingAdaptiveNotifications.first
            XCTAssertEqual(queued?.isEpochRollback, true)
            XCTAssertEqual(queued?.frame.epoch, 123)
            XCTAssertEqual(queued?.sessionEpoch, 0)
            XCTAssertEqual(queued?.frame.payload, .wake(.rollback))
        }
    }

    func testBurstConfirmationNeedsSuccessfulFastObservation() throws {
        let manager = try makeManager()
        manager.setAdaptiveTestingTransport { _, _ in true }

        manager.onBleQueue {
            manager.adaptive.handleAdaptiveFrame(frame(.hello(allFlags), seq: 1), from: peer, central: nil)

            let slowObs = LinkPowerFrame.Observation(
                source: .onConnectionUpdated, status: 0, intervalUnits: 20, peripheralLatency: 0, timeoutUnits: 400
            )
            manager.adaptive.handleAdaptiveFrame(frame(.obs(slowObs), seq: 2), from: peer, central: nil)
            XCTAssertFalse(manager.adaptive.isBurstLatencyConfirmed)

            let rejectedObs = LinkPowerFrame.Observation(
                source: .onConnectionUpdated, status: 26, intervalUnits: 0, peripheralLatency: 0xFFFF, timeoutUnits: 0
            )
            manager.adaptive.handleAdaptiveFrame(frame(.obs(rejectedObs), seq: 3), from: peer, central: nil)
            XCTAssertFalse(manager.adaptive.isBurstLatencyConfirmed)

            let fastObs = LinkPowerFrame.Observation(
                source: .onConnectionUpdated, status: 0, intervalUnits: 12, peripheralLatency: 0, timeoutUnits: 400
            )
            manager.adaptive.handleAdaptiveFrame(frame(.obs(fastObs), seq: 4), from: peer, central: nil)
            XCTAssertTrue(manager.adaptive.isBurstLatencyConfirmed)
            XCTAssertNil(manager.adaptive.burstLatencyRetry)
        }
    }

    func testShouldClearAdaptiveConnectionOnCentralDisconnect() throws {
        let manager = try makeManager()
        manager.setAdaptiveTestingTransport { _, _ in true }
        let otherPeer = UUID()

        manager.onBleQueue {
            XCTAssertTrue(manager.adaptive.shouldClearAdaptiveConnectionOnCentralDisconnect(subscribedCentralIDs: [peer]))
            manager.adaptive.handleAdaptiveFrame(frame(.hello(allFlags), seq: 1), from: peer, central: nil)
            XCTAssertFalse(manager.adaptive.shouldClearAdaptiveConnectionOnCentralDisconnect(subscribedCentralIDs: [peer]))
            XCTAssertTrue(manager.adaptive.shouldClearAdaptiveConnectionOnCentralDisconnect(subscribedCentralIDs: [otherPeer]))
            XCTAssertTrue(manager.adaptive.shouldClearAdaptiveConnectionOnCentralDisconnect(subscribedCentralIDs: []))
        }
    }

    func testFormatFlagsHexAndDesiredLatencyTierMapping() {
        XCTAssertEqual(WearSysProxyAdaptivePowerController.formatFlagsHex([]), "0x00")
        XCTAssertEqual(WearSysProxyAdaptivePowerController.formatFlagsHex(allFlags), "0x1F")

        XCTAssertEqual(WearSysProxyManager.desiredLatencyTier(for: .activeBurst, sleepHighLatencyEnabled: false), .low)
        XCTAssertEqual(WearSysProxyManager.desiredLatencyTier(for: .activeBurst, sleepHighLatencyEnabled: true), .low)
        XCTAssertEqual(WearSysProxyManager.desiredLatencyTier(for: .interactiveBalanced, sleepHighLatencyEnabled: false), .low)
        XCTAssertEqual(WearSysProxyManager.desiredLatencyTier(for: .interactiveBalanced, sleepHighLatencyEnabled: true), .low)
        XCTAssertEqual(WearSysProxyManager.desiredLatencyTier(for: .dozeSleep, sleepHighLatencyEnabled: false), .medium)
        XCTAssertEqual(WearSysProxyManager.desiredLatencyTier(for: .dozeSleep, sleepHighLatencyEnabled: true), .high)
    }
}
#endif
