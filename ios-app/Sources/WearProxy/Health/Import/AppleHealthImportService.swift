import Foundation
#if canImport(HealthKit) && os(iOS)
import HealthKit
#endif

/// Kept independent of HealthKit so the real anchored paging and validation paths can be tested.
enum AppleAnchoredImport {
    struct Page {
        let rows: [HealthRecord]
        let deleted: [String]
        let anchor: Data
        let count: Int
        var rejected = 0
    }
    static let pageSize = 128
    static let maxPagesPerChannel = 4
    struct Totals: Sendable {
        var inserted = 0
        var rejected = 0
        var skipped: Int { rejected } // Invalid selected samples, not unrelated records.
        var moreMayRemain = false

        mutating func merge(_ channel: Self) {
            inserted += channel.inserted
            rejected += channel.rejected
            moreMayRemain = moreMayRemain || channel.moreMayRemain
        }
    }
    static func drain(initial: Data?, current: () throws -> Void,
                      fetch: (Data?) async throws -> Page,
                      apply: (Page, Data?) throws -> Int) async throws -> Totals {
        var cursor = initial, totals = Totals()
        for _ in 0..<maxPagesPerChannel {
            try current()
            let page = try await fetch(cursor)
            try current()
            totals.inserted += try apply(page, cursor)
            totals.rejected += page.rejected
            cursor = page.anchor
            // Count all queried objects, including unrelated sources and deletions. A full
            // final page does not prove exhaustion; a later user action resumes at this anchor.
            totals.moreMayRemain = page.count >= pageSize
            if !totals.moreMayRemain { break }
        }
        return totals
    }
    // Only sample normalization/validation is recoverable. Commit, cursor, authorization and IO errors propagate.
    static func normalized(_ samples: [AppleHealthImportSchema.Sample], allowed: Set<String>)
        -> (rows: [HealthRecord], rejected: Int) {
        var rows = [HealthRecord](), rejected = 0
        for sample in samples where allowed.contains(sample.sourceBundle) {
            do { rows.append(try AppleHealthImportSchema.record(sample, allowed:allowed)) }
            catch { rejected += 1 }
        }
        return (rows, rejected)
    }
}

/// Foreground read only. No observer delivery, no network, and no HealthKit writes.
final class AppleHealthImportService: @unchecked Sendable {
    static let shared = AppleHealthImportService()
    private let phone:HealthPhoneSync
    #if canImport(HealthKit) && os(iOS)
    private let store = HKHealthStore()
    private let availabilityLock = NSLock()
    private var directRejected = false
    #endif
    init(sync:HealthPhoneSync = .shared) { phone = sync }
    var isEnabled:Bool { phone.appleImportEnabled }
    var allowedSourceBundleIdentifiers:Set<String> { phone.appleImportSources }
    func setEnabled(_ enabled:Bool) throws { try phone.configureAppleImport(enabled:enabled) }
    func setAllowedSourceBundleIdentifiers(_ ids:Set<String>) throws { try phone.configureAppleImport(sources:ids) }
    func importRoute(for bundle:String) -> AppleImportRoute? { phone.appleImportRoute(for:bundle) }
    func importCutoffs(for bundle:String) -> [String:Int64] { phone.appleImportCutoffs(for:bundle) }
    func setImportRoute(_ route:AppleImportRoute, for bundle:String) throws { try phone.setAppleImportRoute(route,for:bundle) }
    var directImportAvailable:Bool {
        #if canImport(HealthKit) && os(iOS)
        availabilityLock.lock(); defer { availabilityLock.unlock() }
        return !directRejected && HKHealthStore.isHealthDataAvailable()
            && (Bundle.main.object(forInfoDictionaryKey:"NSHealthShareUsageDescription") as? String)?.isEmpty == false
        #else
        return false
        #endif
    }
    func importShortcut(_ data:Data,generation:UInt64) throws -> Int {
        let rows = try AppleHealthImportSchema.parse(data,allowed:phone.appleImportSources)
        return try phone.commitExternalImport(rows,generation:generation,source:"appleHealthImport",appleRoute:.shortcut)
    }

    #if canImport(HealthKit) && os(iOS)
    private var types:[HKSampleType] {
        let ids:[HKQuantityTypeIdentifier] = [.heartRate,.restingHeartRate,.heartRateVariabilitySDNN,.oxygenSaturation,.respiratoryRate,.vo2Max]
        return ids.compactMap { HKObjectType.quantityType(forIdentifier:$0) as HKSampleType? }
            + [HKObjectType.categoryType(forIdentifier:.sleepAnalysis) as HKSampleType?,HKObjectType.workoutType()].compactMap { $0 }
    }
    private func unavailable(_ error:Error) {
        let e = error as NSError
        if e.domain == HKErrorDomain && e.code == HKError.Code.errorHealthDataUnavailable.rawValue {
            availabilityLock.lock(); directRejected = true; availabilityLock.unlock()
        }
    }
    /// Non-prompting runtime capability check; availability is not permission to read any sample.
    func detectDirectAvailability() async -> Bool {
        guard directImportAvailable else { return false }
        return await withCheckedContinuation { continuation in
            store.getRequestStatusForAuthorization(toShare:[],read:Set(types.map { $0 as HKObjectType })) { [weak self] status,error in
                let possible = error == nil && status != .unknown
                if !possible { self?.suppressDirectForThisProcess() }
                continuation.resume(returning:possible)
            }
        }
    }
    private func suppressDirectForThisProcess() {
        availabilityLock.lock(); directRejected = true; availabilityLock.unlock()
    }
    private func requestRead() async throws {
        guard directImportAvailable else { throw HealthWire.Error.disabled }
        do {
            // iOS, not an Info.plist flag, decides whether this signed build has HealthKit access.
            try await store.requestAuthorization(toShare:[],read:Set(types.map { $0 as HKObjectType }))
        } catch { unavailable(error); throw HealthWire.Error.disabled }
    }
    private func assertCurrent(_ generation:UInt64) throws {
        try Task.checkCancellation()
        guard try phone.externalImportGeneration(source:"appleHealthImport") == generation else { throw HealthWire.Error.disabled }
    }
    func availableSources() async throws -> [String] {
        let gen = try phone.externalImportGeneration(source:"appleHealthImport")
        try await requestRead()
        var ids = Set<String>()
        for type in types {
            try assertCurrent(gen)
            let found:[String] = try await withCheckedThrowingContinuation { continuation in
                store.execute(HKSourceQuery(sampleType:type,samplePredicate:nil) { _,sources,error in
                    if error != nil { continuation.resume(throwing:HealthWire.Error.disabled) }
                    else { continuation.resume(returning:(sources ?? []).map(\.bundleIdentifier).filter(AppleHealthImportSchema.allowedBundle)) }
                })
            }
            ids.formUnion(found)
        }
        try assertCurrent(gen); return ids.sorted()
    }
    private func page(_ type:HKSampleType,anchor:Data?,predicate:NSPredicate,allowed:Set<String>) async throws -> AppleAnchoredImport.Page {
        let cursor = try anchor.map { data -> HKQueryAnchor in
            guard let value = try NSKeyedUnarchiver.unarchivedObject(ofClass:HKQueryAnchor.self,from:data) else { throw HealthWire.Error.invalid }
            return value
        }
        return try await withCheckedThrowingContinuation { continuation in
            store.execute(HKAnchoredObjectQuery(type:type,predicate:predicate,anchor:cursor,limit:AppleAnchoredImport.pageSize) { _,samples,deleted,next,error in
                do {
                    guard error == nil, let next else { throw HealthWire.Error.disabled }
                    let objects = samples ?? [], removed = deleted ?? []
                    guard objects.count <= AppleAnchoredImport.pageSize, removed.count <= AppleAnchoredImport.pageSize else { throw HealthWire.Error.full }
                    var mappingFailures = 0
                    let candidates = objects.compactMap { sample -> AppleHealthImportSchema.Sample? in
                        let bundle = sample.sourceRevision.source.bundleIdentifier
                        guard !(sample.metadata?[HKMetadataKeyWasUserEntered] as? Bool ?? false),
                              allowed.contains(bundle), AppleHealthImportSchema.allowedBundle(bundle),
                              !((sample.metadata?[HKMetadataKeySyncIdentifier] as? String)?.lowercased().hasPrefix("com.loxis.") ?? false),
                              !((sample.metadata?[HKMetadataKeySyncIdentifier] as? String)?.lowercased().hasPrefix("loxis") ?? false) else { return nil }
                        do { return try Self.map(sample,sourceBundle:bundle) }
                        catch { mappingFailures += 1; return nil }
                    }
                    let validated = AppleAnchoredImport.normalized(candidates,allowed:allowed)
                    continuation.resume(returning:.init(rows:validated.rows,deleted:removed.map { AppleHealthImportSchema.hkID($0.uuid) },
                        anchor:try NSKeyedArchiver.archivedData(withRootObject:next,requiringSecureCoding:true),count:objects.count + removed.count,rejected:validated.rejected + mappingFailures))
                } catch { continuation.resume(throwing:error) }
            })
        }
    }
    static func map(_ sample:HKSample, sourceBundle:String) throws -> AppleHealthImportSchema.Sample? {
        let kind:String, unit:String, value:Double
        var activeDurationSec:Double?
        if let quantity = sample as? HKQuantitySample {
            switch quantity.quantityType.identifier {
            case HKQuantityTypeIdentifier.heartRate.rawValue: kind = "heartRate"; unit = "bpm"
            case HKQuantityTypeIdentifier.restingHeartRate.rawValue: kind = "restingHeartRate"; unit = "bpm"
            case HKQuantityTypeIdentifier.heartRateVariabilitySDNN.rawValue: kind = "hrv"; unit = "ms"
            case HKQuantityTypeIdentifier.oxygenSaturation.rawValue: kind = "spo2"; unit = "percent"
            case HKQuantityTypeIdentifier.respiratoryRate.rawValue: kind = "respiratoryRate"; unit = "breaths/min"
            case HKQuantityTypeIdentifier.vo2Max.rawValue: kind = "vo2Max"; unit = "ml/kg/min"
            default:return nil
            }
            switch unit {
            case "percent": value = quantity.quantity.doubleValue(for:.percent())*100
            case "ms": value = quantity.quantity.doubleValue(for: .secondUnit(with: .milli))
            case "ml/kg/min": value = quantity.quantity.doubleValue(for:HKUnit.literUnit(with:.milli).unitDivided(by:.gramUnit(with:.kilo)).unitDivided(by:.minute()))
            default: value = quantity.quantity.doubleValue(for:HKUnit.count().unitDivided(by:.minute()))
            }
        } else if let sleep = sample as? HKCategorySample, sleep.categoryType.identifier == HKCategoryTypeIdentifier.sleepAnalysis.rawValue {
            kind = "sleepStage"; unit = "stage"
            switch HKCategoryValueSleepAnalysis(rawValue:sleep.value) {
            case .awake: value = 0
            case .asleepCore: value = 1
            case .asleepDeep: value = 2
            case .asleepREM: value = 3
            default: return nil // in-bed and asleepUnspecified are not staged sleep.
            }
        } else if let workout = sample as? HKWorkout {
            kind = "workout"; unit = "mode"
            // Unlike end-start, HKWorkout.duration excludes pauses.
            let measured = workout.duration
            guard measured.isFinite, measured > 0, measured <= workout.endDate.timeIntervalSince(workout.startDate)
            else { throw HealthWire.Error.invalid }
            activeDurationSec = measured
            switch workout.workoutActivityType {
            case .walking: value = 0
            case .running: value = (workout.metadata?[HKMetadataKeyIndoorWorkout] as? Bool) == true ? 3 : 1
            case .cycling: value = 2
            case .traditionalStrengthTraining,.functionalStrengthTraining: value = 4
            default: value = 5 // generic workout; no invented route or sensor readings.
            }
        } else { return nil }
        let begin = (sample.startDate.timeIntervalSince1970*1000).rounded(), end = (sample.endDate.timeIntervalSince1970*1000).rounded()
        guard let a = Int64(exactly:begin), let b = Int64(exactly:end), a >= 0, b >= a, b-a <= 86_400_000 else { throw HealthWire.Error.invalid }
        // Date endpoints are stored to the nearest millisecond; only quantization may trim
        // an already validated duration. Never synthesize active time from those endpoints.
        let storedActive = activeDurationSec.map { min($0, Double(b-a)/1000) }
        return .init(kind:kind,sourceBundle:sourceBundle,startMs:a,endMs:b,
                     value:value,unit:unit,uuid:sample.uuid.uuidString,activeDurationSec:storedActive)
    }
    func sync() async throws -> AppleAnchoredImport.Totals {
        let gen = try phone.externalImportGeneration(source:"appleHealthImport")
        let allowed = phone.appleImportSources
        guard !allowed.isEmpty else { throw HealthWire.Error.disabled }
        try await requestRead()
        var result = AppleAnchoredImport.Totals()
        let start = try phone.appleImportStart(generation:gen)
        let predicate = HKQuery.predicateForSamples(withStart:start,end:nil,options:.strictStartDate)
        // A given cursor always uses this one date predicate, independent of source discovery.
        // Separate source scopes permit backfill on enable without losing another source's deletion cursor.
        for type in types {
            for bundle in allowed.sorted() {
                try assertCurrent(gen)
                let scope = AppleHealthImportSchema.sourceID(bundle)
                let adds = "scoped-v2:\(scope):\(type.identifier)"
                let deletionOnly = phone.appleImportRoute(for:bundle) == .shortcut
                // If this source has never been read directly, it cannot have a deletion cursor to drain.
                let addAnchor = try phone.appleAnchor(type:adds,generation:gen)
                if deletionOnly && addAnchor == nil { continue }
                let key = deletionOnly ? adds + ":deletions" : adds
                let saved = deletionOnly ? try phone.appleAnchor(type:key,generation:gen) : addAnchor
                var expected = saved
                let stats = try await AppleAnchoredImport.drain(initial:saved ?? addAnchor,
                    current:{ try self.assertCurrent(gen) },
                    fetch:{ cursor in try await self.page(type,anchor:cursor,predicate:predicate,allowed:deletionOnly ? [] : [bundle]) },
                    apply:{ batch,_ in
                        let n = deletionOnly || batch.rows.isEmpty ? 0 : try self.phone.commitExternalImport(
                            batch.rows,generation:gen,source:"appleHealthImport",appleRoute:.direct)
                        // A simultaneous first Shortcut import can claim a previously-unbound source.
                        // Do not consume the add cursor for rows skipped because of that claim.
                        if !deletionOnly, self.phone.appleImportRoute(for:bundle) == .shortcut { throw HealthWire.Error.disabled }
                        try self.phone.removeAppleImportedIDs(batch.deleted,generation:gen,sourceID:scope)
                        try self.phone.advanceAppleAnchor(type:key,old:expected,new:batch.anchor,generation:gen)
                        expected = batch.anchor
                        return n
                    })
                result.merge(stats)
            }
        }
        try assertCurrent(gen)
        if result.skipped > 0 {
            NSLog("Loxis Apple Health import skipped %d invalid sample(s)",result.skipped)
        }
        return result
    }
    #else
    func detectDirectAvailability() async -> Bool { false }
    func availableSources() async throws -> [String] { throw HealthWire.Error.disabled }
    func sync() async throws -> AppleAnchoredImport.Totals { throw HealthWire.Error.disabled }
    #endif
}
