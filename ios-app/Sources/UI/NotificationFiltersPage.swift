#if os(iOS)
import SwiftUI
import UIKit

/// The two directions have different sources and permissions.
@MainActor
struct NotificationFiltersPage: View {
    @ObservedObject var model: NotificationFiltersModel
    @ObservedObject var notifications: WatchNotificationBridge

    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.openURL) private var openURL
    @State private var requestingPermission = false

    var body: some View {
        Form {
            Section {
                NavigationLink {
                    PhoneToWatchFilters(model: model)
                } label: {
                    Label {
                        VStack(alignment: .leading, spacing: 3) {
                            Text(LoxisL10n.tr("watch.filters.direction"))
                            Text(LoxisL10n.tr("watch.filters.forward_detail"))
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        .padding(.vertical, 6)
                    } icon: {
                        Image("RoundWatch")
                            .renderingMode(.template)
                            .resizable().scaledToFit()
                            .frame(width: 24, height: 24)
                            .foregroundStyle(WorkspaceStyle.action)
                            .accessibilityHidden(true)
                    }
                    .accessibilityElement(children: .combine)
                }
                .accessibilityIdentifier("notifications.phoneToWatch")
            } footer: {
                Text(LoxisL10n.tr("watch.filters.history_location"))
            }

            Section {
                Toggle(LoxisL10n.tr("watch.notifications.show_on_iphone"), isOn: $notifications.isEnabled)
                    .accessibilityIdentifier("notifications.watchToPhone")
                if notifications.isEnabled {
                    permissionAction
                    if notifications.activeDismissCount > 0 {
                        Text(LoxisL10n.tr("watch.notifications.dismissible_count", notifications.activeDismissCount))
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }
            } header: {
                Text(LoxisL10n.tr("watch.filters.reverse"))
            }
        }
        .workspaceForm()
        .toolbar(.hidden, for: .tabBar)
        .task(id: scenePhase) {
            if scenePhase == .active { await notifications.refreshAuthorizationStatus() }
        }
    }

    @ViewBuilder
    private var permissionAction: some View {
        switch notifications.authorizationStatus {
        case .notDetermined:
            if let diagnostic = BridgeDiagnosticMapper.mapNotificationAuthorization(.notDetermined) {
                Text(diagnostic.hint)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            Button(LoxisL10n.tr("watch.common.request_permission")) {
                requestingPermission = true
                Task {
                    await notifications.requestPermission()
                    requestingPermission = false
                }
            }
            .disabled(requestingPermission)
        case .denied:
            if let settingsURL = URL(string: UIApplication.openSettingsURLString) {
                if let diagnostic = BridgeDiagnosticMapper.mapNotificationAuthorization(.denied) {
                    Text(diagnostic.hint)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                Button(LoxisL10n.tr("common.open_settings")) { openURL(settingsURL) }
            }
        case .authorized, .unavailable:
            EmptyView()
        }
    }
}

@MainActor
private struct PhoneToWatchFilters: View {
    @ObservedObject var model: NotificationFiltersModel
    @Environment(\.scenePhase) private var scenePhase
    @State private var search = ""
    @State private var hiddenOnly = false

    private let categories: [NotificationFilterOption] = [
        .social, .email, .schedule, .news, .health, .finance, .location, .entertainment, .voicemail, .other
    ]
    private let delivery: [NotificationFilterOption] = [.silent, .preExisting, .respectWatchDnd]

    var body: some View {
        Form {
            statusSection
            filtersBody
        }
        .workspaceForm()
        .navigationTitle(LoxisL10n.tr("watch.filters.direction"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .scrollDismissesKeyboard(.interactively)
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                Button(action: model.refresh) {
                    if model.isRefreshing {
                        ProgressView()
                    } else {
                        Label(LoxisL10n.tr("watch.filters.refresh"), systemImage: "arrow.clockwise")
                    }
                }
                .accessibilityLabel(Text(LoxisL10n.tr("watch.filters.refresh")))
                .disabled(!canRefresh || model.isSaving || model.isRefreshing)
            }
        }
        .onAppear { model.setVisible(scenePhase == .active) }
        .onChange(of: scenePhase) { model.setVisible($0 == .active) }
        .onDisappear { model.setVisible(false) }
    }

    private var statusSection: some View {
        Section {
            NotificationConnectionRow(
                title: LoxisL10n.tr("watch.filters.bridge"),
                value: LoxisL10n.tr(model.statusKey),
                alternatives: [
                    LoxisL10n.tr("watch.filters.connected"),
                    LoxisL10n.tr("watch.filters.saving"),
                    LoxisL10n.tr("watch.filters.applied"),
                    LoxisL10n.tr("watch.filters.error")
                ]
            )
        } footer: {
            if case .ready = model.phase {
                if model.refreshFailed {
                    Text(LoxisL10n.tr("watch.filters.load_failed"))
                } else if model.changeFailed {
                    Text(LoxisL10n.tr("watch.filters.change_failed"))
                }
            }
        }
    }

    @ViewBuilder
    private var filtersBody: some View {
        switch model.phase {
        case .disconnected:
            Section {
                Text(LoxisL10n.tr("watch.filters.connect"))
                    .foregroundStyle(.secondary)
            } header: {
                Text(LoxisL10n.tr("watch.filters.title"))
            }
        case .unsupported:
            Section {
                Text(LoxisL10n.tr("watch.filters.unsupported"))
                    .foregroundStyle(.secondary)
            } header: {
                Text(LoxisL10n.tr("watch.filters.title"))
            }
        case .idle, .loading:
            Section {
                ProgressView(LoxisL10n.tr("watch.filters.loading"))
            } header: {
                Text(LoxisL10n.tr("watch.filters.title"))
            }
        case .failed:
            Section {
                Text(LoxisL10n.tr("watch.filters.load_failed"))
                    .foregroundStyle(.secondary)
                Button(LoxisL10n.tr("common.retry"), action: model.refresh)
            } header: {
                Text(LoxisL10n.tr("watch.filters.title"))
            }
        case .ready(let snapshot):
            let editsDisabled = model.isSaving || model.isRefreshing || model.refreshFailed
            Section {
                DisclosureGroup(LoxisL10n.tr("watch.filters.categories")) {
                    optionRows(categories, snapshot: snapshot, disabled: editsDisabled)
                }
                DisclosureGroup(LoxisL10n.tr("watch.filters.delivery")) {
                    optionRows(delivery, snapshot: snapshot, disabled: editsDisabled)
                    Text(LoxisL10n.tr("watch.filters.gesture_note"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            appsSection(snapshot, disabled: editsDisabled)
        }
    }

    private var canRefresh: Bool {
        switch model.phase {
        case .ready: return !model.isRefreshing
        case .failed: return true
        default: return false
        }
    }

    private func appsSection(_ snapshot: NotificationFiltersModel.Snapshot, disabled: Bool) -> some View {
        let matches = snapshot.matchingApps(search).filter { !hiddenOnly || !$0.enabled }
        return Section {
            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass")
                    .foregroundStyle(.secondary)
                    .accessibilityHidden(true)
                TextField(LoxisL10n.tr("watch.filters.search"), text: $search)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .submitLabel(.search)
                if !search.isEmpty {
                    Button { search = "" } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(.secondary)
                            .frame(minWidth: 44, minHeight: 44)
                    }
                    .buttonStyle(.borderless)
                    .accessibilityLabel(LoxisL10n.tr("common.clear"))
                }
            }
            Picker(LoxisL10n.tr("watch.filters.apps"), selection: $hiddenOnly) {
                Text(LoxisL10n.tr("watch.filters.all")).tag(false)
                Text(LoxisL10n.tr("watch.filters.hidden")).tag(true)
            }
            .pickerStyle(.segmented)
            if snapshot.apps.isEmpty {
                Text(LoxisL10n.tr("watch.filters.no_apps"))
                    .foregroundStyle(.secondary)
            } else if matches.isEmpty {
                Text(LoxisL10n.tr("watch.filters.no_results"))
                    .foregroundStyle(.secondary)
            } else {
                ForEach(matches, id: \.id) { app in
                    Toggle(isOn: Binding(get: { app.enabled }, set: { model.setApp(id: app.id, enabled: $0) })) {
                        Text(verbatim: app.name)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .disabled(disabled)
                }
            }
        } header: {
            Text(LoxisL10n.tr("watch.filters.apps"))
        }
    }

    private func optionRows(
        _ options: [NotificationFilterOption], snapshot: NotificationFiltersModel.Snapshot, disabled: Bool
    ) -> some View {
        ForEach(options) { option in
            Toggle(LoxisL10n.tr(option.localizationKey), isOn: Binding(
                get: { snapshot.isEnabled(option) },
                set: { model.setOption(option, enabled: $0) }
            ))
            .disabled(disabled)
        }
    }
}

private extension NotificationFilterOption {
    var localizationKey: String {
        switch self {
        case .other: return "watch.filters.option.other"
        case .voicemail: return "watch.filters.option.voicemail"
        case .social: return "watch.filters.option.social"
        case .schedule: return "watch.filters.option.schedule"
        case .email: return "watch.filters.option.email"
        case .news: return "watch.filters.option.news"
        case .health: return "watch.filters.option.health"
        case .finance: return "watch.filters.option.finance"
        case .location: return "watch.filters.option.location"
        case .entertainment: return "watch.filters.option.entertainment"
        case .silent: return "watch.filters.option.silent"
        case .preExisting: return "watch.filters.option.preexisting"
        case .respectWatchDnd: return "watch.filters.option.dnd"
        }
    }
}
#endif
