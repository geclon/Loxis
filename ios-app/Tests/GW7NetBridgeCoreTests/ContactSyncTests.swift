import Foundation
import XCTest
@testable import WearProxy

final class ContactSyncTests: XCTestCase {
    func testDeduplicatesByNormalizedNameAndPhoneSetWithStableIdentifier() throws {
        let mobile = ContactPhone(label: "mobile", number: "+1 (555) 0100")
        let alternate = ContactPhone(label: "home", number: "15550100")
        let first = try SyncedContact(contactId: "a", displayName: "Sample Person", phones: [mobile, alternate])
        let duplicate = try SyncedContact(contactId: "b", displayName: " sample  person ", phones: [alternate])
        let other = try SyncedContact(contactId: "c", displayName: "Other Person", phones: [alternate])
        XCTAssertEqual(first.phones, [mobile])
        XCTAssertEqual(deduplicateContacts([duplicate, first, other]), [first, other])
        XCTAssertEqual(deduplicateContacts([other, first, duplicate]), [first, other])
    }

    func testDeltaAddNoOpEditAndDeleteAfterAck() throws {
        let first = try contact(name: "First")
        var records: [ContactSyncStateRecord] = []
        let added = ComputeContactDelta.prepare(contacts: [first], deviceId: "phone", records: &records, nowMs: 1)
        XCTAssertEqual(added.upserts, [first])
        XCTAssertEqual(records.first?.syncStatus, .pending)
        ComputeContactDelta.markBatchAcked(added, records: &records, nowMs: 2)
        XCTAssertEqual(records.first?.syncStatus, .synced)

        let repeatDelta = ComputeContactDelta.prepare(contacts: [first], deviceId: "phone", records: &records, nowMs: 3)
        XCTAssertTrue(repeatDelta.upserts.isEmpty)
        XCTAssertTrue(repeatDelta.deletions.isEmpty)

        let edited = try contact(name: "Edited")
        let change = ComputeContactDelta.prepare(contacts: [edited], deviceId: "phone", records: &records, nowMs: 4)
        XCTAssertEqual(change.upserts, [edited])
        ComputeContactDelta.markBatchAcked(change, records: &records, nowMs: 5)
        let deletion = ComputeContactDelta.prepare(contacts: [], deviceId: "phone", records: &records, nowMs: 6)
        XCTAssertEqual(deletion.deletions, [first.contactId])
        XCTAssertEqual(records.first?.removeFlag, true)
        ComputeContactDelta.markBatchAcked(deletion, records: &records, nowMs: 7)
        XCTAssertTrue(records.isEmpty)
    }

    func testCanonicalPhoneAndHash() throws {
        XCTAssertEqual(normalizePhoneNumber("  +١ (٢٠٢) 555-0101  "), "+12025550101")
        let one = ContactPhone(label: " mobile ", number: "+1 (202) 555-0101")
        let two = ContactPhone(label: "home", number: "123-456")
        let first = try SyncedContact(contactId: "1", displayName: "Cafe\u{0301} ", phones: [one, two])
        let second = try SyncedContact(contactId: "1", displayName: "Café", phones: [two, one])
        XCTAssertEqual(first, second)
        XCTAssertEqual(first.contentHash.count, 64)
    }

    func testFailedAndUnacknowledgedBatchesRetryFromDisk() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let store = ContactSyncStateStore(fileURL: root.appendingPathComponent("state.json"))
        var records = try store.load()
        let first = try contact(name: "First")
        let batch = ComputeContactDelta.prepare(contacts: [first], deviceId: "phone", records: &records, nowMs: 1)
        try store.save(records)
        records = try store.load()
        XCTAssertEqual(records.first?.syncStatus, .pending)
        let unacknowledged = ComputeContactDelta.prepare(contacts: [first], deviceId: "phone", records: &records, nowMs: 2)
        XCTAssertEqual(unacknowledged.upserts, batch.upserts)
        ComputeContactDelta.markBatchFailed(unacknowledged, records: &records, nowMs: 3)
        try store.save(records)
        records = try store.load()
        XCTAssertEqual(records.first?.syncStatus, .failed)
        let retry = ComputeContactDelta.prepare(contacts: [first], deviceId: "phone", records: &records, nowMs: 4)
        XCTAssertEqual(retry.upserts, batch.upserts)
        XCTAssertEqual(records.first?.syncStatus, .pending)
    }

    func testUploadChunksAndContactsStatus() async throws {
        let data = Data("test-data".utf8)
        let transport = ContactTransport(data: data)
        let client = makeClient(transport)
        let ack = try await client.uploadContactDelta(data, batchId: "batch-1", chunkSize: 4)
        XCTAssertEqual(ack.verifiedSha256, WiFiDropCrypto.sha256Hex(of: data))
        XCTAssertEqual(ack.appliedUpserts, 1)
        let offsets = await transport.offsets
        XCTAssertEqual(offsets, [0, 4, 8])
        let status = try await client.fetchContactsStatus()
        XCTAssertEqual(status.contactCount, 1)
        XCTAssertTrue(status.writeContactsGranted)
        XCTAssertNil(status.lastBatchId)
    }

    func testRejectsMismatchedAcknowledgementHash() async throws {
        let data = Data("test-data".utf8)
        let client = makeClient(ContactTransport(data: data, corruptAck: true))
        do {
            _ = try await client.uploadContactDelta(data, batchId: "batch-1", chunkSize: 4)
            XCTFail("Accepted an invalid digest")
        } catch WatchFSError.fileChecksumMismatch {}
    }

    @MainActor
    func testCoordinatorLogsOnlyMetadataOnFailureAndRetry() async throws {
        let name = "private-contact-name"
        let phone = "+12025550103"
        let thumbnail = "cHJpdmF0ZS1hdmF0YXI="
        let reader = Reader([try SyncedContact(contactId: "private-id", displayName: name,
                                               phones: [ContactPhone(label: "mobile", number: phone)],
                                               thumbnailBase64: thumbnail)])
        let key = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: key))
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(key)
        defer {
            defaults.removePersistentDomain(forName: key)
            try? FileManager.default.removeItem(at: root)
        }
        let store = ContactSyncStateStore(fileURL: root.appendingPathComponent("state.json"))
        var uploads = 0
        var logs: [String] = []
        let coordinator = ContactSyncCoordinator(reader: reader, store: store, deviceId: "phone", defaults: defaults,
            upload: { data, id, _ in
                uploads += 1
                XCTAssertEqual(try store.load().first?.syncStatus, .pending)
                if uploads == 1 { throw NSError(domain: name + phone, code: 1) }
                return ContactDeltaAck(status: "ok", batchId: id, appliedUpserts: 1, appliedDeletions: 0,
                                       verifiedSha256: WiFiDropCrypto.sha256Hex(of: data), syncBackend: "local")
            }, onLog: { logs.append($0) })
        await coordinator.syncNow(manual: true)
        XCTAssertEqual(try store.load().first?.syncStatus, .failed)
        await coordinator.syncNow(manual: true)
        XCTAssertEqual(try store.load().first?.syncStatus, .synced)
        XCTAssertEqual(coordinator.lastUpsertsCount, 1)
        await coordinator.syncNow(manual: true)
        XCTAssertEqual(coordinator.lastUpsertsCount, 0)
        XCTAssertEqual(uploads, 2)
        let log = logs.joined(separator: "\n")
        XCTAssertTrue(log.contains("sha256=verified"))
        XCTAssertTrue(log.contains("sync error"))
        [name, phone, thumbnail, "private-id"].forEach { XCTAssertFalse(log.contains($0)) }
    }

    @MainActor
    func testAutoSyncWaitsForCallToEnd() async throws {
        let key = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: key))
        defaults.set(true, forKey: "gw7_contacts_auto_sync")
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(key)
        defer {
            defaults.removePersistentDomain(forName: key)
            try? FileManager.default.removeItem(at: root)
        }
        var callActive = true
        let uploaded = expectation(description: "uploads after call")
        let reader = Reader([try contact(name: "First")])
        let coordinator = ContactSyncCoordinator(reader: reader,
            store: ContactSyncStateStore(fileURL: root.appendingPathComponent("state.json")),
            deviceId: "phone", defaults: defaults, isCallActive: { callActive },
            upload: { data, id, manual in
                XCTAssertFalse(manual)
                XCTAssertFalse(callActive)
                uploaded.fulfill()
                return ContactDeltaAck(status: "ok", batchId: id, appliedUpserts: 1, appliedDeletions: 0,
                                       verifiedSha256: WiFiDropCrypto.sha256Hex(of: data), syncBackend: "local")
            })
        await coordinator.syncNow(manual: false)
        XCTAssertEqual(reader.reads, 0)
        callActive = false
        coordinator.onCallEnded()
        await fulfillment(of: [uploaded], timeout: 3)
    }

    @MainActor
    func testContactObservationFollowsAutoSyncSetting() async throws {
        let key = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: key))
        defer { defaults.removePersistentDomain(forName: key) }
        let reader = Reader([])
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(key)
        let coordinator = ContactSyncCoordinator(reader: reader,
            store: ContactSyncStateStore(fileURL: file), deviceId: "phone", defaults: defaults,
            upload: { _, _, _ in throw WatchFSError.invalidResponse })

        XCTAssertFalse(reader.isObserving)
        coordinator.autoSyncEnabled = true
        XCTAssertTrue(reader.isObserving)
        coordinator.autoSyncEnabled = false
        XCTAssertFalse(reader.isObserving)
        await coordinator.syncNow(manual: true)
        XCTAssertEqual(reader.reads, 1)
    }

    private func contact(name: String) throws -> SyncedContact {
        try SyncedContact(contactId: "contact-1", displayName: name, phones: [])
    }

    private func makeClient(_ transport: ContactTransport) -> WatchFileManagerClient {
        WatchFileManagerClient(baseURL: URL(string: "http://127.0.0.1:8765")!,
                               token: String(repeating: "a", count: 32), transport: transport)
    }
}

@MainActor
private final class Reader: ContactReading {
    let authorizationStatus: ContactAuthorizationStatus = .authorized
    private let contacts: [SyncedContact]
    private(set) var reads = 0
    private(set) var isObserving = false

    init(_ contacts: [SyncedContact]) { self.contacts = contacts }
    func requestAccess() async throws {}
    func observeChanges(_ onChange: @escaping @MainActor () -> Void) { isObserving = true }
    func stopObservingChanges() { isObserving = false }
    func readContacts() async throws -> [SyncedContact] {
        reads += 1
        return contacts
    }
}

private actor ContactTransport: WatchHttpTransport {
    private let data: Data
    private let corruptAck: Bool
    private(set) var offsets: [Int] = []

    init(data: Data, corruptAck: Bool = false) {
        self.data = data
        self.corruptAck = corruptAck
    }

    func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        let url = try XCTUnwrap(request.url)
        XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer " + String(repeating: "a", count: 32))
        let response = try XCTUnwrap(HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil))
        if url.path == "/api/v1/contacts/status" {
            XCTAssertEqual(request.httpMethod, "GET")
            return (Data(#"{"contactCount":1,"writeContactsGranted":true,"lastSyncedMs":42}"#.utf8), response)
        }
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertEqual(url.path, "/api/v1/contacts/delta/chunk")
        let offset = try XCTUnwrap(Int(request.value(forHTTPHeaderField: "X-Loxis-Offset") ?? ""))
        offsets.append(offset)
        let chunk = try XCTUnwrap(request.httpBody)
        XCTAssertEqual(chunk, Data(data.dropFirst(offset).prefix(4)))
        let hash = WiFiDropCrypto.sha256Hex(of: data)
        XCTAssertEqual(request.value(forHTTPHeaderField: "X-Loxis-Sha256"), hash)
        XCTAssertEqual(request.value(forHTTPHeaderField: "X-Loxis-Chunk-Sha256"), WiFiDropCrypto.sha256Hex(of: chunk))
        XCTAssertEqual(request.value(forHTTPHeaderField: "X-Loxis-Total-Size"), String(data.count))
        XCTAssertEqual(request.value(forHTTPHeaderField: "X-Loxis-Batch-Id"), "batch-1")
        let next = offset + chunk.count
        let payload: [String: Any] = next == data.count
            ? ["status": "ok", "batchId": "batch-1", "appliedUpserts": 1, "appliedDeletions": 0,
               "verifiedSha256": corruptAck ? String(repeating: "0", count: 64) : hash, "syncBackend": "local"]
            : ["nextOffset": next, "totalSize": data.count, "isComplete": false]
        return (try JSONSerialization.data(withJSONObject: payload), response)
    }
}
