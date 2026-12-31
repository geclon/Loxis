import Foundation
import XCTest
@testable import WearProxy

final class HealthTrendSeriesTests: XCTestCase {
    private func calendar(_ zone: String = "UTC") throws -> Calendar {
        var c = Calendar(identifier: .gregorian)
        c.timeZone = try XCTUnwrap(TimeZone(identifier: zone))
        return c
    }
    private func instant(_ string: String) throws -> Date {
        try XCTUnwrap(ISO8601DateFormatter().date(from: string))
    }
    func testMonthRequestsOnlyNativeEvidenceWithWholeSessionBoundaries() throws {
        let c = try calendar(), now = try instant("2026-02-03T18:00:00Z")
        let b = try XCTUnwrap(HealthTrendSeries.monthHistoryBounds(now:now,calendar:c))
        func rec(_ kind: String, _ timestamp: Int64, _ session: Int64?, _ source: String = "wear") -> HealthRecord {
            .init(id:UUID().uuidString,kind:kind,startMs:timestamp,endMs:timestamp,
                  values:session.map{["sessionMs":Double($0)]} ?? [:],source:source,quality:"measured")
        }
        XCTAssertFalse(HealthTrendSeries.monthNeeds(rec("sleepEpoch",b.sleepFloorMs + 30_000,b.sleepFloorMs - 1),bounds:b))
        XCTAssertTrue(HealthTrendSeries.monthNeeds(rec("sleepEpoch",b.sleepFloorMs + 30_000,b.sleepFloorMs),bounds:b))
        XCTAssertTrue(HealthTrendSeries.monthNeeds(rec("activityDayV1",b.activityFloorMs,nil),bounds:b))
        XCTAssertFalse(HealthTrendSeries.monthNeeds(rec("activityDayV1",b.activityFloorMs - 1,nil),bounds:b))
        XCTAssertFalse(HealthTrendSeries.monthNeeds(rec("heartRate",b.nowMs,nil),bounds:b))
        XCTAssertFalse(HealthTrendSeries.monthNeeds(rec("sleepEpoch",b.nowMs,b.nowMs,"appleHealthImport"),bounds:b))
    }
    func testCivilIntervalsRespectDSTAndNeverInventAnHour() throws {
        let c = try calendar("America/New_York")
        let spring = try instant("2026-03-08T17:00:00Z"), autumn = try instant("2026-11-01T17:00:00Z")
        let a = HealthTrendSeries.intervals(.day, now: spring, calendar: c)
        let b = HealthTrendSeries.intervals(.day, now: autumn, calendar: c)
        XCTAssertEqual(a.count,23); XCTAssertEqual(b.count,25)
        XCTAssertFalse(a.contains { c.component(.hour,from:$0.start) == 2 })
        let repeated = b.filter { c.component(.hour,from:$0.start) == 1 }
        XCTAssertEqual(repeated.count,2); XCTAssertEqual(Set(repeated.map(\.start)).count,2)
        XCTAssertEqual(HealthTrendSeries.intervals(.week,now:autumn,calendar:c).count,7)
        XCTAssertEqual(HealthTrendSeries.intervals(.month,now:spring,calendar:c).count,30)
        XCTAssertEqual(Set(b.map(\.start)).count,b.count)
    }
    func testSourceGapsZeroReplayAndFuture() throws {
        let c = try calendar(), now = try instant("2026-02-03T18:00:00Z")
        let a = now.addingTimeInterval(-3*3600), b = now.addingTimeInterval(-3600)
        let samples: [HealthTrendObservation] = [
            .init(.steps,"wear",a,0,basis:.delta),
            .init(.steps,"apple",a,900,basis:.delta),
            .init(.steps,"wear",b,15,basis:.delta), .init(.steps,"wear",b,15,basis:.delta),
            .init(.steps,"wear",now.addingTimeInterval(1),2,basis:.delta)]
        let bins = HealthTrendSeries.slots(samples,metric:.steps,source:"wear",period:.day,now:now,calendar:c)
        XCTAssertEqual(bins[15].value,0); XCTAssertNil(bins[16].value)
        XCTAssertEqual(bins[17].value,15); XCTAssertNil(bins[18].value)
        XCTAssertNotEqual(bins[15].run,bins[17].run)
    }
    func testDailyCounterNotAnHourlySampleAndOverlapNotDoubleCounted() throws {
        let c = try calendar(), now = try instant("2026-02-03T18:00:00Z")
        let anchor = now.addingTimeInterval(-2*3600)
        let rows: [HealthTrendObservation] = [
            .init(.steps,"wear",anchor,100,basis:.dayCounter),
            .init(.steps,"wear",anchor.addingTimeInterval(-120),80,end:anchor.addingTimeInterval(-60),basis:.delta),
            .init(.steps,"wear",anchor.addingTimeInterval(5),20,end:anchor.addingTimeInterval(60),basis:.delta)]
        let hourly = HealthTrendSeries.slots(rows,metric:.steps,source:"wear",period:.day,now:now,calendar:c)
        XCTAssertEqual(hourly.compactMap(\.value).reduce(0,+),100) // 80 + 20; never the 100 counter
        let daily = HealthTrendSeries.slots(rows,metric:.steps,source:"wear",period:.week,now:now,calendar:c)
        XCTAssertEqual(daily.last?.value,120)
        let overlap = [HealthTrendObservation(.floors,"wear",anchor,4,end:anchor.addingTimeInterval(80),basis:.delta),
                       .init(.floors,"wear",anchor.addingTimeInterval(30),3,end:anchor.addingTimeInterval(95),basis:.delta)]
        XCTAssertTrue(HealthTrendSeries.slots(overlap,metric:.floors,source:"wear",period:.week,now:now,calendar:c)
            .allSatisfy{$0.value == nil})
    }
    func testNativeStepsWithDeltaAndCounterCorrectionAcrossHourAndReplay() throws {
        let c = try calendar(), now = try instant("2026-02-03T18:00:00Z")
        let midnight = Int64(c.startOfDay(for: now).timeIntervalSince1970 * 1000)
        func row(_ startMinute: Int, _ endMinute: Int, _ delta: Double, _ total: Double?) -> HealthRecord {
            var values = ["steps": delta]
            values["dailyTotal"] = total
            return .init(id: UUID().uuidString.lowercased(), kind: "steps",
                startMs: midnight + Int64(startMinute) * 60_000, endMs: midnight + Int64(endMinute) * 60_000,
                values: values, source: "wear", quality: "measured")
        }
        let a = row(602, 608, 80, 1_000), correction = row(610, 610, 40, 1_040)
        let crossing = row(659, 661, 10, 1_050), later = row(665, 669, 7, nil)
        let observed = HealthTrendSeries.observations(records: [a, a, correction, crossing, later],
            nights: [], energy: [], metric: .steps, now: now, calendar: c)
        let hourly = HealthTrendSeries.slots(observed, metric: .steps, source: "wear", period: .day, now: now, calendar: c)
        XCTAssertEqual(hourly[10].value, 80)
        XCTAssertEqual(hourly[11].value, 7)
        XCTAssertEqual(hourly.compactMap(\.value).count, 2)
        XCTAssertEqual(HealthTrendSeries.slots(observed, metric: .steps, source: "wear", period: .week,
            now: now, calendar: c).last?.value, 1_057)
        XCTAssertTrue(HealthTrendSeries.observations(records: [correction], nights: [], energy: [],
            metric: .steps, now: now, calendar: c).allSatisfy { $0.basis == .dayCounter })
    }

    func testWidgetLedgerOutOfOrderOverlapAndCoveringCounter() throws {
        let c = try calendar(), now = try instant("2026-02-03T18:00:00Z")
        let base = Int64(c.startOfDay(for: now).timeIntervalSince1970 * 1000)
        func row(_ a: Int, _ b: Int, _ value: Double, counter: Bool = false) -> HealthRecord {
            .init(id: UUID().uuidString, kind: "steps", startMs: base + Int64(a) * 1000,
                  endMs: base + Int64(b) * 1000, values: [counter ? "dailyTotal" : "steps": value],
                  source: "wear", quality: "measured")
        }
        var ledger = HealthWidgetStepLedger()
        let a = row(30, 50, 120)
        XCTAssertNil(ledger.ingest([a], origin: "A", now: now, calendar: c))
        XCTAssertEqual(ledger.ingest([row(20, 20, 1_000, counter: true), a],
            origin: "A", now: now, calendar: c), 1_120)
        XCTAssertNil(ledger.ingest([row(40, 60, 30)], origin: "A", now: now, calendar: c))
        XCTAssertNil(ledger.ingest([row(10, 10, 2_000, counter: true)], origin: "A", now: now, calendar: c))
        XCTAssertEqual(ledger.ingest([row(60, 60, 1_170, counter: true), a],
            origin: "A", now: now, calendar: c), 1_170)
    }

    func testWidgetLedgerOverflowCannotPublishAnUndercount() throws {
        let c = try calendar(), now = try instant("2026-02-03T18:00:00Z")
        let base = Int64(c.startOfDay(for: now).timeIntervalSince1970 * 1000)
        func counter(_ second: Int64, _ n: Double) -> HealthRecord {
            .init(id: UUID().uuidString, kind: "steps", startMs: base + second * 1000,
                endMs: base + second * 1000, values: ["dailyTotal": n], source: "wear", quality: "measured")
        }
        let deltas: [HealthRecord] = (0..<2_050).map { i in
            let t = base + Int64(i) * 1000
            return .init(id: "d\(i)", kind: "steps", startMs: t, endMs: t + 1000,
                         values: ["steps": 1], source: "wear", quality: "measured")
        }
        var ledger = HealthWidgetStepLedger()
        XCTAssertNil(ledger.ingest([counter(0, 100)] + deltas, origin: "A", now: now, calendar: c))
        XCTAssertNil(ledger.ingest([counter(500, 600)], origin: "A", now: now, calendar: c))
        XCTAssertEqual(ledger.ingest([counter(2_049, 2_149)], origin: "A", now: now, calendar: c), 2_150)
    }

    func testTemperatureBaselineUsesSevenSeparatePriorDaysOfTheSameSourceOnly() throws {
        let c = try calendar(), today = try instant("2026-02-03T06:00:00Z")
        func day(_ d: Int) -> Date { c.date(byAdding: .day, value: -d, to: today)! }
        let target = (today, ["samsung": 35.0])
        var history = [14,12,10,8,6,4,2].map { (day($0), ["samsung": 33.0]) }
        XCTAssertEqual(HealthTrendSeries.temperatureDeltas(nights: history + [target], calendar: c).first?.value, 2)
        history.removeLast()
        let ineligible = [(day(15), ["samsung": 32.0]), (day(1), ["wear": 33.0])]
        XCTAssertTrue(HealthTrendSeries.temperatureDeltas(nights: history + ineligible + [target],
            calendar: c).filter { $0.end == today }.isEmpty)
        let duplicate = [(day(1), ["samsung": 33.0]), (day(1), ["samsung": 34.0])]
        XCTAssertTrue(HealthTrendSeries.temperatureDeltas(nights: history + duplicate + [target], calendar: c).isEmpty)
        let week = try XCTUnwrap(HealthTrendSeries.monthHistoryBounds(now: today, calendar: c, weekTemperature: true))
        XCTAssertLessThanOrEqual(week.sleepFloorMs, Int64(day(21).timeIntervalSince1970 * 1_000))
        XCTAssertGreaterThan(week.sleepFloorMs, Int64(day(24).timeIntervalSince1970 * 1_000))
    }

    func testExtendedHistoryKeyFollowsVisibleMetricAndPublishedContent() {
        let source = UUID(), first = HealthDashboardSnapshotVersion(authorization: UUID(), content: UUID())
        let second = HealthDashboardSnapshotVersion(authorization: first.authorization, content: UUID())
        func request(_ m: HealthTrendMetric, _ p: HealthTrendPeriod, _ v: HealthDashboardSnapshotVersion)
            -> HealthTrendHistoryRequest? {
            HealthTrendHistoryRequest(metric: m, period: p, version: v, visibility: source, retry: 0)
        }
        XCTAssertNil(request(.steps, .month, first)); XCTAssertNil(request(.temp, .day, first))
        XCTAssertNil(request(.energy, .week, first))
        XCTAssertNotNil(request(.temp, .week, first))
        XCTAssertNotEqual(request(.temp, .week, first), request(.temp, .month, first))
        XCTAssertEqual(request(.energy, .month, first), request(.energy, .month, first))
        XCTAssertNotEqual(request(.energy, .month, first), request(.energy, .month, second))
    }

    func testSemanticIsolationAndNoFictitiousEnergy() throws {
        let now = try instant("2026-02-03T18:00:00Z"), c = try calendar()
        let stamp = Int64(now.timeIntervalSince1970*1000)
        func rec(_ kind: String, _ values: [String:Double], _ source: String = "wear") -> HealthRecord {
            .init(id:UUID().uuidString,kind:kind,startMs:stamp,endMs:stamp,values:values,source:source,quality:"measured")
        }
        let rows = [rec("calories",["kcal":150,"includesBmr":1]),rec("calories",["kcal":99]),
                    rec("hrv",["sdnnMs":52]),rec("heartRate",["bpm":60]),
                    rec("stress",["stressIndexV2":60]),rec("skinTemp",["celsius":32])]
        func values(_ metric: HealthTrendMetric) -> [Double] {
            HealthTrendSeries.observations(records:rows,nights:[],energy:[],metric:metric,now:now,calendar:c).map(\.value)
        }
        XCTAssertTrue(values(.activeKcal).isEmpty); XCTAssertTrue(values(.energy).isEmpty)
        XCTAssertTrue(values(.rmssd).isEmpty); XCTAssertEqual(values(.sdnn),[52]); XCTAssertEqual(values(.heart),[60])
        XCTAssertTrue(values(.stress).isEmpty); XCTAssertTrue(values(.temp).isEmpty); XCTAssertTrue(values(.resting).isEmpty)
    }
    func testDailyMetricDoesNotPretendToHaveAnHourlyTimeAndRangePreservesExtrema() throws {
        let now = try instant("2026-02-03T18:00:00Z"), c = try calendar()
        let a = now.addingTimeInterval(-900)
        let rows: [HealthTrendObservation] = [
            .init(.energy,"loxis",a,82,basis:.dayValue),.init(.heart,"samsung",a,50),
            .init(.heart,"samsung",a.addingTimeInterval(20),100)]
        XCTAssertTrue(HealthTrendSeries.slots(rows,metric:.energy,source:"loxis",period:.day,now:now,calendar:c)
                         .allSatisfy{$0.value == nil})
        let day = try XCTUnwrap(HealthTrendSeries.slots(rows,metric:.heart,source:"samsung",period:.week,now:now,calendar:c).last)
        XCTAssertEqual(day.minimum,50); XCTAssertEqual(day.maximum,100); XCTAssertEqual(day.value,75)
    }

    func testMeasuredOxygenLowQualityIsVisibleButNotAStatisticInAnyPeriod() throws {
        let now = try instant("2026-02-03T18:00:00Z"), c = try calendar()
        let end = Int64(now.timeIntervalSince1970 * 1_000)
        func oxygen(_ offset: Int64, _ value: Double, _ accuracy: Double) -> HealthRecord {
            .init(id: UUID().uuidString,kind:"spo2",startMs:end-offset,endMs:end-offset,
                  values:["percent":value,"accuracy":accuracy],source:"samsung",quality:"measured")
        }
        let marked = oxygen(4000,97,0), good = oxygen(2000,98,2), error = oxygen(1000,96,-1)
        for period in HealthTrendPeriod.allCases {
            for samples in [[marked], [good, marked, marked, error]] {
                let observations = HealthTrendSeries.observations(records:samples,nights:[],energy:[],
                    metric:.oxygen,now:now,calendar:c)
                let slots = HealthTrendSeries.slots(observations,metric:.oxygen,source:"samsung",period:period,now:now,calendar:c)
                XCTAssertEqual(slots.flatMap(\.flagged).map(\.value), [97])
                XCTAssertEqual(slots.compactMap(\.value), samples.count == 1 ? [] : [98])
                XCTAssertEqual(slots.compactMap(\.minimum), samples.count == 1 ? [] : [98])
            }
        }
    }
    func testRecordedTemperatureAndEnergyDoNotImpersonateBaselinesOrActiveCalories() throws {
        let now = try instant("2026-02-03T18:00:00Z"), c = try calendar()
        let t = Int64(now.timeIntervalSince1970 * 1_000)
        func row(_ k: String, _ values: [String:Double], _ q: String = "measured", _ offset: Int64 = 0) -> HealthRecord {
            .init(id:UUID().uuidString,kind:k,startMs:t-10000-offset,endMs:t-offset,values:values,source:"wear",quality:q)
        }
        let total = row("calories",["kcal":24,"includesBmr":1],"estimated")
        let records = [row("skinTemp",["celsius":32.9,"ambientCelsius":19]),
                       row("skinTemp",["ambientCelsius":18]), total, total,
                       row("calories",["kcal":8,"includesBmr":0],"estimated"),
                       row("calories",["kcal":4,"active":1],"estimated",120000),
                       row("calories",["kcal":19,"includesBmr":1,"active":1]),
                       row("calories",["kcal":33])]
        func plotted(_ m: HealthTrendMetric, _ p: HealthTrendPeriod) -> [Double] {
            let obs = HealthTrendSeries.observations(records:records,nights:[],energy:[],metric:m,now:now,calendar:c)
            return HealthTrendSeries.slots(obs,metric:m,source:"wear",period:p,now:now,calendar:c).compactMap(\.value)
        }
        for period in HealthTrendPeriod.allCases {
            XCTAssertEqual(plotted(.wristTemp,period),[32.9])
            XCTAssertEqual(plotted(.temp,period),[])
            XCTAssertEqual(plotted(.totalKcal,period),[24])
            XCTAssertEqual(plotted(.activeKcal,period),[12])
        }
        XCTAssertEqual(HealthTrendMetric.metrics(for:"skinTemp").first, .wristTemp)
        XCTAssertEqual(HealthTrendMetric.metrics(for:"calories").first, .totalKcal)
    }
    func testVisibleSourcesFollowDisplayedPeriodAndDoNotMixImportedOrStaleSamsungData() throws {
        let now = try instant("2026-02-03T18:00:00Z"), c = try calendar()
        let rows: [HealthTrendObservation] = [.init(.steps,"wear",now,370,basis:.dayCounter),
            .init(.steps,"apple:deviceA",now,125,basis:.delta),
            .init(.steps,"samsung",now.addingTimeInterval(-20*86400),670,basis:.delta)]
        XCTAssertEqual(HealthTrendSeries.visibleSources(rows,metric:.steps,period:.week,now:now,calendar:c),["wear","apple:deviceA"])
        XCTAssertEqual(HealthTrendSeries.visibleSources(rows,metric:.steps,period:.day,now:now,calendar:c),["wear","apple:deviceA"])
        XCTAssertEqual(HealthTrendSeries.visibleSources(rows,metric:.steps,period:.month,now:now,calendar:c),
                       ["wear","apple:deviceA","samsung"])
        for period in [HealthTrendPeriod.week,.month] {
            let slots = HealthTrendSeries.slots(rows,metric:.steps,source:"wear",period:period,now:now,calendar:c)
            let measured = try XCTUnwrap(slots.last)
            XCTAssertEqual(measured.value,370)
            XCTAssertEqual(measured.barInterval.duration, (measured.end.timeIntervalSince(measured.id)) * 0.66, accuracy:0.01)
            XCTAssertTrue(measured.barInterval.contains(measured.midpoint))
            XCTAssertTrue(slots.dropLast().allSatisfy { $0.value == nil })
        }
    }
    func testSessionAndProviderSeriesUseTheirOwnUnitsAndCivilDays() throws {
        let now = try instant("2026-02-03T18:00:00Z"), c = try calendar()
        let t = Int64(now.timeIntervalSince1970 * 1_000)
        func row(_ k: String,_ vals: [String:Double],_ source: String) -> HealthRecord {
            .init(id: UUID().uuidString, kind: k, startMs:t, endMs:t, values:vals,
                  source:source, quality:"measured", googleAccountNamespace:source == "googleHealth" ? "test" : nil)
        }
        let records = [row("respiratoryRate",["breathsPerMinute":16,"calendarYear":2026,
                                              "calendarMonth":2,"calendarDay":3],"googleHealth"),
                       row("vo2Max",["mlKgMin":41],"appleHealthImport"),
                       row("breathing",["durationSec":180],"wear"), row("sweatLoss",["sweatLossMl":350],"samsung")]
        let expected: [(HealthTrendMetric,String,Double)] = [
            (.breathing,"wear",180), (.sweatLoss,"samsung",350), (.vo2Max,"apple",41), (.respiratoryRate,"google",16)]
        for (m,src,val) in expected {
            let obs = HealthTrendSeries.observations(records:records,nights:[],energy:[],metric:m,now:now,calendar:c)
            for period in HealthTrendPeriod.allCases {
                let vals = HealthTrendSeries.slots(obs,metric:m,source:src,period:period,now:now,calendar:c).compactMap(\.value)
                XCTAssertEqual(vals, m == .respiratoryRate && period == .day ? [] : [val])
            }
        }
    }
    func testStressHRVAppearsWithoutDoubleCountingSameSourceReading() throws {
        let now = try instant("2026-02-03T18:00:00Z"), c = try calendar()
        let t = Int64(now.timeIntervalSince1970 * 1_000)
        let stress = HealthRecord(id: UUID().uuidString.lowercased(), kind: "stress",
            startMs: t-60_000, endMs:t,
            values:["rmssdMs":42,"sdnnMs":55,"stressAutomaticHrvOnly":1,"stressBaselinePairs":0,"baselineSessions":0],
            source:"wear",quality:"unknown")
        let hrv = HealthRecord(id: UUID().uuidString.lowercased(), kind:"hrv",startMs:t-60_000,endMs:t,
            values:["rmssdMs":44],source:"wear",quality:"measured")
        let samsung = HealthRecord(id: UUID().uuidString.lowercased(), kind:"hrv",startMs:t-60_000,endMs:t,
            values:["rmssdMs":60],source:"samsung",quality:"measured")
        let isolated = HealthTrendSeries.observations(records:[stress,samsung],nights:[],energy:[],
            metric:.rmssd,now:now,calendar:c)
        XCTAssertEqual(isolated.filter{$0.source=="wear"}.map(\.value),[42])
        let adjacent = HealthTrendSeries.observations(records:[stress,hrv,samsung],nights:[],energy:[],
            metric:.rmssd,now:now,calendar:c)
        XCTAssertEqual(adjacent.filter{$0.source=="wear"}.map(\.value),[44])
        XCTAssertEqual(adjacent.filter{$0.source=="samsung"}.map(\.value),[60])
        let sdnn = HealthTrendSeries.observations(records:[stress,hrv],nights:[],energy:[],
            metric:.sdnn,now:now,calendar:c)
        XCTAssertEqual(sdnn.map(\.value),[55])
    }

    func testValidatedArchivedVitalsRemainSeparatedByFileSource() throws {
        let now = try instant("2026-02-03T18:00:00Z"), c = try calendar()
        let t = Int64(now.timeIntervalSince1970 * 1_000)
        let src = UUID().uuidString.lowercased()
        func record(_ kind:String,_ values:[String:Double],_ archive:String?) -> HealthRecord {
            .init(id:UUID().uuidString.lowercased(),kind:kind,startMs:t,endMs:t,
                  values:values,source:"fileImport",quality:"measured",importSourceID:archive)
        }
        let samples = [record("spo2",["percent":97],src),record("spo2",["percent":82],nil),
                       record("hrv",["sdnnMs":35],src),record("vo2Max",["mlKgMin":42],src)]
        for (metric,value) in [(HealthTrendMetric.oxygen,97.0),(.sdnn,35.0),(.vo2Max,42.0)] {
            let rows = HealthTrendSeries.observations(records:samples,nights:[],energy:[],metric:metric,now:now,calendar:c)
            XCTAssertEqual(rows.map(\.source),["file:"+src])
            XCTAssertEqual(rows.map(\.value),[value])
            for period in HealthTrendPeriod.allCases {
                XCTAssertEqual(HealthTrendSeries.slots(rows,metric:metric,source:"file:"+src,period:period,now:now,calendar:c).compactMap(\.value),[value])
            }
        }
    }
}
