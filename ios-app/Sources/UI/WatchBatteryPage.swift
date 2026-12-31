#if os(iOS)
import SwiftUI
import UIKit

extension WatchBatteryBridge.Snapshot {
    var displayValue: String {
        let percent = battery.level.map { (Double($0) / 100).formatted(.percent.precision(.fractionLength(0))) }
        let state: String?
        switch battery.charging {
        case 1: state = LoxisL10n.tr("watch.battery.charging")
        case 2: state = LoxisL10n.tr("watch.battery.full")
        case 3: state = LoxisL10n.tr("watch.battery.paused")
        default: state = battery.externalPower == true ? LoxisL10n.tr("watch.battery.on_charger") : nil
        }
        let parts = [percent, state].compactMap { $0 }
        return parts.isEmpty ? LoxisL10n.tr("watch.battery.unknown") : parts.joined(separator: " · ")
    }
}

@MainActor
struct WatchBatteryPage: View {
    @ObservedObject var battery: WatchBatteryBridge
    @ObservedObject var notifications: WatchNotificationBridge
    @AppStorage(WatchBatteryAlerts.lowKey) private var low = false
    @AppStorage(WatchBatteryAlerts.fullKey) private var full = false
    @AppStorage(WatchBatteryAlerts.lowLevelKey) private var lowLevel = WatchBatteryAlerts.defaultLowLevel
    @AppStorage(WatchBatteryAlerts.highLevelKey) private var highLevel = WatchBatteryAlerts.defaultHighLevel
    @Environment(\.openURL) private var openURL

    var body: some View {
        let levels = WatchBatteryAlerts.clamped(low: lowLevel, high: highLevel)
        Form {
            Section {
                if let snapshot = battery.snapshot {
                    VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
                        Text(snapshot.displayValue)
                            .font(.title2.weight(.semibold)).monospacedDigit()
                            .fixedSize(horizontal: false, vertical: true)
                        if let level = snapshot.battery.level, (0...100).contains(level) {
                            ProgressView(value: Double(level), total: 100)
                                .tint(WorkspaceStyle.action)
                                .accessibilityHidden(true)
                        }
                    }
                    .padding(.vertical, 8)
                    LabeledContent(LoxisL10n.tr("watch.battery.received")) {
                        Text(snapshot.receivedAt, format: .dateTime.day().month().hour().minute())
                    }
                } else {
                    Text(LoxisL10n.tr("watch.battery.no_data")).foregroundStyle(.secondary)
                }
            }
            if #available(iOS 16.2, *) {
                Section {
                    WatchBatteryLiveActivityToggle(battery: battery)
                } footer: {
                    Text(LoxisL10n.tr("watch.battery.live_activity_hint"))
                }
            }
            Section {
                Toggle(LoxisL10n.tr("watch.battery.low_alert"), isOn: $low)
                if low {
                    Stepper(value: $lowLevel, in: 1...(levels.high - 1)) {
                        Text(LoxisL10n.tr("watch.battery.threshold", levels.low))
                    }
                }
                Toggle(LoxisL10n.tr("watch.battery.full_alert"), isOn: $full)
                if full {
                    Stepper(value: $highLevel, in: (levels.low + 1)...100) {
                        Text(LoxisL10n.tr("watch.battery.threshold", levels.high))
                    }
                }
                if low || full {
                    switch notifications.authorizationStatus {
                    case .notDetermined:
                        Button(LoxisL10n.tr("watch.common.request_permission")) {
                            Task { await notifications.requestPermission() }
                        }
                    case .denied, .unavailable:
                        Text(notifications.authorizationStatus.displayText).foregroundStyle(.secondary)
                        if let url = URL(string: UIApplication.openSettingsURLString) {
                            Button(LoxisL10n.tr("common.open_settings")) { openURL(url) }
                        }
                    case .authorized: EmptyView()
                    }
                }
            } header: {
                Text(LoxisL10n.tr("watch.dest.notifications"))
            } footer: {
                Text(LoxisL10n.tr("watch.battery.alert_hint"))
            }
        }
        .workspaceForm()
        .task { await notifications.refreshAuthorizationStatus() }
    }
}

@available(iOS 16.2, *)
@MainActor
private struct WatchBatteryLiveActivityToggle: View {
    let battery: WatchBatteryBridge
    @AppStorage(WatchBatteryLiveActivity.enabledKey) private var enabled = false

    var body: some View {
        Toggle(LoxisL10n.tr("watch.battery.live_activity"), isOn: Binding(
            get: { enabled },
            set: { value in
                enabled = value
                WatchBatteryLiveActivity.shared.sync(battery.snapshot, allowStart: value)
            }
        ))
    }
}
#endif
