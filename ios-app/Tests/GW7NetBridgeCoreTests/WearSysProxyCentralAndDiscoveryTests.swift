#if canImport(CoreBluetooth)
import CoreBluetooth
import Foundation
import XCTest
@testable import WearProxy

final class WearSysProxyCentralAndDiscoveryTests: XCTestCase {
    private func makeManager() throws -> WearSysProxyManager {
        let suiteName = "test.centralDiscovery.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        addTeardownBlock {
            manager.stop()
            _ = manager.snapshotBleStateForTesting()
            defaults.removePersistentDomain(forName: suiteName)
        }
        return manager
    }

    private final class LiveHandle: LivePeerHandle {
        let identifier: UUID
        var state: CBPeripheralState
        init(_ identifier: UUID, _ state: CBPeripheralState) {
            self.identifier = identifier
            self.state = state
        }
    }

    func testWatchFirstAttachmentUsesOnlyLivePeerAndPreservesBridgeState() throws {
        let manager = try makeManager()
        for state in [CBPeripheralState.disconnected, .connecting, .disconnecting, .connected] {
            let peer = UUID(), handle = LiveHandle(peer, state)
            var connects = 0, attachments = 0
            manager.installLivePeerTransportForTesting(.init(session: NSObject(), channelPeer: peer, selectedPeer: peer,
                retrieve: { id in XCTAssertEqual(id, peer); return handle },
                connect: { _ in connects += 1 }, attach: { _ in attachments += 1 }))
            manager.onBleQueue {
                manager.shouldRun = true
                manager.setConnectionState(.active)
                manager.connector.ensureLivePeerAttachment(UUID())
                manager.connector.ensureLivePeerAttachment(peer)
                if state != .connected { manager.connector.ensureLivePeerAttachment(peer) }
                XCTAssertEqual(connects, state == .disconnected ? 1 : 0)
                XCTAssertEqual(attachments, state == .connected ? 1 : 0)
                if state == .disconnecting {
                    handle.state = .disconnected
                    manager.connector.consumeLiveAttachmentCallback(handle, connected: false)
                    manager.connector.fireLivePeerRetryForTesting()
                    XCTAssertEqual(connects, 1)
                }
                if state != .connected {
                    handle.state = .connected
                    XCTAssertTrue(manager.connector.consumeLiveAttachmentCallback(handle, connected: true))
                }
                XCTAssertEqual(attachments, 1)
                XCTAssertEqual(manager.connectionState, .active)
                XCTAssertNil(manager.connector.connectTimeoutTimer)
                XCTAssertNil(manager.gatt.discoveryTimeoutTimer)
            }
        }
    }

    func testMissingLiveHandleRetriesOnlyThreeTimesAndRejectsConflictingSubscriber() throws {
        let manager = try makeManager(), peer = UUID()
        var requests: [UUID] = []
        func transport(selected: UUID) -> WearSysProxyCentralConnector.LivePeerTestingTransport {
            .init(session: NSObject(), channelPeer: peer, selectedPeer: selected,
                  retrieve: { requests.append($0); return nil },
                  connect: { _ in XCTFail("missing handle") }, attach: { _ in XCTFail("missing handle") })
        }
        manager.installLivePeerTransportForTesting(transport(selected: UUID()))
        manager.onBleQueue {
            manager.shouldRun = true
            manager.connector.ensureLivePeerAttachment(peer)
            XCTAssertTrue(requests.isEmpty)
        }
        manager.installLivePeerTransportForTesting(transport(selected: peer))
        manager.onBleQueue {
            manager.connector.ensureLivePeerAttachment(peer)
            for _ in 0..<5 { manager.connector.fireLivePeerRetryForTesting() }
            manager.connector.ensureLivePeerAttachment(peer)
            XCTAssertEqual(requests, Array(repeating: peer, count: 4))
            XCTAssertEqual(WearSysProxyCentralConnector.liveRetryDelays, [2, 5, 15])
        }
    }

    func testDisconnectRecoveryActionMatrix() throws {
        let manager = try makeManager()
        let t0 = Date(timeIntervalSince1970: 5_000)

        manager.onBleQueue {
            manager.shouldRun = false
            XCTAssertEqual(manager.connector.disconnectRecoveryAction(now: t0), .stopIdle)

            manager.shouldRun = true
            XCTAssertEqual(manager.connector.disconnectRecoveryAction(now: t0), .scheduleCentralReconnect)

            _ = manager.acl.beginWatchCentralOnlyWindow(duration: 10, now: t0)
            manager.l2cap.publishedPSM = 0
            XCTAssertEqual(manager.connector.disconnectRecoveryAction(now: t0), .waitForAclResetTeardown)

            manager.l2cap.publishedPSM = 192
            XCTAssertEqual(manager.connector.disconnectRecoveryAction(now: t0), .maintainWatchCentralGraceWindow)

            manager.acl.isAclResetTeardownInProgress = true
            XCTAssertEqual(manager.connector.disconnectRecoveryAction(now: t0), .waitForAclResetTeardown)
        }
    }

    func testConnectTimeoutCooldownExpirationAndClear() throws {
        let manager = try makeManager()
        let peer = UUID()
        let t0 = Date(timeIntervalSince1970: 6_000)

        manager.onBleQueue {
            XCTAssertFalse(manager.connector.isConnectTimedOutRecently(peer, now: t0))
            manager.connector.markConnectTimedOut(peer, now: t0)
            XCTAssertTrue(manager.connector.isConnectTimedOutRecently(peer, now: t0.addingTimeInterval(5.9)))
            XCTAssertFalse(
                manager.connector.isConnectTimedOutRecently(
                    peer,
                    now: t0.addingTimeInterval(WearSysProxyManager.connectTimeoutCooldownSeconds)
                )
            )

            manager.connector.markConnectTimedOut(peer, now: t0)
            manager.connector.clearConnectTimedOut(peer)
            XCTAssertFalse(manager.connector.isConnectTimedOutRecently(peer, now: t0))
        }
    }

    func testDiscoveryEvaluationRetryCapL2capBypassAndReset() throws {
        let manager = try makeManager()
        let otherServices = ["180A", "FD69"]
        let targetUpper = WearSysProxyManager.serviceUUID.uuidString.uppercased()
        let targetLower = targetUpper.lowercased()

        manager.onBleQueue {
            XCTAssertEqual(
                manager.gatt.evaluateDiscoveryAttempt(serviceUUIDStrings: otherServices),
                .retrySpecificService(attempt: 1)
            )
            XCTAssertEqual(
                manager.gatt.evaluateDiscoveryAttempt(serviceUUIDStrings: []),
                .retrySpecificService(attempt: 2)
            )
            XCTAssertEqual(manager.gatt.lastDiscoveredServiceUUIDs, otherServices)
            XCTAssertEqual(
                manager.gatt.evaluateDiscoveryAttempt(serviceUUIDStrings: otherServices),
                .retrySpecificService(attempt: 3)
            )
            XCTAssertEqual(
                manager.gatt.evaluateDiscoveryAttempt(serviceUUIDStrings: otherServices),
                .serviceUnavailable(discoveredServices: otherServices)
            )

            XCTAssertEqual(
                manager.gatt.evaluateDiscoveryAttempt(serviceUUIDStrings: otherServices, isL2capChannelOpen: true),
                .foundTargetService
            )
            XCTAssertEqual(manager.gatt.discoverAttempts, 0)

            _ = manager.gatt.evaluateDiscoveryAttempt(serviceUUIDStrings: otherServices)
            XCTAssertEqual(manager.gatt.discoverAttempts, 1)
            XCTAssertEqual(
                manager.gatt.evaluateDiscoveryAttempt(serviceUUIDStrings: ["180A", targetLower]),
                .foundTargetService
            )
            XCTAssertEqual(manager.gatt.discoverAttempts, 0)
        }
    }

    func testConfigCharacteristicIdentityChangeClearsLastSentProxyConfig() throws {
        let manager = try makeManager()
        let ch1 = WearSysProxyManager.makeKeepAliveCharacteristic()
        let ch2 = WearSysProxyManager.makeKeepAliveCharacteristic()
        let peer = UUID()

        manager.onBleQueue {
            manager.gatt.configCharacteristic = ch1
            manager.gatt.lastSentProxyConfig = (peerId: peer, psm: 192, changeId: 12)
            manager.gatt.lastProxyConfigWriteAt = 42.0

            // Re-assigning the exact same instance preserves cached ProxyConfig state.
            manager.gatt.configCharacteristic = ch1
            XCTAssertEqual(manager.gatt.lastSentProxyConfig?.psm, 192)
            XCTAssertEqual(manager.gatt.lastProxyConfigWriteAt, 42.0)

            // Assigning a different characteristic instance invalidates cached ProxyConfig state.
            manager.gatt.configCharacteristic = ch2
            XCTAssertNil(manager.gatt.lastSentProxyConfig)
            XCTAssertEqual(manager.gatt.lastProxyConfigWriteAt, 0)
        }
    }

    func testManagerDeallocatesCleanlyWithoutRetainCyclesAfterStartAndStop() throws {
        let suiteName = "test.dealloc.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let stopped = expectation(description: "manager stopped")
        weak var weakManager: WearSysProxyManager?

        autoreleasepool {
            let manager = WearSysProxyManager(
                userDefaults: defaults,
                onStateChange: { _, _, text in
                    if text == WearSysProxyManager.stoppedStatusSentinel {
                        stopped.fulfill()
                    }
                },
                onMetrics: { _, _, _, _ in },
                onLog: { _ in }
            )
            weakManager = manager
            manager.setSimulatedCentralStateForTesting(.poweredOn)
            manager.setSimulatedPeripheralStateForTesting(.poweredOn)
            manager.setAdaptiveTestingTransport { _, _ in true }
            manager.start()

            let peer = UUID()
            let hello = LinkPowerFrame(
                gear: .activeBurst,
                epoch: 88,
                seq: 1,
                payload: .hello([.adaptiveControlV1, .rawObservation, .adaptiveBalanced])
            )
            _ = manager.reportKeepAliveIntervalForTesting(hello.encode(), peerID: peer)
            manager.stop()
        }

        wait(for: [stopped], timeout: 2.0)
        let deallocated = XCTNSPredicateExpectation(
            predicate: NSPredicate { _, _ in weakManager == nil },
            object: nil
        )
        wait(for: [deallocated], timeout: 2.0)
    }
}
#endif
