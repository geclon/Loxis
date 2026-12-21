import Combine
import Foundation

@MainActor
public final class WatchBatteryBridge: ObservableObject {
    public struct Snapshot: Equatable {
        public let battery: FeatureBattery
        public let receivedAt: Date
    }

    @Published public private(set) var snapshot: Snapshot?

    private let transport: FeatureChannelTransport
    private var observer: UUID?
    private var snapshotSession: UUID?

    public init(transport: FeatureChannelTransport) {
        self.transport = transport
        let session = Session()

        observer = transport.observeConnection { [weak self] state in
            let available = state.connected && state.agreedFeatures.contains(.battery)
            guard session.update(available: available) else { return }
            featureMainAsync {
                guard let self, self.snapshotSession != session.token else { return }
                self.snapshotSession = nil
                if self.snapshot != nil { self.snapshot = nil }
            }
        }
        transport.onBattery { [weak self] battery in
            guard let token = session.token else { return }
            let snapshot = Snapshot(battery: battery, receivedAt: Date())
            featureMainAsync {
                guard let self, session.token == token else { return }
                self.snapshotSession = token
                self.snapshot = snapshot
            }
        }
    }

    deinit {
        transport.onBattery(nil)
        if let observer { transport.removeConnectionObserver(observer) }
    }

    // A queued measurement may reach the main actor after the transport has started a new session.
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
