import PhotosUI
import SwiftUI
import UIKit
import UniformTypeIdentifiers

@MainActor
struct WatchFileBrowserView: View {
    @ObservedObject var bridge: BridgeController
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @ScaledMetric(relativeTo: .subheadline) private var shortcutColumnWidth: CGFloat = 125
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
    @State private var textTarget: WatchTextEditorTarget?
    @State private var destinationTarget: WatchDestinationTarget?
    @State private var driveSheet: DriveSheet?
    @State private var places = DrivePlaces()
    @State private var placesConnection: UUID?
    @State private var selecting = false
    @State private var selected = Set<String>()
    @State private var dragToken = UUID()
    @AppStorage("drive.grid") private var grid = false
    @AppStorage("drive.sort") private var sort: DriveSort = .name
    @AppStorage("drive.reverse") private var reverse = false
    @AppStorage("drive.hidden") private var hidden = false
    @State private var updateTarget: WatchTextEditorTarget?
    @State private var showsUpdateRequest = false
    @State private var showsUpdateSent = false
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
    @State private var browserPanel: BrowserPanel?

    private enum BrowserPanel: String, Identifiable {
        case folders, tools
        var id: String { rawValue }
    }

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
                    driveBrowser
                        .accessibilityHidden(waitingVisible)
                        .allowsHitTesting(!waitingVisible)
                }
                if showsConnectionWaiting || waitingVisible {
                    connectionWaiting
                        .transition(.opacity)
                }
            }
            .navigationTitle(selecting ? LoxisL10n.tr("drive.selected", selectionItems.count) : LoxisL10n.tr("watchfs.nav_title"))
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
            .toolbar { browserToolbar }
            .photosPicker(isPresented: $showsFolderPhotosPicker, selection: $pickedPhotos,
                          matching: .any(of: [.images, .videos]), photoLibrary: .shared())
            .fileImporter(isPresented: $isImporting, allowedContentTypes: [.data],
                          allowsMultipleSelection: true, onCompletion: importFile)
            .sheet(item: $fileToExport) { FileExportSheet(url: $0.url) }
            .sheet(item: $textTarget) { WatchTextEditorView(bridge: bridge, target: $0) }
            .sheet(item: $destinationTarget) { WatchDestinationView(bridge: bridge, target: $0) }
            .alert(LoxisL10n.tr("watchfs.update.title"), isPresented: $showsUpdateRequest, presenting: updateTarget) { target in
                Button(LoxisL10n.tr("common.cancel"), role: .cancel) { updateTarget = nil }
                Button(LoxisL10n.tr("watchfs.update.send")) {
                    updateTarget = nil
                    Task { await requestUpdate(target) }
                }
            } message: { target in
                Text(LoxisL10n.tr("watchfs.update.prompt", target.item.name))
            }
            .alert(LoxisL10n.tr("watchfs.update.sent"), isPresented: $showsUpdateSent) {
                Button(LoxisL10n.tr("common.done"), role: .cancel) {}
            }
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
            .onChange(of: bridge.watchCurrentPath) { path in
                search = ""
                endSelection()
                if placesConnection == bridge.watchConnectionID, bridge.watchDeviceName != nil {
                    places.visit(path)
                }
            }
            .onChange(of: bridge.watchConnectionID) { _ in
                savedRows.removeAll()
                endSelection()
                driveSheet = nil
                browserPanel = nil
                dragToken = UUID()
                if placesConnection != bridge.watchConnectionID { places.reset() }
            }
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
        .tint(WorkspaceStyle.action)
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
            bridge.watchBrowserDidClose()
        }
    }

    private var connectionWaiting: some View {
        let hasBluetooth = bridge.controlsReady || bridge.isConnected || bridge.wearProxyConnected
        return VStack(spacing: 16) {
            Text(LoxisL10n.tr(usesBluetooth ? "files.transport.bluetooth" : "files.transport.wifi"))
                .font(.footnote.weight(.medium))
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(WorkspaceStyle.surface, in: Capsule())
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
        .background(WorkspaceStyle.canvas.ignoresSafeArea())
    }

    private var driveBrowser: some View {
        searchableBrowser
            .sheet(item: $browserPanel) { panel in
                switch panel {
                case .folders: folderPicker
                case .tools: WatchDriveTools(bridge: bridge, connection: bridge.watchConnectionID, folder: bridge.watchCurrentPath)
                }
            }
            .sheet(item: $driveSheet) { sheet in
                switch sheet {
                case .preview(let item): WatchDrivePreviewView(bridge: bridge, item: item)
                case .properties(let item): WatchDrivePropertiesView(bridge: bridge, item: item)
                case .trash: WatchDriveTrashView(bridge: bridge, connection: bridge.watchConnectionID)
                case .create:
                    WatchDriveCreateView(bridge: bridge, connection: bridge.watchConnectionID, parent: bridge.watchCurrentPath)
                case .search:
                    WatchDriveSearchView(bridge: bridge, connection: bridge.watchConnectionID,
                                         includeHidden: hidden, navigate: navigate(to:))
                }
            }
            .simultaneousGesture(DragGesture(minimumDistance: 36).onEnded { gesture in
                guard gesture.startLocation.x < 26, gesture.translation.width > 76,
                      abs(gesture.translation.height) < 45, let parent = bridge.watchParentPath else { return }
                navigate(to: parent)
            })
            .task(id: bridge.watchConnectionID) {
                guard let watch = bridge.watchDeviceName else { return }
                places.load(bridge.driveDeviceId ?? watch)
                placesConnection = bridge.watchConnectionID
                if let previous = places.recent.first, previous != bridge.watchCurrentPath,
                   bridge.watchHasAllFiles || previous == "@loxisdrop" || previous.hasPrefix("@loxisdrop/") {
                    navigate(to: previous)
                } else {
                    places.visit(bridge.watchCurrentPath)
                }
            }
    }

    @ViewBuilder
    private var searchableBrowser: some View {
        if bridge.watchDeviceName != nil {
            browserList
                .searchable(text: $search, placement: .navigationBarDrawer(displayMode: .always),
                            prompt: Text(LoxisL10n.tr("watchfs.search.placeholder")))
                .refreshable {
                    guard !bridge.watchBrowserLoading, !bridge.watchTransferIsActive else { return }
                    await bridge.refreshWatchDirectory()
                }
        } else {
            browserList
        }
    }

    private var browserList: some View {
        ScrollViewReader { proxy in
            List {
                browserContents
            }
            .workspaceForm()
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
        WatchDriveQueueBar(bridge: bridge)
        if let name = bridge.watchDeviceName {
            connectionHeader(name)
            if let progress = bridge.watchTransferProgress,
               progress.id != dismissedTransferID, progress.id != bridge.outboxTransferID,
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
                    Button(LoxisL10n.tr("common.retry")) {
                        importError = nil
                        awaitingAutomaticConnection = true
                        connectionAttempt &+= 1
                    }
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
            WatchDriveCapacityLink(bridge: bridge, watchName: name)
                .id(bridge.watchConnectionID)
            if !bridge.watchHasAllFiles {
                Label(LoxisL10n.tr("watchfs.all_files.restricted"), systemImage: "lock")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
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

    @ViewBuilder
    private var browserControls: some View {
        Section {
            folderShortcuts
                .id("watch-folder-actions")
                .disabled(bridge.watchBrowserLoading || isLoadingPhotos)
            if isLoadingPhotos {
                ProgressView(LoxisL10n.tr("watchfs.preparing_media"))
            }
            if bridge.canRetryIncomingShares, bridge.watchTransferProgress?.failed == true {
                Button(LoxisL10n.tr("share.banner.retry_send")) { bridge.processPendingSharedQueue() }
            }
        }
    }

    // Put the watch's available everyday destinations on the browser itself.
    // The complete list (including favorites and recents) stays under More.
    private var quickFolders: [WatchFSContainer] {
        let available = bridge.watchContainers.filter(canBrowse)
        let priority = ["all", "downloads", "dcim", "loxisdrop", "documents", "pictures", "music", "movies", "recordings"]
        var seen = Set<String>()
        return Array(priority.compactMap { id -> WatchFSContainer? in
            guard let item = available.first(where: { $0.id == id }),
                  seen.insert(item.path).inserted else { return nil }
            return item
        }.prefix(4))
    }

    private var folderShortcuts: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 8) {
                if let parent = bridge.watchParentPath, parent != bridge.watchCurrentPath {
                    Button { chooseFolder(parent) } label: {
                        Image(systemName: "arrow.up")
                            .frame(width: 44, height: 44)
                            .contentShape(Rectangle())
                    }
                    .accessibilityLabel(Text(LoxisL10n.tr("drive.parent")))
                    .accessibilityHint(Text(folderTitle(parent)))
                }
                Text(quickFolders.contains(where: { $0.path == bridge.watchCurrentPath })
                     ? LoxisL10n.tr("drive.folders") : folderTitle(bridge.watchCurrentPath))
                    .font(.headline).foregroundStyle(.primary)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                Spacer(minLength: 4)
                Button { browserPanel = .folders } label: {
                    Text(LoxisL10n.tr("drive.quick.more"))
                        .font(.subheadline.weight(.medium))
                        .multilineTextAlignment(.trailing)
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
            }
            if !quickFolders.isEmpty {
                Divider().accessibilityHidden(true)
                LazyVGrid(columns: [GridItem(.adaptive(minimum: min(shortcutColumnWidth, 200)), spacing: 12, alignment: .leading)],
                          alignment: .leading, spacing: 0) {
                    ForEach(quickFolders) { folder in
                        let current = folder.path == bridge.watchCurrentPath
                        Button { chooseFolder(folder.path) } label: {
                            HStack(spacing: 7) {
                                Image(systemName: folderSymbol(folder.id))
                                    .frame(width: 22)
                                Text(folder.id == "dcim" ? LoxisL10n.tr("ldrive.photos") : localizedContainerTitle(for: folder))
                                    .font(.subheadline.weight(current ? .semibold : .regular))
                                    .foregroundStyle(.primary)
                                    .multilineTextAlignment(.leading)
                                if current {
                                    Image(systemName: "checkmark")
                                        .font(.caption.bold())
                                        .accessibilityHidden(true)
                                }
                            }
                            .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                            .contentShape(Rectangle())
                        }
                        .accessibilityAddTraits(current ? .isSelected : [])
                    }
                }
            }
        }
        .buttonStyle(.borderless)
    }

    private func folderTitle(_ path: String) -> String {
        bridge.watchContainers.first(where: { $0.path == path }).map(localizedContainerTitle(for:))
            ?? path.split(separator: "/").last.map(String.init)
            ?? LoxisL10n.tr("watchfs.container.all")
    }

    private func chooseFolder(_ path: String) {
        browserPanel = nil
        guard path != bridge.watchCurrentPath else { return }
        navigate(to: path)
    }

    private var folderPicker: some View {
        NavigationStack {
            List {
                if let parent = bridge.watchParentPath, parent != bridge.watchCurrentPath {
                    Section {
                        Button { chooseFolder(parent) } label: {
                            Label(LoxisL10n.tr("drive.parent"), systemImage: "arrow.turn.up.left")
                        }
                    }
                }
                Section {
                    ForEach(bridge.watchContainers) { container in
                        Button { chooseFolder(container.path) } label: {
                            HStack {
                                Label(localizedContainerTitle(for: container), systemImage: folderSymbol(container.id))
                                Spacer()
                                if container.path == bridge.watchCurrentPath {
                                    Image(systemName: "checkmark").foregroundStyle(.tint)
                                }
                            }
                            .foregroundStyle(.primary)
                        }
                        .accessibilityAddTraits(container.path == bridge.watchCurrentPath ? .isSelected : [])
                        .disabled(!canBrowse(container))
                    }
                }
                if !places.favorites.isEmpty {
                    Section(LoxisL10n.tr("drive.favorites")) {
                        ForEach(places.favorites, id: \.self) { path in
                            Button { chooseFolder(path) } label: { Label(folderTitle(path), systemImage: "star") }
                        }
                    }
                }
                if !places.recent.isEmpty {
                    Section(LoxisL10n.tr("drive.recent")) {
                        ForEach(places.recent, id: \.self) { path in
                            Button { chooseFolder(path) } label: { Label(folderTitle(path), systemImage: "clock") }
                        }
                        Button(LoxisL10n.tr("common.clear")) { places.clear() }
                    }
                }
            }
            .workspaceForm()
            .navigationTitle(LoxisL10n.tr("drive.folders"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(LoxisL10n.tr("common.done")) { browserPanel = nil }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }

    private func folderSymbol(_ id: String) -> String {
        switch id {
        case "all": return "internaldrive"
        case "dcim", "pictures": return "photo"
        case "downloads": return "arrow.down.circle"
        case "documents": return "doc"
        case "music": return "music.note"
        case "movies": return "film"
        case "recordings": return "waveform"
        case "loxisdrop": return "tray.and.arrow.down"
        default: return "folder"
        }
    }

    private func canBrowse(_ container: WatchFSContainer) -> Bool {
        container.exists && (bridge.watchHasAllFiles || container.id == "loxisdrop" || container.readOnly == true)
    }

    private var addMenu: some View {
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
            Button { driveSheet = .create } label: {
                Label(LoxisL10n.tr("drive.new"), systemImage: "doc.text")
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
            Label(LoxisL10n.tr("watchfs.add.button"), systemImage: "plus")
        }
        .disabled(bridge.watchCurrentContainerIsReadOnly || bridge.watchBrowserLoading || isLoadingPhotos)
    }

    private var visibleItems: [WatchFSItem] {
        let term = search.trimmingCharacters(in: .whitespacesAndNewlines)
        return sort.ordered(bridge.watchItems.filter {
            (hidden || !$0.name.hasPrefix(".")) && (term.isEmpty || $0.name.localizedStandardContains(term))
        }, reverse: reverse)
    }

    private var driveMenu: some View {
        Menu {
            Button { selecting.toggle(); selected.removeAll() } label: {
                Label(selecting ? LoxisL10n.tr("common.done") : LoxisL10n.tr("drive.select"), systemImage: "checkmark.circle")
            }
            Button { driveSheet = .search } label: {
                Label(LoxisL10n.tr("drive.search"), systemImage: "magnifyingglass")
            }
            Button { driveSheet = .trash } label: {
                Label(LoxisL10n.tr("drive.trash"), systemImage: "trash")
            }
            Section {
                favoriteButton(bridge.watchCurrentPath)
                Button {
                    importError = nil
                    Task { await bridge.refreshWatchDirectory() }
                } label: { Label(LoxisL10n.tr("watchfs.refresh.a11y_idle"), systemImage: "arrow.clockwise") }
                Button { browserPanel = .tools } label: {
                    Label(LoxisL10n.tr("ldrive.tools"), systemImage: "slider.horizontal.3")
                }
            }
            Section {
                Button { grid.toggle() } label: {
                    Label(grid ? LoxisL10n.tr("drive.list") : LoxisL10n.tr("drive.grid"),
                          systemImage: grid ? "list.bullet" : "square.grid.2x2")
                }
                Menu {
                    Picker(LoxisL10n.tr("drive.sort"), selection: $sort) {
                        ForEach(DriveSort.allCases, id: \.self) { option in Text(option.label).tag(option) }
                    }
                    Toggle(LoxisL10n.tr("drive.reverse"), isOn: $reverse)
                } label: { Label(LoxisL10n.tr("drive.sort"), systemImage: "arrow.up.arrow.down") }
                Toggle(LoxisL10n.tr("drive.hidden"), isOn: $hidden)
            }
        } label: {
            Label(LoxisL10n.tr("files.item.actions"), systemImage: "ellipsis.circle")
                .labelStyle(.iconOnly)
        }
        .buttonStyle(.borderless)
    }

    private func favoriteButton(_ path: String) -> some View {
        let favorite = places.favorites.contains(path)
        return Button { places.toggle(path) } label: {
            Label(favorite ? LoxisL10n.tr("drive.unfavorite") : LoxisL10n.tr("drive.favorite"),
                  systemImage: favorite ? "star.slash" : "star")
        }
    }

    private var selectionItems: [WatchFSItem] {
        visibleItems.filter { selected.contains($0.path) }
    }

    @ToolbarContentBuilder
    private var browserToolbar: some ToolbarContent {
        if selecting {
            let visible = visibleItems
            let items = visible.filter { selected.contains($0.path) }
            let allSelected = items.count == visible.count
            let unavailable = items.isEmpty || bridge.watchBrowserLoading || bridge.watchTransferIsActive
            ToolbarItem(placement: .navigationBarLeading) {
                Button(allSelected ? LoxisL10n.tr("common.clear") : LoxisL10n.tr("drive.selectAll")) {
                    selected = allSelected ? [] : Set(visible.map(\.path))
                }
                .disabled(visible.isEmpty)
            }
            ToolbarItem(placement: .confirmationAction) {
                Button(LoxisL10n.tr("common.done")) { endSelection() }
            }
            ToolbarItemGroup(placement: .bottomBar) {
                WatchDriveShareButton(bridge: bridge, items: items)
                    .disabled(unavailable)
                Spacer()
                selectionMenu(items).disabled(unavailable)
                Spacer()
                Button(role: .destructive) {
                    startAction(.trash, items)
                } label: {
                    Label(LoxisL10n.tr("drive.toTrash"), systemImage: "trash")
                }
                .disabled(unavailable || !items.allSatisfy(writable))
            }
        } else {
            ToolbarItem(placement: .cancellationAction) {
                Button(showsConnectionWaiting || waitingVisible ? LoxisL10n.tr("common.cancel") : LoxisL10n.tr("common.done")) { dismiss() }
            }
            if bridge.watchDeviceName != nil, !waitingVisible {
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    addMenu
                    driveMenu.disabled(bridge.watchBrowserLoading || isLoadingPhotos)
                }
            }
        }
    }

    private func selectionMenu(_ items: [WatchFSItem]) -> some View {
        Menu {
            Button {
                endSelection()
                Task { await bridge.downloadWatchItems(items) }
            } label: { Label(LoxisL10n.tr("watchfs.item.download"), systemImage: "arrow.down") }
            if items.allSatisfy(writable) {
                destinationButton(.move, items)
                destinationButton(.copy, items)
                destinationButton(.duplicate, items)
                destinationButton(.zip, items)
            }
        } label: {
            Label(LoxisL10n.tr("files.item.actions"), systemImage: "ellipsis.circle")
        }
    }

    private func endSelection() {
        selecting = false
        selected.removeAll()
    }

    private func toggleSelection(_ item: WatchFSItem) {
        selecting = true
        if !selected.insert(item.path).inserted { selected.remove(item.path) }
    }

    private func writable(_ item: WatchFSItem) -> Bool {
        !bridge.watchCurrentContainerIsReadOnly && (!item.path.hasPrefix("@loxisdrop/ms/") || bridge.watchHasAllFiles)
    }

    private var fileRows: some View {
        let items = visibleItems
        return Section {
            if items.isEmpty {
                DriveStateRow(title: LoxisL10n.tr(search.isEmpty ? "watchfs.folder.empty" : "watchfs.search.no_results"),
                             icon: search.isEmpty ? "folder" : "magnifyingglass")
            } else if grid {
                LazyVGrid(columns: [GridItem(dynamicTypeSize.isAccessibilitySize ? .flexible() : .adaptive(minimum: 104), spacing: WorkspaceStyle.gap)], spacing: 16) {
                    ForEach(items) { item in fileCell(item) }
                }
                .padding(.vertical, 8)
            } else {
                ForEach(items) { item in fileCell(item) }
            }
        }
        .disabled(bridge.watchBrowserLoading || isLoadingPhotos)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: grid)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.16), value: selecting)
    }

    private func fileCell(_ item: WatchFSItem) -> some View {
        let layout = grid ? AnyLayout(VStackLayout(spacing: 6)) : AnyLayout(HStackLayout(spacing: 10))
        return HStack(spacing: 4) {
            Button {
                if selecting { toggleSelection(item) }
                else if item.isDirectory { navigate(to: item.path) }
                else { driveSheet = .preview(item) }
            } label: {
                layout {
                    if selecting {
                        Image(systemName: selected.contains(item.path) ? "checkmark.circle.fill" : "circle")
                            .foregroundStyle(BridgePalette.accent)
                    }
                    WatchFileThumbnail(bridge: bridge, item: item, grid: grid)
                    VStack(alignment: grid ? .center : .leading, spacing: 4) {
                        Text(verbatim: item.name).font(grid ? .footnote.weight(.medium) : .body.weight(.medium)).foregroundStyle(.primary)
                            .fixedSize(horizontal: false, vertical: true)
                            .multilineTextAlignment(grid ? .center : .leading)
                        HStack(spacing: 6) {
                            if !item.isDirectory { Text(sizeText(item.size)) }
                            if item.modifiedMs > 0 && !grid {
                                Text(Date(timeIntervalSince1970: Double(item.modifiedMs) / 1000),
                                     format: .dateTime.day().month().year().hour().minute())
                            }
                        }
                        .font(.caption).foregroundStyle(.secondary)
                    }
                }
                .frame(maxWidth: .infinity, minHeight: 44, alignment: grid ? .center : .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityAddTraits(selecting && selected.contains(item.path) ? .isSelected : [])
            .contextMenu { itemActions(item) }
            .draggable(dragID(item))
            if !selecting && !grid {
                Menu { itemActions(item) } label: {
                    Label(LoxisL10n.tr("files.item.actions"), systemImage: "ellipsis").labelStyle(.iconOnly)
                        .frame(minWidth: 44, minHeight: 44)
                }
                .buttonStyle(.borderless)
            }
        }
        .dropDestination(for: String.self) { tokens, _ in
            guard item.isDirectory && writable(item) else { return false }
            return acceptDrop(tokens, into: item.path)
        }
        .offset(x: folderTransition?.path == bridge.watchCurrentPath ? folderOffset : 0)
        .id(item.id)
        .onGeometryChange(for: CGRect.self) { $0.frame(in: .global) } action: { folderGeometry.rowFrames[item.id] = $0 }
        .onDisappear { folderGeometry.rowFrames[item.id] = nil }
    }

    // A drag only carries an opaque session-local token. Never trust a path from another app.
    private func dragID(_ item: WatchFSItem) -> String {
        dragToken.uuidString + ":" + String(item.path.hashValue)
    }

    private func acceptDrop(_ tokens: [String], into folder: String) -> Bool {
        guard !bridge.watchBrowserLoading, !bridge.watchTransferIsActive,
              folder != bridge.watchCurrentPath, let token = tokens.first,
              let source = visibleItems.first(where: { dragID($0) == token }) else { return false }
        let items = selected.contains(source.path) ? visibleItems.filter { selected.contains($0.path) } : [source]
        guard items.allSatisfy({ writable($0) && $0.path != folder && !folder.hasPrefix($0.path + "/") }) else { return false }
        startAction(.move, items, initial: folder)
        return true
    }

    @ViewBuilder
    private func itemActions(_ item: WatchFSItem) -> some View {
        Button { toggleSelection(item) } label: {
            Label(LoxisL10n.tr("drive.select"), systemImage: "checkmark.circle")
        }
        Button { driveSheet = .properties(item) } label: {
            Label(LoxisL10n.tr("drive.properties"), systemImage: "info.circle")
        }
        WatchDriveShareButton(bridge: bridge, items: [item])
        if item.isDirectory {
            favoriteButton(item.path)
            Button {
                Task { await bridge.downloadWatchItems([item]) }
            } label: { Label(LoxisL10n.tr("watchfs.item.download"), systemImage: "arrow.down") }
        } else {
            Button { driveSheet = .preview(item) } label: {
                Label(LoxisL10n.tr("drive.preview"), systemImage: "eye")
            }
        }
        if !item.isDirectory {
            Button { download(item) } label: { Label(LoxisL10n.tr("watchfs.item.download"), systemImage: "arrow.down") }
            if WatchTextEditorTarget.canEdit(item), !bridge.watchCurrentContainerIsReadOnly {
                Button {
                    textTarget = WatchTextEditorTarget(item: item, connection: bridge.watchConnectionID)
                } label: {
                    Label(LoxisL10n.tr("watchfs.text.edit"), systemImage: "square.and.pencil")
                }
                .disabled(bridge.watchTransferIsActive)
            }
            if item.name.lowercased().hasSuffix(".apk") {
                if !bridge.watchCurrentContainerIsReadOnly {
                    Button {
                        updateTarget = WatchTextEditorTarget(item: item, connection: bridge.watchConnectionID)
                        showsUpdateRequest = true
                    } label: {
                        Label(LoxisL10n.tr("watchfs.update.title"), systemImage: "arrow.down.app")
                    }
                    .disabled(bridge.watchTransferIsActive)
                }
            } else {
                Button {
                    importError = nil
                    Task { await bridge.openWatchItem(item: item) }
                } label: { watchLabel(LoxisL10n.tr("watchfs.item.open_on_watch")) }
            }
        }
        if writable(item) {
            destinationButtons([item])
            if !item.isDirectory && item.name.lowercased().hasSuffix(".zip") {
                destinationButton(.extract, [item])
            }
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
        } label: { Label(LoxisL10n.tr("drive.purge"), systemImage: "trash") }
            .disabled(bridge.watchCurrentContainerIsReadOnly)
    }

    @ViewBuilder
    private func destinationButtons(_ items: [WatchFSItem]) -> some View {
        destinationButton(.move, items)
        destinationButton(.copy, items)
        destinationButton(.duplicate, items)
        destinationButton(.zip, items)
        destinationButton(.trash, items)
    }

    private func destinationButton(_ action: DriveAction, _ items: [WatchFSItem]) -> some View {
        Button { startAction(action, items) } label: { Label(action.title, systemImage: action.icon) }
            .disabled(bridge.watchTransferIsActive || bridge.watchBrowserLoading)
    }

    private func startAction(_ action: DriveAction, _ items: [WatchFSItem], initial: String? = nil) {
        importError = nil
        endSelection()
        destinationTarget = WatchDestinationTarget(items: items, connection: bridge.watchConnectionID,
                                                   source: bridge.watchCurrentPath, action: action, initialFolder: initial)
    }

    private func transferBanner(_ progress: WatchBrowserTransfer) -> some View {
        let verified = progress.verified && !progress.failed && (progress.direction == .phoneToWatch || progress.savedURL != nil)
        return Section(LoxisL10n.tr("watchfs.transfer.section")) {
            VStack(alignment: .leading, spacing: 8) {
                Text(verbatim: progress.fileName).font(.subheadline.weight(.semibold))
                    .fixedSize(horizontal: false, vertical: true)
                FileTransferMeter(fraction: (progress.totalSize ?? 0) > 0 ? progress.fraction : nil,
                                  verified: verified, failed: progress.failed)
                if !verified, !progress.failed {
                    HStack {
                        if let total = progress.totalSize, total > 0 {
                            Text(progress.fraction, format: .percent.precision(.fractionLength(0))).monospacedDigit()
                        }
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
                if progress.failed && bridge.canOfferFileRetry {
                    Button(LoxisL10n.tr("common.retry")) {
                        importError = nil
                        Task { await bridge.retryWatchTransfer() }
                    }
                    .buttonStyle(.borderless)
                    .disabled(bridge.watchBrowserLoading || bridge.watchBleWakeInProgress)
                } else if progress.failed && bridge.watchCanRetryTransfer {
                    Text(LoxisL10n.tr("files.session.reconnect")).font(.footnote).foregroundStyle(.secondary)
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
        do { try await bridge.enqueueDriveUploads(files, dirPath: path, connection: connection) }
        catch { importError = error.localizedDescription }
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
        Task { await bridge.downloadWatchItems([item]) }
    }

    private func requestUpdate(_ target: WatchTextEditorTarget) async {
        importError = nil
        guard target.connection == bridge.watchConnectionID else {
            importError = LoxisL10n.tr("share.status.connection_changed")
            return
        }
        do {
            try await bridge.requestWatchLoxisUpdate(item: target.item, connection: target.connection)
            showsUpdateSent = true
        } catch WatchFSError.http(422) {
            importError = LoxisL10n.tr("watchfs.update.invalid")
        } catch WatchFSError.http(503) {
            importError = LoxisL10n.tr("watchfs.update.unavailable")
        } catch {
            importError = error.localizedDescription
        }
    }

    private func importFile(_ result: Result<[URL], Error>) {
        let target = uploadTarget
        uploadTarget = nil
        switch result {
        case .success(let urls):
            guard let target, target.connection == bridge.watchConnectionID else {
                importError = LoxisL10n.tr("watchfs.error.connection_changed_file")
                return
            }
            Task {
                do {
                    try await bridge.enqueueDriveUploads(urls.map { ($0, $0.lastPathComponent) },
                                                         dirPath: target.path, connection: target.connection)
                } catch { importError = error.localizedDescription }
            }
        case .failure:
            importError = LoxisL10n.tr("files.drop.open_file_failed")
        }
    }

    private func sizeText(_ bytes: UInt64) -> String {
        ByteCountFormatter.string(fromByteCount: Int64(clamping: bytes), countStyle: .file)
    }
}

@MainActor
private struct WatchFileThumbnail: View {
    let bridge: BridgeController
    let item: WatchFSItem
    let grid: Bool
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
                Image(systemName: icon).font(grid ? .largeTitle : .body).foregroundStyle(BridgePalette.accent)
            }
        }
        .frame(width: grid ? 72 : 38, height: grid ? 72 : 38)
        .background(Color(uiColor: .tertiarySystemGroupedBackground))
        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        .accessibilityHidden(true)
        .task(id: "\(bridge.watchConnectionID)/\(item.path)/\(item.modifiedMs)") {
            image = nil
            guard item.hasThumbnail, let data = await bridge.watchThumbnail(path: item.path), !Task.isCancelled else { return }
            image = UIImage(data: data)
        }
    }
}
