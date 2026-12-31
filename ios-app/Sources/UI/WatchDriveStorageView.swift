import SwiftUI

@MainActor
struct WatchDriveStorageView: View {
    typealias Entry = DriveStorageReport.Entry
    @ObservedObject var bridge: BridgeController
    let connection: UUID
    var didMeasure: ((DriveStorageReport) -> Void)? = nil
    @State private var report: DriveStorageReport?
    @State private var busy = false
    @State private var message: String?
    @State private var selected = Set<String>()
    @State private var confirm = false
    @State private var duplicates = false
    @Environment(\.dismiss) private var dismiss

    private var active: [Entry] {
        guard let report else { return [] }
        let entries = report.largest + report.oldArchives + report.emptyFolders + report.duplicates.flatMap { $0 }
        var seen = Set<String>()
        return entries.filter { selected.contains($0.path) && seen.insert($0.path).inserted }
    }

    private var currentSummary: WatchStorageSummary? {
        guard connection == bridge.watchConnectionID else { return nil }
        if let report, report.totalBytes > 0, report.freeBytes <= report.totalBytes {
            return WatchStorageSummary(freeBytes: report.freeBytes, totalBytes: report.totalBytes)
        }
        return bridge.watchStorageSummary
    }

    var body: some View {
        List {
            if let summary = currentSummary {
                Section {
                    WatchCapacityCard(name: bridge.watchDeviceName ?? LoxisL10n.tr("ldrive.storage"),
                                      summary: summary, report: report, compact: false)
                } footer: {
                    if report?.partial == true { Text(LoxisL10n.tr("drive.partial")) }
                }
            }
            Section {
                NavigationLink {
                    WatchDriveAppsView(bridge: bridge)
                } label: {
                    Label(LoxisL10n.tr("driveapps.title"), systemImage: "square.grid.2x2.fill")
                }
            }
            if let message { Text(message).font(.callout).foregroundStyle(.secondary) }
            if busy {
                VStack(spacing: 8) {
                    ProgressView().accessibilityHidden(true)
                    Text(LoxisL10n.tr("storage.reading"))
                        .multilineTextAlignment(.center)
                }
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.vertical, 6)
                .accessibilityElement(children: .combine)
            }
            if let report {
                Section {
                    exportButton(report.screenshots, title: "ldrive.screenshots", icon: "camera.viewfinder")
                    exportButton(report.recordings, title: "ldrive.recordings", icon: "waveform")
                    Button { Task { await gallery() } } label: {
                        Label(LoxisL10n.tr("ldrive.gallery"), systemImage: "photo.on.rectangle")
                    }
                    .disabled(!bridge.watchHasAllFiles)
                    Button { Task { duplicates = true; await load() } } label: {
                        Label(LoxisL10n.tr("ldrive.duplicates"), systemImage: "doc.on.doc")
                    }
                } footer: { Text(LoxisL10n.tr("ldrive.limit")) }
                if duplicates {
                    if report.duplicates.isEmpty { Text(LoxisL10n.tr("ldrive.none")) }
                    ForEach(report.duplicates.indices, id: \.self) { index in
                        Section {
                            rows(report.duplicates[index])
                        } header: { Text("≈ \(index + 1) · " + driveSize(report.duplicates[index].first?.size ?? 0)) }
                    }
                }
                group("ldrive.old", report.oldArchives)
                group("ldrive.empty", report.emptyFolders)
                group("ldrive.largest", report.largest)
            }
        }
        .workspaceForm()
        .listStyle(.insetGrouped)
        .disabled(busy || connection != bridge.watchConnectionID)
        .navigationTitle(LoxisL10n.tr("ldrive.storage"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button { Task { await load() } } label: { Image(systemName: "arrow.clockwise") }.disabled(busy)
            }
        }
        .safeAreaInset(edge: .bottom) {
            if !selected.isEmpty {
                Button(role: .destructive) { confirm = true } label: {
                    Label(LoxisL10n.tr("drive.toTrash") + " (\(selected.count))", systemImage: "trash")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent).tint(.red)
                .padding(WorkspaceStyle.inset).background(WorkspaceStyle.surface).disabled(busy)
            }
        }
        .sheet(isPresented: $confirm) {
            NavigationStack {
                List {
                    Section {
                        ForEach(active) { entry in
                            HStack {
                                Image(systemName: entry.isDirectory ? "folder" : "doc")
                                    .foregroundStyle(.secondary)
                                VStack(alignment: .leading) {
                                    Text(entry.name)
                                    Text(entry.path).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                        }
                    } header: { Text(LoxisL10n.tr("drive.selected", active.count)) }
                }
                .workspaceForm()
                .navigationTitle(LoxisL10n.tr("drive.toTrash"))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(LoxisL10n.tr("common.cancel")) { confirm = false }
                    }
                }
                .safeAreaInset(edge: .bottom) {
                    Button(role: .destructive) {
                        confirm = false
                        Task { await trash() }
                    } label: {
                        Label(LoxisL10n.tr("drive.toTrash"), systemImage: "trash")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent).tint(.red)
                    .padding(WorkspaceStyle.inset).background(WorkspaceStyle.surface)
                    .disabled(active.isEmpty || connection != bridge.watchConnectionID)
                }
            }
        }
        .task { if report == nil { await load() } }
        .onChange(of: bridge.watchConnectionID) { newID in
            if newID != connection { report = nil; selected.removeAll(); confirm = false; dismiss() }
        }
    }

    private func exportButton(_ entries: [Entry], title: String, icon: String) -> some View {
        Button {
            Task {
                guard connection == bridge.watchConnectionID else { return }
                await bridge.downloadWatchItems(entries.map(\.item))
                dismiss()
            }
        } label: { Label(LoxisL10n.tr(title) + " (\(entries.count))", systemImage: icon) }
        .disabled(entries.isEmpty)
    }

    @ViewBuilder private func group(_ key: String, _ entries: [Entry]) -> some View {
        if !entries.isEmpty {
            Section {
                DisclosureGroup(LoxisL10n.tr(key) + " (\(entries.count))") { rows(entries) }
            }
        }
    }

    private func rows(_ entries: [Entry]) -> some View {
        ForEach(entries) { entry in
            Button {
                if !selected.insert(entry.path).inserted { selected.remove(entry.path) }
            } label: {
                HStack {
                    Image(systemName: selected.contains(entry.path) ? "checkmark.circle.fill" : "circle")
                    VStack(alignment: .leading) {
                        Text(verbatim: entry.name).fixedSize(horizontal: false, vertical: true)
                        Text(verbatim: entry.path).font(.caption2).foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer()
                    if !entry.isDirectory { Text(driveSize(entry.size)).font(.footnote) }
                }
            }
            .accessibilityAddTraits(selected.contains(entry.path) ? .isSelected : [])
        }
    }

    private func load() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        message = nil
        selected.removeAll()
        do {
            let client = try bridge.watchFileActionClient(connection: connection)
            let value = try await bridge.performWatchOperation { try await client.storageReport(duplicates: duplicates) }
            guard !Task.isCancelled, connection == bridge.watchConnectionID else { return }
            report = value
            didMeasure?(value)
        } catch {
            if !Task.isCancelled, connection == bridge.watchConnectionID { message = error.localizedDescription }
        }
    }

    private func gallery() async {
        busy = true
        defer { busy = false }
        do {
            let client = try bridge.watchFileActionClient(connection: connection)
            let count = try await bridge.performWatchOperation { try await client.reconcileGallery() }
            message = LoxisL10n.tr("ldrive.scanned", count)
        } catch { message = error.localizedDescription }
    }

    private func trash() async {
        let entries = active
        busy = true
        var failure: String?
        do {
            let client = try bridge.watchFileActionClient(connection: connection)
            try await bridge.performWatchOperation {
                for entry in entries {
                    try Task.checkCancellation()
                    guard connection == bridge.watchConnectionID else { throw WatchFSError.unauthorized }
                    try await client.trashUnchanged(entry)
                }
            }
        } catch { failure = error.localizedDescription }
        busy = false
        await bridge.refreshWatchDirectory()
        await load()
        if let failure { message = failure }
    }
}

// The watch reports physical capacity separately from its bounded file inventory.
// Never normalize scanned categories to the size of the scan (or call the remainder "apps").
private struct WatchCapacitySlice: Identifiable {
    let key: String
    let bytes: UInt64
    let color: Color
    var id: String { key }

    static func measured(_ summary: WatchStorageSummary, report: DriveStorageReport?) -> [Self] {
        guard summary.totalBytes > 0, summary.freeBytes <= summary.totalBytes else { return [] }
        let used = summary.totalBytes - summary.freeBytes
        let free = Self(key: "ldrive.free", bytes: summary.freeBytes, color: Color(uiColor: .systemGray4))
        let fallback = [Self(key: "storage.used", bytes: used, color: .indigo), free]
        guard let report, report.totalBytes == summary.totalBytes, report.freeBytes == summary.freeBytes else {
            return fallback.filter { $0.bytes > 0 }
        }

        let palette: [(String, Color)] = [("photos", .orange), ("video", .pink), ("audio", .purple),
                                           ("documents", .blue), ("archives", .teal)]
        var left = used
        var slices = [Self]()
        for (key, color) in palette {
            let n = report.totals[key] ?? 0
            // Real totals can change during a scan. Don't invent category sizes to make them fit.
            guard n <= left else { return fallback.filter { $0.bytes > 0 } }
            guard n > 0 else { continue }
            left -= n
            slices.append(Self(key: "ldrive." + key, bytes: n, color: color))
        }
        guard (report.totals["other"] ?? 0) <= left else { return fallback.filter { $0.bytes > 0 } }
        if left > 0 {
            slices.append(Self(key: "ldrive.other", bytes: left, color: .secondary))
        }
        if free.bytes > 0 { slices.append(free) }
        return slices
    }
}

@MainActor
struct WatchDriveCapacityLink: View {
    @ObservedObject var bridge: BridgeController
    let watchName: String
    @State private var lastReport: DriveStorageReport?

    var body: some View {
        let connection = bridge.watchConnectionID
        NavigationLink {
            WatchDriveStorageView(bridge: bridge, connection: connection) { value in
                if bridge.watchConnectionID == connection { lastReport = value }
            }
        } label: {
            if let summary = bridge.watchStorageSummary, summary.totalBytes > 0, summary.freeBytes <= summary.totalBytes {
                WatchCapacityCard(name: watchName, summary: summary, report: lastReport, compact: true)
            } else {
                Label(LoxisL10n.tr("ldrive.storage"), systemImage: "internaldrive.fill")
            }
        }
        .buttonStyle(.automatic)
    }
}

private struct WatchCapacityCard: View {
    let name: String
    let summary: WatchStorageSummary
    let report: DriveStorageReport?
    let compact: Bool

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    private var segments: [WatchCapacitySlice] {
        WatchCapacitySlice.measured(summary, report: report)
    }
    private var used: UInt64 { summary.totalBytes - min(summary.freeBytes, summary.totalBytes) }

    var body: some View {
        VStack(alignment: .leading, spacing: compact ? 7 : 13) {
            if compact {
                Label(LoxisL10n.tr("ldrive.storage"), systemImage: "internaldrive.fill")
                    .font(.headline)
            } else {
                Text(name).font(.headline)
            }
            Text(LoxisL10n.tr("storage.usedOf", driveSize(used), driveSize(summary.totalBytes)))
                .font(compact ? .caption : .subheadline).monospacedDigit()
                .foregroundStyle(.secondary)
            if !segments.isEmpty {
                GeometryReader { proxy in
                    HStack(spacing: 0) {
                        ForEach(segments) { slice in
                            Rectangle().fill(slice.color)
                                .frame(width: proxy.size.width * CGFloat(Double(slice.bytes) / Double(summary.totalBytes)))
                        }
                    }
                    .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
                }
                .frame(height: compact ? 8 : 13)
                .accessibilityHidden(true)
            }
            if !compact {
                LazyVGrid(columns: [GridItem(dynamicTypeSize.isAccessibilitySize ? .flexible() : .adaptive(minimum: 126), alignment: .leading)],
                          alignment: .leading, spacing: 9) {
                    ForEach(segments) { slice in
                        HStack(alignment: .firstTextBaseline, spacing: 6) {
                            Circle().fill(slice.color).frame(width: 8, height: 8)
                                .accessibilityHidden(true)
                            VStack(alignment: .leading, spacing: 1) {
                                Text(LoxisL10n.tr(slice.key)).font(.footnote)
                                Text(driveSize(slice.bytes)).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        .accessibilityElement(children: .combine)
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.vertical, compact ? 3 : 6)
    }
}
