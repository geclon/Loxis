//
// HealthVitalsGridView.swift — customizable "Latest Vitals" grid (Slot 3).
//
// Self-contained by design: the only imports are Foundation, SwiftUI and
// UniformTypeIdentifiers, and the only external type referenced is the public
// HealthRecord. Watch-measurement state (canMeasure, sending, onMeasure) is
// injected by HealthDashboardView, which owns HealthPhoneSync. Tile order
// persists in UserDefaults.standard under "loxis_health_vitals_order_v1".
//

import Foundation
import SwiftUI
import UIKit
import UniformTypeIdentifiers

// MARK: - Vital catalog (all 15 watch metrics incl. Sleep)

/// Central registry of every vital the Loxis watch can record: titles, icons, tints,
/// daily-total aggregation, and the persisted tile order.
enum HealthVitalCatalog {
    static let allKinds: [String] = [
        "steps", "heartRate", "sleep", "bia", "spo2", "hrv", "stress",
        "skinTemp", "ecg", "breathing", "mfbia", "sweatLoss",
        "distance", "calories", "floors",
    ]

    static let defaultOrder: [String] = [
        "steps", "heartRate", "sleep", "bia", "spo2", "hrv", "skinTemp", "ecg", "breathing",
    ]

    /// Kinds the watch can measure on demand (mirrors the wire protocol's `measures` set).
    static let measurableKinds: Set<String> = [
        "heartRate", "bia", "mfbia", "spo2", "skinTemp", "ecg", "hrv", "stress", "breathing", "sweatLoss",
    ]

    /// Kinds shown as a running total for the current day rather than a point-in-time reading.
    static let dailyTotalKinds: Set<String> = ["steps", "distance", "calories", "floors"]

    static func metricTitle(for kind: String) -> String {
        switch kind {
        case "steps": return "Steps"
        case "heartRate": return "Heart Rate"
        case "sleep": return "Sleep"
        case "bia": return "Body Composition"
        case "spo2": return "Blood Oxygen"
        case "hrv": return "HRV"
        case "stress": return "Stress"
        case "skinTemp": return "Wrist Temp"
        case "ecg": return "ECG"
        case "breathing": return "Guided Breathing"
        case "mfbia": return "Multi-Freq BIA"
        case "sweatLoss": return "Run Sweat"
        case "distance": return "Distance"
        case "calories": return "Calories"
        case "floors": return "Floors"
        default: return "Measurement"
        }
    }

    static func metricIcon(for kind: String) -> String {
        switch kind {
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
        default: return "waveform"
        }
    }

    static func metricTint(for kind: String) -> Color {
        switch kind {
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
        default: return .indigo
        }
    }

    /// Daily snapshots already include prior interval deltas. Resume summing only after the last snapshot.
    static func todayTotal(for kind: String, in records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current) -> (value: Double, lastDate: Date)? {
        let key: String
        switch kind {
        case "steps": key = "steps"
        case "distance": key = "meters"
        case "calories": key = "kcal"
        case "floors": key = "floors"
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
    static let orderStorageKey = "loxis_health_vitals_order_v1"
    static let wideStorageKey = "loxis_health_vitals_wide_v1"

    /// Reads the persisted order, drops unknown or duplicated kinds, and falls back
    /// to `defaultOrder` when the stored value is missing or empty.
    static func loadOrder(defaults: UserDefaults = .standard) -> [String] {
        let saved = defaults.stringArray(forKey: orderStorageKey) ?? []
        var seen = Set<String>()
        let known = saved.filter { allKinds.contains($0) && seen.insert($0).inserted }
        return known.isEmpty ? defaultOrder : known
    }

    static func saveOrder(_ order: [String], defaults: UserDefaults = .standard) {
        defaults.set(order, forKey: orderStorageKey)
    }

    static func loadWideKinds(defaults: UserDefaults = .standard) -> Set<String> {
        let saved = defaults.stringArray(forKey: wideStorageKey) ?? []
        return Set(saved.filter { allKinds.contains($0) })
    }

    static func saveWideKinds(_ kinds: Set<String>, defaults: UserDefaults = .standard) {
        defaults.set(Array(kinds).sorted(), forKey: wideStorageKey)
    }
}

// MARK: - Snapshot & number formatting

private enum HealthVitalFormat {
    static func number(_ value: Double, fraction: ClosedRange<Int> = 0...1) -> String {
        value.formatted(.number.precision(.fractionLength(fraction)))
    }

    /// "72 bpm", "98%", "36.4 °C" — matches the dashboard's reading style.
    static func joined(_ value: Double, _ unit: String, fraction: ClosedRange<Int> = 0...1) -> String {
        let text = number(value, fraction: fraction)
        if unit.isEmpty || unit == "%" || unit == "°" { return text + unit }
        return text + " " + unit
    }

    static func breath(seconds: Double) -> String {
        guard seconds >= 60 else { return "\(Int(seconds)) s" }
        let minutes = Int(seconds / 60)
        let remainder = Int(seconds) % 60
        return remainder == 0 ? "\(minutes) min" : "\(minutes) min \(remainder) s"
    }

    static func elapsedShort(since date: Date, now: Date = Date()) -> String {
        let seconds = max(0, now.timeIntervalSince(date))
        let minutes = Int(seconds / 60)
        if minutes < 1 { return "Just now" }
        if minutes < 60 { return "\(minutes)m ago" }
        if minutes < 1440 { return "\(minutes / 60)h ago" }
        return "\(minutes / 1440)d ago"
    }
}

/// Display-only relative HRV scale; no absolute RMSSD cutoff or score is sent to HealthKit.
private enum VitalStressEstimate {
    static func score(for record: HealthRecord) -> Int? {
        let values = record.values
        guard let rmssd = values["rmssdMs"], rmssd.isFinite, rmssd > 0,
              let sessions = values["baselineSessions"], sessions.isFinite, sessions >= 7,
              let delta = values["variabilityRelativePercent"], delta.isFinite, delta > -100 else { return nil }
        // The watch supplies 100 * (current RMSSD / prior median - 1).
        let ratio = 1 + delta / 100
        return 5 * Int((20 / (1 + ratio)).rounded())
    }

    static func caption(for record: HealthRecord) -> String {
        if let score = score(for: record) {
            let band: String
            switch score {
            case 0...20: band = "Relaxed"
            case 21...40: band = "Low"
            case 41...60: band = "Moderate"
            default: band = "High"
            }
            return "\(band) · HRV estimate"
        }
        guard let rmssd = record.values["rmssdMs"], rmssd.isFinite, rmssd > 0 else { return "No valid RMSSD" }
        if let count = record.values["baselineSessions"], (0..<7).contains(count) {
            return "Baseline: \(Int(count))/7 sessions"
        }
        return "No personal baseline"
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
                unitText = "today"
            default: // steps
                valueText = HealthVitalFormat.number(total.value, fraction: 0...0)
                unitText = "today"
            }
            let detail = kind == "calories" && HealthVitalCatalog.caloriesIncludeBmr(in: records, now: now, calendar: calendar)
                ? "Incl. resting BMR" : nil
            return HealthVitalSnapshot(valueText: valueText, unitText: unitText, secondaryText: detail, date: total.lastDate)
        }
        guard let record = HealthVitalCatalog.latestRecord(for: kind, in: records) else {
            return HealthVitalSnapshot(valueText: "—")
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
        case "heartRate": return values["bpm"].map { HealthVitalFormat.joined($0, "bpm", fraction: 0...0) }
        case "bia": return values["bodyFatPercent"].map { HealthVitalFormat.joined($0, "%") }
        case "spo2": return values["percent"].map { HealthVitalFormat.joined($0, "%", fraction: 0...0) }
        case "hrv":
            if let rmssd = values["rmssdMs"] { return HealthVitalFormat.joined(rmssd, "ms", fraction: 0...0) }
            return values["sdnnMs"].map { HealthVitalFormat.joined($0, "ms", fraction: 0...0) }
        case "stress":
            return VitalStressEstimate.score(for: record).map { "≈\($0)/100" } ?? "No estimate"
        case "skinTemp": return values["celsius"].map { HealthVitalFormat.joined($0, "°C") }
        case "ecg": return values["durationSec"].map { HealthVitalFormat.joined($0, "s", fraction: 0...0) }
        case "breathing": return values["durationSec"].map { HealthVitalFormat.breath(seconds: $0) }
        case "mfbia": return values["impedance50KOhm"].map { HealthVitalFormat.joined($0, "Ω", fraction: 0...0) }
        case "sweatLoss": return values["sweatLossMl"].map { HealthVitalFormat.joined($0, "mL", fraction: 0...0) }
        case "distance": return values["meters"].map { $0 >= 1000 ? HealthVitalFormat.joined($0 / 1000, "km") : HealthVitalFormat.joined($0, "m", fraction: 0...0) }
        case "calories": return values["kcal"].map { HealthVitalFormat.joined($0, "kcal", fraction: 0...0) }
        case "floors": return values["floors"].map { HealthVitalFormat.number($0, fraction: 0...0) }
        default: return nil
        }
    }

    static func secondaryText(for kind: String, in record: HealthRecord) -> String? {
        switch kind {
        case "stress": return VitalStressEstimate.caption(for: record)
        case "bia":
            return record.values["skeletalMuscleMassKg"].map { "\(HealthVitalFormat.joined($0, "kg")) muscle" }
        case "ecg":
            return record.values["bpm"].map { HealthVitalFormat.joined($0, "bpm", fraction: 0...0) }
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
        ("bodyFatPercent", "Body fat", "%"), ("skeletalMuscleMassKg", "Skeletal muscle mass", "kg"),
        ("skeletalMusclePercent", "Skeletal muscle %", "%"), ("totalBodyWaterLiters", "Body water", "L"),
        ("leanMassKg", "Fat-free mass", "kg"), ("bmrKcal", "Basal metabolic rate", "kcal"),
        ("bodyFatMassKg", "Fat mass", "kg"), ("fatFreePercent", "Fat-free %", "%"),
        ("impedanceOhm", "Impedance", "Ω"), ("impedanceDegrees", "Phase angle", "°"),
        ("percent", "Blood oxygen", "%"), ("bpm", "Heart rate", "bpm"),
        ("accuracy", "Accuracy", ""), ("celsius", "Wrist temperature", "°C"),
        ("ambientCelsius", "Ambient temperature", "°C"), ("sweatLossMl", "Sweat loss", "mL"),
        ("rmssdMs", "HRV (RMSSD)", "ms"), ("sdnnMs", "HRV (SDNN)", "ms"),
        ("variabilityRelativePercent", "Change from baseline", "%"), ("baselineSessions", "Baseline sessions", ""),
        ("durationSec", "Duration", "s"), ("sampleRateHz", "Sample rate", "Hz"),
        ("steps", "Steps", ""), ("dailyTotal", "Daily steps", ""), ("meters", "Distance", "m"), ("floors", "Floors climbed", ""),
        ("kcal", "Calories", "kcal"),
        ("hrMinBpm", "Minimum heart rate", "bpm"), ("hrMedianBpm", "Median heart rate", "bpm"),
        ("respiratoryEstimatePerMin", "Breathing rate", "/min"), ("motionVariance", "Motion variance", ""),
        ("skinTempCelsius", "Wrist temperature", "°C"), ("spo2Percent", "Blood oxygen", "%"),
        ("spo2MinPercent", "Minimum blood oxygen", "%"),
    ]

    /// Every value carried by the record, labelled for humans: known fields first
    /// (multi-frequency BIA gets per-kHz impedance & phase rows), then anything else.
    static func rows(for kind: String, in record: HealthRecord) -> [(label: String, value: String)] {
        var rows: [(label: String, value: String)] = []
        var seen = Set<String>()
        for field in fields {
            guard let value = record.values[field.key] else { continue }
            seen.insert(field.key)
            rows.append((field.label, HealthVitalFormat.joined(value, field.unit)))
        }
        if kind == "mfbia" {
            for frequency in [5, 10, 50, 250] {
                let ohmsKey = "impedance\(frequency)KOhm"
                if let ohms = record.values[ohmsKey] {
                    seen.insert(ohmsKey)
                    rows.append(("Impedance at \(frequency) kHz", "\(ohms.formatted()) Ω"))
                }
                let degreesKey = "impedance\(frequency)KDegrees"
                if let degrees = record.values[degreesKey] {
                    seen.insert(degreesKey)
                    rows.append(("Phase at \(frequency) kHz", "\(degrees.formatted())°"))
                }
            }
        }
        if let bmr = record.values["includesBmr"] {
            seen.insert("includesBmr")
            rows.append(("Resting energy included", bmr == 1 ? "Yes" : "No"))
        }
        for key in record.values.keys.filter({ !seen.contains($0) }).sorted() {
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
    let onMeasure: (String) -> Void
    let onDelete: (String) -> Void

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var typeSize
    @Namespace private var gridNamespace
    @State private var order: [String] = HealthVitalCatalog.loadOrder()
    @State private var wideKinds: Set<String> = HealthVitalCatalog.loadWideKinds()
    @State private var isEditing = false
    @State private var showAddSheet = false
    @State private var selectedVital: HealthVitalSelection? = nil
    @State private var activeResize: ActiveResizeState? = nil

    private let resizeThreshold: CGFloat = 32
    private var motion: Animation? { reduceMotion ? nil : .spring(response: 0.35, dampingFraction: 0.82) }
    private var resizeSpring: Animation? { reduceMotion ? nil : .spring(response: 0.36, dampingFraction: 0.78) }

    private var packedRows: [VitalGridRow] {
        let singleColumn = typeSize.isAccessibilitySize
        var rows: [VitalGridRow] = []
        var pending: [String] = []
        for kind in order {
            if singleColumn || wideKinds.contains(kind) {
                if !pending.isEmpty { rows.append(VitalGridRow(kinds: pending)); pending = [] }
                rows.append(VitalGridRow(kinds: [kind]))
            } else {
                pending.append(kind)
                if pending.count == 2 {
                    rows.append(VitalGridRow(kinds: pending))
                    pending = []
                }
            }
        }
        if !pending.isEmpty { rows.append(VitalGridRow(kinds: pending)) }
        return rows
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            header
            if isEditing {
                Text("Drag corner to resize · Hold & drag to reorder")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .transition(.opacity.combined(with: .move(edge: .top)))
            }
            if order.isEmpty {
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
                                Color.clear.frame(maxWidth: .infinity)
                            }
                        }
                        .zIndex(rowActive ? 10 : 0)
                    }
                }
                .animation(resizeSpring, value: wideKinds)
            }
        }
        .sheet(item: $selectedVital) { selection in
            HealthVitalDetailSheet(kind: selection.kind, records: records, canMeasure: canMeasure, sending: sending, onMeasure: onMeasure, onDelete: onDelete)
        }
        .sheet(isPresented: $showAddSheet) {
            HealthVitalAddSheet(order: order, wideKinds: wideKinds, onAdd: add, onToggleWide: toggleWide, onReset: resetToDefault)
        }
    }

    // MARK: Header & empty state

    private var header: some View {
        HStack(spacing: 8) {
            Text("Latest Vitals").font(.title3.bold())
            Spacer(minLength: 8)
            if isEditing {
                Button {
                    showAddSheet = true
                } label: {
                    Label("Add", systemImage: "plus")
                }
                .font(.caption.weight(.semibold))
                .buttonStyle(.bordered)
                .buttonBorderShape(.capsule)
                .accessibilityLabel("Add vital")
            }
            Button(isEditing ? "Done" : "Customize") {
                setEditing(!isEditing)
            }
            .font(.caption.weight(.semibold))
            .buttonStyle(.bordered)
            .buttonBorderShape(.capsule)
        }
    }

    private var emptyState: some View {
        VStack(spacing: 10) {
            Image(systemName: "waveform").font(.title).foregroundStyle(.tertiary)
            Text("No vitals on your grid").font(.subheadline.weight(.semibold))
            Text("Add up to 14 metrics — activity, heart, body composition and more.")
                .font(.caption).foregroundStyle(.secondary).multilineTextAlignment(.center)
            Button {
                showAddSheet = true
            } label: {
                Label("Add Vitals", systemImage: "plus.circle.fill")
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
                    color: drag.map { tint.opacity($0.willToggle ? 0.34 : 0.16) } ?? .clear,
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
            } else if kind == "sleep" {
                NavigationLink(value: HealthRoute.sleep) {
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
        .accessibilityLabel(isWide ? "Shrink \(HealthVitalCatalog.metricTitle(for: kind)) to 1 slot" : "Expand \(HealthVitalCatalog.metricTitle(for: kind)) to 2 slots")
    }

    private func triggerResizeHaptic() {
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
    }

    private func tileContent(for kind: String, editing: Bool) -> some View {
        let isWide = wideKinds.contains(kind) && !typeSize.isAccessibilitySize
        let title = HealthVitalCatalog.metricTitle(for: kind)
        let icon = HealthVitalCatalog.metricIcon(for: kind)
        let tint = HealthVitalCatalog.metricTint(for: kind)
        let snapshot = HealthVitalSnapshot.snapshot(for: kind, in: records)
        return Group {
            if kind == "sleep" {
                SleepVitalTileView(
                    latestNight: latestNight,
                    readiness: readiness,
                    isWide: isWide,
                    tint: tint,
                    editing: editing
                )
            } else if isWide {
                wideTileBody(kind: kind, title: title, icon: icon, tint: tint, snapshot: snapshot, editing: editing)
            } else {
                compactTileBody(title: title, icon: icon, tint: tint, snapshot: snapshot, editing: editing)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(14)
        .background {
            let shape = RoundedRectangle(cornerRadius: 18, style: .continuous)
            shape.fill(Color(uiColor: .secondarySystemGroupedBackground))
            shape.fill(LinearGradient(colors: [tint.opacity(editing ? 0.16 : 0.09), .clear],
                                       startPoint: .topLeading, endPoint: .bottomTrailing))
        }
        .overlay {
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .strokeBorder(tint.opacity(editing ? 0.5 : 0.16), lineWidth: editing ? 1.25 : 0.75)
        }
        .contentShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        .accessibilityElement(children: .combine)
    }

    private func compactTileBody(title: String, icon: String, tint: Color, snapshot: HealthVitalSnapshot, editing: Bool) -> some View {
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
            Text(title).font(.subheadline.weight(.semibold)).lineLimit(1).minimumScaleFactor(0.8)
            HStack(alignment: .firstTextBaseline, spacing: 4) {
                Text(snapshot.valueText).font(.title2.bold()).monospacedDigit()
                    .lineLimit(1).minimumScaleFactor(0.7)
                if let unitText = snapshot.unitText {
                    Text(unitText).font(.caption).foregroundStyle(.secondary)
                }
            }
            if let secondary = snapshot.secondaryText {
                Text(secondary).font(.caption).foregroundStyle(tint).lineLimit(1)
            }
            Spacer(minLength: 0)
            if let date = snapshot.date {
                VitalElapsedLabel(date: date)
            } else {
                Text("No readings").font(.caption2).foregroundStyle(.tertiary)
            }
        }
        .frame(minHeight: 112, alignment: .topLeading)
    }

    private func wideTileBody(kind: String, title: String, icon: String, tint: Color, snapshot: HealthVitalSnapshot, editing: Bool) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                ZStack {
                    Circle().fill(tint.opacity(0.12))
                    Image(systemName: icon).font(.subheadline.weight(.semibold)).foregroundStyle(tint)
                }
                .frame(width: 28, height: 28)
                Text(title).font(.subheadline.weight(.semibold)).lineLimit(1)
                Spacer(minLength: 6)
                if let date = snapshot.date {
                    VitalElapsedLabel(date: date)
                }
                if !editing {
                    Image(systemName: "chevron.right").font(.caption2.bold()).foregroundStyle(.tertiary)
                }
            }
            wideTileDetail(kind: kind, tint: tint, snapshot: snapshot)
        }
        .frame(minHeight: 92, alignment: .topLeading)
    }

    @ViewBuilder
    private func wideTileDetail(kind: String, tint: Color, snapshot: HealthVitalSnapshot) -> some View {
        switch kind {
        case "steps":
            StepsWideTileDetail(records: records, tint: tint, valueText: snapshot.valueText)
        case "heartRate":
            HeartRateWideTileDetail(
                valueText: snapshot.valueText,
                series: numericSeries(for: "heartRate", key: "bpm", limit: 16),
                todayValues: todayNumericValues(for: "heartRate", key: "bpm"),
                tint: tint
            )
        case "bia":
            BiaWideTileDetail(
                valueText: snapshot.valueText,
                latest: HealthVitalCatalog.latestRecord(for: "bia", in: records),
                tint: tint
            )
        case "ecg":
            EcgWideTileDetail(snapshot: snapshot, tint: tint)
        default:
            GenericWideTileDetail(
                kind: kind,
                snapshot: snapshot,
                series: trendSeries(for: kind),
                spo2Percent: kind == "spo2" ? HealthVitalCatalog.latestRecord(for: "spo2", in: records)?.values["percent"] : nil,
                canMeasure: HealthVitalCatalog.measurableKinds.contains(kind) && canMeasure,
                unit: sparklineUnit(for: kind),
                tint: tint
            )
        }
    }

    private func sparklineUnit(for kind: String) -> String {
        switch kind {
        case "spo2": return "%"
        case "skinTemp": return "°C"
        case "hrv", "stress": return "ms"
        case "distance": return "m"
        case "calories": return "kcal"
        case "sweatLoss": return "mL"
        default: return ""
        }
    }

    private func numericSeries(for kind: String, key: String, limit: Int = 16) -> [Double] {
        records
            .filter { $0.kind == kind && $0.values[key]?.isFinite == true }
            .sorted { ($0.endMs, $0.startMs) < ($1.endMs, $1.startMs) }
            .suffix(limit)
            .compactMap { $0.values[key] }
    }

    private func todayNumericValues(for kind: String, key: String) -> [Double] {
        let now = Date()
        let cal = Calendar.current
        return records
            .filter { $0.kind == kind && cal.isDate($0.vitalDate, inSameDayAs: now) }
            .compactMap { $0.values[key] }
            .filter { $0.isFinite }
    }

    private func trendSeries(for kind: String) -> [Double] {
        switch kind {
        case "spo2": return numericSeries(for: kind, key: "percent")
        case "skinTemp": return numericSeries(for: kind, key: "celsius")
        case "hrv": return numericSeries(for: kind, key: "rmssdMs")
        case "stress": return numericSeries(for: kind, key: "rmssdMs")
        case "distance": return numericSeries(for: kind, key: "meters")
        case "calories": return numericSeries(for: kind, key: "kcal")
        case "floors": return numericSeries(for: kind, key: "floors")
        case "breathing": return numericSeries(for: kind, key: "durationSec")
        case "mfbia": return numericSeries(for: kind, key: "impedance50KOhm")
        case "sweatLoss": return numericSeries(for: kind, key: "sweatLossMl")
        default: return []
        }
    }

    private func removeButton(for kind: String) -> some View {
        Button {
            remove(kind)
        } label: {
            Image(systemName: "minus.circle.fill").font(.title3).foregroundStyle(.secondary)
        }
        .buttonStyle(.plain)
        .padding(6)
        .accessibilityLabel("Remove \(HealthVitalCatalog.metricTitle(for: kind)) from vitals")
    }

    @ViewBuilder
    private func contextMenu(for kind: String) -> some View {
        if HealthVitalCatalog.measurableKinds.contains(kind), canMeasure {
            Button {
                onMeasure(kind)
            } label: {
                Label { Text("Measure Now") } icon: { WearOSWatchIcon(size: 18) }
            }
        }
        Button {
            toggleWide(kind)
        } label: {
            let isWide = wideKinds.contains(kind)
            Label(
                isWide ? "Compact to 1 Slot" : "Expand to Wide Card",
                systemImage: isWide ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right"
            )
        }
        Button {
            move(kind, by: -1)
        } label: {
            Label("Move Earlier", systemImage: "arrow.up")
        }
        .disabled(order.firstIndex(of: kind) == 0)
        Button {
            move(kind, by: 1)
        } label: {
            Label("Move Later", systemImage: "arrow.down")
        }
        .disabled(order.last == kind)
        Button("Remove from Vitals", role: .destructive) {
            remove(kind)
        }
        Divider()
        Button {
            setEditing(true)
        } label: {
            Label("Reorder / Customize", systemImage: "slider.horizontal.3")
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
            wideKinds = []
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

    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    @State private var pendingDeletion: HealthRecord?

    private var snapshot: HealthVitalSnapshot {
        HealthVitalSnapshot.snapshot(for: kind, in: records)
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    hero
                    timestampRow
                    if HealthVitalCatalog.measurableKinds.contains(kind) {
                        measureSection
                    }
                    if kind == "ecg", let latest = HealthVitalCatalog.latestRecord(for: kind, in: records) {
                        VStack(alignment: .leading, spacing: 10) {
                            HealthECGStripPreview(recordID: latest.id)
                            NavigationLink("View Full ECG Waveform") {
                                HealthECGPreviewView(summary: latest, onDelete: { onDelete(latest.id) })
                            }
                        }
                    }
                    breakdownSection
                    if kind == "stress" {
                        Text("This HRV estimate compares your RMSSD with your median from at least 7 prior sessions in the last 14 days. At your median the score is 50; higher variability gives a lower score. The scale is 100 ÷ (1 + RMSSD / median), rounded to the nearest 5. It does not measure emotional stress and is not a validated medical score.")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    recentSection
                }
                .padding(.horizontal, 20)
                .padding(.top, 8)
                .padding(.bottom, 28)
            }
            .navigationTitle(HealthVitalCatalog.metricTitle(for: kind))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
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
                    Text("No readings yet").font(.title3.weight(.semibold)).foregroundStyle(.secondary)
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
                    Text("Updated today at \(date.formatted(date: .omitted, time: .shortened))")
                } else {
                    Text("Measured \(date.formatted(date: .abbreviated, time: .shortened))")
                }
                Text("·")
                Text(date, style: .relative)
            }
            .font(.subheadline)
            .foregroundStyle(.secondary)
        }
    }

    private var measureSection: some View {
        let tint = HealthVitalCatalog.metricTint(for: kind)
        return VStack(spacing: 8) {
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
                    Text(sending ? "Sending to watch…" : "Measure Now on Watch")
                        .font(.headline)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 14)
                .background(
                    LinearGradient(colors: [tint, tint.opacity(0.75)], startPoint: .top, endPoint: .bottom),
                    in: Capsule()
                )
                .overlay(Capsule().strokeBorder(.white.opacity(0.25), lineWidth: 0.75))
                .foregroundStyle(.white)
            }
            .buttonStyle(VitalTilePressStyle(reduceMotion: reduceMotion))
            .disabled(!canMeasure || sending)
            .opacity(canMeasure ? 1 : 0.55)
            if !canMeasure {
                Text("Connect your watch and enable Health sync to measure on the wrist.")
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
                    sectionHeader("Today's total")
                    VStack(spacing: 0) {
                        LabeledContent("Total", value: formatDailyTotal(today.value))
                            .font(.subheadline)
                            .padding(.vertical, 7)
                        Divider()
                        LabeledContent("Updated", value: today.lastDate.formatted(date: .omitted, time: .shortened))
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
                    sectionHeader("Latest reading")
                    Spacer()
                    if record.source == "sleep" {
                        Text("From sleep tracking")
                            .font(.caption).foregroundStyle(.secondary)
                    } else {
                        Button("Delete", role: .destructive) { pendingDeletion = record }
                            .font(.subheadline).frame(minHeight: 44)
                    }
                }
                if rows.isEmpty {
                    Text("No values recorded.").font(.footnote).foregroundStyle(.secondary)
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
                sectionHeader("Recent readings")
                if periods.isEmpty {
                    Text("Activity periods will appear as your watch syncs.").font(.footnote).foregroundStyle(.secondary)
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
                sectionHeader("Daily totals")
                if days.isEmpty {
                    Text("Activity totals will appear as your watch syncs.").font(.footnote).foregroundStyle(.secondary)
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
                sectionHeader("Recent readings")
                if recent.isEmpty {
                    Text("Measure on your watch to build a history.").font(.footnote).foregroundStyle(.secondary)
                } else {
                    VStack(spacing: 0) {
                        ForEach(Array(recent.enumerated()), id: \.element.id) { index, record in
                            if index > 0 { Divider() }
                            HStack(alignment: .firstTextBaseline, spacing: 12) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(HealthVitalSnapshot.valueText(for: kind, in: record) ?? "—")
                                        .font(.body.weight(.medium)).monospacedDigit()
                                    if record.source == "sleep" {
                                        Text("From sleep tracking")
                                            .font(.caption).foregroundStyle(.secondary)
                                    } else if kind == "stress", let rmssd = record.values["rmssdMs"] {
                                        Text("RMSSD \(HealthVitalFormat.joined(rmssd, "ms"))")
                                            .font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                                Spacer(minLength: 12)
                                Text(record.vitalDate.formatted(date: .abbreviated, time: .shortened))
                                    .font(.caption).foregroundStyle(.secondary)
                                if record.source != "sleep" {
                                    Button(role: .destructive) { pendingDeletion = record } label: {
                                        Image(systemName: "trash").frame(minWidth: 44, minHeight: 44)
                                    }
                                    .buttonStyle(.borderless)
                                    .accessibilityLabel("Delete this reading")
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
            return "\(HealthVitalFormat.number(value, fraction: 0...0)) floors"
        default:
            return "\(HealthVitalFormat.number(value, fraction: 0...0)) steps"
        }
    }

    private func dayLabel(_ day: Date) -> String {
        if Calendar.current.isDateInToday(day) { return "Today" }
        if Calendar.current.isDateInYesterday(day) { return "Yesterday" }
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
        return period.steps == 1 ? "\(count) step" : "\(count) steps"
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
            return "Yesterday · \(timeRange)"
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
            Text(value).font(.caption.weight(.semibold)).monospacedDigit().foregroundStyle(tint)
        }
        .padding(.horizontal, 8).padding(.vertical, 4)
        .background(tint.opacity(0.10), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
    }
}

private struct VitalStatusPill: View {
    let text: String
    let tint: Color

    var body: some View {
        Text(text)
            .font(.caption.weight(.semibold))
            .foregroundStyle(tint)
            .padding(.horizontal, 10).padding(.vertical, 5)
            .background(tint.opacity(0.12), in: Capsule())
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

private struct SleepVitalTileView: View {
    let latestNight: HealthNightSummary?
    let readiness: Int?
    let isWide: Bool
    let tint: Color
    let editing: Bool

    private var durationText: String {
        guard let mins = latestNight?.coverageMinutes, mins > 0 else { return "—" }
        let total = Int(mins.rounded())
        let h = total / 60
        let m = total % 60
        if h > 0 && m > 0 { return "\(h)h \(m)m" }
        return h > 0 ? "\(h)h" : "\(m)m"
    }

    private var rangeText: String? {
        guard let night = latestNight,
              let start = night.stageWindows.first?.start ?? night.windows.first?.start else { return nil }
        let s = start.formatted(date: .omitted, time: .shortened)
        let e = night.end.formatted(date: .omitted, time: .shortened)
        return "\(s)–\(e)"
    }

    private var badgeText: String? {
        if let readiness { return "Score \(readiness)" }
        if let eff = latestNight?.sleepEfficiencyPercent { return "\(Int(eff.rounded()))% asleep" }
        return rangeText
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
                Text("Sleep").font(.subheadline.weight(.semibold)).lineLimit(1)
                Spacer(minLength: 6)
                if let end = latestNight?.end {
                    VitalElapsedLabel(date: end)
                }
                if !editing {
                    Image(systemName: "chevron.right").font(.caption2.bold()).foregroundStyle(.tertiary)
                }
            }
            HStack(alignment: .center, spacing: 14) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(durationText).font(.title2.bold()).monospacedDigit()
                    if let badgeText {
                        Text(badgeText)
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(tint)
                            .padding(.horizontal, 8).padding(.vertical, 3)
                            .background(tint.opacity(0.12), in: Capsule())
                    }
                }
                Spacer(minLength: 8)
                VStack(alignment: .trailing, spacing: 6) {
                    if let night = latestNight, !night.stageWindows.isEmpty {
                        SleepMiniStageBar(windows: night.stageWindows)
                            .frame(width: 132, height: 12)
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
            Text("Sleep").font(.subheadline.weight(.semibold)).lineLimit(1)
            Text(durationText).font(.title2.bold()).monospacedDigit().lineLimit(1).minimumScaleFactor(0.75)
            if let badgeText {
                Text(badgeText).font(.caption).foregroundStyle(tint).lineLimit(1)
            }
            Spacer(minLength: 0)
            if let end = latestNight?.end {
                VitalElapsedLabel(date: end)
            } else {
                Text("No readings").font(.caption2).foregroundStyle(.tertiary)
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
        let total = HealthVitalCatalog.todayTotal(for: "steps", in: records)?.value ?? 0
        let progress = min(max(total / goal, 0), 1)
        let pct = Int((progress * 100).rounded())
        let dist = HealthVitalCatalog.todayTotal(for: "distance", in: records)?.value
        let cal: Double? = HealthVitalCatalog.caloriesIncludeBmr(in: records)
            ? HealthVitalCatalog.todayTotal(for: "calories", in: records)?.value : nil
        HStack(spacing: 14) {
            ZStack {
                Circle().stroke(tint.opacity(0.16), lineWidth: 5)
                Circle().trim(from: 0, to: CGFloat(progress))
                    .stroke(tint, style: StrokeStyle(lineWidth: 5, lineCap: .round))
                    .rotationEffect(.degrees(-90))
                Text("\(pct)%")
                    .font(.caption2.weight(.bold)).monospacedDigit()
            }
            .frame(width: 50, height: 50)
            VStack(alignment: .leading, spacing: 6) {
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(valueText).font(.title2.bold()).monospacedDigit()
                    Text("of \(Int(goal).formatted())").font(.caption).foregroundStyle(.secondary)
                }
                GeometryReader { geo in
                    let barWidth = max(4, geo.size.width * CGFloat(progress))
                    ZStack(alignment: .leading) {
                        Capsule().fill(tint.opacity(0.15))
                        Capsule().fill(tint).frame(width: barWidth)
                    }
                }
                .frame(height: 6)
                if dist != nil || cal != nil {
                    HStack(spacing: 8) {
                        if let dist {
                            let distText = dist >= 1000 ? String(format: "%.1f km", dist / 1000) : "\(Int(dist)) m"
                            VitalMiniChip(value: distText, tint: tint)
                        }
                        if let cal {
                            VitalMiniChip(value: "\(Int(cal.rounded())) kcal", tint: tint)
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
        HStack(alignment: .center, spacing: 14) {
            VStack(alignment: .leading, spacing: 2) {
                Text(valueText).font(.title.bold()).monospacedDigit()
                if let lo = todayValues.min(), let hi = todayValues.max() {
                    Text("Today \(Int(lo.rounded()))–\(Int(hi.rounded())) bpm")
                        .font(.caption).foregroundStyle(.secondary).monospacedDigit()
                }
            }
            Spacer(minLength: 8)
            if series.count >= 3 {
                VitalMiniSparkline(values: series, tint: tint, unit: "bpm")
                    .frame(width: 126, height: 48)
            } else {
                VitalStatusPill(text: todayValues.isEmpty ? "Latest" : "Today", tint: tint)
            }
        }
    }
}

private struct BiaWideTileDetail: View {
    let valueText: String
    let latest: HealthRecord?
    let tint: Color

    var body: some View {
        HStack(alignment: .center, spacing: 14) {
            VStack(alignment: .leading, spacing: 2) {
                Text(valueText).font(.title.bold()).monospacedDigit()
                Text("Body fat").font(.caption).foregroundStyle(.secondary)
            }
            Spacer(minLength: 6)
            if let latest {
                HStack(spacing: 6) {
                    if let muscle = latest.values["skeletalMuscleMassKg"] {
                        VitalMiniChip(value: HealthVitalFormat.joined(muscle, "kg"), label: "Muscle", tint: tint)
                    }
                    if let water = latest.values["totalBodyWaterLiters"] {
                        VitalMiniChip(value: HealthVitalFormat.joined(water, "L"), label: "Water", tint: tint)
                    }
                    if let bmr = latest.values["bmrKcal"] {
                        VitalMiniChip(value: "\(Int(bmr.rounded()))", label: "BMR", tint: tint)
                    }
                }
            }
        }
    }
}

private struct EcgWideTileDetail: View {
    let snapshot: HealthVitalSnapshot
    let tint: Color

    var body: some View {
        HStack(alignment: .center, spacing: 14) {
            VStack(alignment: .leading, spacing: 3) {
                Text(snapshot.valueText).font(.title2.bold()).monospacedDigit()
                if let bpm = snapshot.secondaryText {
                    VitalMiniChip(value: bpm, tint: tint)
                } else {
                    Text("Open for strip & PDF").font(.caption).foregroundStyle(.secondary)
                }
            }
            Spacer(minLength: 8)
            VitalECGMotif(tint: tint)
                .frame(width: 128, height: 36)
        }
    }
}

private struct GenericWideTileDetail: View {
    let kind: String
    let snapshot: HealthVitalSnapshot
    let series: [Double]
    let spo2Percent: Double?
    let canMeasure: Bool
    let unit: String
    let tint: Color

    var body: some View {
        HStack(alignment: .center, spacing: 14) {
            VStack(alignment: .leading, spacing: 3) {
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(snapshot.valueText).font(.title2.bold()).monospacedDigit()
                    if let unitText = snapshot.unitText {
                        Text(unitText).font(.caption).foregroundStyle(.secondary)
                    }
                }
                if let secondary = snapshot.secondaryText {
                    Text(secondary).font(.caption).foregroundStyle(tint).lineLimit(1)
                }
            }
            Spacer(minLength: 8)
            if series.count >= 3 {
                VitalMiniSparkline(values: series, tint: tint, unit: unit)
                    .frame(width: 120, height: 46)
            } else if let spo2Percent {
                VitalSpo2RangeBar(percent: spo2Percent, tint: tint)
                    .frame(width: 128)
            } else if canMeasure {
                Label("Measure", systemImage: "waveform")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(tint)
                    .padding(.horizontal, 10).padding(.vertical, 5)
                    .background(tint.opacity(0.12), in: Capsule())
            } else {
                VitalStatusPill(text: snapshot.date == nil ? "No data" : "Latest", tint: tint)
            }
        }
    }
}

// MARK: - Resize handle, sparkline, SpO2 bar, sleep bar & ECG motif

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
                ? .white.opacity(colorScheme == .dark ? 0.5 : 0.92)
                : .black.opacity(colorScheme == .dark ? 0.48 : 0.26)
            context.stroke(path, with: .color(rimColor), style: StrokeStyle(lineWidth: 7.4, lineCap: .round, lineJoin: .round))
            let mainColor: Color = willToggle
                ? tint
                : (colorScheme == .dark ? .white.opacity(0.94) : .white)
            context.stroke(path, with: .color(mainColor), style: StrokeStyle(lineWidth: 5, lineCap: .round, lineJoin: .round))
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
        isWide ? "1× Compact" : "2× Wide"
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

        #if compiler(>=6.2)
        if #available(iOS 26, *) {
            content
                .glassEffect(.regular.tint(willToggle ? tint : nil), in: Capsule())
        } else {
            legacyBadge(content)
        }
        #else
        legacyBadge(content)
        #endif
    }

    @ViewBuilder
    private func legacyBadge<C: View>(_ content: C) -> some View {
        content
            .background(
                willToggle
                    ? AnyShapeStyle(tint)
                    : AnyShapeStyle(.ultraThinMaterial),
                in: Capsule()
            )
            .overlay(Capsule().strokeBorder(tint.opacity(willToggle ? 0.25 : 0.45), lineWidth: 0.75))
    }
}

private struct VitalSpo2RangeBar: View {
    let percent: Double
    let tint: Color

    var body: some View {
        let clamped = min(max(percent, 90), 100)
        let fraction = CGFloat((clamped - 90) / 10)
        let normal = percent >= 95
        VStack(alignment: .trailing, spacing: 5) {
            Text(normal ? "Normal" : "Low")
                .font(.caption2.weight(.semibold))
                .foregroundStyle(normal ? Color.green : Color.orange)
                .padding(.horizontal, 8).padding(.vertical, 2)
                .background((normal ? Color.green : Color.orange).opacity(0.14), in: Capsule())
            GeometryReader { geo in
                ZStack(alignment: .leading) {
                    Capsule().fill(tint.opacity(0.18)).frame(height: 5)
                    Circle()
                        .fill(tint)
                        .frame(width: 9, height: 9)
                        .offset(x: max(0, min(geo.size.width - 9, (geo.size.width - 9) * fraction)))
                }
                .frame(height: 9)
            }
            .frame(height: 9)
            HStack {
                Text("90%").font(.caption2.monospacedDigit()).foregroundStyle(.secondary)
                Spacer()
                Text("100%").font(.caption2.monospacedDigit()).foregroundStyle(.secondary)
            }
        }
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
                guard values.count >= 3, size.width > 12, size.height > 12 else { return }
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
        return unit.isEmpty ? "\(a)–\(b)" : "\(a)–\(b) \(unit)"
    }
}

private struct VitalECGMotif: View {
    let tint: Color

    var body: some View {
        Canvas { context, size in
            guard size.width > 0, size.height > 0 else { return }
            let mid = size.height * 0.56
            let amp = size.height * 0.42
            let pts: [(CGFloat, CGFloat)] = [
                (0.00, 0), (0.14, 0), (0.18, -0.18), (0.23, 0),
                (0.30, 0), (0.33, 0.24), (0.37, -1.0), (0.41, 0.36), (0.45, 0),
                (0.55, 0), (0.62, -0.26), (0.69, 0),
                (0.79, 0), (0.83, 0.18), (0.87, -0.78), (0.91, 0.25), (0.95, 0), (1.00, 0)
            ]
            var path = Path()
            for (i, p) in pts.enumerated() {
                let pt = CGPoint(x: p.0 * size.width, y: mid + p.1 * amp)
                if i == 0 { path.move(to: pt) } else { path.addLine(to: pt) }
            }
            context.stroke(path, with: .color(tint), style: StrokeStyle(lineWidth: 2, lineCap: .round, lineJoin: .round))
        }
        .accessibilityHidden(true)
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
    let onAdd: (String) -> Void
    let onToggleWide: (String) -> Void
    let onReset: () -> Void

    @Environment(\.dismiss) private var dismiss

    private var availableKinds: [String] {
        HealthVitalCatalog.allKinds.filter { !order.contains($0) }
    }

    var body: some View {
        NavigationStack {
            List {
                if !order.isEmpty {
                    Section {
                        ForEach(order, id: \.self) { kind in
                            enabledRow(for: kind)
                        }
                    } header: {
                        Text("On Your Grid")
                    } footer: {
                        Text("Switch any card between 1-slot compact (1×) and 2-slot wide (2×).")
                    }
                }
                Section {
                    if availableKinds.isEmpty {
                        Text("All vitals are already on your grid.").foregroundStyle(.secondary)
                    } else {
                        ForEach(availableKinds, id: \.self) { kind in
                            addRow(for: kind)
                        }
                    }
                } header: {
                    Text("Add Vitals")
                } footer: {
                    Text("Tap + to bring a vital back. While customizing, hold and drag any tile to reorder it.")
                }
                Section {
                    Button("Reset to Default") { onReset() }
                } footer: {
                    Text("Replaces your current grid with the eight default vitals in their original order.")
                }
            }
            .navigationTitle("Customize Vitals")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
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
            .accessibilityLabel("\(HealthVitalCatalog.metricTitle(for: kind)) width \(isWide ? "2 slots" : "1 slot")")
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
            .accessibilityLabel("Add \(HealthVitalCatalog.metricTitle(for: kind))")
        }
        .contentShape(Rectangle())
    }
}
