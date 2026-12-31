import SwiftUI

enum DriveSort: String, CaseIterable {
    case name, modified, size, type

    var label: String {
        switch self {
        case .name: return LoxisL10n.tr("drive.name")
        case .modified: return LoxisL10n.tr("drive.modified")
        case .size: return LoxisL10n.tr("drive.size")
        case .type: return LoxisL10n.tr("drive.type")
        }
    }

    func ordered(_ items: [WatchFSItem], reverse: Bool) -> [WatchFSItem] {
        items.sorted { a, b in
            if a.isDirectory != b.isDirectory { return a.isDirectory }
            let (first, second) = reverse ? (b, a) : (a, b)
            switch self {
            case .modified where first.modifiedMs != second.modifiedMs: return first.modifiedMs > second.modifiedMs
            case .size where first.size != second.size: return first.size > second.size
            case .type:
                let left = (first.name as NSString).pathExtension
                let right = (second.name as NSString).pathExtension
                let result = left.localizedStandardCompare(right)
                if result != .orderedSame { return result == .orderedAscending }
            default: break
            }
            return first.name.localizedStandardCompare(second.name) == .orderedAscending
        }
    }
}

enum DriveSheet: Identifiable {
    case preview(WatchFSItem), properties(WatchFSItem), create, trash, search

    var id: String {
        switch self {
        case .preview(let item): return "preview:" + item.path
        case .properties(let item): return "properties:" + item.path
        case .create: return "create"
        case .trash: return "trash"
        case .search: return "search"
        }
    }
}

struct DrivePlaces {
    private(set) var favorites: [String] = []
    private(set) var recent: [String] = []
    private var prefix = ""

    mutating func load(_ watch: String) {
        prefix = "drive." + watch + "."
        favorites = UserDefaults.standard.stringArray(forKey: prefix + "favorites") ?? []
        recent = UserDefaults.standard.stringArray(forKey: prefix + "recent") ?? []
    }

    mutating func toggle(_ path: String) {
        guard !prefix.isEmpty else { return }
        if favorites.contains(path) { favorites.removeAll { $0 == path } }
        else { favorites.insert(path, at: 0) }
        UserDefaults.standard.set(favorites, forKey: prefix + "favorites")
    }

    mutating func visit(_ path: String) {
        guard !prefix.isEmpty else { return }
        recent.removeAll { $0 == path }
        recent.insert(path, at: 0)
        recent = Array(recent.prefix(12))
        UserDefaults.standard.set(recent, forKey: prefix + "recent")
    }

    mutating func clear() {
        guard !prefix.isEmpty else { return }
        recent = []
        UserDefaults.standard.removeObject(forKey: prefix + "recent")
    }

    mutating func reset() {
        prefix = ""
        favorites = []
        recent = []
    }
}

@MainActor
struct WatchDriveSearchView: View {
    @ObservedObject var bridge: BridgeController
    let connection: UUID
    let includeHidden: Bool
    let navigate: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var result: WatchDriveSearch?
    @State private var error: String?
    @State private var preview: WatchFSItem?

    var body: some View {
        NavigationStack {
            List {
                if connection != bridge.watchConnectionID {
                    Text(LoxisL10n.tr("share.status.connection_changed")).foregroundStyle(.red)
                } else if let error {
                    Text(error).foregroundStyle(.red)
                } else if let result {
                    let items = result.items.filter { includeHidden || !$0.path.split(separator: "/").contains { $0.hasPrefix(".") } }
                    if items.isEmpty { DriveStateRow(title: LoxisL10n.tr("watchfs.search.no_results"), icon: "magnifyingglass") }
                    if result.truncated { Text(LoxisL10n.tr("drive.truncated")).foregroundStyle(.secondary) }
                    if result.partial == true { Text(LoxisL10n.tr("drive.partial")).foregroundStyle(.secondary) }
                    ForEach(items) { item in
                        Button {
                            if item.isDirectory {
                                dismiss()
                                navigate(item.path)
                            } else { preview = item }
                        } label: {
                            VStack(alignment: .leading) {
                                Label {
                                    Text(verbatim: item.name).font(.body.weight(.medium)).foregroundStyle(.primary)
                                } icon: {
                                    Image(systemName: item.isDirectory ? "folder.fill" : "doc")
                                }
                                Text(item.path).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        .contextMenu {
                            Button(LoxisL10n.tr("drive.parent")) {
                                dismiss()
                                navigate((item.path as NSString).deletingLastPathComponent)
                            }
                        }
                    }
                } else if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    ProgressView()
                }
            }
            .workspaceForm()
            .navigationTitle(LoxisL10n.tr("drive.search"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button(LoxisL10n.tr("common.done")) { dismiss() } }
            .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always))
            .sheet(item: $preview) { WatchDrivePreviewView(bridge: bridge, item: $0) }
            .task(id: query) {
                result = nil
                error = nil
                let term = query.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !term.isEmpty else { return }
                do {
                    try await Task.sleep(nanoseconds: 400_000_000)
                    let client = try bridge.watchFileActionClient(connection: connection)
                    let response = try await client.searchDrive(term)
                    try Task.checkCancellation()
                    result = response
                } catch {
                    if !Task.isCancelled { self.error = driveError(error) }
                }
            }
        }
    }
}
