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
    @State private var includeSleepStages = false
    @State private var confirmSleepExport = false
    @State private var candidatePeerID: String?
    @State private var busy = false
    @State private var message: String?
    @State private var eraseConfirmation = false
    @State private var confirmProfile = false
    @State private var editProfile = false
    @State private var editedProfile: HealthUserProfile?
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
                    Text(dashboard?.readinessIsProvisional == true ? "Provisional experimental estimate. Baseline nights: \(dashboard?.baselineNights ?? 0)/7." : "Experimental wellness estimate. A score of 50 represents your personal baseline.")
                } else {
                    Text("Not enough overnight data").font(.headline)
                    Text("Recorded baseline nights: \(dashboard?.baselineNights ?? 0). More recorded coverage is needed.")
                        .foregroundStyle(.secondary)
                }
            } header: { Label("Today · Readiness", systemImage: "sunrise") } footer: {
                Text("Experimental fitness and wellness information only. Not a medical device. Does not diagnose medical conditions or sleep disorders.")
            }

            if let night = dashboard?.latestNight {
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
                    Text("Experimental estimated sleep stages. Gaps indicate unobserved intervals. Experimental fitness and wellness information only. Not a medical device. Does not diagnose medical conditions or sleep disorders.")
                }
            } else {
                Section("Overnight monitoring") { Text("No overnight windows received. Overnight collection is optional and must be enabled on the watch.").foregroundStyle(.secondary) }
            }

            Section {
                ForEach([("heartRate", "Heart rate"), ("hrv", "HRV / Stress"), ("breathing", "Guided breathing"), ("spo2", "Blood oxygen"), ("skinTemp", "Wrist temperature"), ("bia", "Body composition"), ("ecg", "ECG"), ("sweatLoss", "Running sweat loss")], id: \.0) { kind, title in
                    if kind == "hrv" || kind == "bia" {
                        Menu(title) {
                            Button(kind == "hrv" ? "Heart rate variability" : "Body composition (BIA)") { sendMeasurement(kind) }
                            Button(kind == "hrv" ? "Experimental stress" : "Multi-frequency BIA") { sendMeasurement(kind == "hrv" ? "stress" : "mfbia") }
                        }.disabled(!syncEnabled || busy)
                    } else {
                        Button(title) { sendMeasurement(kind) }.disabled(!syncEnabled || busy)
                    }
                }
            } header: { Text("Measure on watch") } footer: {
                Text("The watch must confirm each request. A request does not start sensors.")
                #if DEBUG
                Text("If Samsung Health Sensor access is declined, open watch Settings → Apps → Health Platform or Health Sensor Service. Tap its title about ten times, select Developer mode, review Samsung’s terms, and enable it. Return to Loxis Health and tap Retry.")
                #endif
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

            if syncEnabled {
                Section("Measurement settings") {
                    NavigationLink("Propose watch settings") { HealthSettingsEditor(peer: candidatePeerID) }
                }
            }
            Section("Body profile") {
                Button("Edit and save profile") { editProfile = true }
                Button("Review Apple Health profile before sharing") { reviewProfile() }.disabled(!syncEnabled || busy)
                Text("Profiles saved here stay on this phone until you choose to send them. Confirm changes on your watch.")
                    .font(.footnote).foregroundStyle(.secondary)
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
                        if entries.isEmpty { Text("No body composition measurements. Request a session on your watch and confirm your profile.") }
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
                }
                Toggle("Export estimated sleep stages to Apple Health", isOn: $includeSleepStages)
                Button("Export eligible records to Apple Health") { if includeSleepStages { confirmSleepExport = true } else { export() } }
                    .disabled(records.isEmpty || busy)
                    .confirmationDialog("Export experimental estimated sleep stages?", isPresented: $confirmSleepExport) {
                        Button("Confirm export") { export() }
                    }
                Button("Delete local Health records", role: .destructive) { eraseConfirmation = true }.disabled(busy)
            } header: { Text("Sharing & privacy") } footer: {
                Text("Export asks for Health access. Estimated sleep stages require explicit confirmation. Readiness stays local. Local deletion does not remove records already exported to Apple Health or held on your watch.")
            }
            Text("Experimental fitness and wellness information only. Not a medical device. Does not diagnose medical conditions or sleep disorders.")
                .font(.footnote).foregroundStyle(.secondary)
        }
        .sheet(isPresented: $editProfile, onDismiss: {
            guard let edited = editedProfile else { return }
            editedProfile = nil
            guard let peer = sync.candidatePeerId, peer == candidatePeerID, sync.isEnabled else {
                message = "Watch disconnected. Your profile is saved locally."
                return
            }
            prepareProfile(edited, peer: peer)
        }) {
            HealthProfileEditor(canShare: syncEnabled && candidatePeerID != nil) { editedProfile = $0 }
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
                        message = delivered ? "Confirm in Loxis Health → Measurements on the watch within one minute." : sync.deliveryFailure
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

    private func sendMeasurement(_ kind: String) {
        guard let peer = candidatePeerID else { message = "Connect the intended watch first."; return }
        busy = true
        sync.requestMeasurement(kind, expectedPeerId: peer) { delivered in
            Task { @MainActor in
                busy = false
                message = delivered ? "Open Loxis Health → Measurements on the watch within one minute to review." : sync.deliveryFailure
            }
        }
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
        profileDescription = "Recipient: \(peer)\n\(value.heightCm.formatted()) cm · \(value.weightKg.formatted()) kg · \(value.sex) · Age \(value.age)"
        confirmProfile = true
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
                guard ["male","female"].contains(sex) else {
                    message = "Select male or female in the profile editor for body composition."
                    return
                }
                prepareProfile(HealthUserProfile(heightCm: h, weightKg: w, sex: sex, age: age), peer: peer)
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
                Text("This is a new proposal. Review all choices on your watch before applying them.")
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
            Button("Send for watch review") {
                guard let peer else { status = "Watch disconnected."; return }
                sending = true
                HealthPhoneSync.shared.proposeSettings(settings, expectedPeerId: peer) { delivered in
                    Task { @MainActor in
                        sending = false
                        status = delivered ? "Review in Loxis Health on the watch within one minute." : HealthPhoneSync.shared.deliveryFailure
                    }
                }
            }.disabled(sending || (settings.start >= 0 && settings.start == settings.end))
            if let status { Text(status) }
        }.navigationTitle("Watch settings")
    }
}

@MainActor
private struct HealthProfileEditor: View {
    let canShare: Bool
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
                    Button("Save and review for sharing") { save(send: true) }.disabled(!canShare)
                }.disabled(sex.isEmpty || !loaded)
                if failed { Text("Profile storage unavailable. Unlock the phone and retry.") }
            }
            .navigationTitle("Body profile")
            .toolbar { Button("Cancel") { dismiss() } }
            .task {
                do {
                    if let p = try HealthPhoneSync.shared.localProfile() {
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
            Text("Experimental fitness and wellness information only. Not a medical device. Does not diagnose medical conditions or sleep disorders.").font(.footnote)
        }.navigationTitle("ECG library")
    }
}
