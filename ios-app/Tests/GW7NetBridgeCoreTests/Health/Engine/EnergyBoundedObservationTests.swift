import Foundation
import XCTest
@testable import WearProxy

final class EnergyBoundedObservationTests: XCTestCase {
    private let start: Int64 = 1_750_000_020_000
    private func event(_ at: Int64, _ flag: Double) -> HealthRecord {
        .init(id: UUID().uuidString.lowercased(), kind: "sleepState", startMs: at, endMs: at,
              values: ["asleep": flag], source: "wear", quality: "unknown")
    }
    private func capture(day: Int = 0, wake: Bool = true, wrongGrant: Bool = false,
                         missingMotion: Range<Int> = 0..<0, directHR: Bool = true,
                         badModel: Bool = false, duplicate: Bool = false, corrupt: Bool = false,
                         manual: Bool = false, measuredIBI: Bool = false, singleManualOffset: Int64? = nil) -> EnergyBoundedObservation? {
        let begin = start + Int64(day) * 86_400_000, end = begin + 300 * 30_000
        var rows = [HealthRecord](), windows = [HealthSleepStageWindow]()
        for i in 0..<300 {
            let at = begin + Int64(i) * 30_000
            var values = ["sessionMs": Double(begin), "accSamples": 710.0, "motionVariance": 0.2,
                          "hrMedianBpm": 60.0, "hrBins": 5.0]
            if missingMotion.contains(i) { values["accSamples"] = 0; values["motionVariance"] = nil }
            if !directHR { values["hrBins"] = nil }
            if corrupt && i == 22 { values["sessionMs"] = Double(begin) + 30_000 }
            let epoch = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepEpoch", startMs: at, endMs: at + 30_000,
                                     values: values, source: "wear", quality: "measured",
                                     payloadBase64: measuredIBI ? Data([UInt8](arrayLiteral:
                                        232,3,232,3,208,7,232,3,184,11,232,3,160,15,232,3,
                                        136,19,232,3,112,23,232,3)).base64EncodedString() : nil)
            rows.append(epoch)
            windows.append(.init(recordID: epoch.id, start: Date(timeIntervalSince1970: Double(at) / 1000),
                                 end: Date(timeIntervalSince1970: Double(at + 30_000) / 1000),
                                 stage: .light, isV2: true, stageModelVersion: badModel && i == 42 ? "unknown" : CoreMLSleepStageV2.v4Label))
        }
        var signals = manual ? [] : [event(begin, 1)]
        if let offset = singleManualOffset { signals.append(event(begin + offset, 1)) }
        if !manual && wake { signals.append(event(end, 0)) }
        if duplicate { signals.append(event(begin + 30_000, 1)) }
        let stop = manual ? end + 64_000 : end
        let proof: [HealthRecord] = manual ? [.init(id: UUID().uuidString.lowercased(), kind: "sleepObservationV1",
            startMs: begin, endMs: end, values: [
                "version":1,"incomplete":1,"reason":1,"profile":0,"sessionMs":Double(begin),"preEpochs":0,
                "bedMs":Double(begin),"wakeMs":Double(stop),"wakeSource":1,"actualStopMs":Double(stop),
                "prefixEndMs":Double(end),"committedEpochs":300,"expectedEndMs":Double(stop / 30_000 * 30_000)
            ],source:"wear",quality:"unknown")] : []
        var ids = Set((rows + signals + proof).map(\.id))
        if wrongGrant { ids.remove(rows[8].id) }
        let session = SleepSessionPartition.Session(startMs: begin, endMs: stop, epochs: rows,
            markers: [], context: nil, role: .legacy, isAmbiguous: false)
        return EnergyBoundedObservation.capture(session: session, proofs: proof,
                                               boundaries: signals, grantIDs: ids, stages: windows)
    }

    func testUnmarkedBoundedNightRequiresComparableHistoryAndNeverProducesFullScore() throws {
        let samples = try (0..<3).map { try XCTUnwrap(capture(day: $0)) }
        XCTAssertNil(samples[2].estimate(previousNewestFirst: [samples[1]]))
        let estimate = try XCTUnwrap(samples[2].estimate(previousNewestFirst: [samples[1], samples[0]]))
        XCTAssertEqual(estimate.observedCoveragePercent, 100)
        XCTAssertEqual(estimate.nights, 3)
        XCTAssertTrue(estimate.includesHR); XCTAssertFalse(estimate.includesHRV)
        let nights = samples.map { EnergyDashboardAdapter.Night(end: Date(timeIntervalSince1970: Double($0.endMs) / 1000),
            zone: nil, sessionID: nil, evidence: nil, ambiguous: false, missingCompletion: true, boundedObservation: $0) }
        var cal = Calendar(identifier: .gregorian); cal.timeZone = TimeZone(secondsFromGMT: 0)!
        let days = EnergyDashboardAdapter.days(now: nights.last!.end, viewerCalendar: cal, profile: nil,
            nights: nights, activities: []) { _,_,_ in nil }
        let last = try XCTUnwrap(days.last)
        XCTAssertNil(last.displayedScore); XCTAssertNil(last.result?.value); XCTAssertNil(last.delta)
        XCTAssertEqual(last.sleepNights, 0); XCTAssertEqual(last.availability, .missingCompletion)
        XCTAssertEqual(last.overnightEstimate, estimate)
    }

    func testDifferentOrUnknownCaptureZonesDoNotTrainKnownTarget() throws {
        let obs = try (0...2).map { try XCTUnwrap(capture(day: $0)) }
        let utc = TimeZone(secondsFromGMT: 0)!
        var cal = Calendar(identifier: .gregorian); cal.timeZone = utc
        for other in [TimeZone(identifier: "Europe/Kyiv"), nil] {
            let nights = obs.enumerated().map { i, s in EnergyDashboardAdapter.Night(
                end: Date(timeIntervalSince1970: Double(s.endMs) / 1000),
                zone: i == 1 ? other : utc, sessionID: nil, evidence: nil, ambiguous: false,
                missingCompletion: true, boundedObservation: s) }
            XCTAssertNil(EnergyDashboardAdapter.days(now: nights[2].end, viewerCalendar: cal, profile: nil,
                nights: nights, activities: []) { _,_,_ in nil }.last?.overnightEstimate)
        }
    }

    func testUnknownEndUnsupportedCapabilityCorruptionAndDifferentGrantFailClosed() {
        XCTAssertNil(capture(wake: false)); XCTAssertNil(capture(wrongGrant: true))
        XCTAssertNil(capture(duplicate: true)); XCTAssertNil(capture(corrupt: true))
        XCTAssertNil(capture(directHR: false)); XCTAssertNil(capture(badModel: true))
    }

    func testActualBeatIntervalsCanReplaceBPMButCannotTrainAnotherRoute() throws {
        let old = try XCTUnwrap(capture(directHR: false, measuredIBI: true))
        let mid = try XCTUnwrap(capture(day: 1, directHR: false, measuredIBI: true))
        let target = try XCTUnwrap(capture(day: 2, directHR: false, measuredIBI: true))
        XCTAssertEqual(target.cardiac, .measuredBeatIntervals)
        XCTAssertEqual(target.medianBPM, 60)
        XCTAssertNotNil(target.estimate(previousNewestFirst: [mid, old]))
        let different = try XCTUnwrap(capture(day: 2))
        XCTAssertNil(different.estimate(previousNewestFirst: [mid, old]))
    }

    func testCoverageIncludesInteriorAndTerminalHolesWithoutFilling() throws {
        XCTAssertNil(capture(missingMotion: 100..<111))
        XCTAssertNil(capture(missingMotion: 289..<300))
        let bounded = try XCTUnwrap(capture(missingMotion: 100..<109))
        XCTAssertEqual(bounded.coveredPercent, 97)
        XCTAssertEqual(bounded.stagedSleepMinutes, 145.5)
    }

    func testManualObservedPrefixIncludesMissingTailAndDoesNotMixWithPassiveHistory() throws {
        let manual = try XCTUnwrap(capture(day: 2, manual: true))
        XCTAssertNotNil(capture(day: 2, manual: true, singleManualOffset: 20_000))
        XCTAssertNil(capture(day: 2, manual: true, singleManualOffset: 3_600_000))
        XCTAssertEqual(manual.coveredPercent, 99)
        XCTAssertEqual(manual.stagedSleepMinutes, 150)
        let earlier = try XCTUnwrap(capture(day: 1)), oldest = try XCTUnwrap(capture())
        XCTAssertNil(manual.estimate(previousNewestFirst: [earlier, oldest]))
        let later = try XCTUnwrap(capture(day: 4))
        XCTAssertNil(later.estimate(previousNewestFirst: [earlier, oldest]))
    }

    func testPassiveProvenanceIsImmutableAcrossReplayRestartAndPeerOrGrantChange() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        func inbox() -> HealthInbox {
            HealthInbox(dir.appendingPathComponent("rows"), consentDirectory: dir.appendingPathComponent("consent"))
        }
        let old = event(start, 1), fresh = event(start + 1, 0)
        let a = UUID().uuidString, b = UUID().uuidString, grant = UUID().uuidString
        let first = inbox()
        _ = try first.commit(old)
        _ = try first.commitBatch([old,fresh], localScorePeer: a, localObservationGrant: grant)
        let cold = inbox(), rows = try cold.summaries()
        XCTAssertEqual(cold.observationGrantIDs(rows: rows, peer: a, grant: grant), [fresh.id])
        XCTAssertTrue(cold.observationGrantIDs(rows: rows, peer: b, grant: grant).isEmpty)
        XCTAssertTrue(cold.observationGrantIDs(rows: rows, peer: a, grant: UUID().uuidString).isEmpty)
        XCTAssertTrue(cold.scoreEligibleIDs(rows: rows, peer: a).isEmpty)
    }
}
