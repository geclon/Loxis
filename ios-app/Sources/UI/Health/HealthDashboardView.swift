import SwiftUI
import Charts
import CoreTransferable
import UniformTypeIdentifiers

/// A view of locally received records, not a medical assessment or a background exporter.
@MainActor
struct HealthDashboardView: View {
    @Environment(\.scenePhase) private var scenePhase
    @State private var records = [HealthRecord]()
    @State private var dashboard: HealthDashboardSummary?
    @State private var syncEnabled = false
    @State private var rawEnabled = false
    @State private var candidatePeerID: String?
    @State private var busy = false
    @State private var message: String?
    @State private var eraseConfirmation = false
    @State private var confirmProfile = false
    @State private var profile: HealthUserProfile?
    @State private var profileDescription = ""
    @State private var profilePeerID: String?
    @State private var readInProgress = false
    @State private var needsRead = false
    private let sync = HealthPhoneSync.shared

    var body: some View {
        List {
            Section {
                if let score = dashboard?.readiness {
                    Text("\(score) / 100").font(.largeTitle.weight(.semibold)).monospacedDigit()
                    Text("Experimental wellness estimate. A score of 50 represents your personal baseline.")
                } else {
                    Text("Not enough overnight data").font(.headline)
                    Text("Recorded baseline nights: \(dashboard?.baselineNights ?? 0). No score is shown until there is a usable baseline.")
                        .foregroundStyle(.secondary)
                }
            } header: { Label("Today · Readiness", systemImage: "sunrise") }

            if let night = dashboard?.latestNight {
                Section {
                    LabeledContent("Night ending", value: night.end.formatted(date: .abbreviated, time: .shortened))
                    LabeledContent("Recorded coverage", value: "\(Int(night.coverageMinutes)) min")
                    if !night.windows.isEmpty {
                        Chart {
                            ForEach(Array(night.windows.enumerated()), id: \.offset) { _, window in
                                BarMark(xStart: .value("Start", window.start), xEnd: .value("End", window.end),
                                        y: .value("Activity", String(describing: window.activity).capitalized))
                            }
                        }.frame(height: 104).foregroundStyle(.teal)
                    }
                    metric("Mean oxygen saturation", night.meanSpO2, "%")
                    metric("Median HRV (SDNN)", night.medianSDNNMs, "ms")
                    metric("Median wrist temperature", night.medianWristCelsius, "°C")
                    metric("Temperature vs baseline", night.wristDeltaCelsius, "°C")
                } header: { Text("Overnight activity") } footer: {
                    Text("Gaps mean no readings. Movement and stillness are not sleep stages. REM, Light and Deep are not inferred or written to Apple Health.")
                }
            } else {
                Section("Overnight activity") { Text("No overnight windows received. Overnight collection is optional and must be enabled on the watch.").foregroundStyle(.secondary) }
            }

            Section {
                ForEach([("heartRate", "Heart rate"), ("hrv", "Beat variability (if supported)"), ("breathing", "Guided breathing")], id: \.0) { kind, title in
                    Button(title) {
                        guard let peer = candidatePeerID else { message = "Connect the intended watch first."; return }
                        busy = true
                        sync.requestMeasurement(kind, expectedPeerId: peer) { delivered in
                            Task { @MainActor in
                                busy = false
                                message = delivered ? "Request delivered. Review it on the watch to begin." : "Not delivered. Check Health sync on both devices. The Bluetooth bond must support authenticated encryption."
                            }
                        }
                    }.disabled(!syncEnabled || busy)
                }
            } header: { Text("Measure on watch") } footer: {
                Text("The watch must confirm each request. A request does not start sensors.")
            }

            if let nights = dashboard?.nights, nights.count > 1 {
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

            Section("Records") {
                NavigationLink("Recent measurements (\(records.count))") {
                    List(records.sorted { $0.endMs > $1.endMs }, id: \.id) { record in
                        VStack(alignment: .leading, spacing: 5) {
                            Text(record.kind).font(.headline)
                            Text(Date(timeIntervalSince1970: Double(record.endMs) / 1000).formatted())
                            Text(record.values.keys.sorted().compactMap { key in
                                record.values[key].map { "\(key): \($0.formatted(.number.precision(.fractionLength(0...2))))" }
                            }.joined(separator: " · ")).font(.footnote)
                            Text(record.quality.capitalized).font(.caption).foregroundStyle(.secondary)
                        }
                    }.navigationTitle("Measurements")
                }
                NavigationLink("Body composition") {
                    let entries = records.filter { $0.kind == "bia" || $0.kind == "mfbia" }.sorted { $0.endMs > $1.endMs }
                    List {
                        if entries.isEmpty { Text("No body composition measurements. The current watch adapter does not have authorized BIA/MFBIA access.") }
                        ForEach(entries, id: \.id) { entry in
                            Section(Date(timeIntervalSince1970: Double(entry.endMs) / 1000).formatted()) {
                                Text(entry.kind.uppercased()).font(.headline)
                                metric("Body fat", entry.values["bodyFatPercent"], "%")
                                metric("Lean body mass", entry.values["leanMassKg"], "kg")
                                ForEach(entry.values.keys.filter { $0 != "bodyFatPercent" && $0 != "leanMassKg" }.sorted(), id: \.self) { key in
                                    if let reading = entry.values[key] { LabeledContent(key, value: reading.formatted()) }
                                }
                            }
                        }
                    }.navigationTitle("Body composition")
                }
                NavigationLink("ECG library") { HealthECGLibrary(records: records.filter { $0.kind == "ecg" }) }
                Text("Samsung ECG, BIA/MFBIA, raw PPG and other proprietary sensors are unavailable without an authorized integration. No results are simulated.")
                    .font(.footnote).foregroundStyle(.secondary)
            }

            Section {
                if let id = candidatePeerID {
                    LabeledContent("Connected watch identifier", value: id).font(.caption)
                } else if !syncEnabled { Text("Connect your own bonded watch before enabling sync.").foregroundStyle(.secondary) }
                Toggle("Sync with connected watch", isOn: Binding(get: { syncEnabled }, set: { enabled in
                    guard sync.setEnabled(enabled, expectedPeerId: enabled ? candidatePeerID : nil) else {
                        message = "Could not enable Health sync. Connect your own bonded watch securely, then try again."; return
                    }
                    syncEnabled = sync.isEnabled
                    rawEnabled = sync.rawExportEnabled
                }))
                if syncEnabled {
                    Toggle("Accept raw PPG recordings", isOn: Binding(get: { rawEnabled }, set: {
                        sync.rawExportEnabled = $0
                        rawEnabled = sync.rawExportEnabled
                    }))
                    Text("Receiving raw recordings is optional. Recording requires its own watch consent and a supported sensor.")
                        .font(.footnote).foregroundStyle(.secondary)
                    Button("Review profile before sharing") { reviewProfile() }.disabled(busy)
                }
                Button("Export eligible records to Apple Health") { export() }.disabled(records.isEmpty || busy)
                Button("Delete local Health records", role: .destructive) { eraseConfirmation = true }.disabled(busy)
            } header: { Text("Sharing & privacy") } footer: {
                Text("Export asks for Health access. It does not include experimental sleep or readiness estimates. Local deletion does not remove records already exported to Apple Health or held on your watch.")
            }
            Text("For fitness and wellness only; not a medical device; does not diagnose AFib or any heart condition.")
                .font(.footnote).foregroundStyle(.secondary)
        }
        .task { await refresh() }
        .onReceive(NotificationCenter.default.publisher(for: HealthPhoneSync.didChange)) { _ in Task { await refresh() } }
        .onChange(of: scenePhase) { phase in
            if phase == .active { Task { await refresh() } } else if phase == .background { discardProfile() }
        }
        .alert("Loxis Health", isPresented: Binding(get: { message != nil }, set: { if !$0 { message = nil } })) {
            Button("OK") {}
        } message: { Text(message ?? "") }
        .confirmationDialog("Stop receiving and erase local records?", isPresented: $eraseConfirmation) {
            Button("Stop sync and delete", role: .destructive) {
                _ = sync.setEnabled(false, expectedPeerId: nil)
                syncEnabled = false
                rawEnabled = false
                Task {
                    do { try await Task.detached { try HealthPhoneSync.shared.erase() }.value; await refresh() }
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
                        message = delivered ? "Profile sent for confirmation on your watch." : "Not delivered. Check the secure connection."
                    }
                }
            }
            Button("Cancel", role: .cancel) { discardProfile() }
        } message: { Text(profileDescription) }
        .onChange(of: confirmProfile) { visible in if !visible { discardProfile() } }
    }

    @ViewBuilder private func metric(_ name: String, _ value: Double?, _ unit: String) -> some View {
        LabeledContent(name, value: value.map { "\($0.formatted(.number.precision(.fractionLength(0...1)))) \(unit)" } ?? "No reading")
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
        if let prepared = profilePeerID, prepared != sync.candidatePeerId || !sync.isEnabled { discardProfile() }
        candidatePeerID = sync.candidatePeerId
        syncEnabled = sync.isEnabled
        rawEnabled = sync.rawExportEnabled
        do {
            let loaded = try await Task.detached {
                let records = try HealthPhoneSync.shared.summaries()
                return (records, HealthAnalytics.dashboard(records: records))
            }.value
            guard !Task.isCancelled else { return }
            records = loaded.0; dashboard = loaded.1
        } catch {
            guard !Task.isCancelled else { return }
            records = []; dashboard = nil
            message = "Health storage is unavailable. Unlock your phone and try again."
        }
    }

    private func export() {
        let snapshot = records
        busy = true
        Task {
            defer { busy = false }
            do {
                let health = HealthKitManager()
                try await health.requestExportAuthorization(for: snapshot)
                let result = try await health.export(records: snapshot)
                message = "\(result.submitted) submitted to Apple Health; \(result.skipped) skipped. Previously exported records are not duplicated."
            } catch { message = "Apple Health export was not completed. Check Health permissions and whether this signed app has HealthKit access." }
        }
    }

    private func discardProfile() {
        confirmProfile = false; profile = nil; profileDescription = ""; profilePeerID = nil
    }

    private func reviewProfile() {
        guard let peer = sync.candidatePeerId, sync.isEnabled else { message = "Connect the intended watch to review a profile."; return }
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
                guard scenePhase != .background, sync.isEnabled, sync.candidatePeerId == peer else {
                    discardProfile(); message = "The connection changed. Nothing was shared."; return
                }
                profilePeerID = peer
                profile = HealthUserProfile(heightCm: h, weightKg: w, sex: sex, age: age)
                profileDescription = "Recipient: \(peer)\n\(h.formatted()) cm · \(w.formatted()) kg · \(sex) · Age \(age)"
                confirmProfile = true
            } catch { message = "Profile access is unavailable. Nothing was shared." }
        }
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
            if records.isEmpty { Text("No ECG traces received. ECG capture is unavailable with the current watch adapter.") }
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
            Text("For fitness and wellness only; not a medical device; does not diagnose AFib or any heart condition.").font(.footnote)
        }.navigationTitle("ECG library")
    }
}
