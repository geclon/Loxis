#if os(iOS)
import SwiftUI

@MainActor
final class LoxisUpdates: ObservableObject {
    @Published private(set) var available: LoxisRelease?
    @Published private(set) var checking = false
    @Published private(set) var failed = false
    @Published private(set) var checked = false

    let installed = Bundle.main.object(forInfoDictionaryKey: "LoxisReleaseTag") as? String ?? ""
    private var nextCheck = Date.distantPast
    private let session = URLSession(configuration: .ephemeral)

    func check(force: Bool = false) async {
        guard !checking, force || Date() >= nextCheck else { return }
        checking = true
        defer { checking = false }
        do {
            var request = URLRequest(url: LoxisRelease.feed, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 12)
            request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
            request.setValue("Loxis-iOS", forHTTPHeaderField: "User-Agent")
            let (data, response) = try await session.data(for: request)
            try Task.checkCancellation()
            guard let http = response as? HTTPURLResponse, http.statusCode == 200,
                  http.url?.host == "api.github.com" else { throw LoxisRelease.CheckError.invalidFeed }
            available = try LoxisRelease.available(in: data, installed: installed)
            checked = true
            failed = false
            nextCheck = Date().addingTimeInterval(6 * 3600)
        } catch {
            guard !Task.isCancelled else { return }
            failed = true
            nextCheck = Date().addingTimeInterval(15 * 60)
        }
    }
}

struct LoxisUpdateButton: View {
    let release: LoxisRelease
    var compact = false
    @Environment(\.openURL) private var openURL
    @State private var showDownload = false

    var body: some View {
        Button {
            openURL(release.sideStoreURL) { accepted in
                if !accepted { showDownload = true }
            }
        } label: {
            if compact {
                Text(LoxisL10n.tr("update.action"))
                    .font(.subheadline.weight(.semibold))
                    .padding(.horizontal, 12)
                    .frame(minWidth: 44, minHeight: 44)
                    .foregroundStyle(WorkspaceStyle.action)
                    .background(WorkspaceStyle.action.opacity(0.12),
                                in: RoundedRectangle(cornerRadius: 13, style: .continuous))
            } else {
                Label(LoxisL10n.tr("update.install", release.tag), systemImage: "arrow.down.app")
            }
        }
        .alert(LoxisL10n.tr("update.unavailable"), isPresented: $showDownload) {
            Button(LoxisL10n.tr("update.download")) { openURL(release.ipa) }
            Button(LoxisL10n.tr("common.cancel"), role: .cancel) {}
        } message: {
            Text(LoxisL10n.tr("update.manual"))
        }
    }
}

/// Keep the actionable verb short. Version and destination remain visible
/// before the user chooses to leave Loxis for SideStore.
struct LoxisUpdateCard: View {
    let release: LoxisRelease
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let layout = typeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
            : AnyLayout(HStackLayout(alignment: .center, spacing: 12))
        layout {
            VStack(alignment: .leading, spacing: 3) {
                Text(LoxisL10n.tr("update.available")).font(.subheadline.weight(.semibold))
                Text(verbatim: "SideStore · " + release.tag)
                    .font(.caption).foregroundStyle(.secondary)
            }
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityElement(children: .combine)
            LoxisUpdateButton(release: release, compact: true)
                .buttonStyle(WorkspacePressStyle())
                .accessibilityLabel(Text(LoxisL10n.tr("update.install", release.tag)))
        }
        .workspacePanel()
    }
}

struct LoxisUpdateSettings: View {
    @ObservedObject var updates: LoxisUpdates
    @Binding var automatic: Bool

    var body: some View {
        Section("Loxis \(updates.installed)") {
            Toggle(LoxisL10n.tr("update.automatic"), isOn: $automatic)
            if let release = updates.available {
                LoxisUpdateButton(release: release)
                Link(LoxisL10n.tr("update.download"), destination: release.ipa)
            }
            Button {
                Task { await updates.check(force: true) }
            } label: {
                HStack {
                    Text(LoxisL10n.tr("update.check"))
                    if updates.checking { Spacer(); ProgressView() }
                }
            }
            .disabled(updates.checking)
            if !updates.checking {
                if updates.failed {
                    Link(LoxisL10n.tr("update.error"), destination: LoxisRelease.releases)
                } else if updates.checked && updates.available == nil {
                    Text(LoxisL10n.tr("update.current")).foregroundStyle(.secondary)
                }
            }
        }
    }
}
#endif
