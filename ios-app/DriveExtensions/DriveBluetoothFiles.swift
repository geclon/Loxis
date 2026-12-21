import FileProvider
import Foundation

/// A read-only mirror of directories visited over an authenticated Bluetooth transport.
/// No URL, token, or BLE object crosses the process boundary. File contents enter
/// this store only after a completed user-initiated download by the containing app.
enum DriveBluetoothFiles {
    enum Failure: Error { case offline, missing, changed }
    struct Row: Codable {
        let path: String
        let name: String
        let directory: Bool
        let size: UInt64
        let modified: Int64
        let mime: String?
        init(_ item: WatchFSItem) {
            path = item.path; name = item.name; directory = item.isDirectory
            size = item.size; modified = item.modifiedMs; mime = item.mimeType
        }
        var item: WatchFSItem { .init(name: name, path: path, isDirectory: directory, size: size,
                                       modifiedMs: modified, mimeType: mime, hasThumbnail: false) }
    }
    struct Listing: Codable { let seen: Date; let rows: [Row] }
    struct Blob: Codable { let id: UUID; let size: UInt64; let modified: Int64 }
    struct Catalog: Codable {
        let watch: UUID
        let domain: UUID
        let all: Bool
        let drop: Bool
        var seen: Date
        var directories: [String: Listing]
        var blobs: [String: Blob]
        var domainID: String { "ble-" + domain.uuidString }
        var roots: [(String, String)] {
            (drop ? [("@loxisdrop", "LoxisDrop (synced)")] : []) +
            (all ? [("", "Watch storage (synced)")] : [])
        }
        func reachablePaths() -> Set<String> {
            // Only expose paths reachable from this exact snapshot's current, permitted roots.
            var reachable = Set(roots.map { $0.0 })
            var visited = Set<String>(), todo = roots.map { $0.0 }
            while let parent = todo.popLast() {
                guard visited.insert(parent).inserted, let listing = directories[parent] else { continue }
                for child in listing.rows {
                    reachable.insert(child.path)
                    if child.directory && directories[child.path] != nil { todo.append(child.path) }
                }
            }
            return reachable
        }
        func isReachable(_ path: String) -> Bool { reachablePaths().contains(path) }
    }

    private static let fm = FileManager.default
    private static let lifetime: TimeInterval = 3600
    private static let byteLimit: UInt64 = 32 * 1024 * 1024
    private static let metadataLimit = 6 * 1024 * 1024
    private static func folder() throws -> URL {
        guard let group = DriveAppGroup.accessibleIdentifier,
              let shared = fm.containerURL(forSecurityApplicationGroupIdentifier: group) else { throw Failure.offline }
        return shared.appendingPathComponent("LDrop-Bluetooth-Files-v1", isDirectory: true)
    }
    private static func read() throws -> Catalog {
        let file = try folder().appendingPathComponent("catalog.json")
        guard let size = try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              size <= metadataLimit, let data = try? Data(contentsOf: file),
              let value = try? JSONDecoder().decode(Catalog.self, from: data),
              Date().timeIntervalSince(value.seen) >= -60, Date().timeIntervalSince(value.seen) < lifetime else {
            throw Failure.offline
        }
        var fresh = value
        fresh.directories = fresh.directories.filter {
            let age = Date().timeIntervalSince($0.value.seen)
            return age >= -60 && age < lifetime
        }
        return fresh
    }
    static func read(domain: String) throws -> Catalog {
        let value = try read()
        guard value.domainID == domain else { throw Failure.offline }
        return value
    }
    static func materialize(_ item: WatchFSItem, domain: String, in temporary: URL) throws -> URL {
        let cat = try read(domain: domain)
        guard cat.isReachable(item.path), let blob = cat.blobs[item.path], blob.size == item.size,
              blob.modified == item.modifiedMs, blob.size <= byteLimit else { throw Failure.offline }
        let source = try folder().appendingPathComponent(blob.id.uuidString)
        let dest = temporary.appendingPathComponent(UUID().uuidString)
        do {
            try Task.checkCancellation()
            let v = try source.resourceValues(forKeys: [.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey])
            guard v.isRegularFile == true, v.isSymbolicLink != true, let size = v.fileSize,
                  UInt64(size) == blob.size else { throw Failure.offline }
            try fm.copyItem(at: source, to: dest)
            try fm.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: dest.path)
            try Task.checkCancellation()
            let latest = try read(domain: domain)
            guard latest.isReachable(item.path), latest.blobs[item.path]?.id == blob.id else { throw Failure.changed }
            return dest
        } catch { try? fm.removeItem(at: dest); throw error }
    }

    #if DRIVE_HOST
    // One writer (host process). The extension only reads atomic snapshots and immutable blobs.
    private static let writes = DispatchQueue(label: "Loxis.Drive.BluetoothFiles")
    private static var active: UUID?
    private static func reset() {
        active = nil
        if let url = try? folder(), fm.fileExists(atPath: url.path) { try? fm.removeItem(at: url) }
        DriveExtensionSession.bluetoothDomain(nil)
    }
    static func forget() { writes.async { reset() } }
    static func restore() {
        writes.async { DriveExtensionSession.bluetoothDomain((try? read())?.domainID) }
    }
    static func observePeer(_ watch: UUID?) {
        writes.async { if let prior = try? read(), prior.watch != watch { reset() } }
    }
    private static func write(_ cat: Catalog, changed: String? = nil) throws {
        var url = try folder()
        try fm.createDirectory(at: url, withIntermediateDirectories: true,
                               attributes: [.protectionKey: FileProtectionType.complete])
        var values = URLResourceValues(); values.isExcludedFromBackup = true; try url.setResourceValues(values)
        let data = try JSONEncoder().encode(cat)
        guard data.count <= metadataLimit else { throw Failure.offline }
        try data.write(to: url.appendingPathComponent("catalog.json"), options: [.atomic,.completeFileProtection])
        DriveExtensionSession.bluetoothDomain(cat.domainID, changed: changed)
    }
    static func begin(watch: UUID, generation: UUID, all: Bool, drop: Bool) {
        writes.async {
            do {
                let old = try? read()
                if old?.watch != watch || old?.all != all || old?.drop != drop { reset() }
                var cat = (try? read()) ?? Catalog(watch: watch, domain: UUID(), all: all, drop: drop,
                                                   seen: Date(), directories: [:], blobs: [:])
                // Renew only catalog validity; individual directory observations keep their own timestamp.
                cat.seen = Date()
                try write(cat); active = generation
            } catch { reset() }
        }
    }
    static func capture(_ listing: WatchFSListResponse, generation: UUID) {
        writes.async {
            guard active == generation, var cat = try? read() else { return }
            // If permissions changed, invalidate rather than retaining a previously wider view.
            if !listing.hasAllFilesAccess && cat.all { reset(); return }
            guard cat.isReachable(listing.path) else { return }
            let now = Date()
            // Do not publish a silently truncated directory or unbounded remote strings.
            guard listing.items.count <= 2048, listing.path.utf8.count <= 2048,
                  listing.items.allSatisfy({ $0.path.utf8.count <= 2048 && $0.name.utf8.count <= 512 }) else {
                cat.directories.removeValue(forKey: listing.path)
                try? write(cat, changed: listing.path)
                return
            }
            var names = Set<String>(), paths = Set<String>()
            let rows = listing.items.filter {
                !$0.name.isEmpty && $0.name != "." && $0.name != ".." && !$0.name.contains("/") &&
                !$0.name.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) &&
                !$0.path.isEmpty && $0.path != listing.path && names.insert($0.name.lowercased()).inserted &&
                paths.insert($0.path).inserted
            }.map(Row.init)
            cat.directories[listing.path] = Listing(seen: now, rows: rows)
            if cat.directories.count > 64 {
                let keep = Set(cat.roots.map { $0.0 } + [listing.path])
                if let oldest = cat.directories.filter({ !keep.contains($0.key) }).min(by: { $0.value.seen < $1.value.seen }) {
                    cat.directories.removeValue(forKey: oldest.key)
                }
            }
            // Drop previously authorized paths that disappeared; a recreated folder
            // must not make an old listing or a materialized file reappear.
            let reachable = cat.reachablePaths()
            let invalid = cat.directories.keys.filter { !reachable.contains($0) }
            for dir in invalid { cat.directories.removeValue(forKey: dir) }
            let stale = cat.blobs.filter { path, blob in
                !reachable.contains(path) || !cat.directories.values.contains(where: { dir in
                    dir.rows.contains { $0.path == path && !$0.directory && $0.size == blob.size && $0.modified == blob.modified }
                })
            }
            for (path, _) in stale { cat.blobs.removeValue(forKey: path) }
            do {
                try write(cat, changed: listing.path)
                for blob in stale.values { if let f = try? folder() { try? fm.removeItem(at: f.appendingPathComponent(blob.id.uuidString)) } }
            } catch { reset() }
        }
    }
    static func cacheCompletedDownload(_ item: WatchFSItem, from source: URL, generation: UUID) {
        writes.async {
            guard active == generation, var cat = try? read(), cat.isReachable(item.path),
                  !item.isDirectory, item.size <= byteLimit,
                  cat.directories.values.contains(where: { $0.rows.contains { $0.path == item.path &&
                      !$0.directory && $0.modified == item.modifiedMs && $0.size == item.size } }),
                  let root = try? folder() else { return }
            let dest = UUID()
            let url = root.appendingPathComponent(dest.uuidString)
            do {
                let props = try source.resourceValues(forKeys: [.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey])
                guard props.isRegularFile == true, props.isSymbolicLink != true, let size = props.fileSize,
                      UInt64(size) == item.size else { return }
                let keep = cat.blobs.filter { $0.key != item.path }
                guard keep.count < 32, keep.values.reduce(UInt64(0), { $0 + $1.size }) <= byteLimit - item.size else { return }
                try fm.copyItem(at: source, to: url)
                try fm.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: url.path)
                let old = cat.blobs.updateValue(.init(id: dest, size: item.size, modified: item.modifiedMs), forKey: item.path)
                try write(cat)
                if let old { try? fm.removeItem(at: root.appendingPathComponent(old.id.uuidString)) }
            } catch { try? fm.removeItem(at: url) }
        }
    }
    #endif
}
