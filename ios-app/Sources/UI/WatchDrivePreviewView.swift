import AVKit
import PDFKit
import QuickLook
import SwiftUI
import UIKit
import UniformTypeIdentifiers

private extension WatchFSItem {
    var previewType: UTType? {
        UTType(filenameExtension: (name as NSString).pathExtension) ?? mimeType.flatMap { UTType(mimeType: $0) }
    }

    var isDrivePhoto: Bool {
        !isDirectory && (previewType?.conforms(to: .image) == true || mimeType?.hasPrefix("image/") == true)
    }
}

@MainActor
struct WatchDrivePreviewView: View {
    @ObservedObject var bridge: BridgeController
    let item: WatchFSItem
    @Environment(\.dismiss) private var dismiss
    @State private var selected: String
    @State private var connection: UUID
    @State private var photos: [WatchFSItem]

    init(bridge: BridgeController, item: WatchFSItem) {
        self.bridge = bridge
        self.item = item
        _selected = State(initialValue: item.path)
        _connection = State(initialValue: bridge.watchConnectionID)
        let folder = bridge.watchItems.filter { $0.isDrivePhoto }
        let showHidden = UserDefaults.standard.bool(forKey: "drive.hidden")
        let gallery = folder.contains(where: { $0.path == item.path })
            ? folder.filter { showHidden || !$0.name.hasPrefix(".") || $0.path == item.path } : [item]
        _photos = State(initialValue: gallery)
    }

    var body: some View {
        if connection != bridge.watchConnectionID {
            VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
                DriveStateRow(title: LoxisL10n.tr("share.status.connection_changed"), icon: "link")
                Button(LoxisL10n.tr("common.close")) { dismiss() }.buttonStyle(.bordered)
            }
            .padding(WorkspaceStyle.inset).workspaceCard().padding(WorkspaceStyle.inset)
        } else if item.name.lowercased().hasSuffix(".zip") {
            WatchDestinationView(bridge: bridge, target: WatchDestinationTarget(
                items: [item], connection: connection, source: (item.path as NSString).deletingLastPathComponent,
                action: .extract
            ), showEntries: true)
        } else {
            NavigationStack {
                content
                    .navigationTitle(photos.first(where: { $0.path == selected })?.name ?? item.name)
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button(LoxisL10n.tr("common.close")) { dismiss() }
                        }
                    }
            }
        }
    }

    @ViewBuilder
    private var content: some View {
        if item.name.lowercased().hasSuffix(".apk") {
            WatchDriveAPKView(bridge: bridge, item: item)
        } else if item.isDrivePhoto {
            TabView(selection: $selected) {
                ForEach(photos) { photo in
                    Group {
                        if selected == photo.path {
                            DriveLocalPreview(bridge: bridge, item: photo, connection: connection)
                        } else { Color.clear }
                    }
                    .tag(photo.path)
                }
            }
            .tabViewStyle(.page(indexDisplayMode: photos.count > 1 && photos.count < 16 ? .automatic : .never))
            .indexViewStyle(.page(backgroundDisplayMode: .always))
        } else {
            DriveLocalPreview(bridge: bridge, item: item, connection: connection)
        }
    }
}

// Each page owns an isolated temporary directory. Keep it alive while Quick Look
// or AVPlayer is presenting, including a full-screen player transition.
private final class DrivePreviewFiles: ObservableObject {
    let root = FileManager.default.temporaryDirectory.appendingPathComponent("LDrive-" + UUID().uuidString, isDirectory: true)
    deinit { try? FileManager.default.removeItem(at: root) }
}

@MainActor
private struct DriveLocalPreview: View {
    let bridge: BridgeController
    let item: WatchFSItem
    let connection: UUID
    @StateObject private var files = DrivePreviewFiles()
    @State private var local: URL?
    @State private var progress: Double?
    @State private var error: String?
    @State private var attempt = 0

    var body: some View {
        Group {
            if let local {
                localContent(local)
            } else if let error {
                VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
                    DriveStateRow(title: error, icon: "exclamationmark.circle")
                    Button(LoxisL10n.tr("common.retry")) { attempt += 1 }.buttonStyle(.bordered)
                }
                .padding(WorkspaceStyle.inset).workspaceCard().padding(WorkspaceStyle.inset)
            } else if let progress {
                ProgressView(value: min(1, max(0, progress))) {
                    Text(verbatim: item.name).font(.headline)
                } currentValueLabel: {
                    Text(progress, format: .percent.precision(.fractionLength(0))).monospacedDigit()
                }
                .padding(WorkspaceStyle.inset).workspaceCard().padding(WorkspaceStyle.inset)
            } else {
                ProgressView()
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .task(id: attempt) { await load() }
    }

    @ViewBuilder
    private func localContent(_ url: URL) -> some View {
        if item.isDrivePhoto, let photo = UIImage(contentsOfFile: url.path) {
            DriveZoomPhoto(photo: photo)
        } else if item.previewType?.conforms(to: .movie) == true || item.previewType?.conforms(to: .audio) == true ||
                    item.mimeType?.hasPrefix("audio/") == true || item.mimeType?.hasPrefix("video/") == true {
            DrivePlayer(url: url)
        } else if item.previewType?.conforms(to: .pdf) == true {
            DrivePDF(url: url)
        } else if QLPreviewController.canPreview(url as NSURL) {
            DriveDocument(url: url)
        } else {
            VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
                DriveStateRow(title: LoxisL10n.tr("drive.noPreview"), icon: "doc")
                ShareLink(item: url).buttonStyle(.bordered)
            }
            .padding(WorkspaceStyle.inset).workspaceCard().padding(WorkspaceStyle.inset)
        }
    }

    private func load() async {
        guard local == nil else { return }
        error = nil
        progress = nil
        do {
            let client = try bridge.watchFileActionClient(connection: connection)
            let url = try await client.downloadFileResumable(
                path: item.path, stagingDir: files.root.appendingPathComponent("parts"),
                destinationDir: files.root.appendingPathComponent("preview")
            ) { update in
                guard update.totalSize > 0 else { return }
                await MainActor.run { progress = Double(update.bytesTransferred) / Double(update.totalSize) }
            }
            try Task.checkCancellation()
            guard bridge.watchConnectionID == connection else { throw WatchFSError.unauthorized }
            local = url
        } catch {
            if !Task.isCancelled { self.error = driveError(error) }
        }
    }
}

private struct DrivePlayer: View {
    @State private var player: AVPlayer
    init(url: URL) { _player = State(initialValue: AVPlayer(url: url)) }
    var body: some View {
        VideoPlayer(player: player)
            .onDisappear { player.pause() }
    }
}

@MainActor
private struct DrivePDF: UIViewRepresentable {
    let url: URL
    func makeUIView(context: Context) -> PDFView {
        let view = PDFView()
        view.document = PDFDocument(url: url)
        view.autoScales = true
        return view
    }
    func updateUIView(_ view: PDFView, context: Context) {}
}

@MainActor
private struct DriveDocument: UIViewControllerRepresentable {
    let url: URL
    @MainActor
    final class Coordinator: NSObject, QLPreviewControllerDataSource {
        let url: URL
        init(url: URL) { self.url = url }
        func numberOfPreviewItems(in controller: QLPreviewController) -> Int { 1 }
        func previewController(_ controller: QLPreviewController, previewItemAt index: Int) -> QLPreviewItem {
            url as NSURL
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator(url: url) }
    func makeUIViewController(context: Context) -> QLPreviewController {
        let controller = QLPreviewController()
        controller.dataSource = context.coordinator
        return controller
    }
    func updateUIViewController(_ controller: QLPreviewController, context: Context) {}
}

@MainActor
private struct DriveZoomPhoto: UIViewRepresentable {
    let photo: UIImage
    @MainActor
    final class Coordinator: NSObject, UIScrollViewDelegate {
        let imageView = UIImageView()
        func viewForZooming(in scrollView: UIScrollView) -> UIView? { imageView }
        @objc func zoom(_ gesture: UITapGestureRecognizer) {
            guard let scroll = gesture.view as? UIScrollView else { return }
            if scroll.zoomScale > 1 {
                scroll.setZoomScale(1, animated: true)
            } else {
                let point = gesture.location(in: imageView)
                let width = scroll.bounds.width / 3
                let height = scroll.bounds.height / 3
                scroll.zoom(to: CGRect(x: point.x - width / 2, y: point.y - height / 2, width: width, height: height),
                            animated: true)
            }
        }
    }
    func makeCoordinator() -> Coordinator { Coordinator() }
    func makeUIView(context: Context) -> UIScrollView {
        let scroll = UIScrollView()
        scroll.delegate = context.coordinator
        scroll.maximumZoomScale = 6
        scroll.showsVerticalScrollIndicator = false
        scroll.showsHorizontalScrollIndicator = false
        let view = context.coordinator.imageView
        view.contentMode = .scaleAspectFit
        view.image = photo
        view.translatesAutoresizingMaskIntoConstraints = false
        scroll.addSubview(view)
        NSLayoutConstraint.activate([
            view.leadingAnchor.constraint(equalTo: scroll.contentLayoutGuide.leadingAnchor),
            view.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor),
            view.trailingAnchor.constraint(equalTo: scroll.contentLayoutGuide.trailingAnchor),
            view.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor),
            view.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor),
            view.heightAnchor.constraint(equalTo: scroll.frameLayoutGuide.heightAnchor)
        ])
        let tap = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.zoom(_:)))
        tap.numberOfTapsRequired = 2
        scroll.addGestureRecognizer(tap)
        return scroll
    }
    func updateUIView(_ view: UIScrollView, context: Context) {}
}
