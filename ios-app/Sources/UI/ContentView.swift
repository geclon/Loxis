import Foundation
import SwiftUI
import UIKit
import UniformTypeIdentifiers

private extension BridgeLinkPresentation.Headline {
    var title: String { LoxisL10n.tr(rawValue) }


}

struct ContentView: View {
    @ObservedObject var bridge: BridgeController = .shared
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.openURL) private var openURL
    @State private var bridgeActivationCount = 0
    @State private var dismissedOutboxReceipt: UUID?
    @State private var selectedTab = WorkspaceTab.bridge
    @State private var bridgePath = NavigationPath()
    @State private var filesPath = NavigationPath()
    @State private var watchPath = NavigationPath()
    @State private var healthPath = NavigationPath()
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var updates = LoxisUpdates()
    // Own the health cache above tab/navigation lifetimes.
    @StateObject private var healthSnapshotHost = HealthSnapshotHost()
    @AppStorage("loxis.checkForUpdates") private var automaticUpdates = true

    private enum BridgeDestination: Hashable { case settings, diagnostics }

    // MARK: - State Calculation

    private var link: BridgeLinkPresentation {
        BridgeLinkPresentation(running: isBridgeActive, scanning: bridge.isScanning,
                               bluetoothLinked: bridge.isConnected, proxyNegotiated: bridge.isAuthenticated,
                               controlsReady: bridge.controlsReady, internetEnabled: bridge.proxyInternetEnabled,
                               serviceUnavailable: bridge.wearProxyServiceUnavailable)
    }

    private var currentStatus: BridgeLinkPresentation.Headline { link.headline }

    private var isBridgeActive: Bool {
        bridge.isBridgeActive
    }

    // MARK: - View Body

    var body: some View {
        #if compiler(>=6.2)
        if #available(iOS 26, *) {
            tabs.tabBarMinimizeBehavior(.never)
        } else {
            tabs
        }
        #else
        tabs
        #endif
    }

    private var tabSelection: Binding<WorkspaceTab> {
        Binding(
            get: { selectedTab },
            set: { next in
                if next == selectedTab {
                    popToRoot(next)
                } else {
                    selectedTab = next
                }
            }
        )
    }

    private func popToRoot(_ tab: WorkspaceTab) {
        let animation: Animation? = reduceMotion ? nil : .spring(response: 0.34, dampingFraction: 0.86)
        withAnimation(animation) {
            switch tab {
            case .bridge:
                if !bridgePath.isEmpty { bridgePath = NavigationPath() }
            case .files:
                if !filesPath.isEmpty { filesPath = NavigationPath() }
            case .watch:
                if !watchPath.isEmpty { watchPath = NavigationPath() }
            case .health:
                if !healthPath.isEmpty { healthPath = NavigationPath() }
            }
        }
    }

    private var tabs: some View {
        TabView(selection: tabSelection) {
            WorkspacePage(title: WorkspaceTab.bridge.title, path: $bridgePath) {
                groupedBackdrop
            } content: {
                VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
                    bridgeOverview
                    if let release = updates.available {
                        LoxisUpdateCard(release: release)
                    }
                    incomingShareBanner()
                    // The authenticated Share outbox has its own post-commit receipt.
                    if bridge.watchTransferProgress?.id != bridge.outboxTransferID {
                        FilesSentNotice(transfer: bridge.watchTransferProgress)
                    }
                    networkStatus
                    BridgeTrafficSummary(metrics: bridge.metricsStore)
                        .workspacePanel()
                    bridgeControls
                }
                .navigationDestination(for: BridgeDestination.self) { route in
                    switch route {
                    case .settings: connectionSettings
                    case .diagnostics: diagnosticsPage
                    }
                }
            }
            .background { tabIconMotion(.bridge) }
            .tabItem { tabLabel(.bridge) }
            .tag(WorkspaceTab.bridge)

            WorkspacePage(title: WorkspaceTab.files.title, path: $filesPath) {
                groupedBackdrop
            } content: {
                VStack(alignment: .leading, spacing: 16) {
                    incomingShareBanner()
                    FilesWorkspaceView(bridge: bridge)
                }
            }
            .background { tabIconMotion(.files) }
            .tabItem { tabLabel(.files) }
            .tag(WorkspaceTab.files)

            WorkspacePage(title: WorkspaceTab.watch.title, path: $watchPath) {
                groupedBackdrop
            } content: {
                WatchWorkspaceView(bridge: bridge)
            }
            .background { tabIconMotion(.watch) }
            .tabItem { tabLabel(.watch) }
            .tag(WorkspaceTab.watch)

            NavigationStack(path: $healthPath) {
                HealthDashboardView(snapshotHost: healthSnapshotHost)
                    .background { groupedBackdrop }
                    .navigationTitle(WorkspaceTab.health.title)
                    .navigationBarTitleDisplayMode(.inline)
                    .privacySensitive()
                    .overlay {
                        if scenePhase == .background {
                            ZStack {
                                WorkspaceStyle.canvas.ignoresSafeArea()
                                Label(LoxisL10n.tr("health.privacy.records_hidden"), systemImage: "lock.fill")
                                    .font(.callout.weight(.medium)).foregroundStyle(.secondary)
                            }
                            .allowsHitTesting(false)
                        }
                    }
            }
            .background { tabIconMotion(.health) }
            .tabItem { tabLabel(.health) }
            .tag(WorkspaceTab.health)
        }
        .tint(BridgePalette.accent)
        .healthSnapshotLifecycle(healthSnapshotHost)
        .task(id: scenePhase == .active && automaticUpdates) {
            if scenePhase == .active && automaticUpdates { await updates.check() }
        }
    }

    private func tabLabel(_ tab: WorkspaceTab) -> some View {
        Label {
            Text(tab.title)
        } icon: {
            tab.icon
        }
    }

    private func tabIconMotion(_ tab: WorkspaceTab) -> some View {
        NativeTabIconMotion(tab: tab, active: selectedTab == tab && !reduceMotion)
            .frame(width: 0, height: 0)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }

    private var groupedBackdrop: some View {
        WorkspaceStyle.canvas.ignoresSafeArea()
    }

    private var bridgeControls: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(LoxisL10n.tr("common.controls"))
                .font(.headline)
                .accessibilityAddTraits(.isHeader)

            VStack(spacing: 0) {
                backgroundSupport
                Divider()
                NavigationLink(value: BridgeDestination.settings) {
                    bridgeDestination(LoxisL10n.tr("bridge.settings.title"), detail: LoxisL10n.tr("bridge.settings.detail"), icon: "slider.horizontal.3")
                }
                .buttonStyle(WorkspacePressStyle())
                Divider()
                NavigationLink(value: BridgeDestination.diagnostics) {
                    bridgeDestination(LoxisL10n.tr("bridge.diagnostics.title"), detail: LoxisL10n.tr("bridge.diagnostics.detail"), icon: "waveform.path.ecg")
                }
                .buttonStyle(WorkspacePressStyle())
            }
            .padding(.horizontal, WorkspaceStyle.inset)
            .padding(.vertical, 4)
            .workspaceCard()
        }
        .padding(.top, 4)
    }

    @ViewBuilder
    private func incomingShareBanner() -> some View {
        if let receipt = bridge.outboxDeliveryReceipt, dismissedOutboxReceipt != receipt.id {
            LDropDeliveryReceipt(name: receipt.fileName) { dismissedOutboxReceipt = receipt.id }
                .id(receipt.id)
        }
        let activeOutbox = bridge.watchTransferProgress.flatMap { progress -> WatchBrowserTransfer? in
            guard progress.id == bridge.outboxTransferID, progress.direction == .phoneToWatch,
                  !progress.failed, bridge.watchBrowserLoading,
                  bridge.outboxDeliveryReceipt?.id != progress.id else { return nil }
            return progress
        }
        if bridge.incomingShareStatus != nil || bridge.incomingShareQueueCount > 0 || activeOutbox != nil {
            let layout = dynamicTypeSize.isAccessibilitySize
                ? AnyLayout(VStackLayout(alignment: .leading, spacing: 4))
                : AnyLayout(HStackLayout(alignment: .firstTextBaseline, spacing: 8))
            let banner = VStack(alignment: .leading, spacing: 6) {
                layout {
                    Label(bridge.incomingShareStatus ?? LoxisL10n.tr("share.banner.queued_title"), systemImage: "square.and.arrow.up")
                        .font(.subheadline)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    if bridge.incomingShareQueueCount > 0 {
                        Text(LoxisL10n.tr("share.banner.queued_count", bridge.incomingShareQueueCount)).font(.caption.monospacedDigit())
                    }
                }
                if let progress = activeOutbox {
                    if let total = progress.totalSize, total > 0 {
                        let fraction = min(1, max(0, progress.fraction))
                        ProgressView(value: fraction)
                            .accessibilityLabel(Text(LoxisL10n.tr("watchfs.transfer.section")))
                        ViewThatFits(in: .horizontal) {
                            HStack {
                                Text(Self.outboxBytes(progress.bytesTransferred) + " / " + Self.outboxBytes(total))
                                Spacer()
                                Text(fraction, format: .percent.precision(.fractionLength(0)))
                            }
                            Text(Self.outboxBytes(progress.bytesTransferred) + " / " + Self.outboxBytes(total))
                        }.font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                    } else {
                        ProgressView()
                    }
                    if let total = progress.totalSize, progress.bytesTransferred >= total {
                        Text(LoxisL10n.tr("share.banner.confirming")).font(.caption).foregroundStyle(.secondary)
                    }
                    if !progress.verified {
                        Button(LoxisL10n.tr("ldrive.pause")) { bridge.cancelWatchTransfer() }
                            .buttonStyle(.bordered)
                    }
                } else if bridge.incomingShareQueueCount > 0, bridge.watchTransferIsActive,
                   let progress = bridge.watchTransferProgress, progress.direction == .phoneToWatch {
                    if progress.totalSize == nil { ProgressView() }
                    else { ProgressView(value: progress.fraction) }
                }
                if bridge.canRetryIncomingShares && activeOutbox == nil {
                    Button(LoxisL10n.tr("share.banner.retry_send")) { bridge.processPendingSharedQueue() }
                        .buttonStyle(.bordered)
                        .disabled(bridge.watchTransferIsActive || bridge.watchBrowserLoading || bridge.watchBleWakeInProgress)
                }
            }
            banner.workspacePanel()
        }
    }

    private static func outboxBytes(_ bytes: UInt64) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(clamping: bytes), countStyle: .file)
    }

    // MARK: - Connection

    private var networkStatus: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(LoxisL10n.tr("bridge.connection.channel"))
                .font(.headline)
                .accessibilityAddTraits(.isHeader)

            let layout = dynamicTypeSize.isAccessibilitySize
                ? AnyLayout(VStackLayout(alignment: .leading, spacing: 12))
                : AnyLayout(HStackLayout(alignment: .top, spacing: 16))
            layout {
                connectionLabel("Bluetooth", status: bluetoothConnected ? LoxisL10n.tr("bridge.connection.bt_connected") : LoxisL10n.tr("bridge.connection.bt_unconfirmed")) {
                    Image(systemName: "antenna.radiowaves.left.and.right")
                        .bridgeSignalAnimation(on: bluetoothConnected, reduceMotion: reduceMotion)
                        .foregroundStyle(bluetoothConnected ? BridgePalette.accent : .secondary)
                        .opacity(bluetoothConnected ? 1 : 0.65)
                }
                connectionLabel("SysProxy", status: LoxisL10n.tr(link.proxyStatusKey)) {
                    ProxyLockIcon(isOpen: link.proxyReady, reduceMotion: reduceMotion)
                }
            }

            Divider()
            bleReadout
        }
        .workspacePanel()
    }

    private var bluetoothConnected: Bool {
        link.bluetoothConfirmed
    }

    private var bleReadout: some View {
        let tone = bleTone
        return VStack(alignment: .leading, spacing: 7) {
            HStack(spacing: 6) {
                Image(systemName: "waveform.path.ecg")
                    .bridgeSignalAnimation(on: tone, reduceMotion: reduceMotion)
                    .foregroundStyle(bleIntervalColor)
                    .accessibilityHidden(true)
                Text(LoxisL10n.tr("bridge.ble.interval_title"))
                    .foregroundStyle(.secondary)
            }
            .font(.footnote.weight(.medium))

            if let interval = bleInterval {
                HStack(spacing: 7) {
                    Circle()
                        .fill(bleIntervalColor)
                        .frame(width: 6, height: 6)
                        .accessibilityHidden(true)
                    bleNumber(interval)
                }
                .font(.headline.monospacedDigit())
                .foregroundStyle(bleIntervalColor)
                .padding(.horizontal, 10)
                .padding(.vertical, 5)
                .background(bleIntervalColor.opacity(0.12), in: Capsule())
                .overlay {
                    Capsule()
                        .strokeBorder(bleIntervalColor.opacity(0.22))
                        .allowsHitTesting(false)
                }
                .transition(.opacity)

                if let latency = bridge.bleLatency {
                    let effective = bridge.bleEffectiveIntervalMs ?? interval * (latency + 1)
                    Text(LoxisL10n.tr("bridge.ble.latency_effective", latency, effective))
                        .font(.footnote.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
            } else {
                Text(bluetoothConnected ? LoxisL10n.tr("bridge.ble.waiting_data") : LoxisL10n.tr("bridge.ble.no_connection"))
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.secondary)
                    .transition(.opacity)
            }
        }
        .accessibilityElement(children: .combine)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.28), value: bleInterval)
    }

    private enum BleTone: Equatable {
        case unavailable, short, medium, long
    }

    private var bleTone: BleTone {
        guard let bleInterval else { return .unavailable }
        if bleInterval <= 20 { return .short }
        if bleInterval >= 90 { return .long }
        return .medium
    }

    private var bleIntervalColor: Color {
        switch bleTone {
        case .unavailable: return .secondary
        case .short: return BridgePalette.accent
        case .medium: return BridgePalette.balanced
        case .long: return BridgePalette.waiting
        }
    }

    @ViewBuilder
    private func bleNumber(_ interval: Int) -> some View {
        let value = Text(LoxisL10n.tr("bridge.ble.interval_ms", interval))
        if #available(iOS 17, *), !reduceMotion {
            value.contentTransition(.numericText(value: Double(interval)))
        } else {
            value.contentTransition(reduceMotion ? .identity : .opacity)
        }
    }

    private var bleInterval: Int? {
        bluetoothConnected ? bridge.bleIntervalMs : nil
    }

    private func connectionLabel<Icon: View>(
        _ title: String,
        status: String,
        @ViewBuilder icon: () -> Icon
    ) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                icon()
                    .frame(width: 22, height: 22)
                    .accessibilityHidden(true)
                Text(title)
            }
            .font(.subheadline.weight(.semibold))
            Text(status)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .contentTransition(.opacity)
        }
        .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
        .fixedSize(horizontal: false, vertical: true)
        .accessibilityElement(children: .combine)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: status)
    }

    private var bridgeOverview: some View {
        let statusDetail = currentStatus.activeDetailKey(controlsWereReady: bridge.controlsWereReady)
            .map { LoxisL10n.tr($0) }
        return VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 4) {
                Text(statusDetail == nil ? currentStatus.title : LoxisL10n.tr("bridge.status.active"))
                    .font(.largeTitle.weight(.semibold))
                    .contentTransition(.opacity)
                    .accessibilityAddTraits(.isHeader)
                if let statusDetail {
                    Text(statusDetail)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .contentTransition(.opacity)
                }
            }

            connectionRoute

            if let diagnostic = bridge.bridgeDiagnostic {
                diagnosticBanner(diagnostic)
                    .transition(.opacity)
            } else if currentStatus == .serviceUnavailable {
                Text(BridgeDiagnosticMapper.diagnostic(for: .sysProxyServiceUnavailable).hint)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .transition(.opacity)
            }

            mainActionButton

            if bridge.proxyInternetEnabled && bridge.wearProxyServiceUnavailable {
                Button {
                    bridge.retryWearSysProxy()
                } label: {
                    Label(LoxisL10n.tr("bridge.action.retry_sysproxy"), systemImage: "arrow.clockwise")
                        .frame(minHeight: 44)
                }
                .transition(.opacity)
            }
        }
        .workspacePanel()
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: statusDetail ?? currentStatus.title)
    }

    private func diagnosticBanner(_ diagnostic: BridgeDiagnostic) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Label(diagnostic.title, systemImage: diagnostic.severity == .error ? "exclamationmark.octagon.fill" : "exclamationmark.triangle.fill")
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(diagnostic.severity == .error ? Color.red : BridgePalette.waiting)
            Text(diagnostic.hint)
                .font(.footnote)
                .foregroundStyle(.secondary)
            if diagnostic.action == .openSettings, let settingsURL = URL(string: UIApplication.openSettingsURLString) {
                Button(LoxisL10n.tr("common.open_settings")) {
                    openURL(settingsURL)
                }
                .font(.footnote.weight(.semibold))
                .buttonStyle(.bordered)
            } else if diagnostic.action == .retryBridge && !bridge.wearProxyServiceUnavailable {
                Button {
                    bridge.retryWearSysProxy()
                } label: {
                    Label(LoxisL10n.tr("common.retry"), systemImage: "arrow.clockwise")
                }
                .font(.footnote.weight(.semibold))
                .buttonStyle(.bordered)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var connectionRoute: some View {
        let searching = currentStatus == .scanning || currentStatus == .waitingControls
        let visible = scenePhase == .active && selectedTab == .bridge
        return HStack(alignment: .top, spacing: 8) {
            routeEndpoint(LoxisL10n.tr("common.iphone"), device: .phone)
            BridgeConnectionRail(
                metrics: bridge.metricsStore, connected: bluetoothConnected, searching: searching,
                trafficEnabled: link.proxyReady, motionEnabled: visible && !reduceMotion
            )
            .frame(height: 40)
            routeEndpoint(LoxisL10n.tr("common.watch"), device: .watch)
        }
        .padding(.vertical, 3)
        .accessibilityHidden(true) // Connection state is already announced in the heading.
    }

    private func routeEndpoint(_ title: String, device: BridgeDeviceGlyph.Device) -> some View {
        VStack(spacing: 4) {
            BridgeDeviceGlyph(device: device)
                .foregroundStyle(bluetoothConnected ? WorkspaceStyle.action : Color.secondary)
                .frame(width: 35, height: 40)
            if !dynamicTypeSize.isAccessibilitySize {
                Text(title).font(.caption.weight(.medium)).foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .frame(width: dynamicTypeSize.isAccessibilitySize ? 42 : 72)
    }

    private var mainActionButton: some View {
        Button(role: isBridgeActive ? .destructive : nil) {
            bridgeActivationCount &+= 1
            if isBridgeActive {
                UIImpactFeedbackGenerator(style: .rigid).impactOccurred()
                bridge.stopBridge()
            } else {
                UIImpactFeedbackGenerator(style: .soft).impactOccurred()
                bridge.startBridge()
            }
        } label: {
            Label {
                Text(isBridgeActive ? LoxisL10n.tr("bridge.action.stop") : LoxisL10n.tr("bridge.action.start"))
                    .contentTransition(.opacity)
            } icon: {
                ZStack {
                    Image(systemName: isBridgeActive ? "stop.fill" : "play.fill")
                        .id(isBridgeActive)
                        .transition(.opacity.combined(with: .scale(scale: 0.65)))
                }
                .frame(width: 16, height: 16)
            }
            .font(.subheadline.weight(.semibold))
            .padding(.horizontal, 14)
            .padding(.vertical, 4)
            .frame(maxWidth: .infinity, minHeight: 44)
            .foregroundStyle(isBridgeActive ? Color.red : BridgePalette.accent)
            .background(
                (isBridgeActive ? Color.red : BridgePalette.accent).opacity(0.10),
                in: RoundedRectangle(cornerRadius: 13, style: .continuous)
            )
            .contentShape(Rectangle())
            .animation(reduceMotion ? nil : .easeOut(duration: 0.24), value: isBridgeActive)
        }
        .buttonStyle(BridgePowerButtonStyle(
            reduceMotion: reduceMotion,
            activationCount: bridgeActivationCount
        ))
    }

    private func bridgeDestination(_ title: String, detail: String, icon: String) -> some View {
        HStack(spacing: 12) {
            Image(systemName: icon)
                .font(.body.weight(.medium))
                .foregroundStyle(.tint)
                .frame(width: 28)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.subheadline.weight(.semibold))
                Text(detail).font(.footnote).foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            Image(systemName: "chevron.forward")
                .font(.footnote.weight(.semibold))
                .foregroundStyle(.tertiary)
                .accessibilityHidden(true)
        }
        .frame(minHeight: 54)
        .padding(.vertical, 4)
        .contentShape(Rectangle())
    }

    private var backgroundSupport: some View {
        Toggle(isOn: $bridge.keepAliveEnabled) {
            HStack(spacing: 12) {
                Image(systemName: "bolt.shield")
                    .foregroundStyle(.tint)
                    .frame(width: 28)
                    .accessibilityHidden(true)
                settingLabel(LoxisL10n.tr("bridge.keepalive.title"), detail: LoxisL10n.tr("bridge.keepalive.detail"))
                    .font(.subheadline.weight(.semibold))
            }
        }
        .frame(minHeight: 54)
        .padding(.vertical, 4)
    }

    private var connectionSettings: some View {
        Form {
            Section(LoxisL10n.tr("bridge.settings.section.ble")) {
                Toggle(isOn: $bridge.adaptivePowerEnabled) {
                    settingLabel(LoxisL10n.tr("bridge.settings.adaptive.title"), detail: LoxisL10n.tr("bridge.settings.adaptive.detail"))
                }
                Toggle(LoxisL10n.tr("bridge.settings.sleep_latency"), isOn: $bridge.sleepHighLatencyEnabled)
                    .disabled(!bridge.adaptivePowerEnabled)
            }
            Section(LoxisL10n.tr("bridge.settings.section.network")) {
                Toggle(isOn: $bridge.proxyInternetEnabled) {
                    settingLabel(LoxisL10n.tr("bridge.settings.proxy.title"), detail: LoxisL10n.tr("bridge.settings.proxy.detail"))
                }
                .disabled(bridge.watchTransferIsActive)
                Toggle(isOn: $bridge.dnsFastPathEnabled) {
                    settingLabel(LoxisL10n.tr("bridge.settings.dns_fast_path.title"), detail: LoxisL10n.tr("bridge.settings.dns_fast_path.detail"))
                }
                .disabled(!bridge.proxyInternetEnabled)
                if bridge.proxyInternetEnabled && isBridgeActive && !bridge.isScanning && !bridge.wearProxyServiceUnavailable {
                    ProxyConfigResendButton {
                        bridge.resendWearProxyConfig()
                    }
                }
            }
            LoxisUpdateSettings(updates: updates, automatic: $automaticUpdates)
        }
        .workspaceForm()
        .navigationTitle(LoxisL10n.tr("bridge.settings.nav_title"))
        .navigationBarTitleDisplayMode(.inline)
    }

    private func linkLossText(_ loss: WearSysProxyManager.LinkLoss) -> String {
        switch loss {
        case .bluetoothOff: return LoxisL10n.tr("bridge.loss.bluetooth_off")
        case .disconnected(let code):
            return LoxisL10n.tr("bridge.loss.disconnected") + (code.map { " (\($0))" } ?? "")
        case .channelClosed: return LoxisL10n.tr("bridge.loss.channel")
        case .stopped: return LoxisL10n.tr("bridge.loss.stopped")
        }
    }

    private var diagnosticsPage: some View {
        Form {
            Section(LoxisL10n.tr("bridge.diag.section.bt_sysproxy")) {
                if let date = bridge.lastProxyConnection {
                    LabeledContent(LoxisL10n.tr("bridge.diag.last_proxy"),
                                   value: date.formatted(date: .numeric, time: .standard))
                }
                if let loss = bridge.lastLinkLoss {
                    LabeledContent(LoxisL10n.tr("bridge.diag.last_disconnect"), value: linkLossText(loss))
                }
                LabeledContent(LoxisL10n.tr("bridge.diag.ble_mode"), value: bridge.adaptivePowerGearText)
                LabeledContent(LoxisL10n.tr("bridge.diag.epoch_d7"), value: bridge.adaptiveEpochText)
                LabeledContent(LoxisL10n.tr("bridge.diag.ble_params"), value: bridge.bleTelemetryDetailText)
                if bridge.wearProxyPsm > 0 {
                    LabeledContent(LoxisL10n.tr("bridge.diag.l2cap_psm"), value: "\(bridge.wearProxyPsm)")
                }
                if bridge.wearProxyBackoffSeconds > 0 {
                    LabeledContent(LoxisL10n.tr("bridge.diag.retry_in"), value: LoxisL10n.tr("bridge.diag.retry_in_sec", bridge.wearProxyBackoffSeconds))
                }
                if let diagnostic = bridge.bridgeDiagnostic {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(diagnostic.title)
                            .font(.subheadline.weight(.semibold))
                        Text(diagnostic.hint)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }
                if bridge.wearProxyServiceUnavailable && !bridge.wearProxyDiscoveredServices.isEmpty {
                    Text(bridge.wearProxyDiscoveredServices.joined(separator: ", "))
                        .font(.footnote.monospaced())
                        .textSelection(.enabled)
                        .accessibilityLabel(LoxisL10n.tr("bridge.diag.a11y.gatt_services"))
                }
            }
            Section(LoxisL10n.tr("bridge.diag.section.log")) {
                Toggle(isOn: $bridge.verboseStreamLogs) {
                    settingLabel(LoxisL10n.tr("bridge.diag.verbose_logs.title"), detail: LoxisL10n.tr("bridge.diag.verbose_logs.detail"))
                }
                LogsSectionView(
                    logsStore: bridge.logsStore,
                    wifiLogServerURL: bridge.wifiLogServerURL,
                    wifiLogServerEnabled: bridge.wifiLogServerEnabled,
                    onToggleWiFiServer: { bridge.toggleWiFiLogServer() },
                    onCopyWiFiCommand: { bridge.wifiLogDownloadCommand() },
                    onClearLogs: { bridge.clearLogs() },
                    onCopyAllLogs: { bridge.allLogsText() }
                )
            }
        }
        .workspaceForm()
        .navigationTitle(LoxisL10n.tr("bridge.diagnostics.title"))
        .navigationBarTitleDisplayMode(.inline)
    }

    private func settingLabel(_ title: String, detail: String) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title)
            Text(detail).font(.footnote).foregroundStyle(.secondary)
        }
    }

}

/// A scan sweeps only while waiting for a link. A packet traverses the rail only
/// when an observed byte counter increases; a connected idle watch has no animation.
private struct BridgeConnectionRail: View {
    @ObservedObject var metrics: BridgeMetricsStore
    let connected: Bool
    let searching: Bool
    let trafficEnabled: Bool
    let motionEnabled: Bool

    private struct Packet: Equatable {
        let start: Date
        let towardWatch: Bool
    }
    @State private var previous: [Int64]?
    @State private var packet: Packet?
    @State private var lastPulse = Date.distantPast

    var body: some View {
        ZStack {
            Capsule().fill(connected ? WorkspaceStyle.action.opacity(0.32) : Color.secondary.opacity(0.24))
                .frame(height: 2)
            if motionEnabled && !connected && searching {
                TimelineView(.animation(minimumInterval: 1.0 / 18)) { frame in
                    let phase = frame.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.6) / 1.6
                    movingMark(progress: CGFloat(phase), color: .secondary, length: 16)
                        .opacity(sin(.pi * phase))
                }
            } else if connected && trafficEnabled && motionEnabled, let packet {
                TimelineView(.animation(minimumInterval: 1.0 / 24)) { frame in
                    let progress = min(1, max(0, frame.date.timeIntervalSince(packet.start) / 0.48))
                    movingMark(progress: CGFloat(packet.towardWatch ? progress : 1 - progress),
                               color: WorkspaceStyle.action, length: 10)
                        .opacity(sin(.pi * progress))
                }
            } else if connected {
                Image(systemName: "link").font(.caption.weight(.semibold))
                    .foregroundStyle(WorkspaceStyle.action)
                    .padding(.horizontal, 5)
                    .background(WorkspaceStyle.surface)
            }
        }
        .frame(maxWidth: .infinity)
        .onAppear { previous = counters }
        .onChange(of: counters) { next in
            defer { previous = next }
            guard let previous, connected, trafficEnabled, motionEnabled,
                  next[0] >= previous[0], next[1] >= previous[1],
                  next != previous else { return }
            let now = Date()
            guard now.timeIntervalSince(lastPulse) >= 1.2 else { return }
            lastPulse = now
            packet = Packet(start: now, towardWatch: next[0] - previous[0] > next[1] - previous[1])
        }
        .onChange(of: connected && trafficEnabled && motionEnabled) { enabled in
            packet = nil
            previous = enabled ? counters : nil
        }
        .task(id: packet) {
            guard packet != nil else { return }
            do { try await Task.sleep(nanoseconds: 480_000_000) } catch { return }
            packet = nil
        }
    }

    private var counters: [Int64] { [metrics.bytesDown, metrics.bytesUp] }

    private func movingMark(progress: CGFloat, color: Color, length: CGFloat) -> some View {
        GeometryReader { proxy in
            Capsule().fill(color).frame(width: length, height: 4)
                .position(x: length / 2 + progress * max(0, proxy.size.width - length),
                          y: proxy.size.height / 2)
        }
    }
}

private struct BridgePowerButtonStyle: ButtonStyle {
    let reduceMotion: Bool
    let activationCount: Int

    @ViewBuilder
    func makeBody(configuration: Configuration) -> some View {
        let label = configuration.label
            .contentShape(Rectangle())
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.98 : 1)
            .opacity(configuration.isPressed ? 0.76 : 1)
            .animation(pressAnimation(isPressed: configuration.isPressed), value: configuration.isPressed)

        if #available(iOS 17, *), !reduceMotion {
            label.keyframeAnimator(initialValue: CGFloat(1), trigger: activationCount) { content, scale in
                content.scaleEffect(scale)
            } keyframes: { _ in
                KeyframeTrack(\.self) {
                    LinearKeyframe(CGFloat(0.93), duration: 0.08)
                    SpringKeyframe(CGFloat(1), duration: 0.30, spring: .smooth)
                }
            }
        } else {
            label
        }
    }

    private func pressAnimation(isPressed: Bool) -> Animation? {
        guard !reduceMotion else { return nil }
        return isPressed
            ? .easeOut(duration: 0.12)
            : .spring(response: 0.32, dampingFraction: 0.72)
    }
}

enum BridgePalette {
    static let accent = WorkspaceStyle.action
    static let warming = adaptive(dark: (1.00, 0.78, 0.32), light: (0.48, 0.35, 0.08))
    static let waiting = adaptive(dark: (1.00, 0.68, 0.38), light: (0.56, 0.30, 0.09))
    static let balanced = adaptive(dark: (0.71, 0.74, 1.00), light: (0.34, 0.29, 0.62))

    private static func adaptive(
        dark: (CGFloat, CGFloat, CGFloat),
        light: (CGFloat, CGFloat, CGFloat)
    ) -> Color {
        Color(uiColor: UIColor { traits in
            let (red, green, blue) = traits.userInterfaceStyle == .dark ? dark : light
            return UIColor(red: red, green: green, blue: blue, alpha: 1)
        })
    }
}

private struct ProxyConfigResendButton: View {
    let action: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var spinStartedAt: Date?

    private static let spinDuration: TimeInterval = 0.75

    var body: some View {
        Button {
            action()
            if !reduceMotion {
                spinStartedAt = Date()
            }
        } label: {
            HStack(spacing: 10) {
                TimelineView(.animation(paused: reduceMotion || spinStartedAt == nil)) { context in
                    Image(systemName: "arrow.clockwise")
                        .font(.body.weight(.semibold))
                        .rotationEffect(.degrees(angle(at: context.date)))
                        .frame(width: 25, height: 25)
                        .accessibilityHidden(true)
                }

                Text(LoxisL10n.tr("bridge.settings.resend_proxy_config"))
                    .fixedSize(horizontal: false, vertical: true)
            }
            .foregroundStyle(.tint)
            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
            .contentShape(Rectangle())
        }
        .buttonStyle(.borderless)
        .task(id: spinStartedAt) {
            guard let startedAt = spinStartedAt else { return }
            do {
                try await Task.sleep(nanoseconds: UInt64(Self.spinDuration * 1_000_000_000))
            } catch {
                return
            }
            if spinStartedAt == startedAt {
                spinStartedAt = nil
            }
        }
    }

    private func angle(at date: Date) -> Double {
        guard !reduceMotion, let spinStartedAt else { return 0 }
        let progress = min(max(date.timeIntervalSince(spinStartedAt) / Self.spinDuration, 0), 1)
        let eased = progress * progress * (3 - 2 * progress)
        return 360 * eased
    }
}

private extension Image {
    @ViewBuilder
    func bridgeSignalAnimation<Value: Equatable>(on value: Value, reduceMotion: Bool) -> some View {
        if #available(iOS 17, *), !reduceMotion {
            symbolEffect(.bounce.up, value: value)
        } else {
            self
        }
    }
}

private struct ProxyLockIcon: View {
    let isOpen: Bool
    let reduceMotion: Bool

    var body: some View {
        ZStack(alignment: .topLeading) {
            LockShackle(openness: isOpen ? 1 : 0)
                .stroke(style: StrokeStyle(lineWidth: 1.65, lineCap: .round, lineJoin: .round))
                .frame(width: 22, height: 22)

            RoundedRectangle(cornerRadius: 2.2)
                .strokeBorder(lineWidth: 1.65)
                .frame(width: 15, height: 10)
                .offset(x: 3.5, y: 11)
        }
        .foregroundStyle(isOpen ? BridgePalette.accent : .secondary)
        .animation(reduceMotion ? nil : .spring(response: 0.38, dampingFraction: 0.86), value: isOpen)
    }
}

private struct LockShackle: Shape {
    var openness: CGFloat

    var animatableData: CGFloat {
        get { openness }
        set { openness = newValue }
    }

    func path(in rect: CGRect) -> Path {
        let travel = openness
        func point(_ x: CGFloat, _ y: CGFloat) -> CGPoint {
            CGPoint(x: rect.minX + rect.width * x / 22, y: rect.minY + rect.height * y / 22)
        }
        var path = Path()
        path.move(to: point(6.5, 11.6))
        path.addLine(to: point(6.5, 7.6 - travel))
        path.addCurve(
            to: point(15.5 + 2.5 * travel, 7.6 - 2.6 * travel),
            control1: point(6.5, 1.5 - travel),
            control2: point(15.5 + travel, 1.5 - travel)
        )
        path.addLine(to: point(15.5 + 2.9 * travel, 11.6 - 5.6 * travel))
        return path
    }
}

/// Isolated subview for 4 Hz traffic metrics so byte/stream updates never invalidate `ContentView`.
private struct BridgeTrafficSummary: View {
    @ObservedObject var metrics: BridgeMetricsStore
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    private static let byteFormatter: ByteCountFormatter = {
        let formatter = ByteCountFormatter()
        formatter.allowedUnits = [.useBytes, .useKB, .useMB, .useGB]
        formatter.countStyle = .binary
        formatter.allowsNonnumericFormatting = false
        return formatter
    }()

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(LoxisL10n.tr("bridge.traffic.title")).font(.headline).accessibilityAddTraits(.isHeader)
            let layout = dynamicTypeSize.isAccessibilitySize
                ? AnyLayout(VStackLayout(alignment: .leading, spacing: 12))
                : AnyLayout(HStackLayout(alignment: .top, spacing: 12))
            layout {
                metricCell(LoxisL10n.tr("bridge.traffic.received"), value: formatBytes(metrics.bytesDown), number: Double(metrics.bytesDown), icon: "arrow.down")
                metricCell(LoxisL10n.tr("bridge.traffic.sent"), value: formatBytes(metrics.bytesUp), number: Double(metrics.bytesUp), icon: "arrow.up")
                metricCell(LoxisL10n.tr("bridge.traffic.streams"), value: "\(metrics.activeStreams)", number: Double(metrics.activeStreams), icon: "point.3.connected.trianglepath.dotted")
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func metricCell(_ title: String, value: String, number: Double, icon: String) -> some View {
        VStack(alignment: .leading, spacing: 5) {
            Label(title, systemImage: icon)
                .font(.footnote)
                .foregroundStyle(.secondary)
            Text(value)
                .font(.title2.weight(.semibold).monospacedDigit())
                .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                .minimumScaleFactor(dynamicTypeSize.isAccessibilitySize ? 1 : 0.72)
                .contentTransition(metricTransition(for: number))
                .animation(reduceMotion ? nil : .easeOut(duration: 0.2), value: value)
        }
        .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }

    private func metricTransition(for number: Double) -> ContentTransition {
        guard !reduceMotion else { return .identity }
        if #available(iOS 17, *) {
            return .numericText(value: number)
        }
        return .opacity
    }

    private func formatBytes(_ bytes: Int64) -> String {
        Self.byteFormatter.string(fromByteCount: bytes)
    }
}

/// Isolated subview for capped UI logs (max 250 lines with stable IDs) so log appends never invalidate `ContentView`.
private struct LogsSectionView: View {
    @ObservedObject var logsStore: BridgeLogsStore
    let wifiLogServerURL: String
    let wifiLogServerEnabled: Bool
    let onToggleWiFiServer: () -> Void
    let onCopyWiFiCommand: () -> String?
    let onClearLogs: () -> Void
    let onCopyAllLogs: () -> String

    @State private var logsAutoScroll: Bool = true
    @State private var parkedLogID: Int?
    @State private var didCopyWiFiURL: Bool = false
    @State private var didCopyLogs: Bool = false
    @State private var exportDocument: BridgeLogsTextDocument?
    @State private var showExporter = false
    @State private var exportFailed = false
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var hasNewLogs: Bool {
        guard !logsAutoScroll, let latest = logsStore.entries.last?.id else { return false }
        return parkedLogID != latest
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(LoxisL10n.tr("bridge.logs.events_count", logsStore.totalCount))
                    .font(.subheadline.weight(.semibold))
                Spacer()
                Menu {
                    Button {
                        UIPasteboard.general.string = onCopyAllLogs()
                        didCopyLogs = true
                        Task { @MainActor in
                            try? await Task.sleep(nanoseconds: 1_500_000_000)
                            didCopyLogs = false
                        }
                    } label: {
                        Label(LoxisL10n.tr("common.copy"), systemImage: "doc.on.doc")
                    }
                    Button(role: .destructive) {
                        onClearLogs()
                    } label: {
                        Label(LoxisL10n.tr("common.clear"), systemImage: "trash")
                    }
                } label: {
                    Image(systemName: didCopyLogs ? "checkmark" : "ellipsis.circle")
                        .frame(minWidth: 44, minHeight: 44)
                }
                .accessibilityLabel(didCopyLogs ? LoxisL10n.tr("bridge.logs.a11y.copied") : LoxisL10n.tr("bridge.logs.a11y.actions"))
            }
            Button {
                exportDocument = BridgeLogsTextDocument(text: onCopyAllLogs())
                showExporter = true
            } label: {
                Label(LoxisL10n.tr("bridge.logs.export_txt"), systemImage: "square.and.arrow.down")
                    .frame(maxWidth: .infinity, minHeight: 44)
            }
            .buttonStyle(.bordered)
            Text(LoxisL10n.tr("bridge.logs.export_detail"))
                .font(.footnote)
                .foregroundStyle(.secondary)
            wifiLogServerBar

            ScrollViewReader { proxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: 0) {
                        logEntries
                        Color.clear.frame(height: 1)
                            .id("log-end")
                            .onGeometryChange(for: Bool.self) {
                                let bottom = $0.frame(in: .named("log-viewport")).maxY
                                return bottom > 0 && bottom <= 185
                            } action: { atEnd in
                                if atEnd { logsAutoScroll = true }
                            }
                    }
                    .padding(10)
                }
                .coordinateSpace(name: "log-viewport")
                .frame(height: 185)
                .background(Color(uiColor: .systemGroupedBackground), in: RoundedRectangle(cornerRadius: 12))
                .simultaneousGesture(DragGesture(minimumDistance: 12).onChanged { drag in
                    guard logsAutoScroll, drag.translation.height > 12, logsStore.entries.count > 1 else { return }
                    parkedLogID = logsStore.entries.last?.id
                    logsAutoScroll = false
                })
                .onAppear { proxy.scrollTo("log-end", anchor: .bottom) }
                .task(id: logsStore.entries.last?.id) {
                    guard !logsStore.entries.isEmpty else {
                        logsAutoScroll = true
                        parkedLogID = nil
                        return
                    }
                    guard logsAutoScroll else { return }
                    await Task.yield()
                    if !Task.isCancelled, logsAutoScroll { proxy.scrollTo("log-end", anchor: .bottom) }
                }
                .overlay(alignment: .bottom) {
                    if hasNewLogs {
                        Button {
                            logsAutoScroll = true
                            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.30)) {
                                proxy.scrollTo("log-end", anchor: .bottom)
                            }
                        } label: {
                            Label(LoxisL10n.tr("bridge.logs.new_entries"), systemImage: "arrow.down")
                                .font(.footnote.weight(.semibold))
                                .padding(.horizontal, 12)
                                .frame(minHeight: 44)
                                .background(WorkspaceStyle.surface, in: Capsule())
                                .overlay { Capsule().strokeBorder(Color(uiColor: .separator).opacity(0.32)).allowsHitTesting(false) }
                        }
                        .buttonStyle(.plain)
                        .foregroundStyle(BridgePalette.accent)
                        .padding(.bottom, 5)
                        .transition(reduceMotion ? .identity : .opacity.combined(with: .offset(y: 6)))
                    }
                }
                .animation(reduceMotion ? nil : .easeInOut(duration: 0.20), value: hasNewLogs)
            }
        }
        .fileExporter(
            isPresented: $showExporter,
            document: exportDocument,
            contentType: .plainText,
            defaultFilename: "Loxis-iPhone-logs"
        ) { result in
            exportDocument = nil
            if case .failure(let error) = result,
               (error as? CocoaError)?.code != .userCancelled {
                exportFailed = true
            }
        }
        .alert(LoxisL10n.tr("bridge.logs.export_failed"), isPresented: $exportFailed) {
            Button(LoxisL10n.tr("common.ok"), role: .cancel) {}
        }
    }

    private var logEntries: some View {
        LazyVStack(alignment: .leading, spacing: 4) {
            if logsStore.entries.isEmpty {
                Text(LoxisL10n.tr("bridge.logs.empty"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .padding(.vertical, 16)
                    .frame(maxWidth: .infinity, alignment: .center)
            } else {
                ForEach(logsStore.entries) { entry in
                    Text(entry.text)
                        .font(.system(.caption, design: .monospaced))
                        .foregroundStyle(.primary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .id(entry.id)
                }
            }
        }
    }

    private var wifiLogServerBar: some View {
        let layout = typeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 4))
            : AnyLayout(HStackLayout(spacing: 8))
        return layout {
            HStack(spacing: 6) {
                Image(systemName: "wifi")
                    .font(.caption)
                    .foregroundStyle(wifiLogServerURL.isEmpty ? Color.secondary : Color.green)

                if wifiLogServerURL.isEmpty {
                    Text(wifiLogServerEnabled ? LoxisL10n.tr("bridge.logs.wifi_ip_unavailable") : LoxisL10n.tr("bridge.logs.wifi_disabled"))
                        .font(.system(.caption, design: .monospaced))
                        .foregroundStyle(Color.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                } else {
                    Text(wifiLogServerURL)
                        .font(.system(.caption, design: .monospaced))
                        .foregroundStyle(Color.primary)
                        .fixedSize(horizontal: false, vertical: true)
                        .textSelection(.enabled)
                }
            }

            if !typeSize.isAccessibilitySize { Spacer(minLength: 4) }

            HStack(spacing: 8) {
                if !wifiLogServerURL.isEmpty {
                    Button {
                        guard let command = onCopyWiFiCommand() else { return }
                        UIPasteboard.general.setItems(
                            [["public.utf8-plain-text": command]],
                            options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(60)]
                        )
                        didCopyWiFiURL = true
                        Task { @MainActor in
                            try? await Task.sleep(nanoseconds: 1_500_000_000)
                            didCopyWiFiURL = false
                        }
                    } label: {
                        Image(systemName: didCopyWiFiURL ? "checkmark" : "doc.on.doc")
                            .font(.caption)
                            .foregroundStyle(didCopyWiFiURL ? Color.green : WorkspaceStyle.action)
                            .frame(minWidth: 44, minHeight: 44)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(LoxisL10n.tr("bridge.logs.a11y.copy_command"))
                }

                Button(action: onToggleWiFiServer) {
                    Text(LoxisL10n.tr(wifiLogServerEnabled ? "common.turn_off" : "bridge.logs.for_15_min"))
                        .font(.caption.weight(.semibold))
                        .frame(minWidth: 44, minHeight: 44)
                }
                .buttonStyle(.plain)
                .foregroundStyle(WorkspaceStyle.action)
                .accessibilityLabel(wifiLogServerEnabled ? LoxisL10n.tr("bridge.logs.a11y.disable_wifi") : LoxisL10n.tr("bridge.logs.a11y.enable_wifi_15m"))
            }
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 4)
        .background(Color(uiColor: .systemGroupedBackground), in: RoundedRectangle(cornerRadius: 10))
    }


}

/// Value-only snapshot captured when the user explicitly requests a file.
private struct BridgeLogsTextDocument: FileDocument {
    static let readableContentTypes: [UTType] = [.plainText]
    let text: String

    init(text: String) { self.text = text }

    init(configuration: ReadConfiguration) throws {
        guard let bytes = configuration.file.regularFileContents,
              let text = String(data: bytes, encoding: .utf8) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        self.text = text
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: Data(text.utf8))
    }
}

private extension Color {
    static let slateAccent = Color(red: 0.48, green: 0.54, blue: 0.64)
}

#Preview {
    ContentView()
}

private struct LDropDeliveryReceipt: View {
    let name: String
    let dismiss: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var revealed = false

    var body: some View {
        HStack(spacing: 12) {
            ZStack {
                Circle().fill(Color.green.opacity(0.12))
                Circle().trim(from: 0, to: (revealed || reduceMotion) ? 1 : 0)
                    .stroke(.green, style: StrokeStyle(lineWidth: 2, lineCap: .round))
                    .rotationEffect(.degrees(-90))
                Image(systemName: "checkmark").font(.body.bold()).foregroundStyle(.green)
                    .scaleEffect((revealed || reduceMotion) ? 1 : 0.65)
                    .opacity((revealed || reduceMotion) ? 1 : 0)
            }.frame(width: 36, height: 36).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text(LoxisL10n.tr("watchfs.transfer.sent_to_watch")).font(.subheadline.weight(.semibold))
                Text(verbatim: name).font(.caption).foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }.accessibilityElement(children: .combine)
            Spacer(minLength: 0)
            Button(action: dismiss) { Image(systemName: "xmark.circle.fill").frame(minWidth: 44, minHeight: 44) }
                .buttonStyle(.plain).foregroundStyle(.secondary)
                .accessibilityLabel(Text(LoxisL10n.tr("watchfs.transfer.a11y_dismiss")))
        }
        .padding(.horizontal, WorkspaceStyle.inset).padding(.vertical, 8)
        .workspaceCard()
        .onAppear {
            if reduceMotion { revealed = true }
            else { withAnimation(.easeOut(duration: 0.4)) { revealed = true } }
        }
    }
}
