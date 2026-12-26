import Foundation

// Only these explicit unit-bearing, observed quantities can leave Loxis for Apple Health.
// Overnight summaries, motion states, wrist temperature, raw waveforms, and all scores stay local.
enum HealthExportMetric: String, Hashable {
    case steps, walkingRunningMeters, floors, activeEnergyKcal, heartRateBPM, oxygenFraction, sdnnMs
    case bodyFatFraction, leanMassKg, mindfulSession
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
        guard (try? record.validate()) != nil,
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
        default: return []
        }
    }
}

struct HealthSleepExportSample {
    let window: HealthSleepStageWindow
    let syncID: String
}
enum HealthSleepExportPlan {
    // Existing explicit consent applies to standard stage estimates only. Experimental V2
    // windows never authorize a .sleepAnalysis request or a write, even if passed directly.
    static func samples(_ windows: [HealthSleepStageWindow], includeSleepStages: Bool = false, now: Date = Date()) -> [HealthSleepExportSample] {
        guard includeSleepStages else { return [] }
        var seen = Set<String>(), previousEnd = Date.distantPast
        let eligible = windows.filter { !$0.isV2 && $0.stage != .unknown }
        return eligible.sorted { ($0.start, $0.end, $0.recordID) < ($1.start, $1.end, $1.recordID) }.compactMap { window in
            guard window.start >= previousEnd, window.end > window.start, window.end <= now,
                  UUID(uuidString: window.recordID) != nil, seen.insert(window.recordID).inserted else { return nil }
            previousEnd = window.end
            return HealthSleepExportSample(window: window, syncID: "com.loxis.health.v1.\(window.recordID).sleepStage")
        }
    }
}

struct HealthExportReport {
    // HealthKit silently ignores an already submitted sync identifier/version.
    let submitted: Int
    let skipped: Int
}

// Testable same-call dedup and per-type permission gate. Cross-call dedup lives in HealthKit
// (immutable record IDs, sync version 1), not a second local ledger that could diverge.
struct HealthExportSelection {
    private var seen = Set<String>()
    private(set) var skipped = 0

    mutating func select(_ record: HealthRecord, allowing: (HealthExportMetric) -> Bool) -> [HealthExportSample] {
        let plan = HealthExportPlan.samples(record)
        if plan.isEmpty { skipped += 1 }
        return plan.filter { sample in
            guard allowing(sample.metric), seen.insert(sample.syncID).inserted else { skipped += 1; return false }
            return true
        }
    }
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
    enum Failure: Error { case unavailable }
    private let store = HKHealthStore()

    // These methods are user-initiated separately. Export never needs read authorization.
    func requestExportAuthorization(for records: [HealthRecord], sleepWindows: [HealthSleepStageWindow] = [], includeSleepStages: Bool = false) async throws {
        guard HKHealthStore.isHealthDataAvailable() else { throw Failure.unavailable }
        let metrics = Set(records.flatMap { HealthExportPlan.samples($0).map(\.metric) })
        var types = Set(metrics.compactMap { Self.type($0) })
        if !HealthSleepExportPlan.samples(sleepWindows, includeSleepStages: includeSleepStages).isEmpty, let type = HKObjectType.categoryType(forIdentifier: .sleepAnalysis) { types.insert(type) }
        if !types.isEmpty { try await store.requestAuthorization(toShare: types, read: []) }
    }

    func export(records: [HealthRecord], sleepWindows: [HealthSleepStageWindow] = [], includeSleepStages: Bool = false) async throws -> HealthExportReport {
        guard HKHealthStore.isHealthDataAvailable() else { throw Failure.unavailable }
        var selection = HealthExportSelection(), submitted = 0, unsupported = 0
        var batch = [HKSample]()
        for record in records {
            let candidates = selection.select(record) { metric in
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
                                              start: candidate.start, end: candidate.end, metadata: meta)
                } else if let cType = type as? HKCategoryType, candidate.metric == .mindfulSession {
                    sample = HKCategorySample(type: cType, value: HKCategoryValue.notApplicable.rawValue,
                                              start: candidate.start, end: candidate.end, metadata: meta)
                } else { unsupported += 1; continue }
                batch.append(sample)
                if batch.count == 128 {
                    try await store.save(batch)
                    submitted += batch.count
                    batch.removeAll(keepingCapacity: true)
                }
            }
        }
        if let type = HKObjectType.categoryType(forIdentifier: .sleepAnalysis) {
            for candidate in HealthSleepExportPlan.samples(sleepWindows, includeSleepStages: includeSleepStages) {
                guard store.authorizationStatus(for: type) == .sharingAuthorized else { unsupported += 1; continue }
                let value: HKCategoryValueSleepAnalysis
                switch candidate.window.stage {
                case .awake: value = .awake
                case .light: value = .asleepCore
                case .deep: value = .asleepDeep
                case .rem: value = .asleepREM
                case .unknown: continue
                }
                batch.append(HKCategorySample(type: type, value: value.rawValue, start: candidate.window.start, end: candidate.window.end,
                    metadata: [HKMetadataKeySyncIdentifier: candidate.syncID, HKMetadataKeySyncVersion: NSNumber(value: 1)]))
                if batch.count == 128 { try await store.save(batch); submitted += batch.count; batch.removeAll(keepingCapacity: true) }
            }
        }
        if !batch.isEmpty { try await store.save(batch); submitted += batch.count }
        return .init(submitted: submitted, skipped: selection.skipped + unsupported)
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
        }
    }
}
#endif
