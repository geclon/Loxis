import Foundation

// Only these explicit unit-bearing, observed quantities can leave Loxis for Apple Health.
// Overnight summaries, motion states, wrist temperature, raw waveforms, and all scores stay local.
enum HealthExportMetric: String, Hashable, Sendable, CaseIterable {
    case steps, walkingRunningMeters, floors, activeEnergyKcal, heartRateBPM, oxygenFraction, sdnnMs
    case bodyFatFraction, leanMassKg, mindfulSession, timeInDaylightMinutes
}

struct HealthExportSample: Equatable {
    let metric: HealthExportMetric
    let value: Double
    let start: Date
    let end: Date
    let syncID: String
}

enum HealthExportPlan {
    static func samples(_ record: HealthRecord, now: Date = Date()) -> [HealthExportSample] {
        guard HealthLocalImportPolicy.isNative(record.source), !record.isProtectedSleepMetadata, (try? record.validate()) != nil,
              record.quality == "measured" else { return [] }
        let start = Date(timeIntervalSince1970: Double(record.startMs) / 1000)
        let end = Date(timeIntervalSince1970: Double(record.endMs) / 1000)
        guard end <= now, record.source == "wear" || record.source == "samsung" ||
                (record.kind == "breathing" && record.source == "manual") else { return [] }
        let duration = end.timeIntervalSince(start)
        func make(_ metric: HealthExportMetric, _ value: Double) -> HealthExportSample {
            .init(metric: metric, value: value, start: start, end: end,
                  syncID: "com.loxis.health.v1.\(record.id).\(metric.rawValue)")
        }
        func quantity(_ metric: HealthExportMetric, _ key: String, _ range: ClosedRange<Double>,
                      scale: Double = 1, whole: Bool = false) -> [HealthExportSample] {
            guard let v = record.values[key], v.isFinite, range.contains(v),
                  !whole || v.rounded(.towardZero) == v else { return [] }
            return [make(metric, v * scale)]
        }
        switch record.kind {
        case "steps" where duration > 0: return quantity(.steps, "steps", 1...200_000, whole: true)
        case "distance" where duration > 0:
            // Only explicit pedestrian distance maps to HealthKit's walking+running distance.
            guard record.values["walkingRunning"] == 1 else { return [] }
            return quantity(.walkingRunningMeters, "meters", 0.01...200_000)
        case "floors" where duration > 0: return quantity(.floors, "floors", 1...20_000, whole: true)
        case "calories" where duration > 0:
            // Only export active energy when explicitly distinguished from resting/BMR totals.
            guard record.values["includesBmr"] == 0 || record.values["active"] == 1 else { return [] }
            return quantity(.activeEnergyKcal, "kcal", 0.1...20_000)
        case "heartRate": return quantity(.heartRateBPM, "bpm", 1...400)
        case "spo2": return quantity(.oxygenFraction, "percent", 1...100, scale: 0.01)
        case "hrv": return quantity(.sdnnMs, "sdnnMs", 0...2_000)
        case "bia":
            return quantity(.bodyFatFraction, "bodyFatPercent", 0.01...100, scale: 0.01)
                + quantity(.leanMassKg, "leanMassKg", 0.01...500)
        case "breathing":
            guard let tracked = record.values["durationSec"], tracked.isFinite,
                  (1...3_600).contains(tracked), duration > 0,
                  abs(duration - tracked) <= 2 else { return [] }
            return [make(.mindfulSession, duration)]
        case "daylight" where duration > 0:
            return quantity(.timeInDaylightMinutes, "daylightMinutes", 1...1_440)
        default: return []
        }
    }
}

struct HealthWorkoutExportSample: Equatable, Sendable {
    let mode: WorkoutMode
    let start: Date
    let end: Date
    let activeSeconds: TimeInterval
    let totalEnergyBurnedKcal: Double?
    let totalDistanceMeters: Double?
    let elevationGainMeters: Double?
    let syncID: String

    func matchesParent(start recordedStart: Date, end recordedEnd: Date, duration: TimeInterval) -> Bool {
        abs(start.timeIntervalSince(recordedStart)) <= 0.001 && abs(end.timeIntervalSince(recordedEnd)) <= 0.001 &&
            abs(duration - activeSeconds) <= 0.001
    }
}

enum HealthWorkoutExportPlan {
    static func samples(_ records: [HealthRecord], now: Date = Date()) -> [HealthWorkoutExportSample] {
        var seen = Set<String>()
        return records.compactMap { record -> HealthWorkoutExportSample? in
            guard ["wear", "samsung"].contains(record.source), record.kind == "workoutSessionV1",
                  (try? record.validate()) != nil,
                  let summary = WorkoutSessionSummary.parse(record),
                  summary.endDate <= now,
                  summary.endDate > summary.startDate else {
                return nil
            }
            // Native durationSec records active time; a more precise measured millisecond value wins.
            // No GPS-derived pause/resume events or padding to elapsed wall time.
            let active = summary.activeDurationMs.map { $0 / 1000 } ?? summary.durationSec
            guard active.isFinite, active > 0, active <= summary.endDate.timeIntervalSince(summary.startDate) + 0.001 else { return nil }
            let syncID = "com.loxis.health.v1.\(record.id).workout"
            guard seen.insert(syncID).inserted else { return nil }
            return HealthWorkoutExportSample(
                mode: summary.mode,
                start: summary.startDate,
                end: summary.endDate,
                activeSeconds: active,
                totalEnergyBurnedKcal: summary.caloriesKcal.flatMap { $0 > 0 ? $0 : nil },
                totalDistanceMeters: summary.distanceMeters.flatMap { $0 > 0 ? $0 : nil },
                elevationGainMeters: summary.elevationGainMeters.flatMap { $0 > 0 ? $0 : nil },
                syncID: syncID
            )
        }
    }
}

struct HealthSleepExportSample {
    let window: HealthSleepStageWindow
    let syncID: String
}
enum HealthSleepExportPlan {
    // Existing explicit consent applies to standard stage estimates only. Experimental V2 and V4
    // windows never authorize a .sleepAnalysis request or a write, even if passed directly.
    static func samples(_ windows: [HealthSleepStageWindow], includeSleepStages: Bool = false, now: Date = Date()) -> [HealthSleepExportSample] {
        guard includeSleepStages else { return [] }
        var seen = Set<String>(), previousEnd = Date.distantPast
        let eligible = windows.filter { !$0.isV2 && $0.stage != .unknown && $0.stageModelVersion == nil }
        return eligible.sorted { ($0.start, $0.end, $0.recordID) < ($1.start, $1.end, $1.recordID) }.compactMap { window in
            guard window.start >= previousEnd, window.end > window.start, window.end <= now,
                  UUID(uuidString: window.recordID) != nil, seen.insert(window.recordID).inserted else { return nil }
            previousEnd = window.end
            return HealthSleepExportSample(window: window, syncID: "com.loxis.health.v1.\(window.recordID).sleepStage")
        }
    }
}

struct HealthExportReport: Equatable {
    // HealthKit silently ignores an already submitted sync identifier/version.
    let submitted: Int
    let skipped: Int
    let unauthorizedCount: Int
    let notExportableCount: Int
    let duplicateCount: Int

    init(
        submitted: Int,
        skipped: Int,
        unauthorizedCount: Int = 0,
        notExportableCount: Int = 0,
        duplicateCount: Int = 0
    ) {
        self.submitted = submitted
        self.skipped = skipped
        self.unauthorizedCount = unauthorizedCount
        self.notExportableCount = notExportableCount
        self.duplicateCount = duplicateCount
    }

    var permissionBlocked: Bool {
        submitted == 0 && unauthorizedCount > 0
    }

    var statusSummary: String {
        if submitted > 0 {
            return LoxisL10n.tr("health.feature.export_summary_submitted", submitted.formatted(), skipped.formatted())
        }
        if unauthorizedCount > 0 && notExportableCount > 0 {
            return LoxisL10n.tr("health.feature.export_summary_pending_local", unauthorizedCount.formatted(), notExportableCount.formatted())
        }
        if unauthorizedCount > 0 {
            return LoxisL10n.tr("health.feature.export_summary_pending", unauthorizedCount.formatted())
        }
        if notExportableCount > 0 {
            return LoxisL10n.tr("health.feature.export_summary_local_only", notExportableCount.formatted())
        }
        return LoxisL10n.tr("health.feature.export_summary_empty", skipped.formatted())
    }
}

// Testable same-call dedup and per-type permission gate. Cross-call dedup lives in HealthKit
// (immutable record IDs, sync version 1), not a second local ledger that could diverge.
struct HealthExportSelection {
    private var seen = Set<String>()
    private(set) var skipped = 0
    private(set) var unauthorizedCount = 0
    private(set) var notExportableCount = 0
    private(set) var duplicateCount = 0

    mutating func select(_ record: HealthRecord, onlyIDs: Set<String>? = nil,
                         allowing: (HealthExportMetric) -> Bool) -> [HealthExportSample] {
        let all = HealthExportPlan.samples(record)
        let plan = onlyIDs.map { allowed in all.filter { allowed.contains($0.syncID) } } ?? all
        if plan.isEmpty {
            // Resume only pending authorized samples; already saved or currently
            // blocked types are not failed writes.
            if onlyIDs != nil { return [] }
            skipped += 1
            notExportableCount += 1
            return []
        }
        return plan.filter { sample in
            guard !seen.contains(sample.syncID) else {
                skipped += 1
                duplicateCount += 1
                return false
            }
            guard allowing(sample.metric) else {
                skipped += 1
                unauthorizedCount += 1
                return false
            }
            seen.insert(sample.syncID)
            return true
        }
    }
}

/// Pure authorization plan for automatic export. Rebuilt from the already
/// loaded ordinary record headers when HealthKit permissions may have changed.
struct HealthAutoExportAuthorizationPlan: Sendable {
    let eligibleMetrics: Set<HealthExportMetric>
    let authorizedMetrics: Set<HealthExportMetric>
    let authorizedIDs: Set<String>
    let eligibleWorkoutIDs: Set<String>
    let authorizedWorkoutIDs: Set<String>
    var waitingTypeCount: Int {
        eligibleMetrics.subtracting(authorizedMetrics).count +
            (eligibleWorkoutIDs.isEmpty || authorizedWorkoutIDs == eligibleWorkoutIDs ? 0 : 1)
    }

    static func build(records: [HealthRecord],
                      allowing: (HealthExportMetric) -> Bool,
                      allowingWorkouts: () -> Bool = { false }) -> Self {
        var eligible = Set<HealthExportMetric>(), authorized = Set<HealthExportMetric>(), ids = Set<String>()
        var decisions = [HealthExportMetric: Bool]()
        for sample in records.flatMap({ HealthExportPlan.samples($0) }) {
            eligible.insert(sample.metric)
            let allowed = decisions[sample.metric] ?? allowing(sample.metric)
            decisions[sample.metric] = allowed
            if allowed { authorized.insert(sample.metric); ids.insert(sample.syncID) }
        }
        let workoutIDs = Set(HealthWorkoutExportPlan.samples(records).map(\.syncID))
        let workoutsAllowed = !workoutIDs.isEmpty && allowingWorkouts()
        if workoutsAllowed { ids.formUnion(workoutIDs) }
        return .init(eligibleMetrics: eligible, authorizedMetrics: authorized, authorizedIDs: ids,
                     eligibleWorkoutIDs: workoutIDs, authorizedWorkoutIDs: workoutsAllowed ? workoutIDs : [])
    }
}

struct HealthExportAuthorizationSnapshot: Equatable {
    let eligibleTypeCount: Int
    let notDeterminedCount: Int
    let deniedCount: Int
    let authorizedCount: Int
}

struct HealthKitProfile {
    var heightCm: Double?
    var weightKg: Double?
    var sex: String?
    var age: Int?
}

#if os(iOS) && canImport(HealthKit)
import HealthKit

actor HealthKitManager {
    enum Failure: LocalizedError {
        case unavailable, staleSnapshot, cancelled, healthKitError(String)

        var errorDescription: String? {
            switch self {
            case .unavailable:
                return "HealthKit is unavailable or this signed build lacks HealthKit entitlement."
            case .staleSnapshot:
                return "The local health snapshot changed."
            case .cancelled:
                return "Apple Health permission request was cancelled."
            case .healthKitError(let detail):
                return detail
            }
        }
    }
    private let store = HKHealthStore()

    private static func requestableTypes(includeSleepStages: Bool) -> Set<HKSampleType> {
        var types = Set<HKSampleType>(HealthExportMetric.allCases.compactMap { Self.type($0) })
        types.insert(HKObjectType.workoutType())
        if includeSleepStages, let sleep = HKObjectType.categoryType(forIdentifier: .sleepAnalysis) {
            types.insert(sleep)
        }
        return types
    }

    private static func recordTypes(records: [HealthRecord], sleepWindows: [HealthSleepStageWindow],
                                    includeSleepStages: Bool) -> Set<HKSampleType> {
        let metrics = Set(records.flatMap { HealthExportPlan.samples($0).map(\.metric) })
        var types = Set<HKSampleType>(metrics.compactMap { Self.type($0) })
        if !HealthWorkoutExportPlan.samples(records).isEmpty {
            types.insert(HKObjectType.workoutType())
        }
        if !HealthSleepExportPlan.samples(sleepWindows, includeSleepStages: includeSleepStages).isEmpty,
           let type = HKObjectType.categoryType(forIdentifier: .sleepAnalysis) {
            types.insert(type)
        }
        return types
    }

    private static func status(for types: Set<HKSampleType>, store: HKHealthStore) -> HealthExportAuthorizationSnapshot {
        var notDetermined = 0, denied = 0, authorized = 0
        for type in types {
            switch store.authorizationStatus(for: type) {
            case .sharingAuthorized: authorized += 1
            case .sharingDenied: denied += 1
            case .notDetermined: notDetermined += 1
            @unknown default: notDetermined += 1
            }
        }
        return .init(eligibleTypeCount: types.count, notDeterminedCount: notDetermined,
                     deniedCount: denied, authorizedCount: authorized)
    }

    // These methods are user-initiated separately. Export never needs read authorization.
    func requestExportAuthorization(for records: [HealthRecord], sleepWindows: [HealthSleepStageWindow] = [],
                                    includeSleepStages: Bool = false, snapshotVersion: HealthDashboardSnapshotVersion,
                                    requiresWatchSync: Bool = false,
                                    isStillRequested: @Sendable () -> Bool = { true }) async throws {
        try Task.checkCancellation()
        guard HealthPhoneSync.shared.withCurrentDashboardSnapshot(snapshotVersion, requiresWatchSync: requiresWatchSync, {
            isStillRequested()
        }) == true else { throw Failure.staleSnapshot }
        guard HKHealthStore.isHealthDataAvailable() else { throw Failure.unavailable }
        // Request all Loxis-exportable HealthKit types up front so the permission
        // sheet appears even before watch data has synced (and covers future metrics).
        let types = Self.requestableTypes(includeSleepStages: includeSleepStages)
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            let started = HealthPhoneSync.shared.withCurrentDashboardSnapshot(snapshotVersion, requiresWatchSync: requiresWatchSync) {
                guard isStillRequested() else { return false }
                store.requestAuthorization(toShare: types, read: []) { success, error in
                    if let error {
                        let ns = error as NSError
                        let hk = error as? HKError
                        let debug = (ns.userInfo[NSDebugDescriptionErrorKey] as? String) ?? ""
                        let detail = [ns.localizedDescription, debug].filter { !$0.isEmpty }.joined(separator: " ")
                        let missingEntitlement = detail.localizedCaseInsensitiveContains("entitlement") ||
                            detail.localizedCaseInsensitiveContains("com.apple.developer.healthkit") ||
                            (ns.domain == "com.apple.healthkit" && [1, 2, 3, 4].contains(ns.code))
                        if hk?.code == .errorUserCanceled {
                            continuation.resume(throwing: Failure.cancelled)
                        } else if missingEntitlement ||
                                    hk?.code == .errorHealthDataUnavailable ||
                                    hk?.code == .errorHealthDataRestricted ||
                                    hk?.code == .errorInvalidArgument ||
                                    hk?.code == .errorAuthorizationDenied {
                            continuation.resume(throwing: Failure.unavailable)
                        } else {
                            continuation.resume(throwing: Failure.healthKitError(detail.isEmpty ? ns.localizedDescription : detail))
                        }
                    } else if success {
                        continuation.resume()
                    } else {
                        continuation.resume(throwing: Failure.unavailable)
                    }
                }
                return true
            } ?? false
            if !started { continuation.resume(throwing: Failure.staleSnapshot) }
        }
        try Task.checkCancellation()
        guard HealthPhoneSync.shared.withCurrentDashboardSnapshot(snapshotVersion, requiresWatchSync: requiresWatchSync, {
            isStillRequested()
        }) == true else { throw Failure.staleSnapshot }
    }

    func authorizationSnapshot(for records: [HealthRecord], sleepWindows: [HealthSleepStageWindow] = [], includeSleepStages: Bool = false,
                               snapshotVersion: HealthDashboardSnapshotVersion) throws -> HealthExportAuthorizationSnapshot {
        guard HealthPhoneSync.shared.isCurrentDashboardSnapshot(snapshotVersion) else { throw Failure.staleSnapshot }
        guard HKHealthStore.isHealthDataAvailable() else { throw Failure.unavailable }
        let eligibleCount = Self.recordTypes(records: records, sleepWindows: sleepWindows,
                                             includeSleepStages: includeSleepStages).count
        let status = Self.status(for: Self.requestableTypes(includeSleepStages: includeSleepStages), store: store)
        return .init(eligibleTypeCount: eligibleCount, notDeterminedCount: status.notDeterminedCount,
                     deniedCount: status.deniedCount, authorizedCount: status.authorizedCount)
    }

    func authorizationStatus(includeSleepStages: Bool,
                             snapshotVersion: HealthDashboardSnapshotVersion) throws -> HealthExportAuthorizationSnapshot {
        guard HealthPhoneSync.shared.isCurrentDashboardSnapshot(snapshotVersion) else { throw Failure.staleSnapshot }
        guard HKHealthStore.isHealthDataAvailable() else { throw Failure.unavailable }
        return Self.status(for: Self.requestableTypes(includeSleepStages: includeSleepStages), store: store)
    }

    func automaticAuthorizationPlan(records: [HealthRecord], snapshotVersion: HealthDashboardSnapshotVersion,
                                    isStillRequested: @Sendable () -> Bool) throws -> HealthAutoExportAuthorizationPlan {
        guard HealthPhoneSync.shared.withCurrentDashboardSnapshot(snapshotVersion, requiresWatchSync: true, {
            isStillRequested()
        }) == true else { throw Failure.staleSnapshot }
        guard HKHealthStore.isHealthDataAvailable() else { throw Failure.unavailable }
        let plan = HealthAutoExportAuthorizationPlan.build(records: records, allowing: { metric in
            guard let type = Self.type(metric) else { return false }
            return store.authorizationStatus(for: type) == .sharingAuthorized
        }, allowingWorkouts: {
            store.authorizationStatus(for: HKObjectType.workoutType()) == .sharingAuthorized
        })
        guard HealthPhoneSync.shared.withCurrentDashboardSnapshot(snapshotVersion, requiresWatchSync: true, {
            isStillRequested()
        }) == true else { throw Failure.staleSnapshot }
        return plan
    }

    func export(records: [HealthRecord], sleepWindows: [HealthSleepStageWindow] = [], includeSleepStages: Bool = false,
                snapshotVersion: HealthDashboardSnapshotVersion, requiresWatchSync: Bool = false,
                isStillRequested: @Sendable () -> Bool = { true },
                onlyIDs: Set<String>? = nil,
                onSaved: @Sendable (Set<String>) -> Void = { _ in }) async throws -> HealthExportReport {
        try Task.checkCancellation()
        guard HealthPhoneSync.shared.withCurrentDashboardSnapshot(snapshotVersion, requiresWatchSync: requiresWatchSync, {
            isStillRequested()
        }) == true else { throw Failure.staleSnapshot }
        guard HKHealthStore.isHealthDataAvailable() else { throw Failure.unavailable }
        var selection = HealthExportSelection(), submitted = 0, unsupported = 0, sleepUnauthorized = 0, workoutUnauthorized = 0
        var batch = [HKSample]()
        // The recording watch stamps new measured rows before they enter its queue.
        // Older rows remain unattributed, regardless of the currently connected watch.
        for record in records {
            let device = record.recordingPixelWatchModel.map {
                HKDevice(name: $0, manufacturer: "Google", model: $0, hardwareVersion: nil,
                         firmwareVersion: nil, softwareVersion: nil, localIdentifier: nil, udiDeviceIdentifier: nil)
            }
            let candidates = selection.select(record, onlyIDs: onlyIDs) { metric in
                guard let type = Self.type(metric) else { return false }
                return store.authorizationStatus(for: type) == .sharingAuthorized
            }
            for candidate in candidates {
                guard let type = Self.type(candidate.metric) else { unsupported += 1; continue }
                let meta: [String: Any] = [HKMetadataKeySyncIdentifier: candidate.syncID,
                                           HKMetadataKeySyncVersion: NSNumber(value: 1)]
                let sample: HKSample
                if let qType = type as? HKQuantityType, let unit = Self.unit(candidate.metric) {
                    sample = HKQuantitySample(type: qType,
                                              quantity: HKQuantity(unit: unit, doubleValue: candidate.value),
                                              start: candidate.start, end: candidate.end,
                                              device: device, metadata: meta)
                } else if let cType = type as? HKCategoryType, candidate.metric == .mindfulSession {
                    sample = HKCategorySample(type: cType, value: HKCategoryValue.notApplicable.rawValue,
                                              start: candidate.start, end: candidate.end,
                                              device: nil, metadata: meta)
                } else { unsupported += 1; continue }
                batch.append(sample)
                if batch.count == 128 {
                    try await save(batch, version: snapshotVersion, requiresWatchSync: requiresWatchSync,
                                   isStillRequested: isStillRequested, onSaved: onSaved)
                    submitted += batch.count
                    batch.removeAll(keepingCapacity: true)
                }
            }
        }
        let workoutType = HKObjectType.workoutType()
        for candidate in HealthWorkoutExportPlan.samples(records) {
            if let onlyIDs, !onlyIDs.contains(candidate.syncID) { continue }
            guard store.authorizationStatus(for: workoutType) == .sharingAuthorized else {
                workoutUnauthorized += 1
                continue
            }
            let workout = Self.makeWorkout(candidate)
            batch.append(workout)
            if batch.count == 128 {
                try await save(batch, version: snapshotVersion, requiresWatchSync: requiresWatchSync,
                               isStillRequested: isStillRequested, onSaved: onSaved)
                submitted += batch.count
                batch.removeAll(keepingCapacity: true)
            }
        }
        if let type = HKObjectType.categoryType(forIdentifier: .sleepAnalysis) {
            for candidate in HealthSleepExportPlan.samples(sleepWindows, includeSleepStages: includeSleepStages) {
                if let onlyIDs, !onlyIDs.contains(candidate.syncID) { continue }
                guard store.authorizationStatus(for: type) == .sharingAuthorized else {
                    sleepUnauthorized += 1
                    continue
                }
                let value: HKCategoryValueSleepAnalysis
                switch candidate.window.stage {
                case .awake: value = .awake
                case .light: value = .asleepCore
                case .deep: value = .asleepDeep
                case .rem: value = .asleepREM
                case .unknown: continue
                }
                batch.append(HKCategorySample(type: type, value: value.rawValue, start: candidate.window.start, end: candidate.window.end,
                    device: nil,
                    metadata: [HKMetadataKeySyncIdentifier: candidate.syncID, HKMetadataKeySyncVersion: NSNumber(value: 1)]))
                if batch.count == 128 {
                    try await save(batch, version: snapshotVersion, requiresWatchSync: requiresWatchSync,
                                   isStillRequested: isStillRequested, onSaved: onSaved)
                    submitted += batch.count
                    batch.removeAll(keepingCapacity: true)
                }
            }
        }
        if !batch.isEmpty {
            try await save(batch, version: snapshotVersion, requiresWatchSync: requiresWatchSync,
                           isStillRequested: isStillRequested, onSaved: onSaved)
            submitted += batch.count
        }
        try Task.checkCancellation()
        guard HealthPhoneSync.shared.withCurrentDashboardSnapshot(snapshotVersion, requiresWatchSync: requiresWatchSync, {
            isStillRequested()
        }) == true else { throw Failure.staleSnapshot }
        let unauthorized = selection.unauthorizedCount + sleepUnauthorized + workoutUnauthorized
        let notExportable = selection.notExportableCount + unsupported
        let skipped = selection.skipped + unsupported + sleepUnauthorized + workoutUnauthorized
        return .init(
            submitted: submitted,
            skipped: skipped,
            unauthorizedCount: unauthorized,
            notExportableCount: notExportable,
            duplicateCount: selection.duplicateCount
        )
    }

    private func save(_ batch: [HKSample], version: HealthDashboardSnapshotVersion, requiresWatchSync: Bool,
                      isStillRequested: @Sendable () -> Bool,
                      onSaved: @Sendable (Set<String>) -> Void) async throws {
        try Task.checkCancellation()
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            // Start the native submission while the consent and revision check
            // is held; release the state lock before waiting for HealthKit.
            let started = HealthPhoneSync.shared.withCurrentDashboardSnapshot(version, requiresWatchSync: requiresWatchSync) {
                guard isStillRequested() else { return false }
                store.save(batch) { saved, error in
                    if let error { continuation.resume(throwing: error) }
                    else if saved { continuation.resume() }
                    else { continuation.resume(throwing: Failure.unavailable) }
                }
                return true
            } ?? false
            if !started { continuation.resume(throwing: Failure.staleSnapshot) }
        }
        // Native confirmation is the only source of a saved identifier. The
        // auto ledger independently validates original consent/content; a
        // reconnect may invalidate the UI version without re-sending a save.
        onSaved(Set(batch.compactMap { $0.metadata?[HKMetadataKeySyncIdentifier] as? String }))
        guard HealthPhoneSync.shared.withCurrentDashboardSnapshot(version, requiresWatchSync: requiresWatchSync, {
            isStillRequested()
        }) == true else { throw Failure.staleSnapshot }
    }

    func requestProfileAuthorization() async throws {
        guard HKHealthStore.isHealthDataAvailable() else { throw Failure.unavailable }
        let types: [HKObjectType?] = [
            HKObjectType.quantityType(forIdentifier: .height), HKObjectType.quantityType(forIdentifier: .bodyMass),
            HKObjectType.characteristicType(forIdentifier: .biologicalSex),
            HKObjectType.characteristicType(forIdentifier: .dateOfBirth)
        ]
        try await store.requestAuthorization(toShare: [], read: Set(types.compactMap { $0 }))
    }

    // Missing/denied profile fields look alike by design; never infer values or send automatically.
    func readProfile() async throws -> HealthKitProfile {
        guard HKHealthStore.isHealthDataAvailable() else { throw Failure.unavailable }
        var result = HealthKitProfile()
        result.heightCm = try await latest(.height, unit: .meterUnit(with: .centi))
        result.weightKg = try await latest(.bodyMass, unit: .gramUnit(with: .kilo))
        if let sex = try? store.biologicalSex().biologicalSex {
            switch sex {
            case .female: result.sex = "female"
            case .male: result.sex = "male"
            case .other: result.sex = "other"
            default: break
            }
        }
        let calendar = Calendar(identifier: .gregorian)
        if let components = try? store.dateOfBirthComponents(), components.year != nil,
           components.month != nil, components.day != nil, let dob = calendar.date(from: components),
           let years = calendar.dateComponents([.year], from: dob, to: Date()).year,
           (0...130).contains(years) { result.age = years }
        return result
    }

    private func latest(_ id: HKQuantityTypeIdentifier, unit: HKUnit) async throws -> Double? {
        guard let type = HKObjectType.quantityType(forIdentifier: id) else { return nil }
        let predicate = HKQuery.predicateForSamples(withStart: nil, end: Date(), options: .strictEndDate)
        let descriptor = NSSortDescriptor(key: HKSampleSortIdentifierEndDate, ascending: false)
        return try await withCheckedThrowingContinuation { continuation in
            let query = HKSampleQuery(sampleType: type, predicate: predicate, limit: 1,
                                      sortDescriptors: [descriptor]) { _, results, error in
                if let error { continuation.resume(throwing: error); return }
                continuation.resume(returning: (results?.first as? HKQuantitySample)?.quantity.doubleValue(for: unit))
            }
            store.execute(query)
        }
    }

    static func makeWorkout(_ candidate: HealthWorkoutExportSample) -> HKWorkout {
        var meta: [String: Any] = [
            HKMetadataKeySyncIdentifier: candidate.syncID,
            HKMetadataKeySyncVersion: NSNumber(value: 1)
        ]
        if candidate.mode == .indoorRun { meta[HKMetadataKeyIndoorWorkout] = true }
        if let elev = candidate.elevationGainMeters {
            meta[HKMetadataKeyElevationAscended] = HKQuantity(unit: .meter(), doubleValue: elev)
        }
        return HKWorkout(
            activityType: Self.workoutActivityType(candidate.mode),
            start: candidate.start,
            end: candidate.end,
            duration: candidate.activeSeconds,
            totalEnergyBurned: candidate.totalEnergyBurnedKcal.map { HKQuantity(unit: .kilocalorie(), doubleValue: $0) },
            totalDistance: candidate.totalDistanceMeters.map { HKQuantity(unit: .meter(), doubleValue: $0) },
            metadata: meta
        )
    }

    /// Explicit per-session location disclosure only; never part of automatic sync.
    func saveRoute(for id: String, version: HealthDashboardSnapshotVersion) async throws {
        let sync = HealthPhoneSync.shared
        guard HKHealthStore.isHealthDataAvailable(), sync.isCurrentDashboardSnapshot(version),
              let record = try sync.record(id: id), record.source == "wear",
              let candidate = HealthWorkoutExportPlan.samples([record]).first,
              let session = WorkoutSessionSummary.parse(record) else { throw Failure.unavailable }
        try await WorkoutRouteWriter.shared.save(session, candidate: candidate, version: version, in: store) {
            sync.withCurrentDashboardSnapshot(version, requiresWatchSync: true) { true } ?? false
        }
    }

    private static func workoutActivityType(_ mode: WorkoutMode) -> HKWorkoutActivityType {
        switch mode {
        case .walk: return .walking
        case .run: return .running
        case .cycle: return .cycling
        case .indoorRun: return .running
        case .strength: return .traditionalStrengthTraining
        case .free: return .other
        }
    }

    private static func type(_ metric: HealthExportMetric) -> HKSampleType? {
        let id: HKQuantityTypeIdentifier
        switch metric {
        case .steps: id = .stepCount
        case .walkingRunningMeters: id = .distanceWalkingRunning
        case .floors: id = .flightsClimbed
        case .activeEnergyKcal: id = .activeEnergyBurned
        case .heartRateBPM: id = .heartRate
        case .oxygenFraction: id = .oxygenSaturation
        case .sdnnMs: id = .heartRateVariabilitySDNN
        case .bodyFatFraction: id = .bodyFatPercentage
        case .leanMassKg: id = .leanBodyMass
        case .mindfulSession: return HKObjectType.categoryType(forIdentifier: .mindfulSession)
        case .timeInDaylightMinutes:
            if #available(iOS 17.0, *) {
                return HKObjectType.quantityType(forIdentifier: .timeInDaylight)
            }
            return nil
        }
        return HKObjectType.quantityType(forIdentifier: id)
    }

    private static func unit(_ metric: HealthExportMetric) -> HKUnit? {
        switch metric {
        case .steps, .floors: return .count()
        case .walkingRunningMeters: return .meter()
        case .activeEnergyKcal: return .kilocalorie()
        case .heartRateBPM: return HKUnit.count().unitDivided(by: .minute())
        case .oxygenFraction, .bodyFatFraction: return .percent()
        case .sdnnMs: return .secondUnit(with: .milli)
        case .leanMassKg: return .gramUnit(with: .kilo)
        case .mindfulSession: return nil
        case .timeInDaylightMinutes: return .minute()
        }
    }
}
#endif
