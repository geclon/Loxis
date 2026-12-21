import Foundation
import Combine

@MainActor
final class DriveTransferQueue: ObservableObject {
    struct Share: Identifiable {
        let id = UUID()
        let urls: [URL]
    }

    @Published private(set) var pending = [DriveTransferJob]()
    @Published private(set) var isRunning = false
    @Published private(set) var problem: String?
    @Published private(set) var reconnecting = false
    @Published private(set) var progress: WatchFSTransferUpdate?
    @Published private(set) var bytesPerSecond: Double = 0
    @Published var share: Share?
    @Published var lastDownload: URL?
    @Published var status: String?

    private weak var bridge: BridgeController?
    private var worker: Task<Void, Never>?
    private var cancelling = false
    private var shareFiles = [UUID: [URL]]()
    private var sample: (TimeInterval, UInt64)?

    func enqueue(_ jobs: [DriveTransferJob], on bridge: BridgeController) {
        guard !jobs.isEmpty else { return }
        self.bridge = bridge
        let start = pending.isEmpty
        pending.append(contentsOf: jobs)
        if start {
            lastDownload = nil
            status = nil
            resume()
        }
    }

    func resume() {
        guard worker == nil, !pending.isEmpty, let bridge else { return }
        problem = nil
        isRunning = true
        worker = Task { await self.drain(bridge) }
    }

    func pause() { worker?.cancel() }

    func cancelAll() {
        cancelling = true
        if let worker { worker.cancel() }
        else { clear() }
    }

    private func clear() {
        pending.forEach { $0.discard() }
        pending.removeAll()
        shareFiles.removeAll()
        status = nil
        progress = nil
        problem = nil
        cancelling = false
    }

    private func drain(_ bridge: BridgeController) async {
        defer {
            reconnecting = false
            isRunning = false
            worker = nil
            if cancelling { clear() }
        }
        while let job = pending.first, !Task.isCancelled {
            progress = nil
            bytesPerSecond = 0
            sample = nil
            do {
                let url = try await transfer(job, bridge: bridge)
                job.discard()
                pending.removeFirst()
                if let url {
                    lastDownload = url
                    status = url.lastPathComponent
                    if let batch = job.batch {
                        shareFiles[batch, default: []].append(url)
                        if pending.first?.batch != batch, let files = shareFiles.removeValue(forKey: batch) {
                            share = Share(urls: files)
                        }
                    } else if BridgeController.canSaveFileToPhotos(url: url), await bridge.saveFileToPhotos(url: url) {
                        status = LoxisL10n.tr("watchfs.transfer.saved_to_photos")
                    }
                } else if case .upload(_, let update) = job.direction {
                    status = update ? LoxisL10n.tr("watchfs.update.sent") : job.name
                    if pending.isEmpty { await bridge.refreshWatchDirectory() }
                }
            } catch {
                if !Task.isCancelled { problem = error.localizedDescription }
                break
            }
        }
    }

    private func transfer(_ job: DriveTransferJob, bridge: BridgeController) async throws -> URL? {
        for attempt in 0...3 {
            try Task.checkCancellation()
            while bridge.watchBrowserLoading || bridge.watchBleWakeInProgress {
                try await Task.sleep(nanoseconds: 180_000_000)
            }
            do {
                if attempt > 0 {
                    reconnecting = true
                    bridge.disconnectWatch()
                    try await Task.sleep(nanoseconds: UInt64(attempt) * 1_000_000_000)
                }
                try await connect(job, bridge: bridge, retry: attempt)
                reconnecting = false
                let client = try bridge.watchFileActionClient(connection: bridge.watchConnectionID)
                return try await bridge.performWatchOperation {
                    try await job.run(client) { [weak self] update in
                        await self?.record(update)
                    }
                }
            } catch {
                guard !Task.isCancelled, attempt < 3, job.device != nil,
                      Self.retryable(error) else { throw error }
            }
        }
        throw URLError(.networkConnectionLost)
    }

    private static func retryable(_ error: Error) -> Bool {
        if let tunnel = error as? BleDropTunnelServer.TunnelError {
            switch tunnel {
            case .disconnected, .timedOut, .overloaded: return true
            case .invalidMessage: return false
            }
        }
        if error is URLError { return true }
        if let failure = error as? WatchFSError {
            switch failure {
            case .http(let code): return [408, 502, 503, 504].contains(code)
            case .invalidResponse, .invalidEndpoint: return true
            default: return false
            }
        }
        return error is POSIXError
    }

    private func connect(_ job: DriveTransferJob, bridge: BridgeController, retry: Int) async throws {
        if bridge.watchDeviceName != nil, !job.accepts(bridge) { throw WatchFSError.unauthorized }
        let automatic = job.device != nil && UserDefaults.standard.bool(forKey: "ldrive.auto")
        if automatic {
            let large = job.size >= 1_048_576
            let useWiFi = large && retry < 2 && WiFiFileTransferServer.localWiFiIPv4() != nil
            let mode: LDropTransportMode = useWiFi ? .wifiFast : .bluetoothPowerSaving
            if bridge.lDropTransportMode != mode { bridge.lDropTransportMode = mode }
        }
        if !(await bridge.wakeWatchWiFiDrop()) {
            try Task.checkCancellation()
            guard automatic, bridge.lDropTransportMode == .wifiFast else { throw URLError(.cannotConnectToHost) }
            bridge.lDropTransportMode = .bluetoothPowerSaving
            guard await bridge.wakeWatchWiFiDrop() else { throw URLError(.cannotConnectToHost) }
        }
        try Task.checkCancellation()
        guard job.accepts(bridge) else { throw WatchFSError.unauthorized }
    }

    private func record(_ update: WatchFSTransferUpdate) {
        let now = ProcessInfo.processInfo.systemUptime
        let bytes = update.bytesTransferred
        if let (time, previous) = sample, bytes >= previous {
            if now - time >= 0.35 {
                bytesPerSecond = Double(bytes - previous) / (now - time)
                sample = (now, bytes)
            }
        } else {
            sample = (now, bytes)
            bytesPerSecond = 0
        }
        progress = update
    }
}

extension BridgeController {
    func downloadWatchItems(_ items: [WatchFSItem], share: Bool = false) async {
        guard watchDeviceName != nil else { return }
        let batch = share ? UUID() : nil
        let jobs = items.map {
            DriveTransferJob(bridge: self, direction: .download($0), name: $0.name, size: $0.size, batch: batch)
        }
        driveQueue.enqueue(jobs, on: self)
    }

    func enqueueDriveUploads(_ files: [(url: URL, fileName: String)], dirPath: String,
                             connection: UUID, requestUpdate: Bool = false) async throws {
        guard connection == watchConnectionID, watchDeviceName != nil else { throw WatchFSError.unauthorized }
        var jobs = [DriveTransferJob]()
        do {
            for file in files {
                try Task.checkCancellation()
                let scope = file.url.startAccessingSecurityScopedResource()
                defer { if scope { file.url.stopAccessingSecurityScopedResource() } }
                let values = try file.url.resourceValues(forKeys: [.fileSizeKey])
                let job = DriveTransferJob(bridge: self, direction: .upload(directory: dirPath, requestUpdate: requestUpdate),
                                           name: file.fileName, size: UInt64(clamping: values.fileSize ?? 0))
                jobs.append(job)
                try await WatchUploadStaging.stage(from: file.url, to: job.payload)
                guard connection == watchConnectionID else { throw WatchFSError.unauthorized }
            }
            try Task.checkCancellation()
            driveQueue.enqueue(jobs, on: self)
        } catch {
            jobs.forEach { $0.discard() }
            throw error
        }
    }
}
