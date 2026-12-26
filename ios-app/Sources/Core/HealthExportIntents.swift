#if os(iOS)
import AppIntents
import Foundation

enum HealthExportAutomationError: LocalizedError {
    case unavailable
    case noData

    var errorDescription: String? {
        switch self {
        case .unavailable:
            return "Apple Health is unavailable on this device or this signed app lacks HealthKit access. Use 'Get Latest Loxis Health Data' with Shortcuts' Log Health Sample action instead."
        case .noData:
            return "No Loxis health records are stored on this iPhone yet."
        }
    }
}

/// Directly pushes all eligible measured Loxis health samples into Apple HealthKit
/// (deduplicated via `HKMetadataKeySyncIdentifier`). Requires HealthKit entitlement.
struct ExportLoxisHealthIntent: AppIntent {
    static let title: LocalizedStringResource = "Sync Health to Apple Health"
    static let description = IntentDescription(
        "Exports all eligible measured Loxis health data (steps, distance, floors, heart rate, SpO2, HRV, body composition, and breathing) to Apple Health without duplicates."
    )
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif

    @MainActor
    func perform() async throws -> some IntentResult & ReturnsValue<String> & ProvidesDialog {
        let summary = try await Self.performExport()
        return .result(value: summary, dialog: IntentDialog(stringLiteral: summary))
    }

    static func performExport() async throws -> String {
        let records = (try? await Task.detached(priority: .utility) {
            try HealthPhoneSync.shared.summaries()
                .filter { $0.kind != "sleepEpoch" && $0.kind != "sleepSession" }
        }.value) ?? []
        guard !records.isEmpty else {
            let msg = HealthExportAutomationError.noData.localizedDescription
            UserDefaults.standard.set(msg, forKey: HealthAppleSyncPrefs.lastExportStatusKey)
            throw HealthExportAutomationError.noData
        }
        do {
            let health = HealthKitManager()
            let report = try await health.export(records: records, sleepWindows: [], includeSleepStages: false)
            let now = Date()
            if report.submitted > 0 {
                UserDefaults.standard.set(now, forKey: HealthAppleSyncPrefs.lastExportKey)
            }
            let summary = "Exported \(report.submitted) samples to Apple Health (\(report.skipped) skipped)."
            UserDefaults.standard.set(summary, forKey: HealthAppleSyncPrefs.lastExportStatusKey)
            return summary
        } catch HealthKitManager.Failure.unavailable {
            let msg = HealthExportAutomationError.unavailable.localizedDescription
            UserDefaults.standard.set(msg, forKey: HealthAppleSyncPrefs.lastExportStatusKey)
            throw HealthExportAutomationError.unavailable
        } catch {
            let msg = "Apple Health sync failed: \(error.localizedDescription)"
            UserDefaults.standard.set(msg, forKey: HealthAppleSyncPrefs.lastExportStatusKey)
            throw error
        }
    }
}

/// Returns today's activity totals and latest measured vitals as JSON text so users
/// (including free sideload builds without HealthKit entitlements) can automate
/// logging to Apple Health via Apple Shortcuts' built-in "Log Health Sample" action.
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
        let json = try await Task.detached(priority: .utility) { () -> String in
            let records = try HealthPhoneSync.shared.summaries()
                .filter { $0.kind != "sleepEpoch" && $0.kind != "sleepSession" }
            let now = Date()
            let calendar = Calendar.current
            let payload = HealthShortcutsPayloadBuilder.build(from: records, now: now, calendar: calendar)
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys]
            let data = try encoder.encode(payload)
            return String(decoding: data, as: UTF8.self)
        }.value
        return .result(value: json)
    }
}

struct LoxisHealthShortcutsPayload: Codable, Equatable {
    var generatedAtIso: String
    var stepsToday: Int?
    var distanceMetersToday: Double?
    var floorsToday: Int?
    var caloriesKcalToday: Double?
    var caloriesIncludesBmr: Bool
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
        let measured = records.filter { $0.quality == "measured" }.sorted { $0.endMs > $1.endMs }

        func latestValue(kind: String, key: String) -> (Double, String)? {
            guard let row = measured.first(where: { $0.kind == kind && $0.values[key]?.isFinite == true }),
                  let value = row.values[key] else { return nil }
            let ts = iso.string(from: Date(timeIntervalSince1970: Double(row.endMs) / 1000))
            return (value, ts)
        }

        let steps = HealthVitalCatalog.todayTotal(for: "steps", in: measured, now: now, calendar: calendar).map { Int($0.value.rounded()) }
        let dist = HealthVitalCatalog.todayTotal(for: "distance", in: measured, now: now, calendar: calendar)?.value
        let floors = HealthVitalCatalog.todayTotal(for: "floors", in: measured, now: now, calendar: calendar).map { Int($0.value.rounded()) }
        let calories = HealthVitalCatalog.todayTotal(for: "calories", in: measured, now: now, calendar: calendar)?.value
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
