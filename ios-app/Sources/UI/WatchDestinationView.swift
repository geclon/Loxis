import SwiftUI

enum DriveAction {
    case move, copy, extract, zip, trash, duplicate

    var title: String {
        switch self {
        case .move: return LoxisL10n.tr("watchfs.move")
        case .copy: return LoxisL10n.tr("drive.copy")
        case .extract: return LoxisL10n.tr("watchfs.extract")
        case .zip: return LoxisL10n.tr("drive.compress")
        case .trash: return LoxisL10n.tr("drive.toTrash")
        case .duplicate: return LoxisL10n.tr("drive.duplicate")
        }
    }

    var icon: String {
        switch self {
        case .move: return "folder"
        case .copy: return "doc.on.doc"
        case .extract: return "archivebox"
        case .zip: return "doc.zipper"
        case .trash: return "trash"
        case .duplicate: return "plus.square.on.square"
        }
    }
}

struct WatchDestinationTarget: Identifiable {
    let id = UUID()
    let items: [WatchFSItem]
    let connection: UUID
    let source: String
    let action: DriveAction
    var initialFolder: String?
}

@MainActor
struct WatchDestinationView: View {
    @ObservedObject var bridge: BridgeController
    let target: WatchDestinationTarget
    var showEntries = false
    @Environment(\.dismiss) private var dismiss
    @State private var directory: WatchFSListResponse?
    @State private var loading = false
    @State private var submitting = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var completed = 0
    @State private var hiddenTrashRows = 0
    @State private var skipped = 0
    @State private var error: String?
    @State private var conflict: WatchDriveConflict = .fail
    @State private var archiveName = ""
    @State private var folderName = ""
    @State private var creatingFolder = false
    @State private var entries: [WatchDriveArchiveEntry]?
    @State private var selection = Set<String>()
    @State private var confirmingReplace = false

    private var needsFolder: Bool { target.action != .trash && target.action != .duplicate }
    private var connected: Bool { bridge.watchConnectionID == target.connection }
    private var finished: Bool { completed == target.items.count }
    private var destination: String { directory?.path ?? target.source }
    private var blocked: Bool {
        if loading || submitting { return true }
        if finished { return false }
        if !connected { return true }
        if needsFolder && directory == nil { return true }
        if target.action == .move && destination == target.source { return true }
        if target.action == .zip && archiveName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return true }
        return entries != nil && selection.isEmpty
    }

    var body: some View {
        NavigationStack {
            List {
                if target.action == .trash { trashReview } else { actionSummary }
                if connected, needsFolder {
                    if let directory {
                        folderSection(directory)
                    } else if !loading {
                        Button(LoxisL10n.tr("common.retry")) { Task { await load(target.initialFolder ?? target.source) } }
                    }
                }
                if target.action == .extract, connected { archiveSection }
            }
            .disabled(target.action != .trash && (loading || submitting || finished))
            .listStyle(.insetGrouped)
            .workspaceForm()
            .safeAreaInset(edge: .bottom) { footer }
            .navigationTitle(target.action.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    if target.action != .trash || !finished {
                        Button(LoxisL10n.tr("common.cancel")) { dismiss() }.disabled(submitting)
                    }
                }
            }
            .alert(LoxisL10n.tr("watchfs.folder.new_title"), isPresented: $creatingFolder) {
                TextField(LoxisL10n.tr("watchfs.folder.name_placeholder"), text: $folderName)
                Button(LoxisL10n.tr("common.create")) { Task { await load(destination, creating: folderName) } }
                    .disabled(folderName.isEmpty || folderName.contains("/") || folderName == "." || folderName == "..")
                Button(LoxisL10n.tr("common.cancel"), role: .cancel) {}
            }
            .confirmationDialog(LoxisL10n.tr("drive.confirmReplace"), isPresented: $confirmingReplace, titleVisibility: .visible) {
                Button(LoxisL10n.tr("drive.replace"), role: .destructive) { Task { await submit() } }
            }
        }
        .interactiveDismissDisabled(submitting)
        .task {
            if target.action == .zip { archiveName = (target.items.first?.name ?? "Archive") + ".zip" }
            if needsFolder { await load(target.initialFolder ?? target.source) }
            if showEntries && entries == nil && directory != nil { await listArchive() }
        }
    }

    private var actionSummary: some View {
        Section {
            if target.items.count == 1, let item = target.items.first {
                Text(item.name)
            } else {
                DisclosureGroup(LoxisL10n.tr("drive.selected", target.items.count)) {
                    ForEach(target.items) { item in Text(item.name) }
                }
            }
            if target.action == .zip {
                TextField(LoxisL10n.tr("drive.name"), text: $archiveName)
                    .autocorrectionDisabled().textInputAutocapitalization(.never)
            }
            if needsFolder { DriveConflictPicker(conflict: $conflict) }
        }
    }

    // target.items is an immutable snapshot, in the order sent to the watch.
    // Only acknowledged rows disappear; a failed row stays first on retry.
    private var trashReview: some View {
        Section {
            ForEach(hiddenTrashRows..<target.items.count, id: \.self) { index in
                let item = target.items[index]
                HStack(spacing: 12) {
                    Image(systemName: item.isDirectory ? "folder.fill" : "doc.fill")
                        .font(.title3).foregroundStyle(.tint)
                        .frame(width: 28)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(item.name).font(.body).lineLimit(nil)
                        if !item.isDirectory {
                            Text(driveSize(Int64(clamping: item.size)))
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
                .padding(.vertical, 3)
                .accessibilityElement(children: .combine)
                .modifier(TrashRowDissolve(progress: index < completed ? 1 : 0, reduceMotion: reduceMotion))
                .animation(reduceMotion ? nil : .easeOut(duration: 0.38), value: index < completed)
            }
            if finished && hiddenTrashRows >= target.items.count {
                Label(LoxisL10n.tr("drive.trash.review.moved"), systemImage: "checkmark.circle.fill")
                    .foregroundStyle(.primary)
                    .imageScale(.large)
                    .accessibilityAddTraits(.isHeader)
            }
        } header: {
            Text(LoxisL10n.tr("drive.selected", target.items.count))
        } footer: {
            Text(LoxisL10n.tr("drive.trash.review.hint"))
        }
        .task(id: completed) {
            let confirmed = completed
            guard confirmed > hiddenTrashRows else { return }
            if !reduceMotion {
                do { try await Task.sleep(nanoseconds: 400_000_000) } catch { return }
            }
            guard !Task.isCancelled else { return }
            withAnimation(reduceMotion ? nil : .easeOut(duration: 0.16)) { hiddenTrashRows = confirmed }
        }
    }

    private var footer: some View {
        VStack(spacing: 8) {
            if !connected {
                Text(LoxisL10n.tr("share.status.connection_changed")).foregroundStyle(.red)
            } else if let error {
                Text(error).foregroundStyle(.red)
            }
            if loading || submitting {
                if submitting && target.items.count > 1 && target.action != .zip {
                    ProgressView(value: Double(completed), total: Double(target.items.count))
                    Text("\(completed) / \(target.items.count)").font(.caption.monospacedDigit())
                } else { ProgressView() }
            }
            if skipped > 0 { Text(LoxisL10n.tr("drive.skipped", skipped)) }
            Button(role: target.action == .trash && !finished ? .destructive : nil) {
                if finished { dismiss() }
                else if conflict == .replace { confirmingReplace = true }
                else { Task { await submit() } }
            } label: {
                if target.action == .trash && !finished {
                    Label(confirmTitle, systemImage: "trash")
                        .frame(maxWidth: .infinity, minHeight: 44)
                } else {
                    Text(confirmTitle).frame(maxWidth: .infinity, minHeight: 44)
                }
            }
            .buttonStyle(.borderedProminent)
            .tint(target.action == .trash && !finished ? Color.red : BridgePalette.accent)
            .disabled(blocked)
        }
        .padding(.horizontal, WorkspaceStyle.inset)
        .padding(.vertical, 8)
        .background(.bar)
        .overlay(alignment: .top) { Divider().accessibilityHidden(true) }
    }

    private var confirmTitle: String {
        if finished { return LoxisL10n.tr("common.done") }
        switch target.action {
        case .move: return LoxisL10n.tr("watchfs.move.here")
        case .extract: return LoxisL10n.tr("watchfs.extract.here")
        case .copy: return LoxisL10n.tr("drive.copyHere")
        default: return target.action.title
        }
    }

    private func folderSection(_ listing: WatchFSListResponse) -> some View {
        Section {
            Button {
                folderName = ""
                creatingFolder = true
            } label: { Label(LoxisL10n.tr("watchfs.folder.new_title"), systemImage: "folder.badge.plus") }
            if let parent = listing.parentPath {
                folder(parent, icon: "arrow.up.circle")
            } else if listing.hasAllFilesAccess {
                folder(listing.path.isEmpty ? "@loxisdrop" : "", icon: "externaldrive")
            }
            ForEach(listing.items.filter { $0.isDirectory }) { child in
                folder(child.path, title: child.name, icon: "folder")
                    .disabled(target.items.contains { $0.path == child.path })
            }
        } header: { Text(label(listing.path)).textCase(nil) }
    }

    private var archiveSection: some View {
        Section {
            if let entries {
                Button(selection.count == entries.count ? LoxisL10n.tr("common.clear") : LoxisL10n.tr("drive.selectAll")) {
                    selection = selection.count == entries.count ? [] : Set(entries.map(\.name))
                }
                ForEach(entries) { entry in
                    Button {
                        if !selection.insert(entry.name).inserted { selection.remove(entry.name) }
                    } label: {
                        HStack {
                            Image(systemName: selection.contains(entry.name) ? "checkmark.circle.fill" : "circle")
                            Label(entry.name, systemImage: entry.isDirectory ? "folder" : "doc")
                            Spacer()
                            if !entry.isDirectory, entry.size >= 0 { Text(driveSize(entry.size)).font(.caption) }
                        }
                    }
                }
            } else {
                Button(LoxisL10n.tr("drive.entries")) { Task { await listArchive() } }
            }
        }
    }

    private func label(_ path: String) -> String {
        path.isEmpty ? LoxisL10n.tr("watchfs.container.all") : path.replacingOccurrences(of: "@loxisdrop", with: "LoxisDrop")
    }

    private func folder(_ path: String, title: String? = nil, icon: String) -> some View {
        Button { Task { await load(path) } } label: { Label(title ?? label(path), systemImage: icon) }
    }

    private func listArchive() async {
        guard !loading, let item = target.items.first else { return }
        loading = true
        error = nil
        defer { loading = false }
        do {
            let client = try bridge.watchFileActionClient(connection: target.connection)
            let result = try await client.archiveEntries(path: item.path)
            entries = result
            selection = Set(result.map(\.name))
        } catch { self.error = driveError(error, extracting: true) }
    }

    private func load(_ path: String, creating name: String? = nil) async {
        guard !loading, !submitting, connected else { return }
        loading = true
        error = nil
        defer { loading = false }
        do {
            var folder = path
            if let name {
                let client = try bridge.watchFileActionClient(connection: target.connection)
                try await bridge.performWatchOperation { try await client.createDirectory(path: path, name: name) }
                folder = path.isEmpty ? name : path + "/" + name
                if path == bridge.watchCurrentPath && connected { await bridge.refreshWatchDirectory() }
            }
            directory = try await bridge.watchDestinationListing(path: folder, connection: target.connection)
        } catch { self.error = driveError(error) }
    }

    private func submit() async {
        guard !blocked, !finished else { return }
        submitting = true
        error = nil
        defer { submitting = false }
        do {
            let client = try bridge.watchFileActionClient(connection: target.connection)
            try await bridge.performWatchOperation {
                if target.action == .zip {
                    let name = archiveName.lowercased().hasSuffix(".zip") ? archiveName : archiveName + ".zip"
                    let result = try await client.createArchive(paths: target.items.map(\.path), destinationDir: destination,
                                                                name: name, conflict: conflict)
                    if result.skipped == true { skipped += 1 }
                    completed = target.items.count
                    return
                }
                for item in target.items.dropFirst(completed) {
                    try Task.checkCancellation()
                    guard connected else { throw WatchFSError.unauthorized }
                    if target.action == .trash {
                        try await client.trashItem(path: item.path)
                    } else {
                        let action: WatchFileManagerClient.DestinationAction
                        switch target.action {
                        case .move: action = .move
                        case .extract: action = .extract
                        default: action = .copy
                        }
                        let subset = entries.flatMap { listed -> [String]? in
                            selection.count == listed.count ? nil : selection.sorted()
                        }
                        let result = try await client.perform(action, path: item.path, destinationDir: destination,
                                                              conflict: target.action == .duplicate ? .keepBoth : conflict,
                                                              entries: subset)
                        if result.skipped == true { skipped += 1 }
                    }
                    completed += 1
                }
            }
        } catch {
            let message = driveError(error, extracting: target.action == .extract)
            self.error = target.items.count > 1 && !finished ? target.items[completed].name + "\n" + message : message
        }
        if connected { await bridge.refreshWatchDirectory() }
        if finished && skipped == 0 && target.action != .trash { dismiss() }
    }
}

// Runs only over a row already acknowledged by the watch. No snapshots,
// shaders, textures, or perpetual animation clock are needed.
private struct TrashRowDissolve: AnimatableModifier {
    var progress: Double
    let reduceMotion: Bool

    var animatableData: Double {
        get { progress }
        set { progress = newValue }
    }

    func body(content: Content) -> some View {
        let p = min(1, max(0, progress))
        return content
            .opacity(1 - p)
            .overlay {
                if !reduceMotion && p > 0 && p < 1 {
                    Canvas { context, size in
                        let fade = sin(.pi * p) * 0.68
                        for i in 0..<22 {
                            let seed = Double(i)
                            let x = size.width * CGFloat((seed * 0.618).truncatingRemainder(dividingBy: 1))
                            let y = size.height * CGFloat(0.25 + 0.5 * (seed * 0.414).truncatingRemainder(dividingBy: 1))
                            let dx = CGFloat(p * (5 + 10 * sin(seed)))
                            let dy = CGFloat(-p * (5 + 12 * abs(cos(seed))))
                            let width = CGFloat((i % 3) + 2)
                            let rect = CGRect(x: x + dx, y: y + dy, width: width, height: width * 0.75)
                            context.fill(Path(ellipseIn: rect), with: .color(.secondary.opacity(fade)))
                        }
                    }
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
                }
            }
    }
}
