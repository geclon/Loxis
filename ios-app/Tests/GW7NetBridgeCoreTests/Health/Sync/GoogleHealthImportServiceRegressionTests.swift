import Foundation
import XCTest
@testable import WearProxy

final class GoogleHealthImportServiceRegressionTests: XCTestCase {
    private let utc = TimeZone(secondsFromGMT: 0)!
    private let day: TimeInterval = 86400

    private final class Fixture {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let suite = "GoogleImportRegression." + UUID().uuidString
        lazy var defaults = UserDefaults(suiteName: suite)!
        func sync(recordLimit: Int = 32_768) -> HealthPhoneSync {
            let sync = HealthPhoneSync(defaults: defaults, root: root, recordLimit: recordLimit)
            sync.setActiveGoogleAccount(account: "accountA")
            return sync
        }
        deinit {
            defaults.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: root)
        }
    }

    private func row(at date: Date, percent: Int = 97) throws -> HealthRecord {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        let object: [String: Any] = ["oxygenSaturation": [
            "sampleTime": ["physicalTime": formatter.string(from: date)],
            "percentage": percent
        ]]
        let data = try JSONSerialization.data(withJSONObject: object)
        return try XCTUnwrap(GoogleHealthMapper.map(data, metric: .spo2, accountID: "accountA",
            start: date.addingTimeInterval(-1), end: date.addingTimeInterval(1), timeZone: utc))
    }

    @MainActor
    func testNarrowedVitalsDoesNotAbortGrantedActivity() async throws {
        let service = GoogleHealthImportService()
        let end = Date()
        var active: Set<GoogleHealthScope> = [.vitals, .activity]
        var requested = [GoogleHealthMetric]()
        var positions = [GoogleHealthMetric: GoogleHealthImportPosition]()
        let summary = try await service.syncRanges(start: end.addingTimeInterval(-day), end: end,
            timeZone: utc, account: "accountA", scopes: active,
            selectedMetrics: Set(GoogleHealthMetric.allCases.filter { active.contains($0.scope) }), globalAllowed: { true },
            metricAllowed: { active.contains($0.scope) },
            page: { metric, _, _, _ in
                requested.append(metric)
                if metric == .spo2 {
                    active = [.activity]
                    throw GoogleHealthError.missingScope
                }
                return GoogleHealthPage(points: [], nextPageToken: nil, accountID: "accountA")
            }, load: { positions[$0] },
            advance: { metric, position in positions[metric] = position },
            apply: { _ in XCTFail("No fixture rows"); return false })
        XCTAssertEqual(requested, [.spo2, .vo2Max, .exercise])
        XCTAssertEqual(Set(summary.failedMetrics), Set(["spo2", "hrv", "restingHeartRate", "respiratoryRate"]))
        XCTAssertEqual(positions[.spo2]?.completed, false)
        XCTAssertEqual(positions[.hrv]?.completed, false)
        XCTAssertEqual(positions[.restingHeartRate]?.completed, false)
        XCTAssertEqual(positions[.respiratoryRate]?.completed, false)
        XCTAssertEqual(positions[.vo2Max], GoogleHealthImportPosition(next: end, completed: true))
        XCTAssertEqual(positions[.exercise], GoogleHealthImportPosition(next: end, completed: true))
    }

    @MainActor
    func testBackfillAcrossRestartFourteenDayGapPartialPageAndAccountSwitch() async throws {
        let fixture = Fixture()
        let end = Date(timeIntervalSince1970: floor(Date().timeIntervalSince1970) - 10)
        let requested = end.addingTimeInterval(-7 * day)
        let anchor = end.addingTimeInterval(-14 * day)
        let first = fixture.sync()
        try await first.setGoogleImportPosition(.init(next: anchor, completed: false),
            account: "accountA", metric: .sleep, authorization: first.cloudImportAuthorization)

        func run(_ store: HealthPhoneSync, partial: Bool, maxChunks: Int) async throws -> (GoogleHealthImportSummary, [Date]) {
            let authorization = store.cloudImportAuthorization
            var starts = [Date]()
            let summary = try await GoogleHealthImportService().syncRanges(
                start: requested, end: end, timeZone: utc, account: "accountA", scopes: [.sleep], selectedMetrics: [.sleep],
                globalAllowed: { store.cloudImportAuthorization == authorization },
                metricAllowed: { _ in true },
                page: { _, lo, _, token in
                    starts.append(lo)
                    if partial && token != nil { throw GoogleHealthError.offline }
                    return GoogleHealthPage(points: [], nextPageToken: partial ? "next" : nil, accountID: "accountA")
                },
                load: { metric in try await store.googleImportPosition(account: "accountA", metric: metric, authorization: authorization) },
                advance: { metric, position in try await store.setGoogleImportPosition(position, account: "accountA", metric: metric, authorization: authorization) },
                apply: { _ in false }, maxChunks: maxChunks)
            return (summary, starts)
        }

        let second = fixture.sync()
        let initial = try await second.googleImportPosition(account: "accountA", metric: .sleep, authorization: second.cloudImportAuthorization)
        XCTAssertEqual(initial, GoogleHealthImportPosition(next: anchor, completed: false))
        second.setActiveGoogleAccount(account: "accountB")
        let absentAccount = try await second.googleImportPosition(account: "accountB", metric: .sleep, authorization: second.cloudImportAuthorization)
        second.setActiveGoogleAccount(account: "accountA")
        let absentMetric = try await second.googleImportPosition(account: "accountA", metric: .ecg, authorization: second.cloudImportAuthorization)
        XCTAssertNil(absentAccount); XCTAssertNil(absentMetric)
        let (failure, failedStarts) = try await run(second, partial: true, maxChunks: 1)
        XCTAssertEqual(failedStarts, [anchor, anchor])
        XCTAssertEqual(failure.failedMetrics, ["sleep"])

        let restarted = fixture.sync()
        let afterFailure = try await restarted.googleImportPosition(account: "accountA", metric: .sleep, authorization: restarted.cloudImportAuthorization)
        XCTAssertEqual(afterFailure, GoogleHealthImportPosition(next: anchor, completed: false))
        let (firstChunk, starts) = try await run(restarted, partial: false, maxChunks: 1)
        XCTAssertTrue(firstChunk.hasMore)
        XCTAssertEqual(starts, [anchor])

        let next = fixture.sync()
        let (lastChunk, nextStarts) = try await run(next, partial: false, maxChunks: 1)
        XCTAssertFalse(lastChunk.hasMore)
        XCTAssertEqual(nextStarts, [requested])
        let done = try await next.googleImportPosition(account: "accountA", metric: .sleep, authorization: next.cloudImportAuthorization)
        XCTAssertEqual(done, GoogleHealthImportPosition(next: end, completed: true))
        let oldAuthorization = next.cloudImportAuthorization
        try next.erase()
        let cleared = try await next.googleImportPosition(account: "accountA", metric: .sleep, authorization: next.cloudImportAuthorization)
        XCTAssertNil(cleared)
        do {
            try await next.setGoogleImportPosition(.init(next: anchor, completed: false),
                account: "accountA", metric: .sleep, authorization: oldAuthorization)
            XCTFail("Erased generation advanced")
        } catch {}
    }

    @MainActor
    func testGoogleOnlyRetentionNeverAndCapacity() async throws {
        let fixture = Fixture()
        let store = fixture.sync(recordLimit: 2)
        let now = Date()
        let old = try row(at: now.addingTimeInterval(-20 * day))
        let current = try row(at: now.addingTimeInterval(-day))
        let latest = try row(at: now.addingTimeInterval(-100))
        let authorization = store.cloudImportAuthorization
        XCTAssertTrue(try store.importGoogle(old, authorization: authorization))
        XCTAssertTrue(try store.importGoogle(current, authorization: authorization))
        XCTAssertFalse(store.isEnabled)
        store.retentionDays = 0
        try await store.prepareGoogleImport(authorization: authorization, now: now)
        XCTAssertEqual(try store.summaries().count, 2)
        do {
            _ = try await store.applyGoogleImport(.upsert(latest), authorization: authorization, now: now)
            XCTFail("The capped store must still be full under Never")
        } catch HealthWire.Error.full {}
        store.retentionDays = 14
        try await store.prepareGoogleImport(authorization: authorization, now: now)
        let saved = try await store.applyGoogleImport(.upsert(latest), authorization: authorization, now: now)
        XCTAssertTrue(saved)
        XCTAssertEqual(Set(try store.summaries().map(\.id)), Set([current.id, latest.id]))
        let excluded = try await store.applyGoogleImport(.upsert(old), authorization: authorization, now: now)
        XCTAssertFalse(excluded)
    }

    @MainActor
    func testConfirmedInvalidationDoesNotTombstoneAndCannotEraseWrongKind() async throws {
        let fixture = Fixture()
        let store = fixture.sync()
        let now = Date()
        let value = try row(at: now.addingTimeInterval(-100))
        let authorization = store.cloudImportAuthorization
        XCTAssertTrue(try store.importGoogle(value, authorization: authorization))
        let wrong = try await store.applyGoogleImport(.invalidate(id: value.id, kind: "workoutSessionV1", accountNamespace: GoogleHealthMapper.accountNamespace("accountA")),
            authorization: authorization, now: now)
        XCTAssertFalse(wrong)
        XCTAssertNotNil(try store.record(id: value.id))
        let removed = try await store.applyGoogleImport(.invalidate(id: value.id, kind: value.kind, accountNamespace: GoogleHealthMapper.accountNamespace("accountA")),
            authorization: authorization, now: now)
        XCTAssertTrue(removed)
        XCTAssertNil(try store.record(id: value.id))
        let duplicate = try await store.applyGoogleImport(.invalidate(id: value.id, kind: value.kind, accountNamespace: GoogleHealthMapper.accountNamespace("accountA")),
            authorization: authorization, now: now)
        XCTAssertFalse(duplicate)
        let restored = try await store.applyGoogleImport(.upsert(value), authorization: authorization, now: now)
        XCTAssertTrue(restored)
        try store.deleteRecord(id: value.id)
        let tombstoneProtected = try await store.applyGoogleImport(.upsert(value), authorization: authorization, now: now)
        XCTAssertFalse(tombstoneProtected)
    }

    @MainActor
    func testWarmCacheLockedAndOldGenerationRejectedAfterUnlock() throws {
        let fixture = Fixture()
        let store = fixture.sync()
        let value = try row(at: Date().addingTimeInterval(-200))
        let authorization = store.cloudImportAuthorization
        XCTAssertTrue(try store.importGoogle(value, authorization: authorization))
        XCTAssertEqual(try store.summaries().count, 1)
        let version = store.dashboardSnapshotVersion
        store.refreshPin(available: false)
        XCTAssertFalse(store.isProtectedHealthDataAvailable)
        XCTAssertThrowsError(try store.summaries())
        XCTAssertThrowsError(try store.records())
        XCTAssertThrowsError(try store.record(id: value.id))
        XCTAssertThrowsError(try store.dashboardSnapshot())
        XCTAssertThrowsError(try store.localProfile())
        XCTAssertFalse(store.isCurrentDashboardSnapshot(version))
        store.refreshPin(available: true)
        store.setActiveGoogleAccount(account: "accountA")
        XCTAssertTrue(store.isProtectedHealthDataAvailable)
        XCTAssertThrowsError(try store.importGoogle(value, authorization: authorization))
        XCTAssertEqual(try store.summaries().map(\.id), [value.id])
        XCTAssertFalse(store.isCurrentDashboardSnapshot(version))
    }

    @MainActor
    func testLocalMetricConsentIsDurableAndDoesNotExpandSharedOAuthGrant() async throws {
        let fixture = Fixture()
        let first = fixture.sync()
        let legacy = try await first.googleSelection(account: "accountA", authorization: first.cloudImportAuthorization)
        XCTAssertNil(legacy)
        try await first.setGoogleSelection([.exercise], account: "accountA", authorization: first.cloudImportAuthorization)
        let restarted = fixture.sync()
        let selected = try await restarted.googleSelection(account: "accountA", authorization: restarted.cloudImportAuthorization)
        XCTAssertEqual(selected, Set([GoogleHealthMetric.exercise]))
        let end = Date()
        var pages = [GoogleHealthMetric]()
        let result = try await GoogleHealthImportService().syncRanges(start: end.addingTimeInterval(-day), end: end,
            timeZone: utc, account: "accountA", scopes: [.activity, .vitals], selectedMetrics: selected ?? [],
            globalAllowed: { true }, metricAllowed: { _ in true },
            page: { metric, _, _, _ in
                pages.append(metric)
                return GoogleHealthPage(points: [], nextPageToken: nil, accountID: "accountA")
            }, load: { _ in nil }, advance: { _, _ in }, apply: { _ in false })
        XCTAssertTrue(result.failedMetrics.isEmpty)
        XCTAssertEqual(pages, [.exercise])
        pages.removeAll()
        func runSelected(_ metrics: Set<GoogleHealthMetric>) async throws -> GoogleHealthImportSummary {
            try await GoogleHealthImportService().syncRanges(start: end.addingTimeInterval(-day), end: end,
                timeZone: utc, account: "accountA", scopes: [.vitals], selectedMetrics: metrics,
                globalAllowed: { true }, metricAllowed: { _ in true },
                page: { metric, _, _, _ in
                    pages.append(metric)
                    return GoogleHealthPage(points: [], nextPageToken: nil, accountID: "accountA")
                }, load: { _ in nil }, advance: { _, _ in }, apply: { _ in false })
        }
        _ = try await runSelected([.hrv])
        XCTAssertEqual(pages, [.hrv])
        pages.removeAll()
        do {
            _ = try await runSelected([])
            XCTFail("Missing explicit local choices must not sync")
        } catch GoogleHealthError.noScopes {}
        XCTAssertTrue(pages.isEmpty)
        restarted.setActiveGoogleAccount(account: "accountB")
        let separate = try await restarted.googleSelection(account: "accountB", authorization: restarted.cloudImportAuthorization)
        XCTAssertNil(separate)
        restarted.setActiveGoogleAccount(account: "accountA")
        try await restarted.setGoogleSelection([], account: "accountA", authorization: restarted.cloudImportAuthorization)
        let empty = try await restarted.googleSelection(account: "accountA", authorization: restarted.cloudImportAuthorization)
        XCTAssertEqual(empty, Set<GoogleHealthMetric>())
    }

    @MainActor
    func testOwnerSwitchDisconnectAndStaleActionsNeverExposeOtherAccount() async throws {
        let fixture = Fixture()
        let store = fixture.sync()
        let now = Date()
        let a = try row(at: now.addingTimeInterval(-100))
        let tokenA = store.cloudImportAuthorization
        XCTAssertTrue(try store.importGoogle(a, authorization: tokenA))
        XCTAssertEqual(try store.summaries().map(\.id), [a.id])
        store.setActiveGoogleAccount(account: nil)
        XCTAssertTrue(try store.summaries().isEmpty)
        XCTAssertNil(try store.record(id: a.id))
        store.setActiveGoogleAccount(account: "accountB")
        XCTAssertTrue(try store.dashboardSnapshot().summaries.isEmpty)
        do {
            _ = try await store.applyGoogleImport(.upsert(a), authorization: store.cloudImportAuthorization, now: now)
            XCTFail("Other owner accepted")
        } catch {}
        do {
            _ = try await store.applyGoogleImport(.invalidate(id: a.id, kind: a.kind,
                accountNamespace: GoogleHealthMapper.accountNamespace("accountA")),
                authorization: store.cloudImportAuthorization, now: now)
            XCTFail("Other owner invalidation accepted")
        } catch {}
        store.setActiveGoogleAccount(account: "accountA")
        XCTAssertEqual(try store.records().map(\.id), [a.id])
        XCTAssertThrowsError(try store.importGoogle(a, authorization: tokenA))
    }

    func testAnonymousHistoryStaysPrivateAndOwnedIDCollisionIsNotRebound() throws {
        let fixture = Fixture()
        let store = fixture.sync()
        let owned = try row(at: Date().addingTimeInterval(-100))
        let legacyID = try XCTUnwrap(owned.googleLegacyRecordID)
        let dir = fixture.root.appendingPathComponent("LoxisHealthRecords")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        func seed(_ id: String) throws {
            let anonymous = HealthRecord(id: id, kind: owned.kind, startMs: owned.startMs,
                endMs: owned.endMs, values: owned.values, source: owned.source,
                quality: owned.quality, payloadBase64: owned.payloadBase64)
            try HealthWire.encode(anonymous).write(to: dir.appendingPathComponent(id).appendingPathExtension("json"))
        }
        try seed(legacyID)
        XCTAssertTrue(try store.summaries().isEmpty)
        XCTAssertTrue(try store.importGoogle(owned, authorization: store.cloudImportAuthorization))
        XCTAssertEqual(try store.summaries().map(\.id), [owned.id])
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir.appendingPathComponent(legacyID).appendingPathExtension("json").path))
        // Old anonymous bytes cannot be adopted merely because an ID collides.
        let secondFixture = Fixture(), second = secondFixture.sync()
        let secondDir = secondFixture.root.appendingPathComponent("LoxisHealthRecords")
        try FileManager.default.createDirectory(at: secondDir, withIntermediateDirectories: true)
        let collision = HealthRecord(id: owned.id, kind: owned.kind, startMs: owned.startMs,
            endMs: owned.endMs, values: owned.values, source: owned.source,
            quality: owned.quality, payloadBase64: owned.payloadBase64)
        try HealthWire.encode(collision).write(to: secondDir.appendingPathComponent(owned.id).appendingPathExtension("json"))
        XCTAssertThrowsError(try second.importGoogle(owned, authorization: second.cloudImportAuthorization))
        XCTAssertTrue(try second.summaries().isEmpty)
    }

    func testOldAnonymousTombstoneBlocksNewOwnedReimport() throws {
        let fixture = Fixture()
        let store = fixture.sync()
        let value = try row(at: Date().addingTimeInterval(-100))
        let legacyID = try XCTUnwrap(value.googleLegacyRecordID)
        XCTAssertNotEqual(legacyID, value.id)
        try store.deleteRecord(id: legacyID)
        XCTAssertFalse(try store.importGoogle(value, authorization: store.cloudImportAuthorization))
        XCTAssertTrue(try store.summaries().isEmpty)
    }

    func testCapabilityReplayOnlyForPinnedPeerAndBoundedStableNonce() throws {
        let fixture = Fixture()
        let store = fixture.sync()
        let peer = UUID(), other = UUID()
        store.connected(peer)
        XCTAssertNil(store.capabilityReplayRequest(peer: peer, authorization: UUID(), now: 100))
        XCTAssertTrue(store.setEnabled(true, expectedPeerId: peer.uuidString))
        let authorization = try XCTUnwrap(store.authorizationToken(peer))
        let request = try XCTUnwrap(store.capabilityReplayRequest(peer: peer, authorization: authorization, now: 100))
        XCTAssertEqual(request.count, 17)
        XCTAssertEqual(request.first, 0x08)
        XCTAssertNil(store.capabilityReplayRequest(peer: other, authorization: authorization, now: 100))
        XCTAssertNil(store.capabilityReplayRequest(peer: peer, authorization: authorization, now: 159))
        store.connected(nil)
        XCTAssertNil(store.capabilityReplayRequest(peer: peer, authorization: authorization, now: 160))
        store.connected(peer)
        let secondAuth = try XCTUnwrap(store.authorizationToken(peer))
        XCTAssertEqual(store.capabilityReplayRequest(peer: peer, authorization: secondAuth, now: 160), request)
        XCTAssertNil(store.capabilityReplayRequest(peer: peer, authorization: secondAuth, now: 220))
    }
}
