import Foundation
import CryptoKit

public func normalizePhoneNumber(_ raw: String) -> String {
    let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    let digits = trimmed.compactMap { character -> String? in
        guard let digit = character.wholeNumberValue, (0...9).contains(digit) else { return nil }
        return String(digit)
    }.joined()
    return trimmed.hasPrefix("+") && !digits.isEmpty ? "+" + digits : digits
}

private func phoneDigits(_ number: String) -> String {
    number.hasPrefix("+") ? String(number.dropFirst()) : number
}

func deduplicateContacts(_ contacts: [SyncedContact]) -> [SyncedContact] {
    struct Identity: Hashable {
        let name: String
        let numbers: [String]
    }
    let byId = Dictionary(contacts.map { ($0.contactId, $0) }, uniquingKeysWith: { _, latest in latest })
    var seen = Set<Identity>()
    return byId.values.sorted { $0.contactId < $1.contactId }.filter { contact in
        let name = contact.displayName.lowercased().precomposedStringWithCanonicalMapping
            .split(whereSeparator: \.isWhitespace).joined(separator: " ")
        let numbers = contact.phones.map { phoneDigits($0.number) }.sorted()
        return name.isEmpty || numbers.isEmpty || seen.insert(Identity(name: name, numbers: numbers)).inserted
    }
}

public struct ContactPhone: Codable, Equatable, Sendable {
    public let label: String
    public let number: String

    public init(label: String, number: String) {
        self.label = label
        self.number = normalizePhoneNumber(number)
    }
}

public struct SyncedContact: Codable, Equatable, Sendable {
    public let contactId: String
    public let displayName: String
    public let givenName: String
    public let familyName: String
    public let phones: [ContactPhone]
    public let isFavorite: Bool
    public let thumbnailBase64: String?
    public let contentHash: String

    public init(contactId: String, displayName: String, givenName: String = "", familyName: String = "",
                phones: [ContactPhone], isFavorite: Bool = false, thumbnailBase64: String? = nil) throws {
        func canonical(_ text: String) -> String {
            text.trimmingCharacters(in: .whitespacesAndNewlines).precomposedStringWithCanonicalMapping
        }
        var seenNumbers = Set<String>()
        let canonicalPhones = phones.map { ContactPhone(label: canonical($0.label), number: $0.number) }
            .filter { !$0.number.isEmpty }.sorted { ($0.number, $0.label) < ($1.number, $1.label) }
            .filter { seenNumbers.insert(phoneDigits($0.number)).inserted }
        let fields = Content(
            displayName: canonical(displayName), givenName: canonical(givenName), familyName: canonical(familyName),
            phones: canonicalPhones,
            isFavorite: isFavorite, thumbnailBase64: thumbnailBase64
        )
        self.contactId = contactId
        self.displayName = fields.displayName
        self.givenName = fields.givenName
        self.familyName = fields.familyName
        self.phones = fields.phones
        self.isFavorite = fields.isFavorite
        self.thumbnailBase64 = fields.thumbnailBase64
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        contentHash = SHA256.hash(data: try encoder.encode(fields)).map { String(format: "%02x", $0) }.joined()
    }

    private struct Content: Encodable {
        let displayName: String
        let givenName: String
        let familyName: String
        let phones: [ContactPhone]
        let isFavorite: Bool
        let thumbnailBase64: String?
    }
}

public enum ContactSyncStatus: String, Codable, Sendable {
    case pending, synced, failed
}

public struct ContactSyncStateRecord: Codable, Equatable, Sendable {
    public let deviceId: String
    public let contactId: String
    public var contentHash: String
    public var syncStatus: ContactSyncStatus
    public var removeFlag: Bool
    public var updatedAtMs: Int64
}

public struct ContactSyncBatch: Encodable, Equatable, Sendable {
    public var `protocol`: String { "gw7-contacts-delta-v1" }
    public let batchId: String
    public let deviceId: String
    public let generatedAtMs: Int64
    public let upserts: [SyncedContact]
    public let deletions: [String]

    private enum CodingKeys: String, CodingKey {
        case `protocol`, batchId, deviceId, generatedAtMs, upserts, deletions
    }

    public func encode(to encoder: Encoder) throws {
        var values = encoder.container(keyedBy: CodingKeys.self)
        try values.encode(`protocol`, forKey: .protocol)
        try values.encode(batchId, forKey: .batchId)
        try values.encode(deviceId, forKey: .deviceId)
        try values.encode(generatedAtMs, forKey: .generatedAtMs)
        try values.encode(upserts, forKey: .upserts)
        try values.encode(deletions, forKey: .deletions)
    }
}

public enum ComputeContactDelta {
    public static func prepare(contacts: [SyncedContact], deviceId: String, records: inout [ContactSyncStateRecord],
                               nowMs: Int64) -> ContactSyncBatch {
        let previous = Dictionary(records.filter { $0.deviceId == deviceId }.map { ($0.contactId, $0) },
                                  uniquingKeysWith: { _, latest in latest })
        var tracked = previous
        let current = Dictionary(contacts.map { ($0.contactId, $0) }, uniquingKeysWith: { _, latest in latest })
        let upserts = current.values.filter { contact in
            guard let existing = previous[contact.contactId] else { return true }
            return existing.removeFlag || existing.syncStatus != .synced || existing.contentHash != contact.contentHash
        }.sorted { $0.contactId < $1.contactId }
        let deletions = previous.keys.filter { current[$0] == nil }.sorted()
        for contact in upserts {
            tracked[contact.contactId] = ContactSyncStateRecord(
                deviceId: deviceId, contactId: contact.contactId, contentHash: contact.contentHash,
                syncStatus: .pending, removeFlag: false, updatedAtMs: nowMs
            )
        }
        for id in deletions {
            tracked[id]?.syncStatus = .pending
            tracked[id]?.removeFlag = true
            tracked[id]?.updatedAtMs = nowMs
        }
        records.removeAll { $0.deviceId == deviceId }
        records.append(contentsOf: tracked.values.sorted { $0.contactId < $1.contactId })
        return ContactSyncBatch(batchId: UUID().uuidString.lowercased(), deviceId: deviceId,
                                generatedAtMs: nowMs, upserts: upserts, deletions: deletions)
    }

    public static func markBatchAcked(_ batch: ContactSyncBatch, records: inout [ContactSyncStateRecord],
                                      nowMs: Int64) {
        let deletions = Set(batch.deletions)
        records.removeAll { $0.deviceId == batch.deviceId && $0.removeFlag && deletions.contains($0.contactId) }
        update(batch, records: &records, status: .synced, nowMs: nowMs)
    }

    public static func markBatchFailed(_ batch: ContactSyncBatch, records: inout [ContactSyncStateRecord],
                                       nowMs: Int64) {
        update(batch, records: &records, status: .failed, nowMs: nowMs)
    }

    private static func update(_ batch: ContactSyncBatch, records: inout [ContactSyncStateRecord],
                               status: ContactSyncStatus, nowMs: Int64) {
        let upserts = Dictionary(uniqueKeysWithValues: batch.upserts.map { ($0.contactId, $0.contentHash) })
        let deletions = Set(batch.deletions)
        for index in records.indices where records[index].deviceId == batch.deviceId {
            let record = records[index]
            guard record.removeFlag ? deletions.contains(record.contactId)
                : upserts[record.contactId] == record.contentHash else { continue }
            records[index].syncStatus = status
            records[index].updatedAtMs = nowMs
        }
    }
}

public struct ContactSyncStateStore: Sendable {
    private let fileURL: URL

    public init(fileURL: URL) { self.fileURL = fileURL }

    public func load() throws -> [ContactSyncStateRecord] {
        do { return try JSONDecoder().decode([ContactSyncStateRecord].self, from: Data(contentsOf: fileURL)) }
        catch let error as CocoaError where error.code == .fileReadNoSuchFile { return [] }
    }

    public func save(_ records: [ContactSyncStateRecord]) throws {
        try FileManager.default.createDirectory(at: fileURL.deletingLastPathComponent(), withIntermediateDirectories: true)
        try JSONEncoder().encode(records).write(to: fileURL, options: .atomic)
    }
}
