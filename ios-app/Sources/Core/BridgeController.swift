import Foundation
import SwiftUI
import Combine
import UIKit
import Photos
import os

public struct WatchStorageSummary {
    public let freeBytes: UInt64
    public let totalBytes: UInt64

    public var usedFraction: Double {
        guard totalBytes > 0 else { return 0 }
        return Double(totalBytes - min(freeBytes, totalBytes)) / Double(totalBytes)
    }
}

public struct WatchBrowserTransfer {
    public let id = UUID()
    public let fileName: String
    public let direction: WiFiDropDirection
    public fileprivate(set) var bytesTransferred: UInt64 = 0
    public fileprivate(set) var totalSize: UInt64?
    public fileprivate(set) var bytesPerSecond: Double = 0
    public fileprivate(set) var verified = false
    public fileprivate(set) var failed = false
    public fileprivate(set) var savedURL: URL?
    public var savedToPhotos: Bool = false
    fileprivate var initialOffset: UInt64 = 0

    public var fraction: Double {
        if verified { return 1 }
        guard let totalSize, totalSize > 0 else { return 0 }
        return Double(bytesTransferred) / Double(totalSize)
    }
}

private struct WatchBrowserJob {
    enum Source {
        case download(WatchFSItem)
        case upload(URL, String, String)
    }

    let id = UUID()
    let destination: WatchTransferDestination
    let source: Source
    let fileName: String

    var uploadID: String? {
        if case .upload(_, _, let id) = source { return id }
        return nil
    }

    var direction: WiFiDropDirection {
        switch source {
        case .download: return .watchToPhone
        case .upload: return .phoneToWatch
        }
    }
}

/// Main observable state controller coordinating WearSysProxyManager and SilentAudioKeepAlive
/// for the SwiftUI dashboard.
@MainActor
public final class BridgeController: ObservableObject {
    public static let shared = BridgeController()
    public static let appVersionTag = BridgeStatusSnapshot.appVersionTag
    public static let metricsPublishIntervalSeconds: TimeInterval = 0.25
    private static let bridgeRunningDefaultsKey = "gw7_bridge_running"

    public let metricsStore = BridgeMetricsStore()
    public let logsStore = BridgeLogsStore()

    private var bridgeRequestedActive = false
    public var isBridgeActive: Bool {
        bridgeRequestedActive || isScanning || isConnected || isAuthenticated || wearProxyServiceUnavailable
    }

    @Published public var isScanning: Bool = false
    @Published public var isConnected: Bool = false
    @Published public var isAuthenticated: Bool = false
    @Published private(set) var controlsReady = false
    @Published private(set) var controlsWereReady = false
    @Published private(set) var lastProxyConnection: Date?
    @Published private(set) var lastLinkLoss: WearSysProxyManager.LinkLoss?
    @Published public var statusText: String = LoxisL10n.tr("status.off")
    @Published public var keepAliveEnabled: Bool = false {
        didSet {
            UserDefaults.standard.set(keepAliveEnabled, forKey: BridgeDefaults.keepAliveKey)
            syncKeepAliveState()
        }
    }
    @Published public var proxyInternetEnabled = UserDefaults.standard.object(forKey: WearSysProxyManager.proxyInternetEnabledKey) as? Bool ?? true {
        didSet {
            guard oldValue != proxyInternetEnabled else { return }
            wearProxyManager?.setProxyInternetEnabled(proxyInternetEnabled)
            if !proxyInternetEnabled {
                metricsThrottleTask?.cancel()
                metricsThrottleTask = nil
                pendingStreams = 0
                metricsStore.activeStreams = 0
                hasV1Traffic = false
                if bridgeDiagnostic?.code.isInternetProxyOnly == true { bridgeDiagnostic = nil }
                syncControlsOnlyStatus()
            } else if bridgeRequestedActive {
                isScanning = true
                syncStatusSnapshot()
            }
        }
    }

    private func syncControlsOnlyStatus() {
        guard !proxyInternetEnabled else { return }
        isScanning = false
        isConnected = bridgeRequestedActive && controlsReady
        isAuthenticated = false
        wearProxyConnected = false
        wearProxyAuthenticated = false
        wearProxyPsm = 0
        wearProxyServiceUnavailable = false
        wearProxyBackoffSeconds = 0
        wearProxyStatus = LoxisL10n.tr("status.off")
        statusText = LoxisL10n.tr(bridgeRequestedActive ? "bridge.settings.proxy.local_only" : "status.off")
        syncStatusSnapshot()
        syncKeepAliveState()
    }

    @Published public var dnsFastPathEnabled: Bool = false {
        didSet {
            UserDefaults.standard.set(dnsFastPathEnabled, forKey: "gw7_dns_fast_path")
            wearProxyManager?.dnsFastPathEnabled = dnsFastPathEnabled
        }
    }
    @Published public var verboseStreamLogs: Bool = false {
        didSet {
            UserDefaults.standard.set(verboseStreamLogs, forKey: "gw7_verbose_stream_logs")
            wearProxyManager?.verboseStreamLogging = verboseStreamLogs
        }
    }

    @Published public var adaptivePowerEnabled: Bool = true {
        didSet {
            UserDefaults.standard.set(adaptivePowerEnabled, forKey: "gw7_adaptive_power")
            wearProxyManager?.adaptivePowerEnabled = adaptivePowerEnabled
        }
    }

    @Published public var sleepHighLatencyEnabled: Bool = true {
        didSet {
            UserDefaults.standard.set(sleepHighLatencyEnabled, forKey: BridgeDefaults.sleepHighLatencyKey)
            wearProxyManager?.sleepHighLatencyEnabled = sleepHighLatencyEnabled
        }
    }

    @Published public private(set) var adaptivePowerGearText = LoxisL10n.tr("ble.gear.off")
    @Published public private(set) var adaptiveEpochText = "—"
    @Published public private(set) var bleLatency: Int? = nil
    @Published public private(set) var bleEffectiveIntervalMs: Int? = nil
    @Published public private(set) var bleTelemetryDetailText: String = "—"

    public nonisolated static func bleMetrics(from observation: LinkPowerFrame.Observation?) -> BleObservationMetrics? {
        BleTelemetryFormatter.metrics(from: observation)
    }

    public nonisolated static func formatBleBadge(intervalMs: Int, latency: Int?, effectiveIntervalMs: Int?) -> String {
        BleTelemetryFormatter.formatBadge(intervalMs: intervalMs, latency: latency, effectiveIntervalMs: effectiveIntervalMs)
    }

    public nonisolated static func formatBleDetail(intervalMs: Int?, latency: Int?, effectiveIntervalMs: Int?) -> String {
        BleTelemetryFormatter.formatDetail(intervalMs: intervalMs, latency: latency, effectiveIntervalMs: effectiveIntervalMs)
    }

    public var activeStreams: Int { metricsStore.activeStreams }
    public var bytesDown: Int64 { metricsStore.bytesDown }
    public var bytesUp: Int64 { metricsStore.bytesUp }
    public var logLines: [String] { logsStore.entries.map(\.text) }

    @Published public var wearProxyConnected: Bool = false
    @Published public var wearProxyAuthenticated: Bool = false
    @Published public var wearProxyStatus: String = LoxisL10n.tr("status.off")
    @Published public var wearProxyPsm: Int = 0
    @Published public var bleIntervalMs: Int? = nil
    @Published public var wearProxyServiceUnavailable: Bool = false
    @Published public var wearProxyDiscoveredServices: [String] = []
    @Published public var wearProxyBackoffSeconds: Int = 0
    @Published public private(set) var bridgeDiagnostic: BridgeDiagnostic?
    @Published public var wifiLogServerURL: String = ""
    @Published public private(set) var wifiLogServerEnabled = false
    private var suppressWatchSleepOnTransportSwitch = false
    @Published public var lDropTransportMode = LDropTransportMode(
        rawValue: UserDefaults.standard.string(forKey: "loxis_ldrop_transport_mode") ?? ""
    ) ?? .bluetoothPowerSaving {
        didSet {
            guard lDropTransportMode != oldValue else { return }
            UserDefaults.standard.set(lDropTransportMode.rawValue, forKey: "loxis_ldrop_transport_mode")
            if watchClient != nil || watchBleWakeInProgress || watchBrowserLoading ||
                wifiDropServer.isRunning || wifiDropSnapshot.isStarting {
                cancelWatchTransfer()
                endWatchWiFiSession(stopServer: true, notifyWatch: !suppressWatchSleepOnTransportSwitch)
            } else {
                watchWakeGeneration = UUID()
                wifiDropServer.stop()
            }
            watchBleWakeStatus = nil
            watchBrowserDiagnostic = nil
            watchBrowserError = nil
            wifiDropDiagnostic = nil
            wifiDropFileError = nil
        }
    }

    @Published public private(set) var wifiDropSnapshot = WiFiDropServerSnapshot()
    @Published public private(set) var wifiDropReceivedFiles: [URL] = []
    @Published public private(set) var wifiDropIsPreparingFile = false
    @Published public private(set) var wifiDropFileError: String?
    @Published public private(set) var wifiDropDiagnostic: BridgeDiagnostic?
    @Published public private(set) var incomingShareQueueCount = 0
    @Published public private(set) var incomingShareStatus: String?
    // Only a host-started transfer owns this ID; staging a Share item is not delivery.
    @Published public private(set) var outboxTransferID: UUID?
    @Published public private(set) var outboxDeliveryReceipt: WatchBrowserTransfer?
    public var isWatchBrowserPresented = false
    @Published public var wifiDropAutoAccept = UserDefaults.standard.object(forKey: "wifiDropAutoAccept") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(wifiDropAutoAccept, forKey: "wifiDropAutoAccept")
            wifiDropServer.autoAcceptTransfers = wifiDropAutoAccept
        }
    }

    @Published public private(set) var watchDeviceName: String?
    @Published public private(set) var watchConnectionID = UUID()
    private(set) var driveDeviceId: String?
    let driveQueue = DriveTransferQueue()
    var driveShareFolder: String {
        get {
            guard let driveDeviceId else { return "@loxisdrop" }
            return UserDefaults.standard.string(forKey: "drive.incoming." + driveDeviceId) ?? "@loxisdrop"
        }
        set {
            guard let driveDeviceId else { return }
            UserDefaults.standard.set(newValue, forKey: "drive.incoming." + driveDeviceId)
        }
    }
    @Published public private(set) var watchEndpointText = ""
    @Published public private(set) var watchStorageSummary: WatchStorageSummary?
    @Published public private(set) var watchHasAllFiles = false
    @Published public private(set) var watchContainers: [WatchFSContainer] = []
    @Published public private(set) var watchCurrentPath = ""
    @Published public private(set) var watchParentPath: String?
    @Published public private(set) var watchItems: [WatchFSItem] = []
    @Published public private(set) var watchBrowserLoading = false
    @Published public private(set) var watchTransferProgress: WatchBrowserTransfer?
    @Published public private(set) var watchBrowserError: String?
    @Published public private(set) var watchBrowserDiagnostic: BridgeDiagnostic?
    @Published public private(set) var watchBleWakeStatus: String?
    @Published public private(set) var watchBleWakeInProgress = false
    private var watchClient: WatchFileManagerClient?
    private var activeWatchTransferTask: Task<Void, Never>?
    private var dropIdleTask: Task<Void, Never>?
    private var autoSleepAfterTransferTask: Task<Void, Never>?
    #if DRIVE_EXTENSIONS
    private var filesBluetoothGeneration: UUID?
    private var filesHandoffUntil: TimeInterval = 0
    private var outboxExpectedDeviceID: String?
    private var bluetoothOutboxTask: Task<Void, Never>?
    private var bluetoothOutboxHasItems = false
    private var outboxObserver: AnyCancellable?
    private var outboxSignalWhileBusy = false
    #endif
    private var lastDropActivity: TimeInterval = 0
    private var pendingSharedItems: [SharedItem] = []
    private var sharedQueueTask: Task<Void, Never>?
    private var recentSharedURLs: [URL: TimeInterval] = [:]

    private struct SharedItem {
        let id: String
        let url: URL
        let fileName: String
        let destination: (connection: UUID, path: String)?
    }

    private var pendingWatchRegistration: WiFiDropWatchPeer?
    private var watchJob: WatchBrowserJob?
    private var watchTransferDestination: WatchTransferDestination?
    private var watchWakeGeneration = UUID()
    private var watchWiFiSleepRequested = false
    private var disconnectWatchAfterOperation = false
    private var photoSaveTasks: [URL: Task<Bool, Never>] = [:]
    private let watchUploadStaging = FileManager.default.temporaryDirectory.appendingPathComponent(
        "loxiswatch-upload-\(UUID().uuidString)", isDirectory: true)

    private let contactsCallMonitor = IosCallStateMonitor()
    private var contactsUploadInProgress = false
    private var remindersUploadInProgress = false
    public private(set) lazy var reminderSync: ReminderSyncCoordinator = {
        let key = "gw7_reminders_source_device_id"
        let defaults = UserDefaults.standard
        let deviceId = defaults.string(forKey: key) ?? UUID().uuidString.lowercased()
        defaults.set(deviceId, forKey: key)
        let stateURL = URL.applicationSupportDirectory.appendingPathComponent("GW7Reminders/sync-state.json")
        return ReminderSyncCoordinator(
            reader: SystemReminderReader(), store: ReminderSyncStateStore(fileURL: stateURL), deviceId: deviceId,
            upload: { [weak self] data, batchId, manual in
                guard let self else { throw WatchFSError.invalidEndpoint }
                return try await self.uploadReminderDelta(data, batchId: batchId, manual: manual)
            },
            onLog: { [weak self] in self?.appendLog($0) }
        )
    }()

    public private(set) lazy var contactSync: ContactSyncCoordinator = {
        let key = "gw7_contacts_source_device_id"
        let defaults = UserDefaults.standard
        let deviceId = defaults.string(forKey: key) ?? UUID().uuidString.lowercased()
        defaults.set(deviceId, forKey: key)
        let stateURL = URL.applicationSupportDirectory.appendingPathComponent("GW7Contacts/sync-state.json")
        let coordinator = ContactSyncCoordinator(
            reader: SystemContactReader(), store: ContactSyncStateStore(fileURL: stateURL), deviceId: deviceId,
            isCallActive: { [weak self] in self?.contactsCallMonitor.hasActiveCall ?? false },
            upload: { [weak self] data, batchId, manual in
                guard let self else { throw WatchFSError.invalidEndpoint }
                return try await self.uploadContactDelta(data, batchId: batchId, manual: manual)
            },
            onLog: { [weak self] in self?.appendLog($0) }
        )
        contactsCallMonitor.onCallStateChanged = { [weak coordinator] active in
            MainActor.assumeIsolated { coordinator?.updateCallState(active) }
        }
        contactsCallMonitor.start()
        return coordinator
    }()

    private let keepAlive = SilentAudioKeepAlive.shared
    private let osLog = Logger(subsystem: "com.loxis.app", category: "bridge")
    private var wearProxyManager: WearSysProxyManager?
    public private(set) lazy var findDeviceManager = FindDeviceManager(
        transport: wearProxyManager!.featureChannel, onLog: { [weak self] in self?.appendLog($0) })
    public private(set) lazy var watchNotificationBridge = WatchNotificationBridge(
        transport: wearProxyManager!.featureChannel, onLog: { [weak self] in self?.appendLog($0) })
    public private(set) lazy var notificationFilters = NotificationFiltersModel(
        transport: wearProxyManager!.featureChannel)
    private weak var initializedBatteryBridge: WatchBatteryBridge?
    public private(set) lazy var watchBatteryBridge: WatchBatteryBridge = {
        let bridge = WatchBatteryBridge(transport: wearProxyManager!.featureChannel)
        initializedBatteryBridge = bridge
        return bridge
    }()
    // Never initialize the transport or register an observer just for a widget.
    var cachedBatteryForHealthWidget: WatchBatteryBridge.Snapshot? { initializedBatteryBridge?.snapshot }
    private var phoneBatteryPublisher: PhoneBatteryDeviceAdapter?
    public private(set) lazy var clipboardBridge = ClipboardBridge(
        transport: wearProxyManager!.featureChannel,
        readClipboard: { UIPasteboard.general.string },
        writeClipboard: { UIPasteboard.general.string = $0 },
        onLog: { [weak self] in self?.appendLog($0) })
    public private(set) lazy var quietModeBridge = QuietModeBridge(
        transport: wearProxyManager!.featureChannel, onLog: { [weak self] in self?.appendLog($0) })
    private var wifiLogServer: WiFiLogServer?
    private lazy var wifiDropServer = WiFiFileTransferServer(
        destinationDirectory: URL.documentsDirectory.appendingPathComponent("LoxisDrop", isDirectory: true),
        stagingDirectory: FileManager.default.temporaryDirectory.appendingPathComponent("loxisdrop-staging", isDirectory: true),
        deviceName: UIDevice.current.name,
        autoAcceptTransfers: wifiDropAutoAccept,
        onSnapshotChange: { [weak self] snapshot in
            DispatchQueue.main.async { self?.receiveWiFiDropSnapshot(snapshot) }
        },
        onFilesChange: { [weak self] files in
            DispatchQueue.main.async { self?.wifiDropReceivedFiles = files }
        },
        onReceivedFile: { [weak self] url in
            DispatchQueue.main.async {
                guard let self else { return }
                self.scheduleAutoSleepAfterTransfer()
                Task { _ = await self.saveFileToPhotos(url: url) }
            }
        },
        onLog: { [weak self] message in
            DispatchQueue.main.async { self?.appendLog(message) }
        }
    )
    private lazy var bleDropTunnel: BleDropTunnelServer = {
        let server = wifiDropServer
        return BleDropTunnelServer(
            validateToken: { server.validateBleSessionToken($0) },
            deviceName: UIDevice.current.name,
            onRequest: { server.handleBleTunnelRequest($0) },
            onPeerDisconnected: { [weak self] in
                Task { @MainActor in
                    guard let self, self.watchClient?.baseURL == LDropBleConstants.bleBaseURL,
                          await self.bleDropTunnel.waitForConnectedPeer(timeoutSeconds: 0) == nil,
                          self.watchClient?.baseURL == LDropBleConstants.bleBaseURL else { return }
                    self.endWatchWiFiSession(stopServer: false)
                }
            },
            onActivity: { [weak self] in
                Task { @MainActor in
                    guard let self, self.lDropTransportMode == .bluetoothPowerSaving,
                          !self.watchWiFiSleepRequested else { return }
                    self.lastDropActivity = ProcessInfo.processInfo.systemUptime
                    self.wearProxyManager?.notifyV1Activity(refreshActiveBurst: true)
                }
            },
            onLog: { [weak self] message in
                Task { @MainActor in self?.appendLog(message) }
            }
        )
    }()
    private let snapshotStorage = BridgeLogSnapshotStorage()
    private let timeFormatter: DateFormatter = {
        let df = DateFormatter()
        df.dateFormat = "HH:mm:ss"
        return df
    }()

    // Throttled metrics state to avoid 100+ Hz SwiftUI re-renders during active downloads
    private var pendingStreams: Int = 0
    private var pendingDown: Int64 = 0
    private var pendingUp: Int64 = 0
    private var lastMetricsPublishTime: TimeInterval = 0
    private var metricsThrottleTask: Task<Void, Never>?

    // Batched UI log updates (~150ms) so rapid log bursts don't stutter SwiftUI
    private var pendingUILogLines: [String] = []
    private var uiLogFlushTask: Task<Void, Never>?
    private static let uiLogFlushIntervalNs: UInt64 = 150_000_000
    private var userRequestedStop: Bool = false
    private var bridgeSessionEpoch: UInt64 = 0
    private var adaptiveEpochNumber: Int64? = nil
    private var lastAppliedAdaptiveObservation: LinkPowerFrame.Observation? = nil
    private let burstAssertion = BLEBurstBackgroundAssertion()
    private var assertionGear: LinkPowerGear?
    private var hasV1Traffic = false
    private var batteryObserver: AnyCancellable?
    private var batteryAlerts = WatchBatteryAlerts()
    private var appActivityObserver: AnyCancellable?
    private let pendingBleTelemetry = PendingBleTelemetryBox()

    public init() {
        self.keepAliveEnabled = BridgeDefaults.keepAliveEnabled(in: .standard)
        if UserDefaults.standard.object(forKey: "gw7_dns_fast_path") != nil {
            self.dnsFastPathEnabled = UserDefaults.standard.bool(forKey: "gw7_dns_fast_path")
        }
        if UserDefaults.standard.object(forKey: "gw7_verbose_stream_logs") != nil {
            self.verboseStreamLogs = UserDefaults.standard.bool(forKey: "gw7_verbose_stream_logs")
        }
        self.adaptivePowerEnabled = UserDefaults.standard.object(forKey: "gw7_adaptive_power") as? Bool ?? true
        self.sleepHighLatencyEnabled = BridgeDefaults.sleepHighLatencyEnabled(in: .standard)
        self.wearProxyManager = WearSysProxyManager(
            onStateChange: { [weak self] arg1, arg2, status in
                Task { @MainActor in
                    guard let self = self else { return }
                    guard self.proxyInternetEnabled else { self.syncControlsOnlyStatus(); return }
                    let isProxyScanning = (arg1 && !arg2)
                    let isProxyConnected = arg2
                    let isProxyAuthenticated = (arg1 && arg2)

                    if self.userRequestedStop {
                        if isProxyScanning || isProxyConnected || isProxyAuthenticated {
                            return
                        }
                    // Matches WearSysProxyManager's internal stopped sentinel.
                    } else if !isProxyScanning && !isProxyConnected && !isProxyAuthenticated && status == WearSysProxyManager.stoppedStatusSentinel {
                        return
                    }

                    self.wearProxyConnected = isProxyConnected
                    self.wearProxyAuthenticated = isProxyAuthenticated
                    self.wearProxyStatus = status

                    if let psm = self.wearProxyManager?.publishedPSM {
                        self.wearProxyPsm = Int(psm)
                    }

                    let connectedNow = isProxyConnected && !self.isConnected
                    self.isScanning = isProxyScanning
                    self.isConnected = isProxyConnected
                    if isProxyAuthenticated && !self.isAuthenticated { self.lastProxyConnection = Date() }
                    self.isAuthenticated = isProxyAuthenticated
                    self.statusText = status
                    self.syncStatusSnapshot()
                    self.syncKeepAliveState(bleWake: connectedNow)
                }
            },
            onMetrics: { [weak self] active, down, up, _ in
                Task { @MainActor in
                    guard self?.proxyInternetEnabled == true else { return }
                    if let self, !self.userRequestedStop, self.hasV1Traffic != (active > 0) {
                        self.hasV1Traffic = active > 0
                        self.syncBurstAssertion()
                    }
                    self?.scheduleMetricsUpdate(active: active, down: down, up: up)
                }
            },
            onLog: { [weak self] msg in
                Task { @MainActor in
                    self?.appendLog(msg)
                }
            },
            onConnectionStateChange: { [weak self] state, discoveredServices in
                Task { @MainActor in
                    guard let self = self else { return }
                    if self.userRequestedStop {
                        if case .idle = state {
                            self.wearProxyServiceUnavailable = false
                            self.wearProxyBackoffSeconds = 0
                            self.syncStatusSnapshot()
                            self.syncKeepAliveState()
                        }
                        return
                    }
                    guard self.proxyInternetEnabled else { self.syncControlsOnlyStatus(); return }
                    let wasBridgeActive = self.isBridgeActive
                    if !discoveredServices.isEmpty {
                        self.wearProxyDiscoveredServices = discoveredServices
                    }
                    switch state {
                    case .serviceUnavailable:
                        self.wearProxyServiceUnavailable = true
                        self.wearProxyBackoffSeconds = 0
                        self.isScanning = false
                        self.isConnected = false
                        self.isAuthenticated = false
                    case .backoff(_, let delaySeconds):
                        self.wearProxyServiceUnavailable = false
                        self.wearProxyBackoffSeconds = Int(delaySeconds.rounded())
                    case .idle:
                        self.wearProxyServiceUnavailable = false
                        self.wearProxyBackoffSeconds = 0
                    case .searching, .connecting:
                        self.wearProxyServiceUnavailable = false
                        self.wearProxyBackoffSeconds = 0
                        if !self.isAuthenticated {
                            self.isScanning = true
                            self.isConnected = false
                        }
                    case .discovering:
                        self.wearProxyServiceUnavailable = false
                        self.wearProxyBackoffSeconds = 0
                        if !self.isConnected && !self.isAuthenticated {
                            self.isScanning = true
                        }
                    case .active:
                        self.wearProxyServiceUnavailable = false
                        self.wearProxyBackoffSeconds = 0
                    case .error:
                        self.wearProxyBackoffSeconds = 0
                    }
                    self.syncStatusSnapshot()
                    self.syncKeepAliveState(bleWake: state == .active || (!wasBridgeActive && self.isBridgeActive))
                    #if DRIVE_EXTENSIONS
                    if state == .active && self.bluetoothOutboxHasItems { self.processBluetoothOutbox() }
                    #endif
                }
            },
            onDiagnosticChange: { [weak self] diagnostic in
                Task { @MainActor in
                    guard let self = self else { return }
                    if self.userRequestedStop {
                        if diagnostic == nil { self.bridgeDiagnostic = nil }
                        return
                    }
                    if !self.proxyInternetEnabled && diagnostic?.code.isInternetProxyOnly == true { return }
                    self.bridgeDiagnostic = diagnostic
                }
            }
        )
        #if DRIVE_EXTENSIONS
        observeShareOutbox()
        #endif
        appActivityObserver = NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)
            .merge(with: NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification))
            .sink { [weak self] event in
                let becameActive = event.name == UIApplication.didBecomeActiveNotification
                Task { @MainActor in
                    guard let self else { return }
                    self.syncBurstAssertion()
                    #if DRIVE_EXTENSIONS
                    if becameActive {
                        self.observeShareOutbox() // e.g. storage was locked at launch
                        DriveBluetoothFiles.restore()
                self.refreshFilesSessionFromHost()
                        self.processBluetoothOutbox()
                    }
                    #endif
                    if #available(iOS 16.2, *), becameActive {
                        WatchBatteryLiveActivity.shared.sync(self.watchBatteryBridge.snapshot, allowStart: true)
                    }
                }
            }
        // Install incoming handlers before restoring the BLE bridge on launch.
        _ = findDeviceManager
        _ = watchNotificationBridge
        batteryObserver = watchBatteryBridge.$snapshot.sink { [weak self] snapshot in
            self?.batteryAlerts.receive(snapshot?.battery)
            if let battery = snapshot?.battery {
                let level = battery.level.map { String($0) } ?? "unknown"
                let power = battery.externalPower.map { String($0) } ?? "unknown"
                self?.appendLog("Watch battery received: level=\(level) status=\(battery.charging) externalPower=\(power)")
            }
            if #available(iOS 16.2, *) {
                WatchBatteryLiveActivity.shared.sync(snapshot)
            }
        }
        _ = clipboardBridge
        _ = quietModeBridge
        _ = contactSync
        _ = reminderSync
        if let manager = self.wearProxyManager {
            phoneBatteryPublisher = PhoneBatteryDeviceAdapter(channel: manager.featureChannel)
            manager.featureChannel.observeConnection { [weak self] (state: FeatureChannel.Connection) in
                featureMainAsync {
                    guard let self else { return }
                    if state.connected && self.bridgeRequestedActive {
                        self.controlsWereReady = true
                    }
                    self.controlsReady = state.connected
                    self.syncControlsOnlyStatus()
                    if self.proxyInternetEnabled { self.syncKeepAliveState(bleWake: state.connected) }
                    #if DRIVE_EXTENSIONS
                    if state.connected && self.bluetoothOutboxHasItems { self.processBluetoothOutbox() }
                    #endif
                }
            }
            manager.onLinkLoss = { [weak self] loss in
                Task { @MainActor in
                    guard let self, !self.userRequestedStop else { return }
                    self.lastLinkLoss = loss
                }
            }
            manager.internalLoopbackHandler = bleDropTunnel
            manager.onBleDropWakeRequest = { [weak self] route in
                Task { @MainActor in
                    guard let self, self.wearProxyManager?.fileControlRoute == route,
                          self.fileWakeOwner == nil || self.fileWakeOwner == route,
                          self.adoptWatchRequestedTransport(.bluetoothPowerSaving) else { return }
                    self.syncBurstAssertion(bleWake: true)
                    if self.watchClient?.baseURL == LDropBleConstants.bleBaseURL,
                       self.fileWakeOwner == route,
                       let token = self.wifiDropServer.ensureBleSessionToken(),
                       self.fileWakeOwner == route,
                       await self.wearProxyManager?.sendBluetoothDropWake(token: token, route: route) == true {
                        // Direct file channel or legacy active transport already admitted.
                    } else {
                        await self.wakeWatchWiFiDrop()
                    }
                }
            }
            manager.onWiFiDropWakeRequest = { [weak self] route in
                Task { @MainActor [weak self] in
                    await self?.handleWatchBleWakeRequest(route: route)
                }
            }
            Self.attachTelemetryCallbacks(on: manager, controller: self, pendingBox: self.pendingBleTelemetry)
            manager.dnsFastPathEnabled = self.dnsFastPathEnabled
            manager.verboseStreamLogging = self.verboseStreamLogs
            manager.adaptivePowerEnabled = self.adaptivePowerEnabled
            manager.sleepHighLatencyEnabled = self.sleepHighLatencyEnabled
        }
        let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "unknown"
        let sha = Bundle.main.object(forInfoDictionaryKey: "LoxisGitSHA") as? String ?? "unknown"
        appendLog("👋 Loxis \(Self.appVersionTag) ready (SysProxy V1) build=\(build) git=\(sha.prefix(12))")
        syncStatusSnapshot()

        let storage = self.snapshotStorage
        let server = WiFiLogServer(
            logsProvider: { [weak storage] in
                storage?.readLogs() ?? []
            },
            statusProvider: { [weak storage] in
                storage?.readStatusDictionary() ?? [:]
            },
            onClear: { [weak self, weak storage] in
                storage?.clearLogs()
                Task { @MainActor [weak self] in
                    self?.clearUILogs()
                }
            },
            onURLChange: { [weak self] _ in
                Task { @MainActor [weak self] in
                    guard let self = self else { return }
                    self.wifiLogServerEnabled = self.wifiLogServer?.accessToken != nil
                    let newURL = self.wifiLogServer?.currentURL ?? ""
                    let changed = (self.wifiLogServerURL != newURL)
                    self.wifiLogServerURL = newURL
                    self.syncStatusSnapshot()
                    if !newURL.isEmpty && changed {
                        self.appendLog("🌐 Wi-Fi log server: \(newURL)")
                    }
                }
            },
            onLog: { [weak self] msg in
                Task { @MainActor [weak self] in
                    self?.appendLog(msg)
                }
            }
        )
        self.wifiLogServer = server
    }

    public func toggleWiFiDrop() {
        guard lDropTransportMode == .wifiFast else {
            if watchClient != nil || watchBleWakeInProgress { sleepWatchWiFiDrop(stopServer: true) }
            else { Task { await wakeWatchWiFiDrop() } }
            return
        }
        wifiDropFileError = nil
        wifiDropDiagnostic = nil
        if wifiDropSnapshot.isStarting || wifiDropSnapshot.isRunning {
            sleepWatchWiFiDrop(stopServer: true)
        } else {
            watchWiFiSleepRequested = false
            wifiDropServer.start()
        }
    }

    public func sendFileViaWiFiDrop(url: URL) {
        guard !wifiDropIsPreparingFile else { return }
        wifiDropIsPreparingFile = true
        wifiDropFileError = nil
        wifiDropDiagnostic = nil
        let generation = watchWakeGeneration
        let transferID = UUID().uuidString.lowercased()
        let selected = watchTransferDestination
        let fileName = WiFiDropFileSanitizer.sanitize(url.lastPathComponent)
        let staged = watchUploadStaging.appendingPathComponent(transferID)
        Task {
            defer {
                // Until a job takes ownership, this picker owns the temporary copy.
                // A failed resumable job keeps the same bytes and ID for an explicit retry.
                if watchJob?.uploadID != transferID {
                    try? FileManager.default.removeItem(at: staged)
                }
                wifiDropIsPreparingFile = false
                scheduleAutoSleepAfterTransfer()
            }
            do {
                try await WatchUploadStaging.stage(from: url, to: staged)
            } catch WiFiDropOfferError.fileTooLarge {
                let diag = BridgeDiagnosticMapper.diagnostic(for: .wifiDropFileTooLarge)
                wifiDropDiagnostic = diag
                wifiDropFileError = diag.title
                return
            } catch {
                let diag = BridgeDiagnosticMapper.diagnostic(for: .wifiDropTransferFailed)
                wifiDropDiagnostic = diag
                wifiDropFileError = LoxisL10n.tr("wifidrop.error.prepare_file")
                return
            }
            guard generation == watchWakeGeneration, await wakeWatchWiFiDrop() else {
                wifiDropDiagnostic = watchBrowserDiagnostic ?? BridgeDiagnosticMapper.diagnostic(for: .wifiDifferentNetworksOrTimeout)
                wifiDropFileError = watchBleWakeStatus ?? wifiDropDiagnostic?.hint
                return
            }
            guard generation == watchWakeGeneration, let current = watchTransferDestination,
                  selected?.permits(current) != false else {
                wifiDropFileError = LoxisL10n.tr("watchfs.error.connection_changed_file")
                return
            }
            guard !watchBrowserLoading, activeWatchTransferTask == nil else {
                wifiDropFileError = LoxisL10n.tr("wifidrop.error.wait_watch_op")
                return
            }
            await uploadToWatch(fileURL: staged, dirPath: "@loxisdrop",
                                transferID: transferID, fileName: fileName)
            if watchJob?.uploadID == transferID, watchTransferProgress?.failed == true {
                wifiDropDiagnostic = watchBrowserDiagnostic ?? BridgeDiagnosticMapper.diagnostic(for: .wifiDropTransferFailed)
                wifiDropFileError = watchBrowserError ?? wifiDropDiagnostic?.title
            }
        }
    }

    private var fileWakeOwner: FileControlRoute?
    private func sendWatchWakeCoordinates(generation: UUID, to route: FileControlRoute) async -> Bool {
        guard !userRequestedStop, wearProxyManager?.fileControlRoute == route,
              fileWakeOwner == nil || fileWakeOwner == route else { return false }
        let coordinates = await wifiDropServer.startAndAwaitReady(timeoutSeconds: 4.0)
        guard !Task.isCancelled, generation == watchWakeGeneration else { return false }
        guard let coordinates, let payload = WiFiDropBleSignal.encodeWake(
            host: coordinates.host, port: coordinates.port, token: coordinates.token
        ) else {
            let serverDiag = BridgeDiagnosticMapper.mapWiFiDropServerError(wifiDropSnapshot.errorMessage)
            let diag = serverDiag ?? BridgeDiagnosticMapper.diagnostic(for: .wifiUnavailable)
            watchBleWakeStatus = diag.title
            wifiDropDiagnostic = diag
            watchBrowserDiagnostic = diag
            return false
        }
        guard fileWakeOwner == nil || fileWakeOwner == route,
              wearProxyManager?.sendWiFiDropControlPayload(payload, to: route) == true else { return false }
        fileWakeOwner = route
        return true
    }

    private func waitForFileControlRoute(generation: UUID) async -> FileControlRoute? {
        let deadline = ProcessInfo.processInfo.systemUptime + 10
        while !Task.isCancelled, generation == watchWakeGeneration, !userRequestedStop {
            if hasSelectedFileSession { return nil } // LAN registration won the race; no wake is needed.
            if let route = wearProxyManager?.fileControlRoute { return route }
            guard ProcessInfo.processInfo.systemUptime < deadline else { return nil }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return nil
    }

    private var canSwitchTransportForWatchWake: Bool {
        !watchTransferIsActive && !watchBleWakeInProgress && !watchBrowserLoading &&
        !contactsUploadInProgress && !remindersUploadInProgress && !wifiDropIsPreparingFile &&
        activeWatchTransferTask == nil &&
        !wifiDropSnapshot.transfers.contains(where: { $0.status == .pendingApproval })
    }

    private func adoptWatchRequestedTransport(_ requestedMode: LDropTransportMode) -> Bool {
        if lDropTransportMode == requestedMode { return true }
        guard canSwitchTransportForWatchWake else {
            appendLog("Ignoring watch L Drop wake for \(requestedMode.rawValue): active transfer or wake in progress")
            return false
        }
        suppressWatchSleepOnTransportSwitch = true
        defer { suppressWatchSleepOnTransportSwitch = false }
        lDropTransportMode = requestedMode
        appendLog("L Drop transport auto-switched to \(requestedMode.rawValue) for watch wake request")
        return true
    }

    private func handleWatchBleWakeRequest(route: FileControlRoute) async {
        guard !userRequestedStop, wearProxyManager?.fileControlRoute == route,
              fileWakeOwner == nil || fileWakeOwner == route,
              adoptWatchRequestedTransport(.wifiFast) else { return }
        syncBurstAssertion(bleWake: true)
        let generation = watchWakeGeneration
        watchWiFiSleepRequested = false
        if await sendWatchWakeCoordinates(generation: generation, to: route), generation == watchWakeGeneration {
            startDropIdleTimer(generation: generation)
        }
    }

    @discardableResult
    public func wakeWatchWiFiDrop() async -> Bool {
        guard !disconnectWatchAfterOperation, !Task.isCancelled else { return false }
        if watchClient != nil { return true }

        let generation = watchWakeGeneration
        if watchBleWakeInProgress {
            while watchBleWakeInProgress, generation == watchWakeGeneration, !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 200_000_000)
            }
            return generation == watchWakeGeneration && !Task.isCancelled && watchClient != nil
                && !disconnectWatchAfterOperation
        }
        if lDropTransportMode == .bluetoothPowerSaving {
            return await wakeWatchBluetoothDrop(generation: generation)
        }
        guard WiFiFileTransferServer.localWiFiIPv4() != nil else {
            let diag = BridgeDiagnosticMapper.diagnostic(for: .wifiUnavailable)
            watchBleWakeStatus = diag.hint
            watchBrowserDiagnostic = diag
            wifiDropDiagnostic = diag
            return false
        }

        watchWiFiSleepRequested = false
        watchBleWakeInProgress = true
        watchBrowserDiagnostic = nil
        watchBleWakeStatus = LoxisL10n.tr("wifi.wake.enabling")
        defer {
            if generation == watchWakeGeneration { watchBleWakeInProgress = false }
        }
        // Already registered over local Wi-Fi: authenticate on LAN, without starting the internet bridge.
        if let registered = wifiDropSnapshot.connectedWatch, !watchBrowserLoading {
            await connectToRegisteredWatch(registered)
            guard !Task.isCancelled, generation == watchWakeGeneration else { return false }
            if hasSelectedFileSession { return true }
        }
        if !Task.isCancelled, !userRequestedStop, wearProxyManager?.fileControlRoute == nil, !isBridgeActive { startBridge() }
        if let route = await waitForFileControlRoute(generation: generation),
           await sendWatchWakeCoordinates(generation: generation, to: route) {
            let deadline = ProcessInfo.processInfo.systemUptime + 20
            while !Task.isCancelled, generation == watchWakeGeneration,
                  ProcessInfo.processInfo.systemUptime < deadline {
                if watchClient != nil, !disconnectWatchAfterOperation {
                    watchBleWakeStatus = LoxisL10n.tr("wifi.wake.active")
                    watchBrowserDiagnostic = nil
                    wifiDropDiagnostic = nil
                    startDropIdleTimer(generation: generation)
                    return true
                }
                // New authenticated registrations are consumed by receiveWiFiDropSnapshot.
                // Do not retry a rejected endpoint every 200 ms.
                try? await Task.sleep(nanoseconds: 200_000_000)
            }
        }

        if !Task.isCancelled, generation == watchWakeGeneration, hasSelectedFileSession { return true }
        if generation == watchWakeGeneration, watchClient == nil {
            endWatchWiFiSession(stopServer: true)
            let diag = watchBrowserDiagnostic ?? BridgeDiagnosticMapper.diagnostic(for: .wifiDifferentNetworksOrTimeout)
            watchBrowserDiagnostic = diag
            watchBleWakeStatus = diag.hint
        }
        return false
    }

    private func wakeWatchBluetoothDrop(generation: UUID) async -> Bool {
        let unavailable = BridgeDiagnosticMapper.diagnostic(for: .bluetoothDropUnavailable)
        guard !Task.isCancelled, !userRequestedStop, let manager = wearProxyManager else { return false }
        watchWiFiSleepRequested = false
        watchBleWakeInProgress = true
        watchBrowserDiagnostic = nil
        wifiDropDiagnostic = nil
        watchBleWakeStatus = LoxisL10n.tr("ble.drop.connecting")
        defer {
            if generation == watchWakeGeneration { watchBleWakeInProgress = false }
        }

        if manager.fileControlRoute == nil && !isBridgeActive { startBridge() }
        manager.notifyV1Activity(reason: .userAction, onlyFromSleep: false, refreshActiveBurst: true)
        if let route = await waitForFileControlRoute(generation: generation),
           fileWakeOwner == nil || fileWakeOwner == route,
           let token = wifiDropServer.ensureBleSessionToken() {
            let direct = manager.supportsDirectBluetoothDrop(route: route)
            if direct {
                bleDropTunnel.disconnectActiveTunnel()
                manager.stopDirectBluetoothDrop()
            }
            if await manager.sendBluetoothDropWake(token: token, route: route),
               !Task.isCancelled, generation == watchWakeGeneration {
                fileWakeOwner = route
                if await bleDropTunnel.waitForConnectedPeer(timeoutSeconds: 12, requiredDirect: direct) != nil,
                   generation == watchWakeGeneration, manager.fileControlRoute == route, !Task.isCancelled {
                    await watchOperation {
                        try await configureWatch(at: LDropBleConstants.bleBaseURL, token: token, pin: nil,
                                                 transport: BleWatchHttpTransport(tunnel: bleDropTunnel), expectedRoute: route)
                    }
                    if generation == watchWakeGeneration, watchClient?.baseURL == LDropBleConstants.bleBaseURL {
                        return true
                    }
                }
            }
        }

        guard generation == watchWakeGeneration else { return false }
        let diagnostic = watchBrowserDiagnostic ?? unavailable
        endWatchWiFiSession(stopServer: false)
        if !Task.isCancelled {
            watchBrowserDiagnostic = diagnostic
            wifiDropDiagnostic = diagnostic
            watchBleWakeStatus = diagnostic.title
        }
        return false
    }

    private func startDropIdleTimer(generation: UUID) {
        dropIdleTask?.cancel()
        lastDropActivity = ProcessInfo.processInfo.systemUptime
        dropIdleTask = Task { [weak self] in
            var delay: TimeInterval = 45
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
                guard !Task.isCancelled, let self, self.watchWakeGeneration == generation else { return }
                let remaining = 45 - (ProcessInfo.processInfo.systemUptime - self.lastDropActivity)
                if remaining <= 0, self.canAutoSleepWatchWiFi {
                    self.sleepWatchWiFiDrop(stopServer: true)
                    return
                }
                delay = max(1, remaining)
            }
        }
    }

    private var canAutoSleepWatchWiFi: Bool {
        #if DRIVE_EXTENSIONS
        if bluetoothOutboxTask != nil || ProcessInfo.processInfo.systemUptime < filesHandoffUntil { return false }
        #endif
        return !isWatchBrowserPresented && !watchBrowserLoading && !watchBleWakeInProgress &&
        !watchTransferIsActive && !contactsUploadInProgress && !remindersUploadInProgress &&
        sharedQueueTask == nil && !wifiDropIsPreparingFile &&
        !wifiDropSnapshot.transfers.contains { $0.status == .pendingApproval }
    }

    private func scheduleAutoSleepAfterTransfer() {
        guard !isWatchBrowserPresented, incomingShareQueueCount == 0, !watchTransferIsActive,
              !watchWiFiSleepRequested, watchClient != nil || wifiDropSnapshot.isRunning else { return }
        autoSleepAfterTransferTask?.cancel()
        let generation = watchWakeGeneration
        autoSleepAfterTransferTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            guard !Task.isCancelled, let self, self.watchWakeGeneration == generation,
                  self.incomingShareQueueCount == 0, self.canAutoSleepWatchWiFi else { return }
            self.sleepWatchWiFiDrop(stopServer: true)
        }
    }

    private func uploadContactDelta(_ data: Data, batchId: String, manual: Bool) async throws -> ContactDeltaAck {
        guard manual || !userRequestedStop else { throw WatchFSError.invalidEndpoint }
        contactsUploadInProgress = true
        defer {
            contactsUploadInProgress = false
            scheduleAutoSleepAfterTransfer()
        }
        guard await waitForWatchOperation(), await wakeWatchWiFiDrop(),
              !disconnectWatchAfterOperation, let client = watchClient else { throw WatchFSError.invalidEndpoint }
        return try await client.uploadContactDelta(data, batchId: batchId) { [weak self] in
            guard let self else { throw WatchFSError.invalidEndpoint }
            try await self.checkWatchDeltaUpload(to: client, manual: manual)
        }
    }

    private func uploadReminderDelta(_ data: Data, batchId: String, manual: Bool) async throws -> ReminderDeltaAck {
        guard manual || !userRequestedStop else { throw WatchFSError.invalidEndpoint }
        remindersUploadInProgress = true
        defer {
            remindersUploadInProgress = false
            scheduleAutoSleepAfterTransfer()
        }
        guard await waitForWatchOperation(), await wakeWatchWiFiDrop(),
              !disconnectWatchAfterOperation, let client = watchClient else { throw WatchFSError.invalidEndpoint }
        return try await client.uploadReminderDelta(data, batchId: batchId) { [weak self] in
            guard let self else { throw WatchFSError.invalidEndpoint }
            try await self.checkWatchDeltaUpload(to: client, manual: manual)
        }
    }

    private func checkWatchDeltaUpload(to client: WatchFileManagerClient, manual: Bool) throws {
        guard watchClient === client, !disconnectWatchAfterOperation, !watchWiFiSleepRequested else {
            throw WatchFSError.invalidEndpoint
        }
        if !manual, contactsCallMonitor.hasActiveCall { throw ContactSyncDeferredForCall() }
    }

    public func handleIncomingSharedURL(_ url: URL) {
        if quietModeBridge.handleShortcutURL(url) { return }
        if url.scheme?.lowercased() == "loxisdrop", url.host?.lowercased() == "health-export" {
            Task { @MainActor in
                _ = try? await ExportLoxisHealthIntent.performExport()
            }
            return
        }
        guard let source = sharedFileURL(from: url) else {
            if url.scheme?.lowercased() == "loxisdrop" { incomingShareStatus = LoxisL10n.tr("share.error.open_shared") }
            return
        }
        let key = source.standardizedFileURL
        let now = ProcessInfo.processInfo.systemUptime
        recentSharedURLs = recentSharedURLs.filter { now - $0.value < 1.5 }
        guard recentSharedURLs[key] == nil else { return }
        recentSharedURLs[key] = now
        do {
            try enqueueSharedItem(from: source, fileName: source.lastPathComponent, removeInboxCopy: true)
            processPendingSharedQueue()
        } catch {
            incomingShareStatus = watchUploadError(error)
        }
    }

    public func handleNotificationResponse(actionIdentifier: String, userInfo: [AnyHashable: Any]) {
        watchNotificationBridge.handleNotificationAction(identifier: actionIdentifier, userInfo: userInfo)
    }

    public func sendPickedItems(urlsAndNames: [(url: URL, fileName: String)]) {
        for item in urlsAndNames {
            do { try enqueueSharedItem(from: item.url, fileName: item.fileName) }
            catch { incomingShareStatus = watchUploadError(error) }
        }
        processPendingSharedQueue()
    }

    public func uploadPickedItemsToWatch(urlsAndNames: [(url: URL, fileName: String)], dirPath: String) {
        guard watchClient != nil, !disconnectWatchAfterOperation, !watchPathIsReadOnly(dirPath) else { return }
        let destination = (connection: watchConnectionID, path: dirPath)
        for item in urlsAndNames {
            do { try enqueueSharedItem(from: item.url, fileName: item.fileName, destination: destination) }
            catch { watchBrowserError = watchUploadError(error) }
        }
        processPendingSharedQueue()
    }

    private func sharedFileURL(from url: URL) -> URL? {
        if url.isFileURL { return url }
        guard url.scheme?.lowercased() == "loxisdrop",
              let file = URLComponents(url: url, resolvingAgainstBaseURL: false)?
                .queryItems?.first(where: { $0.name == "file" })?.value else { return nil }
        if file.hasPrefix("/") { return URL(fileURLWithPath: file) }
        guard let source = URL(string: file), source.isFileURL else { return nil }
        return source
    }

    private func enqueueSharedItem(from source: URL, fileName: String, removeInboxCopy: Bool = false,
                                   destination: (connection: UUID, path: String)? = nil) throws {
        let id = UUID().uuidString.lowercased()
        let staged = watchUploadStaging.appendingPathComponent(id)
        try WatchUploadStaging.copy(from: source, to: staged, removeInboxCopy: removeInboxCopy)
        pendingSharedItems.append(SharedItem(id: id, url: staged,
                                             fileName: WiFiDropFileSanitizer.sanitize(fileName),
                                             destination: destination))
        incomingShareQueueCount = pendingSharedItems.count
    }

    public var canRetryIncomingShares: Bool {
        #if DRIVE_EXTENSIONS
        if bluetoothOutboxHasItems && bluetoothOutboxTask == nil { return true }
        #endif
        return sharedQueueTask == nil && !pendingSharedItems.isEmpty
    }

    public func processPendingSharedQueue() {
        #if DRIVE_EXTENSIONS
        if pendingSharedItems.isEmpty { processBluetoothOutbox(); return }
        #endif
        guard sharedQueueTask == nil && !pendingSharedItems.isEmpty else { return }
        autoSleepAfterTransferTask?.cancel()
        incomingShareStatus = LoxisL10n.tr("share.status.connecting")
        sharedQueueTask = Task { [weak self] in
            guard let self else { return }
            defer {
                self.sharedQueueTask = nil
                self.scheduleAutoSleepAfterTransfer()
            }
            guard !Task.isCancelled else {
                self.incomingShareStatus = LoxisL10n.tr("share.status.paused")
                return
            }
            if !self.userRequestedStop, self.wearProxyManager?.fileControlRoute == nil, !self.isBridgeActive { self.startBridge() }
            guard await self.waitForWatchOperation(), await self.wakeWatchWiFiDrop(),
                  let client = self.watchClient else {
                self.incomingShareStatus = self.watchBleWakeStatus ?? LoxisL10n.tr("share.status.connect_failed")
                return
            }
            var sentFile = false
            while let item = self.pendingSharedItems.first, await self.waitForWatchOperation() {
                guard self.watchClient === client, !self.disconnectWatchAfterOperation else {
                    self.incomingShareStatus = LoxisL10n.tr("share.status.channel_disconnected")
                    return
                }
                if let destination = item.destination, destination.connection != self.watchConnectionID {
                    self.removeSharedItem(item)
                    self.incomingShareStatus = LoxisL10n.tr("share.status.connection_changed")
                    continue
                }
                self.incomingShareStatus = LoxisL10n.tr("share.status.sending_file", item.fileName)
                await self.withCancellableWatchTransfer {
                    guard self.watchClient === client, !self.disconnectWatchAfterOperation else { return }
                    await self.watchOperation {
                        self.clearWatchJob()
                        let update = self.beginWatchTransfer(fileName: item.fileName, direction: .phoneToWatch)
                        do {
                            try await client.uploadFileResumable(fileURL: item.url,
                                dirPath: item.destination?.path ?? self.driveShareFolder,
                                fileName: item.fileName,
                                transferId: item.id, onProgress: update)
                        } catch {
                            self.watchTransferProgress?.failed = true
                            throw error
                        }
                        self.removeSharedItem(item)
                        sentFile = true
                        try? await self.refreshWatchDirectory(using: client)
                    }
                }
                if self.watchTransferProgress?.failed == true {
                    self.incomingShareStatus = self.watchBrowserError ?? LoxisL10n.tr("share.status.send_failed")
                    return
                }
            }
            if !self.pendingSharedItems.isEmpty {
                self.incomingShareStatus = LoxisL10n.tr("share.status.paused")
            } else if sentFile {
                self.incomingShareStatus = nil
            }
        }
    }

    private func removeSharedItem(_ item: SharedItem) {
        pendingSharedItems.removeAll { $0.id == item.id }
        incomingShareQueueCount = pendingSharedItems.count
        try? FileManager.default.removeItem(at: item.url)
    }

    private func waitForWatchOperation() async -> Bool {
        while watchBrowserLoading || activeWatchTransferTask != nil {
            guard !Task.isCancelled else { return false }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        return !Task.isCancelled
    }

    private func watchUploadError(_ error: Error) -> String {
        if let error = error as? WiFiDropOfferError, case .fileTooLarge = error {
            return LoxisL10n.tr("wifidrop.error.file_too_large")
        }
        return LoxisL10n.tr("wifidrop.error.prepare_file")
    }

    public var watchTransferIsActive: Bool {
        if driveQueue.isRunning { return true }
        if wifiDropSnapshot.transfers.contains(where: { $0.status == .transferring || $0.status == .accepted }) {
            return true
        }
        return watchBrowserLoading && watchTransferProgress?.verified == false && watchTransferProgress?.failed == false
    }

    // The remembered watch name does not imply a session on the selected route.
    var hasSelectedFileSession: Bool {
        watchClient != nil && watchTransferDestination?.mode == lDropTransportMode
            && !disconnectWatchAfterOperation && !watchWiFiSleepRequested
    }

    // The transfer layer also allows an authenticated retry after the route sleeps.
    var canOfferFileRetry: Bool { watchCanRetryTransfer }
    public var watchCanRetryTransfer: Bool {
        guard let job = watchJob, watchTransferProgress?.failed == true,
              !userRequestedStop, lDropTransportMode == job.destination.mode else { return false }
        if let current = watchTransferDestination { return job.destination.permits(current) }
        return job.destination.authenticatedPeer != nil
    }

    // Dismissing the in-app browser is not an explicit Disconnect. Give Files a
    // bounded handoff window instead of revoking its authenticated session immediately.
    func watchBrowserDidClose() {
        isWatchBrowserPresented = false
        #if DRIVE_EXTENSIONS
        if let client = watchClient, client.baseURL != LDropBleConstants.bleBaseURL,
           driveDeviceId != nil, !watchWiFiSleepRequested, !userRequestedStop {
            filesHandoffUntil = ProcessInfo.processInfo.systemUptime + 120
            startDropIdleTimer(generation: watchWakeGeneration)
            return
        }
        #endif
        if !watchTransferIsActive { sleepWatchWiFiDrop(stopServer: true) }
    }

    #if DRIVE_EXTENSIONS
    private func refreshFilesSessionFromHost() {
        guard let client = watchClient, let deviceID = driveDeviceId,
              client.baseURL != LDropBleConstants.bleBaseURL,
              !watchWiFiSleepRequested, !userRequestedStop else { return }
        let generation = watchWakeGeneration
        Task { [weak self] in
            guard let self else { return }
            do {
                // Confirm the public peer identity BEFORE the authenticated request.
                let info = try await client.fetchInfo()
                guard info.requiresAuth, info.driveDeviceId == deviceID,
                      self.watchClient === client, generation == self.watchWakeGeneration,
                      !self.disconnectWatchAfterOperation, !self.watchWiFiSleepRequested else { return }
                _ = try await client.fetchContainers()
                let token = await client.driveSessionToken()
                guard let token, !token.isEmpty, self.watchClient === client,
                      generation == self.watchWakeGeneration, !self.disconnectWatchAfterOperation,
                      self.driveDeviceId == deviceID, !self.watchWiFiSleepRequested,
                      !self.userRequestedStop else { return }
                DriveExtensionSession.publish(baseURL: client.baseURL, token: token, deviceID: deviceID)
            } catch {
                // A transient network error does not create, renew or disclose credentials.
                self.appendLog("L Drop: Files session was not renewed.")
            }
        }
    }

    private func observeShareOutbox() {
        guard outboxObserver == nil else { return }
        guard let source = try? DriveBluetoothOutbox.observeEnqueues({ [weak self] in
            Task { @MainActor in
                guard let self, !self.userRequestedStop else { return }
                if self.bluetoothOutboxTask != nil { self.outboxSignalWhileBusy = true }
                else { self.processBluetoothOutbox() }
            }
        }) else { return }
        outboxObserver = AnyCancellable { source.cancel() }
    }

    /// The extension stages user-selected files. Only the host owns the paired BLE
    /// connection. Never send queued items over another transport or to a new watch.
    private func processBluetoothOutbox() {
        guard bluetoothOutboxTask == nil, !userRequestedStop else { return }
        outboxSignalWhileBusy = false
        bluetoothOutboxTask = Task { @MainActor [weak self] in
            guard let self else { return }
            var attemptedTransfer = false
            var continueNextRoute = false
            var budget: UIBackgroundTaskIdentifier = .invalid
            func endBudget() {
                guard budget != .invalid else { return }
                UIApplication.shared.endBackgroundTask(budget)
                budget = .invalid
            }
            defer {
                endBudget()
                self.outboxExpectedDeviceID = nil
                self.bluetoothOutboxTask = nil
                if attemptedTransfer && !continueNextRoute { self.scheduleAutoSleepAfterTransfer() }
                if continueNextRoute || self.outboxSignalWhileBusy { self.processBluetoothOutbox() }
            }
            do {
                let items = try DriveBluetoothOutbox.pending()
                self.bluetoothOutboxHasItems = !items.isEmpty
                guard let first = items.first, DriveBluetoothOutbox.isCurrent(first) else { return }
                let wanted: LDropTransportMode = first.transport == .wifi ? .wifiFast : .bluetoothPowerSaving
                let routeName = first.transport == .wifi ? "Wi-Fi" : "Bluetooth"
                guard self.sharedQueueTask == nil, self.canSwitchTransportForWatchWake,
                      !self.watchTransferIsActive else {
                    self.incomingShareStatus = "\(routeName) files queued. Finish the current transfer, then retry."
                    return
                }
                if let connectedID = self.driveDeviceId,
                   first.deviceID != connectedID {
                    self.incomingShareStatus = "Files are waiting for the original watch."
                    return
                }
                if first.transport == .bluetooth, self.wearProxyManager?.fileControlRoute == nil {
                    self.incomingShareStatus = "Bluetooth files queued. Connect your watch in Loxis, then retry."
                    return
                }
                // Both Files and other apps can be using an active Wi-Fi connection
                // without an in-process transfer task. Do not silently tear it down.
                if wanted == .bluetoothPowerSaving, self.lDropTransportMode != wanted && self.watchClient != nil {
                    self.incomingShareStatus = "Bluetooth files queued. Select Bluetooth in L Drop, then retry."
                    return
                }
                if wanted == .wifiFast, WiFiFileTransferServer.localWiFiIPv4() == nil {
                    self.incomingShareStatus = "Wi-Fi files queued. Connect both devices to the same Wi-Fi, then retry."
                    return
                }
                // File events cannot launch a suspended/terminated app. When iOS
                // does schedule the paired host, never start a new radio session
                // or permission prompt from an unconnected background state.
                if UIApplication.shared.applicationState != .active {
                    guard self.isBridgeActive, !self.userRequestedStop else { return }
                    if wanted == .bluetoothPowerSaving {
                        guard self.wearProxyManager?.fileControlRoute != nil else { return }
                    } else {
                        guard self.watchClient != nil, self.lDropTransportMode == .wifiFast else { return }
                    }
                }
                if self.lDropTransportMode != wanted {
                    guard !self.isWatchBrowserPresented, self.adoptWatchRequestedTransport(wanted) else {
                        self.incomingShareStatus = "Close the watch browser to start the queued \(routeName) transfer."
                        return
                    }
                }
                budget = UIApplication.shared.beginBackgroundTask(withName: "L Drop transfer") { [weak self] in
                    guard let self, budget != .invalid else { return }
                    self.bluetoothOutboxTask?.cancel()
                    if let owner = self.outboxTransferID, self.watchTransferProgress?.id == owner {
                        self.activeWatchTransferTask?.cancel()
                    }
                    endBudget()
                }
                guard UIApplication.shared.applicationState == .active || budget != .invalid else { return }
                self.outboxExpectedDeviceID = first.deviceID
                attemptedTransfer = true
                guard !Task.isCancelled, await self.wakeWatchWiFiDrop(),
                      let client = self.watchClient,
                      (client.baseURL == LDropBleConstants.bleBaseURL) == (wanted == .bluetoothPowerSaving),
                      let peer = self.driveDeviceId, peer == first.deviceID,
                      UUID(uuidString: peer) != nil else {
                    self.incomingShareStatus = self.watchBrowserDiagnostic?.hint ?? "\(routeName) files queued. Connect the original watch and retry."
                    return
                }
                if wanted == .wifiFast {
                    // Re-check public identity on the newly awake LAN peer before
                    // sending an authenticated request or any user file.
                    let identity = try await client.fetchInfo()
                    guard identity.requiresAuth, identity.driveDeviceId == first.deviceID,
                          self.watchClient === client, DriveBluetoothOutbox.isCurrent(first) else {
                        self.incomingShareStatus = "Cannot verify the original watch. Files remain queued."
                        return
                    }
                    _ = try await client.fetchContainers()
                }
                guard let token = await client.driveSessionToken(), !token.isEmpty,
                      self.watchClient === client, !self.userRequestedStop else { return }
                for item in items.prefix(while: { $0.transport == first.transport && $0.deviceID == peer }) {
                    guard !Task.isCancelled, !self.userRequestedStop,
                          self.watchClient === client, self.driveDeviceId == peer,
                          self.lDropTransportMode == wanted, DriveBluetoothOutbox.isCurrent(item),
                          !self.watchTransferIsActive, !self.disconnectWatchAfterOperation else { return }
                    var delivered = false
                    self.incomingShareStatus = LoxisL10n.tr("share.status.sending_file", item.name)
                    await self.withCancellableWatchTransfer {
                        await self.watchOperation {
                            guard !Task.isCancelled, self.watchClient === client,
                                  self.driveDeviceId == item.deviceID, self.lDropTransportMode == wanted,
                                  DriveBluetoothOutbox.isCurrent(item) else { throw CancellationError() }
                            self.clearWatchJob()
                            let progress = self.beginWatchTransfer(fileName: item.name, direction: .phoneToWatch)
                            self.outboxTransferID = self.watchTransferProgress?.id
                            self.outboxDeliveryReceipt = nil
                            do {
                                try await client.uploadFileResumable(fileURL: item.url, dirPath: item.destination,
                                    fileName: item.name, transferId: item.id, onProgress: progress)
                                guard !Task.isCancelled, self.watchClient === client,
                                      self.driveDeviceId == item.deviceID else { throw CancellationError() }
                                try DriveBluetoothOutbox.finish(item)
                                if let result = self.watchTransferProgress, result.id == self.outboxTransferID,
                                   result.verified, !result.failed {
                                    self.outboxDeliveryReceipt = result
                                }
                                delivered = true
                            } catch {
                                self.watchTransferProgress?.failed = true
                                throw error
                            }
                        }
                    }
                    guard delivered else {
                        self.incomingShareStatus = self.watchBrowserError ?? "\(routeName) transfer paused. Retry in Loxis."
                        return
                    }
                }
                let remaining = try DriveBluetoothOutbox.pending()
                self.bluetoothOutboxHasItems = !remaining.isEmpty
                continueNextRoute = remaining.first.map { $0.transport != first.transport && $0.deviceID == peer } ?? false
                self.incomingShareStatus = self.bluetoothOutboxHasItems
                    ? "Files are waiting for their original watch." : nil
            } catch DriveBluetoothOutbox.Failure.notConfigured {
                // A first launch has no shared outbox yet; do not show a false transfer error.
                if self.bluetoothOutboxHasItems { self.incomingShareStatus = "Reconnect your watch to retry sharing." }
            } catch {
                if self.bluetoothOutboxHasItems { self.incomingShareStatus = "Could not complete the queued transfer. Open L Drop and retry." }
            }
        }
    }
    #endif

    public func sleepWatchWiFiDrop(stopServer: Bool = false) {
        guard !watchTransferIsActive else { return }
        endWatchWiFiSession(stopServer: stopServer)
    }

    private func endWatchWiFiSession(stopServer: Bool, notifyWatch: Bool = true) {
        bleDropTunnel.disconnectActiveTunnel()
        wearProxyManager?.stopDirectBluetoothDrop()
        dropIdleTask?.cancel()
        dropIdleTask = nil
        autoSleepAfterTransferTask?.cancel()
        autoSleepAfterTransferTask = nil
        if notifyWatch, let owner = fileWakeOwner {
            wearProxyManager?.sendWiFiDropControlPayload(WiFiDropBleSignal.sleepPayload, to: owner)
        }
        fileWakeOwner = nil
        watchWakeGeneration = UUID()
        watchWiFiSleepRequested = notifyWatch
        watchBleWakeInProgress = false
        pendingWatchRegistration = nil
        if watchBrowserLoading { disconnectWatchAfterOperation = true }
        else { disconnectWatch(preserveFiles: true) }
        watchBleWakeStatus = LoxisL10n.tr(lDropTransportMode == .bluetoothPowerSaving ? "ble.drop.off" : "wifi.wake.off")
        if stopServer {
            wifiDropFileError = nil
            wifiDropDiagnostic = nil
            wifiDropServer.stop()
        } else {
            wifiDropServer.stopBleSessionIfNoWifiListener()
        }
    }

    public func approveWiFiDropPair(_ id: String) { wifiDropServer.approvePairRequest(id) }
    public func declineWiFiDropPair(_ id: String) { wifiDropServer.declinePairRequest(id) }
    public func approveWiFiDropTransfer(_ id: String) { wifiDropServer.approveIncomingTransfer(id) }
    public func declineWiFiDropTransfer(_ id: String) { wifiDropServer.declineIncomingTransfer(id) }
    public func cancelWiFiDropTransfer(_ id: String) { wifiDropServer.cancelTransfer(id) }
    public func refreshWiFiDropFiles() { wifiDropServer.refreshReceivedFiles() }

    private enum PhotoMedia: Sendable {
        case image, video

        init?(url: URL) {
            switch url.pathExtension.lowercased() {
            case "png", "jpg", "jpeg", "heic", "heif", "webp", "gif", "bmp", "tif", "tiff": self = .image
            case "mp4", "mov", "m4v": self = .video
            default: return nil
            }
        }
    }

    public static func canSaveFileToPhotos(url: URL) -> Bool { PhotoMedia(url: url) != nil }

    public func saveFileToPhotos(url: URL) async -> Bool {
        if watchTransferProgress?.savedURL == url, watchTransferProgress?.savedToPhotos == true { return true }
        if let task = photoSaveTasks[url] { return await task.value }
        let task = Task { await saveMediaToPhotoLibraryIfApplicable(url: url) }
        photoSaveTasks[url] = task
        let didSave = await task.value
        photoSaveTasks[url] = nil
        if watchTransferProgress?.savedURL == url { watchTransferProgress?.savedToPhotos = didSave }
        return didSave
    }

    private func saveMediaToPhotoLibraryIfApplicable(url: URL) async -> Bool {
        guard let media = PhotoMedia(url: url) else { return false }
        let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard status == .authorized || status == .limited else { return false }
        let created = OSAllocatedUnfairLock(initialState: false)
        do {
            try await PHPhotoLibrary.shared().performChanges {
                let request: PHAssetChangeRequest?
                switch media {
                case .image: request = PHAssetChangeRequest.creationRequestForAssetFromImage(atFileURL: url)
                case .video: request = PHAssetChangeRequest.creationRequestForAssetFromVideo(atFileURL: url)
                }
                created.withLock { $0 = request != nil }
            }
            guard created.withLock({ $0 }) else { return false }
            appendLog("📸 Saved to Photos: \(WiFiDropFileSanitizer.sanitize(url.lastPathComponent))")
            return true
        } catch {
            return false
        }
    }

    private func receiveWiFiDropSnapshot(_ snapshot: WiFiDropServerSnapshot) {
        let previousPeer = wifiDropSnapshot.connectedWatch
        wifiDropSnapshot = snapshot
        if let serverDiag = BridgeDiagnosticMapper.mapWiFiDropServerError(snapshot.errorMessage) {
            wifiDropDiagnostic = serverDiag
        }
        if lDropTransportMode == .wifiFast, snapshot.connectedWatch != previousPeer, !watchWiFiSleepRequested {
            pendingWatchRegistration = snapshot.connectedWatch
            connectPendingWatch()
        }
    }

    private func connectPendingWatch() {
        guard !watchBrowserLoading, let peer = pendingWatchRegistration else { return }
        pendingWatchRegistration = nil
        let generation = watchWakeGeneration
        Task {
            guard generation == watchWakeGeneration, !watchWiFiSleepRequested,
                  wifiDropSnapshot.connectedWatch == peer else { return }
            await connectToRegisteredWatch(peer)
        }
    }

    public func connectToRegisteredWatch(_ peer: WiFiDropWatchPeer) async {
        guard lDropTransportMode == .wifiFast else { return }
        await watchOperation {
            let url = try WatchFileManagerClient.endpointURL(host: peer.host, port: peer.port)
            try await configureWatch(at: url, token: peer.token, pin: nil, requireAuthenticated: true)
        }
    }

    public func connectToWatch(host: String, port: Int, pin: String) async {
        guard lDropTransportMode == .wifiFast else { return }
        await watchOperation {
            let url = try WatchFileManagerClient.endpointURL(host: host, port: port)
            try await configureWatch(at: url, token: nil, pin: pin)
        }
    }

    public func connectToDiscoveredWatch(_ discovery: WiFiDropDiscoveredWatch, pin: String = "") async {
        guard lDropTransportMode == .wifiFast else { return }
        await watchOperation {
            let url = try await WatchFileManagerClient.resolve(discovery.endpoint)
            let peer = wifiDropSnapshot.connectedWatch
            let registeredURL = peer.flatMap { try? WatchFileManagerClient.endpointURL(host: $0.host, port: $0.port) }
            let token = registeredURL == url ? peer?.token : nil
            try await configureWatch(at: url, token: token, pin: pin)
        }
    }

    private func configureWatch(at url: URL, token: String?, pin: String?,
                                transport: (any WatchHttpTransport)? = nil, expectedRoute: FileControlRoute? = nil,
                                requireAuthenticated: Bool = false) async throws {
        let generation = watchWakeGeneration
        let isBluetooth = url == LDropBleConstants.bleBaseURL
        let client = WatchFileManagerClient(baseURL: url, token: token, transport: transport ?? WatchURLSessionTransport(),
                                            maxChunkSize: isBluetooth ? LDropBleConstants.chunkSize : WiFiDropProtocol.maxChunkSize)
        #if DRIVE_EXTENSIONS
        let expectedAtStart = outboxExpectedDeviceID
        #endif
        let info = try await client.fetchInfo()
        guard !Task.isCancelled, generation == watchWakeGeneration,
              expectedRoute == nil || wearProxyManager?.fileControlRoute == expectedRoute else { throw CancellationError() }
        if requireAuthenticated || expectedRoute != nil {
            guard info.requiresAuth, token?.isEmpty == false else { throw WatchFSError.unauthorized }
        }
        #if DRIVE_EXTENSIONS
        if let expected = outboxExpectedDeviceID ?? expectedAtStart {
            guard info.requiresAuth, info.driveDeviceId == expected else { throw WatchFSError.unauthorized }
        }
        #endif
        if info.requiresAuth, token == nil {
            let pairing = try await client.pair(pin: pin ?? "", deviceName: UIDevice.current.name)
            guard pairing.status == "approved", pairing.token != nil, pairing.error == nil else {
                throw WatchFSError.pairingRejected(remainingAttempts: pairing.remainingAttempts)
            }
        }
        let containers = try await client.fetchContainers()
        let first = info.hasAllFilesAccess ? containers.first { $0.id == "all" && $0.exists } : nil
        let fallback = containers.first { $0.id == "loxisdrop" && $0.exists }
        let path = (first ?? fallback)?.path ?? ""
        let listing = try await client.listDirectory(path: path)
        let authenticated = await client.hasAuthenticatedSession()
        #if DRIVE_EXTENSIONS
        let sessionToken = await client.driveSessionToken()
        if let expected = outboxExpectedDeviceID ?? expectedAtStart {
            guard info.requiresAuth, info.driveDeviceId == expected else { throw WatchFSError.unauthorized }
        }
        #endif
        guard !Task.isCancelled, generation == watchWakeGeneration,
              expectedRoute == nil || wearProxyManager?.fileControlRoute == expectedRoute else { throw CancellationError() }
        let destination = WatchTransferDestination(connection: UUID(),
            mode: isBluetooth ? .bluetoothPowerSaving : .wifiFast,
            authenticatedPeer: info.requiresAuth && authenticated
                ? info.driveDeviceId.flatMap(UUID.init(uuidString:)) : nil)
        if let watchJob, !watchJob.destination.permits(destination) {
            clearWatchJob()
            watchTransferProgress = nil
        } else if watchClient?.baseURL != url, watchJob == nil {
            watchTransferProgress = nil
        }
        watchClient = client
        driveDeviceId = info.driveDeviceId
        #if DRIVE_EXTENSIONS
        if info.requiresAuth, let id = info.driveDeviceId, UUID(uuidString: id) != nil,
           let sessionToken, !sessionToken.isEmpty {
            DriveBluetoothOutbox.remember(deviceID: id, name: info.deviceName)
        }
        filesBluetoothGeneration = nil
        if info.requiresAuth, let id = info.driveDeviceId.flatMap(UUID.init(uuidString:)), let sessionToken, !sessionToken.isEmpty {
            DriveBluetoothFiles.observePeer(id)
            if isBluetooth {
                let binding = UUID()
                filesBluetoothGeneration = binding
                DriveBluetoothFiles.begin(watch: id, generation: binding,
                                         all: first != nil, drop: fallback != nil)
            }
        } else { DriveBluetoothFiles.forget() }
        if isBluetooth { DriveExtensionSession.clear() }
        else { DriveExtensionSession.publish(baseURL: url, token: sessionToken, deviceID: info.driveDeviceId) }
        #endif
        watchWiFiSleepRequested = false
        watchBleWakeStatus = LoxisL10n.tr(isBluetooth ? "ble.drop.active" : "wifi.wake.active")
        startDropIdleTimer(generation: watchWakeGeneration)
        watchTransferDestination = destination
        watchConnectionID = destination.connection
        watchDeviceName = info.deviceName
        watchEndpointText = isBluetooth ? LoxisL10n.tr("ble.drop.endpoint") : "\(url.host ?? ""):\(url.port ?? 80)"
        watchContainers = containers
        applyWatchDirectory(listing, source: client)
        #if DRIVE_EXTENSIONS
        if isBluetooth {
            Task { @MainActor [weak self] in self?.processBluetoothOutbox() }
        }
        #endif
    }

    public func disconnectWatch() { disconnectWatch(preserveFiles: false) }

    private func disconnectWatch(preserveFiles: Bool) {
        guard !watchBrowserLoading else { return }
        watchClient = nil
        watchTransferDestination = nil
        driveDeviceId = nil
        #if DRIVE_EXTENSIONS
        filesHandoffUntil = 0
        filesBluetoothGeneration = nil
        if !preserveFiles { DriveBluetoothFiles.forget() }
        DriveExtensionSession.clear()
        #endif
        watchConnectionID = UUID()
        watchDeviceName = nil
        watchEndpointText = ""
        watchStorageSummary = nil
        watchHasAllFiles = false
        watchContainers = []
        watchItems = []
        watchCurrentPath = ""
        watchParentPath = nil
        watchBrowserError = nil
        watchBrowserDiagnostic = nil
        if !watchWiFiSleepRequested { watchBleWakeStatus = nil }
    }

    public func loadWatchContainers() async {
        guard let client = watchClient else { return }
        await watchOperation { watchContainers = try await client.fetchContainers() }
    }

    public func refreshWatchDirectory() async {
        guard let client = watchClient else { return }
        await watchOperation { try await refreshWatchDirectory(using: client) }
    }

    public func browseWatchDirectory(path: String) async {
        guard let client = watchClient else { return }
        await watchOperation { applyWatchDirectory(try await client.listDirectory(path: path), source: client) }
    }

    private func refreshWatchDirectory(using client: WatchFileManagerClient) async throws {
        applyWatchDirectory(try await client.listDirectory(path: watchCurrentPath), source: client)
        watchContainers = try await client.fetchContainers()
    }

    private func applyWatchDirectory(_ listing: WatchFSListResponse, source client: WatchFileManagerClient) {
        guard watchClient === client, !userRequestedStop, !disconnectWatchAfterOperation else { return }
        #if DRIVE_EXTENSIONS
        if client.baseURL == LDropBleConstants.bleBaseURL, let generation = filesBluetoothGeneration {
            DriveBluetoothFiles.capture(listing, generation: generation)
        }
        #endif
        watchCurrentPath = listing.path
        watchParentPath = listing.parentPath
        watchHasAllFiles = listing.hasAllFilesAccess
        watchStorageSummary = WatchStorageSummary(freeBytes: listing.storageFreeBytes, totalBytes: listing.storageTotalBytes)
        watchItems = listing.items
    }

    public var watchCurrentContainerIsReadOnly: Bool { watchPathIsReadOnly(watchCurrentPath) }

    private func watchPathIsReadOnly(_ path: String) -> Bool {
        watchContainers.contains { container in
            container.readOnly == true && (path == container.path || path.hasPrefix(container.path + "/"))
        }
    }

    public func renameWatchItem(item: WatchFSItem, newName: String) async {
        guard !watchPathIsReadOnly(item.path), let client = watchClient else { return }
        await watchOperation {
            _ = try await client.renameItem(path: item.path, newName: newName)
            try await refreshWatchDirectory(using: client)
        }
    }

    public func createWatchFolder(parentPath: String, name: String) async {
        guard !watchPathIsReadOnly(parentPath), let client = watchClient else { return }
        await watchOperation {
            try await client.createDirectory(path: parentPath, name: name)
            try await refreshWatchDirectory(using: client)
        }
    }

    public func deleteWatchItem(item: WatchFSItem) async {
        guard !watchPathIsReadOnly(item.path), let client = watchClient else { return }
        await watchOperation {
            try await client.deleteItem(path: item.path)
            try await refreshWatchDirectory(using: client)
        }
    }

    public func openWatchItem(item: WatchFSItem) async {
        guard let client = watchClient else { return }
        await watchOperation { try await client.openOnWatch(path: item.path) }
    }

    func watchDestinationListing(path: String, connection: UUID) async throws -> WatchFSListResponse {
        let client = try watchFileActionClient(connection: connection)
        guard !watchPathIsReadOnly(path) else { throw WatchFSError.unauthorized }
        return try await client.listDirectory(path: path)
    }

    func readWatchText(item: WatchFSItem, connection: UUID) async throws -> (text: String, sha256: String) {
        let client = try watchFileActionClient(connection: connection)
        let file = try await performWatchOperation { try await client.readTextFile(path: item.path) }
        guard watchConnectionID == connection else { throw WatchFSError.unauthorized }
        return file
    }

    func saveWatchText(item: WatchFSItem, connection: UUID, text: String, sha256: String) async throws {
        let client = try watchFileActionClient(connection: connection)
        guard !watchPathIsReadOnly(item.path) else { throw WatchFSError.unauthorized }
        try await performWatchOperation {
            try await client.replaceTextFile(path: item.path, text: text, expectedSHA256: sha256)
            if let listing = try? await client.listDirectory(path: watchCurrentPath) {
                applyWatchDirectory(listing, source: client)
            }
        }
    }

    func requestWatchLoxisUpdate(item: WatchFSItem, connection: UUID) async throws {
        let client = try watchFileActionClient(connection: connection)
        try await performWatchOperation { try await client.requestLoxisUpdate(path: item.path) }
    }

    func watchFileActionClient(connection: UUID) throws -> WatchFileManagerClient {
        guard connection == watchConnectionID, let watchClient else { throw WatchFSError.unauthorized }
        guard activeWatchTransferTask == nil else { throw WatchFSError.transferInProgress }
        return watchClient
    }

    public func watchThumbnail(path: String) async -> Data? {
        guard let client = watchClient else { return nil }
        let data = try? await client.thumbnail(path: path)
        return watchClient === client ? data : nil
    }

    private func watchOperation(_ operation: () async throws -> Void) async {
        guard !watchBrowserLoading else { return }
        do { try await performWatchOperation(operation) }
        catch {
            if Task.isCancelled {
                watchBrowserError = LoxisL10n.tr("files.transfer_status.cancelled")
                return
            }
            watchBrowserDiagnostic = BridgeDiagnosticMapper.mapWatchFSError(error)
            watchBrowserError = error.localizedDescription
        }
    }

    func performWatchOperation<T>(_ operation: () async throws -> T) async throws -> T {
        guard !watchBrowserLoading else { throw WatchFSError.transferInProgress }
        watchBrowserLoading = true
        watchBrowserError = nil
        watchBrowserDiagnostic = nil
        defer {
            watchBrowserLoading = false
            if disconnectWatchAfterOperation {
                disconnectWatchAfterOperation = false
                disconnectWatch(preserveFiles: true)
            }
            connectPendingWatch()
        }
        return try await operation()
    }

    public func downloadFromWatch(item: WatchFSItem) async {
        guard !item.isDirectory, let client = watchClient, let destination = watchTransferDestination,
              !watchBrowserLoading, activeWatchTransferTask == nil else { return }
        clearWatchJob()
        let job = WatchBrowserJob(destination: destination, source: .download(item),
                                  fileName: WiFiDropFileSanitizer.sanitize(item.name))
        await runWatchTransfer(job, using: client)
    }

    public func uploadToWatch(fileURL: URL, dirPath: String) async {
        await uploadToWatch(fileURL: fileURL, dirPath: dirPath, transferID: UUID().uuidString.lowercased(),
                            fileName: WiFiDropFileSanitizer.sanitize(fileURL.lastPathComponent))
    }

    func downloadLatestWatchAPK(dirPath: String, connection: UUID) async {
        guard connection == watchConnectionID, watchClient != nil, !watchPathIsReadOnly(dirPath),
              activeWatchTransferTask == nil else { return }
        var prepared: URL?
        await watchOperation { prepared = try await WatchReleaseDownloader.prepareLatestAPK() }
        guard let prepared else { return }
        defer { try? FileManager.default.removeItem(at: prepared.deletingLastPathComponent()) }
        guard connection == watchConnectionID, !watchPathIsReadOnly(dirPath), watchClient != nil else {
            watchBrowserError = LoxisL10n.tr("watchfs.error.connection_changed_file")
            return
        }
        await uploadToWatch(fileURL: prepared, dirPath: dirPath)
    }

    private func uploadToWatch(fileURL: URL, dirPath: String, transferID: String, fileName: String) async {
        guard !watchPathIsReadOnly(dirPath), let client = watchClient, let destination = watchTransferDestination,
              !watchBrowserLoading, activeWatchTransferTask == nil else { return }
        clearWatchJob()
        let job = WatchBrowserJob(destination: destination,
                                  source: .upload(fileURL, dirPath, transferID), fileName: fileName)
        await runWatchTransfer(job, using: client)
    }

    public func retryWatchTransfer() async {
        guard let job = watchJob, watchCanRetryTransfer, !wifiDropIsPreparingFile,
              !watchBrowserLoading, activeWatchTransferTask == nil else { return }
        if watchClient == nil {
            // Only the original transport may wake, and no file goes out until a
            // new authenticated session is bound to the original watch.
            guard job.destination.authenticatedPeer != nil, await wakeWatchWiFiDrop() else {
                wifiDropDiagnostic = watchBrowserDiagnostic
                wifiDropFileError = watchBleWakeStatus ?? LoxisL10n.tr("share.status.connect_failed")
                return
            }
        }
        guard watchJob?.id == job.id, watchCanRetryTransfer, let client = watchClient,
              let current = watchTransferDestination, job.destination.permits(current),
              !disconnectWatchAfterOperation else { return }
        if case .upload(_, let path, _) = job.source, watchPathIsReadOnly(path) { return }
        wifiDropDiagnostic = nil
        wifiDropFileError = nil
        await runWatchTransfer(job, using: client)
        if watchJob?.id == job.id, watchTransferProgress?.failed == true {
            wifiDropDiagnostic = watchBrowserDiagnostic
            wifiDropFileError = watchBrowserError
        }
    }

    public func cancelWatchTransfer() {
        guard let task = activeWatchTransferTask, watchTransferProgress?.verified == false else { return }
        task.cancel()
        watchTransferProgress?.failed = true
    }

    private func withCancellableWatchTransfer(_ operation: @escaping @MainActor () async -> Void) async {
        guard !Task.isCancelled, activeWatchTransferTask == nil, !watchBrowserLoading else { return }
        let task = Task { await operation() }
        activeWatchTransferTask = task
        defer { activeWatchTransferTask = nil }
        await withTaskCancellationHandler {
            await task.value
        } onCancel: {
            task.cancel()
        }
    }

    private func runWatchTransfer(_ job: WatchBrowserJob, using client: WatchFileManagerClient) async {
        var downloadedURL: URL?
        await withCancellableWatchTransfer {
            downloadedURL = await self.performWatchTransfer(job, using: client)
        }
        scheduleAutoSleepAfterTransfer()
        if let downloadedURL { _ = await saveFileToPhotos(url: downloadedURL) }
    }

    private func performWatchTransfer(_ job: WatchBrowserJob, using client: WatchFileManagerClient) async -> URL? {
        guard watchClient === client, !disconnectWatchAfterOperation else { return nil }
        var downloadedURL: URL?
        await watchOperation {
            watchJob = job
            let update = beginWatchTransfer(fileName: job.fileName, direction: job.direction)
            do {
                switch job.source {
                case .download(let item):
                    let destination = URL.documentsDirectory.appendingPathComponent("LoxisDrop", isDirectory: true)
                    let staging = URL.documentsDirectory.appendingPathComponent(".loxiswatch-staging", isDirectory: true)
                    let url = try await client.downloadFileResumable(path: item.path, stagingDir: staging,
                        destinationDir: destination, onProgress: update)
                    #if DRIVE_EXTENSIONS
                    if watchClient === client, !userRequestedStop, !disconnectWatchAfterOperation,
                       client.baseURL == LDropBleConstants.bleBaseURL, let generation = filesBluetoothGeneration {
                        DriveBluetoothFiles.cacheCompletedDownload(item, from: url, generation: generation)
                    }
                    #endif
                    watchTransferProgress?.savedURL = url
                    downloadedURL = url
                    refreshWiFiDropFiles()
                case .upload(let source, let path, let id):
                    let staged = watchUploadStaging.appendingPathComponent(id)
                    if source != staged, !FileManager.default.fileExists(atPath: staged.path) {
                        try await WatchUploadStaging.stage(from: source, to: staged)
                    }
                    try await client.uploadFileResumable(fileURL: staged, dirPath: path, fileName: job.fileName,
                        transferId: id, onProgress: update)
                }
            } catch {
                watchTransferProgress?.failed = true
                logWatchTransfer(job, status: Task.isCancelled ? "cancelled" : "failed")
                if Task.isCancelled, case .upload(let source, _, let id) = job.source,
                   source == watchUploadStaging.appendingPathComponent(id) {
                    clearWatchJob()
                }
                throw error
            }
            logWatchTransfer(job, status: "completed SHA-256=verified")
            clearWatchJob()
            if case .upload = job.source { try await refreshWatchDirectory(using: client) }
        }
        return downloadedURL
    }

    private func beginWatchTransfer(fileName: String, direction: WiFiDropDirection)
        -> @Sendable (WatchFSTransferUpdate) async -> Void {
        watchTransferProgress = WatchBrowserTransfer(fileName: fileName, direction: direction)
        let start = ProcessInfo.processInfo.systemUptime
        return { [weak self] progress in
            await self?.updateWatchTransfer(progress, startedAt: start)
        }
    }

    private func updateWatchTransfer(_ update: WatchFSTransferUpdate, startedAt: TimeInterval) {
        guard var progress = watchTransferProgress, !progress.failed else { return }
        lastDropActivity = ProcessInfo.processInfo.systemUptime
        if progress.totalSize == nil { progress.initialOffset = update.bytesTransferred }
        let initial = progress.initialOffset
        let elapsed = max(0.1, ProcessInfo.processInfo.systemUptime - startedAt)
        progress.bytesPerSecond = Double(update.bytesTransferred - min(initial, update.bytesTransferred)) / elapsed
        progress.bytesTransferred = update.bytesTransferred
        progress.totalSize = update.totalSize
        progress.verified = update.isVerified
        watchTransferProgress = progress
    }

    private func clearWatchJob() {
        if case .upload(_, _, let id)? = watchJob?.source {
            try? FileManager.default.removeItem(at: watchUploadStaging.appendingPathComponent(id))
        }
        watchJob = nil
    }

    private func logWatchTransfer(_ job: WatchBrowserJob, status: String) {
        let size = watchTransferProgress?.totalSize
        let sizeText = size.map { " \($0) B" } ?? ""
        appendLog("Watch File Manager \(job.direction.rawValue) \(job.fileName)\(sizeText) \(status)")
    }

    private func scheduleMetricsUpdate(active: Int, down: Int64, up: Int64) {
        pendingStreams = active
        pendingDown = down
        pendingUp = up

        let now = ProcessInfo.processInfo.systemUptime
        let elapsed = now - lastMetricsPublishTime

        // Flush immediately if at least 0.25s (4 Hz max) has passed or if active stream count changed to 0
        if elapsed >= Self.metricsPublishIntervalSeconds || (active == 0 && activeStreams != 0) {
            metricsThrottleTask?.cancel()
            metricsThrottleTask = nil
            flushPendingMetrics(now: now)
        } else if metricsThrottleTask == nil {
            let delayNs = UInt64(max(0.05, Self.metricsPublishIntervalSeconds - elapsed) * 1_000_000_000)
            metricsThrottleTask = Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: delayNs)
                guard !Task.isCancelled, let self = self else { return }
                self.metricsThrottleTask = nil
                self.flushPendingMetrics(now: ProcessInfo.processInfo.systemUptime)
            }
        }
    }

    private func flushPendingMetrics(now: TimeInterval) {
        lastMetricsPublishTime = now
        var changed = false
        if metricsStore.activeStreams != pendingStreams {
            metricsStore.activeStreams = pendingStreams
            changed = true
        }
        if metricsStore.bytesDown != pendingDown {
            metricsStore.bytesDown = pendingDown
            changed = true
        }
        if metricsStore.bytesUp != pendingUp {
            metricsStore.bytesUp = pendingUp
            changed = true
        }
        if changed {
            syncStatusSnapshot()
        }
    }

    private var watchFocusAutomationRequests: [String: UUID] = [:]

    func applyWatchFocusAutomation(enabled: Bool, sleep: Bool, action: String) async throws {
        let quiet = quietModeBridge
        let command = sleep ? "Sleep" : "Work"
        let requestID = UUID()
        watchFocusAutomationRequests[command] = requestID
        defer {
            if watchFocusAutomationRequests[command] == requestID {
                watchFocusAutomationRequests.removeValue(forKey: command)
            }
        }
        appendLog("Shortcuts: \(command), Enabled=\(enabled), action=\(action), channelReady=\(quiet.focusChannelConnected)")

        if sleep {
            quiet.setSleepPowerSaving(enabled)
        } else {
            quiet.setWorkVibration(enabled)
        }
        if !isBridgeActive && !quiet.focusChannelConnected { restoreBridgeOnLaunch() }
        guard !userRequestedStop, UserDefaults.standard.bool(forKey: Self.bridgeRunningDefaultsKey) else {
            throw WatchFocusAutomationError.bridgeStopped
        }

        var backgroundTask: UIBackgroundTaskIdentifier = .invalid
        var backgroundTimeExpired = false
        func endBackgroundTask() {
            guard backgroundTask != .invalid else { return }
            UIApplication.shared.endBackgroundTask(backgroundTask)
            backgroundTask = .invalid
        }
        backgroundTask = UIApplication.shared.beginBackgroundTask(withName: "Watch Focus") {
            backgroundTimeExpired = true
            endBackgroundTask()
        }
        defer { endBackgroundTask() }

        let deadline = ProcessInfo.processInfo.systemUptime + 20
        while true {
            try Task.checkCancellation()
            guard watchFocusAutomationRequests[command] == requestID else {
                throw WatchFocusAutomationError.superseded
            }
            let supported = sleep ? quiet.sleepSupported : quiet.workSupported
            if quiet.focusChannelConnected && !supported {
                throw WatchFocusAutomationError.unsupported
            }
            if let status = sleep ? quiet.sleepDeliveryStatus : quiet.workDeliveryStatus {
                switch status {
                case .ok:
                    return
                case .busy, .failed, .unavailable:
                    throw WatchFocusAutomationError.unconfirmed
                case .denied:
                    if sleep && !enabled { throw WatchFocusAutomationError.sleepOffDenied }
                    throw WatchFocusAutomationError.denied
                default:
                    throw WatchFocusAutomationError.unconfirmed
                }
            }
            guard !backgroundTimeExpired, !userRequestedStop,
                  ProcessInfo.processInfo.systemUptime < deadline else {
                appendLog("Shortcuts: \(command), no response from Watch")
                throw WatchFocusAutomationError.unconfirmed
            }
            try await Task.sleep(nanoseconds: 200_000_000)
        }
    }

    func restoreBridgeOnLaunch() {
        if UserDefaults.standard.bool(forKey: Self.bridgeRunningDefaultsKey) {
            startBridge()
        }
    }

    public func startBridge() {
        controlsWereReady = controlsReady
        bridgeRequestedActive = true
        UserDefaults.standard.set(true, forKey: Self.bridgeRunningDefaultsKey)
        userRequestedStop = false
        bridgeSessionEpoch &+= 1
        pendingBleTelemetry.resumeAcceptingEvents()
        appendLog("🚀 Starting SysProxy V1 bridge...")
        isScanning = true
        isConnected = false
        isAuthenticated = false
        statusText = LoxisL10n.tr("status.searching_watch")
        wearProxyServiceUnavailable = false
        wearProxyDiscoveredServices = []
        wearProxyBackoffSeconds = 0
        bridgeDiagnostic = nil
        syncStatusSnapshot()
        syncBurstAssertion(bleWake: true)
        syncControlsOnlyStatus()
        wearProxyManager?.start()
    }

    public func stopBridge() {
        if isBridgeActive { lastLinkLoss = .stopped }
        UserDefaults.standard.set(false, forKey: Self.bridgeRunningDefaultsKey)
        userRequestedStop = true
        bridgeRequestedActive = false
        controlsWereReady = false
        assertionGear = nil
        hasV1Traffic = false
        syncBurstAssertion()
        bridgeSessionEpoch &+= 1
        pendingBleTelemetry.stopAndClear()
        metricsThrottleTask?.cancel()
        metricsThrottleTask = nil
        sharedQueueTask?.cancel()
        #if DRIVE_EXTENSIONS
        bluetoothOutboxTask?.cancel()
        DriveBluetoothOutbox.forget()
        DriveBluetoothFiles.forget()
        #endif
        if watchClient != nil || watchBleWakeInProgress || wifiDropSnapshot.isRunning || wifiDropSnapshot.isStarting {
            endWatchWiFiSession(stopServer: true)
        }
        wearProxyManager?.stop()
        keepAlive.stop()

        isScanning = false
        isConnected = false
        isAuthenticated = false
        statusText = LoxisL10n.tr("status.off")

        wearProxyConnected = false
        wearProxyAuthenticated = false
        wearProxyStatus = LoxisL10n.tr("status.off")
        wearProxyPsm = 0
        bleIntervalMs = nil
        bleLatency = nil
        bleEffectiveIntervalMs = nil
        bleTelemetryDetailText = "—"
        adaptivePowerGearText = LoxisL10n.tr("ble.gear.off")
        adaptiveEpochText = "—"
        adaptiveEpochNumber = nil
        lastAppliedAdaptiveObservation = nil
        wearProxyServiceUnavailable = false
        wearProxyDiscoveredServices = []
        wearProxyBackoffSeconds = 0
        bridgeDiagnostic = nil

        metricsStore.activeStreams = 0
        syncStatusSnapshot()
    }

    public func resendWearProxyConfig() {
        wearProxyManager?.retryProxyConfig()
    }

    public func renegotiateWatchCentral15ms() {
        guard isBridgeActive || wearProxyConnected || wearProxyAuthenticated else { return }
        appendLog("⚡ Requesting BLE ACL reset for 15ms with Watch as central (KeepAlive 7A1F0010 active)...")
        wearProxyManager?.renegotiateWatchCentral15ms()
    }

    public func retryWearSysProxy() {
        guard proxyInternetEnabled else { return }
        bridgeRequestedActive = true
        UserDefaults.standard.set(true, forKey: Self.bridgeRunningDefaultsKey)
        userRequestedStop = false
        bridgeSessionEpoch &+= 1
        pendingBleTelemetry.resumeAcceptingEvents()
        wearProxyServiceUnavailable = false
        wearProxyBackoffSeconds = 0
        bridgeDiagnostic = nil
        isScanning = true
        isConnected = false
        isAuthenticated = false
        statusText = LoxisL10n.tr("status.searching_watch")
        syncStatusSnapshot()
        appendLog("🔄 Retrying native SysProxy V1 connection...")
        wearProxyManager?.retry()
    }

    public func toggleWiFiLogServer() {
        guard let server = wifiLogServer else { return }
        if wifiLogServerEnabled {
            server.stop()
            wifiLogServerURL = ""
            syncStatusSnapshot()
        } else {
            server.start()
        }
        wifiLogServerEnabled.toggle()
    }

    public func wifiLogDownloadCommand() -> String? {
        guard wifiLogServerEnabled,
              let token = wifiLogServer?.accessToken,
              let url = wifiLogServer?.currentURL else { return nil }
        return "curl --fail --output Loxis-iPhone-logs.txt -H \"Authorization: Bearer \(token)\" \"\(url)/logs\""
    }

    public func clearLogs() {
        clearUILogs()
        snapshotStorage.clearLogs()
    }

    public func allLogsText() -> String {
        DiagnosticLogText.render(snapshotStorage.readLogs(), secrets: (wifiLogServer?.accessToken).map { [$0] } ?? [])
    }

    private nonisolated static func attachTelemetryCallbacks(
        on manager: WearSysProxyManager,
        controller: BridgeController,
        pendingBox: PendingBleTelemetryBox
    ) {
        manager.onBleIntervalChange = { [weak controller, pendingBox] intervalMs in
            pendingBox.append(.interval(intervalMs))
            Task { @MainActor [weak controller] in
                controller?.drainPendingBleTelemetry()
            }
        }
        manager.onAdaptiveTelemetry = { [weak controller, pendingBox] telemetry in
            pendingBox.append(.adaptive(telemetry))
            Task { @MainActor [weak controller] in
                controller?.drainPendingBleTelemetry()
            }
        }
    }

    private func drainPendingBleTelemetry() {
        let events = pendingBleTelemetry.drain()
        for event in events {
            switch event {
            case .interval(let intervalMs):
                applyBleIntervalUpdate(intervalMs)
            case .adaptive(let telemetry):
                applyAdaptiveTelemetry(telemetry)
            }
        }
    }

    private func applyBleIntervalUpdate(_ intervalMs: Int?) {
        if userRequestedStop && intervalMs != nil { return }
        let previousIntervalMs = bleIntervalMs
        bleIntervalMs = intervalMs
        if intervalMs == nil || adaptiveEpochNumber == nil || intervalMs != previousIntervalMs {
            bleLatency = nil
            bleEffectiveIntervalMs = nil
        }
        bleTelemetryDetailText = BleTelemetryFormatter.formatDetail(
            intervalMs: bleIntervalMs,
            latency: bleLatency,
            effectiveIntervalMs: bleEffectiveIntervalMs
        )
        syncStatusSnapshot()
    }

    private func applyAdaptiveTelemetry(_ telemetry: WearSysProxyManager.AdaptivePowerTelemetry) {
        if userRequestedStop && telemetry.isActive { return }
        let gear = telemetry.isActive ? telemetry.gear : nil
        if assertionGear != gear {
            assertionGear = gear
            syncBurstAssertion()
        }
        adaptiveEpochText = telemetry.isActive ? String(telemetry.epoch) : "—"
        adaptiveEpochNumber = telemetry.isActive ? Int64(telemetry.epoch) : nil
        guard telemetry.isActive else {
            adaptivePowerGearText = LoxisL10n.tr("ble.gear.off")
            bleLatency = nil
            bleEffectiveIntervalMs = nil
            lastAppliedAdaptiveObservation = nil
            bleTelemetryDetailText = BleTelemetryFormatter.formatDetail(
                intervalMs: bleIntervalMs,
                latency: nil,
                effectiveIntervalMs: nil
            )
            syncStatusSnapshot()
            return
        }
        switch telemetry.gear {
        case .activeBurst: adaptivePowerGearText = LoxisL10n.tr("ble.gear.active")
        case .interactiveBalanced: adaptivePowerGearText = LoxisL10n.tr("ble.gear.balanced")
        case .dozeSleep: adaptivePowerGearText = LoxisL10n.tr("ble.gear.sleep")
        }
        if let metrics = BleTelemetryFormatter.metrics(from: telemetry.observation) {
            let isFreshObservation = telemetry.observation != lastAppliedAdaptiveObservation
            let matchesCurrentInterval = bleLatency == nil && bleIntervalMs == metrics.intervalMs
            if isFreshObservation || matchesCurrentInterval {
                lastAppliedAdaptiveObservation = telemetry.observation
                bleIntervalMs = metrics.intervalMs
                bleLatency = metrics.latency
                bleEffectiveIntervalMs = metrics.effectiveIntervalMs
            }
        } else {
            lastAppliedAdaptiveObservation = nil
            bleLatency = nil
            bleEffectiveIntervalMs = nil
        }
        bleTelemetryDetailText = BleTelemetryFormatter.formatDetail(
            intervalMs: bleIntervalMs,
            latency: bleLatency,
            effectiveIntervalMs: bleEffectiveIntervalMs
        )
        syncStatusSnapshot()
    }

    private func syncStatusSnapshot() {
        let snapshot = BridgeStatusSnapshot(
            version: Self.appVersionTag,
            isBridgeRunning: isBridgeActive,
            wearProxyConnected: wearProxyConnected,
            wearProxyAuthenticated: wearProxyAuthenticated,
            wearProxyStatus: wearProxyStatus,
            wearProxyPsm: wearProxyPsm,
            bleIntervalMs: bleIntervalMs,
            bleLatency: bleLatency,
            bleEffectiveIntervalMs: bleEffectiveIntervalMs,
            adaptiveGear: adaptivePowerGearText,
            adaptiveEpoch: adaptiveEpochNumber,
            activeStreams: metricsStore.activeStreams,
            bytesDown: metricsStore.bytesDown,
            bytesUp: metricsStore.bytesUp,
            wifiLogServerURL: wifiLogServerURL
        )
        snapshotStorage.updateStatus(snapshot)
    }

    private func syncBurstAssertion(bleWake: Bool = false) {
        burstAssertion.update(
            eligible: !userRequestedStop && !keepAliveEnabled && isBridgeActive && UIApplication.shared.applicationState != .active,
            burst: assertionGear == .activeBurst, sleeping: assertionGear == .dozeSleep,
            traffic: hasV1Traffic, wake: bleWake)
    }

    private func syncKeepAliveState(bleWake: Bool = false) {
        let active = isBridgeActive || wearProxyConnected || wearProxyAuthenticated
        if keepAliveEnabled && active {
            syncBurstAssertion()
            if !keepAlive.isRunning, keepAlive.start() {
                appendLog("🔊 LiveContainer background keep-alive enabled")
            }
        } else {
            keepAlive.stop()
            syncBurstAssertion(bleWake: bleWake)
        }
    }

    private func appendLog(_ text: String) {
        osLog.notice("[Loxis] \(text, privacy: .public)")
        let stamp = timeFormatter.string(from: Date())
        let line = "[\(stamp)] \(text)"
        snapshotStorage.appendLog(line)
        enqueueUILogLine(line)
    }

    private func enqueueUILogLine(_ line: String) {
        pendingUILogLines.append(line)
        guard uiLogFlushTask == nil else { return }
        uiLogFlushTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: Self.uiLogFlushIntervalNs)
            self?.flushPendingUILogLines()
        }
    }

    private func flushPendingUILogLines() {
        uiLogFlushTask?.cancel()
        uiLogFlushTask = nil
        guard !pendingUILogLines.isEmpty else { return }
        let batch = pendingUILogLines
        pendingUILogLines.removeAll(keepingCapacity: true)
        logsStore.appendBatch(batch)
    }

    private func clearUILogs() {
        uiLogFlushTask?.cancel()
        uiLogFlushTask = nil
        pendingUILogLines.removeAll(keepingCapacity: true)
        logsStore.clear()
    }
}
