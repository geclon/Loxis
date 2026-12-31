import Foundation
import CryptoKit
import Security

public struct HealthShortcutsDelta: Codable, Equatable, Sendable {
    public let generatedAt: Date
    public let hasNewData: Bool
    public let newSteps: Int?
    public let stepsToday: Int?
    public let newDistanceMeters: Double?
    public let newFloors: Int?
    public let newDaylightMinutes: Double?
    public let heartRateBpm: Double?
    public let heartRateDate: Date?
    public let spo2Percent: Double?
    public let spo2Date: Date?
    public let hrvSdnnMs: Double?
    public let hrvDate: Date?
    public let bodyFatPercent: Double?
    public let leanMassKg: Double?
    public let biaDate: Date?
    public let summary: String
}

// Both Shortcuts APIs must filter source before selecting the latest row or
// advancing a cursor. A newer cloud RMSSD must not hide an older native SDNN.
enum HealthShortcutsSelection {
    static func localMeasured(_ records: [HealthRecord]) -> [HealthRecord] {
        records.filter { HealthLocalImportPolicy.isNative($0.source) && $0.quality == "measured" }
    }

    static func latest(_ kind: String, keys: [String], in records: [HealthRecord]) -> HealthRecord? {
        localMeasured(records).lazy.filter { record in
            record.kind == kind && keys.contains(where: { record.values[$0]?.isFinite == true })
        }.max(by: { ($0.endMs, $0.id) < ($1.endMs, $1.id) })
    }
}

/// Bounded optimistic reads for the two local-data Shortcut actions. Preparation
/// is read-only; accept must either publish once or return nil without a commit.
enum HealthShortcutsSnapshotRetry {
    enum Failure: Error { case staleSnapshot }

    @MainActor
    static func run<Prepared, Value>(
        snapshot: @MainActor () -> HealthDashboardSnapshotVersion,
        requireUnlocked: @MainActor () throws -> Void,
        prepare: @MainActor () async throws -> Prepared,
        accept: @MainActor (Prepared, HealthDashboardSnapshotVersion) -> Value?
    ) async throws -> Value {
        try Task.checkCancellation()
        try requireUnlocked()
        let authorization = snapshot().authorization
        // One initial attempt plus at most three retries. Never adopt a new
        // connection, consent or protection epoch during this invocation.
        for retry in 0...3 {
            try Task.checkCancellation()
            try requireUnlocked()
            let version = snapshot()
            guard version.authorization == authorization else { throw Failure.staleSnapshot }
            try Task.checkCancellation()
            let prepared = try await prepare()
            try Task.checkCancellation()
            try requireUnlocked()
            let current = snapshot()
            guard current.authorization == authorization else { throw Failure.staleSnapshot }
            // The acceptance closure still enforces the full version under
            // the dashboard lock (and the delta ledger CAS where applicable).
            try Task.checkCancellation()
            if current == version, let value = accept(prepared, version) {
                return value // Never recheck or retry an already committed delta.
            }
            try Task.checkCancellation()
            try requireUnlocked()
            let next = snapshot()
            // Only a change to content permits another entirely fresh read.
            // A same-content cursor CAS failure, for example, stays stale.
            guard retry < 3, next.authorization == authorization, next.content != version.content
            else { throw Failure.staleSnapshot }
        }
        throw Failure.staleSnapshot
    }
}

public enum HealthShortcutsSyncLedger {
    fileprivate static let cursorKey = "loxis_health_shortcuts_cursor_v1"
    fileprivate static let lastSyncKey = "loxis_health_shortcuts_last_sync_v1"
    // A reset invalidates an outstanding preparation even if the cursor was
    // empty before and after it. The token contains no health or peer data.
    fileprivate static let revisionKey = "loxis_health_shortcuts_cursor_revision_v1"
    fileprivate static let lock = NSLock()

    fileprivate struct CursorWitness: Equatable, Sendable {
        let data: Data?
        let revision: String?
    }

    struct PreparedDelta: Sendable {
        let delta: HealthShortcutsDelta
        fileprivate let witness: CursorWitness
        fileprivate let nextCursor: Data?
    }

    fileprivate struct Cursor: Codable {
        var dayKey = ""
        var totals: [String: Double] = [:]
        var vitals: [String: VitalCursor] = [:]
    }

    fileprivate struct VitalCursor: Codable {
        let endMs: Int64
        let id: String
    }

    public static func lastSyncDate(defaults: UserDefaults = .standard) -> Date? {
        lock.lock()
        defer { lock.unlock() }
        return defaults.object(forKey: lastSyncKey) as? Date
    }

    @discardableResult
    public static func reset(defaults: UserDefaults = .standard) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard HealthShortcutReceipts.eraseLocked(defaults) else { return false }
        defaults.removeObject(forKey: cursorKey)
        defaults.removeObject(forKey: lastSyncKey)
        defaults.set(UUID().uuidString, forKey: revisionKey)
        return defaults.synchronize()
    }

    private static func witness(_ defaults: UserDefaults) -> CursorWitness {
        .init(data: defaults.data(forKey: cursorKey), revision: defaults.string(forKey: revisionKey))
    }

    // Snapshot the ledger, calculate outside both the ledger and dashboard
    // locks. No cursor or last-sync mutation occurs during preparation.
    static func prepareDelta(
        from records: [HealthRecord],
        now: Date = Date(),
        calendar: Calendar = .current,
        defaults: UserDefaults = .standard
    ) -> PreparedDelta {
        lock.lock()
        let before = witness(defaults)
        lock.unlock()
        return calculate(from: records, now: now, calendar: calendar, before: before)
    }

    // Called while the originating dashboard generation is held current.
    // A competing Shortcut run/reset must not overwrite a newer ledger.
    static func commit(_ prepared: PreparedDelta, markAsSynced: Bool, defaults: UserDefaults = .standard) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return commitLocked(prepared, markAsSynced: markAsSynced, defaults: defaults)
    }

    private static func commitLocked(_ prepared: PreparedDelta, markAsSynced: Bool, defaults: UserDefaults) -> Bool {
        guard witness(defaults) == prepared.witness else { return false }
        guard markAsSynced, prepared.delta.hasNewData else { return true }
        guard defaults.object(forKey: HealthShortcutReceipts.key) == nil,
              let data = prepared.nextCursor else { return false }
        defaults.set(data, forKey: cursorKey)
        defaults.set(prepared.delta.generatedAt, forKey: lastSyncKey)
        defaults.set(UUID().uuidString, forKey: revisionKey)
        return true
    }

    // Preserve the synchronous ledger API for local callers; the AppIntent
    // uses the explicit prepare/commit pair and a dashboard generation fence.
    public static func nextDelta(
        from records: [HealthRecord],
        now: Date = Date(),
        calendar: Calendar = .current,
        markAsSynced: Bool = true,
        defaults: UserDefaults = .standard
    ) -> HealthShortcutsDelta {
        lock.lock()
        defer { lock.unlock() }
        let prepared = calculate(from: records, now: now, calendar: calendar, before: witness(defaults))
        _ = commitLocked(prepared, markAsSynced: markAsSynced, defaults: defaults)
        return prepared.delta
    }

    private static func calculate(
        from records: [HealthRecord],
        now: Date,
        calendar: Calendar,
        before: CursorWitness
    ) -> PreparedDelta {
        let nowMs = now.timeIntervalSince1970 * 1000
        let eligible = HealthShortcutsSelection.localMeasured(records).filter {
            !$0.isSleepFeature && !$0.isProtectedSleepMetadata &&
                $0.startMs >= 0 && $0.endMs >= $0.startMs && Double($0.endMs) <= nowMs &&
                ($0.kind != "distance" || $0.values["walkingRunning"] == 1)
        }
        let stepsToday = HealthDailyTotals.todayTotal(for: "steps", in: eligible, now: now, calendar: calendar)?.value
        let dayFormatter = DateFormatter()
        dayFormatter.locale = Locale(identifier: "en_US_POSIX")
        dayFormatter.calendar = Calendar(identifier: .gregorian)
        dayFormatter.timeZone = calendar.timeZone
        dayFormatter.dateFormat = "yyyy-MM-dd"
        let dayKey = dayFormatter.string(from: now)

        var cursor = before.data.flatMap { try? JSONDecoder().decode(Cursor.self, from: $0) } ?? Cursor()
        if cursor.dayKey != dayKey {
            cursor.dayKey = dayKey
            cursor.totals.removeAll()
        }

        func cumulativeDelta<Value>(for kind: String, total: Double?, convert: (Double) -> Value?) -> Value? {
            guard let total, total > 0 else { return nil }
            let prior = cursor.totals[kind] ?? 0
            // A lower total indicates a counter reset within the same day.
            let difference = total < prior ? total : total - prior
            guard let value = convert(difference) else { return nil }
            cursor.totals[kind] = total
            return value
        }

        func decimalDelta(for kind: String) -> Double? {
            let total = HealthDailyTotals.todayTotal(for: kind, in: eligible, now: now, calendar: calendar)?.value
            return cumulativeDelta(for: kind, total: total) { difference in
                let rounded = (difference * 10).rounded() / 10
                return rounded.isFinite && rounded > 0 ? rounded : nil
            }
        }

        func positiveInteger(_ value: Double) -> Int? {
            guard let rounded = Int(exactly: value.rounded()), rounded > 0 else { return nil }
            return rounded
        }

        func newVital(_ kind: String, keys: [String]) -> HealthRecord? {
            guard let record = HealthShortcutsSelection.latest(kind, keys: keys, in: eligible) else { return nil }
            if let prior = cursor.vitals[kind], (record.endMs, record.id) <= (prior.endMs, prior.id) { return nil }
            cursor.vitals[kind] = VitalCursor(endMs: record.endMs, id: record.id)
            return record
        }

        func value(_ key: String, in record: HealthRecord?) -> Double? {
            guard let value = record?.values[key], value.isFinite else { return nil }
            return value
        }

        func date(of record: HealthRecord?) -> Date? {
            record.map { Date(timeIntervalSince1970: Double($0.endMs) / 1000) }
        }

        let newSteps = cumulativeDelta(for: "steps", total: stepsToday, convert: positiveInteger)
        let floorsToday = HealthDailyTotals.todayTotal(for: "floors", in: eligible, now: now, calendar: calendar)?.value
        let newFloors = cumulativeDelta(for: "floors", total: floorsToday, convert: positiveInteger)
        let distance = decimalDelta(for: "distance")
        let daylight = decimalDelta(for: "daylight")
        let heartRate = newVital("heartRate", keys: ["bpm"])
        let spo2 = newVital("spo2", keys: ["percent"])
        let hrv = newVital("hrv", keys: ["sdnnMs"])
        let bia = newVital("bia", keys: ["bodyFatPercent", "leanMassKg"])

        var items: [String] = []
        if let newSteps { items.append("\(newSteps) steps") }
        if let distance { items.append("\(distance) m") }
        if let newFloors { items.append("\(newFloors) floors") }
        if let daylight { items.append("\(daylight) min daylight") }
        if heartRate != nil { items.append("heart rate") }
        if spo2 != nil { items.append("blood oxygen") }
        if hrv != nil { items.append("HRV") }
        if bia != nil { items.append("body composition") }
        let hasNewData = !items.isEmpty
        let delta = HealthShortcutsDelta(
            generatedAt: now,
            hasNewData: hasNewData,
            newSteps: newSteps,
            stepsToday: stepsToday.flatMap { Int(exactly: $0.rounded()) },
            newDistanceMeters: distance,
            newFloors: newFloors,
            newDaylightMinutes: daylight,
            heartRateBpm: value("bpm", in: heartRate),
            heartRateDate: date(of: heartRate),
            spo2Percent: value("percent", in: spo2),
            spo2Date: date(of: spo2),
            hrvSdnnMs: value("sdnnMs", in: hrv),
            hrvDate: date(of: hrv),
            bodyFatPercent: value("bodyFatPercent", in: bia),
            leanMassKg: value("leanMassKg", in: bia),
            biaDate: date(of: bia),
            summary: hasNewData ? "New Loxis health data: \(items.joined(separator: ", "))."
                : "No new health data since last Shortcuts sync."
        )
        return .init(delta: delta, witness: before, nextCursor: hasNewData ? (try? JSONEncoder().encode(cursor)) : nil)
    }
}

enum HealthShortcutMetric: String, CaseIterable, Codable, Sendable {
    case steps, distance, floors, daylight, heartRate, spo2, sdnn, bodyFatPercent, leanMassKg

    var unit: String {
        switch self {
        case .steps, .floors: return "count"
        case .distance: return "m"
        case .daylight: return "min"
        case .heartRate: return "count/min"
        case .spo2, .bodyFatPercent: return "%"
        case .sdnn: return "ms"
        case .leanMassKg: return "kg"
        }
    }

    fileprivate var vital: (kind: String, field: String)? {
        switch self {
        case .heartRate: return ("heartRate", "bpm")
        case .spo2: return ("spo2", "percent")
        case .sdnn: return ("hrv", "sdnnMs")
        case .bodyFatPercent: return ("bia", "bodyFatPercent")
        case .leanMassKg: return ("bia", "leanMassKg")
        default: return nil
        }
    }
}

struct HealthShortcutPendingSample: Sendable {
    let metric: HealthShortcutMetric
    let value: Double
    let unit: String
    let date: Date
    let receipt: String
}

struct HealthShortcutHeldSample: Sendable {
    let id: UUID
    let metric: HealthShortcutMetric
    let value: Double
    let unit: String
    let date: Date
    let isVerifiedRetry: Bool
}

/// Single app-process writer, same lock as legacy writes/erase. Preparing never
/// changes disk. Claim before Apple Log; ACK after it. A crash between actions
/// leaves a held row for manual reconciliation, not an automatic second log.
enum HealthShortcutReceipts {
    enum Failure: LocalizedError {
        case legacyDecision, corrupt, stale, persistence
        var errorDescription: String? {
            switch self {
            case .legacyDecision: return "The older Shortcuts sync cannot confirm Apple Health writes. Review the sync history in Loxis before continuing."
            case .corrupt: return "The local Shortcuts receipt history could not be read. Nothing was reset or re-exported."
            case .stale: return "This health receipt is no longer current. Check interrupted writes in Loxis before retrying."
            case .persistence: return "The Shortcuts receipt could not be saved reliably. Check the held item in Loxis before writing to Apple Health."
            }
        }
    }

    fileprivate static let key = "loxis_health_shortcuts_metric_receipts_v2"
    private static let sealingKey = SymmetricKey(size: .bits256)
    private static let domain = Data("Loxis.local.shortcut.metric-receipt.v2".utf8)

    private struct Mark: Codable, Equatable {
        var day: String?
        var total: Double?
        var endMs: Int64?
        var id: String?
    }

    private struct Hold: Codable {
        var id: UUID
        var next: Mark
        var value: Double
        var date: Date
        var sourceWitness: SourceWitness?
    }

    private struct Slot: Codable {
        var revision: UUID?
        var mark: Mark?
        var hold: Hold?
        var retry: Hold?
        var lastAck: UUID?
    }

    private struct State: Codable {
        var schema = 2
        var slots: [String: Slot] = [:]
    }

    // Seal rather than just encode; opaque outside Loxis. Restart/authorization
    // changes fail closed; durable holds are still visible for explicit repair.
    private struct Ticket: Codable {
        var id: UUID
        var authorization: UUID
        var content: UUID
        var eraseWitness: String?
        var metric: HealthShortcutMetric
        var parent: UUID?
        var next: Mark
        var value: Double
        var date: Date
        var sourceWitness: SourceWitness?
        var retryID: UUID?
        var claimUntil: Date
    }

    private static func locked<T>(_ body: () throws -> T) rethrows -> T {
        HealthShortcutsSyncLedger.lock.lock()
        defer { HealthShortcutsSyncLedger.lock.unlock() }
        return try body()
    }

    private static func hasLegacy(_ d: UserDefaults) -> Bool {
        d.object(forKey: HealthShortcutsSyncLedger.cursorKey) != nil ||
            d.object(forKey: HealthShortcutsSyncLedger.lastSyncKey) != nil
    }


    private struct Envelope: Codable {
        let keyID: UUID
        let sealed: Data
    }

    private static func keyQuery(_ id: UUID) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "com.loxis.app.shortcuts.metric-receipts.v2",
         kSecAttrAccount as String: id.uuidString,
         kSecAttrSynchronizable as String: false]
    }

    #if SWIFT_PACKAGE && os(macOS)
    // SwiftPM tests supply isolated suites. Avoid login-keychain requests for
    // those ephemeral suites; production iOS always uses a device-only key.
    private static var suiteKeys: [UUID: SymmetricKey] = [:]
    #endif

    private static func storageKey(_ id: UUID, create: Bool, defaults d: UserDefaults) throws -> SymmetricKey {
        #if SWIFT_PACKAGE && os(macOS)
        if d !== UserDefaults.standard {
            if create { suiteKeys[id] = SymmetricKey(size: .bits256) }
            guard let k = suiteKeys[id] else { throw Failure.persistence }
            return k
        }
        #endif
        var q = keyQuery(id)
        if create {
            let key = SymmetricKey(size: .bits256)
            q[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            q[kSecValueData as String] = key.withUnsafeBytes { Data($0) }
            guard SecItemAdd(q as CFDictionary, nil) == errSecSuccess else { throw Failure.persistence }
            return key
        }
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var object: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &object) == errSecSuccess,
              let bytes = object as? Data, bytes.count == 32 else { throw Failure.persistence }
        return SymmetricKey(data: bytes)
    }

    private static func envelope(_ d: UserDefaults) throws -> Envelope {
        guard let bytes = d.data(forKey: key), bytes.count <= 192 * 1024,
              let e = try? PropertyListDecoder().decode(Envelope.self, from: bytes)
        else { throw Failure.corrupt }
        return e
    }

    fileprivate static func eraseLocked(_ d: UserDefaults) -> Bool {
        if d.object(forKey: key) != nil {
            // A corrupt envelope cannot establish which device-only key is
            // safe to delete. Never report secure erasure or drop the marker
            // when authentication fails or the key cannot be located.
            guard let e = try? envelope(d), (try? read(d)) != nil else { return false }
            #if SWIFT_PACKAGE && os(macOS)
            if d !== UserDefaults.standard {
                suiteKeys[e.keyID] = nil
                d.removeObject(forKey: key)
                return true
            }
            #endif
            let status = SecItemDelete(keyQuery(e.keyID) as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else { return false }
        }
        d.removeObject(forKey: key)
        return true
    }

    // The only persisted health content is encrypted. The corresponding key
    // is device-only and inaccessible when locked; no pending item leaks to
    // preferences backups or a copied defaults suite.
    private static func read(_ d: UserDefaults) throws -> State {
        guard d.object(forKey: key) != nil else {
            guard !hasLegacy(d) else { throw Failure.legacyDecision }
            return State()
        }
        let e = try envelope(d)
        let k = try storageKey(e.keyID, create: false, defaults: d)
        let domain = Data(("Loxis.local.shortcut.ledger.v2:" + e.keyID.uuidString).utf8)
        guard let box = try? AES.GCM.SealedBox(combined: e.sealed),
              let bytes = try? AES.GCM.open(box, using: k, authenticating: domain),
              let s = try? JSONDecoder().decode(State.self, from: bytes), s.schema == 2,
              s.slots.keys.allSatisfy({ HealthShortcutMetric(rawValue: $0) != nil })
        else { throw Failure.corrupt }
        return s
    }

    private static func save(_ s: State, _ d: UserDefaults) throws {
        let plain = try JSONEncoder().encode(s)
        guard plain.count <= 128 * 1024 else { throw Failure.corrupt }
        let new = d.object(forKey: key) == nil
        let id: UUID
        if new { id = UUID() } else { id = try envelope(d).keyID }
        let k = try storageKey(id, create: new, defaults: d)
        let domain = Data(("Loxis.local.shortcut.ledger.v2:" + id.uuidString).utf8)
        guard let sealed = try AES.GCM.seal(plain, using: k, authenticating: domain).combined
        else { throw Failure.persistence }
        let bytes = try PropertyListEncoder().encode(Envelope(keyID: id, sealed: sealed))
        d.set(bytes, forKey: key)
        // An uncertain result must be reconciled, never re-logged.
        guard d.synchronize() else { throw Failure.persistence }
    }

    static func needsLegacyDecision(defaults d: UserDefaults = .standard) -> Bool {
        locked { d.object(forKey: key) == nil && hasLegacy(d) }
    }

    /// Explicit carry-forward ONLY; zero claims/ACKs are manufactured.
    static func continueFromLegacy(defaults d: UserDefaults = .standard) throws {
        try locked {
            if d.object(forKey: key) != nil { _ = try read(d); return }
            guard hasLegacy(d) else { return }
            guard let data = d.data(forKey: HealthShortcutsSyncLedger.cursorKey),
                  data.count <= 128 * 1024,
                  let old = try? JSONDecoder().decode(HealthShortcutsSyncLedger.Cursor.self, from: data),
                  old.dayKey.count == 10, old.dayKey.range(of: #"^\d{4}-\d{2}-\d{2}$"#, options: .regularExpression) != nil,
                  old.totals.keys.allSatisfy({ ["steps","distance","floors","daylight"].contains($0) }),
                  old.vitals.keys.allSatisfy({ ["heartRate","spo2","hrv","bia"].contains($0) })
            else { throw Failure.corrupt }
            var s = State()
            for m in HealthShortcutMetric.allCases {
                var mark: Mark?
                if let v = m.vital, let row = old.vitals[v.kind] {
                    guard row.endMs >= 0, !row.id.isEmpty, row.id.utf8.count <= 2048 else { throw Failure.corrupt }
                    mark = Mark(endMs: row.endMs, id: row.id)
                } else if let total = old.totals[m.rawValue] {
                    guard total.isFinite && total >= 0 else { throw Failure.corrupt }
                    mark = Mark(day: old.dayKey, total: total)
                }
                if let mark { s.slots[m.rawValue] = Slot(revision: UUID(), mark: mark) }
            }
            try save(s,d)
        }
    }

    private static func seal(_ t: Ticket) throws -> String {
        let bytes = try JSONEncoder().encode(t)
        guard let sealed = try AES.GCM.seal(bytes, using: sealingKey, authenticating: domain).combined
        else { throw Failure.stale }
        return sealed.base64EncodedString()
    }

    private static func open(_ text: String) throws -> Ticket {
        guard text.utf8.count <= 16384, let bytes = Data(base64Encoded: text),
              let box = try? AES.GCM.SealedBox(combined: bytes),
              let plain = try? AES.GCM.open(box, using: sealingKey, authenticating: domain),
              let ticket = try? JSONDecoder().decode(Ticket.self, from: plain)
        else { throw Failure.stale }
        return ticket
    }


    // For a retry, prove the original source is still eligible and unchanged,
    // rather than substituting the newest row or recomputing today's increment.
    // Persist only a small fingerprint and the original calendar; the complete
    // source rows remain exclusively in the local health store.
    private struct SourceWitness: Codable, Equatable {
        let digest: Data
        let calendar: Calendar?
    }

    private struct SourceFact: Codable {
        let id, kind, source, quality: String
        let startMs, endMs: Int64
        let timeZoneIdentifier, importSourceID: String?
        let values: [String: UInt64]

        init(_ row: HealthRecord, keys: Set<String>) {
            id = row.id; kind = row.kind; source = row.source; quality = row.quality
            startMs = row.startMs; endMs = row.endMs
            timeZoneIdentifier = row.timeZoneIdentifier; importSourceID = row.importSourceID
            values = row.values.filter { keys.contains($0.key) }.mapValues { $0.bitPattern }
        }
    }

    private static func sourceWitness(for m: HealthShortcutMetric, mark: Mark, value: Double,
                                      date: Date, in eligible: [HealthRecord],
                                      calendar: Calendar) throws -> SourceWitness? {
        let rows: [HealthRecord], keys: Set<String>, originalCalendar: Calendar?
        if let v = m.vital {
            rows = eligible.filter { $0.kind == v.kind && $0.id == mark.id && $0.endMs == mark.endMs }
            guard rows.count == 1, let row = rows.first, let measured = row.values[v.field],
                  measured.isFinite, measured == value,
                  date == Date(timeIntervalSince1970: Double(row.endMs) / 1000)
            else { return nil }
            keys = [v.field]
            originalCalendar = nil
        } else {
            switch m {
            case .steps: keys = ["steps", "dailyTotal"]
            case .distance: keys = ["meters", "walkingRunning"]
            case .floors: keys = ["floors"]
            case .daylight: keys = ["daylightMinutes"]
            default: return nil
            }
            let cutoff = (date.timeIntervalSince1970 * 1000).rounded()
            rows = eligible.filter { row in
                guard row.kind == m.rawValue, Double(row.endMs) <= cutoff else { return false }
                let time = m == .steps && row.values["dailyTotal"] != nil ? row.endMs : row.startMs
                return calendar.isDate(Date(timeIntervalSince1970: Double(time) / 1000), inSameDayAs: date)
            }
            guard let total = HealthDailyTotals.todayTotal(for: m.rawValue, in: rows, now: date, calendar: calendar),
                  total.lastDate == date,
                  (total.value * scale(for: m)).rounded() / scale(for: m) == mark.total
            else { return nil }
            originalCalendar = calendar
        }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        // Canonical sort ignores header enumeration order. Separate BIA
        // channels witness only their own field, never the sibling value.
        let encoded = try rows.map { try encoder.encode(SourceFact($0, keys: keys)) }
            .sorted { $0.lexicographicallyPrecedes($1) }
        // Hash an unambiguous array encoding, limiting persisted size to 32 bytes.
        let digest = Data(SHA256.hash(data: try encoder.encode(encoded)))
        return .init(digest: digest, calendar: originalCalendar)
    }

    private static func scale(for m: HealthShortcutMetric) -> Double {
        m == .steps || m == .floors ? 1 : 10
    }


    static func pending(from records: [HealthRecord], version: HealthDashboardSnapshotVersion,
                        now: Date = Date(), calendar: Calendar = .current,
                        defaults d: UserDefaults = .standard) throws -> [HealthShortcutPendingSample] {
        let (s, erase) = try locked { (try read(d), d.string(forKey: HealthShortcutsSyncLedger.revisionKey)) }
        let nowMs = now.timeIntervalSince1970 * 1000
        let eligible = HealthShortcutsSelection.localMeasured(records).filter {
            !$0.isSleepFeature && !$0.isProtectedSleepMetadata && $0.startMs >= 0 &&
                $0.endMs >= $0.startMs && Double($0.endMs) <= nowMs &&
                ($0.kind != "distance" || $0.values["walkingRunning"] == 1)
        }
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.calendar = Calendar(identifier: .gregorian)
        f.timeZone = calendar.timeZone
        f.dateFormat = "yyyy-MM-dd"
        let day = f.string(from: now)
        var result: [HealthShortcutPendingSample] = []
        for m in HealthShortcutMetric.allCases {
            let slot = s.slots[m.rawValue] ?? Slot()
            guard slot.hold == nil else { continue } // An Apple write may already exist.
            let mark: Mark, value: Double, date: Date
            let retryID: UUID?
            let source: SourceWitness
            if let retry = slot.retry {
                // Verified absent does not mean replace this write with a newer
                // sample. Keep it at the head of its metric's queue until ACK.
                guard let expected = retry.sourceWitness,
                      let valid = try sourceWitness(for: m, mark: retry.next, value: retry.value,
                                                    date: retry.date, in: eligible,
                                                    calendar: expected.calendar ?? calendar),
                      valid.digest == expected.digest else { continue }
                mark = retry.next; value = retry.value; date = retry.date
                retryID = retry.id; source = expected
            } else {
                retryID = nil
                if let v = m.vital {
                    guard let row = HealthShortcutsSelection.latest(v.kind, keys: [v.field], in: eligible),
                          let measured = row.values[v.field], measured.isFinite, !row.id.isEmpty,
                          row.id.utf8.count <= 2048 else { continue }
                    if let oldEnd = slot.mark?.endMs, let oldId = slot.mark?.id,
                       (row.endMs,row.id) <= (oldEnd,oldId) { continue }
                    mark = Mark(endMs: row.endMs, id: row.id)
                    value = measured
                    date = Date(timeIntervalSince1970: Double(row.endMs) / 1000)
                } else {
                    guard let aggregate = HealthDailyTotals.todayTotal(for: m.rawValue, in: eligible, now: now, calendar: calendar)
                    else { continue }
                    if let oldDay = slot.mark?.day, day < oldDay { continue } // local date moved backwards
                    let prior = slot.mark?.day == day ? (slot.mark?.total ?? 0) : 0
                    let scale = scale(for: m)
                    let total = (aggregate.value * scale).rounded() / scale
                    let diff = ((total - prior) * scale).rounded() / scale
                    // A lower same-day total does not prove a hardware reset.
                    guard aggregate.value >= prior, diff.isFinite, diff > 0 else { continue }
                    mark = Mark(day: day, total: total)
                    value = diff
                    date = aggregate.lastDate
                }
                guard let valid = try sourceWitness(for: m, mark: mark, value: value,
                                                    date: date, in: eligible, calendar: calendar)
                else { continue }
                source = valid
            }
            let ticket = Ticket(id: UUID(), authorization: version.authorization, content: version.content,
                                eraseWitness: erase, metric: m, parent: slot.revision, next: mark,
                                value: value, date: date, sourceWitness: source, retryID: retryID,
                                claimUntil: now.addingTimeInterval(900))
            result.append(.init(metric: m, value: value, unit: m.unit, date: date, receipt: try seal(ticket)))
        }
        return result
    }

    private static func check(_ t: Ticket, version: HealthDashboardSnapshotVersion, defaults d: UserDefaults) throws {
        guard t.authorization == version.authorization,
              t.eraseWitness == d.string(forKey: HealthShortcutsSyncLedger.revisionKey)
        else { throw Failure.stale }
    }

    /// Only a true result permits the external write. Concurrent contenders,
    /// including other receipts prepared from the same mark, cannot both win.
    static func claim(_ receipt: String, version: HealthDashboardSnapshotVersion,
                      now: Date = Date(), defaults d: UserDefaults = .standard) throws -> Bool {
        let t = try open(receipt)
        return try locked {
            try check(t, version: version, defaults: d)
            var s = try read(d)
            var slot = s.slots[t.metric.rawValue] ?? Slot()
            if slot.lastAck == t.id || slot.hold != nil { return false }
            guard t.content == version.content, now <= t.claimUntil, slot.revision == t.parent,
                  slot.retry?.id == t.retryID, let witness = t.sourceWitness
            else { throw Failure.stale }
            if let retry = slot.retry {
                guard retry.next == t.next, retry.value == t.value, retry.date == t.date,
                      retry.sourceWitness == witness else { throw Failure.stale }
            }
            slot.hold = Hold(id: t.id, next: t.next, value: t.value, date: t.date, sourceWitness: witness)
            slot.retry = nil
            s.slots[t.metric.rawValue] = slot
            try save(s,d)
            return true
        }
    }

    /// Unrelated dashboard updates (and sibling ACKs) must not invalidate a
    /// real Apple write. Held samples do not expire or silently return to queue.
    @discardableResult
    static func acknowledge(_ receipt: String, version: HealthDashboardSnapshotVersion,
                            now: Date = Date(), defaults d: UserDefaults = .standard) throws -> Bool {
        let t = try open(receipt)
        return try locked {
            try check(t, version: version, defaults: d)
            var s = try read(d)
            var slot = s.slots[t.metric.rawValue] ?? Slot()
            if slot.lastAck == t.id { return true }
            guard slot.revision == t.parent, let h = slot.hold, h.id == t.id, h.next == t.next
            else { throw Failure.stale }
            finish(h, logged: true, slot: &slot)
            s.slots[t.metric.rawValue] = slot
            try save(s,d)
            return true
        }
    }

    static func held(defaults d: UserDefaults = .standard) throws -> [HealthShortcutHeldSample] {
        try locked {
            guard d.object(forKey: key) != nil else { return [] }
            let s = try read(d)
            return HealthShortcutMetric.allCases.compactMap { m in
                guard let slot = s.slots[m.rawValue], let h = slot.hold ?? slot.retry else { return nil }
                return .init(id: h.id, metric: m, value: h.value, unit: m.unit, date: h.date,
                             isVerifiedRetry: slot.hold == nil)
            }
        }
    }

    /// Only call AFTER an explicit Apple Health check of the exact type, value
    /// and original date. Human confirmation applies to exactly one claim ID.
    static func resolveHeld(_ id: UUID, metric: HealthShortcutMetric, wasLogged: Bool,
                            defaults d: UserDefaults = .standard) throws {
        try locked {
            var s = try read(d)
            guard var slot = s.slots[metric.rawValue], let h = slot.hold, h.id == id
            else { throw Failure.stale }
            finish(h, logged: wasLogged, slot: &slot)
            s.slots[metric.rawValue] = slot
            try save(s,d)
        }
    }

    private static func finish(_ h: Hold, logged: Bool, slot: inout Slot) {
        if logged {
            slot.mark = h.next
            slot.lastAck = h.id
            slot.retry = nil
        } else {
            slot.retry = h
        }
        slot.hold = nil
        slot.revision = UUID()
    }
}
