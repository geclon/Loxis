import CoreTransferable
import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

@MainActor
struct FilesWorkspaceView: View {
    @ObservedObject var bridge: BridgeController
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.openURL) private var openURL
    @Namespace private var storageTransition
    @State private var isImportingFile = false
    @State private var importFailed = false
    @State private var showsWatchBrowser = false
    @State private var fileToExport: FileExportItem?
    @State private var photoSaveFailed = false
    @State private var pickedPhotos: [PhotosPickerItem] = []
    @State private var isLoadingPhotos = false
    @State private var wifiRequest: UUID?
    @State private var wifiError: String?
    @State private var highlightedFiles: Set<URL> = []
    @State private var seenCompletedIncoming: Set<URL> = []
    @State private var liveTransferIDs: Set<String> = []
    @State private var uploadResult: UUID?

    private var snapshot: WiFiDropServerSnapshot { bridge.wifiDropSnapshot }
    private var completedIncoming: Set<URL> {
        var urls = Set(snapshot.transfers.compactMap { transfer in
            transfer.direction == .watchToPhone && transfer.status == .completed ? transfer.savedURL : nil
        })
        if let transfer = bridge.watchTransferProgress, transfer.direction == .watchToPhone,
           transfer.verified, !transfer.failed, let url = transfer.savedURL {
            urls.insert(url)
        }
        return Set(urls.map(\.standardizedFileURL))
    }

    private var verifiedUploadID: UUID? {
        guard let progress = bridge.watchTransferProgress, progress.direction == .phoneToWatch,
              progress.verified, !progress.failed else { return nil }
        return progress.id
    }

    private var currentUploadID: UUID? {
        guard let progress = bridge.watchTransferProgress, progress.direction == .phoneToWatch else { return nil }
        return progress.id
    }

    private var usesBluetooth: Bool { bridge.lDropTransportMode == .bluetoothPowerSaving }

    private var connectionState: FilesWiFiState {
        if bridge.hasSelectedFileSession { return .connected }
        if bridge.watchBleWakeInProgress || wifiRequest != nil { return .connecting }
        return .off
    }

    var body: some View {
        VStack(alignment: .leading, spacing: WorkspaceStyle.inset) {
            VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
                sectionTitle(LoxisL10n.tr("files.transport.title"))
                FilesTransportPicker(bridge: bridge)
                Divider()
                connectionStrip
            }
            .padding(WorkspaceStyle.inset)
            .workspaceCard()
            storageSection
            dropSection
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .tint(WorkspaceStyle.action)
        .fullScreenCover(isPresented: $showsWatchBrowser) { storageBrowser }
        .sheet(item: $fileToExport) { FileExportSheet(url: $0.url) }
        .alert(LoxisL10n.tr("files.alert.photo_save_failed"), isPresented: $photoSaveFailed) {
            Button(LoxisL10n.tr("common.ok"), role: .cancel) {}
        }
        .fileImporter(isPresented: $isImportingFile, allowedContentTypes: [.item]) { result in
            switch result {
            case .success(let url): bridge.sendFileViaWiFiDrop(url: url)
            case .failure(let error): importFailed = (error as? CocoaError)?.code != .userCancelled
            }
        }
        .onAppear {
            rememberLiveTransfers(snapshot.transfers)
            seenCompletedIncoming = completedIncoming
            if verifiedUploadID == nil { uploadResult = currentUploadID }
            bridge.refreshWiFiDropFiles()
        }
        .onChange(of: bridge.lDropTransportMode) { _ in
            wifiRequest = nil
            wifiError = nil
        }
        .onChange(of: snapshot.transfers, perform: rememberLiveTransfers)
        .onChange(of: completedIncoming) { completed in
            let newFiles = completed.subtracting(seenCompletedIncoming)
            seenCompletedIncoming = completed
            withAnimation(reduceMotion ? nil : .easeOut(duration: 0.20)) {
                highlightedFiles.formUnion(newFiles)
            }
        }
        .onChange(of: currentUploadID) { uploadResult = $0 }
        .task(id: uploadResult == verifiedUploadID ? verifiedUploadID : nil) {
            guard let id = verifiedUploadID, uploadResult == id else { return }
            do { try await Task.sleep(nanoseconds: 3_200_000_000) } catch { return }
            if uploadResult == id {
                withAnimation(reduceMotion ? nil : .easeOut(duration: 0.21)) { uploadResult = nil }
            }
        }
        .onChange(of: pickedPhotos) { selection in
            guard !selection.isEmpty, !isLoadingPhotos else { return }
            isLoadingPhotos = true
            importFailed = false
            Task { await stagePickedPhotos(selection) }
        }
        .onChange(of: scenePhase) { phase in
            if phase == .active { bridge.refreshWiFiDropFiles() }
        }
    }

    private var connectionStrip: some View {
        VStack(alignment: .leading, spacing: 8) {
            let layout = dynamicTypeSize.isAccessibilitySize
                ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
                : AnyLayout(HStackLayout(spacing: 12))
            layout {
                FilesTransportGlyph(state: connectionState, mode: bridge.lDropTransportMode, size: 35)
                VStack(alignment: .leading, spacing: 4) {
                    Text(LoxisL10n.tr(usesBluetooth ? "files.watch_bluetooth.title" : "files.watch_wifi.title"))
                        .font(.subheadline.weight(.semibold))
                    Text(connectionState == .off
                         ? LoxisL10n.tr("files.session.idle")
                         : connectionState.title)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .contentTransition(.opacity)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityElement(children: .combine)
                if usesBluetooth {
                    if connectionState == .connected {
                        Image(systemName: "checkmark.circle.fill")
                            .foregroundStyle(.green)
                            .accessibilityHidden(true)
                    }
                } else {
                    watchWiFiAction
                }
            }
            if !usesBluetooth, let wifiError, connectionState == .off, bridge.wifiDropDiagnostic == nil {
                Text(wifiError)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .transition(.opacity)
            }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: connectionState)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: wifiError)
    }

    private var storageSection: some View {
        VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
            sectionTitle(LoxisL10n.tr("files.storage.section"))
            storageLink
        }
    }

    @ViewBuilder
    private var storageLink: some View {
        let tile = Button {
            showsWatchBrowser = true
        } label: {
            HStack(spacing: 14) {
                Image("RoundWatch")
                    .renderingMode(.template)
                    .foregroundStyle(.tint)
                    .frame(width: 46, height: 46)
                    .background(WorkspaceStyle.action.opacity(0.09), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                    .accessibilityHidden(true)

                VStack(alignment: .leading, spacing: 4) {
                    Text(LoxisL10n.tr("files.storage.open")).font(.headline)
                    Text(bridge.hasSelectedFileSession ? (bridge.watchDeviceName ?? "") : LoxisL10n.tr(usesBluetooth ? "files.storage.bluetooth_auto" : "files.storage.wifi_auto"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)

                Image(systemName: "chevron.forward")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(.secondary)
                    .accessibilityHidden(true)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(WorkspaceStyle.inset)
            .workspaceCard()
            .contentShape(RoundedRectangle(cornerRadius: 20))
        }
        .buttonStyle(WorkspacePressStyle())

        if #available(iOS 18, *), !reduceMotion {
            tile.matchedTransitionSource(id: "watch-storage", in: storageTransition)
        } else {
            tile
        }
    }

    @ViewBuilder
    private var storageBrowser: some View {
        let browser = WatchFileBrowserView(bridge: bridge)
        if #available(iOS 18, *), !reduceMotion {
            browser.navigationTransition(.zoom(sourceID: "watch-storage", in: storageTransition))
        } else {
            browser
        }
    }

    private var watchWiFiAction: some View {
        let title: String
        switch connectionState {
        case .off: title = LoxisL10n.tr("common.connect")
        case .connecting: title = LoxisL10n.tr("common.cancel")
        case .connected: title = LoxisL10n.tr("files.session.disconnect")
        }
        return Button {
            if connectionState == .off {
                let request = UUID()
                wifiError = nil
                wifiRequest = request
                Task {
                    let connected = await bridge.wakeWatchWiFiDrop()
                    guard wifiRequest == request else { return }
                    wifiRequest = nil
                    wifiError = connected ? nil : (bridge.watchBleWakeStatus ?? LoxisL10n.tr("files.watch_wifi.connect_failed"))
                }
            } else {
                wifiRequest = nil
                wifiError = nil
                bridge.sleepWatchWiFiDrop(stopServer: true)
            }
        } label: {
            Text(title)
                .font(.footnote.weight(.semibold))
                .multilineTextAlignment(.center)
                .padding(.horizontal, 9)
                .frame(minHeight: 44)
                .contentTransition(.opacity)
        }
        .buttonStyle(WorkspacePressStyle())
        .foregroundStyle(.tint)
        .accessibilityLabel(LoxisL10n.tr("files.watch_wifi.a11y_action", title))
        .disabled(connectionState != .off && bridge.watchTransferIsActive)
    }

    private var dropSection: some View {
        VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
            VStack(alignment: .leading, spacing: 4) {
                sectionTitle(LoxisL10n.tr("files.drop.section"))
                Text(LoxisL10n.tr("files.drop.subtitle"))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }

            quickActions
            if bridge.wifiDropIsPreparingFile && !bridge.watchTransferIsActive {
                ProgressView(LoxisL10n.tr("files.drop.preparing_file"))
                    .font(.footnote)
                    .transition(.opacity)
            }
            if importFailed {
                Text(LoxisL10n.tr("files.drop.open_file_failed")).foregroundStyle(.red)
                    .font(.footnote)
            } else if let diagnostic = bridge.wifiDropDiagnostic {
                diagnosticBanner(diagnostic, detail: bridge.wifiDropFileError)
            } else if let error = bridge.wifiDropFileError {
                Text(error).foregroundStyle(.red).font(.footnote)
            }
            watchUploadProgress
            if snapshot.isRunning {
                approvals
            }
            transfers
            receivedFiles
            if !usesBluetooth { manualWiFiControls }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.22), value: bridge.wifiDropIsPreparingFile)
    }

    private var quickActions: some View {
        let layout = dynamicTypeSize.isAccessibilitySize
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 10))
            : AnyLayout(HStackLayout(alignment: .top, spacing: 10))
        return layout {
            PhotosPicker(selection: $pickedPhotos, matching: .any(of: [.images, .videos]), photoLibrary: .shared()) {
                actionTile(isLoadingPhotos ? LoxisL10n.tr("files.drop.preparing_short") : LoxisL10n.tr("files.drop.photo_video"), icon: "photo.on.rectangle")
            }
            .buttonStyle(WorkspacePressStyle())
            .disabled(isLoadingPhotos)

            Button {
                importFailed = false
                isImportingFile = true
            } label: {
                actionTile(LoxisL10n.tr("files.drop.file"), icon: "doc.badge.plus")
            }
            .buttonStyle(WorkspacePressStyle())
            .disabled(bridge.wifiDropIsPreparingFile || bridge.watchBrowserLoading || bridge.watchBleWakeInProgress)
        }
    }

    private func actionTile(_ title: String, icon: String) -> some View {
        HStack(spacing: WorkspaceStyle.gap) {
            Image(systemName: icon)
                .font(.title3.weight(.medium))
                .foregroundStyle(.tint)
                .frame(width: 28, height: 28)
                .accessibilityHidden(true)
            Text(title)
                .font(.subheadline.weight(.semibold))
                .contentTransition(.opacity)
        }
        .frame(minWidth: 0, maxWidth: .infinity, minHeight: 32, alignment: .leading)
        .padding(WorkspaceStyle.inset)
        .workspaceCard()
        .contentShape(RoundedRectangle(cornerRadius: WorkspaceStyle.radius, style: .continuous))
    }

    private func sectionTitle(_ title: String) -> some View {
        Text(title).font(.headline).accessibilityAddTraits(.isHeader)
    }

    private var manualWiFiControls: some View {
        DisclosureGroup(LoxisL10n.tr("files.drop.manual_section")) {
            VStack(alignment: .leading, spacing: 8) {
                let running = snapshot.isRunning || snapshot.isStarting
                Button(running ? LoxisL10n.tr("files.drop.stop_receiving") : LoxisL10n.tr("files.drop.start_receiving")) {
                    importFailed = false
                    bridge.toggleWiFiDrop()
                }
                .buttonStyle(.bordered)
                .disabled(bridge.watchBleWakeInProgress || bridge.watchTransferIsActive)
                Toggle(LoxisL10n.tr("files.drop.auto_accept"), isOn: $bridge.wifiDropAutoAccept)
                if snapshot.isRunning {
                    connectionDetails
                }
                if let serverDiag = BridgeDiagnosticMapper.mapWiFiDropServerError(snapshot.errorMessage) {
                    diagnosticBanner(serverDiag, detail: nil)
                } else if snapshot.errorMessage != nil {
                    Text(LoxisL10n.tr("files.drop.start_failed")).foregroundStyle(.red).font(.footnote)
                }
            }
            .padding(.top, WorkspaceStyle.gap)
        }
        .padding(WorkspaceStyle.inset)
        .workspaceCard()
    }

    private func diagnosticBanner(_ diagnostic: BridgeDiagnostic, detail: String?) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(diagnostic.title)
                .font(.footnote.weight(.semibold))
                .foregroundStyle(diagnostic.severity == .error ? Color.red : BridgePalette.waiting)
            Text(diagnostic.hint)
                .font(.caption)
                .foregroundStyle(.secondary)
            if let detail, detail != diagnostic.title, detail != diagnostic.hint {
                Text(detail)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
            if diagnostic.action == .openSettings, let settingsURL = URL(string: UIApplication.openSettingsURLString) {
                Button(LoxisL10n.tr("common.open_settings")) {
                    openURL(settingsURL)
                }
                .font(.caption.weight(.semibold))
                .buttonStyle(.bordered)
                .padding(.top, 2)
            }
        }
    }

    private func stagePickedPhotos(_ selection: [PhotosPickerItem]) async {
        let (files, failed) = await PickedWatchMedia.stage(selection)
        defer {
            PickedWatchMedia.removeStagedFiles(files)
            pickedPhotos = []
            isLoadingPhotos = false
        }
        importFailed = failed
        bridge.sendPickedItems(urlsAndNames: files)
    }

    private var connectionDetails: some View {
        VStack(alignment: .leading, spacing: 5) {
            if let url = snapshot.currentURL {
                Text(url.absoluteString).font(.footnote.monospaced()).textSelection(.enabled)
            } else {
                Text(LoxisL10n.tr("files.drop.wifi_ip_unavailable")).font(.footnote).foregroundStyle(.secondary)
            }
            HStack {
                Text(snapshot.isBonjourAdvertised ? LoxisL10n.tr("files.drop.bonjour_active") : LoxisL10n.tr("files.drop.bonjour_waiting"))
                    .foregroundStyle(.secondary)
                Spacer(minLength: 4)
                if let pin = snapshot.pin {
                    Text(LoxisL10n.tr("files.drop.pin_fmt", pin))
                        .font(.footnote.monospaced().weight(.semibold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(BridgePalette.accent.opacity(0.14), in: Capsule())
                        .textSelection(.enabled)
                }
            }
            .font(.caption)
        }
    }

    @ViewBuilder
    private var approvals: some View {
        ForEach(snapshot.pairRequests.filter { $0.status == .pending }) { pair in
            VStack(alignment: .leading, spacing: 6) {
                Text(LoxisL10n.tr("files.drop.pair_request", pair.deviceName)).font(.subheadline.weight(.semibold))
                let layout = dynamicTypeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading)) : AnyLayout(HStackLayout())
                layout {
                    Button(LoxisL10n.tr("common.allow")) { bridge.approveWiFiDropPair(pair.id) }
                        .buttonStyle(.borderedProminent)
                    Button(LoxisL10n.tr("common.decline"), role: .destructive) { bridge.declineWiFiDropPair(pair.id) }
                        .buttonStyle(.bordered)
                }
                .controlSize(.large)
            }
            .workspacePanel()
        }
        ForEach(snapshot.transfers.filter { $0.direction == .watchToPhone && $0.status == .pendingApproval }) { transfer in
            VStack(alignment: .leading, spacing: 6) {
                Text(LoxisL10n.tr("files.drop.incoming_file", transfer.fileName)).font(.subheadline.weight(.semibold))
                Text(LoxisL10n.tr("files.drop.sha256_fmt", sizeText(transfer.totalSize), String(transfer.sha256.prefix(12))))
                    .font(.caption.monospaced()).foregroundStyle(.secondary)
                let layout = dynamicTypeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading)) : AnyLayout(HStackLayout())
                layout {
                    Button(LoxisL10n.tr("common.accept")) { bridge.approveWiFiDropTransfer(transfer.id) }
                        .buttonStyle(.borderedProminent)
                    Button(LoxisL10n.tr("common.decline"), role: .destructive) { bridge.declineWiFiDropTransfer(transfer.id) }
                        .buttonStyle(.bordered)
                }
                .controlSize(.large)
            }
            .workspacePanel()
        }
    }

    @ViewBuilder
    private var watchUploadProgress: some View {
        if let progress = bridge.watchTransferProgress, progress.direction == .phoneToWatch,
           progress.id != bridge.outboxTransferID,
           !progress.verified || progress.failed || uploadResult == progress.id {
            VStack(alignment: .leading, spacing: 5) {
                Label(progress.fileName, systemImage: "arrow.up").font(.subheadline)
                FileTransferMeter(fraction: (progress.totalSize ?? 0) > 0 ? progress.fraction : nil,
                                  verified: progress.verified, failed: progress.failed)
                if progress.failed && bridge.canOfferFileRetry {
                    Button(LoxisL10n.tr("common.retry")) { Task { await bridge.retryWatchTransfer() } }
                        .buttonStyle(.borderless)
                        .frame(minHeight: 44)
                        .disabled(bridge.watchBrowserLoading || bridge.watchBleWakeInProgress)
                } else if progress.failed && !bridge.canRetryIncomingShares {
                    if bridge.watchCanRetryTransfer {
                        Text(LoxisL10n.tr("files.session.reconnect"))
                            .font(.footnote).foregroundStyle(.secondary)
                    } else {
                        Button(LoxisL10n.tr("files.session.choose_again")) {
                            importFailed = false
                            isImportingFile = true
                        }
                        .buttonStyle(.borderless)
                        .frame(minHeight: 44)
                        .disabled(bridge.wifiDropIsPreparingFile || bridge.watchBrowserLoading || bridge.watchBleWakeInProgress)
                    }
                } else if !progress.verified, !progress.failed {
                    HStack {
                        if let total = progress.totalSize, total > 0 {
                            Text(progress.fraction, format: .percent.precision(.fractionLength(0)))
                                .monospacedDigit()
                        }
                        if progress.bytesPerSecond > 0 {
                            let speed = (progress.bytesPerSecond / 1_000_000).formatted(.number.precision(.fractionLength(1)))
                            Text(LoxisL10n.tr("files.drop.speed_mb_s", speed))
                                .foregroundStyle(.secondary)
                        }
                    }
                    .font(.caption)
                    Button(LoxisL10n.tr("common.cancel"), role: .destructive) { bridge.cancelWatchTransfer() }
                        .buttonStyle(.borderless)
                        .frame(minHeight: 44)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(WorkspaceStyle.inset)
            .workspaceCard()
            .transition(.opacity)
        }
    }

    @ViewBuilder
    private var transfers: some View {
        let active = snapshot.transfers.filter { liveTransferIDs.contains($0.id) }
        let recent = snapshot.transfers.filter { !$0.status.isActive && !liveTransferIDs.contains($0.id) }.prefix(8)
        if !active.isEmpty {
            sectionTitle(LoxisL10n.tr("files.drop.transfers_title"))
            ForEach(active) { transfer in
                VStack(alignment: .leading, spacing: 5) {
                    Label(transfer.fileName, systemImage: transfer.direction == .phoneToWatch ? "arrow.up" : "arrow.down")
                        .font(.subheadline)
                    if transfer.status.isActive || transfer.status == .completed || transfer.status == .failed {
                        FileTransferMeter(fraction: progress(for: transfer), verified: transfer.status == .completed,
                                          failed: transfer.status == .failed)
                    }
                    HStack {
                        if transfer.status != .completed && transfer.status != .failed {
                            Text(statusText(transfer.status))
                        }
                        Text(sizeText(transfer.totalSize)).foregroundStyle(.secondary)
                        Spacer(minLength: 4)
                        if transfer.status.isActive {
                            Button(LoxisL10n.tr("common.cancel"), role: .destructive) { bridge.cancelWiFiDropTransfer(transfer.id) }
                                .buttonStyle(.bordered)
                        }
                    }
                    .font(.caption)
                }
                .padding(WorkspaceStyle.inset)
                .workspaceCard()
                .task(id: transfer.status.isActive) {
                    guard !transfer.status.isActive else { return }
                    do { try await Task.sleep(nanoseconds: 3_200_000_000) } catch { return }
                    withAnimation(reduceMotion ? nil : .easeOut(duration: 0.22)) { liveTransferIDs.remove(transfer.id) }
                }
            }
        }
        if !recent.isEmpty {
            DisclosureGroup(LoxisL10n.tr("files.drop.transfer_history")) {
                ForEach(recent) { transfer in
                    VStack(alignment: .leading, spacing: 4) {
                        Text(transfer.fileName).font(.subheadline)
                        Text(statusText(transfer.status) + " · " + sizeText(transfer.totalSize))
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.vertical, 5)
                }
            }
        }
    }

    private var receivedFiles: some View {
        let files = bridge.wifiDropReceivedFiles
        return VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
            Text(LoxisL10n.tr("files.received.title"))
                .font(.headline)
                .accessibilityAddTraits(.isHeader)
            LazyVStack(alignment: .leading, spacing: 0) {
                if files.isEmpty {
                    Label(LoxisL10n.tr("files.received.empty"), systemImage: "tray")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                        .padding(.horizontal, WorkspaceStyle.inset)
                        .padding(.vertical, 6)
                }
                ForEach(files, id: \.self) { url in
                    let key = url.standardizedFileURL
                    HStack(spacing: 10) {
                        ReceivedFileLabel(url: url)
                        FileExportActions(
                            url: url,
                            onSaveToFiles: { fileToExport = FileExportItem(url: url) },
                            onSaveToPhotos: BridgeController.canSaveFileToPhotos(url: url) ? {
                                Task { photoSaveFailed = !(await bridge.saveFileToPhotos(url: url)) }
                            } : nil
                        )
                    }
                    .padding(.leading, WorkspaceStyle.inset)
                    .padding(.trailing, 8)
                    .padding(.vertical, 9)
                    .background(WorkspaceStyle.action.opacity(highlightedFiles.contains(key) ? 0.07 : 0))
                    .task(id: highlightedFiles.contains(key) && !showsWatchBrowser) {
                        guard highlightedFiles.contains(key), !showsWatchBrowser else { return }
                        do { try await Task.sleep(nanoseconds: 2_400_000_000) } catch { return }
                        withAnimation(reduceMotion ? nil : .easeOut(duration: 0.34)) { highlightedFiles.remove(key) }
                    }
                    if url != files.last { Divider().padding(.leading, 70) }
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: WorkspaceStyle.radius, style: .continuous))
            .workspaceCard()
        }
        .animation(reduceMotion ? nil : .easeOut(duration: 0.22), value: files.count)
    }

    private func rememberLiveTransfers(_ transfers: [WiFiDropTransferRecord]) {
        liveTransferIDs.formIntersection(transfers.map(\.id))
        liveTransferIDs.formUnion(transfers.filter {
            $0.status.isActive && ($0.direction != .watchToPhone || $0.status != .pendingApproval)
        }.map(\.id))
    }

    private func progress(for transfer: WiFiDropTransferRecord) -> Double? {
        if transfer.status == .completed { return 1 }
        if transfer.totalSize == 0 { return nil }
        return min(1, Double(transfer.transferredBytes) / Double(transfer.totalSize))
    }

    private func sizeText(_ bytes: UInt64) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(bytes), countStyle: .file)
    }

    private func statusText(_ status: WiFiDropTransferStatus) -> String {
        switch status {
        case .pendingApproval: return LoxisL10n.tr("files.transfer_status.pending_approval")
        case .accepted: return LoxisL10n.tr("files.transfer_status.accepted")
        case .declined: return LoxisL10n.tr("files.transfer_status.declined")
        case .transferring: return LoxisL10n.tr("files.transfer_status.transferring")
        case .completed: return LoxisL10n.tr("files.transfer_status.completed")
        case .failed: return LoxisL10n.tr("files.transfer_status.failed")
        case .cancelled: return LoxisL10n.tr("files.transfer_status.cancelled")
        }
    }
}

struct PickedWatchMedia: Transferable {
    let url: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { try copy($0) }
        FileRepresentation(importedContentType: .movie) { try copy($0) }
    }

    static func stage(_ selection: [PhotosPickerItem]) async -> (files: [(url: URL, fileName: String)], failed: Bool) {
        var files: [(url: URL, fileName: String)] = []
        var failed = false
        for item in selection {
            do {
                if let media = try await item.loadTransferable(type: Self.self) {
                    files.append((media.url, media.url.lastPathComponent))
                } else {
                    failed = true
                }
            } catch {
                failed = true
            }
        }
        return (files, failed)
    }

    static func removeStagedFiles(_ files: [(url: URL, fileName: String)]) {
        for file in files {
            try? FileManager.default.removeItem(at: file.url.deletingLastPathComponent())
        }
    }

    private static func copy(_ received: ReceivedTransferredFile) throws -> Self {
        let manager = FileManager.default
        let directory = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        let url = directory.appendingPathComponent(received.file.lastPathComponent)
        try manager.createDirectory(at: directory, withIntermediateDirectories: true)
        do { try manager.copyItem(at: received.file, to: url) }
        catch {
            try? manager.removeItem(at: directory)
            throw error
        }
        return Self(url: url)
    }
}
