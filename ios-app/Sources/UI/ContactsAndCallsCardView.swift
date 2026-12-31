#if canImport(SwiftUI) && os(iOS)
import SwiftUI
import UIKit

@MainActor
struct WatchContactsView: View {
    @ObservedObject var coordinator: ContactSyncCoordinator
    @Environment(\.openURL) private var openURL

    var body: some View {
        Form {
            Section(LoxisL10n.tr("contacts.section.access")) {
                Label {
                    Text(permissionText).fixedSize(horizontal: false, vertical: true)
                } icon: {
                    Image(systemName: "person.crop.circle")
                        .foregroundStyle(WorkspaceStyle.action)
                }
                if let diagnostic = BridgeDiagnosticMapper.mapContactsAuthorization(coordinator.authorizationStatus) {
                    Text(diagnostic.hint)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    if diagnostic.action == .openSettings,
                       let settingsURL = URL(string: UIApplication.openSettingsURLString) {
                        Button(LoxisL10n.tr("common.open_settings")) {
                            openURL(settingsURL)
                        }
                    }
                }
                if coordinator.authorizationStatus == .notDetermined {
                    Button(LoxisL10n.tr("watch.common.request_permission")) { Task { await coordinator.requestAccess() } }
                }
            }

            Section(LoxisL10n.tr("contacts.section.sync")) {
                WatchSyncButton(isSyncing: coordinator.isSyncing, outcome: coordinator.lastOutcome) {
                    await coordinator.syncNow(manual: true)
                }
                .disabled(coordinator.authorizationStatus != .authorized)
                Toggle(LoxisL10n.tr("contacts.auto_sync"), isOn: $coordinator.autoSyncEnabled)
                    .disabled(coordinator.authorizationStatus != .authorized)
            }
            Section(LoxisL10n.tr("contacts.section.result")) {
                WatchSyncCounts(total: coordinator.totalTrackedCount, updated: coordinator.lastUpsertsCount,
                    deleted: coordinator.lastDeletionsCount)
                if !coordinator.lastStatusText.isEmpty {
                    Text(coordinator.lastStatusText).font(.footnote)
                }
                if let date = coordinator.lastSyncDate {
                    Text(date.formatted(date: .abbreviated, time: .shortened))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            Section(LoxisL10n.tr("contacts.section.calls")) {
                Label(coordinator.hasActiveCall ? LoxisL10n.tr("watch.contacts.active_call") : LoxisL10n.tr("contacts.calls.none"), systemImage: "phone")
                    .font(.footnote)
                Text(LoxisL10n.tr("contacts.calls.pbap_hint"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
        .workspaceForm()
    }

    private var permissionText: String {
        switch coordinator.authorizationStatus {
        case .authorized: return LoxisL10n.tr("contacts.perm.authorized")
        case .notDetermined: return LoxisL10n.tr("contacts.perm.not_determined")
        case .denied: return LoxisL10n.tr("contacts.perm.denied")
        case .restricted: return LoxisL10n.tr("contacts.perm.restricted")
        case .limited: return LoxisL10n.tr("contacts.perm.limited")
        }
    }
}
#endif
