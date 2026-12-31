import Foundation
import XCTest
@testable import WearProxy

final class HealthShortcutReceiptsTests: XCTestCase {
    private let suite = "HealthShortcutReceiptsTests.\(UUID().uuidString)"
    private lazy var defaults = UserDefaults(suiteName: suite)!
    private let now = Date(timeIntervalSince1970: 1_704_103_200)
    private let version = HealthDashboardSnapshotVersion(authorization: UUID(), content: UUID())

    private var calendar: Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 7200)!
        return calendar
    }

    override func tearDown() {
        // Receipt-storage tests may have created an isolated encrypted key.
        _ = HealthShortcutsSyncLedger.reset(defaults: defaults)
        defaults.removePersistentDomain(forName: suite)
        super.tearDown()
    }

    private func row(_ kind: String, _ values: [String: Double], at offset: TimeInterval = -60,
                     source: String = "wear", quality: String = "measured") -> HealthRecord {
        let ms = Int64(now.addingTimeInterval(offset).timeIntervalSince1970 * 1000)
        return .init(id: UUID().uuidString.lowercased(), kind: kind, startMs: ms, endMs: ms,
                     values: values, source: source, quality: quality)
    }

    private func pending(_ rows: [HealthRecord], version v: HealthDashboardSnapshotVersion? = nil,
                         at date: Date? = nil) throws -> [HealthShortcutPendingSample] {
        try HealthShortcutReceipts.pending(from: rows, version: v ?? version, now: date ?? now,
                                           calendar: calendar, defaults: defaults)
    }

    private func sample(_ kind: HealthShortcutMetric, in pending: [HealthShortcutPendingSample],
                        file: StaticString = #filePath, line: UInt = #line) throws -> HealthShortcutPendingSample {
        let matches = pending.filter { $0.metric == kind }
        XCTAssertEqual(matches.count, 1, file: file, line: line)
        return try XCTUnwrap(matches.first, file: file, line: line)
    }

    @discardableResult
    private func claim(_ s: HealthShortcutPendingSample, version v: HealthDashboardSnapshotVersion? = nil,
                       at date: Date? = nil) throws -> Bool {
        try HealthShortcutReceipts.claim(s.receipt, version: v ?? version, now: date ?? now, defaults: defaults)
    }

    @discardableResult
    private func ack(_ s: HealthShortcutPendingSample, version v: HealthDashboardSnapshotVersion? = nil,
                     at date: Date? = nil) throws -> Bool {
        try HealthShortcutReceipts.acknowledge(s.receipt, version: v ?? version,
                                               now: date ?? now, defaults: defaults)
    }

    private func legacy(_ rows: [HealthRecord]) {
        _ = HealthShortcutsSyncLedger.nextDelta(from: rows, now: now, calendar: calendar,
                                                markAsSynced: true, defaults: defaults)
    }

    func testOnlyAcknowledgedHeartRateAdvancesAndStepsAndDistanceRemainPending() throws {
        let rows = [row("heartRate", ["bpm": 54]), row("steps", ["dailyTotal": 311]),
                    row("distance", ["meters": 254, "walkingRunning": 1])]
        let first = try pending(rows)
        let hr = try sample(.heartRate, in: first)
        XCTAssertEqual(hr.value, 54)
        XCTAssertEqual(hr.date, now.addingTimeInterval(-60))
        XCTAssertTrue(try claim(hr))
        XCTAssertTrue(try ack(hr))
        // The delivering Shortcut both replays its ACK and is restarted.
        XCTAssertTrue(try ack(hr))
        let retry = try pending(rows)
        XCTAssertEqual(Set(retry.map(\.metric)), Set([.steps, .distance]))
        XCTAssertEqual(try sample(.steps, in: retry).value, 311)
        XCTAssertEqual(try sample(.distance, in: retry).value, 254)
    }

    func testClaimIsRequiredAndInterruptedWriteStaysHeldWithoutBlockingOtherMetrics() throws {
        let rows = [row("steps", ["dailyTotal": 40]), row("floors", ["floors": 2])]
        let steps = try sample(.steps, in: pending(rows))
        XCTAssertThrowsError(try ack(steps))
        XCTAssertEqual(try pending(rows).count, 2)
        XCTAssertTrue(try claim(steps))
        XCTAssertFalse(try claim(steps))
        // Simulate the gap between Log Health Sample and Loxis' ACK. A new defaults
        // handle/new data must not re-offer a write whose outcome is unknown.
        let reloaded = try XCTUnwrap(UserDefaults(suiteName: suite))
        let all = rows + [row("steps", ["dailyTotal": 47], at: -1)]
        let v2 = HealthDashboardSnapshotVersion(authorization: version.authorization, content: UUID())
        let retry = try HealthShortcutReceipts.pending(from: all, version: v2, now: now, calendar: calendar,
                                                       defaults: reloaded)
        XCTAssertEqual(retry.map(\.metric), [.floors])
        let floors = try sample(.floors, in: retry)
        XCTAssertTrue(try claim(floors, version: v2))
        XCTAssertTrue(try ack(floors, version: v2))
        XCTAssertTrue(try pending(all, version: v2).isEmpty)
        // Only a verified successful write gets this ACK; it commits 40, not 47.
        XCTAssertTrue(try ack(steps, version: v2))
        XCTAssertEqual(try sample(.steps, in: pending(all, version: v2)).value, 7)
    }

    func testConcurrentClaimsAllowOnlyOneAppleWriteAndAcknowledgementsAreIdempotent() throws {
        let rows = [row("steps", ["dailyTotal": 100])]
        // Two separate preparations, as on two overlapping invocations.
        let a = try sample(.steps, in: pending(rows))
        let b = try sample(.steps, in: pending(rows))
        let capturedDefaults = defaults, capturedNow = now, capturedVersion = version
        let claims = Outcomes()
        let tokens = [a.receipt, b.receipt]
        DispatchQueue.concurrentPerform(iterations: 2) { n in
            do {
                let won = try HealthShortcutReceipts.claim(tokens[n], version: capturedVersion,
                                                          now: capturedNow, defaults: capturedDefaults)
                claims.add(won ? n : -1)
            } catch { claims.add(-2) }
        }
        let outcomes = claims.values
        XCTAssertEqual(outcomes.filter { $0 == -1 }.count, 1)
        XCTAssertEqual(outcomes.filter { $0 >= 0 }.count, 1)
        let winner = try XCTUnwrap(outcomes.first { $0 >= 0 })
        let acknowledgements = Outcomes()
        DispatchQueue.concurrentPerform(iterations: 2) { _ in
            do {
                let ok = try HealthShortcutReceipts.acknowledge(tokens[winner], version: capturedVersion,
                                                               now: capturedNow, defaults: capturedDefaults)
                acknowledgements.add(ok ? 1 : 0)
            } catch { acknowledgements.add(-1) }
        }
        XCTAssertEqual(acknowledgements.values, [1, 1])
        XCTAssertTrue(try pending(rows).isEmpty)
        let higher = rows + [row("steps", ["dailyTotal": 103], at: -1)]
        XCTAssertEqual(try sample(.steps, in: pending(higher)).value, 3)
    }

    private final class Outcomes: @unchecked Sendable {
        private let lock = NSLock()
        private var storage: [Int] = []
        func add(_ n: Int) { lock.lock(); defer { lock.unlock() }; storage.append(n) }
        var values: [Int] { lock.lock(); defer { lock.unlock() }; return storage }
    }

    func testEmptyAndIneligibleRecordsDoNotAdvanceAnythingOrCreateSamples() throws {
        XCTAssertTrue(try pending([]).isEmpty)
        let excluded = [row("heartRate", ["bpm": 71], source: "googleHealth"),
                        row("hrv", ["rmssdMs": 42]), row("sleepEpoch", ["stage": 2]),
                        row("steps", ["dailyTotal": 300], quality: "estimated"),
                        row("distance", ["meters": 48]), row("spo2", ["percent": 98], at: 15)]
        XCTAssertTrue(try pending(excluded).isEmpty)
        XCTAssertTrue(try pending(excluded).isEmpty)
        XCTAssertFalse(HealthShortcutReceipts.needsLegacyDecision(defaults: defaults))
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))
        let native = row("heartRate", ["bpm": 60], at: -120)
        let kept = try pending(excluded + [native])
        XCTAssertEqual(kept.count, 1)
        XCTAssertEqual(try sample(.heartRate, in: kept).value, 60)
    }

    func testBodyFatAndLeanMassUseIndependentReceiptsEvenOnTheSameMeasurement() throws {
        let both = row("bia", ["bodyFatPercent": 23, "leanMassKg": 50])
        let first = try pending([both])
        let fat = try sample(.bodyFatPercent, in: first), lean = try sample(.leanMassKg, in: first)
        XCTAssertNotEqual(fat.receipt, lean.receipt)
        XCTAssertTrue(try claim(fat))
        XCTAssertTrue(try ack(fat))
        XCTAssertEqual(try pending([both]).map(\.metric), [.leanMassKg])
        let newerFat = row("bia", ["bodyFatPercent": 22], at: -10)
        let newerRows = [newerFat, both]
        let retry = try pending(newerRows)
        XCTAssertEqual(try sample(.bodyFatPercent, in: retry).value, 22)
        let remainingLean = try sample(.leanMassKg, in: retry)
        XCTAssertEqual(remainingLean.value, 50)
        XCTAssertEqual(remainingLean.date, lean.date)
        XCTAssertTrue(try claim(remainingLean))
        XCTAssertTrue(try ack(remainingLean))
        XCTAssertEqual(try pending(newerRows).map(\.metric), [.bodyFatPercent])
    }

    func testNextLocalDayGetsItsOwnCounterAndDoesNotReplayOldVitals() throws {
        let first = [row("steps", ["dailyTotal": 72]), row("heartRate", ["bpm": 64])]
        for value in try pending(first) {
            XCTAssertTrue(try claim(value))
            XCTAssertTrue(try ack(value))
        }
        let tomorrow = try XCTUnwrap(calendar.date(byAdding: .day, value: 1, to: calendar.startOfDay(for: now)))
        let offset = tomorrow.timeIntervalSince(now) + 10
        let nextRows = first + [row("steps", ["dailyTotal": 11], at: offset)]
        let date = tomorrow.addingTimeInterval(20)
        let next = try pending(nextRows, at: date)
        XCTAssertEqual(next.map(\.metric), [.steps])
        let steps = try sample(.steps, in: next)
        XCTAssertEqual(steps.value, 11)
        XCTAssertTrue(try claim(steps, at: date))
        XCTAssertTrue(try ack(steps, at: date))
        XCTAssertTrue(try pending(nextRows, at: date).isEmpty)
    }

    func testAuthorizationChangesOrExplicitResetCannotCommitOldReceipts() throws {
        let rows = [row("daylight", ["daylightMinutes": 10])]
        let token = try sample(.daylight, in: pending(rows))
        XCTAssertTrue(try claim(token))
        let differentOwner = HealthDashboardSnapshotVersion(authorization: UUID(), content: version.content)
        XCTAssertThrowsError(try ack(token, version: differentOwner))
        HealthShortcutsSyncLedger.reset(defaults: defaults)
        XCTAssertThrowsError(try ack(token))
    }

    func testLegacyBulkMarkerRequiresExplicitBaselineAndNeverReplaysUnverifiedHistory() throws {
        let before = [row("steps", ["dailyTotal": 256]), row("heartRate", ["bpm": 54]),
                      row("bia", ["bodyFatPercent": 21, "leanMassKg": 49])]
        legacy(before)
        let original = try XCTUnwrap(defaults.data(forKey: "loxis_health_shortcuts_cursor_v1"))
        XCTAssertTrue(HealthShortcutReceipts.needsLegacyDecision(defaults: defaults))
        let newer = before + [row("steps", ["dailyTotal": 311], at: -10),
                              row("heartRate", ["bpm": 67], at: -10)]
        XCTAssertThrowsError(try pending(newer))
        XCTAssertEqual(defaults.data(forKey: "loxis_health_shortcuts_cursor_v1"), original)
        try HealthShortcutReceipts.continueFromLegacy(defaults: defaults)
        XCTAssertFalse(HealthShortcutReceipts.needsLegacyDecision(defaults: defaults))
        XCTAssertTrue(try pending(before).isEmpty)
        let next = try pending(newer)
        XCTAssertEqual(Set(next.map(\.metric)), Set([.steps, .heartRate]))
        XCTAssertEqual(try sample(.steps, in: next).value, 55)
        XCTAssertEqual(try sample(.heartRate, in: next).value, 67)
    }

    func testUnreadableLegacyMarkerCannotBeUsedToRecoverOrReplayOldTotals() throws {
        let unreadable = Data([0x7b, 0x22])
        defaults.set(unreadable, forKey: "loxis_health_shortcuts_cursor_v1")
        let rows = [row("steps", ["dailyTotal": 311])]
        XCTAssertThrowsError(try pending(rows))
        XCTAssertThrowsError(try HealthShortcutReceipts.continueFromLegacy(defaults: defaults))
        XCTAssertThrowsError(try pending(rows))
        XCTAssertEqual(defaults.data(forKey: "loxis_health_shortcuts_cursor_v1"), unreadable)
    }

    func testStalePreWritePreparationRequiresFreshReadWithoutMovingAnyCursor() throws {
        let rows = [row("steps", ["dailyTotal": 40])]
        let old = try sample(.steps, in: pending(rows))
        let v2 = HealthDashboardSnapshotVersion(authorization: version.authorization, content: UUID())
        XCTAssertThrowsError(try claim(old, version: v2))
        let updated = rows + [row("steps", ["dailyTotal": 43], at: -1)]
        let fresh = try sample(.steps, in: pending(updated, version: v2))
        XCTAssertEqual(fresh.value, 43)
        XCTAssertTrue(try claim(fresh, version: v2))
        XCTAssertTrue(try ack(fresh, version: v2))
        XCTAssertTrue(try pending(updated, version: v2).isEmpty)
    }

    func testResolvingHeldWriteOnlyCommitsVerifiedOriginalOrReleasesWithoutAdvancing() throws {
        let original = [row("steps", ["dailyTotal": 40]), row("distance", ["meters": 18, "walkingRunning": 1])]
        let before = try pending(original)
        let steps = try sample(.steps, in: before)
        let distance = try sample(.distance, in: before)
        XCTAssertTrue(try claim(steps))
        XCTAssertTrue(try claim(distance))
        let held = try HealthShortcutReceipts.held(defaults: defaults)
        let heldSteps = try XCTUnwrap(held.first { $0.metric == .steps })
        let heldDistance = try XCTUnwrap(held.first { $0.metric == .distance })
        XCTAssertThrowsError(try HealthShortcutReceipts.resolveHeld(UUID(), metric: .steps, wasLogged: true,
                                                                   defaults: defaults))
        XCTAssertThrowsError(try HealthShortcutReceipts.resolveHeld(heldSteps.id, metric: .distance,
                                                                   wasLogged: true, defaults: defaults))
        XCTAssertTrue(try pending(original).isEmpty)
        try HealthShortcutReceipts.resolveHeld(heldSteps.id, metric: .steps, wasLogged: true, defaults: defaults)
        try HealthShortcutReceipts.resolveHeld(heldDistance.id, metric: .distance, wasLogged: false, defaults: defaults)
        XCTAssertThrowsError(try ack(distance))
        let newRows = original + [row("steps", ["dailyTotal": 43], at: -1)]
        let next = try pending(newRows)
        XCTAssertEqual(try sample(.steps, in: next).value, 3)
        let retryDistance = try sample(.distance, in: next)
        XCTAssertEqual(retryDistance.value, 18)
        XCTAssertEqual(retryDistance.date, distance.date)
        XCTAssertNotEqual(retryDistance.receipt, distance.receipt)
        XCTAssertTrue(try claim(retryDistance))
        XCTAssertTrue(try ack(retryDistance))
        XCTAssertTrue(try HealthShortcutReceipts.held(defaults: defaults).isEmpty)
    }

    func testPhoneLockAndUnlockPreventOldShortcutFromAcknowledgingHeldWrite() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let peer = UUID()
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        let anchor = Date()
        let ms = Int64(anchor.addingTimeInterval(-10).timeIntervalSince1970 * 1000)
        let live = HealthRecord(id: UUID().uuidString.lowercased(), kind: "heartRate", startMs: ms,
                                endMs: ms, values: ["bpm": 71], source: "wear", quality: "measured")
        let saved = expectation(description: "Incoming watch sample was stored")
        sync.receive(try HealthWire.records(live), from: peer) { outcome in
            XCTAssertEqual(outcome, .saved(live.id))
            saved.fulfill()
        }
        wait(for: [saved], timeout: 5)
        let original = sync.dashboardSnapshotVersion
        let prepared = try XCTUnwrap(sync.pendingShortcutHealthSamples(version: original,
                                                                      now: anchor, calendar: calendar)).get()
        let hr = try sample(.heartRate, in: prepared)
        XCTAssertTrue(try XCTUnwrap(sync.claimShortcutHealthSample(hr.receipt, version: original, now: anchor)).get())
        sync.refreshPin(available: false)
        XCTAssertNil(sync.acknowledgeShortcutHealthSample(hr.receipt, version: original, now: anchor))
        let blocked = sync.pendingShortcutHealthSamples(version: sync.dashboardSnapshotVersion,
                                                      now: anchor, calendar: calendar)
        if let blocked { XCTAssertThrowsError(try blocked.get()) }
        sync.refreshPin(available: true)
        let unlocked = sync.dashboardSnapshotVersion
        XCTAssertNotEqual(original.authorization, unlocked.authorization)
        XCTAssertNil(sync.acknowledgeShortcutHealthSample(hr.receipt, version: original, now: anchor))
        // Supplying a fresh snapshot cannot substitute a fresh authorization on an old receipt.
        let result = sync.acknowledgeShortcutHealthSample(hr.receipt, version: unlocked, now: anchor)
        if let result { XCTAssertThrowsError(try result.get()) }
    }

    func testLowerSameDayTotalDoesNotReplayAndOnlyGrowthAboveAcknowledgedBaselineIsDue() throws {
        let initial = row("steps", ["dailyTotal": 100])
        let sample100 = try sample(.steps, in: pending([initial]))
        XCTAssertTrue(try claim(sample100))
        XCTAssertTrue(try ack(sample100))
        // A shorter/sparse snapshot is not evidence of a new day's counter.
        XCTAssertTrue(try pending([row("steps", ["dailyTotal": 40], at: -30)]).isEmpty)
        let later = [row("steps", ["dailyTotal": 110], at: -2)]
        XCTAssertEqual(try sample(.steps, in: pending(later)).value, 10)
    }

    func testOrphanedLegacyBulkTimestampCannotSilentlySeedAnEmptyBaseline() throws {
        let onlyDate = "loxis_health_shortcuts_last_sync_v1"
        defaults.set(now, forKey: onlyDate)
        XCTAssertTrue(HealthShortcutReceipts.needsLegacyDecision(defaults: defaults))
        let rows = [row("steps", ["dailyTotal": 311])]
        XCTAssertThrowsError(try pending(rows))
        XCTAssertThrowsError(try HealthShortcutReceipts.continueFromLegacy(defaults: defaults))
        XCTAssertThrowsError(try pending(rows))
        XCTAssertEqual(defaults.object(forKey: onlyDate) as? Date, now)
    }

    func testPartialInboxReadBlocksPendingAndLegacyBaselineUntilBadHeaderIsRemoved() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let dir = root.appendingPathComponent("LoxisHealthRecords", isDirectory: true)
        let good = row("heartRate", ["bpm": 71])
        try HealthInbox(dir).commit(good)
        let bad = dir.appendingPathComponent(UUID().uuidString.lowercased()).appendingPathExtension("json")
        try Data("{broken header".utf8).write(to: bad)
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let snapshot = sync.dashboardSnapshotVersion
        let report = try sync.dashboardSnapshotWithDiagnostics(now: now)
        XCTAssertEqual(report.provenance.unreadableHeaderCount, 1)
        XCTAssertTrue(report.analyticsRecords.contains { $0.id == good.id })
        let result = try XCTUnwrap(sync.pendingShortcutHealthSamples(version: snapshot, now: now, calendar: calendar))
        XCTAssertThrowsError(try result.get())
        legacy([good])
        let original = try XCTUnwrap(defaults.data(forKey: "loxis_health_shortcuts_cursor_v1"))
        let denied = try XCTUnwrap(sync.continueFromLegacyShortcutCursor(version: snapshot))
        XCTAssertThrowsError(try denied.get())
        XCTAssertTrue(HealthShortcutReceipts.needsLegacyDecision(defaults: defaults))
        XCTAssertEqual(defaults.data(forKey: "loxis_health_shortcuts_cursor_v1"), original)
        try FileManager.default.removeItem(at: bad)
        // A fresh process must see the repaired complete inbox and the same baseline.
        let retry = HealthPhoneSync(defaults: defaults, root: root)
        let fresh = retry.dashboardSnapshotVersion
        try XCTUnwrap(retry.continueFromLegacyShortcutCursor(version: fresh)).get()
        XCTAssertTrue(try XCTUnwrap(retry.pendingShortcutHealthSamples(version: fresh, now: now,
                                                                       calendar: calendar)).get().isEmpty)
    }

    func testVerifiedAbsentHeldHeartRateRetriesExactOldValueBeforeSelectingNewerVital() throws {
        let oldRow = row("heartRate", ["bpm": 70], at: -120)
        let newRow = row("heartRate", ["bpm": 80], at: -30)
        let original = try sample(.heartRate, in: pending([oldRow]))
        XCTAssertTrue(try claim(original))
        let held = try XCTUnwrap(HealthShortcutReceipts.held(defaults: defaults).first { $0.metric == .heartRate })
        XCTAssertTrue(try pending([oldRow, newRow]).isEmpty)
        // This explicit human verification confirms that the original Apple
        // Health write is absent. It does not authorize dropping the old data.
        try HealthShortcutReceipts.resolveHeld(held.id, metric: .heartRate, wasLogged: false, defaults: defaults)
        XCTAssertThrowsError(try ack(original))

        // Newest-vital selection alone would lose HR70. A restored queue must
        // retain its original timestamp, value and unit, not the new HR80.
        let fresh = HealthDashboardSnapshotVersion(authorization: UUID(), content: UUID())
        let reloaded = try XCTUnwrap(UserDefaults(suiteName: suite))
        let retryRows = try HealthShortcutReceipts.pending(from: [oldRow, newRow], version: fresh, now: now,
                                                           calendar: calendar, defaults: reloaded)
        let retry = try sample(.heartRate, in: retryRows)
        XCTAssertEqual(retry.value, 70)
        XCTAssertEqual(retry.date, original.date)
        XCTAssertEqual(retry.unit, original.unit)
        XCTAssertNotEqual(retry.receipt, original.receipt)
        XCTAssertTrue(try claim(retry, version: fresh))
        XCTAssertTrue(try ack(retry, version: fresh))
        let next = try sample(.heartRate, in: pending([oldRow, newRow], version: fresh))
        XCTAssertEqual(next.value, 80)
        XCTAssertEqual(next.date, now.addingTimeInterval(-30))
        XCTAssertTrue(try claim(next, version: fresh))
        XCTAssertTrue(try ack(next, version: fresh))
        XCTAssertTrue(try pending([oldRow, newRow], version: fresh).isEmpty)
    }

    func testVerifiedAbsentStepsFromPreviousLocalDayRetainsExactIncrementAndNewDayRemainsIndependent() throws {
        let baseRow = row("steps", ["dailyTotal": 40], at: -240)
        let baseline = try sample(.steps, in: pending([baseRow]))
        XCTAssertTrue(try claim(baseline))
        XCTAssertTrue(try ack(baseline))
        let oldRow = row("steps", ["dailyTotal": 100], at: -60)
        let yesterday = [baseRow, oldRow]
        let old = try sample(.steps, in: pending(yesterday))
        XCTAssertEqual(old.value, 60)
        XCTAssertTrue(try claim(old))

        let midnight = try XCTUnwrap(calendar.date(byAdding: .day, value: 1, to: calendar.startOfDay(for: now)))
        let tomorrow = midnight.addingTimeInterval(60)
        let newRow = row("steps", ["dailyTotal": 23], at: midnight.timeIntervalSince(now) + 30)
        let allRows = yesterday + [newRow]
        let fresh = HealthDashboardSnapshotVersion(authorization: version.authorization, content: UUID())
        XCTAssertTrue(try pending(allRows, version: fresh, at: tomorrow).isEmpty)
        let held = try XCTUnwrap(HealthShortcutReceipts.held(defaults: defaults).first { $0.metric == .steps })
        try HealthShortcutReceipts.resolveHeld(held.id, metric: .steps, wasLogged: false, defaults: defaults)
        XCTAssertThrowsError(try ack(old, version: fresh, at: tomorrow))

        // The retry belongs to yesterday, with its original *delta* of 60.
        // Recomputing today's delta or yesterday's aggregate of 100 loses data.
        let retry = try sample(.steps, in: pending(allRows, version: fresh, at: tomorrow))
        XCTAssertEqual(retry.value, 60)
        XCTAssertEqual(retry.date, old.date)
        XCTAssertEqual(retry.unit, old.unit)
        XCTAssertNotEqual(retry.receipt, old.receipt)
        XCTAssertTrue(try claim(retry, version: fresh, at: tomorrow))
        XCTAssertTrue(try ack(retry, version: fresh, at: tomorrow))

        let today = try sample(.steps, in: pending(allRows, version: fresh, at: tomorrow))
        XCTAssertEqual(today.value, 23)
        XCTAssertEqual(today.date, midnight.addingTimeInterval(30))
        XCTAssertTrue(try claim(today, version: fresh, at: tomorrow))
        XCTAssertTrue(try ack(today, version: fresh, at: tomorrow))
        XCTAssertTrue(try pending(allRows, version: fresh, at: tomorrow).isEmpty)
    }

    func testCorruptReceiptEnvelopeDoesNotClaimSuccessOrDiscardItsWitnessDuringLocalErase() throws {
        let key = "loxis_health_shortcuts_metric_receipts_v2"
        let rows = [row("heartRate", ["bpm": 70])]
        let originallyClaimed = try sample(.heartRate, in: pending(rows))
        XCTAssertTrue(try claim(originallyClaimed))
        let valid = try XCTUnwrap(defaults.data(forKey: key))
        // Restore the known-good synthetic envelope for teardown even on
        // failure. Never inspect the real user's defaults/keychain here.
        defer { defaults.set(valid, forKey: key) }
        struct TestEnvelope: Codable {
            let keyID: UUID
            let sealed: Data
        }
        let envelope = try PropertyListDecoder().decode(TestEnvelope.self, from: valid)
        let changedAccount = try PropertyListEncoder().encode(TestEnvelope(keyID: UUID(), sealed: envelope.sealed))
        var changedCiphertext = envelope.sealed
        let first = try XCTUnwrap(changedCiphertext.indices.first)
        changedCiphertext[first] ^= 0x01
        let invalidTag = try PropertyListEncoder().encode(TestEnvelope(keyID: envelope.keyID, sealed: changedCiphertext))
        for corrupt in [Data([0x00, 0x01]), changedAccount, invalidTag] {
            defaults.set(corrupt, forKey: key)
            XCTAssertThrowsError(try pending(rows))
            XCTAssertFalse(HealthShortcutsSyncLedger.reset(defaults: defaults),
                           "Malformed or unauthentic receipt storage may not be reported as securely erased")
            XCTAssertEqual(defaults.data(forKey: key), corrupt)
            defaults.set(valid, forKey: key)
            XCTAssertTrue(try pending(rows).isEmpty)
            XCTAssertEqual(try HealthShortcutReceipts.held(defaults: defaults).count, 1)
        }

        // Whole-health erase must propagate a receipt erase failure rather than
        // tell the UI that all encrypted health content was removed.
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let dir = root.appendingPathComponent("LoxisHealthRecords", isDirectory: true)
        try HealthInbox(dir).commit(rows[0])
        let damaged = Data([0x00, 0x01])
        defaults.set(damaged, forKey: key)
        XCTAssertThrowsError(try sync.erase())
        XCTAssertEqual(defaults.data(forKey: key), damaged)
    }

    func testSuccessfulWholeHealthEraseRemovesReceiptKeyNotJustEncryptedEnvelope() throws {
        let key = "loxis_health_shortcuts_metric_receipts_v2"
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let dir = root.appendingPathComponent("LoxisHealthRecords", isDirectory: true)
        let rows = [row("heartRate", ["bpm": 70])]
        try HealthInbox(dir).commit(rows[0])
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let original = try sample(.heartRate, in: pending(rows))
        XCTAssertTrue(try claim(original))
        let encryptedBackup = try XCTUnwrap(defaults.data(forKey: key))
        try sync.erase()
        XCTAssertNil(defaults.object(forKey: key))
        XCTAssertTrue(try sync.summaries().isEmpty)
        XCTAssertThrowsError(try ack(original))

        // A previously captured encrypted envelope must no longer decrypt.
        // This catches an implementation that removed only the preference
        // while orphaning a still-usable receipt encryption key.
        defaults.set(encryptedBackup, forKey: key)
        defer { defaults.removeObject(forKey: key) } // fixture copy only
        XCTAssertThrowsError(try HealthShortcutReceipts.held(defaults: defaults))
    }

    func testVerifiedAbsentRetryWithMissingSourceStaysExplicitlyBlockedUntilOriginalRecordReturns() throws {
        let original = row("heartRate", ["bpm": 70], at: -120)
        let later = row("heartRate", ["bpm": 80], at: -30)
        let hr = try sample(.heartRate, in: pending([original]))
        XCTAssertTrue(try claim(hr))
        let held = try XCTUnwrap(HealthShortcutReceipts.held(defaults: defaults).first { $0.metric == .heartRate })
        try HealthShortcutReceipts.resolveHeld(held.id, metric: .heartRate, wasLogged: false, defaults: defaults)

        let fresh = HealthDashboardSnapshotVersion(authorization: version.authorization, content: UUID())
        // Source retention/repair may remove the originally logged record.
        // Do not export a stale detached value, silently drop the known
        // missing sample or advance its metric cursor using a newer sample.
        let floors = row("floors", ["floors": 2])
        XCTAssertEqual(try pending([later, floors], version: fresh).map(\.metric), [.floors])
        let waiting = try XCTUnwrap(HealthShortcutReceipts.held(defaults: defaults).first { $0.metric == .heartRate })
        XCTAssertTrue(waiting.isVerifiedRetry)
        XCTAssertEqual(waiting.value, 70)
        XCTAssertEqual(waiting.date, hr.date)

        let retry = try sample(.heartRate, in: pending([original, later], version: fresh))
        XCTAssertEqual(retry.value, 70)
        XCTAssertEqual(retry.date, hr.date)
        XCTAssertTrue(try claim(retry, version: fresh))
        XCTAssertTrue(try ack(retry, version: fresh))
        XCTAssertEqual(try sample(.heartRate, in: pending([original, later], version: fresh)).value, 80)
    }
}