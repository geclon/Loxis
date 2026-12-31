import Foundation

/// Closed schema, no identities/raw data. Optional numeric fields distinguish
/// missing readings from real zero. Dates are measurement dates, not identifiers.
struct HealthWidgetSnapshot: Codable, Equatable {
    static let maximumBytes = 1_024
    static let vitalLifetime: TimeInterval = 3_600
    let schema: Int
    let updated: Date
    let dayStart: Date
    let dayEnd: Date
    var steps: Int?
    var goal: Int?
    var energy: Int?
    var sleep: Int?
    var heartRate: Int?
    var heartAt: Date?
    var battery: Int?
    var batteryAt: Date?

    init(at date: Date, calendar: Calendar) {
        schema = 1; updated = date
        let day = calendar.dateInterval(of: .day, for: date)
        dayStart = day?.start ?? date; dayEnd = day?.end ?? date
    }
    var isValid: Bool {
        func fits(_ n: Int?, _ r: ClosedRange<Int>) -> Bool { n.map(r.contains) ?? true }
        func matches(_ at: Date?, _ n: Int?) -> Bool {
            guard let at else { return n == nil }
            return n != nil && at <= updated && at >= dayStart
        }
        return schema == 1 && dayStart <= updated && updated < dayEnd &&
            (72_000...100_800).contains(dayEnd.timeIntervalSince(dayStart)) &&
            fits(steps, 0...250_000) && fits(goal, 1...250_000) &&
            fits(energy, 0...100) && fits(sleep, 0...100) &&
            fits(heartRate, 1...300) && fits(battery, 0...100) &&
            matches(heartAt, heartRate) && matches(batteryAt, battery)
    }
    func visible(at date: Date, calendar: Calendar) -> Self? {
        guard isValid, updated <= date, date < dayEnd,
              calendar.startOfDay(for: date) == dayStart else { return nil }
        var copy = self
        if let t = heartAt, date.timeIntervalSince(t) >= Self.vitalLifetime {
            copy.heartRate = nil; copy.heartAt = nil
        }
        if let t = batteryAt, date.timeIntervalSince(t) >= Self.vitalLifetime {
            copy.battery = nil; copy.batteryAt = nil
        }
        return copy
    }
    /// A score-free draft already awaiting publication needs no new write or fence.
    func removingScores() -> Self? {
        guard sleep != nil || energy != nil else { return nil }
        var copy = self
        copy.sleep = nil; copy.energy = nil
        return copy
    }
    var expirations: [Date] {
        Set([heartAt, batteryAt].compactMap { $0?.addingTimeInterval(Self.vitalLifetime) }
                .filter { $0 < dayEnd } + [dayEnd]).sorted()
    }
    static func decode(_ bytes: Data) -> Self? {
        guard bytes.count <= maximumBytes,
              let dict = (try? JSONSerialization.jsonObject(with: bytes)) as? [String: Any],
              Set(dict.keys).isSubset(of: ["schema", "updated", "dayStart", "dayEnd", "steps", "goal", "energy",
                                          "sleep", "heartRate", "heartAt", "battery", "batteryAt"]),
              let s = try? JSONDecoder().decode(Self.self, from: bytes), s.isValid else { return nil }
        return s
    }
}

/// Used only under the publisher's lock. A revoke fences even writes prepared
/// on another queue before opt-out, erase, lock or a paired-peer change.
struct HealthWidgetWriteFence {
    private(set) var token: UInt64 = 0
    @discardableResult mutating func advance() -> UInt64 { token &+= 1; return token }
    func permits(_ candidate: UInt64, enabled: Bool) -> Bool { enabled && token == candidate }
}

/// Opaque per-publication nonce. Neither the envelope nor the shared marker
/// contains a peer, a stable device identifier, or a score-input fingerprint.
struct HealthWidgetPublication: Equatable {
    let generation: UUID
    let snapshot: HealthWidgetSnapshot
    static let maximumBytes = HealthWidgetSnapshot.maximumBytes + 96

    func encode() throws -> Data {
        let summary = try JSONEncoder().encode(snapshot)
        let object = try JSONSerialization.jsonObject(with: summary)
        return try JSONSerialization.data(withJSONObject: ["generation": generation.uuidString, "summary": object])
    }
    static func decode(_ bytes: Data) -> Self? {
        guard bytes.count <= maximumBytes,
              let fields = (try? JSONSerialization.jsonObject(with: bytes)) as? [String: Any],
              Set(fields.keys) == ["generation", "summary"],
              let id = fields["generation"] as? String, let nonce = UUID(uuidString: id),
              let summary = fields["summary"] as? [String: Any],
              let encoded = try? JSONSerialization.data(withJSONObject: summary),
              let snapshot = HealthWidgetSnapshot.decode(encoded) else { return nil }
        return .init(generation: nonce, snapshot: snapshot)
    }

    /// Called once after building the result, immediately before invoking the
    /// WidgetKit completion. Compare the full nonce, not a Boolean/existence.
    func checked<T>(_ prepared: T, current: () -> UUID?) -> T? {
        current() == generation ? prepared : nil
    }

    // App-private receipt, never added to the app-group snapshot. Reuse requires
    // the exact previous publication, the same verified source, build and local day.
    func receipt(origin: String, scoreProof: String?, build: String, calendar: Calendar) -> [String]? {
        let evidence: String
        if snapshot.sleep != nil || snapshot.energy != nil {
            guard let scoreProof else { return nil }; evidence = scoreProof
        } else { evidence = "-" }
        return [generation.uuidString, origin, evidence, build, calendar.timeZone.identifier]
    }
    func restored(receipt stored: [String]?, origin: String, scoreProof: String?, build: String, now: Date, calendar: Calendar) -> HealthWidgetSnapshot? {
        guard let expected = receipt(origin: origin, scoreProof: scoreProof, build: build, calendar: calendar),
              stored == expected else { return nil }
        return snapshot.visible(at: now, calendar: calendar)
    }
}

/// Independent of the global content revision, which also moves for steps/HR.
struct HealthWidgetScoreProof: Equatable {
    let origin: String
    let revision: String
    init?(origin: String, revision: String?) {
        guard let revision else { return nil }
        self.origin = origin; self.revision = revision
    }
    func retains(_ cached: Self?) -> Bool { cached == self }

}

#if os(iOS) && !SWIFT_PACKAGE
enum HealthWidgetDisk {
    static let kinds = ["Loxis.Health.Steps", "Loxis.Health.Scores", "Loxis.Health.Vitals"]
    private struct Locations { let summary: URL; let marker: URL }
    private static func locations() -> Locations? {
        guard let group = DriveAppGroup.accessibleIdentifier,
              let root = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) else { return nil }
        let dir = root.appendingPathComponent("Library/Application Support/HealthWidgets", isDirectory: true)
        // Keep the random nonce separately accessible for revocation while locked.
        // The summary itself always uses complete file protection.
        return .init(summary: dir.appendingPathComponent("summary-v2.json"),
                     marker: root.appendingPathComponent("health-widget-generation-v2"))
    }
    private static func readFile(_ url: URL, limit: Int) -> Data? {
        guard let handle = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? handle.close() }
        guard let bytes = try? handle.read(upToCount: limit + 1), bytes.count <= limit else { return nil }
        return bytes
    }
    private static func generation(at marker: URL) -> UUID? {
        guard let bytes = readFile(marker, limit: 36), bytes.count == 36,
              let text = String(data: bytes, encoding: .utf8) else { return nil }
        return UUID(uuidString: text)
    }
    static func currentGeneration() -> UUID? {
        guard let urls = locations() else { return nil }
        return generation(at: urls.marker)
    }
    static func read() -> HealthWidgetPublication? {
        guard let urls = locations(), let first = generation(at: urls.marker),
              let bytes = readFile(urls.summary, limit: HealthWidgetPublication.maximumBytes),
              let publication = HealthWidgetPublication.decode(bytes), publication.generation == first else { return nil }
        return publication.checked(publication) { generation(at: urls.marker) }
    }
    /// Erase the old version as well; its Boolean is never considered consent.
    static func retireLegacyFile() {
        guard let group = DriveAppGroup.accessibleIdentifier, let urls = locations() else { return }
        if let settings = UserDefaults(suiteName: group), settings.object(forKey: "healthWidgetSnapshotAvailableV1") != nil {
            settings.removeObject(forKey: "healthWidgetSnapshotAvailableV1"); settings.synchronize()
        }
        try? FileManager.default.removeItem(at: urls.summary.deletingLastPathComponent().appendingPathComponent("summary-v1.json"))
    }
    @discardableResult static func clear() -> Bool {
        guard let urls = locations() else { return false }
        let wasVisible = generation(at: urls.marker) != nil
        try? FileManager.default.removeItem(at: urls.marker)
        try? FileManager.default.removeItem(at: urls.summary)
        return wasVisible
    }
    static func retryRevokedDeletion() {
        guard let urls = locations(), generation(at: urls.marker) == nil else { return }
        try? FileManager.default.removeItem(at: urls.summary)
    }
    static func save(_ publication: HealthWidgetPublication) throws {
        guard publication.snapshot.isValid, let urls = locations() else { throw CocoaError(.fileWriteUnknown) }
        let bytes = try publication.encode()
        guard bytes.count <= HealthWidgetPublication.maximumBytes else { throw CocoaError(.fileWriteUnknown) }
        var dir = urls.summary.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true,
                                               attributes: [.protectionKey: FileProtectionType.complete])
        var flags = URLResourceValues(); flags.isExcludedFromBackup = true
        try dir.setResourceValues(flags)
        try bytes.write(to: urls.summary, options: [.atomic, .completeFileProtection])
        try Data(publication.generation.uuidString.utf8).write(to: urls.marker, options: [.atomic, .noFileProtection])
    }
}
#endif
