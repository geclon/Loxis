import CoreBluetooth
import Foundation

extension WearSysProxyManager {

    // MARK: - Testing Hooks (No CoreBluetooth Manager Instantiation)

    internal func installLivePeerTransportForTesting(_ transport: WearSysProxyCentralConnector.LivePeerTestingTransport) {
        onBleQueue { connector.livePeerTestingTransport = transport }
    }

    internal func seedActiveBleStateForTesting(
        psm: CBL2CAPPSM,
        isPublishingL2CAP: Bool = false,
        isKeepAliveServiceAdded: Bool = true,
        isKeepAliveServiceAdding: Bool = false,
        keepAliveCharacteristic: CBMutableCharacteristic? = WearSysProxyManager.makeKeepAliveCharacteristic(),
        keepAliveIntervalCharacteristic: CBMutableCharacteristic? = WearSysProxyManager.makeKeepAliveIntervalCharacteristic(),
        keepAliveService: CBMutableService? = nil
    ) {
        onBleQueue {
            self.l2cap.publishedPSM = psm
            self.l2cap.isPublishingL2CAP = isPublishingL2CAP
            self.keepAlive.isKeepAliveServiceAdded = isKeepAliveServiceAdded
            self.keepAlive.isKeepAliveServiceAdding = isKeepAliveServiceAdding
            self.keepAlive.keepAliveCharacteristic = keepAliveCharacteristic
            self.keepAlive.keepAliveIntervalCharacteristic = keepAliveIntervalCharacteristic
            self.keepAlive.keepAliveService = keepAliveService
        }
    }

    internal func reportKeepAliveIntervalForTesting(_ data: Data, peerID: UUID? = nil) -> Int? {
        onBleQueue { keepAlive.handleKeepAliveIntervalWriteData(data, peerID: peerID) }
    }

    internal func simulateKeepAliveReadForTesting(peerID: UUID) {
        onBleQueue { adaptive.applyLegacyKeepAliveReadLatency(for: nil, peerID: peerID) }
    }

    internal func setAdaptiveTestingTransport(
        applyGear: ((LinkPowerGear, UUID) -> Void)? = nil,
        notify: @escaping (LinkPowerFrame, UUID) -> Bool
    ) {
        onBleQueue {
            adaptive.adaptiveNotifyForTesting = notify
            adaptive.desiredGearForTesting = applyGear
        }
    }

    internal func setKeepAliveProbeTestingTransport(_ notify: ((Data) -> Bool)?) {
        onBleQueue {
            keepAlive.keepAliveProbeForTesting = notify
        }
    }

    internal func setKeepAliveResetTestingTransport(_ notify: @escaping (Data) -> Bool?) {
        onBleQueue { keepAlive.keepAliveResetForTesting = notify }
    }

    internal func setPhoneCallTestingTransport(_ notify: @escaping (Data) -> Bool) {
        onBleQueue { keepAlive.phoneCallNotifyForTesting = notify }
    }

    internal func simulatePhoneCallCountForTesting(_ count: Int) {
        onBleQueue { callStateMonitor.applyActiveCallCount(count) }
    }

    internal func setDesiredLatencyTestingObserver(_ observer: ((DesiredLatencyTier, UUID) -> Void)?) {
        onBleQueue {
            adaptive.desiredLatencyForTesting = observer
        }
    }

    internal func setLatencyRequestTestingTransport(_ request: @escaping (DesiredLatencyTier, UUID) -> Void) {
        onBleQueue { adaptive.requestLatencyForTesting = request }
    }

    internal func runBurstLatencyRetryForTesting() {
        onBleQueue {
            guard adaptive.burstLatencyRetry != nil else { return }
            adaptive.reassertBurstLatency()
        }
    }

    internal func pendingBurstLatencyRetryDelayForTesting() -> DispatchTimeInterval? {
        onBleQueue { adaptive.burstLatencyRetry == nil ? nil : adaptive.nextBurstLatencyRetryDelay }
    }

    internal func setAdaptiveV1TrafficIdleForTesting(_ isIdle: Bool?) {
        onBleQueue {
            adaptive.simulatedV1DataTrafficIdleForTesting = isIdle
        }
    }

    internal func adaptiveSnapshotForTesting() -> (telemetry: AdaptivePowerTelemetry, pendingWake: Bool) {
        onBleQueue {
            (adaptive.adaptiveTelemetry, adaptive.pendingAdaptiveNotifications.contains { $0.frame.type == .wake })
        }
    }

    internal func simulateSubscribersReadyForTesting() {
        onBleQueue {
            adaptive.flushAdaptiveNotifications()
            keepAlive.flushPendingKeepAliveNotifications(peripheral: peripheralManager)
        }
    }

    internal func simulateCentralDidDisconnectForTesting(subscribedCentralIDs: [UUID]) {
        onBleQueue {
            connector.applyCentralDisconnectCleanup(subscribedCentralIDs: subscribedCentralIDs)
        }
    }

    internal func simulateL2capCloseForTesting(aclConnected: Bool) {
        onBleQueue { l2cap.recoverAfterL2capClose(aclConnected: aclConnected) }
    }

    internal func simulateL2capPublicationForTesting(psm: CBL2CAPPSM, error: Error? = nil) {
        onBleQueue { l2cap.handleL2capPublication(psm, error: error, on: nil) }
    }

    internal func setConnectTimeoutForTesting(_ timeout: TimeInterval?) {
        onBleQueue {
            self.connector.connectTimeoutForTesting = timeout
        }
    }

    internal func simulateScanningForTesting(window: TimeInterval, stopScan: @escaping () -> Void) {
        onBleQueue {
            shouldRun = true
            isStoppedByUser = false
            connector.scanWindowForTesting = window
            setConnectionState(.searching)
            connector.scanStopForTesting = stopScan
            connector.armScanTimeout()
        }
    }

    internal func simulateConnectAttemptForTesting(peripheralID: UUID) {
        bleQueue.async {
            self.shouldRun = true
            self.isStoppedByUser = false
            self.connector.prepareForWatchConnection()
            self.setConnectionState(.connecting)
            self.onStateChange(true, false, "Connecting to ProxyGattServer...")
            self.connector.startConnectTimeoutTimer(for: peripheralID, peripheral: nil)
        }
    }

    internal func setAclResetDelaysForTesting(teardown: TimeInterval?, restart: TimeInterval?) {
        onBleQueue {
            self.acl.aclResetTeardownDelayForTesting = teardown
            self.acl.aclResetRestartDelayForTesting = restart
        }
    }

    internal func setOnAclResetStepForTesting(_ handler: ((Int, BleStateSnapshotForTesting) -> Void)?) {
        onBleQueue {
            self.acl.onAclResetStepForTesting = handler
        }
    }

    internal func setSimulatedCentralStateForTesting(_ state: CBManagerState?) {
        onBleQueue {
            self.connector.simulatedCentralStateForTesting = state
        }
    }

    internal func simulateBackpressuredResetForTesting(target: UUID) {
        keepAlive.resetTargetCentralIDs.insert(target)
        keepAlive.pendingKeepAliveResetNotify = true
    }

    internal struct BleStateSnapshotForTesting {
        let shouldRun: Bool
        let connectionState: ConnectionState
        let publishedPSM: CBL2CAPPSM
        let isPublishingL2CAP: Bool
        let isKeepAliveServiceAdded: Bool
        let isKeepAliveServiceAdding: Bool
        let hasKeepAliveCharacteristic: Bool
        let isAclResetTeardownInProgress: Bool
        let resetTargetCentralIDs: Set<UUID>
        let pendingKeepAliveResetNotify: Bool
        let watchCentralOnlyUntil: Date?
        let hasWatchCentralGraceTimer: Bool
        let sessionGeneration: Int
    }

    func currentBleStateSnapshot() -> BleStateSnapshotForTesting {
        BleStateSnapshotForTesting(
            shouldRun: self.shouldRun,
            connectionState: self.connectionState,
            publishedPSM: self.l2cap.publishedPSM,
            isPublishingL2CAP: self.l2cap.isPublishingL2CAP,
            isKeepAliveServiceAdded: self.keepAlive.isKeepAliveServiceAdded,
            isKeepAliveServiceAdding: self.keepAlive.isKeepAliveServiceAdding,
            hasKeepAliveCharacteristic: self.keepAlive.keepAliveCharacteristic != nil,
            isAclResetTeardownInProgress: self.acl.isAclResetTeardownInProgress,
            resetTargetCentralIDs: self.keepAlive.resetTargetCentralIDs,
            pendingKeepAliveResetNotify: self.keepAlive.pendingKeepAliveResetNotify,
            watchCentralOnlyUntil: self.acl.watchCentralOnlyUntil,
            hasWatchCentralGraceTimer: self.connector.watchCentralGraceTimer != nil,
            sessionGeneration: self.sessionGeneration
        )
    }

    internal func snapshotBleStateForTesting() -> BleStateSnapshotForTesting {
        onBleQueue {
            currentBleStateSnapshot()
        }
    }

    internal func simulateCentralBluetoothStateForTesting(_ state: CBManagerState) {
        bleQueue.async {
            self.connector.simulatedCentralStateForTesting = state
            switch state {
            case .poweredOff:
                self.setDiagnostic(BridgeDiagnosticMapper.mapBluetoothState(.poweredOff))
                self.connector.handleCentralBluetoothUnavailable(statusText: "Bluetooth is turned off", isPoweredOff: true)
            case .unauthorized:
                let diag = BridgeDiagnosticMapper.mapBluetoothState(.unauthorized)
                self.setDiagnostic(diag)
                self.connector.handleCentralBluetoothUnavailable(statusText: "Bluetooth permission missing", isPoweredOff: true)
            case .unsupported:
                let diag = BridgeDiagnosticMapper.mapBluetoothState(.unsupported)
                self.setDiagnostic(diag)
                self.connector.handleCentralBluetoothUnavailable(statusText: "Bluetooth LE unsupported", isPoweredOff: true)
            case .resetting:
                self.setDiagnostic(BridgeDiagnosticMapper.mapBluetoothState(.resetting))
                self.connector.handleCentralBluetoothUnavailable(statusText: "Bluetooth resetting...", isPoweredOff: false)
            default:
                break
            }
        }
    }

    internal func simulatePeripheralBluetoothUnavailableForTesting() {
        bleQueue.async {
            self.keepAlive.handlePeripheralManagerUnavailable()
        }
    }

    internal func setSimulatedPeripheralStateForTesting(_ state: CBManagerState?) {
        onBleQueue {
            self.keepAlive.simulatedPeripheralStateForTesting = state
        }
    }

    internal func setSimulatedKeepAliveHasSubscribersForTesting(_ hasSubscribers: Bool) {
        onBleQueue {
            self.keepAlive.simulatedKeepAliveHasSubscribersForTesting = hasSubscribers
        }
    }

    internal func setServiceUnavailableRetryIntervalForTesting(_ interval: TimeInterval?) {
        onBleQueue {
            self.gatt.serviceUnavailableRetryIntervalForTesting = interval
        }
    }

    @discardableResult
    internal func simulateServiceUnavailableWithRetryForTesting(discoveredServices: [String]) -> Bool {
        onBleQueue {
            guard self.gatt.applyServiceUnavailableWaitingState(discoveredServices: discoveredServices) else {
                return false
            }
            self.gatt.startServiceUnavailableRetryTimer(for: nil)
            return true
        }
    }

    @discardableResult
    internal func simulateServiceUnavailableDiscoveryResultForTesting(serviceUUIDStrings: [String]) -> Bool {
        onBleQueue {
            guard self.shouldRun,
                  !self.acl.isAclResetTeardownInProgress,
                  self.connectionState == .serviceUnavailable else {
                return false
            }
            let targetString = WearSysProxyManager.serviceUUID.uuidString
            guard serviceUUIDStrings.contains(where: { $0.caseInsensitiveCompare(targetString) == .orderedSame }) else {
                if !serviceUUIDStrings.isEmpty {
                    self.gatt.lastDiscoveredServiceUUIDs = serviceUUIDStrings
                }
                return false
            }
            self.gatt.stopServiceUnavailableRetryTimer()
            self.gatt.discoverAttempts = 0
            self.gatt.lastDiscoveredServiceUUIDs = serviceUUIDStrings
            self.setConnectionState(.discovering)
            self.onStateChange(false, true, "Found ProxyGattServer (3675C0FF)...")
            return true
        }
    }

    internal func bleTestingCountersForTesting() -> (probeAttempts: Int, serviceUnavailableTicks: Int, hasServiceUnavailableRetryTimer: Bool) {
        onBleQueue {
            (
                probeAttempts: self.keepAlive.bleIntervalProbeAttemptCountForTesting,
                serviceUnavailableTicks: self.gatt.serviceUnavailableRetryTickCountForTesting,
                hasServiceUnavailableRetryTimer: self.gatt.serviceUnavailableRetryTimer != nil
            )
        }
    }

    internal var simulatedCentralStateForTesting: CBManagerState? {
        get { onBleQueue { connector.simulatedCentralStateForTesting } }
        set { onBleQueue { connector.simulatedCentralStateForTesting = newValue } }
    }

    internal var simulatedPeripheralStateForTesting: CBManagerState? {
        get { onBleQueue { keepAlive.simulatedPeripheralStateForTesting } }
        set { onBleQueue { keepAlive.simulatedPeripheralStateForTesting = newValue } }
    }

    internal var simulatedKeepAliveHasSubscribersForTesting: Bool {
        get { onBleQueue { keepAlive.simulatedKeepAliveHasSubscribersForTesting } }
        set { onBleQueue { keepAlive.simulatedKeepAliveHasSubscribersForTesting = newValue } }
    }

    internal var bleIntervalProbeAttemptCountForTesting: Int { onBleQueue { keepAlive.bleIntervalProbeAttemptCountForTesting } }

    internal var serviceUnavailableRetryTickCountForTesting: Int { onBleQueue { gatt.serviceUnavailableRetryTickCountForTesting } }
}
