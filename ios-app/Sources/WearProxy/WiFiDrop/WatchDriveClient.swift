import Foundation

public enum WatchDriveConflict: String, CaseIterable, Sendable {
    case fail, keepBoth, skip, replace
}

public struct WatchDriveArchiveEntry: Decodable, Identifiable, Sendable {
    public var id: String { name }
    public let name: String
    public let size: Int64
    public let isDirectory: Bool
}

public struct WatchDriveTrashItem: Decodable, Identifiable, Sendable {
    public let id: String
    public let path: String
    public let name: String
    public let deletedMs: Int64
    public let size: UInt64
    public let isDirectory: Bool
}

public struct WatchDriveProperties: Decodable, Sendable {
    public let partial: Bool?
    public let size: UInt64
    public let fileCount: Int
    public let directoryCount: Int
    public let modifiedMs: Int64
    public let name: String
    public let path: String
    public let isDirectory: Bool
}

public struct WatchDriveSearch: Decodable, Sendable {
    public let partial: Bool?
    public let items: [WatchFSItem]
    public let truncated: Bool
}

private struct DriveList<Element: Decodable>: Decodable {
    let items: [Element]
}

extension WatchFileManagerClient {
    func drivePost<T: Decodable>(_ route: String, _ body: [String: Any]) async throws -> T {
        let (data, response) = try await send("POST", route, json: body, timeout: 120)
        try requireSuccess(response)
        return try decode(T.self, data)
    }

    @discardableResult
    public func createFile(path: String, name: String, content: String = "",
                           conflict: WatchDriveConflict = .fail) async throws -> WatchFSRenameResponse {
        try await drivePost("fs/create", ["path": path, "name": name, "content": content, "conflict": conflict.rawValue])
    }

    @discardableResult
    public func createArchive(paths: [String], destinationDir: String, name: String,
                              conflict: WatchDriveConflict = .fail) async throws -> WatchFSRenameResponse {
        guard !paths.isEmpty else { throw WatchFSError.invalidLocalFile }
        return try await drivePost("fs/zip", ["paths": paths, "destinationDir": destinationDir,
                                               "name": name, "conflict": conflict.rawValue])
    }

    public func archiveEntries(path: String) async throws -> [WatchDriveArchiveEntry] {
        try await get(DriveList<WatchDriveArchiveEntry>.self, "fs/zip", query: ["path": path]).items
    }

    public func driveProperties(path: String) async throws -> WatchDriveProperties {
        try await get(WatchDriveProperties.self, "fs/info", query: ["path": path])
    }

    public func searchDrive(_ query: String) async throws -> WatchDriveSearch {
        try await get(WatchDriveSearch.self, "fs/search", query: ["q": query])
    }

    public func listTrash() async throws -> [WatchDriveTrashItem] {
        try await get(DriveList<WatchDriveTrashItem>.self, "fs/trash").items
    }

    @discardableResult
    public func trashItem(path: String) async throws -> WatchDriveTrashItem {
        try await drivePost("fs/trash", ["path": path])
    }

    @discardableResult
    public func restoreItem(id: String, conflict: WatchDriveConflict = .fail) async throws -> WatchFSRenameResponse {
        try await drivePost("fs/restore", ["id": id, "conflict": conflict.rawValue])
    }

    public func purgeItem(id: String) async throws {
        struct Response: Decodable { let deleted: Bool }
        let response: Response = try await drivePost("fs/purge", ["id": id])
        guard response.deleted else { throw WatchFSError.invalidResponse }
    }
}
