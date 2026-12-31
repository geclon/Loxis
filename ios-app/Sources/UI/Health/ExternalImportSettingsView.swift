import Foundation
import Combine
import UIKit
import SwiftUI
import UniformTypeIdentifiers

/// Local imports never write back to the watch. Google OAuth remains a separate, optional path.
@MainActor
struct ExternalImportSettingsView: View {
    private enum FilePurpose: Equatable, Sendable { case archive, sources }
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scenePhase
    @State private var enabled = false
    @State private var canDirect = false
    @State private var sources = ""
    @State private var discovered: [String] = []
    @State private var appliedSources: [String] = []
    @State private var routes: [String: AppleImportRoute] = [:]
    @State private var cutoffs: [String: [String: Int64]] = [:]
    @State private var statusKey: String?
    @State private var partialDirectCount: Int?
    @State private var busy = false
    @State private var showFile = false
    @State private var showAdvanced = false
    @State private var showGuide = false
    @State private var pending: LocalHealthArchiveImporter.Preview?
    @State private var filePurpose = FilePurpose.archive
    @State private var generation: UInt64?
    @State private var operation = UUID()
    private let apple = AppleHealthImportService.shared

    var body: some View {
        NavigationStack {
            Form {
                Section(LoxisL10n.tr("health.import.apple")) {
                    Toggle(LoxisL10n.tr("health.import.enable"), isOn: Binding(get: { enabled }, set: { value in
                        do { try apple.setEnabled(value); partialDirectCount = nil; statusKey = nil }
                        catch { statusKey = "health.import.failure" }
                        enabled = apple.isEnabled
                        discovered.removeAll()
                        if !enabled { operation = UUID(); busy = false }
                    }))
                    if enabled {
                        Text(LoxisL10n.tr("health.import.sourceApps")).font(.subheadline)
                        TextEditor(text: $sources).font(.body.monospaced()).frame(minHeight: 56)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                            .accessibilityLabel(LoxisL10n.tr("health.import.sourceApps"))
                        Text(LoxisL10n.tr("health.import.sourceHelp")).font(.footnote).foregroundStyle(.secondary)
                        Button { stageSource("com.fitbit.FitbitMobile") } label: {
                            Label("Google Health (Fitbit)", systemImage: "plus.circle")
                        }
                        Button { stageSource("com.google.fit") } label: {
                            Label("Google Fit", systemImage: "plus.circle")
                        }
                        Button(LoxisL10n.tr("health.import.applySources")) {
                            let ids = Set(sources.split(whereSeparator: \.isNewline).map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty })
                            guard ids.count <= 32, ids.allSatisfy(AppleHealthImportSchema.allowedBundle) else {
                                statusKey = "health.import.failure"; return
                            }
                            do { try apple.setAllowedSourceBundleIdentifiers(ids); partialDirectCount = nil; statusKey = nil }
                            catch { statusKey = "health.import.failure" }
                            reloadSources()
                        }
                        Button(LoxisL10n.tr("health.import.discoverFile")) { chooseFile(.sources) }
                        ForEach(discovered, id: \.self) { id in
                            Button { stageSource(id) } label: { Label(id, systemImage: "plus.circle") }
                        }
                        if !appliedSources.isEmpty {
                            Text(LoxisL10n.tr("health.import.route.help")).font(.footnote).foregroundStyle(.secondary)
                            ForEach(appliedSources, id: \.self) { id in routeControls(for: id) }
                        }
                        if canDirect {
                            Button(LoxisL10n.tr("health.import.discover")) {
                                perform {
                                    let token = operation
                                    let choices = try await apple.availableSources()
                                    guard token == operation, scenePhase == .active, enabled else { return }
                                    discovered = choices
                                }
                            }
                            if let partialDirectCount {
                                Text(LoxisL10n.tr("health.import.directPartial", Int64(partialDirectCount)))
                                    .font(.footnote).foregroundStyle(.secondary)
                            }
                            Button(LoxisL10n.tr(partialDirectCount == nil ? "health.import.direct" : "health.import.directContinue")) {
                                perform {
                                    let token = operation
                                    let result = try await apple.sync()
                                    guard token == operation, enabled else { return }
                                    reloadRoutes()
                                    partialDirectCount = result.moreMayRemain ? result.inserted : nil
                                    statusKey = result.moreMayRemain ? nil :
                                        (result.inserted > 0 ? "health.import.saved" : "health.import.noNew")
                                }
                            }
                        }
                        Button(LoxisL10n.tr("health.import.shortcuts")) { showGuide = true }
                    }
                }
                Section(LoxisL10n.tr("health.import.archive")) {
                    Button(LoxisL10n.tr("health.import.choose")) { chooseFile(.archive) }
                    Text(LoxisL10n.tr("health.import.archiveHelp")).font(.footnote).foregroundStyle(.secondary)
                    Text(LoxisL10n.tr("health.import.vitalsArchiveHelp")).font(.footnote).foregroundStyle(.secondary)
                }
                Section(LoxisL10n.tr("health.import.advanced")) {
                    Button { showAdvanced = true } label: { Label(LoxisL10n.tr("health.google.title"), systemImage:"icloud") }
                    Text(LoxisL10n.tr("health.import.oauthHelp")).font(.footnote).foregroundStyle(.secondary)
                }
                if busy { ProgressView() }
                if let statusKey { Text(LoxisL10n.tr(statusKey)).font(.footnote) }
            }
            .disabled(busy)
            .workspaceForm()
            .navigationTitle(LoxisL10n.tr("health.import.title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(LoxisL10n.tr("common.done")) { dismiss() } } }
            .sheet(isPresented: $showAdvanced) { GoogleHealthSettingsView() }
            .sheet(isPresented: $showGuide) { guide }
            .fileImporter(isPresented: $showFile, allowedContentTypes: filePurpose == .sources ? [.json] : [.commaSeparatedText, .json], allowsMultipleSelection: false) { result in
                switch result {
                case .success(let urls):
                    guard urls.count == 1, let url = urls.first, generation != nil else { clearPending(); return }
                    let token = operation, purpose = filePurpose
                    let importSource = purpose == .sources ? "appleHealthImport" : "fileImport"
                    busy = true
                    Task {
                        defer { if token == operation { busy = false } }
                        do {
                            let selection = try await Task.detached(priority: .userInitiated) {
                                let bytes = try Self.read(url)
                                switch purpose {
                                case .sources: return FileSelection.sources(try AppleHealthImportSchema.sourceCandidates(bytes))
                                case .archive: return FileSelection.archive(try LocalHealthArchiveImporter.preview(bytes, fileExtension: url.pathExtension.lowercased()))
                                }
                            }.value
                            guard token == operation, scenePhase != .background,
                                  let generation, try HealthPhoneSync.shared.externalImportGeneration(source: importSource) == generation else { return }
                            switch selection {
                            case .sources(let bundles): discovered = bundles; statusKey = nil
                            case .archive(let preview): pending = preview
                            }
                        } catch LocalHealthArchiveImporter.Failure.tooLarge {
                            if token == operation { clearPending(); statusKey = "health.import.tooLarge" }
                        } catch HealthWire.Error.full {
                            if token == operation { clearPending(); statusKey = "health.import.tooLarge" }
                        } catch is LocalHealthArchiveImporter.Failure {
                            if token == operation { clearPending(); statusKey = "health.import.invalidFile" }
                        } catch HealthWire.Error.invalid {
                            if token == operation { clearPending(); statusKey = "health.import.invalidFile" }
                        } catch { if token == operation { clearPending(); statusKey = "health.import.failure" } }
                    }
                case .failure(let error):
                    clearPending()
                    if (error as NSError).code != NSUserCancelledError { statusKey = "health.import.failure" }
                }
            }
            .alert(LoxisL10n.tr("health.import.confirm"), isPresented:Binding(get: { pending != nil }, set: { if !$0 { pending = nil } }), presenting: pending) { selected in
                Button(LoxisL10n.tr("health.import.save")) {
                    defer { clearPending() }
                    guard let generation else { statusKey = "health.import.failure"; return }
                    do {
                        let n = try HealthPhoneSync.shared.commitExternalImport(selected.records, generation:generation, source:"fileImport")
                        statusKey = n > 0 ? "health.import.saved" : "health.import.duplicate"
                    } catch { statusKey = "health.import.failure" }
                }
                Button(LoxisL10n.tr("health.import.cancel"), role:.cancel) { clearPending() }
            } message: { selected in
                if let record = selected.records.first, record.kind == "ecg" {
                    Text("\(Date(timeIntervalSince1970: Double(record.startMs) / 1000).formatted()) · 30 s · 250 Hz\n\(LoxisL10n.tr("health.import.consent"))")
                } else {
                    Text(LoxisL10n.tr("health.import.vitalsConfirm", Int64(selected.records.count), selected.sourceBundles.joined(separator: ", ")))
                }
            }
        }
        .onAppear { enabled = apple.isEnabled; reloadSources() }
        .task { canDirect = await apple.detectDirectAvailability() }
        .onChange(of: scenePhase) { if $0 == .background { clearPending(); partialDirectCount = nil; discovered.removeAll(); busy = false } else if $0 == .active { reloadRoutes() } }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
            clearPending(); partialDirectCount = nil; discovered.removeAll(); statusKey = nil; dismiss()
        }
        .onDisappear { if !showFile && !showAdvanced && !showGuide { clearPending() } }
        .privacySensitive()
    }

    private enum FileSelection: Sendable {
        case archive(LocalHealthArchiveImporter.Preview)
        case sources([String])
    }

    private func chooseFile(_ purpose: FilePurpose) {
        do {
            // Capture before opening the picker so a privacy change invalidates its result.
            generation = try HealthPhoneSync.shared.externalImportGeneration(source: purpose == .sources ? "appleHealthImport" : "fileImport")
            operation = UUID()
            filePurpose = purpose
            showFile = true
        } catch { statusKey = "health.import.failure" }
    }

    private func stageSource(_ id: String) {
        var ids = Set(sources.split(whereSeparator: \.isNewline).map(String.init))
        ids.insert(id)
        sources = ids.sorted().joined(separator: "\n")
    }

    private func reloadSources() {
        sources = apple.allowedSourceBundleIdentifiers.sorted().joined(separator:"\n")
        reloadRoutes()
    }
    private func reloadRoutes() {
        appliedSources = apple.allowedSourceBundleIdentifiers.sorted()
        routes = [:]; cutoffs = [:]
        for id in appliedSources { routes[id] = apple.importRoute(for: id); cutoffs[id] = apple.importCutoffs(for: id) }
    }
    private func setRoute(_ route: AppleImportRoute, for id: String) {
        clearPending()
        do { try apple.setImportRoute(route, for: id); partialDirectCount = nil; statusKey = nil }
        catch { statusKey = "health.import.failure" }
        reloadRoutes()
    }
    private func routeControls(for id: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Menu {
                if canDirect { Button(LoxisL10n.tr("health.import.route.direct")) { setRoute(.direct, for: id) } }
                Button(LoxisL10n.tr("health.import.route.shortcut")) { setRoute(.shortcut, for: id) }
            } label: {
                let key = routes[id] == .direct ? "health.import.route.direct" :
                    (routes[id] == .shortcut ? "health.import.route.shortcut" : "health.import.route.auto")
                LabeledContent(id) { Text(LoxisL10n.tr(key)) }
            }
            ForEach((cutoffs[id] ?? [:]).keys.sorted(), id: \.self) { kind in
                if let ms = cutoffs[id]?[kind] {
                    let date = Date(timeIntervalSince1970: Double(ms) / 1_000)
                    let title = HealthVitalCatalog.allKinds.contains(kind) || ["restingHeartRate", "respiratoryRate", "vo2Max"].contains(kind)
                        ? HealthVitalCatalog.metricTitle(for: kind) : kind
                    Text(verbatim: "\(title): \(date.formatted(date: .abbreviated, time: .standard))")
                        .font(.footnote).foregroundStyle(.secondary)
                }
            }
        }
    }
    private func clearPending() { operation = UUID(); pending = nil; generation = nil; busy = false }
    private func perform(_ action: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        let token = operation
        busy = true
        Task {
            defer { if token == operation { busy = false } }
            do { try await action() }
            catch {
                guard token == operation else { return }
                canDirect = await apple.detectDirectAvailability()
                if token == operation { statusKey = "health.import.failure" }
            }
        }
    }

    private var guide: some View {
        NavigationStack {
            List {
                Text(LoxisL10n.tr("health.import.shortcutHelp"))
                Text(LoxisL10n.tr("health.import.recipe.find"))
                Text(LoxisL10n.tr("health.import.recipe.rows"))
                Text(LoxisL10n.tr("health.import.recipe.units"))
                Text(verbatim: """
                    heartRate / bpm
                    restingHeartRate / bpm
                    hrv / ms (SDNN)
                    spo2 / percent
                    respiratoryRate / breaths/min
                    vo2Max / ml/kg/min
                    sleepStage / stage
                    workout / mode
                    """).font(.footnote.monospaced()).textSelection(.enabled)
                Text(LoxisL10n.tr("health.import.recipe.codes"))
                Text(LoxisL10n.tr("health.import.recipe.send"))
                Section(LoxisL10n.tr("health.import.example")) {
                    Text(verbatim: #"{"v":1,"samples":[{"kind":"heartRate","sourceBundle":"com.example.source","startMs":1790000000000,"endMs":1790000000000,"value":65,"unit":"bpm"}]}"#)
                        .font(.footnote.monospaced()).textSelection(.enabled)
                }
            }
            .workspaceForm()
            .navigationTitle(LoxisL10n.tr("health.import.shortcuts")).navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement:.confirmationAction) { Button(LoxisL10n.tr("common.done")) { showGuide = false } } }
        }
    }

    private nonisolated static func read(_ url: URL) throws -> Data {
        let suffix = url.pathExtension.lowercased()
        guard url.isFileURL, ["csv", "json"].contains(suffix), url.startAccessingSecurityScopedResource() else {
            throw LocalHealthArchiveImporter.Failure.unsupported
        }
        defer { url.stopAccessingSecurityScopedResource() }
        var error: NSError?
        let limit = suffix == "json" ? AppleHealthImportSchema.maxBytes : LocalHealthArchiveImporter.maxBytes
        var result: Result<Data, Error>?
        NSFileCoordinator(filePresenter: nil).coordinate(readingItemAt:url, options:[], error:&error) { item in
            result = Result {
                let info = try item.resourceValues(forKeys:[.isRegularFileKey,.fileSizeKey])
                guard info.isRegularFile == true, (info.fileSize ?? 0) <= limit else {
                    throw LocalHealthArchiveImporter.Failure.tooLarge
                }
                let handle = try FileHandle(forReadingFrom:item)
                defer { try? handle.close() }
                var bytes = Data()
                while let chunk = try handle.read(upToCount: min(64 * 1024, limit + 1 - bytes.count)), !chunk.isEmpty {
                    bytes.append(chunk)
                    guard bytes.count <= limit else { throw LocalHealthArchiveImporter.Failure.tooLarge }
                }
                return bytes
            }
        }
        if let error { throw error }
        guard let result else { throw LocalHealthArchiveImporter.Failure.invalidCSV }
        return try result.get()
    }
}
