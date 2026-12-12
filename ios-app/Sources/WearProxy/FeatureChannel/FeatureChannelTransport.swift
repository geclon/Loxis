import Foundation

public struct FeatureConnectionState: Equatable {
    public let connected: Bool
    public let agreedFeatures: FeatureMask

    public init(connected: Bool, agreedFeatures: FeatureMask) {
        self.connected = connected
        self.agreedFeatures = agreedFeatures
    }
}

/// Callbacks run on the transport queue. The deadline uses system uptime.
public struct FeatureDispatchWindow {
    public let canStart: () -> Bool
    public let onStarted: () -> Void
    public let deadline: TimeInterval?

    public init(canStart: @escaping () -> Bool, onStarted: @escaping () -> Void = {},
                deadline: TimeInterval? = nil) {
        self.canStart = canStart
        self.onStarted = onStarted
        self.deadline = deadline
    }
}

public protocol FeatureChannelTransport: AnyObject {
    @discardableResult
    func observeConnection(_ observer: @escaping (FeatureConnectionState) -> Void) -> UUID
    func removeConnectionObserver(_ id: UUID)
    func find(_ value: FeatureFind, window: FeatureDispatchWindow?, completion: @escaping (FeatureStatus) -> Void)
    func findStop(completion: ((FeatureStatus) -> Void)?)
    func dismiss(_ value: FeatureDismiss, completion: @escaping (FeatureStatus) -> Void)
    func clipboardPush(_ value: FeatureClipboard, completion: @escaping (FeatureStatus) -> Void)
    func quietState(_ value: FeatureQuietState, completion: @escaping (FeatureQuietAck) -> Void)
    func quietSnapshot(_ value: FeatureQuietState, completion: ((FeatureStatus) -> Void)?)
    func onFind(_ handler: ((FeatureFind, @escaping (FeatureStatus) -> Void) -> Void)?)
    func onFindStop(_ handler: (() -> Void)?)
    func onNotification(_ handler: ((FeatureNotification, @escaping (FeatureStatus) -> Void) -> Void)?)
    func onClipboardPush(_ handler: ((FeatureClipboard, @escaping (FeatureStatus) -> Void) -> Void)?)
    func onQuietState(_ handler: ((FeatureQuietState, Bool, @escaping (FeatureQuietAck) -> Void) -> Void)?)
    func onBattery(_ handler: ((FeatureBattery) -> Void)?)
}

public extension FeatureChannelTransport {
    func find(_ value: FeatureFind, completion: @escaping (FeatureStatus) -> Void) {
        find(value, window: nil, completion: completion)
    }
}

#if os(iOS)
extension FeatureChannel: FeatureChannelTransport {
    @discardableResult
    public func observeConnection(_ observer: @escaping (FeatureConnectionState) -> Void) -> UUID {
        observeConnection { (state: Connection) in
            observer(FeatureConnectionState(connected: state.connected, agreedFeatures: state.agreedFeatures))
        }
    }
}
#endif

// Preserve the delegate queue's callback order, including disconnects before request completions.
func featureMainAsync(_ work: @escaping @MainActor () -> Void) {
    if Thread.isMainThread {
        MainActor.assumeIsolated { work() }
    } else {
        DispatchQueue.main.async { work() }
    }
}

extension FeatureStatus {
    var logName: String {
        switch self {
        case .ok: return "ok"
        case .invalid: return "invalid"
        case .busy: return "busy"
        case .denied: return "denied"
        case .unavailable: return "unavailable"
        case .notFound: return "not_found"
        case .failed: return "failed"
        }
    }

    var displayText: String {
        switch self {
        case .ok: return LoxisL10n.tr("feature.status.ok")
        case .invalid: return LoxisL10n.tr("feature.status.invalid")
        case .busy: return LoxisL10n.tr("feature.status.busy")
        case .denied: return LoxisL10n.tr("feature.status.denied")
        case .unavailable: return LoxisL10n.tr("feature.status.unavailable")
        case .notFound: return LoxisL10n.tr("feature.status.not_found")
        case .failed: return LoxisL10n.tr("feature.status.failed")
        }
    }
}
