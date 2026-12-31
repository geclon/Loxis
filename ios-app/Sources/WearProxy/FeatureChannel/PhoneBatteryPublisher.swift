import Foundation

@MainActor
final class PhoneBatteryPublisher {
    typealias Send = (Int?, UInt8?, @escaping () -> Bool, @escaping (FeatureStatus) -> Void) -> Void
    typealias Schedule = (TimeInterval, @escaping @MainActor () -> Void) -> DispatchWorkItem

    private struct Reading: Equatable {
        let percent: Int?
        let chargingState: UInt8?

        init(_ level: Float, state: UInt8? = nil) {
            percent = level.isFinite && (0...1).contains(level) ? Int((level * 100).rounded()) : nil
            chargingState = state
        }
    }

    private struct Pending {
        let reading: Reading
        var retries = 0
    }

    private static let minimumInterval: TimeInterval = 30
    private static let retryInterval: TimeInterval = 1
    private static let maxBusyRetries = 2

    private let transport: FeatureChannelTransport
    private let isMonitoring: @MainActor () -> Bool
    private let setMonitoring: @MainActor (Bool) -> Void
    private let readLevel: @MainActor () -> Float
    private let readState: @MainActor () -> UInt8?
    private let send: Send
    private let now: () -> TimeInterval
    private let schedule: Schedule
    private let session = Session()
    private var observer: UUID?
    private var activeToken: UUID?
    private var ownsMonitoring = false
    private var latestReading: Reading?
    private var lastAcceptedReading: Reading?
    private var pending: Pending?
    private var submitting = false
    private var notBefore: TimeInterval = 0
    private var scheduled: DispatchWorkItem?

    init(
        transport: FeatureChannelTransport,
        isMonitoring: @escaping @MainActor () -> Bool,
        setMonitoring: @escaping @MainActor (Bool) -> Void,
        readLevel: @escaping @MainActor () -> Float,
        readState: @escaping @MainActor () -> UInt8? = { nil },
        send: @escaping Send,
        now: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        schedule: @escaping Schedule = { delay, action in
            let work = DispatchWorkItem { MainActor.assumeIsolated { action() } }
            DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
            return work
        }
    ) {
        self.transport = transport
        self.isMonitoring = isMonitoring
        self.setMonitoring = setMonitoring
        self.readLevel = readLevel
        self.readState = readState
        self.send = send
        self.now = now
        self.schedule = schedule

        let session = self.session
        observer = transport.observeConnection { @Sendable [weak self] state in
            let available = state.connected && state.agreedFeatures.contains(.phoneBattery)
            guard session.update(available: available) else { return }
            featureMainAsync { self?.applySession(session.token) }
        }
    }

    /// The app maps platform notifications to these events without exposing UIKit to the transport.
    enum Event: Sendable {
        case levelChanged, chargingStateChanged, appBecameActive
    }

    func receive(_ event: Event) {
        switch event {
        case .levelChanged:
            refresh()
        case .chargingStateChanged:
            refresh(retryUnsent: true, immediate: true)
        case .appBecameActive:
            refresh(retryUnsent: true)
        }
    }

    deinit {
        _ = session.update(available: false)
        if let observer { transport.removeConnectionObserver(observer) }
        scheduled?.cancel()
        if ownsMonitoring {
            let restoreMonitoring = setMonitoring
            featureMainAsync { restoreMonitoring(false) }
        }
    }

    func refresh(retryUnsent: Bool = false, immediate: Bool = false) {
        guard let activeToken, session.token == activeToken else { return }
        let reading = Reading(readLevel(), state: readState())
        let stateChanged = latestReading?.chargingState != reading.chargingState
        if immediate && stateChanged {
            notBefore = 0
            cancelScheduled()
        }
        let shouldRetry = retryUnsent && reading != lastAcceptedReading && pending == nil && !submitting
        guard latestReading != reading || shouldRetry else { return }
        latestReading = reading
        pending = Pending(reading: reading)
        submitPending()
    }

    private func applySession(_ token: UUID?) {
        guard token != activeToken else { return }
        activeToken = token
        cancelScheduled()
        latestReading = nil
        lastAcceptedReading = nil
        pending = nil
        submitting = false
        notBefore = 0

        if token != nil {
            if !isMonitoring() {
                ownsMonitoring = true
                setMonitoring(true)
            }
            refresh()
        } else if ownsMonitoring {
            ownsMonitoring = false
            setMonitoring(false)
        }
    }

    private func submitPending() {
        guard let token = activeToken, session.token == token, !submitting else { return }
        guard let pending, pending.reading != lastAcceptedReading else {
            self.pending = nil
            cancelScheduled()
            return
        }

        let delay = notBefore - now()
        if delay > 0 {
            if scheduled == nil {
                scheduled = schedule(delay) { [weak self] in
                    guard let self, self.activeToken == token else { return }
                    self.scheduled = nil
                    self.submitPending()
                }
            }
            return
        }

        cancelScheduled()
        self.pending = nil
        submitting = true
        let session = self.session
        send(pending.reading.percent, pending.reading.chargingState, { @Sendable in session.token == token }) { @Sendable [weak self] status in
            featureMainAsync {
                guard let self, self.activeToken == token, session.token == token else { return }
                self.submitting = false
                self.finish(pending, status: status)
                self.submitPending()
            }
        }
    }

    private func finish(_ submission: Pending, status: FeatureStatus) {
        switch status {
        case .ok:
            lastAcceptedReading = submission.reading
            notBefore = now() + Self.minimumInterval
        case .busy:
            notBefore = now() + Self.retryInterval
            if pending == nil, submission.retries < Self.maxBusyRetries {
                var retry = submission
                retry.retries += 1
                pending = retry
            }
        default:
            break
        }
    }

    private func cancelScheduled() {
        scheduled?.cancel()
        scheduled = nil
    }

    // Invalidate outstanding work on the delegate queue before the main actor sees a reconnect.
    private final class Session: @unchecked Sendable {
        private let lock = NSLock()
        private var activeToken: UUID?

        var token: UUID? { lock.withLock { activeToken } }

        func update(available: Bool) -> Bool {
            lock.withLock {
                guard (activeToken != nil) != available else { return false }
                activeToken = available ? UUID() : nil
                return true
            }
        }
    }
}
