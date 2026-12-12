import CoreBluetooth
import Foundation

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

    func reattachWatchOnActiveAclIfNeeded(for watchCentral: CBCentral, reason: String) {
        guard manager.shouldRun,
              !manager.acl.isAclResetTeardownInProgress,
              watchPeripheral == nil,
              !manager.l2cap.isL2capSessionActiveOrStarting,
              let central = manager.centralManager,
              central.state == .poweredOn else {
            return
        }
        if let directPeripheral = central.retrievePeripherals(withIdentifiers: [watchCentral.identifier]).first,
           !isConnectTimedOutRecently(directPeripheral.identifier) {
            manager.acl.clearWatchCentralOnlyWindow()
            stopWatchCentralGraceTimer()
            stopReconnectTimer()
            let name = directPeripheral.name ?? ""
            let label = name.isEmpty ? watchCentral.identifier.uuidString : name
            manager.logMessage("⚡️ Watch \(reason) — reattaching to Watch-initiated ACL (\(label))...")
            connectToWatch(directPeripheral)
        } else if let match = findAlreadyConnectedWatch(in: central) {
            manager.acl.clearWatchCentralOnlyWindow()
            stopWatchCentralGraceTimer()
            stopReconnectTimer()
            let name = match.peripheral.name ?? ""
            let label = name.isEmpty ? watchCentral.identifier.uuidString : name
            manager.logMessage("⚡️ Watch \(reason) — reattaching to Watch-initiated ACL (\(label))...")
            manager.logMessage(match.logMessage)
            connectToWatch(match.peripheral)
        }
    }

    // MARK: - GATT Client (CBCentralManagerDelegate)

    func findAlreadyConnectedWatch(in central: CBCentralManager) -> (peripheral: CBPeripheral, logMessage: String)? {
        // 1. Reattach immediately to an already-connected saved Watch peripheral (e.g. LE ACL opened by Watch Central keep-alive)
        if let savedUUID = manager.savedWatchPeripheralUUID() {
            let known = central.retrievePeripherals(withIdentifiers: [savedUUID])
            if let savedPeripheral = known.first(where: { $0.state == .connected && !isConnectTimedOutRecently($0.identifier) }) {
                let name = savedPeripheral.name ?? ""
                return (savedPeripheral, "⌚️ Reusing existing BLE ACL for saved Watch (\(name.isEmpty ? savedUUID.uuidString : name))")
            }
        }

        // 2. Direct match on target ProxyGattServer service UUID (no name filter gating!).
        let directConnected = central.retrieveConnectedPeripherals(withServices: [WearSysProxyManager.serviceUUID])
        if let p = directConnected.first(where: { !isConnectTimedOutRecently($0.identifier) }) {
            let name = p.name ?? ""
            return (p, "⌚️ Found a connected Watch with the target service: \(name.isEmpty ? "Wear OS Watch (Proxy Service)" : name)")
        }

        // 3. Fallback check for system-connected peripherals via standard & Wear OS watch services
        let otherConnected = central.retrieveConnectedPeripherals(withServices: WearSysProxyManager.standardWatchServiceUUIDs)
        for p in otherConnected where !isConnectTimedOutRecently(p.identifier) {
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
              let central = manager.centralManager,
              central.state == .poweredOn else { return }
        guard watchPeripheral == nil else { return }

        stopReconnectTimer()
        manager.setConnectionState(.searching)
        manager.keepAlive.ensureKeepAliveServiceAndAdvertising()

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
        if let peripherals = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral],
           let restored = peripherals.first {
            let savedUUID = manager.savedWatchPeripheralUUID()
            let target = peripherals.first(where: { $0.identifier == savedUUID }) ?? restored
            watchPeripheral = target
            target.delegate = manager
            manager.logMessage("♻️ Restored Watch BLE central state (\(target.name ?? target.identifier.uuidString), state=\(target.state.rawValue))")
        }
    }
    #endif

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn:
            if let diag = manager.currentDiagnostic,
               diag.code == .bluetoothPoweredOff || diag.code == .bluetoothUnauthorized ||
               diag.code == .bluetoothUnsupported || diag.code == .bluetoothResetting {
                manager.setDiagnostic(nil)
            }
            manager.logMessage("✅ Central manager powered on")
            guard manager.shouldRun, !manager.isStoppedByUser, !manager.acl.isAclResetTeardownInProgress else { return }
            if let restored = watchPeripheral {
                if restored.state == .connected {
                    restored.delegate = manager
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
        var advertisedServices = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []
        if let periphServices = peripheral.services {
            advertisedServices.append(contentsOf: periphServices.map { $0.uuid })
        }
        let isMatch = WearSysProxyManager.shouldAcceptDiscoveredPeripheral(
            name: name,
            serviceUUIDs: advertisedServices,
            rssi: RSSI.intValue
        )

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
        prepareForWatchConnection()
        manager.gatt.stopL2capRetryTimer()
        manager.gatt.stopDiscoveryTimeoutTimer()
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
            manager.gatt.configCharacteristic = nil
            manager.gatt.pingCharacteristic = nil
            manager.gatt.hasLoggedPingNotify = false
        }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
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
        guard manager.connectionState != .serviceUnavailable else {
            return
        }
        manager.saveWatchPeripheralUUID(peripheral.identifier)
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
        if manager.shouldRun && manager.connectionState != .serviceUnavailable && !manager.l2cap.isL2capSessionActiveOrStarting {
            scheduleReconnect(reason: "BLE connection failed")
        }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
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
        #if os(iOS)
        manager.featureChannel.recordLinkLoss(.watchDisconnected, peerID: peripheral.identifier)
        #endif
        applyCentralDisconnectCleanup(subscribedCentralIDs: subscribedIDs)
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
              manager.connectionState == .connecting,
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
        manager.gatt.configCharacteristic = nil
        manager.gatt.pingCharacteristic = nil
        manager.gatt.hasLoggedPingNotify = false
        if !manager.adaptive.isAdaptiveEpochActive {
            manager.keepAlive.resetBleIntervalIfNeeded()
        }
    }
}
