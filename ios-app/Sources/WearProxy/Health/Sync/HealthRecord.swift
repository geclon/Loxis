import Foundation

/// Engineering signal-quality classification, not a diagnosis or clinical confidence score.
public enum ECGSignalQuality: Int, Equatable, Sendable {
    case good = 0
    case fair = 1
    case poor = 2

    public var label: String {
        switch self {
        case .good: return "Good"
        case .fair: return "Fair"
        case .poor: return "Poor"
        }
    }

    public var localizedLabel: String {
        switch self {
        case .good: return LoxisL10n.tr("health.ecg.quality.good")
        case .fair: return LoxisL10n.tr("health.ecg.quality.fair")
        case .poor: return LoxisL10n.tr("health.ecg.quality.poor")
        }
    }
}

public struct HealthRecord: Codable, Equatable, Identifiable, Sendable {
    public let id, kind: String
    public let startMs, endMs: Int64
    public let values: [String:Double]
    public let source, quality: String
    public let payloadBase64: String?
    public let timeZoneIdentifier: String?
    public let importSourceID: String?
    // Opaque account namespace, never a raw Google identity. Nil on legacy
    // cloud rows (retained but not visible as any authenticated account).
    public let googleAccountNamespace: String?
    // Only for suppressing the legacy user-delete tombstone; never used to
    // access or adopt an older anonymous row.
    let googleLegacyRecordID: String?
    // Local-only cloud workout alias; never included in a valid BLE record.
    let googleWorkoutLinkID: String?
    let googleWorkoutCanonicalID: String?
    public init(id: String, kind: String, startMs: Int64, endMs: Int64, values: [String:Double],
                source: String, quality: String, payloadBase64: String? = nil, timeZoneIdentifier: String? = nil,
                googleWorkoutLinkID: String? = nil, googleWorkoutCanonicalID: String? = nil,
                googleAccountNamespace: String? = nil, googleLegacyRecordID: String? = nil, importSourceID: String? = nil) {
        self.id=id; self.kind=kind; self.startMs=startMs; self.endMs=endMs; self.values=values
        self.source=source; self.quality=quality; self.payloadBase64=payloadBase64
        self.timeZoneIdentifier = timeZoneIdentifier
        self.importSourceID = importSourceID
        self.googleWorkoutLinkID = googleWorkoutLinkID
        self.googleWorkoutCanonicalID = googleWorkoutCanonicalID
        self.googleAccountNamespace = googleAccountNamespace
        self.googleLegacyRecordID = googleLegacyRecordID
    }
    public func validate() throws { try validate(headerOnly: false) }

    private static let pixelAttributedKinds: Set<String> = ["steps", "distance", "floors", "calories", "heartRate", "hrv", "spo2"]
    var recordingPixelWatchModel: String? {
        guard source == "wear", quality == "measured", Self.pixelAttributedKinds.contains(kind),
              let generation = values["pixelWatchGeneration"].flatMap(Int.init(exactly:)), (1...99).contains(generation)
        else { return nil }
        return generation == 1 ? "Pixel Watch" : "Pixel Watch \(generation)"
    }

    fileprivate var fullRateECG: Bool { kind == "ecg" && values["sampleRateHz"] == 500 }

    private var hasECGSignalQualityMetadata: Bool {
        values["signalQuality"] != nil || values["badSqiPct"] != nil
    }

    /// Nil means that signal quality is unknown (including legacy records).
    /// Do not infer quality from the older measured/estimated source label.
    public var ecgSignalQuality: ECGSignalQuality? {
        guard fullRateECG, quality == "measured", ["wear", "samsung"].contains(source),
              let code = values["signalQuality"], let raw = Int(exactly: code),
              let grade = ECGSignalQuality(rawValue: raw),
              let pct = values["badSqiPct"], (0...100).contains(pct) else { return nil }
        let reliableRate = values["bpm"].map { (30...200).contains($0) } == true
        switch grade {
        case .good: return pct < 10 && reliableRate ? grade : nil
        case .fair: return (10...25).contains(pct) && reliableRate ? grade : nil
        // Poor can also mean there was insufficient reliable rate evidence at any percentage.
        case .poor: return grade
        }
    }

    public var ecgBadSqiPct: Double? {
        ecgSignalQuality == nil ? nil : values["badSqiPct"]
    }

    /// A malformed new grade or a poor signal must never surface a valid-looking rate,
    /// even if an in-memory record has not yet passed the wire validator.
    public var ecgBPM: Double? {
        guard kind == "ecg", source != GoogleHealthMapper.source else { return nil }
        if hasECGSignalQualityMetadata {
            guard let grade = ecgSignalQuality, grade != .poor,
                  let bpm = values["bpm"], (30...200).contains(bpm) else { return nil }
            return bpm
        }
        let rate = values["bpm"] ?? values["heartRateBpm"]
        return rate.flatMap { $0.isFinite && $0 > 0 ? $0 : nil }
    }

    public var ecgSignalQualityLabel: String {
        ecgSignalQuality?.localizedLabel ?? LoxisL10n.tr("health.ecg.quality.unknown")
    }

    public var ecgSignalQualityText: String {
        LoxisL10n.tr("health.ecg.quality.summary", ecgSignalQualityLabel)
    }

    // Only the local, payload-free disk index uses headerOnly. Wire and disk writes validate the whole record.
    func validate(headerOnly: Bool) throws {
        if values["pixelWatchGeneration"] != nil && recordingPixelWatchModel == nil { throw HealthWire.Error.invalid }
        if source == "fileImport" || source == "appleHealthImport" { try HealthLocalImportPolicy.validate(self, headerOnly: headerOnly); return }
        guard importSourceID == nil else { throw HealthWire.Error.invalid }
        if source == GoogleHealthMapper.source { try validateGoogle(headerOnly: headerOnly); return }
        guard googleWorkoutLinkID == nil, googleWorkoutCanonicalID == nil, googleAccountNamespace == nil, googleLegacyRecordID == nil,
              HealthWire.uuid(id), HealthWire.kinds.contains(kind), startMs>=0, endMs>=startMs,
              ["wear","samsung","estimated","manual"].contains(source),
              ["measured","estimated","unknown"].contains(quality), values.count<=48 else { throw HealthWire.Error.invalid }
        for (k,v) in values {
            guard (1...48).contains(k.utf8.count), let a=k.utf8.first, HealthWire.alpha(a),
                  k.utf8.allSatisfy({ HealthWire.alpha($0) || (48...57).contains($0) }), v.isFinite else { throw HealthWire.Error.invalid }
        }
        // New signal-quality metadata is an atomic pair on native ECG only.
        // Poor attempts are never saved; GOOD/FAIR carry a reliable measured rate.
        if hasECGSignalQualityMetadata {
            guard fullRateECG, let grade = ecgSignalQuality, grade != .poor,
                  ecgBPM != nil else { throw HealthWire.Error.invalid }
        }
        if let zone = timeZoneIdentifier {
            guard isEnergyContext, !zone.isEmpty, zone.utf8.count <= 64,
                  zone.utf8.allSatisfy({ $0 < 128 }),
                  !["GMT+", "GMT-", "UTC+", "UTC-"].contains(where: { zone.hasPrefix($0) }),
                  TimeZone(identifier: zone) != nil
            else { throw HealthWire.Error.invalid }
        }
        if isEnergyContext { try validateEnergyContext(); return }
        if isObservedRecordingEnd {
            guard source == "wear", quality == "measured", payloadBase64 == nil,
                  timeZoneIdentifier == nil, startMs > 0, startMs % 30_000 == 0,
                  endMs <= 9_007_199_254_740_991, endMs > startMs, endMs - startMs <= 43_229_999,
                  Set(values.keys) == ["version", "wakeSource"], values["version"] == 1,
                  let method = values["wakeSource"].flatMap(Int.init(exactly:)),
                  HealthObservedRecordingEnd.Source(rawValue: method) != nil else { throw HealthWire.Error.invalid }
            return
        }
        if isSleepObservation {
            guard sleepObservationEvidence != nil else { throw HealthWire.Error.invalid }
            return
        }
        if isNightTemperature { try validateNightTemperature(); return }
        if isSleepFeature { try validateSleepFeature(); return }
        if kind == "workoutSessionV1" { try validateWorkoutSession() }
        if kind == "watchCapabilitiesV1" { try validateWatchCapabilities(headerOnly: headerOnly) }
        if kind == "daylight" { try validateDaylight() }
        // Both native formats use exact measured samples at 500 Hz and remain
        // singleton wire records. Keep their exact duration and encoded byte
        // count; never accept a truncated or padded native payload.
        var fullRateBytes: Int? = nil
        if fullRateECG {
            guard quality == "measured", ["wear","samsung"].contains(source),
                  let seconds = values["durationSec"], (seconds == 25 || seconds == 30),
                  endMs - startMs == Int64(seconds) * 1_000,
                  values.keys.allSatisfy({ ["sampleRateHz","durationSec","bpm","signalQuality","badSqiPct"].contains($0) }),
                  values["bpm"].map({ (30...200).contains($0) }) != false,
                  headerOnly || payloadBase64 != nil else { throw HealthWire.Error.invalid }
            fullRateBytes = Int(seconds) * 500 * 2
        }
        if let p=payloadBase64 {
            let encodedCountOK = fullRateBytes.map { p.utf8.count == 4 * (($0 + 2) / 3) }
                ?? (4...32768).contains(p.utf8.count)
            guard ["ecg","ppg","workoutSessionV1","watchCapabilitiesV1"].contains(kind), encodedCountOK,
                  let d=Data(base64Encoded:p),
                  (fullRateBytes.map { d.count == $0 } ?? (d.count <= 24 * 1024)),
                  d.base64EncodedString()==p,
                  kind != "ecg" || d.count%2==0 else { throw HealthWire.Error.invalid }
        }
    }
    /// Only the passive WHS ASLEEP and explicit AWAKE transitions emitted by
    /// the watch. UNKNOWN is not an end event. Header shape alone is not trust:
    /// the dashboard also requires the protected, original peer/grant binding.
    var isNativeSleepBoundary: Bool {
        kind == "sleepState" && source == "wear" && quality == "unknown" &&
        startMs > 0 && endMs == startMs && values.count == 1 &&
        (values["asleep"] == 0 || values["asleep"] == 1) && payloadBase64 == nil &&
        timeZoneIdentifier == nil && importSourceID == nil && googleAccountNamespace == nil &&
        googleLegacyRecordID == nil && googleWorkoutCanonicalID == nil && googleWorkoutLinkID == nil
    }
    var isSleepFeature: Bool { kind == "sleepEpoch" || kind == "sleepSession" || isSleepObservation || isObservedRecordingEnd || isNightTemperature || isEnergyContext }
    var isEnergyContext: Bool { kind == "sleepContextV1" || kind == "activityDayV1" }
    var isProtectedSleepMetadata: Bool { isSleepObservation || isObservedRecordingEnd || isNightTemperature || isEnergyContext }
    var isNightTemperature: Bool { kind == "overnightTemperature" }
    var isObservedRecordingEnd: Bool { kind == "sleepEndObservedV1" }
    var isSleepObservation: Bool { kind == "sleepObservationV1" }
    var isWatchCapabilities: Bool { kind == "watchCapabilitiesV1" }
    var isWorkoutSession: Bool { kind == "workoutSessionV1" }
    var sleepObservationEvidence: SleepObservationEvidence? { SleepObservationEvidence(record: self) }
    var withoutPayload: HealthRecord {
        guard payloadBase64 != nil else { return self }
        return .init(id:id,kind:kind,startMs:startMs,endMs:endMs,values:values,source:source,quality:quality,timeZoneIdentifier:timeZoneIdentifier,
                     googleWorkoutLinkID:googleWorkoutLinkID,googleWorkoutCanonicalID:googleWorkoutCanonicalID,
                     googleAccountNamespace:googleAccountNamespace,googleLegacyRecordID:googleLegacyRecordID,importSourceID:importSourceID)
    }

    // Strict local cloud schema. This is deliberately not part of the BLE v1 schema.
    private func validateGoogle(headerOnly: Bool) throws {
        guard HealthWire.uuid(id), startMs >= 0, endMs >= startMs, endMs <= 9_007_199_254_740_991,
              timeZoneIdentifier == nil, values.values.allSatisfy({ $0.isFinite }),
              googleAccountNamespace.map(HealthWire.uuid) != false,
              googleLegacyRecordID.map({ googleAccountNamespace != nil && HealthWire.uuid($0) && $0 != id }) != false,
              values["googleRevision"].map({ $0.rounded() == $0 && (1...1_000_000).contains($0) }) != false else {
            throw HealthWire.Error.invalid
        }
        if let linked = googleWorkoutLinkID {
            guard kind == "workoutSessionV1", HealthWire.uuid(linked), linked != id,
                  let canonical = googleWorkoutCanonicalID, [linked, id].contains(canonical),
                  let version = values["googleWorkoutExportVersion"], version.rounded() == version,
                  (1...1_000_000).contains(version) else { throw HealthWire.Error.invalid }
        } else {
            guard googleWorkoutCanonicalID == nil, values["googleWorkoutExportVersion"] == nil else { throw HealthWire.Error.invalid }
        }
        let keys = Set(values.keys.filter { !["googleRevision", "googleWorkoutExportVersion"].contains($0) })
        func value(_ key: String, _ range: ClosedRange<Double>) -> Bool {
            values[key].map(range.contains) == true
        }
        func point(_ key: String, _ range: ClosedRange<Double>) -> Bool {
            quality == "measured" && startMs == endMs && payloadBase64 == nil && keys == [key] && value(key, range)
        }
        func dailyPoint(_ key: String, _ range: ClosedRange<Double>) -> Bool {
            // Existing local rows without a civil date remain readable, but
            // UI must not present their storage anchor as a sample time.
            if point(key, range) { return true }
            guard quality == "measured", startMs == endMs, payloadBase64 == nil,
                  keys == [key, "calendarYear", "calendarMonth", "calendarDay"], value(key, range),
                  let day = GoogleHealthMapper.calendarDate(self),
                  GoogleHealthMapper.calendarAnchorMs(day) == startMs else { return false }
            return true
        }
        let valid: Bool
        switch kind {
        case "spo2": valid = point("percent", 1...100)
        case "hrv": valid = point("rmssdMs", 1...200)
        case "restingHeartRate": valid = dailyPoint("bpm", 1...300)
        case "respiratoryRate": valid = dailyPoint("breathsPerMinute", 0.1...100)
        case "vo2Max": valid = point("mlKgMin", 0.1...100)
        case GoogleHealthMapper.sleepKind:
            guard quality == "estimated", endMs > startMs, endMs - startMs <= 86_400_000,
                  keys == ["stageCount"], let count = values["stageCount"].flatMap(Int.init(exactly:)),
                  (1...600).contains(count) else { throw HealthWire.Error.invalid }
            if headerOnly && payloadBase64 == nil { return }
            guard let payload = payloadBase64, payload.utf8.count <= 38_000,
                  let data = Data(base64Encoded: payload), data.base64EncodedString() == payload,
                  let stages = GoogleHealthMapper.stages(self), stages.count == count,
                  stages.allSatisfy({ $0.startMs >= startMs && $0.endMs <= endMs &&
                                      $0.startMs < $0.endMs && (0...4).contains($0.stage) }),
                  stages.contains(where: { $0.stage != 4 }),
                  zip(stages, stages.dropFirst()).allSatisfy({ $0.0.endMs <= $0.1.startMs }) else { throw HealthWire.Error.invalid }
            valid = true
        case "ecg":
            guard quality == "measured", keys.isSubset(of: ["sampleRateHz", "durationSec", "providerBpm", "googleNormalRhythmEligible"]),
                  values["providerBpm"].map({ $0.rounded() == $0 && (30...200).contains($0) }) != false,
                  values["googleNormalRhythmEligible"].map({ $0 == 1 && values["providerBpm"] != nil }) != false,
                  endMs - startMs == 30_000,
                  let rate = values["sampleRateHz"], [250.0, 500.0].contains(rate), values["durationSec"] == 30 else {
                throw HealthWire.Error.invalid
            }
            if headerOnly && payloadBase64 == nil { return }
            guard let p = payloadBase64, p.utf8.count == 4 * ((Int(rate) * 60 + 2) / 3),
                  let bytes = Data(base64Encoded: p), bytes.count == Int(rate) * 60,
                  bytes.base64EncodedString() == p else { throw HealthWire.Error.invalid }
            valid = true
        case "workoutSessionV1":
            let allowed: Set<String> = ["workoutType","durationSec","distanceMeters","elevationGainMeters","avgHrBpm","caloriesKcal","steps","activeDurationMs"]
            guard quality == "measured", payloadBase64 == nil, endMs > startMs,
                  keys.isSubset(of: allowed), let mode = values["workoutType"], [0.0,1,2].contains(mode),
                  let duration = values["durationSec"], (0.001...86_400).contains(duration),
                  abs(duration * 1000 - Double(endMs - startMs)) < 1 else { throw HealthWire.Error.invalid }
            let bounds: [String: ClosedRange<Double>] = ["distanceMeters": 0...500_000, "elevationGainMeters": 0...20_000,
                                                        "avgHrBpm": 1...300, "caloriesKcal": 0...20_000, "steps": 0...500_000,
                                                        "activeDurationMs": 0...Double(endMs - startMs)]
            valid = bounds.allSatisfy { key, bounds in values[key].map(bounds.contains) ?? true }
                && values["steps"].map({ $0.rounded() == $0 }) != false
        default: valid = false
        }
        guard valid else { throw HealthWire.Error.invalid }
    }

    private func validateWorkoutSession() throws {
        guard ["wear", "samsung"].contains(source), ["measured", "estimated"].contains(quality),
              endMs > startMs, endMs <= 9_007_199_254_740_991,
              let mode = values["workoutType"], [0.0, 1.0, 2.0, 3.0, 4.0, 5.0].contains(mode),
              let duration = values["durationSec"], duration > 0, duration <= 86_400
        else { throw HealthWire.Error.invalid }
        if let active = values["activeDurationMs"], !(0...Double(endMs - startMs) + 1_000).contains(active) { throw HealthWire.Error.invalid }
        if let dist = values["distanceMeters"], !(0...500_000).contains(dist) { throw HealthWire.Error.invalid }
        if let elev = values["elevationGainMeters"], !(0...20_000).contains(elev) { throw HealthWire.Error.invalid }
        if let avg = values["avgHrBpm"], !(30...240).contains(avg) { throw HealthWire.Error.invalid }
        if let peak = values["maxHrBpm"], !(30...240).contains(peak) { throw HealthWire.Error.invalid }
        if let kcal = values["caloriesKcal"], !(0...20_000).contains(kcal) { throw HealthWire.Error.invalid }
        if let steps = values["steps"], !(0...500_000).contains(steps) { throw HealthWire.Error.invalid }
        if let sweat = values["sweatLossMl"], !(0...20_000).contains(sweat) { throw HealthWire.Error.invalid }
        for z in 1...5 {
            if let sec = values["zone\(z)Sec"], !(0...86_400).contains(sec) { throw HealthWire.Error.invalid }
        }
        if let pts = values["gpsPoints"], !(pts.rounded() == pts && (0...20_000).contains(pts)) { throw HealthWire.Error.invalid }
    }

    private func validateWatchCapabilities(headerOnly: Bool) throws {
        guard source == "wear", quality == "measured",
              endMs <= 9_007_199_254_740_991, values["version"] == 1,
              headerOnly || payloadBase64 != nil
        else { throw HealthWire.Error.invalid }
    }

    private func validateDaylight() throws {
        guard source == "wear", ["measured", "estimated"].contains(quality),
              payloadBase64 == nil, endMs > startMs, endMs <= 9_007_199_254_740_991,
              let minutes = values["daylightMinutes"], minutes > 0, minutes <= 1_440
        else { throw HealthWire.Error.invalid }
        if let lux = values["luxMedian"], !(0...200_000).contains(lux) { throw HealthWire.Error.invalid }
        if let count = values["sampleCount"], !(count.rounded() == count && (1...100_000).contains(count)) { throw HealthWire.Error.invalid }
    }

    private func validateEnergyContext() throws {
        let span = endMs - startMs
        guard source == "wear", quality == "measured", payloadBase64 == nil,
              endMs <= 9_007_199_254_740_991, values["version"] == 1,
              values.values.allSatisfy({ $0.rounded() == $0 })
        else { throw HealthWire.Error.invalid }

        if kind == "sleepContextV1" {
            guard Set(values.keys) == ["version", "role", "preEpochs", "activeEpochs", "confirmation"],
                  startMs % 30_000 == 0, span % 30_000 == 0, (1...1440).contains(span / 30_000),
                  let role = values["role"], (0...2).contains(role),
                  let confirmation = values["confirmation"], (0...2).contains(confirmation),
                  let pre = values["preEpochs"], (0...120).contains(pre),
                  let active = values["activeEpochs"], (1...1440).contains(active),
                  pre + active == Double(span / 30_000)
            else { throw HealthWire.Error.invalid }
            return
        }

        guard Set(values.keys) == ["version", "provider", "policy", "maxActiveDurationMs", "observedMs", "expectedMs", "complete"],
              values["provider"] == 1, values["policy"] == 0, values["complete"] == 1,
              let zone = timeZoneIdentifier.flatMap(TimeZone.init(identifier:)),
              span > 0, let duration = values["maxActiveDurationMs"], (0...Double(span)).contains(duration),
              values["observedMs"] == Double(span), values["expectedMs"] == Double(span)
        else { throw HealthWire.Error.invalid }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let start = Date(timeIntervalSince1970: Double(startMs) / 1000)
        guard let day = calendar.dateInterval(of: .day, for: start), day.start == start,
              day.end.timeIntervalSince1970 * 1000 == Double(endMs)
        else { throw HealthWire.Error.invalid }
    }

    private func validateNightTemperature() throws {
        guard source == "samsung", quality == "measured", payloadBase64 == nil,
              endMs <= 9_007_199_254_740_991, startMs / 60_000 == endMs / 60_000,
              let skin = values["skinTempCelsius"], (10...45).contains(skin),
              let count = values["sampleCount"], (1...4096).contains(count), count.rounded() == count,
              let ambient = values["ambientSampleCount"], (0...count).contains(ambient), ambient.rounded() == ambient
        else { throw HealthWire.Error.invalid }
        let keys: Set<String> = ["skinTempCelsius", "sampleCount", "ambientSampleCount"]
        if ambient > 0 {
            guard Set(values.keys) == keys.union(["ambientTempCelsius"]),
                  let value = values["ambientTempCelsius"], abs(value) <= 1_000_000
            else { throw HealthWire.Error.invalid }
        } else if Set(values.keys) != keys {
            throw HealthWire.Error.invalid
        }
    }

    // Public motion and measured intervals only. A source or duration label
    // alone is insufficient. Decode little endian pairs without unaligned loads.
    private func validateSleepFeature() throws {
        let ms: Int64 = 30_000
        guard source == "wear", startMs % ms == 0, endMs <= 9_007_199_254_740_991 else {
            throw HealthWire.Error.invalid
        }
        let span = endMs - startMs
        if kind == "sleepSession" {
            let limits: [String: ClosedRange<Double>] = [
                "epochs": 1...1440, "preEpochs": 0...120, "batteryStart": 0...100, "batteryEnd": 0...100,
                "charged": 0...1, "lockMs": 0...45_000_000, "batchMs": 0...180_000,
                "motionHz": 1...100, "lateIbi": 0...1_000_000, "ibiBatches": 0...1_000_000,
                "bedMs": Double(startMs)...Double(endMs)
            ]
            guard quality == "measured", payloadBase64 == nil,
                  values.allSatisfy({ key, v in v.rounded() == v && limits[key]?.contains(v) == true }),
                  (values["preEpochs"] ?? 0) < Double(span / ms),
                  span % ms == 0, (1...1440).contains(span / ms),
                  values["epochs"] == Double(span / ms) else { throw HealthWire.Error.invalid }
            return
        }
        let keys: Set<String> = ["sessionMs","accSamples","motionVariance","hrMedianBpm","hrMinBpm","sdnnMs","rmssdMs","hrBins"]
        if let b = values["hrBins"], !(b.rounded() == b && (1...6).contains(b) && values["hrMedianBpm"] != nil) {
            throw HealthWire.Error.invalid
        }
        guard span == ms, Set(values.keys).isSubset(of:keys),
              let s = values["sessionMs"], let session = Int64(exactly:s),
              session >= 0, session % ms == 0, session <= startMs, startMs - session < 1440 * ms,
              let a = values["accSamples"], let samples = Int(exactly:a), (0...750).contains(samples),
              quality == "measured" || (quality == "unknown" && samples == 0 && values.count == 2 && payloadBase64 == nil)
        else { throw HealthWire.Error.invalid }
        if let v = values["motionVariance"], !(samples >= 675 && (0...120_000).contains(v)) { throw HealthWire.Error.invalid }
        for key in ["hrMedianBpm","hrMinBpm"] {
            if let v = values[key], !(30...200).contains(v) { throw HealthWire.Error.invalid }
        }
        if let min = values["hrMinBpm"], let median = values["hrMedianBpm"], min > median {
            throw HealthWire.Error.invalid
        }
        for key in ["sdnnMs","rmssdMs"] {
            if let v = values[key], !(0...1700).contains(v) { throw HealthWire.Error.invalid }
        }
        guard let p = payloadBase64 else { return }
        guard (4...684).contains(p.utf8.count), let data = Data(base64Encoded:p), data.base64EncodedString() == p,
              (4...512).contains(data.count), data.count % 4 == 0 else { throw HealthWire.Error.invalid }
        let bytes = [UInt8](data)
        var previous = -1
        for i in stride(from:0,to:bytes.count,by:4) {
            let t = Int(bytes[i]) | Int(bytes[i+1]) << 8
            let ibi = Int(bytes[i+2]) | Int(bytes[i+3]) << 8
            guard t > previous, t < 30_000, (300...2000).contains(ibi) else { throw HealthWire.Error.invalid }
            previous = t
        }
    }
}
/// Explicit evidence of an incomplete A0 observation, never completion proof.
/// The closed schema is shared with Android and has no raw signal payload.
struct SleepObservationEvidence: Equatable, Sendable {
    let sessionMs, bedMs, wakeMs, actualStopMs, prefixEndMs, expectedEndMs, gridBedMs: Int64
    let preEpochs, committedEpochs: Int
    private static let keys: Set<String> = [
        "version","incomplete","reason","profile","sessionMs","preEpochs","bedMs","wakeMs","wakeSource",
        "actualStopMs","prefixEndMs","committedEpochs","expectedEndMs"
    ]
    init?(record: HealthRecord) {
        let v = record.values, epoch: Int64 = 30_000, maxExact: Int64 = 9_007_199_254_740_991
        func integer(_ key: String) -> Int64? {
            v[key].flatMap { Int64(exactly: $0) }.flatMap { (0...maxExact).contains($0) ? $0 : nil }
        }
        guard record.isSleepObservation, record.source == "wear", record.quality == "unknown", record.payloadBase64 == nil,
              Set(v.keys) == Self.keys, v.values.allSatisfy({ $0.isFinite && $0 >= 0 &&
                  $0 <= Double(maxExact) && $0.rounded() == $0 }),
              integer("version") == 1, integer("incomplete") == 1, integer("reason") == 1,
              integer("profile") == 0, integer("wakeSource") == 1,
              let session = integer("sessionMs"), session == record.startMs, session % epoch == 0,
              let bed = integer("bedMs"), let wake = integer("wakeMs"), let stop = integer("actualStopMs"),
              let prefix = integer("prefixEndMs"), let expected = integer("expectedEndMs"),
              let count = integer("committedEpochs"), (1...1440).contains(count),
              let pre = integer("preEpochs"), (0...120).contains(pre), pre < count,
              prefix == record.endMs, prefix == session + count * epoch,
              session <= bed, bed < min(prefix, wake), wake <= stop, prefix <= stop,
              stop - session <= 1440 * epoch + 29_999,
              expected == wake / epoch * epoch, expected <= session + 1440 * epoch else { return nil }
        let ceilBed = (bed + epoch - 1) / epoch * epoch
        guard ceilBed >= session + pre * epoch, expected > ceilBed, prefix > ceilBed else { return nil }
        sessionMs = session; bedMs = bed; wakeMs = wake; actualStopMs = stop
        prefixEndMs = prefix; expectedEndMs = expected; gridBedMs = ceilBed
        committedEpochs = Int(count); preEpochs = Int(pre)
    }
}
public struct HealthUserProfile: Codable, Equatable, Sendable {
    public let heightCm, weightKg: Double
    public let sex: String
    public let age: Int
    public init(heightCm:Double, weightKg:Double, sex:String, age:Int) {
        self.heightCm=heightCm;self.weightKg=weightKg;self.sex=sex;self.age=age
    }
    var valid: Bool { (40...250).contains(heightCm) && (5...400).contains(weightKg) && (1...120).contains(age) &&
        ["male","female","other","unknown"].contains(sex) }
}

/// One record at a time. A cursor from an old transfer, inconsistent total or oversize ATT frame
/// is not a partial record. Callers discard the entire assembly after an error/disconnect.
enum HealthPullMode {
    case sleepStreaming, legacyStreaming, explicitOffsets
    var streaming: Bool { self != .explicitOffsets }
    var sleep: Bool { self == .sleepStreaming }
    var fallback: Self? {
        switch self {
        case .sleepStreaming: return .legacyStreaming
        case .legacyStreaming: return .explicitOffsets
        case .explicitOffsets: return nil
        }
    }
}

/// Historical Loxis watches reject unknown rewind flags with ATT unlikely error (0x0e).
/// Only these framing rejection codes, on the current protected rewind, permit removing a
/// capability bit; authorization, authentication, encryption and transport failures never do.
enum HealthObservationFraming {
    static func downgradeFlag(in flags: UInt8, attCode: Int) -> UInt8? {
        guard retryWithoutObservation(attCode: attCode) else { return nil }
        if flags & HealthReadCursor.energyContextFlag != 0 { return HealthReadCursor.energyContextFlag }
        if flags & HealthReadCursor.overnightTemperatureFlag != 0 { return HealthReadCursor.overnightTemperatureFlag }
        if flags & 0x20 != 0 { return 0x20 }
        return nil
    }

    static func retryWithoutObservation(attCode: Int) -> Bool {
        [0x06, 0x0d, 0x0e].contains(attCode)
    }
}

struct HealthReadCursor {
    private(set) var buffer=Data()
    private var total=0
    // Extended rewind also negotiates sequential reads. The no-response
    // capacity excludes three ATT bytes. A with-response write can be long.
    static let energyContextFlag: UInt8 = 0x80
    static let overnightTemperatureFlag: UInt8 = 0x40

    static func rewind(raw: Bool, writeCapacity: Int?, sleepV2: Bool = false, largeFrames: Bool = false, batchRecords: Bool = false, nightStats: Bool = false, sleepObservation: Bool = false, overnightTemperature: Bool = false, energyContext: Bool = false, wakeEvidence: Bool = false) -> Data {
        let large = largeFrames && writeCapacity != nil
        let batch = batchRecords && writeCapacity != nil
        var request = Data([3, (raw ? 1 : 0) | (sleepV2 ? 2 : 0) | (large ? 4 : 0) | (batch ? 8 : 0)])
        if let writeCapacity {
            if sleepV2 && nightStats {
                request[1] |= 16
                if sleepObservation { request[1] |= 0x20 }
                if overnightTemperature { request[1] |= overnightTemperatureFlag }
                if energyContext { request[1] |= energyContextFlag }
            }
            let mtu = min(514,max(20,writeCapacity)) + 3
            request.append(UInt8(truncatingIfNeeded: mtu))
            request.append(UInt8(mtu >> 8))
            if wakeEvidence && sleepV2 && nightStats && sleepObservation { request.append(1) }
        }
        return request
    }
    mutating func accept(_ value:Data)throws->Bool {
        let b=[UInt8](value)
        guard (6...505).contains(b.count),b[0]==1 else {throw HealthWire.Error.invalid}
        let pos=Int(b[1]) | Int(b[2])<<8, n=Int(b[3]) | Int(b[4])<<8
        guard pos==buffer.count,(1...HealthWire.maxBytes).contains(n),(pos==0 || n==total),
              pos<n,b.count-5<=min(500,n-pos) else {throw HealthWire.Error.invalid}
        if pos == 0 { buffer.reserveCapacity(n) }
        total=n;buffer.append(contentsOf:b.dropFirst(5))
        return buffer.count==n
    }
    var next:Data {Data([1,UInt8(truncatingIfNeeded:buffer.count),UInt8(buffer.count>>8)])}
}
public enum HealthWire {
    enum Error: Swift.Error { case invalid, disabled, full }
    static let maxBytes=40960
    static let measures:Set<String>=["heartRate","spo2","skinTemp","hrv","stress","bia","mfbia","ecg","breathing","sweatLoss"]
    static let kinds=measures.union(["steps","distance","floors","calories","overnightWindow","ppg","sleepState","sleepEpoch","sleepSession","sleepObservationV1","sleepEndObservedV1","overnightTemperature","sleepContextV1","activityDayV1","workoutSessionV1","watchCapabilitiesV1","daylight"])
    static func alpha(_ x:UInt8)->Bool { (65...90).contains(x) || (97...122).contains(x) }
    static func uuid(_ s:String)->Bool { s.utf8.count == 36 && UUID(uuidString:s)?.uuidString.lowercased()==s }
    static func encode<T:Encodable>(_ value:T) throws -> Data {
        let e=JSONEncoder();e.outputFormatting=[.sortedKeys,.withoutEscapingSlashes]
        return try e.encode(value)
    }
    private struct Records: Codable { let records:[HealthRecord]; let type:String; let v:Int }
    static func records(_ record:HealthRecord)throws->Data {
        guard HealthLocalImportPolicy.isNative(record.source) else { throw Error.invalid }
        try record.validate()
        return try encode(Records(records:[record],type:"records",v:1))
    }
    // Foundation's keyed decoders may accept duplicate keys. Bound nesting and reject ambiguous
    // object members before either JSONSerialization or JSONDecoder sees the envelope.
    static func unambiguous(_ d:Data)throws {
        let b=Array(d);var i=0;var stack=[Set<String>]()
        while i<b.count {
            switch b[i] {
            case 123,91:guard stack.count<6 else {throw Error.invalid};stack.append([])
            case 125,93:guard !stack.isEmpty else {throw Error.invalid};stack.removeLast()
            case 34:
                let start=i;i+=1
                while i<b.count,b[i] != 34 {if b[i]==92 {i+=1};i+=1}
                guard i<b.count else {throw Error.invalid}
                var right=i+1;while right<b.count,[9,10,13,32].contains(b[right]) {right+=1}
                if right<b.count,b[right]==58 {
                    guard !stack.isEmpty,stack[stack.count-1].count<50 else {throw Error.invalid}
                    let k=try JSONDecoder().decode(String.self,from:Data(b[start...i]))
                    guard stack[stack.count-1].insert(k).inserted else {throw Error.invalid}
                }
            default:break
            };i+=1
        }
        guard stack.isEmpty else {throw Error.invalid}
    }
    static func decodeRecords(_ d:Data)throws->[HealthRecord] {
        guard (1...maxBytes).contains(d.count) else {throw Error.invalid}
        try unambiguous(d)
        guard (1...maxBytes).contains(d.count), let obj=try JSONSerialization.jsonObject(with:d) as? [String:Any],
              Set(obj.keys)==["records","type","v"], let rows=obj["records"] as? [[String:Any]],
              (1...16).contains(rows.count) else { throw Error.invalid }
        let required:Set<String>=["id","kind","startMs","endMs","values","source","quality"]
        for row in rows {
            guard required.isSubset(of: Set(row.keys)),
                  Set(row.keys).isSubset(of: required.union(["payloadBase64", "timeZoneIdentifier"])),
                  row["payloadBase64"].map({ $0 is String }) ?? true,
                  row["timeZoneIdentifier"].map({ $0 is String }) ?? true
            else { throw Error.invalid }
        }
        let msg=try JSONDecoder().decode(Records.self,from:d)
        guard msg.v==1,msg.type=="records", msg.records.count == 1 || !msg.records.contains(where: { $0.fullRateECG })
        else { throw Error.invalid }
        try msg.records.forEach {
            guard HealthLocalImportPolicy.isNative($0.source) else { throw Error.invalid }
            try $0.validate()
        }
        return msg.records
    }
    private struct Ack:Encodable { let ids:[String];let type="ack";let v=1 }
    static func ack(_ id:String)throws->Data {guard uuid(id) else {throw Error.invalid};return try encode(Ack(ids:[id]))}
    private struct Request:Encodable { let measurement:String?; let profile:HealthUserProfile?;let requestId:String;let type:String;let v=1 }
    static func remote(_ kind:String?,_ profile:HealthUserProfile?,id:String=UUID().uuidString.lowercased())throws->Data {
        guard uuid(id), (kind != nil) != (profile != nil), kind.map(measures.contains) ?? true, profile?.valid ?? true else {throw Error.invalid}
        return try encode(Request(measurement:kind,profile:profile,requestId:id,type:kind == nil ? "profile" : "measure"))
    }
}

enum HealthLocalImportPolicy {
    static func isNative(_ source: String) -> Bool { ["wear","samsung","manual","estimated"].contains(source) }
    static func isLocalOnly(_ source: String) -> Bool { !isNative(source) }
    static let archivedVitals: Set<String> = ["hrv", "spo2", "vo2Max"]
    private static let vitalFields: [String: (String, ClosedRange<Double>)] = [
        "heartRate": ("bpm", 1...300), "restingHeartRate": ("bpm", 1...300),
        "respiratoryRate": ("breathsPerMinute", 0.1...100), "vo2Max": ("mlKgMin", 0.1...150),
        "spo2": ("percent", 1...100), "hrv": ("sdnnMs", 0...2_000)
    ]
    static func validate(_ r: HealthRecord, headerOnly: Bool) throws {
        guard HealthWire.uuid(r.id), r.startMs >= 0, r.endMs >= r.startMs, r.endMs <= 9_007_199_254_740_991,
              r.googleAccountNamespace == nil, r.googleLegacyRecordID == nil, r.googleWorkoutCanonicalID == nil,
              r.googleWorkoutLinkID == nil, r.timeZoneIdentifier == nil, r.values.values.allSatisfy(\.isFinite)
        else { throw HealthWire.Error.invalid }
        if r.source == "fileImport" && r.kind == "ecg" {
            guard r.importSourceID == nil, r.quality == "measured", r.endMs-r.startMs == 30000,
                  r.values == ["sampleRateHz":250,"durationSec":30] else { throw HealthWire.Error.invalid }
            if headerOnly && r.payloadBase64 == nil { return }
            guard let text = r.payloadBase64, text.utf8.count == 20000, let data = Data(base64Encoded:text),
                  data.count == 15000, data.base64EncodedString() == text else { throw HealthWire.Error.invalid }
            return
        }
        guard r.source == "appleHealthImport" || (r.source == "fileImport" && archivedVitals.contains(r.kind)),
              let hash = r.importSourceID, HealthWire.uuid(hash),
              r.payloadBase64 == nil, r.endMs-r.startMs <= 86_400_000 else { throw HealthWire.Error.invalid }
        if r.kind == "externalSleepStageV1" {
            guard r.quality == "estimated", r.startMs < r.endMs, Set(r.values.keys) == ["stage"],
                  let stage = r.values["stage"], [0.0,1,2,3].contains(stage) else { throw HealthWire.Error.invalid }; return
        }
        guard r.quality == "measured" else { throw HealthWire.Error.invalid }
        if r.kind == "workoutSessionV1" {
            let elapsed = Double(r.endMs - r.startMs) / 1000
            guard Set(r.values.keys).isSubset(of: ["workoutType","durationSec","activeDurationSec"]),
                  let mode = r.values["workoutType"], [0.0,1,2,3,4,5].contains(mode),
                  elapsed > 0, r.values["durationSec"] == elapsed,
                  r.values["activeDurationSec"].map({ $0 > 0 && $0 <= elapsed }) != false
            else { throw HealthWire.Error.invalid }
            return
        }
        guard let (key,range) = vitalFields[r.kind], Set(r.values.keys) == [key], let value = r.values[key], range.contains(value)
        else { throw HealthWire.Error.invalid }
    }
}
