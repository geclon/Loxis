import Foundation

enum WatchUploadStaging {
    static func stage(from source: URL, to staged: URL) async throws {
        try await Task.detached(priority: .utility) {
            try copy(from: source, to: staged)
        }.value
    }

    static func copy(from source: URL, to staged: URL, removeInboxCopy: Bool = false) throws {
        let hasAccess = source.startAccessingSecurityScopedResource()
        defer { if hasAccess { source.stopAccessingSecurityScopedResource() } }
        let keys: Set<URLResourceKey> = [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey]
        func validate(_ file: URL) throws {
            let values = try file.resourceValues(forKeys: keys)
            guard values.isRegularFile == true, values.isSymbolicLink != true,
                  let size = values.fileSize, size >= 0 else { throw WatchFSError.invalidLocalFile }
            guard UInt64(size) <= WiFiDropProtocol.maxFileSize else { throw WiFiDropOfferError.fileTooLarge }
        }
        try validate(source)
        let manager = FileManager.default
        let parent = staged.deletingLastPathComponent()
        try manager.createDirectory(at: parent, withIntermediateDirectories: true)
        let scratch = parent.appendingPathComponent(".\(UUID().uuidString)", isDirectory: true)
        try manager.createDirectory(at: scratch, withIntermediateDirectories: false)
        defer { try? manager.removeItem(at: scratch) }
        let copy = scratch.appendingPathComponent(staged.lastPathComponent)
        try manager.copyItem(at: source, to: copy)
        try validate(copy)
        try manager.moveItem(at: copy, to: staged)
        if removeInboxCopy {
            let inbox = URL.documentsDirectory.appendingPathComponent("Inbox", isDirectory: true)
                .resolvingSymlinksInPath().standardizedFileURL.pathComponents
            let resolved = source.resolvingSymlinksInPath().standardizedFileURL
            if resolved.pathComponents.count > inbox.count, resolved.pathComponents.starts(with: inbox) {
                try? manager.removeItem(at: resolved)
            }
        }
    }
}
