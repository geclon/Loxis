import Foundation
import SwiftUI
import UIKit
import Charts
import Combine

enum HealthRoute: Hashable {
    case sleep(sessionID: String?)
    case allHistory
    case bodyCompositionHistory
    case ecgLibrary
    case ecgPreview(id: String)
    case energy
    case googleData
    case googleSleep(id: String)
    case googleWorkout(id: String)
    case workoutList
    case workoutDetail(id: String)

    static var sleep: Self { .sleep(sessionID: nil) }
}

enum HealthAppleSyncPrefs {
    static let autoExportKey = "loxis_health_apple_auto_export_v1"
    static let lastExportKey = "loxis_health_apple_last_export_v1"
    static let lastExportStatusKey = "loxis_health_apple_last_export_status_v1"
}

extension View {
    @ViewBuilder
    func softTopScrollEdge() -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26, *) {
            self.scrollEdgeEffectStyle(.soft, for: .top)
        } else {
            self
        }
        #else
        self
        #endif
    }
}

@MainActor
struct HealthDashboardView: View {
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @StateObject private var snapshotHost = HealthSnapshotHost()
    @ObservedObject private var googleSettings = GoogleHealthSettingsModel.shared

    @State private var peer: String?
    @State private var capabilityRevision: UInt = 0
    @State private var enabled = false
    @State private var syncing = false
    @State private var showSettings = false
    @State private var showGoogleSettings = false
    @State private var pendingGoogleSettings = false
    @State private var sending = false
    @State private var status: String?
    @State private var failure: String?
    private let sync = HealthPhoneSync.shared
    private var records: [HealthRecord] {
        GoogleHealthMapper.recordsForAccount(snapshotHost.snapshot?.records ?? [], namespace: googleSettings.verifiedNamespace)
    }
    private var measurements: [HealthRecord] {
        GoogleHealthMapper.recordsForAccount(snapshotHost.snapshot?.measurements ?? [], namespace: googleSettings.verifiedNamespace)
    }
    private var displayVitals: [HealthRecord] {
        GoogleHealthMapper.recordsForAccount(snapshotHost.snapshot?.displayVitals ?? [], namespace: googleSettings.verifiedNamespace)
    }
    private var localRecords: [HealthRecord] { records.filter { $0.source != "googleHealth" } }
    private var visibleHistoryCount: Int {
        if snapshotHost.snapshot?.records.contains(where: { $0.source == "googleHealth" }) == true {
            return HealthHistoryBuilder.visibleCount(from: localRecords, calendar: .current)
        }
        return snapshotHost.snapshot?.visibleHistoryCount ?? 0
    }
    private var dashboard: HealthDashboardSummary? { snapshotHost.snapshot?.dashboard }
    private var capabilities: WatchCapabilities? {
        let _ = snapshotHost.snapshot?.version
        let _ = capabilityRevision
        if let peer = sync.candidatePeerId { return WatchCapabilitiesStore.load(forPeerID: peer) }
        return WatchCapabilitiesStore.load()
    }
    private var unreadableHeaderCount: Int { snapshotHost.snapshot?.unreadableHeaderCount ?? 0 }
    private var canShowSettings: Bool { snapshotHost.state == .loaded || snapshotHost.state == .failed }

    private var columns: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 12), count: typeSize.isAccessibilitySize ? 1 : 2)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                connection
                if peer != nil, enabled, capabilities == nil {
                    capabilityRefreshCard
                }
                if capabilities?.isPixelWatch == true || records.contains(where: { $0.source == "googleHealth" }) {
                    googleHealthCard
                }
                if unreadableHeaderCount > 0 {
                    LabeledContent(LoxisL10n.tr("health.sleep.diagnostic.unreadable_headers"),
                                   value: String(unreadableHeaderCount))
                        .font(.footnote).foregroundStyle(.secondary)
                    Text(LoxisL10n.tr("health.score.sleep_reason.inboxReadIncomplete"))
                        .font(.footnote).foregroundStyle(.secondary)
                }
                if snapshotHost.hasRetryableAnalysis {
                    Button(LoxisL10n.tr("health.sleep.diagnostic.retry_analysis")) {
                        snapshotHost.requestRefresh(retry: true)
                    }.font(.subheadline)
                }
                energy
                sleep
                if records.contains(where: { $0.source == "appleHealthImport" && $0.kind == "externalSleepStageV1" }) {
                    NavigationLink { ImportedSleepSourcesView(host: snapshotHost) } label: {
                        Label(LoxisL10n.tr("health.import.apple.sleep"), systemImage: "bed.double")
                    }
                }
                todayActivity
                WorkoutSummaryCard(records: records.filter { $0.source != "googleHealth" })
                DaylightSummaryCard(records: records, capabilities: capabilities)
                vitals
                actions
                history
                Text(LoxisL10n.tr("health.feature.sleep_wellness"))
                    .font(.footnote).foregroundStyle(.secondary)
            }
            .padding(.horizontal).padding(.vertical, 12)
        }
        .background(Color(uiColor: .systemGroupedBackground).ignoresSafeArea())
        .softTopScrollEdge()
        .toolbar {
            ToolbarItemGroup(placement: .navigationBarTrailing) {
                Button { Task { await pull(manual: true) } } label: {
                    if syncing { ProgressView() }
                    else { Image(systemName: "arrow.triangle.2.circlepath") }
                }
                .disabled(!enabled || syncing)
                .accessibilityLabel(syncing ? LoxisL10n.tr("health.dashboard.syncing") : LoxisL10n.tr("health.dashboard.sync"))
                Button { showSettings = true } label: { Image(systemName: "gearshape") }
                    .disabled(!canShowSettings)
                    .accessibilityLabel(LoxisL10n.tr("health.dashboard.settings"))
            }
        }
        .sheet(isPresented: $showSettings, onDismiss: {
            if pendingGoogleSettings {
                pendingGoogleSettings = false
                showGoogleSettings = true
            }
        }) {
            if canShowSettings {
                HealthSharingSettings(records: measurements, storedCount: records.count, dashboard: dashboard,
                                      snapshotVersion: snapshotHost.snapshot?.version,
                                      onGoogleSettings: {
                                          pendingGoogleSettings = true
                                          showSettings = false
                                      })
            }
        }
        .sheet(isPresented: $showGoogleSettings, onDismiss: {
            snapshotHost.requestRefresh(retry: true)
        }) {
            ExternalImportSettingsView()
        }
        .navigationDestination(for: HealthRoute.self) { route in
            switch route {
            case .sleep(let sessionID):
                HealthSleepDetailView(host: snapshotHost, requestedSessionID: sessionID)
            case .energy:
                HealthEnergyDetailView(host: snapshotHost)
            case .googleData:
                GoogleHealthDataView(host: snapshotHost, onSettings: { showGoogleSettings = true }, onDelete: didDelete)
            case .googleSleep(let id):
                GoogleHealthSleepSessionView(host: snapshotHost, recordID: id, onDelete: didDelete)
            case .googleWorkout(let id):
                if let row = records.first(where: { $0.id == id && $0.source == "googleHealth" && $0.isWorkoutSession }) {
                    WorkoutDetailView(workoutID: id, initialSummary: WorkoutSessionSummary.parse(row),
                                      importedFromGoogle: true, googleNamespace: row.googleAccountNamespace)
                } else {
                    HealthSnapshotPlaceholder(state: snapshotHost.state, emptyKey: "health.google.noHistory") {
                        snapshotHost.requestRefresh(retry: true)
                    }
                }
            case .allHistory:
                HealthHistory(records: localRecords, kind: nil, onDelete: didDelete)
            case .bodyCompositionHistory:
                HealthHistory(records: records, kind: "bia", onDelete: didDelete)
            case .ecgLibrary:
                HealthECGLibrary(records: localRecords.filter { $0.kind == "ecg" }, onDelete: didDelete)
            case .ecgPreview(let id):
                if let record = records.first(where: { $0.id == id }) {
                    HealthECGPreviewView(summary: record, onDelete: { didDelete(record.id) })
                } else {
                    Text(LoxisL10n.tr("health.dashboard.ecg_unavailable"))
                        .foregroundStyle(.secondary)
                        .navigationTitle(LoxisL10n.tr("health.dashboard.ecg_recording"))
                }
            case .workoutList:
                WorkoutListView(records: records.filter { $0.source != "googleHealth" })
            case .workoutDetail(let id):
                let initial = localRecords.first(where: { $0.id == id }).flatMap(WorkoutSessionSummary.parse)
                WorkoutDetailView(workoutID: id, initialSummary: initial)
            }
        }
        .overlay(alignment: .bottom) {
            if let status {
                Text(status).font(.subheadline.weight(.medium))
                    .padding(.horizontal, 16).padding(.vertical, 10)
                    .background(.regularMaterial, in: Capsule())
                    .overlay(Capsule().strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.5))
                    .shadow(color: .black.opacity(0.12), radius: 8, y: 4)
                    .padding().allowsHitTesting(false)
                    .transition(reduceMotion ? .opacity : .move(edge: .bottom).combined(with: .opacity))
                    .task(id: status) {
                        try? await Task.sleep(nanoseconds: 3_000_000_000)
                        if !Task.isCancelled { self.status = nil }
                    }
            }
        }
        .animation(reduceMotion ? .default : .spring(response: 0.35, dampingFraction: 0.85), value: status)
        .refreshable { await pull(manual: true) }
        .healthSnapshotLifecycle(snapshotHost)
        .task(id: scenePhase) {
            updateLink()
            if scenePhase == .active {
                googleSettings.reload()
                await pull(manual: false)
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: HealthPhoneSync.googleAccountVisibilityDidChange)) { _ in
            googleSettings.reload()
        }
        .onChange(of: snapshotHost.privacyGeneration) { _ in showSettings = false }
        .onReceive(NotificationCenter.default.publisher(for: HealthPhoneSync.didChange)) { _ in
            updateLink()
        }
        .alert(LoxisL10n.tr("tab.health"), isPresented: Binding(get: { failure != nil }, set: { if !$0 { failure = nil } })) {
            Button(LoxisL10n.tr("common.ok")) {}
        } message: { Text(failure ?? "") }
        .environment(\.healthTrendHost, snapshotHost)
    }

    @ViewBuilder private var connection: some View {
        if let peer, !enabled {
            HStack {
                Label { Text(LoxisL10n.tr("health.dashboard.watch_connected")) } icon: { WearOSWatchIcon(size: 18) }
                    .font(.subheadline)
                Spacer()
                Button(LoxisL10n.tr("health.dashboard.enable_watch_sync")) {
                    if !sync.setEnabled(true, expectedPeerId: peer) {
                        failure = LoxisL10n.tr("health.dashboard.reconnect_watch")
                    }
                    updateLink()
                }.buttonStyle(.borderedProminent).buttonBorderShape(.capsule).font(.subheadline)
            }.healthCard()
        } else {
            HStack(spacing: 7) {
                Circle().fill(enabled ? Color.green : .gray).frame(width: 7, height: 7)
                if !enabled { Text(LoxisL10n.tr("health.dashboard.connect_to_sync")) }
                else if syncing { Text(LoxisL10n.tr("health.dashboard.watch_syncing")) }
                else { Text(LoxisL10n.tr("health.dashboard.watch_connected")) }
            }
            .font(.caption.weight(.medium)).foregroundStyle(.secondary)
            .padding(.horizontal, 12).padding(.vertical, 7)
            .background(Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
            .accessibilityElement(children: .combine)
        }
    }

    private var capabilityRefreshCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            Label(LoxisL10n.tr("health.watch.waitingCapabilities"), systemImage: "applewatch")
                .font(.headline)
            Text(LoxisL10n.tr("health.watch.waitingCapabilitiesDetail"))
                .font(.footnote).foregroundStyle(.secondary)
            Button {
                Task { await pull(manual: true) }
            } label: {
                HStack {
                    if syncing { ProgressView().controlSize(.small) }
                    Label(LoxisL10n.tr("health.watch.refreshCapabilities"), systemImage: "arrow.clockwise")
                }
                .frame(minHeight: 44)
            }
            .buttonStyle(.bordered)
            .disabled(syncing || !enabled)
        }
        .healthCard()
    }

    private var googleHealthCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            if let capabilities, capabilities.isPixelWatch {
                Label(capabilities.displayName, systemImage: "applewatch")
                    .font(.headline)
                Text(LoxisL10n.tr("health.google.pixel"))
                    .font(.footnote).foregroundStyle(.secondary)
                Divider()
            }
            NavigationLink(value: HealthRoute.googleData) {
                HStack(alignment: .center, spacing: 10) {
                    Image(systemName: "heart.text.square")
                        .font(.title2).foregroundStyle(.indigo)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(LoxisL10n.tr("health.google.title")).font(.headline).foregroundStyle(.primary)
                        Text(LoxisL10n.tr("health.google.subtitle"))
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Image(systemName: "chevron.right").font(.caption.bold()).foregroundStyle(.secondary)
                }
                .frame(minHeight: 44)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
        .healthCard()
    }

    @ViewBuilder private var energy: some View {
        if snapshotHost.state == .loaded, let day = dashboard?.energyDays.last {
            NavigationLink(value: HealthRoute.energy) {
                HealthEnergyCard(day: day)
            }
            .buttonStyle(HealthCardPressStyle(reduceMotion: reduceMotion))
        } else {
            HealthSnapshotPlaceholder(state: snapshotHost.state, emptyKey: "health.energy.reason.missingEvidence") {
                snapshotHost.requestRefresh(retry: true)
            }
            .healthCard(tint: .cyan)
        }
    }

    @ViewBuilder private var sleep: some View {
        if let dashboard, let night = dashboard.latestNight {
            NavigationLink(value: HealthRoute.sleep) {
                HStack(spacing: 16) {
                    ZStack {
                        Circle().stroke(Color.indigo.opacity(0.12), lineWidth: 6)
                        if let score = night.sleepScore {
                            Circle().trim(from: 0, to: CGFloat(score) / 100)
                                .stroke(Color.indigo, style: StrokeStyle(lineWidth: 6, lineCap: .round))
                                .rotationEffect(.degrees(-90))
                                .animation(reduceMotion ? nil : .spring(response: 0.55, dampingFraction: 0.82), value: score)
                            Text("\(score)").font(.title2.bold()).monospacedDigit()
                        } else if let estimate = night.estimatedPrefixScore {
                            Circle().trim(from: 0, to: CGFloat(estimate.value) / 100)
                                .stroke(Color.orange, style: StrokeStyle(lineWidth: 5, lineCap: .round, dash: [4, 3]))
                                .rotationEffect(.degrees(-90))
                            Text("\(estimate.value)").font(.title2.bold()).monospacedDigit()
                                .accessibilityLabel(LoxisL10n.tr("health.score.prefix.title"))
                        } else {
                            Image(systemName: "moon.stars.fill").foregroundStyle(.indigo)
                        }
                    }.frame(width: 62, height: 62)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(LoxisL10n.tr("health.score.dashboard_title")).font(.headline).foregroundStyle(.primary)
                        let minutes = Int(night.coverageMinutes)
                        Text(LoxisL10n.tr("health.dashboard.recorded_sleep", HealthVitalFormat.duration(minutes: minutes), night.end.formatted(date: .abbreviated, time: .omitted)))
                        Text(LoxisL10n.tr("health.score.sleep_title") + ": " +
                             (night.sleepScore.map { "\($0)/100" } ?? LoxisL10n.tr("health.score.unavailable")))
                        if let estimate = night.estimatedPrefixScore {
                            Text(LoxisL10n.tr("health.score.prefix.title") + ": \(estimate.value)/100 · " +
                                 estimate.coverage.formatted(.percent.precision(.fractionLength(1...2))))
                                .foregroundStyle(.orange)
                        } else if let reason = night.estimatedPrefixReason {
                            Text(LoxisL10n.tr("health.score.prefix.reason." + reason.rawValue))
                                .lineLimit(typeSize.isAccessibilitySize ? nil : 2)
                        }
                        if let legacy = dashboard.readiness {
                            Text(LoxisL10n.tr("health.score.legacy_readiness") + ": \(legacy)/100")
                        }
                    }.font(.caption).foregroundStyle(.secondary)
                    Spacer(minLength: 0)
                    Image(systemName: "chevron.right").foregroundStyle(.tertiary)
                }.healthCard(tint: .indigo)
            }.buttonStyle(HealthCardPressStyle(reduceMotion: reduceMotion))
        } else if let dashboard, !dashboard.naps.isEmpty {
            NavigationLink(value: HealthRoute.sleep) {
                Label(LoxisL10n.tr("health.sleep.naps"), systemImage: "moon.zzz")
                    .healthCard(tint: .indigo)
            }
            .buttonStyle(.plain)
        } else {
            HealthSnapshotPlaceholder(state: snapshotHost.sleepPlaceholderState, emptyKey: snapshotHost.sleepEmptyKey) {
                snapshotHost.requestRefresh(retry: true)
            }
            .healthCard(tint: .indigo)
        }
    }

    private var todayActivity: some View {
        let goal = 6_000.0
        let stepsToday = HealthVitalCatalog.todayTotal(for: "steps", in: measurements)
        let distanceToday = HealthVitalCatalog.todayTotal(for: "distance", in: measurements)
        let caloriesToday = HealthVitalCatalog.todayTotal(for: "calories", in: measurements)
        let count = stepsToday?.value ?? 0
        let progress = min(max(count / goal, 0), 1)
        let distanceLabel = distanceToday.map { total in
            let meters = total.value
            return meters >= 1_000 ? HealthVitalFormat.joined(meters / 1_000, "km", fraction: 1...1) : HealthVitalFormat.joined(Double(Int(meters)), "m", fraction: 0...0)
        }
        // Older records don't distinguish resting energy. Never attribute an unclassified total to walking.
        let totalBurn = HealthVitalCatalog.caloriesIncludeBmr(in: measurements) ? caloriesToday : nil
        let hasExtras = distanceLabel != nil || totalBurn != nil
        return VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 16) {
                ZStack {
                    Circle().stroke(Color.orange.opacity(0.12), lineWidth: 6)
                    Circle().trim(from: 0, to: CGFloat(progress))
                        .stroke(Color.orange, style: StrokeStyle(lineWidth: 6, lineCap: .round))
                        .rotationEffect(.degrees(-90))
                        .animation(reduceMotion ? nil : .spring(response: 0.55, dampingFraction: 0.82), value: count)
                    Image(systemName: "figure.walk")
                        .font(.title3.weight(.semibold)).foregroundStyle(.orange)
                }
                .frame(width: 62, height: 62)
                VStack(alignment: .leading, spacing: 4) {
                    Text(LoxisL10n.tr("health.dashboard.todays_steps")).font(.headline).foregroundStyle(.primary)
                    if count > 0, let stepsToday {
                        HStack(alignment: .firstTextBaseline, spacing: 4) {
                            Text(count.formatted(.number.precision(.fractionLength(0)))).font(.title2.bold()).monospacedDigit()
                                .lineLimit(1).minimumScaleFactor(0.75)
                            Text(LoxisL10n.tr("health.dashboard.steps_unit")).font(.caption)
                        }
                        TimelineView(.periodic(from: .now, by: 60)) { context in
                            Text(LoxisL10n.tr("health.dashboard.goal_updated", Int(goal).formatted(), HealthVitalFormat.elapsedShort(since: stepsToday.lastDate, now: context.date)))
                        }
                            .font(.caption).foregroundStyle(.secondary)
                    } else {
                        Text(LoxisL10n.tr("health.dashboard.no_steps"))
                            .font(.subheadline).foregroundStyle(.secondary)
                    }
                }
                Spacer(minLength: 0)
            }
            if count > 0, hasExtras {
                HStack(spacing: 10) {
                    if let distanceLabel {
                        activityChip("map", distanceLabel)
                    }
                    if let totalBurn {
                        activityChip("flame.fill", LoxisL10n.tr("health.dashboard.total_energy", HealthVitalFormat.joined(totalBurn.value, "kcal", fraction: 0...0)))
                    }
                }
            }
        }
        .healthCard(tint: .orange)
        .accessibilityElement(children: .combine)
    }

    private func activityChip(_ systemImage: String, _ text: String) -> some View {
        HStack(spacing: 5) {
            Image(systemName: systemImage).font(.caption2.weight(.semibold)).foregroundStyle(.orange)
            Text(text).font(.caption.weight(.medium)).monospacedDigit()
        }
        .padding(.horizontal, 9).padding(.vertical, 5)
        .background(Color.orange.opacity(0.10), in: Capsule())
        .overlay(Capsule().strokeBorder(Color.orange.opacity(0.18), lineWidth: 0.75))
    }

    /// The shared confirmation or ECG viewer has already committed the deletion.
    private func didDelete(_: String) {
        snapshotHost.discardSnapshot()
    }

    private var vitals: some View {
        HealthVitalsGridView(
            records: displayVitals.filter { $0.source != "googleHealth" },
            canMeasure: enabled,
            sending: sending,
            latestNight: dashboard?.latestNight,
            readiness: dashboard?.readiness,
            onMeasure: { kind in
                sendMeasurement(HealthMetric(kind))
            },
            onDelete: didDelete
        )
    }

    private var actions: some View {
        let measureKinds = ["heartRate", "bia", "spo2", "ecg", "skinTemp", "hrv", "breathing", "sweatLoss"]
            .filter { capabilities?.supportsMeasure($0) == true }
        return VStack(alignment: .leading, spacing: 10) {
            if !measureKinds.isEmpty {
            Text(LoxisL10n.tr("health.feature.measure_on_watch")).font(.title3.bold())
            LazyVGrid(columns: columns, spacing: 10) {
                ForEach(measureKinds, id: \.self) { kind in
                    let item = HealthMetric(kind)
                    Button { sendMeasurement(item) } label: {
                        HStack(spacing: 7) {
                            Image(systemName: item.icon).foregroundStyle(item.tint)
                            Text(kind == "hrv" ? LoxisL10n.tr("health.dashboard.hrv_stress") : item.title)
                                .font(.subheadline.weight(.medium)).minimumScaleFactor(0.85)
                        }
                        .padding(.horizontal, 10).frame(maxWidth: .infinity, minHeight: 46)
                        .background(
                            LinearGradient(colors: [item.tint.opacity(0.10), Color(uiColor: .secondarySystemGroupedBackground)],
                                           startPoint: .topLeading, endPoint: .bottomTrailing),
                            in: Capsule()
                        )
                        .overlay(Capsule().strokeBorder(item.tint.opacity(0.16), lineWidth: 0.75))
                    }
                    .buttonStyle(HealthCardPressStyle(reduceMotion: reduceMotion))
                    .contextMenu {
                        if kind == "bia", capabilities?.supportsMeasure("mfbia") == true { Button(LoxisL10n.tr("health.mfbia.title")) { sendMeasurement(HealthMetric("mfbia")) } }
                        if kind == "hrv", capabilities?.supportsMeasure("stress") == true { Button(LoxisL10n.tr("health.vital.stress")) { sendMeasurement(HealthMetric("stress")) } }
                    }
                }
            }.disabled(!enabled || sending)
            }
        }
    }

    private var history: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(LoxisL10n.tr("health.dashboard.history")).font(.title3.bold())
            VStack(spacing: 0) {
                NavigationLink(value: HealthRoute.allHistory) {
                    historyRow(LoxisL10n.tr("health.dashboard.all_measurements_count", visibleHistoryCount.formatted()), "list.bullet.rectangle")
                }
                if capabilities?.supportsMeasure("bia") == true || localRecords.contains(where: { $0.kind == "bia" }) {
                    Divider()
                    NavigationLink(value: HealthRoute.bodyCompositionHistory) {
                        historyRow(LoxisL10n.tr("health.dashboard.body_history"), "figure.stand")
                    }
                }
                if capabilities?.supportsMeasure("ecg") == true || localRecords.contains(where: { $0.kind == "ecg" }) {
                    Divider()
                    NavigationLink(value: HealthRoute.ecgLibrary) {
                        historyRow(LoxisL10n.tr("health.dashboard.ecg_library"), "waveform.path.ecg")
                    }
                }
            }.buttonStyle(.plain).padding(.horizontal)
                .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 18))
        }
    }

    private func historyRow(_ title: String, _ icon: String) -> some View {
        HStack {
            Image(systemName: icon).foregroundStyle(.indigo).frame(width: 24)
            Text(title)
            Spacer()
            Image(systemName: "chevron.right").font(.caption.bold()).foregroundStyle(.tertiary)
        }.frame(minHeight: 50).contentShape(Rectangle())
    }

    private func updateLink() {
        peer = sync.candidatePeerId
        enabled = sync.canSync
        syncing = sync.isSyncing
        capabilityRevision &+= 1
    }

    private func pull(manual: Bool) async {
        guard !Task.isCancelled, scenePhase == .active, UIApplication.shared.isProtectedDataAvailable else { return }
        guard sync.canSync else {
            if manual { snapshotHost.requestRefresh(retry: true) }
            return
        }
        let ok: Bool = await withCheckedContinuation { continuation in
            sync.syncNow { continuation.resume(returning: $0) }
        }
        if manual && !ok && !Task.isCancelled && sync.canSync { failure = LoxisL10n.tr("health.dashboard.sync_failure") }
        snapshotHost.requestRefresh(retry: manual)
    }

    private func sendMeasurement(_ item: HealthMetric) {
        guard let peer, enabled, !sending, capabilities?.supportsMeasure(item.kind) == true else { return }
        sending = true
        status = LoxisL10n.tr("health.dashboard.opening_measurement", item.title)
        sync.requestMeasurement(item.kind, expectedPeerId: peer) { delivered in
            Task { @MainActor in
                sending = false
                if delivered { status = LoxisL10n.tr("health.dashboard.sent_to_watch") }
                else { status = nil; failure = sync.deliveryFailure }
            }
        }
    }
}

struct HealthCardPressStyle: ButtonStyle {
    let reduceMotion: Bool
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.97 : 1)
            .opacity(configuration.isPressed ? 0.92 : 1)
            .animation(reduceMotion ? nil : .spring(response: 0.24, dampingFraction: 0.8), value: configuration.isPressed)
    }
}

extension View {
    func healthCard(tint: Color? = nil) -> some View {
        let shape = RoundedRectangle(cornerRadius: 18, style: .continuous)
        return frame(maxWidth: .infinity, alignment: .leading).padding(14)
            .background {
                shape.fill(Color(uiColor: .secondarySystemGroupedBackground))
                if let tint {
                    shape.fill(LinearGradient(colors: [tint.opacity(0.09), .clear], startPoint: .topLeading, endPoint: .bottomTrailing))
                }
            }
            .overlay {
                if let tint { shape.strokeBorder(tint.opacity(0.16), lineWidth: 0.75) }
            }
    }
}

private struct HealthMetric {
    let kind: String
    let title: String
    let icon: String
    let tint: Color

    init(_ kind: String) {
        self.kind = kind
        let info = Self.catalog.first { $0.0 == kind }
        title = LoxisL10n.tr(info?.1 ?? "health.vital.measurement")
        icon = info?.2 ?? "waveform"
        tint = info?.3 ?? .indigo
    }

    private static let catalog: [(String, String, String, Color)] = [
        ("heartRate", "health.feature.heart_rate", "heart.fill", .red),
        ("bia", "health.vital.body_composition", "figure.stand", .indigo),
        ("spo2", "health.google.bloodOxygen", "lungs.fill", .blue),
        ("skinTemp", "health.vital.wrist_temp", "thermometer.medium", .orange),
        ("ecg", "health.google.ecg", "waveform.path.ecg", .pink),
        ("hrv", "health.vital.hrv", "waveform", .teal),
        ("stress", "health.vital.stress", "waveform", .teal),
        ("breathing", "health.vital.breathing", "wind", .mint),
        ("sweatLoss", "health.vital.run_sweat", "drop.fill", .cyan),
        ("mfbia", "health.mfbia.title", "figure.stand", .indigo),
        ("steps", "health.workout.steps", "figure.walk", .orange),
        ("distance", "health.workout.distance", "map", .orange),
        ("calories", "health.workout.calories", "flame.fill", .orange),
        ("floors", "health.vital.floors_climbed", "stairs", .orange),
        ("sleepState", "health.feature.sleep", "bed.double.fill", .indigo),
        ("overnightWindow", "health.vital.overnight_readings", "moon.fill", .indigo),
        ("sleepEpoch", "health.vital.v4_interval", "moon.fill", .indigo),
        ("sleepSession", "health.vital.v4_session", "moon.stars.fill", .indigo),
        ("ppg", "health.vital.raw_ppg", "waveform", .pink)
    ]
}

private extension HealthRecord {
    var date: Date { Date(timeIntervalSince1970: Double(endMs) / 1000) }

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
        ("steps", "health.workout.steps", ""), ("meters", "health.workout.distance", "m"), ("floors", "health.vital.floors_climbed", ""),
        ("kcal", "health.workout.calories", "kcal"), ("asleep", "health.field.sleep_state", ""), ("frames", "health.field.frames", ""),
        ("hrMinBpm", "health.field.minimum_hr", "bpm"), ("hrMedianBpm", "health.field.median_hr", "bpm"),
        ("respiratoryEstimatePerMin", "health.field.breathing_rate", "/min"), ("motionVariance", "health.field.motion_variance", ""),
        ("skinTempCelsius", "health.field.wrist_temp", "°C"), ("spo2Percent", "health.google.bloodOxygen", "%"),
        ("spo2MinPercent", "health.field.minimum_oxygen", "%"), ("epochs", "health.field.recorded_intervals", ""),
        ("accSamples", "health.field.motion_bins", "")
    ]

    func reading(_ key: String) -> String? {
        let rateKey = kind == "ecg" && (key == "bpm" || key == "heartRateBpm")
        guard let value = rateKey ? ecgBPM : values[key] else { return nil }
        if key == "asleep" { return value == 1 ? LoxisL10n.tr("health.field.asleep") : LoxisL10n.tr("health.feature.awake") }
        let unit = Self.fields.first { $0.key == key }?.unit ?? ""
        return HealthVitalFormat.joined(value, unit)
    }
}

private enum HealthHistoryFilter: String, CaseIterable, Identifiable {
    case all = "All"
    case vitals = "Vitals"
    case body = "Body"
    case activity = "Activity"
    case ecg = "ECG"

    var id: String { rawValue }

    var title: String {
        switch self {
        case .all: return LoxisL10n.tr("health.history.all")
        case .vitals: return LoxisL10n.tr("health.history.vitals")
        case .body: return LoxisL10n.tr("health.history.body")
        case .activity: return LoxisL10n.tr("health.score.component.activity")
        case .ecg: return LoxisL10n.tr("health.google.ecg")
        }
    }

    func matches(_ kind: String) -> Bool {
        switch self {
        case .all: return true
        case .vitals: return ["heartRate", "spo2", "hrv", "stress", "skinTemp", "breathing"].contains(kind)
        case .body: return ["bia", "mfbia", "sweatLoss"].contains(kind)
        case .activity: return HealthVitalCatalog.dailyTotalKinds.contains(kind)
        case .ecg: return kind == "ecg"
        }
    }
}

private enum HealthHistoryEntry: Identifiable {
    case record(HealthRecord)
    case dailyTotal(id: String, kind: String, value: Double, date: Date, intervals: Int)
    case dailyGroup(id: String, kind: String, summaryText: String, date: Date, records: [HealthRecord])

    var id: String {
        switch self {
        case .record(let record): return record.id
        case .dailyTotal(let id, _, _, _, _): return id
        case .dailyGroup(let id, _, _, _, _): return id
        }
    }

    var date: Date {
        switch self {
        case .record(let record): return record.date
        case .dailyTotal(_, _, _, let date, _): return date
        case .dailyGroup(_, _, _, let date, _): return date
        }
    }
}

private struct HealthHistoryGroupSelection: Identifiable {
    let id: String
    let title: String
    let subtitle: String
    let kind: String
    let records: [HealthRecord]
}

private struct HealthHistoryDaySection: Identifiable {
    let day: Date
    let title: String
    let entries: [HealthHistoryEntry]
    var id: Date { day }
}

enum HealthHistoryBuilder {
    static func visibleCount(from records: [HealthRecord], calendar: Calendar) -> Int {
        sections(from: records, filter: .all, calendar: calendar).reduce(0) { $0 + $1.entries.count }
    }

    fileprivate static let hiddenKinds: Set<String> = [
        "overnightWindow", "sleepState", "ppg"
    ]

    fileprivate static func sections(from records: [HealthRecord], filter: HealthHistoryFilter,
                         calendar: Calendar = .current) -> [HealthHistoryDaySection] {
        let visible = records.filter { !$0.isSleepFeature && !hiddenKinds.contains($0.kind) && filter.matches($0.kind) }
        guard !visible.isEmpty else { return [] }
        let grouped = Dictionary(grouping: visible) { record -> Date in
            let ts: Int64 = HealthVitalCatalog.dailyTotalKinds.contains(record.kind) &&
                !(record.kind == "steps" && record.values["dailyTotal"] != nil)
                ? record.startMs : record.endMs
            return calendar.startOfDay(for: Date(timeIntervalSince1970: Double(ts) / 1000))
        }
        return grouped.keys.sorted(by: >).compactMap { day in
            let dayRecords = grouped[day] ?? []
            let dayMs = Int64(day.timeIntervalSince1970 * 1000)
            var entries: [HealthHistoryEntry] = []
            for kind in ["steps", "calories", "distance", "floors"] {
                let matching = dayRecords.filter { $0.kind == kind }
                guard !matching.isEmpty,
                      let total = HealthVitalCatalog.todayTotal(for: kind, in: matching, now: day, calendar: calendar) else { continue }
                entries.append(.dailyTotal(id: "daily-\(kind)-\(dayMs)", kind: kind, value: total.value,
                                           date: total.lastDate, intervals: matching.count))
            }
            let nonActivity = dayRecords.filter { !HealthVitalCatalog.dailyTotalKinds.contains($0.kind) }
            if filter == .all {
                let byKind = Dictionary(grouping: nonActivity, by: \.kind)
                for kind in byKind.keys.sorted() {
                    let kindRecords = (byKind[kind] ?? []).sorted { ($0.endMs, $0.startMs) > ($1.endMs, $1.startMs) }
                    guard let latest = kindRecords.first else { continue }
                    if kind == "ecg" || kindRecords.count == 1 {
                        for record in kindRecords { entries.append(.record(record)) }
                    } else {
                        let summary = dailyGroupSummaryText(kind: kind, records: kindRecords)
                        entries.append(.dailyGroup(
                            id: "daily-\(kind)-\(dayMs)",
                            kind: kind,
                            summaryText: summary,
                            date: latest.date,
                            records: kindRecords
                        ))
                    }
                }
            } else {
                for record in nonActivity {
                    entries.append(.record(record))
                }
            }
            entries.sort { $0.date > $1.date }
            guard !entries.isEmpty else { return nil }
            return HealthHistoryDaySection(day: day, title: dayTitle(day, calendar: calendar), entries: entries)
        }
    }

    fileprivate static func dayTitle(_ day: Date, calendar: Calendar) -> String {
        if calendar.isDateInToday(day) { return LoxisL10n.tr("health.vital.today") }
        if calendar.isDateInYesterday(day) { return LoxisL10n.tr("health.vital.yesterday") }
        return day.formatted(date: .abbreviated, time: .omitted)
    }

    fileprivate static func dailyValueText(kind: String, value: Double) -> String {
        switch kind {
        case "steps": return LoxisL10n.tr("health.vital.steps_count", Int(value.rounded()).formatted())
        case "calories": return HealthVitalFormat.joined(value, "kcal", fraction: 0...0)
        case "distance":
            return value >= 1000
                ? HealthVitalFormat.joined(value / 1000, "km", fraction: 2...2)
                : HealthVitalFormat.joined(value, "m", fraction: 0...0)
        case "floors": return LoxisL10n.tr("health.vital.floors_count", Int(value.rounded()).formatted())
        default: return value.formatted(.number.precision(.fractionLength(0...1)))
        }
    }

    static func heartRateRangeText(minBpm: Double, maxBpm: Double) -> String {
        let lo = Int(minBpm.rounded())
        let hi = Int(maxBpm.rounded())
        let unit = HealthVitalFormat.unit("bpm")
        return lo == hi ? "\(lo) \(unit)" : "\(lo)–\(hi) \(unit)"
    }

    static func dailyGroupSummaryText(kind: String, records: [HealthRecord]) -> String {
        switch kind {
        case "heartRate":
            return rangeText(records: records, key: "bpm", unit: "bpm", decimals: 0)
        case "spo2":
            return rangeText(records: records, key: "percent", unit: "%", decimals: 0, spaced: false)
        case "skinTemp":
            return rangeText(records: records, key: "celsius", unit: "°C", decimals: 1)
        case "hrv":
            let rmssd = records.compactMap { $0.values["rmssdMs"] }.filter(\.isFinite)
            if let lo = rmssd.min(), let hi = rmssd.max() {
                return formatRange(lo: lo, hi: hi, unit: "ms", decimals: 0)
            }
            return rangeText(records: records, key: "sdnnMs", unit: "ms", decimals: 0)
        case "stress":
            return StressIndexPresentation.historySummary(records)
        case "bia":
            return rangeText(records: records, key: "bodyFatPercent", unit: "%", decimals: 1, spaced: false)
        case "mfbia":
            return rangeText(records: records, key: "impedance50KOhm", unit: "Ω", decimals: 0)
        case "sweatLoss":
            return rangeText(records: records, key: "sweatLossMl", unit: "mL", decimals: 0)
        case "breathing":
            let totalSec = records.compactMap { $0.values["durationSec"] }.filter(\.isFinite).reduce(0, +)
            if totalSec >= 60 {
                let mins = Int((totalSec / 60).rounded())
                return LoxisL10n.tr("health.history.total_duration", HealthVitalFormat.joined(Double(mins), "min", fraction: 0...0))
            }
            return LoxisL10n.tr("health.history.total_duration", HealthVitalFormat.joined(totalSec, "s", fraction: 0...0))
        default:
            return records.first.flatMap { primaryValueText(for: $0) } ?? LoxisL10n.tr("health.history.reading_count", records.count.formatted())
        }
    }

    private static func rangeText(records: [HealthRecord], key: String, unit: String, decimals: Int, spaced: Bool = true) -> String {
        let vals = records.compactMap { $0.values[key] }.filter(\.isFinite)
        guard let lo = vals.min(), let hi = vals.max() else {
            return records.first.flatMap { primaryValueText(for: $0) } ?? LoxisL10n.tr("health.history.reading_count", records.count.formatted())
        }
        return formatRange(lo: lo, hi: hi, unit: unit, decimals: decimals, spaced: spaced)
    }

    private static func formatRange(lo: Double, hi: Double, unit: String, decimals: Int, spaced: Bool = true) -> String {
        let sep = spaced ? " " : ""
        if decimals == 0 {
            let a = Int(lo.rounded())
            let b = Int(hi.rounded())
            let suffix = HealthVitalFormat.unit(unit)
            return a == b ? "\(a)\(sep)\(suffix)" : "\(a)–\(b)\(sep)\(suffix)"
        }
        let fLo = HealthVitalFormat.number(lo, fraction: decimals...decimals)
        let fHi = HealthVitalFormat.number(hi, fraction: decimals...decimals)
        let suffix = HealthVitalFormat.unit(unit)
        return fLo == fHi ? "\(fLo)\(sep)\(suffix)" : "\(fLo)–\(fHi)\(sep)\(suffix)"
    }

    fileprivate static func primaryValueText(for record: HealthRecord) -> String? {
        if let text = HealthVitalSnapshot.valueText(for: record.kind, in: record) { return text }
        if let fat = record.reading("bodyFatPercent") { return fat }
        if let first = HealthRecord.fields.first(where: { record.values[$0.key] != nil }) {
            return record.reading(first.key)
        }
        return nil
    }
}

private struct HealthHistoryFilterStrip: View {
    @Binding var selection: HealthHistoryFilter

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(HealthHistoryFilter.allCases) { item in
                    let active = selection == item
                    Button { selection = item } label: {
                        Text(item.title)
                            .font(.subheadline.weight(active ? .semibold : .medium))
                            .foregroundStyle(active ? Color.white : Color.primary)
                            .padding(.horizontal, 14)
                            .padding(.vertical, 7)
                            .background(active ? Color.indigo : Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.vertical, 2)
        }
    }
}

private struct HealthHistoryCompactRow: View {
    let kind: String
    let subtitle: String?
    let value: String?
    let time: Date
    let showsChevron: Bool

    var body: some View {
        let item = HealthMetric(kind)
        HStack(spacing: 12) {
            Image(systemName: item.icon)
                .font(.body.weight(.semibold))
                .foregroundStyle(item.tint)
                .frame(width: 28, height: 28)
                .background(item.tint.opacity(0.12), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            VStack(alignment: .leading, spacing: 2) {
                Text(item.title).font(.body.weight(.medium))
                if let subtitle {
                    Text(subtitle).font(.caption).foregroundStyle(.secondary)
                }
            }
            Spacer(minLength: 8)
            VStack(alignment: .trailing, spacing: 2) {
                if let value {
                    Text(value).font(.body.weight(.semibold)).monospacedDigit()
                }
                Text(time.formatted(date: .omitted, time: .shortened))
                    .font(.caption).foregroundStyle(.secondary)
            }
            if showsChevron {
                Image(systemName: "chevron.right").font(.caption.bold()).foregroundStyle(.tertiary)
            }
        }
        .padding(.vertical, 2)
        .contentShape(Rectangle())
    }
}

private struct HealthHistoryGroupSheet: View {
    let group: HealthHistoryGroupSelection
    let onSelectRecord: (HealthRecord) -> Void
    let onDeleteRecord: (HealthRecord) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(group.records.sorted { ($0.endMs, $0.startMs) > ($1.endMs, $1.startMs) }) { record in
                        Button {
                            dismiss()
                            onSelectRecord(record)
                        } label: {
                            HealthHistoryCompactRow(
                                kind: record.kind,
                                subtitle: record.kind == "stress" ? StressIndexPresentation(record).caption : (record.quality == "estimated" ? LoxisL10n.tr("health.history.estimated") : nil),
                                value: HealthHistoryBuilder.primaryValueText(for: record),
                                time: record.date,
                                showsChevron: true
                            )
                        }
                        .buttonStyle(.plain)
                        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                            Button(role: .destructive) {
                                dismiss()
                                onDeleteRecord(record)
                            } label: {
                                Label(LoxisL10n.tr("common.delete"), systemImage: "trash")
                            }
                        }
                    }
                } header: {
                    Text(group.subtitle)
                }
            }
            .listStyle(.insetGrouped)
            .softTopScrollEdge()
            .navigationTitle(group.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(LoxisL10n.tr("common.done")) { dismiss() }
                }
            }
        }
    }
}

private struct HealthHistoryRecordSheet: View {
    let record: HealthRecord
    let onDelete: () -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let item = HealthMetric(record.kind)
        NavigationStack {
            List {
                Section {
                    LabeledContent(LoxisL10n.tr("health.trend.metric"), value: item.title)
                    LabeledContent(LoxisL10n.tr("health.google.recorded"), value: record.date.formatted(date: .abbreviated, time: .shortened))
                    if record.kind != "stress" && record.quality == "estimated" {
                        LabeledContent(LoxisL10n.tr("health.history.quality"), value: LoxisL10n.tr("health.history.estimated"))
                    }
                }
                let detailRows = HealthRecord.fields.filter { record.values[$0.key] != nil }
                if record.kind == "stress" {
                    let rows = StressIndexPresentation(record).detailRows
                    Section(LoxisL10n.tr("health.history.values")) {
                        ForEach(rows.indices, id: \.self) { i in
                            LabeledContent(rows[i].label, value: rows[i].value)
                        }
                    }
                    Section {
                        Text(StressIndexPresentation.explanation)
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                } else if !detailRows.isEmpty || record.kind == "mfbia" {
                    Section(LoxisL10n.tr("health.history.values")) {
                        ForEach(detailRows, id: \.key) { field in
                            if let reading = record.reading(field.key) {
                                LabeledContent(LoxisL10n.tr(field.label), value: reading)
                            }
                        }
                        if record.kind == "mfbia" {
                            ForEach([5, 10, 50, 250], id: \.self) { frequency in
                                if let ohms = record.values["impedance\(frequency)KOhm"] {
                                    LabeledContent(LoxisL10n.tr("health.field.impedance_at", frequency.formatted()), value: "\(ohms.formatted()) Ω")
                                }
                                if let angle = record.values["impedance\(frequency)KDegrees"] {
                                    LabeledContent(LoxisL10n.tr("health.field.phase_at", frequency.formatted()), value: "\(angle.formatted())°")
                                }
                            }
                        }
                    }
                }
                Section {
                    Button(LoxisL10n.tr("health.history.delete_reading"), role: .destructive) {
                        dismiss()
                        onDelete()
                    }
                }
            }
            .softTopScrollEdge()
            .navigationTitle(item.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(LoxisL10n.tr("common.done")) { dismiss() }
                }
            }
        }
    }
}

private struct HealthBodyCompositionHistoryList: View {
    let entries: [HealthRecord]
    @Binding var pendingDeletion: HealthRecord?

    var body: some View {
        List {
            if entries.isEmpty {
                Text(LoxisL10n.tr("health.history.no_readings_hint")).foregroundStyle(.secondary)
            }
            ForEach(entries) { record in
                let item = HealthMetric(record.kind)
                Section {
                    if let fat = record.reading("bodyFatPercent") {
                        HStack(spacing: 16) {
                            Image(systemName: "figure.stand").font(.largeTitle).foregroundStyle(.indigo)
                            VStack(alignment: .leading) {
                                Text(fat).font(.title.bold()).monospacedDigit()
                                Text(LoxisL10n.tr("health.trend.fat")).font(.subheadline).foregroundStyle(.secondary)
                            }
                        }
                    }
                    ForEach(HealthRecord.fields.filter { record.values[$0.key] != nil }, id: \.key) { field in
                        if field.key != "bodyFatPercent", let reading = record.reading(field.key) {
                            LabeledContent(LoxisL10n.tr(field.label), value: reading)
                        }
                    }
                    if record.kind == "mfbia" {
                        ForEach([5, 10, 50, 250], id: \.self) { frequency in
                            if let ohms = record.values["impedance\(frequency)KOhm"] {
                                LabeledContent(LoxisL10n.tr("health.field.impedance_at", frequency.formatted()), value: "\(ohms.formatted()) Ω")
                            }
                            if let angle = record.values["impedance\(frequency)KDegrees"] {
                                LabeledContent(LoxisL10n.tr("health.field.phase_at", frequency.formatted()), value: "\(angle.formatted())°")
                            }
                        }
                    }
                } header: {
                    HStack {
                        VStack(alignment: .leading, spacing: 4) {
                            Label(item.title, systemImage: item.icon).foregroundStyle(item.tint)
                            Text(record.date.formatted(date: .abbreviated, time: .shortened))
                        }
                        Spacer()
                        Button(role: .destructive) { pendingDeletion = record } label: {
                            Image(systemName: "trash").frame(minWidth: 44, minHeight: 44)
                        }
                        .buttonStyle(.borderless)
                        .accessibilityLabel(LoxisL10n.tr("health.history.delete_reading_accessibility"))
                    }
                } footer: {
                    if record.quality == "estimated" { Text(LoxisL10n.tr("health.history.estimated")) }
                }
            }
        }
    }
}

private struct HealthHistory: View {
    let records: [HealthRecord]
    let kind: String?
    let onDelete: (String) -> Void
    @State private var filter: HealthHistoryFilter = .all
    @State private var selectedRecord: HealthRecord?
    @State private var selectedGroup: HealthHistoryGroupSelection?
    @State private var pendingDeletion: HealthRecord?

    var body: some View {
        Group {
            if let kind {
                let entries = records.filter { $0.kind == kind || (kind == "bia" && $0.kind == "mfbia") }
                HealthBodyCompositionHistoryList(entries: entries, pendingDeletion: $pendingDeletion)
            } else {
                compactList
            }
        }
        .softTopScrollEdge()
        .confirmHealthDeletion($pendingDeletion, onDelete: onDelete)
        .sheet(item: $selectedGroup) { group in
            HealthHistoryGroupSheet(
                group: group,
                onSelectRecord: { record in selectedRecord = record },
                onDeleteRecord: { record in pendingDeletion = record }
            )
        }
        .sheet(item: $selectedRecord) { record in
            HealthHistoryRecordSheet(record: record, onDelete: { pendingDeletion = record })
        }
        .navigationTitle(kind.map { HealthMetric($0).title } ?? LoxisL10n.tr("health.dashboard.all_measurements"))
    }

    private var compactList: some View {
        let sections = HealthHistoryBuilder.sections(from: records, filter: filter)
        return List {
            Section {
                HealthHistoryFilterStrip(selection: $filter)
                    .listRowInsets(EdgeInsets(top: 4, leading: 0, bottom: 4, trailing: 0))
                    .listRowBackground(Color.clear)
            }
            if sections.isEmpty {
                Text(LoxisL10n.tr("health.history.no_readings_hint"))
                    .foregroundStyle(.secondary)
            }
            ForEach(sections) { section in
                Section(section.title) {
                    ForEach(section.entries) { entry in
                        entryRow(entry)
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
    }

    @ViewBuilder
    private func entryRow(_ entry: HealthHistoryEntry) -> some View {
        switch entry {
        case .dailyTotal(_, let rowKind, let value, let date, let intervals):
            let subtitle = intervals > 1 ? LoxisL10n.tr("health.history.daily_intervals", intervals.formatted()) : LoxisL10n.tr("health.history.daily_total")
            HealthHistoryCompactRow(
                kind: rowKind,
                subtitle: subtitle,
                value: HealthHistoryBuilder.dailyValueText(kind: rowKind, value: value),
                time: date,
                showsChevron: false
            )
        case .dailyGroup(let id, let groupKind, let summaryText, let date, let groupRecords):
            let count = groupRecords.count
            let subtitle = LoxisL10n.tr("health.history.daily_summary", count.formatted())
            Button {
                let title = "\(HealthMetric(groupKind).title) · \(HealthHistoryBuilder.dayTitle(date, calendar: .current))"
                selectedGroup = HealthHistoryGroupSelection(
                    id: id,
                    title: title,
                    subtitle: subtitle,
                    kind: groupKind,
                    records: groupRecords
                )
            } label: {
                HealthHistoryCompactRow(
                    kind: groupKind,
                    subtitle: subtitle,
                    value: summaryText,
                    time: date,
                    showsChevron: true
                )
            }
            .buttonStyle(.plain)
        case .record(let record):
            let value = HealthHistoryBuilder.primaryValueText(for: record)
            let subtitle = record.kind == "ecg" ? record.ecgSignalQualityText :
                (record.kind == "stress" ? StressIndexPresentation(record).caption :
                    (record.quality == "estimated" ? LoxisL10n.tr("health.history.estimated") : nil))
            if record.kind == "ecg" {
                NavigationLink(value: HealthRoute.ecgPreview(id: record.id)) {
                    HealthHistoryCompactRow(kind: record.kind, subtitle: subtitle, value: value, time: record.date, showsChevron: false)
                }
                .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                    Button(role: .destructive) { pendingDeletion = record } label: {
                        Label(LoxisL10n.tr("common.delete"), systemImage: "trash")
                    }
                }
            } else {
                Button { selectedRecord = record } label: {
                    HealthHistoryCompactRow(kind: record.kind, subtitle: subtitle, value: value, time: record.date, showsChevron: true)
                }
                .buttonStyle(.plain)
                .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                    Button(role: .destructive) { pendingDeletion = record } label: {
                        Label(LoxisL10n.tr("common.delete"), systemImage: "trash")
                    }
                }
            }
        }
    }
}

@MainActor
private struct HealthShortcutsGuideSheet: View {
    let version: HealthDashboardSnapshotVersion?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var legacyDecision = false
    @State private var held: [HealthShortcutHeldSample] = []
    @State private var selected: HealthShortcutHeldSample?
    @State private var confirmLegacy = false
    @State private var showResolution = false
    @State private var statusKey: String?
    private let sync = HealthPhoneSync.shared

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text(LoxisL10n.tr("health.receipts.get"))
                    Text(LoxisL10n.tr("health.receipts.write"))
                    Text(LoxisL10n.tr("health.receipts.ack"))
                    if let url = URL(string: "shortcuts://") {
                        Link(LoxisL10n.tr("health.receipts.open"), destination: url)
                    }
                }
                if legacyDecision {
                    Section {
                        Text(LoxisL10n.tr("health.receipts.legacy"))
                        Button(LoxisL10n.tr("health.receipts.continue")) { confirmLegacy = true }
                    }
                }
                let uncertain = held.filter { !$0.isVerifiedRetry }
                let retries = held.filter { $0.isVerifiedRetry }
                if !uncertain.isEmpty {
                    Section {
                        Text(LoxisL10n.tr("health.receipts.inspect"))
                        ForEach(uncertain, id: \.id) { item in
                            Button(describe(item)) {
                                selected = item
                                showResolution = true
                            }
                        }
                    } header: {
                        Text(LoxisL10n.tr("health.receipts.held", uncertain.count))
                    }
                }
                if !retries.isEmpty {
                    Section {
                        Text(LoxisL10n.tr("health.receipts.retryDetail"))
                        ForEach(retries, id: \.id) { item in
                            Text(describe(item))
                                .foregroundStyle(.secondary)
                        }
                    } header: {
                        Text(LoxisL10n.tr("health.receipts.retryCount", retries.count))
                    }
                }
                if let statusKey {
                    Section { Text(LoxisL10n.tr(statusKey)).foregroundStyle(.secondary) }
                }
            }
            .softTopScrollEdge()
            .navigationTitle(LoxisL10n.tr("health.receipts.title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(LoxisL10n.tr("common.done")) { dismiss() } } }
            .confirmationDialog(LoxisL10n.tr("health.receipts.continue"), isPresented: $confirmLegacy, titleVisibility: .visible) {
                Button(LoxisL10n.tr("health.receipts.continue")) {
                    guard let version else { reload(); return }
                    let result = sync.continueFromLegacyShortcutCursor(version: version)
                    reload()
                    if case .some(.success) = result { statusKey = "health.receipts.continued" }
                    else { statusKey = "health.receipts.unavailable" }
                }
                Button(LoxisL10n.tr("common.cancel"), role: .cancel) {}
            } message: { Text(LoxisL10n.tr("health.receipts.legacy")) }
            .confirmationDialog(LoxisL10n.tr("health.receipts.verify"), isPresented: $showResolution,
                                titleVisibility: .visible, presenting: selected) { item in
                Button(LoxisL10n.tr("health.receipts.wasLogged")) { resolve(item, wasLogged: true) }
                Button(LoxisL10n.tr("health.receipts.wasMissing")) { resolve(item, wasLogged: false) }
                Button(LoxisL10n.tr("common.cancel"), role: .cancel) {}
            } message: { item in Text(describe(item) + "\n" + LoxisL10n.tr("health.receipts.inspect")) }
        }
        .onAppear { reload() }
        .onChange(of: version) { _ in clear(); reload() }
        .onChange(of: scenePhase) { phase in
            if phase == .active { reload() } else { clear() }
        }
        .onReceive(NotificationCenter.default.publisher(for: HealthPhoneSync.didChange).receive(on: RunLoop.main)) { _ in reload() }
        .onReceive(NotificationCenter.default.publisher(for: UserDefaults.didChangeNotification).receive(on: RunLoop.main)) { _ in reload() }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
            clear(); dismiss()
        }
        .privacySensitive()
    }

    private func clear() {
        held = []; selected = nil; legacyDecision = false; confirmLegacy = false; showResolution = false; statusKey = nil
    }

    private func reload() {
        guard scenePhase == .active else { clear(); return }
        guard let version, let decision = sync.needsLegacyShortcutDecision(version: version),
              case let .some(.success(items)) = sync.heldShortcutHealthSamples(version: version) else {
            clear(); statusKey = "health.receipts.unavailable"; return
        }
        legacyDecision = decision
        held = items
        if statusKey == "health.receipts.unavailable" { statusKey = nil }
        if let selected, !items.contains(where: { $0.id == selected.id && !$0.isVerifiedRetry }) {
            self.selected = nil; showResolution = false
        }
    }

    private func resolve(_ item: HealthShortcutHeldSample, wasLogged: Bool) {
        guard let version, !item.isVerifiedRetry,
              held.contains(where: { $0.id == item.id && !$0.isVerifiedRetry }) else { reload(); return }
        let result = sync.resolveHeldShortcutHealthSample(item.id, metric: item.metric, wasLogged: wasLogged, version: version)
        reload()
        if case .some(.success) = result {
            statusKey = wasLogged ? "health.receipts.recorded" : "health.receipts.released"
        } else {
            statusKey = "health.receipts.unavailable"
        }
    }

    private func describe(_ item: HealthShortcutHeldSample) -> String {
        let key: String
        switch item.metric {
        case .steps: key = "health.workout.steps"
        case .distance: key = "health.workout.distance"
        case .floors: key = "health.trend.floors"
        case .daylight: key = "health.daylight.title"
        case .heartRate: key = "health.widget.hr"
        case .spo2: key = "health.google.bloodOxygen"
        case .sdnn: key = "health.trend.sdnn"
        case .bodyFatPercent: key = "health.trend.fat"
        case .leanMassKg: key = "health.receipts.mass"
        }
        return "\(LoxisL10n.tr(key)): \(item.value.formatted(.number.precision(.significantDigits(1...15)))) \(item.unit) · \(item.date.formatted(date: .abbreviated, time: .standard))"
    }
}

@MainActor
private struct HealthSharingSettings: View {
    let records: [HealthRecord]
    let storedCount: Int
    let dashboard: HealthDashboardSummary?
    let snapshotVersion: HealthDashboardSnapshotVersion?
    let onGoogleSettings: () -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var syncEnabled = false
    @State private var canSync = false
    @State private var pulling = false
    @State private var lastSync: Date?
    @State private var rawEnabled = false
    @State private var sleepFeaturesEnabled = false
    @State private var includeSleepStages = false
    @State private var retentionDays = HealthPhoneSync.shared.retentionDays
    @State private var pruning = false
    @State private var pruneStatus: String?
    @State private var currentStoredCount = 0
    @State private var confirmSleepExport = false
    @AppStorage(HealthAppleSyncPrefs.autoExportKey) private var autoExportEnabled = false
    @AppStorage(HealthAppleSyncPrefs.lastExportStatusKey) private var lastAppleExportStatus = ""
    @State private var lastAppleExport: Date? = UserDefaults.standard.object(forKey: HealthAppleSyncPrefs.lastExportKey) as? Date
    @State private var showShortcutsGuide = false
    @State private var candidatePeerID: String?
    @State private var capabilitiesRevision: UInt = 0
    @State private var busy = false
    @State private var message: String?
    @State private var settings = HealthPhoneSync.shared.loadSavedSettingsProposal()
    @State private var sendingSettings = false
    @State private var settingsStatus: String?
    @State private var eraseConfirmation = false
    @State private var confirmProfile = false
    @State private var editProfile = false
    @State private var localProfile: HealthUserProfile?
    @State private var importedProfile: HealthUserProfile?
    @State private var editedProfile: HealthUserProfile?
    @State private var profile: HealthUserProfile?
    @State private var profileDescription = ""
    @State private var profilePeerID: String?
    private let sync = HealthPhoneSync.shared

    private var currentCapabilities: WatchCapabilities? {
        let _ = capabilitiesRevision
        if let peer = sync.candidatePeerId { return WatchCapabilitiesStore.load(forPeerID: peer) }
        return WatchCapabilitiesStore.load()
    }

    private var hasInvalidSleepSchedule: Bool {
        settings.sleep == 1 && settings.start >= 0 && settings.start == settings.end
    }

    private func settingToggle(_ path: WritableKeyPath<HealthSettingsProposal, Int>, on: Int = 1) -> Binding<Bool> {
        Binding(get: { settings[keyPath: path] != 0 }, set: { settings[keyPath: path] = $0 ? on : 0 })
    }

    private func updateLink() {
        if let prepared = profilePeerID, prepared != sync.candidatePeerId || !sync.canSync { discardProfile() }
        candidatePeerID = sync.candidatePeerId
        capabilitiesRevision &+= 1
        syncEnabled = sync.isEnabled
        canSync = sync.canSync
        pulling = sync.isSyncing
        lastSync = sync.lastSync
        rawEnabled = sync.rawExportEnabled
        sleepFeaturesEnabled = sync.sleepFeaturesEnabled
    }

    private func loadLocalProfile() {
        Task {
            let loaded = try? await Task.detached(priority: .userInitiated) {
                try HealthPhoneSync.shared.localProfile()
            }.value
            guard !Task.isCancelled else { return }
            localProfile = loaded
        }
    }

    private func formatSex(_ sex: String) -> String {
        switch sex {
        case "male": return LoxisL10n.tr("health.settings.male")
        case "female": return LoxisL10n.tr("health.settings.female")
        case "other": return LoxisL10n.tr("health.settings.sex_other")
        default: return LoxisL10n.tr("health.settings.sex_unspecified")
        }
    }

    private var statusColor: Color {
        if canSync { return .green }
        if syncEnabled { return .orange }
        return .gray
    }

    private var statusText: String {
        if pulling { return LoxisL10n.tr("watch.sync.syncing") }
        if canSync { return LoxisL10n.tr("bridge.connection.bt_connected") }
        if syncEnabled { return LoxisL10n.tr("health.settings.status_disconnected") }
        if candidatePeerID != nil { return LoxisL10n.tr("health.settings.status_ready") }
        return LoxisL10n.tr("bridge.ble.no_connection")
    }

    var body: some View {
        NavigationStack {
            Form {
                if let message {
                    Section {
                        Text(message)
                            .font(.callout)
                            .foregroundStyle(.secondary)
                    }
                }
                watchConnectionSection
                Section {
                    WatchCapabilitiesCard(capabilities: currentCapabilities)
                    if candidatePeerID != nil, canSync, currentCapabilities == nil {
                        Text(LoxisL10n.tr("health.watch.waitingCapabilitiesDetail"))
                            .font(.footnote).foregroundStyle(.secondary)
                        Button(LoxisL10n.tr("health.watch.refreshCapabilities")) {
                            sync.syncNow { _ in Task { @MainActor in updateLink() } }
                        }
                        .disabled(pulling)
                    }
                }
                Section {
                    Button(action: onGoogleSettings) {
                        Label(LoxisL10n.tr("health.import.title"), systemImage: "square.and.arrow.down")
                    }
                    Text(LoxisL10n.tr("health.import.subtitle")).font(.footnote).foregroundStyle(.secondary)
                }
                HealthWidgetSettingsSection()
                automaticMonitoringSection
                bodyProfileSection
                appleHealthSection
                advancedDataSection
            }
            .softTopScrollEdge()
            .navigationTitle(LoxisL10n.tr("health.settings.title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(LoxisL10n.tr("common.done")) { dismiss() } } }
        }
        .onAppear {
            updateLink()
            loadLocalProfile()
        }
        .onReceive(NotificationCenter.default.publisher(for: HealthPhoneSync.didChange)) { _ in updateLink() }
        .onChange(of: settings) { value in
            sync.saveSettingsProposal(value)
            settingsStatus = nil
        }
        .onChange(of: scenePhase) { phase in
            if phase == .background { discardProfile() }
            else if phase == .active {
                updateLink()
                loadLocalProfile()
            }
        }
        .sheet(isPresented: $showShortcutsGuide) {
            HealthShortcutsGuideSheet(version: snapshotVersion)
        }
        .sheet(isPresented: $editProfile, onDismiss: {
            importedProfile = nil
            loadLocalProfile()
            guard let edited = editedProfile else { return }
            editedProfile = nil
            guard let peer = sync.candidatePeerId, peer == candidatePeerID, sync.canSync else {
                message = LoxisL10n.tr("health.settings.watch_disconnected_saved")
                return
            }
            prepareProfile(edited, peer: peer)
        }) {
            HealthProfileEditor(canShare: canSync, imported: importedProfile) { editedProfile = $0 }
        }
        .confirmationDialog(LoxisL10n.tr("health.settings.erase_confirm"), isPresented: $eraseConfirmation) {
            Button(LoxisL10n.tr("health.settings.erase_action"), role: .destructive) {
                _ = sync.setEnabled(false, expectedPeerId: nil)
                syncEnabled = false
                canSync = false
                rawEnabled = false
                sleepFeaturesEnabled = false
                Task {
                    do {
                        try await Task.detached { try HealthPhoneSync.shared.erase() }.value
                        updateLink()
                        loadLocalProfile()
                        dismiss()
                    } catch {
                        message = LoxisL10n.tr("health.settings.erase_failed")
                    }
                }
            }
        }
        .confirmationDialog(LoxisL10n.tr("health.settings.profile_share_confirm"), isPresented: $confirmProfile) {
            Button(LoxisL10n.tr("health.settings.profile_send")) {
                guard let profile, let peer = profilePeerID, sync.isEnabled, sync.candidatePeerId == peer else {
                    discardProfile()
                    message = LoxisL10n.tr("health.settings.profile_watch_changed")
                    return
                }
                busy = true
                sync.sendProfile(profile, expectedPeerId: peer) { delivered in
                    Task { @MainActor in
                        busy = false
                        discardProfile()
                        message = delivered ? LoxisL10n.tr("health.settings.profile_sent") : sync.deliveryFailure
                    }
                }
            }
            Button(LoxisL10n.tr("common.cancel"), role: .cancel) { discardProfile() }
        } message: { Text(profileDescription) }
        .onChange(of: confirmProfile) { visible in if !visible { discardProfile() } }
    }

    private var watchConnectionSection: some View {
        Section {
            Toggle(LoxisL10n.tr("health.settings.watch_sync"), isOn: Binding(get: { syncEnabled }, set: { enabled in
                guard sync.setEnabled(enabled, expectedPeerId: enabled ? candidatePeerID : nil) else {
                    message = LoxisL10n.tr("health.settings.bond_required")
                    return
                }
                updateLink()
            }))
            .disabled(!syncEnabled && candidatePeerID == nil)
            LabeledContent(LoxisL10n.tr("health.settings.status")) {
                HStack(spacing: 6) {
                    Circle()
                        .fill(statusColor)
                        .frame(width: 8, height: 8)
                    Text(statusText)
                        .foregroundStyle(.secondary)
                }
            }
            if let lastSync, canSync {
                LabeledContent(LoxisL10n.tr("health.settings.last_sync")) {
                    Text(lastSync, style: .time)
                        .foregroundStyle(.secondary)
                }
            }
            Button {
                sync.syncNow { ok in
                    Task { @MainActor in
                        updateLink()
                        if !ok && sync.canSync {
                            message = LoxisL10n.tr("health.settings.sync_failed")
                        }
                    }
                }
            } label: {
                HStack {
                    Text(pulling ? LoxisL10n.tr("watch.sync.syncing") : LoxisL10n.tr("watch.sync.now"))
                    Spacer()
                    if pulling { ProgressView().controlSize(.small) }
                }
            }
            .disabled(!canSync || pulling)
        } header: {
            Text(LoxisL10n.tr("health.settings.watch_connection"))
        } footer: {
            Text(LoxisL10n.tr("health.settings.watch_connection_footer"))
        }
    }

    private var automaticMonitoringSection: some View {
        Section {
            if currentCapabilities == nil || currentCapabilities?.supportsVitalKind("heartRate") == true {
            Picker(LoxisL10n.tr("health.feature.heart_rate"), selection: $settings.hr) {
                Text(LoxisL10n.tr("health.settings.hr_10m")).tag("EVERY_10_MIN_STILL")
                Text(LoxisL10n.tr("health.settings.hr_continuous")).tag("CONTINUOUS")
                Text(LoxisL10n.tr("health.settings.manual_only")).tag("MANUAL_ONLY")
            }
            if settings.hr == "CONTINUOUS" {
                Toggle(LoxisL10n.tr("health.settings.high_resting"), isOn: settingToggle(\.high, on: 120))
                if settings.high > 0 {
                    Stepper(LoxisL10n.tr("health.settings.high_alert", settings.high.formatted()), value: $settings.high, in: 100...200)
                }
                Toggle(LoxisL10n.tr("health.settings.low_resting"), isOn: settingToggle(\.low, on: 40))
                if settings.low > 0 {
                    Stepper(LoxisL10n.tr("health.settings.low_alert", settings.low.formatted()), value: $settings.low, in: 30...60)
                }
            }
            }
            if currentCapabilities == nil || currentCapabilities?.supportsMeasure("stress") == true {
            Picker(LoxisL10n.tr("health.settings.stress"), selection: $settings.stress) {
                Text(LoxisL10n.tr("health.feature.stress_auto_hrv")).tag("CONTINUOUS")
                Text(LoxisL10n.tr("health.settings.manual_only")).tag("MANUAL_ONLY")
            }
            Text(LoxisL10n.tr("health.feature.stress_auto_explanation"))
                .font(.caption).foregroundStyle(.secondary)
            }
            Toggle(LoxisL10n.tr("health.settings.sleep_tracking"), isOn: settingToggle(\.sleep))
            if settings.sleep == 1 {
                Picker(LoxisL10n.tr("health.settings.sleep_schedule"), selection: Binding(
                    get: { settings.start >= 0 ? "custom" : "auto" },
                    set: { mode in
                        if mode == "custom" {
                            if settings.start < 0 { settings.start = 23 }
                            if settings.end < 0 { settings.end = 7 }
                        } else {
                            settings.start = -1
                            settings.end = -1
                        }
                    }
                )) {
                    Text(LoxisL10n.tr("health.settings.automatic")).tag("auto")
                    Text(LoxisL10n.tr("health.settings.custom_schedule")).tag("custom")
                }
                if settings.start >= 0 {
                    Stepper(LoxisL10n.tr("health.settings.from_hour", settings.start.formatted()), value: $settings.start, in: 0...23)
                    Stepper(LoxisL10n.tr("health.settings.until_hour", settings.end.formatted()), value: $settings.end, in: 0...23)
                }
            }
            Button { applySettingsToWatch() } label: {
                HStack {
                    Text(sendingSettings ? LoxisL10n.tr("health.settings.applying") : LoxisL10n.tr("health.settings.apply"))
                    Spacer()
                    if sendingSettings { ProgressView().controlSize(.small) }
                }
            }
            .disabled(!canSync || sendingSettings || hasInvalidSleepSchedule)
            if hasInvalidSleepSchedule {
                Text(LoxisL10n.tr("health.settings.invalid_schedule"))
                    .font(.footnote)
                    .foregroundStyle(.red)
            } else if !canSync {
                Text(LoxisL10n.tr("health.settings.saved_local"))
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            } else if let settingsStatus {
                Text(settingsStatus)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            Button(currentCapabilities?.manufacturer.lowercased() == "samsung"
                   ? LoxisL10n.tr("health.settings.reset_samsung")
                   : LoxisL10n.tr("health.google.reset")) {
                var defaults = HealthSettingsProposal()
                defaults.oxygen = settings.oxygen
                defaults.temperature = settings.temperature
                settings = defaults
            }
        } header: {
            Text(LoxisL10n.tr("health.settings.automatic_monitoring"))
        } footer: {
            VStack(alignment: .leading, spacing: 5) {
                Text(LoxisL10n.tr("health.feature.settings_apply"))
                Text(LoxisL10n.tr("health.settings.oxygen_scope"))
                Text(LoxisL10n.tr("health.settings.night_temperature_scope"))
                Text(LoxisL10n.tr("health.settings.legacy_aux_fields"))
            }
        }
    }

    private var bodyProfileSection: some View {
        Section {
            if let localProfile {
                LabeledContent(LoxisL10n.tr("health.settings.current_profile")) {
                    Text(LoxisL10n.tr("health.settings.profile_summary", localProfile.heightCm.formatted(.number.precision(.fractionLength(0...1))), localProfile.weightKg.formatted(.number.precision(.fractionLength(0...1))), localProfile.age.formatted(), formatSex(localProfile.sex)))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.trailing)
                }
            } else {
                LabeledContent(LoxisL10n.tr("health.settings.current_profile"), value: LoxisL10n.tr("health.settings.not_set"))
            }
            Button(LoxisL10n.tr("health.settings.edit_profile")) { editProfile = true }.disabled(busy)
            Button(LoxisL10n.tr("health.settings.import_profile")) { importProfile() }.disabled(busy)
        } header: {
            Text(LoxisL10n.tr("health.settings.body_profile"))
        } footer: {
            Text(LoxisL10n.tr("health.settings.profile_footer"))
        }
    }

    private var appleHealthSection: some View {
        let hasStandardSleep = dashboard?.nights.contains { !$0.hasV2Capture && $0.stageWindows.contains { $0.stage != .unknown } } ?? false
        return Section {
            Toggle(LoxisL10n.tr("health.settings.auto_export"), isOn: Binding(
                get: { autoExportEnabled },
                set: { enabled in
                    autoExportEnabled = enabled
                    sync.autoExportPreferenceChanged()
                    if enabled {
                        enableAutoExport()
                    }
                }
            ))
            .disabled(busy)
            if let lastAppleExport {
                LabeledContent(LoxisL10n.tr("health.settings.last_export")) {
                    Text(lastAppleExport.formatted(date: .abbreviated, time: .shortened))
                        .foregroundStyle(.secondary)
                }
            }
            if !lastAppleExportStatus.isEmpty {
                Text(lastAppleExportStatus)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            Toggle(LoxisL10n.tr("health.settings.include_stages"), isOn: $includeSleepStages)
                .disabled(!hasStandardSleep || busy)
            Button(LoxisL10n.tr("health.settings.export")) {
                if includeSleepStages { confirmSleepExport = true } else { export() }
            }
            .disabled(busy)
            .confirmationDialog(LoxisL10n.tr("health.settings.export_confirm"), isPresented: $confirmSleepExport) {
                Button(LoxisL10n.tr("health.settings.confirm_export")) { export() }
            }
            Button(LoxisL10n.tr("health.receipts.title")) { showShortcutsGuide = true }
        } header: {
            Text(LoxisL10n.tr("health.import.apple"))
        } footer: {
            Text(LoxisL10n.tr("health.receipts.footer"))
        }
    }

    private var advancedDataSection: some View {
        Section {
            Toggle(LoxisL10n.tr("health.settings.receive_v4"), isOn: Binding(get: { sleepFeaturesEnabled }, set: { enabled in
                guard sync.setSleepFeaturesEnabled(enabled, expectedPeerId: enabled ? candidatePeerID : nil) else {
                    message = LoxisL10n.tr("health.settings.watch_changed")
                    updateLink()
                    return
                }
                updateLink()  // The accepted consent change starts a single sync.
            }))
            .disabled(!sleepFeaturesEnabled && (!canSync || pulling))
            if let peer = candidatePeerID {
                LabeledContent(LoxisL10n.tr("health.settings.paired_watch_id"), value: peer).font(.footnote)
            }
            Text(LoxisL10n.tr("health.settings.v4_consent_explanation"))
                .font(.footnote).foregroundStyle(.secondary)
            if rawEnabled || currentCapabilities?.supportsPpgOnDemand == true {
            Toggle(LoxisL10n.tr("health.settings.accept_ppg"), isOn: Binding(get: { rawEnabled }, set: {
                sync.rawExportEnabled = $0
                updateLink()
                if rawEnabled { sync.syncNow() }
            }))
            .disabled(!canSync || pulling)
            }
            Picker(LoxisL10n.tr("health.settings.retention"), selection: Binding(get: { retentionDays }, set: { newValue in
                retentionDays = newValue
                sync.retentionDays = newValue
                pruneStatus = nil
            })) {
                Text(LoxisL10n.tr("health.settings.retention_14")).tag(14)
                Text(LoxisL10n.tr("health.settings.retention_30")).tag(30)
                Text(LoxisL10n.tr("health.settings.retention_90")).tag(90)
                Text(LoxisL10n.tr("health.settings.retention_never")).tag(0)
            }
            LabeledContent(LoxisL10n.tr("health.settings.stored_records"), value: "\((currentStoredCount > 0 || pruneStatus != nil) ? currentStoredCount : storedCount)")
            Button {
                guard !pruning else { return }
                pruning = true
                pruneStatus = nil
                let baseCount = (currentStoredCount > 0 || pruneStatus != nil) ? currentStoredCount : storedCount
                Task.detached(priority: .utility) {
                    let removed = HealthPhoneSync.shared.pruneExpired()
                    await MainActor.run {
                        pruning = false
                        currentStoredCount = max(0, baseCount - removed)
                        if removed == 0 {
                            pruneStatus = LoxisL10n.tr("health.settings.prune_none")
                        } else if removed == 1 {
                            pruneStatus = LoxisL10n.tr("health.settings.prune_one")
                        } else {
                            pruneStatus = LoxisL10n.tr("health.settings.prune_many", removed.formatted())
                        }
                    }
                }
            } label: {
                if pruning {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text(LoxisL10n.tr("health.settings.pruning"))
                    }
                } else {
                    Text(LoxisL10n.tr("health.settings.prune_now"))
                }
            }
            .disabled(pruning || busy)
            if let pruneStatus {
                Text(pruneStatus).font(.footnote).foregroundStyle(.secondary)
            }
            Button(LoxisL10n.tr("health.settings.delete_local"), role: .destructive) { eraseConfirmation = true }.disabled(busy)
        } header: {
            Text(LoxisL10n.tr("health.settings.advanced_data"))
        } footer: {
            Text(LoxisL10n.tr("health.settings.data_footer"))
        }
    }

    private func applySettingsToWatch() {
        guard let peer = sync.candidatePeerId, sync.canSync else {
            updateLink()
            return
        }
        sendingSettings = true
        settingsStatus = nil
        var selection = settings
        if selection.hr != "CONTINUOUS" {
            selection.high = 0
            selection.low = 0
        }
        if selection.sleep == 0 {
            selection.start = -1
            selection.end = -1
        }
        sync.proposeSettings(selection, expectedPeerId: peer) { delivered in
            Task { @MainActor in
                sendingSettings = false
                settingsStatus = delivered ? LoxisL10n.tr("health.settings.sent") : sync.deliveryFailure
            }
        }
    }

    private func enableAutoExport() {
        guard let snapshotVersion, sync.isCurrentDashboardSnapshot(snapshotVersion) else {
            message = LoxisL10n.tr("health.settings.export_snapshot_changed")
            return
        }
        let snapshot = records
        busy = true
        Task {
            var activeKey: HealthAutoExportKey?
            defer {
                busy = false
                if let activeKey { sync.finishAutoExport(activeKey, version: snapshotVersion) }
            }
            let authRequested: @Sendable () -> Bool = {
                UserDefaults.standard.bool(forKey: HealthAppleSyncPrefs.autoExportKey) &&
                    HealthPhoneSync.shared.isCurrentDashboardSnapshot(snapshotVersion)
            }
            do {
                guard authRequested() else { throw HealthKitManager.Failure.staleSnapshot }
                let health = HealthKitManager()
                try await health.requestExportAuthorization(for: snapshot, snapshotVersion: snapshotVersion,
                                                            requiresWatchSync: false, isStillRequested: authRequested)
                guard authRequested() else { throw HealthKitManager.Failure.staleSnapshot }
                let status = try await health.authorizationStatus(includeSleepStages: false, snapshotVersion: snapshotVersion)
                guard authRequested() else { throw HealthKitManager.Failure.staleSnapshot }
                if status.authorizedCount == 0 && status.deniedCount > 0 {
                    let denied = LoxisL10n.tr("health.settings.auto_denied")
                    lastAppleExportStatus = denied
                    message = denied
                    return
                }
                guard sync.canSync, let key = sync.beginAutoExport(snapshotVersion, forcePermissionCheck: true) else {
                    let pendingWatch = LoxisL10n.tr("health.settings.auto_pending_watch")
                    lastAppleExportStatus = pendingWatch
                    message = pendingWatch
                    return
                }
                activeKey = key
                guard !snapshot.isEmpty else {
                    let emptyMsg = LoxisL10n.tr("health.settings.auto_empty")
                    lastAppleExportStatus = emptyMsg
                    message = emptyMsg
                    return
                }
                let stillRequested: @Sendable () -> Bool = {
                    UserDefaults.standard.bool(forKey: HealthAppleSyncPrefs.autoExportKey) &&
                        HealthPhoneSync.shared.autoExportKey(for: snapshotVersion) == key
                }
                guard stillRequested() else { throw HealthKitManager.Failure.staleSnapshot }
                let plan = try await health.automaticAuthorizationPlan(records: snapshot, snapshotVersion: snapshotVersion,
                                                                       isStillRequested: stillRequested)
                guard stillRequested(), let pending = sync.pendingAutoExportIDs(key, version: snapshotVersion,
                        authorizedIDs: plan.authorizedIDs) else { throw HealthKitManager.Failure.staleSnapshot }
                let result: HealthExportReport
                if pending.isEmpty {
                    result = .init(submitted: 0, skipped: 0)
                } else {
                    result = try await health.export(records: snapshot, snapshotVersion: snapshotVersion, requiresWatchSync: true,
                        isStillRequested: stillRequested, onlyIDs: pending, onSaved: { ids in
                            HealthPhoneSync.shared.acknowledgeAutoExport(key, version: snapshotVersion, ids: ids)
                        })
                }
                _ = sync.withCurrentDashboardSnapshot(snapshotVersion, requiresWatchSync: true) {
                    guard stillRequested() else { return }
                    let now = Date()
                    if result.submitted > 0 {
                        UserDefaults.standard.set(now, forKey: HealthAppleSyncPrefs.lastExportKey)
                        lastAppleExport = now
                    }
                    let summary: String
                    if result.permissionBlocked || (result.submitted == 0 && plan.waitingTypeCount > 0) {
                        summary = LoxisL10n.tr("health.feature.auto_sync_enabled_status", LoxisL10n.tr("health.feature.export_write_permission"))
                    } else if result.submitted == 0 {
                        summary = LoxisL10n.tr("health.feature.auto_sync_enabled_status", result.statusSummary)
                    } else {
                        summary = LoxisL10n.tr("health.feature.auto_sync_enabled_status", LoxisL10n.tr("health.feature.export_counts", result.submitted.formatted(), result.skipped.formatted()))
                    }
                    let waiting = plan.waitingTypeCount > 0 ? " · " + LoxisL10n.tr("health.feature.health_permission_waiting", plan.waitingTypeCount.formatted()) : ""
                    lastAppleExportStatus = summary + waiting
                    message = summary + waiting
                }
            } catch HealthKitManager.Failure.staleSnapshot {
                message = LoxisL10n.tr("health.settings.export_snapshot_changed")
            } catch HealthKitManager.Failure.unavailable {
                guard authRequested() else { return }
                UserDefaults.standard.set(false, forKey: HealthAppleSyncPrefs.autoExportKey)
                sync.autoExportPreferenceChanged()
                let err = LoxisL10n.tr("health.receipts.noDirect")
                lastAppleExportStatus = err
                message = err
            } catch HealthKitManager.Failure.cancelled {
                guard authRequested() else { return }
                UserDefaults.standard.set(false, forKey: HealthAppleSyncPrefs.autoExportKey)
                sync.autoExportPreferenceChanged()
                let err = LoxisL10n.tr("health.settings.permission_cancelled")
                lastAppleExportStatus = err
                message = err
            } catch HealthKitManager.Failure.healthKitError(let detail) {
                guard authRequested() else { return }
                UserDefaults.standard.set(false, forKey: HealthAppleSyncPrefs.autoExportKey)
                sync.autoExportPreferenceChanged()
                let err = LoxisL10n.tr("health.feature.health_sync_failed", detail)
                lastAppleExportStatus = err
                message = err
            } catch {
                guard authRequested() else { return }
                let err = LoxisL10n.tr("health.settings.auto_permissions_check", error.localizedDescription)
                lastAppleExportStatus = err
                message = err
            }
        }
    }

    private func export() {
        guard let snapshotVersion, sync.isCurrentDashboardSnapshot(snapshotVersion) else {
            message = LoxisL10n.tr("health.settings.export_snapshot_changed")
            return
        }
        let snapshot = records
        let sleepConsent = includeSleepStages
        let stages = sleepConsent ? (dashboard?.nights.filter { !$0.hasV2Capture }.flatMap(\.stageWindows) ?? []) : []
        busy = true
        Task {
            defer { busy = false }
            do {
                let health = HealthKitManager()
                try await health.requestExportAuthorization(for: snapshot, sleepWindows: stages, includeSleepStages: sleepConsent,
                                                            snapshotVersion: snapshotVersion)
                guard sync.isCurrentDashboardSnapshot(snapshotVersion) else { throw HealthKitManager.Failure.staleSnapshot }
                if snapshot.isEmpty {
                    let status = try await health.authorizationStatus(includeSleepStages: sleepConsent, snapshotVersion: snapshotVersion)
                    guard sync.isCurrentDashboardSnapshot(snapshotVersion) else { return }
                    let summary: String
                    if status.authorizedCount == 0 && status.deniedCount > 0 {
                        summary = LoxisL10n.tr("health.settings.export_denied")
                    } else {
                        summary = LoxisL10n.tr("health.settings.export_permissions_updated")
                    }
                    lastAppleExportStatus = summary
                    message = summary
                    return
                }
                let result = try await health.export(records: snapshot, sleepWindows: stages, includeSleepStages: sleepConsent,
                                                     snapshotVersion: snapshotVersion)
                _ = sync.withCurrentDashboardSnapshot(snapshotVersion) {
                    let now = Date()
                    if result.submitted > 0 {
                        UserDefaults.standard.set(now, forKey: HealthAppleSyncPrefs.lastExportKey)
                        lastAppleExport = now
                    }
                    let summary: String
                    if result.permissionBlocked {
                        summary = LoxisL10n.tr("health.feature.export_write_permission")
                    } else if result.submitted == 0 {
                        summary = result.statusSummary
                    } else {
                        summary = LoxisL10n.tr("health.feature.export_counts", result.submitted.formatted(), result.skipped.formatted()) + " " + LoxisL10n.tr("health.feature.export_no_duplicates")
                    }
                    lastAppleExportStatus = summary
                    message = summary
                }
            } catch HealthKitManager.Failure.staleSnapshot {
                message = LoxisL10n.tr("health.settings.export_snapshot_changed")
            } catch HealthKitManager.Failure.unavailable {
                guard sync.isCurrentDashboardSnapshot(snapshotVersion) else { return }
                let err = LoxisL10n.tr("health.receipts.noDirect")
                lastAppleExportStatus = err
                message = err
            } catch HealthKitManager.Failure.cancelled {
                guard sync.isCurrentDashboardSnapshot(snapshotVersion) else { return }
                let err = LoxisL10n.tr("health.settings.permission_cancelled")
                lastAppleExportStatus = err
                message = err
            } catch HealthKitManager.Failure.healthKitError(let detail) {
                guard sync.isCurrentDashboardSnapshot(snapshotVersion) else { return }
                let err = LoxisL10n.tr("health.settings.export_failed", detail)
                lastAppleExportStatus = err
                message = err
            } catch {
                guard sync.isCurrentDashboardSnapshot(snapshotVersion) else { return }
                let err = LoxisL10n.tr("health.settings.export_incomplete", error.localizedDescription)
                lastAppleExportStatus = err
                message = err
            }
        }
    }

    private func discardProfile() {
        confirmProfile = false
        profile = nil
        profileDescription = ""
        profilePeerID = nil
    }

    private func prepareProfile(_ value: HealthUserProfile, peer: String) {
        profilePeerID = peer
        profile = value
        profileDescription = LoxisL10n.tr("health.settings.connected_watch") + "\n" + LoxisL10n.tr("health.settings.profile_summary", value.heightCm.formatted(), value.weightKg.formatted(), value.age.formatted(), formatSex(value.sex))
        confirmProfile = true
    }

    private func importProfile() {
        busy = true
        Task {
            defer { busy = false }
            do {
                let health = HealthKitManager()
                try await health.requestProfileAuthorization()
                let p = try await health.readProfile()
                guard let h = p.heightCm, let w = p.weightKg, let age = p.age, let sex = p.sex else {
                    message = LoxisL10n.tr("health.settings.incomplete_profile")
                    return
                }
                guard scenePhase != .background else { return }
                let value = HealthUserProfile(heightCm: h, weightKg: w, sex: sex, age: age)
                guard value.valid, ["male", "female"].contains(sex) else {
                    message = LoxisL10n.tr("health.settings.check_profile")
                    return
                }
                importedProfile = value
                editProfile = true
            } catch {
                message = LoxisL10n.tr("health.settings.profile_unavailable")
            }
        }
    }
}

@MainActor
private struct HealthProfileEditor: View {
    let canShare: Bool
    let imported: HealthUserProfile?
    let share: (HealthUserProfile) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var height = 170.0
    @State private var weight = 70.0
    @State private var age = 30
    @State private var sex = ""
    @State private var failed = false
    @State private var loaded = false
    @State private var saving = false

    var body: some View {
        NavigationStack {
            Form {
                Section(LoxisL10n.tr("health.settings.profile_check_values")) {
                    Stepper(LoxisL10n.tr("health.settings.height", height.formatted()), value: $height, in: 40...250, step: 1)
                    Stepper(LoxisL10n.tr("health.settings.weight", weight.formatted()), value: $weight, in: 5...400, step: 0.1)
                    Stepper(LoxisL10n.tr("health.settings.age", age.formatted()), value: $age, in: 1...120)
                    Picker(LoxisL10n.tr("health.settings.sex"), selection: $sex) {
                        Text(LoxisL10n.tr("health.settings.choose")).tag("")
                        Text(LoxisL10n.tr("health.settings.male")).tag("male")
                        Text(LoxisL10n.tr("health.settings.female")).tag("female")
                    }
                }
                Section {
                    Button(LoxisL10n.tr("health.settings.profile_save_local")) { save(send: false) }
                    Button(LoxisL10n.tr("health.settings.profile_save_send")) { save(send: true) }.disabled(!canShare)
                }.disabled(sex.isEmpty || !loaded || saving)
                if failed { Text(LoxisL10n.tr("health.settings.profile_storage_unavailable")) }
            }
            .navigationTitle(LoxisL10n.tr("health.settings.body_profile"))
            .toolbar { Button(LoxisL10n.tr("common.cancel")) { dismiss() } }
            .task {
                do {
                    let p: HealthUserProfile?
                    if let imported {
                        p = imported
                    } else {
                        p = try await Task.detached(priority: .userInitiated) {
                            try HealthPhoneSync.shared.localProfile()
                        }.value
                    }
                    guard !Task.isCancelled else { return }
                    if let p {
                        height = p.heightCm
                        weight = p.weightKg
                        age = p.age
                        sex = p.sex
                    }
                    loaded = true
                } catch {
                    if !Task.isCancelled { failed = true }
                }
            }
        }
    }

    private func save(send: Bool) {
        let value = HealthUserProfile(heightCm: height, weightKg: (weight * 10).rounded()/10, sex: sex, age: age)
        saving = true
        failed = false
        Task {
            defer { saving = false }
            do {
                try await Task.detached(priority: .userInitiated) {
                    try HealthPhoneSync.shared.saveProfile(value)
                }.value
                dismiss()
                if send { share(value) }
            } catch {
                failed = true
            }
        }
    }
}

// All entry points delete the same local record and retain the watch and Apple Health originals.
extension View {
    @MainActor func confirmHealthDeletion(_ pending: Binding<HealthRecord?>, onDelete: @escaping (String) -> Void) -> some View {
        modifier(HealthReadingDeletion(pending: pending, onDelete: onDelete))
    }
}

@MainActor
private struct HealthReadingDeletion: ViewModifier {
    @Binding var pending: HealthRecord?
    let onDelete: (String) -> Void
    @State private var failed = false

    func body(content: Content) -> some View {
        content
            .alert(LoxisL10n.tr("health.history.delete_confirm"), isPresented: Binding(
                get: { pending != nil }, set: { if !$0 { pending = nil } }
            ), presenting: pending) { record in
                Button(LoxisL10n.tr("common.delete"), role: .destructive) {
                    let id = record.id
                    Task {
                        do {
                            try await Task.detached { try HealthPhoneSync.shared.deleteRecord(id: id) }.value
                            onDelete(id)
                        } catch { failed = true }
                    }
                }
                Button(LoxisL10n.tr("common.cancel"), role: .cancel) {}
            } message: { record in
                Text(LoxisL10n.tr("health.history.delete_message", HealthMetric(record.kind).title, record.date.formatted(date: .abbreviated, time: .shortened)))
            }
            .alert(LoxisL10n.tr("health.history.delete_failed"), isPresented: $failed) {
                Button(LoxisL10n.tr("common.ok"), role: .cancel) {}
            } message: { Text(LoxisL10n.tr("health.history.unlock_retry")) }
    }
}

@MainActor
private struct HealthECGLibrary: View {
    // Summaries arrive sorted newest first from the dashboard.
    let records: [HealthRecord]
    let onDelete: (String) -> Void
    @State private var pendingDeletion: HealthRecord?

    var body: some View {
        List {
            if records.isEmpty {
                Text(LoxisL10n.tr("health.history.ecg_empty"))
                    .foregroundStyle(.secondary)
            }
            ForEach(records) { record in
                NavigationLink(value: HealthRoute.ecgPreview(id: record.id)) {
                    HStack(spacing: 12) {
                        Image(systemName: "waveform.path.ecg").foregroundStyle(.pink)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(record.date.formatted(date: .abbreviated, time: .shortened))
                                .font(.headline)
                            let originOrQuality = record.source == "fileImport" ? LoxisL10n.tr("health.import.fileSource") : record.ecgSignalQualityText
                            let details = [originOrQuality, record.reading("bpm"), record.reading("durationSec")].compactMap { $0 }
                            if !details.isEmpty {
                                Text(details.joined(separator: " · ")).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
            .onDelete { offsets in
                guard offsets.count == 1, let index = offsets.first, records.indices.contains(index) else { return }
                pendingDeletion = records[index]
            }
        }
        .confirmHealthDeletion($pendingDeletion, onDelete: onDelete)
        .navigationTitle(LoxisL10n.tr("health.dashboard.ecg_library"))
    }
}
