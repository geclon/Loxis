#if canImport(CoreBluetooth)
import CoreBluetooth
import Foundation
import XCTest
@testable import WearProxy

final class WearSysProxyKeepAlivePeripheralControllerTests: XCTestCase {
    private func makeManager() throws -> WearSysProxyManager {
        let suiteName = "test.keepAlivePeripheral.\(UUID().uuidString)"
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

    func testIntervalWriteRoutesWiFiDropWakeWithoutMutatingBleInterval() throws {
        let manager = try makeManager()
        var wakeRequests = 0
        var intervalReports: [Int?] = []
        manager.onWiFiDropWakeRequest = { wakeRequests += 1 }
        manager.onBleIntervalChange = { intervalReports.append($0) }

        let result = manager.onBleQueue {
            manager.keepAlive.handleKeepAliveIntervalWriteData(WiFiDropBleSignal.wakeRequestPayload)
        }

        XCTAssertNil(result)
        XCTAssertEqual(wakeRequests, 1)
        XCTAssertNil(manager.currentBleIntervalMs)
        XCTAssertTrue(intervalReports.isEmpty)
    }

    func testIntervalWriteRejectsInvalidAndNonPositivePayloads() throws {
        let manager = try makeManager()
        var intervalReports: [Int?] = []
        manager.onBleIntervalChange = { intervalReports.append($0) }

        let invalidPayloads = ["0", "-10", "invalid", "", "ms"].map { Data($0.utf8) }
        manager.onBleQueue {
            for payload in invalidPayloads {
                XCTAssertNil(manager.keepAlive.handleKeepAliveIntervalWriteData(payload))
            }
        }

        XCTAssertNil(manager.currentBleIntervalMs)
        XCTAssertTrue(intervalReports.isEmpty)
    }

    func testRequestBleIntervalProbeThrottledWithinFiveSecondsOfProxyConfigWrite() throws {
        let manager = try makeManager()
        manager.seedActiveBleStateForTesting(psm: 128, isKeepAliveServiceAdded: true)
        manager.setSimulatedKeepAliveHasSubscribersForTesting(true)

        let baseline = manager.bleIntervalProbeAttemptCountForTesting

        manager.onBleQueue {
            manager.gatt.lastProxyConfigWriteAt = ProcessInfo.processInfo.systemUptime
            manager.keepAlive.requestBleIntervalProbeIfNeeded()
        }
        XCTAssertEqual(manager.bleIntervalProbeAttemptCountForTesting, baseline)

        manager.onBleQueue {
            manager.gatt.lastProxyConfigWriteAt = ProcessInfo.processInfo.systemUptime - 6.0
            manager.keepAlive.requestBleIntervalProbeIfNeeded()
        }
        XCTAssertEqual(manager.bleIntervalProbeAttemptCountForTesting, baseline + 1)
    }

    func testCallStateNotificationCoalescesLatestValueUnderBackpressure() throws {
        let manager = try makeManager()
        var canNotify = false
        var delivered: [Data] = []
        manager.setPhoneCallTestingTransport { payload in
            guard canNotify else { return false }
            delivered.append(payload)
            return true
        }

        manager.onBleQueue {
            manager.keepAlive.sendPhoneCallStateNotification(active: true)
            XCTAssertEqual(manager.keepAlive.pendingPhoneCallStateNotify, true)

            manager.keepAlive.sendPhoneCallStateNotification(active: false)
            XCTAssertEqual(manager.keepAlive.pendingPhoneCallStateNotify, false)
            XCTAssertTrue(delivered.isEmpty)
        }

        canNotify = true
        manager.simulateSubscribersReadyForTesting()

        manager.onBleQueue {
            XCTAssertNil(manager.keepAlive.pendingPhoneCallStateNotify)
        }
        XCTAssertEqual(delivered, [WearSysProxyManager.keepAliveCallInactivePayload])
    }

    #if os(iOS)
    func testPowerLossKeepsFeatureRegistrationUntilItsOwnerIsRetired() throws {
        let manager = try makeManager()
        manager.onBleQueue {
            let feature = manager.featureChannel
            let registered = feature.registerPendingService()
            manager.keepAlive.resetKeepAliveGattState()
            // The central and peripheral power callbacks can both reset KeepAlive.
            manager.keepAlive.resetKeepAliveGattState()
            XCTAssertTrue(feature.isWaitingForServiceRegistration)
            XCTAssertTrue(feature.didAdd(registered, error: nil))
            XCTAssertFalse(feature.isWaitingForServiceRegistration)
        }
    }
    #endif

    func testResetKeepAliveGattStateClearsAllFlagsAndCharacteristics() throws {
        let manager = try makeManager()
        manager.seedActiveBleStateForTesting(
            psm: 192,
            isKeepAliveServiceAdded: true,
            isKeepAliveServiceAdding: false,
            keepAliveCharacteristic: WearSysProxyManager.makeKeepAliveCharacteristic(),
            keepAliveIntervalCharacteristic: WearSysProxyManager.makeKeepAliveIntervalCharacteristic(),
            keepAliveService: WearSysProxyManager.makeKeepAliveService()
        )

        manager.onBleQueue {
            manager.keepAlive.isKeepAliveServiceAdding = true
            manager.keepAlive.pendingWiFiDropNotify = Data("WFD:WAKE".utf8)
            manager.keepAlive.pendingKeepAliveResetNotify = true
            manager.keepAlive.pendingAdaptiveReprobeNotify = true
            manager.keepAlive.pendingMediaRouteNotify = true
            manager.keepAlive.pendingPhoneCallStateNotify = true

            manager.keepAlive.resetKeepAliveGattState()

            XCTAssertFalse(manager.keepAlive.isKeepAliveServiceAdded)
            XCTAssertFalse(manager.keepAlive.isKeepAliveServiceAdding)
            XCTAssertNil(manager.keepAlive.keepAliveCharacteristic)
            XCTAssertNil(manager.keepAlive.keepAliveIntervalCharacteristic)
            XCTAssertNil(manager.keepAlive.keepAliveService)
            XCTAssertNil(manager.keepAlive.pendingWiFiDropNotify)
            XCTAssertFalse(manager.keepAlive.pendingKeepAliveResetNotify)
            XCTAssertFalse(manager.keepAlive.pendingAdaptiveReprobeNotify)
            XCTAssertFalse(manager.keepAlive.pendingMediaRouteNotify)
            XCTAssertNil(manager.keepAlive.pendingPhoneCallStateNotify)
        }
    }
}
#endif
