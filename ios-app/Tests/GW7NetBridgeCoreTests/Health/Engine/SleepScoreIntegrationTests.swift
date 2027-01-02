import Foundation
import XCTest
@testable import WearProxy

final class SleepScoreIntegrationTests: XCTestCase {
    private let utc: Calendar = {
        var c = Calendar(identifier: .gregorian)
        c.timeZone = TimeZone(secondsFromGMT: 0)!
        return c
    }()
    private let profile = HealthUserProfile(heightCm: 175, weightKg: 70, sex: "male", age: 35)

    private struct Fixture {
        let records: [HealthRecord]
        let marker: HealthRecord
        let stages: [HealthSleepStage]
        let now: Date
        var ids: Set<String> { Set((records + [marker]).map(\.id)) }
        var rows: [HealthRecord] { records + [marker] }
    }

    private func fixture(bedOffsetMs: Int64? = 0, pre: Int = 0,
                         sparseSlot: Int? = nil, unknownSlot: Int? = nil, firstSleepSlot: Int = 10,
                         internalWake: Range<Int> = 0..<0, startDate: Date? = nil, count: Int = 160) -> Fixture {
        let startDate = startDate ?? utc.date(from: DateComponents(year: 2026, month: 12, day: 26, hour: 23, minute: 30))!
        let start = Int64(startDate.timeIntervalSince1970 * 1000)
        // True continuous synthetic endpoints with alternating 780/820ms IBI.
        // Do not use fixture BPM to regenerate intervals.
        var payloads = Array(repeating: Data(), count: count)
        var time = 0, k = 0
        while true {
            let ibi = k.isMultiple(of: 2) ? 780 : 820
            time += ibi
            if time >= count * 30_000 { break }
            let slot = time / 30_000, offset = time % 30_000
            if slot >= pre && (slot != sparseSlot || payloads[slot].count < 24) {
                payloads[slot].append(contentsOf: [UInt8(truncatingIfNeeded: offset), UInt8(offset >> 8),
                    UInt8(truncatingIfNeeded: ibi), UInt8(ibi >> 8)])
            }
            k += 1
        }
        let stages: [HealthSleepStage] = (0..<count).map { i in
            if i == unknownSlot { return .unknown }
            if i < firstSleepSlot || i >= count - 10 || internalWake.contains(i) { return .awake }
            return i % 5 == 0 ? .deep : (i % 5 == 1 ? .rem : .light)
        }
        let records: [HealthRecord] = (0..<count).map { i in
            let a = start + Int64(i) * 30_000
            let values: [String: Double] = i < pre
                ? ["sessionMs": Double(start), "accSamples": 750, "motionVariance": 0.01]
                : ["sessionMs": Double(start), "accSamples": 750, "motionVariance": 0.01,
                   "hrMedianBpm": 99, "hrMinBpm": 98, "sdnnMs": 10] // deliberately not the measured IBI rate/HRV
            return .init(id: UUID().uuidString.lowercased(), kind: "sleepEpoch", startMs: a, endMs: a + 30_000,
                         values: values, source: "wear", quality: "measured",
                         payloadBase64: payloads[i].isEmpty ? nil : payloads[i].base64EncodedString())
        }
        var metadata: [String: Double] = ["epochs": Double(count)]
        if pre > 0 { metadata["preEpochs"] = Double(pre) }
        if let offset = bedOffsetMs { metadata["bedMs"] = Double(start + offset) }
        let marker = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepSession", startMs: start,
            endMs: start + Int64(count) * 30_000, values: metadata, source: "wear", quality: "measured")
        return Fixture(records: records, marker: marker, stages: stages, now: startDate.addingTimeInterval(8 * 3600))
    }

    private func dashboard(_ f: Fixture, rows: [HealthRecord]? = nil, ids: Set<String>? = nil,
                           duplicateWindow: Bool = false, calendar: Calendar? = nil) -> HealthDashboardSummary {
        HealthAnalytics.dashboard(records: rows ?? f.rows, now: f.now, calendar: calendar ?? utc,
            profile: profile, scoreEligibleIDs: ids ?? f.ids) { records, _ in
            var result = self.windows(f, records: records)
            if duplicateWindow, let first = result.first { result.append(first) }
            return result
        }
    }

    private func windows(_ f: Fixture, records: [HealthRecord]) -> [HealthSleepStageWindow] {
        records.map { r in
            let i = Int((r.startMs - f.marker.startMs) / 30_000)
            return HealthSleepStageWindow(recordID: r.id,
                start: Date(timeIntervalSince1970: Double(r.startMs) / 1000),
                end: Date(timeIntervalSince1970: Double(r.endMs) / 1000),
                stage: f.stages[i], isV2: true)
        }
    }

    private func observation(_ f: Fixture, tailMs: Int64 = 90_000) -> HealthRecord {
        let prefix = f.marker.endMs, start = f.marker.startMs
        let wake = prefix + tailMs
        return HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepObservationV1",
            startMs: start, endMs: prefix, values: [
                "version": 1, "incomplete": 1, "reason": 1, "profile": 0,
                "sessionMs": Double(start), "preEpochs": f.marker.values["preEpochs"] ?? 0,
                "bedMs": f.marker.values["bedMs"] ?? Double(start), "wakeMs": Double(wake),
                "wakeSource": 1, "actualStopMs": Double(wake), "prefixEndMs": Double(prefix),
                "committedEpochs": Double(f.records.count), "expectedEndMs": Double(wake / 30_000 * 30_000)
            ], source: "wear", quality: "unknown")
    }

    private func prefixDashboard(_ f: Fixture, proof: HealthRecord, records: [HealthRecord]? = nil,
                                 includeProofGrant: Bool = true, includeStrict: Bool = false,
                                 hydration: [Int64: SleepV2Hydration]? = nil,
                                 duplicateWindow: Bool = false) -> HealthDashboardSummary {
        let rows = (records ?? f.records) + [proof] + (includeStrict ? [f.marker] : [])
        let ids = Set(rows.map(\.id)).subtracting(includeProofGrant ? [] : [proof.id])
        let now = Date(timeIntervalSince1970: (proof.values["actualStopMs"] ?? Double(proof.endMs)) / 1000 + 1)
        return HealthAnalytics.dashboard(records: rows, now: now, calendar: utc, allowMarkerlessRecovery: false,
            profile: profile, scoreEligibleIDs: ids, hydration: hydration) { records, _ in
                var stages = self.windows(f, records: records)
                if duplicateWindow, let first = stages.first { stages.append(first) }
                return stages
            }
    }

    private func context(_ f: Fixture, role: Int = 1, confirmation: Int = 1,
                         zone: String? = "Etc/UTC") -> HealthRecord {
        let pre = f.marker.values["preEpochs"] ?? 0
        return .init(id: UUID().uuidString.lowercased(), kind: "sleepContextV1", startMs: f.marker.startMs,
                     endMs: f.marker.endMs, values: ["version": 1, "role": Double(role), "preEpochs": pre,
                        "activeEpochs": Double(f.records.count) - pre, "confirmation": Double(confirmation)],
                     source: "wear", quality: "measured", timeZoneIdentifier: zone)
    }

    func testRecordedStageEstimateFromAutomaticNightWithoutACompletionMarker() throws {
        // Synthetic markerless night with mixed stages: no manual bedtime,
        // completion marker, or expected end. No measurements from a user.
        let f = fixture(firstSleepSlot: 82, count: 936)
        let after = Date(timeIntervalSince1970: Double(f.marker.endMs) / 1000 + 3600)
        let out = HealthAnalytics.dashboard(records: f.records, now: after, calendar: utc, profile: profile,
            scoreEligibleIDs: Set(f.records.map(\.id)), hydration: [f.marker.startMs: .loaded]) { records, _ in
                self.windows(f, records: records)
            }
        let night = try XCTUnwrap(out.latestNight)
        let estimate = try XCTUnwrap(night.recordedStageEstimate)
        XCTAssertEqual(estimate.asleepMinutes, 422)
        XCTAssertEqual(estimate.observedMinutes, 468)
        XCTAssertEqual(estimate.coverage, 1)
        XCTAssertEqual(night.displayedPartialSleepScore, estimate.value)
        XCTAssertTrue((1...100).contains(estimate.value))
        XCTAssertNil(night.estimatedPrefixScore)
        XCTAssertNil(night.sleepScore)
        XCTAssertNil(night.scoreAssessment.boundary)
        XCTAssertNil(night.scoreAssessment.latencyMinutes)
        XCTAssertNil(night.scoreAssessment.sessionID)
        XCTAssertEqual(night.scoreAssessment.reason, .missingCompletion)
        XCTAssertFalse(night.usableForBaseline)
        XCTAssertNil(out.readiness)
    }

    // The primary dashboard entry point, with synthetic records and per-epoch
    // stages. Exercise the partition, hydration, both scoring adapters and graph.
    private func splitDashboard(early: Fixture, later: Fixture, rows: [HealthRecord]? = nil,
                                revoke: String? = nil, hydrateEarly: Bool = true,
                                recovery: Bool = true, unreadable: Int = 0, now: Date? = nil) -> HealthDashboardSummary {
        let rows = rows ?? (early.rows + later.records)
        var grants = Set(rows.map(\.id))
        if let revoke { grants.remove(revoke) }
        return HealthAnalytics.dashboard(records: rows, now: now ?? later.now, calendar: utc,
            allowMarkerlessRecovery: recovery, profile: profile, scoreEligibleIDs: grants,
            hydration: [early.marker.startMs: hydrateEarly ? .loaded : .readError, later.marker.startMs: .loaded],
            unreadableHeaderCount: unreadable) { records, markers in
                let starts = Set(markers.map(\.startMs))
                return records.compactMap { record in
                    guard let start = record.values["sessionMs"].flatMap(Int64.init(exactly:)), starts.contains(start)
                    else { return nil }
                    let f = start == early.marker.startMs ? early : later
                    let i = Int((record.startMs - f.marker.startMs) / 30_000)
                    guard f.stages.indices.contains(i) else { return nil }
                    return .init(recordID: record.id, start: Date(timeIntervalSince1970: Double(record.startMs) / 1000),
                        end: Date(timeIntervalSince1970: Double(record.endMs) / 1000),
                        stage: f.stages[i], isV2: true, stageModelVersion: CoreMLSleepStageV2.v4Label)
                }
            }
    }

    private func splitFixture(earlySleep: Int = 999, unknown: Int? = nil) -> (Fixture, Fixture) {
        let start = utc.date(from: DateComponents(year: 2026, month: 12, day: 18, hour: 20))!
        return (fixture(unknownSlot: unknown, firstSleepSlot: earlySleep, startDate: start, count: 150),
                fixture(startDate: start.addingTimeInterval(6 * 3600), count: 640))
    }

    func testSettledRecordingAfterSeparateAwakeOnlyCaptureShowsOnlyPartialScores() throws {
        let (early, later) = splitFixture(unknown: 0)
        let out = splitDashboard(early: early, later: later)
        let night = try XCTUnwrap(out.latestNight)
        XCTAssertTrue(night.displaysIsolatedRecording)
        XCTAssertEqual(night.stageCoverage.expectedSeconds, 640 * 30)
        XCTAssertEqual(Set(night.stageWindows.map(\.recordID)), Set(later.records.map(\.id)))
        XCTAssertEqual(night.v2Diagnostics.map(\.includedInVisibleChart), [false, true])
        let partial = try XCTUnwrap(night.recordedStageEstimate)
        XCTAssertEqual(partial.asleepMinutes, 310)
        XCTAssertEqual(night.displayedPartialSleepScore, partial.value)
        XCTAssertEqual(night.scoreAssessment.reason, .multipleSessions)
        XCTAssertNil(night.scoreAssessment.sessionID)
        XCTAssertNil(night.sleepScore)
        XCTAssertFalse(night.usableForBaseline)
        XCTAssertNil(out.readiness)
        let day = try XCTUnwrap(out.energyDays.last)
        XCTAssertNil(day.displayedScore)
        XCTAssertNil(day.overnightEstimate)
        XCTAssertNil(day.sleepSessionID)
        XCTAssertEqual(day.visibleEstimate?.chartMethod, "recorded.duration")
        XCTAssertEqual(day.visibleEstimate?.recordedSleepMinutes, 310)
        XCTAssertEqual(day.sleepNights, 0)
        XCTAssertNil(out.energyDays.dropLast().last?.visibleEstimate)
    }

    func testSplitRecordingRejectsCompetingSleepMissingEvidenceAndExportMode() {
        let (early, later) = splitFixture()
        let (competing, _) = splitFixture(earlySleep: 40)
        let (interiorGap, _) = splitFixture(unknown: 42)
        let overlap = fixture(firstSleepSlot: 999,
            startDate: Date(timeIntervalSince1970: Double(later.marker.startMs) / 1000 - 300), count: 150)
        let motionOnly = early.records.map { r in
            HealthRecord(id: r.id, kind: r.kind, startMs: r.startMs, endMs: r.endMs, values: [
                "sessionMs": Double(early.marker.startMs), "accSamples": 750, "motionVariance": 0.01
            ], source: "wear", quality: "measured")
        }
        let event = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepState", startMs: early.marker.startMs,
            endMs: early.marker.startMs, values: ["asleep": 1], source: "wear", quality: "unknown")
        let cutoff = Date(timeIntervalSince1970: Double(later.marker.endMs) / 1000 + 20)
        let failures = [
            splitDashboard(early: early, later: later, rows: early.rows + later.records + [event]),
            splitDashboard(early: early, later: later, rows: motionOnly + [early.marker] + later.records),
            splitDashboard(early: early, later: later,
                          rows: early.rows + later.records + [context(early, confirmation: 2), event]),
            splitDashboard(early: early, later: later, now: cutoff),
            splitDashboard(early: competing, later: later),
            splitDashboard(early: interiorGap, later: later),
            splitDashboard(early: overlap, later: later),
            splitDashboard(early: early, later: later, revoke: early.records[17].id),
            splitDashboard(early: early, later: later, revoke: early.marker.id),
            splitDashboard(early: early, later: later, revoke: later.records[7].id),
            splitDashboard(early: early, later: later, hydrateEarly: false),
            splitDashboard(early: early, later: later, unreadable: 1),
            splitDashboard(early: early, later: later, rows: early.records + later.records),
            splitDashboard(early: early, later: later, rows: early.rows + later.records + [observation(later)]),
            splitDashboard(early: early, later: later, recovery: false)
        ]
        for value in failures {
            XCTAssertNil(value.latestNight?.displayedPartialSleepScore)
            XCTAssertNil(value.latestNight?.sleepScore)
            XCTAssertNil(value.readiness)
            XCTAssertNil(value.energyDays.last?.visibleEstimate)
            XCTAssertNil(value.energyDays.last?.displayedScore)
        }
    }

    func testManualBedtimeDoesNotMeanAsleepButWHSOverlapVetoesSelection() throws {
        let (early, later) = splitFixture()
        let pair = early.rows + [context(early, confirmation: 1)] + later.records
        func boundary(_ ms: Int64, _ asleep: Double) -> HealthRecord {
            .init(id: UUID().uuidString.lowercased(), kind: "sleepState", startMs: ms, endMs: ms,
                  values: ["asleep": asleep], source: "wear", quality: "unknown")
        }
        let asleep = boundary(early.marker.startMs - 300_000, 1)
        let unrelated = boundary(early.marker.startMs - 180_000, 0)
        let conflict = splitDashboard(early: early, later: later, rows: pair + [asleep])
        XCTAssertNil(conflict.latestNight?.recordedStageEstimate)
        XCTAssertNil(conflict.energyDays.last?.visibleEstimate)
        let selected = splitDashboard(early: early, later: later, rows: pair + [asleep, unrelated])
        XCTAssertNotNil(selected.latestNight?.otherObservedRecording)
        XCTAssertNotNil(selected.latestNight?.recordedStageEstimate)
        XCTAssertNil(selected.latestNight?.sleepScore)
        XCTAssertNil(selected.energyDays.last?.displayedScore)
    }

    func testThirdSessionAcrossNoonVetoesIsolationForSameCompletionDay() throws {
        let (early, later) = splitFixture()
        let third = fixture(startDate: Date(timeIntervalSince1970: Double(later.marker.startMs) / 1000 + 11 * 3600))
        let out = splitDashboard(early: early, later: later, rows: early.rows + later.records + third.rows,
                                 now: third.now)
        XCTAssertEqual(out.nights.count, 2)
        let pair = try XCTUnwrap(out.nights.first)
        XCTAssertFalse(pair.displaysIsolatedRecording)
        XCTAssertNil(pair.recordedStageEstimate)
        XCTAssertNil(out.energyDays.last?.visibleEstimate)
    }

    func testSplitRecordUsesActualV4PostprocessorAndSelectedTierLabel() throws {
        let (early, later) = splitFixture()
        // Different sensor tiers: evening has direct BPM but no beat payload;
        // later has both. Only deterministic predictor probabilities are injected.
        let evening = early.records.map { r in
            HealthRecord(id: r.id, kind: r.kind, startMs: r.startMs, endMs: r.endMs,
                values: r.values, source: "wear", quality: "measured")
        }
        let watchContext = context(early, confirmation: 2)
        let data = evening + [early.marker, watchContext] + later.records
        let original = SleepSessionPartition(records: data, authorizedIDs: Set(data.map(\.id)))
        XCTAssertEqual(original.sessions.first?.role, .main) // intact Wear terminal sidecar
        XCTAssertEqual(original.sessions.last?.role, .legacy)
        var predictions = 0
        let out = HealthAnalytics.dashboard(records: data, now: later.now, calendar: utc, profile: profile,
            scoreEligibleIDs: Set(data.map(\.id)), hydration: [early.marker.startMs: .loaded, later.marker.startMs: .loaded],
            v2Inference: .init(run: { validated in
                CoreMLSleepStageV2.inferPrimary(validated) { features in
                    predictions += 1
                    return features.indices.map { i in
                        var row = [Float](repeating: 0, count: 4)
                        let channel = features.count == early.records.count ? 0 : ((i / 16) % 3 + 1)
                        row[channel] = 1
                        return row
                    }
                }
            }))
        let n = try XCTUnwrap(out.latestNight)
        XCTAssertEqual(n.otherObservedRecording?.start, original.sessions.first?.start)
        XCTAssertEqual(n.otherObservedRecording?.end, original.sessions.first?.end)
        XCTAssertEqual(n.scoreAssessment.reason, .multipleSessions)
        XCTAssertEqual(predictions, 2) // one inference per capture, never a redundant second pass
        XCTAssertTrue(n.displaysIsolatedRecording)
        XCTAssertNotNil(n.displayedPartialSleepScore)
        XCTAssertEqual(n.v2Diagnostics.map(\.includedInVisibleChart), [false, true])
        XCTAssertTrue(n.inferredV4Label?.contains("M2") == true)
        XCTAssertFalse(n.inferredV4Label?.contains("M1") == true)
        XCTAssertEqual(out.energyDays.last?.visibleEstimate?.chartMethod, "recorded.duration")
        XCTAssertNil(out.energyDays.last?.displayedScore)
    }

    private func wakeCue(_ fixture: Fixture, id: String = UUID().uuidString.lowercased(),
                         start: Int64? = nil, end: Int64? = nil, method: Double = 2,
                         payload: String? = nil) -> HealthRecord {
        HealthRecord(id: id, kind: "sleepEndObservedV1", startMs: start ?? fixture.marker.startMs,
                     endMs: end ?? (fixture.marker.endMs + 15_542),
                     values: ["version": 1, "wakeSource": method], source: "wear", quality: "measured",
                     payloadBase64: payload)
    }

    func testWakeCueIsDisplayOnlyAndMatchesOriginalSessionAndGrant() throws {
        let f = fixture(count: 160), cue = wakeCue(f)
        let measured = Set(f.records.map(\.id)), grants = measured.union([cue.id])
        func night(_ cues: [HealthRecord], granted: Set<String>, unreadable: Int = 0) throws -> HealthNightSummary {
            try XCTUnwrap(HealthAnalytics.dashboard(records: f.records + cues, now: f.now, calendar: utc,
                scoreEligibleIDs: measured, boundedObservationIDs: granted, unreadableHeaderCount: unreadable
            ) { rows, _ in self.windows(f, records: rows) }.latestNight)
        }
        let absent = try night([], granted: measured)
        let recorded = try night([cue, cue], granted: grants)
        let end = try XCTUnwrap(recorded.observedRecordingEnd)
        XCTAssertEqual(end.date, Date(timeIntervalSince1970: Double(cue.endMs) / 1_000))
        XCTAssertEqual(end.source, .behavior)
        XCTAssertEqual(recorded.scoreAssessment.reason, absent.scoreAssessment.reason)
        XCTAssertNil(recorded.sleepScore)
        XCTAssertEqual(recorded.stageCoverage.expectedSeconds, absent.stageCoverage.expectedSeconds)
        XCTAssertEqual(recorded.stageCoverage.observedSeconds, absent.stageCoverage.observedSeconds)
        XCTAssertFalse(recorded.usableForBaseline)
        // A later *real* terminal packet remains the only path to full scoring.
        let strict = dashboard(f)
        let finished = HealthAnalytics.dashboard(records: [cue] + f.rows, now: f.now, calendar: utc,
            scoreEligibleIDs: f.ids, boundedObservationIDs: grants) { rows, _ in self.windows(f, records: rows) }
        XCTAssertNotNil(strict.latestNight?.sleepScore)
        XCTAssertEqual(finished.latestNight?.sleepScore, strict.latestNight?.sleepScore)
        XCTAssertEqual(finished.latestNight?.scoreAssessment.sessionID, f.marker.id)
        XCTAssertEqual(finished.latestNight?.observedRecordingEnd?.source, .behavior)
        XCTAssertNil(try night([cue], granted: measured).observedRecordingEnd)
        XCTAssertNil(try night([cue], granted: [cue.id]).observedRecordingEnd)
        XCTAssertNil(try night([cue], granted: grants, unreadable: 1).observedRecordingEnd)
        let wrongSession = wakeCue(f, start: cue.startMs + 30_000)
        XCTAssertNil(try night([wrongSession], granted: measured.union([wrongSession.id])).observedRecordingEnd)
        let conflict = wakeCue(f, id: cue.id, end: cue.endMs + 1)
        XCTAssertNil(try night([cue, conflict], granted: grants).observedRecordingEnd)
        let other = wakeCue(f)
        XCTAssertNil(try night([cue, other], granted: grants.union([other.id])).observedRecordingEnd)
        let ambiguous = wakeCue(f, method: 4)
        XCTAssertThrowsError(try ambiguous.validate())
        XCTAssertThrowsError(try wakeCue(f, start: cue.startMs + 1).validate())
        XCTAssertThrowsError(try wakeCue(f, end: cue.startMs).validate())
        XCTAssertThrowsError(try wakeCue(f, end: cue.startMs + 43_230_000).validate())
        XCTAssertThrowsError(try wakeCue(f, payload: "AA==").validate())
        XCTAssertThrowsError(try wakeCue(f, method: 1.5).validate())
        for method in [1.0, 2.0, 3.0] { XCTAssertNoThrow(try wakeCue(f, method: method).validate()) }
    }

    func testNegotiatedWakeCueSurvivesRestartButCannotRebindAfterRevocation() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let suite = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let peer = UUID(), sync = HealthPhoneSync(defaults: defaults, root: root)
        let now = Date(), start = Date(timeIntervalSince1970: (floor(now.timeIntervalSince1970 / 30) - 180) * 30)
        let f = fixture(startDate: start), cue = wakeCue(f)
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        XCTAssertTrue(sync.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        func deliver(_ target: HealthPhoneSync, wake: Bool, observation: Bool, expected: HealthPhoneSync.Delivery) throws {
            let done = expectation(description: "negotiate wake evidence")
            let data = try HealthWire.records(cue)
            target.receive(data, from: peer, negotiatedSleep: true, negotiatedObservation: observation,
                           negotiatedWakeEvidence: wake) { actual in XCTAssertEqual(actual, expected); done.fulfill() }
            wait(for: [done], timeout: 8)
        }
        try deliver(sync, wake: false, observation: true, expected: .rejected)
        try deliver(sync, wake: true, observation: false, expected: .rejected)
        try deliver(sync, wake: true, observation: true, expected: .saved(cue.id))
        let reopened = HealthPhoneSync(defaults: defaults, root: root)
        reopened.connected(peer)
        let first = try reopened.dashboardSnapshotWithDiagnostics(now: now)
        XCTAssertTrue(first.provenance.boundedObservationIDs.contains(cue.id))
        XCTAssertFalse(first.scoreEligibleIDs.contains(cue.id))
        XCTAssertTrue(reopened.setSleepFeaturesEnabled(false, expectedPeerId: nil))
        let revoked = try reopened.dashboardSnapshotWithDiagnostics(now: now)
        XCTAssertFalse(revoked.analyticsRecords.contains { $0.id == cue.id })
        XCTAssertTrue(reopened.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        try deliver(reopened, wake: true, observation: true, expected: .saved(cue.id))
        let replay = try reopened.dashboardSnapshotWithDiagnostics(now: now)
        XCTAssertFalse(replay.provenance.boundedObservationIDs.contains(cue.id))
        XCTAssertFalse(replay.scoreEligibleIDs.contains(cue.id))
    }

    func testRestartedLegacyPeerPinnedInboxYieldsPartialSleepScoreWithoutObservationGrant() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let suite = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let peer = UUID(), sync = HealthPhoneSync(defaults: defaults, root: root)
        let now = Date()
        let start = Date(timeIntervalSince1970: (floor(now.timeIntervalSince1970 / 30) - 190) * 30)
        let f = fixture(startDate: start, count: 160)
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        XCTAssertTrue(sync.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        struct Envelope: Encodable { let records: [HealthRecord]; let type = "records"; let v = 1 }
        let token = try XCTUnwrap(sync.authorizationToken(peer))
        sync.pullStarted(token)
        for i in stride(from: 0, to: 160, by: 16) {
            let done = expectation(description: "durable legacy sleep batch")
            let bytes = try HealthWire.encode(Envelope(records: Array(f.records[i..<(i + 16)])))
            sync.receiveBatch(bytes, from: peer, expectedAuthorization: token, negotiatedSleep: true,
                              negotiatedObservation: false) { delivery in
                XCTAssertEqual(delivery, .savedBatch); done.fulfill()
            }
            wait(for: [done], timeout: 15)
        }
        sync.pullFinished(token, success: true)
        let reopened = HealthPhoneSync(defaults: defaults, root: root)
        reopened.connected(peer)
        let snap = try reopened.dashboardSnapshotWithDiagnostics(now: now)
        XCTAssertTrue(snap.provenance.boundedObservationIDs.isEmpty)
        XCTAssertEqual(snap.scoreEligibleIDs, Set(f.records.map(\.id)))
        XCTAssertEqual(snap.hydration[f.marker.startMs], .loaded)
        let out = HealthAnalytics.dashboard(records: snap.analyticsRecords, now: now, calendar: utc,
            allowMarkerlessRecovery: reopened.allowMarkerlessRecovery, scoreEligibleIDs: snap.scoreEligibleIDs,
            boundedObservationIDs: snap.provenance.boundedObservationIDs, hydration: snap.hydration,
            unreadableHeaderCount: snap.unreadableHeaderCount) { rows, _ in self.windows(f, records: rows) }
        XCTAssertNotNil(out.latestNight?.recordedStageEstimate)
        XCTAssertNil(out.latestNight?.sleepScore)
        XCTAssertTrue(reopened.setSleepFeaturesEnabled(false, expectedPeerId: nil))
        let revoked = try reopened.dashboardSnapshotWithDiagnostics(now: now)
        XCTAssertTrue(revoked.scoreEligibleIDs.isEmpty)
        XCTAssertFalse(revoked.analyticsRecords.contains(where: \.isSleepFeature))
    }

    func testPortableRecordedStageEstimateNeedsMotionAndRealHeartEvidenceNotManufacturerOrIBI() throws {
        let f = fixture(count: 400)
        func view(_ valid: Int) -> HealthNightSummary? {
            let rows = f.records.enumerated().map { i, r -> HealthRecord in
                var fields = r.values
                fields.removeValue(forKey: "sdnnMs")
                if i >= valid { fields.removeValue(forKey: "hrMedianBpm"); fields.removeValue(forKey: "hrMinBpm") }
                return .init(id: r.id, kind: r.kind, startMs: r.startMs, endMs: r.endMs, values: fields,
                             source: r.source, quality: r.quality)
            }
            return HealthAnalytics.dashboard(records: rows, now: f.now, calendar: utc,
                scoreEligibleIDs: Set(rows.map(\.id)), hydration: [f.marker.startMs: .loaded]) { records, _ in
                self.windows(f, records: records).map { w in
                    var w = w
                    w.stageModelVersion = CoreMLSleepStageV2.v4Label
                    return w
                }
            }.latestNight
        }
        let limit = try XCTUnwrap(view(240)?.recordedStageEstimate)
        XCTAssertEqual(limit.observedMinutes, 120)
        XCTAssertEqual(limit.asleepMinutes, 115)
        XCTAssertEqual(limit.coverage, 0.60, accuracy: 1e-12)
        XCTAssertEqual(limit.observedEnd, Date(timeIntervalSince1970: Double(f.records[239].endMs) / 1000))
        XCTAssertNil(view(239)?.recordedStageEstimate)
        XCTAssertEqual(view(0)?.estimatedPrefixReason, .recordedCoverage)
    }

    func testObservedStageMixNeverRecoversAuthorizationGapsOrUntrustedNight() {
        let f = fixture()
        XCTAssertNil(dashboard(f, rows: f.records, ids: f.ids.subtracting([f.records[50].id])).latestNight?.recordedStageEstimate)
        XCTAssertNil(dashboard(f, rows: f.records, duplicateWindow: true).latestNight?.recordedStageEstimate)
        XCTAssertNil(dashboard(f, rows: f.records.filter { $0.id != f.records[50].id }).latestNight?.recordedStageEstimate)
        let short = fixture(count: 100)
        XCTAssertNil(dashboard(short, rows: short.records).latestNight?.recordedStageEstimate)
        XCTAssertNil(prefixDashboard(f, proof: observation(f), includeProofGrant: false).latestNight?.recordedStageEstimate)
        for hydration in [SleepV2Hydration.notAttempted, .readError] {
            let out = HealthAnalytics.dashboard(records: f.records, now: f.now, calendar: utc,
                scoreEligibleIDs: f.ids, hydration: [f.marker.startMs: hydration]) { rows, _ in self.windows(f, records: rows) }
            XCTAssertNil(out.latestNight?.recordedStageEstimate)
        }
        XCTAssertNil(dashboard(f).latestNight?.recordedStageEstimate) // authoritative result wins
    }

    func testSettledDiagnosticDoesNotInvalidateVerifiedMain() throws {
        let main = fixture()
        let fragmentStart = Date(timeIntervalSince1970: Double(main.marker.startMs) / 1000 - 3 * 3600)
        let fragment = fixture(startDate: fragmentStart, count: 26)
        let mainContext = context(main), diagnostic = context(fragment, role: 0)
        let rows = main.rows + fragment.records + [mainContext, diagnostic]
        let result = dashboard(main, rows: rows, ids: Set(rows.map(\.id)))
        XCTAssertEqual(result.latestNight?.sleepScore, dashboard(main).latestNight?.sleepScore)
        XCTAssertNotNil(result.latestNight?.sleepScore)
        XCTAssertEqual(result.energyDays.last?.sleepSessionID, main.marker.id)
        XCTAssertEqual(result.energyDays.last?.timeZoneIdentifier, "Etc/UTC")
        XCTAssertEqual(result.energyScore?.sleepingHR?.baselineDays, 1)
        XCTAssertTrue(result.naps.isEmpty)

        let unsettled = rows.filter { $0.id != diagnostic.id }
        let ambiguous = dashboard(main, rows: unsettled, ids: Set(unsettled.map(\.id)))
        XCTAssertEqual(ambiguous.latestNight?.scoreAssessment.reason, .multipleSessions)
        XCTAssertNil(ambiguous.energyDays.last?.displayedScore)
    }

    func testLowBatteryTerminalRecordingIsVisibleWithoutConfirmingSleepOrEnergy() throws {
        let f = fixture(firstSleepSlot: 82, count: 1012)
        let diagnostic = context(f, role: 0)
        let rows = f.records + [diagnostic]
        let ids = Set(rows.map(\.id))
        let now = Date(timeIntervalSince1970: Double(f.marker.endMs) / 1000 + 3600)
        let result = HealthAnalytics.dashboard(records: rows, now: now, calendar: utc,
            profile: profile, scoreEligibleIDs: ids, hydration: [f.marker.startMs: .loaded]) { records, _ in
            self.windows(f, records: records)
        }
        XCTAssertNil(result.latestNight)
        XCTAssertNil(result.readiness)
        XCTAssertNil(result.energyDays.last?.displayedScore)
        XCTAssertTrue(result.naps.isEmpty)
        let recording = try XCTUnwrap(result.unconfirmedRecordings.first)
        XCTAssertEqual(recording.recordedEpochs, 1012)
        XCTAssertEqual(recording.durationMinutes, 506)
        XCTAssertEqual(recording.motionEpochs, 1012)
        XCTAssertNotNil(recording.estimatedStages)
        XCTAssertEqual(recording.estimatedStages?.asleep, 460)
        let denied = HealthAnalytics.dashboard(records: rows, now: now, calendar: utc,
            scoreEligibleIDs: ids.subtracting([diagnostic.id])) { records, _ in
            self.windows(f, records: records)
        }
        XCTAssertTrue(denied.unconfirmedRecordings.isEmpty)
        let notHydrated = HealthAnalytics.dashboard(records: rows, now: now, calendar: utc,
            scoreEligibleIDs: ids, hydration: [f.marker.startMs: .readError]) { records, _ in
            self.windows(f, records: records)
        }
        XCTAssertEqual(notHydrated.unconfirmedRecordings.first?.durationMinutes, 506)
        XCTAssertNil(notHydrated.unconfirmedRecordings.first?.estimatedStages)
    }

    func testTrustedCompetingMainAndOverlappingDiagnosticFailClosed() throws {
        let main = fixture()
        let start = Date(timeIntervalSince1970: Double(main.marker.startMs) / 1000)
        let competing = fixture(startDate: start.addingTimeInterval(-3 * 3600))
        let overlapping = fixture(startDate: start.addingTimeInterval(-300), count: 26)
        for other in [competing.rows + [context(competing)],
                      overlapping.records + [context(overlapping, role: 0)]] {
            let rows = main.rows + [context(main)] + other
            let result = HealthAnalytics.dashboard(records: rows, now: main.now, calendar: utc,
                scoreEligibleIDs: Set(rows.map(\.id)))
            XCTAssertEqual(result.latestNight?.scoreAssessment.reason, .multipleSessions)
            XCTAssertNil(result.latestNight?.sleepScore)
            XCTAssertEqual(result.energyDays.last?.availability, .ambiguousSession)
        }
    }

    func testNapBoundaryPartitionAndIndependentStaging() {
        let main = fixture()
        let anchor = Date(timeIntervalSince1970: Double(main.marker.endMs) / 1000)
        for minutes in [19, 20, 29, 30, 59, 60] {
            let nap = fixture(startDate: anchor.addingTimeInterval(3 * 3600), count: minutes * 2)
            let napContext = context(nap, role: 2)
            let rows = main.rows + [context(main), napContext] + nap.records
            let result = HealthAnalytics.dashboard(records: rows, now: main.now, calendar: utc, profile: profile,
                scoreEligibleIDs: Set(rows.map(\.id)), v2Stages: { records, markers in
                    guard let marker = markers.first else { return [] }
                    return self.windows(marker.startMs == main.marker.startMs ? main : nap, records: records)
                })
            XCTAssertNotNil(result.latestNight?.sleepScore, "\(minutes)")
            if minutes == 19 {
                XCTAssertTrue(result.naps.isEmpty)
            } else {
                XCTAssertEqual(result.naps.first?.durationMinutes, minutes)
                XCTAssertEqual(result.naps.first?.hasStages, minutes >= 60)
                XCTAssertEqual(result.energyScore?.sleepReserve?.orderedNapDeltas.count, 1)
            }
        }
    }

    func testAutoDetectedNap25MinIsDurationOnlyAnd70MinIsStagedWithoutBreakingMainNight() {
        let main = fixture()
        let anchor = Date(timeIntervalSince1970: Double(main.marker.endMs) / 1000)

        let shortNap = fixture(startDate: anchor.addingTimeInterval(3 * 3600), count: 50)
        let shortRows = main.rows + [context(main), context(shortNap, role: 2, confirmation: 2)] + shortNap.records
        let shortResult = HealthAnalytics.dashboard(records: shortRows, now: main.now, calendar: utc, profile: profile,
            scoreEligibleIDs: Set(shortRows.map(\.id)), v2Stages: { records, markers in
                guard let marker = markers.first else { return [] }
                return self.windows(marker.startMs == main.marker.startMs ? main : shortNap, records: records)
            })
        XCTAssertNotNil(shortResult.latestNight?.sleepScore)
        XCTAssertEqual(shortResult.naps.count, 1)
        XCTAssertEqual(shortResult.naps.first?.durationMinutes, 25)
        XCTAssertEqual(shortResult.naps.first?.hasStages, false)
        XCTAssertTrue(shortResult.naps.first?.stageWindows.isEmpty == true)
        XCTAssertEqual(shortResult.energyScore?.sleepReserve?.orderedNapDeltas.count, 1)

        let longNap = fixture(startDate: anchor.addingTimeInterval(3 * 3600), count: 140)
        let longContext = context(longNap, role: 2, confirmation: 2)
        let longRows = main.rows + [context(main), longContext] + longNap.records
        let partition = SleepSessionPartition(records: longRows, authorizedIDs: Set(longRows.map(\.id)))
        let napSession = partition.sessions.first { $0.startMs == longNap.marker.startMs }
        XCTAssertEqual(napSession?.role, .nap)
        XCTAssertNotNil(napSession?.napInferenceMarker)
        let longResult = HealthAnalytics.dashboard(records: longRows, now: main.now, calendar: utc, profile: profile,
            scoreEligibleIDs: Set(longRows.map(\.id)), v2Stages: { records, markers in
                guard let marker = markers.first else { return [] }
                return self.windows(marker.startMs == main.marker.startMs ? main : longNap, records: records)
            })
        XCTAssertNotNil(longResult.latestNight?.sleepScore)
        XCTAssertEqual(longResult.naps.count, 1)
        XCTAssertEqual(longResult.naps.first?.durationMinutes, 70)
        XCTAssertEqual(longResult.naps.first?.hasStages, true)
        XCTAssertEqual(longResult.naps.first?.stageWindows.count, 140)
        XCTAssertEqual(longResult.energyScore?.sleepReserve?.orderedNapDeltas.count, 1)
    }

    func testAutoMainNightWithoutBedMsScoresObservedOnsetAndWithholdsMidSleepStart() throws {
        let auto = fixture(bedOffsetMs: nil, firstSleepSlot: 10)
        let autoRows = auto.rows + [context(auto, role: 1, confirmation: 2, zone: "Europe/Kyiv")]
        let out = dashboard(auto, rows: autoRows, ids: Set(autoRows.map(\.id)))
        let night = try XCTUnwrap(out.latestNight)
        XCTAssertNotNil(night.sleepScore)
        XCTAssertNil(night.scoreAssessment.reason)
        XCTAssertEqual(night.scoreAssessment.boundary?.isAutomatic, true)
        XCTAssertEqual(night.scoreAssessment.boundary?.adapterVersion, "Loxis-V2-auto-onset-grid-v1")
        XCTAssertEqual(night.scoreAssessment.boundary?.hasUnobservedLeadIn, false)
        XCTAssertEqual(night.scoreAssessment.latencyMinutes, 5.0)
        XCTAssertEqual(out.energyDays.last?.timeZoneIdentifier, "Europe/Kyiv")
        XCTAssertEqual(out.energyScore?.evidence.first { $0.adapterVersion == "Loxis-V2-stage-runs-capture-zone-v1" }?.timeZoneIdentifier, "Europe/Kyiv")
        XCTAssertNotNil(out.energyScore?.sleepReserve)
        XCTAssertNotNil(out.energyScore?.sleepingHR)
        XCTAssertNotNil(out.energyScore?.sleepingHRV)

        // Pre-buffer awake run is preserved when onset is at or after preEpochs.
        let withPre = fixture(bedOffsetMs: nil, pre: 4, firstSleepSlot: 10)
        let preRows = withPre.rows + [context(withPre, role: 1, confirmation: 2, zone: "Etc/UTC")]
        let preNight = try XCTUnwrap(dashboard(withPre, rows: preRows, ids: Set(preRows.map(\.id))).latestNight)
        XCTAssertNotNil(preNight.sleepScore)
        XCTAssertEqual(preNight.scoreAssessment.expectedEpochs, 156)
        XCTAssertEqual(preNight.scoreAssessment.latencyMinutes, 3.0)
        XCTAssertEqual(preNight.scoreAssessment.boundary?.adapterVersion, "Loxis-V2-auto-onset-grid-v1")

        // Mid-sleep capture start (no preceding wake epoch) stays honestly unavailable.
        let midSleep = fixture(bedOffsetMs: nil, firstSleepSlot: 0)
        let midRows = midSleep.rows + [context(midSleep, role: 1, confirmation: 2, zone: "Etc/UTC")]
        let midOut = dashboard(midSleep, rows: midRows, ids: Set(midRows.map(\.id)))
        XCTAssertNil(midOut.latestNight?.sleepScore)
        XCTAssertEqual(midOut.latestNight?.scoreAssessment.reason, .unobservedOnset)
        XCTAssertNotNil(midOut.energyScore?.sleepingHR)
        XCTAssertNotNil(midOut.energyScore?.sleepingHRV)
        XCTAssertNil(midOut.energyScore?.sleepReserve)

        // Legacy explicit marker without captureContext and without bedMs still requires bedMs.
        let legacyOut = dashboard(fixture(bedOffsetMs: nil))
        XCTAssertNil(legacyOut.latestNight?.sleepScore)
        XCTAssertEqual(legacyOut.latestNight?.scoreAssessment.reason, .missingBed)
    }

    func testAuthorizedWireEvidenceProducesNumericalEnergyAndCaptureZonedCardiacFactors() throws {
        let zone = try XCTUnwrap(TimeZone(identifier: "Europe/Kyiv"))
        var capture = utc
        capture.timeZone = zone
        let today = try XCTUnwrap(capture.date(from: .init(year: 2026, month: 1, day: 25)))
        let now = today.addingTimeInterval(15 * 3600)
        let history = (-6...0).map { offset -> Fixture in
            let day = capture.date(byAdding: .day, value: offset, to: today)!
            let start = day.addingTimeInterval(-3600)
            return fixture(startDate: start, count: 960)
        }
        let activity = (-28 ... -1).map { offset -> HealthRecord in
            let day = capture.date(byAdding: .day, value: offset, to: today)!
            let start = Int64(day.timeIntervalSince1970 * 1000)
            return .init(id: UUID().uuidString.lowercased(), kind: "activityDayV1",
                         startMs: start, endMs: start + 86_400_000,
                         values: ["version": 1, "provider": 1, "policy": 0, "maxActiveDurationMs": 3_600_000,
                                  "observedMs": 86_400_000, "expectedMs": 86_400_000, "complete": 1],
                         source: "wear", quality: "measured", timeZoneIdentifier: zone.identifier)
        }
        let rows = history.flatMap { $0.rows + [context($0, zone: zone.identifier)] } + activity
        let fixtures = Dictionary(uniqueKeysWithValues: history.map { ($0.marker.startMs, $0) })
        let dashboard = HealthAnalytics.dashboard(records: rows, now: now, calendar: utc, profile: profile,
            scoreEligibleIDs: Set(rows.map(\.id)), v2Stages: { records, markers in
                guard let marker = markers.first, let fixture = fixtures[marker.startMs] else { return [] }
                return self.windows(fixture, records: records)
            })
        let last = try XCTUnwrap(dashboard.energyDays.last)
        XCTAssertNotNil(last.displayedScore)
        XCTAssertEqual(last.availability, .available)
        XCTAssertEqual(last.id, today)
        XCTAssertEqual(last.timeZoneIdentifier, zone.identifier)
        XCTAssertEqual(last.activityDays, 28)
        XCTAssertEqual(last.sleepNights, 7)
        XCTAssertEqual(last.result?.evidence.map(\.timeZoneIdentifier).compactMap { $0 }.allSatisfy { $0 == zone.identifier }, true)
        XCTAssertEqual(dashboard.energyScore, last.result)
        XCTAssertTrue(dashboard.energyDays.dropLast().allSatisfy { $0.displayedScore == nil })
    }

    func testObservedPrefix957Of960ProducesSeparateNumberNotCompletion() throws {
        let f = fixture(count: 957)
        let proof = observation(f)
        let result = prefixDashboard(f, proof: proof, hydration: [proof.startMs: .loaded])
        let night = try XCTUnwrap(result.latestNight)
        let estimate = try XCTUnwrap(night.estimatedPrefixScore)
        XCTAssertEqual(estimate.coverage, 957.0 / 960.0, accuracy: 1e-12)
        XCTAssertEqual(estimate.missingTailMs, 90_000)
        XCTAssertEqual(estimate.version, "loxis-observed-prefix-v1")
        XCTAssertEqual(estimate.observedEnd.timeIntervalSince(estimate.observedStart), 957 * 30)
        XCTAssertEqual(estimate.expectedEnd.timeIntervalSince(estimate.observedEnd), 90)
        XCTAssertNotNil(dashboard(f).latestNight?.sleepScore)
        XCTAssertEqual(estimate.value, dashboard(f).latestNight?.sleepScore)
        XCTAssertNil(night.estimatedPrefixReason)
        XCTAssertNil(night.sleepScore)
        XCTAssertNotEqual(night.scoreAssessment.completion, .explicit)
        let report = try XCTUnwrap(night.nightReport)
        XCTAssertEqual(report.completion, .recovered)
        let onset = try XCTUnwrap(report.v4?.onset)
        XCTAssertEqual(onset.timeIntervalSince1970, Double(f.marker.startMs + 300_000) / 1000, accuracy: 0.001)
        XCTAssertEqual(report.v4?.latency, 5)
        XCTAssertNil(report.v4?.finalWake)
        XCTAssertNil(report.v4?.score)
        XCTAssertNil(result.readiness)
        XCTAssertEqual(result.baselineNights, 0)
        XCTAssertNil(result.energyScore?.value)
        XCTAssertNil(result.energyScore?.sleepingHR)
        XCTAssertNil(result.energyScore?.sleepingHRV)
    }

    func testObservedPrefixTailBoundaryUsesExactWakeNotRoundedGrid() throws {
        let f = fixture(count: 160)
        for (tail, valid) in [(94_999, true), (95_000, false)] {
            let proof = observation(f, tailMs: Int64(tail))
            let night = try XCTUnwrap(prefixDashboard(f, proof: proof).latestNight)
            XCTAssertEqual(night.estimatedPrefixScore != nil, valid)
            if valid { XCTAssertEqual(night.estimatedPrefixScore?.missingTailMs, 94_999) }
            else { XCTAssertEqual(night.estimatedPrefixReason, .missingTail) }
            XCTAssertNil(night.sleepScore)
        }
    }

    func testObservedPrefixNoResurrectionFromGapOrMissingAuthorization() {
        let f = fixture(count: 160)
        let proof = observation(f)
        let missing = f.records.enumerated().compactMap { index, row in index == 45 ? nil : row }
        XCTAssertNil(prefixDashboard(f, proof: proof, records: missing).latestNight?.estimatedPrefixScore)
        XCTAssertEqual(prefixDashboard(f, proof: proof, includeProofGrant: false).latestNight?.estimatedPrefixReason, .missingProvenance)
        XCTAssertNil(prefixDashboard(f, proof: proof, hydration: [proof.startMs: .notAttempted]).latestNight?.estimatedPrefixScore)
        XCTAssertNil(prefixDashboard(f, proof: proof, includeStrict: true).latestNight?.estimatedPrefixScore)
        XCTAssertNil(prefixDashboard(f, proof: proof, includeStrict: true).latestNight?.sleepScore)
        XCTAssertNil(prefixDashboard(f, proof: proof, duplicateWindow: true).latestNight?.estimatedPrefixScore)
        let fractional = fixture(bedOffsetMs: 15_123, firstSleepSlot: 1, count: 160)
        XCTAssertEqual(prefixDashboard(fractional, proof: observation(fractional)).latestNight?.estimatedPrefixReason, .unobservedOnset)
    }

    func testObservedPrefixCoverageThresholdsNoBestWindowSelection() {
        for count in [59,60] {
            let f = fixture(count: count)
            XCTAssertEqual(prefixDashboard(f, proof: observation(f)).latestNight?.estimatedPrefixScore != nil, count == 60)
        }
        let f = fixture(sparseSlot: 35, count: 160)
        let proof = observation(f)
        let row = f.records[35]
        let data = Data(base64Encoded: row.payloadBase64!)!
        XCTAssertEqual(data.count, 24)
        for (samples, pairs) in [(674,6), (675,5), (675,6)] {
            var values = row.values
            values["accSamples"] = Double(samples)
            if samples < 675 { values.removeValue(forKey: "motionVariance") }
            var records = f.records
            records[35] = HealthRecord(id: row.id, kind: row.kind, startMs: row.startMs, endMs: row.endMs,
                values: values, source: row.source, quality: row.quality, payloadBase64: Data(data.prefix(pairs * 4)).base64EncodedString())
            XCTAssertEqual(prefixDashboard(f, proof: proof, records: records).latestNight?.estimatedPrefixScore != nil,
                           samples >= 675 && pairs >= 6)
        }
    }

    func testExactCompletedPrimaryGridUsesSharedReferenceScoreAndIndependentEnergyFactors() throws {
        let f = fixture()
        let out = dashboard(f)
        let night = try XCTUnwrap(out.latestNight)
        XCTAssertEqual(night.scoreAssessment.completion, .explicit)
        XCTAssertEqual(night.scoreAssessment.expectedEpochs, 160)
        XCTAssertEqual(night.scoreAssessment.observedEpochs, 160)
        XCTAssertEqual(night.scoreAssessment.sessionID, f.marker.id)
        XCTAssertNil(night.legacySleepScore)
        XCTAssertNil(night.scoreAssessment.reason)

        let reference: [SleepScoreStage] = f.stages.map {
            switch $0 {
            case .awake: return .wake
            case .light: return .light
            case .deep: return .deep
            case .rem: return .rem
            case .unknown: return .unknown
            }
        }
        let bed = Date(timeIntervalSince1970: Double(f.marker.startMs) / 1000)
        let end = Date(timeIntervalSince1970: Double(f.marker.endMs) / 1000)
        XCTAssertEqual(night.sleepScore, SleepScoreV1424.score(.init(stages: reference,
            epoch: .thirtySeconds, start: bed, end: end, bed: bed, timeZone: utc.timeZone)).value)
        XCTAssertNotNil(night.sleepScore)
        let energy = try XCTUnwrap(out.energyScore)
        XCTAssertNil(energy.value) // Activity not measured; never replace it with steps or readiness.
        XCTAssertNil(energy.activity)
        XCTAssertNil(energy.temperature)
        XCTAssertEqual(try XCTUnwrap(energy.sleepingHR).target, 75, accuracy: 0.15)
        XCTAssertEqual(try XCTUnwrap(energy.sleepingHRV).target, 40, accuracy: 0.001)
        XCTAssertNotNil(energy.sleepReserve)
        XCTAssertTrue(energy.evidence.contains { $0.adapterVersion == "Loxis-linked-IBI-rate-v1" })
        XCTAssertTrue(energy.evidence.contains { $0.adapterVersion == "Loxis-linked-IBI-RMSSD-v1" })
    }

    func testUISelectionCannotHideSecondOriginalSessionFromScoreGate() {
        let f = fixture()
        let (assessment, day) = HealthAnalytics.referenceSleepScore(
            capture: f.records, explicitMarkers: [f.marker], stageWindows: windows(f, records: f.records),
            recovered: false, hasV2: true, calendar: utc, scoreEligibleIDs: f.ids, originalSessionCount: 2)
        XCTAssertEqual(assessment.reason, .multipleSessions)
        XCTAssertNil(assessment.value)
        XCTAssertNil(day)
    }

    func testLegacyAndUnclassifiedNightsNeverClaimV2ModelWasUsed() {
        for hasV2 in [false, true] {
            let (assessment, _) = HealthAnalytics.referenceSleepScore(capture: [], explicitMarkers: [],
                stageWindows: [], recovered: false, hasV2: hasV2, calendar: utc, scoreEligibleIDs: [])
            XCTAssertNil(assessment.stageModelVersion)
            XCTAssertNil(assessment.value)
        }
        XCTAssertEqual(dashboard(fixture()).latestNight?.scoreAssessment.stageModelVersion, "SleepStageNet V2")
    }

    func testMeasuredCardiacComponentsDoNotLinkAcrossAwakeSlots() throws {
        let f = fixture(internalWake: 25..<28)
        let baseline = try XCTUnwrap(dashboard(f).energyScore)
        var modified = f.records
        // Keep awake slots eligible for staging while changing only their
        // measured intervals. Awake observations must not enter sleeping HR/RMSSD.
        for i in 25..<28 {
            let original = modified[i]
            var bytes = Data(base64Encoded: try XCTUnwrap(original.payloadBase64))!
            for pair in stride(from: 0, to: bytes.count, by: 4) {
                bytes[pair + 2] = UInt8(truncatingIfNeeded: 1300)
                bytes[pair + 3] = UInt8(1300 >> 8)
            }
            modified[i] = HealthRecord(id: original.id, kind: original.kind, startMs: original.startMs,
                endMs: original.endMs, values: original.values, source: original.source, quality: original.quality,
                payloadBase64: bytes.base64EncodedString())
        }
        let changed = try XCTUnwrap(dashboard(f, rows: modified + [f.marker]).energyScore)
        XCTAssertEqual(try XCTUnwrap(baseline.sleepingHR).target,
            try XCTUnwrap(changed.sleepingHR).target, accuracy: 1e-12)
        XCTAssertEqual(try XCTUnwrap(baseline.sleepingHRV).target,
            try XCTUnwrap(changed.sleepingHRV).target, accuracy: 1e-12)
    }

    func testAbsentBedWithholdsScoreButCardiacCanQualify() throws {
        let out = dashboard(fixture(bedOffsetMs: nil))
        XCTAssertNil(out.latestNight?.sleepScore)
        XCTAssertNil(out.latestNight?.scoreAssessment.latencyMinutes)
        XCTAssertEqual(out.latestNight?.scoreAssessment.reason, .missingBed)
        XCTAssertNil(out.energyScore?.value)
        XCTAssertNil(out.energyScore?.sleepReserve)
        XCTAssertNotNil(out.energyScore?.sleepingHR)
        XCTAssertNotNil(out.energyScore?.sleepingHRV)
        // Explicit aligned bed starts after intentional four prep epochs with no IBI.
        let prep = fixture(bedOffsetMs: 120_000, pre: 4)
        let scored = try XCTUnwrap(dashboard(prep).latestNight)
        XCTAssertEqual(scored.scoreAssessment.expectedEpochs, 156)
        XCTAssertEqual(scored.scoreAssessment.observedEpochs, 156)
        XCTAssertNotNil(scored.sleepScore)
    }

    func testRealBedTapStartsAtNextFullEpochWithoutScoringPartialSlot() throws {
        let start = utc.date(from: DateComponents(year: 2026, month: 12, day: 26, hour: 23))!
        let f = fixture(bedOffsetMs: 15_123, unknownSlot: 0, startDate: start)
        let night = try XCTUnwrap(dashboard(f).latestNight)
        let assessment = night.scoreAssessment
        let boundary = try XCTUnwrap(assessment.boundary)
        XCTAssertEqual(boundary.confirmedBed.timeIntervalSince(start), 15.123, accuracy: 0.000001)
        XCTAssertEqual(boundary.gridStart, start.addingTimeInterval(30))
        XCTAssertEqual(boundary.adapterVersion, "Loxis-V2-first-full-bed-grid-v1")
        XCTAssertTrue(boundary.hasUnobservedLeadIn)
        XCTAssertEqual(assessment.expectedEpochs, 159)
        XCTAssertEqual(assessment.observedEpochs, 159)
        XCTAssertEqual(assessment.latencyMinutes, 4.5)
        XCTAssertEqual(assessment.reason, nil)
        XCTAssertNotNil(night.sleepScore)
        // Unknown evidence in a retained epoch still blocks both the score and latency.
        let gap = dashboard(fixture(bedOffsetMs: 15_123, unknownSlot: 1, startDate: start)).latestNight?.scoreAssessment
        XCTAssertEqual(gap?.reason, .incompleteCoverage)
        XCTAssertNil(gap?.value)
        XCTAssertNil(gap?.latencyMinutes)
    }

    func testAlignedBedBoundaryPreservesZeroButAmbiguousAlreadyAsleepStartDoesNot() throws {
        let exact = try XCTUnwrap(dashboard(fixture(firstSleepSlot: 0)).latestNight?.scoreAssessment)
        XCTAssertEqual(exact.boundary?.adapterVersion, "Loxis-V2-exact-bed-grid-v1")
        XCTAssertEqual(exact.latencyMinutes, 0)
        XCTAssertEqual(exact.result?.breakdown?.latencyContribution, 16)

        let rounded = dashboard(fixture(bedOffsetMs: 15_123, firstSleepSlot: 1)).latestNight?.scoreAssessment
        XCTAssertEqual(rounded?.reason, .unobservedOnset)
        XCTAssertNil(rounded?.latencyMinutes)
        XCTAssertNil(rounded?.value)

        let tail = dashboard(fixture(bedOffsetMs: 159 * 30_000 + 1)).latestNight?.scoreAssessment
        XCTAssertEqual(tail?.reason, .misalignedBed)
        XCTAssertEqual(tail?.expectedEpochs, 0)
        XCTAssertNil(tail?.latencyMinutes)
    }

    func testReserveAdapterPreservesStageRunsAndInternalWake() throws {
        let f = fixture(internalWake: 25..<28)
        let (_, day) = HealthAnalytics.referenceSleepScore(capture: f.records, explicitMarkers: [f.marker],
            stageWindows: windows(f, records: f.records), recovered: false, hasV2: true, calendar: utc,
            scoreEligibleIDs: f.ids)
        let episode = try XCTUnwrap(day?.episodes.first)
        XCTAssertEqual(episode.start.timeIntervalSince1970, Double(f.records[10].startMs) / 1000)
        XCTAssertEqual(episode.end.timeIntervalSince1970, Double(f.records[149].endMs) / 1000)
        XCTAssertEqual(episode.durationMinutes, 70)
        let wakeStart = Date(timeIntervalSince1970: Double(f.records[25].startMs) / 1000)
        XCTAssertTrue(episode.segments.contains(DateInterval(start: wakeStart, duration: 90)))
        XCTAssertGreaterThan(episode.segments.count, 1)
        XCTAssertEqual(episode.segments.first?.start, episode.start)
        XCTAssertEqual(episode.segments.last?.end, episode.end)
        for (previous, next) in zip(episode.segments, episode.segments.dropFirst()) {
            XCTAssertEqual(previous.end, next.start)
        }
    }

    func testViewerZoneIsEstimateAndDSTDoesNotBreakUTCSleepGrid() throws {
        var newYork = utc
        newYork.timeZone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        let start = try XCTUnwrap(newYork.date(from: DateComponents(year: 2027, month: 3, day: 13, hour: 23)))
        let f = fixture(bedOffsetMs: 15_123, startDate: start, count: 600)
        let inNewYork = dashboard(f, calendar: newYork)
        let inUTC = dashboard(f)
        XCTAssertEqual(inNewYork.latestNight?.sleepScore, inUTC.latestNight?.sleepScore)
        XCTAssertNotNil(inNewYork.latestNight?.sleepScore)
        XCTAssertEqual(inNewYork.energyScore?.zoneAdapterVersion, "Loxis-Energy-viewer-zone-v1")
        XCTAssertEqual(inNewYork.energyScore?.timeZoneIdentifier, "America/New_York")
        XCTAssertNil(inNewYork.energyScore?.sleepReserve) // Episode crosses a DST transition in the viewer zone.
        XCTAssertEqual(try XCTUnwrap(inNewYork.energyScore).evidence.first?.timeZoneIdentifier, nil)
        XCTAssertFalse(try XCTUnwrap(inNewYork.energyScore).evidence.isEmpty)
    }

    func testNoCompletionAndUnprovenOrMixedPeerRowsNeverTrainNewScores() throws {
        let f = fixture()
        let recovered = dashboard(f, rows: f.records)
        XCTAssertEqual(recovered.latestNight?.stageWindows.count, f.records.count)
        XCTAssertEqual(recovered.latestNight?.scoreAssessment.completion, .recovered)
        XCTAssertEqual(recovered.energyDays.last?.availability, .missingCompletion)
        XCTAssertNil(recovered.energyDays.last?.displayedScore)
        XCTAssertNil(recovered.latestNight?.sleepScore)
        XCTAssertNil(recovered.energyScore?.sleepingHR)
        XCTAssertNil(recovered.energyScore?.sleepingHRV)
        for proof in [Set<String>(), f.ids.subtracting([f.records[90].id])] {
            let out = dashboard(f, ids: proof)
            XCTAssertEqual(out.latestNight?.stageWindows.count, f.records.count)
            XCTAssertEqual(out.latestNight?.scoreAssessment.reason, .missingProvenance)
            XCTAssertNil(out.latestNight?.sleepScore)
            XCTAssertNil(out.energyScore?.sleepingHR)
            XCTAssertNil(out.energyScore?.sleepingHRV)
        }
        // Late overlapping/conflicting row must not become a trusted second observation.
        let r = f.records[90]
        let conflict = HealthRecord(id: r.id, kind: r.kind, startMs: r.startMs, endMs: r.endMs,
            values: r.values.merging(["motionVariance": 0.02]) { _, new in new },
            source: r.source, quality: r.quality, payloadBase64: r.payloadBase64)
        let out = dashboard(f, rows: f.rows + [conflict])
        XCTAssertNil(out.latestNight?.sleepScore)
        XCTAssertNil(out.energyScore?.sleepingHRV)
    }

    func testThreeCompletedWearNightsWithMeasuredBPMButNoIBIUseOnlyPreliminaryIndex() throws {
        var rows = [HealthRecord](), stages = [String: HealthSleepStageWindow]()
        var now = Date(timeIntervalSince1970: 0)
        for d in 25...27 {
            let start = try XCTUnwrap(utc.date(from: DateComponents(year: 2026, month: 12, day: d, hour: 23, minute: 30)))
            let f = fixture(startDate: start)
            now = f.now
            rows.append(contentsOf: [f.marker, context(f)])
            for (row, original) in zip(f.records, windows(f, records: f.records)) {
                // A Wear OS BPM-providing watch without native IBI or HRV.
                var values = row.values
                values.removeValue(forKey: "sdnnMs")
                rows.append(HealthRecord(id: row.id, kind: row.kind, startMs: row.startMs, endMs: row.endMs,
                    values: values, source: "wear", quality: "measured"))
                var window = original
                window.stageModelVersion = CoreMLSleepStageV2.v4Label
                stages[row.id] = window
            }
        }
        let summary = HealthAnalytics.dashboard(records: rows, now: now, calendar: utc, profile: nil,
            scoreEligibleIDs: Set(rows.map(\.id))) { records, _ in records.compactMap { stages[$0.id] } }
        let day = try XCTUnwrap(summary.energyDays.last)
        XCTAssertNil(day.displayedScore)
        XCTAssertNil(day.result?.sleepingHRV)
        XCTAssertNil(day.result?.sleepingHR)
        XCTAssertEqual(day.overnightEstimate?.factorCount, 2)
        XCTAssertEqual(day.overnightEstimate?.includesHR, true)
        XCTAssertEqual(day.overnightEstimate?.includesHRV, false)
        XCTAssertEqual(day.overnightEstimate?.nights, 3)
    }

    func testPartialRecordingSignalsAreMeasuredPeerScopedAndNeverTrainAnyScore() throws {
        let f = fixture()
        let partial = try XCTUnwrap(dashboard(f, rows: f.records).energyDays.last)
        XCTAssertEqual(partial.recordedSignals?.windows, f.records.count)
        XCTAssertEqual(partial.recordedSignals?.medianWindowBPM, 99)
        XCTAssertNil(partial.overnightEstimate)
        XCTAssertNil(partial.displayedScore)
        XCTAssertEqual(partial.sleepNights, 0)
        let missingID = f.records[f.records.count / 2].id
        XCTAssertNil(dashboard(f, rows: f.records, ids: f.ids.subtracting([missingID])).energyDays.last?.recordedSignals)
        let row = f.records[0]
        let empty = HealthRecord(id: row.id, kind: row.kind, startMs: row.startMs, endMs: row.endMs,
            values: ["sessionMs": Double(f.marker.startMs), "accSamples": 0], source: "wear", quality: "unknown")
        let withGap = [empty] + Array(f.records.dropFirst())
        XCTAssertEqual(dashboard(f, rows: withGap).energyDays.last?.recordedSignals?.windows, f.records.count - 1)
        let duplicateSlot = HealthRecord(id: UUID().uuidString.lowercased(), kind: row.kind,
            startMs: row.startMs, endMs: row.endMs, values: row.values, source: row.source, quality: row.quality,
            payloadBase64: row.payloadBase64)
        XCTAssertNil(dashboard(f, rows: f.records + [duplicateSlot], ids: f.ids.union([duplicateSlot.id]))
            .energyDays.last?.recordedSignals)
    }

    func testLateOriginalCompletionRecalculatesRecoveredNightWithoutInventingBaseline() throws {
        let f = fixture()
        let original = context(f)
        let recovered = dashboard(f, rows: f.records, ids: Set(f.records.map(\.id)))
        XCTAssertEqual(recovered.nights.count, 1)
        XCTAssertEqual(recovered.latestNight?.scoreAssessment.completion, .recovered)
        XCTAssertEqual(recovered.energyDays.last?.availability, .missingCompletion)
        XCTAssertNil(recovered.latestNight?.sleepScore)
        XCTAssertNil(recovered.energyDays.last?.timeZoneIdentifier)
        XCTAssertEqual(recovered.energyDays.last?.sleepNights, 0)
        XCTAssertEqual(recovered.energyDays.last?.activityDays, 0)

        // A genuine legacy completion can establish sleep, but not its capture zone.
        let completed = dashboard(f)
        XCTAssertEqual(completed.nights.count, 1)
        XCTAssertEqual(completed.latestNight?.scoreAssessment.completion, .explicit)
        XCTAssertNotNil(completed.latestNight?.sleepScore)
        XCTAssertNil(completed.energyDays.last?.timeZoneIdentifier)
        XCTAssertEqual(completed.energyDays.last?.sleepNights, 0)
        XCTAssertNil(completed.energyDays.last?.displayedScore)

        let rows = f.rows + [original]
        // Even a plausible context cannot establish provenance merely by appearing.
        let unproven = dashboard(f, rows: rows, ids: f.ids)
        XCTAssertNil(unproven.latestNight?.sleepScore)
        XCTAssertNil(unproven.energyDays.last?.timeZoneIdentifier)
        XCTAssertEqual(unproven.energyDays.last?.sleepNights, 0)

        let verified = dashboard(f, rows: rows, ids: Set(rows.map(\.id)))
        let current = try XCTUnwrap(verified.energyDays.last)
        XCTAssertEqual(verified.nights.count, 1)
        XCTAssertEqual(verified.latestNight?.scoreAssessment.completion, .explicit)
        XCTAssertEqual(verified.latestNight?.sleepScore, completed.latestNight?.sleepScore)
        XCTAssertEqual(current.sleepSessionID, f.marker.id)
        XCTAssertEqual(current.timeZoneIdentifier, original.timeZoneIdentifier)
        XCTAssertEqual(current.sleepNights, 1)
        XCTAssertEqual(current.activityDays, 0)
        XCTAssertEqual(verified.baselineNights, 0) // No earlier nights have been observed.
        XCTAssertNil(current.displayedScore)
        XCTAssertTrue(verified.energyDays.allSatisfy { $0.displayedScore == nil })

        // Replaying physically identical synchronization records cannot create a
        // second night or inflate a confirmed history count.
        let replay = dashboard(f, rows: f.records + rows + [f.marker, original],
                               ids: Set(rows.map(\.id)))
        XCTAssertEqual(replay.nights.count, 1)
        XCTAssertEqual(replay.energyDays, verified.energyDays)
    }

    func testIncompleteObservationCannotBePromotedByContradictoryCompletion() throws {
        let f = fixture()
        let proof = observation(f)
        let recovered = prefixDashboard(f, proof: proof)
        XCTAssertNotNil(recovered.latestNight?.estimatedPrefixScore)
        XCTAssertNil(recovered.latestNight?.sleepScore)
        let rows = f.rows + [proof, context(f)]
        let conflict = dashboard(f, rows: rows, ids: Set(rows.map(\.id)))
        XCTAssertEqual(conflict.nights.count, 1)
        XCTAssertNil(conflict.latestNight?.estimatedPrefixScore)
        XCTAssertNil(conflict.latestNight?.sleepScore)
        XCTAssertNil(conflict.energyDays.last?.timeZoneIdentifier)
        XCTAssertEqual(conflict.energyDays.last?.sleepNights, 0)
        XCTAssertNil(conflict.energyDays.last?.displayedScore)
    }


    func testMissingOrDuplicateStageSlotsAndSparseIBIsFailTheirOwnCoverageGate() throws {
        let f = fixture(unknownSlot: 90)
        let unknown = dashboard(f)
        XCTAssertEqual(unknown.latestNight?.scoreAssessment.reason, .incompleteCoverage)
        XCTAssertNil(unknown.latestNight?.sleepScore)
        XCTAssertNil(unknown.energyScore?.sleepingHR)
        let complete = fixture()
        let duplicate = dashboard(complete, duplicateWindow: true)
        XCTAssertEqual(duplicate.latestNight?.scoreAssessment.reason, .incompleteCoverage)
        XCTAssertNil(duplicate.energyScore?.sleepingHRV)
        var missing = complete.records; missing.remove(at: 90)
        let transfer = dashboard(complete, rows: missing + [complete.marker])
        XCTAssertEqual(transfer.latestNight?.scoreAssessment.reason, .incompleteTransfer)
        XCTAssertNil(transfer.energyScore?.sleepingHR)

        // A stage model may have enough evidence to classify this epoch (six
        // actual beats), but that is far below cardiac time-coverage threshold.
        let sparse = fixture(sparseSlot: 90)
        let out = dashboard(sparse)
        XCTAssertNotNil(out.latestNight?.sleepScore)
        XCTAssertNil(out.energyScore?.sleepingHR)
        XCTAssertNil(out.energyScore?.sleepingHRV)
        XCTAssertNil(out.energyScore?.value)
    }

    func testDashboardHydratedUnmarkedIntervalsSeparateProvisionalEnergyFromFullScore() throws {
        var rows: [HealthRecord] = [], hydration: [Int64: SleepV2Hydration] = [:]
        let first = utc.date(from: DateComponents(year: 2026, month: 12, day: 24, hour: 23))!
        var last: Fixture?
        for offset in 0..<3 {
            let f = fixture(startDate: first.addingTimeInterval(Double(offset) * 86_400), count: 360)
            last = f; rows += f.records
            for (time, flag) in [(f.marker.startMs, 1.0), (f.marker.endMs, 0.0)] {
                rows.append(.init(id: UUID().uuidString.lowercased(), kind: "sleepState", startMs: time, endMs: time,
                    values: ["asleep": flag], source: "wear", quality: "unknown"))
            }
            hydration[f.marker.startMs] = .loaded
        }
        let lastNight = try XCTUnwrap(last)
        let scoreIDs = Set(rows.filter { $0.kind == "sleepEpoch" }.map(\.id)), grant = Set(rows.map(\.id))
        func dashboard(_ accepted: Set<String>, _ states: [Int64: SleepV2Hydration]) -> HealthDashboardSummary {
            HealthAnalytics.dashboard(records: rows, now: lastNight.now, calendar: utc, profile: profile,
                scoreEligibleIDs: scoreIDs, boundedObservationIDs: accepted, hydration: states,
                v2Inference: .init(run: { validated in
                    // Exercise production validation and stage postprocessing, but
                    // provide deterministic V4 prediction probabilities without a model file.
                    CoreMLSleepStageV2.inferPrimary(validated, predictV4: { features in
                        features.map { _ in [Float(0.01), 0.95, 0.02, 0.02] }
                    })
                }))
        }
        let ready = dashboard(grant, hydration)
        XCTAssertEqual(ready.latestNight?.scoreAssessment.reason, .missingCompletion)
        XCTAssertNil(ready.latestNight?.sleepScore)
        XCTAssertNil(ready.energyDays.last?.displayedScore)
        XCTAssertNotNil(ready.energyDays.last?.overnightEstimate?.observedCoveragePercent)
        XCTAssertNil(dashboard(grant.subtracting([rows.last!.id]), hydration).energyDays.last?.overnightEstimate)
        hydration[lastNight.marker.startMs] = .notAttempted
        XCTAssertNil(dashboard(grant, hydration).energyDays.last?.overnightEstimate)
    }

    func testLocalProofNotReboundByPeerChangeReplayOrReenable() throws {
        let f = fixture()
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName:name))
        defer { defaults.removePersistentDomain(forName: name) }

        // A pre-upgrade local record intentionally has no originating peer proof.
        let inbox = HealthInbox(root.appendingPathComponent("LoxisHealthRecords"),
                                consentDirectory: root.appendingPathComponent("LoxisHealthConsent"))
        _ = try inbox.commit(f.records[0])
        let a = UUID(), b = UUID()
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        func enable(_ peer: UUID, on phone: HealthPhoneSync) {
            phone.connected(peer)
            XCTAssertTrue(phone.setEnabled(true, expectedPeerId: peer.uuidString))
            XCTAssertTrue(phone.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        }
        func deliver(_ rows: [HealthRecord], peer: UUID, on phone: HealthPhoneSync) throws {
            for r in rows {
                let saved = expectation(description: "Durable negotiated sleep delivery")
                phone.receive(try HealthWire.records(r), from: peer, negotiatedSleep: true) { result in
                    XCTAssertEqual(result, .saved(r.id)); saved.fulfill()
                }
                wait(for: [saved], timeout: 5)
            }
        }
        enable(a, on: sync)
        let rows = [f.records[0], f.records[1], f.marker]
        let beforeAppend = sync.dashboardSnapshotVersion
        let beforeAppendPresentation = sync.dashboardPresentationRevision
        try deliver(rows, peer: a, on: sync)
        XCTAssertFalse(sync.isCurrentDashboardSnapshot(beforeAppend))
        XCTAssertEqual(sync.dashboardPresentationRevision, beforeAppendPresentation)
        XCTAssertEqual(sync.withCurrentDashboardPresentation(beforeAppend, revision: beforeAppendPresentation) { true }, true)
        let proof = Set([f.records[1].id, f.marker.id])
        XCTAssertEqual(try sync.dashboardSnapshot(now: f.now).scoreEligibleIDs, proof)
        let beforeProfile = sync.dashboardSnapshotVersion
        XCTAssertTrue(sync.isCurrentDashboardSnapshot(beforeProfile, requiresSleepFeatures: true))
        let beforeProfilePresentation = sync.dashboardPresentationRevision
        try sync.saveProfile(profile)
        XCTAssertNil(sync.withCurrentDashboardPresentation(beforeProfile, revision: beforeProfilePresentation) { true })
        XCTAssertNotEqual(sync.dashboardContentRevision, beforeProfile.content)
        XCTAssertNil(sync.withCurrentDashboardSnapshot(beforeProfile) { XCTFail("Stale snapshot published"); return true })
        XCTAssertEqual(try sync.dashboardSnapshot(now: f.now).profile, profile)

        let cold = HealthPhoneSync(defaults: defaults, root: root)
        cold.connected(a)
        XCTAssertEqual(try cold.dashboardSnapshot(now: f.now).scoreEligibleIDs, proof)
        let beforeRevoke = cold.dashboardSnapshotVersion
        XCTAssertTrue(cold.setSleepFeaturesEnabled(false, expectedPeerId: nil))
        let revoked = try cold.dashboardSnapshot(now: f.now)
        XCTAssertNil(cold.withCurrentDashboardSnapshot(beforeRevoke) { XCTFail("Revoked snapshot published"); return true })
        XCTAssertFalse(cold.isCurrentDashboardSnapshot(cold.dashboardSnapshotVersion, requiresSleepFeatures: true))
        XCTAssertTrue(revoked.scoreEligibleIDs.isEmpty)
        XCTAssertTrue(revoked.summaries.allSatisfy { !$0.isSleepFeature })
        XCTAssertTrue(revoked.analyticsRecords.allSatisfy { !$0.isSleepFeature })
        XCTAssertNil(revoked.profile)
        enable(b, on: cold)
        try deliver(rows, peer: b, on: cold)
        XCTAssertTrue(try cold.dashboardSnapshot(now: f.now).scoreEligibleIDs.isEmpty)
        try deliver([f.records[2]], peer: b, on: cold)
        XCTAssertEqual(try cold.dashboardSnapshot(now: f.now).scoreEligibleIDs, Set([f.records[2].id]))
        let beforeDelete = cold.dashboardSnapshotVersion
        let beforeDeletePresentation = cold.dashboardPresentationRevision
        try cold.deleteRecord(id: f.records[2].id)
        XCTAssertNil(cold.withCurrentDashboardPresentation(beforeDelete, revision: beforeDeletePresentation) { true })
        XCTAssertNil(cold.withCurrentDashboardSnapshot(beforeDelete) { XCTFail("Deleted rows exported"); return true })
        let beforePrune = cold.dashboardSnapshotVersion
        XCTAssertGreaterThan(cold.pruneExpired(now: f.now.addingTimeInterval(36 * 86_400)), 0)
        XCTAssertFalse(cold.isCurrentDashboardSnapshot(beforePrune))
        XCTAssertTrue(cold.setEnabled(false))
        XCTAssertNil(cold.withCurrentDashboardSnapshot(cold.dashboardSnapshotVersion, requiresWatchSync: true) {
            XCTFail("Automatic export after sync revoke")
            return true
        })
    }

    private func temperature(at: Int64, end: Int64? = nil, skin: Double = 34, count: Double = 2,
                             extras: [String: Double] = [:], source: String = "samsung",
                             quality: String = "measured", payload: String? = nil) -> HealthRecord {
        let values = ["skinTempCelsius": skin, "sampleCount": count, "ambientSampleCount": 0]
            .merging(extras) { _, replacement in replacement }
        return HealthRecord(id: UUID().uuidString.lowercased(), kind: "overnightTemperature",
            startMs: at, endMs: end ?? at, values: values, source: source, quality: quality, payloadBase64: payload)
    }

    func testOvernightTemperatureWireContractAndContradictoryMinutes() throws {
        let point = temperature(at: 60_000)
        let both = temperature(at: 120_000, end: 179_999,
                               extras: ["ambientSampleCount": 2, "ambientTempCelsius": -1_000_000])
        for row in [point, both, temperature(at: 9_007_199_254_740_991, skin: 45, count: 4096)] {
            XCTAssertEqual(try HealthWire.decodeRecords(HealthWire.records(row)), [row])
            XCTAssertTrue(HealthExportPlan.samples(row).isEmpty)
        }
        let invalid = [
            temperature(at: -1), temperature(at: 60_000, end: 59_999), temperature(at: 119_999, end: 120_000),
            temperature(at: 9_007_199_254_740_992), temperature(at: 0, skin: 9.99), temperature(at: 0, skin: 45.01),
            temperature(at: 0, skin: .nan), temperature(at: 0, count: 1.5), temperature(at: 0, count: 4097),
            temperature(at: 0, extras: ["ambientSampleCount": 3]),
            temperature(at: 0, extras: ["ambientSampleCount": 0.5, "ambientTempCelsius": 20]),
            temperature(at: 0, extras: ["ambientSampleCount": 1]),
            temperature(at: 0, extras: ["ambientSampleCount": 1, "ambientTempCelsius": 1_000_001]),
            temperature(at: 0, extras: ["ambientTempCelsius": 0]), temperature(at: 0, extras: ["providerStatus": 0]),
            temperature(at: 0, extras: ["extra": 0]), temperature(at: 0, source: "wear"),
            temperature(at: 0, quality: "estimated"), temperature(at: 0, payload: "AAAA")
        ]
        for row in invalid { XCTAssertThrowsError(try row.validate(), "\(row)") }
        let contradiction = temperature(at: point.startMs, skin: 35)
        XCTAssertTrue(HealthAnalytics.temperatureIndex(records: [point, contradiction],
            scoreEligibleIDs: [point.id, contradiction.id]).isEmpty)
        XCTAssertEqual(HealthAnalytics.temperatureIndex(records: [point, contradiction],
            scoreEligibleIDs: [point.id])[1], point)
    }

    /// Runs the same explicit-completion/provenance adapter as the dashboard.
    /// Stage output is injected to exercise export without loading Core ML.
    private func shortcutV4Dashboard(_ f: Fixture, rows: [HealthRecord]? = nil, ids: Set<String>? = nil,
                                     label: String = SleepVariant.m2.modelLabel,
                                     unreadableHeaders: Int = 0,
                                     transform: @escaping ([HealthSleepStageWindow]) -> [HealthSleepStageWindow] = { $0 }) -> HealthDashboardSummary {
        HealthAnalytics.dashboard(records: rows ?? f.rows, now: f.now, calendar: utc,
            allowMarkerlessRecovery: false, profile: profile, scoreEligibleIDs: ids ?? f.ids,
            unreadableHeaderCount: unreadableHeaders) { capture, _ in
                transform(self.windows(f, records: capture).map { window in
                    var labelled = window
                    labelled.stageModelVersion = label
                    return labelled
                })
            }
    }


    private func shortcutSleepIntervals(_ f: Fixture, dashboard: HealthDashboardSummary,
                                        records: [HealthRecord]? = nil,
                                        eligibleIDs: Set<String>? = nil) -> [HealthShortcutsSleepInterval] {
        dashboard.nights.flatMap { night in
            HealthShortcutsSleepExportPlan.intervals(assessment: night.scoreAssessment, windows: night.stageWindows,
                records: records ?? f.rows, eligibleIDs: eligibleIDs ?? f.ids, now: f.now)
        }
    }

    func testShortcutSleepCoalescesCompleteProvenV4StagesWithoutDetailedLabels() throws {
        let f = fixture(internalWake: 50..<54)
        let dashboard = shortcutV4Dashboard(f)
        let night = try XCTUnwrap(dashboard.latestNight)
        XCTAssertEqual(night.scoreAssessment.completion, .explicit)
        XCTAssertNotNil(night.sleepScore)
        XCTAssertEqual(night.scoreAssessment.observedEpochs, 160)
        XCTAssertEqual(night.scoreAssessment.expectedEpochs, 160)
        XCTAssertEqual(night.stageWindows.count, 160)
        let intervals = shortcutSleepIntervals(f, dashboard: dashboard)
        XCTAssertEqual(intervals.map(\.sleepValue), [.awake, .asleep, .awake, .asleep, .awake])
        let at = Date(timeIntervalSince1970: Double(f.marker.startMs) / 1000)
        let boundaries = [0, 10, 50, 54, 150, 160].map { at.addingTimeInterval(Double($0) * 30) }
        XCTAssertEqual(intervals.map(\.startDate), Array(boundaries.dropLast()))
        XCTAssertEqual(intervals.map(\.endDate), Array(boundaries.dropFirst()))
        XCTAssertEqual(intervals.map(\.sleepValue.rawValue), ["Awake", "Asleep", "Awake", "Asleep", "Awake"])
        XCTAssertEqual(Set(intervals.map(\.sessionKey)).count, 1)
        XCTAssertEqual(Set(intervals.map(\.id)).count, 5)
        XCTAssertTrue(intervals.allSatisfy { $0.id.utf8.count == 64 && $0.sessionKey.utf8.count == 64 })
        // Reverse input order: neither logical chronology nor identifiers change.
        let reversed = HealthShortcutsSleepExportPlan.intervals(assessment: night.scoreAssessment,
            windows: Array(night.stageWindows.reversed()), records: Array(f.rows.reversed()), eligibleIDs: f.ids, now: f.now)
        XCTAssertEqual(reversed.map(\.id), intervals.map(\.id))
        XCTAssertEqual(reversed.map(\.sessionKey), intervals.map(\.sessionKey))
        // This opt-in Shortcut does not enable direct HealthKit export of experimental stages.
        XCTAssertTrue(HealthSleepExportPlan.samples(night.stageWindows, includeSleepStages: true, now: f.now).isEmpty)
    }

    func testShortcutSleepExcludesUnobservedFractionalBedLeadIn() throws {
        let f = fixture(bedOffsetMs: 1000)
        let dashboard = shortcutV4Dashboard(f)
        let night = try XCTUnwrap(dashboard.latestNight)
        XCTAssertNotNil(night.sleepScore)
        let intervals = shortcutSleepIntervals(f, dashboard: dashboard)
        let gridStart = Date(timeIntervalSince1970: Double(f.marker.startMs + 30_000) / 1000)
        XCTAssertEqual(intervals.first?.startDate, gridStart)
        XCTAssertEqual(intervals.last?.endDate, Date(timeIntervalSince1970: Double(f.marker.endMs) / 1000))
        XCTAssertEqual(intervals.map(\.sleepValue), [.awake, .asleep, .awake])
    }

    func testShortcutSleepRequiresActualExplicitCompleteAuthoritativeAssessment() throws {
        let complete = fixture()
        // Baseline proves the same fixture would normally export.
        XCTAssertFalse(shortcutSleepIntervals(complete, dashboard: shortcutV4Dashboard(complete)).isEmpty)
        let missing = complete.rows.filter { $0.id != complete.records[60].id }
        let noMarker = complete.records
        let noProvenance = complete.ids.subtracting([complete.marker.id])
        let missingEpochProvenance = complete.ids.subtracting([complete.records[60].id])
        let noBed = fixture(bedOffsetMs: nil)
        let unknown = fixture(unknownSlot: 60)
        let entirelyAwake = fixture(firstSleepSlot: 160)
        for (f, dashboard) in [
            (complete, shortcutV4Dashboard(complete, rows: missing)),
            (complete, shortcutV4Dashboard(complete, rows: noMarker)),
            (complete, shortcutV4Dashboard(complete, ids: noProvenance)),
            (complete, shortcutV4Dashboard(complete, ids: missingEpochProvenance)),
            (complete, shortcutV4Dashboard(complete, unreadableHeaders: 1)),
            (complete, shortcutV4Dashboard(complete, label: CoreMLSleepStageV2.v2Label)),
            (noBed, shortcutV4Dashboard(noBed)),
            (unknown, shortcutV4Dashboard(unknown)),
            (entirelyAwake, shortcutV4Dashboard(entirelyAwake))
        ] {
            XCTAssertTrue(shortcutSleepIntervals(f, dashboard: dashboard).isEmpty,
                          "Refuse unproven or unsupported assessment: \(String(describing: dashboard.latestNight?.scoreAssessment.reason))")
        }
        // A valid model score for another session cannot bless a standalone external Apple record.
        let external = try AppleHealthImportSchema.record(.init(kind: "sleepStage", sourceBundle: "org.example.sleep",
            startMs: complete.marker.startMs, endMs: complete.marker.endMs, value: 2, unit: "stage", uuid: UUID().uuidString),
            allowed: ["org.example.sleep"])
        let externalOnly = HealthAnalytics.dashboard(records: [external], now: complete.now, calendar: utc, scoreEligibleIDs: [external.id])
        XCTAssertTrue(shortcutSleepIntervals(complete, dashboard: externalOnly, records: [external], eligibleIDs: [external.id]).isEmpty)
    }

    func testShortcutSleepRechecksEvidenceInsteadOfTrustingAClaimedCompleteScore() throws {
        let f = fixture()
        let night = try XCTUnwrap(shortcutV4Dashboard(f).latestNight)
        let original = night.stageWindows
        let at = original[25]
        func plan(_ windows: [HealthSleepStageWindow] = [], records: [HealthRecord]? = nil,
                  eligibleIDs: Set<String>? = nil, now: Date? = nil) -> [HealthShortcutsSleepInterval] {
            HealthShortcutsSleepExportPlan.intervals(assessment: night.scoreAssessment,
                windows: windows.isEmpty ? original : windows, records: records ?? f.rows,
                eligibleIDs: eligibleIDs ?? f.ids, now: now ?? f.now)
        }
        XCTAssertFalse(plan().isEmpty)
        XCTAssertTrue(plan(records: f.rows.filter { $0.id != f.marker.id }).isEmpty)
        XCTAssertTrue(plan(records: f.rows.filter { $0.id != at.recordID }).isEmpty)
        XCTAssertTrue(plan(records: f.rows + [f.records[25]]).isEmpty, "Duplicate raw capture cannot certify another epoch")
        XCTAssertTrue(plan(eligibleIDs: f.ids.subtracting([at.recordID])).isEmpty)
        XCTAssertTrue(plan(eligibleIDs: f.ids.subtracting([f.marker.id])).isEmpty)
        XCTAssertTrue(plan(now: at.start).isEmpty)

        var gap = original
        gap.remove(at: 25)
        XCTAssertTrue(plan(gap).isEmpty)
        XCTAssertTrue(plan(original + [at]).isEmpty, "Overlapping duplicate stage windows fail closed")
        var shifted = original
        shifted[25] = .init(recordID: at.recordID, start: at.start.addingTimeInterval(1), end: at.end.addingTimeInterval(1),
                            stage: at.stage, isV2: true, stageModelVersion: at.stageModelVersion)
        XCTAssertTrue(plan(shifted).isEmpty)
        var unknown = original
        unknown[25] = .init(recordID: at.recordID, start: at.start, end: at.end, stage: .unknown,
                            isV2: true, stageModelVersion: at.stageModelVersion)
        XCTAssertTrue(plan(unknown).isEmpty)
        var mixed = original
        mixed[25].stageModelVersion = SleepVariant.m3.modelLabel
        XCTAssertTrue(plan(mixed).isEmpty)
        var untrusted = f.rows
        let rowIndex = try XCTUnwrap(untrusted.firstIndex(where: { $0.id == at.recordID }))
        let row = untrusted[rowIndex]
        untrusted[rowIndex] = .init(id: row.id, kind: row.kind, startMs: row.startMs, endMs: row.endMs,
                                    values: row.values, source: "googleHealth", quality: row.quality,
                                    payloadBase64: row.payloadBase64)
        XCTAssertTrue(plan(records: untrusted).isEmpty)
    }

    func testShortcutSleepPendingAckRetryResetAndStaleReceipts() throws {
        let f = fixture(internalWake: 50..<54)
        let intervals = shortcutSleepIntervals(f, dashboard: shortcutV4Dashboard(f))
        XCTAssertEqual(intervals.count, 5)
        let suite = "ShortcutSleepAck.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let version = HealthDashboardSnapshotVersion(authorization: UUID(), content: UUID())
        let next = HealthDashboardSnapshotVersion(authorization: version.authorization, content: UUID())
        let differentPeer = HealthDashboardSnapshotVersion(authorization: UUID(), content: version.content)
        let pending = try HealthShortcutsSleepExportLedger.pending(intervals, version: version, defaults: defaults)
        XCTAssertEqual(pending.map(\.interval.id), intervals.map(\.id))
        XCTAssertEqual(try HealthShortcutsSleepExportLedger.pending(intervals, version: version, defaults: defaults).map(\.interval.id),
                       intervals.map(\.id), "Preparation is not an acknowledgement")
        let one = try XCTUnwrap(pending.first)
        let two = try XCTUnwrap(pending.dropFirst().first)
        XCTAssertTrue((defaults.persistentDomain(forName: suite) ?? [:]).isEmpty,
                      "Reading pending intervals must not create a persisted ledger")
        let forged = (one.receipt.first == "0" ? "1" : "0") + String(one.receipt.dropFirst())
        XCTAssertThrowsError(try HealthShortcutsSleepExportLedger.acknowledge(forged, version: version, defaults: defaults))
        XCTAssertThrowsError(try HealthShortcutsSleepExportLedger.acknowledge(one.receipt, version: differentPeer, defaults: defaults))
        XCTAssertThrowsError(try HealthShortcutsSleepExportLedger.acknowledge(one.receipt + "x", version: version, defaults: defaults))
        XCTAssertTrue(try HealthShortcutsSleepExportLedger.acknowledge(two.receipt, version: version, defaults: defaults))
        XCTAssertFalse(try HealthShortcutsSleepExportLedger.acknowledge(two.receipt, version: version, defaults: defaults))
        // Apple has already logged this interval; a concurrent heart-rate or
        // steps publication must not force us to log it again.
        XCTAssertTrue(try HealthShortcutsSleepExportLedger.acknowledge(one.receipt, version: next, defaults: defaults))
        XCTAssertFalse(try HealthShortcutsSleepExportLedger.acknowledge(one.receipt, version: next, defaults: defaults))
        let remaining = try HealthShortcutsSleepExportLedger.pending(intervals, version: next, defaults: defaults)
        XCTAssertEqual(remaining.map(\.interval.id), Array(intervals.dropFirst(2)).map(\.id))
        for interval in remaining {
            XCTAssertTrue(try HealthShortcutsSleepExportLedger.acknowledge(interval.receipt, version: next, defaults: defaults))
        }
        XCTAssertTrue(try HealthShortcutsSleepExportLedger.pending(intervals, version: next, defaults: defaults).isEmpty)
        let oldReceipt = try XCTUnwrap(remaining.first?.receipt)
        try HealthShortcutsSleepExportLedger.reset(defaults: defaults)
        XCTAssertThrowsError(try HealthShortcutsSleepExportLedger.acknowledge(oldReceipt, version: next, defaults: defaults))
        XCTAssertEqual(try HealthShortcutsSleepExportLedger.pending(intervals, version: next, defaults: defaults).map(\.interval.id),
                       intervals.map(\.id))
    }

    func testShortcutSleepPhoneGateAllowsContentOnlyAckButRevokesConsentAndPeerChanges() throws {
        let f = fixture()
        let intervals = shortcutSleepIntervals(f, dashboard: shortcutV4Dashboard(f))
        XCTAssertFalse(intervals.isEmpty)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let suite = "ShortcutSleepPhoneGate.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer {
            defaults.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: root)
        }
        let phone = HealthPhoneSync(defaults: defaults, root: root)
        let peer = UUID()
        XCTAssertNil(phone.pendingSleepShortcutIntervals(intervals, version: phone.dashboardSnapshotVersion))
        phone.connected(peer)
        XCTAssertTrue(phone.setEnabled(true, expectedPeerId: peer.uuidString))
        XCTAssertNil(phone.pendingSleepShortcutIntervals(intervals, version: phone.dashboardSnapshotVersion))
        XCTAssertTrue(phone.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))

        let before = phone.dashboardSnapshotVersion
        let returned = try XCTUnwrap(phone.pendingSleepShortcutIntervals(intervals, version: before)).get()
        let first = try XCTUnwrap(returned.first)
        // Reproduce a real unrelated durable Wear publication while the
        // Shortcut is logging the already prepared sleep interval.
        let stamp = Int64(Date().addingTimeInterval(-20).timeIntervalSince1970 * 1000)
        let heartRate = HealthRecord(id: UUID().uuidString.lowercased(), kind: "heartRate",
            startMs: stamp, endMs: stamp, values: ["bpm": 71], source: "wear", quality: "measured")
        let saved = expectation(description: "publish unrelated heart rate while Shortcut awaits ack")
        phone.receive(try HealthWire.records(heartRate), from: peer) { outcome in
            XCTAssertEqual(outcome, .saved(heartRate.id))
            saved.fulfill()
        }
        wait(for: [saved], timeout: 5)
        XCTAssertEqual(try phone.record(id: heartRate.id), heartRate)
        let after = phone.dashboardSnapshotVersion
        XCTAssertEqual(after.authorization, before.authorization)
        XCTAssertNotEqual(after.content, before.content)
        XCTAssertNil(phone.pendingSleepShortcutIntervals(intervals, version: before), "Fresh disclosures need current content")
        XCTAssertTrue(try XCTUnwrap(phone.acknowledgeSleepShortcutInterval(first.receipt, version: before)).get())
        XCTAssertFalse(try XCTUnwrap(phone.acknowledgeSleepShortcutInterval(first.receipt, version: after)).get())
        let remaining = try XCTUnwrap(phone.pendingSleepShortcutIntervals(intervals, version: after)).get()
        XCTAssertEqual(remaining.map(\.interval.id), Array(intervals.dropFirst()).map(\.id))
        let second = try XCTUnwrap(remaining.first)

        // Consent revocation must block disclosure and acknowledgement, even
        // if the caller obtains the new/current version.
        XCTAssertTrue(phone.setSleepFeaturesEnabled(false, expectedPeerId: nil))
        let revoked = phone.dashboardSnapshotVersion
        XCTAssertNil(phone.pendingSleepShortcutIntervals(intervals, version: revoked))
        XCTAssertNil(phone.acknowledgeSleepShortcutInterval(second.receipt, version: revoked))
        XCTAssertTrue(phone.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        let renewed = phone.dashboardSnapshotVersion
        XCTAssertNotEqual(renewed.authorization, after.authorization)
        XCTAssertThrowsError(try XCTUnwrap(phone.acknowledgeSleepShortcutInterval(second.receipt, version: renewed)).get())
        let reissued = try XCTUnwrap(phone.pendingSleepShortcutIntervals(intervals, version: renewed)).get()
        XCTAssertEqual(reissued.map(\.interval.id), remaining.map(\.interval.id))
        let lockedReceipt = try XCTUnwrap(reissued.first?.receipt)

        phone.refreshPin(available: false)
        XCTAssertNil(phone.pendingSleepShortcutIntervals(intervals, version: phone.dashboardSnapshotVersion))
        XCTAssertNil(phone.acknowledgeSleepShortcutInterval(lockedReceipt, version: phone.dashboardSnapshotVersion))
        phone.refreshPin(available: true)
        let unlocked = phone.dashboardSnapshotVersion
        XCTAssertNotEqual(unlocked.authorization, renewed.authorization)
        XCTAssertThrowsError(try XCTUnwrap(phone.acknowledgeSleepShortcutInterval(lockedReceipt, version: unlocked)).get())
        let restored = try XCTUnwrap(phone.pendingSleepShortcutIntervals(intervals, version: unlocked)).get()
        XCTAssertEqual(restored.map(\.interval.id), remaining.map(\.interval.id))
        let peerReceipt = try XCTUnwrap(restored.first?.receipt)

        phone.connected(UUID())
        XCTAssertFalse(phone.hasSleepShortcutAuthority)
        XCTAssertNil(phone.pendingSleepShortcutIntervals(intervals, version: phone.dashboardSnapshotVersion))
        XCTAssertNil(phone.acknowledgeSleepShortcutInterval(peerReceipt, version: phone.dashboardSnapshotVersion))
    }

    func testShortcutSleepChangedStagingCannotSilentlyDuplicateAcknowledgedSession() throws {
        let f = fixture()
        let original = shortcutSleepIntervals(f, dashboard: shortcutV4Dashboard(f))
        let changedDashboard = shortcutV4Dashboard(f, transform: { windows in
            windows.map { w in
                guard w.start == Date(timeIntervalSince1970: Double(f.records[10].startMs) / 1000) else { return w }
                return .init(recordID: w.recordID, start: w.start, end: w.end, stage: .awake,
                             isV2: w.isV2, stageModelVersion: w.stageModelVersion)
            }
        })
        let changed = shortcutSleepIntervals(f, dashboard: changedDashboard)
        XCTAssertFalse(original.isEmpty)
        XCTAssertFalse(changed.isEmpty)
        XCTAssertEqual(original.first?.sessionKey, changed.first?.sessionKey)
        XCTAssertNotEqual(original.map(\.id), changed.map(\.id))
        let suite = "ShortcutSleepChangedPlan.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let version = HealthDashboardSnapshotVersion(authorization: UUID(), content: UUID())
        let first = try XCTUnwrap(HealthShortcutsSleepExportLedger.pending(original, version: version, defaults: defaults).first)
        let competing = try XCTUnwrap(HealthShortcutsSleepExportLedger.pending(changed, version: version, defaults: defaults).first)
        XCTAssertTrue(try HealthShortcutsSleepExportLedger.acknowledge(first.receipt, version: version, defaults: defaults))
        XCTAssertThrowsError(try HealthShortcutsSleepExportLedger.pending(changed, version: version, defaults: defaults))
        XCTAssertThrowsError(try HealthShortcutsSleepExportLedger.acknowledge(competing.receipt, version: version, defaults: defaults))
        XCTAssertEqual(try HealthShortcutsSleepExportLedger.pending(original, version: version, defaults: defaults).map(\.interval.id),
                       Array(original.dropFirst()).map(\.id))
    }

    func testDashboardPublishesV4UniversalAndNeverInventsIBI() throws {
        let f = fixture()
        let temp = temperature(at: f.records[10].startMs, end: f.records[11].startMs)
        let pulseOnly = f.records.map(\.withoutPayload)
        for (capture, temperatures, hasIBI) in [
            (f.records, [temp], true), (f.records, [], true), (pulseOnly, [], false)
        ] {
            let summary = HealthAnalytics.dashboard(records: capture + [f.marker] + temperatures,
                now: f.now, calendar: utc, profile: profile, scoreEligibleIDs: f.ids.union(temperatures.map(\.id)),
                v2Inference: .init(run: { validation in
                    CoreMLSleepStageV2.inferPrimary(validation, predictV4: { inputs in
                        inputs.indices.map { i in
                            switch f.stages[i] {
                            case .awake: return [1,0,0,0]
                            case .light: return [0,1,0,0]
                            case .deep: return [0,0,1,0]
                            case .rem: return [0,0,0,1]
                            case .unknown: return [0,1,0,0]
                            }
                        }
                    })
                }))
            XCTAssertEqual(summary.latestNight?.scoreAssessment.stageModelVersion, CoreMLSleepStageV2.v4Label)
            XCTAssertNotNil(summary.latestNight?.sleepScore)
            if !hasIBI {
                XCTAssertNil(summary.energyScore?.sleepingHR)
                XCTAssertNil(summary.energyScore?.sleepingHRV)
            }
        }
    }

    func testEnergyTemperatureWeightedNightAndSevenVerifiedPriorNights() throws {
        let f = fixture()
        let date = Date(timeIntervalSince1970: Double(f.marker.startMs) / 1000)
        let nights = (1...7).map { days in
            fixture(startDate: utc.date(byAdding: .day, value: -days, to: date))
        }
        func readings(_ night: Fixture, skin: Double, target: Bool = false) -> [HealthRecord] {
            stride(from: 10, to: 150, by: 2).map { slot in
                let at = night.records[slot].startMs
                return temperature(at: at, end: at + 59_999, skin: target && slot == 10 ? 38 : skin,
                                   count: target && slot == 10 ? 3 : 1)
            }
        }
        let target = readings(f, skin: 34, target: true)
        let prior = nights.enumerated().flatMap { readings($0.element, skin: 31 + Double($0.offset)) }
        let rows = (nights + [f]).flatMap(\.rows) + target + prior
        let ids = Set(rows.map(\.id))
        let stageForID = Dictionary(uniqueKeysWithValues: (nights + [f]).flatMap { night in
            self.windows(night, records: night.records).map { ($0.recordID, $0) }
        })
        func evaluate(_ eligible: Set<String>) -> EnergyScoreResult? {
            HealthAnalytics.dashboard(records: rows, now: f.now, calendar: utc, profile: profile,
                                      scoreEligibleIDs: eligible) { epochs, _ in
                epochs.compactMap { stageForID[$0.id] }
            }.energyScore
        }
        let full = try XCTUnwrap(evaluate(ids))
        // The dashboard's temperature chart uses genuine minute medians from the exact selected
        // episode (not the sample-weighted Energy input or same-day daytime/adjacent measurements).
        func trend(_ eligible: Set<String>) -> [HealthTrendObservation] {
            let dashboard = HealthAnalytics.dashboard(records: rows, now: f.now, calendar: utc, profile: profile,
                scoreEligibleIDs: eligible, trendWeekTemperature: true) { epochs, _ in
                epochs.compactMap { stageForID[$0.id] }
            }
            return HealthTrendSeries.observations(records: [], nights: dashboard.nights, energy: [],
                metric: .temp, now: f.now, calendar: utc)
        }
        let observed = trend(ids)
        XCTAssertEqual(observed.count, 1)
        XCTAssertEqual(observed.first?.source, "samsung")
        XCTAssertEqual(observed.first?.value, 0) // 34 median - 34 personal baseline, not synthetic missing=zero
        XCTAssertTrue(trend(ids.subtracting([target[0].id])).isEmpty)
        XCTAssertTrue(trend(ids.subtracting([prior[0].id])).isEmpty)
        let thermal = try XCTUnwrap(full.temperature)
        XCTAssertEqual(thermal.ratio, ((3 * 38 + 69 * 34) / 72.0) / 34, accuracy: 0.000001)
        XCTAssertTrue(full.evidence.contains {
            $0.adapterVersion == "Loxis-night-wrist-temperature-v1" && $0.sessionID == f.marker.id &&
                $0.observed == 7 && $0.expected == 7 && $0.isComplete(in: utc.timeZone)
        })
        XCTAssertNil(evaluate(ids.subtracting([target[0].id]))?.temperature)
        XCTAssertNil(evaluate(ids.subtracting([prior[0].id]))?.temperature)
    }
}
