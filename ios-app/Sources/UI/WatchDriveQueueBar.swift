import SwiftUI
import UIKit

@MainActor
struct WatchDriveShareButton: View {
    @ObservedObject var bridge: BridgeController
    let items: [WatchFSItem]

    var body: some View {
        Button {
            Task { await bridge.downloadWatchItems(items, share: true) }
        } label: {
            Label(LoxisL10n.tr("common.share"), systemImage: "square.and.arrow.up")
        }
        .disabled(items.isEmpty)
    }
}

@MainActor
struct WatchDriveQueueBar: View {
    @ObservedObject private var queue: DriveTransferQueue
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var expanded = false
    @State private var confirmCancellation = false

    init(bridge: BridgeController) {
        _queue = ObservedObject(wrappedValue: bridge.driveQueue)
    }

    var body: some View {
        Group {
            if let first = queue.pending.first {
                VStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
                    let layout = dynamicTypeSize.isAccessibilitySize
                        ? AnyLayout(VStackLayout(alignment: .leading, spacing: 4))
                        : AnyLayout(HStackLayout(spacing: 4))
                    layout {
                        Button { expanded.toggle() } label: {
                            Label("\(queue.pending.count) · \(first.name)", systemImage: expanded ? "chevron.down" : "chevron.forward")
                                .font(.subheadline.weight(.semibold))
                                .fixedSize(horizontal: false, vertical: true)
                                .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                                .contentShape(Rectangle())
                        }
                        HStack(spacing: 4) {
                            Button {
                                if queue.isRunning { queue.pause() } else { queue.resume() }
                            } label: {
                                Image(systemName: queue.isRunning ? "pause.fill" : (queue.problem == nil ? "play.fill" : "arrow.clockwise"))
                                    .frame(width: 44, height: 44)
                            }
                            .accessibilityLabel(LoxisL10n.tr(queue.isRunning ? "ldrive.pause" : (queue.problem == nil ? "ldrive.resume" : "common.retry")))
                            Button(role: .destructive) { confirmCancellation = true } label: {
                                Image(systemName: "xmark.circle").frame(width: 44, height: 44)
                            }
                            .accessibilityLabel(LoxisL10n.tr("ldrive.cancel_all"))
                            .confirmationDialog(LoxisL10n.tr("ldrive.cancel_all"), isPresented: $confirmCancellation, titleVisibility: .visible) {
                                Button(LoxisL10n.tr("ldrive.cancel_all"), role: .destructive) { queue.cancelAll() }
                                Button(LoxisL10n.tr("common.cancel"), role: .cancel) {}
                            }
                        }
                    }
                    if let failure = queue.problem {
                        Text(failure).foregroundStyle(.red)
                    } else if queue.reconnecting {
                        ProgressView(LoxisL10n.tr("ldrive.reconnect"))
                    } else if let progress = queue.progress {
                        if progress.totalSize > 0 {
                            ProgressView(value: Double(min(progress.bytesTransferred, progress.totalSize)), total: Double(progress.totalSize))
                        } else {
                            ProgressView()
                        }
                        Text(details(progress)).monospacedDigit().foregroundStyle(.secondary)
                    } else if queue.isRunning { ProgressView() }
                    if expanded {
                        ForEach(queue.pending.dropFirst().prefix(8)) { job in
                            Text(verbatim: job.name).fixedSize(horizontal: false, vertical: true)
                        }
                    }
                }
            } else if let status = queue.status {
                HStack {
                    Label(status, systemImage: "checkmark.circle").fixedSize(horizontal: false, vertical: true)
                    Spacer()
                    if let file = queue.lastDownload {
                        ShareLink(item: file) {
                            Label(LoxisL10n.tr("common.share"), systemImage: "square.and.arrow.up")
                                .labelStyle(.iconOnly).frame(width: 44, height: 44)
                        }
                    }
                    Button { queue.status = nil } label: { Image(systemName: "xmark").frame(width: 44, height: 44) }
                        .accessibilityLabel(LoxisL10n.tr("common.close"))
                }
            }
        }
        .buttonStyle(.borderless)
        .font(.footnote)
        .sheet(item: $queue.share) { DriveSystemShare(urls: $0.urls) }
    }

    private func details(_ progress: WatchFSTransferUpdate) -> String {
        var label = driveSize(progress.bytesTransferred)
        if progress.totalSize > 0 { label += " / " + driveSize(progress.totalSize) }
        let speed = queue.bytesPerSecond
        if speed >= 1, progress.bytesTransferred < progress.totalSize {
            let seconds = Double(progress.totalSize - progress.bytesTransferred) / speed
            let time = DateComponentsFormatter()
            time.allowedUnits = seconds >= 3600 ? [.hour, .minute] : [.minute, .second]
            time.unitsStyle = .abbreviated
            label += " · \(driveSize(UInt64(speed)))/s · ~\(time.string(from: seconds) ?? "…")"
        }
        return label
    }
}

private struct DriveSystemShare: UIViewControllerRepresentable {
    let urls: [URL]
    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: urls, applicationActivities: nil)
    }
    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}

func driveSize(_ bytes: UInt64) -> String {
    ByteCountFormatter.string(fromByteCount: Int64(clamping: bytes), countStyle: .file)
}
