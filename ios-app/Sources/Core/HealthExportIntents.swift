#if os(iOS)
import AppIntents
import Foundation
import UIKit

enum HealthExportAutomationError: LocalizedError {
    case unavailable
    case noData
    case staleSnapshot
    case deviceLocked
    case sleepConsentRequired
    case incompleteSleepStorage
    case legacyShortcutRequiresUpgrade

    var errorDescription: String? {
        switch self {
        case .legacyShortcutRequiresUpgrade:
            return "This shortcut marks all values as synced before Apple Health writes them. Replace it with the current Loxis Health Sync shortcut. No sync state was changed."
        case .unavailable:
            return "Apple Health is unavailable on this device or this signed app lacks HealthKit access. Use 'Get Latest Loxis Health Data' with Shortcuts' Log Health Sample action instead."
        case .noData:
            return "No Loxis health records are stored on this iPhone yet."
        case .staleSnapshot:
            return LoxisL10n.tr("health.feature.shortcut_stale")
        case .deviceLocked:
            return "Unlock your iPhone to read Loxis health records, then run the shortcut again."
        case .sleepConsentRequired:
            return "Enable Sleep Features for the approved watch in Loxis Health settings before exporting sleep estimates."
        case .incompleteSleepStorage:
            return "Loxis could not verify the local sleep records. No sleep intervals were prepared."
        }
    }
}

private enum HealthExportIntentSupport {
    @MainActor static func requireUnlocked(_ sync: HealthPhoneSync) throws {
        let available = UIApplication.shared.isProtectedDataAvailable
        sync.updateProtectedDataAvailability(available)
        guard available, sync.isProtectedHealthDataAvailable else {
            throw HealthExportAutomationError.deviceLocked
        }
    }
    static func isFileProtectionError(_ error: Error) -> Bool {
        let ns = error as NSError
        return ns.domain == NSCocoaErrorDomain &&
            (ns.code == NSFileReadNoPermissionError || ns.code == NSFileWriteNoPermissionError)
    }

    /// Only used by read/prepare Shortcuts. The direct HealthKit exporter has
    /// side effects and deliberately retains its original no-retry path.
    @MainActor static func readCurrent<Prepared, Value>(
        _ sync: HealthPhoneSync,
        prepare: @MainActor () async throws -> Prepared,
        accept: @MainActor (Prepared, HealthDashboardSnapshotVersion) -> Value?
    ) async throws -> Value {
        do {
            return try await HealthShortcutsSnapshotRetry.run(
                snapshot: { sync.dashboardSnapshotVersion },
                requireUnlocked: { try requireUnlocked(sync) },
                prepare: prepare, accept: accept)
        } catch HealthShortcutsSnapshotRetry.Failure.staleSnapshot {
            throw HealthExportAutomationError.staleSnapshot
        } catch {
            if isFileProtectionError(error) { throw HealthExportAutomationError.deviceLocked }
            throw error
        }
    }
}

/// Directly pushes all eligible measured Loxis health samples into Apple HealthKit
/// (deduplicated via `HKMetadataKeySyncIdentifier`). Requires HealthKit entitlement.
struct ExportLoxisHealthIntent: AppIntent {
    static let title: LocalizedStringResource = "Sync Health to Apple Health"
    static let description = IntentDescription(
        "Exports all eligible measured Loxis health data (steps, distance, floors, heart rate, SpO2, HRV, body composition, breathing, daylight, and workouts) to Apple Health without duplicates."
    )
    static let openAppWhenRun = true

    @MainActor
    func perform() async throws -> some IntentResult & ReturnsValue<String> & ProvidesDialog {
        let summary = try await Self.performExport()
        return .result(value: summary, dialog: IntentDialog(stringLiteral: summary))
    }

    @MainActor static func performExport() async throws -> String {
        let sync = HealthPhoneSync.shared
        try HealthExportIntentSupport.requireUnlocked(sync)
        // The version belongs to the original read, never to a later
        // connection/consent epoch. Local export requires no live watch.
        let version = sync.dashboardSnapshotVersion
        @MainActor func publish(_ text: String, submitted: Bool = false) throws {
            try Task.checkCancellation()
            try HealthExportIntentSupport.requireUnlocked(sync)
            guard sync.withCurrentDashboardSnapshot(version, {
                if submitted { UserDefaults.standard.set(Date(), forKey: HealthAppleSyncPrefs.lastExportKey) }
                UserDefaults.standard.set(text, forKey: HealthAppleSyncPrefs.lastExportStatusKey)
                return true
            }) == true else { throw HealthExportAutomationError.staleSnapshot }
        }
        let records: [HealthRecord]
        do {
            records = try await Task.detached(priority: .utility) {
                try sync.summaries().filter { !$0.isSleepFeature && HealthLocalImportPolicy.isNative($0.source) }
            }.value
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            if HealthExportIntentSupport.isFileProtectionError(error) {
                let msg = HealthExportAutomationError.deviceLocked.localizedDescription
                _ = try? publish(msg)
                return msg
            }
            let msg = "Could not read Loxis health records: \(error.localizedDescription)"
            _ = try? publish(msg)
            return msg
        }
        if Task.isCancelled { throw CancellationError() }
        try HealthExportIntentSupport.requireUnlocked(sync)
        guard sync.isCurrentDashboardSnapshot(version) else {
            return HealthExportAutomationError.staleSnapshot.localizedDescription
        }
        do {
            let health = HealthKitManager()
            if records.isEmpty {
                try await health.requestExportAuthorization(for: [], sleepWindows: [], includeSleepStages: false,
                                                            snapshotVersion: version)
                guard sync.isCurrentDashboardSnapshot(version) else {
                    return HealthExportAutomationError.staleSnapshot.localizedDescription
                }
                let status = try await health.authorizationStatus(includeSleepStages: false, snapshotVersion: version)
                guard sync.isCurrentDashboardSnapshot(version) else {
                    return HealthExportAutomationError.staleSnapshot.localizedDescription
                }
                let msg: String
                if status.authorizedCount == 0 && status.deniedCount > 0 {
                    msg = "0 exported — Apple Health write permission is not allowed for Loxis. Allow access in Health → Sharing → Apps → Loxis."
                } else {
                    msg = "Apple Health permissions updated. No Loxis health records are stored on this iPhone yet."
                }
                try publish(msg)
                return msg
            }
            let auth = try await health.authorizationSnapshot(for: records, sleepWindows: [], includeSleepStages: false,
                                                              snapshotVersion: version)
            guard sync.isCurrentDashboardSnapshot(version) else {
                return HealthExportAutomationError.staleSnapshot.localizedDescription
            }
            if auth.eligibleTypeCount == 0 {
                let msg = "0 exported — no eligible measured records to send to Apple Health (wrist temperature, stress, and raw waveforms stay in Loxis)."
                try publish(msg)
                return msg
            }
            if auth.notDeterminedCount > 0 {
                try await health.requestExportAuthorization(for: records, sleepWindows: [], includeSleepStages: false,
                                                            snapshotVersion: version)
                guard sync.isCurrentDashboardSnapshot(version) else {
                    return HealthExportAutomationError.staleSnapshot.localizedDescription
                }
            }
            try HealthExportIntentSupport.requireUnlocked(sync)
            let report = try await health.export(records: records, sleepWindows: [], includeSleepStages: false,
                                                  snapshotVersion: version)
            let summary: String
            if report.permissionBlocked {
                summary = "0 exported — Apple Health write permission not granted. Open Loxis → Health → Settings → Export to Apple Health once to allow permissions."
            } else if report.submitted == 0 {
                summary = report.statusSummary
            } else {
                summary = LoxisL10n.tr("health.feature.export_counts", report.submitted.formatted(), report.skipped.formatted())
            }
            try publish(summary, submitted: report.submitted > 0)
            return summary
        } catch is CancellationError {
            throw CancellationError()
        } catch HealthKitManager.Failure.staleSnapshot {
            return HealthExportAutomationError.staleSnapshot.localizedDescription
        } catch HealthExportAutomationError.staleSnapshot {
            return HealthExportAutomationError.staleSnapshot.localizedDescription
        } catch HealthKitManager.Failure.unavailable {
            let msg = "Apple Health direct export unavailable: HealthKit entitlement is missing in this signed build (free SideStore/sideload builds strip it). Use 'Get Latest Loxis Health Data' with Shortcuts' 'Log Health Sample' action instead."
            _ = try? publish(msg)
            return msg
        } catch HealthKitManager.Failure.cancelled {
            let msg = "Apple Health permission request was cancelled."
            _ = try? publish(msg)
            return msg
        } catch HealthKitManager.Failure.healthKitError(let detail) {
            let msg = LoxisL10n.tr("health.feature.health_sync_failed", detail)
            _ = try? publish(msg)
            return msg
        } catch {
            let msg = LoxisL10n.tr("health.feature.health_sync_failed", error.localizedDescription)
            _ = try? publish(msg)
            return msg
        }
    }

}

/// Returns today's activity totals and latest measured vitals as JSON text so users
/// (including free sideload builds without HealthKit entitlements) can automate
/// logging to Apple Health via Apple Shortcuts' built-in "Log Health Sample" action.

/// Import only an explicitly configured read-only source, after protected data unlock.
/// The argument is JSON data provided by the user's own Shortcut; nothing is logged or echoed.
struct ImportAppleHealthDataIntent: AppIntent {
    static let title = LocalizedStringResource("health.import.intent.title", defaultValue:"Import Apple Health Data")
    static let description = IntentDescription(LocalizedStringResource("health.import.intent.description", defaultValue:"Imports selected Apple Health samples locally. Requires opt-in and an allowed source in Health settings."))
    static let openAppWhenRun = false
    @Parameter(title: LocalizedStringResource("health.import.intent.payload", defaultValue:"Samples JSON (v1)")) var payload:String
    @MainActor func perform() async throws -> some IntentResult & ReturnsValue<Int> {
        let phone = HealthPhoneSync.shared
        try HealthExportIntentSupport.requireUnlocked(phone)
        let generation = try phone.externalImportGeneration(source:"appleHealthImport")
        guard payload.utf8.count <= AppleHealthImportSchema.maxBytes else { throw HealthWire.Error.full }
        let data = Data(payload.utf8)
        let result = try await Task.detached(priority:.utility) {
            try AppleHealthImportService.shared.importShortcut(data,generation:generation)
        }.value
        return .result(value:result)
    }
}

struct GetLoxisHealthDataIntent: AppIntent {
    static let title: LocalizedStringResource = "Get Latest Loxis Health Data"
    static let description = IntentDescription(
        "Returns today's Loxis activity totals and latest measured vitals as JSON for Apple Shortcuts automations (works even without HealthKit entitlement)."
    )
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif

    @MainActor
    func perform() async throws -> some IntentResult & ReturnsValue<String> {
        let sync = HealthPhoneSync.shared
        let json: String = try await HealthExportIntentSupport.readCurrent(sync, prepare: {
            try await Task.detached(priority: .utility) { () -> String in
                let records = try sync.summaries()
                    .filter { !$0.isSleepFeature && HealthLocalImportPolicy.isNative($0.source) }
                let now = Date()
                let calendar = Calendar.current
                let payload = HealthShortcutsPayloadBuilder.build(from: records, now: now, calendar: calendar)
                let encoder = JSONEncoder()
                encoder.outputFormatting = [.sortedKeys]
                let data = try encoder.encode(payload)
                return String(decoding: data, as: UTF8.self)
            }.value
        }, accept: { json, version in
            sync.isCurrentDashboardSnapshot(version) ? json : nil
        })
        return .result(value: json)
    }
}

struct LoxisHealthDeltaEntity: AppEntity {
    static let typeDisplayRepresentation: TypeDisplayRepresentation = "Loxis Health Delta"
    static let defaultQuery = LoxisHealthDeltaQuery()

    let id = UUID().uuidString

    @Property(title: "Has New Data") var hasNewData: Bool
    @Property(title: "New Steps") var newSteps: Int?
    @Property(title: "Steps Today") var stepsToday: Int?
    @Property(title: "New Distance (m)") var newDistanceMeters: Double?
    @Property(title: "New Floors") var newFloors: Int?
    @Property(title: "New Daylight (min)") var newDaylightMinutes: Double?
    @Property(title: "Heart Rate (bpm)") var heartRateBpm: Double?
    @Property(title: "Heart Rate Date") var heartRateDate: Date?
    @Property(title: "Blood Oxygen (%)") var spo2Percent: Double?
    @Property(title: "Blood Oxygen Date") var spo2Date: Date?
    @Property(title: "HRV SDNN (ms)") var hrvSdnnMs: Double?
    @Property(title: "HRV Date") var hrvDate: Date?
    @Property(title: "Body Fat (%)") var bodyFatPercent: Double?
    @Property(title: "Lean Mass (kg)") var leanMassKg: Double?
    @Property(title: "Body Composition Date") var biaDate: Date?
    @Property(title: "Summary") var summary: String

    var displayRepresentation: DisplayRepresentation {
        DisplayRepresentation(title: "\(summary)")
    }

    init(_ delta: HealthShortcutsDelta) {
        hasNewData = delta.hasNewData
        newSteps = delta.newSteps
        stepsToday = delta.stepsToday
        newDistanceMeters = delta.newDistanceMeters
        newFloors = delta.newFloors
        newDaylightMinutes = delta.newDaylightMinutes
        heartRateBpm = delta.heartRateBpm
        heartRateDate = delta.heartRateDate
        spo2Percent = delta.spo2Percent
        spo2Date = delta.spo2Date
        hrvSdnnMs = delta.hrvSdnnMs
        hrvDate = delta.hrvDate
        bodyFatPercent = delta.bodyFatPercent
        leanMassKg = delta.leanMassKg
        biaDate = delta.biaDate
        summary = delta.summary
    }
}

struct LoxisHealthDeltaQuery: EntityQuery {
    func entities(for identifiers: [LoxisHealthDeltaEntity.ID]) async throws -> [LoxisHealthDeltaEntity] { [] }
    func suggestedEntities() async throws -> [LoxisHealthDeltaEntity] { [] }
}

struct GetNewLoxisHealthDeltaIntent: AppIntent {
    static let title: LocalizedStringResource = "Get New Loxis Health Data"
    static let description = IntentDescription(
        "Legacy read-only preview of activity and vitals. For automatic sync, use the current Loxis Health Sync shortcut with individual sample receipts."
    )
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif

    @Parameter(title: "Mark as Synced", default: true) var markAsSynced: Bool

    @MainActor
    func perform() async throws -> some IntentResult & ReturnsValue<LoxisHealthDeltaEntity> & ProvidesDialog {
        // Preserve the ID and its old default so installed, unsafe shortcuts
        // stop here before any cursor change or downstream Apple Health write.
        guard !markAsSynced else { throw HealthExportAutomationError.legacyShortcutRequiresUpgrade }
        let sync = HealthPhoneSync.shared
        let result: (entity: LoxisHealthDeltaEntity, dialog: IntentDialog) =
            try await HealthExportIntentSupport.readCurrent(sync, prepare: {
                let prepared = try await Task.detached(priority: .utility) {
                    let records = try sync.summaries().filter { !$0.isSleepFeature && HealthLocalImportPolicy.isNative($0.source) }
                    return sync.prepareShortcutsDelta(from: records)
                }.value
                let entity = LoxisHealthDeltaEntity(prepared.delta)
                let dialog = IntentDialog(stringLiteral: entity.summary)
                return (prepared: prepared, entity: entity, dialog: dialog)
            }, accept: { candidate, version in
                guard sync.commitShortcutsDelta(candidate.prepared, version: version, markAsSynced: false)
                else { return nil }
                return (candidate.entity, candidate.dialog)
            })
        return .result(value: result.entity, dialog: result.dialog)
    }
}

// The value returned to Shortcuts is a transient, read-only sample. No data
// is served by entity lookup/Siri suggestions; prepare explicitly while unlocked.
struct LoxisHealthSampleEntity: AppEntity {
    static let typeDisplayRepresentation: TypeDisplayRepresentation = "Loxis Health Sample"
    static let defaultQuery = LoxisHealthSampleQuery()
    let id = UUID().uuidString
    @Property(title: "Metric") var metric: String
    @Property(title: "Value") var value: Double
    @Property(title: "Unit") var unit: String
    @Property(title: "Date") var date: Date
    @Property(title: "Receipt") var receipt: String

    var displayRepresentation: DisplayRepresentation { DisplayRepresentation(title: "\(metric)") }

    init(_ sample: HealthShortcutPendingSample) {
        metric = sample.metric.rawValue
        value = sample.value
        unit = sample.unit
        date = sample.date
        receipt = sample.receipt
    }
}

struct LoxisHealthSampleQuery: EntityQuery {
    func entities(for identifiers: [LoxisHealthSampleEntity.ID]) async throws -> [LoxisHealthSampleEntity] { [] }
    func suggestedEntities() async throws -> [LoxisHealthSampleEntity] { [] }
}

struct GetPendingLoxisHealthSamplesIntent: AppIntent {
    static let title: LocalizedStringResource = "Get Pending Loxis Health Samples"
    static let description = IntentDescription(
        "Returns pending measured Loxis activity and vitals without marking them as synced. For each sample, claim its receipt first; only if the claim succeeds, log it to Apple Health and acknowledge that same receipt."
    )
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif

    @MainActor
    func perform() async throws -> some IntentResult & ReturnsValue<[LoxisHealthSampleEntity]> {
        let sync = HealthPhoneSync.shared
        let result: Result<[LoxisHealthSampleEntity], Error> =
            try await HealthExportIntentSupport.readCurrent(sync, prepare: {
                let worker = Task.detached(priority: .utility) {
                    try Task.checkCancellation()
                    let version = sync.dashboardSnapshotVersion
                    return (version, sync.pendingShortcutHealthSamples(version: version))
                }
                return try await withTaskCancellationHandler { try await worker.value } onCancel: { worker.cancel() }
            }, accept: { draft, version in
                guard draft.0 == version, let prepared = draft.1 else { return nil }
                return sync.withCurrentDashboardSnapshot(version) {
                    prepared.map { $0.map(LoxisHealthSampleEntity.init) }
                }
            })
        return .result(value: try result.get())
    }
}

struct ClaimLoxisHealthSampleIntent: AppIntent {
    static let title: LocalizedStringResource = "Claim Loxis Health Sample"
    static let description = IntentDescription(
        "Reserves one pending sample immediately before Log Health Sample. Log and acknowledge only when the result is true. A claim does not mean Apple Health saved the sample."
    )
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif
    @Parameter(title: "Receipt") var receipt: String

    @MainActor
    func perform() async throws -> some IntentResult & ReturnsValue<Bool> {
        let sync = HealthPhoneSync.shared
        try Task.checkCancellation()
        try HealthExportIntentSupport.requireUnlocked(sync)
        let version = sync.dashboardSnapshotVersion, token = receipt
        let worker = Task.detached(priority: .utility) {
            try Task.checkCancellation()
            return sync.claimShortcutHealthSample(token, version: version)
        }
        guard let result = try await withTaskCancellationHandler(operation: { try await worker.value }, onCancel: { worker.cancel() })
        else { throw HealthExportAutomationError.staleSnapshot }
        return .result(value: try result.get())
    }
}

struct AcknowledgeLoxisHealthSampleIntent: AppIntent {
    static let title: LocalizedStringResource = "Acknowledge Loxis Health Sample"
    static let description = IntentDescription(
        "Run only after Apple Health has logged the matching claimed sample successfully. This confirms only its receipt in Loxis; it does not write to Apple Health."
    )
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif
    @Parameter(title: "Receipt") var receipt: String

    @MainActor
    func perform() async throws -> some IntentResult & ReturnsValue<Bool> {
        let sync = HealthPhoneSync.shared
        try Task.checkCancellation()
        try HealthExportIntentSupport.requireUnlocked(sync)
        guard let result = sync.acknowledgeShortcutHealthSample(receipt, version: sync.dashboardSnapshotVersion) else {
            throw HealthExportAutomationError.staleSnapshot
        }
        return .result(value: try result.get())
    }
}

// Separate coarse Sleep action for free builds. It is not the direct
// HealthKit stage exporter and does not change that export's consent gate.
struct LoxisSleepIntervalEntity: AppEntity {
    static let typeDisplayRepresentation: TypeDisplayRepresentation = "Loxis Sleep Interval"
    static let defaultQuery = LoxisSleepIntervalQuery()

    let id: String
    @Property(title: "Start Date") var startDate: Date
    @Property(title: "End Date") var endDate: Date
    @Property(title: "Sleep Value") var sleepValue: String
    @Property(title: "Receipt") var receipt: String

    var displayRepresentation: DisplayRepresentation {
        DisplayRepresentation(title: "\(sleepValue)")
    }

    init(_ pending: HealthShortcutsSleepExportLedger.Pending) {
        id = pending.interval.id
        startDate = pending.interval.startDate
        endDate = pending.interval.endDate
        sleepValue = pending.interval.sleepValue.rawValue
        receipt = pending.receipt
    }
}

struct LoxisSleepIntervalQuery: EntityQuery {
    // Receipts only come from a fresh, explicitly invoked pending action.
    func entities(for identifiers: [LoxisSleepIntervalEntity.ID]) async throws -> [LoxisSleepIntervalEntity] { [] }
    func suggestedEntities() async throws -> [LoxisSleepIntervalEntity] { [] }
}

struct GetLoxisSleepIntervalsIntent: AppIntent {
    static let title: LocalizedStringResource = "Get Pending Loxis Sleep Intervals"
    static let description = IntentDescription(
        "Returns pending Asleep and Awake wellness estimates from complete, approved Loxis watch sessions. Log each interval to Apple Health, then acknowledge its receipt. Does not infer unobserved sleep or export detailed sleep stages."
    )
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif

    private struct Draft: Sendable {
        let version: HealthDashboardSnapshotVersion
        let intervals: [HealthShortcutsSleepInterval]
    }

    @MainActor
    func perform() async throws -> some IntentResult & ReturnsValue<[LoxisSleepIntervalEntity]> {
        let sync = HealthPhoneSync.shared
        try HealthExportIntentSupport.requireUnlocked(sync)
        guard sync.hasSleepShortcutAuthority else {
            throw HealthExportAutomationError.sleepConsentRequired
        }
        let pending: Result<[LoxisSleepIntervalEntity], Error> =
            try await HealthExportIntentSupport.readCurrent(sync, prepare: {
                let worker = Task.detached(priority: .utility) { () throws -> Draft in
                    try Task.checkCancellation()
                    let now = Date(), calendar = Calendar.current
                    let raw = try sync.dashboardSnapshotWithDiagnostics(now: now, allowMarkerlessRecovery: false)
                    guard raw.provenance.authorizedPeerPresent else { throw HealthExportAutomationError.sleepConsentRequired }
                    guard raw.unreadableHeaderCount == 0 else { throw HealthExportAutomationError.incompleteSleepStorage }
                    // An ordinary content race is handled by the bounded retry
                    // after this read; do not publish or infer a stale snapshot.
                    guard sync.isCurrentSleepShortcutSnapshot(raw.version) else { return .init(version:raw.version, intervals:[]) }
                    let dashboard = HealthAnalytics.dashboard(records: raw.analyticsRecords, now: now, calendar: calendar,
                        allowMarkerlessRecovery: false, profile: raw.profile, scoreEligibleIDs: raw.scoreEligibleIDs,
                        hydration: raw.hydration, unreadableHeaderCount: raw.unreadableHeaderCount,
                        v2Inference: .init(run: { validation in
                            guard !Task.isCancelled, sync.isCurrentSleepShortcutSnapshot(raw.version)
                            else { return .init(stages: [], diagnostics: []) }
                            return CoreMLSleepStageV2.inferPrimary(validation)
                        }))
                    try Task.checkCancellation()
                    let intervals = dashboard.nights.flatMap { night in
                        HealthShortcutsSleepExportPlan.intervals(assessment: night.scoreAssessment,
                            windows: night.stageWindows, records: raw.analyticsRecords, eligibleIDs: raw.scoreEligibleIDs, now: now)
                    }
                    return .init(version: raw.version, intervals: intervals)
                }
                return try await withTaskCancellationHandler { try await worker.value } onCancel: { worker.cancel() }
            }, accept: { draft, version in
                guard draft.version == version,
                      let prepared = sync.pendingSleepShortcutIntervals(draft.intervals, version: version)
                else { return nil }
                let output = prepared.map { $0.map(LoxisSleepIntervalEntity.init) }
                // Preparing receipts has no durable side effects. Recheck
                // before handing their typed interval data to Shortcuts.
                return sync.isCurrentSleepShortcutSnapshot(version) ? output : nil
            })
        return .result(value: try pending.get())
    }
}

struct AcknowledgeLoxisSleepIntervalIntent: AppIntent {
    static let title: LocalizedStringResource = "Acknowledge Loxis Sleep Interval"
    static let description = IntentDescription(
        "Run only after the matching interval has been successfully logged to Apple Health. This acknowledges the receipt locally; it does not write to Apple Health."
    )
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif
    @Parameter(title: "Receipt") var receipt: String

    @MainActor
    func perform() async throws -> some IntentResult & ReturnsValue<Bool> {
        let sync = HealthPhoneSync.shared
        try Task.checkCancellation()
        try HealthExportIntentSupport.requireUnlocked(sync)
        let version = sync.dashboardSnapshotVersion
        guard let result = sync.acknowledgeSleepShortcutInterval(receipt, version: version) else {
            throw HealthExportAutomationError.staleSnapshot
        }
        _ = try result.get() // An already acknowledged current receipt is harmless.
        return .result(value: true)
    }
}

struct ResetLoxisSleepExportIntent: AppIntent {
    static let title: LocalizedStringResource = "Reset Loxis Sleep Export"
    static let description = IntentDescription(
        "Clears only Loxis' sleep receipts. Already logged Apple Health samples are not removed. Resetting can cause duplicates if those samples are logged again."
    )
    static let openAppWhenRun = false
    @Parameter(title: "I understand existing Apple Health samples are not removed", default: false)
    var confirmReset: Bool

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog {
        guard confirmReset else { return .result(dialog: "Sleep export receipts were not reset.") }
        let sync = HealthPhoneSync.shared
        try Task.checkCancellation()
        try HealthExportIntentSupport.requireUnlocked(sync)
        guard let result = sync.resetSleepShortcutReceipts(version: sync.dashboardSnapshotVersion) else {
            throw HealthExportAutomationError.staleSnapshot
        }
        try result.get()
        return .result(dialog: "Sleep export receipts reset. Existing Apple Health samples were not removed.")
    }
}

struct ResetLoxisShortcutsSyncIntent: AppIntent {
    static let title: LocalizedStringResource = "Reset Loxis Shortcuts Sync"

    func perform() async throws -> some IntentResult & ProvidesDialog {
        // A saved shortcut can invoke this old action without a fresh human
        // decision. Never silently rewind counters or replay uncertain writes.
        return .result(dialog: "Nothing was reset. Open Loxis Health settings to review pending writes or continue from the previous sync baseline. Existing Apple Health samples were not changed.")
    }
}

struct LoxisHealthShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: ImportAppleHealthDataIntent(),
            phrases: ["Import Apple Health data into \(.applicationName)"],
            shortTitle: LocalizedStringResource("health.import.intent.title", defaultValue: "Import Apple Health Data"),
            systemImageName: "square.and.arrow.down"
        )
        AppShortcut(
            intent: GetPendingLoxisHealthSamplesIntent(),
            phrases: [
                "Get pending \(.applicationName) health samples"
            ],
            shortTitle: "Get Pending Health Samples",
            systemImageName: "heart.text.square"
        )
        AppShortcut(
            intent: ExportLoxisHealthIntent(),
            phrases: [
                "Sync \(.applicationName) to Apple Health",
                "Export \(.applicationName) health to Apple Health"
            ],
            shortTitle: "Sync Health to Apple Health",
            systemImageName: "heart.fill"
        )
        AppShortcut(
            intent: GetLoxisSleepIntervalsIntent(),
            phrases: [
                "Get pending \(.applicationName) sleep intervals"
            ],
            shortTitle: "Get Pending Sleep Intervals",
            systemImageName: "bed.double"
        )
        AppShortcut(
            intent: GetLoxisHealthDataIntent(),
            phrases: [
                "Get \(.applicationName) health data",
                "Get latest \(.applicationName) vitals"
            ],
            shortTitle: "Get Latest Loxis Health Data",
            systemImageName: "waveform.path.ecg"
        )
    }
}

struct LoxisHealthShortcutsPayload: Codable, Equatable {
    var generatedAtIso: String
    var stepsToday: Int?
    var distanceMetersToday: Double?
    var floorsToday: Int?
    var caloriesKcalToday: Double?
    var caloriesIncludesBmr: Bool
    var daylightMinutesToday: Double?
    var latestHeartRateBpm: Double?
    var latestHeartRateAtIso: String?
    var latestSpo2Percent: Double?
    var latestSpo2AtIso: String?
    var latestHrvSdnnMs: Double?
    var latestHrvAtIso: String?
    var latestSkinTempCelsius: Double?
    var latestSkinTempAtIso: String?
    var latestBodyFatPercent: Double?
    var latestLeanMassKg: Double?
    var latestBiaAtIso: String?
}

enum HealthShortcutsPayloadBuilder {
    static func build(from records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current) -> LoxisHealthShortcutsPayload {
        let iso = ISO8601DateFormatter()
        let measured = HealthShortcutsSelection.localMeasured(records)

        func latestValue(kind: String, key: String) -> (Double, String)? {
            guard let row = HealthShortcutsSelection.latest(kind, keys: [key], in: measured),
                  let value = row.values[key] else { return nil }
            let ts = iso.string(from: Date(timeIntervalSince1970: Double(row.endMs) / 1000))
            return (value, ts)
        }

        let steps = HealthVitalCatalog.todayTotal(for: "steps", in: measured, now: now, calendar: calendar).map { Int($0.value.rounded()) }
        let dist = HealthVitalCatalog.todayTotal(for: "distance", in: measured, now: now, calendar: calendar)?.value
        let floors = HealthVitalCatalog.todayTotal(for: "floors", in: measured, now: now, calendar: calendar).map { Int($0.value.rounded()) }
        let calories = HealthVitalCatalog.todayTotal(for: "calories", in: measured, now: now, calendar: calendar)?.value
        let daylight = HealthVitalCatalog.todayTotal(for: "daylight", in: measured, now: now, calendar: calendar)?.value
        let includesBmr = HealthVitalCatalog.caloriesIncludeBmr(in: measured, now: now, calendar: calendar)

        let hr = latestValue(kind: "heartRate", key: "bpm")
        let spo2 = latestValue(kind: "spo2", key: "percent")
        let hrv = latestValue(kind: "hrv", key: "sdnnMs")
        let temp = latestValue(kind: "skinTemp", key: "celsius")
        let biaFat = latestValue(kind: "bia", key: "bodyFatPercent")
        let biaLean = latestValue(kind: "bia", key: "leanMassKg")

        return LoxisHealthShortcutsPayload(
            generatedAtIso: iso.string(from: now),
            stepsToday: steps,
            distanceMetersToday: dist,
            floorsToday: floors,
            caloriesKcalToday: calories,
            caloriesIncludesBmr: includesBmr,
            daylightMinutesToday: daylight,
            latestHeartRateBpm: hr?.0,
            latestHeartRateAtIso: hr?.1,
            latestSpo2Percent: spo2?.0,
            latestSpo2AtIso: spo2?.1,
            latestHrvSdnnMs: hrv?.0,
            latestHrvAtIso: hrv?.1,
            latestSkinTempCelsius: temp?.0,
            latestSkinTempAtIso: temp?.1,
            latestBodyFatPercent: biaFat?.0,
            latestLeanMassKg: biaLean?.0,
            latestBiaAtIso: biaFat?.1 ?? biaLean?.1
        )
    }
}
#endif
