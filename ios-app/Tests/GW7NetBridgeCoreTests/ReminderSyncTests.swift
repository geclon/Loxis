import Foundation
import XCTest
@testable import WearProxy

final class ReminderSyncTests: XCTestCase {
    func testDeltaDetectsEditsAndKeepsTombstonesUntilVerifiedAck() throws {
        let first = ReminderSnapshot(reminderId: "a", title: "First", calendarTitle: "Test")
        let second = ReminderSnapshot(reminderId: "b", title: "Second", calendarTitle: "Test")
        let initial = try XCTUnwrap(ComputeReminderDelta.batches(
            for: [second, first], previous: ReminderSyncState(), deviceId: "test-phone").first)
        XCTAssertEqual(initial.upserts.map(\.reminder.reminderId), ["a", "b"])

        var state = ReminderSyncState()
        state.stage(initial)
        XCTAssertEqual(state.records["a"]?.status, .pending)
        try state.acknowledge(ack(for: initial), sha256: hash(of: initial))
        XCTAssertEqual(state.records["a"]?.status, .synced)
        XCTAssertTrue(try ComputeReminderDelta.batches(for: [first, second], previous: state, deviceId: "test-phone").isEmpty)

        let edited = ReminderSnapshot(reminderId: "b", title: "Second", isCompleted: true, calendarTitle: "Test")
        let batch = try XCTUnwrap(ComputeReminderDelta.batches(for: [edited], previous: state, deviceId: "test-phone").first)
        XCTAssertEqual(batch.deletions, ["a"])
        XCTAssertEqual(batch.upserts.map(\.reminder), [edited])
        state.stage(batch)
        XCTAssertEqual(state.records["a"]?.removeFlag, true)
        XCTAssertThrowsError(try state.acknowledge(ack(for: batch), sha256: String(repeating: "0", count: 64)))
        XCTAssertEqual(state.records["a"]?.removeFlag, true)
        try state.acknowledge(ack(for: batch), sha256: hash(of: batch))
        XCTAssertNil(state.records["a"])
        XCTAssertNil(state.pending)
    }

    @MainActor
    func testLostAckRetriesSameBytesBeforeRecomputingDelta() async throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = ReminderSyncStateStore(fileURL: directory.appendingPathComponent("sync.json"))
        let reader = TestReader()
        reader.reminders = [ReminderSnapshot(reminderId: "a", title: "First", calendarTitle: "Test")]
        var sent: [Data] = []
        let coordinator = ReminderSyncCoordinator(reader: reader, store: store, deviceId: "test-phone", upload: { data, _, _ in
            sent.append(data)
            if sent.count == 1 { throw URLError(.networkConnectionLost) }
            let batch = try JSONDecoder().decode(ReminderDeltaBatch.self, from: data)
            return try self.ack(for: batch)
        })
        await coordinator.syncNow(manual: true)
        let pending = try XCTUnwrap(store.load().pending)
        XCTAssertEqual(try ComputeReminderDelta.encoder().encode(pending), sent.first)

        reader.reminders = []
        await coordinator.syncNow(manual: true)
        XCTAssertEqual(sent.count, 3)
        XCTAssertEqual(sent.first, sent.dropFirst().first)
        let removal = try JSONDecoder().decode(ReminderDeltaBatch.self, from: XCTUnwrap(sent.last))
        XCTAssertEqual(removal.deletions, ["a"])
        XCTAssertTrue(try store.load().records.isEmpty)
        XCTAssertEqual(coordinator.deletions, 1)
    }

    func testFlatWireFormatAndDeterministicHash() throws {
        let reminder = ReminderSnapshot(reminderId: "id", title: "Title", notes: String(repeating: "😀", count: 2000),
                                        dueAtMs: 1764547200000, dueDay: "2025-12-01", priority: 5,
                                        calendarTitle: "Test", lastModifiedMs: 1)
        let upsert = try ReminderUpsert(reminder)
        XCTAssertEqual(upsert.contentHash, try ReminderUpsert(reminder).contentHash)
        XCTAssertEqual(reminder.notes?.unicodeScalars.count, 1024)
        let batch = ReminderDeltaBatch(deviceId: "test-phone", upserts: [upsert], deletions: [])
        let data = try ComputeReminderDelta.encoder().encode(batch)
        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
        let rows = try XCTUnwrap(json["upserts"] as? [[String: Any]])
        XCTAssertEqual(json["protocol"] as? String, "gw7-reminders-delta-v1")
        XCTAssertEqual(rows.first?["reminderId"] as? String, "id")
        XCTAssertEqual(rows.first?["contentHash"] as? String, upsert.contentHash)
        XCTAssertEqual(try JSONDecoder().decode(ReminderDeltaBatch.self, from: data), batch)
    }

    @MainActor
    func testAutoSyncObservationFollowsSetting() throws {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let suiteName = "test.reminders.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer {
            try? FileManager.default.removeItem(at: directory)
            defaults.removePersistentDomain(forName: suiteName)
        }
        let store = ReminderSyncStateStore(fileURL: directory.appendingPathComponent("sync.json"))
        let reader = TestReader()
        let coordinator = ReminderSyncCoordinator(
            reader: reader, store: store, deviceId: "test-phone", defaults: defaults,
            upload: { data, _, _ in
                let batch = try JSONDecoder().decode(ReminderDeltaBatch.self, from: data)
                return try self.ack(for: batch)
            }
        )

        XCTAssertFalse(coordinator.autoSyncEnabled)
        XCTAssertEqual(reader.observeCalls, 0)
        XCTAssertEqual(reader.stopObserveCalls, 0)

        coordinator.autoSyncEnabled = true
        XCTAssertEqual(reader.observeCalls, 1)
        XCTAssertEqual(reader.stopObserveCalls, 0)

        coordinator.autoSyncEnabled = false
        XCTAssertEqual(reader.observeCalls, 1)
        XCTAssertEqual(reader.stopObserveCalls, 1)
    }

    private func hash(of batch: ReminderDeltaBatch) throws -> String {
        WiFiDropCrypto.sha256Hex(of: try ComputeReminderDelta.encoder().encode(batch))
    }

    private func ack(for batch: ReminderDeltaBatch) throws -> ReminderDeltaAck {
        ReminderDeltaAck(status: "ok", batchId: batch.batchId, verifiedSha256: try hash(of: batch),
                         appliedUpserts: batch.upserts.count, appliedDeletions: batch.deletions.count)
    }
}

@MainActor
private final class TestReader: ReminderReading {
    let authorizationStatus: ReminderAuthorization = .authorized
    var reminders: [ReminderSnapshot] = []
    var observeCalls = 0
    var stopObserveCalls = 0
    func requestAccess() async throws {}
    func readReminders() async throws -> [ReminderSnapshot] { reminders }
    func observeChanges(_ handler: @escaping @MainActor () -> Void) { observeCalls += 1 }
    func stopObservingChanges() { stopObserveCalls += 1 }
}
