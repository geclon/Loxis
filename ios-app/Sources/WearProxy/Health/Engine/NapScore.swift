import Foundation

/// Nap contribution from the same reference-derived wellness specification.
/// Length includes all observed stages (including Wake and latency). Local
/// clock time is resolved in the captured session's explicitly supplied zone.
enum NapScore {
    static let version = SleepScoreV1424.version

    static func score(_ input: SleepScoreInput) -> NapScoreResult {
        if let reason = input.unavailableReason {
            return NapScoreResult(value: nil, reason: reason, coverage: input.coverage, version: version)
        }
        var clock = Calendar(identifier: .gregorian)
        clock.timeZone = input.timeZone
        let parts = clock.dateComponents([.hour, .minute, .second, .nanosecond], from: input.start)
        guard let hour = parts.hour, (0..<24).contains(hour),
              let minute = parts.minute, (0..<60).contains(minute),
              let second = parts.second, (0..<60).contains(second),
              let nanos = parts.nanosecond, (0..<1_000_000_000).contains(nanos) else {
            return NapScoreResult(value: nil, reason: .invalidInterval, coverage: input.coverage,
                                  version: version)
        }
        let localHours = Double(hour) + Double(minute) / 60
            + (Double(second) + Double(nanos) / 1e9) / 3600
        let duration = Double(input.stages.count) * input.epoch.seconds / 60
        let c = cos(2 * Double.pi * (localHours - 18) / 24)
            + 0.5 * cos(4 * Double.pi * (localHours - 21) / 24)
        let dn = duration <= 10 ? duration / 10
            : min(1 - SleepScoreV1424.logistic(duration, 20, 90), 0.952574015) / 0.952574015
        let tn = 1 - SleepScoreV1424.logistic(c, 0.2, 0.5) * (1 - 0.75 * dn)
        return NapScoreResult(value: roundedScore(5 * dn * tn), reason: nil,
                              coverage: input.coverage, version: version)
    }

    static func roundedScore(_ value: Double) -> Int {
        Int(value.rounded(.toNearestOrAwayFromZero))
    }
}
