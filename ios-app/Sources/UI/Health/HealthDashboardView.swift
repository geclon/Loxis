import Foundation
import SwiftUI
import UIKit
import Charts
import Combine

enum HealthRoute: Hashable {
    case sleep
    case allHistory
    case bodyCompositionHistory
    case ecgLibrary
    case ecgPreview(id: String)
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
    @State private var records = [HealthRecord]()  // Headers only; history can still delete individual records.
    @State private var measurements = [HealthRecord]()  // Real ordinary vitals (export/settings, no V2 transport or derived sleep HR).
    @State private var displayVitals = [HealthRecord]()  // Ordinary vitals + display-only overnight sleep HR buckets.
    @State private var visibleHistoryCount = 0
    @State private var stageCache = HealthV2NightCache()
    @State private var loadedAuthorization: UUID?
    @State private var loadedContentRevision: UUID?
    @State private var loadedDay: Date?
    @State private var loadedAt: Date?
    @State private var loadedAllowMarkerless = true
    @State private var snapshotGeneration = UUID()
    @State private var dashboard: HealthDashboardSummary?
    @State private var peer: String?
    @State private var enabled = false
    @State private var syncing = false
    @State private var lastSync: Date?
    @State private var showSettings = false
    @State private var sending = false
    @State private var status: String?
    @State private var failure: String?
    @State private var readInProgress = false
    @State private var needsRead = false
    @State private var lastAutoExportRevision: UUID?
    private let sync = HealthPhoneSync.shared

    private var columns: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 12), count: typeSize.isAccessibilitySize ? 1 : 2)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                connection
                sleep
                todayActivity
                vitals
                actions
                history
                Text("For wellness only. Sleep stages and readiness are estimates, not a diagnosis.")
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
                .accessibilityLabel(syncing ? "Syncing" : "Sync")
                Button { showSettings = true } label: { Image(systemName: "gearshape") }
                    .accessibilityLabel("Health settings")
            }
        }
        .sheet(isPresented: $showSettings) {
            HealthSharingSettings(records: measurements, storedCount: records.count, dashboard: dashboard)
        }
        .navigationDestination(for: HealthRoute.self) { route in
            switch route {
            case .sleep:
                if let dashboard, let night = dashboard.latestNight {
                    HealthSleepDetailView(dashboard: dashboard, night: night)
                } else {
                    Text("No sleep data recorded yet.")
                        .foregroundStyle(.secondary)
                        .navigationTitle("Sleep & Readiness")
                }
            case .allHistory:
                HealthHistory(records: records, kind: nil, onDelete: didDelete)
            case .bodyCompositionHistory:
                HealthHistory(records: records, kind: "bia", onDelete: didDelete)
            case .ecgLibrary:
                HealthECGLibrary(records: records.filter { $0.kind == "ecg" }, onDelete: didDelete)
            case .ecgPreview(let id):
                if let record = records.first(where: { $0.id == id }) {
                    HealthECGPreviewView(summary: record, onDelete: { didDelete(record.id) })
                } else {
                    Text("This recording is no longer available.")
                        .foregroundStyle(.secondary)
                        .navigationTitle("ECG Recording")
                }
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
        .task(id: scenePhase) {
            if scenePhase == .active {
                await refresh()
                await pull(manual: false)
            }
        }
        .onAppear {
            if scenePhase == .active, dashboard == nil, !readInProgress {
                Task { await refresh() }
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willEnterForegroundNotification)) { _ in
            Task { await refresh(); await pull(manual: false) }
        }
        .onReceive(NotificationCenter.default.publisher(for: HealthPhoneSync.didChange)) { _ in
            if !sync.isEnabled { clearSnapshot() }
        }
        .onReceive(NotificationCenter.default.publisher(for: HealthPhoneSync.didChange)
            .debounce(for: .milliseconds(200), scheduler: RunLoop.main)) { _ in
            if scenePhase == .active { Task { await refresh() } }
        }
        .alert("Health", isPresented: Binding(get: { failure != nil }, set: { if !$0 { failure = nil } })) {
            Button("OK") {}
        } message: { Text(failure ?? "") }
    }

    @ViewBuilder private var connection: some View {
        if let peer, !enabled {
            HStack {
                Label { Text("Watch connected") } icon: { WearOSWatchIcon(size: 18) }
                    .font(.subheadline)
                Spacer()
                Button("Enable Watch Sync") {
                    if !sync.setEnabled(true, expectedPeerId: peer) {
                        failure = "Reconnect your bonded watch and try again."
                    }
                    updateLink()
                }.buttonStyle(.borderedProminent).buttonBorderShape(.capsule).font(.subheadline)
            }.healthCard()
        } else {
            HStack(spacing: 7) {
                Circle().fill(enabled ? Color.green : .gray).frame(width: 7, height: 7)
                if !enabled { Text("Connect watch to sync") }
                else if syncing { Text("Watch connected · Syncing…") }
                else { Text("Watch connected") }
            }
            .font(.caption.weight(.medium)).foregroundStyle(.secondary)
            .padding(.horizontal, 12).padding(.vertical, 7)
            .background(Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
            .accessibilityElement(children: .combine)
        }
    }

    @ViewBuilder private var sleep: some View {
        if let dashboard, let night = dashboard.latestNight {
            NavigationLink(value: HealthRoute.sleep) {
                HStack(spacing: 16) {
                    ZStack {
                        Circle().stroke(Color.indigo.opacity(0.12), lineWidth: 6)
                        if let score = dashboard.readiness {
                            Circle().trim(from: 0, to: CGFloat(score) / 100)
                                .stroke(Color.indigo, style: StrokeStyle(lineWidth: 6, lineCap: .round))
                                .rotationEffect(.degrees(-90))
                                .animation(reduceMotion ? nil : .spring(response: 0.55, dampingFraction: 0.82), value: score)
                            Text("\(score)").font(.title2.bold()).monospacedDigit()
                        } else {
                            Image(systemName: "moon.stars.fill").foregroundStyle(.indigo)
                        }
                    }.frame(width: 62, height: 62)
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Sleep & Readiness").font(.headline).foregroundStyle(.primary)
                        let minutes = Int(night.coverageMinutes)
                        Text("\(minutes / 60)h \(minutes % 60)m recorded · \(night.end.formatted(date: .abbreviated, time: .omitted))")
                        if dashboard.readiness == nil || dashboard.readinessIsProvisional {
                            Text("Building baseline · \(min(7, dashboard.baselineNights))/7 nights")
                        }
                    }.font(.caption).foregroundStyle(.secondary)
                    Spacer(minLength: 0)
                    Image(systemName: "chevron.right").foregroundStyle(.tertiary)
                }.healthCard(tint: .indigo)
            }.buttonStyle(HealthCardPressStyle(reduceMotion: reduceMotion))
        } else if readInProgress || loadedContentRevision == nil {
            HStack(spacing: 12) {
                ProgressView()
                Text("Loading Sleep & Readiness…")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            .healthCard(tint: .indigo)
        } else {
            Label("Wear watch overnight for Sleep & Readiness", systemImage: "moon.stars.fill")
                .font(.subheadline).foregroundStyle(.indigo).healthCard(tint: .indigo)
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
            return meters >= 1_000 ? String(format: "%.1f km", meters / 1_000) : "\(Int(meters).formatted()) m"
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
                    Text("Today's Steps").font(.headline).foregroundStyle(.primary)
                    if count > 0, let stepsToday {
                        HStack(alignment: .firstTextBaseline, spacing: 4) {
                            Text(count.formatted(.number.precision(.fractionLength(0)))).font(.title2.bold()).monospacedDigit()
                                .lineLimit(1).minimumScaleFactor(0.75)
                            Text("steps").font(.caption)
                        }
                        Text("Goal \(Int(goal).formatted()) · Updated \(stepsToday.lastDate, style: .relative)")
                            .font(.caption).foregroundStyle(.secondary)
                    } else {
                        Text("0 steps · Walk with watch or enable Activity history")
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
                        activityChip("flame.fill", "\(totalBurn.value.formatted(.number.precision(.fractionLength(0)))) kcal total")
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
    private func didDelete(_ id: String) {
        records.removeAll { $0.id == id }
        measurements.removeAll { $0.id == id }
        dashboard = nil
        stageCache = HealthV2NightCache()
        loadedContentRevision = nil
        snapshotGeneration = UUID()
        Task { await refresh() }
    }

    private var vitals: some View {
        HealthVitalsGridView(
            records: displayVitals,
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
        VStack(alignment: .leading, spacing: 10) {
            Text("Measure on Watch").font(.title3.bold())
            LazyVGrid(columns: columns, spacing: 10) {
                ForEach(["heartRate", "bia", "spo2", "ecg", "skinTemp", "hrv", "breathing", "sweatLoss"], id: \.self) { kind in
                    let item = HealthMetric(kind)
                    Button { sendMeasurement(item) } label: {
                        HStack(spacing: 7) {
                            Image(systemName: item.icon).foregroundStyle(item.tint)
                            Text(kind == "hrv" ? "HRV / Stress" : item.title)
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
                        if kind == "bia" { Button("Multi-frequency BIA") { sendMeasurement(HealthMetric("mfbia")) } }
                        if kind == "hrv" { Button("Stress") { sendMeasurement(HealthMetric("stress")) } }
                    }
                }
            }.disabled(!enabled || sending)
        }
    }

    private var history: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("History").font(.title3.bold())
            VStack(spacing: 0) {
                NavigationLink(value: HealthRoute.allHistory) {
                    historyRow("All Measurements (\(visibleHistoryCount))", "list.bullet.rectangle")
                }
                Divider()
                NavigationLink(value: HealthRoute.bodyCompositionHistory) {
                    historyRow("Body Composition History", "figure.stand")
                }
                Divider()
                NavigationLink(value: HealthRoute.ecgLibrary) {
                    historyRow("ECG Library", "waveform.path.ecg")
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
        lastSync = sync.lastSync
    }

    private func pull(manual: Bool) async {
        guard !Task.isCancelled, scenePhase == .active else { return }
        if manual { loadedContentRevision = nil }
        guard sync.canSync else {
            if manual { await refresh() }
            return
        }
        let ok: Bool = await withCheckedContinuation { continuation in
            sync.syncNow { continuation.resume(returning: $0) }
        }
        if manual && !ok && !Task.isCancelled && sync.canSync { failure = "Sync failed. Check iPhone sync on the watch and try again." }
        await refresh()
    }

    private func sendMeasurement(_ item: HealthMetric) {
        guard let peer, enabled, !sending else { return }
        sending = true
        status = "Opening \(item.title) on watch…"
        sync.requestMeasurement(item.kind, expectedPeerId: peer) { delivered in
            Task { @MainActor in
                sending = false
                if delivered { status = "Sent to watch — tap Start" }
                else { status = nil; failure = sync.deliveryFailure }
            }
        }
    }

    private func refresh() async {
        if readInProgress { needsRead = true; return }
        readInProgress = true
        defer { readInProgress = false }
        repeat {
            needsRead = false
            await loadSnapshot()
        } while needsRead && scenePhase == .active && !Task.isCancelled
    }

    private func clearSnapshot() {
        snapshotGeneration = UUID()
        records = []; measurements = []; displayVitals = []; visibleHistoryCount = 0; dashboard = nil
        stageCache = HealthV2NightCache()
        loadedAuthorization = nil; loadedContentRevision = nil; loadedDay = nil; loadedAt = nil; loadedAllowMarkerless = true
    }

    private func loadSnapshot() async {
        updateLink()
        guard scenePhase == .active, !Task.isCancelled else { return }
        let authorization = sync.dashboardAuthorization
        if !sync.isEnabled { clearSnapshot() }
        let now = Date(), calendar = Calendar.current
        let day = calendar.startOfDay(for: now)
        let recovery = sync.allowMarkerlessRecovery
        let settledSinceLoad = dashboard?.latestNight.map { night in
            guard recovery, night.hasV2Capture, night.stageWindows.isEmpty, let loadedAt else { return false }
            let threshold = night.end.addingTimeInterval(600)
            return loadedAt < threshold && now >= threshold
        } ?? false
        // Connection-status notifications need a light link update, not another disk read and inference.
        if loadedAuthorization == authorization, loadedContentRevision == sync.dashboardContentRevision,
           loadedDay == day, loadedAllowMarkerless == recovery, !settledSinceLoad { return }
        let generation = snapshotGeneration
        let previousCache = stageCache
        let nowMs: Int64? = recovery ? Int64(now.timeIntervalSince1970 * 1000) : nil
        do {
            // Storage, sorting, feature extraction, inference and chart coalescing all run off-main.
            let loaded = try await Task.detached(priority: .utility) {
                let snapshot = try HealthPhoneSync.shared.dashboardSnapshot(now: now, allowMarkerlessRecovery: recovery)
                let headers = snapshot.summaries.sorted { $0.endMs > $1.endMs }
                let ordinary = headers.filter { $0.kind != "sleepEpoch" && $0.kind != "sleepSession" }
                let sleepHR = Self.derivedSleepHeartRateRecords(from: headers, existing: ordinary)
                let vitals = sleepHR.isEmpty ? ordinary : (ordinary + sleepHR).sorted { $0.endMs > $1.endMs }
                let historyCount = HealthHistoryBuilder.sections(from: headers, filter: .all, calendar: calendar).reduce(0) { $0 + $1.entries.count }
                var nextCache = HealthV2NightCache()
                let result = HealthAnalytics.dashboard(records: snapshot.analyticsRecords, now: now, calendar: calendar,
                                                       allowMarkerlessRecovery: recovery) { epochs, markers in
                    nextCache.stages(records: epochs, markers: markers, nowMs: nowMs, reusing: previousCache)
                }
                return (headers, ordinary, vitals, historyCount, result, nextCache, snapshot.contentRevision)
            }.value
            guard !Task.isCancelled, scenePhase == .active else { return }
            guard generation == snapshotGeneration, authorization == sync.dashboardAuthorization else {
                needsRead = true
                return
            }
            let staleRevision = loaded.6 != sync.dashboardContentRevision
            records = loaded.0; measurements = loaded.1; displayVitals = loaded.2; visibleHistoryCount = loaded.3
            dashboard = loaded.4; stageCache = loaded.5
            loadedAuthorization = authorization; loadedContentRevision = loaded.6; loadedDay = day; loadedAt = now
            loadedAllowMarkerless = recovery
            maybeAutoExportToAppleHealth(records: loaded.1, revision: loaded.6)
            if staleRevision { needsRead = true }
        } catch {
            guard !Task.isCancelled, scenePhase == .active, generation == snapshotGeneration,
                  authorization == sync.dashboardAuthorization else { return }
            clearSnapshot()
            failure = "Health storage is unavailable. Unlock your phone and try again."
        }
    }

    /// Display-only 30-minute median HR records derived from measured sleepEpoch rows.
    /// Never persisted, deleted, or exported to Apple Health.
    nonisolated private static func derivedSleepHeartRateRecords(from all: [HealthRecord], existing: [HealthRecord]) -> [HealthRecord] {
        let realTimes = existing.filter { $0.kind == "heartRate" }.map(\.endMs)
        var buckets: [Int64: (bpms: [Double], maxEnd: Int64)] = [:]
        let bucketMs: Int64 = 1_800_000
        let halfWindowMs: Int64 = 900_000
        for row in all where row.kind == "sleepEpoch" {
            guard let bpm = row.values["hrMedianBpm"], bpm.isFinite, (20...250).contains(bpm) else { continue }
            let bucket = (row.startMs / bucketMs) * bucketMs
            if var entry = buckets[bucket] {
                entry.bpms.append(bpm)
                entry.maxEnd = max(entry.maxEnd, row.endMs)
                buckets[bucket] = entry
            } else {
                buckets[bucket] = ([bpm], row.endMs)
            }
        }
        var derived: [HealthRecord] = []
        for (bucket, entry) in buckets {
            let midpoint = bucket + halfWindowMs
            if realTimes.contains(where: { abs($0 - midpoint) <= halfWindowMs }) { continue }
            let sorted = entry.bpms.sorted()
            let mid = sorted.count / 2
            let median = sorted.count.isMultiple(of: 2) ? (sorted[mid - 1] + sorted[mid]) / 2 : sorted[mid]
            derived.append(HealthRecord(
                id: "sleep-hr-\(bucket)",
                kind: "heartRate",
                startMs: bucket,
                endMs: entry.maxEnd,
                values: ["bpm": median],
                source: "sleep",
                quality: "measured"
            ))
        }
        return derived
    }

    private func maybeAutoExportToAppleHealth(records: [HealthRecord], revision: UUID) {
        guard UserDefaults.standard.bool(forKey: HealthAppleSyncPrefs.autoExportKey),
              !records.isEmpty,
              revision != lastAutoExportRevision else { return }
        lastAutoExportRevision = revision
        let snapshot = records
        Task {
            do {
                let health = HealthKitManager()
                let result = try await health.export(records: snapshot, sleepWindows: [], includeSleepStages: false)
                if result.submitted > 0 {
                    UserDefaults.standard.set(Date(), forKey: HealthAppleSyncPrefs.lastExportKey)
                }
                let summary = "Auto-synced \(result.submitted) samples (\(result.skipped) skipped)."
                UserDefaults.standard.set(summary, forKey: HealthAppleSyncPrefs.lastExportStatusKey)
            } catch HealthKitManager.Failure.unavailable {
                UserDefaults.standard.set(
                    "Apple Health unavailable on this build. Use Shortcuts 'Get Latest Loxis Health Data' for sideloaded installs.",
                    forKey: HealthAppleSyncPrefs.lastExportStatusKey
                )
            } catch {
                UserDefaults.standard.set(
                    "Auto-sync failed: \(error.localizedDescription)",
                    forKey: HealthAppleSyncPrefs.lastExportStatusKey
                )
            }
        }
    }

}

private struct HealthCardPressStyle: ButtonStyle {
    let reduceMotion: Bool
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.97 : 1)
            .opacity(configuration.isPressed ? 0.92 : 1)
            .animation(reduceMotion ? nil : .spring(response: 0.24, dampingFraction: 0.8), value: configuration.isPressed)
    }
}

private extension View {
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
        title = info?.1 ?? "Measurement"
        icon = info?.2 ?? "waveform"
        tint = info?.3 ?? .indigo
    }

    private static let catalog: [(String, String, String, Color)] = [
        ("heartRate", "Heart rate", "heart.fill", .red),
        ("bia", "Body composition", "figure.stand", .indigo),
        ("spo2", "Blood oxygen", "lungs.fill", .blue),
        ("skinTemp", "Wrist temp", "thermometer.medium", .orange),
        ("ecg", "ECG", "waveform.path.ecg", .pink),
        ("hrv", "HRV", "waveform", .teal),
        ("stress", "Stress", "waveform", .teal),
        ("breathing", "Breathing", "wind", .mint),
        ("sweatLoss", "Run sweat", "drop.fill", .cyan),
        ("mfbia", "Multi-frequency BIA", "figure.stand", .indigo),
        ("steps", "Steps", "figure.walk", .orange),
        ("distance", "Distance", "map", .orange),
        ("calories", "Calories", "flame.fill", .orange),
        ("floors", "Floors climbed", "stairs", .orange),
        ("sleepState", "Sleep", "bed.double.fill", .indigo),
        ("overnightWindow", "Overnight readings", "moon.fill", .indigo),
        ("sleepEpoch", "V2 sleep interval", "moon.fill", .indigo),
        ("sleepSession", "V2 session boundary", "moon.stars.fill", .indigo),
        ("ppg", "Raw PPG", "waveform", .pink)
    ]
}

private extension HealthRecord {
    var date: Date { Date(timeIntervalSince1970: Double(endMs) / 1000) }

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
        ("steps", "Steps", ""), ("meters", "Distance", "m"), ("floors", "Floors climbed", ""),
        ("kcal", "Calories", "kcal"), ("asleep", "Sleep state", ""), ("frames", "Frames", ""),
        ("hrMinBpm", "Minimum heart rate", "bpm"), ("hrMedianBpm", "Median heart rate", "bpm"),
        ("respiratoryEstimatePerMin", "Breathing rate", "/min"), ("motionVariance", "Motion variance", ""),
        ("skinTempCelsius", "Wrist temperature", "°C"), ("spo2Percent", "Blood oxygen", "%"),
        ("spo2MinPercent", "Minimum blood oxygen", "%"), ("epochs", "Recorded intervals", ""),
        ("accSamples", "Observed motion bins", "")
    ]

    func reading(_ key: String) -> String? {
        guard let value = values[key] else { return nil }
        if key == "asleep" { return value == 1 ? "Asleep" : "Awake" }
        let unit = Self.fields.first { $0.key == key }?.unit ?? ""
        let number = value.formatted(.number.precision(.fractionLength(0...1)))
        return number + (unit.isEmpty || unit == "%" || unit == "°" ? "" : " ") + unit
    }
}

private enum HealthHistoryFilter: String, CaseIterable, Identifiable {
    case all = "All"
    case vitals = "Vitals"
    case body = "Body"
    case activity = "Activity"
    case ecg = "ECG"

    var id: String { rawValue }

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
    case dailyHeartRate(id: String, minBpm: Double, maxBpm: Double, date: Date, records: [HealthRecord])

    var id: String {
        switch self {
        case .record(let record): return record.id
        case .dailyTotal(let id, _, _, _, _): return id
        case .dailyHeartRate(let id, _, _, _, _): return id
        }
    }

    var date: Date {
        switch self {
        case .record(let record): return record.date
        case .dailyTotal(_, _, _, let date, _): return date
        case .dailyHeartRate(_, _, _, let date, _): return date
        }
    }
}

private struct HealthHistoryGroupSelection: Identifiable {
    let id: String
    let title: String
    let kind: String
    let records: [HealthRecord]
}

private struct HealthHistoryDaySection: Identifiable {
    let day: Date
    let title: String
    let entries: [HealthHistoryEntry]
    var id: Date { day }
}

private enum HealthHistoryBuilder {
    static let hiddenKinds: Set<String> = [
        "sleepEpoch", "sleepSession", "overnightWindow", "sleepState", "ppg"
    ]

    static func sections(from records: [HealthRecord], filter: HealthHistoryFilter,
                         calendar: Calendar = .current) -> [HealthHistoryDaySection] {
        let visible = records.filter { !hiddenKinds.contains($0.kind) && filter.matches($0.kind) }
        guard !visible.isEmpty else { return [] }
        let grouped = Dictionary(grouping: visible) { record -> Date in
            let ts: Int64 = HealthVitalCatalog.dailyTotalKinds.contains(record.kind) &&
                !(record.kind == "steps" && record.values["dailyTotal"] != nil)
                ? record.startMs : record.endMs
            return calendar.startOfDay(for: Date(timeIntervalSince1970: Double(ts) / 1000))
        }
        return grouped.keys.sorted(by: >).compactMap { day in
            let dayRecords = grouped[day] ?? []
            var entries: [HealthHistoryEntry] = []
            for kind in ["steps", "calories", "distance", "floors"] {
                let matching = dayRecords.filter { $0.kind == kind }
                guard !matching.isEmpty,
                      let total = HealthVitalCatalog.todayTotal(for: kind, in: matching, now: day, calendar: calendar) else { continue }
                let dayMs = Int64(day.timeIntervalSince1970 * 1000)
                entries.append(.dailyTotal(id: "daily-\(kind)-\(dayMs)", kind: kind, value: total.value,
                                           date: total.lastDate, intervals: matching.count))
            }
            for record in dayRecords where !HealthVitalCatalog.dailyTotalKinds.contains(record.kind) {
                if filter == .all && record.kind == "heartRate" { continue }
                entries.append(.record(record))
            }
            if filter == .all {
                let hrRecords = dayRecords.filter { $0.kind == "heartRate" }.sorted { $0.endMs > $1.endMs }
                let bpms = hrRecords.compactMap { $0.values["bpm"] }.filter(\.isFinite)
                if let latest = hrRecords.first, let minBpm = bpms.min(), let maxBpm = bpms.max() {
                    let dayMs = Int64(day.timeIntervalSince1970 * 1000)
                    entries.append(.dailyHeartRate(id: "daily-hr-\(dayMs)", minBpm: minBpm, maxBpm: maxBpm,
                                                   date: latest.date, records: hrRecords))
                } else {
                    for record in hrRecords { entries.append(.record(record)) }
                }
            }
            entries.sort { $0.date > $1.date }
            guard !entries.isEmpty else { return nil }
            return HealthHistoryDaySection(day: day, title: dayTitle(day, calendar: calendar), entries: entries)
        }
    }

    static func dayTitle(_ day: Date, calendar: Calendar) -> String {
        if calendar.isDateInToday(day) { return "Today" }
        if calendar.isDateInYesterday(day) { return "Yesterday" }
        return day.formatted(date: .abbreviated, time: .omitted)
    }

    static func dailyValueText(kind: String, value: Double) -> String {
        switch kind {
        case "steps": return "\(Int(value.rounded()).formatted()) steps"
        case "calories": return "\(Int(value.rounded()).formatted()) kcal"
        case "distance":
            return value >= 1000
                ? String(format: "%.2f km", value / 1000)
                : "\(Int(value.rounded()).formatted()) m"
        case "floors": return "\(Int(value.rounded()).formatted()) floors"
        default: return value.formatted(.number.precision(.fractionLength(0...1)))
        }
    }

    static func heartRateRangeText(minBpm: Double, maxBpm: Double) -> String {
        let lo = Int(minBpm.rounded())
        let hi = Int(maxBpm.rounded())
        return lo == hi ? "\(lo) bpm" : "\(lo)–\(hi) bpm"
    }

    static func primaryValueText(for record: HealthRecord) -> String? {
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
                        Text(item.rawValue)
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
                ForEach(group.records) { record in
                    Button {
                        dismiss()
                        onSelectRecord(record)
                    } label: {
                        HealthHistoryCompactRow(
                            kind: record.kind,
                            subtitle: record.quality == "estimated" ? "Estimated" : nil,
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
                            Label("Delete", systemImage: "trash")
                        }
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle(group.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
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
                    LabeledContent("Metric", value: item.title)
                    LabeledContent("Recorded", value: record.date.formatted(date: .abbreviated, time: .shortened))
                    if record.quality == "estimated" {
                        LabeledContent("Quality", value: "Estimated")
                    }
                }
                let detailRows = HealthRecord.fields.filter { record.values[$0.key] != nil }
                if !detailRows.isEmpty || record.kind == "mfbia" {
                    Section("Values") {
                        ForEach(detailRows, id: \.key) { field in
                            if let reading = record.reading(field.key) {
                                LabeledContent(field.label, value: reading)
                            }
                        }
                        if record.kind == "mfbia" {
                            ForEach([5, 10, 50, 250], id: \.self) { frequency in
                                if let ohms = record.values["impedance\(frequency)KOhm"] {
                                    LabeledContent("Impedance at \(frequency) kHz", value: "\(ohms.formatted()) Ω")
                                }
                                if let angle = record.values["impedance\(frequency)KDegrees"] {
                                    LabeledContent("Phase at \(frequency) kHz", value: "\(angle.formatted())°")
                                }
                            }
                        }
                    }
                }
                Section {
                    Button("Delete Reading", role: .destructive) {
                        dismiss()
                        onDelete()
                    }
                }
            }
            .navigationTitle(item.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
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
                Text("No readings yet. Take a measurement on your watch to see it here.").foregroundStyle(.secondary)
            }
            ForEach(entries) { record in
                let item = HealthMetric(record.kind)
                Section {
                    if let fat = record.reading("bodyFatPercent") {
                        HStack(spacing: 16) {
                            Image(systemName: "figure.stand").font(.largeTitle).foregroundStyle(.indigo)
                            VStack(alignment: .leading) {
                                Text(fat).font(.title.bold()).monospacedDigit()
                                Text("Body fat").font(.subheadline).foregroundStyle(.secondary)
                            }
                        }
                    }
                    ForEach(HealthRecord.fields.filter { record.values[$0.key] != nil }, id: \.key) { field in
                        if field.key != "bodyFatPercent", let reading = record.reading(field.key) {
                            LabeledContent(field.label, value: reading)
                        }
                    }
                    if record.kind == "mfbia" {
                        ForEach([5, 10, 50, 250], id: \.self) { frequency in
                            if let ohms = record.values["impedance\(frequency)KOhm"] {
                                LabeledContent("Impedance at \(frequency) kHz", value: "\(ohms.formatted()) Ω")
                            }
                            if let angle = record.values["impedance\(frequency)KDegrees"] {
                                LabeledContent("Phase at \(frequency) kHz", value: "\(angle.formatted())°")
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
                        .accessibilityLabel("Delete this reading")
                    }
                } footer: {
                    if record.quality == "estimated" { Text("Estimated") }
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
        .navigationTitle(kind.map { HealthMetric($0).title } ?? "All Measurements")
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
                Text("No readings yet. Take a measurement on your watch to see it here.")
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
            let subtitle = intervals > 1 ? "Daily total · \(intervals) intervals" : "Daily total"
            HealthHistoryCompactRow(
                kind: rowKind,
                subtitle: subtitle,
                value: HealthHistoryBuilder.dailyValueText(kind: rowKind, value: value),
                time: date,
                showsChevron: false
            )
        case .dailyHeartRate(let id, let minBpm, let maxBpm, let date, let hrRecords):
            let count = hrRecords.count
            let subtitle = count == 1 ? "1 reading" : "Daily range · \(count) readings"
            Button {
                let title = "Heart rate · \(HealthHistoryBuilder.dayTitle(date, calendar: .current))"
                selectedGroup = HealthHistoryGroupSelection(id: id, title: title, kind: "heartRate", records: hrRecords)
            } label: {
                HealthHistoryCompactRow(
                    kind: "heartRate",
                    subtitle: subtitle,
                    value: HealthHistoryBuilder.heartRateRangeText(minBpm: minBpm, maxBpm: maxBpm),
                    time: date,
                    showsChevron: true
                )
            }
            .buttonStyle(.plain)
        case .record(let record):
            let value = HealthHistoryBuilder.primaryValueText(for: record)
            let subtitle = record.quality == "estimated" ? "Estimated" : nil
            if record.kind == "ecg" {
                NavigationLink(value: HealthRoute.ecgPreview(id: record.id)) {
                    HealthHistoryCompactRow(kind: record.kind, subtitle: subtitle, value: value, time: record.date, showsChevron: false)
                }
                .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                    Button(role: .destructive) { pendingDeletion = record } label: {
                        Label("Delete", systemImage: "trash")
                    }
                }
            } else {
                Button { selectedRecord = record } label: {
                    HealthHistoryCompactRow(kind: record.kind, subtitle: subtitle, value: value, time: record.date, showsChevron: true)
                }
                .buttonStyle(.plain)
                .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                    Button(role: .destructive) { pendingDeletion = record } label: {
                        Label("Delete", systemImage: "trash")
                    }
                }
            }
        }
    }
}

@MainActor
private struct HealthSharingSettings: View {
    let records: [HealthRecord]
    let storedCount: Int
    let dashboard: HealthDashboardSummary?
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
    @State private var candidatePeerID: String?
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

    private var hasInvalidSleepSchedule: Bool {
        settings.sleep == 1 && settings.start >= 0 && settings.start == settings.end
    }

    private func settingToggle(_ path: WritableKeyPath<HealthSettingsProposal, Int>, on: Int = 1) -> Binding<Bool> {
        Binding(get: { settings[keyPath: path] != 0 }, set: { settings[keyPath: path] = $0 ? on : 0 })
    }

    private func updateLink() {
        if let prepared = profilePeerID, prepared != sync.candidatePeerId || !sync.canSync { discardProfile() }
        candidatePeerID = sync.candidatePeerId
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
        case "male": return "Male"
        case "female": return "Female"
        case "other": return "Other"
        default: return "Not specified"
        }
    }

    private var statusColor: Color {
        if canSync { return .green }
        if syncEnabled { return .orange }
        return .gray
    }

    private var statusText: String {
        if pulling { return "Syncing…" }
        if canSync { return "Connected" }
        if syncEnabled { return "Disconnected" }
        if candidatePeerID != nil { return "Ready to enable" }
        return "Not connected"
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
                automaticMonitoringSection
                bodyProfileSection
                appleHealthSection
                advancedDataSection
            }
            .softTopScrollEdge()
            .navigationTitle("Health Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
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
        .sheet(isPresented: $editProfile, onDismiss: {
            importedProfile = nil
            loadLocalProfile()
            guard let edited = editedProfile else { return }
            editedProfile = nil
            guard let peer = sync.candidatePeerId, peer == candidatePeerID, sync.canSync else {
                message = "Watch disconnected. Your profile is saved locally."
                return
            }
            prepareProfile(edited, peer: peer)
        }) {
            HealthProfileEditor(canShare: canSync, imported: importedProfile) { editedProfile = $0 }
        }
        .confirmationDialog("Stop receiving and erase local records?", isPresented: $eraseConfirmation) {
            Button("Stop sync and delete", role: .destructive) {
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
                        message = "Local deletion could not be completed. Try again after unlocking the phone."
                    }
                }
            }
        }
        .confirmationDialog("Share this profile with your watch?", isPresented: $confirmProfile) {
            Button("Send profile") {
                guard let profile, let peer = profilePeerID, sync.isEnabled, sync.candidatePeerId == peer else {
                    discardProfile()
                    message = "The watch changed or disconnected. Nothing was shared."
                    return
                }
                busy = true
                sync.sendProfile(profile, expectedPeerId: peer) { delivered in
                    Task { @MainActor in
                        busy = false
                        discardProfile()
                        message = delivered ? "Profile sent to your watch." : sync.deliveryFailure
                    }
                }
            }
            Button("Cancel", role: .cancel) { discardProfile() }
        } message: { Text(profileDescription) }
        .onChange(of: confirmProfile) { visible in if !visible { discardProfile() } }
    }

    private var watchConnectionSection: some View {
        Section {
            Toggle("Watch Sync", isOn: Binding(get: { syncEnabled }, set: { enabled in
                guard sync.setEnabled(enabled, expectedPeerId: enabled ? candidatePeerID : nil) else {
                    message = "Connect your bonded watch to enable sync."
                    return
                }
                updateLink()
            }))
            .disabled(!syncEnabled && candidatePeerID == nil)
            LabeledContent("Status") {
                HStack(spacing: 6) {
                    Circle()
                        .fill(statusColor)
                        .frame(width: 8, height: 8)
                    Text(statusText)
                        .foregroundStyle(.secondary)
                }
            }
            if let lastSync, canSync {
                LabeledContent("Last Sync") {
                    Text(lastSync, style: .time)
                        .foregroundStyle(.secondary)
                }
            }
            Button {
                sync.syncNow { ok in
                    Task { @MainActor in
                        updateLink()
                        if !ok && sync.canSync {
                            message = "Sync failed. Check iPhone sync on the watch and try again."
                        }
                    }
                }
            } label: {
                HStack {
                    Text(pulling ? "Syncing…" : "Sync Now")
                    Spacer()
                    if pulling { ProgressView().controlSize(.small) }
                }
            }
            .disabled(!canSync || pulling)
        } header: {
            Text("Watch Connection")
        } footer: {
            Text("Enable iPhone sync on your watch too so measurements transfer automatically.")
        }
    }

    private var automaticMonitoringSection: some View {
        Section {
            Picker("Heart Rate", selection: $settings.hr) {
                Text("Every 10 mins while still").tag("EVERY_10_MIN_STILL")
                Text("Continuously").tag("CONTINUOUS")
                Text("Manual only").tag("MANUAL_ONLY")
            }
            if settings.hr == "CONTINUOUS" {
                Toggle("High resting alert", isOn: settingToggle(\.high, on: 120))
                if settings.high > 0 {
                    Stepper("High alert: \(settings.high) bpm", value: $settings.high, in: 100...200)
                }
                Toggle("Low resting alert", isOn: settingToggle(\.low, on: 40))
                if settings.low > 0 {
                    Stepper("Low alert: \(settings.low) bpm", value: $settings.low, in: 30...60)
                }
            }
            Picker("Stress", selection: $settings.stress) {
                Text("Continuously").tag("CONTINUOUS")
                Text("Manual only").tag("MANUAL_ONLY")
            }
            Toggle("Sleep Tracking", isOn: settingToggle(\.sleep))
            if settings.sleep == 1 {
                Picker("Sleep Schedule", selection: Binding(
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
                    Text("Automatic").tag("auto")
                    Text("Custom Schedule").tag("custom")
                }
                if settings.start >= 0 {
                    Stepper("From \(settings.start):00", value: $settings.start, in: 0...23)
                    Stepper("Until \(settings.end):00", value: $settings.end, in: 0...23)
                }
                Toggle("Blood oxygen during sleep", isOn: settingToggle(\.oxygen))
                Toggle("Skin temperature during sleep", isOn: settingToggle(\.temperature))
            }
            Button { applySettingsToWatch() } label: {
                HStack {
                    Text(sendingSettings ? "Applying to Watch…" : "Apply to Watch")
                    Spacer()
                    if sendingSettings { ProgressView().controlSize(.small) }
                }
            }
            .disabled(!canSync || sendingSettings || hasInvalidSleepSchedule)
            if hasInvalidSleepSchedule {
                Text("Sleep schedule start and end hours must be different.")
                    .font(.footnote)
                    .foregroundStyle(.red)
            } else if !canSync {
                Text("Saved on iPhone — connect watch to apply.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            } else if let settingsStatus {
                Text(settingsStatus)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            Button("Reset to Samsung Health Defaults") {
                settings = HealthSettingsProposal()
            }
        } header: {
            Text("Automatic Monitoring")
        } footer: {
            Text("Changes save on this iPhone right away. Applying sends all monitoring preferences above to your watch.")
        }
    }

    private var bodyProfileSection: some View {
        Section {
            if let localProfile {
                LabeledContent("Current Profile") {
                    Text("\(localProfile.heightCm.formatted(.number.precision(.fractionLength(0...1)))) cm · \(localProfile.weightKg.formatted(.number.precision(.fractionLength(0...1)))) kg · Age \(localProfile.age) · \(formatSex(localProfile.sex))")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.trailing)
                }
            } else {
                LabeledContent("Current Profile", value: "Not set")
            }
            Button("Edit Body Profile") { editProfile = true }.disabled(busy)
            Button("Import from Apple Health") { importProfile() }.disabled(busy)
        } header: {
            Text("Body Profile")
        } footer: {
            Text("Used on your watch for Body Composition estimates.")
        }
    }

    private var appleHealthSection: some View {
        let hasStandardSleep = dashboard?.nights.contains { !$0.hasV2Capture && $0.stageWindows.contains { $0.stage != .unknown } } ?? false
        return Section {
            Toggle("Auto-sync to Apple Health", isOn: Binding(
                get: { autoExportEnabled },
                set: { enabled in
                    autoExportEnabled = enabled
                    if enabled {
                        enableAutoExport()
                    }
                }
            ))
            .disabled(busy)
            if let lastAppleExport {
                LabeledContent("Last synced") {
                    Text(lastAppleExport.formatted(date: .abbreviated, time: .shortened))
                        .foregroundStyle(.secondary)
                }
            }
            if !lastAppleExportStatus.isEmpty {
                Text(lastAppleExportStatus)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            Toggle("Include standard sleep stage estimates", isOn: $includeSleepStages)
                .disabled(!hasStandardSleep)
            Button("Export to Apple Health") {
                if includeSleepStages { confirmSleepExport = true } else { export() }
            }
            .disabled(records.isEmpty || busy)
            .confirmationDialog("Export estimated sleep stages?", isPresented: $confirmSleepExport) {
                Button("Confirm export") { export() }
            }
            LabeledContent("Shortcuts automation") {
                Text("Available")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        } header: {
            Text("Apple Health")
        } footer: {
            Text("Auto-sync exports eligible vitals whenever new watch data arrives (never duplicated). In Apple Shortcuts, use “Sync Health to Apple Health” for direct export, or “Get Latest Loxis Health Data” with “Log Health Sample” on sideloaded builds without HealthKit access. V2 sleep estimates, beat intervals, and readiness stay in Loxis.")
        }
    }

    private var advancedDataSection: some View {
        Section {
            Toggle("Receive V2 sleep features", isOn: Binding(get: { sleepFeaturesEnabled }, set: { enabled in
                guard sync.setSleepFeaturesEnabled(enabled, expectedPeerId: enabled ? candidatePeerID : nil) else {
                    message = "The watch changed or disconnected. Reconnect it and try again."
                    updateLink()
                    return
                }
                updateLink()  // The accepted consent change starts a single sync.
            }))
            .disabled(!sleepFeaturesEnabled && (!canSync || pulling))
            if let peer = candidatePeerID {
                LabeledContent("Paired watch ID", value: peer).font(.footnote)
            }
            Text("Allows this iPhone to receive overnight motion summaries and timed beat intervals from your paired watch. Enable V2 capture on the watch separately. It requires public motion and heartbeat sensors; not every Wear OS or Galaxy Watch exposes them. Turning this off stops new transfers, not existing storage.")
                .font(.footnote).foregroundStyle(.secondary)
            Toggle("Accept raw PPG", isOn: Binding(get: { rawEnabled }, set: {
                sync.rawExportEnabled = $0
                updateLink()
                if rawEnabled { sync.syncNow() }
            }))
            .disabled(!canSync || pulling)
            Picker("Auto-delete old data", selection: Binding(get: { retentionDays }, set: { newValue in
                retentionDays = newValue
                sync.retentionDays = newValue
                pruneStatus = nil
            })) {
                Text("14 days").tag(14)
                Text("30 days").tag(30)
                Text("90 days").tag(90)
                Text("Never").tag(0)
            }
            LabeledContent("Stored records", value: "\((currentStoredCount > 0 || pruneStatus != nil) ? currentStoredCount : storedCount)")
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
                            pruneStatus = "No old records to remove."
                        } else if removed == 1 {
                            pruneStatus = "Removed 1 old record."
                        } else {
                            pruneStatus = "Removed \(removed) old records."
                        }
                    }
                }
            } label: {
                if pruning {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text("Cleaning up…")
                    }
                } else {
                    Text("Clean Up Old Data Now")
                }
            }
            .disabled(pruning || busy)
            if let pruneStatus {
                Text(pruneStatus).font(.footnote).foregroundStyle(.secondary)
            }
            Button("Delete Local Data", role: .destructive) { eraseConfirmation = true }.disabled(busy)
        } header: {
            Text("Advanced & Data")
        } footer: {
            Text("Raw PPG requires separate recording and sharing permissions on the watch. Deleting turns off sync and erases this iPhone’s records and body profile without changing watch or Apple Health data.")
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
                settingsStatus = delivered ? "Settings sent to your watch." : sync.deliveryFailure
            }
        }
    }

    private func enableAutoExport() {
        let snapshot = records
        busy = true
        Task {
            defer { busy = false }
            do {
                let health = HealthKitManager()
                try await health.requestExportAuthorization(for: snapshot, sleepWindows: [], includeSleepStages: false)
                guard !snapshot.isEmpty else {
                    message = "Auto-sync enabled. New watch data will export to Apple Health automatically."
                    return
                }
                let result = try await health.export(records: snapshot, sleepWindows: [], includeSleepStages: false)
                let now = Date()
                if result.submitted > 0 {
                    UserDefaults.standard.set(now, forKey: HealthAppleSyncPrefs.lastExportKey)
                    lastAppleExport = now
                }
                let summary = "Auto-sync enabled · \(result.submitted) submitted to Apple Health; \(result.skipped) skipped."
                lastAppleExportStatus = summary
                message = summary
            } catch {
                let err = "Check Apple Health permissions to finish enabling auto-sync."
                lastAppleExportStatus = err
                message = err
            }
        }
    }

    private func export() {
        let snapshot = records
        let sleepConsent = includeSleepStages
        let stages = sleepConsent ? (dashboard?.nights.filter { !$0.hasV2Capture }.flatMap(\.stageWindows) ?? []) : []
        busy = true
        Task {
            defer { busy = false }
            do {
                let health = HealthKitManager()
                try await health.requestExportAuthorization(for: snapshot, sleepWindows: stages, includeSleepStages: sleepConsent)
                let result = try await health.export(records: snapshot, sleepWindows: stages, includeSleepStages: sleepConsent)
                let now = Date()
                if result.submitted > 0 {
                    UserDefaults.standard.set(now, forKey: HealthAppleSyncPrefs.lastExportKey)
                    lastAppleExport = now
                }
                let summary = "\(result.submitted) submitted to Apple Health; \(result.skipped) skipped. Previously exported records are not duplicated."
                lastAppleExportStatus = summary
                message = summary
            } catch {
                let err = "Apple Health export was not completed. Check Health permissions and whether this signed app has HealthKit access."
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
        profileDescription = "Connected watch\n\(value.heightCm.formatted()) cm · \(value.weightKg.formatted()) kg · \(formatSex(value.sex)) · Age \(value.age)"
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
                    message = "A complete profile is unavailable. Nothing was shared."
                    return
                }
                guard scenePhase != .background else { return }
                let value = HealthUserProfile(heightCm: h, weightKg: w, sex: sex, age: age)
                guard value.valid, ["male", "female"].contains(sex) else {
                    message = "Check your Apple Health profile or enter your details manually."
                    return
                }
                importedProfile = value
                editProfile = true
            } catch {
                message = "Profile access is unavailable. Nothing was shared."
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
                Section("Check all values") {
                    Stepper("Height \(height.formatted()) cm", value: $height, in: 40...250, step: 1)
                    Stepper("Weight \(weight.formatted()) kg", value: $weight, in: 5...400, step: 0.1)
                    Stepper("Age \(age)", value: $age, in: 1...120)
                    Picker("Sex", selection: $sex) {
                        Text("Choose").tag("")
                        Text("Male").tag("male")
                        Text("Female").tag("female")
                    }
                }
                Section {
                    Button("Save on iPhone") { save(send: false) }
                    Button("Save and send to watch…") { save(send: true) }.disabled(!canShare)
                }.disabled(sex.isEmpty || !loaded || saving)
                if failed { Text("Profile storage unavailable. Unlock the phone and retry.") }
            }
            .navigationTitle("Body profile")
            .toolbar { Button("Cancel") { dismiss() } }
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
            .alert("Delete this reading?", isPresented: Binding(
                get: { pending != nil }, set: { if !$0 { pending = nil } }
            ), presenting: pending) { record in
                Button("Delete", role: .destructive) {
                    let id = record.id
                    Task {
                        do {
                            try await Task.detached { try HealthPhoneSync.shared.deleteRecord(id: id) }.value
                            onDelete(id)
                        } catch { failed = true }
                    }
                }
                Button("Cancel", role: .cancel) {}
            } message: { record in
                Text("\(HealthMetric(record.kind).title) · \(record.date.formatted(date: .abbreviated, time: .shortened)). This removes the reading from Loxis on this iPhone, not from the watch or Apple Health.")
            }
            .alert("Could not delete the reading", isPresented: $failed) {
                Button("OK", role: .cancel) {}
            } message: { Text("Unlock your iPhone and try again.") }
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
                Text("No ECG traces received. Request ECG and follow the positioning instructions on your watch.")
                    .foregroundStyle(.secondary)
            }
            ForEach(records) { record in
                NavigationLink(value: HealthRoute.ecgPreview(id: record.id)) {
                    HStack(spacing: 12) {
                        Image(systemName: "waveform.path.ecg").foregroundStyle(.pink)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(record.date.formatted(date: .abbreviated, time: .shortened))
                                .font(.headline)
                            let details = [record.reading("bpm"), record.reading("durationSec")].compactMap { $0 }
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
        .navigationTitle("ECG Library")
    }
}
