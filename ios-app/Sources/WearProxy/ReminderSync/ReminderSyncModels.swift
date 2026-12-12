import Foundation

public struct ReminderSnapshot: Codable, Equatable, Sendable {
    public let reminderId: String
    public let title: String
    public let notes: String?
    public let dueAtMs: Int64?
    public let dueDay: String?
    public let priority: Int
    public let isCompleted: Bool
    public let calendarTitle: String
    public let lastModifiedMs: Int64?

    public init(reminderId: String, title: String, notes: String? = nil,
                dueAtMs: Int64? = nil, dueDay: String? = nil, priority: Int = 0,
                isCompleted: Bool = false, calendarTitle: String, lastModifiedMs: Int64? = nil) {
        self.reminderId = reminderId
        self.title = title
        self.notes = notes.flatMap { $0.isEmpty ? nil : String($0.unicodeScalars.prefix(1024)) }
        self.dueAtMs = dueAtMs
        self.dueDay = dueDay
        self.priority = priority
        self.isCompleted = isCompleted
        self.calendarTitle = calendarTitle
        self.lastModifiedMs = lastModifiedMs
    }
}

struct ReminderUpsert: Codable, Equatable, Sendable {
    let reminder: ReminderSnapshot
    let contentHash: String

    // Keep the reminder fields flat on the wire.
    init(_ reminder: ReminderSnapshot) throws {
        self.reminder = reminder
        contentHash = WiFiDropCrypto.sha256Hex(of: try ComputeReminderDelta.encoder().encode(reminder))
    }

    init(from decoder: Decoder) throws {
        reminder = try ReminderSnapshot(from: decoder)
        contentHash = try decoder.container(keyedBy: CodingKeys.self).decode(String.self, forKey: .contentHash)
    }

    func encode(to encoder: Encoder) throws {
        try reminder.encode(to: encoder)
        var fields = encoder.container(keyedBy: CodingKeys.self)
        try fields.encode(contentHash, forKey: .contentHash)
    }

    private enum CodingKeys: String, CodingKey { case contentHash }
}

struct ReminderDeltaBatch: Codable, Equatable, Sendable {
    static let protocolName = "gw7-reminders-delta-v1"
    let wireProtocol: String
    let batchId: String
    let deviceId: String
    let upserts: [ReminderUpsert]
    let deletions: [String]

    init(deviceId: String, upserts: [ReminderUpsert], deletions: [String]) {
        wireProtocol = Self.protocolName
        batchId = UUID().uuidString.lowercased()
        self.deviceId = deviceId
        self.upserts = upserts
        self.deletions = deletions
    }

    private enum CodingKeys: String, CodingKey {
        case wireProtocol = "protocol"
        case batchId, deviceId, upserts, deletions
    }
}

public struct ReminderDeltaAck: Decodable, Equatable, Sendable {
    public let status: String
    public let batchId: String
    public let verifiedSha256: String
    public let appliedUpserts: Int
    public let appliedDeletions: Int
}

public struct WatchRemindersStatus: Decodable, Equatable, Sendable {
    public let wireProtocol: String
    public let reminderCount: Int
    public let lastSyncedMs: Int64

    private enum CodingKeys: String, CodingKey {
        case wireProtocol = "protocol"
        case reminderCount, lastSyncedMs
    }
}

struct ReminderSyncState: Codable, Equatable {
    struct Record: Codable, Equatable {
        enum Status: String, Codable { case pending, synced }
        var contentHash: String
        var status: Status
        var removeFlag: Bool = false
    }

    var records: [String: Record] = [:]
    var pending: ReminderDeltaBatch?

    mutating func stage(_ batch: ReminderDeltaBatch) {
        for upsert in batch.upserts {
            records[upsert.reminder.reminderId] = Record(contentHash: upsert.contentHash, status: .pending)
        }
        for id in batch.deletions {
            records[id]?.status = .pending
            records[id]?.removeFlag = true
        }
        pending = batch
    }

    mutating func acknowledge(_ ack: ReminderDeltaAck, sha256: String) throws {
        guard let batch = pending, ack.status == "ok", batch.batchId == ack.batchId,
              ack.verifiedSha256 == sha256, batch.upserts.count == ack.appliedUpserts,
              batch.deletions.count == ack.appliedDeletions else { throw WatchFSError.invalidResponse }
        for upsert in batch.upserts { records[upsert.reminder.reminderId]?.status = .synced }
        for id in batch.deletions { records.removeValue(forKey: id) }
        pending = nil
    }
}

enum ComputeReminderDelta {
    static func encoder() -> JSONEncoder {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return encoder
    }

    static func batches(for reminders: [ReminderSnapshot], previous: ReminderSyncState,
                        deviceId: String) throws -> [ReminderDeltaBatch] {
        let encoder = encoder()
        let limit = 15 * 1024 * 1024
        var seen = Set<String>()
        var batches: [ReminderDeltaBatch] = []
        var upserts: [ReminderUpsert] = []
        var deletions: [String] = []
        var bytes = 0
        func flush() {
            guard !upserts.isEmpty || !deletions.isEmpty else { return }
            batches.append(ReminderDeltaBatch(deviceId: deviceId, upserts: upserts, deletions: deletions))
            upserts = []
            deletions = []
            bytes = 0
        }
        for reminder in reminders.sorted(by: { $0.reminderId < $1.reminderId }) {
            guard !reminder.reminderId.isEmpty, seen.insert(reminder.reminderId).inserted else {
                throw WatchFSError.invalidLocalFile
            }
            let upsert = try ReminderUpsert(reminder)
            guard previous.records[reminder.reminderId]?.contentHash != upsert.contentHash else { continue }
            let size = try encoder.encode(upsert).count + 1
            guard size <= limit else { throw WatchFSError.invalidLocalFile }
            if bytes + size > limit { flush() }
            upserts.append(upsert)
            bytes += size
        }
        for id in previous.records.keys.sorted() where !seen.contains(id) {
            let size = try encoder.encode(id).count + 1
            if bytes + size > limit { flush() }
            deletions.append(id)
            bytes += size
        }
        flush()
        return batches
    }
}

public struct ReminderSyncStateStore: Sendable {
    private let fileURL: URL

    public init(fileURL: URL) { self.fileURL = fileURL }

    func load() throws -> ReminderSyncState {
        do {
            return try JSONDecoder().decode(ReminderSyncState.self, from: Data(contentsOf: fileURL))
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
            return ReminderSyncState()
        }
    }

    func save(_ state: ReminderSyncState) throws {
        try FileManager.default.createDirectory(at: fileURL.deletingLastPathComponent(), withIntermediateDirectories: true)
        try ComputeReminderDelta.encoder().encode(state).write(to: fileURL, options: .atomic)
    }
}
