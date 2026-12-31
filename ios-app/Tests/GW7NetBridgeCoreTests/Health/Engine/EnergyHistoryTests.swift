import Foundation
import XCTest
@testable import WearProxy

final class EnergyHistoryTests: XCTestCase {
    private let utc = TimeZone(secondsFromGMT: 0)!
    private func date(_ year: Int = 2024, _ month: Int = 12, _ day: Int,
                      _ hour: Int = 0, _ minute: Int = 0, zone: TimeZone? = nil) -> Date {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone ?? utc
        return calendar.date(from: DateComponents(year: year, month: month, day: day, hour: hour, minute: minute))!
    }
    private var today: Date { date(2024,12,28) }
    private var history: EnergyHistory { EnergyHistory(targetDate: today, timeZone: utc)! }
    private func evidence(_ id: String, complete: Bool = true, source: String = "synthetic",
                          version: String = "test-fixture-v1", zone: TimeZone? = nil, knownZone: Bool = true) -> EnergyEvidence {
        EnergyEvidence(sessionID: id, source: source, adapterVersion: version, observed: complete ? 10 : 9,
                       expected: 10, complete: complete, timeZoneIdentifier: knownZone ? (zone ?? utc).identifier : nil)
    }
    private func activity(_ offset: Int, milliseconds: Int64, segments: [EnergyExerciseSegment] = [],
                          policy: EnergyActivityPolicy = .baseOnly, complete: Bool = true) -> EnergyActivityDay {
        EnergyActivityDay(date: history.dayOffset(offset, from: today)!, maxActiveDurationMs: milliseconds,
                          segments: segments, policy: policy, evidence: evidence("activity-\(offset)", complete: complete))
    }
    private func episode(start: Date, end: Date, nap: Bool = false, segments: [DateInterval]? = nil) -> EnergySleepEpisode {
        EnergySleepEpisode(start: start, end: end, isNap: nap, durationMinutes: end.timeIntervalSince(start) / 60,
                           segments: segments ?? [DateInterval(start: start, end: end)])
    }
    private func night(_ day: Int, hr: Double? = nil, hrv: Double? = nil, complete: Bool = true,
                       extra: [EnergySleepEpisode] = [], version: String = "test-fixture-v1") -> EnergySleepDay {
        let proof = evidence("night-\(day)", complete: complete, version: version)
        return EnergySleepDay(date: date(2024,12,day),
                              episodes: [episode(start: date(2024,12,day-1,23), end: date(2024,12,day,7))] + extra,
                              sleepingHR: hr.map { EnergyMeasuredValue(value: $0, evidence: proof, statistic: .sleepingHeartRateBPM) },
                              sleepingHRV: hrv.map { EnergyMeasuredValue(value: $0, evidence: proof, statistic: .sleepingHRVMeasuredMilliseconds) },
                              evidence: proof)
    }

    func testActivityDurationTruncationAndExplicitPolicy() throws {
        for (duration, expected) in [(Int64(59999),0.0),(60000,1.0/12),(60001,1.0/12)] {
            let result = try XCTUnwrap(EnergyScoreActivity.load(activity(-1, milliseconds: duration), age: 20, history: history))
            XCTAssertEqual(result.base, expected, accuracy: 1e-9)
        }
        let start = history.dayOffset(-1, from: today)!.addingTimeInterval(3600)
        let segments = [127.0,128,200,220].enumerated().map { i, bpm in
            EnergyExerciseSegment(start: start.addingTimeInterval(Double(i * 60)),
                                  end: start.addingTimeInterval(Double((i + 1) * 60)), heartRateBPM: bpm)
        }
        let base = try XCTUnwrap(EnergyScoreActivity.load(activity(-1, milliseconds: 720000, segments: segments), age: 20, history: history))
        let withExercise = try XCTUnwrap(EnergyScoreActivity.load(activity(-1, milliseconds: 720000, segments: segments,
                                                                          policy: .baseAndExercise), age: 20, history: history))
        XCTAssertEqual(base.total, 1, accuracy: 1e-9)
        XCTAssertEqual(withExercise.exercise, 0.9833333333333333, accuracy: 1e-9)
        XCTAssertEqual(withExercise.total, 1.9833333333333333, accuracy: 1e-9)
        XCTAssertNil(EnergyScoreActivity.load(activity(-1, milliseconds: 720000, segments: segments + [segments[0]],
                                                        policy: .baseAndExercise), age: 20, history: history))
    }

    func testActivity28DayEMAAndHistoryReplay() throws {
        let days = [activity(-28, milliseconds: 7_200_000), activity(-7, milliseconds: 3_600_000),
                    activity(-1, milliseconds: 14_400_000)]
        let result = try XCTUnwrap(EnergyScoreActivity.calculate(Array(days.reversed()) + [days[2], activity(-29, milliseconds: 1_000_000),
                                                                                   activity(0, milliseconds: 14_400_000)], age: 20, sex: .female, history: history))
        XCTAssertEqual(result.loads.map(\.total), [10,5,20])
        XCTAssertEqual(result.ema7, 11.11953125, accuracy: 1e-9)
        XCTAssertEqual(result.ema28, 9.521212431834023, accuracy: 1e-9)
        XCTAssertEqual(result.yesterdayRatio, 2.100572814984184, accuracy: 1e-9)
        XCTAssertEqual(result.weeklyRatio, 1.167869252955855, accuracy: 1e-9)
        XCTAssertNil(EnergyScoreActivity.calculate(Array(days.dropLast()), age: 20, sex: .female, history: history))
        XCTAssertNil(EnergyScoreActivity.calculate(days + [activity(-1, milliseconds: 90_000)], age: 20, sex: .female, history: history))
        XCTAssertNil(EnergyScoreActivity.calculate([activity(-1, milliseconds: 0)], age: 20, sex: .female, history: history))
        XCTAssertNil(EnergyScoreActivity.calculate([activity(-1, milliseconds: 90_000, complete: false)], age: 20, sex: .female, history: history))
        XCTAssertNil(EnergyScoreActivity.calculate(days, age: nil, sex: .female, history: history))
    }

    func testNightBaselineAndHRVPenaltyBoundary() throws {
        let single = night(28, hr: 60, hrv: 30)
        let hr = try XCTUnwrap(EnergyScoreSleeping.hr([single], age: 40, sex: .female, history: history))
        XCTAssertEqual(hr.baseline, (0.75 * 74.5 + 60) / 2, accuracy: 1e-9)
        XCTAssertEqual(hr.baselineDays, 1)
        XCTAssertNil(hr.stableHRTimeRate)
        let two = try XCTUnwrap(EnergyScoreSleeping.hr([night(27, hr: 80), single], age: nil, sex: nil, history: history))
        XCTAssertEqual(two.baseline, 70, accuracy: 1e-9)
        let hrv = try XCTUnwrap(EnergyScoreSleeping.hrv([single], age: 45, sex: .female, history: history))
        XCTAssertEqual(try XCTUnwrap(hrv.baselineLog), (log(30) + 3.27) / 2, accuracy: 1e-9)
        XCTAssertEqual(hrv.penalty, 0)
        for value in [18.999,19,19.001] {
            let result = try XCTUnwrap(EnergyScoreSleeping.hrv([night(27, hrv: value), night(28, hrv: value)],
                                                               age: nil, sex: nil, history: history))
            XCTAssertEqual(result.rawScore, 100, accuracy: 1e-9)
            XCTAssertEqual(result.penalty, value < 19 ? 20 : 0)
            XCTAssertEqual(result.value, value < 19 ? 75 : 100, accuracy: 1e-9)
        }
        XCTAssertNil(EnergyScoreSleeping.hrv([night(28, hrv: 0)], age: 30, sex: .other, history: history))
        XCTAssertNil(EnergyScoreSleeping.hrv([night(28, hrv: -1)], age: 30, sex: .other, history: history))
        XCTAssertEqual(try XCTUnwrap(EnergyScoreSleeping.hrv([night(28, hrv: 1)], age: 30, sex: .other, history: history)).value, 1)
        XCTAssertNil(EnergyScoreSleeping.hrv([night(27, hrv: 1), night(28, hrv: 1)], age: 30, sex: .other, history: history))
        XCTAssertNil(EnergyScoreSleeping.hr([night(27, hr: 70), night(28, hr: 60, complete: false)], age: 30, sex: .other, history: history))
        XCTAssertEqual(EnergyScoreSleeping.hrv([night(27, hrv: 19, version: "different-method"), single],
                                              age: 40, sex: .female, history: history)?.baselineDays, 1)
    }

    func testReserveGoldenAndNapDeltasRemainSignedAndOrdered() throws {
        let single = night(28)
        let base = try XCTUnwrap(EnergyScoreSleepReserve.calculate([single], history: history))
        XCTAssertEqual(base.reserve, 2843.0310145932053, accuracy: 1e-6)
        XCTAssertEqual(base.simulatedScore, 94.86541869350074, accuracy: 1e-6)
        XCTAssertEqual(base.durationPenalty, 0)
        XCTAssertEqual(base.factors.averageDurationMinutes, 480)
        XCTAssertNil(base.factors.regularityScore)
        XCTAssertNil(base.factors.balanceScore)
        let first = episode(start: date(2024,12,28,13), end: date(2024,12,28,13,30), nap: true)
        let second = episode(start: date(2024,12,28,18), end: date(2024,12,28,18,30), nap: true)
        let both = night(28, extra: [second,first])
        let result = try XCTUnwrap(EnergyScoreSleepReserve.calculate([both], history: history))
        XCTAssertEqual(result.reserve, base.reserve)
        XCTAssertEqual(result.value, base.value)
        XCTAssertEqual(result.orderedNapDeltas.count, 2)
        XCTAssertEqual(result.orderedNapDeltas[0], 0.35526659666477656, accuracy: 1e-6)
        XCTAssertEqual(result.orderedNapDeltas[1], -1.9734874175452433, accuracy: 1e-6)
        XCTAssertEqual(result.factors.averageDurationMinutes, 540)
        XCTAssertEqual(EnergyScoreSleepReserve.calculate([both,both], history: history)?.orderedNapDeltas, result.orderedNapDeltas)
        XCTAssertNil(EnergyScoreSleepReserve.calculate([single,both], history: history))
    }

    func testGapResetAndUnknownOrMalformedEpisodesFailClosed() throws {
        let base = try XCTUnwrap(EnergyScoreSleepReserve.calculate([night(28)], history: history))
        let reset = try XCTUnwrap(EnergyScoreSleepReserve.calculate([night(23),night(28)], history: history))
        XCTAssertEqual(reset.reserve, base.reserve, accuracy: 1e-9)
        let shifted = try XCTUnwrap(EnergyScoreSleepReserve.calculate([night(24),night(28)], history: history))
        XCTAssertNotEqual(shifted.reserve, base.reserve)
        XCTAssertEqual(reset.baselineDays, 2)
        XCTAssertNil(EnergyScoreSleepReserve.calculate([night(27)], history: history))
        let start = date(2024,12,27,23), end = date(2024,12,28,7)
        let gap = episode(start: start, end: end, segments: [DateInterval(start: start, duration: 30),
                                                            DateInterval(start: start.addingTimeInterval(60), end: end)])
        let invalid = EnergySleepDay(date: today, episodes: [gap], evidence: evidence("gap"))
        XCTAssertNil(EnergyScoreSleepReserve.calculate([invalid], history: history))
        let duplicated = EnergySleepDay(date: today, episodes: [episode(start: start, end: end),episode(start: start, end: end)], evidence: evidence("duplicate"))
        XCTAssertNil(EnergyScoreSleepReserve.calculate([duplicated], history: history))
        XCTAssertNil(EnergyScoreSleepReserve.calculate([night(28, complete: false)], history: history))
    }

    func testDSTAndMixedZoneAreNotSilentlyScored() throws {
        let eastern = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        for (month, day) in [(3,10),(11,3)] {
            let target = date(2024,month,day,zone: eastern)
            let h = try XCTUnwrap(EnergyHistory(targetDate: target, timeZone: eastern))
            let main = episode(start: date(2024,month,day-1,23,zone: eastern), end: date(2024,month,day,7,zone: eastern))
            let sleep = EnergySleepDay(date: target, episodes: [main], evidence: evidence("dst", zone: eastern))
            XCTAssertNil(EnergyScoreSleepReserve.calculate([sleep], history: h))
        }
        let mismatched = EnergySleepDay(date: today, episodes: night(28).episodes, evidence: evidence("travel", zone: eastern))
        XCTAssertNil(EnergyScoreSleepReserve.calculate([mismatched], history: history))
    }

    func testFullResultAndUnavailableInputsRemainDistinct() throws {
        let empty = EnergyScoreEngine.calculate(EnergyScoreInput(targetDate: today, timeZone: utc, age: nil, sex: nil))
        XCTAssertNil(empty.value)
        XCTAssertEqual(empty.unavailableReasons.count, 6)
        let target = night(28, hr: 70, hrv: 30)
        let partial = EnergyScoreEngine.calculate(EnergyScoreInput(targetDate: today, timeZone: utc, age: 30, sex: .other,
                                                                  sleepDays: [target]))
        XCTAssertNil(partial.value)
        XCTAssertNotNil(partial.sleepReserve)
        XCTAssertTrue(partial.unavailableReasons.contains(.activityUnavailable))
        let temp = EnergyTemperatureInput(measuredMeanCelsius: EnergyMeasuredValue(value: 33, evidence: target.evidence,
                                                                                   statistic: .skinTemperatureCelsius),
                                          personalBaselineCelsius: EnergyMeasuredValue(value: 33, evidence: evidence("baseline"),
                                                                                      statistic: .skinTemperatureCelsius))
        let complete = EnergyScoreEngine.calculate(EnergyScoreInput(targetDate: today, timeZone: utc, age: 30, sex: .other,
                                                                   activityDays: [activity(-1, milliseconds: 7_200_000)],
                                                                   sleepDays: [target], temperature: temp))
        XCTAssertNotNil(complete.value)
        XCTAssertEqual(complete.temperature?.value, 100)
        XCTAssertTrue(complete.temperatureIncluded)
        XCTAssertTrue(complete.unavailableReasons.isEmpty)
        XCTAssertFalse(complete.evidence.isEmpty)
        let stale = EnergyTemperatureInput(measuredMeanCelsius: EnergyMeasuredValue(value: 33, evidence: evidence("older-night"),
                                                                                    statistic: .skinTemperatureCelsius),
                                           personalBaselineCelsius: temp.personalBaselineCelsius)
        let without = EnergyScoreEngine.calculate(EnergyScoreInput(targetDate: today, timeZone: utc, age: 30, sex: .other,
                                                                  activityDays: [activity(-1, milliseconds: 7_200_000)],
                                                                  sleepDays: [target], temperature: stale))
        XCTAssertNotNil(without.value)
        XCTAssertFalse(without.temperatureIncluded)
        XCTAssertEqual(without.unavailableReasons, [.temperatureUnavailable])
    }
    // Explicit injected test fixture only, not a claim that Watch7/iPhone
    // supplies these authorized complete daily aggregates in production.
    func testAuthorized28DayHistoryAdapterKeepsProviderAndCaptureZoneEvidence() throws {
        let activityDays = (-28 ... -1).map { activity($0, milliseconds: 7_200_000) }
        let sleepDays = (22...28).map { night($0, hr: 70, hrv: 30) }
        let ids = Set((activityDays.map(\.evidence.sessionID) + sleepDays.map(\.evidence.sessionID)))
        func prepared(_ a: [EnergyActivityDay]? = nil, _ n: [EnergySleepDay]? = nil,
                      _ authorized: Set<String>? = nil, _ zone: TimeZone? = nil) -> EnergyScoreInput? {
            EnergyAuthorizedHistoryAdapter.prepare(targetDate: today, captureTimeZone: zone ?? utc,
                age: 30, sex: .other, activities: a ?? activityDays, sleeps: n ?? sleepDays,
                authorizedSessionIDs: authorized ?? ids)
        }
        let input = try XCTUnwrap(prepared())
        let output = EnergyScoreEngine.calculate(input)
        XCTAssertNotNil(output.value)
        XCTAssertFalse(output.usesViewerTimeZone)
        XCTAssertFalse(output.temperatureIncluded)
        XCTAssertEqual(output.activity?.loads.count, 28)
        XCTAssertNil(prepared(Array(activityDays.dropFirst())))
        XCTAssertNil(prepared(activityDays, Array(sleepDays.dropLast())))
        XCTAssertNil(prepared(activityDays, sleepDays, ids.subtracting([sleepDays[0].evidence.sessionID])))
        XCTAssertNil(prepared(activityDays, sleepDays, ids, TimeZone(identifier: "Europe/Kyiv")!))
        XCTAssertNil(prepared(activityDays + [activity(-1, milliseconds: 90_000)]))
        XCTAssertNotNil(prepared(activityDays + [activityDays[0]])) // exact replay
    }

    func testSevenDashboardTargetsUseIndependentHistoriesAndOmitDeltaAcrossGaps() throws {
        let zone = try XCTUnwrap(TimeZone(identifier: "Etc/UTC"))
        let now = today.addingTimeInterval(18 * 3600)
        var calendar = history.calendar
        calendar.timeZone = zone
        let profile = HealthUserProfile(heightCm: 170, weightKg: 70, sex: "female", age: 40)
        let nights: [EnergyDashboardAdapter.Night] = (16...29).map { day in
            let raw = night(day, hr: day == 29 ? 160 : 70, hrv: 35)
            let start = raw.date
            let proof = evidence(raw.evidence.sessionID, zone: zone)
            let end = start.addingTimeInterval(7 * 3600)
            let sleep = EnergySleepDay(date: start, episodes: raw.episodes,
                sleepingHR: .init(value: raw.sleepingHR?.value ?? 70, evidence: proof, statistic: .sleepingHeartRateBPM),
                sleepingHRV: .init(value: 35, evidence: proof, statistic: .sleepingHRVMeasuredMilliseconds), evidence: proof)
            return .init(end: end, zone: zone, sessionID: proof.sessionID, evidence: sleep, ambiguous: false)
        }
        let activities = (-34...0).map { offset -> EnergyActivityDay in
            let date = history.dayOffset(offset, from: today)!
            return .init(date: date, maxActiveDurationMs: offset == 0 ? 0 : 3_600_000 + Int64(-offset) * 60_000,
                         segments: [], policy: .baseOnly, evidence: evidence("provider-\(offset)", zone: zone))
        }
        func run(nights: [EnergyDashboardAdapter.Night], activities: [EnergyActivityDay]) -> [EnergyDashboardDay] {
            EnergyDashboardAdapter.days(now: now, viewerCalendar: calendar, profile: profile,
                nights: nights, activities: activities, temperature: { _, _, _ in nil })
        }
        let days = run(nights: nights, activities: activities)
        XCTAssertEqual(days.count, 7)
        XCTAssertEqual(days.map(\.id), (-6...0).compactMap { history.dayOffset($0, from: today) })
        XCTAssertEqual(days.map(\.activityDays), Array(repeating: 28, count: 7))
        XCTAssertEqual(days.map(\.sleepNights), Array(repeating: 7, count: 7))
        XCTAssertTrue(days.allSatisfy { $0.displayedScore != nil && $0.availability == .available })
        XCTAssertTrue(days.allSatisfy { $0.overnightEstimate == nil })
        XCTAssertNil(days.first?.delta)
        for (previous, day) in zip(days, days.dropFirst()) {
            XCTAssertEqual(day.delta, try XCTUnwrap(day.displayedScore) - XCTUnwrap(previous.displayedScore))
            XCTAssertEqual(day.result?.activity?.loads.last?.date, history.dayOffset(-1, from: day.id))
        }
        XCTAssertEqual(days, run(nights: Array(nights.dropLast()), activities: Array(activities.dropLast())))
        let without = run(nights: nights, activities: [])
        XCTAssertTrue(without.allSatisfy { $0.displayedScore == nil && $0.availability == .activityUnsupported })
        XCTAssertNotNil(without.last?.factors.first(where: { $0.id == .hr })?.score)
        XCTAssertEqual(without.last?.factors.first(where: { $0.id == .regularity })?.availability, .unsupportedFactor)

        let missingOldest = run(nights: nights, activities: Array(activities.dropFirst()))
        XCTAssertNil(missingOldest[0].displayedScore)
        XCTAssertNotNil(missingOldest[1].displayedScore)
        XCTAssertNil(missingOldest[1].delta)
        let replay = activities[0]
        XCTAssertEqual(days, run(nights: nights, activities: activities + [replay]))
        let conflict = EnergyActivityDay(date: replay.date, maxActiveDurationMs: 90_000, segments: [], policy: .baseOnly,
                                         evidence: evidence("conflict", zone: zone))
        let conflicted = run(nights: nights, activities: activities + [conflict])
        XCTAssertNil(conflicted[0].displayedScore)
        XCTAssertNotNil(conflicted[1].displayedScore)
        XCTAssertNil(conflicted[1].delta)

        let noZone = nights.map { row in
            EnergyDashboardAdapter.Night(end: row.end, zone: nil, sessionID: row.sessionID,
                                        evidence: row.evidence, ambiguous: false)
        }
        XCTAssertEqual(run(nights: noZone, activities: activities).last?.availability, .missingZone)
        XCTAssertNil(run(nights: noZone, activities: activities).last?.displayedScore)
    }

    func testDashboardUsesCaptureCivilDayAcrossDSTWithStrictCoverageGap() throws {
        let zone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        let afterTransition = date(2026, 3, 9, 9, zone: zone)
        let capture = EnergyHistory(targetDate: afterTransition, timeZone: zone)!
        let base = evidence("dst-target", zone: zone)
        let night = EnergySleepDay(date: capture.target,
            episodes: [episode(start: date(2026, 3, 8, 23, zone: zone), end: date(2026, 3, 9, 7, zone: zone))],
            evidence: base)
        let activities = (-28 ... -1).map { offset -> EnergyActivityDay in
            let start = capture.dayOffset(offset, from: capture.target)!
            let end = capture.dayOffset(offset + 1, from: capture.target)!
            let milliseconds = Int(end.timeIntervalSince(start) * 1000)
            return .init(date: start, maxActiveDurationMs: 3_600_000, segments: [], policy: .baseOnly,
                evidence: .init(sessionID: "DST-\(offset)", source: "test", adapterVersion: "test",
                                observed: milliseconds, expected: milliseconds, complete: true, timeZoneIdentifier: zone.identifier))
        }
        let rows = EnergyDashboardAdapter.days(now: afterTransition, viewerCalendar: history.calendar,
            profile: .init(heightCm: 170, weightKg: 70, sex: "female", age: 40),
            nights: [.init(end: date(2026, 3, 9, 7, zone: zone), zone: zone, sessionID: base.sessionID,
                           evidence: night, ambiguous: false)], activities: activities, temperature: { _, _, _ in nil })
        XCTAssertEqual(rows.last?.id, capture.target)
        XCTAssertEqual(rows.last?.timeZoneIdentifier, zone.identifier)
        XCTAssertNil(rows.last?.displayedScore)
        XCTAssertNil(rows.last?.delta)
    }

    func testPreliminaryOvernightIndexIsSeparateAndRenormalizesOnlyObservedFactors() throws {
        func run(_ dates: [Int], hr: Double? = 70, hrv: Double? = nil, staged: Double? = nil,
                 knownZone: Bool = true, conflict: Bool = false, missingEnd: Bool = false,
                 changeAdapter: Bool = false, oldMissingEnd: Bool = false,
                 oldRate: Double? = nil) throws -> EnergyDashboardDay {
            let nights: [EnergyDashboardAdapter.Night] = dates.map { d in
                let observation = night(d, hr: d == dates.first ? oldRate ?? hr : hr, hrv: hrv, version: changeAdapter && d == dates.first ? "other" : "fixture")
                return .init(end: date(2024, 12, d, 7), zone: knownZone ? utc : nil, sessionID: observation.evidence.sessionID,
                             evidence: observation, ambiguous: d == dates.last && conflict,
                             missingCompletion: (d == dates.last && missingEnd) || (d == dates.first && oldMissingEnd), stagedBPM: staged)
            }
            let days = EnergyDashboardAdapter.days(now: today.addingTimeInterval(12 * 3600), viewerCalendar: history.calendar,
                profile: nil, nights: nights, activities: [], temperature: { _, _, _ in nil })
            return try XCTUnwrap(days.last)
        }
        let day = try run([26, 27, 28])
        XCTAssertNil(day.displayedScore)
        XCTAssertNil(day.delta)
        XCTAssertNil(day.tier)
        let estimate = try XCTUnwrap(day.overnightEstimate)
        XCTAssertTrue(estimate.includesHR)
        XCTAssertFalse(estimate.includesHRV)
        XCTAssertEqual(estimate.nights, 3)
        XCTAssertEqual(estimate.factorCount, 2)
        let reserve = try XCTUnwrap(day.result?.sleepReserve?.value)
        let hr = try XCTUnwrap(day.result?.sleepingHR?.value)
        let raw = (37 * (try XCTUnwrap(EnergyScoreScale.d(reserve))) + 31 * (try XCTUnwrap(EnergyScoreScale.d(hr)))) / 68
        XCTAssertEqual(estimate.value, Int(try XCTUnwrap(EnergyScoreScale.b(raw)).rounded()))
        let bpmOnly = try run([26, 27, 28], hr: nil, staged: 72)
        XCTAssertNotNil(bpmOnly.overnightEstimate)
        XCTAssertNil(bpmOnly.result?.sleepingHR) // The alternative never trains the reference statistic.
        XCTAssertNil(bpmOnly.result?.sleepingHRV) // No IBI inferred from BPM.
        XCTAssertEqual(try run([26, 27, 28], hrv: 35).overnightEstimate?.factorCount, 3)
        XCTAssertNil(try run([27, 28]).overnightEstimate)
        XCTAssertNil(try run([24, 27, 28]).overnightEstimate)
        XCTAssertEqual(try run([24, 26, 27, 28], oldRate: 150).overnightEstimate, estimate)
        XCTAssertEqual(try run([25, 26, 27, 28], oldMissingEnd: true, oldRate: 150).overnightEstimate, estimate)
        XCTAssertEqual(try run([25, 26, 27, 28], changeAdapter: true).overnightEstimate, estimate)
        XCTAssertEqual(try run([25, 26, 27, 28]).overnightEstimate?.nights, 4)
        XCTAssertNil(try run([26, 27, 28], hr: nil).overnightEstimate)
        XCTAssertNil(try run([26, 27, 28], knownZone: false).overnightEstimate)
        XCTAssertNil(try run([26, 27, 28], conflict: true).overnightEstimate)
        XCTAssertNil(try run([26, 27, 28], missingEnd: true).overnightEstimate)
        XCTAssertNil(try run([26, 27, 28], changeAdapter: true).overnightEstimate)
    }

    func testViewerZoneOrMissingCaptureProvenanceCannotProduceAggregate() throws {
        let target = night(28, hr: 70, hrv: 30)
        let measured = activity(-1, milliseconds: 7_200_000)
        let unknown = EnergyActivityDay(date: measured.date, maxActiveDurationMs: measured.maxActiveDurationMs,
            segments: measured.segments, policy: measured.policy, evidence: evidence("unknown-zone", knownZone: false))
        for (day, explicitlyViewer) in [(measured, true), (unknown, false)] {
            let out = EnergyScoreEngine.calculate(EnergyScoreInput(targetDate: today, timeZone: utc, age: 30, sex: .other,
                activityDays: [day], sleepDays: [target], usesViewerTimeZone: explicitlyViewer))
            XCTAssertNotNil(out.activity)
            XCTAssertNotNil(out.sleepingHR)
            XCTAssertNotNil(out.sleepingHRV)
            XCTAssertNotNil(out.sleepReserve)
            XCTAssertNil(out.rawMix)
            XCTAssertNil(out.initialScore)
            XCTAssertNil(out.value)
            XCTAssertFalse(out.isComplete)
            XCTAssertEqual(out.zoneAdapterVersion, "Loxis-Energy-viewer-zone-v1")
        }
    }

}
