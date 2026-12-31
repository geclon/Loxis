import Foundation
import XCTest
#if os(iOS) && canImport(HealthKit)
import HealthKit
#endif
@testable import WearProxy

final class AppleWorkoutDurationTests: XCTestCase {
    private let bundle = "org.example.workouts"
    private let start: Int64 = 1_700_000_000_000
    private let objectID = UUID(uuidString: "23f12b39-93de-43f2-80d7-d2dd0502aa3b")!

    private func sample(active: Double?, uuid: String? = nil) -> AppleHealthImportSchema.Sample {
        .init(kind: "workout", sourceBundle: bundle, startMs: start, endMs: start + 3_600_000,
              value: 1, unit: "mode", uuid: uuid, activeDurationSec: active)
    }

    private func shortcut(active: Double?, offsetMs: Int64 = 0) throws -> HealthRecord {
        var object: [String: Any] = ["kind": "workout", "sourceBundle": bundle, "startMs": start + offsetMs,
                                     "endMs": start + offsetMs + 3_600_000, "value": 1, "unit": "mode"]
        if let active { object["activeDurationSec"] = active }
        let data = try JSONSerialization.data(withJSONObject: ["v": 1, "samples": [object]])
        let rows = try AppleHealthImportSchema.parse(data, allowed: [bundle])
        return try XCTUnwrap(rows.first)
    }

    #if os(iOS) && canImport(HealthKit)
    func testDirectHealthKitWorkoutRetainsMeasuredActiveTimeAcrossPause() throws {
        let date = Date(timeIntervalSince1970: Double(start) / 1000)
        // Unsaved, synthetic HK object: no permission, protected data, or HealthKit writes.
        let workout = HKWorkout(activityType: .running, start: date, end: date.addingTimeInterval(3600),
                                duration: 2700, totalEnergyBurned: nil, totalDistance: nil, metadata: nil)
        let mapped = try XCTUnwrap(AppleHealthImportService.map(workout, sourceBundle: bundle))
        XCTAssertEqual(mapped.activeDurationSec, 2700)
        let row = try AppleHealthImportSchema.record(mapped, allowed: [bundle])
        XCTAssertEqual(row.id, AppleHealthImportSchema.hkID(workout.uuid))
        XCTAssertEqual(row.endMs - row.startMs, 3_600_000)
        let summary = try XCTUnwrap(WorkoutSessionSummary.parse(row))
        XCTAssertEqual(summary.presentedDurationSec, 2700)
    }
    func testUnpausedSubmillisecondWorkoutIsNotRejectedByTimestampRounding() throws {
        let date = Date(timeIntervalSince1970: Double(start) / 1000)
        let end = date.addingTimeInterval(1000.0004)
        let workout = HKWorkout(activityType: .running, start: date, end: end, duration: end.timeIntervalSince(date),
                                totalEnergyBurned: nil, totalDistance: nil, metadata: nil)
        let mapped = try XCTUnwrap(AppleHealthImportService.map(workout, sourceBundle: bundle))
        let row = try AppleHealthImportSchema.record(mapped, allowed: [bundle])
        XCTAssertEqual(row.endMs - row.startMs, 1_000_000)
        XCTAssertEqual(row.values["activeDurationSec"], 1000)
    }
    #endif

    func testShortcutRoundTripAndLegacyAbsenceNeverTurnElapsedIntoActive() throws {
        let row = try shortcut(active: 2700)
        XCTAssertEqual(row.values["durationSec"], 3600)
        XCTAssertEqual(row.values["activeDurationSec"], 2700)
        let stored = try JSONDecoder().decode(HealthRecord.self, from: JSONEncoder().encode(row))
        try stored.validate()
        let summary = try XCTUnwrap(WorkoutSessionSummary.parse(stored))
        XCTAssertEqual(summary.endDate.timeIntervalSince(summary.startDate), 3600)
        XCTAssertEqual(summary.durationSec, 3600)
        XCTAssertEqual(summary.activeDurationMs, 2_700_000)
        XCTAssertEqual(summary.presentedDurationSec, 2700)

        // A v1 anonymous Shortcut from before activeDurationSec existed.
        let legacy = try shortcut(active: nil)
        XCTAssertEqual(legacy.id, row.id, "Adding optional metadata must not create a second workout")
        XCTAssertNil(legacy.values["activeDurationSec"])
        let oldSummary = try XCTUnwrap(WorkoutSessionSummary.parse(legacy))
        XCTAssertEqual(oldSummary.durationSec, 3600)
        XCTAssertNil(oldSummary.activeDurationMs)
        XCTAssertNil(oldSummary.presentedDurationSec)
        XCTAssertEqual(WorkoutSessionSummary.totalPresentedDurationSec([summary]), 2700)
        XCTAssertNil(WorkoutSessionSummary.totalPresentedDurationSec([summary, oldSummary]))
        XCTAssertEqual(WorkoutSessionSummary.totalPresentedDurationSec([]), 0)
    }

    func testInvalidDurationRejectedByImporterAndStoredRowValidator() throws {
        let base = try shortcut(active: nil)
        for bad in [-1, 0, Double.nan, .infinity, 3600.001] {
            XCTAssertThrowsError(try AppleHealthImportSchema.record(sample(active: bad), allowed: [bundle]))
            var values = base.values
            values["activeDurationSec"] = bad
            let untrusted = HealthRecord(id: base.id, kind: base.kind, startMs: base.startMs, endMs: base.endMs,
                                         values: values, source: base.source, quality: base.quality,
                                         importSourceID: base.importSourceID)
            XCTAssertThrowsError(try untrusted.validate())
        }
        XCTAssertThrowsError(try shortcut(active: 3600.001))
        XCTAssertEqual(try shortcut(active: 3600).values["activeDurationSec"], 3600)
    }

    func testImportedPauseDoesNotChangeDedupOwnershipOrBecomeReexportable() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: url) }
        let phone = HealthPhoneSync(root: url)
        try phone.configureAppleImport(enabled: true, sources: [bundle])
        let generation = try phone.externalImportGeneration(source: "appleHealthImport")
        let apple = try AppleHealthImportSchema.record(sample(active: 2700, uuid: objectID.uuidString), allowed: [bundle])
        for count in [1, 0] {
            XCTAssertEqual(try phone.commitExternalImport([apple], generation: generation,
                                                         source: "appleHealthImport", appleRoute: .direct), count)
        }
        XCTAssertEqual(try phone.summaries().map(\.id), [apple.id])
        let native = HealthRecord(id: UUID().uuidString.lowercased(), kind: apple.kind,
                                  startMs: apple.startMs, endMs: apple.endMs,
                                  values: ["workoutType": 1, "durationSec": 2710, "activeDurationMs": 2_710_000],
                                  source: "wear", quality: "measured")
        for rows in [[apple, native], [native, apple]] {
            XCTAssertEqual(HealthLocalImportPolicy.visibleWorkouts(in: rows).map(\.id), [native.id])
            XCTAssertEqual(HealthWorkoutExportPlan.samples(rows).map(\.activeSeconds), [2710])
        }
        XCTAssertEqual(try XCTUnwrap(WorkoutSessionSummary.parse(native)).presentedDurationSec, 2710)
        XCTAssertTrue(HealthWorkoutExportPlan.samples([apple]).isEmpty)
        XCTAssertTrue(HealthExportPlan.samples(apple).isEmpty)
        XCTAssertTrue(HealthShortcutsSelection.localMeasured([apple]).isEmpty)
        XCTAssertThrowsError(try HealthWire.records(apple))
    }

    func testLegacyShortcutReplayEnrichesInPlaceAndKeepsNewWorkoutAtCapacity() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: url) }
        // Capacity reserves one of these three slots for a native watch record.
        // Replacing one of the two external rows must not consume a third slot.
        let phone = HealthPhoneSync(root: url, recordLimit: 3)
        try phone.configureAppleImport(enabled: true, sources: [bundle])
        let generation = try phone.externalImportGeneration(source: "appleHealthImport")
        let legacy = try shortcut(active: nil)
        let enriched = try shortcut(active: 2700)
        let other = try shortcut(active: 2400, offsetMs: 86_400_000)
        XCTAssertEqual(legacy.id, enriched.id)
        func commit(_ rows: [HealthRecord]) throws -> Int {
            try phone.commitExternalImport(rows, generation: generation, source: "appleHealthImport", appleRoute: .shortcut)
        }
        XCTAssertEqual(try commit([legacy]), 1)
        // Populate the summary cache before the update.
        let before = try phone.dashboardSnapshot()
        XCTAssertEqual(before.summaries, [legacy])
        XCTAssertNil(WorkoutSessionSummary.parse(try XCTUnwrap(phone.record(id: legacy.id)))?.presentedDurationSec)
        XCTAssertEqual(try commit([enriched, other]), 2)
        let after = try phone.dashboardSnapshot()
        XCTAssertNotEqual(after.contentRevision, before.contentRevision)
        XCTAssertEqual(Set(after.summaries.map(\.id)), [enriched.id, other.id])
        XCTAssertEqual(after.summaries.first(where: { $0.id == legacy.id }), enriched)
        XCTAssertEqual(try phone.record(id: legacy.id), enriched)
        XCTAssertEqual(WorkoutSessionSummary.parse(try XCTUnwrap(phone.record(id: legacy.id)))?.presentedDurationSec, 2700)
        XCTAssertEqual(try commit([legacy, other]), 0)
        XCTAssertEqual(try commit([enriched, other]), 0)
        XCTAssertEqual(try phone.record(id: legacy.id), enriched)
        XCTAssertEqual(try phone.summaries().count, 2)
    }

    func testLegacyAndMeasuredReplayInSameBatchCoalesceInEitherOrder() throws {
        let legacy = try shortcut(active: nil)
        let enriched = try shortcut(active: 2700)
        for batch in [[legacy, enriched], [enriched, legacy]] {
            let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            defer { try? FileManager.default.removeItem(at: url) }
            let phone = HealthPhoneSync(root: url, recordLimit: 2)
            try phone.configureAppleImport(enabled: true, sources: [bundle])
            let generation = try phone.externalImportGeneration(source: "appleHealthImport")
            // Only one external slot. The duplicate pair occupies it once.
            XCTAssertEqual(try phone.commitExternalImport(batch, generation: generation, source: "appleHealthImport"), 1)
            XCTAssertEqual(try phone.summaries(), [enriched])
            XCTAssertEqual(try phone.record(id: legacy.id), enriched)
        }
    }

    func testEnrichmentDoesNotPermitOtherSameIDConflictsOrPartialConflictBatch() throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: url) }
        let phone = HealthPhoneSync(root: url)
        try phone.configureAppleImport(enabled: true, sources: [bundle])
        let generation = try phone.externalImportGeneration(source: "appleHealthImport")
        let legacy = try AppleHealthImportSchema.record(sample(active: nil, uuid: objectID.uuidString), allowed: [bundle])
        let enriched = try AppleHealthImportSchema.record(sample(active: 2700, uuid: objectID.uuidString), allowed: [bundle])
        let conflictDuration = try AppleHealthImportSchema.record(sample(active: 2690, uuid: objectID.uuidString), allowed: [bundle])
        let changedMode = AppleHealthImportSchema.Sample(kind: "workout", sourceBundle: bundle, startMs: legacy.startMs,
            endMs: legacy.endMs, value: 2, unit: "mode", uuid: objectID.uuidString, activeDurationSec: 2700)
        let conflictMode = try AppleHealthImportSchema.record(changedMode, allowed: [bundle])
        let hrID = UUID().uuidString
        func heartRate(_ bpm: Double, uuid: String) throws -> HealthRecord {
            let sample = AppleHealthImportSchema.Sample(kind: "heartRate", sourceBundle: bundle, startMs: start + 1000,
                endMs: start + 2000, value: bpm, unit: "bpm", uuid: uuid)
            return try AppleHealthImportSchema.record(sample, allowed: [bundle])
        }
        let originalHR = try heartRate(65, uuid: hrID)
        let conflictingHR = try heartRate(66, uuid: hrID)
        let newHR = try heartRate(67, uuid: UUID().uuidString)
        func commit(_ rows: [HealthRecord]) throws -> Int {
            try phone.commitExternalImport(rows, generation: generation, source: "appleHealthImport", appleRoute: .direct)
        }
        XCTAssertEqual(legacy.id, conflictMode.id)
        XCTAssertEqual(originalHR.id, conflictingHR.id)
        XCTAssertEqual(try commit([legacy, originalHR]), 2)
        for batch in [[newHR, conflictMode], [newHR, enriched, conflictDuration], [newHR, enriched, conflictingHR]] {
            XCTAssertThrowsError(try commit(batch))
            XCTAssertEqual(try phone.record(id: legacy.id), legacy)
            XCTAssertEqual(try phone.record(id: originalHR.id), originalHR)
            XCTAssertNil(try phone.record(id: newHR.id))
        }
        XCTAssertEqual(try commit([enriched]), 1)
        XCTAssertThrowsError(try commit([newHR, conflictDuration]))
        XCTAssertNil(try phone.record(id: newHR.id))
        XCTAssertEqual(try phone.record(id: legacy.id), enriched)
    }

    func testDeletedCanonicalWorkoutCannotBeResurrectedByEnrichment() throws {
        let legacy = try AppleHealthImportSchema.record(sample(active: nil, uuid: objectID.uuidString), allowed: [bundle])
        let enriched = try AppleHealthImportSchema.record(sample(active: 2700, uuid: objectID.uuidString), allowed: [bundle])
        let other = try AppleHealthImportSchema.record(sample(active: 2400, uuid: UUID().uuidString), allowed: [bundle])
        for userDeletion in [true, false] {
            let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            defer { try? FileManager.default.removeItem(at: url) }
            let phone = HealthPhoneSync(root: url)
            try phone.configureAppleImport(enabled: true, sources: [bundle])
            let generation = try phone.externalImportGeneration(source: "appleHealthImport")
            func commit(_ rows: [HealthRecord]) throws -> Int {
                try phone.commitExternalImport(rows, generation: generation, source: "appleHealthImport", appleRoute: .direct)
            }
            XCTAssertEqual(try commit([legacy]), 1)
            if userDeletion { try phone.deleteRecord(id: legacy.id) }
            else {
                try phone.removeAppleImportedIDs([legacy.id], generation: generation, sourceID: AppleHealthImportSchema.sourceID(bundle))
            }
            XCTAssertNil(try phone.record(id: legacy.id))
            XCTAssertEqual(try commit([enriched, other]), 1)
            XCTAssertEqual(try commit([legacy, enriched]), 0)
            XCTAssertNil(try phone.record(id: enriched.id))
            XCTAssertEqual(try phone.summaries(), [other])
        }
    }

    func testGoogleWorkoutKeepsExistingDurationAndPaceSemantics() throws {
        func google(_ active: String?) throws -> WorkoutSessionSummary {
            var workout: [String: Any] = [
                "exerciseType": "RUNNING",
                "interval": ["startTime": "2024-11-14T01:00:00Z", "endTime": "2024-11-14T02:00:00Z"],
                "metricsSummary": ["distanceMillimeters": 5_000_000]
            ]
            if let active { workout["activeDuration"] = active }
            let data = try JSONSerialization.data(withJSONObject: ["exercise": workout,
                "dataPointName": "users/me/dataTypes/\(GoogleHealthMetric.exercise.typeID)/dataPoints/run"])
            let at = try XCTUnwrap(ISO8601DateFormatter().date(from: "2024-11-14T01:00:00Z"))
            let google = try XCTUnwrap(GoogleHealthMapper.map(data, metric: .exercise, accountID: "123456789",
                                       start: at, end: at.addingTimeInterval(7200), timeZone: TimeZone(secondsFromGMT: 0)!))
            XCTAssertTrue(HealthWorkoutExportPlan.samples([google]).isEmpty)
            return try XCTUnwrap(WorkoutSessionSummary.parse(google))
        }
        let measured = try google("2700s")
        XCTAssertEqual(measured.presentedDurationSec, 3600)
        XCTAssertEqual(measured.activeDurationMs, 2_700_000)
        XCTAssertEqual(measured.paceSecondsPerKm, 540)
        let unknown = try google(nil)
        XCTAssertNil(unknown.activeDurationMs)
        XCTAssertNil(unknown.paceSecondsPerKm)
    }
}
