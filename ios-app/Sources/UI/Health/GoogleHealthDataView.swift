import Foundation
import SwiftUI
import UIKit

/// Date-only provider summaries must never appear as midnight measurements.
/// Build the display date in the original civil calendar, not a travel timezone.
@MainActor
enum GoogleHealthPresentation {
    private static let dateOnlyFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.locale = .autoupdatingCurrent
        formatter.calendar = Calendar(identifier: .gregorian)
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateStyle = .medium
        formatter.timeStyle = .none
        return formatter
    }()

    static func metricTitle(for kind: String) -> String {
        switch kind {
        case "sleep", "googleSleepSession": return LoxisL10n.tr("health.google.sleep")
        case "spo2": return LoxisL10n.tr("health.google.bloodOxygen")
        case "hrv": return LoxisL10n.tr("health.google.rmssd")
        case "restingHeartRate": return LoxisL10n.tr("health.google.dailyRestingHeartRate")
        case "respiratoryRate": return LoxisL10n.tr("health.google.dailyRespiratoryRate")
        case "vo2Max": return LoxisL10n.tr("health.google.vo2Max")
        case "ecg": return LoxisL10n.tr("health.google.ecg")
        case "exercise", "workoutSessionV1": return LoxisL10n.tr("health.google.activity")
        default: return LoxisL10n.tr("health.google.unknownMetric")
        }
    }

    static func recordedDate(for record: HealthRecord) -> String {
        if record.kind == "restingHeartRate" || record.kind == "respiratoryRate" {
            guard let components = GoogleHealthMapper.calendarDate(record) else {
                return LoxisL10n.tr("health.google.dateUnavailable")
            }
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = TimeZone(secondsFromGMT: 0) ?? .current
            guard let date = calendar.date(from: DateComponents(year: components.year,
                month: components.month, day: components.day)) else {
                return LoxisL10n.tr("health.google.dateUnavailable")
            }
            return dateOnlyFormatter.string(from: date)
        }
        return Date(timeIntervalSince1970: Double(record.startMs) / 1000)
            .formatted(date: .abbreviated, time: .shortened)
    }
}


/// Imported records remain a separate collection even after disconnect. Never
/// present Google stages as locally classified, or Google permissions as watch
/// capabilities. All previews use actual stored headers/payloads.
@MainActor
struct GoogleHealthDataView: View {
    @ObservedObject var host: HealthSnapshotHost
    @ObservedObject private var settings = GoogleHealthSettingsModel.shared
    let onSettings: () -> Void
    let onDelete: (String) -> Void
    @State private var selectedKind: String?
    @State private var pendingDelete: HealthRecord?

    private let metricKinds = ["spo2", "hrv", "restingHeartRate", "respiratoryRate", "vo2Max"]
    private var namespace: String? { settings.verifiedNamespace }
    private var records: [HealthRecord] {
        GoogleHealthMapper.recordsForAccount(host.snapshot?.records ?? [], namespace: namespace)
            .filter { $0.source == "googleHealth" }
            .sorted { $0.endMs > $1.endMs }
    }
    private var selectedMetrics: Set<GoogleHealthMetric> { settings.configuredMetrics }

    var body: some View {
        List {
            Section {
                Text(LoxisL10n.tr("health.google.private"))
                    .font(.footnote).foregroundStyle(.secondary)
                Text(LoxisL10n.tr("health.google.historyAccountScope"))
                    .font(.footnote).foregroundStyle(.secondary)
                settingsButton
            }
            if host.state == .loaded {
                if selectedMetrics.contains(.sleep) || records.contains(where: { $0.kind == "googleSleepSession" }) {
                    Section {
                        let nights = records.filter { $0.kind == "googleSleepSession" }
                        if nights.isEmpty {
                            Text(LoxisL10n.tr("health.google.sleepEmpty")).foregroundStyle(.secondary)
                        } else {
                            ForEach(nights) { night in
                                NavigationLink(value: HealthRoute.googleSleep(id: night.id)) {
                                    sourceRow(title: LoxisL10n.tr("health.google.sleepRecorded"),
                                              value: nil, record: night)
                                }
                                .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                                    deleteButton(night)
                                }
                            }
                        }
                    } header: {
                        Text(LoxisL10n.tr("health.google.sleepSource"))
                    } footer: {
                        Text(LoxisL10n.tr("health.google.sleepSeparate"))
                    }
                }
                let visibleMetrics = metricKinds.filter { kind in
                    records.contains(where: { $0.kind == kind }) ||
                        GoogleHealthMetric(rawValue: kind).map { selectedMetrics.contains($0) } == true
                }
                if !visibleMetrics.isEmpty {
                    Section {
                        ForEach(visibleMetrics, id: \.self) { kind in
                            if let latest = records.first(where: { $0.kind == kind }) {
                                Button { selectedKind = kind } label: {
                                    sourceRow(title: GoogleHealthPresentation.metricTitle(for: kind),
                                              value: HealthVitalSnapshot.valueText(for: kind, in: latest),
                                              record: latest)
                                }
                                .buttonStyle(.plain)
                            } else {
                                LabeledContent(GoogleHealthPresentation.metricTitle(for: kind),
                                               value: LoxisL10n.tr("health.google.noHistory"))
                            }
                        }
                    } header: {
                        Text(LoxisL10n.tr("health.google.vitals"))
                    }
                }
                if selectedMetrics.contains(.ecg) || records.contains(where: { $0.kind == "ecg" }) {
                    Section {
                        let traces = records.filter { $0.kind == "ecg" }
                        if traces.isEmpty {
                            Text(LoxisL10n.tr("health.google.noHistory")).foregroundStyle(.secondary)
                        } else {
                            ForEach(traces) { trace in
                                NavigationLink(value: HealthRoute.ecgPreview(id: trace.id)) {
                                    sourceRow(title: LoxisL10n.tr("health.google.preview"),
                                              value: HealthVitalSnapshot.valueText(for: "ecg", in: trace),
                                              record: trace)
                                }
                                .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                                    deleteButton(trace)
                                }
                            }
                        }
                    } header: { Text(LoxisL10n.tr("health.google.ecg")) }
                }
                if selectedMetrics.contains(.exercise) || records.contains(where: { $0.isWorkoutSession }) {
                    Section {
                        // Keep every source record inspectable/deletable. The
                        // canonical overlap rule identifies an equivalent local
                        // workout, never sums or modifies either recording.
                        let canonicalIDs = Set(GoogleHealthMapper.canonicalWorkouts(host.snapshot?.records ?? [], namespace: namespace).map(\.id))
                        let workouts = records.filter { $0.isWorkoutSession }
                        if workouts.isEmpty {
                            Text(LoxisL10n.tr("health.google.noHistory")).foregroundStyle(.secondary)
                        } else {
                            ForEach(workouts) { row in
                                if let workout = WorkoutSessionSummary.parse(row) {
                                    NavigationLink(value: HealthRoute.googleWorkout(id: row.id)) {
                                        VStack(alignment: .leading, spacing: 3) {
                                            sourceRow(title: LoxisL10n.tr(workout.mode.localizationKey),
                                                      value: (workout.durationSec / 60).formatted(.number.precision(.fractionLength(0...1))) + " " + LoxisL10n.tr("health.unit.minute_short"),
                                                      record: row)
                                            if !canonicalIDs.contains(row.id) {
                                                Text(LoxisL10n.tr("health.google.matchedWorkout"))
                                                    .font(.caption).foregroundStyle(.secondary)
                                            }
                                        }
                                    }
                                    .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                                        deleteButton(row)
                                    }
                                }
                            }
                        }
                    } header: { Text(LoxisL10n.tr("health.google.activity")) }
                }
                if records.isEmpty && selectedMetrics.isEmpty {
                    Text(LoxisL10n.tr(namespace == nil ? "health.google.historyAccountScope" : "health.google.noHistory"))
                        .foregroundStyle(.secondary)
                }
            } else {
                HealthSnapshotPlaceholder(state: host.state, emptyKey: "health.google.noHistory") {
                    host.requestRefresh(retry: true)
                }
            }
        }
        .workspaceForm()
        .navigationTitle(LoxisL10n.tr("health.google.title"))
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { settings.reload() }
        .onChange(of: host.privacyGeneration) { _ in selectedKind = nil; pendingDelete = nil }
        .onChange(of: namespace) { _ in selectedKind = nil; pendingDelete = nil }
        .sheet(isPresented: Binding(get: { selectedKind != nil }, set: { if !$0 { selectedKind = nil } })) {
            if let kind = selectedKind, let namespace {
                GoogleHealthMetricHistoryView(host: host, kind: kind, namespace: namespace, onDelete: onDelete)
            }
        }
        .confirmHealthDeletion($pendingDelete, onDelete: onDelete)
        .privacySensitive()
    }

    @ViewBuilder private var settingsButton: some View {
        #if compiler(>=6.2)
        if #available(iOS 26, *) {
            GlassEffectContainer(spacing: 10) {
                Button(action: onSettings) {
                    Label(LoxisL10n.tr("health.google.importOptions"), systemImage: "gearshape")
                        .frame(maxWidth: .infinity, minHeight: 44)
                }
                .buttonStyle(.glass)
            }
        } else { fallbackSettingsButton }
        #else
        fallbackSettingsButton
        #endif
    }

    private var fallbackSettingsButton: some View {
        Button(action: onSettings) {
            Label(LoxisL10n.tr("health.google.importOptions"), systemImage: "gearshape")
                .frame(maxWidth: .infinity, minHeight: 44)
        }
        .buttonStyle(.bordered)
        .buttonBorderShape(.capsule)
    }

    private func sourceRow(title: String, value: String?, record: HealthRecord) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.headline)
            if let value { Text(value).font(.subheadline.monospacedDigit()) }
            Text(GoogleHealthPresentation.recordedDate(for: record))
                .font(.caption).foregroundStyle(.secondary)
            Text(LoxisL10n.tr("health.google.source")).font(.caption).foregroundStyle(.secondary)
        }
        .padding(.vertical, 6)
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }

    private func deleteButton(_ record: HealthRecord) -> some View {
        Button(role: .destructive) { pendingDelete = record } label: { Label(LoxisL10n.tr("common.delete"), systemImage: "trash") }
    }
}

@MainActor
private struct GoogleHealthMetricHistoryView: View {
    @ObservedObject var host: HealthSnapshotHost
    @ObservedObject private var settings = GoogleHealthSettingsModel.shared
    let kind: String
    let namespace: String
    let onDelete: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var pendingDelete: HealthRecord?

    private var records: [HealthRecord] {
        guard settings.verifiedNamespace == namespace else { return [] }
        return GoogleHealthMapper.recordsForAccount(host.snapshot?.records ?? [], namespace: namespace)
            .filter { $0.source == "googleHealth" && $0.kind == kind }
            .sorted { $0.endMs > $1.endMs }
    }

    var body: some View {
        NavigationStack {
            List {
                if records.isEmpty {
                    Text(LoxisL10n.tr("health.google.noHistory")).foregroundStyle(.secondary)
                } else {
                    ForEach(records) { row in
                        VStack(alignment: .leading, spacing: 5) {
                            Text(HealthVitalSnapshot.valueText(for: kind, in: row) ?? "-")
                                .font(.headline.monospacedDigit())
                            Text(GoogleHealthPresentation.recordedDate(for: row))
                                .font(.caption).foregroundStyle(.secondary)
                            Text(LoxisL10n.tr("health.google.source"))
                                .font(.caption).foregroundStyle(.secondary)
                        }
                        .accessibilityElement(children: .combine)
                        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                            Button(role: .destructive) { pendingDelete = row } label: {
                                Label(LoxisL10n.tr("common.delete"), systemImage: "trash")
                            }
                        }
                    }
                }
            }
            .workspaceForm()
            .navigationTitle(GoogleHealthPresentation.metricTitle(for: kind))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button(LoxisL10n.tr("common.done")) { dismiss() } }
            }
        }
        .onChange(of: settings.verifiedNamespace) { _ in pendingDelete = nil }
        .confirmHealthDeletion($pendingDelete, onDelete: onDelete)
        .privacySensitive()
    }
}

@MainActor
struct GoogleHealthSleepSessionView: View {
    @ObservedObject var host: HealthSnapshotHost
    @ObservedObject private var settings = GoogleHealthSettingsModel.shared
    let recordID: String
    let onDelete: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var stages: [HealthSleepStageWindow] = []
    @State private var loaded = false
    @State private var pendingDelete: HealthRecord?

    private var namespace: String? { settings.verifiedNamespace }
    private var header: HealthRecord? {
        guard let namespace else { return nil }
        return host.snapshot?.records.first(where: {
            $0.id == recordID && $0.source == "googleHealth" && $0.kind == "googleSleepSession" &&
                $0.googleAccountNamespace == namespace
        })
    }

    private struct LoadContext: Equatable {
        let version: HealthDashboardSnapshotVersion?
        let namespace: String?
    }

    var body: some View {
        List {
            if let header, host.state == .loaded {
                Section {
                    Text(LoxisL10n.tr("health.google.source")).font(.headline)
                    Text(Date(timeIntervalSince1970: Double(header.startMs) / 1000).formatted(date: .abbreviated, time: .shortened))
                    Text(Date(timeIntervalSince1970: Double(header.endMs) / 1000).formatted(date: .abbreviated, time: .shortened))
                    Text(LoxisL10n.tr("health.google.sleepSeparate")).font(.footnote).foregroundStyle(.secondary)
                }
                Section {
                    if !loaded {
                        ProgressView()
                    } else if stages.isEmpty {
                        Text(LoxisL10n.tr("health.google.stageUnavailable")).foregroundStyle(.secondary)
                    } else {
                        ForEach(stages, id: \.recordID) { stage in
                            VStack(alignment: .leading, spacing: 6) {
                                Label(LoxisL10n.tr(stage.stage.googleTitleKey), systemImage: "waveform")
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(stage.stage == .unknown ? Color.secondary : Color.primary)
                                Text(stage.start.formatted(date: .omitted, time: .shortened) + " - " +
                                     stage.end.formatted(date: .omitted, time: .shortened))
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                            .accessibilityElement(children: .combine)
                        }
                    }
                } header: { Text(LoxisL10n.tr("health.google.sleepSource")) }
                Section {
                    Button(LoxisL10n.tr("common.delete"), role: .destructive) { pendingDelete = header }
                }
            } else {
                Text(LoxisL10n.tr("health.google.stageUnavailable")).foregroundStyle(.secondary)
            }
        }
        .workspaceForm()
        .navigationTitle(LoxisL10n.tr("health.google.sleepSource"))
        .navigationBarTitleDisplayMode(.inline)
        .task(id: LoadContext(version: host.snapshot?.version, namespace: namespace)) {
            stages = []
            loaded = false
            guard let owner = namespace, settings.isCurrentNamespace(owner),
                  header != nil, host.state == .loaded else { return }
            let id = recordID
            let windows = await Task.detached(priority: .utility) {
                guard let full = try? HealthPhoneSync.shared.record(id: id),
                      full.source == "googleHealth", full.googleAccountNamespace == owner else { return [HealthSleepStageWindow]() }
                return GoogleHealthMapper.sleepWindows(full)
            }.value
            guard !Task.isCancelled, settings.isCurrentNamespace(owner),
                  header != nil, host.state == .loaded else { return }
            stages = windows.sorted { $0.start < $1.start }
            loaded = true
        }
        .onChange(of: namespace) { _ in stages = []; loaded = false; pendingDelete = nil }
        .onChange(of: host.privacyGeneration) { _ in stages = []; loaded = false; pendingDelete = nil }
        .confirmHealthDeletion($pendingDelete, onDelete: {
            onDelete($0)
            dismiss()
        })
        .privacySensitive()
    }
}

private extension HealthSleepStage {
    var googleTitleKey: String {
        switch self {
        case .awake: return "health.google.stageAwake"
        case .light: return "health.google.stageLight"
        case .deep: return "health.google.stageDeep"
        case .rem: return "health.google.stageRem"
        case .unknown: return "health.google.stageUnknown"
        }
    }
}
