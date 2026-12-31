import Foundation
import XCTest
@testable import WearProxy

final class SleepHydrationPerformanceTests: XCTestCase {
    func testUnchangedEpochsReuseOnlyCurrentAuthorizationAndRecheckDiskChanges() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let inbox = HealthInbox(dir)
        let start: Int64 = 1_800_000
        let rows = (0..<2).map { i -> HealthRecord in
            let at = start + Int64(i) * 30_000
            return .init(id: UUID().uuidString.lowercased(), kind: "sleepEpoch",
                startMs: at, endMs: at + 30_000,
                values: ["sessionMs": Double(start), "accSamples": 750, "motionVariance": 0],
                source: "wear", quality: "measured",
                payloadBase64: Data([32, 3, 32, 3]).base64EncodedString())
        }
        let marker = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepSession",
            startMs: start, endMs: start + 60_000, values: ["epochs": 2],
            source: "wear", quality: "measured")
        for row in rows + [marker] { try inbox.commit(row) }
        let headers = try inbox.summaries()
        var scope = UUID()
        var reads = 0
        func read(_ id: String) throws -> HealthRecord? {
            reads += 1
            return try inbox.record(id, quarantineInvalidSleep: false)
        }
        func hydrate(_ allowed: () -> Bool = { true }) throws -> HealthInbox.DashboardHydration {
            try inbox.dashboardHydration(headers, stillAllowed: allowed, readRecord: read,
                                         cacheAuthorization: scope)
        }

        let first = try hydrate()
        XCTAssertEqual(first.hydration[start], .loaded)
        XCTAssertEqual(reads, 2)
        reads = 0
        let warm = try hydrate()
        XCTAssertEqual(warm.records, first.records)
        XCTAssertEqual(warm.hydration, first.hydration)
        XCTAssertEqual(reads, 0, "Unchanged protected epochs must not reread their payload files")

        scope = UUID()
        reads = 0
        XCTAssertEqual(try hydrate().hydration[start], .loaded)
        XCTAssertEqual(reads, 2, "Authorization change must not reuse old data")

        reads = 0
        var checks = 0
        let revoked = try hydrate {
            checks += 1
            return checks < 3
        }
        XCTAssertTrue(revoked.records.allSatisfy { !$0.isSleepFeature })
        XCTAssertTrue(revoked.hydration.isEmpty)
        reads = 0
        XCTAssertEqual(try hydrate().hydration[start], .loaded)
        XCTAssertEqual(reads, 2, "Revocation drops cached payloads even if the scope token is retained")

        // External replacement of a payload with unchanged header fields must
        // not be accepted by the warmed cache (size and inode can change).
        let last = rows[1]
        let url = dir.appendingPathComponent(last.id).appendingPathExtension("json")
        let invalid = HealthRecord(id: last.id, kind: last.kind, startMs: last.startMs,
            endMs: last.endMs, values: last.values, source: last.source,
            quality: last.quality, payloadBase64: "AAAA")
        try HealthWire.encode(invalid).write(to: url, options: .atomic)
        reads = 0
        let malformed = try hydrate()
        XCTAssertEqual(malformed.hydration[start], .invalidPayload)
        XCTAssertGreaterThan(reads, 0)
        XCTAssertTrue(malformed.records.allSatisfy { $0.payloadBase64 == nil })

        try HealthWire.encode(last).write(to: url, options: .atomic)
        reads = 0
        XCTAssertEqual(try hydrate().records, first.records)
        XCTAssertEqual(reads, 2, "A failed group cannot seed the successful cache")
        inbox.invalidateHeaders()
        reads = 0
        XCTAssertEqual(try hydrate().hydration[start], .loaded)
        XCTAssertEqual(reads, 2, "Header invalidation drops cached payloads")

        try FileManager.default.removeItem(at: url)
        let missing = try hydrate()
        XCTAssertEqual(missing.hydration[start], .missingRow)
        XCTAssertTrue(missing.records.allSatisfy { $0.payloadBase64 == nil })
    }
}