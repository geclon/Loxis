import XCTest
import Foundation
#if canImport(PDFKit)
import PDFKit
#endif
@testable import WearProxy

final class GoogleHealthMappingTests: XCTestCase {
    private let startString = "2024-11-14T01:00:00Z"
    private let endString = "2024-11-14T01:00:30Z"
    private var sampleDate: Date { ISO8601DateFormatter().date(from: startString)! }
    private var utc: TimeZone { TimeZone(secondsFromGMT: 0)! }

    private func data(_ object: [String: Any]) throws -> Data {
        try JSONSerialization.data(withJSONObject: object, options: [.sortedKeys])
    }

    private func map(_ object: [String: Any], _ metric: GoogleHealthMetric,
                     account: String = "123456789") throws -> HealthRecord? {
        GoogleHealthMapper.map(try data(object), metric: metric, accountID: account,
            start: sampleDate.addingTimeInterval(-3600), end: sampleDate.addingTimeInterval(2 * 86400), timeZone: utc)
    }

    private func named(_ metric: GoogleHealthMetric, _ id: String = "one") -> String {
        "users/me/dataTypes/\(metric.typeID)/dataPoints/\(id)"
    }

    private func inbox() -> (HealthInbox, URL) {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        return (HealthInbox(dir), dir)
    }

    func testStableUUIDAcrossTargets() {
        // SHA256("3:abc4:spo23:xyz") first 128 bits, UUIDv8 version and RFC variant.
        XCTAssertEqual(GoogleHealthMapper.identifier(account: "abc", metric: .spo2, name: "xyz"),
                       "1f9706a5-7b43-8c9b-92cd-c2a4a4f50ec8")
    }

    func testUnnamedPointIdentityAndSourceIsolation() throws {
        func spo2(_ value: Any, source: String = "Watch A") -> [String: Any] {
            ["oxygenSaturation": ["sampleTime": ["physicalTime": startString], "percentage": value],
             "dataSource": ["device": ["displayName": source]]]
        }
        let a = try XCTUnwrap(map(spo2(97.0), .spo2))
        let correction = try XCTUnwrap(map(spo2(96.0), .spo2))
        XCTAssertEqual(a.id, correction.id)
        XCTAssertNotEqual(a.id, try map(spo2(97.0), .spo2, account: "987654321")?.id)
        XCTAssertNotEqual(a.id, try map(spo2(97.0, source: "Watch B"), .spo2)?.id)
        XCTAssertEqual(a.source, "googleHealth")
        XCTAssertEqual(a.values["percent"], 97)
        let invalidValues: [Any] = [101.0, -1.0, true, "nan", "inf", NSNull()]
        for invalid in invalidValues {
            XCTAssertNil(try map(spo2(invalid), .spo2))
        }
        let row = try XCTUnwrap(map(["heartRateVariability": ["sampleTime": ["physicalTime": startString],
            "rootMeanSquareOfSuccessiveDifferencesMilliseconds": 42.0]], .hrv))
        XCTAssertEqual(row.values["rmssdMs"], 42)
        XCTAssertNil(row.values["sdnnMs"])
        XCTAssertTrue(HealthExportPlan.samples(row).isEmpty)
        XCTAssertTrue(HealthExportPlan.samples(a).isEmpty)
    }

    func testVerifiedAccountScopeDoesNotMixLatestOrAnonymousHistory() throws {
        let accountA = "123456789", accountB = "987654321"
        func point(_ timestamp: String, percent: Int) -> [String: Any] {
            ["name": named(.spo2, "same-server-name"), "oxygenSaturation": [
                "sampleTime": ["physicalTime": timestamp], "percentage": percent]]
        }
        let a = try XCTUnwrap(map(point("2024-11-14T01:10:00Z", percent: 98), .spo2, account: accountA))
        let b = try XCTUnwrap(map(point("2024-11-14T01:09:00Z", percent: 93), .spo2, account: accountB))
        let aOwner = GoogleHealthMapper.accountNamespace(accountA), bOwner = GoogleHealthMapper.accountNamespace(accountB)
        XCTAssertNotEqual(aOwner, bOwner)
        XCTAssertEqual(a.googleAccountNamespace, aOwner); XCTAssertEqual(b.googleAccountNamespace, bOwner)
        XCTAssertNotEqual(a.id, b.id)
        XCTAssertEqual(a.id, try map(point("2024-11-14T01:10:00Z", percent: 97), .spo2, account: accountA)?.id)
        // A legacy row's prior ID cannot become an owned record even when the
        // server name and account happen to match. No relabelling of old values.
        let oldID = GoogleHealthMapper.identifier(account: accountA, metric: .spo2, name: "named:same-server-name")
        let anonymous = HealthRecord(id: oldID, kind: a.kind, startMs: a.startMs, endMs: a.endMs,
            values: ["percent": 100], source: a.source, quality: a.quality)
        XCTAssertNotEqual(oldID, a.id)
        XCTAssertEqual(a.googleLegacyRecordID, oldID)
        XCTAssertNotEqual(b.googleLegacyRecordID, oldID)
        XCTAssertNoThrow(try anonymous.validate()) // preserved on disk, excluded from every account
        let all = [a,b,anonymous]
        XCTAssertEqual(GoogleHealthMapper.recordsForAccount(all, namespace: aOwner).map(\.id), [a.id])
        let bHistory = GoogleHealthMapper.recordsForAccount(all, namespace: bOwner)
        XCTAssertEqual(bHistory.max(by: { $0.endMs < $1.endMs })?.values["percent"], 93)
        XCTAssertEqual(bHistory.map(\.id), [b.id])
        XCTAssertTrue(GoogleHealthMapper.recordsForAccount(all, namespace: nil).isEmpty)
        XCTAssertTrue(GoogleHealthMapper.recordsForAccount(all, namespace: "invalid").isEmpty)

        let forgedNative = HealthRecord(id: UUID().uuidString.lowercased(), kind: "spo2", startMs: a.startMs,
            endMs: a.endMs, values: ["percent": 96], source: "wear", quality: "measured", googleAccountNamespace: aOwner)
        XCTAssertThrowsError(try forgedNative.validate())
        XCTAssertThrowsError(try HealthWire.records(forgedNative))
    }

    func testWorkoutDedupOnlyWithinSelectedVerifiedAccount() throws {
        let point: [String: Any] = ["dataPointName": named(.exercise, "same-session"), "exercise": [
            "exerciseType": "RUNNING", "interval": ["startTime": startString, "endTime": "2024-11-14T01:30:00Z"],
            "metricsSummary": ["distanceMillimeters": 5_000_000]]]
        let a = try XCTUnwrap(map(point, .exercise, account: "123456789"))
        let b = try XCTUnwrap(map(point, .exercise, account: "987654321"))
        let native = HealthRecord(id: UUID().uuidString.lowercased(), kind: a.kind, startMs: a.startMs, endMs: a.endMs,
            values: ["workoutType": 1, "durationSec": 1800], source: "wear", quality: "measured")
        XCTAssertNotEqual(a.id, b.id)
        XCTAssertEqual(GoogleHealthMapper.canonicalWorkouts([a,b], namespace: b.googleAccountNamespace).map(\.id), [b.id])
        // Another owner's equally overlapping workout cannot introduce
        // ambiguity or suppress the selected account's native duplicate.
        XCTAssertEqual(GoogleHealthMapper.canonicalWorkouts([a,b,native], namespace: a.googleAccountNamespace).map(\.id), [native.id])
        XCTAssertEqual(GoogleHealthMapper.canonicalWorkouts([a,b,native], namespace: b.googleAccountNamespace).map(\.id), [native.id])
        XCTAssertEqual(GoogleHealthMapper.canonicalWorkouts([a,b,native], namespace: nil).map(\.id), [native.id])
    }

    func testDateAndMeasuredVO2MaxValidation() throws {
        let rhr = ["dailyRestingHeartRate": ["date": ["year": 2024, "month": 11, "day": 14], "beatsPerMinute": "64"]] as [String: Any]
        let row = try XCTUnwrap(map(rhr, .restingHeartRate))
        XCTAssertEqual(row.kind, "restingHeartRate")
        XCTAssertEqual(row.values["bpm"], 64)
        XCTAssertNil(try map(["dailyRespiratoryRate": ["date": ["year": 2024, "month": 2, "day": 30], "breathsPerMinute": 15]], .respiratoryRate))
        let resp = try XCTUnwrap(map(["dailyRespiratoryRate": ["date": ["year": 2024, "month": 11, "day": 14],
            "breathsPerMinute": 14.5]], .respiratoryRate))
        XCTAssertEqual(resp.values["breathsPerMinute"], 14.5)
        func vo2(_ method: String) -> [String: Any] {
            ["vo2Max": ["sampleTime": ["physicalTime": startString], "vo2Max": 44.0, "measurementMethod": method]]
        }
        XCTAssertEqual(try map(vo2("METABOLIC_CART"), .vo2Max)?.values["mlKgMin"], 44)
        XCTAssertNil(try map(vo2("FITNESS_TEST"), .vo2Max))
        XCTAssertNil(try map(vo2("MEASUREMENT_METHOD_UNSPECIFIED"), .vo2Max))
    }

    func testLocalUpsertCorrectionTombstonesAndWireRejection() throws {
        let (db, dir) = inbox(); defer { try? FileManager.default.removeItem(at: dir) }
        func spo2(_ v: Int) throws -> HealthRecord {
            try XCTUnwrap(map(["oxygenSaturation": ["sampleTime": ["physicalTime": startString],
                "percentage": v]], .spo2))
        }
        let a = try spo2(96), b = try spo2(97)
        XCTAssertTrue(try db.commitGoogle(a))
        XCTAssertFalse(try db.commitGoogle(a))
        XCTAssertEqual(try db.record(a.id)?.values["googleRevision"], 1)
        XCTAssertTrue(try db.commitGoogle(b))
        XCTAssertEqual(try db.record(a.id)?.values["googleRevision"], 2)
        XCTAssertEqual(try db.record(a.id)?.values["percent"], 97)
        XCTAssertEqual(try db.summaries().count, 1)
        XCTAssertEqual(try db.summaries().first?.googleAccountNamespace, a.googleAccountNamespace)
        XCTAssertThrowsError(try db.commit(a)) // existing BLE commit path cannot inject local source
        XCTAssertThrowsError(try HealthWire.records(b))
        let raw = try JSONSerialization.jsonObject(with: HealthWire.encode(b))
        let wire = try data(["type": "records", "v": 1, "records": [raw]])
        XCTAssertThrowsError(try HealthWire.decodeRecords(wire))
        try db.delete(id: a.id)
        XCTAssertFalse(try db.commitGoogle(b))
        XCTAssertNil(try db.record(a.id))
    }

    func testGoogleSleepIntervalsAndScoreIsolation() throws {
        let (db, dir) = inbox(); defer { try? FileManager.default.removeItem(at: dir) }
        let stages: [[String: Any]] = [
            ["startTime": "2024-11-14T01:00:00Z", "endTime": "2024-11-14T01:10:00Z", "type": "LIGHT"],
            ["startTime": "2024-11-14T01:12:00Z", "endTime": "2024-11-14T01:20:00Z", "type": "DEEP"],
            ["startTime": "2024-11-14T01:20:00Z", "endTime": "2024-11-14T01:30:00Z", "type": "REM"]
        ]
        func sleep(_ stages: [[String: Any]]) -> [String: Any] {
            ["dataPointName": named(.sleep), "sleep": [
                "interval": ["startTime": startString, "endTime": "2024-11-14T01:30:00Z"],
                "type": "STAGES", "stages": stages]]
        }
        let row = try XCTUnwrap(map(sleep(stages), .sleep))
        let windows = GoogleHealthMapper.sleepWindows(row)
        XCTAssertEqual(windows.map(\.stage), [.light, .deep, .rem])
        XCTAssertEqual(windows[1].start.timeIntervalSince(windows[0].end), 120)
        XCTAssertFalse(row.isSleepFeature)
        XCTAssertTrue(try db.commitGoogle(row))
        XCTAssertTrue(db.scoreEligibleIDs(rows: try db.summaries(), peer: UUID().uuidString).isEmpty)
        XCTAssertTrue(HealthSleepExportPlan.samples(windows, includeSleepStages: true).isEmpty)
        let corrected = try XCTUnwrap(map(sleep(Array(stages.prefix(2))), .sleep))
        XCTAssertEqual(corrected.id, row.id)
        XCTAssertTrue(try db.commitGoogle(corrected))
        XCTAssertEqual(try db.summaries().count, 1)
        XCTAssertEqual(GoogleHealthMapper.sleepWindows(try XCTUnwrap(db.record(row.id))).count, 2)
        var invalid = stages
        invalid[1]["startTime"] = "2024-11-14T01:05:00Z"
        XCTAssertNil(try map(sleep(invalid), .sleep))
    }

    func testExplicitNamedSleepDowngradeAndMalformedRetain() throws {
        let interval = ["startTime": startString, "endTime": "2024-11-14T01:30:00Z"]
        let stage = ["startTime": startString, "endTime": "2024-11-14T01:30:00Z", "type": "REM"]
        func action(_ object: [String: Any], metric: GoogleHealthMetric = .sleep) throws -> GoogleHealthMapAction {
            GoogleHealthMapper.action(try data(object), metric: metric, accountID: "123456789",
                start: sampleDate.addingTimeInterval(-3600), end: sampleDate.addingTimeInterval(7200), timeZone: utc)
        }
        let initial: [String: Any] = ["dataPointName": named(.sleep), "sleep": ["type": "STAGES", "interval": interval, "stages": [stage]]]
        guard case .upsert(let row) = try action(initial) else { return XCTFail("Expected stages") }
        let downgrade: [String: Any] = ["dataPointName": named(.sleep), "sleep": ["type": "CLASSIC", "interval": interval]]
        XCTAssertEqual(try action(downgrade), .invalidate(id: row.id, kind: GoogleHealthMapper.sleepKind, accountNamespace: try XCTUnwrap(row.googleAccountNamespace)))
        XCTAssertEqual(try action(["sleep": ["type": "CLASSIC", "interval": interval]]), .skip)
        XCTAssertEqual(try action(["dataPointName": named(.sleep), "sleep": ["type": "CLASSIC", "interval": ["startTime": "bad"]]]), .skip)
        XCTAssertEqual(try action(["dataPointName": named(.sleep), "sleep": ["type": "CLASSIC", "interval": interval, "stages": [stage]]]), .skip)
        XCTAssertEqual(try action(["dataPointName": named(.sleep), "sleep": ["type": "STAGES", "interval": interval, "stages": []]]), .skip)
        let validWorkout: [String: Any] = ["dataPointName": named(.exercise), "exercise": [
            "exerciseType": "RUNNING", "interval": interval, "metricsSummary": ["distanceMillimeters": 500_000]]]
        guard case .upsert(let workout) = try action(validWorkout, metric: .exercise) else { return XCTFail("Expected workout") }
        let unsupported: [String: Any] = ["dataPointName": named(.exercise), "exercise": [
            "exerciseType": "YOGA", "interval": interval, "metricsSummary": [:]]]
        XCTAssertEqual(try action(unsupported, metric: .exercise), .invalidate(id: workout.id, kind: "workoutSessionV1", accountNamespace: try XCTUnwrap(workout.googleAccountNamespace)))
        XCTAssertEqual(try action(["dataPointName": named(.exercise), "exercise": [
            "exerciseType": "BAD_ENUM", "interval": interval, "metricsSummary": [:]]], metric: .exercise), .skip)
    }

    func testDailySummaryDateIdentityStableAcrossTimeZones() throws {
        let point = try data(["dailyRestingHeartRate": ["date": ["year": 2024, "month": 11, "day": 14],
            "beatsPerMinute": "64"]])
        func importDay(_ tz: TimeZone) throws -> HealthRecord {
            try XCTUnwrap(GoogleHealthMapper.map(point, metric: .restingHeartRate, accountID: "123",
                start: sampleDate.addingTimeInterval(-86400), end: sampleDate.addingTimeInterval(86400), timeZone: tz))
        }
        let a = try importDay(TimeZone(secondsFromGMT: 14 * 3600)!)
        let b = try importDay(TimeZone(secondsFromGMT: -10 * 3600)!)
        XCTAssertEqual(a, b)
        let day = try XCTUnwrap(GoogleHealthMapper.calendarDate(a))
        XCTAssertEqual(day.year, 2024); XCTAssertEqual(day.month, 11); XCTAssertEqual(day.day, 14)
        XCTAssertEqual(a.startMs, GoogleHealthMapper.calendarAnchorMs(day))
    }

    func testGoogleWorkoutActiveDurationAndPhysicalStartBounds() throws {
        func point(_ active: Any?, start: String = startString) throws -> Data {
            var exercise: [String: Any] = ["exerciseType": "RUNNING",
                "interval": ["startTime": start, "endTime": "2024-11-14T01:30:00Z"],
                "metricsSummary": ["distanceMillimeters": 5_000_000]]
            if let active { exercise["activeDuration"] = active }
            return try data(["dataPointName": named(.exercise), "exercise": exercise])
        }
        func mapped(_ active: Any?, start: String = startString) throws -> HealthRecord? {
            GoogleHealthMapper.map(try point(active, start: start), metric: .exercise, accountID: "123456789",
                start: sampleDate, end: sampleDate.addingTimeInterval(3600), timeZone: utc)
        }
        let workout = try XCTUnwrap(mapped("1500.5s"))
        let summary = try XCTUnwrap(WorkoutSessionSummary.parse(workout))
        XCTAssertEqual(summary.durationSec, 1800)
        XCTAssertEqual(summary.activeDurationMs, 1_500_500)
        XCTAssertEqual(summary.paceSecondsPerKm ?? 0, 300.1, accuracy: 0.01)
        let unknown = try XCTUnwrap(mapped(nil))
        XCTAssertNil(WorkoutSessionSummary.parse(unknown)?.paceSecondsPerKm)
        XCTAssertNil(WorkoutSessionSummary.parse(unknown)?.averageSpeedKmh)
        XCTAssertNil(try mapped("1801s"))
        XCTAssertNil(try mapped("-1s"))
        XCTAssertNil(try mapped("1e2s"))
        XCTAssertNil(try mapped(nil, start: "2024-11-14T00:59:59Z"))
        // Same physical start in a different observed source offset remains valid.
        XCTAssertNotNil(try mapped("1500s", start: "2024-11-14T05:00:00+04:00"))
    }

    func testECGScaleDurationAndUntrustedSignal() throws {
        func point(rate: Int, factor: Int, samples: [Int], result: String = "UNREADABLE") -> [String: Any] {
            ["name": named(.ecg), "electrocardiogram": [
                "interval": ["startTime": startString, "endTime": startString],
                "samplingFrequencyHertz": rate, "millivoltsScalingFactor": factor,
                "waveformSamples": samples, "resultClassification": result, "beatsPerMinuteAvg": "70"]]
        }
        for rate in [250, 500] {
            var values = [Int](repeating: 0, count: rate * 30)
            values[0] = -1250; values[1] = 2500
            let row = try XCTUnwrap(map(point(rate: rate, factor: 2000, samples: values), .ecg))
            let trace = try ECGTrace(record: row)
            XCTAssertEqual(trace.samples[0], -625)
            XCTAssertEqual(trace.samples[1], 1250)
            XCTAssertEqual(trace.samples.count, rate * 30)
            XCTAssertEqual(trace.duration, 30)
            XCTAssertEqual(trace.rate, Double(rate))
            XCTAssertEqual(trace.sampleRange(from: 10, to: 20), (rate * 10)..<(rate * 20))
            XCTAssertTrue(trace.fromGoogleHealth)
            XCTAssertEqual(row.withoutPayload.googleAccountNamespace, row.googleAccountNamespace)
            XCTAssertEqual(row.withoutPayload.googleLegacyRecordID, row.googleLegacyRecordID)
            XCTAssertNil(trace.bpm)
            XCTAssertEqual(trace.processingDescription?.contains("Google Health"), true)
            XCTAssertEqual(EcgRhythmSummary.analyze(trace: trace).band, .inconclusive)
            XCTAssertTrue(HealthExportPlan.samples(row).isEmpty)
            XCTAssertNil(try map(point(rate: rate, factor: 0, samples: values), .ecg))
            XCTAssertNil(try map(point(rate: rate, factor: 2000, samples: Array(values.dropLast())), .ecg))
            values[0] = 1_000_000
            XCTAssertNil(try map(point(rate: rate, factor: 1, samples: values), .ecg))
        }
        XCTAssertNil(try map(point(rate: 256, factor: 2000, samples: Array(repeating: 0, count: 7680)), .ecg))
        // Provider says readable but flat/noise waveform: still no phantom rate.
        let flat = try XCTUnwrap(map(point(rate: 250, factor: 1000,
            samples: Array(repeating: 10, count: 7500), result: "NORMAL_SINUS_RHYTHM"), .ecg))
        XCTAssertNil(EcgRhythmSummary.analyze(record: flat)?.meanBPM)
    }

    func testCleanECGBothRatesAndPdfSource() throws {
        for rate in [250, 500] {
            var samples = [Int](repeating: 0, count: 30 * rate)
            var t = 0.5
            let sigma = 0.007 * Double(rate)
            let radius = Int((0.025 * Double(rate)).rounded())
            while t < 29.7 {
                let center = Int((t * Double(rate)).rounded())
                for offset in -radius...radius {
                    let pos = center + offset
                    if samples.indices.contains(pos) {
                        let x = Double(offset) / sigma
                        samples[pos] = Int((1200 * exp(-0.5 * x * x)).rounded())
                    }
                }
                t += 0.857
            }
            let row = try XCTUnwrap(map(["name": named(.ecg, "clean-\(rate)"), "electrocardiogram": [
                "interval": ["startTime": startString, "endTime": endString],
                "samplingFrequencyHertz": rate, "millivoltsScalingFactor": 1000,
                "waveformSamples": samples, "resultClassification": "NORMAL_SINUS_RHYTHM", "beatsPerMinuteAvg": "70"]], .ecg))
            let result = try XCTUnwrap(EcgRhythmSummary.analyze(record: row))
            XCTAssertEqual(result.band, .regular)
            XCTAssertEqual(result.meanBPM ?? 0, 70, accuracy: 2)
            XCTAssertGreaterThan(result.validRRCount, 25)
            let (db, dir) = inbox(); defer { try? FileManager.default.removeItem(at: dir) }
            XCTAssertTrue(try db.commitGoogle(row))
            for classification in ["ATRIAL_FIBRILLATION", "INCONCLUSIVE", "NOT_ANALYZED", "UNREADABLE", "UNKNOWN"] {
                let corrected = try XCTUnwrap(map(["name": named(.ecg, "clean-\(rate)"), "electrocardiogram": [
                    "interval": ["startTime": startString, "endTime": endString],
                    "samplingFrequencyHertz": rate, "millivoltsScalingFactor": 1000, "waveformSamples": samples,
                    "resultClassification": classification, "beatsPerMinuteAvg": "70"]], .ecg))
                XCTAssertEqual(corrected.id, row.id)
                XCTAssertNil(corrected.values["googleNormalRhythmEligible"])
                _ = try db.commitGoogle(corrected)
                let persisted = try XCTUnwrap(db.record(row.id))
                XCTAssertEqual(EcgRhythmSummary.analyze(record: persisted)?.band, .inconclusive)
                XCTAssertNil(EcgRhythmSummary.analyze(record: persisted)?.meanBPM)
                XCTAssertEqual(try ECGTrace(record: persisted).samples.count, rate * 30)
            }
            // The pre-release schema stored provider BPM for both AF and
            // normal. Missing explicit normal evidence must remain waveform-only.
            var legacyValues = row.values; legacyValues.removeValue(forKey: "googleNormalRhythmEligible")
            let legacy = HealthRecord(id: row.id, kind: row.kind, startMs: row.startMs, endMs: row.endMs,
                values: legacyValues, source: row.source, quality: row.quality, payloadBase64: row.payloadBase64,
                googleAccountNamespace: row.googleAccountNamespace, googleLegacyRecordID: row.googleLegacyRecordID)
            XCTAssertNil(EcgRhythmSummary.analyze(record: legacy)?.meanBPM)
            #if canImport(PDFKit) && canImport(CoreGraphics) && canImport(CoreText)
            let doc = try XCTUnwrap(PDFDocument(data: ECGWellnessPDF.make(record: row)))
            XCTAssertEqual(doc.pageCount, 1)
            let text = doc.string ?? ""
            XCTAssertTrue(text.contains("Google Health"))
            XCTAssertTrue(text.contains("\(rate) Hz"))
            XCTAssertTrue(text.contains("30.00 s"))
            XCTAssertTrue(text.contains("25 mm/s"))
            XCTAssertFalse(text.contains("Filtered wellness trace (baseline correction"))
            #endif
        }
    }

    func testPhoneImportWithoutWatchAndEraseRevokesGeneration() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let suite = "GoogleHealthFixture.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite); try? FileManager.default.removeItem(at: root) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        sync.setActiveGoogleAccount(account: "123456789")
        let token = sync.cloudImportAuthorization
        let row = try XCTUnwrap(map(["oxygenSaturation": ["sampleTime": ["physicalTime": startString],
            "percentage": 97]], .spo2))
        XCTAssertTrue(try sync.importGoogle(row, authorization: token))
        let snapshot = try sync.dashboardSnapshot()
        XCTAssertEqual(snapshot.summaries.map(\.source), ["googleHealth"])
        XCTAssertTrue(snapshot.analyticsRecords.isEmpty)
        XCTAssertTrue(snapshot.scoreEligibleIDs.isEmpty)
        try sync.erase()
        XCTAssertThrowsError(try sync.importGoogle(row, authorization: token))
    }

    func testWorkoutConfidentMatchAndBothImportOrders() throws {
        let cloudObject: [String: Any] = ["dataPointName": named(.exercise), "exercise": [
            "exerciseType": "RUNNING", "interval": ["startTime": startString, "endTime": "2024-11-14T01:30:00Z"],
            "metricsSummary": ["distanceMillimeters": 5_000_000, "caloriesKcal": 400, "averageHeartRateBeatsPerMinute": "142"]]]
        let cloud = try XCTUnwrap(map(cloudObject, .exercise))
        XCTAssertEqual(cloud.values["distanceMeters"], 5000)
        XCTAssertEqual(cloud.values["workoutType"], 1)
        let native = HealthRecord(id: UUID().uuidString.lowercased(), kind: "workoutSessionV1",
            startMs: cloud.startMs + 10_000, endMs: cloud.endMs - 10_000,
            values: ["workoutType": 1, "durationSec": 1780], source: "wear", quality: "measured")
        XCTAssertTrue(GoogleHealthMapper.matchesWorkout(native, cloud))
        XCTAssertEqual(GoogleHealthMapper.canonicalWorkouts([cloud, native], namespace: cloud.googleAccountNamespace).map(\.id), [native.id])
        var wrongFamily = cloudObject; wrongFamily["dataSourceFamily"] = "users/me/dataSourceFamilies/self-sources"
        XCTAssertNil(try map(wrongFamily, .exercise))
        for cloudFirst in [true, false] {
            let (db, dir) = inbox(); defer { try? FileManager.default.removeItem(at: dir) }
            if cloudFirst {
                try db.commitGoogle(cloud); try db.commit(native)
                try db.reconcileGoogleWorkoutLinks([native], accountNamespace: try XCTUnwrap(cloud.googleAccountNamespace))
            } else {
                try db.commit(native); try db.commitGoogle(db.linkGoogleWorkoutIfPossible(cloud))
            }
            let linked = try XCTUnwrap(db.record(cloud.id))
            XCTAssertEqual(linked.googleWorkoutLinkID, native.id)
            XCTAssertEqual(linked.googleWorkoutCanonicalID, cloudFirst ? cloud.id : native.id)
            XCTAssertEqual(GoogleHealthMapper.canonicalWorkouts(try db.summaries(), namespace: cloud.googleAccountNamespace).map(\.id), [native.id])
            XCTAssertEqual(HealthWorkoutExportPlan.samples(try db.summaries()).count, 1)
            XCTAssertTrue(HealthWorkoutExportPlan.samples([cloud]).isEmpty)
        }
        // Two plausible native candidates: never silently merge an ambiguous recording.
        let other = HealthRecord(id: UUID().uuidString.lowercased(), kind: native.kind, startMs: native.startMs,
            endMs: native.endMs, values: native.values, source: native.source, quality: native.quality)
        XCTAssertEqual(GoogleHealthMapper.canonicalWorkouts([cloud,native,other], namespace: cloud.googleAccountNamespace).count, 3)
        var linkedValues = cloud.values; linkedValues["googleWorkoutExportVersion"] = 1
        let linked = HealthRecord(id: cloud.id, kind: cloud.kind, startMs: cloud.startMs, endMs: cloud.endMs,
            values: linkedValues, source: cloud.source, quality: cloud.quality,
            googleWorkoutLinkID: native.id, googleWorkoutCanonicalID: native.id,
            googleAccountNamespace: cloud.googleAccountNamespace, googleLegacyRecordID: cloud.googleLegacyRecordID)
        XCTAssertEqual(GoogleHealthMapper.canonicalWorkouts([linked,native,other], namespace: cloud.googleAccountNamespace).count, 3)
        // A stored pair cannot be silently reassigned to a different native record.
        XCTAssertEqual(GoogleHealthMapper.canonicalWorkouts([linked,other], namespace: cloud.googleAccountNamespace).count, 2)
    }

    func testDelayedNativeExportPlansDoNotDependOnMostRecentWatch() throws {
        let suite = "DelayedWatchFixture.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let old = WatchCapabilities(manufacturer: "Samsung", model: "SM-L300", device: "old",
            osVersion: "16", sdkInt: 36, supportedMeasures: ["heartRate"], supportedSensors: [])
        let current = WatchCapabilities(manufacturer: "Google", model: "Pixel Watch 2", device: "new",
            osVersion: "17", sdkInt: 37, supportedMeasures: [], supportedSensors: [])
        let a = UUID().uuidString, b = UUID().uuidString
        let t = Int64(sampleDate.timeIntervalSince1970 * 1000)
        let row = HealthRecord(id: UUID().uuidString.lowercased(), kind: "heartRate", startMs: t, endMs: t,
                               values: ["bpm": 68], source: "samsung", quality: "measured")
        WatchCapabilitiesStore.save(old, peerID: a, defaults: defaults)
        let before = HealthExportPlan.samples(row)
        WatchCapabilitiesStore.save(current, peerID: b, defaults: defaults)
        XCTAssertEqual(WatchCapabilitiesStore.load(defaults: defaults)?.manufacturer, "Google")
        XCTAssertEqual(HealthExportPlan.samples(row), before)
        XCTAssertEqual(before.first?.value, 68)
    }

    @MainActor func testEcgLowerBoundOnlyServerPagesAndClientWindow() async throws {
        let service = GoogleHealthImportService()
        let (db, dir) = inbox(); defer { try? FileManager.default.removeItem(at: dir) }
        let start = sampleDate
        let end = start.addingTimeInterval(600)
        func fixture(_ t: String, id: String, amplitude: Int = 0) throws -> Data {
            var samples = [Int](repeating: 0, count: 7500)
            samples[0] = amplitude
            return try data(["name": named(.ecg, id), "electrocardiogram": [
                "interval": ["startTime": t, "endTime": t],
                "samplingFrequencyHertz": 250, "millivoltsScalingFactor": 1000, "waveformSamples": samples]])
        }
        // API results can include points newer than our requested end because
        // the server only supports >= start. A newer first page must not stop
        // pagination before older, in-range records arrive.
        let outside = try [
            fixture("2024-11-14T01:10:01Z", id: "newer"),
            fixture("2024-11-14T01:10:00Z", id: "exclusive-end"),
            fixture("2024-11-14T01:10:00.000000001Z", id: "exclusive-end-fractional"),
            fixture("2024-11-14T00:59:59Z", id: "older-overlaps"),
            fixture("2024-11-14T00:59:59.999999999Z", id: "older-fractional")
        ]
        let valid = try fixture(startString, id: "at-start", amplitude: 125)
        let correction = try fixture(startString, id: "at-start", amplitude: -125)
        var tokens = [String?]()
        func run(_ value: Data) async throws -> GoogleHealthImportSummary {
            try await service.syncPages(start: start, end: end, timeZone: utc, account: "123456789",
                scopes: [.ecg], page: { metric, token in
                    XCTAssertEqual(metric, .ecg)
                    tokens.append(token)
                    return GoogleHealthPage(points: token == nil ? outside : [value], nextPageToken: token == nil ? "older" : nil,
                                            accountID: "123456789")
                }, stillAllowed: { _ in true }, save: { try db.commitGoogle($0) })
        }
        let first = try await run(valid)
        XCTAssertEqual(first.imported, 1)
        XCTAssertEqual(first.skipped, outside.count)
        XCTAssertTrue(first.failedMetrics.isEmpty)
        XCTAssertEqual(tokens, [nil, "older"])
        let original = try XCTUnwrap(db.records().first)
        XCTAssertEqual(try ECGTrace(record: original).samples[0], 125)
        let second = try await run(correction)
        XCTAssertEqual(second.imported, 1)
        XCTAssertEqual(second.skipped, outside.count)
        XCTAssertEqual(try db.records().count, 1)
        let corrected = try XCTUnwrap(db.record(original.id))
        XCTAssertEqual(corrected.values["googleRevision"], 2)
        XCTAssertEqual(try ECGTrace(record: corrected).samples[0], -125)
        let replay = try await run(correction)
        XCTAssertEqual(replay.imported, 0)
        XCTAssertEqual(replay.skipped, outside.count + 1)
        XCTAssertEqual(try db.records().count, 1)
    }

    @MainActor func testPartialScopesPagingRetriesAndCancellation() async throws {
        let service = GoogleHealthImportService()
        let (db, dir) = inbox(); defer { try? FileManager.default.removeItem(at: dir) }
        let point = try data(["oxygenSaturation": ["sampleTime": ["physicalTime": startString], "percentage": 96]])
        var requested = [GoogleHealthMetric]()
        func run() async throws -> GoogleHealthImportSummary {
            try await service.syncPages(start: sampleDate.addingTimeInterval(-1), end: sampleDate.addingTimeInterval(600),
                timeZone: utc, account: "123", scopes: [.vitals], page: { metric, token in
                    requested.append(metric)
                    if metric == .hrv { throw GoogleHealthError.offline }
                    if metric == .spo2 {
                        return GoogleHealthPage(points: [point], nextPageToken: token == nil ? "next" : nil, accountID: "123")
                    }
                    return GoogleHealthPage(points: [], nextPageToken: nil, accountID: "123")
                }, stillAllowed: { _ in true }, save: { try db.commitGoogle($0) })
        }
        let first = try await run()
        XCTAssertEqual(first.imported, 1)
        XCTAssertEqual(first.skipped, 1)
        XCTAssertEqual(first.failedMetrics, ["hrv"])
        XCTAssertFalse(requested.contains(.sleep)); XCTAssertFalse(requested.contains(.ecg))
        let second = try await run()
        XCTAssertEqual(second.imported, 0)
        XCTAssertEqual(try db.summaries().count, 1)
        do {
            _ = try await service.syncPages(start: sampleDate.addingTimeInterval(-1), end: sampleDate.addingTimeInterval(600),
                timeZone: utc, account: "123", scopes: [.vitals], page: { _, _ in
                    GoogleHealthPage(points: [point], nextPageToken: nil, accountID: "different")
                }, stillAllowed: { _ in true }, save: { _ in XCTFail("Wrong account published"); return true })
            XCTFail("Expected cancellation")
        } catch let error as GoogleHealthError {
            XCTAssertEqual(error, .cancelled)
        }
    }
}
