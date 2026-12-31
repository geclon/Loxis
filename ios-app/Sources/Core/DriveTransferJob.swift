import Foundation

/// A job keeps its own partial files while paused, including complete children of a folder.
@MainActor
final class DriveTransferJob: Identifiable {
    enum Direction {
        case upload(directory: String, requestUpdate: Bool)
        case download(WatchFSItem)
    }

    let id = UUID()
    let name: String
    let size: UInt64
    let direction: Direction
    let device: String?
    let connection: UUID
    let batch: UUID?
    private var completed = Set<String>()
    private var savedPath: String?
    private var localNames = [String: URL]()
    private var entries = 0

    init(bridge: BridgeController, direction: Direction, name: String, size: UInt64, batch: UUID? = nil) {
        self.direction = direction
        self.name = WiFiDropFileSanitizer.sanitize(name)
        self.size = size
        self.connection = bridge.watchConnectionID
        self.device = bridge.driveDeviceId
        self.batch = batch
    }

    private var workingDirectory: URL {
        FileManager.default.temporaryDirectory.appendingPathComponent("DriveTransfers", isDirectory: true)
            .appendingPathComponent(id.uuidString, isDirectory: true)
    }
    var payload: URL { workingDirectory.appendingPathComponent("source") }
    func discard() { try? FileManager.default.removeItem(at: workingDirectory) }

    func accepts(_ bridge: BridgeController) -> Bool {
        if let device { return bridge.driveDeviceId == device }
        return connection == bridge.watchConnectionID
    }

    typealias Progress = @Sendable (WatchFSTransferUpdate) async -> Void

    func run(_ client: WatchFileManagerClient, progress: @escaping Progress) async throws -> URL? {
        try Task.checkCancellation()
        switch direction {
        case .upload(let directory, let requestUpdate):
            if savedPath == nil {
                savedPath = try await client.uploadWithReceipt(fileURL: payload, dirPath: directory,
                    fileName: name, transferId: id.uuidString.lowercased(), onProgress: progress)
            }
            if requestUpdate {
                guard let savedPath else { throw WatchFSError.invalidResponse }
                try Task.checkCancellation()
                try await client.requestLoxisUpdate(path: savedPath)
            }
            return nil
        case .download(let item):
            let output = URL.documentsDirectory.appendingPathComponent("LoxisDrop", isDirectory: true)
            let parts = workingDirectory.appendingPathComponent("parts", isDirectory: true)
            if !item.isDirectory {
                return try await client.downloadFileResumable(path: item.path, stagingDir: parts,
                    destinationDir: output, onProgress: progress)
            }
            entries = 0
            let folder = workingDirectory.appendingPathComponent("folder", isDirectory: true)
            try await copyTree(item.path, to: folder, depth: 0, client: client, parts: parts, progress: progress)
            try Task.checkCancellation()
            try FileManager.default.createDirectory(at: output, withIntermediateDirectories: true)
            let target = try uniqueFolder(name, in: output)
            try FileManager.default.moveItem(at: folder, to: target)
            return target
        }
    }

    private func uniqueFolder(_ name: String, in parent: URL) throws -> URL {
        let base = WiFiDropFileSanitizer.sanitize(name)
        guard !["", ".", ".."].contains(base), !base.contains("/") else { throw WatchFSError.invalidResponse }
        for i in 0...9999 {
            let candidate = parent.appendingPathComponent(i == 0 ? base : "\(base) (\(i))", isDirectory: true)
            if !FileManager.default.fileExists(atPath: candidate.path) { return candidate }
        }
        throw WatchFSError.invalidLocalFile
    }

    private func copyTree(_ path: String, to directory: URL, depth: Int, client: WatchFileManagerClient,
                          parts: URL, progress: @escaping Progress) async throws {
        guard depth <= 48 else { throw WatchFSError.invalidResponse }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let listing = try await client.listDirectory(path: path)
        guard listing.path == path else { throw WatchFSError.invalidResponse }
        for child in listing.items {
            try Task.checkCancellation()
            entries += 1
            let directPath = path.isEmpty ? child.name : path + "/" + child.name
            let ownedMedia = path == "@loxisdrop" && child.path.hasPrefix("@loxisdrop/ms/") && !child.isDirectory
            guard entries <= 30_000, child.path == directPath || ownedMedia,
                  !child.name.contains("/"), ![".", "..", ""].contains(child.name) else {
                throw WatchFSError.invalidResponse
            }
            if completed.contains(child.path) { continue }
            if child.isDirectory {
                let subdirectory: URL
                if let existing = localNames[child.path] { subdirectory = existing }
                else {
                    subdirectory = try uniqueFolder(child.name, in: directory)
                    localNames[child.path] = subdirectory
                }
                try await copyTree(child.path, to: subdirectory, depth: depth + 1, client: client,
                                   parts: parts, progress: progress)
            } else {
                _ = try await client.downloadFileResumable(path: child.path, stagingDir: parts,
                    destinationDir: directory, onProgress: progress)
            }
            completed.insert(child.path)
        }
    }
}
