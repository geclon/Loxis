import Foundation
#if os(iOS)
import UserNotifications
#endif

/// The first sample of each connection establishes a baseline, never an alert.
struct WatchBatteryAlerts {
    static let lowKey = "loxis.watchBattery.alertLow"
    static let fullKey = "loxis.watchBattery.alertFull"
    static let lowLevelKey = "loxis.watchBattery.lowLevel"
    static let highLevelKey = "loxis.watchBattery.highLevel"

    static let defaultLowLevel = 20
    static let defaultHighLevel = 100

    enum Event: String { case low, full }

    private var baselineLimits: (low: Int, high: Int)?
    private var lastLevel: Int?
    private var lowArmed = false
    private var fullArmed = false

    /// Low is clamped to 1...99, high to low+1...100.
    static func clamped(low: Int, high: Int) -> (low: Int, high: Int) {
        let lowLevel = min(max(low, 1), 99)
        return (lowLevel, min(max(high, lowLevel + 1), 100))
    }

    static func storedLevels(defaults: UserDefaults = .standard) -> (low: Int, high: Int) {
        let rawLow = defaults.object(forKey: lowLevelKey) == nil
            ? defaultLowLevel : defaults.integer(forKey: lowLevelKey)
        let rawHigh = defaults.object(forKey: highLevelKey) == nil
            ? defaultHighLevel : defaults.integer(forKey: highLevelKey)
        return clamped(low: rawLow, high: rawHigh)
    }

    mutating func update(_ battery: FeatureBattery?, low: Int = 20, high: Int = 100) -> Event? {
        guard let battery else {
            self = Self()
            return nil
        }
        let levels = Self.clamped(low: low, high: high)
        guard let level = battery.level else { return nil }
        defer {
            lastLevel = level
            baselineLimits = levels
        }
        guard let previous = lastLevel else {
            lowArmed = level > levels.low || battery.charging == 1
            fullArmed = level < levels.high
            return nil
        }
        // An edit alone is silent. A real crossing on the next sample still counts.
        if baselineLimits?.low != levels.low { lowArmed = previous > levels.low }
        if baselineLimits?.high != levels.high { fullArmed = previous < levels.high }
        // Hysteresis prevents repeated alerts near the threshold or on the charging puck.
        if level >= levels.low + 3 || level >= levels.high || battery.charging == 1 { lowArmed = true }
        if level <= levels.high - 3 || level <= levels.low { fullArmed = true }
        if level <= levels.low, lowArmed, battery.charging == 0, battery.externalPower != true {
            lowArmed = false
            return .low
        }
        if level >= levels.high, fullArmed, battery.charging == 1 || battery.charging == 2 {
            fullArmed = false
            return .full
        }
        return nil
    }

    static func text(for event: Event, low: Int = 20, high: Int = 100) -> LoxisNotificationText {
        let levels = clamped(low: low, high: high)
        let title = LoxisL10n.tr("watch.header.wear_os")
        if event == .low {
            return LoxisNotificationText(title: title, body: levels.low == defaultLowLevel
                ? LoxisL10n.tr("watch.battery.low_message")
                : LoxisL10n.tr("watch.battery.low_custom", levels.low))
        }
        return LoxisNotificationText(title: title, body: levels.high == defaultHighLevel
            ? LoxisL10n.tr("watch.battery.full_message")
            : LoxisL10n.tr("watch.battery.high_custom", levels.high))
    }

    #if os(iOS)
    mutating func receive(_ battery: FeatureBattery?) {
        let levels = Self.storedLevels()
        guard let event = update(battery, low: levels.low, high: levels.high),
              UserDefaults.standard.bool(forKey: event == .low ? Self.lowKey : Self.fullKey) else { return }
        let content = UNMutableNotificationContent()
        let text = Self.text(for: event, low: levels.low, high: levels.high)
        content.title = text.title
        content.body = text.body
        content.sound = .default
        let request = UNNotificationRequest(identifier: "loxis.watchBattery", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request) { error in
            if error != nil { NSLog("Watch battery notification could not be posted.") }
        }
    }
    #endif
}
