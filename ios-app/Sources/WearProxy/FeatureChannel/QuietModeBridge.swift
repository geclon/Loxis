import Combine
import Foundation
#if canImport(Intents) && os(iOS)
import Intents
#endif

public enum QuietShortcutAction: Equatable {
    case enable, disable, toggle
}

@MainActor
public final class QuietModeBridge: ObservableObject {
    public nonisolated static let enableShortcutURL = "loxisdrop://quiet?enabled=1"
    public nonisolated static let disableShortcutURL = "loxisdrop://quiet?enabled=0"
    public nonisolated static let toggleShortcutURL = "loxisdrop://quiet?enabled=toggle"
    public nonisolated static let enterWorkShortcutURL = "loxisdrop://work?enabled=1"
    public nonisolated static let leaveWorkShortcutURL = "loxisdrop://work?enabled=0"

    public nonisolated static let enterSleepShortcutURL = "loxisdrop://sleep?enabled=1"
    public nonisolated static let leaveSleepShortcutURL = "loxisdrop://sleep?enabled=0"

    @Published public private(set) var isQuietModeEnabled = false
    @Published public private(set) var focusCode: UInt8 = 0
    @Published public private(set) var focusDisplayText = LoxisL10n.tr("focus.unknown")
    @Published public private(set) var remoteFocusStatus: UInt8 = 0
    @Published public private(set) var lastSyncStatus: FeatureStatus?
    @Published public var applyWatchDnd = true {
        didSet {
            guard oldValue != applyWatchDnd, isQuietModeEnabled, canSync else { return }
            setQuietMode(isQuietModeEnabled, applyWatchDnd: applyWatchDnd)
        }
    }

    public var remoteFocusDisplayText: String {
        switch remoteFocusStatus {
        case 1: return LoxisL10n.tr("focus.off")
        case 2: return LoxisL10n.tr("focus.on")
        default: return LoxisL10n.tr("focus.unknown")
        }
    }

    private let transport: FeatureChannelTransport
    private let readFocus: () -> (authorized: Bool, isFocused: Bool?)
    private let onLog: ((String) -> Void)?
    private var canSync = false
    private var observer: UUID?
    private var pendingRequest: FeatureQuietState?
    private var syncID: UUID?
    private var canSyncWork = false
    private var workSyncID: UUID?
    private let defaults: UserDefaults
    private let workCommandKey = "pendingWatchWorkVibration"
    private let sleepCommandKey = "pendingWatchSleepPowerSaving"
    private var canSyncSleep = false
    private var sleepSyncID: UUID?
    public private(set) var workDeliveryStatus: FeatureStatus?
    public private(set) var sleepDeliveryStatus: FeatureStatus?
    public private(set) var focusChannelConnected = false
    public var workSupported: Bool { canSyncWork }
    public var sleepSupported: Bool { canSyncSleep }

    public init(
        transport: FeatureChannelTransport,
        readFocus: (() -> (authorized: Bool, isFocused: Bool?))? = nil,
        defaults: UserDefaults = .standard,
        onLog: ((String) -> Void)? = nil
    ) {
        self.transport = transport
        self.readFocus = readFocus ?? { Self.readSystemFocus() }
        self.defaults = defaults
        self.onLog = onLog

        transport.onQuietState { [weak self] state, isRequest, reply in
            featureMainAsync {
                reply(self?.receive(state, isRequest: isRequest) ??
                      FeatureQuietAck(status: .unavailable, effectiveQuietEnabled: state.quietEnabled))
            }
        }
        observer = transport.observeConnection { [weak self] state in
            featureMainAsync { self?.connectionChanged(state) }
        }
        updateFocusStatus()
    }

    deinit {
        if let observer { transport.removeConnectionObserver(observer) }
    }

    public func refreshFocusStatus() {
        let previous = focusCode
        updateFocusStatus()
        if canSync && previous != focusCode {
            sendSnapshot(source: 2)
        }
    }

    public func setQuietMode(
        _ enabled: Bool, applyWatchDnd: Bool = true, source: UInt8 = 1, shortcutTriggered: Bool = false
    ) {
        isQuietModeEnabled = enabled
        lastSyncStatus = nil
        updateFocusStatus()
        let state = FeatureQuietState(quietEnabled: enabled, focusStatus: focusCode, source: source,
                                     applyWatchDnd: applyWatchDnd, shortcutTriggered: shortcutTriggered)
        pendingRequest = state
        if canSync { sendRequest(state) }
    }

    public nonisolated static func parseShortcutURL(_ url: URL) -> QuietShortcutAction? {
        parseShortcutURL(url, host: "quiet")
    }

    private nonisolated static func parseShortcutURL(_ url: URL, host: String) -> QuietShortcutAction? {
        guard let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
              parts.scheme?.lowercased() == "loxisdrop", parts.host?.lowercased() == host,
              parts.user == nil, parts.password == nil, parts.port == nil,
              parts.path.isEmpty, parts.fragment == nil,
              let query = parts.queryItems, query.count == 1, query[0].name == "enabled" else { return nil }
        switch query[0].value {
        case "1": return .enable
        case "0": return .disable
        case "toggle" where host == "quiet": return .toggle
        default: return nil
        }
    }

    @discardableResult
    public func handleShortcutURL(_ url: URL) -> Bool {
        if let action = Self.parseShortcutURL(url, host: "work") {
            setWorkVibration(action == .enable)
            return true
        }
        if let action = Self.parseShortcutURL(url, host: "sleep") {
            onLog?("Shortcuts: Sleep, Enabled=\(action == .enable), action=URL")
            setSleepPowerSaving(action == .enable)
            return true
        }
        guard let action = Self.parseShortcutURL(url) else { return false }
        let enabled: Bool
        switch action {
        case .enable: enabled = true
        case .disable: enabled = false
        case .toggle: enabled = !isQuietModeEnabled
        }
        setQuietMode(enabled, applyWatchDnd: applyWatchDnd, source: 3, shortcutTriggered: true)
        return true
    }

    public func setWorkVibration(_ enabled: Bool) {
        workDeliveryStatus = nil
        defaults.set(enabled, forKey: workCommandKey)
        if canSyncWork { sendPendingWork() }
    }

    public func setSleepPowerSaving(_ enabled: Bool) {
        sleepDeliveryStatus = nil
        defaults.set(enabled, forKey: sleepCommandKey)
        if canSyncSleep { sendPendingSleep() }
    }

    public var hasPendingWorkVibration: Bool { defaults.object(forKey: workCommandKey) != nil }
    public var hasPendingSleepPowerSaving: Bool { defaults.object(forKey: sleepCommandKey) != nil }

    private func updateFocusStatus() {
        let focus = readFocus()
        switch (focus.authorized, focus.isFocused) {
        case (true, false?): (focusCode, focusDisplayText) = (1, LoxisL10n.tr("focus.off"))
        case (true, true?): (focusCode, focusDisplayText) = (2, LoxisL10n.tr("focus.active"))
        default: (focusCode, focusDisplayText) = (0, LoxisL10n.tr("focus.unknown"))
        }
    }

    private func connectionChanged(_ state: FeatureConnectionState) {
        focusChannelConnected = state.connected
        let available = state.connected && state.agreedFeatures.contains(.quietMode)
        let workAvailable = available && state.agreedFeatures.contains(.workMode)
        if canSyncWork != workAvailable {
            canSyncWork = workAvailable
            workSyncID = nil
            if workAvailable && hasPendingWorkVibration {
                workDeliveryStatus = nil
                onLog?("Shortcuts: replaying latest Work command after reconnect")
                sendPendingWork()
            }
        }
        let sleepAvailable = available && state.agreedFeatures.contains(.sleepPowerSaving)
        if canSyncSleep != sleepAvailable {
            canSyncSleep = sleepAvailable
            sleepSyncID = nil
            if sleepAvailable && hasPendingSleepPowerSaving {
                sleepDeliveryStatus = nil
                onLog?("Shortcuts: replaying latest Sleep command after reconnect")
                sendPendingSleep()
            }
        }
        guard canSync != available else { return }
        canSync = available
        syncID = nil
        guard available else {
            remoteFocusStatus = 0
            if pendingRequest != nil { lastSyncStatus = .unavailable }
            return
        }
        updateFocusStatus()
        sendSnapshot(source: 0)
        if let pendingRequest {
            sendRequest(FeatureQuietState(
                quietEnabled: pendingRequest.quietEnabled, focusStatus: focusCode, source: pendingRequest.source,
                applyWatchDnd: pendingRequest.applyWatchDnd, shortcutTriggered: pendingRequest.shortcutTriggered
            ))
        }
    }

    private func sendPendingWork(allowRetry: Bool = true) {
        guard let enabled = defaults.object(forKey: workCommandKey) as? Bool else { return }
        let id = UUID()
        workSyncID = id
        let state = FeatureQuietState(quietEnabled: enabled, focusStatus: focusCode, source: 3,
                                      shortcutTriggered: true, workMode: true)
        transport.quietState(state) { [weak self] ack in
            featureMainAsync {
                guard let self, self.workSyncID == id else { return }
                self.onLog?("Watch vibration: \(ack.status.logName)")
                if ack.status == .ok { self.defaults.removeObject(forKey: self.workCommandKey) }
                if self.scheduleRetry(status: ack.status, allowed: allowRetry, action: { [weak self] in
                    guard let self, self.workSyncID == id, self.canSyncWork else { return }
                    self.sendPendingWork(allowRetry: false)
                }) { return }
                self.workSyncID = nil
                self.workDeliveryStatus = ack.status
            }
        }
    }

    private func sendPendingSleep(allowRetry: Bool = true) {
        guard let enabled = defaults.object(forKey: sleepCommandKey) as? Bool else { return }
        let id = UUID()
        sleepSyncID = id
        let state = FeatureQuietState(quietEnabled: enabled, focusStatus: focusCode, source: 3,
                                      shortcutTriggered: true, sleepPowerSaving: true)
        transport.quietState(state) { [weak self] ack in
            featureMainAsync {
                guard let self, self.sleepSyncID == id else { return }
                self.onLog?("Watch power saving: \(ack.status.logName), requested=\(enabled), reported=\(ack.effectiveQuietEnabled)")
                // A denied request must not override a later manual choice on reconnect.
                if ack.status == .ok || ack.status == .denied {
                    self.defaults.removeObject(forKey: self.sleepCommandKey)
                }
                if self.scheduleRetry(status: ack.status, allowed: allowRetry, action: { [weak self] in
                    guard let self, self.sleepSyncID == id, self.canSyncSleep else { return }
                    self.sendPendingSleep(allowRetry: false)
                }) { return }
                self.sleepSyncID = nil
                self.sleepDeliveryStatus = ack.status
            }
        }
    }

    private func sendSnapshot(source: UInt8) {
        let snapshot = FeatureQuietState(quietEnabled: isQuietModeEnabled, focusStatus: focusCode, source: source)
        transport.quietSnapshot(snapshot, completion: nil)
    }

    private func sendRequest(_ state: FeatureQuietState, allowRetry: Bool = true) {
        let id = UUID()
        syncID = id
        transport.quietState(state) { [weak self] ack in
            featureMainAsync {
                guard let self, self.syncID == id else { return }
                self.lastSyncStatus = ack.status
                self.onLog?("Watch quiet mode: \(ack.status.logName)")
                if ack.status == .ok {
                    self.pendingRequest = nil
                    self.isQuietModeEnabled = ack.effectiveQuietEnabled
                } else if self.scheduleRetry(status: ack.status, allowed: allowRetry, action: { [weak self] in
                    guard let self, self.syncID == id, self.canSync else { return }
                    self.sendRequest(state, allowRetry: false)
                }) {
                    return
                } else if !Self.shouldRetry(ack.status) {
                    self.pendingRequest = nil
                }
                self.syncID = nil
            }
        }
    }

    private static func shouldRetry(_ status: FeatureStatus) -> Bool {
        status == .busy || status == .unavailable || status == .failed
    }

    private func scheduleRetry(status: FeatureStatus, allowed: Bool, action: @escaping @MainActor () -> Void) -> Bool {
        guard allowed, Self.shouldRetry(status) else { return false }
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) { action() }
        return true
    }

    private func receive(_ state: FeatureQuietState, isRequest: Bool) -> FeatureQuietAck {
        if state.workMode || state.sleepPowerSaving {
            return FeatureQuietAck(status: .invalid, effectiveQuietEnabled: isQuietModeEnabled)
        }
        if isRequest || (state.source == 2 && pendingRequest == nil) {
            isQuietModeEnabled = state.quietEnabled
        }
        remoteFocusStatus = state.focusStatus
        return FeatureQuietAck(status: .ok, effectiveQuietEnabled: isQuietModeEnabled)
    }

    private static func readSystemFocus() -> (authorized: Bool, isFocused: Bool?) {
        #if canImport(Intents) && os(iOS)
        let center = INFocusStatusCenter.default
        guard center.authorizationStatus == .authorized else { return (false, nil) }
        return (true, center.focusStatus.isFocused)
        #else
        return (false, nil)
        #endif
    }
}
