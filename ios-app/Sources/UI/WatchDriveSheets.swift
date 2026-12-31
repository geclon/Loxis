import SwiftUI

func driveSize(_ size: Int64) -> String {
    ByteCountFormatter.string(fromByteCount: size, countStyle: .file)
}

func driveError(_ error: Error, extracting: Bool = false) -> String {
    switch error {
    case WatchFSError.http(409): return LoxisL10n.tr("watchfs.destination.exists")
    case WatchFSError.http(404): return LoxisL10n.tr("watchfs.destination.unavailable")
    case WatchFSError.http(413) where extracting: return LoxisL10n.tr("watchfs.extract.large")
    case WatchFSError.http(400) where extracting: return LoxisL10n.tr("watchfs.extract.invalid")
    case WatchFSError.http(403): return LoxisL10n.tr("drive.forbidden")
    default: return error.localizedDescription
    }
}

struct DriveConflictPicker: View {
    @Binding var conflict: WatchDriveConflict

    var body: some View {
        Picker(LoxisL10n.tr("drive.conflict"), selection: $conflict) {
            Text(LoxisL10n.tr("drive.stop")).tag(WatchDriveConflict.fail)
            Text(LoxisL10n.tr("drive.keepBoth")).tag(WatchDriveConflict.keepBoth)
            Text(LoxisL10n.tr("drive.skip")).tag(WatchDriveConflict.skip)
            Text(LoxisL10n.tr("drive.replace")).tag(WatchDriveConflict.replace)
        }
    }
}

@MainActor
struct WatchDriveCreateView: View {
    @ObservedObject var bridge: BridgeController
    let connection: UUID
    let parent: String
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var content = ""
    @State private var busy = false
    @State private var error: String?
    @State private var conflict: WatchDriveConflict = .fail
    @State private var confirming = false

    var body: some View {
        NavigationStack {
            Form {
                TextField(LoxisL10n.tr("drive.name"), text: $name)
                    .autocorrectionDisabled().textInputAutocapitalization(.never)
                Section("UTF-8") {
                    TextEditor(text: $content)
                        .font(.body.monospaced()).frame(minHeight: 160)
                        .autocorrectionDisabled().textInputAutocapitalization(.never)
                    Text(driveSize(Int64(content.utf8.count))).font(.caption).monospacedDigit().foregroundStyle(.secondary)
                }
                DriveConflictPicker(conflict: $conflict)
                if busy { ProgressView() }
                if let error { Text(error).foregroundStyle(.red) }
            }
            .disabled(busy)
            .workspaceForm()
            .navigationTitle(LoxisL10n.tr("drive.new"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(LoxisL10n.tr("common.cancel")) { dismiss() }.disabled(busy)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(LoxisL10n.tr("common.create")) {
                        if conflict == .replace { confirming = true }
                        else { Task { await create() } }
                    }
                    .disabled(busy || name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ||
                              name.contains("/") || name == "." || name == "..")
                }
            }
            .confirmationDialog(LoxisL10n.tr("drive.confirmReplace"), isPresented: $confirming, titleVisibility: .visible) {
                Button(LoxisL10n.tr("drive.replace"), role: .destructive) { Task { await create() } }
            }
        }
        .interactiveDismissDisabled(busy)
    }

    private func create() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        do {
            let client = try bridge.watchFileActionClient(connection: connection)
            let result = try await bridge.performWatchOperation {
                try await client.createFile(path: parent, name: name, content: content, conflict: conflict)
            }
            guard result.skipped != true else {
                error = LoxisL10n.tr("drive.skipped", 1)
                return
            }
            if connection == bridge.watchConnectionID { await bridge.refreshWatchDirectory() }
            dismiss()
        } catch { self.error = driveError(error) }
    }
}

@MainActor
struct WatchDrivePropertiesView: View {
    @ObservedObject var bridge: BridgeController
    let item: WatchFSItem
    @Environment(\.dismiss) private var dismiss
    @State private var properties: WatchDriveProperties?
    @State private var error: String?

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text(item.name).font(.headline)
                    Text(item.path).font(.callout).textSelection(.enabled)
                    if let mime = item.mimeType { Text(mime).font(.caption) }
                }
                if let properties {
                    if properties.partial == true { Text(LoxisL10n.tr("drive.partial")).foregroundStyle(.secondary) }
                    if properties.isDirectory {
                        LabeledContent(LoxisL10n.tr("drive.files"), value: String(properties.fileCount))
                        LabeledContent(LoxisL10n.tr("drive.folders"), value: String(properties.directoryCount))
                    }
                } else if let error {
                    Text(error).foregroundStyle(.secondary)
                } else { ProgressView() }
                if properties != nil || !item.isDirectory {
                    LabeledContent(LoxisL10n.tr("drive.size"), value: driveSize(Int64(clamping: properties?.size ?? item.size)))
                }
                let modified = properties?.modifiedMs ?? item.modifiedMs
                if modified > 0 {
                    LabeledContent(LoxisL10n.tr("drive.modified"), value: Date(timeIntervalSince1970: Double(modified) / 1000).formatted())
                }
            }
            .workspaceForm()
            .navigationTitle(LoxisL10n.tr("drive.properties"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button(LoxisL10n.tr("common.done")) { dismiss() } }
            .task {
                do {
                    let client = try bridge.watchFileActionClient(connection: bridge.watchConnectionID)
                    properties = try await client.driveProperties(path: item.path)
                } catch { self.error = driveError(error) }
            }
        }
    }
}

@MainActor
struct WatchDriveTrashView: View {
    @ObservedObject var bridge: BridgeController
    let connection: UUID
    @Environment(\.dismiss) private var dismiss
    @State private var items: [WatchDriveTrashItem] = []
    @State private var busy = false
    @State private var error: String?
    @State private var conflict: WatchDriveConflict = .fail
    @State private var pending: WatchDriveTrashItem?
    @State private var purge = false
    @State private var confirming = false

    var body: some View {
        NavigationStack {
            List {
                DriveConflictPicker(conflict: $conflict)
                if items.isEmpty, !busy, error == nil { DriveStateRow(title: LoxisL10n.tr("watchfs.folder.empty"), icon: "trash") }
                ForEach(items) { item in
                    HStack {
                        VStack(alignment: .leading) {
                            Label(item.name, systemImage: item.isDirectory ? "folder" : "doc")
                            Text(item.path).font(.caption).foregroundStyle(.secondary)
                            Text(Date(timeIntervalSince1970: Double(item.deletedMs) / 1000).formatted()).font(.caption)
                        }
                        Spacer()
                        Menu {
                            Button(LoxisL10n.tr("drive.restore")) {
                                if conflict == .replace {
                                    pending = item
                                    purge = false
                                    confirming = true
                                } else { Task { await run(item) } }
                            }
                            Button(LoxisL10n.tr("drive.purge"), role: .destructive) {
                                pending = item
                                purge = true
                                confirming = true
                            }
                        } label: {
                            Label(LoxisL10n.tr("files.item.actions"), systemImage: "ellipsis.circle").labelStyle(.iconOnly)
                                .frame(minWidth: 44, minHeight: 44)
                        }
                    }
                }
            }
            .workspaceForm()
            .disabled(busy)
            .safeAreaInset(edge: .bottom) {
                if busy { ProgressView().padding() }
                else if let error { Text(error).foregroundStyle(.red).padding().background(.bar) }
            }
            .navigationTitle(LoxisL10n.tr("drive.trash"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button(LoxisL10n.tr("common.done")) { dismiss() }.disabled(busy) }
            .refreshable { await run() }
            .task { await run() }
            .confirmationDialog(purge ? LoxisL10n.tr("drive.purge") : LoxisL10n.tr("drive.confirmReplace"),
                                isPresented: $confirming, titleVisibility: .visible, presenting: pending) { item in
                Button(purge ? LoxisL10n.tr("drive.purge") : LoxisL10n.tr("drive.replace"), role: .destructive) {
                    Task { await run(item, permanently: purge) }
                }
            } message: { item in Text(item.path) }
        }
        .interactiveDismissDisabled(busy)
    }

    private func run(_ item: WatchDriveTrashItem? = nil, permanently: Bool = false) async {
        guard !busy else { return }
        busy = true
        error = nil
        defer { busy = false }
        do {
            let client = try bridge.watchFileActionClient(connection: connection)
            if let item {
                let skipped = try await bridge.performWatchOperation {
                    if permanently {
                        try await client.purgeItem(id: item.id)
                        return false
                    }
                    return try await client.restoreItem(id: item.id, conflict: conflict).skipped == true
                }
                if skipped {
                    error = LoxisL10n.tr("drive.skipped", 1)
                    return
                }
                items.removeAll { $0.id == item.id }
                guard connection == bridge.watchConnectionID else { return }
                await bridge.refreshWatchDirectory()
            }
            if connection == bridge.watchConnectionID { items = try await client.listTrash() }
        } catch { self.error = driveError(error) }
    }
}
