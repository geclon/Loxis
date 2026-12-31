import Foundation

public enum BridgeDefaults {
    public static let keepAliveKey = "gw7_keepalive"
    public static let sleepHighLatencyKey = "gw7_sleep_high_latency"

    public static func keepAliveEnabled(in defaults: UserDefaults = .standard) -> Bool {
        defaults.object(forKey: keepAliveKey) != nil ? defaults.bool(forKey: keepAliveKey) : false
    }

    public static func sleepHighLatencyEnabled(in defaults: UserDefaults = .standard) -> Bool {
        defaults.object(forKey: sleepHighLatencyKey) != nil ? defaults.bool(forKey: sleepHighLatencyKey) : true
    }
}
