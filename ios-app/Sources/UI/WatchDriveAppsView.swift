import SwiftUI
import UIKit

private struct DriveAppRow: View {
    let app: WatchDriveApp

    var body: some View {
        HStack(spacing: 12) {
            Group {
                if let bytes = Data(base64Encoded: app.icon), let image = UIImage(data: bytes) {
                    Image(uiImage: image).resizable().scaledToFit()
                } else {
                    Image(systemName: "app.fill").font(.largeTitle).foregroundStyle(.secondary)
                }
            }
            .frame(width: 44, height: 44)
            .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text(app.name).font(.headline)
                Text(app.packageName).font(.caption).foregroundStyle(.secondary)
                Text([app.versionName, driveSize(app.size)].filter { !$0.isEmpty }.joined(separator: " · "))
                    .font(.caption).foregroundStyle(.secondary)
            }
        }
    }
}

@MainActor
struct WatchDriveAppsView: View {
    @ObservedObject var bridge: BridgeController
    @Environment(\.dismiss) private var dismiss
    @State private var apps: [WatchDriveApp] = []
    @State private var connection: UUID?
    @State private var query = ""
    @State private var showSystem = false
    @State private var loading = false
    @State private var loaded = false
    @State private var error: String?

    private var visible: [WatchDriveApp] {
        apps.filter {
            (showSystem || !$0.system) && (query.isEmpty || $0.name.localizedCaseInsensitiveContains(query)
                || $0.packageName.localizedCaseInsensitiveContains(query))
        }.sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
    }

    var body: some View {
        List {
            Toggle(LoxisL10n.tr("driveapps.system"), isOn: $showSystem)
            if loading { ProgressView() }
            if let error {
                Label(error, systemImage: "exclamationmark.circle").foregroundStyle(.secondary)
                Button(LoxisL10n.tr("common.retry")) { Task { await load() } }
            }
            let results = visible
            if results.isEmpty && !loading && error == nil {
                DriveStateRow(title: LoxisL10n.tr("driveapps.empty"), icon: "square.grid.2x2")
            }
            if let connection {
                ForEach(results) { app in
                    NavigationLink {
                        DriveAppDetail(bridge: bridge, connection: connection, app: app, apkPath: nil)
                    } label: { DriveAppRow(app: app) }
                }
            }
        }
        .workspaceForm()
        .navigationTitle(LoxisL10n.tr("driveapps.title"))
        .navigationBarTitleDisplayMode(.inline)
        .searchable(text: $query)
        .refreshable { await load() }
        .toolbar { Button(LoxisL10n.tr("common.done")) { dismiss() } }
        .task { if !loaded { await load() } }
    }

    private func load() async {
        guard !loading else { return }
        loading = true
        loaded = false
        defer { loading = false }
        error = nil
        let id = bridge.watchConnectionID
        connection = id
        apps = []
        var offset = 0
        var seen = Set<String>()
        do {
            while true {
                try Task.checkCancellation()
                let client = try bridge.watchFileActionClient(connection: id)
                let page = try await bridge.performWatchOperation { try await client.watchApps(offset: offset) }
                guard bridge.watchConnectionID == id else { throw WatchFSError.unauthorized }
                apps.append(contentsOf: page.apps.filter { seen.insert($0.id).inserted })
                guard page.hasMore else {
                    loaded = true
                    break
                }
                offset += page.apps.count
            }
        } catch {
            if !Task.isCancelled { self.error = driveError(error) }
        }
    }
}

@MainActor
struct WatchDriveAPKView: View {
    @ObservedObject var bridge: BridgeController
    let item: WatchFSItem
    @State private var info: WatchDriveApp?
    @State private var connection: UUID?
    @State private var error: String?

    var body: some View {
        Group {
            if let info, let connection {
                DriveAppDetail(bridge: bridge, connection: connection, app: info, apkPath: item.path)
            } else if let error {
                VStack(spacing: 16) {
                    Text(error)
                    Button(LoxisL10n.tr("common.retry")) { Task { await load() } }
                }.padding()
            } else { ProgressView() }
        }
        .task { await load() }
    }

    private func load() async {
        error = nil
        do {
            let id = connection ?? bridge.watchConnectionID
            connection = id
            let client = try bridge.watchFileActionClient(connection: id)
            info = try await bridge.performWatchOperation { try await client.apkInfo(path: item.path) }
        } catch WatchFSError.http(400) {
            error = LoxisL10n.tr("driveapps.invalid")
        } catch { self.error = driveError(error) }
    }
}

@MainActor
private struct DriveAppDetail: View {
    @ObservedObject var bridge: BridgeController
    let connection: UUID
    let app: WatchDriveApp
    let apkPath: String?
    @State private var confirming = false
    @State private var requested = false
    @State private var busy = false
    @State private var error: String?

    private var action: String {
        apkPath == nil ? LoxisL10n.tr("driveapps.uninstall") : LoxisL10n.tr("driveapps.install")
    }

    private var compatibility: String {
        if app.compatible == true { return LoxisL10n.tr("driveapps.compatible") }
        switch app.reason {
        case "unsupported_abi": return LoxisL10n.tr("driveapps.abi")
        case "requires_newer_android": return LoxisL10n.tr("driveapps.newer")
        case "target_sdk_too_low": return LoxisL10n.tr("driveapps.older")
        case "downgrade": return LoxisL10n.tr("driveapps.downgrade")
        case "signature_mismatch", "unsigned": return LoxisL10n.tr("driveapps.signature")
        default: return LoxisL10n.tr("driveapps.invalid")
        }
    }

    var body: some View {
        List {
            Section {
                DriveAppRow(app: app)
                LabeledContent(LoxisL10n.tr("driveapps.version"), value: String(app.versionCode))
                LabeledContent(LoxisL10n.tr("driveapps.size"), value: driveSize(app.size))
                if let installed = app.installedVersionCode, installed >= 0 {
                    LabeledContent(LoxisL10n.tr("driveapps.installed"), value: String(installed))
                }
                if let minimum = app.minSdk, let target = app.targetSdk {
                    LabeledContent("minSdk", value: String(minimum))
                    LabeledContent("targetSdk", value: String(target))
                    Label(compatibility, systemImage: app.compatible == true ? "checkmark.circle" : "exclamationmark.triangle")
                }
            }
            if (apkPath == nil ? app.canUninstall : app.compatible == true) {
                Section {
                    if requested {
                        Label(LoxisL10n.tr("driveapps.pending"), systemImage: "bell.badge")
                    } else if busy { ProgressView() }
                    else {
                        Button(action, role: apkPath == nil ? .destructive : nil) { confirming = true }
                            .disabled(bridge.watchBrowserLoading || connection != bridge.watchConnectionID)
                    }
                    if let error { Text(error).foregroundStyle(.red) }
                } footer: {
                    Text(LoxisL10n.tr("driveapps.confirm"))
                }
            }
            Section(LoxisL10n.tr("driveapps.permissions")) {
                if app.permissions.isEmpty { Text(LoxisL10n.tr("driveapps.none")) }
                ForEach(app.permissions.sorted(), id: \.self) { permission in
                    Text(permission).font(.footnote.monospaced()).textSelection(.enabled)
                }
            }
        }
        .workspaceForm()
        .navigationTitle(app.name)
        .navigationBarTitleDisplayMode(.inline)
        .confirmationDialog(action, isPresented: $confirming, titleVisibility: .visible) {
            Button(action, role: apkPath == nil ? .destructive : nil) { Task { await request() } }
        } message: { Text(app.packageName) }
        .interactiveDismissDisabled(busy)
    }

    private func request() async {
        guard !busy && !requested else { return }
        busy = true
        error = nil
        defer { busy = false }
        do {
            let client = try bridge.watchFileActionClient(connection: connection)
            try await bridge.performWatchOperation {
                if let apkPath { try await client.requestAppInstallation(path: apkPath) }
                else { try await client.requestAppRemoval(packageName: app.packageName) }
            }
            requested = true
        } catch WatchFSError.http(503) {
            error = LoxisL10n.tr("watchfs.update.unavailable")
        } catch WatchFSError.http(400) {
            error = LoxisL10n.tr("driveapps.invalid")
        } catch { self.error = driveError(error) }
    }
}
