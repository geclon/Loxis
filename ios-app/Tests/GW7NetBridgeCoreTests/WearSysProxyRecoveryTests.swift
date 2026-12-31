#if canImport(CoreBluetooth)
import CoreBluetooth
import Foundation
import XCTest
@testable import WearProxy

final class WearSysProxyRecoveryTests: XCTestCase {
    private static let callbackError = NSError(domain: "test.sysProxyRecovery", code: 1)

    private func makeManager(onLog: @escaping (String) -> Void = { _ in }) throws -> WearSysProxyManager {
        let suiteName = "test.sysProxyRecovery.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: onLog
        )
        manager.onBleQueue {
            manager.shouldRun = true
            manager.gatt.watchPeripheralIDForTesting = UUID()
            manager.gatt.watchPeripheralConnectedForTesting = true
        }
        addTeardownBlock {
            manager.stop()
            manager.onBleQueue {}
            defaults.removePersistentDomain(forName: suiteName)
        }
        return manager
    }

    func testLiveAttachmentFencesResetStopGenerationAndEncryptionFailure() throws {
        final class Handle: LivePeerHandle {
            let identifier: UUID
            var state: CBPeripheralState = .disconnected
            init(_ peer: UUID) { identifier = peer }
        }
        let manager = try makeManager()
        let peer = UUID()
        let old = Handle(peer), fresh = Handle(peer)
        var connects = 0, attachments = 0
        func transport(_ handle: Handle) -> WearSysProxyCentralConnector.LivePeerTestingTransport {
            .init(session: NSObject(), channelPeer: peer, selectedPeer: peer,
                  retrieve: { _ in handle }, connect: { _ in connects += 1 }, attach: { _ in attachments += 1 })
        }
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.installLivePeerTransportForTesting(transport(old))
        manager.onBleQueue { manager.connector.ensureLivePeerAttachment(peer) }
        XCTAssertEqual(connects, 1)
        manager.simulateCentralBluetoothStateForTesting(.resetting)
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.installLivePeerTransportForTesting(transport(fresh))
        manager.onBleQueue {
            manager.connector.ensureLivePeerAttachment(peer)
            old.state = .connected
            manager.connector.consumeLiveAttachmentCallback(old, connected: true)
            XCTAssertEqual(attachments, 0)
            manager.connector.consumeLiveAttachmentCallback(fresh, connected: false,
                error: NSError(domain: CBATTErrorDomain, code: 0x0f))
            manager.connector.fireLivePeerRetryForTesting()
            manager.connector.ensureLivePeerAttachment(peer)
            XCTAssertEqual(connects, 2)
        }
        manager.stop()
        manager.onBleQueue {
            manager.connector.fireLivePeerRetryForTesting()
            manager.connector.ensureLivePeerAttachment(peer)
            XCTAssertEqual(connects, 2)
            XCTAssertEqual(attachments, 0)
        }
        let restarted = Handle(peer)
        manager.installLivePeerTransportForTesting(transport(restarted))
        manager.onBleQueue {
            manager.shouldRun = true
            manager.isStoppedByUser = false
            manager.sessionGeneration &+= 1
            manager.connector.ensureLivePeerAttachment(peer)
            fresh.state = .connected
            manager.connector.consumeLiveAttachmentCallback(fresh, connected: true)
            XCTAssertEqual(attachments, 0)
            restarted.state = .connected
            manager.connector.consumeLiveAttachmentCallback(restarted, connected: true)
            XCTAssertEqual(attachments, 1)
        }
    }

    func testInternetOffKeepsControlsButRejectsProxyAndStaleCallbacks() throws {
        let manager = try makeManager()
        let keepAlive = WearSysProxyManager.makeKeepAliveService()
        manager.seedActiveBleStateForTesting(psm: 192, keepAliveService: keepAlive)
        manager.onBleQueue {
            var published = 0
            var removed: [CBL2CAPPSM] = []
            manager.l2cap.publishL2capForTesting = { published += 1 }
            manager.l2cap.unpublishL2capForTesting = { removed.append($0) }
            manager.gatt.proxyConfigWriteForTesting = { _, _ in XCTFail("no proxy configuration while off") }
            manager.setDiagnostic(BridgeDiagnosticMapper.diagnostic(for: .l2capChannelClosed))
            XCTAssertTrue(manager.proxyInternetEnabled) // Existing installs default to the full bridge.
            manager.applyProxyInternetEnabled(false)
            XCTAssertTrue(manager.shouldRun)
            XCTAssertFalse(manager.isStoppedByUser)
            XCTAssertTrue(manager.keepAlive.keepAliveService === keepAlive)
            XCTAssertTrue(manager.keepAlive.isKeepAliveServiceAdded)
            XCTAssertNil(manager.currentDiagnostic)
            #if os(iOS)
            XCTAssertTrue(manager.featureChannel.canUseLink())
            #endif
            manager.l2cap.publishL2CAP()
            manager.gatt.sendProxyConfigIfReady()
            manager.gatt.sendProxyConfig()
            manager.gatt.retryProxyConfigOnBleQueue()
            manager.simulateL2capCloseForTesting(aclConnected: true)
            manager.simulateL2capPublicationForTesting(psm: 193)
            XCTAssertEqual(manager.l2cap.disposition(for: 192), .reject)
            XCTAssertEqual(manager.l2cap.disposition(for: 193), .reject)
            XCTAssertEqual(removed, [192, 193])
            XCTAssertEqual(published, 0)
            XCTAssertNil(manager.l2cap.pathMonitor)
            XCTAssertNil(manager.gatt.l2capRetryTimer)
            XCTAssertNil(manager.currentDiagnostic)

            manager.gatt.proxyConfigWriteForTesting = nil
            manager.applyProxyInternetEnabled(true)
            XCTAssertEqual(published, 1)
            manager.simulateL2capPublicationForTesting(psm: 194)
            XCTAssertEqual(manager.l2cap.disposition(for: 194), .accept)
            XCTAssertTrue(manager.keepAlive.keepAliveService === keepAlive)
        }
    }

    func testOffOnDuringOutstandingPublishDropsOldListenerAndDoesNotOverlap() throws {
        let manager = try makeManager()
        manager.onBleQueue {
            var count = 0
            var removed: [CBL2CAPPSM] = []
            manager.l2cap.publishL2capForTesting = { count += 1 }
            manager.l2cap.unpublishL2capForTesting = { removed.append($0) }
            manager.l2cap.publishL2CAP()
            manager.applyProxyInternetEnabled(false)
            manager.applyProxyInternetEnabled(true)
            XCTAssertEqual(count, 1)
            manager.simulateL2capPublicationForTesting(psm: 200)
            XCTAssertEqual(removed, [200])
            XCTAssertEqual(count, 2)
            XCTAssertEqual(manager.l2cap.disposition(for: 200), .reject)
            manager.simulateL2capPublicationForTesting(psm: 201)
            XCTAssertEqual(manager.l2cap.disposition(for: 201), .accept)
        }
    }

    func testInternetPreferenceAfterStopDoesNotStartBridgeAndRestoresOnLaunch() throws {
        let manager = try makeManager()
        manager.stop()
        manager.setProxyInternetEnabled(false)
        manager.onBleQueue {
            XCTAssertFalse(manager.shouldRun)
            XCTAssertTrue(manager.isStoppedByUser)
            XCTAssertFalse(manager.proxyInternetEnabled)
            let restored = WearSysProxyManager(userDefaults: manager.userDefaults,
                onStateChange: { _, _, _ in }, onMetrics: { _, _, _, _ in }, onLog: { _ in })
            XCTAssertFalse(restored.proxyInternetEnabled)
            XCTAssertFalse(restored.shouldRun)
            var count = 0
            manager.l2cap.publishL2capForTesting = { count += 1 }
            manager.applyProxyInternetEnabled(true)
            XCTAssertEqual(count, 0)
            XCTAssertFalse(manager.shouldRun)
        }
    }

    func testProxyConfigReadyWithNoPSMPublishesOnce() throws {
        let manager = try makeManager()
        manager.onBleQueue {
            var publishCount = 0
            manager.l2cap.publishL2capForTesting = { publishCount += 1 }
            manager.gatt.proxyConfigWriteForTesting = { _, _ in XCTFail("ProxyConfig needs a PSM") }

            manager.gatt.sendProxyConfigIfReady()
            manager.gatt.sendProxyConfigIfReady()

            XCTAssertEqual(publishCount, 1)
            XCTAssertTrue(manager.l2cap.isPublishingL2CAP)
            XCTAssertNotNil(manager.l2cap.l2capPublishTimeoutTimer)
            XCTAssertNil(manager.gatt.l2capRetryTimer)
        }
    }

    func testPublicationTimeoutDoesNotOverlapAnOutstandingRequest() throws {
        let manager = try makeManager()
        let checked = expectation(description: "A late callback can complete the only outstanding publication")
        manager.onBleQueue {
            var publishCount = 0
            manager.l2cap.l2capPublishTimeoutForTesting = 0.01
            manager.l2cap.publishL2capForTesting = { publishCount += 1 }
            manager.l2cap.publishL2CAP()
            manager.bleQueue.asyncAfter(deadline: .now() + 0.1) {
                XCTAssertNil(manager.l2cap.l2capPublishTimeoutTimer)
                XCTAssertTrue(manager.l2cap.isPublishingL2CAP)
                manager.l2cap.publishL2CAP()
                XCTAssertEqual(publishCount, 1)

                manager.simulateL2capPublicationForTesting(psm: 192)
                XCTAssertEqual(manager.l2cap.publishedPSM, 192)
                XCTAssertFalse(manager.l2cap.isPublishingL2CAP)
                XCTAssertNil(manager.l2cap.l2capPublishRetryTimer)
                checked.fulfill()
            }
        }
        wait(for: [checked], timeout: 2)
    }

    func testPublishErrorSchedulesRetry() throws {
        let manager = try makeManager()
        let published = expectation(description: "L2CAP publishes after callback error")
        manager.onBleQueue {
            var publishCount = 0
            manager.l2cap.l2capPublishRetryDelaysForTesting = [0.01]
            manager.l2cap.publishL2capForTesting = { [weak manager] in
                guard let manager else { return }
                publishCount += 1
                if publishCount == 2 {
                    manager.simulateL2capPublicationForTesting(psm: 192)
                    published.fulfill()
                }
            }

            manager.l2cap.publishL2CAP()
            manager.simulateL2capPublicationForTesting(psm: 0, error: Self.callbackError)

            XCTAssertEqual(manager.l2cap.publishedPSM, 0)
            XCTAssertFalse(manager.l2cap.isPublishingL2CAP)
            XCTAssertNil(manager.l2cap.l2capPublishTimeoutTimer)
            XCTAssertNotNil(manager.l2cap.l2capPublishRetryTimer)
        }
        wait(for: [published], timeout: 2)
        XCTAssertEqual(manager.onBleQueue { manager.l2cap.publishedPSM }, 192)
    }

    func testPeripheralRefreshIsConsumedOncePerPowerCycle() throws {
        let manager = try makeManager()
        manager.onBleQueue {
            let peripheral = manager.keepAlive
            peripheral.recordPeripheralBluetoothPowerLoss()
            XCTAssertFalse(peripheral.consumePeripheralRefreshOnPowerOn())
            for _ in 0..<2 {
                peripheral.recordPeripheralBluetoothPowerLoss()
                peripheral.recordPeripheralBluetoothPowerLoss()
                XCTAssertTrue(peripheral.peripheralRefreshPending)
                XCTAssertTrue(peripheral.consumePeripheralRefreshOnPowerOn())
                XCTAssertFalse(peripheral.peripheralRefreshPending)
                XCTAssertFalse(peripheral.consumePeripheralRefreshOnPowerOn())
            }
        }
    }

    private func suspendRegistration(_ manager: WearSysProxyManager, centralFirst: Bool)
        throws -> (service: CBMutableService, notify: CBMutableCharacteristic, interval: CBMutableCharacteristic) {
        let service = WearSysProxyManager.makeKeepAliveService()
        let notify = try XCTUnwrap(service.characteristics?.first {
            $0.uuid == WearSysProxyManager.keepAliveCharUUID
        } as? CBMutableCharacteristic)
        let interval = try XCTUnwrap(service.characteristics?.first {
            $0.uuid == WearSysProxyManager.keepAliveIntervalCharUUID
        } as? CBMutableCharacteristic)
        manager.seedActiveBleStateForTesting(psm: 192, keepAliveCharacteristic: notify,
            keepAliveIntervalCharacteristic: interval, keepAliveService: service)
        manager.onBleQueue {
            XCTAssertFalse(manager.keepAlive.consumePeripheralRefreshOnPowerOn())
        }
        if centralFirst { manager.simulateCentralBluetoothStateForTesting(.poweredOff) }
        manager.onBleQueue {
            manager.keepAlive.recordPeripheralBluetoothPowerLoss()
            manager.keepAlive.handlePeripheralManagerUnavailable(preserveRegistration: true)
        }
        if !centralFirst { manager.simulateCentralBluetoothStateForTesting(.poweredOff) }
        manager.onBleQueue {
            XCTAssertTrue(manager.keepAlive.peripheralRefreshPending)
            XCTAssertFalse(manager.keepAlive.isKeepAliveServiceAdded)
            XCTAssertNil(manager.keepAlive.keepAliveCharacteristic)
            XCTAssertEqual(manager.l2cap.publishedPSM, 0)
        }
        return (service, notify, interval)
    }

    private let hello = LinkPowerFrame(gear: .activeBurst, epoch: 123, seq: 1,
                                       payload: .hello([.adaptiveControlV1])).encode()

    func testEarlyKeepAliveResumesSameRegistrationAndListener() throws {
        for centralFirst in [true, false] {
            let manager = try makeManager()
            let registration = try suspendRegistration(manager, centralFirst: centralFirst)
            let peer = UUID()
            var published = 0
            var delivered = 0
            manager.setAdaptiveTestingTransport { [weak manager] frame, id in
                guard manager?.keepAlive.isKeepAliveServiceAdded == true else { return false }
                XCTAssertEqual(frame.type, .caps)
                XCTAssertEqual(id, peer)
                delivered += 1
                return true
            }
            manager.onBleQueue {
                let link = manager.keepAlive
                manager.l2cap.publishL2capForTesting = { published += 1 }
                link.handleKeepAliveIntervalWriteData(hello, peerID: peer)
                manager.l2cap.publishL2CAP()
                XCTAssertEqual(published, 0)
                XCTAssertFalse(link.consumePeripheralRefreshOnPowerOn(featureRegistrationValid: true))
                XCTAssertTrue(link.isKeepAliveServiceAdded)
                XCTAssertFalse(link.isKeepAliveServiceAdding)
                XCTAssertTrue(link.keepAliveService === registration.service)
                XCTAssertTrue(link.keepAliveCharacteristic === registration.notify)
                XCTAssertTrue(link.keepAliveIntervalCharacteristic === registration.interval)
                XCTAssertEqual(delivered, 1)
                manager.l2cap.publishL2CAP()
                manager.l2cap.publishL2CAP()
                XCTAssertEqual(published, 0)
                XCTAssertEqual(manager.l2cap.publishedPSM, 192)
                manager.l2cap.bluetoothUnavailable()
            }
        }
    }

    func testPoweredOnBeforeHelloKeepsBothCharacteristicsAcrossRepeatedCycles() throws {
        for centralFirst in [true, false] {
            let manager = try makeManager()
            let registration = try suspendRegistration(manager, centralFirst: centralFirst)
            var published = 0
            var delivered = 0
            manager.setAdaptiveTestingTransport { frame, _ in
                XCTAssertEqual(frame.type, .caps)
                delivered += 1
                return true
            }
            manager.onBleQueue {
                let link = manager.keepAlive
                let originalChangeID = manager.changeId
                manager.l2cap.publishL2capForTesting = { published += 1 }
                for cycle in 1...3 {
                    if cycle > 1 {
                        link.recordPeripheralBluetoothPowerLoss()
                        link.handlePeripheralManagerUnavailable(preserveRegistration: true)
                    }
                    manager.l2cap.publishL2CAP()
                    XCTAssertEqual(published, 0)
                    XCTAssertEqual(manager.l2cap.disposition(for: 192), .hold)
                    XCTAssertEqual(manager.l2cap.disposition(for: 193), .reject)
                    XCTAssertEqual(manager.l2cap.disposition(for: 0), .reject)
                    XCTAssertFalse(link.consumePeripheralRefreshOnPowerOn(featureRegistrationValid: true))
                    XCTAssertFalse(link.peripheralRefreshPending)
                    XCTAssertTrue(link.isKeepAliveServiceAdded)
                    XCTAssertFalse(link.isKeepAliveServiceAdding)
                    XCTAssertTrue(link.keepAliveService === registration.service)
                    XCTAssertTrue(link.keepAliveCharacteristic === registration.notify)
                    XCTAssertTrue(link.keepAliveIntervalCharacteristic === registration.interval)
                    XCTAssertFalse(manager.adaptive.isAdaptiveEpochActive)
                    manager.l2cap.publishL2CAP()
                    manager.l2cap.publishL2CAP()
                    XCTAssertEqual(published, 0)
                    XCTAssertEqual(manager.l2cap.publishedPSM, 192)
                    XCTAssertEqual(manager.changeId, originalChangeID)
                    XCTAssertEqual(manager.l2cap.disposition(for: 192), .accept)
                    XCTAssertEqual(manager.l2cap.disposition(for: 193), .reject)
                    XCTAssertEqual(delivered, cycle - 1)
                    link.handleKeepAliveIntervalWriteData(hello, peerID: UUID())
                    XCTAssertEqual(delivered, cycle)
                }
                manager.l2cap.bluetoothUnavailable()
            }
        }
    }

    func testRecoveryFallsBackWithoutValidLocalRegistration() throws {
        enum Scenario: CaseIterable {
            case replacedNotify, missingInterval, invalidFeature, resetting, stopped, stopAndRestart
        }
        for scenario in Scenario.allCases {
            let manager = try makeManager()
            let registration = try suspendRegistration(manager, centralFirst: true)
            manager.onBleQueue {
                let link = manager.keepAlive
                if scenario == .replacedNotify {
                    registration.service.characteristics = [
                        WearSysProxyManager.makeKeepAliveCharacteristic(), registration.interval
                    ]
                }
                if scenario == .missingInterval { registration.service.characteristics = [registration.notify] }
                if scenario == .resetting { link.handlePeripheralManagerUnavailable() }
                if scenario == .stopped { manager.shouldRun = false }
                if scenario == .stopAndRestart { link.teardownPeripheralServerIfNeeded() }
                XCTAssertTrue(link.consumePeripheralRefreshOnPowerOn(featureRegistrationValid: scenario != .invalidFeature),
                              "\(scenario)")
                XCTAssertFalse(link.isKeepAliveServiceAdded)
                XCTAssertNil(link.keepAliveService)
                XCTAssertFalse(link.peripheralRefreshPending)
                XCTAssertEqual(manager.l2cap.disposition(for: 192), .reject)
            }
        }
    }

    func testRetainedListenerIsReplacedOnlyOnceWithinExistingRetryBudget() throws {
        let exhausted = expectation(description: "Original watchdog budget exhausted")
        let manager = try makeManager { message in
            if message.contains("after ProxyConfig retries") { exhausted.fulfill() }
        }
        _ = try suspendRegistration(manager, centralFirst: true)
        var events: [String] = []
        manager.onBleQueue {
            let changeID = manager.changeId
            manager.gatt.l2capRetryDelaysForTesting = [0.02, 0.02, 0.02]
            manager.gatt.proxyConfigWriteForTesting = { psm, id in
                events.append("write \(psm) +\(id - changeID)")
            }
            manager.l2cap.unpublishL2capForTesting = { events.append("remove \($0)") }
            manager.l2cap.publishL2capForTesting = { [weak manager] in
                events.append("publish")
                manager?.simulateL2capPublicationForTesting(psm: 193)
            }
            XCTAssertFalse(manager.keepAlive.consumePeripheralRefreshOnPowerOn(featureRegistrationValid: true))
            manager.gatt.sendProxyConfigIfReady()
            XCTAssertEqual(events, ["write 192 +0"])
        }
        wait(for: [exhausted], timeout: 2)
        manager.onBleQueue {
            XCTAssertEqual(events, ["write 192 +0", "write 192 +1", "remove 192", "publish", "write 193 +2"])
            XCTAssertEqual(manager.gatt.l2capRetryAttempt, 2)
            XCTAssertNil(manager.gatt.l2capRetryTimer)
            XCTAssertEqual(manager.l2cap.disposition(for: 192), .reject)
            XCTAssertEqual(manager.l2cap.disposition(for: 193), .accept)
            XCTAssertFalse(manager.l2cap.replaceUnconfirmedListenerIfNeeded())
            manager.l2cap.unpublishL2capForTesting = { _ in }
        }
    }

    func testLatePublicationDoesNotRemoveTheSuspendedListener() throws {
        let manager = try makeManager()
        _ = try suspendRegistration(manager, centralFirst: true)
        manager.onBleQueue {
            var removed: [CBL2CAPPSM] = []
            manager.l2cap.unpublishL2capForTesting = { removed.append($0) }
            manager.simulateL2capPublicationForTesting(psm: 192)
            manager.simulateL2capPublicationForTesting(psm: 193)
            XCTAssertEqual(removed, [193])
            XCTAssertEqual(manager.l2cap.disposition(for: 192), .hold)
            XCTAssertFalse(manager.keepAlive.consumePeripheralRefreshOnPowerOn(featureRegistrationValid: true))
            XCTAssertEqual(manager.l2cap.disposition(for: 192), .accept)
        }
    }

    func testResetOrStopRejectsSuspendedListener() throws {
        for stop in [true, false] {
            let manager = try makeManager()
            _ = try suspendRegistration(manager, centralFirst: false)
            manager.onBleQueue {
                XCTAssertEqual(manager.l2cap.disposition(for: 192), .hold)
                if stop {
                    manager.keepAlive.teardownPeripheralServerIfNeeded()
                } else {
                    manager.keepAlive.handlePeripheralManagerUnavailable()
                }
                XCTAssertEqual(manager.l2cap.disposition(for: 192), .reject)
                XCTAssertTrue(manager.keepAlive.consumePeripheralRefreshOnPowerOn(featureRegistrationValid: true))
                XCTAssertEqual(manager.l2cap.publishedPSM, 0)
            }
        }
    }

    func testPowerCyclePublishesOnceWithoutDrainingTheOldPSM() throws {
        for state in [CBManagerState.poweredOff, .resetting] {
            let manager = try makeManager()
            var events: [String] = []
            manager.onBleQueue {
                manager.l2cap.publishedPSM = 192
                manager.l2cap.unpublishL2capForTesting = { events.append("remove \($0)") }
                manager.l2cap.publishL2capForTesting = { events.append("publish") }
            }
            manager.simulateCentralBluetoothStateForTesting(state)
            manager.simulatePeripheralBluetoothUnavailableForTesting()
            manager.onBleQueue {
                XCTAssertEqual(manager.l2cap.publishedPSM, 0)
                manager.connector.simulatedCentralStateForTesting = .poweredOn
                manager.l2cap.publishL2CAP()
                manager.l2cap.publishL2CAP()
                XCTAssertEqual(events, ["publish"])
                manager.simulateL2capPublicationForTesting(psm: 192)
                XCTAssertEqual(manager.l2cap.publishedPSM, 192)
            }
        }
    }

    func testRepeatedDiscoveryDoesNotRestartProxyDuringNativeConnect() throws {
        let manager = try makeManager()
        var writes = 0
        manager.onBleQueue {
            manager.l2cap.publishedPSM = 192
            manager.gatt.proxyConfigWriteForTesting = { _, _ in writes += 1 }
            manager.gatt.sendProxyConfigIfReady()
            manager.gatt.lastProxyConfigWriteAt = ProcessInfo.processInfo.systemUptime - 3
            manager.gatt.sendProxyConfigIfReady()
            XCTAssertEqual(writes, 1)
            XCTAssertGreaterThan(WearSysProxyGattProxyConfigController.l2capRetryDelaysSeconds[0] * 0.9, 5)
            manager.gatt.stopL2capRetryTimer()
            manager.l2cap.unpublishL2capForTesting = { _ in }
        }
    }

    func testWatchdogStopsAfterTwoRetriesOnTheSamePSM() throws {
        let exhausted = expectation(description: "L2CAP retry budget exhausted")
        let manager = try makeManager { message in
            if message.contains("after ProxyConfig retries") { exhausted.fulfill() }
        }
        var changeIDs: [Int] = []
        manager.onBleQueue {
            manager.l2cap.publishedPSM = 192
            manager.gatt.l2capRetryDelaysForTesting = [0.01, 0.01, 0.01]
            manager.gatt.proxyConfigWriteForTesting = { psm, changeID in
                XCTAssertEqual(psm, 192)
                changeIDs.append(changeID)
            }
            manager.l2cap.unpublishL2capForTesting = { _ in XCTFail("Watchdog must keep the current PSM") }
            manager.l2cap.publishL2capForTesting = { XCTFail("Watchdog must keep the current PSM") }
            manager.gatt.peripheralReconnectForTesting = { XCTFail("Watchdog must keep the live BLE connection") }
            manager.gatt.sendProxyConfigIfReady()
        }
        wait(for: [exhausted], timeout: 2)
        manager.onBleQueue {
            XCTAssertEqual(zip(changeIDs, changeIDs.dropFirst()).map { $0.1 - $0.0 }, [1, 1])
            XCTAssertEqual(manager.gatt.l2capRetryAttempt, 2)
            XCTAssertNil(manager.gatt.l2capRetryTimer)
            manager.gatt.retryProxyConfigOnBleQueue()
            XCTAssertEqual(changeIDs.count, 3)
            XCTAssertEqual(manager.l2cap.publishedPSM, 192)
            manager.l2cap.unpublishL2capForTesting = { _ in }
        }
    }

    func testL2capOpenErrorKeepsPSMAndArmsWatchdog() throws {
        let manager = try makeManager()
        manager.onBleQueue {
            manager.l2cap.publishedPSM = 192
            manager.l2cap.unpublishL2capForTesting = { _ in XCTFail("Open error must keep the current PSM") }
            manager.l2cap.publishL2capForTesting = { XCTFail("Open error must keep the current PSM") }

            manager.l2cap.handleL2capOpen(nil, error: Self.callbackError)

            XCTAssertEqual(manager.l2cap.publishedPSM, 192)
            XCTAssertNotNil(manager.gatt.l2capRetryTimer)
            manager.l2cap.unpublishL2capForTesting = { _ in }
        }
    }

    func testDisconnectedWatchDuringL2capWaitSchedulesReconnect() throws {
        let manager = try makeManager()
        let reconnected = expectation(description: "Watch reconnect after disconnect")
        manager.onBleQueue {
            manager.l2cap.publishedPSM = 192
            manager.gatt.watchPeripheralConnectedForTesting = false
            manager.gatt.l2capRetryAttempt = 2
            manager.gatt.l2capRetryDelaysForTesting = [0.01]
            manager.gatt.peripheralReconnectForTesting = { reconnected.fulfill() }
            manager.gatt.startL2capRetryTimer()
        }
        wait(for: [reconnected], timeout: 2)
        manager.onBleQueue {
            XCTAssertNil(manager.gatt.l2capRetryTimer)
        }
    }

    func testDedupedProxyConfigRearmsMissingWatchdog() throws {
        let manager = try makeManager()
        manager.onBleQueue {
            var writeCount = 0
            manager.l2cap.publishedPSM = 192
            manager.gatt.proxyConfigWriteForTesting = { _, _ in writeCount += 1 }
            manager.gatt.sendProxyConfigIfReady()
            manager.gatt.stopL2capRetryTimer()

            manager.gatt.sendProxyConfigIfReady()

            XCTAssertEqual(writeCount, 1)
            XCTAssertNotNil(manager.gatt.l2capRetryTimer)
        }
    }

    func testDiscoveryTimeoutSchedulesRecoveryWhenNoCallbackArrives() throws {
        let manager = try makeManager()
        let reconnected = expectation(description: "Watch reconnect after stalled service discovery")
        manager.onBleQueue {
            manager.setConnectionState(.discovering)
            manager.gatt.discoveryTimeoutForTesting = 0.01
            manager.gatt.peripheralReconnectForTesting = { reconnected.fulfill() }
            manager.gatt.startDiscoveryTimeoutTimer(for: nil)
            XCTAssertNotNil(manager.gatt.discoveryTimeoutTimer)
        }
        wait(for: [reconnected], timeout: 2)
        XCTAssertNil(manager.onBleQueue { manager.gatt.discoveryTimeoutTimer })
    }
}
#endif
