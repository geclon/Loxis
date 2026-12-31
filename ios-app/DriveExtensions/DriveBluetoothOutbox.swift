import Foundation
import Darwin

/// Share extensions cannot borrow the host's connected BLE peripheral/tunnel. The
/// extension publishes a batch; the paired host drains it while iOS grants execution.
/// No endpoint, bearer token, pairing data or file URL from outside the group is persisted.
enum DriveBluetoothOutbox {
    enum Transport: String, Codable { case bluetooth, wifi }
    struct Target: Codable {
        let deviceID: String
        let name: String
        fileprivate let binding: UUID
        fileprivate let expires: Date
    }
    struct Item {
        let deviceID: String
        let id: String
        let name: String
        let url: URL
        let transport: Transport
        let destination = "@loxisdrop"
        fileprivate let batch: UUID
        fileprivate let binding: UUID
    }
    struct Ticket {
        fileprivate let batch: UUID
        fileprivate let binding: UUID
        fileprivate let deviceID: String
        fileprivate let expected: Set<UUID>
    }
    private struct Receipt: Codable { let batch: UUID; let binding: UUID; let deviceID: String; let received: Set<UUID> }
    private static let pulseName = ".share-ready"
    // A filesystem event only signals that data may be available. Pairing and the
    // immutable manifest are checked again inside the host before any transfer.
    #if DRIVE_HOST
    static func observeEnqueues(_ changed: @escaping @Sendable () -> Void) throws -> DispatchSourceFileSystemObject {
        let path = try directory().appendingPathComponent(pulseName).path
        let fd = Darwin.open(path, O_RDWR | O_CREAT | O_NOFOLLOW, 0o600)
        guard fd >= 0 else { throw Failure.busy }
        let source = DispatchSource.makeFileSystemObjectSource(fileDescriptor: fd, eventMask: [.write, .extend], queue: .main)
        source.setEventHandler(handler: changed)
        source.setCancelHandler { _ = Darwin.close(fd) }
        source.resume()
        return source
    }
    #endif
    private static func signalReady(_ root: URL) {
        let fd = Darwin.open(root.appendingPathComponent(pulseName).path, O_RDWR | O_CREAT | O_NOFOLLOW, 0o600)
        guard fd >= 0 else { return }
        defer { _ = Darwin.close(fd) }
        var value: UInt8 = 1
        _ = Darwin.pwrite(fd, &value, 1, 0)
    }

    // One receipt slot per UUID prefix (256 tiny files maximum). A collision
    // only loses a transient UI receipt; it can never acknowledge another batch.
    private static func receiptURL(_ root: URL, _ batch: UUID) -> URL {
        root.appendingPathComponent(".receipt-" + String(batch.uuidString.prefix(2)))
    }
    static func verified(_ ticket: Ticket) -> Bool {
        guard let root = try? directory(), let current = try? readTarget(root),
              current.deviceID == ticket.deviceID, current.binding == ticket.binding,
              let data = try? Data(contentsOf: receiptURL(root, ticket.batch)),
              let ack = try? JSONDecoder().decode(Receipt.self, from: data) else { return false }
        return ack.batch == ticket.batch && ack.binding == ticket.binding && ack.deviceID == ticket.deviceID && ack.received == ticket.expected
    }

    private struct Entry: Codable { let id: UUID; let name: String }
    private struct Manifest: Codable { let target: Target; let created: Date; let files: [Entry]; let transport: Transport? }
    enum Failure: LocalizedError {
        case notConfigured, invalidSelection, full, busy, changed
        var errorDescription: String? {
            switch self {
            case .notConfigured: return "Connect your watch in L Drop once, then share again."
            case .invalidSelection: return "Choose up to 10 regular files."
            case .full: return "The shared outbox is full. Open Loxis to finish pending transfers, or choose fewer or smaller files."
            case .busy: return "Loxis is updating its outbox. Try again."
            case .changed: return "Your watch connection changed. Choose the watch again."
            }
        }
    }
    private static let manager = FileManager.default
    private static let lifetime: TimeInterval = 24 * 60 * 60
    // Bound the private, offline spool independently of the receiver's transfer maximum.
    private static let byteBudget = 100 * 1024 * 1024
    private static let entryBudget = 32
    private static let marker = "target.json"

    private static func directory() throws -> URL {
        guard let id = DriveAppGroup.accessibleIdentifier,
              let group = manager.containerURL(forSecurityApplicationGroupIdentifier: id) else {
            throw Failure.notConfigured
        }
        var root = group.appendingPathComponent("LoxisBluetoothOutbox-v1", isDirectory: true)
        try createProtected(root)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try root.setResourceValues(values)
        return root
    }
    private static func createProtected(_ location: URL) throws {
        try manager.createDirectory(at: location, withIntermediateDirectories: true,
                                    attributes: [.protectionKey: FileProtectionType.complete])
    }
    private static func locked<T>(_ root: URL, _ body: () throws -> T) throws -> T {
        let fd = Darwin.open(root.appendingPathComponent(".lock").path, O_RDWR | O_CREAT | O_NOFOLLOW, 0o600)
        guard fd >= 0 else { throw Failure.busy }
        defer { _ = Darwin.close(fd) }
        guard flock(fd, LOCK_EX | LOCK_NB) == 0 else { throw Failure.busy }
        defer { _ = flock(fd, LOCK_UN) }
        return try body()
    }
    private static func readTarget(_ root: URL) throws -> Target {
        let file = root.appendingPathComponent(marker)
        guard let data = try? Data(contentsOf: file),
              let t = try? JSONDecoder().decode(Target.self, from: data),
              UUID(uuidString: t.deviceID) != nil, t.expires > Date() else { throw Failure.notConfigured }
        return t
    }
    static func target() throws -> Target { try readTarget(directory()) }

    #if DRIVE_HOST
    static func remember(deviceID: String?, name: String?) {
        guard let deviceID, UUID(uuidString: deviceID) != nil else { forget(); return }
        do {
            let root = try directory()
            try locked(root) {
                let old = try? readTarget(root)
                let binding = old?.deviceID.caseInsensitiveCompare(deviceID) == .orderedSame ? old?.binding : nil
                let value = Target(deviceID: deviceID, name: name?.isEmpty == false ? name! : "Watch",
                                   binding: binding ?? UUID(), expires: Date().addingTimeInterval(lifetime))
                try JSONEncoder().encode(value).write(to: root.appendingPathComponent(marker),
                                                     options: [.atomic, .completeFileProtection])
            }
        } catch { /* Never fall back to another sandbox or unbound recipient. */ }
    }
    static func forget() {
        guard let root = try? directory() else { return }
        // Host is the only marker writer. Removing the marker invalidates all bindings;
        // if the user pairs that same device again it gets a fresh binding.
        try? manager.removeItem(at: root.appendingPathComponent(marker))
    }
    #endif

    static func enqueue(files: [(url: URL, name: String)], target: Target, transport: Transport = .bluetooth) async throws -> Ticket {
        guard (1...10).contains(files.count) else { throw Failure.invalidSelection }
        let root = try directory()
        guard try readTarget(root).binding == target.binding else { throw Failure.changed }
        let batch = UUID(), now = Date()
        let temp = root.appendingPathComponent(".staging-" + batch.uuidString, isDirectory: true)
        try createProtected(temp)
        defer { try? manager.removeItem(at: temp) }
        var entries = [Entry](), total = 0
        for file in files {
            try Task.checkCancellation()
            let size = try regularSize(file.url)
            guard size <= byteBudget - total else { throw Failure.full }
            let id = UUID(), dest = temp.appendingPathComponent(id.uuidString)
            try manager.copyItem(at: file.url, to: dest)
            try manager.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: dest.path)
            let copied = try regularSize(dest)
            guard copied == size, copied <= byteBudget - total else { throw Failure.full }
            total += copied
            entries.append(Entry(id: id, name: WiFiDropFileSanitizer.sanitize(file.name)))
        }
        let manifest = Manifest(target: target, created: now, files: entries, transport: transport)
        try JSONEncoder().encode(manifest).write(to: temp.appendingPathComponent("batch.json"),
                                                 options: [.atomic, .completeFileProtection])
        try locked(root) {
            guard try readTarget(root).binding == target.binding else { throw Failure.changed }
            let active = try list(root, target: target)
            var remaining = byteBudget - total
            for item in active {
                let size = try regularSize(item.url)
                guard size <= remaining else { throw Failure.full }
                remaining -= size
            }
            guard active.count + files.count <= entryBudget else { throw Failure.full }
            try Task.checkCancellation()
            // The host only sees complete, committed batches.
            try manager.moveItem(at: temp, to: root.appendingPathComponent(batch.uuidString, isDirectory: true))
        }
        signalReady(root)
        return Ticket(batch: batch, binding: target.binding, deviceID: target.deviceID, expected: Set(entries.map(\.id)))
    }

    private static func regularSize(_ url: URL) throws -> Int {
        let v = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard v.isRegularFile == true, v.isSymbolicLink != true, let n = v.fileSize, n >= 0 else {
            throw Failure.invalidSelection
        }
        return n
    }
    private static func list(_ root: URL, target: Target) throws -> [Item] {
        let now = Date()
        let children = try manager.contentsOfDirectory(at: root, includingPropertiesForKeys: [.isDirectoryKey, .isSymbolicLinkKey, .contentModificationDateKey])
        var ordered = [(Date, [Item])]()
        for folder in children {
            let key = folder.lastPathComponent
            if key == marker || key == ".lock" { continue }
            let v = try folder.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey, .contentModificationDateKey])
            guard v.isDirectory == true, v.isSymbolicLink != true else { continue }
            if key.hasPrefix(".staging-") {
                if let date = v.contentModificationDate, now.timeIntervalSince(date) > lifetime {
                    try? manager.removeItem(at: folder)
                }
                continue
            }
            guard let batch = UUID(uuidString: key) else { continue }
            let manifest = try JSONDecoder().decode(Manifest.self, from: Data(contentsOf: folder.appendingPathComponent("batch.json")))
            guard manifest.target.binding == target.binding, manifest.target.deviceID == target.deviceID,
                  now.timeIntervalSince(manifest.created) < lifetime else {
                try manager.removeItem(at: folder)
                continue
            }
            let entries = manifest.files.compactMap { entry -> Item? in
                let url = folder.appendingPathComponent(entry.id.uuidString)
                guard manager.fileExists(atPath: url.path) else { return nil }
                return Item(deviceID: target.deviceID, id: entry.id.uuidString.lowercased(), name: entry.name,
                            url: url, transport: manifest.transport ?? .bluetooth, batch: batch, binding: target.binding)
            }
            if entries.isEmpty { try manager.removeItem(at: folder) }
            else { ordered.append((manifest.created, entries)) }
        }
        return ordered.sorted { $0.0 < $1.0 }.flatMap { $0.1 }
    }
    #if DRIVE_HOST
    static func pending() throws -> [Item] {
        let root = try directory()
        return try locked(root) {
            guard let target = try? readTarget(root) else { return [] }
            return try list(root, target: target)
        }
    }
    static func isCurrent(_ item: Item) -> Bool {
        guard let target = try? Self.target() else { return false }
        return target.deviceID == item.deviceID && target.binding == item.binding
    }
    static func finish(_ item: Item) throws {
        let root = try directory()
        try locked(root) {
            guard try readTarget(root).binding == item.binding, let id = UUID(uuidString: item.id) else { throw Failure.changed }
            let file = root.appendingPathComponent(item.batch.uuidString, isDirectory: true).appendingPathComponent(id.uuidString)
            // finish is called only after the watch verifies this specific upload.
            let folder = file.deletingLastPathComponent()
            let manifest = try JSONDecoder().decode(Manifest.self, from: Data(contentsOf: folder.appendingPathComponent("batch.json")))
            guard manifest.target.deviceID == item.deviceID, manifest.target.binding == item.binding,
                  manifest.files.contains(where: { $0.id == id }) else { throw Failure.changed }
            try manager.removeItem(at: file)
            let receiptFile = receiptURL(root, item.batch)
            var received = Set<UUID>()
            if let data = try? Data(contentsOf: receiptFile),
               let prior = try? JSONDecoder().decode(Receipt.self, from: data), prior.binding == item.binding,
               prior.batch == item.batch, prior.deviceID == item.deviceID { received = prior.received }
            received.insert(id)
            let ack = Receipt(batch: item.batch, binding: item.binding, deviceID: item.deviceID, received: received)
            // A missing UI receipt must not retry an already delivered file.
            try? JSONEncoder().encode(ack).write(to: receiptFile, options: [.atomic, .completeFileProtection])
        }
    }
    #endif
}
