#if os(iOS)
import SwiftUI
import UIKit

@MainActor
struct WatchWorkspaceView: View {
    @ObservedObject private var battery: WatchBatteryBridge
    @ObservedObject private var find: FindDeviceManager
    @ObservedObject private var notifications: WatchNotificationBridge
    private let notificationFilters: NotificationFiltersModel
    @ObservedObject private var clipboard: ClipboardBridge
    @ObservedObject private var quiet: QuietModeBridge
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var findMode: UInt8 = 3
    @State private var findDuration: UInt8 = 5

    @ObservedObject private var contacts: ContactSyncCoordinator
    @ObservedObject private var reminders: ReminderSyncCoordinator
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var expandedClipboard = false
    @State private var showsCapabilities = false

    private enum Destination: Hashable {
        case battery
        case clipboard
        case notifications
        case quiet
        case contacts
        case reminders

        var title: String {
            switch self {
            case .battery: return LoxisL10n.tr("watch.feature.battery")
            case .clipboard: return LoxisL10n.tr("watch.dest.clipboard")
            case .notifications: return LoxisL10n.tr("watch.dest.notifications")
            case .quiet: return LoxisL10n.tr("watch.dest.quiet")
            case .contacts: return LoxisL10n.tr("watch.dest.contacts")
            case .reminders: return LoxisL10n.tr("watch.dest.reminders")
            }
        }
    }

    init(bridge: BridgeController) {
        _contacts = ObservedObject(wrappedValue: bridge.contactSync)
        _reminders = ObservedObject(wrappedValue: bridge.reminderSync)
        _battery = ObservedObject(wrappedValue: bridge.watchBatteryBridge)
        _find = ObservedObject(wrappedValue: bridge.findDeviceManager)
        notificationFilters = bridge.notificationFilters
        _notifications = ObservedObject(wrappedValue: bridge.watchNotificationBridge)
        _clipboard = ObservedObject(wrappedValue: bridge.clipboardBridge)
        _quiet = ObservedObject(wrappedValue: bridge.quietModeBridge)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
            findSection

            VStack(alignment: .leading, spacing: 8) {
                groupTitle(LoxisL10n.tr("common.controls"))
                VStack(spacing: 0) {
                    destination(.battery, icon: "battery.75", value: battery.snapshot?.displayValue)
                    rowDivider
                    destination(.clipboard, icon: "doc.on.clipboard",
                                value: clipboard.receivedText == nil ? nil : LoxisL10n.tr("watch.clipboard.has_text"))
                    rowDivider
                    destination(.notifications, icon: "bell", value: nil)
                    rowDivider
                    destination(.quiet, icon: quiet.isQuietModeEnabled ? "moon.fill" : "moon",
                                value: quiet.isQuietModeEnabled ? LoxisL10n.tr("watch.common.enabled") : LoxisL10n.tr("watch.common.disabled"))
                }
                .workspaceCard()
            }

            VStack(alignment: .leading, spacing: 8) {
                groupTitle(LoxisL10n.tr("watch.group.sync"))
                VStack(spacing: 0) {
                    destination(.contacts, icon: "person.crop.rectangle", value: contacts.hasActiveCall ? LoxisL10n.tr("watch.contacts.active_call") : nil)
                    rowDivider
                    destination(.reminders, icon: "checklist", value: nil)
                }
                .workspaceCard()
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .navigationDestination(for: Destination.self) { route in
            Group {
                switch route {
                case .battery: WatchBatteryPage(battery: battery, notifications: notifications)
                case .clipboard: clipboardPage
                case .notifications: NotificationFiltersPage(model: notificationFilters, notifications: notifications)
                case .quiet: Form { quietSection }.workspaceForm()
                case .contacts: WatchContactsView(coordinator: contacts)
                case .reminders: WatchRemindersView(coordinator: reminders)
                }
            }
            .navigationTitle(route.title)
            .navigationBarTitleDisplayMode(.inline)
        }
        .task(id: scenePhase) {
            guard scenePhase == .active else { return }
            contacts.refreshAuthorization()
            reminders.becameActive()
            quiet.refreshFocusStatus()
            await notifications.refreshAuthorizationStatus()
        }
        .sheet(isPresented: $showsCapabilities) {
            NavigationStack {
                List {
                    if find.isConnected, !reportedFeatures.isEmpty {
                        ForEach(reportedFeatures, id: \.symbol) { feature in
                            Label {
                                Text(verbatim: feature.title)
                                    .fixedSize(horizontal: false, vertical: true)
                            } icon: {
                                Image(systemName: feature.symbol).foregroundStyle(WorkspaceStyle.action)
                            }
                        }
                    } else {
                        Label {
                            Text(LoxisL10n.tr(find.isConnected ? "watch.capabilities.none" : "watch.capabilities.connect_hint"))
                                .fixedSize(horizontal: false, vertical: true)
                        } icon: {
                            Image(systemName: "info.circle").foregroundStyle(.secondary)
                        }
                    }
                }
                .listStyle(.insetGrouped)
                .workspaceForm()
                .navigationTitle(LoxisL10n.tr("watch.capabilities.title"))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) {
                        Button(LoxisL10n.tr("common.done")) { showsCapabilities = false }
                    }
                }
            }
            .presentationDetents(typeSize.isAccessibilitySize ? [.large] : [.medium, .large])
            .presentationDragIndicator(.visible)
        }
    }

    private var rowDivider: some View { Divider().padding(.leading, 60) }

    private func groupTitle(_ title: String) -> some View {
        Text(title).font(.headline).accessibilityAddTraits(.isHeader).padding(.top, 4)
    }

    private func destination(_ route: Destination, icon: String, value: String?) -> some View {
        NavigationLink(value: route) {
            HStack(spacing: 12) {
                Image(systemName: icon).font(.body.weight(.medium))
                    .foregroundStyle(WorkspaceStyle.action)
                    .frame(width: 32, height: 32)
                    .background(Color(uiColor: .tertiarySystemGroupedBackground),
                                in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 2) {
                    Text(route.title).font(.body.weight(.medium))
                        .fixedSize(horizontal: false, vertical: true)
                    if let value { Text(value).font(.caption).foregroundStyle(.secondary) }
                }
                Spacer()
                Image(systemName: "chevron.forward").font(.caption.weight(.semibold)).foregroundStyle(.tertiary)
                    .accessibilityHidden(true)
            }
            .padding(.vertical, 8).padding(.horizontal, WorkspaceStyle.inset)
            .frame(minHeight: 54)
            .contentShape(Rectangle())
        }
        .buttonStyle(WorkspacePressStyle())
    }

    private struct ReportedFeature {
        let mask: FeatureMask
        let title: String
        let symbol: String
    }

    /// Advertised capabilities, not a guessed list based on a watch manufacturer.
    private var reportedFeatures: [ReportedFeature] {
        let features: [ReportedFeature] = [
            .init(mask: .battery, title: LoxisL10n.tr("watch.feature.battery"), symbol: "battery.75"),
            .init(mask: .findWatch, title: LoxisL10n.tr("watch.feature.find_watch"), symbol: "speaker.wave.2"),
            .init(mask: .findPhone, title: LoxisL10n.tr("watch.feature.find_phone"), symbol: "iphone"),
            .init(mask: .notifications, title: LoxisL10n.tr("watch.filters.reverse"), symbol: "bell"),
            .init(mask: .notificationFilters, title: LoxisL10n.tr("watch.filters.direction"), symbol: "line.3.horizontal.decrease.circle"),
            .init(mask: .clipboard, title: LoxisL10n.tr("watch.dest.clipboard"), symbol: "doc.on.clipboard"),
            .init(mask: .quietMode, title: LoxisL10n.tr("watch.dest.quiet"), symbol: "moon")
        ]
        return features.filter {
            find.connection.agreedFeatures.contains($0.mask) && ($0.mask != .battery || battery.snapshot != nil)
        }
    }

    private var findSection: some View {
        let signaling = find.outgoingActive && find.outgoingStatus == .ok
        let connectionText = find.isConnected ? LoxisL10n.tr("watch.find.connected") : LoxisL10n.tr("watch.find.offline")
        return VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .center, spacing: 10) {
                if !typeSize.isAccessibilitySize {
                    FinderWatchMark(ringing: signaling)
                        .frame(width: 44, height: 48)
                }
                VStack(alignment: .leading, spacing: 3) {
                    // This negotiated feature connection does not report a model;
                    // a separate Wi-Fi/L Drive peer name can describe a different watch.
                    Text(LoxisL10n.tr("common.watch"))
                        .font(.title3.weight(.semibold))
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityAddTraits(.isHeader)
                    Text(verbatim: "Wear OS")
                        .font(.caption).foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                Button { showsCapabilities = true } label: {
                    Image(systemName: "info.circle").font(.body.weight(.medium))
                        .frame(width: 44, height: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(WorkspacePressStyle())
                .foregroundStyle(WorkspaceStyle.action)
                .accessibilityLabel(LoxisL10n.tr("watch.capabilities.title"))
            }
            HStack(spacing: 6) {
                Circle().fill(find.isConnected ? Color.green : Color.secondary)
                    .frame(width: 7, height: 7).accessibilityHidden(true)
                Text(signaling ? LoxisL10n.tr("watch.find.ringing") : connectionText)
                    .font(.footnote.weight(.medium)).foregroundStyle(.secondary)
            }
            Divider()
            if typeSize.isAccessibilitySize {
                VStack(alignment: .leading, spacing: 6) {
                    ringButton
                    signalOptions
                }
            } else {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) {
                        ringButton
                        signalOptions
                    }
                    VStack(alignment: .leading, spacing: 6) {
                        ringButton
                        signalOptions
                    }
                }
            }
            if let status = find.lastErrorOrStatusText, find.outgoingStatus != .ok {
                Text(status).font(.footnote).foregroundStyle(.secondary)
                    .transition(.opacity)
            }
            if find.incomingActive {
                Button(LoxisL10n.tr("watch.find.stop_iphone_alert"), action: find.stopIncomingFind)
                    .buttonStyle(.bordered)
            }
        }
        .workspacePanel()
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.23), value: find.outgoingActive)
    }

    private var ringButton: some View {
        Button {
            UIImpactFeedbackGenerator(style: .soft).impactOccurred()
            if find.outgoingActive { find.stopFindWatch() }
            else { find.findWatch(mode: findMode, durationSec: findDuration) }
        } label: {
            Label(find.outgoingActive ? LoxisL10n.tr("common.stop") : LoxisL10n.tr("watch.find.button"),
                  systemImage: find.outgoingActive ? "stop.fill" : "speaker.wave.2.fill")
                .font(.subheadline.weight(.semibold))
                .padding(.horizontal, 12)
                .frame(maxWidth: .infinity, minHeight: 44)
                .foregroundStyle(WorkspaceStyle.action)
                .background(WorkspaceStyle.action.opacity(0.12),
                            in: RoundedRectangle(cornerRadius: 13, style: .continuous))
        }
        .buttonStyle(WorkspacePressStyle())
        .disabled(!find.canFindWatch)
    }

    private var signalOptions: some View {
        Menu {
            findModePicker
            findDurationPicker
        } label: {
            Label(LoxisL10n.tr("watch.find.duration_short", Int(findDuration)), systemImage: "slider.horizontal.3")
                .font(.subheadline.weight(.medium).monospacedDigit())
                .padding(.horizontal, 12).frame(minWidth: 44, minHeight: 44)
                .foregroundStyle(WorkspaceStyle.action)
                .background(Color(uiColor: .tertiarySystemGroupedBackground),
                            in: RoundedRectangle(cornerRadius: 13, style: .continuous))
        }
        .buttonStyle(WorkspacePressStyle())
        .accessibilityLabel(LoxisL10n.tr("watch.find.a11y.configure"))
        .accessibilityValue(LoxisL10n.tr("watch.find.a11y.seconds", Int(findDuration)))
        .disabled(find.outgoingActive || !find.canFindWatch)
    }

    private var findModePicker: some View {
        Picker(LoxisL10n.tr("watch.find.signal_picker"), selection: $findMode) {
            Text(LoxisL10n.tr("watch.find.mode.sound")).tag(UInt8(1))
            Text(LoxisL10n.tr("watch.find.mode.vibration")).tag(UInt8(2))
            Text(LoxisL10n.tr("watch.find.mode.both")).tag(UInt8(3))
        }
        .pickerStyle(.menu)
    }

    private var findDurationPicker: some View {
        Picker(LoxisL10n.tr("watch.find.duration_picker"), selection: $findDuration) {
            ForEach(1...10, id: \.self) { seconds in
                Text(LoxisL10n.tr("watch.find.duration_short", seconds)).tag(UInt8(seconds))
            }
        }
        .pickerStyle(.menu)
    }

    private var clipboardPage: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                VStack(alignment: .leading, spacing: 6) {
                    ClipboardSendButton(clipboard: clipboard)
                        .disabled(!find.isConnected || !find.connection.agreedFeatures.contains(.clipboard))
                    if let status = clipboard.sendStatusText {
                        Text(status).font(.footnote).foregroundStyle(.secondary)
                            .contentTransition(.opacity)
                            .animation(reduceMotion ? nil : .easeInOut(duration: 0.19), value: status)
                    }
                    if clipboard.isSending, clipboard.totalParts > 1 {
                        ProgressView(value: Double(clipboard.completedParts), total: Double(clipboard.totalParts))
                        HStack {
                            Text(verbatim: "\(clipboard.completedParts) / \(clipboard.totalParts)")
                                .font(.caption.monospacedDigit())
                            Spacer()
                            Button(LoxisL10n.tr("common.cancel"), action: clipboard.cancelSend)
                        }
                    } else if find.isConnected {
                        Text(LoxisL10n.tr(find.connection.agreedFeatures.contains(.clipboardParts)
                                         ? "clipboard.capacity" : "clipboard.legacy"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .workspacePanel()

                if let received = clipboard.receivedText {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(LoxisL10n.tr("watch.clipboard.received_from_watch")).font(.caption).foregroundStyle(.secondary)
                        Text(verbatim: received)
                            .font(.callout)
                            .lineLimit(expandedClipboard ? nil : 3)
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .onChange(of: clipboard.receivedAt) { _ in expandedClipboard = false }
                        if received.count > 60 || received.contains("\n") {
                            Button(LoxisL10n.tr(expandedClipboard ? "clipboard.less" : "clipboard.more")) {
                                expandedClipboard.toggle()
                            }
                        }
                        HStack {
                            ClipboardCopyButton(action: clipboard.copyReceivedToClipboard)
                                .id(received)
                            Button(LoxisL10n.tr("common.clear"), action: clipboard.clearReceived)
                        }
                        .buttonStyle(.bordered)
                    }
                    .workspacePanel()
                }
            }
            .padding(WorkspaceStyle.inset)
            .frame(maxWidth: 580)
            .frame(maxWidth: .infinity)
        }
        .background(WorkspaceStyle.canvas.ignoresSafeArea())
        .softTopScrollEdge()
    }

    private var quietSection: some View {
        Section {
            Toggle(isOn: Binding(
                get: { quiet.isQuietModeEnabled },
                set: { quiet.setQuietMode($0, applyWatchDnd: quiet.applyWatchDnd) }
            )) {
                Label {
                    Text(LoxisL10n.tr("watch.dest.quiet"))
                } icon: {
                    ZStack(alignment: .bottom) {
                        Image(systemName: "moon")
                        Image(systemName: "moon.fill")
                            .mask(alignment: .bottom) {
                                Rectangle().scaleEffect(y: quiet.isQuietModeEnabled ? 1 : 0, anchor: .bottom)
                            }
                    }
                    .frame(width: 23, height: 24)
                    .foregroundStyle(BridgePalette.accent)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.28), value: quiet.isQuietModeEnabled)
                }
            }
            Toggle(LoxisL10n.tr("watch.quiet.apply_watch_dnd"), isOn: $quiet.applyWatchDnd)
            Text(LoxisL10n.tr("watch.quiet.ios_focus", quiet.focusDisplayText))
                .font(.footnote)
                .foregroundStyle(.secondary)
            Text(LoxisL10n.tr("watch.quiet.watch_dnd", quiet.remoteFocusDisplayText))
                .font(.footnote)
                .foregroundStyle(.secondary)
            if let status = quiet.lastSyncStatus {
                Label(status == .ok ? LoxisL10n.tr("watch.quiet.confirmed") : LoxisL10n.tr("watch.quiet.sync_failed"),
                      systemImage: status == .ok ? "checkmark.circle" : "exclamationmark.circle")
                    .font(.footnote)
                    .foregroundStyle(status == .ok ? BridgePalette.accent : Color.secondary)
                    .transition(.opacity)
            }
            DisclosureGroup(LoxisL10n.tr("watch.quiet.automations_group")) {
                VStack(alignment: .leading, spacing: 8) {
                    Text(LoxisL10n.tr("watch.quiet.work_line"))
                    Text(LoxisL10n.tr("watch.quiet.sleep_line"))
                    Text(LoxisL10n.tr("watch.quiet.shortcuts_help"))
                        .foregroundStyle(.secondary)
                }
                .font(.footnote)
                .padding(.top, 8)
            }
            .font(.subheadline)
            DisclosureGroup(LoxisL10n.tr("watch.quiet.shortcut_links")) {
                VStack(alignment: .leading, spacing: 8) {
                    shortcutLink(QuietModeBridge.enableShortcutURL)
                    shortcutLink(QuietModeBridge.disableShortcutURL)
                    shortcutLink(QuietModeBridge.toggleShortcutURL)
                }
                .padding(.top, 8)
            }
            .font(.subheadline)
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: quiet.lastSyncStatus)
    }

    private func shortcutLink(_ url: String) -> some View {
        HStack {
            Text(verbatim: url)
                .font(.caption.monospaced())
                .textSelection(.enabled)
            Spacer(minLength: 4)
            Button {
                UIPasteboard.general.string = url
            } label: {
                Image(systemName: "doc.on.doc").frame(minWidth: 44, minHeight: 44)
            }
            .buttonStyle(.bordered)
            .accessibilityLabel(LoxisL10n.tr("watch.quiet.a11y.copy_url", url))
        }
    }

}
#endif
