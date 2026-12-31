import Foundation
import XCTest
@testable import WearProxy

final class HealthShortcutsSyncLedgerTests: XCTestCase {
    private let suite = "HealthShortcutsSyncLedgerTests.\(UUID().uuidString)"
    private lazy var defaults = UserDefaults(suiteName: suite)!
    private let now = Date(timeIntervalSince1970: 1_704_103_200)
    private var calendar: Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 7200)!
        return calendar
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suite)
        super.tearDown()
    }

    func testFirstRunEmitsTodayTotalsAndLatestVitals() {
        let delta = run(records)
        XCTAssertEqual(delta.generatedAt, now)
        XCTAssertTrue(delta.hasNewData)
        XCTAssertEqual(delta.newSteps, 125)
        XCTAssertEqual(delta.stepsToday, 125)
        XCTAssertEqual(delta.newDistanceMeters, 200.1)
        XCTAssertEqual(delta.newFloors, 3)
        XCTAssertEqual(delta.newDaylightMinutes, 12.3)
        XCTAssertEqual(delta.heartRateBpm, 70)
        XCTAssertEqual(delta.heartRateDate, now.addingTimeInterval(-60))
        XCTAssertEqual(delta.spo2Percent, 98)
        XCTAssertEqual(delta.spo2Date, now.addingTimeInterval(-60))
        XCTAssertEqual(delta.hrvSdnnMs, 42)
        XCTAssertEqual(delta.hrvDate, now.addingTimeInterval(-60))
        XCTAssertEqual(delta.bodyFatPercent, 23)
        XCTAssertEqual(delta.leanMassKg, 50)
        XCTAssertEqual(delta.biaDate, now.addingTimeInterval(-60))
        XCTAssertEqual(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults), now)
    }

    func testImmediateSecondRunHasNoNewData() {
        _ = run(records)
        let delta = run(records, at: now.addingTimeInterval(60))
        assertNoNewData(delta)
        XCTAssertEqual(delta.stepsToday, 125)
        XCTAssertEqual(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults), now)
    }

    func testNewSnapshotAndIntervalsEmitOnlyStepDeltaAndNewHeartRate() {
        _ = run(records)
        let newRecords = [
            row("steps", ["dailyTotal": 130, "steps": 5], endOffset: 60),
            row("steps", ["steps": 10], startOffset: 60, endOffset: 120),
            row("heartRate", ["bpm": 73], endOffset: 120)
        ]
        let delta = run(records + newRecords, at: now.addingTimeInterval(120))
        XCTAssertTrue(delta.hasNewData)
        XCTAssertEqual(delta.newSteps, 15)
        XCTAssertEqual(delta.stepsToday, 140)
        XCTAssertEqual(delta.heartRateBpm, 73)
        XCTAssertEqual(delta.heartRateDate, now.addingTimeInterval(120))
        XCTAssertNil(delta.newDistanceMeters)
        XCTAssertNil(delta.newFloors)
        XCTAssertNil(delta.newDaylightMinutes)
        XCTAssertNil(delta.spo2Percent)
        XCTAssertNil(delta.spo2Date)
        XCTAssertNil(delta.hrvSdnnMs)
        XCTAssertNil(delta.hrvDate)
        XCTAssertNil(delta.bodyFatPercent)
        XCTAssertNil(delta.leanMassKg)
        XCTAssertNil(delta.biaDate)
    }

    func testLocalDayRolloverResetsActivityButKeepsVitalCursors() throws {
        _ = run(records)
        let midnight = try XCTUnwrap(calendar.date(byAdding: .day, value: 1, to: calendar.startOfDay(for: now)))
        let offset = midnight.timeIntervalSince(now)
        let nextDayRecords = [
            row("steps", ["dailyTotal": 200], startOffset: offset - 60, endOffset: offset + 60),
            row("distance", ["meters": 20, "walkingRunning": 1], endOffset: offset + 60),
            row("floors", ["floors": 1], endOffset: offset + 60),
            row("daylight", ["daylightMinutes": 2], endOffset: offset + 60)
        ]
        let afterMidnight = midnight.addingTimeInterval(60)
        let delta = run(records + nextDayRecords, at: afterMidnight)
        XCTAssertEqual(delta.newSteps, 200)
        XCTAssertEqual(delta.stepsToday, 200)
        XCTAssertEqual(delta.newDistanceMeters, 20)
        XCTAssertEqual(delta.newFloors, 1)
        XCTAssertEqual(delta.newDaylightMinutes, 2)
        XCTAssertNil(delta.heartRateBpm)
        XCTAssertNil(delta.spo2Percent)
        XCTAssertNil(delta.hrvSdnnMs)
        XCTAssertNil(delta.bodyFatPercent)
        assertNoNewData(run(records + nextDayRecords, at: afterMidnight))
    }

    func testPreviewDoesNotAdvanceCursorOrLastSync() {
        let preview = run(records, markAsSynced: false)
        XCTAssertTrue(preview.hasNewData)
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))
        XCTAssertEqual(run(records, markAsSynced: false), preview)
        XCTAssertEqual(run(records), preview)
        assertNoNewData(run(records))
    }

    func testResetClearsCursorAndLastSync() {
        let first = run(records)
        assertNoNewData(run(records))
        HealthShortcutsSyncLedger.reset(defaults: defaults)
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))
        XCTAssertEqual(run(records), first)
    }

    func testExcludedKindsQualityDistanceAndTimestamps() {
        let ignored = [
            row("steps", ["steps": 100], quality: "estimated"),
            row("heartRate", ["bpm": 100], quality: "unknown"),
            row("skinTemp", ["celsius": 35]),
            row("stress", ["stress": 40]),
            row("sleepEpoch", ["stage": 2]),
            row("activityDayV1", ["steps": 200]),
            row("overnightWindow", ["bpm": 65]),
            row("ppg", ["bpm": 65]),
            row("distance", ["meters": 100]),
            row("distance", ["meters": 100, "walkingRunning": 0]),
            row("steps", ["steps": 10], startOffset: -60, endOffset: 60),
            row("heartRate", ["bpm": 70], startOffset: -30, endOffset: -60)
        ]
        let delta = run(ignored)
        assertNoNewData(delta)
        XCTAssertNil(delta.stepsToday)
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))
    }

    func testLowerSameDayTotalRebasesAndDoesNotRepeat() {
        _ = run(records)
        let afterReset = [row("steps", ["dailyTotal": 40])]
        XCTAssertEqual(run(afterReset).newSteps, 40)
        assertNoNewData(run(afterReset))
    }

    func testVitalCursorUsesIDToBreakTimestampTies() {
        let first = row("heartRate", ["bpm": 70], id: "a")
        let second = row("heartRate", ["bpm": 75], id: "b")
        XCTAssertEqual(run([first]).heartRateBpm, 70)
        XCTAssertEqual(run([second, first]).heartRateBpm, 75)
        assertNoNewData(run([first]))
        assertNoNewData(run([first, second]))
    }

    func testCloudOnlyDoesNotPublishOrAdvanceCursorAndOlderNativeWins() {
        func cloud(_ kind: String, _ values: [String: Double]) -> HealthRecord {
            let t = Int64(now.addingTimeInterval(-5).timeIntervalSince1970 * 1000)
            return .init(id: UUID().uuidString.lowercased(), kind: kind, startMs: t, endMs: t,
                         values: values, source: "googleHealth", quality: "measured")
        }
        let cloudRows = [cloud("spo2", ["percent": 91]), cloud("hrv", ["rmssdMs": 65])]
        assertNoNewData(run(cloudRows))
        XCTAssertNil(defaults.data(forKey: "loxis_health_shortcuts_cursor_v1"))
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))
        XCTAssertNil(HealthShortcutsSelection.latest("spo2", keys: ["percent"], in: cloudRows))
        let native = [row("spo2", ["percent": 98], endOffset: -120),
                      row("hrv", ["sdnnMs": 42], endOffset: -120),
                      row("hrv", ["rmssdMs": 51], endOffset: -30)]
        let combined = cloudRows + native
        XCTAssertEqual(HealthShortcutsSelection.latest("spo2", keys: ["percent"], in: combined)?.values["percent"], 98)
        XCTAssertEqual(HealthShortcutsSelection.latest("hrv", keys: ["sdnnMs"], in: combined)?.values["sdnnMs"], 42)
        let delta = run(combined)
        XCTAssertEqual(delta.spo2Percent, 98)
        XCTAssertEqual(delta.hrvSdnnMs, 42)
        assertNoNewData(run(combined))
    }

    func testConcurrentGooglePublicationRejectsPreparedDeltaWithoutLosingNativeData() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        // Establish the verified owner before taking the prepared snapshot;
        // switching accounts itself invalidates the dashboard generation.
        let account = "shortcuts-test"
        sync.setActiveGoogleAccount(account: account)
        XCTAssertEqual(sync.activeGoogleAccountNamespace, GoogleHealthMapper.accountNamespace(account))
        let peer = UUID()
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        let anchor = Date()
        let native = liveHeartRate(70, at: anchor.addingTimeInterval(-60))
        try receive(native, sync: sync, peer: peer)
        let before = sync.dashboardSnapshotVersion
        let prepared = sync.prepareShortcutsDelta(from: try sync.summaries(), now: anchor, calendar: calendar)
        XCTAssertEqual(prepared.delta.heartRateBpm, 70)
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))

        // Reproduce the precise race: a prepared native delta is outstanding
        // while a Google import publishes a new dashboard content revision.
        let cloudAt = anchor.addingTimeInterval(-10)
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        let object: [String: Any] = ["oxygenSaturation": [
            "sampleTime": ["physicalTime": formatter.string(from: cloudAt)], "percentage": 91
        ]]
        let cloud = try XCTUnwrap(GoogleHealthMapper.map(try JSONSerialization.data(withJSONObject: object),
            metric: .spo2, accountID: account, start: cloudAt.addingTimeInterval(-1),
            end: cloudAt.addingTimeInterval(1), timeZone: calendar.timeZone))
        let authorization = sync.cloudImportAuthorization
        let imported = expectation(description: "concurrent Google publish")
        DispatchQueue.global(qos: .utility).async {
            defer { imported.fulfill() }
            do {
                let saved = try sync.importGoogle(cloud, authorization: authorization)
                XCTAssertTrue(saved)
            } catch { XCTFail("Google fixture failed: \(error)") }
        }
        wait(for: [imported], timeout: 5)
        // A failed/cancelled import is not an invalidation simulation.
        let published = try XCTUnwrap(try sync.record(id: cloud.id))
        XCTAssertEqual(published.source, GoogleHealthMapper.source)
        XCTAssertEqual(published.googleAccountNamespace, GoogleHealthMapper.accountNamespace(account))

        XCTAssertFalse(sync.isCurrentDashboardSnapshot(before))
        XCTAssertFalse(sync.commitShortcutsDelta(prepared, version: before, markAsSynced: true))
        XCTAssertNil(defaults.data(forKey: "loxis_health_shortcuts_cursor_v1"))
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))
        let current = sync.dashboardSnapshotVersion
        let fresh = sync.prepareShortcutsDelta(from: try sync.summaries(), now: anchor, calendar: calendar)
        XCTAssertEqual(fresh.delta, prepared.delta, "The native delta must still be due; cloud data is excluded")
        XCTAssertTrue(sync.commitShortcutsDelta(fresh, version: current, markAsSynced: true))
        XCTAssertEqual(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults), anchor)
        assertNoNewData(sync.prepareShortcutsDelta(from: try sync.summaries(), now: anchor, calendar: calendar).delta)
    }

    func testBLEPublishBeforeCommitRejectsButPostCommitPublishKeepsAcceptedResult() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let peer = UUID()
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        let anchor = Date()
        try receive(liveHeartRate(70, at: anchor.addingTimeInterval(-60)), sync: sync, peer: peer)
        let oldVersion = sync.dashboardSnapshotVersion
        let old = sync.prepareShortcutsDelta(from: try sync.summaries(), now: anchor, calendar: calendar)
        try receive(liveHeartRate(74, at: anchor.addingTimeInterval(-30)), sync: sync, peer: peer)
        XCTAssertFalse(sync.commitShortcutsDelta(old, version: oldVersion, markAsSynced: true))
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))

        let acceptedVersion = sync.dashboardSnapshotVersion
        let accepted = sync.prepareShortcutsDelta(from: try sync.summaries(), now: anchor, calendar: calendar)
        XCTAssertEqual(accepted.delta.heartRateBpm, 74)
        XCTAssertTrue(sync.commitShortcutsDelta(accepted, version: acceptedVersion, markAsSynced: true))
        // This publish is later than the atomic acceptance. The accepted
        // delta remains valid; the new BPM must be returned on the next run.
        try receive(liveHeartRate(79, at: anchor.addingTimeInterval(-10)), sync: sync, peer: peer)
        XCTAssertFalse(sync.isCurrentDashboardSnapshot(acceptedVersion))
        XCTAssertEqual(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults), anchor)
        let nextVersion = sync.dashboardSnapshotVersion
        let next = sync.prepareShortcutsDelta(from: try sync.summaries(), now: anchor, calendar: calendar)
        XCTAssertEqual(next.delta.heartRateBpm, 79)
        XCTAssertTrue(sync.commitShortcutsDelta(next, version: nextVersion, markAsSynced: true))
        assertNoNewData(sync.prepareShortcutsDelta(from: try sync.summaries(), now: anchor, calendar: calendar).delta)
    }

    func testPreparedDeltaCannotOverwriteConcurrentShortcutOrReset() {
        let before = HealthShortcutsSyncLedger.prepareDelta(from: records, now: now, calendar: calendar, defaults: defaults)
        let competing = HealthShortcutsSyncLedger.prepareDelta(from: records, now: now, calendar: calendar, defaults: defaults)
        XCTAssertTrue(HealthShortcutsSyncLedger.commit(before, markAsSynced: false, defaults: defaults))
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))
        XCTAssertTrue(HealthShortcutsSyncLedger.commit(competing, markAsSynced: true, defaults: defaults))
        XCTAssertFalse(HealthShortcutsSyncLedger.commit(before, markAsSynced: true, defaults: defaults))
        assertNoNewData(run(records))

        HealthShortcutsSyncLedger.reset(defaults: defaults)
        let pending = HealthShortcutsSyncLedger.prepareDelta(from: records, now: now, calendar: calendar, defaults: defaults)
        // Empty cursor before AND after this reset; revision must still change.
        HealthShortcutsSyncLedger.reset(defaults: defaults)
        XCTAssertFalse(HealthShortcutsSyncLedger.commit(pending, markAsSynced: true, defaults: defaults))
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))
        XCTAssertEqual(run(records), pending.delta)
    }

    @MainActor
    func testSnapshotRetryStableReadAcceptsExactlyOnce() async throws {
        let version = HealthDashboardSnapshotVersion(authorization: UUID(), content: UUID())
        var reads = 0, accepts = 0
        let accepted: String = try await HealthShortcutsSnapshotRetry.run(
            snapshot: { version }, requireUnlocked: {},
            prepare: { reads += 1; return "stable" },
            accept: { prepared, captured in
                accepts += 1
                XCTAssertEqual(captured, version)
                return prepared
            })
        XCTAssertEqual(accepted, "stable")
        XCTAssertEqual(reads, 1)
        XCTAssertEqual(accepts, 1)
    }

    @MainActor
    func testSnapshotRetryRereadsRealStoreAndCommitsOnlyFreshDelta() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let peer = UUID(), anchor = Date()
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        try receive(liveHeartRate(70, at: anchor.addingTimeInterval(-60)), sync: sync, peer: peer)
        var reads = 0, accepts = 0
        let accepted: HealthShortcutsDelta = try await HealthShortcutsSnapshotRetry.run(
            snapshot: { sync.dashboardSnapshotVersion },
            requireUnlocked: { guard sync.isProtectedHealthDataAvailable else { throw CocoaError(.fileReadNoPermission) } },
            prepare: {
                reads += 1
                let prepared = sync.prepareShortcutsDelta(from: try sync.summaries(), now: anchor, calendar: self.calendar)
                XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: self.defaults))
                if reads == 1 {
                    XCTAssertEqual(prepared.delta.heartRateBpm, 70)
                    // The real durable native publication supersedes the first read.
                    try self.receive(self.liveHeartRate(79, at: anchor.addingTimeInterval(-10)), sync: sync, peer: peer)
                }
                return prepared
            },
            accept: { prepared, version in
                accepts += 1
                XCTAssertEqual(prepared.delta.heartRateBpm, 79)
                guard sync.commitShortcutsDelta(prepared, version: version, markAsSynced: true) else { return nil }
                return prepared.delta
            })
        XCTAssertEqual(accepted.heartRateBpm, 79)
        XCTAssertEqual(reads, 2)
        XCTAssertEqual(accepts, 1)
        XCTAssertEqual(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults), anchor)
        assertNoNewData(sync.prepareShortcutsDelta(from: try sync.summaries(), now: anchor, calendar: calendar).delta)
    }

    @MainActor
    func testSnapshotRetryRereadsIfAcceptanceLosesContentVersionRace() async throws {
        let authorization = UUID()
        var version = HealthDashboardSnapshotVersion(authorization: authorization, content: UUID())
        var reads = 0, accepts = 0
        let accepted: Int = try await HealthShortcutsSnapshotRetry.run(
            snapshot: { version }, requireUnlocked: {},
            prepare: { reads += 1; return reads },
            accept: { prepared, captured in
                accepts += 1
                XCTAssertEqual(captured, version)
                if accepts == 1 {
                    // A writer wins between the optimistic comparison and the final CAS.
                    version = .init(authorization: authorization, content: UUID())
                    return nil
                }
                return prepared
            })
        XCTAssertEqual(accepted, 2)
        XCTAssertEqual(reads, 2)
        XCTAssertEqual(accepts, 2)
    }

    @MainActor
    func testSnapshotRetryStopsAfterThreeRetriesUnderContinuousPublication() async throws {
        let authorization = UUID()
        var version = HealthDashboardSnapshotVersion(authorization: authorization, content: UUID())
        var reads = 0, accepts = 0
        do {
            let _: Int = try await HealthShortcutsSnapshotRetry.run(
                snapshot: { version }, requireUnlocked: {},
                prepare: {
                    reads += 1
                    version = .init(authorization: authorization, content: UUID())
                    return reads
                },
                accept: { prepared, _ in accepts += 1; return prepared })
            XCTFail("Continuous publication must exhaust the bounded retry budget")
        } catch HealthShortcutsSnapshotRetry.Failure.staleSnapshot { }
        XCTAssertEqual(reads, 4, "Initial read plus three retries")
        XCTAssertEqual(accepts, 0)
    }

    @MainActor
    func testSnapshotRetryDoesNotAdoptChangedAuthorizationEvenWithNewContent() async throws {
        var version = HealthDashboardSnapshotVersion(authorization: UUID(), content: UUID())
        var reads = 0, accepts = 0
        do {
            let _: Int = try await HealthShortcutsSnapshotRetry.run(
                snapshot: { version }, requireUnlocked: {},
                prepare: {
                    reads += 1
                    version = .init(authorization: UUID(), content: UUID())
                    return reads
                },
                accept: { prepared, _ in accepts += 1; return prepared })
            XCTFail("The invocation must not adopt a different authorization epoch")
        } catch HealthShortcutsSnapshotRetry.Failure.staleSnapshot { }
        XCTAssertEqual(reads, 1)
        XCTAssertEqual(accepts, 0)
    }

    @MainActor
    func testSnapshotRetryDoesNotRetrySameContentLedgerCASFailure() async throws {
        let version = HealthDashboardSnapshotVersion(authorization: UUID(), content: UUID())
        var reads = 0, accepts = 0
        do {
            let _: HealthShortcutsDelta = try await HealthShortcutsSnapshotRetry.run(
                snapshot: { version }, requireUnlocked: {},
                prepare: {
                    reads += 1
                    let prepared = HealthShortcutsSyncLedger.prepareDelta(from: self.records, now: self.now,
                        calendar: self.calendar, defaults: self.defaults)
                    // An independent reset changes the ledger witness, not dashboard content.
                    HealthShortcutsSyncLedger.reset(defaults: self.defaults)
                    return prepared
                },
                accept: { prepared, _ in
                    accepts += 1
                    guard HealthShortcutsSyncLedger.commit(prepared, markAsSynced: true, defaults: self.defaults) else { return nil }
                    return prepared.delta
                })
            XCTFail("A same-content ledger CAS miss must not silently retry the cursor")
        } catch HealthShortcutsSnapshotRetry.Failure.staleSnapshot { }
        XCTAssertEqual(reads, 1)
        XCTAssertEqual(accepts, 1)
        XCTAssertNil(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults))
        XCTAssertEqual(run(records).heartRateBpm, 70, "The native delta must still be due")
    }

    @MainActor
    func testSnapshotRetryProtectsAgainstLockBeforeReadOrBeforeAcceptance() async throws {
        enum Locked: Error { case unavailable }
        let authorization = UUID()
        for initiallyUnlocked in [false, true] {
            var unlocked = initiallyUnlocked
            var version = HealthDashboardSnapshotVersion(authorization: authorization, content: UUID())
            var reads = 0, accepts = 0
            do {
                let _: Int = try await HealthShortcutsSnapshotRetry.run(
                    snapshot: { version },
                    requireUnlocked: { guard unlocked else { throw Locked.unavailable } },
                    prepare: {
                        reads += 1
                        unlocked = false
                        version = .init(authorization: authorization, content: UUID())
                        return reads
                    },
                    accept: { prepared, _ in accepts += 1; return prepared })
                XCTFail("No protected data may be accepted after device lock")
            } catch Locked.unavailable { }
            XCTAssertEqual(reads, initiallyUnlocked ? 1 : 0)
            XCTAssertEqual(accepts, 0)
        }
    }

    @MainActor
    func testSnapshotRetryCancellationNeverAcceptsPreparedData() async throws {
        let version = HealthDashboardSnapshotVersion(authorization: UUID(), content: UUID())
        var reads = 0, accepts = 0
        // Cancel an isolated child task, not the enclosing XCTest task.
        let task = Task { @MainActor in
            try await HealthShortcutsSnapshotRetry.run(
                snapshot: { version }, requireUnlocked: {},
                prepare: {
                    reads += 1
                    withUnsafeCurrentTask { $0?.cancel() }
                    return reads
                },
                accept: { prepared, _ in accepts += 1; return prepared })
        }
        do {
            _ = try await task.value
            XCTFail("Cancellation before acceptance must escape")
        } catch is CancellationError { }
        XCTAssertEqual(reads, 1)
        XCTAssertEqual(accepts, 0)
    }

    @MainActor
    func testSnapshotRetryNeverRechecksSuccessfullyCommittedDelta() async throws {
        let authorization = UUID()
        var version = HealthDashboardSnapshotVersion(authorization: authorization, content: UUID())
        var unlocked = true
        var reads = 0, accepts = 0
        let accepted: HealthShortcutsDelta = try await HealthShortcutsSnapshotRetry.run(
            snapshot: { version },
            requireUnlocked: { guard unlocked else { throw CocoaError(.fileReadNoPermission) } },
            prepare: {
                reads += 1
                return HealthShortcutsSyncLedger.prepareDelta(from: self.records, now: self.now,
                    calendar: self.calendar, defaults: self.defaults)
            },
            accept: { prepared, _ in
                accepts += 1
                guard HealthShortcutsSyncLedger.commit(prepared, markAsSynced: true, defaults: self.defaults) else { return nil }
                // Changes after atomic commit belong to the next invocation.
                version = .init(authorization: UUID(), content: UUID())
                unlocked = false
                return prepared.delta
            })
        XCTAssertTrue(accepted.hasNewData)
        XCTAssertEqual(accepted.heartRateBpm, 70)
        XCTAssertEqual(reads, 1)
        XCTAssertEqual(accepts, 1)
        XCTAssertEqual(HealthShortcutsSyncLedger.lastSyncDate(defaults: defaults), now)
        assertNoNewData(run(records))
    }

    private func liveHeartRate(_ bpm: Double, at date: Date) -> HealthRecord {
        let stamp = Int64(date.timeIntervalSince1970 * 1000)
        return .init(id: UUID().uuidString.lowercased(), kind: "heartRate",
                     startMs: stamp, endMs: stamp, values: ["bpm": bpm], source: "wear", quality: "measured")
    }

    private func receive(_ record: HealthRecord, sync: HealthPhoneSync, peer: UUID) throws {
        let saved = expectation(description: "durable native publish")
        sync.receive(try HealthWire.records(record), from: peer) { outcome in
            XCTAssertEqual(outcome, .saved(record.id))
            saved.fulfill()
        }
        wait(for: [saved], timeout: 5)
    }

    private lazy var records: [HealthRecord] = {
        [
            row("steps", ["steps": 90], startOffset: -300, endOffset: -240),
            row("steps", ["dailyTotal": 100, "steps": 10], endOffset: -180),
            row("steps", ["steps": 25], startOffset: -180, endOffset: -120),
            row("distance", ["meters": 200.14, "walkingRunning": 1]),
            row("floors", ["floors": 3]),
            row("daylight", ["daylightMinutes": 12.27]),
            row("heartRate", ["bpm": 66], endOffset: -120),
            row("heartRate", ["bpm": 70]),
            row("spo2", ["percent": 98]),
            row("hrv", ["sdnnMs": 42]),
            row("bia", ["bodyFatPercent": 23, "leanMassKg": 50])
        ]
    }()

    private func row(
        _ kind: String,
        _ values: [String: Double],
        startOffset: TimeInterval? = nil,
        endOffset: TimeInterval = -60,
        id: String = UUID().uuidString,
        quality: String = "measured"
    ) -> HealthRecord {
        func milliseconds(_ offset: TimeInterval) -> Int64 {
            Int64(now.addingTimeInterval(offset).timeIntervalSince1970 * 1000)
        }
        return HealthRecord(id: id, kind: kind, startMs: milliseconds(startOffset ?? endOffset),
                            endMs: milliseconds(endOffset), values: values, source: "wear", quality: quality)
    }

    private func run(_ records: [HealthRecord], at date: Date? = nil, markAsSynced: Bool = true) -> HealthShortcutsDelta {
        HealthShortcutsSyncLedger.nextDelta(from: records, now: date ?? now, calendar: calendar,
                                           markAsSynced: markAsSynced, defaults: defaults)
    }

    private func assertNoNewData(_ delta: HealthShortcutsDelta, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertFalse(delta.hasNewData, file: file, line: line)
        XCTAssertNil(delta.newSteps, file: file, line: line)
        XCTAssertNil(delta.newDistanceMeters, file: file, line: line)
        XCTAssertNil(delta.newFloors, file: file, line: line)
        XCTAssertNil(delta.newDaylightMinutes, file: file, line: line)
        XCTAssertNil(delta.heartRateBpm, file: file, line: line)
        XCTAssertNil(delta.heartRateDate, file: file, line: line)
        XCTAssertNil(delta.spo2Percent, file: file, line: line)
        XCTAssertNil(delta.spo2Date, file: file, line: line)
        XCTAssertNil(delta.hrvSdnnMs, file: file, line: line)
        XCTAssertNil(delta.hrvDate, file: file, line: line)
        XCTAssertNil(delta.bodyFatPercent, file: file, line: line)
        XCTAssertNil(delta.leanMassKg, file: file, line: line)
        XCTAssertNil(delta.biaDate, file: file, line: line)
        XCTAssertEqual(delta.summary, "No new health data since last Shortcuts sync.", file: file, line: line)
    }
}
