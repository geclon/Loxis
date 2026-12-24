import Foundation
import SwiftUI
import Charts
import CoreTransferable
import UniformTypeIdentifiers

@MainActor
struct HealthDashboardView: View {
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var records = [HealthRecord]()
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
    private let sync = HealthPhoneSync.shared

    private var columns: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 12), count: typeSize.isAccessibilitySize ? 1 : 2)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                connection
                sleep
                vitals
                actions
                history
                Text("For wellness only. Sleep stages and readiness are estimates, not a diagnosis.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            .padding(.horizontal).padding(.vertical, 12)
        }
        .background(Color(uiColor: .systemGroupedBackground))
        .navigationTitle("Health")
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
            HealthSharingSettings(records: records, dashboard: dashboard)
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
        .task { await refresh(); await pull(manual: false) }
        .onChange(of: scenePhase) { phase in
            if phase == .active { Task { await refresh(); await pull(manual: false) } }
        }
        .onReceive(NotificationCenter.default.publisher(for: HealthPhoneSync.didChange)) { _ in
            updateLink()
            if scenePhase == .active { Task { await refresh() } }
        }
        .alert("Health", isPresented: Binding(get: { failure != nil }, set: { if !$0 { failure = nil } })) {
            Button("OK") {}
        } message: { Text(failure ?? "") }
    }

    @ViewBuilder private var connection: some View {
        if let peer, !enabled {
            HStack {
                Label("Watch connected", systemImage: "applewatch").font(.subheadline)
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
                else if let lastSync { Text("Watch connected · Synced \(lastSync, style: .time)") }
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
            NavigationLink {
                HealthSleepDetails(dashboard: dashboard, night: night)
            } label: {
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
        } else {
            Label("Wear watch overnight for Sleep & Readiness", systemImage: "moon.stars.fill")
                .font(.subheadline).foregroundStyle(.indigo).healthCard(tint: .indigo)
        }
    }

    private var vitals: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Latest vitals").font(.title3.bold())
            LazyVGrid(columns: columns, spacing: 12) {
                vital("heartRate", "bpm")
                vital("bia", "bodyFatPercent")
                vital("spo2", "percent")
                if !records.contains(where: { $0.kind == "skinTemp" }) && records.contains(where: { $0.kind == "ecg" }) {
                    vital("ecg", "durationSec")
                } else {
                    vital("skinTemp", "celsius")
                }
            }
        }
    }

    private func vital(_ kind: String, _ key: String) -> some View {
        let item = HealthMetric(kind)
        let latest = records.first { $0.kind == kind && $0.values[key] != nil }
        return NavigationLink {
            if kind == "ecg" { HealthECGLibrary(records: records.filter { $0.kind == kind }) }
            else { HealthHistory(records: records, kind: kind) }
        } label: {
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Image(systemName: item.icon).foregroundStyle(item.tint)
                        .frame(width: 30, height: 30).background(item.tint.opacity(0.12), in: Circle())
                    Spacer()
                    Image(systemName: "chevron.right").font(.caption2.bold()).foregroundStyle(.tertiary)
                }
                Text(item.title).font(.subheadline.weight(.semibold))
                HStack(alignment: .firstTextBaseline, spacing: 4) {
                    Text(latest?.reading(key) ?? "—").font(.title2.bold()).monospacedDigit()
                        .lineLimit(1).minimumScaleFactor(0.75)
                    if kind == "bia", latest != nil { Text("fat").font(.caption) }
                }
                if kind == "bia", let muscle = latest?.reading("skeletalMuscleMassKg") {
                    Text("\(muscle) muscle").font(.caption).foregroundStyle(item.tint)
                }
                Spacer(minLength: 0)
                if let latest {
                    Text(latest.date, style: .relative).font(.caption).foregroundStyle(.secondary)
                } else {
                    Text("No readings").font(.caption).foregroundStyle(.secondary)
                }
            }
            .frame(minHeight: 142, alignment: .topLeading).healthCard(tint: item.tint)
            .accessibilityElement(children: .combine)
        }.buttonStyle(HealthCardPressStyle(reduceMotion: reduceMotion))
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
                NavigationLink { HealthHistory(records: records, kind: nil) } label: {
                    historyRow("All Measurements (\(records.count))", "list.bullet.rectangle")
                }
                Divider()
                NavigationLink { HealthHistory(records: records, kind: "bia") } label: {
                    historyRow("Body Composition History", "figure.stand")
                }
                Divider()
                NavigationLink { HealthECGLibrary(records: records.filter { $0.kind == "ecg" }) } label: {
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
                if !delivered { status = nil; failure = sync.deliveryFailure }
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

    private func loadSnapshot() async {
        updateLink()
        do {
            let loaded = try await Task.detached {
                let records = try HealthPhoneSync.shared.summaries().sorted { $0.endMs > $1.endMs }
                return (records, HealthAnalytics.dashboard(records: records))
            }.value
            guard !Task.isCancelled else { return }
            records = loaded.0; dashboard = loaded.1
        } catch {
            guard !Task.isCancelled else { return }
            records = []; dashboard = nil
            failure = "Health storage is unavailable. Unlock your phone and try again."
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
        ("ppg", "Raw PPG", "waveform", .pink)
    ]
}

private extension HealthRecord {
    var date: Date { Date(timeIntervalSince1970: Double(endMs) / 1000) }

    static let fields: [(key: String, label: String, unit: String)] = [
        ("bodyFatPercent", "Body fat", "%"), ("skeletalMuscleMassKg", "Skeletal muscle", "kg"),
        ("skeletalMusclePercent", "Skeletal muscle", "%"), ("totalBodyWaterLiters", "Body water", "L"),
        ("leanMassKg", "Fat-free mass", "kg"), ("bmrKcal", "Basal metabolic rate", "kcal"),
        ("bodyFatMassKg", "Fat mass", "kg"), ("fatFreePercent", "Fat-free mass", "%"),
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
        ("spo2MinPercent", "Minimum blood oxygen", "%")
    ]

    func reading(_ key: String) -> String? {
        guard let value = values[key] else { return nil }
        if key == "asleep" { return value == 1 ? "Asleep" : "Awake" }
        let unit = Self.fields.first { $0.key == key }?.unit ?? ""
        let number = value.formatted(.number.precision(.fractionLength(0...1)))
        return number + (unit.isEmpty || unit == "%" || unit == "°" ? "" : " ") + unit
    }
}

private struct HealthHistory: View {
    let records: [HealthRecord]
    let kind: String?

    var body: some View {
        let entries = records.filter { kind == nil || $0.kind == kind || (kind == "bia" && $0.kind == "mfbia") }
        List {
            if entries.isEmpty { Text("No readings yet. Take a measurement on your watch to see it here.").foregroundStyle(.secondary) }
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
                    Label(item.title, systemImage: item.icon).foregroundStyle(item.tint)
                    Text(record.date.formatted(date: .abbreviated, time: .shortened))
                } footer: {
                    if record.quality == "estimated" { Text("Estimated") }
                }
            }
        }.navigationTitle(kind.map { HealthMetric($0).title } ?? "All Measurements")
    }
}

@MainActor
private struct HealthSleepDetails: View {
    let dashboard: HealthDashboardSummary
    let night: HealthNightSummary

    var body: some View {
        List {
            Section("Readiness") {
                if let score = dashboard.readiness {
                    LabeledContent(dashboard.readinessIsProvisional ? "Provisional score" : "Score", value: "\(score) / 100")
                    Text("50 represents your personal baseline.").font(.footnote)
                }
                LabeledContent("Baseline nights", value: "\(dashboard.baselineNights)")
            }
            Section {
                LabeledContent("Night ending", value: night.end.formatted(date: .abbreviated, time: .shortened))
                LabeledContent("Recorded coverage", value: "\(Int(night.coverageMinutes)) min")
                if !night.stageWindows.isEmpty {
                    Chart {
                        ForEach(Array(night.stageWindows.enumerated()), id: \.offset) { _, window in
                            RectangleMark(xStart: .value("Start", window.start), xEnd: .value("End", window.end),
                                    y: .value("Stage", window.stage == .rem ? "REM" : window.stage.rawValue.capitalized))
                                .foregroundStyle(window.stage == .unknown ? Color.gray : Color.teal)
                        }
                    }.chartYScale(domain: ["Unknown", "Deep", "Light", "REM", "Awake"]).frame(height: 160)
                }
                metric("Mean oxygen saturation", night.meanSpO2, "%")
                metric("Minimum oxygen saturation", night.minSpO2, "%")
                metric("Median RMSSD", night.medianRMSSDMs, "ms")
                metric("Minimum heart rate", night.minHR, "bpm")
                metric("Estimated respiratory rate", night.meanRespiratoryRate, "/min")
                metric("Estimated sleep efficiency during recorded intervals", night.sleepEfficiencyPercent, "%")
                metric("Median HRV (SDNN)", night.medianSDNNMs, "ms")
                metric("Median wrist temperature", night.medianWristCelsius, "°C")
                metric("Temperature vs baseline", night.wristDeltaCelsius, "°C")
            } header: { Text("Estimated overnight stages") } footer: {
                Text("Gaps indicate unobserved intervals.")
            }
            if dashboard.nights.count > 1 {
                let nights = dashboard.nights
                Section("Recent nights") {
                    NavigationLink("Compare recorded nights") {
                        List(nights.sorted { $0.end > $1.end }, id: \.end) { night in
                            VStack(alignment: .leading, spacing: 5) {
                                Text(night.end.formatted(date: .abbreviated, time: .omitted)).font(.headline)
                                metric("Mean oxygen saturation", night.meanSpO2, "%")
                                metric("Median HRV", night.medianSDNNMs, "ms")
                                metric("Median wrist temperature", night.medianWristCelsius, "°C")
                            }
                        }.navigationTitle("Recent nights")
                    }
                }
            }

        }.navigationTitle("Sleep & Readiness")
    }

    @ViewBuilder private func metric(_ name: String, _ value: Double?, _ unit: String) -> some View {
        LabeledContent(name, value: value.map { "\($0.formatted(.number.precision(.fractionLength(0...1)))) \(unit)" } ?? "No reading")
    }

}

@MainActor
private struct HealthSharingSettings: View {
    let records: [HealthRecord]
    let dashboard: HealthDashboardSummary?
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var syncEnabled = false
    @State private var pulling = false
    @State private var rawEnabled = false
    @State private var includeSleepStages = false
    @State private var confirmSleepExport = false
    @State private var candidatePeerID: String?
    @State private var busy = false
    @State private var message: String?
    @State private var eraseConfirmation = false
    @State private var confirmProfile = false
    @State private var editProfile = false
    @State private var importedProfile: HealthUserProfile?
    @State private var editedProfile: HealthUserProfile?
    @State private var profile: HealthUserProfile?
    @State private var profileDescription = ""
    @State private var profilePeerID: String?
    private let sync = HealthPhoneSync.shared

    private func updateLink() {
        if let prepared = profilePeerID, prepared != sync.candidatePeerId || !sync.canSync { discardProfile() }
        candidatePeerID = sync.candidatePeerId
        syncEnabled = sync.isEnabled
        pulling = sync.isSyncing
        rawEnabled = sync.rawExportEnabled
    }

    var body: some View {
        NavigationStack {
            Form {
                if let message { Text(message).font(.callout).foregroundStyle(.secondary) }
                Section {
                    Toggle("Watch Sync", isOn: Binding(get: { syncEnabled }, set: { enabled in
                        guard sync.setEnabled(enabled, expectedPeerId: enabled ? candidatePeerID : nil) else {
                            message = "Connect your bonded watch to enable sync."; return
                        }
                        updateLink()
                    })).disabled(!syncEnabled && candidatePeerID == nil)
                    NavigationLink("Watch measurement settings") { HealthSettingsEditor(peer: candidatePeerID) }
                        .disabled(!sync.canSync)
                    Toggle("Accept raw PPG", isOn: Binding(get: { rawEnabled }, set: {
                        sync.rawExportEnabled = $0
                        updateLink()
                        if rawEnabled { sync.syncNow() }
                    })).disabled(!sync.canSync || pulling)
                } header: { Text("Watch") } footer: {
                    Text("Enable iPhone sync on the watch too. Raw PPG requires separate recording and sharing permissions there.")
                }
                Section("Body profile") {
                    Button("Edit body profile") { editProfile = true }.disabled(busy)
                    Button("Import from Apple Health") { importProfile() }.disabled(busy)
                }
                Section {
                    Toggle("Include estimated sleep stages", isOn: $includeSleepStages)
                    Button("Export to Apple Health") {
                        if includeSleepStages { confirmSleepExport = true } else { export() }
                    }
                    .disabled(records.isEmpty || busy)
                    .confirmationDialog("Export estimated sleep stages?", isPresented: $confirmSleepExport) {
                        Button("Confirm export") { export() }
                    }
                } header: { Text("Apple Health") } footer: {
                    Text("Only eligible records are exported. Readiness stays on this iPhone.")
                }
                Section {
                    Button("Delete Local Data", role: .destructive) { eraseConfirmation = true }.disabled(busy)
                } footer: {
                    Text("Turns off sync and deletes this iPhone’s records and body profile. Watch and Apple Health data stay intact.")
                }
            }
            .navigationTitle("Health Settings")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
        .onAppear { updateLink() }
        .onReceive(NotificationCenter.default.publisher(for: HealthPhoneSync.didChange)) { _ in updateLink() }
        .onChange(of: scenePhase) { phase in
            if phase == .background { discardProfile() }
            else if phase == .active { updateLink() }
        }
        .sheet(isPresented: $editProfile, onDismiss: {
            importedProfile = nil
            guard let edited = editedProfile else { return }
            editedProfile = nil
            guard let peer = sync.candidatePeerId, peer == candidatePeerID, sync.canSync else {
                message = "Watch disconnected. Your profile is saved locally."
                return
            }
            prepareProfile(edited, peer: peer)
        }) {
            HealthProfileEditor(canShare: sync.canSync, imported: importedProfile) { editedProfile = $0 }
        }
        .confirmationDialog("Stop receiving and erase local records?", isPresented: $eraseConfirmation) {
            Button("Stop sync and delete", role: .destructive) {
                _ = sync.setEnabled(false, expectedPeerId: nil)
                syncEnabled = false
                rawEnabled = false
                Task {
                    do { try await Task.detached { try HealthPhoneSync.shared.erase() }.value; updateLink(); dismiss() }
                    catch { message = "Local deletion could not be completed. Try again after unlocking the phone." }
                }
            }
        }
        .confirmationDialog("Share this profile with your watch?", isPresented: $confirmProfile) {
            Button("Send profile") {
                guard let profile, let peer = profilePeerID, sync.isEnabled, sync.candidatePeerId == peer else {
                    discardProfile(); message = "The watch changed or disconnected. Nothing was shared."; return
                }
                busy = true
                sync.sendProfile(profile, expectedPeerId: peer) { delivered in
                    Task { @MainActor in
                        busy = false; discardProfile()
                        message = delivered ? "Profile sent to your watch." : sync.deliveryFailure
                    }
                }
            }
            Button("Cancel", role: .cancel) { discardProfile() }
        } message: { Text(profileDescription) }
        .onChange(of: confirmProfile) { visible in if !visible { discardProfile() } }
    }

    private func export() {
        let snapshot = records
        let stages = dashboard?.nights.flatMap(\.stageWindows) ?? []
        let sleepConsent = includeSleepStages
        busy = true
        Task {
            defer { busy = false }
            do {
                let health = HealthKitManager()
                try await health.requestExportAuthorization(for: snapshot, sleepWindows: stages, includeSleepStages: sleepConsent)
                let result = try await health.export(records: snapshot, sleepWindows: stages, includeSleepStages: sleepConsent)
                message = "\(result.submitted) submitted to Apple Health; \(result.skipped) skipped. Previously exported records are not duplicated."
            } catch { message = "Apple Health export was not completed. Check Health permissions and whether this signed app has HealthKit access." }
        }
    }

    private func discardProfile() {
        confirmProfile = false; profile = nil; profileDescription = ""; profilePeerID = nil
    }

    private func prepareProfile(_ value: HealthUserProfile, peer: String) {
        profilePeerID = peer
        profile = value
        profileDescription = "Connected watch\n\(value.heightCm.formatted()) cm · \(value.weightKg.formatted()) kg · \(value.sex) · Age \(value.age)"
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
                    message = "A complete profile is unavailable. Nothing was shared."; return
                }
                guard scenePhase != .background else { return }
                let value = HealthUserProfile(heightCm: h, weightKg: w, sex: sex, age: age)
                guard value.valid, ["male", "female"].contains(sex) else {
                    message = "Check your Apple Health profile or enter your details manually."
                    return
                }
                importedProfile = value
                editProfile = true
            } catch { message = "Profile access is unavailable. Nothing was shared." }
        }
    }
}

@MainActor
private struct HealthSettingsEditor: View {
    let peer: String?
    @State private var settings = HealthSettingsProposal()
    @State private var sending = false
    @State private var status: String?

    private func toggle(_ path: WritableKeyPath<HealthSettingsProposal, Int>, on: Int = 1) -> Binding<Bool> {
        Binding(get: { settings[keyPath:path] != 0 }, set: { settings[keyPath:path] = $0 ? on : 0 })
    }

    var body: some View {
        Form {
            Section {
                Picker("Heart rate", selection: $settings.hr) {
                    Text("Continuously").tag("CONTINUOUS")
                    Text("Every 10 mins while still").tag("EVERY_10_MIN_STILL")
                    Text("Manual only").tag("MANUAL_ONLY")
                }
                if settings.hr == "CONTINUOUS" {
                    Toggle("High resting alert", isOn: toggle(\.high, on:120))
                    if settings.high > 0 { Stepper("\(settings.high) bpm", value: $settings.high, in: 100...200) }
                    Toggle("Low resting alert", isOn: toggle(\.low, on:40))
                    if settings.low > 0 { Stepper("\(settings.low) bpm", value: $settings.low, in: 30...60) }
                }
                Picker("Stress", selection: $settings.stress) {
                    Text("Continuously").tag("CONTINUOUS")
                    Text("Manual only").tag("MANUAL_ONLY")
                }
            } footer: {
                Text("Sending replaces the watch’s measurement settings with all choices shown here.")
            }
            Section("Sleep") {
                Toggle("Sleep tracking", isOn: toggle(\.sleep))
                if settings.sleep == 1 {
                    Toggle("Custom schedule", isOn: Binding(get: { settings.start >= 0 }, set: {
                        settings.start = $0 ? 23 : -1
                        settings.end = $0 ? 7 : -1
                    }))
                    if settings.start >= 0 {
                        Stepper("From \(settings.start):00", value: $settings.start, in: 0...23)
                        Stepper("Until \(settings.end):00", value: $settings.end, in: 0...23)
                    }
                    Toggle("Blood oxygen", isOn: toggle(\.oxygen))
                    Toggle("Skin temperature", isOn: toggle(\.temperature))
                }
            }
            Button("Send to watch") {
                guard let peer else { status = "Watch disconnected."; return }
                sending = true
                var selection = settings
                if selection.hr != "CONTINUOUS" { selection.high = 0; selection.low = 0 }
                if selection.sleep == 0 { selection.start = -1; selection.end = -1 }
                HealthPhoneSync.shared.proposeSettings(selection, expectedPeerId: peer) { delivered in
                    Task { @MainActor in
                        sending = false
                        status = delivered ? "Settings sent to your watch." : HealthPhoneSync.shared.deliveryFailure
                    }
                }
            }.disabled(sending || (settings.sleep == 1 && settings.start >= 0 && settings.start == settings.end))
            if let status { Text(status) }
        }.navigationTitle("Watch settings")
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
                }.disabled(sex.isEmpty || !loaded)
                if failed { Text("Profile storage unavailable. Unlock the phone and retry.") }
            }
            .navigationTitle("Body profile")
            .toolbar { Button("Cancel") { dismiss() } }
            .task {
                do {
                    if let p = try imported ?? HealthPhoneSync.shared.localProfile() {
                        height = p.heightCm
                        weight = p.weightKg
                        age = p.age
                        sex = p.sex
                    }
                    loaded = true
                } catch { failed = true }
            }
        }
    }

    private func save(send: Bool) {
        let value = HealthUserProfile(heightCm: height, weightKg: (weight * 10).rounded()/10, sex: sex, age: age)
        do {
            try HealthPhoneSync.shared.saveProfile(value)
            dismiss()
            if send { share(value) }
        } catch { failed = true }
    }
}

private struct WellnessPDF: Transferable {
    let data: Data
    static var transferRepresentation: some TransferRepresentation {
        DataRepresentation(exportedContentType: .pdf) { $0.data }.suggestedFileName("Loxis-Wellness-ECG.pdf")
    }
}

private struct HealthECGLibrary: View {
    let records: [HealthRecord]
    @State private var pdf: WellnessPDF?
    @State private var failed = false
    @State private var loading = false
    var body: some View {
        List {
            if records.isEmpty { Text("No ECG traces received. Request ECG and follow the positioning instructions on your watch.") }
            ForEach(records.sorted { $0.endMs > $1.endMs }, id: \.id) { record in
                Button("Prepare PDF · \(Date(timeIntervalSince1970: Double(record.endMs) / 1000).formatted())") {
                    loading = true; pdf = nil; failed = false
                    let id = record.id
                    Task {
                        defer { loading = false }
                        do {
                            let data = try await Task.detached {
                                guard let full = try HealthPhoneSync.shared.record(id: id) else { throw CocoaError(.fileNoSuchFile) }
                                return try ECGWellnessPDF.make(record: full)
                            }.value
                            pdf = WellnessPDF(data: data)
                        } catch { pdf = nil; failed = true }
                    }
                }.disabled(loading)
            }
            if let pdf {
                ShareLink(item: pdf, preview: SharePreview("Loxis wellness ECG")) { Label("Share prepared PDF", systemImage: "square.and.arrow.up") }
            }
            if failed { Text("This trace could not be exported.") }
        }.navigationTitle("ECG library")
    }
}
