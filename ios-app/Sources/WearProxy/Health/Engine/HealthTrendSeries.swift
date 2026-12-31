import Foundation

/// Local display only. A missing bucket is nil, never a zero or a carried-forward sample.
enum HealthTrendPeriod: String, CaseIterable, Hashable, Sendable { case day, week, month }
enum HealthTrendMetric: String, CaseIterable, Hashable, Sendable {
    case energy, steps, distance, totalKcal, activeKcal, floors, daylight, heart, resting, rmssd, sdnn, stress
    case fat, muscle, phase, water, wristTemp, temp, oxygen, breathing, sweatLoss, respiratoryRate, vo2Max
    var additive: Bool { [.steps, .distance, .activeKcal, .totalKcal, .floors, .daylight].contains(self) }
    var unit: String {
        switch self {
        case .breathing: return LoxisL10n.tr("health.unit.s")
        case .sweatLoss: return LoxisL10n.tr("health.unit.ml")
        case .respiratoryRate: return LoxisL10n.tr("health.unit.per_min")
        case .vo2Max: return LoxisL10n.tr("health.unit.ml_kg_min")
        case .distance: return LoxisL10n.tr("health.unit.m")
        case .activeKcal, .totalKcal: return LoxisL10n.tr("health.unit.kcal")
        case .daylight: return LoxisL10n.tr("health.unit.min")
        case .heart, .resting: return LoxisL10n.tr("health.unit.bpm")
        case .rmssd, .sdnn: return LoxisL10n.tr("health.unit.ms")
        case .fat, .oxygen: return "%"
        case .muscle: return LoxisL10n.tr("health.unit.kg")
        case .phase: return "°"
        case .wristTemp, .temp: return "°C"
        default: return ""
        }
    }
    static func metrics(for kind: String) -> [Self] {
        switch kind {
        case "energy": return [.energy]
        case "steps": return [.steps]
        case "distance": return [.distance]
        case "calories": return [.totalKcal, .activeKcal]
        case "floors": return [.floors]
        case "daylight": return [.daylight]
        case "heartRate": return [.heart, .resting]
        case "restingHeartRate": return [.resting, .heart]
        case "hrv": return [.rmssd, .sdnn]
        case "stress": return [.stress, .rmssd, .sdnn]
        case "bia": return [.fat, .muscle]
        case "mfbia": return [.phase, .water]
        case "skinTemp": return [.wristTemp, .temp]
        case "spo2": return [.oxygen]
        case "breathing": return [.breathing]
        case "sweatLoss": return [.sweatLoss]
        case "respiratoryRate": return [.respiratoryRate]
        case "vo2Max": return [.vo2Max]
        default: return []
        }
    }
}
/// Cache invalidation key for a visible chart. Equal publications coalesce; a new content
/// revision, privacy boundary or explicit retry schedules exactly one replacement read.
struct HealthTrendHistoryRequest: Equatable {
    let period: HealthTrendPeriod
    let version: HealthDashboardSnapshotVersion
    let visibility: UUID
    let retry: Int

    init?(metric: HealthTrendMetric, period: HealthTrendPeriod, version: HealthDashboardSnapshotVersion,
          visibility: UUID, retry: Int) {
        guard (period == .month && metric == .energy) || (period != .day && metric == .temp) else { return nil }
        self.period = period; self.version = version; self.visibility = visibility; self.retry = retry
    }
}

enum HealthTrendBasis: Hashable, Sendable { case point, flaggedPoint, delta, dayValue, dayCounter }
struct HealthTrendObservation: Hashable, Sendable {
    let metric: HealthTrendMetric
    let source: String
    let start: Date
    let end: Date
    let value: Double
    let basis: HealthTrendBasis
    let captureDay: Date?
    init(_ metric: HealthTrendMetric, _ source: String, _ start: Date, _ value: Double,
         end: Date? = nil, basis: HealthTrendBasis = .point, captureDay: Date? = nil) {
        self.metric = metric; self.source = source; self.start = start
        self.end = end ?? start; self.value = value; self.basis = basis; self.captureDay = captureDay
    }
}
struct HealthTrendSlot: Identifiable {
    let id: Date
    let end: Date
    var value: Double?
    var minimum: Double?
    var maximum: Double?
    var run = 0
    /// Retained low-quality readings are individual observations, never inputs to an average.
    var flagged: [HealthTrendObservation] = []
    var midpoint: Date { id.addingTimeInterval(end.timeIntervalSince(id) / 2) }
    /// Explicit temporal edges: a width ratio on a continuous Date scale has no categorical bandwidth.
    var barInterval: DateInterval {
        let pad = end.timeIntervalSince(id) * 0.17
        return DateInterval(start: id.addingTimeInterval(pad), end: end.addingTimeInterval(-pad))
    }
}
enum HealthTrendSeries {
    /// Reconcile one source/bin; an overlapping conflict is unknown, not a partial total.
    static func additiveTotal(_ rows: [HealthTrendObservation]) -> Double? {
        // Snapshots already include earlier deltas. Do not sum overlapping or replayed batches.
        let snapshots = rows.filter { $0.basis == .dayCounter && $0.value >= 0 }
        let baseline = snapshots.map(\.value).max(), latest = snapshots.map(\.end).max()
        let deltas = rows.filter {
            $0.basis == .delta && $0.value >= 0 &&
            (latest == nil || ($0.start >= (latest ?? $0.start) && $0.end > (latest ?? $0.end)))
        }.sorted { $0.start == $1.start ? $0.end < $1.end : $0.start < $1.start }
        var total = baseline ?? 0, previous: HealthTrendObservation?, conflict = false
        for d in deltas {
            if let prev = previous {
                if prev.start == d.start && prev.end == d.end && prev.value == d.value { continue }
                if d.start < prev.end || (d.start == prev.start && d.end == prev.end) {
                    conflict = true; break
                }
            }
            total += d.value; previous = d
        }
        return !conflict && total.isFinite && (baseline != nil || previous != nil) ? total : nil
    }

    static func intervals(_ period: HealthTrendPeriod, now: Date, calendar: Calendar) -> [DateInterval] {
        let today = calendar.startOfDay(for: now)
        guard let tomorrow = calendar.date(byAdding: .day, value: 1, to: today) else { return [] }
        if period == .day {
            var result: [DateInterval] = [], start = today
            while start < tomorrow {
                guard let hour = calendar.dateInterval(of: .hour, for: start), hour.end > start else { break }
                let end = min(hour.end, tomorrow)
                result.append(DateInterval(start: start, end: end)); start = end
            }
            return result
        }
        return (0..<(period == .week ? 7 : 30)).reversed().compactMap { offset in
            guard let day = calendar.date(byAdding: .day, value: -offset, to: today) else { return nil }
            return calendar.dateInterval(of: .day, for: day)
        }
    }

    /// A source only qualifies for this menu if it has a reading in the displayed interval.
    /// Never relabel a Samsung measurement as Wear OS, even when it is the only source.
    static func visibleSources(_ rows: [HealthTrendObservation], metric: HealthTrendMetric,
                               period: HealthTrendPeriod, now: Date, calendar: Calendar) -> [String] {
        guard let floor = intervals(period, now: now, calendar: calendar).first?.start else { return [] }
        let candidates = Dictionary(grouping: rows.filter { $0.metric == metric && ($0.captureDay ?? $0.end) >= floor && $0.end <= now &&
            $0.start <= $0.end && $0.value.isFinite }, by: \.source)
        return candidates.compactMap { (source, samples) -> String? in
            let plotted = slots(samples, metric: metric, source: source, period: period, now: now, calendar: calendar)
            if plotted.contains(where: { $0.value != nil || !$0.flagged.isEmpty }) { return source }
            // Hourly charts can also display a real, separately identified day summary.
            if period == .day && samples.contains(where: { $0.basis == .dayValue || $0.basis == .dayCounter }),
               slots(samples, metric: metric, source: source, period: .week, now: now, calendar: calendar).last?.value != nil {
                return source
            }
            return nil
        }.sorted { lhs, rhs in
            let lw = lhs == "wear", rw = rhs == "wear"
            return lw == rw ? lhs < rhs : lw
        }
    }

    static func slots(_ observations: [HealthTrendObservation], metric: HealthTrendMetric, source: String,
                      period: HealthTrendPeriod, now: Date, calendar: Calendar) -> [HealthTrendSlot] {
        let bins = intervals(period, now: now, calendar: calendar)
        var groups = Array(repeating: [HealthTrendObservation](), count: bins.count)
        let starts = Dictionary(uniqueKeysWithValues: bins.enumerated().map { ($0.element.start, $0.offset) })
        for o in observations where o.metric == metric && o.source == source && o.value.isFinite &&
            o.start <= o.end && o.end <= now {
            if period == .day && (o.basis == .dayCounter || o.basis == .dayValue) { continue }
            let t = o.basis == .delta ? o.start : (o.captureDay ?? o.end)
            guard let bin = calendar.dateInterval(of: period == .day ? .hour : .day, for: t),
                  let i = starts[bin.start], o.basis != .delta || o.end <= bins[i].end else { continue }
            groups[i].append(o)
        }
        var run = 0
        return bins.enumerated().map { i, bin in
            var slot = HealthTrendSlot(id: bin.start, end: bin.end)
            let rows = groups[i]
            if metric.additive {
                if let total = additiveTotal(rows) {
                    slot.value = total; slot.minimum = total; slot.maximum = total
                }
            } else {
                slot.flagged = rows.filter { $0.basis == .flaggedPoint }.sorted { $0.end < $1.end }
                let values = rows.filter { $0.basis != .flaggedPoint }.map(\.value)
                if !values.isEmpty {
                    slot.minimum = values.min(); slot.maximum = values.max()
                    slot.value = values.reduce(0,+) / Double(values.count)
                }
            }
            if slot.value == nil { run += 1 }
            slot.run = run; return slot
        }
    }
}

extension HealthTrendSeries {
    struct HistoryBounds {
        let sleepFloorMs, activityFloorMs, nowMs: Int64
    }
    static func monthHistoryBounds(now: Date, calendar: Calendar, weekTemperature: Bool = false) -> HistoryBounds? {
        guard let sleep = calendar.date(byAdding: .day, value: weekTemperature ? -23 : -46, to: now),
              let activity = calendar.date(byAdding: .day, value: -60, to: now) else { return nil }
        return .init(sleepFloorMs: Int64(sleep.timeIntervalSince1970*1000),
                     activityFloorMs: Int64(activity.timeIntervalSince1970*1000),
                     nowMs: Int64(now.timeIntervalSince1970*1000))
    }
    static func monthNeeds(_ row: HealthRecord, bounds: HistoryBounds) -> Bool {
        guard HealthLocalImportPolicy.isNative(row.source) else { return false }
        if row.kind == "activityDayV1" { return (bounds.activityFloorMs...bounds.nowMs).contains(row.startMs) }
        guard row.isSleepFeature || row.kind == "sleepState" || row.kind == "overnightWindow" else { return false }
        // Include whole sessions by the authoritative session start, never an arbitrary suffix of epochs.
        let start = SleepSessionPartition.sessionStart(row) ?? row.startMs
        return (bounds.sleepFloorMs...bounds.nowMs).contains(start)
    }

    /// One eligible main night per civil day, with seven separate earlier nights from the same source.
    static func temperatureDeltas(nights: [(Date, [String: Double])], calendar: Calendar) -> [HealthTrendObservation] {
        let daily = Dictionary(grouping: nights) { calendar.startOfDay(for: $0.0) }
            .compactMapValues { $0.count == 1 ? $0.first : nil }
        return daily.flatMap { day, entry -> [HealthTrendObservation] in
            guard let floor = calendar.date(byAdding: .day, value: -14, to: day) else { return [] }
            return entry.1.compactMap { source, value in
                guard value.isFinite else { return nil }
                let values = daily.compactMap { date, other -> Double? in
                    guard floor <= date, date < day, let reading = other.1[source], reading.isFinite else { return nil }
                    return reading
                }.sorted()
                guard values.count >= 7 else { return nil }
                let mid = values.count / 2
                let baseline = values.count.isMultiple(of: 2) ? (values[mid-1] + values[mid]) / 2 : values[mid]
                return HealthTrendObservation(.temp, source, entry.0, value - baseline, basis: .dayValue)
            }
        }
    }

    /// Only call with the display snapshot already filtered by account, connected peer,
    /// import ownership/consent and protected-data state. This adapter never opens a store.
    static func observations(records: [HealthRecord], nights: [HealthNightSummary], energy: [EnergyDashboardDay],
                             metric: HealthTrendMetric, now: Date, calendar: Calendar) -> [HealthTrendObservation] {
        var result: [HealthTrendObservation] = []
        if metric == .energy {
            for day in energy {
                guard let score = day.displayedScore, (0...100).contains(score),
                      let zoneID = day.timeZoneIdentifier, let zone = TimeZone(identifier: zoneID) else { continue }
                // A score is a capture civil day, not a midnight sample in the viewer's zone.
                var capture = calendar; capture.timeZone = zone
                guard let date = calendar.date(from: capture.dateComponents([.year,.month,.day], from: day.id)),
                      date <= now else { continue }
                result.append(.init(.energy,"loxis",date,Double(score),basis:.dayValue))
            }
            return result
        }
        if metric == .temp {
            let selected = nights.filter { $0.end <= now }
            return temperatureDeltas(nights: selected.map { ($0.end, $0.trendWristMedians) }, calendar: calendar)
        }
        let floor = calendar.date(byAdding: .day, value: -30, to: calendar.startOfDay(for: now)) ?? now
        let endTime = now.timeIntervalSince1970 * 1000, floorTime = floor.timeIntervalSince1970 * 1000
        var seen = Set<String>(), mf: [String:[HealthRecord]] = [:]
        for r in records where Double(r.endMs) >= floorTime && Double(r.endMs) <= endTime && r.startMs <= r.endMs {
            // Keep native inputs and each external provider/device apart; never sum all sources.
            let sourceFamily: String
            switch r.source {
            case "wear", "samsung": sourceFamily = r.source
            case "googleHealth": guard r.googleAccountNamespace != nil else { continue }; sourceFamily = "google"
            case "appleHealthImport": sourceFamily = "apple"
            case "fileImport":
                guard HealthLocalImportPolicy.archivedVitals.contains(r.kind),
                      r.importSourceID != nil, (try? r.validate()) != nil else { continue }
                sourceFamily = "file"
            default: continue
            }
            let src = r.importSourceID.map { sourceFamily + ":" + $0 } ?? sourceFamily
            guard seen.insert(src + "/" + r.id).inserted else { continue }
            let start = Date(timeIntervalSince1970: Double(r.startMs) / 1000)
            let end = Date(timeIntervalSince1970: Double(r.endMs) / 1000)
            func emit(_ key: String, _ range: ClosedRange<Double>, _ basis: HealthTrendBasis = .point) {
                guard let v = r.values[key], v.isFinite, range.contains(v) else { return }
                result.append(.init(metric,src,basis == .delta ? start : end,v,end:end,basis:basis))
            }
            switch (metric, r.kind) {
            case (.steps,"steps"):
                emit("dailyTotal",0...1_000_000,.dayCounter)
                // A counter correction is instantaneous and cannot be placed in any hour.
                // slots() admits measured deltas only when wholly contained in the selected bin;
                // daily reconciliation ignores deltas already covered by its counter snapshot.
                if r.endMs > r.startMs { emit("steps",0...1_000_000,.delta) }
            case (.distance,"distance"):
                if r.endMs > r.startMs || r.values["dailyTotal"] == nil { emit("meters",0...1_000_000,.delta) }
                emit("dailyTotal",0...1_000_000,.dayCounter)
            case (.totalKcal,"calories") where r.values["includesBmr"] == 1 && r.values["active"] != 1:
                if HealthDailyTotals.isWearCalorieCounter(r), let count = r.values["dailyTotal"] {
                    guard let day = HealthDailyTotals.day(for: r, calendar: calendar) else { continue }
                    result.append(.init(metric, src, end, count, basis: .dayCounter, captureDay: day))
                    // Only a measured, contained interval belongs on the hourly graph.
                    if start < end && calendar.startOfDay(for: start) == day && calendar.startOfDay(for: end) == day {
                        emit("kcal",0...20_000,.delta)
                    }
                } else if r.endMs > r.startMs || r.values["dailyTotal"] == nil {
                    emit("kcal",0...20_000,.delta)
                }
            case (.activeKcal,"calories"):
                // An absent includesBmr is NOT proof that this is active-only energy.
                if r.values["includesBmr"] == 0 || (r.values["includesBmr"] == nil && r.values["active"] == 1) {
                    // WHS daily calories are total (including BMR). An active-only
                    // sample proves its own kcal, never a WHS cumulative day value.
                    emit("kcal",0...20_000,.delta)
                }
            case (.floors,"floors"): emit("floors",0...10_000,.delta)
            case (.daylight,"daylight"): emit("daylightMinutes",0...1440,.delta)
            case (.heart,"heartRate") where r.quality == "measured": emit("bpm",1...300)
            case (.resting,"restingHeartRate"), (.respiratoryRate,"respiratoryRate"):
                guard r.quality == "measured" else { continue }
                let key = metric == .resting ? "bpm" : "breathsPerMinute"
                let range: ClosedRange<Double> = metric == .resting ? 1...300 : 0.1...100
                if sourceFamily == "google" {
                    // Provider resting HR is a civil-date aggregate; legacy UTC anchors alone are not proof.
                    var civil = Calendar(identifier: .gregorian); civil.timeZone = calendar.timeZone
                    if let y = r.values["calendarYear"].flatMap(Int.init(exactly:)),
                       let m = r.values["calendarMonth"].flatMap(Int.init(exactly:)),
                       let d = r.values["calendarDay"].flatMap(Int.init(exactly:)),
                       let date = civil.date(from: DateComponents(year:y,month:m,day:d)),
                       let v = r.values[key], range.contains(v) {
                        result.append(.init(metric,src,date,v,basis:.dayValue))
                    }
                } else { emit(key,range) }
            case (.rmssd,"hrv") where r.quality == "measured": emit("rmssdMs",0.001...1700)
            case (.sdnn,"hrv") where r.quality == "measured": emit("sdnnMs",0.001...1700)
            case (.rmssd,"stress"), (.sdnn,"stress"):
                // These values come from the same measured stress-session sensor
                // fields displayed on the HRV tile. Do not count a nearby native
                // HRV reading twice or create a stress score from these values.
                let assessment = StressIndexPresentation(r)
                guard assessment.status != .invalid else { continue }
                let key = metric == .rmssd ? "rmssdMs" : "sdnnMs"
                guard let value = metric == .rmssd ? assessment.rmssdMs : assessment.sdnnMs,
                      (0.001...1700).contains(value) else { continue }
                let duplicate = records.contains { sample in
                    guard sample.kind == "hrv", sample.source == r.source,
                          sample.quality == "measured", let v = sample.values[key],
                          v.isFinite, (0.001...1700).contains(v) else { return false }
                    return abs(Double(sample.endMs) - Double(r.endMs)) <= 30_000
                }
                guard !duplicate else { continue }
                let basis: HealthTrendBasis
                switch assessment.status {
                case .automaticHRV, .scored, .buildingBaseline: basis = .point
                default: basis = .flaggedPoint
                }
                result.append(.init(metric, src, end, value, basis: basis))
            case (.breathing,"breathing"): emit("durationSec",0.001...86_400)
            case (.sweatLoss,"sweatLoss"): emit("sweatLossMl",0...20_000)
            case (.vo2Max,"vo2Max") where r.quality == "measured": emit("mlKgMin",0.1...150)
            case (.stress,"stress"):
                let assessment = StressIndexPresentation(r)
                if assessment.method == .pairedV2, case let .scored(v) = assessment.status {
                    result.append(.init(.stress,src,end,Double(v)))
                }
            case (.fat,"bia"): emit("bodyFatPercent",0...100)
            case (.muscle,"bia"): emit("skeletalMuscleMassKg",0...300)
            case (.phase,"mfbia"), (.water,"mfbia"):
                mf[src,default:[]].append(r)
            case (.wristTemp,"skinTemp") where r.quality == "measured":
                // Match the watch's measured skin channel. Ambient and nightly deltas are not substitutes.
                emit("celsius",10...45)
            case (.oxygen,"spo2"):
                guard let pct = r.values["percent"], (1...100).contains(pct) else { continue }
                // A terminal Samsung reading can be retained with accuracy == 0. Do not silently
                // discard it or mix it into a trend; explicit sensor errors are not a measurement.
                if let accuracy = r.values["accuracy"], accuracy < 0 { continue }
                let flagged = r.quality != "measured" || (sourceFamily != "google" &&
                    (r.values["accuracy"] == 0 || pct <= 75))
                emit("percent",1...100,flagged ? .flaggedPoint : .point)
            default: break
            }
        }
        for (src, rows) in mf {
            for reading in MfBiaTrendSummary.analyze(records: rows)?.history ?? [] {
                let x = metric == .phase ? reading.phaseAngle50kDeg : reading.estimatedEcwTbwRatio
                if x.isFinite { result.append(.init(metric,src,reading.date,x)) }
            }
        }
        return result
    }
}

/// A commit is incremental, not the complete day's history. Keep only current-authority
/// evidence in process memory; never seed from the widget's persisted scalar.
struct HealthWidgetStepLedger {
    private struct Source {
        var counter: HealthTrendObservation?
        var pending = Set<HealthTrendObservation>()
        var missingThrough: Date?
        var total: Int?

        mutating func merge(_ incoming: [HealthTrendObservation]) {
            let newer = incoming.filter { $0.basis == .dayCounter }.max {
                $0.end == $1.end ? $0.value < $1.value : $0.end < $1.end
            }
            if let newer, counter.map({ newer.end > $0.end || (newer.end == $0.end && newer.value > $0.value) }) ?? true {
                counter = newer
                pending = pending.filter { $0.start >= newer.end }
                if let missingThrough, newer.end >= missingThrough { self.missingThrough = nil }
            }
            for d in incoming where d.basis == .delta && d.end > d.start && d.value > 0 {
                guard counter.map({ d.start >= $0.end }) ?? true,
                      missingThrough.map({ d.end > $0 }) ?? true else { continue }
                pending.insert(d)
                // A bounded cache must not silently discard evidence and publish a lower total.
                // Only a real counter covering the discarded interval can make it complete again.
                if pending.count > 2_048 {
                    missingThrough = pending.map(\.end).max()
                    pending.removeAll(keepingCapacity: true)
                }
            }
            guard let counter, missingThrough == nil,
                  let sum = HealthTrendSeries.additiveTotal([counter] + Array(pending)),
                  let n = Int(exactly: sum), (0...250_000).contains(n) else { total = nil; return }
            total = n
        }
    }

    private var origin: String?, day: Date?, zone: String?
    private var sources: [String: Source] = [:]
    init() {}

    /// Caller supplies only committed rows for the same verified peer/consent origin.
    /// Empty means unknown, never zero. A provider's counter cannot anchor another's deltas.
    mutating func ingest(_ rows: [HealthRecord], origin: String, now: Date, calendar: Calendar) -> Int? {
        let day = calendar.startOfDay(for: now), zone = calendar.timeZone.identifier
        if self.origin != origin || self.day != day || self.zone != zone {
            sources.removeAll(); self.origin = origin; self.day = day; self.zone = zone
        }
        let measured = rows.filter { $0.kind == "steps" && $0.quality == "measured" &&
            ($0.source == "wear" || $0.source == "samsung") && $0.importSourceID == nil && $0.googleAccountNamespace == nil }
        let input = HealthTrendSeries.observations(records: measured, nights: [], energy: [], metric: .steps,
            now: now, calendar: calendar).filter {
                $0.start >= day && $0.value <= 250_000 && Int(exactly: $0.value) != nil
            }
        for (name, observations) in Dictionary(grouping: input, by: \.source) {
            sources[name, default: Source()].merge(observations)
        }
        // The native writer publishes wear. If another watch source also reports steps,
        // select one measured anchored stream rather than summing both.
        if let wear = sources["wear"], wear.counter != nil { return wear.total }
        return sources["samsung"]?.total
    }
}
