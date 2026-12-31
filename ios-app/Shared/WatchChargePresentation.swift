// Pure presentation data. Never persist or republish these derived values.
// A battery frame describes power, not the lifetime of a Bluetooth connection.
struct WatchChargePresentation: Equatable {
    enum Power: Equatable { case charging, full, paused, onCharger, onBattery }
    enum Accent: Equatable { case neutral, normal, low, critical, powered }

    let level: Int?
    let power: Power?

    init(level: Int?, isCharging: Bool, chargingStatus: UInt8?, externalPower: Bool?, stale: Bool) {
        guard !stale else {
            self.level = nil
            power = nil
            return
        }
        self.level = level.flatMap { (0...100).contains($0) ? $0 : nil }
        if externalPower == false {
            // Inconsistent frames must not claim the watch is charging or unplugged.
            power = !isCharging && chargingStatus == 0 ? .onBattery : nil
        } else if isCharging {
            power = .charging
        } else {
            switch chargingStatus {
            case 2: power = .full
            case 3: power = .paused
            default: power = externalPower == true ? .onCharger : nil
            }
        }
    }

    var accent: Accent {
        if power == .charging || power == .full { return .powered }
        guard let level else { return .neutral }
        switch level {
        case 0...10: return .critical
        case 11...20: return .low
        default: return .normal
        }
    }
}
