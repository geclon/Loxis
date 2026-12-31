import Foundation
import ImageIO
import SwiftUI
import UIKit
import UniformTypeIdentifiers

enum FilesWiFiState: Hashable {
    case off, connecting, connected

    var title: String {
        switch self {
        case .off: return LoxisL10n.tr("files.wifi_state.off")
        case .connecting: return LoxisL10n.tr("files.wifi_state.connecting")
        case .connected: return LoxisL10n.tr("files.wifi_state.connected")
        }
    }
}

@MainActor
struct FilesTransportPicker: View {
    @ObservedObject var bridge: BridgeController

    var body: some View {
        Picker(LoxisL10n.tr("files.transport.title"), selection: $bridge.lDropTransportMode) {
            Text(verbatim: "Bluetooth")
                .accessibilityLabel(Text(LoxisL10n.tr("files.transport.bluetooth")))
                .tag(LDropTransportMode.bluetoothPowerSaving)
            Text(verbatim: "Wi-Fi")
                .accessibilityLabel(Text(LoxisL10n.tr("files.transport.wifi")))
                .tag(LDropTransportMode.wifiFast)
        }
        .pickerStyle(.segmented)
        .disabled(bridge.watchTransferIsActive || bridge.watchBleWakeInProgress)
    }
}

struct FilesTransportGlyph: View {
    let state: FilesWiFiState
    let mode: LDropTransportMode
    let size: CGFloat

    var body: some View {
        ZStack {
            Circle().fill(Color(uiColor: .tertiarySystemGroupedBackground))
            if state == .connecting {
                ProgressView().controlSize(.small)
            } else {
                Image(systemName: symbol)
                    .font(.system(size: size * 0.40, weight: .semibold))
                    .foregroundStyle(state == .off ? Color.secondary : WorkspaceStyle.action)
            }
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true) // The adjacent label announces the actual state.
    }

    private var symbol: String {
        if mode == .bluetoothPowerSaving { return "antenna.radiowaves.left.and.right" }
        return "wifi"
    }


}

/// Shared calm, read-only empty state for folders, searches and unavailable previews.
struct DriveStateRow: View {
    let title: String
    let icon: String

    var body: some View {
        Label {
            Text(verbatim: title)
                .font(.callout).foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        } icon: {
            Image(systemName: icon).foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
        .accessibilityElement(children: .combine)
    }
}

struct FilesSentNotice: View {
    let transfer: WatchBrowserTransfer?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var notice: WatchBrowserTransfer?

    private var completionID: UUID? {
        guard let transfer, transfer.direction == .phoneToWatch, transfer.verified, !transfer.failed else { return nil }
        return transfer.id
    }

    var body: some View {
        Group {
            if let notice {
                HStack(spacing: 10) {
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundStyle(.tint)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(LoxisL10n.tr("watchfs.transfer.sent_to_watch")).font(.subheadline.weight(.semibold))
                        Text(verbatim: notice.fileName).font(.footnote).foregroundStyle(.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding(WorkspaceStyle.inset)
                .workspaceCard()
                .transition(reduceMotion ? .identity : .opacity.combined(with: .offset(y: 5)))
                .accessibilityElement(children: .combine)
            }
        }
        .onChange(of: completionID) { id in
            guard id != nil, let transfer else { return }
            withAnimation(reduceMotion ? nil : .easeOut(duration: 0.22)) { notice = transfer }
        }
        .task(id: notice?.id) {
            guard let id = notice?.id else { return }
            do {
                try await Task.sleep(nanoseconds: 3_200_000_000)
            } catch {
                return
            }
            guard notice?.id == id else { return }
            withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.22)) { notice = nil }
        }
    }
}

struct FileExportActions: View {
    let url: URL
    let onSaveToFiles: () -> Void
    var onSaveToPhotos: (() -> Void)? = nil

    var body: some View {
        Menu {
            Button(action: onSaveToFiles) {
                Label(LoxisL10n.tr("files.export.save_to_files"), systemImage: "folder")
            }
            ShareLink(item: url) {
                Label(LoxisL10n.tr("common.share"), systemImage: "square.and.arrow.up")
            }
            if let onSaveToPhotos {
                Button(action: onSaveToPhotos) {
                    Label(LoxisL10n.tr("files.export.save_to_photos"), systemImage: "photo")
                }
            }
        } label: {
            Label(LoxisL10n.tr("files.item.actions"), systemImage: "ellipsis.circle")
                .labelStyle(.iconOnly)
                .font(.title3.weight(.medium))
                .frame(minWidth: 44, minHeight: 44)
        }
        .buttonStyle(.borderless)
    }
}

struct ReceivedFileLabel: View {
    let url: URL
    @Environment(\.displayScale) private var displayScale
    @State private var thumbnail: CGImage?
    @State private var byteCount: Int?

    private var type: UTType? { UTType(filenameExtension: url.pathExtension) }

    private var icon: String {
        guard let type else { return "doc" }
        if type.conforms(to: .image) { return "photo" }
        if type.conforms(to: .movie) { return "film" }
        if type.conforms(to: .audio) { return "waveform" }
        return "doc"
    }

    var body: some View {
        HStack(spacing: 12) {
            ZStack {
                if let thumbnail {
                    Image(decorative: thumbnail, scale: displayScale).resizable().scaledToFill()
                } else {
                    RoundedRectangle(cornerRadius: 10, style: .continuous).fill(Color(uiColor: .tertiarySystemGroupedBackground))
                    Image(systemName: icon).foregroundStyle(WorkspaceStyle.action)
                }
            }
            .frame(width: 46, height: 46)
            .clipShape(RoundedRectangle(cornerRadius: 10))
            .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: url.deletingPathExtension().lastPathComponent)
                    .font(.body.weight(.medium))
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityLabel(Text(verbatim: url.lastPathComponent))
                let ext = url.pathExtension.uppercased()
                let size = byteCount.map { ByteCountFormatter.string(fromByteCount: Int64($0), countStyle: .file) }
                Text(verbatim: [ext.isEmpty ? LoxisL10n.tr("files.received.generic_file") : ext, size].compactMap { $0 }.joined(separator: " · "))
                    .font(.caption).foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .accessibilityElement(children: .combine)
        .task(id: url) {
            let details = await Self.read(url, pixels: Int(46 * displayScale), image: type?.conforms(to: .image) == true)
            guard !Task.isCancelled else { return }
            byteCount = details.size
            thumbnail = details.thumbnail
        }
    }

    private nonisolated static func read(_ url: URL, pixels: Int, image: Bool) async -> (size: Int?, thumbnail: CGImage?) {
        let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize
        guard image, !Task.isCancelled, let source = CGImageSourceCreateWithURL(url as CFURL, nil) else {
            return (size, nil)
        }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: pixels,
            kCGImageSourceShouldCacheImmediately: true
        ]
        return (size, CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary))
    }
}

struct StorageFolderMotion: View {
    let hasBluetooth: Bool
    let settling: Bool
    var body: some View {
        // State changes update the symbol; no perpetual decorative animation.
        Image(systemName: settling ? "checkmark.circle.fill" : (hasBluetooth ? "folder.fill" : "antenna.radiowaves.left.and.right"))
            .font(.largeTitle.weight(.medium))
            .foregroundStyle(WorkspaceStyle.action)
            .frame(width: 80, height: 80)
            .background(WorkspaceStyle.surface, in: RoundedRectangle(cornerRadius: WorkspaceStyle.radius, style: .continuous))
            .accessibilityHidden(true)
    }
}

struct FileTransferMeter: View {
    let fraction: Double?
    let verified: Bool
    let failed: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        ZStack(alignment: .leading) {
            if failed || verified {
                Label(failed ? LoxisL10n.tr("files.meter.failed") : LoxisL10n.tr("files.meter.verified"),
                      systemImage: failed ? "exclamationmark.circle" : "checkmark.circle.fill")
                    .font(.footnote.weight(.medium))
                    .foregroundStyle(failed ? Color.red : Color(uiColor: .systemGreen))
                    .transition(reduceMotion ? .identity : .opacity.combined(with: .offset(y: 4)))
            } else {
                Group {
                    if let fraction, fraction >= 1 {
                        ProgressView(LoxisL10n.tr("files.meter.verifying")).font(.footnote)
                    } else if let fraction {
                        ProgressView(value: min(1, max(0, fraction)))
                            .animation(reduceMotion ? nil : .easeOut(duration: 0.20), value: fraction)
                    } else {
                        ProgressView()
                    }
                }
                .transition(.opacity)
            }
        }
        .frame(minHeight: 24, alignment: .leading)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: verified)
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: failed)
    }
}
