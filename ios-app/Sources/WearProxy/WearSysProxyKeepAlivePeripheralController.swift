import CoreBluetooth
import Foundation

internal final class WearSysProxyKeepAlivePeripheralController {
    weak var manager: WearSysProxyManager!
    let bleQueue: DispatchQueue

    init(queue: DispatchQueue) {
        bleQueue = queue
    }

    // 3675C0FF is absent on settings-based Wear OS builds. Use only the
    // selected KeepAlive central, never broadcast a PSM to all subscribers.
    var proxyNotifyForTesting: ((UUID, Data) -> Bool)?
    private var fallbackPeer: UUID?
    private var pendingPSM = false
    private var lastPSM: Data?
    private var fallbackTimer: DispatchWorkItem?
    private var fallbackTimerID: UInt64 = 0
    private var allowsFinalLegacyProbe = true

    private func cancelFallbackTimer() {
        fallbackTimerID &+= 1
        fallbackTimer?.cancel()
        fallbackTimer = nil
    }

    func resetProxyFallback() {
        cancelFallbackTimer()
        fallbackPeer = nil
        pendingPSM = false
        lastPSM = nil
        allowsFinalLegacyProbe = true
    }

    func considerProxyFallback() {
        guard let peer = manager.connector.subscribedWatchID else { return }
        considerProxyFallback(peer: peer, serviceMissing: manager.connectionState == .serviceUnavailable)
    }

    func considerProxyFallback(peer: UUID, serviceMissing: Bool) {
        guard manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress,
              !manager.l2cap.isL2capSessionActiveOrStarting, manager.gatt.allowsKeepAliveProxyFallback,
              isSelectedFallbackPeer(peer) else { return }
        if fallbackPeer != peer {
            resetProxyFallback()
            fallbackPeer = peer
        }
        if serviceMissing {
            cancelFallbackTimer()
            sendProxyFallback()
        } else if lastPSM != nil || pendingPSM {
            // Publication can change while a notification is backpressured.
            sendProxyFallback()
        } else if fallbackTimer == nil {
            // A Watch-initiated ACL can exist even if central discovery never finishes.
            let generation = manager.sessionGeneration
            fallbackTimerID &+= 1
            let timerID = fallbackTimerID
            let task = DispatchWorkItem { [weak self] in
                guard let self, self.manager?.sessionGeneration == generation,
                      self.fallbackTimerID == timerID, self.fallbackPeer == peer else { return }
                self.cancelFallbackTimer()
                self.sendProxyFallback()
            }
            fallbackTimer = task
            bleQueue.asyncAfter(deadline: .now() + 6, execute: task)
        }
    }

    // Only a real selected subscription loss can end a handed-off fallback
    // episode. A later verified subscription may then start a fresh, bounded
    // retry window; watchdog retries and duplicate callbacks cannot renew it.
    @discardableResult
    func endSelectedFallbackSubscription(peer: UUID) -> Bool {
        guard manager.connector.selectedSubscriberID == peer, fallbackPeer == peer else { return false }
        let handedOffPSM = lastPSM != nil
        resetProxyFallback()
        manager.gatt.stopL2capRetryTimer()
        guard handedOffPSM, manager.shouldRun, !manager.isStoppedByUser,
              !manager.acl.isAclResetTeardownInProgress,
              !manager.l2cap.isL2capSessionActiveOrStarting,
              manager.l2cap.v1Session?.isChannelOpen != true,
              manager.gatt.allowsKeepAliveProxyFallback else { return false }

        manager.gatt.resetL2capRetryBudget()
        // Do not replay the old handoff's changeId to a Watch that has
        // already processed it. Preserve the published listener.
        manager.incrementChangeId()
        return true
    }

    var canRetryProxyFallback: Bool {
        guard let peer = fallbackPeer else { return false }
        return lastPSM != nil && manager.gatt.allowsKeepAliveProxyFallback && isSelectedFallbackPeer(peer)
    }

    var needsFinalLegacyProbe: Bool {
        allowsFinalLegacyProbe && canRetryProxyFallback
    }

    func finishLegacyProbeBudget() {
        allowsFinalLegacyProbe = false
    }

    func isSelectedFallbackPeer(_ peer: UUID) -> Bool {
        if proxyNotifyForTesting != nil { return manager.gatt.activeWatchPeripheralID == peer }
        return manager.connector.subscribedWatchID == peer
    }

    func sendProxyFallback() {
        guard let peer = fallbackPeer, manager.shouldRun, !manager.isStoppedByUser,
              !manager.acl.isAclResetTeardownInProgress, !pendingKeepAliveResetNotify,
              !manager.l2cap.isL2capSessionActiveOrStarting, manager.gatt.allowsKeepAliveProxyFallback,
              isSelectedFallbackPeer(peer),
              let payload = WearProxyProtobuf.keepAliveProxyConfig(
                  psm: Int(manager.l2cap.publishedPSM), changeId: manager.changeId
              ), payload != lastPSM else { return }
        // Publication/watchdog callbacks cannot prolong an exhausted handoff.
        // The first delivery of a genuinely new subscription is still allowed.
        guard lastPSM == nil || manager.gatt.canWriteDuringL2capRecovery() else { return }
        let sent: Bool
        if let proxyNotifyForTesting {
            sent = proxyNotifyForTesting(peer, payload)
        } else {
            guard let pm = manager.peripheralManager, pm.state == .poweredOn,
                  let char = keepAliveCharacteristic,
                  let target = char.subscribedCentrals?.first(where: { $0.identifier == peer }),
                  target.maximumUpdateValueLength >= payload.count else { return }
            sent = pm.updateValue(payload, for: char, onSubscribedCentrals: [target])
        }
        pendingPSM = !sent
        if sent {
            let firstDelivery = lastPSM == nil
            lastPSM = payload
            manager.logMessage("Sent ProxyConfig via KeepAlive (PSM \(manager.l2cap.publishedPSM), changeId \(manager.changeId))")
            if firstDelivery { manager.gatt.didConfigureProxyOverKeepAlive() }
            manager.gatt.startL2capRetryTimer()
        }
    }

    var pendingMediaRouteNotify = false
    var keepAliveProbeForTesting: ((Data) -> Bool)?
    var keepAliveResetForTesting: ((Data) -> Bool?)?
    var phoneCallNotifyForTesting: ((Data) -> Bool)?
    var isKeepAliveServiceAdded = false
    var isKeepAliveServiceAdding = false
    private var isAdvertisingStarting = false
    private var advertisingNeedsRestart = false
    private var retriedAdvertisingCollision = false
    private var discoveryRenewal: DispatchWorkItem?
    var keepAliveCharacteristic: CBMutableCharacteristic?
    var keepAliveIntervalCharacteristic: CBMutableCharacteristic?
    var keepAliveService: CBMutableService?
    var pendingKeepAliveResetNotify = false
    struct PendingFileControl {
        let payload: Data
        let route: FileControlRoute
    }
    var pendingWiFiDropNotify: PendingFileControl?
    var fileControlRoute: FileControlRoute? {
        guard manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress else { return nil }
        #if os(iOS)
        let generation = manager.sessionGeneration
        let proxy = manager.l2cap.v1Session?.isChannelOpen == true
            ? manager.feature.featureL2CAPPeer.map {
                FileControlRoute(peer: $0, epoch: manager.feature.proxyFileControlEpoch, generation: generation)
            } : nil
        return FileControlRoute.select(subscriber: manager.connector.subscribedWatchID,
            feature: manager.featureChannel.activeFileControlRoute(generation: generation), proxy: proxy)
        #else
        return nil
        #endif
    }
    var pendingPhoneCallStateNotify: Bool? = nil
    private var pendingPhoneCallPeer: UUID?
    var resetTargetCentralIDs: Set<UUID> = []
    var pendingKeepAliveProbeNotify = false
    var pendingAdaptiveReprobeNotify = false
    var bleIntervalProbeTimer: DispatchSourceTimer?
    var bleIntervalProbeRetryCount: Int = 0
    var currentBleIntervalMs: Int?
    var simulatedPeripheralStateForTesting: CBManagerState?
    private var didServeOnPeripheralManager = false
    private(set) var peripheralRefreshPending = false
    // A power toggle can preserve the local GATT database. A new Watch
    // subscription is link state and can arrive after poweredOn.
    private struct SuspendedRegistration {
        let service: CBMutableService
        let notify: CBMutableCharacteristic
        let interval: CBMutableCharacteristic

        var isValid: Bool {
            guard service.uuid == WearSysProxyManager.keepAliveServiceUUID, service.isPrimary,
                  let characteristics = service.characteristics else { return false }
            return notify.uuid == WearSysProxyManager.keepAliveCharUUID &&
                interval.uuid == WearSysProxyManager.keepAliveIntervalCharUUID &&
                notify.properties.contains(.notify) && interval.properties.contains(.write) &&
                characteristics.contains { $0 === notify } && characteristics.contains { $0 === interval }
        }
    }
    private var suspended: SuspendedRegistration?
    #if os(iOS)
    private var restoredKeepAliveServices: [CBMutableService] = []
    #endif
    var simulatedKeepAliveHasSubscribersForTesting = false
    var bleIntervalProbeAttemptCountForTesting: Int = 0
    var effectivePeripheralState: CBManagerState {
        simulatedPeripheralStateForTesting ?? manager.peripheralManager?.state ?? .unknown
    }

    func teardownPeripheralServerIfNeeded() {
        resetProxyFallback()
        manager.connector.selectedSubscriberID = nil
        suspended = nil
        manager.l2cap.unpublishL2capChannelIfNeeded()
        stopKeepAliveAdvertising()
        // Keep 7A1F0010 registered while Bluetooth is .poweredOn so iOS doesn't spam
        // Service Changed Indication (which triggers 30s ATT value indication timeouts).
    }

    func resetKeepAliveGattState(preserveRegistration: Bool = false) {
        resetProxyFallback()
        manager.connector.selectedSubscriberID = nil
        stopKeepAliveAdvertising()
        if !preserveRegistration {
            suspended = nil
        } else if isKeepAliveServiceAdded, !isKeepAliveServiceAdding,
                  let service = keepAliveService, let notify = keepAliveCharacteristic,
                  let interval = keepAliveIntervalCharacteristic {
            suspended = SuspendedRegistration(service: service, notify: notify, interval: interval)
        }
        #if os(iOS)
        manager.feature.resetLink()
        #endif
        pendingWiFiDropNotify = nil
        isKeepAliveServiceAdded = false
        isKeepAliveServiceAdding = false
        keepAliveCharacteristic = nil
        keepAliveIntervalCharacteristic = nil
        keepAliveService = nil
        pendingKeepAliveResetNotify = false
        pendingAdaptiveReprobeNotify = false
        pendingMediaRouteNotify = false
        clearPendingPhoneCallState()
    }

    func handlePeripheralManagerUnavailable(preserveRegistration: Bool = false) {
        manager.adaptive.clearAdaptiveConnection()
        manager.sessionGeneration &+= 1
        manager.acl.stopAclResetTimers()
        manager.acl.isAclResetTeardownInProgress = false
        manager.gatt.stopL2capRetryTimer()
        manager.gatt.stopDiscoveryTimeoutTimer()
        manager.connector.stopConnectTimeoutTimer()
        manager.gatt.stopServiceUnavailableRetryTimer()
        manager.connector.stopWatchCentralGraceTimer()
        manager.acl.clearWatchCentralOnlyWindow()
        manager.l2cap.bluetoothUnavailable(preserveListener: preserveRegistration)
        resetKeepAliveGattState(preserveRegistration: preserveRegistration)
        resetBleIntervalIfNeeded()
        manager.logMessage("⚠️ Peripheral manager powered off")
    }

    // MARK: - L2CAP Server & KeepAlive GATT (CBPeripheralManagerDelegate)

    func ensureKeepAliveServiceAndAdvertising() {
        guard !peripheralRefreshPending, manager.shouldRun,
              !manager.acl.isAclResetTeardownInProgress,
              let pm = manager.peripheralManager,
              pm.state == .poweredOn else { return }
        if !isKeepAliveServiceAdded {
            guard !isKeepAliveServiceAdding else { return }
            isKeepAliveServiceAdding = true
            let service = WearSysProxyManager.makeKeepAliveService()
            let characteristics = service.characteristics
            keepAliveCharacteristic = characteristics?.first { $0.uuid == WearSysProxyManager.keepAliveCharUUID } as? CBMutableCharacteristic
            keepAliveIntervalCharacteristic = characteristics?.first { $0.uuid == WearSysProxyManager.keepAliveIntervalCharUUID } as? CBMutableCharacteristic
            keepAliveService = service
            manager.logMessage("📡 Adding KeepAlive GATT service (7A1F0010)...")
            pm.add(service)
            return
        }
        // A Stop/Start or restoration can leave an existing subscription without a new delegate event.
        if manager.connector.subscribedWatchID == nil,
           let peers = keepAliveCharacteristic?.subscribedCentrals, peers.count == 1,
           let peer = peers.first, manager.connector.selectKeepAliveSubscriber(peer) {
            manager.adaptive.applyDesiredConnectionLatency(for: peer)
        }
        considerProxyFallback()
        #if os(iOS)
        guard manager.feature.prepareFeatureServiceForAdvertising(on: pm) else { return }
        #endif
        startKeepAliveAdvertisingIfNeeded()
    }

    func startKeepAliveAdvertisingIfNeeded() {
        guard manager.shouldRun, !peripheralRefreshPending,
              !manager.acl.isAclResetTeardownInProgress,
              isKeepAliveServiceAdded,
              let pm = manager.peripheralManager,
              pm.state == .poweredOn else { return }
        beginKeepAliveAdvertising(isAdvertising: pm.isAdvertising, stop: pm.stopAdvertising) {
            pm.startAdvertising([
                CBAdvertisementDataServiceUUIDsKey: [WearSysProxyManager.keepAliveServiceUUID]
            ])
        }
        scheduleLocalDiscoveryRenewal(on: pm)
    }

    // KeepAlive discovery is local. A healthy (or absent) Internet session says
    // nothing about whether the Watch app has subscribed. Give its scanner one
    // fresh advertisement without rebuilding GATT, touching the ACL or the PSM.
    func needsLocalDiscoveryRenewal(hasSubscribers: Bool) -> Bool {
        guard manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress,
              !peripheralRefreshPending, isKeepAliveServiceAdded, effectivePeripheralState == .poweredOn,
              !hasSubscribers else { return false }
        #if os(iOS)
        if manager.featureChannel.isConnected { return false }
        #endif
        return true
    }

    private func scheduleLocalDiscoveryRenewal(on pm: CBPeripheralManager) {
        let task = makeLocalDiscoveryRenewal(ifNeeded: { [weak self, weak pm] in
            guard let self, let pm, self.manager?.peripheralManager === pm,
                  let notify = self.keepAliveCharacteristic else { return false }
            return self.needsLocalDiscoveryRenewal(hasSubscribers: !(notify.subscribedCentrals?.isEmpty ?? true))
        }, renew: { [weak self] in self?.startKeepAliveAdvertisingIfNeeded() })
        if let task { bleQueue.asyncAfter(deadline: .now() + 15, execute: task) }
    }

    // Keep the work item after it fires: retries, duplicate delegate events and
    // the renewed start itself must not schedule a recurring background poll.
    func makeLocalDiscoveryRenewal(ifNeeded: @escaping () -> Bool,
                                  renew: @escaping () -> Void) -> DispatchWorkItem? {
        guard discoveryRenewal == nil else { return nil }
        let task = DispatchWorkItem { [weak self] in
            guard let self, ifNeeded(), !self.isAdvertisingStarting else { return }
            self.manager.logMessage("Local controls: renewing KeepAlive advertising once; no Watch subscription")
            self.advertisingNeedsRestart = true
            renew()
        }
        discoveryRenewal = task
        return task
    }

    private func cancelLocalDiscoveryRenewal() {
        discoveryRenewal?.cancel()
        discoveryRenewal = nil
    }

    func beginKeepAliveAdvertising(isAdvertising: Bool, stop: () -> Void, start: () -> Void) {
        guard !isAdvertisingStarting, !isAdvertising || advertisingNeedsRestart else { return }
        // Serialize requests even when isAdvertising still reflects the preceding start or stop.
        isAdvertisingStarting = true
        advertisingNeedsRestart = false
        stop()
        start()
    }

    func stopKeepAliveAdvertising() {
        cancelLocalDiscoveryRenewal()
        isAdvertisingStarting = false
        advertisingNeedsRestart = true
        retriedAdvertisingCollision = false
        if let pm = manager.peripheralManager, pm.state == .poweredOn {
            pm.stopAdvertising()
        }
    }

    #if os(iOS)
    func peripheralManager(_ peripheral: CBPeripheralManager, willRestoreState dict: [String: Any]) {
        guard peripheral === manager.peripheralManager else { return }
        guard let restoredServices = dict[CBPeripheralManagerRestoredStateServicesKey] as? [CBMutableService] else { return }
        manager.feature.queueRestoredServices(restoredServices, on: peripheral)
        restoredKeepAliveServices = restoredServices.filter { $0.uuid == WearSysProxyManager.keepAliveServiceUUID }
        if peripheral.state == .poweredOn { applyRestoredKeepAliveServices(on: peripheral) }
    }

    private func applyRestoredKeepAliveServices(on peripheral: CBPeripheralManager) {
        defer { restoredKeepAliveServices = [] }
        var seen = Set<ObjectIdentifier>()
        for service in restoredKeepAliveServices where seen.insert(ObjectIdentifier(service)).inserted {
            if service === keepAliveService { continue }
            guard !isKeepAliveServiceAdded, !isKeepAliveServiceAdding,
                  let notify = service.characteristics?.first(where: {
                      $0.uuid == WearSysProxyManager.keepAliveCharUUID
                  }) as? CBMutableCharacteristic,
                  let interval = service.characteristics?.first(where: {
                      $0.uuid == WearSysProxyManager.keepAliveIntervalCharUUID
                  }) as? CBMutableCharacteristic,
                  SuspendedRegistration(service: service, notify: notify, interval: interval).isValid else {
                peripheral.remove(service)
                continue
            }
            isKeepAliveServiceAdded = true
            keepAliveService = service
            keepAliveCharacteristic = notify
            keepAliveIntervalCharacteristic = interval
            manager.logMessage("♻️ Reused restored KeepAlive GATT service (7A1F0010)")
        }
    }
    #endif

    func recordPeripheralBluetoothPowerLoss() {
        guard didServeOnPeripheralManager else { return }
        didServeOnPeripheralManager = false
        peripheralRefreshPending = true
    }

    func consumePeripheralRefreshOnPowerOn(featureRegistrationValid: Bool = false) -> Bool {
        defer { suspended = nil }
        if peripheralRefreshPending {
            peripheralRefreshPending = false
            guard let registration = suspended, registration.isValid,
                  featureRegistrationValid, manager.shouldRun, !manager.isStoppedByUser,
                  !manager.acl.isAclResetTeardownInProgress,
                  !isKeepAliveServiceAdded, !isKeepAliveServiceAdding else {
                manager.logMessage("Peripheral recovery: refresh, cached=\(suspended != nil), " +
                    "keepAliveValid=\(suspended?.isValid == true), " +
                    "featureValid=\(featureRegistrationValid)")
                manager.l2cap.discardSuspendedListener()
                return true
            }
            keepAliveService = registration.service
            keepAliveCharacteristic = registration.notify
            keepAliveIntervalCharacteristic = registration.interval
            isKeepAliveServiceAdded = true
            manager.logMessage("Peripheral recovery: retained manager and GATT services, adaptiveActive=\(manager.adaptive.isAdaptiveEpochActive)")
            manager.adaptive.flushAdaptiveNotifications()
            manager.l2cap.resumeSuspendedListener()
        }
        didServeOnPeripheralManager = true
        return false
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        switch peripheral.state {
        case .poweredOn:
            manager.logMessage("✅ Peripheral manager powered on (L2CAP server ready)")
            #if os(iOS)
            manager.feature.applyRestoredServices(on: peripheral)
            applyRestoredKeepAliveServices(on: peripheral)
            let featureValid = manager.featureChannel.hasRegistration(on: peripheral)
            #else
            let featureValid = false
            #endif
            if consumePeripheralRefreshOnPowerOn(featureRegistrationValid: featureValid) {
                manager.refreshPeripheralManagerAfterPowerCycle(peripheral)
                return
            }
            if manager.shouldRun && !manager.acl.isAclResetTeardownInProgress {
                ensureKeepAliveServiceAndAdvertising()
                manager.l2cap.publishL2CAP()
                if manager.connectionState == .discovering, manager.gatt.discoveryTimeoutTimer == nil,
                   !manager.l2cap.isL2capSessionActiveOrStarting,
                   let watch = manager.connector.watchPeripheral, watch.state == .connected {
                    manager.gatt.startDiscoveryTimeoutTimer(for: watch)
                    watch.discoverServices(nil)
                }
                scheduleBleIntervalProbeWithRetryIfNeeded()
            }
        case .poweredOff, .resetting:
            recordPeripheralBluetoothPowerLoss()
            handlePeripheralManagerUnavailable(preserveRegistration: peripheral.state == .poweredOff)
        case .unauthorized, .unsupported:
            handlePeripheralManagerUnavailable()
        default:
            break
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        #if os(iOS)
        if manager.feature.didAdd(service, on: peripheral, error: error) { return }
        #endif
        guard service === keepAliveService else { return }
        isKeepAliveServiceAdding = false
        if let error = error {
            resetKeepAliveGattState()
            manager.logMessage("⚠️ Failed to add KeepAlive GATT service: \(error.localizedDescription)")
            return
        }
        isKeepAliveServiceAdded = true
        if let addedChar = service.characteristics?.first(where: { $0.uuid == WearSysProxyManager.keepAliveCharUUID }) as? CBMutableCharacteristic {
            keepAliveCharacteristic = addedChar
        }
        if let addedInterval = service.characteristics?.first(where: { $0.uuid == WearSysProxyManager.keepAliveIntervalCharUUID }) as? CBMutableCharacteristic {
            keepAliveIntervalCharacteristic = addedInterval
        }
        if let addedService = service as? CBMutableService {
            keepAliveService = addedService
        }
        manager.logMessage("✅ KeepAlive GATT service (7A1F0010) added")
        guard manager.shouldRun, !manager.acl.isAclResetTeardownInProgress else { return }
        if peripheral.state == .poweredOn {
            #if os(iOS)
            guard manager.feature.prepareFeatureServiceForAdvertising(on: peripheral) else { return }
            #endif
            startKeepAliveAdvertisingIfNeeded()
        }
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        isAdvertisingStarting = false
        guard manager.shouldRun, !manager.acl.isAclResetTeardownInProgress,
              !peripheralRefreshPending, isKeepAliveServiceAdded, peripheral.state == .poweredOn else {
            stopKeepAliveAdvertising()
            return
        }
        if let error = error {
            let failure = error as NSError
            let alreadyAdvertising = failure.domain == CBErrorDomain && failure.code == CBError.Code.alreadyAdvertising.rawValue
            if alreadyAdvertising, !peripheral.isAdvertising, !retriedAdvertisingCollision {
                retriedAdvertisingCollision = true
                startKeepAliveAdvertisingIfNeeded()
                return
            }
            guard alreadyAdvertising && peripheral.isAdvertising else {
                manager.logMessage("⚠️ KeepAlive BLE advertising failed (7A1F0010): \(error.localizedDescription)")
                return
            }
        }
        retriedAdvertisingCollision = false
        manager.logMessage("📣 KeepAlive BLE advertising started (7A1F0010)")
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        #if os(iOS)
        defer { manager.feature.validatePeer() }
        if manager.feature.didSubscribe(to: characteristic) { return }
        #endif
        if characteristic.uuid == WearSysProxyManager.mediaRouteStateCharUUID {
            notifyMediaRouteSnapshot(manager.mediaRouteCompanion.snapshot, central: central)
            return
        }
        let isKeepAliveChar = characteristic === keepAliveCharacteristic || characteristic === suspended?.notify
        guard isKeepAliveChar else { return }
        manager.logMessage("🔔 Watch subscribed to KeepAlive notifications (7A1F0011, central: \(central.identifier))")
        if manager.acl.isAwaitingAclResetRestart {
            manager.acl.pendingWatchCentralAfterTeardown = central
            return
        }
        guard manager.connector.selectKeepAliveSubscriber(central) else { return }
        if manager.callStateMonitor.hasActiveCall {
            sendPhoneCallStateNotification(active: true, to: central)
        }
        #if os(iOS)
        manager.feature.validatePeer()
        #endif
        cancelLocalDiscoveryRenewal()
        manager.adaptive.applyDesiredConnectionLatency(for: central)
        requestBleIntervalProbeIfNeeded()
        considerProxyFallback()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        #if os(iOS)
        defer { manager.feature.validatePeer() }
        if manager.feature.didUnsubscribe(central, from: characteristic) { return }
        #endif
        let isKeepAliveChar = characteristic === keepAliveCharacteristic || characteristic === suspended?.notify
        guard isKeepAliveChar else { return }
        // A delayed unsubscribe from a retired characteristic must not erase
        // a replacement subscription for the same central.
        if keepAliveCharacteristic?.subscribedCentrals?.contains(where: { $0.identifier == central.identifier }) == true {
            return
        }
        if pendingWiFiDropNotify?.route.peer == central.identifier { pendingWiFiDropNotify = nil }
        if pendingPhoneCallPeer == central.identifier { clearPendingPhoneCallState() }
        if manager.connector.selectedSubscriberID == central.identifier {
            // Give this subscription-loss episode its own bounded attempt, even if
            // CoreBluetooth continues to report the previous advertisement active.
            cancelLocalDiscoveryRenewal()
            scheduleLocalDiscoveryRenewal(on: peripheral)
            let recover = endSelectedFallbackSubscription(peer: central.identifier)
            manager.connector.selectedSubscriberID = nil
            if recover { manager.connector.recoverCentralSearchAfterKeepAliveLoss() }
        }
        if manager.adaptive.confirmedBurstLatencyPeerID == central.identifier { manager.adaptive.confirmedBurstLatencyPeerID = nil }
        if manager.adaptive.activeAdaptiveCentralID == central.identifier { manager.adaptive.resetAdaptivePower() }
        manager.adaptive.pendingAdaptiveNotifications.removeAll { $0.centralID == central.identifier }
        if (keepAliveCharacteristic?.subscribedCentrals?.isEmpty ?? true) {
            pendingWiFiDropNotify = nil
            pendingAdaptiveReprobeNotify = false
            pendingKeepAliveProbeNotify = false
            clearPendingPhoneCallState()
        }
        if manager.adaptive.keepAliveCentral?.identifier == central.identifier { manager.adaptive.keepAliveCentral = nil }
        if manager.adaptive.lastRequestedLatency?.centralID == central.identifier { manager.adaptive.lastRequestedLatency = nil }
        manager.logMessage("🔕 Watch unsubscribed from KeepAlive notifications (7A1F0011, central: \(central.identifier))")
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        defer {
            if pendingMediaRouteNotify {
                notifyMediaRouteSnapshot(manager.mediaRouteCompanion.snapshot)
            }
            #if os(iOS)
            if peripheral === manager.peripheralManager { manager.feature.platformReady() }
            #endif
        }
        manager.adaptive.flushAdaptiveNotifications()
        flushPendingKeepAliveNotifications(peripheral: peripheral)
    }

    func sendKeepAliveReset(
        to subscribers: [CBCentral],
        characteristic: CBMutableCharacteristic,
        peripheral: CBPeripheralManager?
    ) -> Bool? {
        guard !manager.adaptive.pendingAdaptiveNotifications.contains(where: \.isEpochRollback) else { return false }
        if let keepAliveResetForTesting {
            return keepAliveResetForTesting(WearSysProxyManager.keepAliveResetPayload)
        }
        guard let peripheral, peripheral.state == .poweredOn, !subscribers.isEmpty else { return nil }
        return peripheral.updateValue(WearSysProxyManager.keepAliveResetPayload, for: characteristic, onSubscribedCentrals: subscribers)
    }

    private func clearPendingPhoneCallState() {
        pendingPhoneCallStateNotify = nil
        pendingPhoneCallPeer = nil
    }

    // Call status is private data. A raw subscription is not proof of a watch.
    // Restrict even broadcasts to the currently selected, verified subscriber.
    static func phoneCallTarget(selected: UUID?, requested: UUID?, subscribed: [UUID],
                                verified: (UUID) -> Bool) -> UUID? {
        guard let selected, requested == nil || requested == selected,
              subscribed.contains(selected), verified(selected) else { return nil }
        return selected
    }

    private func selectedPhoneCallTarget(requested: UUID?) -> UUID? {
        Self.phoneCallTarget(selected: manager.connector.subscribedWatchID, requested: requested,
            subscribed: keepAliveCharacteristic?.subscribedCentrals?.map(\.identifier) ?? [],
            verified: { manager.connector.isVerifiedKeepAlivePeer($0) })
    }

    func flushPendingPhoneCallStateNotification() {
        guard let active = pendingPhoneCallStateNotify else { return }
        // A previous subscriber's queued state cannot be retargeted.
        if phoneCallNotifyForTesting == nil {
            guard let peer = pendingPhoneCallPeer, selectedPhoneCallTarget(requested: peer) == peer else {
                clearPendingPhoneCallState()
                return
            }
        }
        sendPhoneCallStateNotification(active: active)
    }

    func sendPhoneCallStateNotification(active: Bool, to central: CBCentral? = nil) {
        guard manager.shouldRun, !manager.isStoppedByUser else { return }
        let characteristic = keepAliveCharacteristic
        let targetID = selectedPhoneCallTarget(requested: central?.identifier)
        let target = characteristic?.subscribedCentrals?.first(where: { $0.identifier == targetID })
        guard target != nil || phoneCallNotifyForTesting != nil else {
            // A rejected explicit subscriber must not discard a verified
            // peer's queued update; broadcast state without a target may.
            if central == nil { clearPendingPhoneCallState() }
            return
        }
        // Keep the established rollback -> RESET -> CALL ordering while the
        // selected peer is still subscribed. Never send during the disconnected
        // interval after physical ACL teardown until the restart finishes.
        guard !manager.adaptive.pendingAdaptiveNotifications.contains(where: \.isEpochRollback),
              !pendingKeepAliveResetNotify, !manager.acl.isAwaitingAclResetRestart else {
            pendingPhoneCallStateNotify = active
            pendingPhoneCallPeer = targetID
            return
        }
        let payload = active ? WearSysProxyManager.keepAliveCallActivePayload : WearSysProxyManager.keepAliveCallInactivePayload
        let didSend: Bool
        if let phoneCallNotifyForTesting {
            didSend = phoneCallNotifyForTesting(payload)
        } else if let peripheralManager = manager.peripheralManager, peripheralManager.state == .poweredOn,
                  let characteristic, let target {
            didSend = peripheralManager.updateValue(payload, for: characteristic, onSubscribedCentrals: [target])
        } else {
            return
        }
        if didSend {
            clearPendingPhoneCallState()
        } else {
            pendingPhoneCallStateNotify = active
            pendingPhoneCallPeer = targetID
        }
    }

    @discardableResult
    func sendWiFiDropNotification(_ payload: Data, to route: FileControlRoute, peripheral: CBPeripheralManager?) -> Bool {
        guard fileControlRoute == route, let peripheral, peripheral.state == .poweredOn,
              peripheral === manager.peripheralManager, let char = keepAliveCharacteristic,
              let watch = char.subscribedCentrals?.first(where: { $0.identifier == route.peer }),
              watch.maximumUpdateValueLength >= payload.count else { return false }
        if !pendingKeepAliveResetNotify,
           !manager.adaptive.pendingAdaptiveNotifications.contains(where: \.isEpochRollback),
           peripheral.updateValue(payload, for: char, onSubscribedCentrals: [watch]) {
            pendingWiFiDropNotify = nil
        } else {
            pendingWiFiDropNotify = PendingFileControl(payload: payload, route: route)
        }
        return true // admitted for this link only; not proof of delivery
    }

    func flushPendingKeepAliveNotifications(peripheral: CBPeripheralManager?) {
        guard !manager.adaptive.pendingAdaptiveNotifications.contains(where: \.isEpochRollback) else { return }
        defer {
            let probePending = !manager.adaptive.isAdaptiveEpochActive &&
                (pendingAdaptiveReprobeNotify || (pendingKeepAliveProbeNotify && currentBleIntervalMs == nil))
            if !pendingKeepAliveResetNotify, pendingPhoneCallStateNotify == nil, !probePending,
               let pending = pendingWiFiDropNotify {
                pendingWiFiDropNotify = nil
                sendWiFiDropNotification(pending.payload, to: pending.route, peripheral: peripheral)
            }
        }
        let subscribers = keepAliveCharacteristic?.subscribedCentrals ?? []
        if !manager.adaptive.isAdaptiveEpochActive && pendingKeepAliveResetNotify {
            let targets = subscribers.filter { resetTargetCentralIDs.contains($0.identifier) }
            if manager.acl.isAclResetTeardownInProgress, manager.shouldRun, let char = keepAliveCharacteristic {
                pendingKeepAliveResetNotify =
                    sendKeepAliveReset(to: targets, characteristic: char, peripheral: peripheral) == false
            } else {
                pendingKeepAliveResetNotify = false
            }
        }
        if !pendingKeepAliveResetNotify {
            flushPendingPhoneCallStateNotification()
        }
        if pendingPSM { sendProxyFallback() }
        guard !manager.adaptive.isAdaptiveEpochActive, manager.shouldRun, effectivePeripheralState == .poweredOn,
              let char = keepAliveCharacteristic else { return }
        let hasSubscribers = !subscribers.isEmpty || simulatedKeepAliveHasSubscribersForTesting
        guard hasSubscribers else {
            pendingAdaptiveReprobeNotify = false
            return
        }
        if pendingAdaptiveReprobeNotify {
            if sendKeepAliveProbePayload(to: subscribers, characteristic: char, peripheral: peripheral) {
                pendingAdaptiveReprobeNotify = false
                pendingKeepAliveProbeNotify = false
                manager.logMessage("📡 Resent pending PROBE (0xD7) to Watch (7A1F0011)")
            }
        } else if pendingKeepAliveProbeNotify && currentBleIntervalMs == nil && !subscribers.isEmpty,
           let peripheral, peripheral.state == .poweredOn {
            let didSend = peripheral.updateValue(WearSysProxyManager.keepAliveProbePayload, for: char, onSubscribedCentrals: nil)
            if didSend {
                pendingKeepAliveProbeNotify = false
                manager.logMessage("📡 Resent pending PROBE to Watch (7A1F0011)")
            }
        }
    }

    func sendKeepAliveProbePayload(
        to subscribers: [CBCentral],
        characteristic: CBMutableCharacteristic,
        peripheral: CBPeripheralManager?
    ) -> Bool {
        if let keepAliveProbeForTesting {
            return keepAliveProbeForTesting(WearSysProxyManager.keepAliveProbePayload)
        }
        guard let peripheral, peripheral.state == .poweredOn, !subscribers.isEmpty else {
            return false
        }
        return peripheral.updateValue(WearSysProxyManager.keepAliveProbePayload, for: characteristic, onSubscribedCentrals: subscribers)
    }

    func triggerAdaptiveReprobeIfNeeded(afterStop: Bool = false) {
        guard manager.shouldRun, !manager.adaptive.isAdaptiveEpochActive,
              let char = keepAliveCharacteristic else { return }
        let subscribers = char.subscribedCentrals ?? []
        let hasSubscribers = !subscribers.isEmpty || simulatedKeepAliveHasSubscribersForTesting
        guard hasSubscribers else { return }
        if afterStop {
            bleIntervalProbeAttemptCountForTesting += 1
            manager.logMessage("Bridge restarted with a retained KeepAlive subscription; sending PROBE")
        } else {
            manager.logMessage("♻️ Adaptive BLE enabled; requesting a new HELLO from Watch")
        }
        guard !manager.acl.isAclResetTeardownInProgress, manager.adaptive.pendingAdaptiveNotifications.isEmpty else {
            pendingAdaptiveReprobeNotify = true
            return
        }
        let didSend = sendKeepAliveProbePayload(to: subscribers, characteristic: char, peripheral: manager.peripheralManager)
        pendingAdaptiveReprobeNotify = !didSend
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        let reqChar = request.characteristic
        if reqChar.uuid == WearSysProxyManager.mediaRouteStateCharUUID {
            guard manager.shouldRun, let payload = IosMediaRouteCompanion.encodeSnapshot(manager.mediaRouteCompanion.snapshot) else {
                peripheral.respond(to: request, withResult: .unlikelyError)
                return
            }
            guard request.offset >= 0, request.offset <= payload.count else {
                peripheral.respond(to: request, withResult: .invalidOffset)
                return
            }
            request.value = payload.subdata(in: request.offset..<payload.count)
            peripheral.respond(to: request, withResult: .success)
            return
        }
        let isKeepAliveChar = reqChar.uuid == WearSysProxyManager.keepAliveCharUUID &&
            (keepAliveCharacteristic == nil || reqChar == keepAliveCharacteristic)
        guard isKeepAliveChar else {
            peripheral.respond(to: request, withResult: .attributeNotFound)
            return
        }
        guard let payload = WearSysProxyManager.keepAliveReadPayload(forOffset: request.offset) else {
            peripheral.respond(to: request, withResult: .invalidOffset)
            return
        }
        request.value = payload
        peripheral.respond(to: request, withResult: .success)
        // Answer standard reads for compatibility, but only positively identified
        // watches can change proxy discovery or latency state.
        guard manager.connector.isVerifiedKeepAlivePeer(request.central.identifier) else { return }
        manager.adaptive.applyLegacyKeepAliveReadLatency(for: request.central)

        if manager.acl.isAwaitingAclResetRestart {
            manager.acl.pendingWatchCentralAfterTeardown = request.central
            return
        }

        // If Watch just read KeepAlive while we are waiting to attach, reattach immediately on the active LE ACL
        manager.connector.reattachWatchOnActiveAclIfNeeded(for: request.central, reason: "read KeepAlive 7A1F0011")
        requestBleIntervalProbeIfNeeded()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        guard let first = requests.first else { return }
        #if os(iOS)
        if manager.feature.didReceiveWrite(requests, first: first, on: peripheral) { return }
        #endif
        var result: CBATTError.Code = .success
        var mediaCommands: [IosMediaRouteCommand] = []
        for request in requests {
            let reqChar = request.characteristic
            if reqChar.uuid == WearSysProxyManager.mediaRouteCmdCharUUID {
                guard manager.shouldRun else {
                    result = .writeNotPermitted
                    continue
                }
                guard request.offset == 0 else {
                    result = .invalidOffset
                    continue
                }
                mediaCommands.append(IosMediaRouteCompanion.parseCommand(request.value ?? Data()))
                continue
            }
            let isIntervalChar = reqChar.uuid == WearSysProxyManager.keepAliveIntervalCharUUID &&
                (keepAliveIntervalCharacteristic == nil || reqChar == keepAliveIntervalCharacteristic)
            guard isIntervalChar else {
                result = .attributeNotFound
                continue
            }
            guard request.offset == 0 else {
                result = .invalidOffset
                continue
            }
            if let data = request.value {
                handleKeepAliveIntervalWriteData(data, from: request.central)
            }
        }
        peripheral.respond(to: first, withResult: result)
        if result == .success {
            for command in mediaCommands {
                manager.mediaRouteCompanion.execute(command)
            }
        }
    }

    func notifyMediaRouteSnapshot(_ snapshot: IosMediaRouteSnapshot, central: CBCentral? = nil) {
        guard manager.shouldRun,
              let peripheral = manager.peripheralManager, peripheral.state == .poweredOn,
              let characteristic = keepAliveService?.characteristics?.first(where: {
                  $0.uuid == WearSysProxyManager.mediaRouteStateCharUUID
              }) as? CBMutableCharacteristic,
              let payload = IosMediaRouteCompanion.encodeSnapshot(snapshot) else { return }

        let centrals = central.map { [$0] } ?? characteristic.subscribedCentrals ?? []
        // A snapshot must fit in one notification. Smaller MTUs can use GATT reads.
        let recipients = centrals.filter { $0.maximumUpdateValueLength >= payload.count }
        if central == nil { pendingMediaRouteNotify = false }
        guard !recipients.isEmpty else { return }
        if !manager.adaptive.pendingAdaptiveNotifications.isEmpty || pendingKeepAliveResetNotify ||
            pendingAdaptiveReprobeNotify ||
            (pendingKeepAliveProbeNotify && currentBleIntervalMs == nil) ||
            !peripheral.updateValue(payload, for: characteristic, onSubscribedCentrals: recipients) {
            pendingMediaRouteNotify = true
        }
    }

    /// Returns true for a handled file-control payload, including an unbound request we discard.
    @discardableResult
    func routeFileWake(_ data: Data, sender: UUID?, authenticated route: FileControlRoute?) -> Bool {
        let bluetooth = WiFiDropBleSignal.isBleWakeRequest(data)
        guard bluetooth || data == WiFiDropBleSignal.wakeRequestPayload else { return false }
        if let route, route.peer == sender {
            if bluetooth { manager.onBleDropWakeRequest?(route) }
            else { manager.onWiFiDropWakeRequest?(route) }
        }
        return true
    }

    @discardableResult
    func handleKeepAliveIntervalWriteData(
        _ data: Data, from central: CBCentral? = nil, peerID: UUID? = nil
    ) -> Int? {
        if WiFiDropBleSignal.isBleWakeRequest(data) || data == WiFiDropBleSignal.wakeRequestPayload {
            routeFileWake(data, sender: central?.identifier ?? peerID, authenticated: fileControlRoute)
            return nil
        }
        if LinkPowerProtocol.isBinaryFrame(data: data) {
            guard let frame = LinkPowerFrame.decode(data: data), let id = central?.identifier ?? peerID else { return nil }
            if let central, !manager.connector.isVerifiedKeepAlivePeer(central.identifier) { return nil }
            if manager.acl.isAwaitingAclResetRestart && frame.type == .hello {
                if let central {
                    manager.acl.pendingWatchCentralAfterTeardown = central
                }
                manager.acl.pendingHelloAfterTeardown = (frame, id, central)
            } else {
                manager.adaptive.handleAdaptiveFrame(frame, from: id, central: central)
            }
            return nil
        }
        guard let ms = WearSysProxyManager.parseBleIntervalMs(from: data) else { return nil }
        if let central, !manager.connector.isVerifiedKeepAlivePeer(central.identifier) { return nil }
        if manager.acl.isAwaitingAclResetRestart {
            if let central = central {
                manager.acl.pendingWatchCentralAfterTeardown = central
            }
            manager.acl.pendingIntervalDataAfterTeardown = (data, central, peerID)
            return ms
        }
        if manager.adaptive.isAdaptiveEpochActive {
            if let senderID = central?.identifier ?? peerID, senderID != manager.adaptive.activeAdaptiveCentralID { return ms }
            // A legacy GATT RTT estimate can arrive after the controller observation.
            guard manager.adaptive.lastAdaptiveObservation == nil else { return ms }
        }
        stopBleIntervalProbeTimer()
        pendingKeepAliveProbeNotify = false
        currentBleIntervalMs = ms
        manager.l2cap.v1Session?.updateBleIntervalMs(ms)
        manager.onBleIntervalChange?(ms)
        manager.logMessage("📶 Watch reported BLE interval: \(ms)ms")
        guard !manager.adaptive.isAdaptiveEpochActive else { return ms }

        if ms >= 25, let senderID = central?.identifier ?? peerID, senderID == manager.adaptive.confirmedBurstLatencyPeerID {
            manager.adaptive.confirmedBurstLatencyPeerID = nil
        }

        if ms <= 20 {
            manager.logMessage("🎉 BLE interval optimized to \(ms)ms (Watch role[Central])")
            if let central = central {
                manager.connector.reattachWatchOnActiveAclIfNeeded(for: central, reason: "reported a \(ms)ms interval")
            }
        }
        return ms
    }

    func resetBleIntervalIfNeeded() {
        guard currentBleIntervalMs != nil else { return }
        currentBleIntervalMs = nil
        manager.onBleIntervalChange?(nil)
    }

    func requestBleIntervalProbeIfNeeded() {
        guard !manager.adaptive.isAdaptiveEpochActive, !pendingAdaptiveReprobeNotify else { return }
        guard manager.shouldRun,
              currentBleIntervalMs == nil,
              manager.connectionState != .connecting,
              manager.connectionState != .discovering,
              effectivePeripheralState == .poweredOn,
              let char = keepAliveCharacteristic else {
            return
        }
        if manager.gatt.lastProxyConfigWriteAt > 0,
           (ProcessInfo.processInfo.systemUptime - manager.gatt.lastProxyConfigWriteAt) < 5.0 {
            return
        }
        let hasSubscribers = !(char.subscribedCentrals?.isEmpty ?? true) || simulatedKeepAliveHasSubscribersForTesting
        guard hasSubscribers else { return }
        bleIntervalProbeAttemptCountForTesting += 1
        guard let pm = manager.peripheralManager, pm.state == .poweredOn else {
            return
        }
        let didSend = pm.updateValue(WearSysProxyManager.keepAliveProbePayload, for: char, onSubscribedCentrals: nil)
        if didSend {
            pendingKeepAliveProbeNotify = false
            manager.logMessage("📡 Sent PROBE to Watch (7A1F0011) to refresh the BLE interval")
        } else {
            pendingKeepAliveProbeNotify = true
        }
    }

    func stopBleIntervalProbeTimer() {
        bleIntervalProbeTimer?.cancel()
        bleIntervalProbeTimer = nil
        bleIntervalProbeRetryCount = 0
    }

    func scheduleBleIntervalProbeWithRetryIfNeeded(afterStop: Bool = false) {
        guard !manager.adaptive.isAdaptiveEpochActive else { return }
        // Stop clears both sessions but leaves the services registered. A retained
        // subscriber gets no new CCCD callback, even just after a ProxyConfig write.
        if afterStop {
            triggerAdaptiveReprobeIfNeeded(afterStop: true)
        } else {
            requestBleIntervalProbeIfNeeded()
        }
        guard currentBleIntervalMs == nil, bleIntervalProbeTimer == nil else { return }
        let gen = manager.sessionGeneration
        bleIntervalProbeRetryCount = 0
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(deadline: .now() + 1.5, repeating: 2.5, leeway: .milliseconds(250))
        timer.setEventHandler { [weak manager] in
            guard let strongManager = manager,
                  strongManager.shouldRun,
                  !strongManager.isStoppedByUser,
                  strongManager.sessionGeneration == gen,
                  strongManager.keepAlive.currentBleIntervalMs == nil,
                  strongManager.keepAlive.bleIntervalProbeRetryCount < 12 else {
                manager?.keepAlive.stopBleIntervalProbeTimer()
                return
            }
            strongManager.keepAlive.bleIntervalProbeRetryCount += 1
            strongManager.keepAlive.requestBleIntervalProbeIfNeeded()
        }
        bleIntervalProbeTimer = timer
        timer.resume()
    }
}
