#if canImport(SwiftUI) && os(iOS)
import SwiftUI
import UIKit

@MainActor
struct WatchRemindersView: View {
    @ObservedObject var coordinator: ReminderSyncCoordinator
    @Environment(\.openURL) private var openURL

    var body: some View {
        Form {
            if coordinator.authorizationStatus != .authorized {
                Section(LoxisL10n.tr("diag.remindersNotDetermined.title")) {
                    switch coordinator.authorizationStatus {
                    case .notDetermined:
                        if let diagnostic = BridgeDiagnosticMapper.mapRemindersAuthorization(.notDetermined) {
                            Text(diagnostic.hint)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Button(LoxisL10n.tr("reminders.allow_access")) { Task { await coordinator.requestAccess() } }
                    case .unavailable:
                        if let diagnostic = BridgeDiagnosticMapper.mapRemindersAuthorization(.unavailable) {
                            Label(diagnostic.title, systemImage: "exclamationmark.circle")
                                .font(.subheadline.weight(.semibold))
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
                    case .authorized:
                        EmptyView()
                    }
                }
            }
            Section(LoxisL10n.tr("contacts.section.sync")) {
                WatchSyncButton(isSyncing: coordinator.isSyncing, outcome: coordinator.lastOutcome) {
                    await coordinator.syncNow(manual: true)
                }
                .disabled(coordinator.authorizationStatus != .authorized)
                Toggle(LoxisL10n.tr("reminders.auto_sync"), isOn: $coordinator.autoSyncEnabled)
                    .disabled(coordinator.authorizationStatus != .authorized)
            }
            Section(LoxisL10n.tr("contacts.section.result")) {
                WatchSyncCounts(total: coordinator.total, updated: coordinator.upserts, deleted: coordinator.deletions)
                if !coordinator.status.isEmpty {
                    Text(coordinator.status).font(.footnote)
                }
            }
        }
        .workspaceForm()
    }
}
#endif
