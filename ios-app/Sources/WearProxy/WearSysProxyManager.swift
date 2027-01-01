import Foundation
#if canImport(CoreBluetooth)
import CoreBluetooth
#endif
import os

/// Identity of a currently authenticated file-control link; not an internet-ready flag.
public struct FileControlRoute: Equatable, Sendable {
    let peer: UUID
    let epoch: UUID
    let generation: Int

    static func select(subscriber: UUID?, feature: Self?, proxy: Self?) -> Self? {
        guard let subscriber else { return nil }
        if let feature, feature.peer != subscriber { return nil }
        if let proxy, proxy.peer != subscriber { return nil }
        return feature ?? proxy
    }
}

/// Manages the BLE GATT Client connection to the watch’s `ProxyGattServer` (`3675C0FF-...`)
/// and the L2CAP Server (`CBPeripheralManager`) publishing the dynamic PSM and pushing `ProxyConfig`.
public final class WearSysProxyManager: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, CBPeripheralManagerDelegate {
    let adaptive: WearSysProxyAdaptivePowerController
    let keepAlive: WearSysProxyKeepAlivePeripheralController
    let acl: WearSysProxyAclRenegotiationController
    let connector: WearSysProxyCentralConnector
    let gatt: WearSysProxyGattProxyConfigController
    let l2cap: WearSysProxyL2capSessionController
    #if os(iOS)
    let feature: WearSysProxyFeatureBridge
    private lazy var directBleDrop = DirectBleDropListener(
        queue: bleQueue,
        currentRoute: { [weak self] in
            guard let self else { return nil }
            return self.onBleQueue {
                guard let route = self.keepAlive.fileControlRoute,
                      self.featureChannel.supportsDirectFileDrop(route: route, generation: self.sessionGeneration) else { return nil }
                return route
            }
        },
        handler: { [weak self] in self?.internalLoopbackHandler as? BleDropTunnelServer }
    )
    #endif

    public static let stoppedStatusSentinel = "Off"

    public static let watchCentralGraceWindowSeconds: TimeInterval = 8.0
    public static let forceWatchCentralGraceSeconds: TimeInterval = 10.0
    public static let aclResetTeardownDelaySeconds: TimeInterval = 0.25
    public static let aclResetRestartDelaySeconds: TimeInterval = 2.0
    public static let aclResetTotalWatchCentralWindowSeconds: TimeInterval = 12.0

    public static let maxDiscoverAttemptsPerConnection = 3
    public static let initialReconnectBackoffSeconds: TimeInterval = 2.0
    public static let maxReconnectBackoffSeconds: TimeInterval = 60.0
    public static let connectTimeoutSeconds: TimeInterval = 4.5
    public static let connectTimeoutCooldownSeconds: TimeInterval = 6.0
    public static let serviceUnavailableRetryIntervalSeconds: TimeInterval = 3.5
    public static let centralRestoreIdentifier = "com.loxis.app.central.v1"
    public static let peripheralRestoreIdentifier = "com.loxis.app.peripheral.v1"

    public enum LinkLoss: Equatable {
        case bluetoothOff, disconnected(Int?), channelClosed, stopped
    }
    public var onLinkLoss: ((LinkLoss) -> Void)?

    public enum ConnectionState: Equatable {
        case idle
        case searching
        case connecting
        case discovering
        case active
        case backoff(attempt: Int, delaySeconds: TimeInterval)
        case serviceUnavailable
        case error(String)
    }

    let osLog = Logger(subsystem: "com.loxis.app", category: "wear-sysproxy")
    #if os(iOS)
    lazy var healthMailbox:HealthMailboxClient = {let c=HealthMailboxClient();c.manager=self;return c}()
    #endif
    let bleQueue: DispatchQueue
    #if os(iOS)
    public let featureChannel: FeatureChannel
    #endif
    let bleQueueKey = DispatchSpecificKey<Bool>()

    func onBleQueue<T>(_ work: () -> T) -> T {
        if DispatchQueue.getSpecific(key: bleQueueKey) != nil { return work() }
        return bleQueue.sync(execute: work)
    }
    var centralManager: CBCentralManager?
    var peripheralManager: CBPeripheralManager?
    public let mediaRouteCompanion: IosMediaRouteCompanion
    let callStateMonitor: IosCallStateMonitor

    public struct AdaptivePowerTelemetry: Equatable, Sendable {
        public let epoch: UInt32
        public var isActive: Bool { epoch != 0 }
        public let gear: LinkPowerGear
        public let observation: LinkPowerFrame.Observation?
    }

    public var v1OpcodeConfig: SysProxyV1Opcodes = .gw7Native
    public var v1FramingMode: SysProxyV1FramingMode = .gw7NativeV1
    let settingsLock = NSLock()
    var _dnsFastPathEnabled = false
    var _verboseStreamLogging = false

    public var dnsFastPathEnabled: Bool {
        get { settingsLock.withLock { _dnsFastPathEnabled } }
        set {
            settingsLock.withLock {
                _dnsFastPathEnabled = newValue
                let value = newValue
                bleQueue.async { [weak self] in
                    self?.l2cap.setDnsFastPathEnabled(value)
                }
            }
        }
    }
    public var verboseStreamLogging: Bool {
        get { settingsLock.withLock { _verboseStreamLogging } }
        set {
            settingsLock.withLock {
                _verboseStreamLogging = newValue
                let value = newValue
                bleQueue.async { [weak self] in
                    self?.l2cap.setVerboseStreamLogging(value)
                }
            }
        }
    }

    public static let proxyInternetEnabledKey = "LoxisProxyInternetEnabled"
    private(set) var proxyInternetGeneration = 0
    private(set) var proxyInternetEnabled: Bool
    public static let changeIdDefaultsKey = "wear_sysproxy_change_id"
    // Older builds saved any name match before checking the ProxyConfig characteristic.
    public static let lastWatchPeripheralUUIDDefaultsKey = "LoxisVerifiedProxyWatchUUID"
    static let wearSpecificServices: [CBUUID] = [
        CBUUID(string: "E73E0001-EF1B-4E74-8291-2E4F3164F3B5"),
        CBUUID(string: "EED6D5CC-C3B2-4D7B-8C6B-7ACBF7965BB6"),
        CBUUID(string: "FD69")
    ]
    public static let standardWatchServiceUUIDs: [CBUUID] = wearSpecificServices + [
        CBUUID(string: "180A"),
        CBUUID(string: "1800"),
        CBUUID(string: "FE2C"),
        CBUUID(string: "7905F431-B5CE-4E99-A40F-4B1E122D00D0")
    ]

    public private(set) var changeId: Int
    public private(set) var connectionState: ConnectionState = .idle
    public private(set) var currentDiagnostic: BridgeDiagnostic?

    let userDefaults: UserDefaults
    public internal(set) var shouldRun = false
    var isStoppedByUser = false
    public var onBleIntervalChange: ((Int?) -> Void)?
    public var onWiFiDropWakeRequest: ((FileControlRoute) -> Void)?
    public var onBleDropWakeRequest: ((FileControlRoute) -> Void)?
    public weak var internalLoopbackHandler: (any WearSysProxyLoopbackHandler)?
    public var isL2capSessionActive: Bool { onBleQueue { l2cap.v1Session?.isChannelOpen == true } }

    let onStateChange: (Bool, Bool, String) -> Void
    let onMetrics: (Int, Int64, Int64, Int) -> Void
    let onLog: (String) -> Void
    let onConnectionStateChange: ((ConnectionState, [String]) -> Void)?
    let onDiagnosticChange: ((BridgeDiagnostic?) -> Void)?
    var sessionGeneration: Int = 0

    public init(
        userDefaults: UserDefaults = .standard,
        onStateChange: @escaping (Bool, Bool, String) -> Void,
        onMetrics: @escaping (Int, Int64, Int64, Int) -> Void,
        onLog: @escaping (String) -> Void,
        featureSupportedFeatures: FeatureMask = .all,
        onConnectionStateChange: ((ConnectionState, [String]) -> Void)? = nil,
        onDiagnosticChange: ((BridgeDiagnostic?) -> Void)? = nil
    ) {
        let queue = DispatchQueue(label: "com.loxis.app.wearsysproxy", qos: .userInitiated)
        self.bleQueue = queue
        self.adaptive = WearSysProxyAdaptivePowerController(queue: queue)
        self.keepAlive = WearSysProxyKeepAlivePeripheralController(queue: queue)
        self.acl = WearSysProxyAclRenegotiationController(queue: queue)
        self.connector = WearSysProxyCentralConnector(queue: queue)
        self.gatt = WearSysProxyGattProxyConfigController(queue: queue)
        self.l2cap = WearSysProxyL2capSessionController(queue: queue)
        #if os(iOS)
        self.feature = WearSysProxyFeatureBridge(queue: queue)
        #endif
        #if os(iOS)
        self.featureChannel = FeatureChannel(queue: queue, supportedFeatures: featureSupportedFeatures)
        #endif
        self.mediaRouteCompanion = IosMediaRouteCompanion(queue: queue)
        self.callStateMonitor = IosCallStateMonitor(queue: queue)
        self.userDefaults = userDefaults
        self.proxyInternetEnabled = userDefaults.object(forKey: Self.proxyInternetEnabledKey) as? Bool ?? true
        self.onStateChange = onStateChange
        self.onMetrics = onMetrics
        self.onLog = onLog
        self.onConnectionStateChange = onConnectionStateChange
        self.onDiagnosticChange = onDiagnosticChange
        let stored = userDefaults.integer(forKey: Self.changeIdDefaultsKey)
        let seeded = Self.seedChangeId(storedValue: stored)
        self.changeId = seeded
        userDefaults.set(seeded, forKey: Self.changeIdDefaultsKey)
        super.init()
        adaptive.manager = self
        keepAlive.manager = self
        acl.manager = self
        connector.manager = self
        gatt.manager = self
        l2cap.manager = self
        #if os(iOS)
        feature.manager = self
        #endif
        queue.setSpecific(key: bleQueueKey, value: true)
        #if os(iOS)
        feature.configure()
        #endif
        mediaRouteCompanion.onMediaRouteActivity = { [weak self] in
            self?.notifyMediaRouteActivity()
        }
        mediaRouteCompanion.onSnapshotChanged = { [weak self] snapshot in
            self?.keepAlive.notifyMediaRouteSnapshot(snapshot)
        }
        callStateMonitor.onCallStateChanged = { [weak self] active in
            guard let self, self.shouldRun else { return }
            self.logMessage(active
                ? "📞 iPhone call active (CallKit) -> CALL:1 to Watch"
                : "📞 iPhone call ended (CallKit) -> CALL:0 to Watch")
            self.keepAlive.sendPhoneCallStateNotification(active: active)
            if active {
                self.adaptive.handleV1Activity(reason: .call, onlyFromSleep: false, refreshActiveBurst: false)
            }
        }
    }

    deinit {
        connector.scanTimeoutTimer?.cancel()
        l2cap.stopPathMonitor()
        acl.aclResetTeardownTimer?.cancel()
        acl.aclResetRestartTimer?.cancel()
        connector.stopReconnectTimer()
        connector.stopConnectTimeoutTimer()
        gatt.stopServiceUnavailableRetryTimer()
        keepAlive.stopBleIntervalProbeTimer()
        gatt.stopL2capRetryTimer()
        gatt.stopDiscoveryTimeoutTimer()
        l2cap.stopL2capPublishTimers()
        connector.stopWatchCentralGraceTimer()
        adaptive.burstLatencyRetry?.cancel()
        #if os(iOS)
        feature.cancelFeatureServiceAddTimeout()
        #endif
        l2cap.v1Session?.stop()
    }

    func logMessage(_ msg: String) {
        osLog.notice("[GW7WearSysProxy] \(msg, privacy: .public)")
        onLog(msg)
    }

    func setConnectionState(_ newState: ConnectionState) {
        connectionState = newState
        onConnectionStateChange?(newState, gatt.lastDiscoveredServiceUUIDs)
    }

    func setDiagnostic(_ diagnostic: BridgeDiagnostic?) {
        guard proxyInternetEnabled || diagnostic?.code.isInternetProxyOnly != true, currentDiagnostic != diagnostic else { return }
        currentDiagnostic = diagnostic
        onDiagnosticChange?(diagnostic)
    }

    @discardableResult
    public func incrementChangeId() -> Int {
        changeId += 1
        userDefaults.set(changeId, forKey: Self.changeIdDefaultsKey)
        return changeId
    }

    /// The master Stop still owns the entire bridge; this switch owns only Internet forwarding.
    public func setProxyInternetEnabled(_ enabled: Bool) {
        bleQueue.async { self.applyProxyInternetEnabled(enabled) }
    }

    func applyProxyInternetEnabled(_ enabled: Bool) {
        guard proxyInternetEnabled != enabled else { return }
        proxyInternetEnabled = enabled
        proxyInternetGeneration &+= 1
        userDefaults.set(enabled, forKey: Self.proxyInternetEnabledKey)
        guard shouldRun, !isStoppedByUser else { return }
        if enabled {
            l2cap.startPathMonitorIfNeeded()
            l2cap.publishL2CAP()
            guard !acl.isAclResetTeardownInProgress else { return }
            if let watch = connector.watchPeripheral, watch.state == .connected, gatt.configCharacteristic == nil {
                setConnectionState(.discovering)
                gatt.discoverAttempts = 1
                gatt.startDiscoveryTimeoutTimer(for: watch)
                watch.discoverServices(nil)
            } else if connector.watchPeripheral == nil && (connectionState == .serviceUnavailable || connectionState == .active) {
                setConnectionState(.searching)
                connector.beginSearch()
            }
        } else {
            gatt.stopDiscoveryTimeoutTimer()
            gatt.stopServiceUnavailableRetryTimer()
            gatt.stopL2capRetryTimer()
            gatt.resetL2capRetryBudget()
            keepAlive.resetProxyFallback()
            let previous = l2cap.v1Session
            l2cap.v1Session = nil // Old close/metrics callbacks must not start another Internet session.
            previous?.stop()
            l2cap.unpublishL2capChannelIfNeeded()
            l2cap.stopPathMonitor()
            l2cap.sharedDnsCache.removeAll()
            #if os(iOS)
            feature.setPeer(nil) // Revalidate using the remaining BLE evidence, never a departed L2CAP peer.
            #endif
            if currentDiagnostic?.code.isInternetProxyOnly == true { setDiagnostic(nil) }
            if connectionState == .serviceUnavailable {
                if connector.watchPeripheral?.state == .connected {
                    setConnectionState(.active)
                } else if connector.watchPeripheral == nil {
                    setConnectionState(.searching)
                    connector.beginSearch()
                }
            }
        }
    }

    public func start() {
        bleQueue.async {
            self.startOnBleQueue(isManualRetry: false)
        }
    }

    /// Manual user retry (e.g., from `.serviceUnavailable` state).
    public func retry() {
        bleQueue.async {
            self.startOnBleQueue(isManualRetry: true)
        }
    }

    public func savedWatchPeripheralUUID() -> UUID? {
        guard let raw = userDefaults.string(forKey: Self.lastWatchPeripheralUUIDDefaultsKey) else {
            return nil
        }
        return UUID(uuidString: raw)
    }

    func saveWatchPeripheralUUID(_ uuid: UUID) {
        userDefaults.set(uuid.uuidString, forKey: Self.lastWatchPeripheralUUIDDefaultsKey)
    }

    func refreshPeripheralManagerAfterPowerCycle(_ previous: CBPeripheralManager) {
        guard previous === peripheralManager else { return }
        logMessage("Recreating the peripheral manager after Bluetooth power cycle")
        keepAlive.resetKeepAliveGattState()
        #if os(iOS)
        // Removing a live encrypted service here causes another Service Changed
        // indication while the Watch is still rebuilding ATT. Let willRestoreState
        // adopt the existing registration, and discard only the old local objects.
        feature.resetLink()
        featureChannel.resetService()
        #endif
        previous.delegate = nil
        peripheralManager = nil
        // Release the old manager before creating another with the same restoration ID.
        bleQueue.async { [weak self] in
            guard let self, self.shouldRun, !self.isStoppedByUser else { return }
            self.createPeripheralManagerIfNeeded()
        }
    }

    private func createPeripheralManagerIfNeeded() {
        if peripheralManager == nil && keepAlive.simulatedPeripheralStateForTesting == nil && l2cap.publishL2capForTesting == nil {
            var options: [String: Any] = [
                CBPeripheralManagerOptionShowPowerAlertKey: true
            ]
            #if os(iOS)
            options[CBPeripheralManagerOptionRestoreIdentifierKey] = Self.peripheralRestoreIdentifier
            #endif
            peripheralManager = CBPeripheralManager(delegate: self, queue: bleQueue, options: options)
        }
    }

    func startOnBleQueue(isManualRetry: Bool) {
        guard isManualRetry || !shouldRun else { return }
        let restarting = isStoppedByUser
        isStoppedByUser = false
        if connector.scanTimeoutTimer != nil { connector.stopScanning() }
        shouldRun = true
        mediaRouteCompanion.start()
        callStateMonitor.start()
        sessionGeneration &+= 1
        acl.stopAclResetTimers()
        acl.isAclResetTeardownInProgress = false
        connector.stopReconnectTimer()
        connector.stopConnectTimeoutTimer()
        gatt.stopServiceUnavailableRetryTimer()
        gatt.stopL2capRetryTimer()
        gatt.stopDiscoveryTimeoutTimer()
        connector.stopWatchCentralGraceTimer()
        acl.clearWatchCentralOnlyWindow()
        if isManualRetry {
            connector.recentlyTimedOutPeripheralIDs.removeAll()
            setDiagnostic(nil)
        }
        connector.reconnectAttempt = 0
        gatt.discoverAttempts = 0
        gatt.resetInvalidHandleRecovery()
        gatt.resetL2capRetryBudget()
        l2cap.l2capPublishRetryAttempt = 0
        gatt.lastDiscoveredServiceUUIDs = []

        l2cap.startPathMonitorIfNeeded()

        l2cap.v1Session?.stop()
        l2cap.v1Session = nil
        #if os(iOS)
        feature.setPeer(nil)
        #endif

        let preservedConnectedWatch: CBPeripheral?
        if let existing = connector.watchPeripheral {
            if existing.state == .connected && connector.canReuse(existing) {
                preservedConnectedWatch = existing
            } else {
                connector.disconnectPeripheral(existing, expectDisconnect: true)
                preservedConnectedWatch = nil
            }
        } else {
            preservedConnectedWatch = nil
        }
        gatt.configCharacteristic = nil
        gatt.pingCharacteristic = nil
        gatt.hasLoggedPingNotify = false
        keepAlive.resetProxyFallback()
        keepAlive.pendingKeepAliveProbeNotify = false
        keepAlive.pendingAdaptiveReprobeNotify = false
        keepAlive.stopBleIntervalProbeTimer()

        if isManualRetry {
            logMessage("🔄 Retrying Wear OS SysProxy (automatic V1 / V1.5)...")
        } else {
            logMessage("🔍 Starting Wear OS SysProxy (automatic V1 / V1.5)...")
        }

        createPeripheralManagerIfNeeded()
        if keepAlive.effectivePeripheralState == .poweredOn || l2cap.publishL2capForTesting != nil {
            keepAlive.ensureKeepAliveServiceAndAdvertising()
            l2cap.publishL2CAP()
            keepAlive.scheduleBleIntervalProbeWithRetryIfNeeded(afterStop: restarting)
        }

        if keepAlive.canRetryProxyFallback { return }
        if let selected = connector.watchPeripheral, selected !== preservedConnectedWatch { return }

        if let existing = preservedConnectedWatch, connector.watchPeripheral === existing {
            existing.delegate = self
            if !proxyInternetEnabled {
                setConnectionState(.active)
                #if os(iOS)
                feature.refreshConnectedPeer()
                #endif
                return
            }
            gatt.discoverAttempts = 1
            setConnectionState(.discovering)
            onStateChange(false, true, "Checking for ProxyGattServer on existing BLE ACL...")
            logMessage("🔗 Keeping active Watch BLE ACL (\(existing.identifier)) while looking for ProxyGattServer...")
            gatt.startDiscoveryTimeoutTimer(for: existing)
            existing.discoverServices(nil)
            return
        }

        setConnectionState(.searching)
        onStateChange(true, false, "Searching for Watch...")

        if centralManager == nil && connector.simulatedCentralStateForTesting == nil {
            var options: [String: Any] = [
                CBCentralManagerOptionShowPowerAlertKey: true
            ]
            #if os(iOS)
            options[CBCentralManagerOptionRestoreIdentifierKey] = Self.centralRestoreIdentifier
            #endif
            centralManager = CBCentralManager(delegate: self, queue: bleQueue, options: options)
        } else if connector.effectiveCentralState == .poweredOn {
            connector.beginSearch()
        }
    }

    public func stop() {
        bleQueue.async {
            self.isStoppedByUser = true
            self.shouldRun = false
            self.connector.cancelLivePeerAttachment()
            #if os(iOS)
            self.directBleDrop.stop()
            self.feature.resetLink()
            #endif
            self.keepAlive.pendingWiFiDropNotify = nil
            self.mediaRouteCompanion.stop()
            self.callStateMonitor.stop()
            self.keepAlive.pendingPhoneCallStateNotify = nil
            self.adaptive.clearAdaptiveConnection()
            self.keepAlive.pendingMediaRouteNotify = false
            self.sessionGeneration &+= 1
            self.acl.stopAclResetTimers()
            self.acl.isAclResetTeardownInProgress = false
            self.connector.stopReconnectTimer()
            self.connector.stopConnectTimeoutTimer()
            self.gatt.stopServiceUnavailableRetryTimer()
            self.keepAlive.stopBleIntervalProbeTimer()
            self.keepAlive.pendingKeepAliveProbeNotify = false
            self.keepAlive.pendingAdaptiveReprobeNotify = false
            self.connector.recentlyTimedOutPeripheralIDs.removeAll()
            self.gatt.stopL2capRetryTimer()
            self.gatt.stopDiscoveryTimeoutTimer()
            self.l2cap.stopL2capPublishTimers()
            self.gatt.resetL2capRetryBudget()
            self.l2cap.l2capPublishRetryAttempt = 0
            self.gatt.lastSentProxyConfig = nil
            self.gatt.lastProxyConfigWriteAt = 0
            self.l2cap.stopPathMonitor()
            self.connector.stopWatchCentralGraceTimer()
            self.acl.clearWatchCentralOnlyWindow()
            self.connector.reconnectAttempt = 0
            self.gatt.discoverAttempts = 0
            self.gatt.resetInvalidHandleRecovery()
            self.l2cap.v1Session?.stop()
            self.l2cap.v1Session = nil

            self.connector.stopScanning()
            if let p = self.connector.watchPeripheral {
                self.connector.disconnectPeripheral(p, expectDisconnect: true)
            }
            self.connector.watchPeripheral = nil
            self.gatt.configCharacteristic = nil
            self.gatt.pingCharacteristic = nil
            self.gatt.hasLoggedPingNotify = false
            self.l2cap.sharedDnsCache.removeAll()

            self.keepAlive.teardownPeripheralServerIfNeeded()
            self.keepAlive.resetBleIntervalIfNeeded()

            self.gatt.lastDiscoveredServiceUUIDs = []
            self.setConnectionState(.idle)
            self.setDiagnostic(nil)
            self.logMessage("⏹ Wear OS Native Companion Proxy stopped")
            self.onStateChange(false, false, Self.stoppedStatusSentinel)
        }
    }

    /// User or watchdog manual trigger to re-write ProxyConfig with incremented changeId.
    public func retryProxyConfig() {
        bleQueue.async {
            self.gatt.resetL2capRetryBudget()
            self.gatt.retryProxyConfigOnBleQueue()
        }
    }

    public enum DisconnectRecoveryAction: Equatable {
        case stopIdle
        case waitForAclResetTeardown
        case maintainWatchCentralGraceWindow
        case ignoreWhileL2capActive
        case scheduleCentralReconnect
    }

    /// Sends RESET via 7A1F0011, then unpublishes L2CAP, pauses KeepAlive advertising, and disconnects
    /// the Central ACL at 0.25s. Advertising and L2CAP resume at 2.0s for the Watch to reconnect.
    public func renegotiateWatchCentral15ms() {
        bleQueue.async {
            self.acl.renegotiateWatchCentral15msOnBleQueue()
        }
    }

    public var fileControlRoute: FileControlRoute? { onBleQueue { keepAlive.fileControlRoute } }

    #if os(iOS)
    /// Legacy watch builds can still use their original IP tunnel when it is
    /// already active. Local mode uses a distinct encrypted L2CAP publication.
    public func supportsDirectBluetoothDrop(route: FileControlRoute) -> Bool {
        onBleQueue { featureChannel.supportsDirectFileDrop(route: route, generation: sessionGeneration) }
    }

    public func sendBluetoothDropWake(token: String, route: FileControlRoute) async -> Bool {
        await withCheckedContinuation { continuation in
            bleQueue.async { [self] in
                guard keepAlive.fileControlRoute == route else { continuation.resume(returning: false); return }
                guard featureChannel.supportsDirectFileDrop(route: route, generation: sessionGeneration) else {
                    // Older peers support only the original IP tunnel. Do not
                    // publish an unsupported PSM or advertise false readiness.
                    let legacy = proxyInternetEnabled && l2cap.v1Session?.isChannelOpen == true &&
                        WiFiDropBleSignal.encodeBleWake(token: token).map {
                            keepAlive.sendWiFiDropNotification($0, to: route, peripheral: peripheralManager)
                        } == true
                    continuation.resume(returning: legacy)
                    return
                }
                if directBleDrop.active(for: route) { continuation.resume(returning: true); return }
                directBleDrop.prepare(for: route) { [self] psm in
                    guard psm != nil, let (nonce, payload) = directBleDrop.makeGrant(token: token, route: route) else {
                        directBleDrop.stop()
                        continuation.resume(returning: false); return
                    }
                    let admitted = featureChannel.sendDirectFileDrop(payload, route: route, generation: sessionGeneration) { [weak self] in
                        self?.directBleDrop.isGrantCurrent(nonce, route: route) == true
                    }
                    if !admitted { directBleDrop.stop() }
                    continuation.resume(returning: admitted)
                }
            }
        }
    }

    public func stopDirectBluetoothDrop() {
        bleQueue.async { self.directBleDrop.stop() }
    }
    #endif


    @discardableResult
    public func sendWiFiDropControlPayload(_ payload: Data, to route: FileControlRoute) -> Bool {
        onBleQueue { keepAlive.sendWiFiDropNotification(payload, to: route, peripheral: peripheralManager) }
    }

    public func notifyV1Activity(
        reason: LinkPowerReason = .v1Traffic, onlyFromSleep: Bool = false, refreshActiveBurst: Bool = false
    ) {
        bleQueue.async { [weak self] in
            self?.adaptive.handleV1Activity(reason: reason, onlyFromSleep: onlyFromSleep, refreshActiveBurst: refreshActiveBurst)
        }
    }

    public func notifyMediaRouteActivity() {
        notifyV1Activity(reason: .amsMedia, onlyFromSleep: false)
    }

    public func isTargetWatch(name: String, peripheral: CBPeripheral? = nil) -> Bool {
        let serviceUUIDs = peripheral?.services?.map { $0.uuid } ?? []
        return Self.isTargetWatch(name: name, serviceUUIDs: serviceUUIDs)
    }

    // MARK: - Discovery Evaluation & Backoff

    public enum DiscoveryEvaluation: Equatable {
        case foundTargetService
        case retrySpecificService(attempt: Int)
        case serviceUnavailable(discoveredServices: [String])
    }

    public var adaptivePowerEnabled: Bool {
        get { adaptive.adaptivePowerEnabled }
        set { adaptive.adaptivePowerEnabled = newValue }
    }
    public var sleepHighLatencyEnabled: Bool {
        get { adaptive.sleepHighLatencyEnabled }
        set { adaptive.sleepHighLatencyEnabled = newValue }
    }
    public var onAdaptiveTelemetry: ((AdaptivePowerTelemetry) -> Void)? {
        get { adaptive.onAdaptiveTelemetry }
        set { adaptive.onAdaptiveTelemetry = newValue }
    }
    public var publishedPSM: CBL2CAPPSM { l2cap.publishedPSM }
    public var lastDiscoveredServiceUUIDs: [String] { gatt.lastDiscoveredServiceUUIDs }
    public var discoverAttempts: Int { gatt.discoverAttempts }
    public var reconnectAttempt: Int { connector.reconnectAttempt }
    public var watchCentralOnlyUntil: Date? { acl.watchCentralOnlyUntil }
    public var isAclResetTeardownInProgress: Bool { acl.isAclResetTeardownInProgress }
    internal var isKeepAliveServiceAdded: Bool { keepAlive.isKeepAliveServiceAdded }
    internal var isKeepAliveServiceAdding: Bool { keepAlive.isKeepAliveServiceAdding }
    internal var keepAliveCharacteristic: CBMutableCharacteristic? { keepAlive.keepAliveCharacteristic }
    internal var keepAliveIntervalCharacteristic: CBMutableCharacteristic? { keepAlive.keepAliveIntervalCharacteristic }
    internal var keepAliveService: CBMutableService? { keepAlive.keepAliveService }
    internal var pendingKeepAliveResetNotify: Bool { keepAlive.pendingKeepAliveResetNotify }
    internal var pendingKeepAliveProbeNotify: Bool { keepAlive.pendingKeepAliveProbeNotify }
    internal var pendingAdaptiveReprobeNotify: Bool { keepAlive.pendingAdaptiveReprobeNotify }
    internal var isPublishingL2CAP: Bool { l2cap.isPublishingL2CAP }
    internal var currentBleIntervalMs: Int? { keepAlive.currentBleIntervalMs }
    public func remainingWatchCentralOnlySeconds(now: Date = Date()) -> TimeInterval {
        onBleQueue { acl.remainingWatchCentralOnlySeconds(now: now) }
    }
    public func isWatchCentralOnlyWindowActive(now: Date = Date()) -> Bool {
        onBleQueue { acl.isWatchCentralOnlyWindowActive(now: now) }
    }
    public func shouldBypassCentralSearchForWatchCentral(now: Date = Date()) -> Bool {
        onBleQueue { acl.shouldBypassCentralSearchForWatchCentral(now: now) }
    }
    public func isAclResetTeardownWindowActive(now: Date = Date()) -> Bool {
        onBleQueue { acl.isAclResetTeardownWindowActive(now: now) }
    }
    public func disconnectRecoveryAction(now: Date = Date()) -> DisconnectRecoveryAction {
        onBleQueue { connector.disconnectRecoveryAction(now: now) }
    }
    @discardableResult
    public func beginWatchCentralOnlyWindow(
        duration: TimeInterval = WearSysProxyManager.forceWatchCentralGraceSeconds,
        now: Date = Date()
    ) -> Date {
        onBleQueue { acl.beginWatchCentralOnlyWindow(duration: duration, now: now) }
    }
    public func clearWatchCentralOnlyWindow() {
        onBleQueue { acl.clearWatchCentralOnlyWindow() }
    }
    #if os(iOS)
    public func peripheralManager(_ peripheral: CBPeripheralManager, willRestoreState dict: [String: Any]) {
        guard peripheral === peripheralManager else { return }
        keepAlive.peripheralManager(peripheral, willRestoreState: dict)
    }
    #endif
    public func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        guard peripheral === peripheralManager else { return }
        keepAlive.peripheralManagerDidUpdateState(peripheral)
    }
    public func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard peripheral === peripheralManager else { return }
        keepAlive.peripheralManager(peripheral, didAdd: service, error: error)
    }
    public func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        guard peripheral === peripheralManager else { return }
        keepAlive.peripheralManagerDidStartAdvertising(peripheral, error: error)
    }
    public func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        guard peripheral === peripheralManager else { return }
        keepAlive.peripheralManager(peripheral, central: central, didSubscribeTo: characteristic)
    }
    public func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        guard peripheral === peripheralManager else { return }
        keepAlive.peripheralManager(peripheral, central: central, didUnsubscribeFrom: characteristic)
    }
    public func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        guard peripheral === peripheralManager else { return }
        keepAlive.peripheralManagerIsReady(toUpdateSubscribers: peripheral)
    }
    public func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        guard peripheral === peripheralManager else { return }
        keepAlive.peripheralManager(peripheral, didReceiveRead: request)
    }
    public func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        guard peripheral === peripheralManager else { return }
        keepAlive.peripheralManager(peripheral, didReceiveWrite: requests)
    }
    @discardableResult
    internal func handleKeepAliveIntervalWriteData(
        _ data: Data, from central: CBCentral? = nil, peerID: UUID? = nil
    ) -> Int? {
        onBleQueue { keepAlive.handleKeepAliveIntervalWriteData(data, from: central, peerID: peerID) }
    }
    public func peripheralManager(_ peripheral: CBPeripheralManager, didPublishL2CAPChannel psm: CBL2CAPPSM, error: Error?) {
        guard peripheral === peripheralManager else { return }
        l2cap.handleL2capPublication(psm, error: error, on: peripheral)
    }
    public func peripheralManager(_ peripheral: CBPeripheralManager, didUnpublishL2CAPChannel psm: CBL2CAPPSM, error: Error?) {
        guard peripheral === peripheralManager else { return }
        if let error {
            logMessage("⚠️ Failed to unpublish L2CAP PSM \(psm): \(error.localizedDescription)")
        } else {
            logMessage("ℹ️ Unpublished L2CAP PSM \(psm)")
        }
    }
    public func peripheralManager(_ peripheral: CBPeripheralManager, didOpen channel: CBL2CAPChannel?, error: Error?) {
        guard peripheral === peripheralManager else {
            channel?.inputStream?.close()
            channel?.outputStream?.close()
            return
        }
        l2cap.handleL2capOpen(channel, error: error)
    }
    #if os(iOS)
    public func centralManager(_ central: CBCentralManager, willRestoreState dict: [String: Any]) {
        connector.centralManager(central, willRestoreState: dict)
    }
    #endif
    public func centralManagerDidUpdateState(_ central: CBCentralManager) {
        connector.centralManagerDidUpdateState(central)
    }
    public func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        connector.centralManager(central, didDiscover: peripheral, advertisementData: advertisementData, rssi: RSSI)
    }
    public func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        connector.centralManager(central, didConnect: peripheral)
    }
    public func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        connector.centralManager(central, didFailToConnect: peripheral, error: error)
    }
    public func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        guard central === centralManager, peripheral.state != .connected else { return }
    #if os(iOS)
        healthMailbox.disconnect(peripheral)
    #endif
        connector.centralManager(central, didDisconnectPeripheral: peripheral, error: error)
    }
    public func evaluateDiscoveryAttempt(
        serviceUUIDStrings: [String],
        isL2capChannelOpen: Bool = false
    ) -> DiscoveryEvaluation {
        onBleQueue { gatt.evaluateDiscoveryAttempt(serviceUUIDStrings: serviceUUIDStrings, isL2capChannelOpen: isL2capChannelOpen) }
    }
    @discardableResult
    public func applyServiceUnavailableWaitingState(
        discoveredServices: [String],
        onMessage: ((String) -> Void)? = nil
    ) -> Bool {
        onBleQueue { gatt.applyServiceUnavailableWaitingState(discoveredServices: discoveredServices, onMessage: onMessage) }
    }
    public func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        if error == nil, connector.watchPeripheral?.identifier == peripheral.identifier {
            connector.promoteServiceVerifiedSubscriber(peripheral.identifier)
        }
        #if os(iOS)
        let healthDiscovery = healthMailbox.discoveredServices(peripheral, error)
        if healthDiscovery && l2cap.isL2capSessionActiveOrStarting { return }
        #endif
        gatt.peripheral(peripheral, didDiscoverServices: error)
    }
    public func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
    #if os(iOS)
        if invalidatedServices.contains(where:{$0.uuid==HealthMailboxClient.service}) {healthMailbox.disconnect(peripheral)}
    #endif
        gatt.peripheral(peripheral, didModifyServices: invalidatedServices)
    }
    public func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
    #if os(iOS)
        if service.uuid==HealthMailboxClient.service {healthMailbox.discovered(peripheral,service,error);return}
    #endif
        gatt.peripheral(peripheral, didDiscoverCharacteristicsFor: service, error: error)
    }
    public func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        gatt.peripheral(peripheral, didUpdateNotificationStateFor: characteristic, error: error)
    }
    public func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
    #if os(iOS)
        if characteristic.uuid==HealthMailboxClient.mailbox {healthMailbox.read(peripheral,characteristic,error);return}
    #endif
        gatt.peripheral(peripheral, didUpdateValueFor: characteristic, error: error)
    }
    public func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
    #if os(iOS)
        if characteristic.uuid==HealthMailboxClient.mailbox {healthMailbox.written(peripheral,characteristic,error);return}
    #endif
        gatt.peripheral(peripheral, didWriteValueFor: characteristic, error: error)
    }
    public func isConnectTimedOutRecently(_ identifier: UUID, now: Date = Date()) -> Bool {
        onBleQueue { connector.isConnectTimedOutRecently(identifier, now: now) }
    }
    internal func markConnectTimedOut(_ identifier: UUID, now: Date = Date()) {
        onBleQueue { connector.markConnectTimedOut(identifier, now: now) }
    }
    internal func clearConnectTimedOut(_ identifier: UUID) {
        onBleQueue { connector.clearConnectTimedOut(identifier) }
    }
    internal func shouldClearAdaptiveConnectionOnCentralDisconnect(subscribedCentralIDs: [UUID]) -> Bool {
        onBleQueue { adaptive.shouldClearAdaptiveConnectionOnCentralDisconnect(subscribedCentralIDs: subscribedCentralIDs) }
    }
    internal func applyCentralDisconnectCleanup(subscribedCentralIDs: [UUID]) {
        onBleQueue { connector.applyCentralDisconnectCleanup(subscribedCentralIDs: subscribedCentralIDs) }
    }
}
