//
// HealthVitalsGridView.swift — unified, customizable Health overview.
//
// The dashboard supplies authorized snapshot records and action callbacks.
// Tile layout is a device preference, independent of watch identity and data.
//

import Foundation
import SwiftUI
import UIKit
import UniformTypeIdentifiers

// MARK: - Vital and summary tile catalog

/// Central registry of every vital the Loxis watch can record: titles, icons, tints,
/// daily-total aggregation, and the persisted tile order.
enum HealthVitalCatalog {
    static let allKinds = HealthDashboardTileLayout.allKinds
    static let defaultOrder = HealthDashboardTileLayout.defaultOrder

    /// Kinds the watch can measure on demand (mirrors the wire protocol's `measures` set).
    static let measurableKinds: Set<String> = [
        "heartRate", "bia", "mfbia", "spo2", "skinTemp", "ecg", "hrv", "stress", "breathing", "sweatLoss",
    ]

    /// Kinds shown as a running total for the current day rather than a point-in-time reading.
    static let dailyTotalKinds: Set<String> = ["steps", "distance", "calories", "floors", "daylight"]

    static func metricTitle(for kind: String) -> String {
        switch kind {
        case "energy": return LoxisL10n.tr("health.energy.title")
        case "workouts": return LoxisL10n.tr("health.workout.title")
        case "steps": return LoxisL10n.tr("health.workout.steps")
        case "heartRate": return LoxisL10n.tr("health.feature.heart_rate")
        case "restingHeartRate": return LoxisL10n.tr("health.google.restingHeartRate")
        case "respiratoryRate": return LoxisL10n.tr("health.google.respiratoryRate")
        case "vo2Max": return LoxisL10n.tr("health.google.vo2Max")
        case "sleep": return LoxisL10n.tr("health.feature.sleep")
        case "bia": return LoxisL10n.tr("health.vital.body_composition")
        case "spo2": return LoxisL10n.tr("health.google.bloodOxygen")
        case "hrv": return LoxisL10n.tr("health.vital.hrv")
        case "stress": return LoxisL10n.tr("health.vital.stress")
        case "skinTemp": return LoxisL10n.tr("health.vital.wrist_temp")
        case "ecg": return LoxisL10n.tr("health.google.ecg")
        case "breathing": return LoxisL10n.tr("health.vital.guided_breathing")
        case "mfbia": return LoxisL10n.tr("health.mfbia.title")
        case "sweatLoss": return LoxisL10n.tr("health.vital.run_sweat")
        case "distance": return LoxisL10n.tr("health.workout.distance")
        case "calories": return LoxisL10n.tr("health.workout.calories")
        case "floors": return LoxisL10n.tr("health.trend.floors")
        case "daylight": return LoxisL10n.tr("health.daylight.title")
        default: return LoxisL10n.tr("health.vital.measurement")
        }
    }

    static func metricIcon(for kind: String) -> String {
        switch kind {
        case "energy": return "bolt.heart.fill"
        case "workouts": return "figure.run"
        case "steps": return "figure.walk"
        case "heartRate": return "heart.fill"
        case "sleep": return "moon.stars.fill"
        case "bia": return "figure.stand"
        case "spo2": return "lungs.fill"
        case "hrv": return "waveform.path.ecg.rectangle"
        case "stress": return "brain.head.profile"
        case "skinTemp": return "thermometer.medium"
        case "ecg": return "waveform.path.ecg"
        case "breathing": return "wind"
        case "mfbia": return "bolt.horizontal.circle.fill"
        case "sweatLoss": return "drop.fill"
        case "distance": return "figure.run"
        case "calories": return "flame.fill"
        case "floors": return "stairs"
        case "daylight": return "sun.max.fill"
        default: return "waveform"
        }
    }

    static func metricTint(for kind: String) -> Color {
        switch kind {
        case "energy": return .blue
        case "workouts": return .teal
        case "steps": return .orange
        case "heartRate": return .red
        case "bia": return .indigo
        case "spo2": return .blue
        case "hrv": return .teal
        case "stress": return .mint
        case "skinTemp": return .orange
        case "ecg": return .pink
        case "breathing": return .cyan
        case "mfbia": return .purple
        case "sweatLoss": return .cyan
        case "distance": return .green
        case "calories": return .orange
        case "floors": return .yellow
        case "daylight": return .yellow
        default: return .indigo
        }
    }

    static func todayTotal(for kind: String, in records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current) -> (value: Double, lastDate: Date)? {
        HealthDailyTotals.todayTotal(for: kind, in: records, now: now, calendar: calendar)
    }

    static func caloriesIncludeBmr(in records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current) -> Bool {
        records.contains {
            $0.kind == "calories" && $0.values["includesBmr"] == 1 &&
                calendar.isDate(Date(timeIntervalSince1970: Double($0.startMs) / 1000), inSameDayAs: now)
        }
    }

    /// A clustered walking/activity bout derived from consecutive `steps` interval records.
    struct StepActivityPeriod: Identifiable, Equatable {
        let startMs: Int64
        let endMs: Int64
        let steps: Int

        var id: String { "\(startMs)-\(endMs)-\(steps)" }
        var startDate: Date { Date(timeIntervalSince1970: Double(startMs) / 1000) }
        var endDate: Date { Date(timeIntervalSince1970: Double(endMs) / 1000) }
    }

    /// Clusters consecutive `steps` interval records on the same local day into walking /
    /// activity periods whenever the gap between `prev.endMs` and `next.startMs` is within
    /// `gapSeconds` (default 5 min). Records with `steps <= 0` (such as `dailyTotal`-only
    /// calibration snapshots) are skipped so they never double-count or create empty rows.
    /// Results are sorted newest-first.
    static func stepActivityPeriods(
        in records: [HealthRecord],
        gapSeconds: TimeInterval = 300,
        calendar: Calendar = .current
    ) -> [StepActivityPeriod] {
        let gapMs = Int64(max(0, gapSeconds) * 1000)
        var intervals: [(startMs: Int64, endMs: Int64, steps: Double)] = []
        intervals.reserveCapacity(records.count)
        for record in records where record.kind == "steps" {
            guard let delta = record.values["steps"], delta.isFinite, delta > 0 else { continue }
            // Pure calibration snapshots have no positive step delta; also guard against
            // any zero-duration snapshot that mirrors dailyTotal verbatim.
            if let daily = record.values["dailyTotal"], daily.isFinite, record.startMs == record.endMs, delta >= daily {
                continue
            }
            let startMs = min(record.startMs, record.endMs)
            let endMs = max(record.startMs, record.endMs)
            intervals.append((startMs, endMs, delta))
        }
        guard !intervals.isEmpty else { return [] }
        intervals.sort { lhs, rhs in
            if lhs.startMs != rhs.startMs { return lhs.startMs < rhs.startMs }
            return lhs.endMs < rhs.endMs
        }

        var merged: [(startMs: Int64, endMs: Int64, steps: Double)] = []
        for entry in intervals {
            if let last = merged.last {
                let lastEndDate = Date(timeIntervalSince1970: Double(last.endMs) / 1000)
                let entryStartDate = Date(timeIntervalSince1970: Double(entry.startMs) / 1000)
                let sameDay = calendar.isDate(lastEndDate, inSameDayAs: entryStartDate)
                let withinGap = entry.startMs - last.endMs <= gapMs
                if sameDay && withinGap {
                    merged[merged.count - 1] = (
                        startMs: last.startMs,
                        endMs: max(last.endMs, entry.endMs),
                        steps: last.steps + entry.steps
                    )
                    continue
                }
            }
            merged.append(entry)
        }

        return merged
            .compactMap { item -> StepActivityPeriod? in
                let rounded = Int(item.steps.rounded())
                guard rounded > 0 else { return nil }
                return StepActivityPeriod(startMs: item.startMs, endMs: item.endMs, steps: rounded)
            }
            .sorted { lhs, rhs in
                if lhs.endMs != rhs.endMs { return lhs.endMs > rhs.endMs }
                return lhs.startMs > rhs.startMs
            }
    }

    /// Most recent record of a kind by end time (then start time), regardless of input order.
    static func latestRecord(for kind: String, in records: [HealthRecord]) -> HealthRecord? {
        if kind == "stress" { return StressIndexPresentation.latestRecord(records) }
        var best: HealthRecord?
        for record in records where record.kind == kind {
            if let current = best {
                if (record.endMs, record.startMs) > (current.endMs, current.startMs) { best = record }
            } else {
                best = record
            }
        }
        return best
    }
}

// MARK: - Persisted tile order

extension HealthVitalCatalog {
    static let orderStorageKey = HealthDashboardTileLayout.orderKey
    static let wideStorageKey = HealthDashboardTileLayout.wideKey

    static func loadOrder(defaults: UserDefaults = .standard) -> [String] {
        HealthDashboardTileLayout.readOrder(defaults: defaults)
    }

    static func saveOrder(_ order: [String], defaults: UserDefaults = .standard) {
        defaults.set(order, forKey: orderStorageKey)
    }

    static func loadWideKinds(defaults: UserDefaults = .standard) -> Set<String> {
        HealthDashboardTileLayout.readWide(defaults: defaults)
    }

    static func saveWideKinds(_ kinds: Set<String>, defaults: UserDefaults = .standard) {
        defaults.set(Array(kinds).sorted(), forKey: wideStorageKey)
    }
}

// MARK: - Snapshot & number formatting

enum HealthVitalFormat {
    static func number(_ value: Double, fraction: ClosedRange<Int> = 0...1) -> String {
        value.formatted(.number.precision(.fractionLength(fraction)))
    }

    /// "72 bpm", "98%", "36.4 °C" — matches the dashboard's reading style.
    static func joined(_ value: Double, _ unit: String, fraction: ClosedRange<Int> = 0...1) -> String {
        let text = number(value, fraction: fraction)
        if unit.isEmpty || unit == "%" || unit == "°" { return text + unit }
        return text + " " + Self.unit(unit)
    }

    /// Localize display units only; record values and protocol unit identifiers are unchanged.
    static func unit(_ raw: String) -> String {
        switch raw {
        case "bpm": return LoxisL10n.tr("health.unit.bpm")
        case "ms": return LoxisL10n.tr("health.unit.ms")
        case "min": return LoxisL10n.tr("health.unit.min")
        case "h": return LoxisL10n.tr("health.unit.h")
        case "s": return LoxisL10n.tr("health.unit.s")
        case "d": return LoxisL10n.tr("health.unit.d")
        case "kcal": return LoxisL10n.tr("health.unit.kcal")
        case "kg": return LoxisL10n.tr("health.unit.kg")
        case "m": return LoxisL10n.tr("health.unit.m")
        case "km": return LoxisL10n.tr("health.unit.km")
        case "L": return LoxisL10n.tr("health.unit.l")
        case "mL": return LoxisL10n.tr("health.unit.ml")
        case "/min": return LoxisL10n.tr("health.unit.per_min")
        case "mL/kg/min": return LoxisL10n.tr("health.unit.ml_kg_min")
        case "Hz": return LoxisL10n.tr("health.unit.hz")
        case "kHz": return LoxisL10n.tr("health.unit.khz")
        default: return raw
        }
    }

    static func duration(minutes: Int) -> String {
        let hours = minutes / 60
        let remainder = minutes % 60
        let hourText = joined(Double(hours), "h", fraction: 0...0)
        let minuteText = joined(Double(remainder), "min", fraction: 0...0)
        return hours == 0 ? minuteText : (remainder == 0 ? hourText : LoxisL10n.tr("health.vital.duration_pair", hourText, minuteText))
    }

    static func breath(seconds: Double) -> String {
        guard seconds >= 60 else { return joined(Double(Int(seconds)), "s", fraction: 0...0) }
        let minutes = Int(seconds / 60)
        let remainder = Int(seconds) % 60
        let minuteText = joined(Double(minutes), "min", fraction: 0...0)
        return remainder == 0 ? minuteText : LoxisL10n.tr("health.vital.duration_pair", minuteText, joined(Double(remainder), "s", fraction: 0...0))
    }

    static func elapsedShort(since date: Date, now: Date = Date()) -> String {
        let seconds = max(0, now.timeIntervalSince(date))
        let minutes = Int(seconds / 60)
        if minutes < 1 { return LoxisL10n.tr("health.vital.just_now") }
        if minutes < 60 { return LoxisL10n.tr("health.vital.minutes_ago", minutes.formatted()) }
        if minutes < 1440 { return LoxisL10n.tr("health.vital.hours_ago", (minutes / 60).formatted()) }
        return LoxisL10n.tr("health.vital.days_ago", (minutes / 1440).formatted())
    }
}

/// Display-ready reading for one vital tile or sheet hero.
struct HealthVitalSnapshot {
    let valueText: String
    let unitText: String?
    let secondaryText: String?
    let date: Date?

    init(valueText: String, unitText: String? = nil, secondaryText: String? = nil, date: Date? = nil) {
        self.valueText = valueText
        self.unitText = unitText
        self.secondaryText = secondaryText
        self.date = date
    }

    static func snapshot(for kind: String, in records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current) -> HealthVitalSnapshot {
        if HealthVitalCatalog.dailyTotalKinds.contains(kind) {
            guard let total = HealthVitalCatalog.todayTotal(for: kind, in: records, now: now, calendar: calendar) else {
                return HealthVitalSnapshot(valueText: "—")
            }
            let valueText: String
            let unitText: String?
            switch kind {
            case "distance":
                valueText = total.value >= 1000 ? HealthVitalFormat.joined(total.value / 1000, "km") : HealthVitalFormat.joined(total.value, "m", fraction: 0...0)
                unitText = nil
            case "calories":
                valueText = HealthVitalFormat.joined(total.value, "kcal", fraction: 0...0)
                unitText = nil
            case "floors":
                valueText = HealthVitalFormat.number(total.value, fraction: 0...0)
                unitText = LoxisL10n.tr("health.vital.today_lower")
            case "daylight":
                valueText = HealthVitalFormat.number(total.value, fraction: 0...0)
                unitText = HealthVitalFormat.unit("min")
            default: // steps
                valueText = HealthVitalFormat.number(total.value, fraction: 0...0)
                unitText = LoxisL10n.tr("health.vital.today_lower")
            }
            let detail = kind == "calories" && HealthVitalCatalog.caloriesIncludeBmr(in: records, now: now, calendar: calendar)
                ? LoxisL10n.tr("health.vital.incl_resting_bmr") : nil
            return HealthVitalSnapshot(valueText: valueText, unitText: unitText, secondaryText: detail, date: total.lastDate)
        }
        guard let record = HealthVitalCatalog.latestRecord(for: kind, in: records) else {
            return kind == "stress"
                ? HealthVitalSnapshot(valueText: LoxisL10n.tr("health.feature.no_manual_reading"))
                : HealthVitalSnapshot(valueText: "—")
        }
        if kind == "stress" {
            let presentation = StressIndexPresentation(record)
            return HealthVitalSnapshot(valueText: presentation.snapshotValueText,
                                       secondaryText: presentation.snapshotCaption,
                                       date: record.vitalDate)
        }
        return HealthVitalSnapshot(
            valueText: valueText(for: kind, in: record) ?? "—",
            secondaryText: secondaryText(for: kind, in: record),
            date: record.vitalDate
        )
    }

    /// Primary reading of a single record, formatted for the kind (nil when absent).
    static func valueText(for kind: String, in record: HealthRecord) -> String? {
        let values = record.values
        switch kind {
        case "steps": return values["steps"].map { HealthVitalFormat.number($0, fraction: 0...0) }
        case "heartRate", "restingHeartRate": return values["bpm"].map { HealthVitalFormat.joined($0, "bpm", fraction: 0...0) }
        case "respiratoryRate": return values["breathsPerMinute"].map { HealthVitalFormat.joined($0, "/min") }
        case "vo2Max": return values["mlKgMin"].map { HealthVitalFormat.joined($0, "mL/kg/min") }
        case "bia": return values["bodyFatPercent"].map { HealthVitalFormat.joined($0, "%") }
        case "spo2": return values["percent"].map { HealthVitalFormat.joined($0, "%", fraction: 0...0) }
        case "hrv":
            if let rmssd = values["rmssdMs"] { return HealthVitalFormat.joined(rmssd, "ms", fraction: 0...0) }
            return values["sdnnMs"].map { HealthVitalFormat.joined($0, "ms", fraction: 0...0) }
        case "stress":
            return StressIndexPresentation(record).valueText
        case "skinTemp": return values["celsius"].map { HealthVitalFormat.joined($0, "°C") }
        case "ecg": return values["durationSec"].map { HealthVitalFormat.joined($0, "s", fraction: 0...0) }
        case "breathing": return values["durationSec"].map { HealthVitalFormat.breath(seconds: $0) }
        case "mfbia": return values["impedance50KOhm"].map { HealthVitalFormat.joined($0, "Ω", fraction: 0...0) }
        case "sweatLoss": return values["sweatLossMl"].map { HealthVitalFormat.joined($0, "mL", fraction: 0...0) }
        case "distance": return values["meters"].map { $0 >= 1000 ? HealthVitalFormat.joined($0 / 1000, "km") : HealthVitalFormat.joined($0, "m", fraction: 0...0) }
        case "calories": return values["kcal"].map { HealthVitalFormat.joined($0, "kcal", fraction: 0...0) }
        case "floors": return values["floors"].map { HealthVitalFormat.number($0, fraction: 0...0) }
        case "daylight": return values["daylightMinutes"].map { HealthVitalFormat.joined($0, "min", fraction: 0...0) }
        default: return nil
        }
    }

    static func secondaryText(for kind: String, in record: HealthRecord) -> String? {
        if record.source == "googleHealth" { return LoxisL10n.tr("health.google.source") }
        switch kind {
        case "stress": return StressIndexPresentation(record).caption
        case "heartRate":
            return SleepHeartRateDisplay.provenance(record).map { LoxisL10n.tr($0.labelKey) }
        case "bia":
            return record.values["skeletalMuscleMassKg"].map { LoxisL10n.tr("health.vital.muscle_reading", HealthVitalFormat.joined($0, "kg")) }
        case "ecg":
            let rate = record.ecgBPM.map { HealthVitalFormat.joined($0, "bpm", fraction: 0...0) }
            return [record.ecgSignalQualityText, rate].compactMap { $0 }.joined(separator: " · ")
        default:
            return nil
        }
    }
}

private extension HealthRecord {
    var vitalDate: Date { Date(timeIntervalSince1970: Double(endMs) / 1000) }
}

// MARK: - Human-readable breakdown rows

private enum HealthVitalBreakdown {
    static let fields: [(key: String, label: String, unit: String)] = [
        ("bodyFatPercent", "health.trend.fat", "%"), ("skeletalMuscleMassKg", "health.trend.muscle", "kg"),
        ("skeletalMusclePercent", "health.field.skeletal_muscle_percent", "%"), ("totalBodyWaterLiters", "health.field.body_water", "L"),
        ("leanMassKg", "health.receipts.mass", "kg"), ("bmrKcal", "health.field.basal_metabolic_rate", "kcal"),
        ("bodyFatMassKg", "health.field.fat_mass", "kg"), ("fatFreePercent", "health.field.fat_free_percent", "%"),
        ("impedanceOhm", "health.field.impedance", "Ω"), ("impedanceDegrees", "health.field.phase_angle", "°"),
        ("percent", "health.google.bloodOxygen", "%"), ("bpm", "health.feature.heart_rate", "bpm"),
        ("accuracy", "health.field.accuracy", ""), ("celsius", "health.field.wrist_temp", "°C"),
        ("ambientCelsius", "health.field.ambient_temp", "°C"), ("sweatLossMl", "health.field.sweat_loss", "mL"),
        ("rmssdMs", "health.trend.rmssd", "ms"), ("sdnnMs", "health.trend.sdnn", "ms"),
        ("variabilityRelativePercent", "health.field.change_baseline", "%"), ("baselineSessions", "health.field.baseline_sessions", ""),
        ("durationSec", "health.workout.duration", "s"), ("sampleRateHz", "health.field.sample_rate", "Hz"),
        ("steps", "health.workout.steps", ""), ("dailyTotal", "health.field.daily_steps", ""), ("meters", "health.workout.distance", "m"), ("floors", "health.vital.floors_climbed", ""),
        ("kcal", "health.workout.calories", "kcal"),
        ("hrMinBpm", "health.field.minimum_hr", "bpm"), ("hrMedianBpm", "health.field.median_hr", "bpm"),
        ("respiratoryEstimatePerMin", "health.field.breathing_rate", "/min"), ("motionVariance", "health.field.motion_variance", ""),
        ("skinTempCelsius", "health.field.wrist_temp", "°C"), ("spo2Percent", "health.google.bloodOxygen", "%"),
        ("spo2MinPercent", "health.field.minimum_oxygen", "%"),
    ]

    /// Every value carried by the record, labelled for humans: known fields first
    /// (multi-frequency BIA gets per-kHz impedance & phase rows), then anything else.
    static func rows(for kind: String, in record: HealthRecord) -> [(label: String, value: String)] {
        if kind == "stress" { return StressIndexPresentation(record).detailRows }
        if kind == "heartRate", let source = SleepHeartRateDisplay.provenance(record) {
            let start = Date(timeIntervalSince1970: Double(record.startMs) / 1000)
            return [(LoxisL10n.tr("health.sleep.hr.bucket"), record.values["bpm"].map { HealthVitalFormat.joined($0, "bpm", fraction: 0...0) } ?? "—"),
                    (LoxisL10n.tr("health.sleep.hr.source"), LoxisL10n.tr(source.labelKey)),
                    (LoxisL10n.tr("health.sleep.hr.interval"), start.formatted(date: .omitted, time: .shortened) + " – " + record.vitalDate.formatted(date: .omitted, time: .shortened)),
                    (LoxisL10n.tr("health.sleep.hr.epochs"), record.values["sleepHREpochs"].map { String(Int($0)) } ?? "—")]
        }
        var rows: [(label: String, value: String)] = []
        var seen = Set<String>()
        if kind == "ecg" {
            rows.append((LoxisL10n.tr("health.ecg.quality.title"), record.ecgSignalQualityLabel))
            if let text = record.ecgReportableBadSqiText {
                rows.append((LoxisL10n.tr("health.ecg.quality.bad_windows_title"), text))
            }
            if let rate = record.ecgBPM {
                rows.append((LoxisL10n.tr("health.feature.heart_rate"), HealthVitalFormat.joined(rate, "bpm")))
            }
            // Never leak the raw grade code or an unvalidated ECG rate via generic rows.
            seen.formUnion(["signalQuality", "badSqiPct", "bpm", "heartRateBpm"])
        }
        for field in fields {
            guard !seen.contains(field.key), let value = record.values[field.key] else { continue }
            seen.insert(field.key)
            rows.append((LoxisL10n.tr(field.label), HealthVitalFormat.joined(value, field.unit)))
        }
        if kind == "mfbia" {
            for frequency in [5, 10, 50, 250] {
                let ohmsKey = "impedance\(frequency)KOhm"
                if let ohms = record.values[ohmsKey] {
                    seen.insert(ohmsKey)
                    rows.append((LoxisL10n.tr("health.field.impedance_at", frequency.formatted()), "\(ohms.formatted()) Ω"))
                }
                let degreesKey = "impedance\(frequency)KDegrees"
                if let degrees = record.values[degreesKey] {
                    seen.insert(degreesKey)
                    rows.append((LoxisL10n.tr("health.field.phase_at", frequency.formatted()), "\(degrees.formatted())°"))
                }
            }
        }
        if let bmr = record.values["includesBmr"] {
            seen.insert("includesBmr")
            rows.append((LoxisL10n.tr("health.field.resting_included"), bmr == 1 ? LoxisL10n.tr("health.field.yes") : LoxisL10n.tr("health.field.no")))
        }
        for key in record.values.keys.filter({ !seen.contains($0) && $0 != "pixelWatchGeneration" }).sorted() {
            if let value = record.values[key] { rows.append((key, HealthVitalFormat.joined(value, ""))) }
        }
        return rows
    }
}

// MARK: - Grid support types

/// Identifiable wrapper so the detail sheet can be driven by `.sheet(item:)`.
struct HealthVitalSelection: Identifiable, Equatable {
    let kind: String
    var id: String { kind }
}

/// Reorders the persisted tile list while a long-pressed tile is dragged over siblings.
struct VitalTileDropDelegate: DropDelegate {
    let targetKind: String
    let order: Binding<[String]>
    // The source is part of this drag, not view state. Canceled drags have nothing to clear.
    static let dragTypes = HealthVitalCatalog.allKinds.reduce(into: [String: UTType]()) { types, kind in
        types[kind] = UTType(mimeType: "application/x-loxis-vital-\(kind.lowercased())", conformingTo: .data)
    }

    static func provider(for kind: String) -> NSItemProvider {
        let item = NSItemProvider()
        if let type = dragTypes[kind] {
            item.registerDataRepresentation(forTypeIdentifier: type.identifier, visibility: .ownProcess) { complete in
                complete(Data(), nil)
                return nil
            }
        }
        return item
    }

    let onReorder: () -> Void
    let reduceMotion: Bool

    func dropEntered(info: DropInfo) {
        guard let from = order.wrappedValue.firstIndex(where: { kind in
                  guard let type = Self.dragTypes[kind] else { return false }
                  return info.hasItemsConforming(to: [type])
              }),
              let to = order.wrappedValue.firstIndex(of: targetKind),
              from != to else { return }
        let animation: Animation? = reduceMotion ? nil : .spring(response: 0.35, dampingFraction: 0.82)
        withAnimation(animation) {
            order.wrappedValue.move(fromOffsets: IndexSet(integer: from), toOffset: to > from ? to + 1 : to)
        }
        onReorder()
    }

    func dropUpdated(info: DropInfo) -> DropProposal? {
        DropProposal(operation: .move)
    }

    func performDrop(info: DropInfo) -> Bool {
        true // The hover move already persisted the order.
    }
}

/// Tactile spring press for vital tiles and capsule buttons.
private struct VitalTilePressStyle: ButtonStyle {
    let reduceMotion: Bool

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.97 : 1)
            .animation(reduceMotion ? nil : .spring(response: 0.24, dampingFraction: 0.8), value: configuration.isPressed)
    }
}

private struct ActiveResizeState: Equatable {
    let kind: String
    let dx: CGFloat
    let willToggle: Bool
}

private struct VitalGridRow: Identifiable {
    let kinds: [String]
    var id: String { kinds.joined(separator: "-") }
}

// MARK: - Latest vitals grid

/// Customizable "Latest Vitals" grid: tap a tile for the detail sheet, long-press and
/// drag to reorder (saved to UserDefaults immediately), or enter Customize mode to
/// remove tiles, resize 1× ↔ 2× by dragging the bottom-right corner handle, and add
/// any of the 14 supported metrics back.
@MainActor
struct HealthVitalsGridView: View {
    let records: [HealthRecord]
    let canMeasure: Bool
    let sending: Bool
    var latestNight: HealthNightSummary? = nil
    var readiness: Int? = nil
    var energyDay: EnergyDashboardDay? = nil
    var hasNaps = false
    var sleepEmptyKey = "health.snapshot.empty"
    @Binding var isEditing: Bool
    let onMeasure: (String) -> Void
    let onDelete: (String) -> Void

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var typeSize
    @Namespace private var gridNamespace
    @State private var order: [String] = HealthVitalCatalog.loadOrder()
    @State private var wideKinds: Set<String> = HealthVitalCatalog.loadWideKinds()
    @State private var showAddSheet = false
    @State private var selectedVital: HealthVitalSelection? = nil
    @State private var activeResize: ActiveResizeState? = nil

    private let resizeThreshold: CGFloat = 32
    private var motion: Animation? { reduceMotion ? nil : .spring(response: 0.35, dampingFraction: 0.82) }
    private var resizeSpring: Animation? { reduceMotion ? nil : .spring(response: 0.36, dampingFraction: 0.78) }

    private var capabilities: WatchCapabilities? {
        if let peer = HealthPhoneSync.shared.candidatePeerId {
            return WatchCapabilitiesStore.load(forPeerID: peer)
        }
        return WatchCapabilitiesStore.load()
    }

    private func sourceSelection(for kind: String) -> HealthDashboardTileSources.Selection? {
        HealthDashboardTileSources.select(kind: kind, in: records)
    }

    private func isKindVisible(_ kind: String) -> Bool {
        if records.contains(where: { $0.kind == kind }) { return true }
        let report = capabilities
        if kind == "daylight" { return report?.supportsDaylight == true }
        if report == nil, HealthPhoneSync.shared.candidatePeerId != nil,
           HealthVitalCatalog.measurableKinds.contains(kind) {
            return false
        }
        return WatchCapabilitiesStore.supportsVitalKind(kind, capabilities: report)
    }

    private func canMeasureKind(_ kind: String) -> Bool {
        HealthVitalCatalog.measurableKinds.contains(kind) && canMeasure &&
            (capabilities?.supportsMeasure(kind) == true)
    }

    private var packedRows: [VitalGridRow] {
        HealthDashboardTileLayout.rows(visible: order.filter(isKindVisible),
                                       expanded: wideKinds, singleColumn: typeSize.isAccessibilitySize)
            .map { VitalGridRow(kinds: $0) }
    }

    private var latestWorkout: WorkoutSessionSummary? {
        // The dashboard supplies a local, privacy-filtered snapshot.
        // HealthSnapshotHost.displayVitals is newest-first. Stop after the first
        // valid workout instead of decoding every saved route on each render.
        for record in records where record.isWorkoutSession {
            if let summary = WorkoutSessionSummary.parse(record) { return summary }
        }
        return nil
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            header
            if isEditing {
                Text(LoxisL10n.tr("health.vital.edit_hint"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .transition(.opacity.combined(with: .move(edge: .top)))
            }
            if packedRows.isEmpty {
                emptyState
            } else {
                VStack(spacing: 12) {
                    ForEach(packedRows) { row in
                        let rowActive = activeResize.map { row.kinds.contains($0.kind) } ?? false
                        HStack(spacing: 12) {
                            ForEach(row.kinds, id: \.self) { kind in
                                tile(for: kind)
                                    .id(kind)
                                    .matchedGeometryEffect(id: kind, in: gridNamespace)
                                    .transition(.scale(scale: 0.96).combined(with: .opacity))
                                    .zIndex(activeResize?.kind == kind ? 10 : 0)
                            }
                            if row.kinds.count == 1 && !typeSize.isAccessibilitySize && !wideKinds.contains(row.kinds[0]) {
                                Color.clear.frame(maxWidth: .infinity).allowsHitTesting(false)
                            }
                        }
                        .zIndex(rowActive ? 10 : 0)
                    }
                }
                .animation(resizeSpring, value: wideKinds)
            }
        }
        .onChange(of: isEditing) { editing in
            if !editing { activeResize = nil }
        }
        .sheet(item: $selectedVital) { selection in
            let source = sourceSelection(for: selection.kind)
            HealthVitalDetailSheet(kind: selection.kind, records: source?.records ?? [], canMeasure: canMeasureKind(selection.kind), sending: sending, onMeasure: onMeasure, onDelete: onDelete,
                                   allowsMeasurement: capabilities?.supportsMeasure(selection.kind) == true,
                                   sourceLabel: source?.label)
        }
        .sheet(isPresented: $showAddSheet) {
            HealthVitalAddSheet(order: order, wideKinds: wideKinds,
                                visibleKinds: Set(HealthVitalCatalog.allKinds.filter(isKindVisible)),
                                onAdd: add, onToggleWide: toggleWide, onReset: resetToDefault)
        }
    }

    // MARK: Header & empty state

    private var header: some View {
        VStack(alignment: .leading, spacing: 6) {
            ViewThatFits(in: .horizontal) {
                HStack {
                    overviewTitle
                    Spacer(minLength: 12)
                    editButton
                }
                VStack(alignment: .leading, spacing: 4) { overviewTitle; editButton }
            }
            if isEditing {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 12) { addButton; resetButton }.fixedSize(horizontal: true, vertical: false)
                    VStack(alignment: .leading, spacing: 2) { addButton; resetButton }
                }
            }
        }
    }

    private var overviewTitle: some View {
        Text(LoxisL10n.tr("health.dashboard.overview")).font(.title2.bold()).fixedSize(horizontal: false, vertical: true)
            .accessibilityAddTraits(.isHeader)
    }

    private var editButton: some View {
        Button { setEditing(!isEditing) } label: {
            Text(LoxisL10n.tr(isEditing ? "common.done" : "health.vital.customize"))
                .font(.subheadline.weight(.semibold)).padding(.horizontal, 12)
                .frame(minHeight: 44)
        }.buttonStyle(.plain).foregroundStyle(Color.accentColor)
    }

    private var addButton: some View {
        Button { showAddSheet = true } label: {
            Label(LoxisL10n.tr("health.vital.add"), systemImage: "plus")
                .frame(minHeight: 44)
        }.accessibilityLabel(LoxisL10n.tr("health.vital.add_vital"))
    }

    private var resetButton: some View {
        Button { resetToDefault() } label: {
            Label(LoxisL10n.tr("health.vital.reset"), systemImage: "arrow.counterclockwise")
                .frame(minHeight: 44)
        }
        .disabled(order == HealthVitalCatalog.defaultOrder && wideKinds == HealthDashboardTileLayout.defaultWide)
        .accessibilityLabel(LoxisL10n.tr("health.vital.reset_vitals"))
    }

    private var emptyState: some View {
        VStack(spacing: 10) {
            Image(systemName: "waveform").font(.title).foregroundStyle(.tertiary)
            Text(LoxisL10n.tr("health.vital.empty_grid")).font(.subheadline.weight(.semibold))
            Text(LoxisL10n.tr("health.vital.empty_grid_hint"))
                .font(.caption).foregroundStyle(.secondary).multilineTextAlignment(.center)
            Button {
                showAddSheet = true
            } label: {
                Label(LoxisL10n.tr("health.vital.add_vitals"), systemImage: "plus.circle.fill")
                    .font(.subheadline.weight(.semibold))
                    .padding(.horizontal, 16).padding(.vertical, 10)
                    .background(Color.accentColor.opacity(0.14), in: Capsule())
                    .overlay(Capsule().strokeBorder(Color.accentColor.opacity(0.3), lineWidth: 0.75))
            }
            .buttonStyle(VitalTilePressStyle(reduceMotion: reduceMotion))
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 26)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.75))
    }

    // MARK: Tiles

    @ViewBuilder
    private func tile(for kind: String) -> some View {
        Group {
            if isEditing {
                let drag = activeResize?.kind == kind ? activeResize : nil
                let isWide = wideKinds.contains(kind)
                let tint = HealthVitalCatalog.metricTint(for: kind)
                let previewScale = resizePreviewScale(isWide: isWide, drag: drag)
                ZStack {
                    tileContent(for: kind, editing: true)
                        // A short tap on the tile face ends editing; the separate
                        // controls above it own remove/resize, and a drag is not a tap.
                        .onTapGesture { if activeResize == nil { setEditing(false) } }
                        .accessibilityAction(named: Text(LoxisL10n.tr("common.done"))) { setEditing(false) }
                        .overlay {
                            if let drag {
                                VitalResizePreviewOverlay(
                                    isWide: isWide,
                                    dx: drag.dx,
                                    willToggle: drag.willToggle,
                                    threshold: resizeThreshold,
                                    tint: tint
                                )
                            }
                        }
                    VStack {
                        HStack {
                            removeButton(for: kind)
                            Spacer()
                        }
                        Spacer()
                    }
                    .allowsHitTesting(drag == nil)
                    if !typeSize.isAccessibilitySize {
                        VStack {
                            Spacer()
                            HStack {
                                Spacer()
                                resizeHandle(for: kind, drag: drag)
                            }
                        }
                    }
                }
                .scaleEffect(x: previewScale.width, y: previewScale.height, anchor: .topLeading)
                .shadow(
                    color: drag.map { Color.primary.opacity($0.willToggle ? 0.16 : 0.08) } ?? .clear,
                    radius: drag?.willToggle == true ? 14 : 8,
                    x: 0,
                    y: drag == nil ? 0 : 4
                )
                .animation(reduceMotion ? nil : .interactiveSpring(response: 0.22, dampingFraction: 0.82), value: drag)
                .modifier(VitalJiggleModifier(
                    active: isEditing,
                    paused: drag != nil,
                    isWide: isWide,
                    seed: kind.hashValue,
                    reduceMotion: reduceMotion
                ))
            } else if let route = specializedRoute(for: kind) {
                NavigationLink(value: route) {
                    tileContent(for: kind, editing: false)
                }
                .buttonStyle(VitalTilePressStyle(reduceMotion: reduceMotion))
            } else {
                Button {
                    selectedVital = HealthVitalSelection(kind: kind)
                } label: {
                    tileContent(for: kind, editing: false)
                }
                .buttonStyle(VitalTilePressStyle(reduceMotion: reduceMotion))
            }
        }
        .onDrag {
            if !isEditing {
                Task { @MainActor in
                    guard !isEditing else { return }
                    triggerResizeHaptic()
                    setEditing(true)
                }
            }
            return VitalTileDropDelegate.provider(for: kind)
        }
        .onDrop(of: Array(VitalTileDropDelegate.dragTypes.values), delegate: VitalTileDropDelegate(
            targetKind: kind,
            order: $order,
            onReorder: persistOrder,
            reduceMotion: reduceMotion
        ))
        .contextMenu { contextMenu(for: kind) }
    }

    private func specializedRoute(for kind: String) -> HealthRoute? {
        switch kind {
        case "sleep": return .sleep
        case "energy": return .energy
        case "workouts":
            if let latestWorkout { return .workoutDetail(id: latestWorkout.id) }
            return .workoutList
        default: return nil
        }
    }

    private func resizePreviewScale(isWide: Bool, drag: ActiveResizeState?) -> CGSize {
        guard !reduceMotion, let drag else { return CGSize(width: 1, height: 1) }
        let dx = drag.dx
        let horizontalDelta: CGFloat
        if isWide {
            let clamped = min(14, max(dx, -96))
            horizontalDelta = clamped <= 0 ? max(-0.14, clamped / 340.0) : min(0.03, clamped / 340.0)
        } else {
            let clamped = max(-14, min(dx, 96))
            horizontalDelta = clamped >= 0 ? min(0.14, clamped / 340.0) : max(-0.04, clamped / 300.0)
        }
        return CGSize(width: 1 + horizontalDelta, height: 1.02)
    }

    private func resizeHandle(for kind: String, drag: ActiveResizeState?) -> some View {
        let isWide = wideKinds.contains(kind)
        let tint = HealthVitalCatalog.metricTint(for: kind)
        let isActive = drag != nil
        let willToggle = drag?.willToggle ?? false
        return ResizeCornerHandle(
            tint: tint,
            isActive: isActive,
            willToggle: willToggle,
            reduceMotion: reduceMotion
        )
        .onTapGesture {
            triggerResizeHaptic()
            toggleWide(kind)
        }
        .highPriorityGesture(
            DragGesture(minimumDistance: 2, coordinateSpace: .global)
                .onChanged { value in
                    let dx = value.translation.width
                    let shouldToggle = isWide ? (dx < -resizeThreshold) : (dx > resizeThreshold)
                    let previouslyToggling = activeResize?.kind == kind ? (activeResize?.willToggle ?? false) : false
                    if shouldToggle && !previouslyToggling {
                        triggerResizeHaptic()
                    }
                    activeResize = ActiveResizeState(kind: kind, dx: dx, willToggle: shouldToggle)
                }
                .onEnded { value in
                    let dx = value.translation.width
                    let shouldToggle = isWide ? (dx < -resizeThreshold) : (dx > resizeThreshold)
                    withAnimation(resizeSpring) {
                        activeResize = nil
                    }
                    if shouldToggle {
                        toggleWide(kind)
                    }
                }
        )
        .accessibilityLabel(isWide ? LoxisL10n.tr("health.vital.shrink_accessibility", HealthVitalCatalog.metricTitle(for: kind)) : LoxisL10n.tr("health.vital.expand_accessibility", HealthVitalCatalog.metricTitle(for: kind)))
    }

    private func triggerResizeHaptic() {
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
    }

    private func tileContent(for kind: String, editing: Bool) -> some View {
        let isWide = wideKinds.contains(kind)
        let title = HealthVitalCatalog.metricTitle(for: kind)
        let icon = HealthVitalCatalog.metricIcon(for: kind)
        let tint = HealthVitalCatalog.metricTint(for: kind)
        let source = sourceSelection(for: kind)
        let snapshot = HealthVitalSnapshot.snapshot(for: kind, in: source?.records ?? [])
        return Group {
            if kind == "sleep" {
                SleepVitalTileView(
                    latestNight: latestNight,
                    readiness: readiness,
                    emptyKey: hasNaps ? "health.sleep.naps" : sleepEmptyKey,
                    isWide: isWide,
                    tint: tint,
                    editing: editing
                )
            } else if kind == "energy" || kind == "workouts" {
                summaryTile(kind: kind, expanded: isWide, editing: editing)
            } else if isWide {
                wideTileBody(kind: kind, title: title, icon: icon, tint: tint,
                             snapshot: snapshot, editing: editing, source: source)
            } else {
                compactTileBody(kind: kind, title: title, icon: icon, tint: tint,
                                snapshot: snapshot, editing: editing, sourceLabel: source?.label)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .background(Color(uiColor: .secondarySystemGroupedBackground),
                    in: RoundedRectangle(cornerRadius: 20, style: .continuous))
        .overlay {
            if editing {
                RoundedRectangle(cornerRadius: 20, style: .continuous)
                    .strokeBorder(Color.accentColor.opacity(0.42), lineWidth: 1)
                    .allowsHitTesting(false)
            }
        }
        .contentShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
        .accessibilityElement(children: .combine)
    }

    private func summaryTile(kind: String, expanded: Bool, editing: Bool) -> some View {
        let isEnergy = kind == "energy"
        let tint = HealthVitalCatalog.metricTint(for: kind)
        let workout = isEnergy ? nil : latestWorkout
        return VStack(alignment: .leading, spacing: 8) {
            HStack {
                Image(systemName: workout?.mode.sfSymbol ?? HealthVitalCatalog.metricIcon(for: kind))
                    .foregroundStyle(tint).font(.headline).frame(width: 30, height: 30)
                    .background(tint.opacity(0.10), in: Circle())
                Spacer()
                if !editing { Image(systemName: "chevron.right").font(.caption2.bold()).foregroundStyle(.tertiary) }
            }
            Text(HealthVitalCatalog.metricTitle(for: kind)).font(.subheadline.weight(.semibold))
            if isEnergy {
                if let score = energyDay?.displayedScore {
                    Text(score.formatted()).font(.title2.bold()).monospacedDigit()
                    if let tier = energyDay?.tier { Text(tier.label).font(.caption).foregroundStyle(.secondary) }
                } else if let estimate = energyDay?.overnightEstimate {
                    Text(estimate.value.formatted()).font(.title2.bold()).monospacedDigit()
                    Text(LoxisL10n.tr("health.energy.overnight.title"))
                        .font(.caption).foregroundStyle(.secondary)
                } else if energyDay?.recordedSignals != nil {
                    Text(LoxisL10n.tr("health.energy.observations")).font(.subheadline).foregroundStyle(.secondary)
                } else {
                    Text(energyDay?.availability.status ?? LoxisL10n.tr("health.score.unavailable"))
                        .font(.subheadline).foregroundStyle(.secondary)
                }
                if expanded, let day = energyDay {
                    if day.displayedScore != nil {
                        if let delta = day.delta { EnergyDeltaBadge(delta: delta) }
                        if let insight = day.insight { Text(insight.message).font(.caption).foregroundStyle(.secondary) }
                    } else if let estimate = day.overnightEstimate {
                        Text(LoxisL10n.tr("health.energy.overnight.coverage", Int64(estimate.factorCount), Int64(estimate.nights)))
                            .font(.caption).foregroundStyle(.secondary)
                    } else {
                        if let bpm = day.recordedSignals?.medianWindowBPM {
                            Label(HealthVitalFormat.joined(bpm, "bpm", fraction: 0...0), systemImage: "heart")
                                .font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                        }
                        Text(day.availability.message).font(.caption).foregroundStyle(.secondary)
                    }
                }
            } else if let workout {
                Text(LoxisL10n.tr(workout.mode.localizationKey)).font(.headline)
                Text(workout.endDate, format: .dateTime.month(.abbreviated).day().hour().minute())
                    .font(.caption).foregroundStyle(.secondary)
                if expanded {
                    if let secs = workout.presentedDurationSec, secs.isFinite, secs >= 0 {
                        Label(HealthVitalFormat.breath(seconds: secs), systemImage: "timer")
                            .font(.subheadline.monospacedDigit())
                    }
                    if let m = workout.distanceMeters, m.isFinite, m > 0 {
                        Label(m >= 1000 ? HealthVitalFormat.joined(m / 1000, "km") : HealthVitalFormat.joined(m, "m", fraction: 0...0), systemImage: "map")
                            .font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                    }
                    if let hr = workout.avgHrBpm, hr.isFinite {
                        Label(HealthVitalFormat.joined(hr, "bpm", fraction: 0...0), systemImage: "heart")
                            .font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                    }
                }
            } else {
                Text(LoxisL10n.tr("health.workout.empty")).font(.caption).foregroundStyle(.secondary)
            }
        }.frame(minHeight: expanded ? 92 : 112, alignment: .topLeading)
    }

    private func compactTileBody(kind: String, title: String, icon: String, tint: Color,
                                 snapshot: HealthVitalSnapshot, editing: Bool, sourceLabel: String?) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .top) {
                ZStack {
                    Circle().fill(tint.opacity(0.12))
                    Image(systemName: icon).font(.subheadline.weight(.semibold)).foregroundStyle(tint)
                }
                .frame(width: 30, height: 30)
                Spacer()
                if !editing {
                    Image(systemName: "chevron.right").font(.caption2.bold()).foregroundStyle(.tertiary)
                }
            }
            Text(title).font(.subheadline.weight(.semibold)).fixedSize(horizontal: false, vertical: true)
            HStack(alignment: .firstTextBaseline, spacing: 4) {
                Text(snapshot.valueText).font(.title2.bold()).monospacedDigit()
                    .lineLimit(1).minimumScaleFactor(0.7)
                if let unitText = snapshot.unitText {
                    Text(unitText).font(.caption).foregroundStyle(.secondary)
                }
            }
            if let secondary = snapshot.secondaryText {
                Text(secondary).font(.caption).foregroundStyle(.secondary).lineLimit(kind == "stress" || kind == "ecg" || kind == "heartRate" ? 3 : 1)
            }
            if let sourceLabel {
                Text(sourceLabel).font(.caption2).foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
            if let date = snapshot.date {
                VitalElapsedLabel(date: date)
            } else {
                Text(kind == "stress" ? LoxisL10n.tr("health.feature.measure_on_watch") : LoxisL10n.tr("health.feature.no_readings")).font(.caption2).foregroundStyle(.tertiary)
            }
        }
        .frame(minHeight: 112, alignment: .topLeading)
    }

    private func wideTileBody(kind: String, title: String, icon: String, tint: Color,
                              snapshot: HealthVitalSnapshot, editing: Bool, source: HealthDashboardTileSources.Selection?) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                ZStack {
                    Circle().fill(tint.opacity(0.12))
                    Image(systemName: icon).font(.subheadline.weight(.semibold)).foregroundStyle(tint)
                }
                .frame(width: 28, height: 28)
                Text(title).font(.subheadline.weight(.semibold)).fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 6)
                if let date = snapshot.date {
                    VitalElapsedLabel(date: date)
                }
                if !editing {
                    Image(systemName: "chevron.right").font(.caption2.bold()).foregroundStyle(.tertiary)
                }
            }
            wideTileDetail(kind: kind, tint: tint, snapshot: snapshot, records: source?.records ?? [])
            if let source { Text(source.label).font(.caption2).foregroundStyle(.secondary) }
        }
        .frame(minHeight: 92, alignment: .topLeading)
    }

    @ViewBuilder
    private func wideTileDetail(kind: String, tint: Color, snapshot: HealthVitalSnapshot,
                                records: [HealthRecord]) -> some View {
        switch kind {
        case "steps":
            StepsWideTileDetail(records: records, tint: tint, valueText: snapshot.valueText)
        case "heartRate":
            HeartRateWideTileDetail(
                valueText: snapshot.valueText,
                series: numericSeries(for: "heartRate", key: "bpm", records: records, limit: 16),
                todayValues: todayNumericValues(for: "heartRate", key: "bpm", records: records),
                tint: tint
            )
        case "bia":
            BiaWideTileDetail(
                valueText: snapshot.valueText,
                latest: HealthVitalCatalog.latestRecord(for: "bia", in: records),
                tint: tint
            )
        case "ecg":
            EcgWideTileDetail(snapshot: snapshot, latest: HealthVitalCatalog.latestRecord(for: kind, in: records))
        case "stress":
            let trend = StressIndexPresentation.latestTrend(records)
            GenericWideTileDetail(
                kind: kind, snapshot: snapshot, series: trend.values, unit: trend.unit, tint: tint
            )
        default:
            GenericWideTileDetail(
                kind: kind,
                snapshot: snapshot,
                series: trendSeries(for: kind, records: records),
                unit: sparklineUnit(for: kind),
                tint: tint
            )
        }
    }

    private func sparklineUnit(for kind: String) -> String {
        switch kind {
        case "spo2": return "%"
        case "skinTemp": return "°C"
        case "hrv": return "ms"
        case "distance": return "m"
        case "calories": return "kcal"
        case "sweatLoss": return "mL"
        case "daylight": return "min"
        default: return ""
        }
    }

    private func numericSeries(for kind: String, key: String, records: [HealthRecord], limit: Int = 16) -> [Double] {
        records
            .filter { $0.kind == kind && $0.values[key]?.isFinite == true }
            .sorted { ($0.endMs, $0.startMs) < ($1.endMs, $1.startMs) }
            .suffix(limit)
            .compactMap { $0.values[key] }
    }

    private func todayNumericValues(for kind: String, key: String, records: [HealthRecord]) -> [Double] {
        let now = Date()
        let cal = Calendar.current
        return records
            .filter { $0.kind == kind && cal.isDate($0.vitalDate, inSameDayAs: now) }
            .compactMap { $0.values[key] }
            .filter { $0.isFinite }
    }

    private func trendSeries(for kind: String, records: [HealthRecord]) -> [Double] {
        switch kind {
        case "spo2": return numericSeries(for: kind, key: "percent", records: records)
        case "skinTemp": return numericSeries(for: kind, key: "celsius", records: records)
        case "hrv":
            // Keep SDNN imports and RMSSD readings in separate trend series.
            guard let latest = HealthVitalCatalog.latestRecord(for: kind, in: records) else { return [] }
            let key = latest.values["rmssdMs"] != nil ? "rmssdMs" : "sdnnMs"
            return numericSeries(for: kind, key: key, records: records)
        case "distance": return numericSeries(for: kind, key: "meters", records: records)
        case "calories": return numericSeries(for: kind, key: "kcal", records: records)
        case "floors": return numericSeries(for: kind, key: "floors", records: records)
        case "breathing": return numericSeries(for: kind, key: "durationSec", records: records)
        case "mfbia": return numericSeries(for: kind, key: "impedance50KOhm", records: records)
        case "sweatLoss": return numericSeries(for: kind, key: "sweatLossMl", records: records)
        case "daylight": return numericSeries(for: kind, key: "daylightMinutes", records: records)
        default: return []
        }
    }

    private func removeButton(for kind: String) -> some View {
        Button {
            remove(kind)
        } label: {
            Image(systemName: "minus")
                .font(.caption.weight(.bold))
                .foregroundStyle(.primary)
                .frame(width: 24, height: 24)
                .background(Color(uiColor: .systemBackground), in: Circle())
                .overlay(Circle().strokeBorder(Color.primary.opacity(0.18), lineWidth: 1))
                .shadow(color: .black.opacity(0.18), radius: 3, y: 1)
        }
        .buttonStyle(.plain)
        .frame(width: 38, height: 38, alignment: .topLeading)
        .padding(6)
        .accessibilityLabel(LoxisL10n.tr("health.vital.remove_accessibility", HealthVitalCatalog.metricTitle(for: kind)))
    }

    @ViewBuilder
    private func contextMenu(for kind: String) -> some View {
        if canMeasureKind(kind) {
            Button {
                onMeasure(kind)
            } label: {
                Label { Text(LoxisL10n.tr("health.vital.measure_now")) } icon: { WearOSWatchIcon(size: 18) }
            }
        }
        Button {
            toggleWide(kind)
        } label: {
            let isWide = wideKinds.contains(kind)
            Label(
                isWide ? LoxisL10n.tr("health.vital.compact_slot") : LoxisL10n.tr("health.vital.wide_card"),
                systemImage: isWide ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right"
            )
        }
        Button {
            move(kind, by: -1)
        } label: {
            Label(LoxisL10n.tr("health.vital.move_earlier"), systemImage: "arrow.up")
        }
        .disabled(order.firstIndex(of: kind) == 0)
        Button {
            move(kind, by: 1)
        } label: {
            Label(LoxisL10n.tr("health.vital.move_later"), systemImage: "arrow.down")
        }
        .disabled(order.last == kind)
        Button(LoxisL10n.tr("health.vital.remove"), role: .destructive) {
            remove(kind)
        }
        Divider()
        Button {
            setEditing(true)
        } label: {
            Label(LoxisL10n.tr("health.vital.reorder"), systemImage: "slider.horizontal.3")
        }
        .disabled(isEditing)
    }

    // MARK: Order mutations (each persists immediately)

    private func setEditing(_ editing: Bool) {
        withAnimation(motion) {
            isEditing = editing
            if !editing { activeResize = nil }
        }
    }

    private func persistOrder() {
        HealthVitalCatalog.saveOrder(order)
    }

    private func add(_ kind: String) {
        guard !order.contains(kind) else { return }
        withAnimation(motion) { order.append(kind) }
        persistOrder()
    }

    private func remove(_ kind: String) {
        withAnimation(motion) { order.removeAll { $0 == kind } }
        persistOrder()
    }

    private func move(_ kind: String, by offset: Int) {
        guard let index = order.firstIndex(of: kind) else { return }
        let destination = index + offset
        guard order.indices.contains(destination) else { return }
        let toOffset = offset > 0 ? destination + 1 : destination
        withAnimation(motion) { order.move(fromOffsets: IndexSet(integer: index), toOffset: toOffset) }
        persistOrder()
    }

    private func toggleWide(_ kind: String) {
        withAnimation(resizeSpring) {
            if wideKinds.contains(kind) { wideKinds.remove(kind) }
            else { wideKinds.insert(kind) }
        }
        HealthVitalCatalog.saveWideKinds(wideKinds)
    }

    private func resetToDefault() {
        withAnimation(motion) {
            order = HealthVitalCatalog.defaultOrder
            wideKinds = HealthDashboardTileLayout.defaultWide
        }
        persistOrder()
        HealthVitalCatalog.saveWideKinds(wideKinds)
    }
}

// MARK: - Detail sheet

/// Rich modal for one vital: hero reading, exact + relative timestamp, "Measure Now on
/// Watch" button, a full breakdown of the latest record, and the last five readings.
@MainActor
struct HealthVitalDetailSheet: View {
    let kind: String
    let records: [HealthRecord]
    let canMeasure: Bool
    let sending: Bool
    let onMeasure: (String) -> Void
    let onDelete: (String) -> Void
    var allowsMeasurement = true
    var sourceLabel: String? = nil

    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    @State private var pendingDeletion: HealthRecord?

    private var snapshot: HealthVitalSnapshot {
        HealthVitalSnapshot.snapshot(for: kind, in: records)
    }

    private var latestRecord: HealthRecord? {
        HealthVitalCatalog.latestRecord(for: kind, in: records)
    }

    private func isLowQuality(_ record: HealthRecord) -> Bool {
        if record.source == "googleHealth" { return false } // provider quality is not a Loxis retake decision
        if record.quality != "measured" && record.kind != "stress" { return true }
        if record.kind == "spo2" {
            if let acc = record.values["accuracy"], acc <= 0 { return true }
            if let pct = record.values["percent"], pct <= 75 { return true }
        }
        return false
    }

    // The primary action always opens the latest reading and its provenance;
    // the chart is an explicit link inside this sheet, not a modal gate.
    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    hero
                    if let sourceLabel {
                        LabeledContent(LoxisL10n.tr("health.trend.source"), value: sourceLabel)
                            .font(.subheadline)
                    }
                    timestampRow
                    if kind != "mfbia" { HealthTrendLink(kind: kind) }
                    if let latestRecord, isLowQuality(latestRecord) {
                        Label(LoxisL10n.tr("health.vital.low_quality_retake"), systemImage: "exclamationmark.triangle.fill")
                            .font(.footnote.weight(.medium))
                            .foregroundStyle(.orange)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 8)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(Color.orange.opacity(0.12), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                    }
                    if HealthVitalCatalog.measurableKinds.contains(kind), allowsMeasurement {
                        measureSection
                    }
                    if kind == "ecg", let latest = HealthVitalCatalog.latestRecord(for: kind, in: records) {
                        VStack(alignment: .leading, spacing: 10) {
                            HealthECGStripPreview(recordID: latest.id)
                            NavigationLink(LoxisL10n.tr("health.vital.view_ecg")) {
                                HealthECGPreviewView(summary: latest, onDelete: { onDelete(latest.id) })
                            }
                        }
                    }
                    if kind == "mfbia" {
                        MfBiaInsightsCard(records: records)
                    }
                    breakdownSection
                    if kind == "stress" {
                        Text(StressIndexPresentation.explanation)
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    recentSection
                }
                .padding(.horizontal, 20)
                .padding(.top, 16)
                .padding(.bottom, 28)
            }
            .background(Color(uiColor: .systemGroupedBackground).ignoresSafeArea())
            .softTopScrollEdge()
            .navigationTitle(HealthVitalCatalog.metricTitle(for: kind))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(LoxisL10n.tr("common.done")) { dismiss() }
                }
            }
        }
        .confirmHealthDeletion($pendingDeletion, onDelete: onDelete)
        .presentationDetents([.medium, .large])
    }

    private var hero: some View {
        let tint = HealthVitalCatalog.metricTint(for: kind)
        return HStack(spacing: 14) {
            ZStack {
                Circle().fill(tint.opacity(0.14))
                Image(systemName: HealthVitalCatalog.metricIcon(for: kind))
                    .font(.title2.weight(.semibold))
                    .foregroundStyle(tint)
            }
            .frame(width: 58, height: 58)
            VStack(alignment: .leading, spacing: 4) {
                Text(HealthVitalCatalog.metricTitle(for: kind)).font(.headline)
                if snapshot.date == nil {
                    Text(kind == "stress" ? LoxisL10n.tr("health.feature.no_manual_reading") : LoxisL10n.tr("health.feature.no_readings")).font(.title3.weight(.semibold)).foregroundStyle(.secondary)
                } else {
                    HStack(alignment: .firstTextBaseline, spacing: 5) {
                        Text(snapshot.valueText)
                            .font(.system(size: 34, weight: .bold)).monospacedDigit()
                            .lineLimit(1).minimumScaleFactor(0.7)
                        if let unitText = snapshot.unitText {
                            Text(unitText).font(.subheadline).foregroundStyle(.secondary)
                        }
                    }
                }
                if let secondary = snapshot.secondaryText {
                    Text(secondary).font(.footnote).foregroundStyle(tint)
                }
            }
            Spacer(minLength: 0)
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder
    private var timestampRow: some View {
        if let date = snapshot.date {
            HStack(spacing: 6) {
                Image(systemName: "clock").font(.caption)
                if HealthVitalCatalog.dailyTotalKinds.contains(kind) {
                    Text(LoxisL10n.tr("health.vital.updated_at", date.formatted(date: .omitted, time: .shortened)))
                } else if kind == "heartRate", let record = HealthVitalCatalog.latestRecord(for: kind, in: records),
                          SleepHeartRateDisplay.provenance(record) != nil {
                    Text(LoxisL10n.tr("health.sleep.hr.interval") + ": " +
                         Date(timeIntervalSince1970: Double(record.startMs) / 1000).formatted(date: .omitted, time: .shortened) +
                         " – " + date.formatted(date: .omitted, time: .shortened))
                } else {
                    Text(LoxisL10n.tr("health.vital.measured_at", date.formatted(date: .abbreviated, time: .shortened)))
                }
                Text("·")
                TimelineView(.periodic(from: .now, by: 60)) { context in
                    Text(HealthVitalFormat.elapsedShort(since: date, now: context.date))
                }
            }
            .font(.subheadline)
            .foregroundStyle(.secondary)
        }
    }

    private var measureSection: some View {
        VStack(spacing: 8) {
            Button {
                onMeasure(kind)
                dismiss()
            } label: {
                HStack(spacing: 8) {
                    if sending {
                        ProgressView().controlSize(.small).tint(.white)
                    } else {
                        WearOSWatchIcon(size: 18)
                    }
                    Text(sending ? LoxisL10n.tr("health.vital.sending") : LoxisL10n.tr("health.vital.measure_now_on_watch"))
                        .font(.headline)
                }
                .frame(maxWidth: .infinity, minHeight: 32)
            }
            .buttonStyle(.borderedProminent)
            .buttonBorderShape(.capsule)
            .tint(.accentColor)
            .controlSize(.large)
            .disabled(!canMeasure || sending)
            .opacity(canMeasure ? 1 : 0.55)
            if !canMeasure {
                Text(LoxisL10n.tr("health.vital.connect_to_measure"))
                    .font(.caption).foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
    }

    @ViewBuilder
    private var breakdownSection: some View {
        if HealthVitalCatalog.dailyTotalKinds.contains(kind) {
            if let today = HealthVitalCatalog.todayTotal(for: kind, in: records) {
                VStack(alignment: .leading, spacing: 8) {
                    sectionHeader(LoxisL10n.tr("health.vital.todays_total"))
                    VStack(spacing: 0) {
                        LabeledContent(LoxisL10n.tr("health.vital.total"), value: formatDailyTotal(today.value))
                            .font(.subheadline)
                            .padding(.vertical, 7)
                        Divider()
                        LabeledContent(LoxisL10n.tr("health.widget.updated"), value: today.lastDate.formatted(date: .omitted, time: .shortened))
                            .font(.subheadline)
                            .padding(.vertical, 7)
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 4)
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Color.primary.opacity(0.06), lineWidth: 0.75))
                }
            }
        } else if let record = HealthVitalCatalog.latestRecord(for: kind, in: records) {
            let rows = HealthVitalBreakdown.rows(for: kind, in: record)
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    sectionHeader(kind == "stress" ? StressIndexPresentation(record).snapshotHeading :
                        (record.source == "sleep" ? LoxisL10n.tr("health.sleep.hr.bucket") : LoxisL10n.tr("health.feature.latest_reading")))
                    Spacer()
                    if record.source == "sleep" {
                        Text(LoxisL10n.tr(SleepHeartRateDisplay.provenance(record)?.labelKey ?? "health.sleep.hr.unknown"))
                            .font(.caption).foregroundStyle(.secondary)
                    } else if record.source == "stress" {
                        Text(LoxisL10n.tr("health.feature.from_stress_check"))
                            .font(.caption).foregroundStyle(.secondary)
                    } else {
                        Button(LoxisL10n.tr("common.delete"), role: .destructive) { pendingDeletion = record }
                            .font(.subheadline).frame(minHeight: 44)
                    }
                }
                if rows.isEmpty {
                    Text(LoxisL10n.tr("health.vital.no_values")).font(.footnote).foregroundStyle(.secondary)
                } else {
                    VStack(spacing: 0) {
                        ForEach(rows.indices, id: \.self) { index in
                            if index > 0 { Divider() }
                            LabeledContent(rows[index].label, value: rows[index].value)
                                .font(.subheadline)
                                .padding(.vertical, 7)
                        }
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 4)
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Color.primary.opacity(0.06), lineWidth: 0.75))
                }
            }
        }
    }

    @ViewBuilder
    private var recentSection: some View {
        if kind == "steps" {
            let periods = Array(HealthVitalCatalog.stepActivityPeriods(in: records).prefix(20))
            VStack(alignment: .leading, spacing: 8) {
                sectionHeader(LoxisL10n.tr("health.vital.recent"))
                if periods.isEmpty {
                    Text(LoxisL10n.tr("health.vital.activity_periods_hint")).font(.footnote).foregroundStyle(.secondary)
                } else {
                    VStack(spacing: 0) {
                        ForEach(Array(periods.enumerated()), id: \.element.id) { index, period in
                            if index > 0 { Divider() }
                            StepActivityPeriodRow(period: period)
                        }
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 4)
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Color.primary.opacity(0.06), lineWidth: 0.75))
                }
            }
        } else if HealthVitalCatalog.dailyTotalKinds.contains(kind) {
            let days = dailyHistory(for: kind)
            VStack(alignment: .leading, spacing: 8) {
                sectionHeader(LoxisL10n.tr("health.vital.daily_totals"))
                if days.isEmpty {
                    Text(LoxisL10n.tr("health.vital.activity_totals_hint")).font(.footnote).foregroundStyle(.secondary)
                } else {
                    VStack(spacing: 0) {
                        ForEach(Array(days.enumerated()), id: \.element.day) { index, entry in
                            if index > 0 { Divider() }
                            HStack {
                                Text(formatDailyTotal(entry.value))
                                    .font(.body.weight(.medium)).monospacedDigit()
                                Spacer(minLength: 12)
                                Text(dayLabel(entry.day))
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                            .padding(.vertical, 10)
                        }
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 4)
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Color.primary.opacity(0.06), lineWidth: 0.75))
                }
            }
        } else {
            let recent = records.filter { $0.kind == kind }
                .sorted { ($0.endMs, $0.startMs) > ($1.endMs, $1.startMs) }
                .prefix(5)
            VStack(alignment: .leading, spacing: 8) {
                sectionHeader(LoxisL10n.tr("health.vital.recent"))
                if recent.isEmpty {
                    Text(LoxisL10n.tr("health.vital.measure_history_hint")).font(.footnote).foregroundStyle(.secondary)
                } else {
                    VStack(spacing: 0) {
                        ForEach(Array(recent.enumerated()), id: \.element.id) { index, record in
                            if index > 0 { Divider() }
                            HStack(alignment: .firstTextBaseline, spacing: 12) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(HealthVitalSnapshot.valueText(for: kind, in: record) ?? "—")
                                        .font(.body.weight(.medium)).monospacedDigit()
                                    if record.source == "sleep" {
                                        Text(LoxisL10n.tr(SleepHeartRateDisplay.provenance(record)?.labelKey ?? "health.sleep.hr.unknown"))
                                            .font(.caption).foregroundStyle(.secondary)
                                        Text(Date(timeIntervalSince1970: Double(record.startMs) / 1000).formatted(date: .omitted, time: .shortened) +
                                             " – " + record.vitalDate.formatted(date: .omitted, time: .shortened))
                                            .font(.caption2).foregroundStyle(.secondary)
                                    } else if record.source == "googleHealth" {
                                        Text(LoxisL10n.tr("health.google.source"))
                                            .font(.caption).foregroundStyle(.secondary)
                                    } else if record.source == "stress" {
                                        Text(LoxisL10n.tr("health.feature.from_stress_check"))
                                            .font(.caption).foregroundStyle(.secondary)
                                    } else if kind == "ecg" {
                                        Text(record.ecgSignalQualityText)
                                            .font(.caption).foregroundStyle(.secondary)
                                    } else if isLowQuality(record) {
                                        Text(LoxisL10n.tr("health.vital.low_quality"))
                                            .font(.caption).foregroundStyle(.orange)
                                    } else if kind == "stress" {
                                        Text(StressIndexPresentation(record).caption)
                                            .font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                                Spacer(minLength: 12)
                                Text(record.vitalDate.formatted(date: .abbreviated, time: .shortened))
                                    .font(.caption).foregroundStyle(.secondary)
                                if record.source != "sleep" && record.source != "stress" {
                                    Button(role: .destructive) { pendingDeletion = record } label: {
                                        Image(systemName: "trash").frame(minWidth: 44, minHeight: 44)
                                    }
                                    .buttonStyle(.borderless)
                                    .accessibilityLabel(LoxisL10n.tr("health.history.delete_reading_accessibility"))
                                }
                            }
                            .padding(.vertical, 8)
                        }
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 4)
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Color.primary.opacity(0.06), lineWidth: 0.75))
                }
            }
        }
    }

    private struct DailyHistoryEntry {
        let day: Date
        let value: Double
    }

    private func dailyHistory(for kind: String) -> [DailyHistoryEntry] {
        let calendar = Calendar.current
        let uniqueDays = Set(records.filter { $0.kind == kind }.map { record in
            let ts = kind == "steps" && record.values["dailyTotal"] != nil ? record.endMs : record.startMs
            return calendar.startOfDay(for: Date(timeIntervalSince1970: Double(ts) / 1000))
        })
        return uniqueDays.sorted(by: >).prefix(7).compactMap { day in
            guard let total = HealthVitalCatalog.todayTotal(for: kind, in: records, now: day, calendar: calendar) else { return nil }
            return DailyHistoryEntry(day: day, value: total.value)
        }
    }

    private func formatDailyTotal(_ value: Double) -> String {
        switch kind {
        case "distance":
            return value >= 1000 ? HealthVitalFormat.joined(value / 1000, "km") : HealthVitalFormat.joined(value, "m", fraction: 0...0)
        case "calories":
            return HealthVitalFormat.joined(value, "kcal", fraction: 0...0)
        case "floors":
            return LoxisL10n.tr("health.vital.floors_count", HealthVitalFormat.number(value, fraction: 0...0))
        case "daylight":
            return HealthVitalFormat.joined(value, "min", fraction: 0...0)
        default:
            return LoxisL10n.tr("health.vital.steps_count", HealthVitalFormat.number(value, fraction: 0...0))
        }
    }

    private func dayLabel(_ day: Date) -> String {
        if Calendar.current.isDateInToday(day) { return LoxisL10n.tr("health.vital.today") }
        if Calendar.current.isDateInYesterday(day) { return LoxisL10n.tr("health.vital.yesterday") }
        return day.formatted(date: .abbreviated, time: .omitted)
    }

    private func sectionHeader(_ title: String) -> some View {
        Text(title)
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(.secondary)
    }
}

// MARK: - Extracted tile subviews (keeps swiftc type-checking fast)

private struct StepActivityPeriodRow: View {
    let period: HealthVitalCatalog.StepActivityPeriod

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            Text(stepsText)
                .font(.body.weight(.semibold))
                .monospacedDigit()
            Spacer(minLength: 12)
            Text(timeLabel)
                .font(.caption)
                .foregroundStyle(.secondary)
                .monospacedDigit()
        }
        .padding(.vertical, 10)
    }

    private var stepsText: String {
        let count = HealthVitalFormat.number(Double(period.steps), fraction: 0...0)
        return LoxisL10n.tr(period.steps == 1 ? "health.vital.step_count" : "health.vital.steps_count", count)
    }

    private var timeLabel: String {
        let calendar = Calendar.current
        let start = period.startDate
        let end = period.endDate
        let startText = start.formatted(date: .omitted, time: .shortened)
        let timeRange: String
        if calendar.isDate(start, equalTo: end, toGranularity: .minute) {
            timeRange = startText
        } else {
            let endText = end.formatted(date: .omitted, time: .shortened)
            timeRange = "\(startText) – \(endText)"
        }
        if calendar.isDateInToday(start) {
            return timeRange
        }
        if calendar.isDateInYesterday(start) {
            return LoxisL10n.tr("health.vital.yesterday_time", timeRange)
        }
        let dayText = start.formatted(.dateTime.day().month(.abbreviated))
        return "\(dayText) · \(timeRange)"
    }
}

private struct VitalMiniChip: View {
    let value: String
    var label: String? = nil
    let tint: Color

    var body: some View {
        VStack(alignment: .leading, spacing: 1) {
            if let label {
                Text(label).font(.caption2).foregroundStyle(.secondary)
            }
            Text(value).font(.caption.weight(.semibold)).monospacedDigit().foregroundStyle(.primary)
        }
        .padding(.horizontal, 8).padding(.vertical, 4)
        .background(Color(uiColor: .tertiarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
    }
}

private struct VitalElapsedLabel: View {
    let date: Date

    var body: some View {
        TimelineView(.periodic(from: .now, by: 60)) { context in
            Text(HealthVitalFormat.elapsedShort(since: date, now: context.date))
                .font(.caption2)
                .foregroundStyle(.secondary)
                .monospacedDigit()
                .lineLimit(1)
        }
    }
}

/// Expanded content remains expanded at larger text sizes; its columns stack.
private struct AdaptiveTileRow<Content: View>: View {
    @Environment(\.dynamicTypeSize) private var typeSize
    @ViewBuilder let content: () -> Content
    var body: some View {
        if typeSize.isAccessibilitySize {
            VStack(alignment: .leading, spacing: 8) { content() }
        } else {
            HStack(alignment: .center, spacing: 10) { content() }
        }
    }
}

private struct SleepVitalTileView: View {
    let latestNight: HealthNightSummary?
    let readiness: Int?
    let emptyKey: String
    let isWide: Bool
    let tint: Color
    let editing: Bool

    private var durationText: String {
        guard let mins = latestNight?.coverageMinutes, mins > 0 else { return "—" }
        return HealthVitalFormat.duration(minutes: Int(mins.rounded()))
    }

    private var rangeText: String? {
        guard let night = latestNight,
              let start = night.stageWindows.first?.start ?? night.windows.first?.start else { return nil }
        let s = start.formatted(date: .omitted, time: .shortened)
        let e = night.end.formatted(date: .omitted, time: .shortened)
        return "\(s)–\(e)"
    }

    private var badgeText: String? {
        if let score = latestNight?.sleepScore { return LoxisL10n.tr("health.score.sleep_title") + " \(score)" }
        if let estimate = latestNight?.estimatedPrefixScore {
            return LoxisL10n.tr("health.score.prefix.title") + " " + estimate.value.formatted()
        }
        if let readiness { return LoxisL10n.tr("health.score.legacy_readiness") + " \(readiness)" }
        if let eff = latestNight?.sleepEfficiencyPercent { return LoxisL10n.tr("health.vital.asleep_percent", Int(eff.rounded()).formatted()) }
        return nil
    }

    var body: some View {
        if isWide { wideBody } else { compactBody }
    }

    private var wideBody: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                ZStack {
                    Circle().fill(tint.opacity(0.12))
                    Image(systemName: "moon.stars.fill").font(.subheadline.weight(.semibold)).foregroundStyle(tint)
                }
                .frame(width: 28, height: 28)
                Text(LoxisL10n.tr("health.feature.sleep")).font(.subheadline.weight(.semibold)).lineLimit(1)
                Spacer(minLength: 6)
                if let end = latestNight?.end {
                    VitalElapsedLabel(date: end)
                }
                if !editing {
                    Image(systemName: "chevron.right").font(.caption2.bold()).foregroundStyle(.tertiary)
                }
            }
            AdaptiveTileRow {
                VStack(alignment: .leading, spacing: 4) {
                    Text(durationText).font(.title2.bold()).monospacedDigit()
                    Text(LoxisL10n.tr(latestNight == nil ? emptyKey : "health.sleep.ui.recorded_coverage"))
                        .font(.caption).foregroundStyle(.secondary)
                    if let badgeText {
                        Text(badgeText)
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(.secondary)
                            .padding(.horizontal, 8).padding(.vertical, 3)
                            .background(Color(uiColor: .tertiarySystemGroupedBackground), in: Capsule())
                    }
                }
                VStack(alignment: .leading, spacing: 6) {
                    if let night = latestNight, !night.stageWindows.isEmpty {
                        SleepMiniStageBar(windows: night.stageWindows)
                            .frame(maxWidth: 144)
                        if let caption = Self.stageSummary(night.stageWindows) {
                            Text(caption).font(.caption2.monospacedDigit()).foregroundStyle(.secondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    if let rangeText {
                        Text(rangeText)
                            .font(.caption2.monospacedDigit())
                            .foregroundStyle(.secondary)
                    }
                }
            }
        }
        .frame(minHeight: 92, alignment: .topLeading)
    }

    /// Positive stage durations are summaries of observed intervals, not extra time
    /// inferred from the overnight recording range. Unknown stages are not sleep.
    private static func stageSummary(_ windows: [HealthSleepStageWindow]) -> String? {
        let stages: [(HealthSleepStage, String)] = [(.deep, "health.sleep.nap_stage.deep"), (.rem, "health.sleep.nap_stage.rem")]
        let parts = stages.compactMap { stage, key -> String? in
            let seconds = windows.lazy.filter { $0.stage == stage }.reduce(0.0) { $0 + max(0, $1.end.timeIntervalSince($1.start)) }
            guard seconds >= 60 else { return nil }
            return LoxisL10n.tr(key) + " " + HealthVitalFormat.duration(minutes: Int(seconds / 60))
        }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }

    private var compactBody: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .top) {
                ZStack {
                    Circle().fill(tint.opacity(0.12))
                    Image(systemName: "moon.stars.fill").font(.subheadline.weight(.semibold)).foregroundStyle(tint)
                }
                .frame(width: 30, height: 30)
                Spacer()
                if !editing {
                    Image(systemName: "chevron.right").font(.caption2.bold()).foregroundStyle(.tertiary)
                }
            }
            Text(LoxisL10n.tr("health.feature.sleep")).font(.subheadline.weight(.semibold)).lineLimit(1)
            Text(durationText).font(.title2.bold()).monospacedDigit().lineLimit(1).minimumScaleFactor(0.75)
            if let latestNight {
                Text(LoxisL10n.tr("health.sleep.ui.recorded_coverage")).font(.caption).foregroundStyle(.secondary)
                if let score = latestNight.sleepScore {
                    Text(LoxisL10n.tr("health.score.sleep_title") + ": " + score.formatted()).font(.caption)
                }
            }
            Spacer(minLength: 0)
            if let end = latestNight?.end {
                VitalElapsedLabel(date: end)
            } else {
                Text(LoxisL10n.tr(emptyKey)).font(.caption2).foregroundStyle(.tertiary)
            }
        }
        .frame(minHeight: 112, alignment: .topLeading)
    }
}

private struct StepsWideTileDetail: View {
    let records: [HealthRecord]
    let tint: Color
    let valueText: String

    private let goal: Double = 6_000.0

    var body: some View {
        let total = HealthVitalCatalog.todayTotal(for: "steps", in: records)?.value
        let progress = total.map { min(max($0 / goal, 0), 1) }
        let dist = HealthVitalCatalog.todayTotal(for: "distance", in: records)?.value
        let cal: Double? = HealthVitalCatalog.caloriesIncludeBmr(in: records)
            ? HealthVitalCatalog.todayTotal(for: "calories", in: records)?.value : nil
        VStack(alignment: .leading, spacing: 6) {
            VStack(alignment: .leading, spacing: 6) {
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(valueText).font(.title2.bold()).monospacedDigit()
                    Text(LoxisL10n.tr("health.vital.of_goal", Int(goal).formatted())).font(.caption).foregroundStyle(.secondary)
                }
                if let progress {
                    ProgressView(value: progress).tint(tint)
                } else {
                    Text(LoxisL10n.tr("health.dashboard.no_steps")).font(.caption).foregroundStyle(.secondary)
                }
                if dist != nil || cal != nil {
                    AdaptiveTileRow {
                        if let dist {
                            let distText = dist >= 1000 ? HealthVitalFormat.joined(dist / 1000, "km", fraction: 1...1) : HealthVitalFormat.joined(Double(Int(dist)), "m", fraction: 0...0)
                            VitalMiniChip(value: distText, tint: tint)
                        }
                        if let cal {
                            VitalMiniChip(value: LoxisL10n.tr("health.dashboard.total_energy", HealthVitalFormat.joined(cal, "kcal", fraction: 0...0)), tint: tint)
                        }
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

private struct HeartRateWideTileDetail: View {
    let valueText: String
    let series: [Double]
    let todayValues: [Double]
    let tint: Color

    var body: some View {
        AdaptiveTileRow {
            VStack(alignment: .leading, spacing: 2) {
                Text(valueText).font(.title.bold()).monospacedDigit()
                if let lo = todayValues.min(), let hi = todayValues.max() {
                    Text(LoxisL10n.tr("health.vital.today_hr_range", "\(Int(lo.rounded()))–\(Int(hi.rounded())) \(HealthVitalFormat.unit("bpm"))"))
                        .font(.caption).foregroundStyle(.secondary).monospacedDigit()
                }
            }
            if series.count >= 2 {
                VitalMiniSparkline(values: series, tint: tint, unit: "bpm")
                    .frame(width: 126, height: 48)
            } else {
                if series.isEmpty {
                    Text(LoxisL10n.tr("health.feature.no_readings")).font(.caption).foregroundStyle(.secondary)
                }
            }
        }
    }
}

private struct BiaWideTileDetail: View {
    let valueText: String
    let latest: HealthRecord?
    let tint: Color

    var body: some View {
        AdaptiveTileRow {
            VStack(alignment: .leading, spacing: 2) {
                Text(valueText).font(.title.bold()).monospacedDigit()
                Text(LoxisL10n.tr("health.trend.fat")).font(.caption).foregroundStyle(.secondary)
            }
            if let latest {
                AdaptiveTileRow {
                    if let muscle = latest.values["skeletalMuscleMassKg"] {
                        VitalMiniChip(value: HealthVitalFormat.joined(muscle, "kg"), label: LoxisL10n.tr("health.vital.muscle"), tint: tint)
                    }
                    if let water = latest.values["totalBodyWaterLiters"] {
                        VitalMiniChip(value: HealthVitalFormat.joined(water, "L"), label: LoxisL10n.tr("health.vital.water"), tint: tint)
                    }
                    if let bmr = latest.values["bmrKcal"] {
                        VitalMiniChip(value: "\(Int(bmr.rounded()))", label: LoxisL10n.tr("health.vital.bmr"), tint: tint)
                    }
                }
            }
        }
    }
}

private struct EcgWideTileDetail: View {
    let snapshot: HealthVitalSnapshot
    let latest: HealthRecord?

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(snapshot.valueText).font(.title2.bold()).monospacedDigit()
            if let detail = snapshot.secondaryText {
                Text(detail).font(.caption).foregroundStyle(.secondary)
            }
            if let latest {
                // A decorative heartbeat here looks like actual patient data.
                // The preview only renders the stored trace for this exact recording.
                HealthECGStripPreview(recordID: latest.id, height: 72)
                    .id(latest.id).allowsHitTesting(false)
            }
        }
    }
}

private struct GenericWideTileDetail: View {
    let kind: String
    let snapshot: HealthVitalSnapshot
    let series: [Double]
    let unit: String
    let tint: Color

    var body: some View {
        AdaptiveTileRow {
            VStack(alignment: .leading, spacing: 3) {
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(snapshot.valueText).font(.title2.bold()).monospacedDigit()
                    if let unitText = snapshot.unitText {
                        Text(unitText).font(.caption).foregroundStyle(.secondary)
                    }
                }
                if let secondary = snapshot.secondaryText {
                    Text(secondary).font(.caption).foregroundStyle(.secondary).lineLimit(kind == "stress" ? 3 : 1)
                }
            }
            if series.count >= 2 {
                VitalMiniSparkline(values: series, tint: tint, unit: unit)
                    .frame(width: 120, height: 46)
            } else if let date = snapshot.date {
                VStack(alignment: .leading, spacing: 2) {
                    Text(LoxisL10n.tr("health.feature.latest_reading")).font(.caption2)
                    Text(date.formatted(date: .abbreviated, time: .shortened))
                        .font(.caption.monospacedDigit())
                }.foregroundStyle(.secondary)
            } else {
                Text(LoxisL10n.tr("health.feature.no_readings")).font(.caption).foregroundStyle(.secondary)
            }
        }
    }
}

// MARK: - Resize handle, sparkline and sleep-stage bar

private struct ResizeCornerArc: View {
    let tint: Color
    var isActive: Bool = false
    var willToggle: Bool = false
    @Environment(\.colorScheme) private var colorScheme

    var body: some View {
        Canvas { context, size in
            var path = Path()
            let inset: CGFloat = 4
            let r: CGFloat = 14
            let cx = size.width - inset - r
            let cy = size.height - inset - r
            // Cubic Bezier approximation of a 90° circular arc (k = 0.55228475).
            let k: CGFloat = 0.55228475
            path.move(to: CGPoint(x: cx, y: cy + r))
            path.addCurve(
                to: CGPoint(x: cx + r, y: cy),
                control1: CGPoint(x: cx + r * k, y: cy + r),
                control2: CGPoint(x: cx + r, y: cy + r * k)
            )
            let rimColor: Color = willToggle
                ? .white.opacity(colorScheme == .dark ? 0.6 : 0.94)
                : .black.opacity(colorScheme == .dark ? 0.68 : 0.36)
            context.stroke(path, with: .color(rimColor), style: StrokeStyle(lineWidth: 8.2, lineCap: .round, lineJoin: .round))
            let mainColor: Color = willToggle
                ? tint
                : (colorScheme == .dark ? .white : .white)
            context.stroke(path, with: .color(mainColor), style: StrokeStyle(lineWidth: 5.2, lineCap: .round, lineJoin: .round))

            // Subtle inner grip arc so the corner resize handle reads clearly at rest against tinted cards.
            var inner = Path()
            let r2: CGFloat = 8
            let cx2 = size.width - inset - r2 - 2
            let cy2 = size.height - inset - r2 - 2
            inner.move(to: CGPoint(x: cx2, y: cy2 + r2))
            inner.addCurve(
                to: CGPoint(x: cx2 + r2, y: cy2),
                control1: CGPoint(x: cx2 + r2 * k, y: cy2 + r2),
                control2: CGPoint(x: cx2 + r2, y: cy2 + r2 * k)
            )
            context.stroke(inner, with: .color(tint.opacity(isActive ? 0.9 : 0.65)), style: StrokeStyle(lineWidth: 2.2, lineCap: .round))
        }
        .shadow(
            color: isActive
                ? tint.opacity(willToggle ? 0.65 : 0.42)
                : .black.opacity(colorScheme == .dark ? 0.5 : 0.24),
            radius: isActive ? 7 : 3,
            x: 0,
            y: isActive ? 2 : 1
        )
        .accessibilityHidden(true)
    }
}

private struct VitalJiggleModifier: ViewModifier {
    let active: Bool
    let paused: Bool
    let isWide: Bool
    let seed: Int
    let reduceMotion: Bool

    @State private var wobblePhase = false

    private var shouldJiggle: Bool {
        active && !paused && !reduceMotion
    }

    private var angleDegrees: Double {
        guard shouldJiggle else { return 0 }
        let base: Double = wobblePhase ? 0.85 : -0.85
        return seed.isMultiple(of: 2) ? base : -base
    }

    func body(content: Content) -> some View {
        content
            .rotationEffect(.degrees(angleDegrees))
            .task(id: "\(active)-\(paused)-\(isWide)-\(reduceMotion)") {
                if shouldJiggle {
                    wobblePhase = false
                    try? await Task.sleep(nanoseconds: 20_000_000)
                    guard !Task.isCancelled, shouldJiggle else { return }
                    withAnimation(.easeInOut(duration: 0.15).repeatForever(autoreverses: true)) {
                        wobblePhase = true
                    }
                } else {
                    withAnimation(.easeOut(duration: 0.15)) {
                        wobblePhase = false
                    }
                }
            }
    }
}

private struct ResizeCornerHandle: View {
    let tint: Color
    let isActive: Bool
    let willToggle: Bool
    let reduceMotion: Bool

    var body: some View {
        ZStack(alignment: .bottomTrailing) {
            Color.clear
            ResizeCornerArc(tint: tint, isActive: isActive, willToggle: willToggle)
                .frame(width: 28, height: 28)
                .scaleEffect(isActive && !reduceMotion ? (willToggle ? 1.22 : 1.18) : 1.0, anchor: .bottomTrailing)
        }
        .frame(width: 44, height: 44)
        .contentShape(Rectangle())
        .animation(reduceMotion ? nil : .spring(response: 0.22, dampingFraction: 0.72), value: isActive)
        .animation(reduceMotion ? nil : .spring(response: 0.22, dampingFraction: 0.72), value: willToggle)
    }
}

private struct VitalResizePreviewOverlay: View {
    let isWide: Bool
    let dx: CGFloat
    let willToggle: Bool
    let threshold: CGFloat
    let tint: Color

    private var label: String {
        isWide ? LoxisL10n.tr("health.vital.compact_target") : LoxisL10n.tr("health.vital.wide_target")
    }

    private var iconName: String {
        isWide ? "arrow.right.and.left" : "arrow.left.and.right"
    }

    private var progress: Double {
        let relevant = isWide ? max(0, -dx) : max(0, dx)
        return Double(min(1, relevant / max(1, threshold)))
    }

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: 18, style: .continuous)
        ZStack {
            shape
                .fill(tint.opacity(willToggle ? 0.14 : 0.05 * progress))
            shape
                .strokeBorder(
                    willToggle ? tint : tint.opacity(0.45 + 0.3 * progress),
                    style: StrokeStyle(lineWidth: willToggle ? 2.5 : 1.5, dash: willToggle ? [] : [6, 5])
                )
            ResizeTargetBadge(
                label: label,
                iconName: iconName,
                tint: tint,
                willToggle: willToggle
            )
            .scaleEffect(willToggle ? 1.06 : CGFloat(0.9 + 0.1 * progress))
            .opacity(max(0.55, 0.55 + 0.45 * progress))
        }
        .allowsHitTesting(false)
    }
}

private struct ResizeTargetBadge: View {
    let label: String
    let iconName: String
    let tint: Color
    let willToggle: Bool

    var body: some View {
        let content = HStack(spacing: 5) {
            Image(systemName: iconName)
                .font(.caption2.weight(.bold))
            Text(label)
                .font(.caption.weight(.bold))
        }
        .foregroundStyle(willToggle ? Color.white : tint)
        .padding(.horizontal, 10)
        .padding(.vertical, 6)

        content
            .background(willToggle ? tint : Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
            .overlay(Capsule().strokeBorder(tint.opacity(willToggle ? 0.25 : 0.45), lineWidth: 0.75))
    }
}

private struct SleepMiniStageBar: View {
    let windows: [HealthSleepStageWindow]

    var body: some View {
        let deep = duration(.deep)
        let rem = duration(.rem)
        let core = duration(.light)
        let awake = duration(.awake)
        let total = max(1, deep + rem + core + awake)
        let deepRatio: CGFloat = CGFloat(deep / total)
        let coreRatio: CGFloat = CGFloat(core / total)
        let remRatio: CGFloat = CGFloat(rem / total)
        let awakeRatio: CGFloat = CGFloat(awake / total)
        GeometryReader { geo in
            HStack(spacing: 2) {
                if deep > 0 { segment(Color(red: 0.34, green: 0.25, blue: 0.85), width: geo.size.width * deepRatio) }
                if core > 0 { segment(Color(red: 0.22, green: 0.52, blue: 1.0), width: geo.size.width * coreRatio) }
                if rem > 0 { segment(Color(red: 0.35, green: 0.78, blue: 0.98), width: geo.size.width * remRatio) }
                if awake > 0 { segment(Color(red: 1.0, green: 0.42, blue: 0.35), width: geo.size.width * awakeRatio) }
            }
            .clipShape(Capsule())
        }
        .frame(height: 10)
        .accessibilityHidden(true)
    }

    private func duration(_ stage: HealthSleepStage) -> Double {
        windows.filter { $0.stage == stage }.reduce(0) { $0 + max(0, $1.end.timeIntervalSince($1.start)) }
    }

    private func segment(_ color: Color, width: CGFloat) -> some View {
        RoundedRectangle(cornerRadius: 3, style: .continuous)
            .fill(color)
            .frame(width: max(3, width))
    }
}

private struct VitalMiniSparkline: View {
    let values: [Double]
    let tint: Color
    var unit: String = ""

    var body: some View {
        let lo = values.min() ?? 0
        let hi = values.max() ?? 1
        VStack(alignment: .trailing, spacing: 2) {
            Canvas { context, size in
                guard values.count >= 2, size.width > 12, size.height > 12 else { return }
                let span = max(hi - lo, 0.001)
                let pad: CGFloat = 6
                let w = max(1, size.width - pad * 2)
                let h = max(1, size.height - pad * 2)
                let step = w / CGFloat(values.count - 1)
                var line = Path()
                for (idx, val) in values.enumerated() {
                    let norm: CGFloat = CGFloat((val - lo) / span)
                    let x: CGFloat = pad + CGFloat(idx) * step
                    let y: CGFloat = pad + h * (1 - norm)
                    if idx == 0 { line.move(to: CGPoint(x: x, y: y)) }
                    else { line.addLine(to: CGPoint(x: x, y: y)) }
                }
                var fill = line
                fill.addLine(to: CGPoint(x: pad + w, y: pad + h))
                fill.addLine(to: CGPoint(x: pad, y: pad + h))
                fill.closeSubpath()
                context.fill(
                    fill,
                    with: .linearGradient(
                        Gradient(colors: [tint.opacity(0.24), tint.opacity(0.02)]),
                        startPoint: CGPoint(x: size.width / 2, y: pad),
                        endPoint: CGPoint(x: size.width / 2, y: pad + h)
                    )
                )
                context.stroke(line, with: .color(tint), style: StrokeStyle(lineWidth: 2, lineCap: .round, lineJoin: .round))
                if let last = values.last {
                    let lx = pad + w
                    let ly = pad + h * (1 - CGFloat((last - lo) / span))
                    let dot = Path(ellipseIn: CGRect(x: lx - 3.5, y: ly - 3.5, width: 7, height: 7))
                    context.fill(dot, with: .color(tint))
                }
            }
            Text(rangeCaption(lo: lo, hi: hi))
                .font(.system(size: 10, weight: .medium)).monospacedDigit()
                .foregroundStyle(.secondary)
                .lineLimit(1)
        }
        .accessibilityHidden(true)
    }

    private func rangeCaption(lo: Double, hi: Double) -> String {
        let a = HealthVitalFormat.number(lo, fraction: 0...1)
        let b = HealthVitalFormat.number(hi, fraction: 0...1)
        return unit.isEmpty ? "\(a)–\(b)" : "\(a)–\(b) \(HealthVitalFormat.unit(unit))"
    }
}

// MARK: - Add vitals sheet

/// Presented by the header "+" while customizing (or by the empty-grid CTA):
/// enabled vitals with `1×` / `2×` width toggle, every kind not currently on the
/// grid, plus "Reset to Default".
@MainActor
struct HealthVitalAddSheet: View {
    let order: [String]
    let wideKinds: Set<String>
    let visibleKinds: Set<String>
    let onAdd: (String) -> Void
    let onToggleWide: (String) -> Void
    let onReset: () -> Void

    @Environment(\.dismiss) private var dismiss

    private var enabledKinds: [String] { order.filter { visibleKinds.contains($0) } }

    private var availableKinds: [String] {
        HealthVitalCatalog.allKinds.filter { visibleKinds.contains($0) && !order.contains($0) }
    }

    var body: some View {
        NavigationStack {
            List {
                if !enabledKinds.isEmpty {
                    Section {
                        ForEach(enabledKinds, id: \.self) { kind in
                            enabledRow(for: kind)
                        }
                    } header: {
                        Text(LoxisL10n.tr("health.vital.on_grid"))
                    } footer: {
                        Text(LoxisL10n.tr("health.vital.slot_hint"))
                    }
                }
                Section {
                    if availableKinds.isEmpty {
                        Text(LoxisL10n.tr("health.vital.all_added")).foregroundStyle(.secondary)
                    } else {
                        ForEach(availableKinds, id: \.self) { kind in
                            addRow(for: kind)
                        }
                    }
                } header: {
                    Text(LoxisL10n.tr("health.vital.add_vitals"))
                } footer: {
                    Text(LoxisL10n.tr("health.vital.add_vitals_hint"))
                }
                Section {
                    Button(LoxisL10n.tr("health.vital.reset_default")) { onReset() }
                } footer: {
                    Text(LoxisL10n.tr("health.vital.reset_hint"))
                }
            }
            .navigationTitle(LoxisL10n.tr("health.vital.customize_vitals"))
            .navigationBarTitleDisplayMode(.inline)
            .softTopScrollEdge()
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(LoxisL10n.tr("common.done")) { dismiss() }
                }
            }
        }
    }

    private func enabledRow(for kind: String) -> some View {
        let tint = HealthVitalCatalog.metricTint(for: kind)
        let isWide = wideKinds.contains(kind)
        return HStack(spacing: 12) {
            ZStack {
                Circle().fill(tint.opacity(0.12))
                Image(systemName: HealthVitalCatalog.metricIcon(for: kind))
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(tint)
            }
            .frame(width: 30, height: 30)
            Text(HealthVitalCatalog.metricTitle(for: kind))
            Spacer(minLength: 8)
            Button {
                onToggleWide(kind)
            } label: {
                Text(isWide ? "2×" : "1×")
                    .font(.caption.weight(.bold)).monospacedDigit()
                    .foregroundStyle(isWide ? Color.white : tint)
                    .padding(.horizontal, 10).padding(.vertical, 5)
                    .background(isWide ? tint : tint.opacity(0.12), in: Capsule())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(LoxisL10n.tr("health.vital.width_accessibility", HealthVitalCatalog.metricTitle(for: kind), isWide ? LoxisL10n.tr("health.vital.two_slots") : LoxisL10n.tr("health.vital.one_slot")))
        }
        .contentShape(Rectangle())
    }

    private func addRow(for kind: String) -> some View {
        let tint = HealthVitalCatalog.metricTint(for: kind)
        return HStack(spacing: 12) {
            ZStack {
                Circle().fill(tint.opacity(0.12))
                Image(systemName: HealthVitalCatalog.metricIcon(for: kind))
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(tint)
            }
            .frame(width: 30, height: 30)
            Text(HealthVitalCatalog.metricTitle(for: kind))
            Spacer(minLength: 8)
            Button {
                onAdd(kind)
            } label: {
                Image(systemName: "plus.circle.fill").font(.title3).foregroundStyle(tint)
            }
            .buttonStyle(.plain)
            .accessibilityLabel(LoxisL10n.tr("health.vital.add_accessibility", HealthVitalCatalog.metricTitle(for: kind)))
        }
        .contentShape(Rectangle())
    }
}
