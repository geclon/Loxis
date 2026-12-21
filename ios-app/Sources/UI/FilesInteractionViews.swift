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

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        ZStack {
            if state == .connecting && !reduceMotion {
                TimelineView(.animation(minimumInterval: 1.0 / 30)) { context in
                    let phase = context.date.timeIntervalSinceReferenceDate
                        .truncatingRemainder(dividingBy: 1.8) / 1.8
                    ZStack {
                        ripple(phase)
                        ripple((phase + 0.5).truncatingRemainder(dividingBy: 1))
                    }
                }
            }

            Circle()
                .fill(Color(uiColor: .tertiarySystemGroupedBackground))

            Image(systemName: symbol)
                .font(.system(size: size * 0.37, weight: .semibold))
                .foregroundStyle(state == .off ? AnyShapeStyle(.secondary) : AnyShapeStyle(.tint))
                .id(state)
                .transition(reduceMotion ? .identity : .opacity.combined(with: .scale(scale: 0.76)))
        }
        .frame(width: size, height: size)
        .animation(reduceMotion ? nil : .spring(response: 0.36, dampingFraction: 0.78), value: state)
        .accessibilityHidden(true)
    }

    private var symbol: String {
        if mode == .bluetoothPowerSaving { return "antenna.radiowaves.left.and.right" }
        return "wifi"
    }

    private func ripple(_ phase: Double) -> some View {
        Circle()
            .strokeBorder(.tint, lineWidth: 1.4)
            .scaleEffect(1 + phase * 0.72)
            .opacity((1 - phase) * 0.42)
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
                .padding(12)
                .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14))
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
                    RoundedRectangle(cornerRadius: 10).fill(BridgePalette.accent.opacity(0.10))
                    Image(systemName: icon).foregroundStyle(BridgePalette.accent)
                }
            }
            .frame(width: 46, height: 46)
            .clipShape(RoundedRectangle(cornerRadius: 10))
            .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: url.deletingPathExtension().lastPathComponent)
                    .font(.subheadline.weight(.medium))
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
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.scenePhase) private var scenePhase
    @State private var opened = false
    @State private var started = Date()

    private var paperColor: Color {
        colorScheme == .dark
            ? Color(red: 0.88, green: 0.97, blue: 0.94)
            : Color(red: 0.95, green: 0.97, blue: 1)
    }

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 30, paused: reduceMotion || scenePhase != .active)) { frame in
            let t = max(0, frame.date.timeIntervalSince(started)).truncatingRemainder(dividingBy: 2.8)
            // The sheet dips into the pocket, lifts, then rests between gestures.
            let dip = bump(t, start: 0.20, duration: 0.32)
            let lift = bump(t, start: 0.50, duration: 1.10)
            let travel = reduceMotion ? 0 : 10 * lift - 2 * dip
            ZStack(alignment: .bottom) {
                RoundedRectangle(cornerRadius: 5)
                    .fill(BridgePalette.accent.opacity(0.7))
                    .frame(width: 33, height: 18)
                    .offset(x: -23, y: -39)
                RoundedRectangle(cornerRadius: 7)
                    .fill(BridgePalette.accent)
                    .frame(width: 80, height: 50)
                RoundedRectangle(cornerRadius: 4)
                    .fill(paperColor)
                    .overlay { RoundedRectangle(cornerRadius: 4).strokeBorder(.black.opacity(0.22)) }
                    .frame(width: 65, height: 40)
                    .rotationEffect(.degrees(opened && !settling ? -4 : 0), anchor: .bottomLeading)
                    .offset(y: (settling ? 8 : -(opened ? 11 : 6)) - travel)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: settling)
                RoundedRectangle(cornerRadius: 7)
                    .fill(BridgePalette.accent)
                    .overlay { RoundedRectangle(cornerRadius: 7).strokeBorder(.primary.opacity(0.18)) }
                    .frame(width: 80, height: 43)
                    .rotation3DEffect(.degrees((opened && !settling ? -28 : -8) - travel * 0.9),
                                      axis: (x: 1, y: 0, z: 0), anchor: .bottom, perspective: 0.36)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: settling)
            }
            .frame(width: 106, height: 90)
        }
        .onAppear { opened = hasBluetooth }
        .onChange(of: hasBluetooth) { connected in
            withAnimation(reduceMotion ? nil : .spring(response: 0.40, dampingFraction: 0.83)) { opened = connected }
        }
        .accessibilityHidden(true)
    }

    private func bump(_ time: Double, start: Double, duration: Double) -> Double {
        guard time > start, time < start + duration else { return 0 }
        let wave = sin(.pi * (time - start) / duration)
        return wave * wave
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
                    .foregroundStyle(failed ? Color.orange : BridgePalette.accent)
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
