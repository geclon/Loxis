import CoreBluetooth
import Foundation

internal final class WearSysProxyAclRenegotiationController {
    weak var manager: WearSysProxyManager!
    let bleQueue: DispatchQueue

    init(queue: DispatchQueue) {
        bleQueue = queue
    }

    var aclResetTeardownTimer: DispatchSourceTimer?
    var aclResetRestartTimer: DispatchSourceTimer?
    var watchCentralOnlyUntil: Date?
    var isAclResetTeardownInProgress = false
    var pendingWatchCentralAfterTeardown: CBCentral?
    var pendingHelloAfterTeardown: (frame: LinkPowerFrame, peerID: UUID, central: CBCentral?)?
    var pendingIntervalDataAfterTeardown: (data: Data, central: CBCentral?, peerID: UUID?)?

    var isAwaitingAclResetRestart: Bool {
        isAclResetTeardownInProgress && aclResetTeardownTimer == nil
    }
    var aclResetTeardownDelayForTesting: TimeInterval?
    var aclResetRestartDelayForTesting: TimeInterval?
    var onAclResetStepForTesting: ((Int, WearSysProxyManager.BleStateSnapshotForTesting) -> Void)?

    func remainingWatchCentralOnlySeconds(now: Date = Date()) -> TimeInterval {
        guard let until = watchCentralOnlyUntil else { return 0 }
        return max(0, until.timeIntervalSince(now))
    }

    func isWatchCentralOnlyWindowActive(now: Date = Date()) -> Bool {
        remainingWatchCentralOnlySeconds(now: now) > 0
    }

    func shouldBypassCentralSearchForWatchCentral(now: Date = Date()) -> Bool {
        isWatchCentralOnlyWindowActive(now: now)
    }

    func isAclResetTeardownWindowActive(now: Date = Date()) -> Bool {
        isAclResetTeardownInProgress || (shouldBypassCentralSearchForWatchCentral(now: now) && manager.l2cap.publishedPSM == 0)
    }

    @discardableResult
    func beginWatchCentralOnlyWindow(
        duration: TimeInterval = WearSysProxyManager.forceWatchCentralGraceSeconds,
        now: Date = Date()
    ) -> Date {
        let deadline = now.addingTimeInterval(max(0, duration))
        watchCentralOnlyUntil = deadline
        return deadline
    }

    func clearWatchCentralOnlyWindow() {
        watchCentralOnlyUntil = nil
    }

    // Manual only. Interval reports and rejected latency requests must preserve the running session.
    func renegotiateWatchCentral15msOnBleQueue() {
        guard manager.shouldRun, !manager.isStoppedByUser else { return }
        guard manager.connector.effectiveCentralState == .poweredOn,
              manager.peripheralManager?.state != .poweredOff,
              manager.peripheralManager?.state != .resetting else {
            manager.logMessage("⚠️ Bluetooth is turned off; waiting for it to turn on before reconnecting at 15ms")
            return
        }

        manager.sessionGeneration &+= 1
        let gen = manager.sessionGeneration
        stopAclResetTimers()
        if manager.adaptive.isAdaptiveEpochActive, let peerID = manager.adaptive.activeAdaptiveCentralID,
           manager.adaptive.activeAdaptiveCentral != nil || manager.adaptive.adaptiveNotifyForTesting != nil {
            manager.adaptive.sendAdaptiveRollback(to: peerID, central: manager.adaptive.activeAdaptiveCentral)
        }
        manager.adaptive.confirmedBurstLatencyPeerID = nil
        manager.adaptive.resetAdaptivePower(preserveRollback: true)
        manager.keepAlive.stopBleIntervalProbeTimer()
        manager.keepAlive.pendingKeepAliveProbeNotify = false
        manager.connector.stopReconnectTimer()
        manager.connector.stopConnectTimeoutTimer()
        manager.gatt.stopServiceUnavailableRetryTimer()
        manager.connector.recentlyTimedOutPeripheralIDs.removeAll()
        manager.gatt.stopL2capRetryTimer()
        manager.gatt.stopDiscoveryTimeoutTimer()
        manager.l2cap.stopL2capPublishTimers()
        manager.gatt.resetL2capRetryBudget()
        manager.connector.stopWatchCentralGraceTimer()
        clearWatchCentralOnlyWindow()
        manager.connector.reconnectAttempt = 0
        manager.gatt.discoverAttempts = 0
        manager.gatt.lastDiscoveredServiceUUIDs = []

        manager.l2cap.v1Session?.stop()
        manager.l2cap.v1Session = nil
        #if os(iOS)
        manager.feature.endSession()
        #endif
        manager.connector.stopScanning()

        isAclResetTeardownInProgress = true
        beginWatchCentralOnlyWindow(duration: WearSysProxyManager.aclResetTotalWatchCentralWindowSeconds)
        manager.setConnectionState(.searching)

        if let char = manager.keepAlive.keepAliveCharacteristic {
            let targets = char.subscribedCentrals ?? []
            manager.keepAlive.resetTargetCentralIDs = Set(targets.map(\.identifier))
            let didSend = manager.keepAlive.sendKeepAliveReset(to: targets, characteristic: char, peripheral: manager.peripheralManager)
            manager.logMessage("⚡ Sent RESET to Watch (7A1F0011); disconnecting ACL...")
            if didSend == false {
                manager.keepAlive.pendingKeepAliveResetNotify = true
                manager.logMessage("⚠️ BLE notification queue busy; deferring RESET (7A1F0011) until peripheralManagerIsReady")
            }
        } else {
            manager.logMessage("⚡ Starting full BLE ACL reset (KeepAlive 7A1F0011 inactive)...")
        }
        manager.onStateChange(true, false, "Resetting BLE ACL (2s pause before 15ms)...")

        let teardownDelay = max(0.01, aclResetTeardownDelayForTesting ?? WearSysProxyManager.aclResetTeardownDelaySeconds)
        let restartDelay = max(teardownDelay + 0.01, aclResetRestartDelayForTesting ?? WearSysProxyManager.aclResetRestartDelaySeconds)

        // Step 2 (t = 0.25s): Tear down BOTH sides of iOS BLE on this ACL so CoreBluetooth drops the physical LE ACL.
        let teardownTimer = DispatchSource.makeTimerSource(queue: bleQueue)
        teardownTimer.schedule(deadline: .now() + teardownDelay)
        teardownTimer.setEventHandler { [weak manager] in
            guard let manager else { return }
            manager.acl.aclResetTeardownTimer = nil
            guard manager.shouldRun,
                  !manager.isStoppedByUser,
                  manager.acl.isAclResetTeardownInProgress,
                  manager.sessionGeneration == gen else { return }
            manager.acl.performAclResetTeardownStep()
        }
        aclResetTeardownTimer = teardownTimer
        teardownTimer.resume()

        // Step 3 (t = 2.0s): Resume KeepAlive advertising, publish L2CAP, and wait for Watch-Central 15ms.
        let restartTimer = DispatchSource.makeTimerSource(queue: bleQueue)
        restartTimer.schedule(deadline: .now() + restartDelay)
        restartTimer.setEventHandler { [weak manager] in
            guard let manager else { return }
            manager.acl.aclResetRestartTimer = nil
            guard manager.shouldRun,
                  !manager.isStoppedByUser,
                  manager.acl.isAclResetTeardownInProgress,
                  manager.sessionGeneration == gen else { return }
            manager.acl.performAclResetRestartStep()
        }
        aclResetRestartTimer = restartTimer
        restartTimer.resume()
        onAclResetStepForTesting?(1, manager.currentBleStateSnapshot())
    }

    func performAclResetTeardownStep() {
        manager.keepAlive.resetProxyFallback()
        manager.connector.selectedSubscriberID = nil
        manager.adaptive.clearAdaptiveConnection()
        manager.keepAlive.pendingWiFiDropNotify = nil
        manager.keepAlive.pendingKeepAliveResetNotify = false
        manager.keepAlive.resetTargetCentralIDs.removeAll()
        manager.l2cap.unpublishL2capChannelIfNeeded()
        manager.keepAlive.stopKeepAliveAdvertising()
        if let p = manager.connector.watchPeripheral {
            manager.connector.disconnectPeripheral(p, expectDisconnect: true)
        }
        if let cm = manager.centralManager {
            for p in cm.retrieveConnectedPeripherals(withServices: [WearSysProxyManager.serviceUUID]) {
                manager.connector.disconnectPeripheral(p, expectDisconnect: true)
            }
            for p in cm.retrieveConnectedPeripherals(withServices: WearSysProxyManager.standardWatchServiceUUIDs)
                where manager.connector.canReuse(p) {
                manager.connector.disconnectPeripheral(p, expectDisconnect: true)
            }
        }
        manager.gatt.configCharacteristic = nil
        manager.gatt.pingCharacteristic = nil
        manager.gatt.hasLoggedPingNotify = false
        manager.logMessage("🔌 Disconnected L2CAP, KeepAlive 7A1F0010, and Central ACL; pausing for physical LE ACL reset...")
        onAclResetStepForTesting?(2, manager.currentBleStateSnapshot())
        manager.onStateChange(true, false, "Resetting physical BLE ACL...")
    }

    func performAclResetRestartStep() {
        isAclResetTeardownInProgress = false
        let pendingCentral = pendingWatchCentralAfterTeardown
        let pendingHello = pendingHelloAfterTeardown
        let pendingInterval = pendingIntervalDataAfterTeardown
        pendingWatchCentralAfterTeardown = nil
        pendingHelloAfterTeardown = nil
        pendingIntervalDataAfterTeardown = nil
        guard manager.connector.effectiveCentralState == .poweredOn else {
            manager.logMessage("⚠️ Bluetooth turned off during ACL reset; waiting for it to turn on")
            return
        }

        manager.keepAlive.ensureKeepAliveServiceAndAdvertising()
        manager.l2cap.publishL2CAP()

        beginWatchCentralOnlyWindow(duration: WearSysProxyManager.forceWatchCentralGraceSeconds)
        manager.setConnectionState(.searching)
        manager.connector.startWatchCentralGraceWindow(
            manager.centralManager,
            duration: WearSysProxyManager.forceWatchCentralGraceSeconds,
            skipAlreadyConnectedCheck: true
        )
        if let pendingCentral, manager.keepAlive.keepAliveCharacteristic?.subscribedCentrals?.contains(
            where: { $0.identifier == pendingCentral.identifier }
        ) == true {
            if manager.connector.selectKeepAliveSubscriber(pendingCentral) {
                manager.adaptive.applyDesiredConnectionLatency(for: pendingCentral)
                manager.keepAlive.considerProxyFallback()
                if manager.callStateMonitor.hasActiveCall {
                    manager.keepAlive.sendPhoneCallStateNotification(active: true, to: pendingCentral)
                }
            }
        } else if let pendingCentral, manager.connector.isVerifiedKeepAlivePeer(pendingCentral.identifier) {
            manager.adaptive.keepAliveCentral = pendingCentral
            manager.adaptive.applyDesiredConnectionLatency(for: pendingCentral)
            manager.connector.reattachWatchOnActiveAclIfNeeded(for: pendingCentral, reason: "KeepAlive 7A1F0011")
        }
        if let pendingHello, pendingHello.central == nil ||
            manager.connector.isVerifiedKeepAlivePeer(pendingHello.peerID) {
            manager.adaptive.handleAdaptiveFrame(pendingHello.frame, from: pendingHello.peerID, central: pendingHello.central)
        }
        if let pendingInterval {
            _ = manager.keepAlive.handleKeepAliveIntervalWriteData(pendingInterval.data, from: pendingInterval.central,
                                                 peerID: pendingInterval.peerID)
        }
        if let pendingCentral, manager.connector.isVerifiedKeepAlivePeer(pendingCentral.identifier) {
            manager.keepAlive.requestBleIntervalProbeIfNeeded()
        }
        manager.keepAlive.flushPendingPhoneCallStateNotification()
        onAclResetStepForTesting?(3, manager.currentBleStateSnapshot())
    }

    func stopAclResetTimers() {
        aclResetTeardownTimer?.cancel()
        aclResetTeardownTimer = nil
        aclResetRestartTimer?.cancel()
        aclResetRestartTimer = nil
        manager.keepAlive.pendingKeepAliveResetNotify = false
        manager.keepAlive.resetTargetCentralIDs.removeAll()
        pendingWatchCentralAfterTeardown = nil
        pendingHelloAfterTeardown = nil
        pendingIntervalDataAfterTeardown = nil
    }
}
