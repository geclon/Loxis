import SwiftUI

@MainActor
struct WatchDriveTools: View {
    @ObservedObject var bridge: BridgeController
    let connection: UUID
    let folder: String
    @Environment(\.dismiss) private var dismiss
    @State private var link = ""
    @State private var action: Task<Void, Never>?
    @State private var error: String?
    @State private var destination = ""
    @AppStorage("ldrive.auto") private var automatic = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Toggle(LoxisL10n.tr("ldrive.auto"), isOn: $automatic)
                        .disabled(bridge.driveDeviceId == nil)
                } footer: {
                    Text(LoxisL10n.tr(automatic ? "ldrive.auto.on_detail" : "ldrive.auto.off_detail"))
                }
                if !bridge.watchCurrentContainerIsReadOnly { receiveTools }
                if let error { Text(error).foregroundStyle(.red) }
                if action != nil {
                    HStack {
                        ProgressView()
                        Spacer()
                        Button(LoxisL10n.tr("common.cancel")) { action?.cancel() }
                    }
                }
            }
            .softTopScrollEdge()
            .navigationTitle(LoxisL10n.tr("ldrive.tools"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(LoxisL10n.tr("common.done")) { dismiss() }
                }
            }
            .onAppear { destination = bridge.driveShareFolder }
        }
        .onDisappear { action?.cancel() }
    }

    @ViewBuilder
    private var receiveTools: some View {
        Section {
            DisclosureGroup {
                Text(LoxisL10n.tr("ldrive.link.detail", displayPath(folder)))
                    .font(.footnote).foregroundStyle(.secondary)
                TextField("https://…", text: $link)
                    .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .accessibilityLabel(LoxisL10n.tr("ldrive.link.address"))
                Button(LoxisL10n.tr("ldrive.link")) { download(link) }
                    .disabled((try? DriveWebDownload.address(link)) == nil)
            } label: {
                Label(LoxisL10n.tr("ldrive.link.title"), systemImage: "link")
            }
            DisclosureGroup {
                Button { download(nil) } label: {
                    Label(LoxisL10n.tr("watchfs.release.download_apk"), systemImage: "arrow.down.circle")
                }
                Button { download(nil, update: true) } label: {
                    Label { Text(LoxisL10n.tr("watchfs.update.title")) } icon: { WearOSWatchIcon(size: 16) }
                }
            } label: {
                Label { Text(LoxisL10n.tr("ldrive.watch_app")) } icon: { WearOSWatchIcon(size: 16) }
            }
        }
        .disabled(action != nil || connection != bridge.watchConnectionID)
        if bridge.driveDeviceId != nil {
            Section {
                LabeledContent(LoxisL10n.tr("ldrive.incoming"), value: displayPath(destination))
                if destination != folder {
                    Button(LoxisL10n.tr("ldrive.receive")) { setDestination(folder) }
                }
                if destination != "@loxisdrop" {
                    Button(LoxisL10n.tr("ldrive.default_folder")) { setDestination("@loxisdrop") }
                }
            }
            .disabled(connection != bridge.watchConnectionID)
        }
    }

    private func displayPath(_ path: String) -> String {
        if path.isEmpty || path == "/" { return LoxisL10n.tr("watchfs.container.all") }
        if path == "@loxisdrop" { return "LoxisDrop" }
        if path.hasPrefix("@loxisdrop/") { return "LoxisDrop/" + String(path.dropFirst("@loxisdrop/".count)) }
        return path.hasPrefix("/") ? path : "/" + path
    }

    private func setDestination(_ path: String) {
        guard connection == bridge.watchConnectionID else { return }
        bridge.driveShareFolder = path
        destination = path
    }

    private func download(_ url: String?, update: Bool = false) {
        guard action == nil else { return }
        error = nil
        action = Task {
            defer { action = nil }
            do {
                let file: URL
                if let url { file = try await DriveWebDownload.prepare(url) }
                else { file = try await WatchReleaseDownloader.prepareLatestAPK() }
                defer { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
                try Task.checkCancellation()
                try await bridge.enqueueDriveUploads([(file, file.lastPathComponent)], dirPath: folder,
                                                     connection: connection, requestUpdate: update)
                dismiss()
            } catch {
                if !Task.isCancelled { self.error = error.localizedDescription }
            }
        }
    }
}
