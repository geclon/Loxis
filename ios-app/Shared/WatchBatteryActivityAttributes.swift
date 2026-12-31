import ActivityKit

@available(iOS 16.2, *)
struct WatchBatteryActivityAttributes: ActivityAttributes {
    struct ContentState: Codable, Hashable {
        let level: Int?
        let isCharging: Bool
        let chargingStatus: UInt8?
        let externalPower: Bool?
    }
}
