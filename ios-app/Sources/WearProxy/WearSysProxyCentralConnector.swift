import CoreBluetooth
import Foundation

protocol LivePeerHandle: AnyObject {
    var identifier: UUID { get }
    var state: CBPeripheralState { get }
}

extension CBPeripheral: LivePeerHandle {}

internal final class WearSysProxyCentralConnector {
    weak var manager: WearSysProxyManager!
    let bleQueue: DispatchQueue

    init(queue: DispatchQueue) {
        bleQueue = queue
    }

    var watchPeripheral: CBPeripheral?
    var reconnectAttempt: Int = 0
    var reconnectTimer: DispatchSourceTimer?
    static let scanWindowSeconds = 12.0
    var scanWindowForTesting: TimeInterval?
    var scanStopForTesting: (() -> Void)?
    var scanTimeoutTimer: DispatchSourceTimer?
    var connectTimeoutTimer: DispatchSourceTimer?
    var pendingConnectPeripheralID: UUID?
    var recentlyTimedOutPeripheralIDs: [UUID: Date] = [:]
    var watchCentralGraceTimer: DispatchSourceTimer?
    var simulatedCentralStateForTesting: CBManagerState?
    var connectTimeoutForTesting: TimeInterval?
    var effectiveCentralState: CBManagerState {
        simulatedCentralStateForTesting ?? manager.centralManager?.state ?? .unknown
    }

    var expectedDisconnectIDs = Set<UUID>()
    func disconnectRecoveryAction(now: Date = Date()) -> WearSysProxyManager.DisconnectRecoveryAction {
        guard manager.shouldRun else {
            return .stopIdle
        }
        if manager.acl.isAclResetTeardownWindowActive(now: now) {
            return .waitForAclResetTeardown
        }
        if manager.acl.shouldBypassCentralSearchForWatchCentral(now: now) {
            return .maintainWatchCentralGraceWindow
        }
        if manager.l2cap.isL2capSessionActiveOrStarting {
            return .ignoreWhileL2capActive
        }
        return .scheduleCentralReconnect
    }

    func canReuse(_ peripheral: CBPeripheral) -> Bool {
        WearSysProxyManager.canReuseWatch(
            name: peripheral.name ?? "", serviceUUIDs: peripheral.services?.map(\.uuid) ?? []
        )
    }

    // Only a confirmed subscription owns the selected slot across scans and retries.
    // Unknown subscriptions remain provisional in CoreBluetooth's subscriber list.
    var selectedSubscriberID: UUID? {
        didSet {
            if oldValue != selectedSubscriberID { cancelLivePeerAttachment() }
        }
    }

    var subscribedWatchID: UUID? {
        guard let id = selectedSubscriberID,
              manager.keepAlive.keepAliveCharacteristic?.subscribedCentrals?.contains(where: { $0.identifier == id }) == true
        else { return nil }
        return id
    }

    func releaseUnverifiedWatch(_ old: CBPeripheral) {
        guard old.identifier == watchPeripheral?.identifier else { return }
        stopConnectTimeoutTimer()
        manager.gatt.stopDiscoveryTimeoutTimer()
        manager.gatt.stopServiceUnavailableRetryTimer()
        manager.gatt.stopL2capRetryTimer()
        manager.keepAlive.resetProxyFallback()
        manager.gatt.lastDiscoveredServiceUUIDs = []
        disconnectPeripheral(old, expectDisconnect: true)
        manager.setConnectionState(.searching)
    }

    /// A presently attached legacy watch must not be displaced by an unrelated
    /// raw subscriber, even when its discovery callback is still outstanding.
    private var currentLegacyPeerID: UUID? {
        guard let old = watchPeripheral else { return nil }
        let saved = manager.savedWatchPeripheralUUID()
        let hasProxy = manager.gatt.configCharacteristic != nil ||
            old.services?.contains(where: { $0.uuid == WearSysProxyManager.serviceUUID }) == true
        guard hasProxy || old.identifier == saved else { return nil }
        return old.identifier
    }

    private func subscriberAdmission(_ id: UUID, candidate: CBPeripheral?, featureConfirmed: Bool,
                                     isSubscribed: Bool) -> WearSysProxyManager.KeepAliveSubscriberAdmission {
        let subscribed = subscribedWatchID
        let live = manager.l2cap.livePeerID
        let saved = manager.savedWatchPeripheralUUID()
        return WearSysProxyManager.keepAliveSubscriberAdmission(
            id, subscribed: subscribed, live: live, saved: saved, currentLegacy: currentLegacyPeerID,
            hasWearService: subscribed != id && live != id && saved != id && hasConnectedWearService(id),
            featureConfirmed: featureConfirmed, reusable: candidate.map { canReuse($0) } ?? true,
            isSubscribed: isSubscribed
        )
    }

    private func peripheral(for id: UUID) -> CBPeripheral? {
        guard let central = manager.centralManager, central.state == .poweredOn else { return nil }
        return central.retrievePeripherals(withIdentifiers: [id]).first
    }

    private func currentKeepAliveSubscriber(_ id: UUID) -> CBCentral? {
        manager.keepAlive.keepAliveCharacteristic?.subscribedCentrals?.first(where: { $0.identifier == id })
    }

    // FeatureChannel still independently checks the encrypted output subscriber,
    // pins the negotiating UUID and validates the complete READY acknowledgement.
    func canNegotiateFeaturePeer(_ id: UUID) -> Bool {
        guard manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress else { return false }
        if isVerifiedKeepAlivePeer(id) { return true }
        return subscriberAdmission(id, candidate: peripheral(for: id), featureConfirmed: false,
                                   isSubscribed: currentKeepAliveSubscriber(id) != nil) != .rejected
    }

    func confirmNegotiatedFeaturePeer(_ id: UUID) -> Bool {
        guard canNegotiateFeaturePeer(id) else { return false }
        guard let subscriber = currentKeepAliveSubscriber(id) else {
            // A positively identified legacy/live watch need not subscribe to KeepAlive
            // to negotiate its encrypted Feature connection.
            return isVerifiedKeepAlivePeer(id)
        }
        guard selectKeepAliveSubscriber(subscriber, featureConfirmed: true) else { return false }
        finishConfirmedSubscription(subscriber)
        return true
    }

    func promoteServiceVerifiedSubscriber(_ id: UUID) {
        guard subscribedWatchID != id, let subscriber = currentKeepAliveSubscriber(id),
              hasConnectedWearService(id), selectKeepAliveSubscriber(subscriber) else { return }
        finishConfirmedSubscription(subscriber)
        #if os(iOS)
        manager.feature.validatePeer()
        #endif
    }

    private func finishConfirmedSubscription(_ subscriber: CBCentral) {
        manager.adaptive.applyDesiredConnectionLatency(for: subscriber)
        manager.keepAlive.requestBleIntervalProbeIfNeeded()
        manager.keepAlive.considerProxyFallback()
        if manager.callStateMonitor.hasActiveCall {
            manager.keepAlive.sendPhoneCallStateNotification(active: true, to: subscriber)
        }
    }

    func selectKeepAliveSubscriber(_ subscriber: CBCentral) -> Bool {
        selectKeepAliveSubscriber(subscriber, featureConfirmed: false)
    }

    private func selectKeepAliveSubscriber(_ subscriber: CBCentral, featureConfirmed: Bool) -> Bool {
        guard manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress else { return false }
        let id = subscriber.identifier
        let candidate = peripheral(for: id)
        // The delegate callback/restored subscription is evidence of subscription,
        // not identity. Confirm only independent service or protected Feature proof.
        guard subscriberAdmission(id, candidate: candidate, featureConfirmed: featureConfirmed,
                                  isSubscribed: true) == .confirmed else { return false }
        let live = manager.l2cap.isL2capSessionActiveOrStarting || manager.l2cap.v1Session?.isChannelOpen == true
        if let old = watchPeripheral, old.identifier != id {
            let hasProxy = manager.gatt.configCharacteristic != nil ||
                old.services?.contains(where: { $0.uuid == WearSysProxyManager.serviceUUID }) == true
            guard WearSysProxyManager.shouldReplaceWatch(current: old.identifier, subscriber: id,
                                                        hasProxy: hasProxy, liveChannel: live) else { return false }
            manager.logMessage("Switching from unverified BLE candidate to KeepAlive subscriber")
            releaseUnverifiedWatch(old)
        }
        if let previous = selectedSubscriberID ?? manager.adaptive.activeAdaptiveCentralID ?? manager.adaptive.keepAliveCentral?.identifier,
           previous != id {
            guard !live else { return false }
            manager.adaptive.clearAdaptiveConnection()
            manager.keepAlive.resetProxyFallback()
        }
        selectedSubscriberID = id
        manager.adaptive.keepAliveCentral = subscriber
        clearConnectTimedOut(id)
        // Never fall back to a different device when this peer isn't visible as a peripheral yet.
        if watchPeripheral == nil, !live {
            if let candidate {
                connectToWatch(candidate)
            } else {
                prepareForWatchConnection()
            }
        }
        if live {
            if liveRetryCount > Self.liveRetryDelays.count { liveRetryCount = 0 }
            ensureLivePeerAttachment(id)
        }
        return true
    }

    private struct LivePeerAttempt: Equatable {
        let peer: UUID
        let generation: Int
        let session: ObjectIdentifier
    }

    private var liveAttempt: LivePeerAttempt?
    private var pendingLivePeripheral: (any LivePeerHandle)?
    private var retiredLivePeripherals: [ObjectIdentifier: any LivePeerHandle] = [:]
    private var liveRetry: DispatchSourceTimer?
    private var liveRetryToken: UUID?
    private var liveRetryCount = 0
    private var liveAttachmentBlocked = false
    static let liveRetryDelays: [TimeInterval] = [2, 5, 15]

    struct LivePeerTestingTransport {
        let session: NSObject
        let channelPeer: UUID
        let selectedPeer: UUID?
        let retrieve: (UUID) -> (any LivePeerHandle)?
        let connect: (any LivePeerHandle) -> Void
        let attach: (any LivePeerHandle) -> Void
    }

    var livePeerTestingTransport: LivePeerTestingTransport? {
        didSet { cancelLivePeerAttachment() }
    }

    private var hasLiveSession: Bool {
        manager.l2cap.isL2capSessionActiveOrStarting || livePeerTestingTransport != nil
    }

    static func matchesLivePeer(_ peer: UUID, channelPeer: UUID?, selectedPeer: UUID?) -> Bool {
        (channelPeer == peer || selectedPeer == peer) &&
            (channelPeer == nil || channelPeer == peer) &&
            (selectedPeer == nil || selectedPeer == peer)
    }

    private func currentLiveAttempt(_ peer: UUID) -> LivePeerAttempt? {
        guard manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress,
              effectiveCentralState == .poweredOn else { return nil }
        let channelPeer = livePeerTestingTransport?.channelPeer ?? manager.l2cap.livePeerID
        let selectedPeer = livePeerTestingTransport?.selectedPeer ?? subscribedWatchID
        guard Self.matchesLivePeer(peer, channelPeer: channelPeer, selectedPeer: selectedPeer),
              let session = livePeerTestingTransport.map({ ObjectIdentifier($0.session) }) ??
                manager.l2cap.v1Session.map({ ObjectIdentifier($0) }) else { return nil }
        return .init(peer: peer, generation: manager.sessionGeneration, session: session)
    }

    func cancelLivePeerAttachment() {
        liveRetry?.cancel()
        liveRetry = nil
        liveRetryToken = nil
        liveRetryCount = 0
        liveAttachmentBlocked = false
        if let peripheral = pendingLivePeripheral {
            // CoreBluetooth callbacks carry no attempt token. Drain the old
            // callback before adopting this object into another session.
            retiredLivePeripherals[ObjectIdentifier(peripheral)] = peripheral
            if manager.isStoppedByUser, peripheral.state == .connecting, let peripheral = peripheral as? CBPeripheral {
                manager.centralManager?.cancelPeripheralConnection(peripheral)
            }
        }
        pendingLivePeripheral = nil
        liveAttempt = nil
    }

    func ensureLivePeerAttachment(_ peerID: UUID) {
        dispatchPrecondition(condition: .onQueue(bleQueue))
        guard let attempt = currentLiveAttempt(peerID) else { return }
        if liveAttempt != attempt {
            cancelLivePeerAttachment()
            liveAttempt = attempt
        }
        if let current = watchPeripheral, current.state == .connected {
            return
        }
        guard !liveAttachmentBlocked, pendingLivePeripheral == nil, liveRetry == nil,
              liveRetryCount <= Self.liveRetryDelays.count else { return }

        let candidate: (any LivePeerHandle)?
        if let transport = livePeerTestingTransport {
            candidate = transport.retrieve(peerID)
        } else if let current = watchPeripheral, current.identifier == peerID,
                  current.state == .connecting || current.state == .disconnecting {
            candidate = current
        } else {
            candidate = manager.centralManager?.retrievePeripherals(withIdentifiers: [peerID]).first
        }
        guard let candidate, candidate.identifier == peerID else {
            scheduleLivePeerRetry(attempt)
            return
        }
        guard isReusableLivePeer(candidate) else { return }
        guard retiredLivePeripherals[ObjectIdentifier(candidate)] == nil else {
            scheduleLivePeerRetry(attempt)
            return
        }
        // A previously requested cancellation must finish before adoption.
        if expectedDisconnectIDs.contains(peerID) {
            pendingLivePeripheral = candidate
            return
        }
        switch candidate.state {
        case .connected:
            attachLivePeripheral(candidate)
        case .connecting, .disconnecting:
            pendingLivePeripheral = candidate
        case .disconnected:
            pendingLivePeripheral = candidate
            if let transport = livePeerTestingTransport { transport.connect(candidate) }
            else if let peripheral = candidate as? CBPeripheral { manager.centralManager?.connect(peripheral, options: nil) }
        @unknown default:
            break
        }
    }

    private func scheduleLivePeerRetry(_ attempt: LivePeerAttempt) {
        guard liveRetry == nil, !liveAttachmentBlocked else { return }
        guard Self.liveRetryDelays.indices.contains(liveRetryCount) else {
            liveRetryCount = Self.liveRetryDelays.count + 1
            return
        }
        let delay = Self.liveRetryDelays[liveRetryCount]
        liveRetryCount += 1
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(deadline: .now() + delay)
        let token = UUID()
        liveRetryToken = token
        timer.setEventHandler { [weak self] in self?.runLiveRetry(attempt, token: token) }
        liveRetry = timer
        timer.resume()
    }

    private func runLiveRetry(_ attempt: LivePeerAttempt, token: UUID) {
        guard liveRetryToken == token else { return }
        liveRetryToken = nil
        liveRetry?.cancel()
        liveRetry = nil
        guard currentLiveAttempt(attempt.peer) == attempt else { return }
        ensureLivePeerAttachment(attempt.peer)
    }

    func fireLivePeerRetryForTesting() {
        guard let attempt = liveAttempt, let token = liveRetryToken else { return }
        runLiveRetry(attempt, token: token)
    }

    private func isReusableLivePeer(_ peripheral: any LivePeerHandle) -> Bool {
        if let actual = peripheral as? CBPeripheral { return canReuse(actual) }
        return livePeerTestingTransport != nil
    }

    private func attachLivePeripheral(_ handle: any LivePeerHandle) {
        pendingLivePeripheral = nil
        liveRetry?.cancel()
        liveRetry = nil
        liveRetryToken = nil
        liveRetryCount = 0
        if let transport = livePeerTestingTransport { transport.attach(handle) }
        guard let peripheral = handle as? CBPeripheral else { return }
        watchPeripheral = peripheral
        peripheral.delegate = manager
        #if os(iOS)
        manager.feature.refreshConnectedPeer()
        #endif
    }

    @discardableResult
    func consumeLiveAttachmentCallback(_ peripheral: any LivePeerHandle, connected: Bool, error: Error? = nil) -> Bool {
        if retiredLivePeripherals.removeValue(forKey: ObjectIdentifier(peripheral)) != nil { return true }
        guard hasLiveSession else { return false }
        guard let attempt = liveAttempt, currentLiveAttempt(peripheral.identifier) == attempt else { return true }
        let pending = pendingLivePeripheral === peripheral
        let installed = watchPeripheral === (peripheral as? CBPeripheral) && watchPeripheral != nil
        let cancelled = expectedDisconnectIDs.contains(peripheral.identifier)
        guard pending || installed || (!connected && cancelled) else { return true }
        if connected {
            if peripheral.state == .connected, !cancelled, isReusableLivePeer(peripheral) {
                attachLivePeripheral(peripheral)
            }
            return true
        }

        if pending || cancelled { pendingLivePeripheral = nil }
        expectedDisconnectIDs.remove(peripheral.identifier)
        if installed {
            watchPeripheral = nil
            #if os(iOS)
            manager.featureChannel.recordLinkLoss(.watchDisconnected, peerID: peripheral.identifier)
            manager.feature.refreshConnectedPeer()
            #endif
        }
        // Pairing removal and encryption timeout are link errors 14 and 15.
        if let failure = error as NSError?,
           failure.domain == CBATTErrorDomain ||
           (failure.domain == CBErrorDomain && [14, 15].contains(failure.code)) {
            liveAttachmentBlocked = true
            liveRetry?.cancel()
            liveRetry = nil
            liveRetryToken = nil
        } else {
            scheduleLivePeerRetry(attempt)
        }
        return true
    }

    private func hasConnectedWearService(_ id: UUID) -> Bool {
        guard let central = manager.centralManager, central.state == .poweredOn else { return false }
        let services = [WearSysProxyManager.serviceUUID] + WearSysProxyManager.wearSpecificServices
        if let candidate = central.retrievePeripherals(withIdentifiers: [id]).first,
           candidate.state == .connected, canReuse(candidate),
           candidate.services?.contains(where: { services.contains($0.uuid) }) == true {
            return true
        }
        return central.retrieveConnectedPeripherals(withServices: services)
            .contains(where: { $0.identifier == id && canReuse($0) })
    }

    func isVerifiedKeepAlivePeer(_ id: UUID) -> Bool {
        if let currentLegacy = currentLegacyPeerID, currentLegacy != id { return false }
        let candidate = peripheral(for: id)
        let subscribed = subscribedWatchID
        let live = manager.l2cap.livePeerID
        let saved = manager.savedWatchPeripheralUUID()
        // Do not perform service inventory for each read of an already bound peer.
        let needsServiceEvidence = subscribed == nil && live == nil && saved == nil
        return WearSysProxyManager.isVerifiedKeepAlivePeer(
            id, subscribed: subscribed, live: live, saved: saved,
            hasWearService: needsServiceEvidence && hasConnectedWearService(id),
            reusable: candidate.map { canReuse($0) } ?? true
        )
    }

    func reattachWatchOnActiveAclIfNeeded(for watchCentral: CBCentral, reason: String) {
        guard manager.shouldRun,
              !manager.acl.isAclResetTeardownInProgress,
              watchPeripheral == nil,
              !manager.l2cap.isL2capSessionActiveOrStarting,
              let central = manager.centralManager,
              central.state == .poweredOn,
              isVerifiedKeepAlivePeer(watchCentral.identifier),
              let directPeripheral = central.retrievePeripherals(withIdentifiers: [watchCentral.identifier]).first,
              canReuse(directPeripheral), !isConnectTimedOutRecently(directPeripheral.identifier) else {
            return
        }
        // Never substitute a different device for this reader; ordinary discovery
        // remains responsible for finding an actual watch if it is unavailable.
        manager.acl.clearWatchCentralOnlyWindow()
        stopWatchCentralGraceTimer()
        stopReconnectTimer()
        let name = directPeripheral.name ?? ""
        let label = name.isEmpty ? watchCentral.identifier.uuidString : name
        manager.logMessage("⚡️ Watch \(reason) — reattaching to Watch-initiated ACL (\(label))...")
        connectToWatch(directPeripheral)
    }

    func reattachForFinalLegacyProbe() {
        guard let id = subscribedWatchID,
              let central = manager.centralManager, central.state == .poweredOn,
              let peripheral = central.retrievePeripherals(withIdentifiers: [id]).first,
              canReuse(peripheral) else { return }
        connectToWatch(peripheral)
    }

    // MARK: - GATT Client (CBCentralManagerDelegate)

    func findAlreadyConnectedWatch(in central: CBCentralManager) -> (peripheral: CBPeripheral, logMessage: String)? {
        if let id = subscribedWatchID {
            guard let peer = central.retrievePeripherals(withIdentifiers: [id]).first,
                  canReuse(peer), !isConnectTimedOutRecently(id) else { return nil }
            return (peer, "Reattaching to KeepAlive subscriber")
        }
        // Prioritize a connected ProxyGattServer over a cached or name-only match.
        let savedUUID = manager.savedWatchPeripheralUUID()
        let directConnected = central.retrieveConnectedPeripherals(withServices: [WearSysProxyManager.serviceUUID])
            .filter { !WearSysProxyManager.isAppleWatchName($0.name ?? "") && !isConnectTimedOutRecently($0.identifier) }
        if let p = directConnected.first(where: { $0.identifier == savedUUID }) ?? directConnected.first {
            let name = p.name ?? ""
            return (p, "⌚️ Found a connected Watch with the target service: \(name.isEmpty ? "Wear OS Watch (Proxy Service)" : name)")
        }

        if let savedUUID,
           let known = central.retrievePeripherals(withIdentifiers: [savedUUID]).first,
           known.state == .connected, canReuse(known), !isConnectTimedOutRecently(savedUUID) {
            return (known, "⌚️ Reusing verified Watch BLE connection")
        }

        // Fallback for watches with no advertised ProxyGattServer.
        let wearConnected = central.retrieveConnectedPeripherals(withServices: WearSysProxyManager.wearSpecificServices)
        let wearIDs = Set(wearConnected.map(\.identifier))
        let appleIDs = Set(central.retrieveConnectedPeripherals(withServices: Array(WearSysProxyManager.appleWatchServices))
            .map(\.identifier))
        let otherConnected = central.retrieveConnectedPeripherals(withServices: WearSysProxyManager.standardWatchServiceUUIDs)
        for p in otherConnected where !isConnectTimedOutRecently(p.identifier) {
            // System-connected peripherals can be returned before their service objects exist.
            guard !appleIDs.contains(p.identifier) || wearIDs.contains(p.identifier) else { continue }
            let name = p.name ?? ""
            if manager.isTargetWatch(name: name, peripheral: p) {
                return (p, "⌚️ Found a connected Watch: \(name.isEmpty ? "Wear OS Watch" : name)")
            }
        }

        return nil
    }

    func beginSearch() {
        guard manager.shouldRun,
              !manager.acl.isAclResetTeardownInProgress,
              manager.connectionState != .serviceUnavailable,
              !manager.keepAlive.canRetryProxyFallback,
              let central = manager.centralManager,
              central.state == .poweredOn else { return }
        guard watchPeripheral == nil, !manager.l2cap.isL2capSessionActiveOrStarting else { return }

        stopReconnectTimer()
        manager.setConnectionState(.searching)
        manager.keepAlive.ensureKeepAliveServiceAndAdvertising()
        guard watchPeripheral == nil, !manager.keepAlive.canRetryProxyFallback else { return }

        let remainingWatchCentral = manager.acl.remainingWatchCentralOnlySeconds()
        if remainingWatchCentral > 0 {
            if watchCentralGraceTimer == nil {
                startWatchCentralGraceWindow(
                    central,
                    duration: remainingWatchCentral,
                    skipAlreadyConnectedCheck: true
                )
            }
            return
        }
        manager.acl.clearWatchCentralOnlyWindow()

        if let match = findAlreadyConnectedWatch(in: central) {
            stopWatchCentralGraceTimer()
            manager.logMessage(match.logMessage)
            connectToWatch(match.peripheral)
            return
        }

        startWatchCentralGraceWindow(central)
    }

    func startWatchCentralGraceWindow(
        _ central: CBCentralManager?,
        duration: TimeInterval = WearSysProxyManager.watchCentralGraceWindowSeconds,
        skipAlreadyConnectedCheck: Bool = false
    ) {
        stopWatchCentralGraceTimer()
        let generation = manager.sessionGeneration
        let effectiveDuration = max(0.1, duration)
        let statusMsg: String
        let logMsg: String
        if skipAlreadyConnectedCheck {
            let secs = max(1, Int(effectiveDuration.rounded()))
            statusMsg = "Waiting for Watch to initiate a 15ms connection (7A1F0010, \(secs)s)..."
            logMsg = "⏳ \(statusMsg)"
        } else {
            statusMsg = "Waiting for Watch BLE central (\(WearSysProxyManager.watchCentralGraceWindowSeconds)s)..."
            logMsg = "⏳ Waiting for Watch to initiate BLE ACL (KeepAlive 7A1F0010, \(WearSysProxyManager.watchCentralGraceWindowSeconds)s)..."
        }

        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(deadline: .now() + effectiveDuration, leeway: .milliseconds(250))
        timer.setEventHandler { [weak manager] in
            guard let manager,
                  manager.shouldRun,
                  manager.sessionGeneration == generation,
                  manager.connectionState != .serviceUnavailable,
                  manager.connector.watchPeripheral == nil,
                  !manager.l2cap.isL2capSessionActiveOrStarting else { return }
            manager.connector.watchCentralGraceTimer = nil
            manager.acl.clearWatchCentralOnlyWindow()
            if skipAlreadyConnectedCheck {
                manager.logMessage("⌛️ No 7A1F0011 subscription after 10s; resuming standard BLE scan")
            }
            guard let currentCentral = manager.centralManager,
                  currentCentral.state == .poweredOn else { return }
            if let match = manager.connector.findAlreadyConnectedWatch(in: currentCentral) {
                manager.logMessage(match.logMessage)
                manager.connector.connectToWatch(match.peripheral)
                return
            }
            manager.connector.startScanningNow(currentCentral)
        }
        watchCentralGraceTimer = timer
        timer.resume()
        manager.logMessage(logMsg)
        manager.onStateChange(true, false, statusMsg)
    }

    func stopWatchCentralGraceTimer() {
        watchCentralGraceTimer?.cancel()
        watchCentralGraceTimer = nil
    }

    func startScanningNow(_ central: CBCentralManager) {
        guard manager.shouldRun, scanTimeoutTimer == nil,
              !manager.acl.isAclResetTeardownInProgress,
              manager.connectionState != .serviceUnavailable,
              !manager.l2cap.isL2capSessionActiveOrStarting,
              watchPeripheral == nil,
              !manager.l2cap.isL2capSessionActiveOrStarting,
              !manager.acl.shouldBypassCentralSearchForWatchCentral(),
              central.state == .poweredOn else { return }
        manager.onStateChange(true, false, "Searching for Watch (Wear Proxy)...")
        manager.logMessage("🔍 Scanning for ProxyGattServer over BLE...")
        central.scanForPeripherals(
            withServices: nil,
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
        armScanTimeout()
    }

    func cancelScanTimeout() {
        scanTimeoutTimer?.cancel()
        scanTimeoutTimer = nil
    }

    func stopScanning() {
        cancelScanTimeout()
        manager.centralManager?.stopScan()
        scanStopForTesting?()
        scanStopForTesting = nil
    }

    func armScanTimeout() {
        cancelScanTimeout()
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(deadline: .now() + (scanWindowForTesting ?? Self.scanWindowSeconds),
                       leeway: .milliseconds(250))
        timer.setEventHandler { [weak manager] in
            guard let manager else { return }
            guard manager.shouldRun, manager.connector.watchPeripheral == nil, !manager.l2cap.isL2capSessionActiveOrStarting else {
                manager.connector.cancelScanTimeout()
                return
            }
            manager.connector.stopScanning()
            manager.setDiagnostic(BridgeDiagnosticMapper.diagnostic(for: .watchNotFound))
            manager.connector.scheduleReconnect(reason: "BLE scan timed out before finding Watch")
        }
        scanTimeoutTimer = timer
        timer.resume()
    }

    func handleCentralBluetoothUnavailable(statusText: String, isPoweredOff: Bool) {
        cancelScanTimeout()
        cancelLivePeerAttachment()
        manager.adaptive.clearAdaptiveConnection()
        manager.sessionGeneration &+= 1
        manager.acl.stopAclResetTimers()
        manager.acl.isAclResetTeardownInProgress = false
        stopReconnectTimer()
        stopConnectTimeoutTimer()
        manager.gatt.stopServiceUnavailableRetryTimer()
        recentlyTimedOutPeripheralIDs.removeAll()
        manager.gatt.stopL2capRetryTimer()
        manager.gatt.stopDiscoveryTimeoutTimer()
        manager.l2cap.stopL2capPublishTimers()
        stopWatchCentralGraceTimer()
        manager.acl.clearWatchCentralOnlyWindow()
        manager.l2cap.v1Session?.stop()
        manager.l2cap.v1Session = nil
        #if os(iOS)
        manager.feature.endSession()
        #endif
        watchPeripheral = nil
        manager.gatt.resetInvalidHandleRecovery()
        manager.gatt.configCharacteristic = nil
        manager.gatt.pingCharacteristic = nil
        manager.gatt.hasLoggedPingNotify = false
        manager.keepAlive.pendingKeepAliveProbeNotify = false
        manager.keepAlive.pendingAdaptiveReprobeNotify = false
        pendingConnectPeripheralID = nil
        manager.keepAlive.stopBleIntervalProbeTimer()
        expectedDisconnectIDs.removeAll()
        if isPoweredOff { manager.onLinkLoss?(.bluetoothOff) }
        if isPoweredOff || effectiveCentralState == .resetting {
            manager.l2cap.bluetoothUnavailable(preserveListener: effectiveCentralState == .poweredOff)
            manager.keepAlive.resetKeepAliveGattState(preserveRegistration: effectiveCentralState == .poweredOff)
        }
        manager.keepAlive.resetBleIntervalIfNeeded()
        manager.setConnectionState(.idle)
        manager.logMessage("⚠️ \(statusText)")
        manager.onStateChange(false, false, statusText)
    }

    #if os(iOS)
    func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        guard central === manager.centralManager, manager.shouldRun, !manager.isStoppedByUser else { return }
        if manager.l2cap.isL2capSessionActiveOrStarting {
            if let peer = manager.l2cap.livePeerID ?? subscribedWatchID { ensureLivePeerAttachment(peer) }
            return
        }
        if let peripherals = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] {
            let savedUUID = manager.savedWatchPeripheralUUID()
            let selected = subscribedWatchID
            let eligible = peripherals.filter { canReuse($0) && (selected == nil || $0.identifier == selected) }
            guard let target = eligible.first(where: { $0.identifier == savedUUID })
                ?? eligible.first(where: { manager.isTargetWatch(name: $0.name ?? "", peripheral: $0) })
            else { return }
            watchPeripheral = target
            target.delegate = manager
            manager.logMessage("♻️ Restored Watch BLE central state (\(target.name ?? target.identifier.uuidString), state=\(target.state.rawValue))")
        }
    }
    #endif

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard central === manager.centralManager else { return }
        switch central.state {
        case .poweredOn:
            if let diag = manager.currentDiagnostic,
               diag.code == .bluetoothPoweredOff || diag.code == .bluetoothUnauthorized ||
               diag.code == .bluetoothUnsupported || diag.code == .bluetoothResetting {
                manager.setDiagnostic(nil)
            }
            manager.logMessage("✅ Central manager powered on")
            guard manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress else { return }
            if manager.l2cap.isL2capSessionActiveOrStarting {
                if let peer = manager.l2cap.livePeerID ?? subscribedWatchID { ensureLivePeerAttachment(peer) }
                return
            }
            if let restored = watchPeripheral {
                if restored.state == .connected {
                    restored.delegate = manager
                    if !manager.proxyInternetEnabled {
                        manager.setConnectionState(.active)
                        #if os(iOS)
                        manager.feature.refreshConnectedPeer()
                        #endif
                        return
                    }
                    if !manager.l2cap.isL2capSessionActiveOrStarting && !manager.acl.isAclResetTeardownInProgress {
                        manager.gatt.discoverAttempts = 1
                        manager.setConnectionState(.discovering)
                        manager.onStateChange(false, true, "Checking for ProxyGattServer on restored BLE connection...")
                        manager.gatt.startDiscoveryTimeoutTimer(for: restored)
                        restored.discoverServices(nil)
                    }
                } else if restored.state == .connecting {
                    manager.setConnectionState(.connecting)
                    startConnectTimeoutTimer(for: restored.identifier, peripheral: restored)
                } else {
                    watchPeripheral = nil
                    if manager.shouldRun && !manager.acl.isAclResetTeardownInProgress && manager.connectionState != .serviceUnavailable && reconnectTimer == nil {
                        beginSearch()
                    }
                }
            } else if manager.shouldRun && !manager.acl.isAclResetTeardownInProgress && manager.connectionState != .serviceUnavailable && reconnectTimer == nil {
                beginSearch()
            }
        case .poweredOff:
            manager.setDiagnostic(BridgeDiagnosticMapper.mapBluetoothState(.poweredOff))
            handleCentralBluetoothUnavailable(statusText: "Bluetooth is turned off", isPoweredOff: true)
        case .unauthorized:
            let diag = BridgeDiagnosticMapper.mapBluetoothState(.unauthorized)
            manager.setDiagnostic(diag)
            handleCentralBluetoothUnavailable(statusText: "Bluetooth permission missing", isPoweredOff: true)
        case .unsupported:
            let diag = BridgeDiagnosticMapper.mapBluetoothState(.unsupported)
            manager.setDiagnostic(diag)
            handleCentralBluetoothUnavailable(statusText: "Bluetooth LE unsupported", isPoweredOff: true)
        case .resetting:
            manager.setDiagnostic(BridgeDiagnosticMapper.mapBluetoothState(.resetting))
            handleCentralBluetoothUnavailable(statusText: "Bluetooth resetting...", isPoweredOff: false)
        default:
            break
        }
    }

    func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        guard manager.shouldRun,
              !manager.acl.isAclResetTeardownInProgress,
              manager.connectionState != .serviceUnavailable,
              watchPeripheral == nil,
              !manager.acl.shouldBypassCentralSearchForWatchCentral() else { return }
        let name = (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? peripheral.name ?? ""
        if let selected = subscribedWatchID, peripheral.identifier != selected { return }
        guard !WearSysProxyManager.isAppleWatchName(peripheral.name ?? "") else { return }
        var advertisedServices = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []
        advertisedServices.append(contentsOf: advertisementData[CBAdvertisementDataOverflowServiceUUIDsKey] as? [CBUUID] ?? [])
        if let periphServices = peripheral.services {
            advertisedServices.append(contentsOf: periphServices.map { $0.uuid })
        }
        let isMatch = subscribedWatchID == peripheral.identifier
            ? WearSysProxyManager.canReuseWatch(name: name, serviceUUIDs: advertisedServices)
            : WearSysProxyManager.shouldAcceptDiscoveredPeripheral(name: name, serviceUUIDs: advertisedServices, rssi: RSSI.intValue)

        if isMatch {
            if advertisedServices.contains(WearSysProxyManager.serviceUUID) {
                clearConnectTimedOut(peripheral.identifier)
            }
            manager.logMessage("⌚️ Found Watch: \(name.isEmpty ? "Wear OS Watch" : name) (RSSI \(RSSI))")
            connectToWatch(peripheral)
        }
    }

    func prepareForWatchConnection() {
        stopScanning()
        stopReconnectTimer()
        stopWatchCentralGraceTimer()
        stopConnectTimeoutTimer()
        manager.acl.clearWatchCentralOnlyWindow()
    }

    func connectToWatch(_ peripheral: CBPeripheral) {
        guard !manager.l2cap.isL2capSessionActiveOrStarting else { return }
        prepareForWatchConnection()
        manager.gatt.stopL2capRetryTimer()
        manager.gatt.stopDiscoveryTimeoutTimer()
        manager.gatt.resetInvalidHandleRecovery()
        watchPeripheral = peripheral
        manager.gatt.configCharacteristic = nil
        manager.gatt.pingCharacteristic = nil
        manager.gatt.hasLoggedPingNotify = false
        manager.gatt.discoverAttempts = 0
        peripheral.delegate = manager
        manager.setConnectionState(.connecting)
        manager.onStateChange(true, false, "Connecting to ProxyGattServer...")
        startConnectTimeoutTimer(for: peripheral.identifier, peripheral: peripheral)
        manager.centralManager?.connect(peripheral, options: nil)
    }

    func disconnectPeripheral(_ peripheral: CBPeripheral, expectDisconnect: Bool) {
        if expectDisconnect {
            expectedDisconnectIDs.insert(peripheral.identifier)
        }
        manager.centralManager?.cancelPeripheralConnection(peripheral)
        if watchPeripheral?.identifier == peripheral.identifier {
            watchPeripheral = nil
            manager.gatt.resetInvalidHandleRecovery()
            manager.gatt.configCharacteristic = nil
            manager.gatt.pingCharacteristic = nil
            manager.gatt.hasLoggedPingNotify = false
        }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard central === manager.centralManager,
              !consumeLiveAttachmentCallback(peripheral, connected: true) else { return }
        #if os(iOS)
        manager.feature.validatePeer()
        #endif
        guard manager.shouldRun,
              watchPeripheral?.identifier == peripheral.identifier else {
            if !manager.l2cap.isL2capSessionActiveOrStarting {
                disconnectPeripheral(peripheral, expectDisconnect: true)
            }
            return
        }
        stopConnectTimeoutTimer()
        expectedDisconnectIDs.remove(peripheral.identifier)
        clearConnectTimedOut(peripheral.identifier)
        promoteServiceVerifiedSubscriber(peripheral.identifier)
        if !manager.proxyInternetEnabled {
            // Local encrypted features and HealthMailbox own their own GATT
            // services. Discovering ProxyGattServer here can race them.
            manager.connector.reconnectAttempt = 0
            manager.setConnectionState(.active)
            return
        }
        if manager.keepAlive.canRetryProxyFallback {
            manager.setConnectionState(.active)
            manager.gatt.probeLegacyProxyAfterKeepAliveRetries(on: peripheral)
            return
        }
        guard manager.connectionState != .serviceUnavailable else {
            return
        }
        manager.gatt.discoverAttempts = 1
        if !manager.l2cap.isL2capSessionActiveOrStarting {
            manager.setConnectionState(.discovering)
            manager.onStateChange(false, true, "Discovering ProxyGattServer service...")
        }
        manager.logMessage("🔗 BLE connected to Watch. Discovering ProxyGattServer service (attempt \(manager.gatt.discoverAttempts)/\(WearSysProxyManager.maxDiscoverAttemptsPerConnection))...")
        manager.gatt.startDiscoveryTimeoutTimer(for: peripheral)
        peripheral.discoverServices(nil) // Discover all so we never miss 3675C0FF-...
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        guard central === manager.centralManager,
              !consumeLiveAttachmentCallback(peripheral, connected: false, error: error) else { return }
        guard watchPeripheral?.identifier == peripheral.identifier else {
            return
        }
        stopConnectTimeoutTimer()
        markConnectTimedOut(peripheral.identifier)
        manager.logMessage("⚠️ Failed to connect to Watch: \(error?.localizedDescription ?? "unknown error")")
        watchPeripheral = nil
        manager.gatt.configCharacteristic = nil
        manager.gatt.pingCharacteristic = nil
        manager.gatt.hasLoggedPingNotify = false
        if manager.keepAlive.canRetryProxyFallback {
            manager.setConnectionState(.active)
            return
        }
        if manager.shouldRun && manager.connectionState != .serviceUnavailable && !manager.l2cap.isL2capSessionActiveOrStarting {
            scheduleReconnect(reason: "BLE connection failed")
        }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        guard central === manager.centralManager,
              !consumeLiveAttachmentCallback(peripheral, connected: false, error: error) else { return }
        #if os(iOS)
        defer { manager.feature.validatePeer() }
        #endif
        if expectedDisconnectIDs.remove(peripheral.identifier) != nil {
            if manager.shouldRun,
               !manager.isStoppedByUser,
               !manager.acl.isAclResetTeardownInProgress,
               watchPeripheral?.identifier == peripheral.identifier,
               manager.connectionState == .connecting {
                manager.logMessage("🔄 Previous disconnect completed during connection attempt; retrying...")
                central.connect(peripheral, options: nil)
            }
            return
        }
        guard watchPeripheral?.identifier == peripheral.identifier else {
            return
        }
        let subscribedIDs = manager.keepAlive.keepAliveCharacteristic?.subscribedCentrals?.map(\.identifier) ?? []
        applyCentralDisconnectCleanup(subscribedCentralIDs: subscribedIDs)
        if manager.keepAlive.canRetryProxyFallback {
            // CoreBluetooth can detach the central-side GATT connection while KeepAlive remains subscribed.
            manager.keepAlive.ensureKeepAliveServiceAndAdvertising()
            if !manager.l2cap.isL2capSessionActiveOrStarting {
                manager.gatt.startL2capRetryTimer()
            }
            return
        }
        #if os(iOS)
        manager.featureChannel.recordLinkLoss(.watchDisconnected, peerID: peripheral.identifier)
        #endif
        let failure = error.map { $0 as NSError }
        manager.onLinkLoss?(.disconnected(failure?.code))
        if let failure {
            manager.logMessage("BLE disconnect domain=\(failure.domain) code=\(failure.code) keepAliveSubscribers=\(subscribedIDs.count)")
        }
        let wasWaitingForService = (manager.connectionState == .serviceUnavailable)
        if wasWaitingForService {
            let psmNote = manager.l2cap.publishedPSM > 0 ? " (L2CAP PSM \(manager.l2cap.publishedPSM) remains open)" : ""
            manager.logMessage("🔌 BLE disconnected while waiting for 3675C0FF\(psmNote)")
        } else {
            manager.logMessage("🔌 Disconnected from Watch BLE")
        }
        switch disconnectRecoveryAction() {
        case .stopIdle:
            manager.setConnectionState(.idle)
            manager.onStateChange(false, false, WearSysProxyManager.stoppedStatusSentinel)
        case .waitForAclResetTeardown:
            manager.logMessage("⏳ Skipping BLE rescan during ACL reset (waiting for KeepAlive 7A1F0010 to restart)")
        case .maintainWatchCentralGraceWindow:
            manager.keepAlive.ensureKeepAliveServiceAndAdvertising()
            if watchCentralGraceTimer == nil && !manager.l2cap.isL2capSessionActiveOrStarting {
                beginSearch()
            }
        case .ignoreWhileL2capActive:
            manager.keepAlive.ensureKeepAliveServiceAndAdvertising()
            if let peer = manager.connector.subscribedWatchID {
                ensureLivePeerAttachment(peer)
            }
        case .scheduleCentralReconnect:
            manager.keepAlive.ensureKeepAliveServiceAndAdvertising()
            scheduleReconnect(reason: wasWaitingForService ? "Waiting for 3675C0FF" : "BLE disconnected")
        }
    }

    func scheduleReconnect(reason: String) {
        guard manager.shouldRun else { return }
        stopReconnectTimer()
        stopWatchCentralGraceTimer()
        reconnectAttempt += 1
        let delay = min(WearSysProxyManager.maxReconnectBackoffSeconds,
                        WearSysProxyManager.reconnectBackoffDelay(attempt: reconnectAttempt) * Double.random(in: 0.9...1.1))
        let delayInt = Int(delay.rounded())
        manager.setConnectionState(.backoff(attempt: reconnectAttempt, delaySeconds: delay))
        manager.onStateChange(true, false, "Retrying in \(delayInt)s (\(reason))")
        manager.logMessage("⏳ \(reason). Reconnect attempt #\(reconnectAttempt) in \(delayInt)s...")

        let generation = manager.sessionGeneration
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(
            deadline: .now() + delay,
            leeway: .milliseconds(min(1_000, max(50, Int(delay * 100))))
        )
        timer.setEventHandler { [weak manager] in
            guard let manager,
                  manager.shouldRun,
                  manager.sessionGeneration == generation else { return }
            manager.connector.reconnectTimer = nil
            manager.connector.beginSearch()
        }
        timer.resume()
        reconnectTimer = timer
    }

    func recoverCentralSearchAfterKeepAliveLoss() {
        guard !manager.l2cap.isL2capSessionActiveOrStarting else { return }
        if let watch = watchPeripheral, watch.state == .connected {
            if !manager.proxyInternetEnabled {
                manager.setConnectionState(.active)
                #if os(iOS)
                manager.feature.refreshConnectedPeer()
                #endif
                return
            }
            manager.gatt.discoverAttempts = 1
            manager.setConnectionState(.discovering)
            manager.gatt.startDiscoveryTimeoutTimer(for: watch)
            watch.discoverServices(nil)
        } else if watchPeripheral == nil {
            manager.setConnectionState(.searching)
            beginSearch()
        }
    }

    func stopReconnectTimer() {
        reconnectTimer?.cancel()
        reconnectTimer = nil
    }

    // MARK: - Connect Timeout & Cooldown

    func isConnectTimedOutRecently(_ identifier: UUID, now: Date = Date()) -> Bool {
        guard let deadline = recentlyTimedOutPeripheralIDs[identifier] else { return false }
        if now >= deadline {
            recentlyTimedOutPeripheralIDs.removeValue(forKey: identifier)
            return false
        }
        return true
    }

    func markConnectTimedOut(_ identifier: UUID, now: Date = Date()) {
        recentlyTimedOutPeripheralIDs[identifier] = now.addingTimeInterval(WearSysProxyManager.connectTimeoutCooldownSeconds)
    }

    func clearConnectTimedOut(_ identifier: UUID) {
        recentlyTimedOutPeripheralIDs.removeValue(forKey: identifier)
    }

    func startConnectTimeoutTimer(for peripheralID: UUID, peripheral: CBPeripheral?) {
        stopConnectTimeoutTimer()
        pendingConnectPeripheralID = peripheralID
        let generation = manager.sessionGeneration
        let timeout = max(0.05, connectTimeoutForTesting ?? WearSysProxyManager.connectTimeoutSeconds)
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(deadline: .now() + timeout, leeway: .milliseconds(250))
        timer.setEventHandler { [weak manager] in
            guard let manager else { return }
            manager.connector.connectTimeoutTimer = nil
            manager.connector.handleConnectTimeout(for: peripheralID, peripheral: peripheral, generation: generation, timeout: timeout)
        }
        connectTimeoutTimer = timer
        timer.resume()
    }

    func stopConnectTimeoutTimer() {
        connectTimeoutTimer?.cancel()
        connectTimeoutTimer = nil
        pendingConnectPeripheralID = nil
    }

    func handleConnectTimeout(
        for peripheralID: UUID,
        peripheral: CBPeripheral?,
        generation: Int,
        timeout: TimeInterval
    ) {
        guard manager.shouldRun,
              !manager.isStoppedByUser,
              !manager.acl.isAclResetTeardownInProgress,
              manager.sessionGeneration == generation,
              manager.connectionState == .connecting || manager.keepAlive.canRetryProxyFallback,
              pendingConnectPeripheralID == peripheralID else {
            return
        }
        pendingConnectPeripheralID = nil
        if let peripheral = peripheral {
            guard watchPeripheral?.identifier == peripheralID else { return }
            disconnectPeripheral(peripheral, expectDisconnect: true)
        }
        if manager.l2cap.isL2capSessionActiveOrStarting || manager.l2cap.v1Session?.isChannelOpen == true {
            manager.setConnectionState(.active)
            return
        }
        if manager.keepAlive.canRetryProxyFallback {
            manager.setConnectionState(.active)
            return
        }
        markConnectTimedOut(peripheralID)
        let secs = max(1, Int(timeout.rounded()))
        manager.logMessage("⏱️ ProxyGattServer connection timed out (\(secs)s); cancelling attempt and resuming scan...")
        scheduleReconnect(reason: "ProxyGattServer connection timed out")
    }

    func applyCentralDisconnectCleanup(subscribedCentralIDs: [UUID]) {
        if manager.adaptive.shouldClearAdaptiveConnectionOnCentralDisconnect(subscribedCentralIDs: subscribedCentralIDs) {
            manager.adaptive.clearAdaptiveConnection()
        }
        stopConnectTimeoutTimer()
        manager.gatt.stopServiceUnavailableRetryTimer()
        manager.gatt.stopL2capRetryTimer()
        manager.gatt.stopDiscoveryTimeoutTimer()
        watchPeripheral = nil
        manager.gatt.resetInvalidHandleRecovery()
        manager.gatt.configCharacteristic = nil
        manager.gatt.pingCharacteristic = nil
        manager.gatt.hasLoggedPingNotify = false
        if !manager.adaptive.isAdaptiveEpochActive {
            manager.keepAlive.resetBleIntervalIfNeeded()
        }
    }
}
