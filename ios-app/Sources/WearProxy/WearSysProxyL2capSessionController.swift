import CoreBluetooth
import Foundation
import Network

internal final class WearSysProxyL2capSessionController {
    weak var manager: WearSysProxyManager!
    let bleQueue: DispatchQueue

    init(queue: DispatchQueue) {
        bleQueue = queue
    }

    private(set) var livePeerID: UUID?
    var v1Session: WearSysProxyV1Session? {
        didSet {
            if oldValue !== v1Session { manager.connector.cancelLivePeerAttachment() }
            if v1Session == nil { livePeerID = nil }
        }
    }
    let sharedDnsCache = GW7SharedDnsResponseCache()
    var pathMonitor: NWPathMonitor?
    var publishedPSM: CBL2CAPPSM = 0
    // CoreBluetooth can keep the encrypted listener alive across a radio
    // toggle. The Watch may open it before peripheralManagerDidUpdateState.
    private var suspendedPSM: CBL2CAPPSM = 0
    private var earlyChannel: CBL2CAPChannel?
    private enum ListenerRecovery { case idle, awaitingOpen, replacing }
    private var listenerRecovery: ListenerRecovery = .idle
    var isPublishingL2CAP = false
    var discardPendingL2capPublication = false
    var l2capPublishTimeoutTimer: DispatchSourceTimer?
    var l2capPublishRetryTimer: DispatchSourceTimer?
    var l2capPublishRetryAttempt = 0
    var publishL2capForTesting: (() -> Void)?
    var unpublishL2capForTesting: ((CBL2CAPPSM) -> Void)?
    var l2capPublishTimeoutForTesting: TimeInterval?
    var l2capPublishRetryDelaysForTesting: [TimeInterval]?
    var isL2capSessionActiveOrStarting: Bool {
        v1Session != nil
    }

    func bluetoothUnavailable(preserveListener: Bool = false) {
        stopL2capPublishTimers()
        // Central and peripheral callbacks can arrive in either order.
        if !preserveListener || isPublishingL2CAP || discardPendingL2capPublication {
            discardSuspendedListener()
        } else if publishedPSM != 0 {
            discardSuspendedListener()
            suspendedPSM = publishedPSM
        }
        listenerRecovery = .idle
        publishedPSM = 0
        isPublishingL2CAP = false
        discardPendingL2capPublication = false
        l2capPublishRetryAttempt = 0
        manager.gatt.resetL2capRetryBudget()
        manager.gatt.lastSentProxyConfig = nil
        manager.gatt.lastProxyConfigWriteAt = 0
    }

    func discardSuspendedListener() {
        earlyChannel?.inputStream?.close()
        earlyChannel?.outputStream?.close()
        earlyChannel = nil
        suspendedPSM = 0
    }

    func resumeSuspendedListener() {
        guard manager.proxyInternetEnabled, suspendedPSM != 0, publishedPSM == 0, !isPublishingL2CAP,
              !discardPendingL2capPublication, manager.shouldRun, !manager.isStoppedByUser,
              !manager.acl.isAclResetTeardownInProgress else {
            discardSuspendedListener()
            return
        }
        publishedPSM = suspendedPSM
        suspendedPSM = 0
        listenerRecovery = .awaitingOpen
        manager.logMessage("Resuming encrypted L2CAP listener on PSM \(publishedPSM), changeId=\(manager.changeId), earlyChannel=\(earlyChannel != nil)")
        if let channel = earlyChannel {
            earlyChannel = nil
            handleL2capOpen(channel, error: nil)
        } else {
            manager.gatt.sendProxyConfigIfReady()
            manager.keepAlive.considerProxyFallback()
        }
    }

    // Only the second existing retry can replace an unconfirmed listener.
    // A fresh publication or an active session must never be torn down here.
    func replaceUnconfirmedListenerIfNeeded() -> Bool {
        guard listenerRecovery == .awaitingOpen, !isL2capSessionActiveOrStarting,
              publishedPSM != 0, manager.gatt.l2capRetryAttempt == 2,
              manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress,
              publishL2capForTesting != nil || manager.peripheralManager?.state == .poweredOn else { return false }
        manager.logMessage("No open on retained PSM \(publishedPSM); replacing encrypted listener once")
        unpublishL2capChannelIfNeeded()
        listenerRecovery = .replacing
        publishL2CAP()
        return true
    }

    func unpublishL2capChannelIfNeeded() {
        discardSuspendedListener()
        listenerRecovery = .idle
        stopL2capPublishTimers()
        if isPublishingL2CAP {
            discardPendingL2capPublication = true
            isPublishingL2CAP = false
        }
        manager.gatt.lastSentProxyConfig = nil
        manager.gatt.lastProxyConfigWriteAt = 0
        if publishedPSM != 0 {
            let psm = publishedPSM
            publishedPSM = 0
            unpublishL2capChannel(psm)
        }
    }

    private func unpublishL2capChannel(_ psm: CBL2CAPPSM) {
        if let unpublish = unpublishL2capForTesting {
            unpublish(psm)
        } else if let peripheral = manager.peripheralManager, peripheral.state == .poweredOn {
            peripheral.unpublishL2CAPChannel(psm)
        }
    }

    func stopL2capPublishTimers() {
        l2capPublishTimeoutTimer?.cancel()
        l2capPublishTimeoutTimer = nil
        l2capPublishRetryTimer?.cancel()
        l2capPublishRetryTimer = nil
    }

    func publishL2CAP() {
        guard manager.proxyInternetEnabled, manager.shouldRun,
              !manager.isStoppedByUser,
              !manager.acl.isAclResetTeardownInProgress,
              publishedPSM == 0,
              !isPublishingL2CAP,
              !discardPendingL2capPublication,
              !manager.keepAlive.peripheralRefreshPending,
              l2capPublishRetryTimer == nil,
              publishL2capForTesting != nil || manager.peripheralManager?.state == .poweredOn else { return }
        // A new publication supersedes any older channel still waiting for recovery.
        discardSuspendedListener()
        isPublishingL2CAP = true
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(deadline: .now() + (l2capPublishTimeoutForTesting ?? 4.0))
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            self.l2capPublishTimeoutTimer?.cancel()
            self.l2capPublishTimeoutTimer = nil
            // CoreBluetooth does not identify requests in its callback. Keep the request
            // outstanding until it completes or Bluetooth becomes unavailable.
            self.manager.logMessage("⚠️ L2CAP publish timed out; waiting for its callback or Bluetooth reset")
            self.manager.setDiagnostic(BridgeDiagnosticMapper.diagnostic(for: .l2capPublishFailed))
        }
        l2capPublishTimeoutTimer = timer
        timer.resume()
        manager.logMessage("📡 Publishing an encrypted L2CAP channel on iPhone...")
        if let publish = publishL2capForTesting {
            publish()
        } else {
            manager.peripheralManager?.publishL2CAPChannel(withEncryption: true)
        }
    }

    private func scheduleL2capPublishRetry(reason: String) {
        let delays = l2capPublishRetryDelaysForTesting ?? [1.5, 3.0, 6.0]
        guard !delays.isEmpty else { return }
        let index = min(l2capPublishRetryAttempt, delays.count - 1)
        let delay = delays[index]
        l2capPublishRetryAttempt = index + 1
        manager.logMessage("🔄 L2CAP publish retry in \(delay)s (\(reason))")
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(deadline: .now() + delay)
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            self.l2capPublishRetryTimer?.cancel()
            self.l2capPublishRetryTimer = nil
            self.publishL2CAP()
        }
        l2capPublishRetryTimer?.cancel()
        l2capPublishRetryTimer = timer
        timer.resume()
    }

    func handleL2capPublication(_ psm: CBL2CAPPSM, error: Error?, on peripheral: CBPeripheralManager?) {
        if let peripheral, peripheral !== manager.peripheralManager { return }
        guard isPublishingL2CAP || discardPendingL2capPublication else {
            if error == nil, psm != 0, psm != publishedPSM, psm != suspendedPSM {
                unpublishL2capChannel(psm)
            }
            return
        }
        stopL2capPublishTimers()
        let canPublish = manager.proxyInternetEnabled && manager.shouldRun && !manager.isStoppedByUser && !manager.acl.isAclResetTeardownInProgress
        let accept = isPublishingL2CAP && canPublish
        isPublishingL2CAP = false
        discardPendingL2capPublication = false
        guard error == nil, psm != 0 else {
            guard canPublish else { return }
            manager.logMessage("❌ Failed to publish L2CAP channel: \(error?.localizedDescription ?? "invalid PSM")")
            manager.setDiagnostic(BridgeDiagnosticMapper.diagnostic(for: .l2capPublishFailed))
            scheduleL2capPublishRetry(reason: "L2CAP publication failed")
            return
        }
        guard accept else {
            if psm != publishedPSM { unpublishL2capChannel(psm) }
            if canPublish { publishL2CAP() }
            return
        }
        l2capPublishRetryAttempt = 0
        publishedPSM = psm
        if listenerRecovery != .replacing { manager.gatt.resetL2capRetryBudget() }
        listenerRecovery = .idle
        manager.incrementChangeId()
        manager.logMessage("🎉 L2CAP channel published. PSM: \(psm) (changeId: \(manager.changeId))")
        manager.gatt.sendProxyConfigIfReady()
        manager.keepAlive.considerProxyFallback()
    }

    enum IncomingChannel: Equatable { case hold, accept, reject }

    func disposition(for psm: CBL2CAPPSM) -> IncomingChannel {
        guard manager.proxyInternetEnabled, psm != 0, manager.shouldRun, !manager.isStoppedByUser,
              !manager.acl.isAclResetTeardownInProgress else { return .reject }
        if psm == publishedPSM { return .accept }
        if psm == suspendedPSM, publishedPSM == 0, !isPublishingL2CAP { return .hold }
        return .reject
    }

    func handleL2capOpen(_ channel: CBL2CAPChannel?, error: Error?) {
        guard manager.proxyInternetEnabled, manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress else {
            channel?.inputStream?.close()
            channel?.outputStream?.close()
            return
        }
        guard let channel = channel, error == nil else {
            manager.logMessage("❌ Watch failed to open L2CAP channel: \(error?.localizedDescription ?? "")")
            manager.setDiagnostic(BridgeDiagnosticMapper.diagnostic(for: .l2capOpenFailed))
            channel?.inputStream?.close()
            channel?.outputStream?.close()
            if error != nil, publishedPSM != 0, manager.gatt.isWatchPeripheralConnected,
               manager.gatt.l2capRetryTimer == nil {
                manager.gatt.startL2capRetryTimer()
            }
            return
        }
        switch disposition(for: channel.psm) {
        case .hold:
            earlyChannel?.inputStream?.close()
            earlyChannel?.outputStream?.close()
            earlyChannel = channel
            manager.logMessage("Holding early L2CAP open on PSM \(channel.psm) until peripheral recovery")
            return
        case .reject:
            channel.inputStream?.close()
            channel.outputStream?.close()
            return
        case .accept:
            listenerRecovery = .idle
        }

        stopL2capPublishTimers()
        l2capPublishRetryAttempt = 0
        manager.gatt.stopDiscoveryTimeoutTimer()
        if manager.connector.scanTimeoutTimer != nil { manager.connector.stopScanning() }
        manager.connector.stopReconnectTimer()
        manager.gatt.stopL2capRetryTimer()
        manager.gatt.resetL2capRetryBudget()
        if manager.keepAlive.canRetryProxyFallback { manager.keepAlive.finishLegacyProbeBudget() }
        manager.connector.stopConnectTimeoutTimer()
        manager.gatt.stopServiceUnavailableRetryTimer()
        manager.connector.stopWatchCentralGraceTimer()
        manager.acl.clearWatchCentralOnlyWindow()
        manager.connector.reconnectAttempt = 0
        // .active tracks the BLE transport lifecycle; protocol readiness is
        // separate. Clear the previous session's ready state immediately.
        manager.onStateChange(false, true, "Connected to watch; waiting for SysProxy")
        manager.setConnectionState(.active)
        manager.setDiagnostic(nil)
        manager.logMessage("🔗 Watch connected to L2CAP channel (PSM \(channel.psm))")

        if let central = channel.peer as? CBCentral {
            if !manager.adaptive.isAdaptiveEpochActive || manager.adaptive.activeAdaptiveCentralID == central.identifier {
                manager.adaptive.keepAliveCentral = central
            }
            manager.adaptive.applyDesiredConnectionLatency(for: central)
        }
        v1Session?.stop()
        v1Session = nil

        manager.logMessage("🚀 Opening the native SysProxy session...")

        let watch = manager.connector.watchPeripheral
        let pacedSmallL2capWrites = WearSysProxyV1Session.requiresPacedSmallL2capWrites(
            watchName: watch?.state == .connected ? watch?.name : nil
        )
        let initialBleIntervalMs = manager.keepAlive.currentBleIntervalMs
        if pacedSmallL2capWrites {
            let initialDelayMs = Int((WearSysProxyV1Session.L2capWritePacer.interval(forBleIntervalMs: initialBleIntervalMs) * 1000).rounded())
            manager.logMessage("🐢 [SysProxy V1] Enabled paced L2CAP TX (182B / \(initialDelayMs)ms adaptive) for TicWatch E3")
        }

        weak var weakSession: WearSysProxyV1Session?
        let session = WearSysProxyV1Session(
            channel: channel,
            opcodes: manager.v1OpcodeConfig,
            framingMode: manager.v1FramingMode,
            sharedDnsCache: sharedDnsCache,
            dnsFastPathEnabled: manager.dnsFastPathEnabled,
            verboseStreamLogging: manager.verboseStreamLogging,
            pacedSmallL2capWrites: pacedSmallL2capWrites,
            initialBleIntervalMs: initialBleIntervalMs,
            internalLoopbackHandler: manager.internalLoopbackHandler,
            onStateChange: { [weak manager] first, second, text in
                manager?.bleQueue.async { [weak manager] in
                    guard let manager, let session = weakSession, manager.l2cap.v1Session === session else { return }
                    manager.onStateChange(first, second, text)
                }
            },
            onMetrics: { [weak manager] active, down, up, rtt in
                manager?.bleQueue.async { [weak manager] in
                    guard let manager, let session = weakSession, manager.l2cap.v1Session === session else { return }
                    manager.onMetrics(active, down, up, rtt)
                }
            },
            onLog: { [weak manager] msg in
                manager?.logMessage(msg)
            },
            onTrafficWake: { [weak manager] reason, onlyFromSleep in
                manager?.bleQueue.async { [weak manager] in
                    guard let manager, let session = weakSession, manager.l2cap.v1Session === session else { return }
                    manager.adaptive.handleV1Activity(reason: reason, onlyFromSleep: onlyFromSleep, refreshActiveBurst: true)
                }
            },
            onClose: { [weak manager] in
                manager?.bleQueue.async { [weak manager] in
                    guard let manager,
                          let session = weakSession,
                          manager.l2cap.v1Session === session else { return }
                    manager.onLinkLoss?(.channelClosed)
                    let closeMessage: String
                    switch session.closeReason {
                    case .txStallWatchdog:
                        closeMessage = "🔌 Companion SysProxy session closed locally by the TX stall watchdog"
                    case .peerDeliveryTimeout:
                        closeMessage = "🔌 Companion SysProxy session closed after an L Drop HELLO_ACK peer timeout"
                    case .streamError:
                        closeMessage = "🔌 Companion SysProxy session closed after a stream error"
                    case .peerClosed:
                        closeMessage = "🔌 Watch closed the Companion SysProxy session"
                    case .localStop:
                        closeMessage = "🔌 Companion SysProxy session closed locally"
                    }
                    manager.logMessage(closeMessage)
                    manager.l2cap.v1Session = nil
                    #if os(iOS)
                    manager.feature.setPeer(nil)
                    #endif
                    manager.l2cap.scheduleRecoveryAfterL2capClose()
                }
            }
        )
        weakSession = session
        livePeerID = (channel.peer as? CBCentral)?.identifier
        v1Session = session
        #if os(iOS)
        manager.feature.setPeer(livePeerID)
        manager.feature.validatePeer()
        #else
        if let peer = livePeerID ?? manager.connector.subscribedWatchID {
            manager.connector.ensureLivePeerAttachment(peer)
        }
        #endif
        session.start()

        manager.keepAlive.scheduleBleIntervalProbeWithRetryIfNeeded()
    }

    private func scheduleRecoveryAfterL2capClose() {
        let generation = manager.sessionGeneration
        let internetGeneration = manager.proxyInternetGeneration
        // A radio power-off can close the streams before the CoreBluetooth state callbacks.
        bleQueue.asyncAfter(deadline: .now() + .milliseconds(300)) { [weak manager] in
            guard let manager, manager.sessionGeneration == generation, manager.proxyInternetGeneration == internetGeneration,
                  manager.connector.effectiveCentralState == .poweredOn,
                  manager.keepAlive.effectivePeripheralState == .poweredOn,
                  !manager.l2cap.isL2capSessionActiveOrStarting else { return }
            manager.l2cap.recoverAfterL2capClose(aclConnected: manager.connector.watchPeripheral?.state == .connected)
        }
    }

    func recoverAfterL2capClose(aclConnected: Bool) {
        guard manager.shouldRun else {
            manager.setConnectionState(.idle)
            manager.onStateChange(false, false, WearSysProxyManager.stoppedStatusSentinel)
            return
        }
        guard manager.proxyInternetEnabled, !manager.acl.isAclResetTeardownInProgress else { return }

        manager.setDiagnostic(BridgeDiagnosticMapper.diagnostic(for: .l2capChannelClosed))
        manager.keepAlive.ensureKeepAliveServiceAndAdvertising()
        manager.keepAlive.considerProxyFallback()
        if manager.keepAlive.canRetryProxyFallback {
            manager.connector.stopReconnectTimer()
            manager.onStateChange(false, true, "Waiting for SysProxy to reopen over KeepAlive…")
            if publishedPSM == 0 {
                publishL2CAP()
            } else {
                manager.gatt.retryProxyConfigOnBleQueue()
            }
            return
        }
        if aclConnected {
            manager.connector.stopReconnectTimer()
            if publishedPSM > 0, manager.gatt.configCharacteristic != nil {
                manager.onStateChange(false, true, "Waiting for SysProxy to reopen…")
                manager.gatt.retryProxyConfigOnBleQueue()
            } else {
                if publishedPSM == 0 && manager.peripheralManager?.state == .poweredOn {
                    publishL2CAP()
                }
                manager.gatt.discoverAttempts = 1
                manager.setConnectionState(.discovering)
                manager.onStateChange(false, true, "Checking for ProxyGattServer after L2CAP closed...")
                if let peripheral = manager.connector.watchPeripheral {
                    manager.gatt.startDiscoveryTimeoutTimer(for: peripheral)
                    peripheral.discoverServices(nil)
                }
            }
        } else if manager.connector.reconnectTimer == nil {
            manager.connector.scheduleReconnect(reason: "L2CAP session closed")
        }
    }

    func startPathMonitorIfNeeded() {
        if manager.proxyInternetEnabled && pathMonitor == nil {
            let monitor = NWPathMonitor()
            monitor.pathUpdateHandler = { [weak manager, weak monitor] path in
                guard let manager, let monitor = monitor, manager.shouldRun, manager.l2cap.pathMonitor === monitor else { return }
                if manager.l2cap.sharedDnsCache.updateNetworkPathEpoch(path: path) {
                    manager.l2cap.v1Session?.dnsPathDidChange()
                    manager.logMessage("🌐 Network interface changed (epoch \(manager.l2cap.sharedDnsCache.pathEpoch)); DNS cache cleared")
                }
            }
            pathMonitor = monitor
            monitor.start(queue: bleQueue)
        }
    }

    func stopPathMonitor() {
        pathMonitor?.cancel()
        pathMonitor = nil
    }

    func setDnsFastPathEnabled(_ enabled: Bool) {
        v1Session?.setDnsFastPathEnabled(enabled)
    }

    func setVerboseStreamLogging(_ enabled: Bool) {
        v1Session?.setVerboseStreamLogging(enabled)
    }
}
