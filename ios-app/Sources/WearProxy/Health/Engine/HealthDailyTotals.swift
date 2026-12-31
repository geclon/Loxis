import Foundation

enum HealthDailyTotals {
    // Native WHS daily calories include resting energy. A cumulative value is never
    // interchangeable with an active-only/imported scalar or with its interval delta.
    static func isWearCalorieCounter(_ r: HealthRecord) -> Bool {
        r.kind == "calories" && r.source == "wear" && r.values["includesBmr"] == 1 &&
            r.values["active"] != 1 && r.values["dailyTotal"].map { (0...20_000).contains($0) } == true
    }

    /// A watch-day counter follows its capture civil date even after the phone travels.
    /// Keep the real endpoint for freshness/cutoffs. Legacy unmarked deltas retain their
    /// original start day; we cannot recover a watch zone or split calories across midnight.
    static func day(for r: HealthRecord, calendar: Calendar) -> Date? {
        guard r.startMs <= r.endMs else { return nil }
        let counter = isWearCalorieCounter(r)
        let timestamp = counter || (r.kind == "steps" && r.values["dailyTotal"] != nil) ? r.endMs : r.startMs
        let date = Date(timeIntervalSince1970: Double(timestamp) / 1000)
        guard counter, let raw = r.values["dailyUtcOffsetMinutes"] else {
            return calendar.startOfDay(for: date)
        }
        guard let minutes = Int(exactly: raw), (-840...840).contains(minutes),
              let zone = TimeZone(secondsFromGMT: minutes * 60) else { return nil }
        var capture = calendar
        capture.timeZone = zone
        return calendar.date(from: capture.dateComponents([.era, .year, .month, .day], from: date))
            .map { calendar.startOfDay(for: $0) }
    }

    private enum CalorieBasis: Int { case total, active, unspecified }
    private static func calorieBasis(_ row: HealthRecord) -> CalorieBasis? {
        let bmr = row.values["includesBmr"], active = row.values["active"]
        if bmr == 1 { return active == 1 ? nil : .total }
        if bmr == 0 || (bmr == nil && active == 1) { return .active }
        return bmr == nil && active == nil ? .unspecified : nil
    }

    static func calorieTotal(on day: Date, in records: [HealthRecord], asOf now: Date,
                             calendar: Calendar) -> (value: Double, lastDate: Date, includesBMR: Bool)? {
        let wanted = calendar.startOfDay(for: day)
        let cutoff = now.timeIntervalSince1970 * 1000
        let current = records.filter { r in
            r.kind == "calories" && Double(r.endMs) <= cutoff && Self.day(for: r, calendar: calendar) == wanted &&
                calorieBasis(r) != nil &&
                (isWearCalorieCounter(r) || r.values["kcal"].map({ (0...20_000).contains($0) }) == true)
        }
        // Most callers already pass one selected stream. Raw authorized snapshots can
        // contain several: choose one current source; never sum different providers.
        let groups = Dictionary(grouping: current, by: HealthDashboardTileSources.Identity.init)
        guard let rows = groups.sorted(by: { a,b in
            let aw = a.key.family == "wear", bw = b.key.family == "wear"
            if aw != bw { return aw }
            let at = a.value.map(\.endMs).max() ?? 0, bt = b.value.map(\.endMs).max() ?? 0
            return at == bt ? a.key.sortKey < b.key.sortKey : at > bt
        }).first?.value,
              let selectedBasis = rows.compactMap({ calorieBasis($0)?.rawValue }).min() else { return nil }
        var unique = [String: HealthRecord]()
        for row in rows where calorieBasis(row)?.rawValue == selectedBasis {
            if let previous = unique.updateValue(row, forKey: row.id), previous != row {
                return nil // conflicting readings of the same source/record; do not pick an arbitrary value
            }
        }
        let sample = unique.values.compactMap { r -> HealthTrendObservation? in
            let end = Date(timeIntervalSince1970: Double(r.endMs) / 1000)
            if isWearCalorieCounter(r), let count = r.values["dailyTotal"] {
                return .init(.totalKcal, r.source, end, count, basis: .dayCounter)
            }
            guard let delta = r.values["kcal"] else { return nil }
            return .init(selectedBasis == CalorieBasis.active.rawValue ? .activeKcal : .totalKcal,
                         r.source, Date(timeIntervalSince1970: Double(r.startMs) / 1000), delta, end: end, basis: .delta)
        }
        let cutoffDate = sample.filter { $0.basis == .dayCounter }.map(\.end).max()
        let latest = sample.filter { observation in
            guard observation.basis == .delta, let cutoffDate else { return true }
            return observation.start >= cutoffDate && observation.end > cutoffDate
        }.map(\.end).max()
        guard let total = HealthTrendSeries.additiveTotal(sample), let last = latest else { return nil }
        return (total, last, selectedBasis == CalorieBasis.total.rawValue)
    }

    /// Daily snapshots already include prior interval deltas. Resume summing only after the last snapshot.
    static func todayTotal(for kind: String, in records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current) -> (value: Double, lastDate: Date)? {
        let key: String
        switch kind {
        case "steps": key = "steps"
        case "distance": key = "meters"
        case "calories":
            return calorieTotal(on: now, in: records, asOf: now, calendar: calendar).map { ($0.value, $0.lastDate) }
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
