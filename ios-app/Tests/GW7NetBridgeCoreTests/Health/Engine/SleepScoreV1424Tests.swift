import Foundation
import XCTest
@testable import WearProxy

final class SleepScoreV1424Tests: XCTestCase {
    private let midnight = Date(timeIntervalSince1970: 1_735_689_600) // 2025-01-01 UTC
    private let utc = TimeZone(secondsFromGMT: 0)!

    private func run(_ stage: SleepScoreStage, _ minutes: Double,
                     epoch: SleepScoreEpoch = .thirtySeconds) -> [SleepScoreStage] {
        Array(repeating: stage, count: Int(minutes * 60 / epoch.seconds))
    }

    private func input(_ stages: [SleepScoreStage],
                       epoch: SleepScoreEpoch = .thirtySeconds,
                       knownBed: Bool = true,
                       start: Date? = nil, zone: TimeZone? = nil) -> SleepScoreInput {
        let at = start ?? midnight
        return SleepScoreInput(stages: stages, epoch: epoch, start: at,
                               end: at.addingTimeInterval(Double(stages.count) * epoch.seconds),
                               bed: knownBed ? at : nil, timeZone: zone ?? utc)
    }

    private func fixture(deep: Double, light: Double, rem: Double,
                         wake: Double, longWake: Double, latency: Double,
                         epoch: SleepScoreEpoch = .thirtySeconds) -> [SleepScoreStage] {
        // The first sleeping run closes latency. Internal wake closes on light
        // or REM; the remaining wake is terminal. No random or inferred data.
        run(.wake, latency, epoch: epoch)
            + run(.deep, deep, epoch: epoch)
            + run(.wake, longWake, epoch: epoch)
            + run(.light, light, epoch: epoch)
            + run(.rem, rem, epoch: epoch)
            + run(.wake, wake - longWake, epoch: epoch)
    }

    func testGoldenIndependentReferenceVectorsAndTruncation() throws {
        // Independently calculated and frozen from the mathematical specification.
        // Tuples: D,L,R,W,longW,latency, individual contributions, total.
        let vectors: [(Double, Double, Double, Double, Double, Double, [Int], Int)] = [
            (90, 300, 90, 0, 0, 0, [34, 18, 25, 6, 16], 99),
            (80, 300, 70, 20, 15, 10, [31, 16, 20, 6, 16], 89),
            (90, 300, 90, 30, 30, 15, [31, 16, 22, 6, 16], 91),
            (90, 300, 90, 90, 90, 15, [27, 14, 20, 4, 16], 81),
            (90, 300, 90, 90, 0, 15, [27, 14, 20, 5, 16], 82),
            (0, 420, 0, 0, 0, 0, [34, 1, 1, 6, 16], 58)
        ]
        for (d, l, r, w, longW, latency, points, total) in vectors {
            let result = SleepScoreV1424.score(input(fixture(deep: d, light: l, rem: r,
                                                              wake: w, longWake: longW, latency: latency)))
            XCTAssertEqual(result.value, total)
            XCTAssertNil(result.reason)
            XCTAssertEqual(result.coverage, 1)
            XCTAssertEqual(result.version, "1.4.24-reference-derived")
            let b = try XCTUnwrap(result.breakdown)
            XCTAssertEqual(b.timeAsleepMinutes, d + l + r)
            XCTAssertEqual(b.deepMinutes, d)
            XCTAssertEqual(b.lightMinutes, l)
            XCTAssertEqual(b.remMinutes, r)
            XCTAssertEqual(b.wakeMinutes, w)
            XCTAssertEqual(b.longWakeMinutes, longW)
            XCTAssertEqual(b.latencyMinutes, latency)
            XCTAssertEqual([b.durationContribution, b.deepContribution, b.remContribution,
                            b.wakeContribution, b.latencyContribution], points)
        }
    }

    func testTSTPiecewiseBoundariesDoNotSmoothOrClampKernel() throws {
        // Total scores alone cannot detect the discontinuities at these edges.
        let vectors: [(Double, Double, Int)] = [
            (419.5, 100.15237270414308, 98),
            (420, 100, 98),
            (420.5, 100, 98),
            (539.5, 100, 92),
            (540, 100, 92),
            (540.5, 100.07763653546007, 92)
        ]
        for (tst, durationScore, total) in vectors {
            let result = SleepScoreV1424.score(input(fixture(deep: 75, light: tst - 150, rem: 75,
                                                              wake: 0, longWake: 0, latency: 0)))
            XCTAssertEqual(result.value, total)
            let b = try XCTUnwrap(result.breakdown)
            XCTAssertEqual(b.timeAsleepMinutes, tst)
            XCTAssertEqual(b.durationScore, durationScore, accuracy: 1e-6)
        }
    }

    func testZeroLatencySpecialCaseAndFirstObservedSleep() throws {
        let sleep = fixture(deep: 90, light: 300, rem: 90, wake: 0, longWake: 0, latency: 0)
        let zero = SleepScoreV1424.score(input(sleep))
        let half = SleepScoreV1424.score(input([.wake] + sleep))
        XCTAssertEqual(zero.value, 99)
        XCTAssertEqual(half.value, 84)
        XCTAssertEqual(try XCTUnwrap(zero.breakdown).latencyContribution, 16)
        let b = try XCTUnwrap(half.breakdown)
        XCTAssertEqual(b.latencyMinutes, 0.5)
        XCTAssertEqual(b.wakeMinutes, 0)
        XCTAssertEqual(b.latencyContribution, 4)
        XCTAssertEqual(b.latencyScore, 27.435300177159615, accuracy: 1e-6)
        XCTAssertEqual(b.efficiency, 99.89594172736733, accuracy: 1e-6)
        // A first sleep epoch is the kernel onset even when a long sustained
        // sleep starts later. Do not replace it with SleepBoundaries onset.
        let brief = SleepScoreV1424.score(input([.wake, .light, .wake] + sleep))
        XCTAssertEqual(try XCTUnwrap(brief.breakdown).latencyMinutes, 0.5)
        XCTAssertEqual(try XCTUnwrap(brief.breakdown).wakeMinutes, 0.5)
    }

    func testClosedWakeThresholdAndTerminalWake() throws {
        let sleep = run(.deep, 90) + run(.light, 300)
        let end = run(.rem, 90)
        for minutes in [2.5, 3.0, 3.5] {
            let internalGap = SleepScoreV1424.score(input(sleep + run(.wake, minutes) + end))
            let closed = try XCTUnwrap(internalGap.breakdown)
            XCTAssertEqual(closed.wakeMinutes, minutes)
            XCTAssertEqual(closed.longWakeMinutes, minutes >= 3 ? minutes : 0)
            let tail = SleepScoreV1424.score(input(sleep + end + run(.wake, minutes)))
            let terminal = try XCTUnwrap(tail.breakdown)
            XCTAssertEqual(terminal.wakeMinutes, minutes)
            XCTAssertEqual(terminal.longWakeMinutes, 0)
        }
    }

    func testReferenceCodeFiveIsWakeAndMixedRunsAreContiguous() throws {
        XCTAssertEqual(SleepScoreStage(referenceCode: 0), .deep)
        XCTAssertEqual(SleepScoreStage(referenceCode: 1), .light)
        XCTAssertEqual(SleepScoreStage(referenceCode: 2), .wake)
        XCTAssertEqual(SleepScoreStage(referenceCode: 3), .rem)
        XCTAssertEqual(SleepScoreStage(referenceCode: 5), .confirmedWake)
        XCTAssertEqual(SleepScoreStage(referenceCode: 4), .unknown)
        XCTAssertEqual(SleepScoreStage(referenceCode: -1), .unknown)
        let stages = [.confirmedWake, .wake] as [SleepScoreStage]
        let trace = stages + run(.deep, 90)
            + run(.confirmedWake, 1.5) + run(.wake, 1.5)
            + run(.light, 300) + run(.rem, 90) + run(.confirmedWake, 3)
        let b = try XCTUnwrap(SleepScoreV1424.score(input(trace)).breakdown)
        XCTAssertEqual(b.latencyMinutes, 1)
        XCTAssertEqual(b.wakeMinutes, 6)
        XCTAssertEqual(b.longWakeMinutes, 3)
    }

    func testRealLegacyMinuteSlotsGiveSameDurationsAndMath() throws {
        let half = fixture(deep: 80, light: 300, rem: 70, wake: 20, longWake: 15, latency: 10)
        let whole = fixture(deep: 80, light: 300, rem: 70, wake: 20, longWake: 15, latency: 10,
                            epoch: .oneMinute)
        let halfResult = SleepScoreV1424.score(input(half))
        let fullResult = SleepScoreV1424.score(input(whole, epoch: .oneMinute))
        XCTAssertEqual(halfResult, fullResult)
    }

    func testMissingBedAndUnknownNeverBecomeZeroLatency() {
        let data = run(.light, 420)
        let missingBed = SleepScoreV1424.score(input(data, knownBed: false))
        XCTAssertNil(missingBed.value)
        XCTAssertNil(missingBed.breakdown)
        XCTAssertEqual(missingBed.reason, .missingBed)
        XCTAssertEqual(missingBed.coverage, 1)
        for trace in [[.unknown] + data, data + [.unknown],
                      Array(repeating: SleepScoreStage.unknown, count: 10)] {
            let result = SleepScoreV1424.score(input(trace))
            XCTAssertNil(result.value)
            XCTAssertNil(result.breakdown)
            XCTAssertEqual(result.reason, .incompleteCoverage)
            XCTAssertLessThan(result.coverage, 1)
        }
        let interior = SleepScoreV1424.score(input(run(.light, 210) + [.unknown] + run(.light, 210)))
        XCTAssertEqual(interior.reason, .incompleteCoverage)
        XCTAssertEqual(interior.coverage, 840.0 / 841.0, accuracy: 1e-12)
    }

    func testNoSleepAndInvalidGridHaveTypedUnavailableReasons() {
        let onlyWake = SleepScoreV1424.score(input(run(.wake, 30) + run(.confirmedWake, 30)))
        XCTAssertNil(onlyWake.value)
        XCTAssertEqual(onlyWake.reason, .noSleep)
        let empty = SleepScoreV1424.score(input([]))
        XCTAssertEqual(empty.reason, .invalidInterval)
        XCTAssertEqual(empty.coverage, 0)
        let real = input(run(.light, 420))
        let missingLastEpoch = SleepScoreInput(stages: real.stages, epoch: real.epoch, start: real.start,
                                               end: real.end.addingTimeInterval(30), bed: real.bed,
                                               timeZone: real.timeZone)
        let result = SleepScoreV1424.score(missingLastEpoch)
        XCTAssertEqual(result.reason, .invalidInterval)
        XCTAssertEqual(result.coverage, 0)
        let bedMismatch = SleepScoreInput(stages: real.stages, epoch: real.epoch,
                                          start: real.start, end: real.end,
                                          bed: real.start.addingTimeInterval(-15), timeZone: real.timeZone)
        XCTAssertEqual(SleepScoreV1424.score(bedMismatch).reason, .misalignedBed)
    }

    func testNapGoldenVectorsUseTotalElapsedDuration() {
        for (hour, minutes, expected) in [(13, 30.0, 5), (18, 20.0, 4), (12, 10.0, 5), (23, 90.0, 2)] {
            let start = midnight.addingTimeInterval(Double(hour * 3600))
            // Observed wake counts in duration, not just TST.
            let trace = run(.wake, 0.5) + run(.light, minutes - 0.5)
            let result = NapScore.score(input(trace, start: start))
            XCTAssertEqual(result.value, expected)
            XCTAssertNil(result.reason)
            XCTAssertEqual(result.version, SleepScoreV1424.version)
        }
        XCTAssertEqual(NapScore.roundedScore(2.5), 3)
        XCTAssertEqual(NapScore.roundedScore(4.5), 5)
        XCTAssertEqual(NapScore.roundedScore(2.499999), 2)
        XCTAssertEqual(NapScore.roundedScore(-2.5), -3)
    }

    func testNapRejectsMissingEvidence() {
        XCTAssertEqual(NapScore.score(input(run(.light, 20), knownBed: false)).reason, .missingBed)
        XCTAssertEqual(NapScore.score(input(run(.wake, 20))).reason, .noSleep)
        XCTAssertEqual(NapScore.score(input([.unknown] + run(.light, 20))).reason, .incompleteCoverage)
    }

    func testAbsoluteGridAcrossDSTAndExplicitLocalNapClock() throws {
        let zone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        let iso = ISO8601DateFormatter()
        let spring = try XCTUnwrap(iso.date(from: "2025-03-09T06:30:00Z"))
        let sameLocalUTC = try XCTUnwrap(iso.date(from: "2025-03-09T01:30:00Z"))
        let trace = run(.light, 120)
        let acrossSpring = input(trace, start: spring, zone: zone)
        XCTAssertEqual(acrossSpring.end.timeIntervalSince(acrossSpring.start), 7_200)
        XCTAssertEqual(try XCTUnwrap(SleepScoreV1424.score(acrossSpring).breakdown).timeAsleepMinutes, 120)
        XCTAssertEqual(NapScore.score(acrossSpring), NapScore.score(input(trace, start: sameLocalUTC)))

        let first = try XCTUnwrap(iso.date(from: "2025-11-02T05:30:00Z"))
        let second = try XCTUnwrap(iso.date(from: "2025-11-02T06:30:00Z"))
        // Both local starts are 01:30 despite distinct UTC instants.
        XCTAssertEqual(NapScore.score(input(trace, start: first, zone: zone)),
                       NapScore.score(input(trace, start: second, zone: zone)))
        XCTAssertEqual(SleepScoreV1424.score(input(trace, start: first, zone: zone)),
                       SleepScoreV1424.score(input(trace, start: second, zone: zone)))
    }
}
