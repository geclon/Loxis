import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

@MainActor
struct WatchFileBrowserView: View {
    @ObservedObject var bridge: BridgeController
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.openURL) private var openURL
    @State private var manualEndpoint = ""
    @State private var pin = ""
    @State private var search = ""
    @State private var isImporting = false
    @State private var uploadTarget: (connection: UUID, path: String)?
    @State private var importError: String?
    @State private var showsNewFolder = false
    @State private var folderName = ""
    @State private var folderTarget: (connection: UUID, path: String)?
    @State private var renameTarget: (item: WatchFSItem, connection: UUID)?
    @State private var newItemName = ""
    @State private var showsRename = false
    @State private var deletion: WatchFSItem?
    @State private var deletionConnection: UUID?
    @State private var showsDeleteConfirmation = false
    @State private var fileToExport: FileExportItem?
    @State private var pickedPhotos: [PhotosPickerItem] = []
    @State private var isLoadingPhotos = false
    @State private var showsFolderPhotosPicker = false
    @State private var awaitingAutomaticConnection = true
    @State private var connectionAttempt = 0
    @State private var waitingVisible = false
    @State private var settlingConnection = false
    @State private var folderOffset: CGFloat = 0
    @State private var folderTransition: FolderTransition?
    @State private var savedRows: [String: FolderAnchor] = [:]
    @State private var folderGeometry = FolderGeometry()
    @State private var dismissedTransferID: UUID?
    @State private var uploadResult: UUID?
    @Namespace private var folderSelection

    private struct FolderTransition: Equatable {
        let path: String
        let back: Bool
    }

    private struct FolderAnchor {
        let row: String
        let alignment: CGFloat
    }

    private final class FolderGeometry {
        var rowFrames: [String: CGRect] = [:]
        var listFrame = CGRect.zero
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

    private var showsConnectionWaiting: Bool {
        bridge.watchDeviceName == nil && (awaitingAutomaticConnection || bridge.watchBleWakeInProgress)
    }


    private var manualAddress: (host: String, port: Int)? {
        let parts = manualEndpoint.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: ":",
                                                                                          omittingEmptySubsequences: false)
        guard parts.count == 2, let port = Int(parts[1]),
              (try? WatchFileManagerClient.endpointURL(host: String(parts[0]), port: port)) != nil else { return nil }
        return (String(parts[0]), port)
    }

    private var validPIN: Bool {
        pin.utf8.count == 4 && pin.utf8.allSatisfy { (48...57).contains($0) }
    }

    private var usesBluetooth: Bool { bridge.lDropTransportMode == .bluetoothPowerSaving }

    var body: some View {
        NavigationStack {
            ZStack {
                if !showsConnectionWaiting {
                    browserList
                        .accessibilityHidden(waitingVisible)
                        .allowsHitTesting(!waitingVisible)
                }
                if showsConnectionWaiting || waitingVisible {
                    connectionWaiting
                        .transition(.opacity)
                }
            }
            .navigationTitle(LoxisL10n.tr("watchfs.nav_title"))
            .navigationBarTitleDisplayMode(.inline)
            .task(id: showsConnectionWaiting) {
                if showsConnectionWaiting {
                    settlingConnection = false
                    waitingVisible = true
                } else if waitingVisible {
                    if bridge.watchDeviceName != nil, !reduceMotion {
                        settlingConnection = true
                        do { try await Task.sleep(nanoseconds: 260_000_000) } catch { return }
                    }
                    withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.26)) {
                        waitingVisible = false
                    }
                }
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(showsConnectionWaiting || waitingVisible ? LoxisL10n.tr("common.cancel") : LoxisL10n.tr("common.done")) { dismiss() }
                }
            }
            .photosPicker(isPresented: $showsFolderPhotosPicker, selection: $pickedPhotos,
                          matching: .any(of: [.images, .videos]), photoLibrary: .shared())
            .fileImporter(isPresented: $isImporting, allowedContentTypes: [.data], onCompletion: importFile)
            .sheet(item: $fileToExport) { FileExportSheet(url: $0.url) }
            .alert(LoxisL10n.tr("watchfs.folder.new_title"), isPresented: $showsNewFolder) {
                TextField(LoxisL10n.tr("watchfs.folder.name_placeholder"), text: $folderName)
                Button(LoxisL10n.tr("common.cancel"), role: .cancel) {}
                Button(LoxisL10n.tr("common.create")) {
                    let name = folderName.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !name.isEmpty, let target = folderTarget, target.connection == bridge.watchConnectionID else { return }
                    Task { await bridge.createWatchFolder(parentPath: target.path, name: name) }
                }
            }
            .alert(LoxisL10n.tr("watchfs.rename.title"), isPresented: $showsRename) {
                TextField(LoxisL10n.tr("watchfs.rename.name"), text: $newItemName)
                Button(LoxisL10n.tr("common.cancel"), role: .cancel) { renameTarget = nil }
                Button(LoxisL10n.tr("watchfs.rename.title")) {
                    defer { renameTarget = nil }
                    let name = newItemName.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard let target = renameTarget, target.connection == bridge.watchConnectionID,
                          !name.isEmpty, name != target.item.name else { return }
                    Task { await bridge.renameWatchItem(item: target.item, newName: name) }
                }
            }
            .alert(LoxisL10n.tr("watchfs.delete.title"), isPresented: $showsDeleteConfirmation, presenting: deletion) { item in
                Button(LoxisL10n.tr("common.cancel"), role: .cancel) { deletion = nil }
                Button(LoxisL10n.tr("common.delete"), role: .destructive) {
                    deletion = nil
                    guard deletionConnection == bridge.watchConnectionID else { return }
                    Task { await bridge.deleteWatchItem(item: item) }
                }
            } message: { item in
                Text(item.isDirectory ? LoxisL10n.tr("watchfs.delete.folder_message", item.name) : item.name)
            }
            .onChange(of: bridge.watchCurrentPath) { _ in search = "" }
            .onChange(of: bridge.watchConnectionID) { _ in savedRows.removeAll() }
            .onChange(of: currentUploadID) { uploadResult = $0 }
            .task(id: uploadResult == verifiedUploadID ? verifiedUploadID : nil) {
                guard let id = verifiedUploadID, uploadResult == id else { return }
                do { try await Task.sleep(nanoseconds: 3_200_000_000) } catch { return }
                if uploadResult == id {
                    withAnimation(reduceMotion ? nil : .easeOut(duration: 0.21)) { uploadResult = nil }
                }
            }
            .onChange(of: bridge.watchDeviceName) { name in if name != nil { pin = "" } }
            .onChange(of: pickedPhotos) { selection in
                guard !selection.isEmpty, !isLoadingPhotos else { return }
                let connection = bridge.watchConnectionID
                let path = bridge.watchCurrentPath
                isLoadingPhotos = true
                importError = nil
                Task { await uploadPhotos(selection, connection: connection, path: path) }
            }
        }
        .tint(BridgePalette.accent)
        .onAppear {
            if verifiedUploadID == nil { uploadResult = currentUploadID }
            bridge.isWatchBrowserPresented = true
            bridge.refreshWiFiDropFiles()
        }
        .task(id: connectionAttempt) {
            if bridge.watchDeviceName == nil {
                await bridge.wakeWatchWiFiDrop()
            }
            guard !Task.isCancelled else { return }
            awaitingAutomaticConnection = false
        }
        .onDisappear {
            bridge.isWatchBrowserPresented = false
            if !bridge.watchTransferIsActive {
                bridge.sleepWatchWiFiDrop(stopServer: true)
            }
        }
    }

    private var connectionWaiting: some View {
        let hasBluetooth = bridge.isConnected || bridge.wearProxyConnected
        return VStack(spacing: 16) {
            Text(LoxisL10n.tr(usesBluetooth ? "files.transport.bluetooth" : "files.transport.wifi"))
                .font(.footnote.weight(.medium))
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(.thinMaterial, in: Capsule())
            StorageFolderMotion(hasBluetooth: hasBluetooth, settling: settlingConnection)
            VStack(spacing: 8) {
                Text(settlingConnection ? LoxisL10n.tr("watchfs.waiting.ready") : (hasBluetooth ? LoxisL10n.tr("watchfs.waiting.opening") : LoxisL10n.tr("watchfs.waiting.searching")))
                    .font(.title2.bold())
                    .accessibilityAddTraits(.isHeader)
                Text(settlingConnection ? LoxisL10n.tr("watchfs.waiting.loaded") :
                     (usesBluetooth ? LoxisL10n.tr("ble.drop.connecting") :
                         (hasBluetooth ? LoxisL10n.tr("watchfs.waiting.wifi") : LoxisL10n.tr("watchfs.waiting.bluetooth"))))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            }
            .multilineTextAlignment(.center)
            .accessibilityElement(children: .combine)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: hasBluetooth)
            .animation(reduceMotion ? nil : .easeInOut(duration: 0.20), value: settlingConnection)
        }
        .padding(28)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Color(uiColor: .systemBackground).ignoresSafeArea())
    }

    private var browserList: some View {
        ScrollViewReader { proxy in
            List {
                browserContents
            }
            .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { folderGeometry.listFrame = $0 }
            .task(id: bridge.watchCurrentPath) {
                guard let transition = folderTransition, transition.path == bridge.watchCurrentPath else { return }
                let target = transition.back ? savedRows[transition.path] : nil
                await Task.yield()
                guard !Task.isCancelled else { return }
                if let target, bridge.watchItems.contains(where: { $0.id == target.row }) {
                    proxy.scrollTo(target.row, anchor: UnitPoint(x: 0.5, y: target.alignment))
                } else {
                    proxy.scrollTo("watch-folder-actions", anchor: .top)
                }
                if !reduceMotion {
                    do { try await Task.sleep(nanoseconds: 20_000_000) } catch { return }
                }
                withAnimation(reduceMotion ? nil : .easeOut(duration: 0.23)) { folderOffset = 0 }
                folderTransition = nil
            }
        }
    }

    @ViewBuilder
    private var browserContents: some View {
        if let name = bridge.watchDeviceName {
            connectionHeader(name)
            if let progress = bridge.watchTransferProgress,
               progress.id != dismissedTransferID,
               progress.direction == .watchToPhone || !progress.verified || progress.failed || uploadResult == progress.id {
                transferBanner(progress)
            }
            browserControls
            fileRows
        } else {
            connectionForm
        }
        if bridge.watchBrowserLoading && !bridge.watchTransferIsActive {
            ProgressView().frame(maxWidth: .infinity)
        }
        if let diagnostic = bridge.watchBrowserDiagnostic {
            VStack(alignment: .leading, spacing: 6) {
                Text(diagnostic.title)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(diagnostic.severity == .error ? Color.red : BridgePalette.waiting)
                Text(diagnostic.hint)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                if let error = importError ?? bridge.watchBrowserError,
                   error != diagnostic.title, error != diagnostic.hint {
                    Text(error).font(.caption).foregroundStyle(.secondary)
                }
                if diagnostic.action == .openSettings, let settingsURL = URL(string: UIApplication.openSettingsURLString) {
                    Button(LoxisL10n.tr("common.open_settings")) {
                        openURL(settingsURL)
                    }
                    .font(.footnote.weight(.semibold))
                    .buttonStyle(.bordered)
                } else if diagnostic.code == .bluetoothDropUnavailable {
                    Button(LoxisL10n.tr("bridge.action.retry_sysproxy")) { bridge.retryWearSysProxy() }
                        .font(.footnote.weight(.semibold))
                        .buttonStyle(.bordered)
                }
            }
        } else if let error = importError ?? bridge.watchBrowserError {
            Text(error).foregroundStyle(.red)
        }
    }

    private var connectionForm: some View {
        Section(LoxisL10n.tr("watchfs.connect.section")) {
            FilesTransportPicker(bridge: bridge)
            if let status = bridge.watchBleWakeStatus {
                Text(status).font(.footnote).foregroundStyle(.secondary)
            }
            Button(LoxisL10n.tr(usesBluetooth ? "watchfs.connect.open_bluetooth" : "watchfs.connect.open_wifi")) {
                importError = nil
                awaitingAutomaticConnection = true
                connectionAttempt &+= 1
            }
            .disabled(bridge.watchBleWakeInProgress)
            if !usesBluetooth {
                DisclosureGroup(LoxisL10n.tr("watchfs.connect.manual_group")) {
                    sharedWiFiConnectionControls
                }
                .disabled(bridge.watchBleWakeInProgress)
            }
        }
        .disabled(bridge.watchBrowserLoading)
    }

    @ViewBuilder
    private var sharedWiFiConnectionControls: some View {
        if let peer = bridge.wifiDropSnapshot.connectedWatch {
            Button {
                importError = nil
                Task { await bridge.connectToRegisteredWatch(peer) }
            } label: {
                VStack(alignment: .leading, spacing: 4) {
                    watchLabel(peer.deviceName)
                    Text("\(peer.host):\(peer.port)").font(.caption.monospaced()).foregroundStyle(.secondary)
                }
            }
        }
        SecureField(LoxisL10n.tr("watchfs.connect.pin_placeholder"), text: $pin)
            .keyboardType(.numberPad)
        ForEach(bridge.wifiDropSnapshot.discoveredWatches) { watch in
            Button {
                importError = nil
                let watchPIN = pin
                Task { await bridge.connectToDiscoveredWatch(watch, pin: watchPIN) }
            } label: {
                watchLabel(watch.name)
            }
        }
        TextField(LoxisL10n.tr("watchfs.connect.address_placeholder"), text: $manualEndpoint)
            .keyboardType(.URL)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
        Button(LoxisL10n.tr("common.connect")) {
            guard let address = manualAddress else { return }
            importError = nil
            let watchPIN = pin
            Task { await bridge.connectToWatch(host: address.host, port: address.port, pin: watchPIN) }
        }
        .disabled(manualAddress == nil || !validPIN)
    }

    private func watchLabel(_ title: String) -> some View {
        Label {
            Text(title)
        } icon: {
            Image("RoundWatch").renderingMode(.template)
                .foregroundStyle(BridgePalette.accent)
        }
    }

    private func connectionHeader(_ name: String) -> some View {
        Section {
            VStack(alignment: .leading, spacing: 8) {
                watchLabel(name).font(.headline)
                if !bridge.watchEndpointText.isEmpty {
                    Text(bridge.watchEndpointText).font(.footnote.monospaced()).textSelection(.enabled)
                }
                Text(bridge.watchHasAllFiles ? LoxisL10n.tr("watchfs.all_files.ok") :
                                                LoxisL10n.tr("watchfs.all_files.restricted"))
                    .font(.footnote)
                    .foregroundStyle(bridge.watchHasAllFiles ? Color.green : Color.secondary)
                if !bridge.watchHasAllFiles {
                    Text(BridgeDiagnosticMapper.diagnostic(for: .watchStorageAccessRestricted).hint)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                if let storage = bridge.watchStorageSummary {
                    ProgressView(value: storage.usedFraction) {
                        Text(LoxisL10n.tr("watchfs.storage.free_total", sizeText(storage.freeBytes), sizeText(storage.totalBytes)))
                            .font(.caption)
                    }
                }
            }
            Button(LoxisL10n.tr(usesBluetooth ? "common.close" : "watchfs.action.close_disable_wifi")) { dismiss() }
            .font(.footnote)
            .disabled(bridge.watchTransferIsActive)
        }
    }

    private func localizedContainerTitle(for container: WatchFSContainer) -> String {
        switch container.id {
        case "all": return LoxisL10n.tr("watchfs.container.all")
        case "dcim": return LoxisL10n.tr("watchfs.container.dcim")
        case "pictures": return LoxisL10n.tr("watchfs.container.pictures")
        case "downloads": return LoxisL10n.tr("watchfs.container.downloads")
        case "documents": return LoxisL10n.tr("watchfs.container.documents")
        case "music": return LoxisL10n.tr("watchfs.container.music")
        case "recordings": return LoxisL10n.tr("watchfs.container.recordings")
        case "movies": return LoxisL10n.tr("watchfs.container.movies")
        case "loxisdrop": return "LoxisDrop"
        default: return container.title
        }
    }

    private var browserControls: some View {
        Section {
            folderActions.id("watch-folder-actions")
            ScrollView(.horizontal, showsIndicators: false) {
                HStack {
                    ForEach(bridge.watchContainers) { container in
                        Button {
                            navigate(to: container.path)
                        } label: {
                            Text(localizedContainerTitle(for: container))
                                .padding(.horizontal, 10).padding(.vertical, 6)
                                .foregroundStyle(container.path == bridge.watchCurrentPath ? BridgePalette.accent : Color.primary)
                                .background {
                                    if container.path == bridge.watchCurrentPath {
                                        Capsule().fill(BridgePalette.accent.opacity(0.16))
                                            .matchedGeometryEffect(id: "folder", in: folderSelection)
                                    } else {
                                        Capsule().fill(Color.secondary.opacity(0.12))
                                    }
                                }
                        }
                        .buttonStyle(.plain)
                        .disabled(!canBrowse(container))
                        .opacity(canBrowse(container) ? 1 : 0.45)
                    }
                }
                .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: bridge.watchCurrentPath)
            }
            breadcrumbs
            TextField(LoxisL10n.tr("watchfs.search.placeholder"), text: $search)
                .autocorrectionDisabled()
            if bridge.canRetryIncomingShares, bridge.watchTransferProgress?.failed == true {
                Button(LoxisL10n.tr("share.banner.retry_send")) { bridge.processPendingSharedQueue() }
                    .buttonStyle(.borderless)
            }
        }
        .disabled(bridge.watchBrowserLoading || isLoadingPhotos)
    }

    private func canBrowse(_ container: WatchFSContainer) -> Bool {
        container.exists && (bridge.watchHasAllFiles || container.id == "loxisdrop" || container.readOnly == true)
    }

    private var folderActions: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                Menu {
                    Button {
                        showsFolderPhotosPicker = true
                    } label: {
                        Label(LoxisL10n.tr("watchfs.add.photo_video"), systemImage: "photo.on.rectangle")
                    }
                    Button {
                        importError = nil
                        uploadTarget = (bridge.watchConnectionID, bridge.watchCurrentPath)
                        isImporting = true
                    } label: {
                        Label(LoxisL10n.tr("files.drop.file"), systemImage: "doc.badge.plus")
                    }
                    Button {
                        importError = nil
                        folderName = ""
                        folderTarget = (bridge.watchConnectionID, bridge.watchCurrentPath)
                        showsNewFolder = true
                    } label: {
                        Label(LoxisL10n.tr("watchfs.folder.new_title"), systemImage: "folder.badge.plus")
                    }
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "plus.circle.fill")
                        Text(LoxisL10n.tr("watchfs.add.button")).fontWeight(.semibold)
                        Image(systemName: "chevron.down").font(.caption2.weight(.bold))
                    }
                    .foregroundStyle(.tint)
                    .padding(.horizontal, 13)
                    .frame(minHeight: 44)
                    .background(Color.primary.opacity(0.07), in: Capsule())
                }
                .buttonStyle(WorkspacePressStyle())
                .disabled(bridge.watchCurrentContainerIsReadOnly)

                Spacer(minLength: 0)
                FolderRefreshButton {
                    importError = nil
                    await bridge.refreshWatchDirectory()
                }
            }
            if isLoadingPhotos {
                ProgressView(LoxisL10n.tr("watchfs.preparing_media")).font(.footnote)
            }
        }
        .font(.subheadline)
    }

    private var breadcrumbs: some View {
        let paths = breadcrumbPaths
        return ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                ForEach(paths, id: \.self) { path in
                    if path != paths.first {
                        Image(systemName: "chevron.right").font(.caption2).foregroundStyle(.secondary)
                    }
                    let title = bridge.watchContainers.first { $0.path == path }.map(localizedContainerTitle(for:))
                        ?? path.split(separator: "/").last.map(String.init) ?? LoxisL10n.tr("watchfs.container.all")
                    if path == bridge.watchCurrentPath {
                        Text(title).fontWeight(.semibold)
                    } else {
                        Button(title) { navigate(to: path) }.buttonStyle(.borderless)
                    }
                }
            }
            .font(.footnote)
        }
    }

    private var breadcrumbPaths: [String] {
        let path = bridge.watchCurrentPath
        guard !path.isEmpty else { return [""] }
        let parts = path.split(separator: "/")
        let isDrop = parts.first == "@loxisdrop"
        let start = bridge.watchHasAllFiles && !isDrop ? [""] : []
        let firstIndex = bridge.watchCurrentContainerIsReadOnly && parts.count > 1 ? 1 : 0
        return start + parts.indices.dropFirst(firstIndex).map { parts[...$0].joined(separator: "/") }
    }

    private var fileRows: some View {
        let query = search.trimmingCharacters(in: .whitespacesAndNewlines)
        let items = query.isEmpty ? bridge.watchItems : bridge.watchItems.filter { $0.name.localizedStandardContains(query) }
        return Section {
            if items.isEmpty {
                Text(query.isEmpty ? LoxisL10n.tr("watchfs.folder.empty") : LoxisL10n.tr("watchfs.search.no_results")).foregroundStyle(.secondary)
            }
            ForEach(items) { item in
                HStack {
                    Button {
                        if item.isDirectory { navigate(to: item.path) }
                        else { download(item) }
                    } label: {
                        HStack(spacing: 10) {
                            WatchFileThumbnail(bridge: bridge, item: item)
                            VStack(alignment: .leading, spacing: 4) {
                                Text(item.name).foregroundStyle(.primary).lineLimit(2)
                                HStack {
                                    if !item.isDirectory { Text(sizeText(item.size)) }
                                    if item.modifiedMs > 0 {
                                        Text(Date(timeIntervalSince1970: Double(item.modifiedMs) / 1000),
                                             format: .dateTime.day().month().year().hour().minute())
                                    }
                                }
                                .font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    itemMenu(item)
                }
                .offset(x: folderTransition?.path == bridge.watchCurrentPath ? folderOffset : 0)
                .id(item.id)
                .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { folderGeometry.rowFrames[item.id] = $0 }
                .onDisappear { folderGeometry.rowFrames[item.id] = nil }
            }
        }
        .disabled(bridge.watchBrowserLoading || isLoadingPhotos)
    }

    private func itemMenu(_ item: WatchFSItem) -> some View {
        Menu {
            if !item.isDirectory {
                Button { download(item) } label: { Label(LoxisL10n.tr("watchfs.item.download"), systemImage: "arrow.down") }
                Button {
                    importError = nil
                    Task { await bridge.openWatchItem(item: item) }
                } label: { watchLabel(LoxisL10n.tr("watchfs.item.open_on_watch")) }
            }
            Button {
                importError = nil
                renameTarget = (item, bridge.watchConnectionID)
                newItemName = item.name
                showsRename = true
            } label: { Label(LoxisL10n.tr("watchfs.rename.title"), systemImage: "pencil") }
                .disabled(bridge.watchCurrentContainerIsReadOnly)
            Button(role: .destructive) {
                importError = nil
                deletion = item
                deletionConnection = bridge.watchConnectionID
                showsDeleteConfirmation = true
            } label: { Label(LoxisL10n.tr("common.delete"), systemImage: "trash") }
                .disabled(bridge.watchCurrentContainerIsReadOnly)
        } label: {
            Label(LoxisL10n.tr("files.item.actions"), systemImage: "ellipsis").labelStyle(.iconOnly)
                .frame(minWidth: 44, minHeight: 44)
        }
        .buttonStyle(.borderless)
    }

    private func transferBanner(_ progress: WatchBrowserTransfer) -> some View {
        let verified = progress.verified && (progress.direction == .phoneToWatch || progress.savedURL != nil)
        return Section(LoxisL10n.tr("watchfs.transfer.section")) {
            VStack(alignment: .leading, spacing: 8) {
                Text(progress.fileName).font(.subheadline.weight(.semibold))
                FileTransferMeter(fraction: progress.totalSize == nil ? nil : progress.fraction,
                                  verified: verified, failed: progress.failed)
                if !verified, !progress.failed {
                    HStack {
                        Text(progress.fraction, format: .percent.precision(.fractionLength(0)))
                        if progress.bytesPerSecond > 0 {
                            Text(LoxisL10n.tr("watchfs.transfer.speed_fmt", sizeText(UInt64(progress.bytesPerSecond))))
                        }
                    }
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    Button(LoxisL10n.tr("common.cancel"), role: .destructive) { bridge.cancelWatchTransfer() }
                        .buttonStyle(.borderless)
                        .frame(minHeight: 44)
                }
                if verified {
                    HStack(spacing: 8) {
                        Text(progress.direction == .phoneToWatch ? LoxisL10n.tr("watchfs.transfer.sent_to_watch") :
                             (progress.savedToPhotos ? LoxisL10n.tr("watchfs.transfer.saved_to_photos") : LoxisL10n.tr("watchfs.transfer.ready_to_save")))
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, alignment: .leading)

                        if let url = progress.savedURL {
                            FileExportActions(
                                url: url,
                                onSaveToFiles: { fileToExport = FileExportItem(url: url) },
                                onSaveToPhotos: !progress.savedToPhotos && BridgeController.canSaveFileToPhotos(url: url) ? {
                                    Task {
                                        if await bridge.saveFileToPhotos(url: url) { importError = nil }
                                        else { importError = LoxisL10n.tr("files.alert.photo_save_failed") }
                                    }
                                } : nil
                            )
                        }
                        Button {
                            withAnimation(reduceMotion ? nil : .easeOut(duration: 0.22)) {
                                dismissedTransferID = progress.id
                            }
                        } label: {
                            Label(LoxisL10n.tr("watchfs.transfer.a11y_dismiss"), systemImage: "xmark")
                                .labelStyle(.iconOnly)
                                .font(.footnote.weight(.semibold))
                                .foregroundStyle(.secondary)
                                .frame(width: 44, height: 44)
                        }
                        .buttonStyle(.borderless)
                    }
                }
                if progress.failed && bridge.watchCanRetryTransfer {
                    Button(LoxisL10n.tr("common.retry")) {
                        importError = nil
                        Task { await bridge.retryWatchTransfer() }
                    }
                    .buttonStyle(.borderless)
                    .disabled(bridge.watchBrowserLoading)
                }
            }
        }
    }

    private func uploadPhotos(_ selection: [PhotosPickerItem], connection: UUID, path: String) async {
        let (files, failed) = await PickedWatchMedia.stage(selection)
        defer {
            PickedWatchMedia.removeStagedFiles(files)
            pickedPhotos = []
            isLoadingPhotos = false
        }
        guard bridge.isWatchBrowserPresented, connection == bridge.watchConnectionID else {
            importError = LoxisL10n.tr("share.status.connection_changed")
            return
        }
        if failed { importError = LoxisL10n.tr("watchfs.error.prepare_some_media") }
        bridge.uploadPickedItemsToWatch(urlsAndNames: files, dirPath: path)
    }

    private func navigate(to path: String) {
        guard path != bridge.watchCurrentPath, !bridge.watchBrowserLoading, folderTransition == nil else { return }
        let current = bridge.watchCurrentPath
        let back = path.isEmpty || current.hasPrefix(path + "/")
        let viewport = folderGeometry.listFrame
        if let first = bridge.watchItems
            .compactMap({ item in folderGeometry.rowFrames[item.id].map { (item.id, $0) } })
            .filter({ $0.1.intersects(viewport) })
            .min(by: { $0.1.minY < $1.1.minY }) {
            let alignment = (first.1.minY - viewport.minY) / max(1, viewport.height - first.1.height)
            savedRows[current] = FolderAnchor(row: first.0, alignment: min(1, max(0, alignment)))
        }
        folderTransition = FolderTransition(path: path, back: back)
        folderOffset = reduceMotion ? 0 : (back ? -12 : 12)
        importError = nil
        Task {
            await bridge.browseWatchDirectory(path: path)
            if folderTransition?.path == path, bridge.watchCurrentPath != path {
                folderTransition = nil
                folderOffset = 0
            }
        }
    }

    private func download(_ item: WatchFSItem) {
        importError = nil
        Task { await bridge.downloadFromWatch(item: item) }
    }

    private func importFile(_ result: Result<URL, Error>) {
        let target = uploadTarget
        uploadTarget = nil
        switch result {
        case .success(let url):
            guard let target, target.connection == bridge.watchConnectionID else {
                importError = LoxisL10n.tr("watchfs.error.connection_changed_file")
                return
            }
            Task { await bridge.uploadToWatch(fileURL: url, dirPath: target.path) }
        case .failure:
            importError = LoxisL10n.tr("files.drop.open_file_failed")
        }
    }

    private func sizeText(_ bytes: UInt64) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(clamping: bytes), countStyle: .file)
    }
}

@MainActor
private struct FolderRefreshButton: View {
    let refresh: @MainActor () async -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var started: Date?
    private let turnDuration = 0.72

    var body: some View {
        Button {
            guard started == nil else { return }
            started = Date()
        } label: {
            TimelineView(.animation(minimumInterval: 1.0 / 30, paused: started == nil || reduceMotion)) { frame in
                let elapsed = started.map { max(0, frame.date.timeIntervalSince($0)) } ?? 0
                let phase = (elapsed / turnDuration).truncatingRemainder(dividingBy: 1)
                Image(systemName: reduceMotion && started != nil ? "ellipsis" : "arrow.clockwise")
                    .rotationEffect(.degrees(reduceMotion ? 0 : 360 * phase * phase * (3 - 2 * phase)))
                    .foregroundStyle(BridgePalette.accent)
            }
            .frame(width: 44, height: 44)
            .background(Color.primary.opacity(0.07), in: Circle())
        }
        .buttonStyle(.plain)
        .disabled(started != nil)
        .accessibilityLabel(started == nil ? LoxisL10n.tr("watchfs.refresh.a11y_idle") : LoxisL10n.tr("watchfs.refresh.a11y_busy"))
        .task(id: started) {
            guard let started else { return }
            await refresh()
            guard !Task.isCancelled else { return }
            if !reduceMotion {
                let elapsed = max(0, Date().timeIntervalSince(started))
                let remainder = elapsed.truncatingRemainder(dividingBy: turnDuration)
                try? await Task.sleep(nanoseconds: UInt64((turnDuration - remainder) * 1_000_000_000))
            }
            if !Task.isCancelled { self.started = nil }
        }
        .onDisappear { started = nil }
    }
}

@MainActor
private struct WatchFileThumbnail: View {
    let bridge: BridgeController
    let item: WatchFSItem
    @State private var image: UIImage?

    private var icon: String {
        if item.isDirectory { return "folder.fill" }
        switch item.mimeType?.split(separator: "/").first {
        case "image": return "photo"
        case "video": return "film"
        case "audio": return "waveform"
        default: return "doc"
        }
    }

    var body: some View {
        Group {
            if let image {
                Image(uiImage: image).resizable().scaledToFill()
            } else {
                Image(systemName: icon).foregroundStyle(BridgePalette.accent)
            }
        }
        .frame(width: 38, height: 38)
        .clipShape(RoundedRectangle(cornerRadius: 6))
        .task(id: "\(bridge.watchConnectionID)/\(item.path)/\(item.modifiedMs)") {
            image = nil
            guard item.hasThumbnail, let data = await bridge.watchThumbnail(path: item.path), !Task.isCancelled else { return }
            image = UIImage(data: data)
        }
    }
}
