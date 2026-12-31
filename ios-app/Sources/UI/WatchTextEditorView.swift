import SwiftUI

struct WatchTextEditorTarget: Identifiable {
    let item: WatchFSItem
    let connection: UUID
    var id: String { item.path }

    static let maximumBytes = 128 * 1024
    private static let textExtensions: Set<String> = [
        "txt", "md", "csv", "tsv", "json", "xml", "html", "css", "js",
        "yaml", "yml", "ini", "conf", "cfg", "log", "srt", "vtt", "svg", "toml", "rtf",
        "py", "sh", "kt", "kts", "java", "swift", "ts", "tsx", "jsx", "c", "h", "cpp", "sql", "gradle"
    ]

    static func canEdit(_ item: WatchFSItem) -> Bool {
        guard !item.isDirectory, item.size <= UInt64(maximumBytes) else { return false }
        return item.mimeType?.hasPrefix("text/") == true
            || textExtensions.contains((item.name as NSString).pathExtension.lowercased())
    }
}

@MainActor
struct WatchTextEditorView: View {
    @ObservedObject var bridge: BridgeController
    let target: WatchTextEditorTarget
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @State private var original = ""
    @State private var sha256: String?
    @State private var error: String?
    @State private var saving = false
    @State private var conflict = false
    @State private var confirmsDiscard = false

    private var changed: Bool { !text.utf8.elementsEqual(original.utf8) }
    private var oversized: Bool { text.utf8.count > WatchTextEditorTarget.maximumBytes }
    private var connected: Bool { bridge.watchConnectionID == target.connection }

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 8) {
                if sha256 != nil {
                    WatchSyntaxEditor(text: $text, name: target.item.name)
                        .clipShape(RoundedRectangle(cornerRadius: WorkspaceStyle.radius, style: .continuous))
                        .disabled(saving)
                        .accessibilityLabel(LoxisL10n.tr("watchfs.text.edit"))
                } else if error == nil && connected {
                    ProgressView()
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
                if let message = statusMessage {
                    Label(message, systemImage: "exclamationmark.circle")
                        .foregroundStyle(.secondary)
                        .font(.footnote)
                        .padding(.horizontal)
                        .padding(.bottom, 8)
                }
            }
            .padding(WorkspaceStyle.gap)
            .background(WorkspaceStyle.canvas)
            .navigationTitle(target.item.name)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(LoxisL10n.tr("common.cancel")) {
                        if changed { confirmsDiscard = true } else { dismiss() }
                    }
                    .disabled(saving)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(LoxisL10n.tr("watchfs.text.save")) { Task { await save() } }
                        .disabled(sha256 == nil || !changed || oversized || conflict || !connected || saving || bridge.watchBrowserLoading)
                }
            }
            .alert(LoxisL10n.tr("watchfs.text.discard"), isPresented: $confirmsDiscard) {
                Button(LoxisL10n.tr("watchfs.text.discard_action"), role: .destructive) { dismiss() }
                Button(LoxisL10n.tr("watchfs.text.keep_editing"), role: .cancel) {}
            }
            .task { await load() }
        }
        .interactiveDismissDisabled(changed || saving)
    }

    private var statusMessage: String? {
        if !connected { return LoxisL10n.tr("share.status.connection_changed") }
        if oversized { return LoxisL10n.tr("watchfs.text.too_large") }
        return error
    }

    private func load() async {
        do {
            let file = try await bridge.readWatchText(item: target.item, connection: target.connection)
            guard !Task.isCancelled else { return }
            text = file.text
            original = file.text
            sha256 = file.sha256
        } catch WatchFSError.http(422) {
            error = LoxisL10n.tr("watchfs.text.invalid")
        } catch WatchFSError.http(413) {
            error = LoxisL10n.tr("watchfs.text.too_large")
        } catch {
            self.error = error.localizedDescription
        }
    }

    private func save() async {
        guard let sha256, changed, connected, !conflict, !oversized, !saving else { return }
        saving = true
        error = nil
        defer { saving = false }
        do {
            try await bridge.saveWatchText(item: target.item, connection: target.connection, text: text, sha256: sha256)
            dismiss()
        } catch WatchFSError.http(409) {
            conflict = true
            error = LoxisL10n.tr("watchfs.text.conflict")
        } catch WatchFSError.http(422) {
            error = LoxisL10n.tr("watchfs.text.invalid")
        } catch WatchFSError.http(413) {
            error = LoxisL10n.tr("watchfs.text.too_large")
        } catch {
            self.error = error.localizedDescription
        }
    }
}
