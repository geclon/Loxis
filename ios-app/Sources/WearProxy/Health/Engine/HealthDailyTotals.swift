import Foundation

enum HealthDailyTotals {
    /// Daily snapshots already include prior interval deltas. Resume summing only after the last snapshot.
    static func todayTotal(for kind: String, in records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current) -> (value: Double, lastDate: Date)? {
        let key: String
        switch kind {
        case "steps": key = "steps"
        case "distance": key = "meters"
        case "calories": key = "kcal"
        case "floors": key = "floors"
        case "daylight": key = "daylightMinutes"
        default: return nil
        }
        let today = records.filter { record in
            guard record.kind == kind else { return false }
            // Daily watch counters belong to the day of the sample, not the beginning of registration.
            let timestamp = kind == "steps" && record.values["dailyTotal"] != nil ? record.endMs : record.startMs
            return calendar.isDate(Date(timeIntervalSince1970: Double(timestamp) / 1000), inSameDayAs: now)
        }
        var total = 0.0
        var latest: Int64?
        var snapshotEnd: Int64?
        if kind == "steps" {
            for record in today {
                guard let daily = record.values["dailyTotal"], daily.isFinite, daily >= 0 else { continue }
                total = max(total, daily)
                snapshotEnd = max(snapshotEnd ?? record.endMs, record.endMs)
            }
            latest = snapshotEnd
        }
        for record in today {
            guard let delta = record.values[key], delta.isFinite, delta >= 0 else { continue }
            if let snapshotEnd {
                guard record.values["dailyTotal"] == nil, record.startMs >= snapshotEnd, record.endMs > snapshotEnd else { continue }
            }
            total += delta
            latest = max(latest ?? record.endMs, record.endMs)
        }
        guard let latest, total.isFinite else { return nil }
        return (total, Date(timeIntervalSince1970: Double(latest) / 1000))
    }
}
