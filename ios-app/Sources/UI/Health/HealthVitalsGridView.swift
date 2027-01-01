//
// HealthVitalsGridView.swift — unified, customizable Health overview.
//
// The dashboard supplies authorized snapshot records and action callbacks.
// Tile layout is a device preference, independent of watch identity and data.
//

import Foundation
import QuartzCore
import SwiftUI
import UIKit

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
        HealthDailyTotals.calorieTotal(on: now, in: records, asOf: now, calendar: calendar)?.includesBMR == true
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
        if kind == "calories" {
            // Capture offset anchors the counter to a date; it is not a measurement.
            seen.formUnion(["dailyUtcOffsetMinutes", "dailyTotal"])
            if HealthDailyTotals.isWearCalorieCounter(record), let value = record.values["dailyTotal"] {
                rows.append((LoxisL10n.tr("health.vital.total"), HealthVitalFormat.joined(value, "kcal")))
            }
        }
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

/// All tiles are siblings even when changing rows. Layout, rather than structural
/// identity, controls their positions: SwiftUI can interpolate size and placement.
private struct VitalWideKey: LayoutValueKey {
    static let defaultValue = false
}

private struct VitalTileLayout: Layout {
    let singleColumn: Bool
    let spacing: CGFloat = 12

    private func arrangement(width: CGFloat, subviews: Subviews) -> (frames: [CGRect], height: CGFloat) {
        let fullWidth = max(0, width)
        let half = max(0, (fullWidth - spacing) / 2)
        var frames: [CGRect] = []
        var y: CGFloat = 0
        var pending = false
        var rowHeight: CGFloat = 0
        for child in subviews {
            let wide = singleColumn || child[VitalWideKey.self]
            if wide && pending {
                y += rowHeight + spacing
                pending = false
                rowHeight = 0
            }
            let w = wide ? fullWidth : half
            let h = child.sizeThatFits(ProposedViewSize(width: w, height: nil)).height
            frames.append(CGRect(x: pending ? half + spacing : 0, y: y, width: w, height: h))
            rowHeight = max(rowHeight, h)
            if wide || pending {
                y += rowHeight + spacing
                rowHeight = 0
                pending = false
            } else {
                pending = true
            }
        }
        let height = pending ? y + rowHeight : max(0, y - spacing)
        return (frames, height)
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width.flatMap { $0.isFinite ? $0 : nil } ?? 320
        return CGSize(width: width, height: arrangement(width: width, subviews: subviews).height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        let frames = arrangement(width: bounds.width, subviews: subviews).frames
        for (child, frame) in zip(subviews, frames) {
            child.place(at: CGPoint(x: bounds.minX + frame.minX, y: bounds.minY + frame.minY),
                        anchor: .topLeading,
                        proposal: ProposedViewSize(width: frame.width, height: frame.height))
        }
    }
}

private struct VitalTileFramesKey: PreferenceKey {
    static let defaultValue: [String: CGRect] = [:]
    static func reduce(value: inout [String: CGRect], nextValue: () -> [String: CGRect]) {
        value.merge(nextValue(), uniquingKeysWith: { _, new in new })
    }
}

/// The destination covers the actual scroll viewport, including the header and
/// gaps between rows. Replacing per-tile destinations avoids losing a stationary
/// finger when the grid itself scrolls away. No measurements enter the drag item.
@MainActor
private final class VitalDragScrollAssist: NSObject, ObservableObject, UIDropInteractionDelegate {
    static let gridSpace = "loxis.health.tile-grid"
    var frames: [String: CGRect] = [:]
    weak var probe: UIView?
    private weak var scroll: UIScrollView?
    private var interaction: UIDropInteraction?
    private var displayLink: CADisplayLink?
    var editing: Binding<Bool>?
    var order: Binding<[String]>?
    var reduceMotion = false
    private var source: String?
    private var token: String?
    private var pointer: CGPoint?
    private var lastInsertionPoint: CGPoint?
    private var lastInsertionSlot: CGRect?

    func attach(probe view: UIView) {
        guard view.window != nil else { return }
        var ancestor = view.superview
        while let found = ancestor {
            if let viewport = found as? UIScrollView {
                probe = view
                guard scroll !== viewport else { return }
                if let interaction { scroll?.removeInteraction(interaction) }
                scroll = viewport
                let drop = UIDropInteraction(delegate: self)
                viewport.addInteraction(drop)
                interaction = drop
                return
            }
            ancestor = found.superview
        }
    }

    func detach(_ view: UIView) {
        guard probe === view else { return }
        stop()
        if let interaction { scroll?.removeInteraction(interaction) }
        interaction = nil
        scroll = nil
        probe = nil
    }

    func provider(for kind: String) -> NSItemProvider {
        stop()
        // Only this specific drag from this dashboard instance may mutate its order.
        // The provider has own-process visibility and contains no user data.
        let type = "com.loxis.health-tile." + UUID().uuidString.lowercased()
        token = type
        source = kind
        let item = NSItemProvider()
        item.registerDataRepresentation(forTypeIdentifier: type, visibility: .ownProcess) { done in
            done(Data(), nil)
            return nil
        }
        return item
    }

    private func owns(_ session: UIDropSession) -> Bool {
        guard session.localDragSession != nil, session.items.count == 1, let token else { return false }
        return session.items[0].itemProvider.registeredTypeIdentifiers.contains(token)
    }

    func dropInteraction(_ interaction: UIDropInteraction, canHandle session: UIDropSession) -> Bool {
        owns(session) && editing?.wrappedValue == true
    }

    func dropInteraction(_ interaction: UIDropInteraction, sessionDidUpdate session: UIDropSession) -> UIDropProposal {
        guard owns(session), editing?.wrappedValue == true, let scroll, let window = scroll.window else {
            return UIDropProposal(operation: .cancel)
        }
        pointer = session.location(in: window)
        let speed = velocity(in: scroll, window: window)
        reorder(direction: speed)
        if speed != 0 && displayLink == nil {
            let link = CADisplayLink(target: self, selector: #selector(step(_:)))
            displayLink = link
            link.add(to: .main, forMode: .common)
        } else if speed == 0 {
            stopClock()
        }
        // The native SwiftUI drag source may advertise copy-only. The dummy
        // provider does not represent a file; the actual local move is ours.
        return UIDropProposal(operation: session.allowsMoveOperation ? .move : .copy)
    }

    private func velocity(in scroll: UIScrollView, window: UIWindow) -> CGFloat {
        guard let pointer else { return 0 }
        let visible = scroll.convert(scroll.bounds.inset(by: scroll.safeAreaInsets), to: window)
        return CGFloat(HealthDashboardTileLayout.dragScrollVelocity(position: Double(pointer.y),
                       top: Double(visible.minY), bottom: Double(visible.maxY)))
    }

    @objc private func step(_ link: CADisplayLink) {
        guard editing?.wrappedValue == true, let scroll, let window = scroll.window, pointer != nil else {
            stop(); return
        }
        let speed = velocity(in: scroll, window: window)
        let start = scroll.contentOffset.y
        let next = CGFloat(HealthDashboardTileLayout.scrollOffset(
            current: Double(start), velocity: Double(speed),
            elapsed: link.targetTimestamp - link.timestamp,
            minimum: Double(-scroll.adjustedContentInset.top),
            maximum: Double(scroll.contentSize.height - scroll.bounds.height + scroll.adjustedContentInset.bottom)))
        if next != start {
            scroll.setContentOffset(CGPoint(x: scroll.contentOffset.x, y: next), animated: false)
        }
        reorder(direction: speed)
        // Keep following the edge while the drag is active. A live layout
        // update (for example a reordered wide tile) can extend the content.
        if speed == 0 { stopClock() }
    }

    private func reorder(direction: CGFloat) {
        guard editing?.wrappedValue == true, let pointer, let probe, let window = probe.window,
              let source, let order, let index = order.wrappedValue.firstIndex(of: source) else { return }
        // The pointer stays in window coordinates, and the current offset converts it
        // to the grid's coordinates even without new SwiftUI geometry notifications.
        let point = probe.convert(pointer, from: window)
        let visible = order.wrappedValue.filter { frames[$0] != nil }
        guard let target = HealthDashboardTileLayout.hoveredTile(point: point, frames: frames, visible: visible),
              target != source, let to = order.wrappedValue.firstIndex(of: target),
              direction == 0 || (direction < 0 ? to < index : to > index) else { return }
        // A layout-only change under a still finger must never swap the same two
        // tiles back. Moving back across their boundary, however, is always allowed.
        guard HealthDashboardTileLayout.mayInsert(at: point, after: lastInsertionPoint,
                                                 previousSlot: lastInsertionSlot) else { return }
        lastInsertionPoint = point
        lastInsertionSlot = frames[target]
        let next = HealthDashboardTileLayout.orderMoving(source, onto: target, in: order.wrappedValue)
        withAnimation(reduceMotion ? nil : .spring(response: 0.30, dampingFraction: 0.90)) {
            order.wrappedValue = next
        }
        HealthVitalCatalog.saveOrder(next)
    }

    func dropInteraction(_ interaction: UIDropInteraction, sessionDidExit session: UIDropSession) {
        guard owns(session) else { return }
        pointer = nil
        lastInsertionPoint = nil
        lastInsertionSlot = nil
        stopClock()
    }

    func dropInteraction(_ interaction: UIDropInteraction, performDrop session: UIDropSession) {
        guard owns(session) else { return }
        stop()
    }

    func dropInteraction(_ interaction: UIDropInteraction, sessionDidEnd session: UIDropSession) {
        if owns(session) { stop() }
    }

    func stop() {
        stopClock()
        source = nil
        token = nil
        pointer = nil
        lastInsertionPoint = nil
        lastInsertionSlot = nil
    }

    private func stopClock() {
        displayLink?.invalidate()
        displayLink = nil
    }
}

private struct VitalScrollProbe: UIViewRepresentable {
    let assist: VitalDragScrollAssist
    @Binding var editing: Bool
    @Binding var order: [String]
    let reduceMotion: Bool

    final class Probe: UIView {
        weak var assist: VitalDragScrollAssist?
        override func didMoveToWindow() {
            super.didMoveToWindow()
            if window != nil { assist?.attach(probe: self) } else { assist?.detach(self) }
        }
        override func layoutSubviews() { super.layoutSubviews(); assist?.attach(probe: self) }
    }
    func makeUIView(context: Context) -> Probe {
        let view = Probe()
        view.isUserInteractionEnabled = false
        view.assist = assist
        return view
    }
    func updateUIView(_ view: Probe, context: Context) {
        assist.editing = $editing
        assist.order = $order
        assist.reduceMotion = reduceMotion
        view.assist = assist
        assist.attach(probe: view)
    }
    static func dismantleUIView(_ view: Probe, coordinator: ()) { view.assist?.detach(view) }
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

/// Translation is gesture-local: a finger moving one point redraws only this
/// ornament, not every tile's snapshot, chart and date formatting. A cancelled
/// drag automatically returns to rest without changing the persisted width.
private struct VitalEditableTile<Face: View, Remove: View>: View {
    let face: Face
    let remove: Remove
    let kind: String
    let isWide: Bool
    let tint: Color
    let onFinish: () -> Void
    let onResize: () -> Void
    let onTracking: (Bool) -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var typeSize
    @GestureState private var dx: CGFloat? = nil
    private let threshold: CGFloat = 32

    private func crosses(_ offset: CGFloat) -> Bool { isWide ? offset < -threshold : offset > threshold }
    private var willToggle: Bool { dx.map { crosses($0) } ?? false }
    private var scaleX: CGFloat {
        guard let dx, !reduceMotion else { return 1 }
        return 1 + (isWide ? min(0.025, max(-0.14, dx / 340)) : min(0.14, max(-0.025, dx / 340)))
    }

    private var handle: some View {
        ResizeCornerHandle(tint: tint, isActive: dx != nil, willToggle: willToggle, reduceMotion: reduceMotion)
            .onTapGesture { UIImpactFeedbackGenerator(style: .medium).impactOccurred(); onResize() }
            .highPriorityGesture(
                DragGesture(minimumDistance: 2, coordinateSpace: .global)
                    .updating($dx) { sample, offset, transaction in
                        transaction.animation = nil
                        offset = sample.translation.width
                    }
                    .onEnded { sample in
                        if crosses(sample.translation.width) { onResize() }
                    }
            )
            .accessibilityLabel(isWide
                ? LoxisL10n.tr("health.vital.shrink_accessibility", HealthVitalCatalog.metricTitle(for: kind))
                : LoxisL10n.tr("health.vital.expand_accessibility", HealthVitalCatalog.metricTitle(for: kind)))
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { onResize() }
    }

    var body: some View {
        face
            .onTapGesture { if dx == nil { onFinish() } }
            .accessibilityAction(named: Text(LoxisL10n.tr("common.done"))) { onFinish() }
            .overlay {
                if let dx {
                    VitalResizePreviewOverlay(isWide: isWide, dx: dx, willToggle: willToggle,
                                              threshold: threshold, tint: tint)
                }
            }
            .overlay(alignment: .topLeading) { remove.allowsHitTesting(dx == nil) }
            .overlay(alignment: .bottomTrailing) {
                if !typeSize.isAccessibilitySize {
                    handle
                }
            }
            .scaleEffect(x: scaleX, y: dx != nil && !reduceMotion ? 1.02 : 1, anchor: .topLeading)
            .shadow(color: dx != nil && !reduceMotion ? Color.primary.opacity(0.10) : .clear,
                    radius: 8, y: 3)
            .modifier(VitalJiggleModifier(active: true, paused: dx != nil, isWide: isWide,
                                          seed: kind.hashValue, reduceMotion: reduceMotion))
            .onChange(of: dx != nil) { tracking in onTracking(tracking) }
            .onChange(of: willToggle) { crossed in
                if crossed { UIImpactFeedbackGenerator(style: .medium).impactOccurred() }
            }
    }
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
    var latestNightTemperature: HealthNightTemperatureTileReading? = nil
    var sleepEmptyKey = "health.snapshot.empty"
    @Binding var isEditing: Bool
    let onMeasure: (String) -> Void
    let onDelete: (String) -> Void

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var typeSize
    @StateObject private var scrollAssist = VitalDragScrollAssist()
    @State private var order: [String] = HealthVitalCatalog.loadOrder()
    @State private var wideKinds: Set<String> = HealthVitalCatalog.loadWideKinds()
    @State private var showAddSheet = false
    @State private var selectedVital: HealthVitalSelection? = nil
    @State private var activeResizeKind: String?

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
        if kind == "skinTemp", latestNightTemperature != nil { return true }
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

    // A two-column phone grid stops being useful before the AX categories.
    // Keep the user's stored tile sizes; only the presentation reflows.
    private var singleColumn: Bool { typeSize >= .xxLarge }

    private var visibleKinds: [String] { order.filter(isKindVisible) }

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
            if visibleKinds.isEmpty {
                emptyState
            } else {
                VitalTileLayout(singleColumn: singleColumn) {
                    ForEach(visibleKinds, id: \.self) { kind in
                        tile(for: kind)
                            .background {
                                GeometryReader { geometry in
                                    Color.clear.preference(key: VitalTileFramesKey.self,
                                        value: [kind: geometry.frame(in: .named(VitalDragScrollAssist.gridSpace))])
                                }
                            }
                            .zIndex(activeResizeKind == kind ? 10 : 0)
                            .layoutValue(key: VitalWideKey.self, value: wideKinds.contains(kind))
                    }
                }
                .coordinateSpace(name: VitalDragScrollAssist.gridSpace)
                .background(VitalScrollProbe(assist: scrollAssist, editing: $isEditing, order: $order,
                                            reduceMotion: reduceMotion)
                                .allowsHitTesting(false))
                .onPreferenceChange(VitalTileFramesKey.self) { scrollAssist.frames = $0 }
            }
        }
        .onChange(of: isEditing) { editing in
            if !editing { activeResizeKind = nil; scrollAssist.stop() }
        }
        .onDisappear { scrollAssist.stop() }
        .sheet(item: $selectedVital) { selection in
            let source = sourceSelection(for: selection.kind)
            HealthVitalDetailSheet(kind: selection.kind, records: source?.records ?? [], canMeasure: canMeasureKind(selection.kind), sending: sending, onMeasure: onMeasure, onDelete: onDelete,
                                   allowsMeasurement: capabilities?.supportsMeasure(selection.kind) == true,
                                   sourceLabel: source?.label,
                                   nightTemperature: selection.kind == "skinTemp" ? latestNightTemperature : nil)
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
        // Keep the native drag source alive when a long press switches its face
        // from navigation to editing. Group would distribute onDrag to its branches.
        ZStack(alignment: .topLeading) {
            if isEditing {
                VitalEditableTile(
                    face: tileContent(for: kind, editing: true), remove: removeButton(for: kind),
                    kind: kind, isWide: wideKinds.contains(kind), tint: HealthVitalCatalog.metricTint(for: kind),
                    onFinish: { setEditing(false) },
                    onResize: { toggleWide(kind) },
                    onTracking: { tracking in
                        if tracking { activeResizeKind = kind }
                        else if activeResizeKind == kind { activeResizeKind = nil }
                    })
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
            guard activeResizeKind == nil else { return NSItemProvider() }
            if !isEditing {
                triggerResizeHaptic()
                setEditing(true)
            }
            return scrollAssist.provider(for: kind)
        }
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

    private func triggerResizeHaptic() {
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
    }

    private func tileContent(for kind: String, editing: Bool) -> some View {
        let isWide = wideKinds.contains(kind)
        let title = HealthVitalCatalog.metricTitle(for: kind)
        let icon = HealthVitalCatalog.metricIcon(for: kind)
        let tint = HealthVitalCatalog.metricTint(for: kind)
        // Never borrow a sample, graph or qualifier from another source.
        // Provenance is shown in details, not repeated on the overview face.
        let selected = sourceSelection(for: kind)?.records ?? []
        let point = HealthVitalSnapshot.snapshot(for: kind, in: selected)
        // The overnight minute is a separate authorized display reading. Do
        // not attach the spot source's graph/range to it or persist a spot row.
        let night = kind == "skinTemp" ? latestNightTemperature : nil
        let newerNight = night.flatMap { $0.isNewer(than: point.date) ? $0 : nil }
        let snapshot = newerNight.map {
            HealthVitalSnapshot(valueText: HealthVitalFormat.joined($0.celsius, "°C"),
                                secondaryText: LoxisL10n.tr("health.vital.night_temp_interval"), date: $0.end)
        } ?? point
        let workout = kind == "workouts" ? latestWorkout : nil
        let date = kind == "sleep" ? latestNight?.end : (workout?.endDate ?? snapshot.date)
        return VStack(alignment: .leading, spacing: isWide ? 10 : 6) {
            VitalCardHeading(title: kind == "workouts" ? LoxisL10n.tr("health.google.activity") : title,
                             icon: workout?.mode.sfSymbol ?? icon, tint: tint,
                             date: isWide ? date : nil, expanded: isWide, editing: editing)
            if kind == "sleep" {
                SleepVitalTileView(latestNight: latestNight, readiness: readiness,
                                   emptyKey: hasNaps ? "health.sleep.naps" : sleepEmptyKey,
                                   isWide: isWide)
            } else if kind == "energy" || kind == "workouts" {
                summaryTile(kind: kind, expanded: isWide, workout: workout)
            } else if newerNight != nil {
                VitalReading(snapshot.valueText, unit: snapshot.unitText)
                VitalTileCaption(LoxisL10n.tr("health.vital.night_temp_interval"))
            } else if isWide {
                wideTileDetail(kind: kind, tint: tint, snapshot: snapshot, records: selected)
            } else {
                compactTileReading(kind: kind, snapshot: snapshot)
            }
            if !isWide, let date {
                Spacer(minLength: 0)
                VitalElapsedLabel(date: date)
            }
        }
        .modifier(VitalCardSurfaceSize(expanded: isWide))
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

    @ViewBuilder
    private func summaryTile(kind: String, expanded: Bool, workout: WorkoutSessionSummary?) -> some View {
        if kind == "energy" {
            if let score = energyDay?.displayedScore {
                VitalReading(score.formatted())
                if let tier = energyDay?.tier { VitalTileCaption(tier.label) }
                if expanded, let day = energyDay {
                    if let delta = day.delta {
                        EnergyDeltaBadge(delta: delta)
                    } else if let insight = day.insight {
                        VitalTileCaption(insight.message)
                    }
                }
            } else if let estimate = energyDay?.visibleEstimate {
                VitalReading("≈" + estimate.value.formatted())
                VitalTileCaption(estimate.presentationTitle)
                if expanded {
                    VitalTileCaption(estimate.coverageMessage)
                }
            } else {
                VitalReading("—")
                VitalTileCaption(energyDay?.availability.status ?? LoxisL10n.tr("health.score.unavailable"))
                if expanded, let day = energyDay {
                    if let bpm = day.recordedSignals?.medianWindowBPM {
                        VitalTileCaption(LoxisL10n.tr("health.energy.median") + ": " +
                                         HealthVitalFormat.joined(bpm, "bpm", fraction: 0...0))
                    } else {
                        VitalTileCaption(day.availability.message)
                    }
                }
            }
        } else if let workout {
            Text(LoxisL10n.tr(workout.mode.localizationKey)).font(.headline)
            if expanded {
                AdaptiveTileRow {
                    if let secs = workout.presentedDurationSec, secs.isFinite, secs >= 0 {
                        Label(HealthVitalFormat.breath(seconds: secs), systemImage: "timer")
                    }
                    if let m = workout.distanceMeters, m.isFinite, m > 0 {
                        Label(m >= 1000 ? HealthVitalFormat.joined(m / 1000, "km") : HealthVitalFormat.joined(m, "m", fraction: 0...0), systemImage: "map")
                    }
                    if let hr = workout.avgHrBpm, hr.isFinite {
                        Label(HealthVitalFormat.joined(hr, "bpm", fraction: 0...0), systemImage: "heart")
                    }
                }.font(.caption.monospacedDigit()).foregroundStyle(.secondary)
            }
        } else {
            VitalReading("—")
            VitalTileCaption(LoxisL10n.tr(expanded ? "health.workout.empty" : "health.sleep.ui.status.no_data"))
        }
    }

    @ViewBuilder
    private func compactTileReading(kind: String, snapshot: HealthVitalSnapshot) -> some View {
        // Method, record source, long diagnostic sentences and the full baseline
        // explanation belong in the detail sheet. Retain semantic qualifiers.
        if kind == "stress", snapshot.valueText == LoxisL10n.tr("health.feature.no_manual_reading") ||
            snapshot.valueText == LoxisL10n.tr("health.feature.stress_no_estimate") {
            VitalReading("—")
            VitalTileCaption(LoxisL10n.tr("health.feature.stress_no_estimate"))
        } else {
            VitalReading(snapshot.valueText, unit: snapshot.unitText)
            if kind == "bia" && snapshot.valueText != "—" {
                VitalTileCaption(LoxisL10n.tr("health.trend.fat"))
            } else if kind == "calories", let caption = snapshot.secondaryText {
                VitalTileCaption(caption)
            } else if snapshot.date == nil {
                VitalTileCaption(LoxisL10n.tr("health.feature.no_readings"))
            }
        }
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
                tint: tint
            )
        case "bia":
            BiaWideTileDetail(
                valueText: snapshot.valueText,
                latest: HealthVitalCatalog.latestRecord(for: "bia", in: records)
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
        case "calories": return HealthDailyTotals.calorieTileTrend(in: records)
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
            if !editing { activeResizeKind = nil; scrollAssist.stop() }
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
    // Only the latest validated, peer-authorized minute; never part of the
    // manual detail record history or export, even when it is newer.
    var nightTemperature: HealthNightTemperatureTileReading? = nil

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
        // Passive totals (especially calories and distance) are estimates by design,
        // not a wrist measurement that can be repeated while motionless.
        if HealthVitalCatalog.dailyTotalKinds.contains(record.kind) { return false }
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
                    if let nightTemperature, kind == "skinTemp", nightTemperature.isNewer(than: snapshot.date) {
                        nightTemperatureCard(nightTemperature)
                    }
                    hero
                    if let sourceLabel {
                        LabeledContent(LoxisL10n.tr("health.trend.source"), value: sourceLabel)
                            .font(.subheadline)
                    }
                    timestampRow
                    if let nightTemperature, kind == "skinTemp", !nightTemperature.isNewer(than: snapshot.date) {
                        nightTemperatureCard(nightTemperature)
                    }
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
                Text(kind == "skinTemp" && nightTemperature != nil
                     ? LoxisL10n.tr("health.vital.spot_temp_readings") : HealthVitalCatalog.metricTitle(for: kind)).font(.headline)
                if snapshot.date == nil {
                    Text(LoxisL10n.tr(kind == "stress" ? "health.feature.no_manual_reading"
                        : HealthVitalCatalog.dailyTotalKinds.contains(kind) ? "health.vital.no_today"
                        : "health.feature.no_readings"))
                        .font(.title3.weight(.semibold)).foregroundStyle(.secondary)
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

    private func nightTemperatureCard(_ reading: HealthNightTemperatureTileReading) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(LoxisL10n.tr("health.vital.night_temp_interval")).font(.headline)
            Text(HealthVitalFormat.joined(reading.celsius, "°C"))
                .font(.title.bold()).monospacedDigit()
            Text(LoxisL10n.tr(reading.sampleCount > 1 ? "health.vital.night_temp_mean" : "health.vital.night_temp_single"))
                .font(.footnote).foregroundStyle(.secondary)
            Text(reading.start == reading.end
                 ? reading.end.formatted(date: .abbreviated, time: .shortened)
                 : reading.start.formatted(date: .abbreviated, time: .shortened) + " – " +
                   reading.end.formatted(date: .omitted, time: .shortened))
                .font(.footnote).foregroundStyle(.secondary)
            LabeledContent(LoxisL10n.tr("health.trend.source"), value: LoxisL10n.tr("health.trend.samsung"))
                .font(.subheadline)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(14)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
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
                        (record.source == "sleep" ? LoxisL10n.tr("health.sleep.hr.bucket") :
                            LoxisL10n.tr(kind == "skinTemp" && nightTemperature != nil
                                         ? "health.vital.spot_temp_latest" : "health.feature.latest_reading")))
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
                sectionHeader(LoxisL10n.tr(kind == "skinTemp" && nightTemperature != nil
                                          ? "health.vital.spot_temp_readings" : "health.vital.recent"))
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
        let calendar = Calendar.current, asOf = Date()
        let byDay = Dictionary(grouping: records.filter { $0.kind == kind && Double($0.endMs) <= asOf.timeIntervalSince1970 * 1000 }) {
            HealthDailyTotals.day(for: $0, calendar: calendar)
        }
        let days = byDay.keys.compactMap { $0 }.filter { $0 <= calendar.startOfDay(for: asOf) }.sorted(by: >)
        return Array(days.lazy.compactMap { day -> DailyHistoryEntry? in
            let rows = byDay[day] ?? []
            let value = kind == "calories"
                ? HealthDailyTotals.calorieTotal(on: day, in: rows, asOf: asOf, calendar: calendar)?.value
                : HealthVitalCatalog.todayTotal(for: kind, in: rows, now: day, calendar: calendar)?.value
            return value.map { DailyHistoryEntry(day: day, value: $0) }
        }.prefix(7))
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

private struct VitalCardHeading: View {
    let title: String
    let icon: String
    let tint: Color
    let date: Date?
    let expanded: Bool
    let editing: Bool
    @Environment(\.dynamicTypeSize) private var typeSize

    private var badge: some View {
        Image(systemName: icon).font(.subheadline.weight(.semibold))
            .foregroundStyle(tint).frame(width: 26, height: 26)
            .background(tint.opacity(0.11), in: Circle())
            .accessibilityHidden(true)
    }

    private var heading: some View {
        Text(title).font(.subheadline.weight(.semibold))
            .lineLimit(typeSize >= .xxLarge ? nil : 2)
            .fixedSize(horizontal: false, vertical: true)
    }

    @ViewBuilder private var chevron: some View {
        if !editing {
            Image(systemName: "chevron.right").font(.caption2.bold())
                .foregroundStyle(.tertiary).accessibilityHidden(true)
        }
    }

    var body: some View {
        if expanded || typeSize >= .xxLarge {
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 8) {
                    badge
                    heading.layoutPriority(1)
                    Spacer(minLength: 1)
                    if typeSize < .xxLarge, let date { VitalElapsedLabel(date: date) }
                    chevron
                }
                if typeSize >= .xxLarge, let date { VitalElapsedLabel(date: date) }
            }
        } else {
            VStack(alignment: .leading, spacing: 6) {
                HStack { badge; Spacer(minLength: 0); chevron }
                heading
            }
        }
    }
}

private struct VitalReading: View {
    let value: String
    let unit: String?
    @Environment(\.dynamicTypeSize) private var typeSize

    init(_ value: String, unit: String? = nil) {
        // Use the existing localized unit strings; only the visual weight changes.
        // Do not split multi-component durations, localized prose or internal values.
        if unit == nil, let last = value.lastIndex(of: " "),
           let first = value.first, first.isNumber || first == "−" || first == "-",
           !value[..<last].contains(" ") {
            let suffix = String(value[value.index(after: last)...])
            self.value = String(value[..<last])
            self.unit = suffix
        } else {
            self.value = value
            self.unit = unit
        }
    }

    var body: some View {
        (Text(value).font(.title2.weight(.bold))
         + Text(unit.map { "\u{00A0}" + $0 } ?? "").font(.subheadline.weight(.medium))
            .foregroundColor(.secondary))
            .monospacedDigit()
            .lineLimit(typeSize >= .xxLarge ? nil : 1)
            .minimumScaleFactor(typeSize >= .xxLarge ? 1 : 0.78)
            .accessibilityLabel([value, unit].compactMap { $0 }.joined(separator: " "))
    }
}

private struct VitalTileCaption: View {
    let text: String
    @Environment(\.dynamicTypeSize) private var typeSize
    init(_ text: String) { self.text = text }
    var body: some View {
        Text(text).font(.caption).foregroundStyle(.secondary)
            .lineLimit(typeSize >= .xxLarge ? nil : 2)
            .fixedSize(horizontal: false, vertical: true)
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
        if let value = latestNight?.displayedPartialSleepScore {
            return LoxisL10n.tr("health.score.prefix.title") + " " + value.formatted()
        }
        if let readiness { return LoxisL10n.tr("health.score.legacy_readiness") + " \(readiness)" }
        if let eff = latestNight?.sleepEfficiencyPercent { return LoxisL10n.tr("health.vital.asleep_percent", Int(eff.rounded()).formatted()) }
        return nil
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            VitalReading(durationText)
            VitalTileCaption(LoxisL10n.tr(latestNight == nil
                ? (isWide ? emptyKey : "health.sleep.ui.status.no_data")
                : "health.sleep.ui.recorded_coverage"))
            if isWide, let night = latestNight {
                if !night.stageWindows.isEmpty {
                    SleepMiniStageBar(windows: night.stageWindows)
                        .padding(.vertical, 2)
                }
                if let summary = Self.stageSummary(night.stageWindows) { VitalTileCaption(summary) }
                let line = [rangeText, badgeText].compactMap { $0 }.joined(separator: " · ")
                if !line.isEmpty { VitalTileCaption(line) }
            }
        }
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
    let tint: Color

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            VitalReading(valueText)
            if series.count >= 2 {
                VitalMiniSparkline(values: series, tint: tint, unit: "bpm")
            } else {
                VitalTileCaption(LoxisL10n.tr(series.isEmpty ? "health.feature.no_readings" : "health.tile.one_reading"))
            }
        }
    }
}

private struct BiaWideTileDetail: View {
    let valueText: String
    let latest: HealthRecord?
    @Environment(\.dynamicTypeSize) private var typeSize

    private struct Field: Identifiable {
        let id: String
        let label: String
        let value: String
    }

    private var fields: [Field] {
        let definitions = [("skeletalMuscleMassKg", "health.vital.muscle", "kg"),
                           ("totalBodyWaterLiters", "health.vital.water", "L"),
                           ("bmrKcal", "health.tile.basal_metabolism", "kcal")]
        return definitions.compactMap { key, label, unit in
            guard let value = latest?.values[key], value.isFinite else { return nil }
            return Field(id: key, label: LoxisL10n.tr(label),
                         value: HealthVitalFormat.joined(value, unit, fraction: unit == "kcal" ? 0...0 : 0...1))
        }
    }

    @ViewBuilder private func column(_ item: Field) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(item.value).font(.subheadline.weight(.semibold)).monospacedDigit()
                .lineLimit(1).minimumScaleFactor(typeSize >= .xxLarge ? 1 : 0.83)
            Text(item.label).font(.caption).foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(item.label)
        .accessibilityValue(item.value)
    }

    var body: some View {
        let metrics = fields
        VStack(alignment: .leading, spacing: 9) {
            ViewThatFits(in: .horizontal) {
                HStack(alignment: .firstTextBaseline, spacing: 7) {
                    VitalReading(valueText)
                    VitalTileCaption(LoxisL10n.tr("health.trend.fat"))
                }.fixedSize(horizontal: true, vertical: false)
                VStack(alignment: .leading, spacing: 1) {
                    VitalReading(valueText)
                    VitalTileCaption(LoxisL10n.tr("health.trend.fat"))
                }
            }
            if !metrics.isEmpty {
                Divider().accessibilityHidden(true)
                if typeSize >= .xxLarge {
                    VStack(alignment: .leading, spacing: 8) {
                        ForEach(metrics) { item in column(item) }
                    }
                } else {
                    HStack(alignment: .top, spacing: 8) {
                        ForEach(metrics) { item in column(item) }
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
            VitalReading(snapshot.valueText)
            if latest?.source != "googleHealth", let detail = snapshot.secondaryText {
                Text(detail).font(.caption).foregroundStyle(.secondary)
            }
            if let latest {
                // A decorative heartbeat here looks like actual patient data.
                // The preview only renders the stored trace for this exact recording.
                HealthECGStripPreview(recordID: latest.id, height: 48)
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
        VStack(alignment: .leading, spacing: 6) {
            VitalReading(snapshot.valueText, unit: snapshot.unitText)
            if kind == "calories" || kind == "stress", let secondary = snapshot.secondaryText {
                VitalTileCaption(secondary)
            }
            if series.count >= 2 {
                VitalMiniSparkline(values: series, tint: tint, unit: unit)
            } else if let date = snapshot.date {
                Text(date.formatted(date: .abbreviated, time: .shortened))
                    .font(.caption.monospacedDigit()).foregroundStyle(.secondary)
            } else {
                VitalTileCaption(LoxisL10n.tr("health.feature.no_readings"))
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
                    withAnimation(reduceMotion ? nil : .easeOut(duration: 0.15)) {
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

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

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
            .scaleEffect(reduceMotion ? 1 : (willToggle ? 1.06 : CGFloat(0.9 + 0.1 * progress)))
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
                    let norm: CGFloat = hi == lo ? 0.5 : CGFloat((val - lo) / span)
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
                    let ly = pad + h * (hi == lo ? 0.5 : 1 - CGFloat((last - lo) / span))
                    let dot = Path(ellipseIn: CGRect(x: lx - 3.5, y: ly - 3.5, width: 7, height: 7))
                    context.fill(dot, with: .color(tint))
                }
            }
            .frame(maxWidth: .infinity).frame(height: 32)
            Text(rangeCaption(lo: lo, hi: hi))
                .font(.caption2).monospacedDigit().foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(LoxisL10n.tr("health.tile.recent_range"))
        .accessibilityValue(rangeCaption(lo: lo, hi: hi))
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
