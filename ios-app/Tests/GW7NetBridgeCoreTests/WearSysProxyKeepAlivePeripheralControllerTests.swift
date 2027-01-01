#if canImport(CoreBluetooth)
import CoreBluetooth
import Foundation
import XCTest
@testable import WearProxy

final class WearSysProxyKeepAlivePeripheralControllerTests: XCTestCase {
    private func makeManager(onLog: @escaping (String) -> Void = { _ in }) throws -> WearSysProxyManager {
        let suiteName = "test.keepAlivePeripheral.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: onLog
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

    func testDifferentKeepAlivePeerReplacesOnlyUnverifiedWatch() throws {
        let stale = UUID(), wear = UUID()
        XCTAssertFalse(WearSysProxyManager.shouldReplaceWatch(current: wear, subscriber: wear,
                                                             hasProxy: false, liveChannel: false))
        XCTAssertFalse(WearSysProxyManager.shouldReplaceWatch(current: stale, subscriber: wear,
                                                             hasProxy: true, liveChannel: false))
        XCTAssertFalse(WearSysProxyManager.shouldReplaceWatch(current: stale, subscriber: wear,
                                                             hasProxy: false, liveChannel: true))
        XCTAssertTrue(WearSysProxyManager.shouldReplaceWatch(current: stale, subscriber: wear,
                                                            hasProxy: false, liveChannel: false))
        let manager = try makeManager()
        manager.seedActiveBleStateForTesting(psm: 194)
        manager.onBleQueue {
            var deliveries: [UUID] = []
            manager.keepAlive.proxyNotifyForTesting = { id, bytes in
                XCTAssertTrue(bytes.starts(with: Data("PSM:".utf8)))
                deliveries.append(id)
                return true
            }
            manager.gatt.watchPeripheralIDForTesting = stale
            manager.keepAlive.considerProxyFallback(peer: wear, serviceMissing: true)
            XCTAssertTrue(deliveries.isEmpty)
            manager.gatt.watchPeripheralIDForTesting = wear
            manager.keepAlive.considerProxyFallback(peer: wear, serviceMissing: true)
            manager.keepAlive.considerProxyFallback(peer: stale, serviceMissing: true)
            XCTAssertEqual(deliveries, [wear])
            let selected = manager.gatt.activeWatchPeripheralID
            XCTAssertTrue(FeaturePeerGuard.matchesWatch(wear, activeWatch: selected, keepAliveSubscribers: [stale, wear]))
            XCTAssertFalse(FeaturePeerGuard.matchesWatch(stale, activeWatch: selected, keepAliveSubscribers: [stale, wear]))
        }
    }

    func testSettingsFallbackRetriesOnlyForCurrentWatch() throws {
        let manager = try makeManager()
        manager.seedActiveBleStateForTesting(psm: 192)
        manager.onBleQueue {
            let peer = UUID()
            manager.gatt.watchPeripheralIDForTesting = peer
            var attempts: [Data] = []
            manager.keepAlive.proxyNotifyForTesting = { id, data in
                XCTAssertEqual(id, peer)
                attempts.append(data)
                return attempts.count > 1
            }
            manager.keepAlive.considerProxyFallback(peer: UUID(), serviceMissing: true)
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: false)
            XCTAssertTrue(attempts.isEmpty)
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            manager.keepAlive.flushPendingKeepAliveNotifications(peripheral: nil)
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            XCTAssertEqual(attempts.count, 2)
            XCTAssertEqual(attempts.first, attempts.last)
            manager.gatt.retryProxyConfigOnBleQueue()
            XCTAssertEqual(attempts.count, 3)
            XCTAssertNotEqual(attempts.first, attempts.last)
            manager.gatt.configCharacteristic = WearSysProxyManager.makeKeepAliveCharacteristic()
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            XCTAssertEqual(attempts.count, 3)
        }
    }

    func testKeepAlivePSMStopsMissingGattPollingOnlyAfterDelivery() throws {
        let manager = try makeManager()
        manager.seedActiveBleStateForTesting(psm: 192)
        manager.onBleQueue {
            let peer = UUID()
            manager.gatt.watchPeripheralIDForTesting = peer
            XCTAssertTrue(manager.gatt.applyServiceUnavailableWaitingState(discoveredServices: ["180A"]))
            manager.gatt.startServiceUnavailableRetryTimer(for: nil)
            manager.gatt.startDiscoveryTimeoutTimer(for: nil)
            XCTAssertNotNil(manager.gatt.serviceUnavailableRetryTimer)
            XCTAssertNotNil(manager.gatt.discoveryTimeoutTimer)

            var deliveries: [Data] = []
            manager.keepAlive.proxyNotifyForTesting = { _, payload in
                deliveries.append(payload)
                return deliveries.count > 1
            }
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            XCTAssertNotNil(manager.gatt.serviceUnavailableRetryTimer)
            XCTAssertEqual(manager.currentDiagnostic?.code, .sysProxyServiceUnavailable)

            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            XCTAssertNil(manager.gatt.serviceUnavailableRetryTimer)
            XCTAssertNil(manager.gatt.discoveryTimeoutTimer)
            XCTAssertNil(manager.currentDiagnostic)
            XCTAssertEqual(manager.connectionState, .active)

            manager.gatt.startServiceUnavailableRetryTimer(for: nil)
            manager.l2cap.recoverAfterL2capClose(aclConnected: false)
            XCTAssertNil(manager.gatt.serviceUnavailableRetryTimer)
            XCTAssertNil(manager.connector.reconnectTimer)
            XCTAssertEqual(deliveries.count, 3)
            XCTAssertNotEqual(deliveries.first, deliveries.last)
        }
    }

    func testLocalDiscoveryRenewsOnceWithOrWithoutSysProxyAndNeverRestartsIt() throws {
        let manager = try makeManager()
        manager.onBleQueue {
            let link = manager.keepAlive
            link.isKeepAliveServiceAdded = true
            XCTAssertEqual(manager.l2cap.publishedPSM, 0)
            XCTAssertNil(manager.l2cap.v1Session)
            let needsRenewal = { link.needsLocalDiscoveryRenewal(hasSubscribers: false) }
            var advertisements = 0
            let renew = {
                link.beginKeepAliveAdvertising(isAdvertising: true, stop: {}, start: { advertisements += 1 })
            }
            let localOnly = link.makeLocalDiscoveryRenewal(ifNeeded: needsRenewal, renew: renew)
            XCTAssertNotNil(localOnly)
            XCTAssertNil(link.makeLocalDiscoveryRenewal(ifNeeded: needsRenewal, renew: renew))
            localOnly?.perform()
            XCTAssertEqual(advertisements, 1)
            XCTAssertNil(link.makeLocalDiscoveryRenewal(ifNeeded: needsRenewal, renew: renew))

            link.stopKeepAliveAdvertising()
            manager.seedActiveBleStateForTesting(psm: 194)
            manager.setConnectionState(.active)
            let before = manager.sessionGeneration
            let withInternet = link.makeLocalDiscoveryRenewal(ifNeeded: needsRenewal, renew: renew)
            XCTAssertNotNil(withInternet)
            withInternet?.perform()
            XCTAssertEqual(advertisements, 2)
            XCTAssertEqual(manager.connectionState, .active)
            XCTAssertEqual(manager.sessionGeneration, before)
            XCTAssertEqual(manager.l2cap.publishedPSM, 194)
        }
    }

    func testLocalDiscoveryHonorsLateSubscriptionStopAndAclRecovery() throws {
        let manager = try makeManager()
        manager.onBleQueue {
            let link = manager.keepAlive
            link.isKeepAliveServiceAdded = true
            var subscribed = false
            var advertisements = 0
            let needsRenewal = { link.needsLocalDiscoveryRenewal(hasSubscribers: subscribed) }
            let renew = { advertisements += 1 }
            let lateSubscription = link.makeLocalDiscoveryRenewal(ifNeeded: needsRenewal, renew: renew)
            XCTAssertNotNil(lateSubscription)
            subscribed = true
            lateSubscription?.perform()
            XCTAssertEqual(advertisements, 0)

            link.stopKeepAliveAdvertising()
            let healthy = link.makeLocalDiscoveryRenewal(ifNeeded: needsRenewal, renew: renew)
            healthy?.perform()
            XCTAssertEqual(advertisements, 0)
            link.stopKeepAliveAdvertising()
            subscribed = false
            let stale = link.makeLocalDiscoveryRenewal(ifNeeded: needsRenewal, renew: renew)
            XCTAssertNotNil(stale)
            link.stopKeepAliveAdvertising()
            XCTAssertTrue(stale?.isCancelled == true)
            stale?.perform()
            XCTAssertEqual(advertisements, 0)

            let resetting = link.makeLocalDiscoveryRenewal(ifNeeded: needsRenewal, renew: renew)
            XCTAssertNotNil(resetting)
            manager.acl.isAclResetTeardownInProgress = true
            resetting?.perform()
            XCTAssertEqual(advertisements, 0)
        }
    }

    func testAdvertisingCoalescesPendingStartsAndStopsBeforeRestarting() throws {
        let manager = try makeManager()
        manager.onBleQueue {
            var calls: [String] = []
            let stop = { calls.append("stop") }
            let start = { calls.append("start") }

            manager.keepAlive.beginKeepAliveAdvertising(isAdvertising: true, stop: stop, start: start)
            XCTAssertTrue(calls.isEmpty)
            manager.keepAlive.beginKeepAliveAdvertising(isAdvertising: false, stop: stop, start: start)
            manager.keepAlive.beginKeepAliveAdvertising(isAdvertising: false, stop: stop, start: start)
            XCTAssertEqual(calls, ["stop", "start"])

            manager.keepAlive.stopKeepAliveAdvertising()
            manager.keepAlive.beginKeepAliveAdvertising(isAdvertising: true, stop: stop, start: start)
            XCTAssertEqual(calls, ["stop", "start", "stop", "start"])
        }
    }

    func testOnlyOneLegacyProbeAfterKeepAlivePSMRetriesWithoutAnOpenChannel() throws {
        let exhausted = expectation(description: "KeepAlive PSM retry budget exhausted")
        let manager = try makeManager { message in
            if message.contains("after ProxyConfig retries") { exhausted.fulfill() }
        }
        manager.seedActiveBleStateForTesting(psm: 192)
        let peer = UUID()
        manager.onBleQueue {
            manager.gatt.watchPeripheralIDForTesting = peer
            manager.gatt.l2capRetryDelaysForTesting = [0.02]
            manager.gatt.l2capRetryAttempt = 2
            manager.keepAlive.proxyNotifyForTesting = { _, _ in true }
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            XCTAssertFalse(manager.gatt.needsFinalLegacyProbe)
        }
        wait(for: [exhausted], timeout: 2)
        manager.onBleQueue {
            XCTAssertTrue(manager.gatt.needsFinalLegacyProbe)
            var probes = 0
            manager.gatt.probeLegacyProxyAfterKeepAliveRetries(for: UUID()) { probes += 1 }
            manager.gatt.probeLegacyProxyAfterKeepAliveRetries(for: peer) { probes += 1 }
            manager.gatt.probeLegacyProxyAfterKeepAliveRetries(for: peer) { probes += 1 }
            XCTAssertEqual(probes, 1)
            XCTAssertFalse(manager.gatt.needsFinalLegacyProbe)
            XCTAssertNil(manager.gatt.serviceUnavailableRetryTimer)
        }
    }

    func testExhaustedKeepAliveBudgetRenewsOnlyAfterSelectedSubscriptionLoss() throws {
        let exhausted = expectation(description: "old subscription exhausted")
        let manager = try makeManager { message in
            if message.contains("after ProxyConfig retries") { exhausted.fulfill() }
        }
        manager.seedActiveBleStateForTesting(psm: 192)
        let peer = UUID(), unrelated = UUID()
        var originalTimer: UInt64 = 0
        var deliveries = [Data]()
        manager.onBleQueue {
            manager.connector.selectedSubscriberID = peer
            manager.gatt.watchPeripheralIDForTesting = peer
            manager.gatt.l2capRetryDelaysForTesting = [0.01]
            manager.gatt.l2capRetryAttempt = 2
            manager.keepAlive.proxyNotifyForTesting = { _, payload in
                deliveries.append(payload)
                return true
            }
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            originalTimer = manager.gatt.l2capRetryTimerID
        }
        wait(for: [exhausted], timeout: 2)
        manager.onBleQueue {
            let oldChangeID = manager.changeId
            XCTAssertNil(manager.gatt.l2capRetryTimer)
            XCTAssertFalse(manager.keepAlive.endSelectedFallbackSubscription(peer: unrelated))
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            XCTAssertEqual(deliveries.count, 1)
            XCTAssertEqual(manager.gatt.l2capRetryAttempt, 2)
            XCTAssertEqual(manager.changeId, oldChangeID)

            XCTAssertTrue(manager.keepAlive.endSelectedFallbackSubscription(peer: peer))
            manager.connector.selectedSubscriberID = nil
            XCTAssertFalse(manager.keepAlive.endSelectedFallbackSubscription(peer: peer))
            XCTAssertEqual(manager.changeId, oldChangeID + 1)
            XCTAssertEqual(manager.gatt.l2capRetryAttempt, 0)
            XCTAssertNil(manager.gatt.l2capRetryTimer)

            manager.connector.selectedSubscriberID = peer
            manager.gatt.l2capRetryDelaysForTesting = [10]
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            let newTimer = manager.gatt.l2capRetryTimerID
            XCTAssertNotNil(manager.gatt.l2capRetryTimer)
            XCTAssertEqual(deliveries.count, 2)
            XCTAssertNotEqual(deliveries.first, deliveries.last)
            XCTAssertNil(manager.currentDiagnostic)
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            manager.gatt.consumeL2capRetryTimer(id: originalTimer, generation: manager.sessionGeneration)
            manager.gatt.consumeL2capRetryTimer(id: newTimer, generation: manager.sessionGeneration - 1)
            XCTAssertEqual(manager.gatt.l2capRetryTimerID, newTimer)
            XCTAssertNotNil(manager.gatt.l2capRetryTimer)
            XCTAssertEqual(manager.gatt.l2capRetryAttempt, 0)
            XCTAssertEqual(deliveries.count, 2)

            // Disabling Internet retains the direct BLE subscription but
            // prevents an already queued timer or callback from reviving it.
            manager.applyProxyInternetEnabled(false)
            let disabledChangeID = manager.changeId
            manager.gatt.consumeL2capRetryTimer(id: newTimer, generation: manager.sessionGeneration)
            manager.keepAlive.considerProxyFallback(peer: peer, serviceMissing: true)
            XCTAssertFalse(manager.keepAlive.endSelectedFallbackSubscription(peer: peer))
            manager.gatt.startL2capRetryTimer()
            XCTAssertNil(manager.gatt.l2capRetryTimer)
            XCTAssertEqual(manager.changeId, disabledChangeID)
            XCTAssertEqual(deliveries.count, 2)
        }
    }

    func testInvalidProxyConfigHandleRediscoversOnceAndThenShowsTroubleshooting() throws {
        let manager = try makeManager()
        manager.seedActiveBleStateForTesting(psm: 192)
        manager.onBleQueue {
            let invalidHandle = NSError(domain: CBATTErrorDomain, code: CBATTError.Code.invalidHandle.rawValue)
            let unrelatedError = NSError(domain: CBErrorDomain, code: CBATTError.Code.invalidHandle.rawValue)
            manager.gatt.configCharacteristic = WearSysProxyManager.makeKeepAliveCharacteristic()
            manager.gatt.startL2capRetryTimer()
            var rediscoveries = 0

            XCTAssertFalse(manager.gatt.recoverInvalidProxyConfigHandle(unrelatedError) { rediscoveries += 1 })
            XCTAssertTrue(manager.gatt.recoverInvalidProxyConfigHandle(invalidHandle) { rediscoveries += 1 })
            XCTAssertEqual(rediscoveries, 1)
            XCTAssertNil(manager.gatt.configCharacteristic)
            XCTAssertNil(manager.gatt.l2capRetryTimer)
            XCTAssertEqual(manager.connectionState, .discovering)
            XCTAssertNil(manager.currentDiagnostic)

            manager.gatt.configCharacteristic = WearSysProxyManager.makeKeepAliveCharacteristic()
            XCTAssertTrue(manager.gatt.recoverInvalidProxyConfigHandle(invalidHandle) { rediscoveries += 1 })
            XCTAssertEqual(rediscoveries, 1)
            XCTAssertNil(manager.gatt.configCharacteristic)
            XCTAssertFalse(manager.gatt.allowsKeepAliveProxyFallback)
            XCTAssertEqual(manager.currentDiagnostic?.code, .sysProxyInvalidHandle)
            XCTAssertEqual(manager.currentDiagnostic?.action, .retryBridge)
            let hintKey = "diag.sysProxyInvalidHandle.hint"
            XCTAssertEqual(manager.currentDiagnostic?.hint, LoxisL10n.tr(hintKey))
            let englishHint = LoxisL10n.localizedString(forKey: hintKey, language: "en")
            XCTAssertTrue(englishHint?.contains("Turn Bluetooth off in iPhone Settings for 5 seconds, then turn it back on.") == true)
            XCTAssertTrue(englishHint?.contains("To clear an old Android phone pairing from the watch, run Repair in setup-watch.bat.") == true)

            manager.gatt.resetInvalidHandleRecovery()
            XCTAssertNil(manager.currentDiagnostic)
            XCTAssertTrue(manager.gatt.allowsKeepAliveProxyFallback)
        }
    }

    func testUnboundIntervalWriteDoesNotWakeFilesOrMutateBleInterval() throws {
        let manager = try makeManager()
        var wakeRequests = 0
        var intervalReports: [Int?] = []
        manager.onWiFiDropWakeRequest = { _ in wakeRequests += 1 }
        manager.onBleIntervalChange = { intervalReports.append($0) }

        let result = manager.onBleQueue {
            manager.keepAlive.handleKeepAliveIntervalWriteData(WiFiDropBleSignal.wakeRequestPayload)
        }

        XCTAssertNil(result)
        XCTAssertEqual(wakeRequests, 0)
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

    func testStopStartReprobesRetainedSubscriptionDespiteRecentProxyConfig() throws {
        let manager = try makeManager()
        manager.seedActiveBleStateForTesting(psm: 128)
        manager.setSimulatedKeepAliveHasSubscribersForTesting(true)
        let watch = UUID()
        var replies: [LinkPowerFrame.Payload] = []
        manager.setAdaptiveTestingTransport { frame, _ in replies.append(frame.payload); return true }
        func send(_ payload: LinkPowerFrame.Payload, epoch: UInt32, seq: UInt16) {
            let frame = LinkPowerFrame(gear: .activeBurst, epoch: epoch, seq: seq, payload: payload)
            _ = manager.reportKeepAliveIntervalForTesting(frame.encode(), peerID: watch)
        }
        send(.hello(.adaptiveControlV1), epoch: 41, seq: 1)
        var attempts = 0
        manager.setKeepAliveProbeTestingTransport { data in
            XCTAssertEqual(data, Data("PROBE".utf8))
            attempts += 1
            return attempts > 1
        }
        manager.onBleQueue { manager.gatt.lastProxyConfigWriteAt = ProcessInfo.processInfo.systemUptime }
        manager.stop()
        manager.start()
        manager.start()
        manager.onBleQueue {
            XCTAssertEqual(attempts, 1)
            XCTAssertTrue(manager.pendingAdaptiveReprobeNotify)
            XCTAssertFalse(manager.adaptive.isAdaptiveEpochActive)
        }
        // An interval report must not discard a backpressured restart notification.
        _ = manager.reportKeepAliveIntervalForTesting(Data("15".utf8), peerID: watch)
        manager.simulateSubscribersReadyForTesting()
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(attempts, 2)
        XCTAssertFalse(manager.pendingAdaptiveReprobeNotify)
        send(.intent(.screenOn), epoch: 41, seq: 2)
        XCTAssertEqual(replies.last, .ack(ackedType: .intent, result: .rejectedEpoch))
        send(.hello(.adaptiveControlV1), epoch: 42, seq: 1)
        XCTAssertEqual(replies.last, .caps(.adaptiveControlV1))
        manager.onBleQueue { manager.keepAlive.scheduleBleIntervalProbeWithRetryIfNeeded() }
        XCTAssertEqual(attempts, 2)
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

    func testPhoneCallTargetNeverBroadcastsToRawOrUnselectedSubscribers() {
        let selected = UUID(), raw = UUID(), other = UUID()
        let subscribers = [raw, selected, other]
        let verified: (UUID) -> Bool = { $0 == selected || $0 == other }
        XCTAssertEqual(WearSysProxyKeepAlivePeripheralController.phoneCallTarget(
            selected: selected, requested: nil, subscribed: subscribers, verified: verified), selected)
        XCTAssertNil(WearSysProxyKeepAlivePeripheralController.phoneCallTarget(
            selected: selected, requested: raw, subscribed: subscribers, verified: verified))
        XCTAssertNil(WearSysProxyKeepAlivePeripheralController.phoneCallTarget(
            selected: selected, requested: other, subscribed: subscribers, verified: verified))
        XCTAssertNil(WearSysProxyKeepAlivePeripheralController.phoneCallTarget(
            selected: raw, requested: nil, subscribed: subscribers, verified: verified))
        XCTAssertNil(WearSysProxyKeepAlivePeripheralController.phoneCallTarget(
            selected: selected, requested: selected, subscribed: [raw, other], verified: verified))
        XCTAssertNil(WearSysProxyKeepAlivePeripheralController.phoneCallTarget(
            selected: nil, requested: nil, subscribed: subscribers, verified: verified))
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
    func testFeaturePeerConfirmationOccursOnlyAfterEncryptedReadyAckAndCanRejectStalePeer() throws {
        for allowed in [false, true] {
            let queue = DispatchQueue(label: "test.feature.confirmation")
            let channel = FeatureChannel(queue: queue)
            let watch = UUID(), unrelated = UUID()
            let hello = FeatureNegotiation.hello(supported: .all)
            let header = try FeatureHeader(type: .hello, payloadLength: hello.count)
            let write = FeatureFragments.value(header.bytes + hello, index: 0)
            var encrypted = false
            var confirmations: [UUID] = []
            var indications = 0
            let subscriber = FeatureChannel.Subscriber(identifier: watch, maximumUpdateValueLength: 20,
                encryptedSubscribers: { encrypted ? [watch] : [] }, indicate: { _ in
                    indications += 1
                    return true
                })
            let raw = FeatureChannel.Subscriber(identifier: unrelated, maximumUpdateValueLength: 20,
                encryptedSubscribers: { [unrelated] }, indicate: { _ in
                    XCTFail("Rejected peer received an indication")
                    return false
                })
            queue.sync {
                channel.matchesWatch = { $0 == watch }
                channel.canUseLink = { true }
                channel.isInternetIdle = { _ in true }
                channel.confirmFeaturePeer = { id in
                    confirmations.append(id)
                    return allowed
                }
                let service = channel.registerPendingService()
                XCTAssertTrue(channel.didAdd(service, error: nil))
                XCTAssertEqual(channel.receive(write, offset: 0, from: subscriber), .writeNotPermitted)
                XCTAssertEqual(channel.receive(write, offset: 0, from: raw), .writeNotPermitted)
                XCTAssertTrue(confirmations.isEmpty)

                encrypted = true
                XCTAssertEqual(channel.receive(write, offset: 0, from: subscriber), .success)
                channel.pump()
                XCTAssertEqual(indications, 1)
                XCTAssertFalse(channel.isConnected)
                XCTAssertTrue(confirmations.isEmpty)

                XCTAssertEqual(channel.receive(FeatureFragments.ack(index: 0), offset: 0, from: raw), .writeNotPermitted)
                XCTAssertTrue(confirmations.isEmpty)
                XCTAssertEqual(channel.receive(FeatureFragments.ack(index: 0), offset: 0, from: subscriber),
                               allowed ? .success : .writeNotPermitted)
                XCTAssertEqual(confirmations, [watch])
                XCTAssertEqual(channel.isConnected, allowed)
                XCTAssertEqual(channel.activeFileControlRoute(generation: 1)?.peer, allowed ? watch : nil)
            }
        }
    }

    func testStopStartKeepsFeatureSubscriptionAndNegotiatesWithIdleAndBusySysProxy() throws {
        for busy in [false, true] {
            let manager = try makeManager()
            manager.seedActiveBleStateForTesting(psm: 128)
            manager.setSimulatedKeepAliveHasSubscribersForTesting(true)
            let watch = UUID()
            let channel = manager.featureChannel
            let hello = FeatureNegotiation.hello(supported: .all)
            let header = try FeatureHeader(type: .hello, payloadLength: hello.count)
            let write = FeatureFragments.value(header.bytes + hello, index: 0)
            let ready = try FeatureNegotiation.ready(for: hello, supported: .all)
            let reply = try FeatureHeader(type: .ready, payloadLength: ready.count).bytes + ready
            var sent = 0
            let restarted = expectation(description: "READY after restart, busy=\(busy)")
            let subscriber = FeatureChannel.Subscriber(identifier: watch, maximumUpdateValueLength: 20,
                encryptedSubscribers: { [watch] }, indicate: { data in
                    XCTAssertEqual(data, FeatureFragments.value(reply, index: 0))
                    sent += 1
                    if sent == 2 { restarted.fulfill() }
                    return true
                })
            var probes = 0
            manager.setKeepAliveProbeTestingTransport { _ in probes += 1; return true }
            manager.adaptivePowerEnabled = busy
            let powerFlags: LinkPowerFlags = busy ? .adaptiveControlV1 : []
            var replies: [LinkPowerFrame.Payload] = []
            manager.setAdaptiveTestingTransport { frame, _ in replies.append(frame.payload); return true }
            func query(_ flags: LinkPowerFlags) {
                let frame = LinkPowerFrame(gear: .activeBurst, epoch: UInt32(replies.count + 1),
                                           seq: 1, payload: .hello(flags))
                _ = manager.reportKeepAliveIntervalForTesting(frame.encode(), peerID: watch)
            }
            manager.onBleQueue {
                let service = channel.registerPendingService()
                XCTAssertTrue(channel.didAdd(service, error: nil))
                manager.saveWatchPeripheralUUID(watch)
                manager.feature.setPeer(watch)
                query(.adaptiveControlV1)
                XCTAssertEqual(replies.last, .caps(powerFlags))
                XCTAssertEqual(channel.receive(write, offset: 0, from: subscriber), .success)
                channel.pump()
                XCTAssertEqual(sent, 1)
                XCTAssertEqual(channel.receive(FeatureFragments.ack(index: 0), offset: 0, from: subscriber), .success)
                XCTAssertTrue(channel.isConnected)
            }
            manager.stop()
            manager.start()
            manager.onBleQueue {
                XCTAssertFalse(channel.isConnected)
                XCTAssertEqual(probes, 1)
                manager.feature.setPeer(watch)
                query(.adaptiveControlV1)
                XCTAssertEqual(replies.last, .caps(powerFlags))
                query([.adaptiveControlV1, .featureReprobe])
                XCTAssertEqual(replies.last, .caps(powerFlags.union(.featureReprobe)))
                var scheduler = GW7FairTxScheduler()
                if busy {
                    _ = scheduler.enqueue(Data(repeating: 1, count: 2_048), priority: .data(flowKey: .tcp(1), isPriority: false))
                }
                channel.isInternetIdle = { now in
                    WearSysProxyV1Session.permitsBulkDrop(isOpen: true, txClosed: false, scheduler: scheduler,
                        coalescer: GW7L2capTxCoalescer(), lastTraffic: 0, minIdleSeconds: 0.25, now: now)
                }
                XCTAssertEqual(channel.isInternetIdle(ProcessInfo.processInfo.systemUptime), !busy)
                XCTAssertEqual(channel.receive(write, offset: 0, from: subscriber), .success)
                channel.pump()
            }
            // The ATT rate limiter can schedule the second indication on the next tick.
            wait(for: [restarted], timeout: 1.5)
            manager.onBleQueue {
                XCTAssertEqual(channel.receive(FeatureFragments.ack(index: 0), offset: 0, from: subscriber), .success)
                XCTAssertTrue(channel.isConnected)
                XCTAssertEqual(sent, 2)
                query([.adaptiveControlV1, .featureReprobe])
                XCTAssertEqual(replies.last, .caps(powerFlags))
            }
        }
    }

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
            manager.keepAlive.pendingWiFiDropNotify = .init(payload: Data("WFD:WAKE".utf8),
                route: FileControlRoute(peer: UUID(), epoch: UUID(), generation: 1))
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
