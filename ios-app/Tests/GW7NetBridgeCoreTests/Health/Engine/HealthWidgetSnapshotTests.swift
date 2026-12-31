import Foundation
import XCTest
@testable import HealthWidgetSnapshotCore
@testable import WearProxy

final class HealthWidgetSnapshotTests: XCTestCase {
    private var cal: Calendar {
        var c = Calendar(identifier: .gregorian); c.timeZone = TimeZone(secondsFromGMT: 0)!
        return c
    }
    func testQueuedOldWriteCannotSurviveRevokeOrNewObservation() {
        var fence = HealthWidgetWriteFence()
        let pending = fence.advance()
        XCTAssertTrue(fence.permits(pending, enabled: true))
        XCTAssertFalse(fence.permits(pending, enabled: false))
        let fresh = fence.advance()
        XCTAssertFalse(fence.permits(pending, enabled: true))
        XCTAssertTrue(fence.permits(fresh, enabled: true))
    }
    func testZeroAndUnknownRemainDifferent() throws {
        var s = HealthWidgetSnapshot(at: Date(), calendar: cal)
        XCTAssertNil(s.steps)
        s.steps = 0; s.battery = 0; s.batteryAt = s.updated
        let bytes = try JSONEncoder().encode(s)
        XCTAssertEqual(HealthWidgetSnapshot.decode(bytes), s)
        XCTAssertNil(HealthWidgetSnapshot.decode(bytes)?.energy)
        XCTAssertEqual(HealthWidgetSnapshot.decode(bytes)?.steps, 0)
    }
    func testStrictSchemaAndReadBudget() throws {
        let s = HealthWidgetSnapshot(at: Date(), calendar: cal)
        let bytes = try JSONEncoder().encode(s)
        var dict = try XCTUnwrap(JSONSerialization.jsonObject(with: bytes) as? [String: Any])
        dict["recordID"] = "never"
        XCTAssertNil(HealthWidgetSnapshot.decode(try JSONSerialization.data(withJSONObject: dict)))
        XCTAssertNil(HealthWidgetSnapshot.decode(Data(repeating: 32, count: 1025)))
        var unsafe = s; unsafe.battery = 90
        XCTAssertFalse(unsafe.isValid)
        unsafe = s; unsafe.sleep = 101
        XCTAssertFalse(unsafe.isValid)
    }
    func testScheduledVitalExpiryMidnightAndTimezoneChange() throws {
        let start = cal.startOfDay(for: Date()), t = start.addingTimeInterval(7200)
        var s = HealthWidgetSnapshot(at: t, calendar: cal)
        s.steps = 3; s.heartRate = 80; s.heartAt = t
        s.battery = 0; s.batteryAt = t.addingTimeInterval(-1000)
        XCTAssertEqual(s.expirations, [t.addingTimeInterval(2600), t.addingTimeInterval(3600), s.dayEnd])
        let entry = try XCTUnwrap(s.visible(at: t.addingTimeInterval(2600), calendar: cal))
        XCTAssertNil(entry.battery); XCTAssertEqual(entry.heartRate, 80)
        XCTAssertNil(s.visible(at: t.addingTimeInterval(3600), calendar: cal)?.heartRate)
        XCTAssertNil(s.visible(at: s.dayEnd, calendar: cal))
        XCTAssertNil(s.visible(at: t.addingTimeInterval(-1), calendar: cal))
        var shifted = cal; shifted.timeZone = TimeZone(secondsFromGMT: 7200)!
        XCTAssertNil(s.visible(at: t, calendar: shifted))
    }

    func testReadARevokePublishBFinishAIsEmpty() throws {
        let now = Date()
        var s = HealthWidgetSnapshot(at: now, calendar: cal); s.sleep = 82
        let a = HealthWidgetPublication(generation: UUID(), snapshot: s)
        let inFlight = try XCTUnwrap(HealthWidgetPublication.decode(try a.encode()))
        var marker: UUID? = a.generation
        XCTAssertNotNil(inFlight.checked(s, current: { marker }))
        marker = nil
        XCTAssertNil(inFlight.checked(s, current: { marker }))
        let b = HealthWidgetPublication(generation: UUID(), snapshot: s)
        marker = b.generation
        XCTAssertNil(inFlight.checked(s, current: { marker }), "An open inode from A is not publication B")
        XCTAssertNotNil(b.checked(s, current: { marker }))
        XCTAssertNil(HealthWidgetPublication.decode(try JSONEncoder().encode(s)), "A pre-generation snapshot cannot be reused")
    }

    func testRemovingSleepPermissionKeepsBaseVitalsButNotOldScoresOrReceipt() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let suite = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { try? FileManager.default.removeItem(at: root); defaults.removePersistentDomain(forName: suite) }
        let sync = HealthPhoneSync(defaults: defaults, root: root), peer = UUID()
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        let now = Date(timeIntervalSince1970: 1_800_000_000), measured = now.addingTimeInterval(-15)
        var basic = HealthWidgetSnapshot(at: now, calendar: cal)
        basic.steps = 1_120; basic.goal = 8_000
        basic.heartRate = 68; basic.heartAt = measured; basic.battery = 73; basic.batteryAt = measured
        XCTAssertNil(basic.removingScores(), "Opening the dashboard with no scores must not cancel a pending base write")
        let basicContext = try XCTUnwrap(sync.withWidgetContext(sync.dashboardSnapshotVersion, establishScoreProof: true) { ($0, $1) })
        XCTAssertNil(basicContext.1)
        func roundTrip(_ p: HealthWidgetPublication, _ context: (String, String?)) throws -> HealthWidgetSnapshot? {
            let receipt = try XCTUnwrap(p.receipt(origin: context.0, scoreProof: context.1, build: "42", calendar: cal))
            let record = try XCTUnwrap(HealthWidgetPublication.decode(try p.encode()))
            return record.restored(receipt: receipt, origin: context.0, scoreProof: context.1, build: "42", now: now, calendar: cal)
        }
        XCTAssertEqual(try roundTrip(.init(generation: UUID(), snapshot: basic), basicContext), basic)

        XCTAssertTrue(sync.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        let scoredVersion = sync.dashboardSnapshotVersion
        let scoredContext = try XCTUnwrap(sync.withWidgetContext(scoredVersion, establishScoreProof: true) { ($0, $1) })
        XCTAssertNotNil(scoredContext.1)
        var scored = basic; scored.sleep = 83; scored.energy = 74
        let old = HealthWidgetPublication(generation: UUID(), snapshot: scored)
        let oldReceipt = try XCTUnwrap(old.receipt(origin: scoredContext.0, scoreProof: scoredContext.1, build: "42", calendar: cal))
        do {
            let center = NotificationCenter.default
            let fullWipe = center.addObserver(forName: .init("Loxis.health.widgetDataInvalidated"), object: nil, queue: nil) { n in
                if (n.object as? HealthPhoneSync) === sync { XCTFail("Changing only Sleep Features must not erase base widgets") }
            }
            let revoked = expectation(description: "Republish non-score fields under the new consent")
            let scopeOnly = center.addObserver(forName: .init("Loxis.health.widgetSleepConsentRevoked"), object: nil, queue: nil) { n in
                guard (n.object as? HealthPhoneSync) === sync else { return }
                XCTAssertEqual(n.userInfo?["previousVersion"] as? HealthDashboardSnapshotVersion, scoredVersion)
                XCTAssertEqual(n.userInfo?["previousOrigin"] as? String, scoredContext.0)
                XCTAssertEqual(n.userInfo?["version"] as? HealthDashboardSnapshotVersion, sync.dashboardSnapshotVersion)
                revoked.fulfill()
            }
            defer { center.removeObserver(fullWipe); center.removeObserver(scopeOnly) }
            XCTAssertTrue(sync.setSleepFeaturesEnabled(false, expectedPeerId: nil))
            wait(for: [revoked], timeout: 2)
        }
        XCTAssertNil(sync.withWidgetContext(scoredVersion) { _, _ in true }, "An old queued score write must fail")
        let current = try XCTUnwrap(sync.withWidgetContext(sync.dashboardSnapshotVersion, establishScoreProof: true) { ($0, $1) })
        XCTAssertNil(current.1)
        XCTAssertNil(old.restored(receipt: oldReceipt, origin: current.0, scoreProof: current.1, build: "42", now: now, calendar: cal))
        let stripped = try XCTUnwrap(scored.removingScores())
        XCTAssertEqual(stripped, basic, "Drop sleep and energy, keep steps, goal, HR and measured battery timestamps")
        let fresh = HealthWidgetPublication(generation: UUID(), snapshot: stripped)
        XCTAssertNil(old.checked(scored, current: { fresh.generation }))
        XCTAssertEqual(try roundTrip(fresh, current), basic)
        sync.connected(UUID())
        XCTAssertNil(sync.withWidgetContext(sync.dashboardSnapshotVersion) { _, _ in true }, "Unapproved peer cannot reuse these readings")
    }

    func testWidgetStepsUseDailyCounterAndOnlyLaterNativeDeltasOnce() {
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let midnight = Int64(cal.startOfDay(for: now).timeIntervalSince1970 * 1_000)
        func row(_ start: Int64, _ end: Int64, _ delta: Double, _ total: Double? = nil,
                 _ source: String = "wear", _ quality: String = "measured") -> HealthRecord {
            var values = ["steps": delta]; values["dailyTotal"] = total
            return .init(id: UUID().uuidString.lowercased(), kind: "steps",
                         startMs: midnight + start * 1_000, endMs: midnight + end * 1_000,
                         values: values, source: source, quality: quality)
        }
        let baseline = row(300, 600, 50, 1_000), after = row(600, 720, 120)
        let mixed = [after, after, row(600, 720, 120), row(530, 570, 80), row(590, 590, 10),
                     row(721, 750, 500, nil, "appleHealthImport"), row(751, 770, 250, nil, "wear", "estimated")]
        var steps = HealthWidgetStepLedger()
        XCTAssertEqual(steps.ingest([baseline], origin: "peerA|basic|-", now: now, calendar: cal), 1_000)
        XCTAssertEqual(steps.ingest(mixed, origin: "peerA|basic|-", now: now, calendar: cal), 1_120)
        XCTAssertEqual(steps.ingest([baseline, after], origin: "peerA|basic|-", now: now, calendar: cal), 1_120)
        XCTAssertNil(steps.ingest([], origin: "peerB|basic|-", now: now, calendar: cal), "Changing peer must discard A's history")
        XCTAssertEqual(steps.ingest([baseline], origin: "peerB|basic|-", now: now, calendar: cal), 1_000)
        let tomorrow = cal.date(byAdding: .day, value: 1, to: now)!
        XCTAssertNil(steps.ingest([after], origin: "peerB|basic|-", now: tomorrow, calendar: cal), "Yesterday cannot become a new day's total")
    }

    func testRealNativeCommitUnrelatedRefreshColdStartAndScoreRevocation() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let peer = UUID(), sync = HealthPhoneSync(defaults: defaults, root: root)
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        XCTAssertTrue(sync.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        let now = Date(), vA = sync.dashboardSnapshotVersion
        var s = HealthWidgetSnapshot(at: now, calendar: cal); s.energy = 71; s.sleep = 85
        let a = HealthWidgetPublication(generation: UUID(), snapshot: s)
        let context = try XCTUnwrap(sync.withWidgetContext(vA, establishScoreProof: true) { ($0, $1) })
        let receipt = try XCTUnwrap(a.receipt(origin: context.0, scoreProof: context.1, build: "42", calendar: cal))
        func deliver(_ r: HealthRecord, _ phone: HealthPhoneSync) throws {
            let done = expectation(description: "store \(r.kind)")
            phone.receive(try HealthWire.records(r), from: peer, negotiatedSleep: true) { result in
                XCTAssertEqual(result, .saved(r.id)); done.fulfill()
            }
            wait(for: [done], timeout: 5)
        }
        let hr = HealthRecord(id: UUID().uuidString.lowercased(), kind: "heartRate", startMs: 1, endMs: 2,
                              values: ["bpm": 72], source: "wear", quality: "measured")
        try deliver(hr, sync)
        XCTAssertNotEqual(vA.content, sync.dashboardSnapshotVersion.content)
        func restored(_ phone: HealthPhoneSync) -> HealthWidgetSnapshot? {
            phone.withWidgetContext(phone.dashboardSnapshotVersion) { origin, proof in
                a.restored(receipt: receipt, origin: origin, scoreProof: proof, build: "42", now: now, calendar: self.cal)
            } ?? nil
        }
        XCTAssertEqual(restored(sync)?.sleep, 85); XCTAssertEqual(restored(sync)?.energy, 71)
        let cold = HealthPhoneSync(defaults: defaults, root: root); cold.connected(peer)
        XCTAssertEqual(restored(cold)?.energy, 71)
        XCTAssertNil(a.restored(receipt: receipt, origin: context.0, scoreProof: context.1, build: "42",
                                now: s.dayEnd, calendar: cal))
        let marker = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepSession", startMs: 60_000,
                                  endMs: 120_000, values: ["epochs": 2], source: "wear", quality: "measured")
        try deliver(marker, cold); XCTAssertNil(restored(cold))
        let next = try XCTUnwrap(cold.withWidgetContext(cold.dashboardSnapshotVersion, establishScoreProof: true) { ($0, $1) })
        XCTAssertNotNil(next.1); XCTAssertNotEqual(next.1, context.1)
        XCTAssertTrue(cold.setSleepFeaturesEnabled(false, expectedPeerId: nil))
        XCTAssertTrue(cold.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        XCTAssertNil(cold.withWidgetContext(cold.dashboardSnapshotVersion) { $1 } ?? nil)
        XCTAssertNil(restored(cold))
        cold.connected(UUID()); XCTAssertNil(restored(cold))
    }
}
