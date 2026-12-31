import Combine
import UIKit

/// iPhone-only wiring. Feature negotiation, send ordering and monitoring ownership live in WearProxy.
@MainActor
final class PhoneBatteryDeviceAdapter {
    private let publisher: PhoneBatteryPublisher
    private let events: AnyCancellable

    init(channel: FeatureChannel) {
        let device = UIDevice.current
        let publisher = PhoneBatteryPublisher(
            transport: channel,
            isMonitoring: { device.isBatteryMonitoringEnabled },
            setMonitoring: { device.isBatteryMonitoringEnabled = $0 },
            readLevel: { device.batteryLevel },
            readState: {
                switch device.batteryState {
                case .unplugged: return 0
                case .charging: return 1
                case .full: return 2
                default: return 255
                }
            },
            send: { channel.phoneBattery($0, chargingState: $1, maySend: $2, completion: $3) }
        )
        self.publisher = publisher
        let active = UIApplication.didBecomeActiveNotification
        let state = UIDevice.batteryStateDidChangeNotification
        events = NotificationCenter.default.publisher(for: UIDevice.batteryLevelDidChangeNotification, object: device)
            .merge(
                with: NotificationCenter.default.publisher(for: active),
                NotificationCenter.default.publisher(for: state, object: device)
            )
            .sink { @Sendable [weak publisher] notification in
                let event: PhoneBatteryPublisher.Event
                switch notification.name {
                case active: event = .appBecameActive
                case state: event = .chargingStateChanged
                default: event = .levelChanged
                }
                featureMainAsync { publisher?.receive(event) }
            }
    }
}
