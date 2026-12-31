import Foundation
import UniformTypeIdentifiers

/// Materialize the *contents* of one user-selected attachment before its provider
/// callback returns. The caller owns the returned URL's unique temporary folder.
enum DriveShareAttachment {
    static func stage(_ provider: NSItemProvider, excludingReferenceRoots roots: [URL]) async throws -> URL {
        let types = provider.registeredTypeIdentifiers.compactMap { UTType($0) }
        let fileReference = provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier)
        if let type = types.first(where: { $0.conforms(to: .data) && !$0.conforms(to: .url) }) {
            do {
                // Photos, videos and ordinary data providers already vend the file itself.
                return try await withCheckedThrowingContinuation { continuation in
                    provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { url, error in
                        continuation.resume(with: Result {
                            if let error { throw error }
                            guard let url else { throw WatchFSError.invalidLocalFile }
                            return try copyRegularFile(url)
                        })
                    }
                }
            } catch {
                guard fileReference else { throw error }
                try Task.checkCancellation()
            }
        }
        guard fileReference else { throw WatchFSError.invalidLocalFile }

        // Files providers can advertise only public.file-url. Loading that as a
        // *file representation* may copy the locator bytes instead of the document.
        return try await withCheckedThrowingContinuation { continuation in
            provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { item, error in
                continuation.resume(with: Result {
                    if let error { throw error }
                    let source: URL?
                    if let url = item as? URL { source = url }
                    else if let bytes = item as? Data, bytes.count <= 64 * 1024 {
                        source = URL(dataRepresentation: bytes, relativeTo: nil)
                    } else { source = nil }
                    guard let source, source.isFileURL, source.path.hasPrefix("/"),
                          (source.host ?? "").isEmpty || source.host?.lowercased() == "localhost" else {
                        throw WatchFSError.invalidLocalFile
                    }
                    let scoped = source.startAccessingSecurityScopedResource()
                    defer { if scoped { source.stopAccessingSecurityScopedResource() } }
                    // The coordinator may resolve a symlink; reject the original leaf too.
                    guard try source.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink != true else {
                        throw WatchFSError.invalidLocalFile
                    }
                    var coordinationError: NSError?
                    var result: Result<URL, Error>?
                    NSFileCoordinator().coordinate(readingItemAt: source, options: .withoutChanges, error: &coordinationError) { local in
                        result = Result {
                            // Never turn a supplied locator into a read of the share
                            // extension's private state. Normal sandbox access still applies.
                            let path = local.resolvingSymlinksInPath().standardizedFileURL.path
                            for root in roots {
                                let prefix = root.resolvingSymlinksInPath().standardizedFileURL.path
                                guard path != prefix, !path.hasPrefix(prefix + "/") else { throw WatchFSError.invalidLocalFile }
                            }
                            return try copyRegularFile(local)
                        }
                    }
                    if let result { return try result.get() }
                    if let coordinationError { throw coordinationError }
                    throw WatchFSError.invalidLocalFile
                })
            }
        }
    }

    private static func copyRegularFile(_ source: URL) throws -> URL {
        guard source.isFileURL else { throw WatchFSError.invalidLocalFile }
        let keys: Set<URLResourceKey> = [.isRegularFileKey, .isSymbolicLinkKey]
        let before = try source.resourceValues(forKeys: keys)
        guard before.isRegularFile == true, before.isSymbolicLink != true else { throw WatchFSError.invalidLocalFile }
        let fm = FileManager.default
        let folder = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try fm.createDirectory(at: folder, withIntermediateDirectories: false)
        do {
            let file = folder.appendingPathComponent(source.lastPathComponent)
            try fm.copyItem(at: source, to: file)
            let after = try file.resourceValues(forKeys: keys)
            guard after.isRegularFile == true, after.isSymbolicLink != true else { throw WatchFSError.invalidLocalFile }
            return file
        } catch {
            try? fm.removeItem(at: folder)
            throw error
        }
    }
}
