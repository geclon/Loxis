import CoreBluetooth
import Foundation
import os

internal final class WearSysProxyGattProxyConfigController {
    private static var discoveryServices: [CBUUID] {
        #if os(iOS)
        return [WearSysProxyManager.serviceUUID, HealthMailboxClient.service]
        #else
        return [WearSysProxyManager.serviceUUID]
        #endif
    }
    weak var manager: WearSysProxyManager!
    let bleQueue: DispatchQueue

    init(queue: DispatchQueue) {
        bleQueue = queue
    }

    // A new changeId stops the Watch proxy shard. Leave the first socket
    // attempt enough time to open, including its native reconnect delay.
    static let l2capRetryDelaysSeconds: [TimeInterval] = [6.0, 7.0, 7.0]
    var configCharacteristic: CBCharacteristic? {
        didSet {
            if configCharacteristic != nil { manager.keepAlive.resetProxyFallback() }
            if oldValue !== configCharacteristic {
                lastSentProxyConfig = nil
                lastProxyConfigWriteAt = 0
            }
        }
    }
    var pingCharacteristic: CBCharacteristic?
    var hasLoggedPingNotify = false
    var lastDiscoveredServiceUUIDs: [String] = []
    var discoverAttempts: Int = 0
    var discoveryTimeoutTimer: DispatchSourceTimer?
    var discoveryTimeoutForTesting: TimeInterval?
    var l2capRetryTimer: DispatchSourceTimer?
    private(set) var l2capRetryTimerID: UInt64 = 0
    var serviceUnavailableRetryTimer: DispatchSourceTimer?
    var serviceUnavailableRetryID = 0
    var lastSentProxyConfig: (peerId: UUID, psm: CBL2CAPPSM, changeId: Int)?
    var lastProxyConfigWriteAt: TimeInterval = 0
    var l2capRetryAttempt: Int = 0
    private var l2capRetryDeadline: TimeInterval?
    private var l2capRetryExhausted = false
    private var finalLegacyProbePeerID: UUID?
    var needsFinalLegacyProbe: Bool {
        l2capRetryExhausted && manager.keepAlive.needsFinalLegacyProbe
    }
    var l2capRetryDelaysForTesting: [TimeInterval]?
    var proxyConfigWriteForTesting: ((CBL2CAPPSM, Int) -> Void)?
    var peripheralReconnectForTesting: (() -> Void)?
    var watchPeripheralConnectedForTesting: Bool?
    var watchPeripheralIDForTesting: UUID?
    var serviceUnavailableRetryTickCountForTesting: Int = 0
    var serviceUnavailableRetryIntervalForTesting: TimeInterval?
    private enum InvalidHandleRecovery {
        case ready, rediscovering, blocked
    }
    private var invalidHandleRecovery: InvalidHandleRecovery = .ready

    var allowsKeepAliveProxyFallback: Bool {
        manager.proxyInternetEnabled && configCharacteristic == nil && proxyConfigWriteForTesting == nil && invalidHandleRecovery == .ready
    }

    var isWatchPeripheralConnected: Bool {
        watchPeripheralConnectedForTesting ?? (manager.connector.watchPeripheral?.state == .connected)
    }

    var activeWatchPeripheralID: UUID? {
        watchPeripheralIDForTesting ?? manager.connector.watchPeripheral?.identifier
    }

    func retryProxyConfigOnBleQueue() {
        guard !manager.l2cap.isL2capSessionActiveOrStarting,
              manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress,
              manager.l2cap.publishedPSM > 0 else { return }
        if manager.keepAlive.canRetryProxyFallback {
            guard canWriteDuringL2capRecovery() else { return }
            manager.incrementChangeId()
            manager.keepAlive.sendProxyFallback()
            return
        }
        guard isWatchPeripheralConnected, activeWatchPeripheralID != nil,
              configCharacteristic != nil || proxyConfigWriteForTesting != nil,
              canWriteDuringL2capRecovery() else { return }
        manager.incrementChangeId()
        manager.logMessage("🔄 Resending ProxyConfig (PSM: \(manager.l2cap.publishedPSM), changeId: \(manager.changeId))...")
        sendProxyConfig()
    }

    /// Evaluates discovered GATT service UUIDs against `maxDiscoverAttemptsPerConnection`.
    /// When an L2CAP V1 channel is already open, missing `3675C0FF` is ignored (`.foundTargetService`)
    /// so an active data session never degrades into `.serviceUnavailable`.
    func evaluateDiscoveryAttempt(
        serviceUUIDStrings: [String],
        isL2capChannelOpen: Bool = false
    ) -> WearSysProxyManager.DiscoveryEvaluation {
        let targetString = WearSysProxyManager.serviceUUID.uuidString
        let effectiveServices = (!serviceUUIDStrings.isEmpty || lastDiscoveredServiceUUIDs.isEmpty)
            ? serviceUUIDStrings
            : lastDiscoveredServiceUUIDs
        if isL2capChannelOpen {
            discoverAttempts = 0
            lastDiscoveredServiceUUIDs = effectiveServices
            return .foundTargetService
        }
        if serviceUUIDStrings.contains(where: { $0.caseInsensitiveCompare(targetString) == .orderedSame }) {
            discoverAttempts = 0
            lastDiscoveredServiceUUIDs = effectiveServices
            return .foundTargetService
        }

        lastDiscoveredServiceUUIDs = effectiveServices
        if discoverAttempts < WearSysProxyManager.maxDiscoverAttemptsPerConnection {
            discoverAttempts += 1
            return .retrySpecificService(attempt: discoverAttempts)
        }
        return .serviceUnavailable(discoveredServices: effectiveServices)
    }

    /// Transitions manager into non-destructive `.serviceUnavailable` wait mode: keeps `shouldRun = true`
    /// and preserves `publishedPSM` L2CAP listener so Watch can still connect directly or expose `3675C0FF` later
    /// (detected via `didModifyServices` without aggressive 10s GATT polling).
    @discardableResult
    func applyServiceUnavailableWaitingState(
        discoveredServices: [String],
        onMessage: ((String) -> Void)? = nil
    ) -> Bool {
        guard manager.proxyInternetEnabled, !manager.l2cap.isL2capSessionActiveOrStarting && manager.l2cap.v1Session?.isChannelOpen != true else {
            return false
        }
        manager.shouldRun = true
        manager.connector.reconnectAttempt = 0
        lastDiscoveredServiceUUIDs = discoveredServices
        if manager.keepAlive.canRetryProxyFallback { return true }
        manager.setConnectionState(.serviceUnavailable)
        manager.keepAlive.considerProxyFallback()
        if manager.keepAlive.canRetryProxyFallback { return true }
        manager.setDiagnostic(BridgeDiagnosticMapper.diagnostic(for: .sysProxyServiceUnavailable))
        let servicesDesc = discoveredServices.isEmpty ? "none" : discoveredServices.joined(separator: ", ")
        let psmDesc = manager.l2cap.publishedPSM > 0 ? "L2CAP PSM \(manager.l2cap.publishedPSM) open" : "L2CAP publishing active"
        let msg = "Waiting for 3675C0FF from Watch (\(psmDesc), services: \(servicesDesc))"
        onMessage?(msg)
        manager.onStateChange(false, false, msg)
        return true
    }

    func enterServiceUnavailable(peripheral: CBPeripheral, discoveredServices: [String]) {
        guard !manager.isStoppedByUser else { return }
        guard applyServiceUnavailableWaitingState(discoveredServices: discoveredServices, onMessage: { [weak manager] msg in
            manager?.logMessage("⏳ \(msg)")
        }) else {
            manager.logMessage("ℹ️ L2CAP V1 session already active; ignoring missing 3675C0FF")
            return
        }

        if manager.keepAlive.effectivePeripheralState == .poweredOn {
            manager.keepAlive.ensureKeepAliveServiceAndAdvertising()
            if manager.l2cap.publishedPSM == 0 {
                manager.l2cap.publishL2CAP()
            }
            manager.keepAlive.scheduleBleIntervalProbeWithRetryIfNeeded()
        }

        // Keep `watchPeripheral` connected so both `didModifyServices` and periodic
        // `discoverServices([Self.serviceUUID])` retries recover immediately when 3675C0FF appears.
        manager.connector.watchPeripheral = peripheral
        peripheral.delegate = manager
        startServiceUnavailableRetryTimer(for: peripheral)
    }

    func startServiceUnavailableRetryTimer(for peripheral: CBPeripheral?) {
        stopServiceUnavailableRetryTimer()
        guard manager.proxyInternetEnabled, !manager.keepAlive.canRetryProxyFallback else { return }
        scheduleServiceUnavailableRetry(for: peripheral, attempt: 0)
    }

    func scheduleServiceUnavailableRetry(for peripheral: CBPeripheral?, attempt: Int) {
        let generation = manager.sessionGeneration
        let retryID = serviceUnavailableRetryID
        let initialInterval = serviceUnavailableRetryIntervalForTesting ?? WearSysProxyManager.serviceUnavailableRetryIntervalSeconds
        let delay = WearSysProxyManager.serviceUnavailableRetryDelay(initialInterval: initialInterval, attempt: attempt)
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(deadline: .now() + delay, leeway: .milliseconds(min(1_000, Int(delay * 100))))
        timer.setEventHandler { [weak manager] in
            guard let manager, manager.gatt.serviceUnavailableRetryID == retryID else { return }
            manager.gatt.handleServiceUnavailableRetryTick(for: peripheral, generation: generation)
            guard manager.gatt.serviceUnavailableRetryID == retryID else { return }
            manager.gatt.serviceUnavailableRetryTimer?.cancel()
            manager.gatt.scheduleServiceUnavailableRetry(for: peripheral, attempt: min(attempt + 1, 4))
        }
        serviceUnavailableRetryTimer = timer
        timer.resume()
    }

    func stopServiceUnavailableRetryTimer() {
        serviceUnavailableRetryID &+= 1
        serviceUnavailableRetryTimer?.cancel()
        serviceUnavailableRetryTimer = nil
    }

    func handleServiceUnavailableRetryTick(for peripheral: CBPeripheral?, generation: Int) {
        guard manager.shouldRun,
              !manager.isStoppedByUser,
              !manager.acl.isAclResetTeardownInProgress,
              manager.sessionGeneration == generation,
              manager.connectionState == .serviceUnavailable,
              !manager.keepAlive.canRetryProxyFallback else {
            stopServiceUnavailableRetryTimer()
            return
        }
        if manager.l2cap.isL2capSessionActiveOrStarting || manager.l2cap.v1Session?.isChannelOpen == true {
            stopServiceUnavailableRetryTimer()
            manager.setConnectionState(.active)
            return
        }

        serviceUnavailableRetryTickCountForTesting += 1

        if manager.keepAlive.effectivePeripheralState == .poweredOn {
            manager.keepAlive.ensureKeepAliveServiceAndAdvertising()
            if manager.l2cap.publishedPSM == 0 {
                manager.l2cap.publishL2CAP()
            }
            manager.keepAlive.requestBleIntervalProbeIfNeeded()
        }

        if let target = peripheral ?? manager.connector.watchPeripheral {
            if target.state == .connected {
                manager.logMessage("🔄 Checking again for 3675C0FF on Watch...")
                startDiscoveryTimeoutTimer(for: target)
                target.discoverServices(Self.discoveryServices)
            } else {
                stopServiceUnavailableRetryTimer()
                manager.connector.disconnectPeripheral(target, expectDisconnect: true)
                manager.connector.beginSearch()
            }
        }
    }

    func handleDiscoveryFailure(on peripheral: CBPeripheral, reason: String) {
        guard manager.proxyInternetEnabled else { return }
        if invalidHandleRecovery == .rediscovering {
            stopForInvalidProxyConfigHandle()
            return
        }
        guard peripheral.state == .connected else {
            reconnectWatchPeripheral(peripheral, reason: reason)
            return
        }
        if discoverAttempts < WearSysProxyManager.maxDiscoverAttemptsPerConnection {
            discoverAttempts += 1
            manager.logMessage("🔍 Retrying ProxyGattServer (3675C0FF) discovery on existing BLE ACL, attempt \(discoverAttempts)/\(WearSysProxyManager.maxDiscoverAttemptsPerConnection)...")
            startDiscoveryTimeoutTimer(for: peripheral)
            peripheral.discoverServices(Self.discoveryServices)
        } else {
            enterServiceUnavailable(peripheral: peripheral, discoveredServices: lastDiscoveredServiceUUIDs)
        }
    }

    func startDiscoveryTimeoutTimer(for peripheral: CBPeripheral?) {
        stopDiscoveryTimeoutTimer()
        guard manager.proxyInternetEnabled, manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress,
              !manager.l2cap.isL2capSessionActiveOrStarting, manager.l2cap.v1Session?.isChannelOpen != true else { return }
        let generation = manager.sessionGeneration
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(deadline: .now() + (discoveryTimeoutForTesting ?? 6.0))
        timer.setEventHandler { [weak manager, weak peripheral] in
            guard let manager, manager.sessionGeneration == generation else { return }
            manager.gatt.stopDiscoveryTimeoutTimer()
            guard manager.shouldRun,
                  !manager.isStoppedByUser,
                  !manager.acl.isAclResetTeardownInProgress,
                  !manager.l2cap.isL2capSessionActiveOrStarting,
                  manager.l2cap.v1Session?.isChannelOpen != true,
                  manager.connectionState != .serviceUnavailable else { return }
            let reason = "GATT service discovery timed out"
            manager.logMessage("⚠️ \(reason)")
            let target = peripheral ?? manager.connector.watchPeripheral
            if let target, target.state == .connected {
                manager.gatt.handleDiscoveryFailure(on: target, reason: reason)
            } else {
                manager.gatt.reconnectWatchPeripheral(target, reason: reason)
            }
        }
        discoveryTimeoutTimer = timer
        timer.resume()
    }

    func stopDiscoveryTimeoutTimer() {
        discoveryTimeoutTimer?.cancel()
        discoveryTimeoutTimer = nil
    }

    private func reconnectWatchPeripheral(_ peripheral: CBPeripheral?, reason: String) {
        stopDiscoveryTimeoutTimer()
        if let peripheral {
            manager.connector.disconnectPeripheral(peripheral, expectDisconnect: true)
        }
        if let reconnect = peripheralReconnectForTesting {
            reconnect()
        } else {
            manager.connector.scheduleReconnect(reason: reason)
        }
    }

    // MARK: - CBPeripheralDelegate

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard manager.proxyInternetEnabled, manager.shouldRun, !manager.acl.isAclResetTeardownInProgress,
              invalidHandleRecovery != .blocked else { return }
        guard manager.connector.watchPeripheral?.identifier == peripheral.identifier else { return }
        stopDiscoveryTimeoutTimer()

        let isL2capOpen = manager.l2cap.isL2capSessionActiveOrStarting || (manager.l2cap.v1Session?.isChannelOpen == true)
        if finalLegacyProbePeerID == peripheral.identifier, !isL2capOpen {
            guard error == nil,
                  let proxy = peripheral.services?.first(where: { $0.uuid == WearSysProxyManager.serviceUUID }) else {
                finalLegacyProbePeerID = nil
                return
            }
            peripheral.discoverCharacteristics([WearSysProxyManager.configCharUUID, WearSysProxyManager.pingCharUUID], for: proxy)
            return
        }
        let isWaitingServiceUnavailable = (manager.connectionState == .serviceUnavailable)
        if let error = error {
            manager.logMessage("⚠️ Service discovery failed: \(error.localizedDescription)")
            if isL2capOpen || isWaitingServiceUnavailable || manager.keepAlive.canRetryProxyFallback {
                return
            }
            handleDiscoveryFailure(on: peripheral, reason: "GATT service discovery failed")
            return
        }

        let services = peripheral.services ?? []
        // The scan may contain only 180A; check the full service list once available.
        if !isL2capOpen, !manager.connector.canReuse(peripheral) {
            manager.logMessage("Ignoring Apple Bluetooth peripheral without a Wear proxy")
            manager.connector.releaseUnverifiedWatch(peripheral)
            manager.connector.beginSearch()
            return
        }
        let serviceUUIDStrings = services.map { $0.uuid.uuidString }
        let uuidList = serviceUUIDStrings.isEmpty ? "none" : serviceUUIDStrings.joined(separator: ", ")
        if !isWaitingServiceUnavailable {
            manager.logMessage("📋 Discovered GATT services (\(services.count)) [attempt \(discoverAttempts)/\(WearSysProxyManager.maxDiscoverAttemptsPerConnection)]: \(uuidList)")
        }

        if isL2capOpen {
            stopServiceUnavailableRetryTimer()
            if !serviceUUIDStrings.isEmpty {
                lastDiscoveredServiceUUIDs = serviceUUIDStrings
            }
            discoverAttempts = 0
            if let svc = services.first(where: { $0.uuid == WearSysProxyManager.serviceUUID }) {
                manager.logMessage("🎯 Found ProxyGattServer (\(svc.uuid.uuidString)) during active L2CAP. Discovering characteristics...")
                peripheral.discoverCharacteristics([WearSysProxyManager.configCharUUID, WearSysProxyManager.pingCharUUID], for: svc)
            } else {
                manager.logMessage("L2CAP is active. No proxy GATT service needed.")
            }
            return
        }

        if !services.contains(where: { $0.uuid == WearSysProxyManager.serviceUUID }) {
            if manager.keepAlive.canRetryProxyFallback { return }
            if invalidHandleRecovery == .rediscovering {
                stopForInvalidProxyConfigHandle()
                return
            }
        }

        if isWaitingServiceUnavailable {
            if let svc = services.first(where: { $0.uuid == WearSysProxyManager.serviceUUID }) {
                stopServiceUnavailableRetryTimer()
                discoverAttempts = 0
                lastDiscoveredServiceUUIDs = serviceUUIDStrings
                manager.setConnectionState(.discovering)
                manager.onStateChange(false, true, "Found ProxyGattServer (3675C0FF)...")
                manager.logMessage("🎯 ProxyGattServer (\(svc.uuid.uuidString)) is now available. Discovering characteristics...")
                startDiscoveryTimeoutTimer(for: peripheral)
                peripheral.discoverCharacteristics([WearSysProxyManager.configCharUUID, WearSysProxyManager.pingCharUUID], for: svc)
            } else if !serviceUUIDStrings.isEmpty {
                lastDiscoveredServiceUUIDs = serviceUUIDStrings
            }
            return
        }

        if !manager.proxyInternetEnabled, !services.contains(where: { $0.uuid == WearSysProxyManager.serviceUUID }) { return }
        let currentAttempt = discoverAttempts
        switch evaluateDiscoveryAttempt(serviceUUIDStrings: serviceUUIDStrings, isL2capChannelOpen: isL2capOpen) {
        case .foundTargetService:
            if let svc = services.first(where: { $0.uuid == WearSysProxyManager.serviceUUID }) {
                // Keep the retry budget until ProxyConfig is discovered.
                discoverAttempts = currentAttempt
                manager.logMessage("🎯 Found ProxyGattServer (\(svc.uuid.uuidString)). Discovering characteristics...")
                startDiscoveryTimeoutTimer(for: peripheral)
                peripheral.discoverCharacteristics([WearSysProxyManager.configCharUUID, WearSysProxyManager.pingCharUUID], for: svc)
            }
        case .retrySpecificService(let attempt):
            manager.logMessage("🔍 Explicit ProxyGattServer (3675C0FF) discovery, attempt \(attempt)/\(WearSysProxyManager.maxDiscoverAttemptsPerConnection)...")
            startDiscoveryTimeoutTimer(for: peripheral)
            peripheral.discoverServices(Self.discoveryServices)
        case .serviceUnavailable(let discovered):
            enterServiceUnavailable(peripheral: peripheral, discoveredServices: discovered)
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
        guard manager.proxyInternetEnabled, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress else { return }
        guard peripheral.state == .connected else { return }
        guard WearSysProxyManager.shouldAcceptModifiedServices(
            peripheralID: peripheral.identifier,
            watchPeripheralID: manager.connector.watchPeripheral?.identifier,
            connectionState: manager.connectionState
        ) else {
            return
        }
        if manager.l2cap.isL2capSessionActiveOrStarting || manager.l2cap.v1Session?.isChannelOpen == true {
            let invalidatedList = invalidatedServices.map { $0.uuid.uuidString }.joined(separator: ", ")
            manager.logMessage("ℹ️ Ignoring didModifyServices (\(invalidatedList.isEmpty ? "service list" : invalidatedList)) while L2CAP V1 is open")
            return
        }

        let invalidatedProxy = invalidatedServices.contains { $0.uuid == WearSysProxyManager.serviceUUID }
        if !invalidatedProxy && (manager.keepAlive.canRetryProxyFallback || invalidHandleRecovery == .blocked) { return }

        let invalidatedList = invalidatedServices.map { $0.uuid.uuidString }.joined(separator: ", ")
        manager.logMessage("🔄 Watch GATT services changed (\(invalidatedList.isEmpty ? "service list" : invalidatedList)); checking for 3675C0FF...")

        if invalidatedProxy {
            if invalidHandleRecovery == .blocked { resetInvalidHandleRecovery() }
            configCharacteristic = nil
            pingCharacteristic = nil
            hasLoggedPingNotify = false
            stopL2capRetryTimer()
        }

        manager.shouldRun = true
        manager.connector.stopReconnectTimer()
        stopServiceUnavailableRetryTimer()
        manager.connector.watchPeripheral = peripheral
        peripheral.delegate = manager
        discoverAttempts = 1
        manager.setConnectionState(.discovering)
        manager.onStateChange(false, true, "Refreshing Watch GATT services...")

        if manager.l2cap.publishedPSM == 0 && manager.peripheralManager?.state == .poweredOn {
            manager.l2cap.publishL2CAP()
        }

        startDiscoveryTimeoutTimer(for: peripheral)
        peripheral.discoverServices(nil)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard manager.proxyInternetEnabled, manager.shouldRun, !manager.acl.isAclResetTeardownInProgress,
              invalidHandleRecovery != .blocked,
              manager.connector.watchPeripheral?.identifier == peripheral.identifier,
              service.uuid == WearSysProxyManager.serviceUUID else { return }
        stopDiscoveryTimeoutTimer()
        guard manager.connectionState != .serviceUnavailable else { return }
        if finalLegacyProbePeerID == peripheral.identifier {
            finalLegacyProbePeerID = nil
            guard error == nil,
                  service.characteristics?.contains(where: { $0.uuid == WearSysProxyManager.configCharUUID }) == true else { return }
            resetL2capRetryBudget()
            if manager.currentDiagnostic?.code == .l2capOpenFailed { manager.setDiagnostic(nil) }
        }

        let isL2capOpen = manager.l2cap.isL2capSessionActiveOrStarting || (manager.l2cap.v1Session?.isChannelOpen == true)
        if let error = error {
            manager.logMessage("⚠️ Characteristic discovery failed: \(error.localizedDescription)")
            if isL2capOpen {
                return
            }
            handleDiscoveryFailure(on: peripheral, reason: "GATT characteristic discovery failed")
            return
        }

        guard let characteristics = service.characteristics else {
            manager.logMessage("⚠️ No characteristics for service \(service.uuid.uuidString)")
            if isL2capOpen {
                return
            }
            handleDiscoveryFailure(on: peripheral, reason: "ProxyGattServer characteristics missing")
            return
        }

        var foundConfig = false
        for ch in characteristics {
            if ch.uuid == WearSysProxyManager.configCharUUID {
                foundConfig = true
                manager.saveWatchPeripheralUUID(peripheral.identifier)
                discoverAttempts = 0
                manager.logMessage("🎯 Found ProxyConfig characteristic (\(ch.uuid.uuidString))!")
                if manager.keepAlive.canRetryProxyFallback { resetL2capRetryBudget() }
                configCharacteristic = ch
                manager.connector.reconnectAttempt = 0
                manager.setConnectionState(.active)
                sendProxyConfigIfReady()
            } else if ch.uuid == WearSysProxyManager.pingCharUUID {
                pingCharacteristic = ch
                if ch.properties.contains(.notify) && !ch.isNotifying {
                    manager.logMessage("🔔 Subscribing to Ping notifications (\(ch.uuid.uuidString))...")
                    peripheral.setNotifyValue(true, for: ch)
                }
            }
        }

        if !foundConfig {
            manager.logMessage("⚠️ Found 3675C0FF, but ProxyConfig characteristic (C8625A0B) is missing")
            if !isL2capOpen {
                handleDiscoveryFailure(on: peripheral, reason: "ProxyConfig characteristic missing")
            }
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard manager.connector.watchPeripheral?.identifier == peripheral.identifier else { return }
        guard characteristic.uuid == WearSysProxyManager.pingCharUUID else { return }

        if let error = error {
            manager.logMessage("⚠️ Failed to subscribe to Ping notifications (\(characteristic.uuid.uuidString)): \(error.localizedDescription)")
        } else if characteristic.isNotifying {
            manager.logMessage("🔔 Ping notification subscription enabled (\(characteristic.uuid.uuidString))")
        } else {
            manager.logMessage("🔕 Ping notifications disabled (\(characteristic.uuid.uuidString))")
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard manager.connector.watchPeripheral?.identifier == peripheral.identifier else { return }
        guard characteristic.uuid == WearSysProxyManager.pingCharUUID else { return }

        if let error = error {
            manager.logMessage("⚠️ Failed to receive Ping notification: \(error.localizedDescription)")
            return
        }

        let byteCount = characteristic.value?.count ?? 0
        if !hasLoggedPingNotify {
            hasLoggedPingNotify = true
            // Do NOT stop l2capRetryTimer on Ping notify: Watch also sends 0-byte Ping on DISCONNECTED.
            manager.logMessage("🏓 Received first Ping notification from Watch (\(byteCount) bytes)")
        } else {
            manager.osLog.debug("[GW7WearSysProxy] Ping notify (\(byteCount, privacy: .public) bytes)")
        }
    }

    // MARK: - Sending ProxyConfig Protobuf

    func sendProxyConfigIfReady() {
        guard manager.proxyInternetEnabled, manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress else { return }
        guard !manager.l2cap.isL2capSessionActiveOrStarting else { return }
        guard configCharacteristic != nil || proxyConfigWriteForTesting != nil,
              let peerId = activeWatchPeripheralID else { return }
        if manager.l2cap.publishedPSM == 0 {
            manager.logMessage("⚠️ ProxyConfig ready while publishedPSM == 0")
            manager.l2cap.publishL2CAP()
            return
        }
        let now = ProcessInfo.processInfo.systemUptime
        if let last = lastSentProxyConfig,
           last.peerId == peerId,
           last.psm == manager.l2cap.publishedPSM,
           last.changeId == manager.changeId,
           lastProxyConfigWriteAt > 0,
           (l2capRetryTimer != nil || (now - lastProxyConfigWriteAt) < 2.0) {
            if l2capRetryTimer == nil { startL2capRetryTimer() }
            return
        }
        sendProxyConfig()
    }

    func sendProxyConfig() {
        guard let peerId = activeWatchPeripheralID, invalidHandleRecovery != .blocked,
              canWriteDuringL2capRecovery() else { return }
        if let write = proxyConfigWriteForTesting {
            recordProxyConfigWrite(for: peerId)
            write(manager.l2cap.publishedPSM, manager.changeId)
            startL2capRetryTimer()
            return
        }
        guard let ch = configCharacteristic, let p = manager.connector.watchPeripheral else { return }
        let configData = WearProxyProtobuf.encodeProxyConfig(
            psm: Int(manager.l2cap.publishedPSM),
            minPingIntervalSeconds: 15,
            changeId: manager.changeId
        )

        recordProxyConfigWrite(for: peerId)
        manager.logMessage("📤 Writing ProxyConfig protobuf (\(configData.count) bytes, PSM: \(manager.l2cap.publishedPSM), changeId: \(manager.changeId)) to Watch...")

        let writeType: CBCharacteristicWriteType = ch.properties.contains(.write) ? .withResponse : .withoutResponse
        p.writeValue(configData, for: ch, type: writeType)

        startL2capRetryTimer()
    }

    private func recordProxyConfigWrite(for peerId: UUID) {
        lastSentProxyConfig = (peerId: peerId, psm: manager.l2cap.publishedPSM, changeId: manager.changeId)
        lastProxyConfigWriteAt = ProcessInfo.processInfo.systemUptime
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        guard manager.proxyInternetEnabled, peripheral === manager.connector.watchPeripheral, characteristic === configCharacteristic else { return }
        if let error = error {
            manager.logMessage("⚠️ Failed to write ProxyConfig: \(error.localizedDescription)")
            if recoverInvalidProxyConfigHandle(error, rediscover: {
                self.startDiscoveryTimeoutTimer(for: peripheral)
                peripheral.discoverServices(Self.discoveryServices)
            }) { return }
            // Fallback to withoutResponse if needed
            if characteristic.uuid == WearSysProxyManager.configCharUUID,
               manager.shouldRun,
               manager.l2cap.publishedPSM > 0,
               characteristic.properties.contains(.writeWithoutResponse) {
                let configData = WearProxyProtobuf.encodeProxyConfig(
                    psm: Int(manager.l2cap.publishedPSM),
                    minPingIntervalSeconds: 15,
                    changeId: manager.changeId
                )
                peripheral.writeValue(configData, for: characteristic, type: .withoutResponse)
            } else {
                lastSentProxyConfig = nil
                lastProxyConfigWriteAt = 0
            }
        } else {
            resetInvalidHandleRecovery()
            manager.logMessage("✅ ProxyConfig written to Watch. Waiting for Watch to open L2CAP...")
        }
    }

    @discardableResult
    func recoverInvalidProxyConfigHandle(_ error: Error, rediscover: () -> Void) -> Bool {
        let failure = error as NSError
        guard failure.domain == CBATTErrorDomain, failure.code == CBATTError.Code.invalidHandle.rawValue
        else { return false }
        guard manager.shouldRun, !manager.acl.isAclResetTeardownInProgress,
              !manager.l2cap.isL2capSessionActiveOrStarting else { return true }
        if invalidHandleRecovery == .ready {
            invalidHandleRecovery = .rediscovering
            stopL2capRetryTimer()
            resetL2capRetryBudget()
            configCharacteristic = nil
            pingCharacteristic = nil
            hasLoggedPingNotify = false
            discoverAttempts = 1
            manager.logMessage("ProxyConfig ATT handle is invalid. Rediscovering the Watch GATT service and characteristics.")
            manager.setConnectionState(.discovering)
            manager.onStateChange(false, true, "Refreshing Watch GATT services...")
            rediscover()
        } else {
            stopForInvalidProxyConfigHandle()
        }
        return true
    }

    func resetInvalidHandleRecovery() {
        invalidHandleRecovery = .ready
        finalLegacyProbePeerID = nil
        if manager.currentDiagnostic?.code == .sysProxyInvalidHandle {
            manager.setDiagnostic(nil)
        }
    }

    private func stopForInvalidProxyConfigHandle() {
        invalidHandleRecovery = .blocked
        stopDiscoveryTimeoutTimer()
        stopServiceUnavailableRetryTimer()
        stopL2capRetryTimer()
        configCharacteristic = nil
        pingCharacteristic = nil
        let diagnostic = BridgeDiagnosticMapper.diagnostic(for: .sysProxyInvalidHandle)
        manager.setConnectionState(.error(diagnostic.title))
        manager.setDiagnostic(diagnostic)
        manager.logMessage(diagnostic.hint)
        manager.onStateChange(false, false, diagnostic.title)
    }

    func didConfigureProxyOverKeepAlive() {
        stopServiceUnavailableRetryTimer()
        stopDiscoveryTimeoutTimer()
        manager.connector.stopScanning()
        manager.connector.stopReconnectTimer()
        manager.connector.stopWatchCentralGraceTimer()
        manager.acl.clearWatchCentralOnlyWindow()
        if manager.currentDiagnostic?.code == .sysProxyServiceUnavailable ||
            (manager.currentDiagnostic?.code == .l2capOpenFailed && !l2capRetryExhausted) {
            manager.setDiagnostic(nil)
        }
        manager.setConnectionState(.active)
        manager.onStateChange(false, true, "Waiting for Watch to open L2CAP over KeepAlive…")
    }

    // MARK: - Progressive L2CAP Retry Watchdog

    func resetL2capRetryBudget() {
        stopL2capRetryTimer()
        l2capRetryAttempt = 0
        l2capRetryDeadline = nil
        l2capRetryExhausted = false
        finalLegacyProbePeerID = nil
    }

    func canWriteDuringL2capRecovery() -> Bool {
        guard manager.proxyInternetEnabled else { return false }
        if manager.l2cap.isL2capSessionActiveOrStarting { return true }
        if l2capRetryExhausted { return false }
        let now = ProcessInfo.processInfo.systemUptime
        if let deadline = l2capRetryDeadline, now >= deadline {
            exhaustL2capRetryBudget()
            return false
        }
        return true
    }

    private func exhaustL2capRetryBudget() {
        l2capRetryExhausted = true
        stopL2capRetryTimer()
        manager.setDiagnostic(BridgeDiagnosticMapper.diagnostic(for: .l2capOpenFailed))
        manager.logMessage("L2CAP did not open on PSM \(manager.l2cap.publishedPSM) after ProxyConfig retries")
        if let watch = manager.connector.watchPeripheral {
            probeLegacyProxyAfterKeepAliveRetries(on: watch)
        } else if needsFinalLegacyProbe {
            manager.connector.reattachForFinalLegacyProbe()
        }
    }

    func probeLegacyProxyAfterKeepAliveRetries(on peripheral: CBPeripheral) {
        guard peripheral.state == .connected else { return }
        probeLegacyProxyAfterKeepAliveRetries(for: peripheral.identifier) {
            peripheral.discoverServices(Self.discoveryServices)
        }
    }

    func probeLegacyProxyAfterKeepAliveRetries(for peerID: UUID, discover: () -> Void) {
        guard needsFinalLegacyProbe, manager.keepAlive.isSelectedFallbackPeer(peerID) else { return }
        manager.keepAlive.finishLegacyProbeBudget()
        finalLegacyProbePeerID = peerID
        manager.logMessage("Checking once for 3675C0FF after the KeepAlive PSM retries")
        discover()
    }

    func startL2capRetryTimer() {
        stopL2capRetryTimer()
        guard manager.proxyInternetEnabled, manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress,
              !manager.l2cap.isL2capSessionActiveOrStarting, manager.l2cap.v1Session?.isChannelOpen != true else { return }
        let delays = l2capRetryDelaysForTesting ?? Self.l2capRetryDelaysSeconds
        guard !delays.isEmpty else { return }
        let now = ProcessInfo.processInfo.systemUptime
        if l2capRetryDeadline == nil {
            l2capRetryDeadline = now + 20
        }
        guard let deadline = l2capRetryDeadline, canWriteDuringL2capRecovery() else { return }
        let delayIndex = min(l2capRetryAttempt, delays.count - 1)
        let delay = delays[delayIndex]
        let jitter = l2capRetryDelaysForTesting == nil ? Double.random(in: 0.9...1.1) : 1
        let gen = manager.sessionGeneration
        let timerID = l2capRetryTimerID
        let timer = DispatchSource.makeTimerSource(queue: bleQueue)
        timer.schedule(
            deadline: .now() + min(delay * jitter, max(0, deadline - now)),
            leeway: .milliseconds(l2capRetryDelaysForTesting == nil ? 250 : 0)
        )
        timer.setEventHandler { [weak manager] in
            manager?.gatt.consumeL2capRetryTimer(id: timerID, generation: gen)
        }
        l2capRetryTimer = timer
        timer.resume()
    }

    func consumeL2capRetryTimer(id: UInt64, generation: Int) {
        guard manager.sessionGeneration == generation, l2capRetryTimerID == id,
              l2capRetryTimer != nil else { return }
        stopL2capRetryTimer()
        guard manager.proxyInternetEnabled, manager.shouldRun, !manager.isStoppedByUser,
              !manager.acl.isAclResetTeardownInProgress,
              !manager.l2cap.isL2capSessionActiveOrStarting,
              manager.l2cap.v1Session?.isChannelOpen != true else { return }
        handleL2capRetryTick()
    }

    private func handleL2capRetryTick() {
        guard manager.proxyInternetEnabled else { return }
        if !isWatchPeripheralConnected && !manager.keepAlive.canRetryProxyFallback {
            manager.logMessage("⚠️ Watch BLE disconnected while waiting for L2CAP")
            configCharacteristic = nil
            pingCharacteristic = nil
            reconnectWatchPeripheral(manager.connector.watchPeripheral, reason: "Watch BLE disconnected while waiting for L2CAP")
            return
        }

        guard manager.l2cap.publishedPSM != 0 else {
            manager.l2cap.publishL2CAP()
            return
        }

        guard canWriteDuringL2capRecovery() else { return }
        guard l2capRetryAttempt < 2 else {
            exhaustL2capRetryBudget()
            return
        }
        l2capRetryAttempt += 1
        if manager.l2cap.replaceUnconfirmedListenerIfNeeded() { return }
        retryProxyConfigOnBleQueue()
    }

    func stopL2capRetryTimer() {
        l2capRetryTimerID &+= 1
        l2capRetryTimer?.cancel()
        l2capRetryTimer = nil
    }
}
