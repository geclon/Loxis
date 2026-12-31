import Foundation

/// Local wellness estimates; never exported as measured HealthKit VO2 or a clinical recovery time.
public enum WorkoutFitnessEstimate {
    /// Cooper 12-minute field test only. The complete 12-minute interval must be observed.
    public static func vo2Max(_ s: WorkoutSessionSummary) -> Double? {
        // Workout start/end may include sensor acquisition and cooldown. The trial starts
        // only at the first actual accurate fix carrying measured HR. Never scan for a
        // more flattering 12 minutes after that start, and never cross a discontinuity.
        guard s.source == "wear", s.mode == .run, s.isCooperFieldTest, s.durationSec >= 720,
              let anchor = s.route.firstIndex(where: { p in
                  guard let time = p.fixTime, let accuracy = p.horizontalAccuracy, let hr = p.heartRateBpm else { return false }
                  return time >= s.startDate && time <= s.endDate && p.segmentID != nil &&
                      (0...20).contains(accuracy) && (30...240).contains(hr)
              }),
              let begin = s.route[anchor].fixTime, let segment = s.route[anchor].segmentID else { return nil }
        var distance = 0.0, hrCoverage = 0.0
        var previous: WorkoutRoutePoint?
        for p in s.route[anchor...] {
            guard p.segmentID == segment, let time = p.fixTime, time <= s.endDate,
                  let accuracy = p.horizontalAccuracy, (0...20).contains(accuracy) else { return nil }
            if let last = previous, let t = last.fixTime {
                let dt = time.timeIntervalSince(t)
                guard dt > 0, dt <= 12 else { return nil }
                let meters = distanceMeters(last, p)
                guard meters.isFinite, meters <= dt * 12 else { return nil }
                let duration = min(dt, max(0, 720 - t.timeIntervalSince(begin)))
                distance += meters * (duration / dt)
                if let hr = p.heartRateBpm, let previousHR = last.heartRateBpm, (30...240).contains(hr), (30...240).contains(previousHR) { hrCoverage += duration }
            }
            if time.timeIntervalSince(begin) >= 720 {
                let estimate = (distance - 504.9) / 44.73
                return hrCoverage >= 576 && (10...85).contains(estimate) ? estimate : nil
            }
            previous = p
        }
        return nil
    }

    /// Descriptive training-load heuristic in hours, not measured recovery or advice.
    public static func recoveryHours(_ s: WorkoutSessionSummary) -> Int? {
        guard s.source == "wear", let hr = s.avgHrBpm, (30...240).contains(hr), s.durationSec >= 600,
              s.zones.totalSec >= s.durationSec * 0.8, s.zones.totalSec <= s.durationSec * 1.05 else { return nil }
        let hard = (s.zones.zone4Sec + s.zones.zone5Sec) / s.zones.totalSec
        return min(48, max(1, Int(((s.durationSec / 3600) * (4 + 20 * hard)).rounded())))
    }

    private static func distanceMeters(_ a: WorkoutRoutePoint, _ b: WorkoutRoutePoint) -> Double {
        let r = Double.pi / 180
        let x = pow(sin((b.latitude-a.latitude)*r/2), 2) + cos(a.latitude*r)*cos(b.latitude*r)*pow(sin((b.longitude-a.longitude)*r/2), 2)
        return 12_742_000 * asin(sqrt(min(1, max(0, x))))
    }
}
