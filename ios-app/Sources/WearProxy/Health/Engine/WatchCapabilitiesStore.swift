import Foundation

public struct WatchCapabilities: Codable, Equatable, Sendable {
    public let version: Int
    public let manufacturer: String
    public let model: String
    public let device: String
    public let osVersion: String
    public let sdkInt: Int
    public let supportedMeasures: [String]
    public let supportedSensors: [String]
    public let samsungTrackers: [String]
    public let samsungPolicyBlocked: Bool
    /// Public Wear Health Services passive capabilities. Nil means unavailable/unknown,
    /// not a negative capability report. These are not on-demand measurement grants.
    public let whsPassive: [String]?

    public init(
        version: Int = 1,
        manufacturer: String,
        model: String,
        device: String,
        osVersion: String,
        sdkInt: Int,
        supportedMeasures: [String],
        supportedSensors: [String],
        samsungTrackers: [String] = [],
        samsungPolicyBlocked: Bool = false,
        whsPassive: [String]? = nil
    ) {
        self.version = version
        self.manufacturer = manufacturer
        self.model = model
        self.device = device
        self.osVersion = osVersion
        self.sdkInt = sdkInt
        self.supportedMeasures = supportedMeasures
        self.supportedSensors = supportedSensors
        self.samsungTrackers = samsungTrackers
        self.samsungPolicyBlocked = samsungPolicyBlocked
        self.whsPassive = whsPassive
    }

    /// Never infer private sensor support from a marketing model or generation.
    public var isPixelWatch: Bool {
        let name = model.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let vendor = manufacturer.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if name.hasPrefix("pixel watch") || name.hasPrefix("google pixel watch") { return true }
        // The Phase 2 field probe has not yet established every codename-to-generation
        // mapping. Recognize known family aliases only for Google, without guessing generation.
        let aliases: Set<String> = ["r11", "eos", "aurora", "selene", "luna"]
        return vendor == "google" && (aliases.contains(name) ||
            aliases.contains(device.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()))
    }

    public var displayName: String {
        let trimmedModel = model.trimmingCharacters(in: .whitespacesAndNewlines)
        let upper = trimmedModel.uppercased()
        if upper.hasPrefix("SM-L300") || upper.hasPrefix("SM-L305") || upper.hasPrefix("SM-L310") || upper.hasPrefix("SM-L315") {
            return "Galaxy Watch7"
        }
        if upper.hasPrefix("SM-L705") {
            return "Galaxy Watch Ultra"
        }
        if upper.hasPrefix("SM-R860") || upper.hasPrefix("SM-R870") || upper.hasPrefix("SM-R880") || upper.hasPrefix("SM-R890") {
            return "Galaxy Watch4"
        }
        if upper.hasPrefix("SM-R900") || upper.hasPrefix("SM-R910") || upper.hasPrefix("SM-R920") {
            return "Galaxy Watch5"
        }
        if upper.hasPrefix("SM-R930") || upper.hasPrefix("SM-R940") || upper.hasPrefix("SM-R950") || upper.hasPrefix("SM-R960") {
            return "Galaxy Watch6"
        }
        if isPixelWatch {
            if trimmedModel.lowercased().hasPrefix("google pixel watch") {
                return String(trimmedModel.dropFirst("Google ".count))
            }
            if trimmedModel.lowercased().hasPrefix("pixel watch") {
                return "Pixel Watch" + String(trimmedModel.dropFirst("Pixel Watch".count))
            }
            return "Google Pixel Watch" // family only; no unverified generation mapping
        }
        let trimmedMfg = manufacturer.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmedMfg.isEmpty { return trimmedModel }
        if trimmedModel.isEmpty { return trimmedMfg }
        if trimmedModel.lowercased().hasPrefix(trimmedMfg.lowercased()) {
            return trimmedModel
        }
        return "\(trimmedMfg) \(trimmedModel)"
    }

    public func supportsMeasure(_ kind: String) -> Bool {
        supportedMeasures.contains(kind)
    }

    public func supportsVitalKind(_ kind: String) -> Bool {
        switch kind {
        case "daylight":
            return supportsDaylight
        case "mfbia":
            return supportsMeasure("mfbia")
        case "bia":
            return supportsMeasure("bia")
        case "ecg":
            return supportsMeasure("ecg")
        case "spo2":
            return supportsMeasure("spo2")
        case "skinTemp":
            return supportsMeasure("skinTemp") || supportsNightSkinTemp
        case "overnightTemperature":
            return supportsNightSkinTemp
        case "sweatLoss":
            return supportsMeasure("sweatLoss")
        case "ppg", "ppgOnDemand":
            return supportsPpgOnDemand
        case "hrv":
            return supportsMeasure("hrv")
        case "stress":
            return supportsMeasure("stress")
        case "heartRate":
            return supportsMeasure("heartRate") || supportedSensors.contains("heartRate") ||
                whsPassive?.contains("heartRate") == true
        case "breathing":
            return supportsMeasure("breathing")
        case "floors":
            return isPixelWatch ? whsPassive?.contains("floors") == true :
                (supportsBarometer || whsPassive?.contains("floors") == true)
        case "steps", "distance", "calories":
            // Preserve existing Galaxy UI. On Pixel, only expose a confirmed
            // local source; a barometer alone is not evidence of floor counts.
            guard isPixelWatch else { return true }
            return whsPassive?.contains(kind) == true ||
                (kind == "steps" && supportedSensors.contains("stepCounter"))
        case "restingHeartRate", "respiratoryRate", "vo2Max":
            return false // import-only here, not a local measurement
        default:
            return true
        }
    }

    public var supportsDaylight: Bool {
        supportedSensors.contains("ambientLight")
    }

    public var supportsBarometer: Bool {
        supportedSensors.contains("barometer")
    }

    public var supportsGPS: Bool {
        supportedSensors.contains("gps") || supportedSensors.contains("dualFreqGps")
    }

    public var supportsPpgOnDemand: Bool {
        supportsMeasure("ppgOnDemand")
    }

    public var supportsNightSkinTemp: Bool {
        supportedSensors.contains("skinTempContinuous")
    }
}

public enum WatchCapabilitiesStore {
    public static let storageKey = "loxis_watch_capabilities_v1"
    // Legacy single-report envelope is retained for decoding old installations.
    private struct PeerBound: Codable {
        let peerID: String?
        let capabilities: WatchCapabilities
    }

    // One atomic preference preserves independently verified peers across watch
    // switches. The offline display value is explicitly NOT an authorization.
    private struct PeerCache: Codable {
        var version = 2
        var reports: [PeerBound] = []
        var lastDisplayed: WatchCapabilities? = nil
    }

    private static let cacheLock = NSRecursiveLock() // defaults observers may synchronously read
    private static let maxVerifiedPeers = 8

    private static func readCache(defaults: UserDefaults) -> PeerCache {
        guard let data = defaults.data(forKey: storageKey) else { return PeerCache() }
        let decoder = JSONDecoder()
        if var cache = try? decoder.decode(PeerCache.self, from: data), cache.version == 2 {
            var seen = Set<String>()
            cache.reports = Array(cache.reports.filter {
                guard let id = $0.peerID, !id.isEmpty else { return false }
                return seen.insert(id).inserted
            }.prefix(maxVerifiedPeers))
            return cache
        }
        if let old = try? decoder.decode(PeerBound.self, from: data) {
            var cache = PeerCache()
            cache.lastDisplayed = old.capabilities
            if let id = old.peerID, !id.isEmpty {
                cache.reports = [old] // only previously peer-bound evidence migrates
            }
            return cache
        }
        var cache = PeerCache()
        cache.lastDisplayed = try? decoder.decode(WatchCapabilities.self, from: data)
        return cache
    }

    public static func decode(from record: HealthRecord) -> WatchCapabilities? {
        guard record.kind == "watchCapabilitiesV1",
              let encoded = record.payloadBase64,
              let data = Data(base64Encoded: encoded) else {
            return nil
        }
        return try? JSONDecoder().decode(WatchCapabilities.self, from: data)
    }

    /// Only a record actually received in this batch may establish peer capabilities.
    public static func latestReported(from records: [HealthRecord]) -> WatchCapabilities? {
        // The authenticated mailbox delivers accepted occurrences in FIFO order.
        // Wall-clock ties/reversals and random record UUIDs do not establish order.
        for record in records.reversed() {
            if let decoded = decode(from: record) { return decoded }
        }
        return nil
    }

    public static func latest(from records: [HealthRecord], defaults: UserDefaults = .standard) -> WatchCapabilities? {
        // Historical caller may supply unsorted summaries, not wire occurrences.
        let sorted = records.filter { $0.kind == "watchCapabilitiesV1" && $0.payloadBase64 != nil }
            .sorted { ($0.endMs, $0.startMs, $0.id) > ($1.endMs, $1.startMs, $1.id) }
        for record in sorted {
            if let decoded = decode(from: record) { return decoded }
        }
        return load(defaults: defaults)
    }

    public static func save(_ capabilities: WatchCapabilities, peerID: String? = nil, defaults: UserDefaults = .standard) {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        var cache = readCache(defaults: defaults)
        if let peerID, !peerID.isEmpty {
            cache.reports.removeAll { $0.peerID == peerID }
            cache.reports.insert(PeerBound(peerID: peerID, capabilities: capabilities), at: 0)
            cache.reports = Array(cache.reports.prefix(maxVerifiedPeers))
        }
        // An unbound historical import can change offline display, but never
        // replace/authorize any verified peer in the cache.
        cache.lastDisplayed = capabilities
        guard let data = try? JSONEncoder().encode(cache) else { return }
        defaults.set(data, forKey: storageKey)
    }

    public static func load(defaults: UserDefaults = .standard) -> WatchCapabilities? {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        return readCache(defaults: defaults).lastDisplayed
    }

    public static func load(forPeerID peerID: String, defaults: UserDefaults = .standard) -> WatchCapabilities? {
        guard !peerID.isEmpty else { return nil }
        cacheLock.lock()
        defer { cacheLock.unlock() }
        return readCache(defaults: defaults).reports.first { $0.peerID == peerID }?.capabilities
    }

    public static func clear(defaults: UserDefaults = .standard) {
        cacheLock.lock()
        defer { cacheLock.unlock() }
        defaults.removeObject(forKey: storageKey)
    }

    /// Backwards-compatible vital filter: returns `true` when no capabilities have been received yet.
    public static func supportsVitalKind(_ kind: String, capabilities: WatchCapabilities?) -> Bool {
        if ["restingHeartRate", "respiratoryRate", "vo2Max"].contains(kind) {
            return false
        }
        return capabilities?.supportsVitalKind(kind) ?? true
    }
}
