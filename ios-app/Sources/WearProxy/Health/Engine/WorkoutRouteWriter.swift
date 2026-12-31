#if os(iOS) && canImport(HealthKit) && canImport(CoreLocation)
import Foundation
import HealthKit
import CoreLocation

/// This exporter is never called by automatic HealthKit sync. A user tap is required on every attempt.
@MainActor
final class WorkoutRouteWriter {
    static let shared = WorkoutRouteWriter()
    enum Failure: Error { case unsupported, busy, noPermission, missingWorkout, missingFixes, erased }
    private var pending = Set<String>()

    /// A segment cannot cross a pause, missing timestamp/accuracy or reverse time. Fail closed.
    func save(_ s: WorkoutSessionSummary, candidate: HealthWorkoutExportSample, version: HealthDashboardSnapshotVersion, in store: HKHealthStore,
              stillAllowed: @escaping @MainActor () -> Bool) async throws {
        guard s.source == "wear", !s.route.isEmpty, stillAllowed() else { throw Failure.unsupported }
        guard pending.insert(s.id).inserted else { throw Failure.busy }
        defer { pending.remove(s.id) }
        let route = HKSeriesType.workoutRoute()
        let workout = HKObjectType.workoutType()
        let segments = try Self.locations(s)
        let workoutSyncID = candidate.syncID
        try await store.requestAuthorization(toShare: [workout, route], read: [workout, route])
        guard stillAllowed(), store.authorizationStatus(for: route) == .sharingAuthorized, store.authorizationStatus(for: workout) == .sharingAuthorized else { throw Failure.noPermission }
        let owned = HKQuery.predicateForObjects(from: HKSource.default())
        func syncID(_ key: String) -> NSPredicate {
            HKQuery.predicateForObjects(withMetadataKey: HKMetadataKeySyncIdentifier, operatorType: .equalTo, value: key)
        }
        let criteria = [owned, syncID(workoutSyncID)]
        var parentWorkout = try await Self.first(store, type: workout, predicates: criteria) as? HKWorkout
        if parentWorkout == nil {
            let newWorkout = HealthKitManager.makeWorkout(candidate)
            try await Self.submit(version: version) { finish in store.save(newWorkout, withCompletion: finish) }
            parentWorkout = try await Self.first(store, type: workout, predicates: criteria) as? HKWorkout
        }
        guard let parent = parentWorkout else { throw Failure.missingWorkout }
        // A legacy parent may include paused wall time. Do not attach to an inconsistent
        // parent, synthesize pause events, or create a competing workout for the same ID.
        guard candidate.matchesParent(start: parent.startDate, end: parent.endDate, duration: parent.duration) else { throw Failure.unsupported }
        let complete = try await WorkoutRouteRetry.saveMissing(segments, allowed: stillAllowed, exists: { segment in
            let key = workoutSyncID + ".route." + String(segment)
            return try await Self.first(store, type: route, predicates: [owned, HKQuery.predicateForObjects(from: parent), syncID(key)]) != nil
        }, save: { segment, fixes in
            let key = workoutSyncID + ".route." + String(segment)
            guard stillAllowed() else { throw Failure.erased }
            let builder = HKWorkoutRouteBuilder(healthStore: store, device: nil)
            for i in stride(from: 0, to: fixes.count, by: 100) {
                guard stillAllowed() else { throw Failure.erased }
                try await builder.insertRouteData(Array(fixes[i..<min(i + 100, fixes.count)]))
            }
            guard stillAllowed() else { throw Failure.erased }
            try await Self.submit(version: version) { finish in
                builder.finishRoute(with: parent, metadata: [HKMetadataKeySyncIdentifier: key, HKMetadataKeySyncVersion: 1]) { sample, error in
                    finish(sample != nil, error)
                }
            }
        })
        guard complete else { throw Failure.erased }
    }

    // Authorization and starting the HealthKit write form one atomic decision with erase/re-pair.
    private static func submit(version: HealthDashboardSnapshotVersion,
                               _ start: (@escaping (Bool, Error?) -> Void) -> Void) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            let started = HealthPhoneSync.shared.withCurrentDashboardSnapshot(version, requiresWatchSync: true) {
                start { ok, error in
                    if let error { continuation.resume(throwing: error) }
                    else if ok { continuation.resume() }
                    else { continuation.resume(throwing: Failure.noPermission) }
                }
                return true
            } ?? false
            if !started { continuation.resume(throwing: Failure.erased) }
        }
    }

    private static func first(_ store: HKHealthStore, type: HKSampleType, predicates: [NSPredicate]) async throws -> HKSample? {
        try await withCheckedThrowingContinuation { continuation in
            let query = HKSampleQuery(sampleType: type, predicate: NSCompoundPredicate(andPredicateWithSubpredicates: predicates), limit: 1, sortDescriptors: nil) { _, samples, error in
                if let error { continuation.resume(throwing: error) }
                else { continuation.resume(returning: samples?.first) }
            }
            store.execute(query)
        }
    }

    static func locations(_ s: WorkoutSessionSummary) throws -> [(Int, [CLLocation])] {
        var result: [(Int, [CLLocation])] = []
        var priorDate: Date?
        var priorSegment = 0
        for p in s.route {
            guard let t = p.fixTime, let accuracy = p.horizontalAccuracy, accuracy.isFinite, accuracy >= 0,
                  let segment = p.segmentID, segment > 0, segment >= priorSegment,
                  t >= s.startDate, t <= s.endDate, priorDate.map({ t > $0 }) ?? true else { throw Failure.missingFixes }
            let coord = CLLocationCoordinate2D(latitude: p.latitude, longitude: p.longitude)
            guard CLLocationCoordinate2DIsValid(coord) else { throw Failure.missingFixes }
            // CoreLocation convention: negative vertical accuracy denotes altitude unavailable.
            let location = CLLocation(coordinate: coord, altitude: p.altitudeMeters ?? 0, horizontalAccuracy: accuracy,
                                      verticalAccuracy: p.altitudeMeters == nil ? -1 : (p.verticalAccuracy ?? -1), timestamp: t)
            if segment != priorSegment { result.append((segment, [])) }
            result[result.count - 1].1.append(location)
            priorDate = t; priorSegment = segment
        }
        guard !result.isEmpty && result.allSatisfy({ !$0.1.isEmpty }) else { throw Failure.missingFixes }
        return result
    }
}
#endif
