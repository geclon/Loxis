import XCTest
import Foundation
#if os(iOS) && canImport(HealthKit)
import HealthKit
#endif
#if canImport(FoundationXML)
import FoundationXML
#endif
@testable import WearProxy

final class WorkoutPhase3Tests: XCTestCase {
    private func summary(mode: WorkoutMode = .run, points: [WorkoutRoutePoint] = [], fieldTest: Bool = false,
                         duration: Double = 720, zones: WorkoutHeartRateZones = .init(zone1Sec: 0, zone2Sec: 0, zone3Sec: 600, zone4Sec: 120, zone5Sec: 0)) -> WorkoutSessionSummary {
        .init(id: UUID().uuidString, startDate: Date(timeIntervalSince1970: 1700000000),
              endDate: Date(timeIntervalSince1970: 1700000000 + duration), mode: mode, source: "wear",
              durationSec: duration, activeDurationMs: duration * 1000, distanceMeters: nil,
              elevationGainMeters: nil, avgHrBpm: 155, maxHrBpm: nil, caloriesKcal: nil, steps: nil,
              sweatLossMl: nil, zones: zones, gpsPointsCount: points.count, route: points, splits: [], isCooperFieldTest: fieldTest)
    }
    private func point(_ seconds: Int, _ segment: Int = 1, _ hr: Double? = 155) -> WorkoutRoutePoint {
        .init(latitude: Double(seconds) * 0.00003, longitude: 20, altitudeMeters: 12, elapsedSec: Double(seconds),
              heartRateBpm: hr, fixTime: Date(timeIntervalSince1970: 1700000000 + Double(seconds)),
              horizontalAccuracy: 8, verticalAccuracy: nil, segmentID: segment)
    }
    func testWireModesAndRouteMetadataAreSourceScoped() throws {
        func record(_ mode: Double, _ source: String = "wear", _ metadata: String = "[[1200,8,null,1],[13300,6,null,2]]") -> HealthRecord {
            let payload = "{\"route\":[[45,10,null,0,80],[46,11,null,1,90]],\"routeFix\":" + metadata + "}"
            return .init(id: UUID().uuidString.lowercased(), kind: "workoutSessionV1", startMs: 1000, endMs: 15000,
                         values: ["workoutType":mode, "durationSec":11], source: source, quality: "measured",
                         payloadBase64: Data(payload.utf8).base64EncodedString())
        }
        for mode in 0...5 { XCTAssertNoThrow(try record(Double(mode)).validate()) }
        XCTAssertThrowsError(try record(6).validate())
        let native = try XCTUnwrap(WorkoutSessionSummary.parse(record(1)))
        XCTAssertEqual(native.route.map(\.segmentID), [1, 2])
        XCTAssertEqual(native.route.last?.fixTime, Date(timeIntervalSince1970: 13.3))
        XCTAssertEqual(native.route.first?.horizontalAccuracy, 8)
        let partialMeta = try XCTUnwrap(WorkoutSessionSummary.parse(record(1, "wear", "[[1200,8,null,1]]")))
        XCTAssertTrue(partialMeta.route.allSatisfy { $0.fixTime == nil && $0.segmentID == nil })
        for imported in ["googleHealth", "appleHealthImport", "fileImport"] {
            XCTAssertTrue(HealthWorkoutExportPlan.samples([record(0, imported)]).isEmpty)
            XCTAssertTrue(HealthExportPlan.samples(record(0, imported)).isEmpty)
        }
    }

    func testModeCompatibility() {
        XCTAssertEqual(WorkoutMode.allCases.map(\.rawValue), [0, 1, 2, 3, 4, 5])
        XCTAssertEqual(WorkoutMode(rawValue: 3), .indoorRun)
        XCTAssertNil(WorkoutMode(rawValue: 6))
    }
    func testGPXHasRealFixesAndSeparateSegments() throws {
        let bytes = try XCTUnwrap(WorkoutGPXExporter.data(for: summary(points: [point(0), point(3, 1, nil), point(32, 2)]), name: "A & B <C>"))
        let xml = try XCTUnwrap(String(data: bytes, encoding: .utf8))
        XCTAssertTrue(XMLParser(data: bytes).parse())
        XCTAssertTrue(xml.contains("A &amp; B &lt;C&gt;"))
        XCTAssertEqual(xml.components(separatedBy: "<trkseg>").count - 1, 2)
        XCTAssertEqual(xml.components(separatedBy: "<gpxtpx:hr>").count - 1, 2)
        XCTAssertTrue(xml.contains("2023-11-14T22:13:52.000Z"))
    }
    func testLegacyDoesNotFabricateTimeOrHeartRate() throws {
        let legacy = WorkoutRoutePoint(latitude: 42, longitude: -8, elapsedSec: 55, heartRateBpm: 155)
        let xml = try XCTUnwrap(WorkoutGPXExporter.data(for: summary(points: [legacy])).flatMap { String(data: $0, encoding: .utf8) })
        XCTAssertFalse(xml.contains("<time>")); XCTAssertFalse(xml.contains("<gpxtpx:hr>")); XCTAssertFalse(xml.contains("<ele>"))
        XCTAssertNil(WorkoutGPXExporter.data(for: summary()))
    }
    func testVO2OnlyDedicatedFieldTestWithRealCoverage() throws {
        let points = stride(from: 0, through: 720, by: 5).map { point($0) }
        XCTAssertNil(WorkoutFitnessEstimate.vo2Max(summary(points: points)))
        XCTAssertNotNil(WorkoutFitnessEstimate.vo2Max(summary(points: points, fieldTest: true)))
        XCTAssertNil(WorkoutFitnessEstimate.vo2Max(summary(mode: .indoorRun, points: points, fieldTest: true)))
        XCTAssertNil(WorkoutFitnessEstimate.vo2Max(summary(points: Array(points.dropLast()), fieldTest: true)))
        XCTAssertNil(WorkoutFitnessEstimate.vo2Max(summary(points: [point(0), point(720, 2)], fieldTest: true)))
        XCTAssertNil(WorkoutFitnessEstimate.vo2Max(summary(points: stride(from: 0, through: 720, by: 5).map { point($0, 1, nil) }, fieldTest: true)))
    }
    func testAcquisitionAndCooldownDoNotChangeMeasuredFieldTest() throws {
        let points = stride(from: 0, through: 815, by: 5).map { point($0, 1, $0 < 30 ? nil : 152) }
        let full = try XCTUnwrap(WorkoutFitnessEstimate.vo2Max(summary(points: points, fieldTest: true, duration: 815)))
        let clean = try XCTUnwrap(WorkoutFitnessEstimate.vo2Max(summary(points: Array(points[6...150]), fieldTest: true, duration: 815)))
        XCTAssertEqual(full, clean, accuracy: 0.000001)
        XCTAssertNil(WorkoutFitnessEstimate.vo2Max(summary(points: Array(points.prefix(150)), fieldTest: true, duration: 815)))
        let broken = points.filter { $0.elapsedSec < 90 || $0.elapsedSec > 130 }
        XCTAssertNil(WorkoutFitnessEstimate.vo2Max(summary(points: broken, fieldTest: true, duration: 815)))
        XCTAssertNil(WorkoutFitnessEstimate.vo2Max(summary(points: points, duration: 815)))
    }

    @MainActor func testParentWorkoutPreservesMeasuredActiveTimeAcrossPause() async throws {
        let rec = HealthRecord(id: UUID().uuidString.lowercased(), kind: "workoutSessionV1", startMs: 1000, endMs: 1801000,
                               values: ["durationSec": 1200, "activeDurationMs": 1200000, "workoutType": 1],
                               source: "wear", quality: "measured")
        let candidates = HealthWorkoutExportPlan.samples([rec, rec])
        XCTAssertEqual(candidates.count, 1)
        let parent = try XCTUnwrap(candidates.first)
        XCTAssertEqual(parent.activeSeconds, 1200)
        XCTAssertTrue(parent.matchesParent(start: parent.start, end: parent.end, duration: 1200))
        XCTAssertFalse(parent.matchesParent(start: parent.start, end: parent.end, duration: 1800))
        XCTAssertEqual(parent.end.timeIntervalSince(parent.start), 1800)
        XCTAssertEqual(parent.syncID, HealthWorkoutExportPlan.samples([rec]).first?.syncID)
        #if os(iOS) && canImport(HealthKit)
        XCTAssertEqual(HealthKitManager.makeWorkout(parent).duration, 1200)
        #endif
    }

    func testRecoveryUsesObservedZones() {
        XCTAssertNotNil(WorkoutFitnessEstimate.recoveryHours(summary()))
        XCTAssertNil(WorkoutFitnessEstimate.recoveryHours(summary(zones: .init(zone1Sec: 0, zone2Sec: 0, zone3Sec: 0, zone4Sec: 0, zone5Sec: 0))))
    }
    @MainActor func testPartialRouteRetryAndConsentRevocation() async throws {
        struct Interrupted: Error {}
        let segments = [(1, "a"), (2, "b")]
        var stored: Set<Int> = []; var writes: [Int] = []
        do {
            _ = try await WorkoutRouteRetry.saveMissing(segments, allowed: { true }, exists: { stored.contains($0) }, save: { id, _ in
                if id == 2 { throw Interrupted() }; writes.append(id); stored.insert(id)
            })
            XCTFail("Expected simulated failure after the first segment")
        } catch is Interrupted { }
        let complete = try await WorkoutRouteRetry.saveMissing(segments, allowed: { true }, exists: { stored.contains($0) }, save: { id, _ in
            writes.append(id); stored.insert(id)
        })
        XCTAssertTrue(complete); XCTAssertEqual(writes, [1, 2])
        var consent = true
        let erased = try await WorkoutRouteRetry.saveMissing(segments, allowed: { consent }, exists: { _ in consent = false; return false }, save: { _, _ in XCTFail("Must not write after erase") })
        XCTAssertFalse(erased)
    }
}
