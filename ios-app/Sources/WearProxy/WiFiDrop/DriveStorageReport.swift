import Foundation

struct DriveStorageReport: Decodable {
    struct Entry: Decodable, Identifiable {
        let name: String
        let path: String
        let size: UInt64
        let modifiedMs: Int64
        let isDirectory: Bool
        var id: String { path }
        var item: WatchFSItem {
            WatchFSItem(name: name, path: path, isDirectory: isDirectory, size: size,
                        modifiedMs: modifiedMs, mimeType: nil, hasThumbnail: false)
        }
    }
    let files: Int
    let partial: Bool
    let freeBytes: UInt64
    let totalBytes: UInt64
    let totals: [String: UInt64]
    let largest: [Entry]
    let emptyFolders: [Entry]
    let archives: [Entry]
    let screenshots: [Entry]
    let recordings: [Entry]
    let duplicates: [[Entry]]

    var oldArchives: [Entry] {
        let cutoff = Date().addingTimeInterval(-30 * 86_400).timeIntervalSince1970
        return archives.filter { $0.modifiedMs > 0 && Double($0.modifiedMs) / 1000 < cutoff }
    }
}

extension WatchFileManagerClient {
    func storageReport(duplicates: Bool) async throws -> DriveStorageReport {
        let (data, response) = try await send("GET", "fs/analysis",
            query: ["duplicates": duplicates ? "1" : "0"], timeout: 120)
        try requireSuccess(response)
        return try decode(DriveStorageReport.self, data)
    }

    func reconcileGallery() async throws -> Int {
        struct Result: Decodable { let scanned: Int }
        let result: Result = try await drivePost("fs/reconcile-gallery", [:])
        return result.scanned
    }

    func trashUnchanged(_ entry: DriveStorageReport.Entry) async throws {
        let current = try await driveProperties(path: entry.path)
        guard current.path == entry.path, current.modifiedMs == entry.modifiedMs, current.size == entry.size,
              current.isDirectory == entry.isDirectory, current.partial != true,
              !entry.isDirectory || (current.fileCount == 0 && current.directoryCount == 0)
        else { throw WatchFSError.http(409) }
        try await trashItem(path: entry.path)
    }
}
