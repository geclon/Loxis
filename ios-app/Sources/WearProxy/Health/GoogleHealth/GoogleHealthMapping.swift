import Foundation
import CoreFoundation

#if canImport(CryptoKit)
import CryptoKit
#endif

/// A proved provider downgrade invalidates only its named local import.
enum GoogleHealthMapAction: Equatable, Sendable {
    case upsert(HealthRecord)
    case invalidate(id: String, kind: String, accountNamespace: String)
    case skip
}

/// Converts the Google Health v4 data point into the closed, local-only record schema.
/// Source identifiers never appear in BLE, diagnostics, or exported reports.
enum GoogleHealthMapper {
    static let source = "googleHealth"
    static let sleepKind = "googleSleepSession"

    struct Stage: Codable, Equatable {
        let startMs: Int64
        let endMs: Int64
        let stage: Int
    }

    // Deterministic identity, including account, metric and server-assigned data point name.
    // This hash is for record identity, not authentication. SHA-256 on every target.
    static func identifier(account: String, metric: GoogleHealthMetric, name: String) -> String {
        deterministicUUID([account, metric.rawValue, name])
    }

    // Separate hash domain from record IDs. Do not persist the raw Health User ID.
    static func accountNamespace(_ accountID: String) -> String {
        deterministicUUID(["loxis.google.owner.v1", accountID])
    }

    // New owned imports use an independent domain. Old anonymous rows are
    // retained but never adopted/relabelled even if an old ID would match.
    private static func ownedIdentifier(accountID: String, metric: GoogleHealthMetric, identity: String) -> String {
        deterministicUUID(["loxis.google.owned-record.v1", accountNamespace(accountID), metric.rawValue, identity])
    }

    private static func deterministicUUID(_ parts: [String]) -> String {
        let input = Data(parts.map { "\($0.utf8.count):\($0)" }.joined().utf8)
        #if canImport(CryptoKit)
        var bytes = Array(SHA256.hash(data: input).prefix(16))
        #else
        var bytes = Array(portableSHA256(input).prefix(16))
        #endif
        bytes[6] = (bytes[6] & 0x0f) | 0x80
        bytes[8] = (bytes[8] & 0x3f) | 0x80
        let uuid = UUID(uuid: (bytes[0],bytes[1],bytes[2],bytes[3],bytes[4],bytes[5],bytes[6],bytes[7],
                               bytes[8],bytes[9],bytes[10],bytes[11],bytes[12],bytes[13],bytes[14],bytes[15]))
        return uuid.uuidString.lowercased()
    }

    #if !canImport(CryptoKit)
    // FIPS 180-4 SHA-256, for portable identity fixtures only. Actual iOS uses CryptoKit.
    private static func portableSHA256(_ data: Data) -> [UInt8] {
        let k: [UInt32] = [
            0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
            0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
            0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
            0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
            0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
            0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
            0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
            0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2]
        var state: [UInt32] = [0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19]
        var bytes = Array(data)
        let bits = UInt64(bytes.count) * 8
        bytes.append(0x80)
        while bytes.count % 64 != 56 { bytes.append(0) }
        for i in (0..<8).reversed() { bytes.append(UInt8(truncatingIfNeeded: bits >> (8 * i))) }
        func rotr(_ x: UInt32, _ n: Int) -> UInt32 { (x >> n) | (x << (32 - n)) }
        for offset in stride(from: 0, to: bytes.count, by: 64) {
            var w = [UInt32](repeating: 0, count: 64)
            for i in 0..<16 {
                let j = offset + i * 4
                w[i] = (UInt32(bytes[j]) << 24) | (UInt32(bytes[j + 1]) << 16) |
                       (UInt32(bytes[j + 2]) << 8) | UInt32(bytes[j + 3])
            }
            for i in 16..<64 {
                let a = w[i - 15], b = w[i - 2]
                let s0 = rotr(a, 7) ^ rotr(a, 18) ^ (a >> 3)
                let s1 = rotr(b, 17) ^ rotr(b, 19) ^ (b >> 10)
                w[i] = w[i - 16] &+ s0 &+ w[i - 7] &+ s1
            }
            var a = state[0], b = state[1], c = state[2], d = state[3]
            var e = state[4], f = state[5], g = state[6], h = state[7]
            for i in 0..<64 {
                let s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)
                let ch = (e & f) ^ (~e & g)
                let t1 = h &+ s1 &+ ch &+ k[i] &+ w[i]
                let s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)
                let maj = (a & b) ^ (a & c) ^ (b & c)
                let t2 = s0 &+ maj
                h = g; g = f; f = e; e = d &+ t1; d = c; c = b; b = a; a = t1 &+ t2
            }
            for (i, value) in [a,b,c,d,e,f,g,h].enumerated() { state[i] = state[i] &+ value }
        }
        return state.flatMap { word in (0..<4).reversed().map { UInt8(truncatingIfNeeded: word >> (8 * $0)) } }
    }
    #endif

    private static func number(_ any: Any?) -> Double? {
        if let n = any as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(), n.doubleValue.isFinite { return n.doubleValue }
        if let s = any as? String, s.utf8.count <= 32, let n = Double(s), n.isFinite { return n }
        return nil
    }

    private static func epochMs(_ date: Date) -> Int64? {
        let n = (date.timeIntervalSince1970 * 1000).rounded()
        guard (0...9_007_199_254_740_991).contains(n) else { return nil }
        return Int64(n)
    }

    private static func timestamp(_ value: Any?) -> Int64? {
        guard let s = value as? String else { return nil }
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let date = f.date(from: s) { return epochMs(date) }
        f.formatOptions = [.withInternetDateTime]
        return f.date(from: s).flatMap(epochMs)
    }

    // RFC3339 timestamps in v4 may have nanosecond fractions. Preserve their
    // fractional component for the ECG query boundary check; persisted rows
    // still use the existing millisecond record format.
    private static func timestampIsInRange(_ value: Any?, start: Date, end: Date) -> Bool {
        guard let raw = value as? String else { return false }
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        let whole: Date
        let fraction: Double
        if let dot = raw.firstIndex(of: ".") {
            let digitsStart = raw.index(after: dot)
            guard let zoneStart = raw[digitsStart...].firstIndex(where: { $0 == "Z" || $0 == "+" || $0 == "-" }) else { return false }
            let digits = raw[digitsStart..<zoneStart]
            guard (1...9).contains(digits.utf8.count), digits.utf8.allSatisfy({ (48...57).contains($0) }),
                  let parsedFraction = Double("0." + String(digits)),
                  let parsedWhole = f.date(from: String(raw[..<dot]) + String(raw[zoneStart...])) else { return false }
            whole = parsedWhole
            fraction = parsedFraction
        } else {
            guard let parsed = f.date(from: raw) else { return false }
            whole = parsed
            fraction = 0
        }
        // Compare split seconds rather than adding a nanosecond fraction to a
        // large epoch Double, which can round a just-outside value onto a boundary.
        func earlier(than boundary: Date) -> Bool {
            let b = boundary.timeIntervalSince1970, seconds = floor(b)
            let a = whole.timeIntervalSince1970
            return a < seconds || (a == seconds && fraction < b - seconds)
        }
        return !earlier(than: start) && earlier(than: end)
    }

    private static func sampleTime(_ object: [String: Any]) -> Int64? {
        timestamp((object["sampleTime"] as? [String: Any])?["physicalTime"])
    }

    private static func interval(_ object: [String: Any]) -> (Int64, Int64)? {
        guard let interval = object["interval"] as? [String: Any],
              let start = timestamp(interval["startTime"]), let end = timestamp(interval["endTime"]), end >= start else { return nil }
        return (start, end)
    }

    private static func day(_ object: [String: Any], timeZone: TimeZone) -> Int64? {
        guard let d = object["date"] as? [String: Any],
              let y = number(d["year"]).flatMap(Int.init(exactly:)), (1970...2200).contains(y),
              let m = number(d["month"]).flatMap(Int.init(exactly:)), (1...12).contains(m),
              let dd = number(d["day"]).flatMap(Int.init(exactly:)), (1...31).contains(dd) else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        guard let date = calendar.date(from: DateComponents(year: y, month: m, day: dd)),
              calendar.component(.year, from: date) == y,
              calendar.component(.month, from: date) == m, calendar.component(.day, from: date) == dd else { return nil }
        return epochMs(date)
    }

    // Day values are civil calendar dates, not measurements taken at midnight.
    // UTC midnight is only a stable storage/sort anchor for the existing record schema.
    static func calendarDate(_ record: HealthRecord) -> DateComponents? {
        guard record.source == source, ["restingHeartRate", "respiratoryRate"].contains(record.kind) else { return nil }
        return calendarDate(values: record.values)
    }

    private static func calendarDate(values: [String: Double]) -> DateComponents? {
        guard let y = values["calendarYear"].flatMap(Int.init(exactly:)), (1970...2200).contains(y),
              let m = values["calendarMonth"].flatMap(Int.init(exactly:)), (1...12).contains(m),
              let d = values["calendarDay"].flatMap(Int.init(exactly:)), (1...31).contains(d) else { return nil }
        var cal = Calendar(identifier: .gregorian); cal.timeZone = TimeZone(secondsFromGMT: 0)!
        let components = DateComponents(year: y, month: m, day: d)
        guard let date = cal.date(from: components),
              cal.component(.year, from: date) == y, cal.component(.month, from: date) == m,
              cal.component(.day, from: date) == d else { return nil }
        return components
    }

    static func calendarAnchorMs(_ components: DateComponents) -> Int64? {
        var cal = Calendar(identifier: .gregorian); cal.timeZone = TimeZone(secondsFromGMT: 0)!
        return cal.date(from: components).flatMap(epochMs)
    }

    private static func validNamedSuffix(_ root: [String: Any], metric: GoogleHealthMetric, account: String) -> String? {
        var names = Set<String>()
        for key in ["name", "dataPointName"] {
            guard let supplied = root[key] else { continue }
            guard let raw = supplied as? String, raw.utf8.count <= 2048 else { return nil }
            if raw.isEmpty { continue }
            let parts = raw.split(separator: "/", omittingEmptySubsequences: false)
            guard parts.count == 6, parts[0] == "users", parts[1] == "me" || parts[1] == account,
                  parts[2] == "dataTypes", parts[3] == metric.typeID, parts[4] == "dataPoints", !parts[5].isEmpty else { return nil }
            names.insert(String(parts[5]))
        }
        return names.count == 1 ? names.first : nil
    }

    private static func wearableFamily(_ root: [String: Any]) -> Bool {
        guard let value = root["dataSourceFamily"] else { return true }
        guard let family = value as? String else { return false }
        return family == "google-wearables" || family.hasSuffix("/dataSourceFamilies/google-wearables")
    }

    private static func activeDurationMs(_ value: Any?, span: Int64) -> Double? {
        guard let raw = value as? String, raw.last == "s", (2...24).contains(raw.utf8.count) else { return nil }
        let parts = raw.dropLast().split(separator: ".", omittingEmptySubsequences: false)
        guard (1...2).contains(parts.count), parts.allSatisfy({ !$0.isEmpty && $0.utf8.allSatisfy({ (48...57).contains($0) }) }),
              parts.count == 1 || parts[1].utf8.count <= 9,
              let seconds = Double(String(raw.dropLast())), seconds.isFinite,
              (0...Double(span)).contains(seconds * 1000) else { return nil }
        return seconds * 1000
    }

    private static func workoutMetrics(_ metrics: [String: Any]) -> [String: Double]? {
        let fields: [(String, String, Double, ClosedRange<Double>)] = [
            ("distanceMillimeters", "distanceMeters", 0.001, 0...500_000),
            ("elevationGainMillimeters", "elevationGainMeters", 0.001, 0...20_000),
            ("averageHeartRateBeatsPerMinute", "avgHrBpm", 1, 1...300),
            ("caloriesKcal", "caloriesKcal", 1, 0...20_000), ("steps", "steps", 1, 0...500_000)]
        var values: [String: Double] = [:]
        for (from, to, scale, bounds) in fields where metrics[from] != nil {
            guard let v = number(metrics[from]), bounds.contains(v * scale),
                  to != "steps" || v.rounded() == v else { return nil }
            values[to] = v * scale
        }
        return values
    }

    /// Upsert valid rows. A well-formed, explicitly named provider downgrade
    /// removes stale phases/unsupported workout only; missing or malformed
    /// results never erase previously valid local history.
    static func action(_ data: Data, metric: GoogleHealthMetric, accountID: String,
                       start: Date, end: Date, timeZone: TimeZone) -> GoogleHealthMapAction {
        if let record = map(data, metric: metric, accountID: accountID, start: start, end: end, timeZone: timeZone) {
            return .upsert(record)
        }
        guard [.sleep, .exercise].contains(metric), !accountID.isEmpty, accountID.utf8.count <= 512,
              data.count <= 512 * 1024, let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let name = validNamedSuffix(root, metric: metric, account: accountID),
              wearableFamily(root), let lo = epochMs(start), let hi = epochMs(end), lo < hi else { return .skip }
        if let raw = root["dataSource"] {
            guard let provenance = raw as? [String: Any],
                  let bytes = try? JSONSerialization.data(withJSONObject: provenance, options: [.sortedKeys]), bytes.count <= 8192 else { return .skip }
        }
        let id = ownedIdentifier(accountID: accountID, metric: metric, identity: "named:" + name)
        if metric == .sleep {
            guard let obj = root["sleep"] as? [String: Any], obj["type"] as? String == "CLASSIC",
                  let (s, e) = interval(obj), e > s, e - s <= 86_400_000,
                  let observed = obj["interval"] as? [String: Any],
                  timestampIsInRange(observed["endTime"], start: start, end: end) else { return .skip }
            // Classic stages are optional. If present they must be structurally
            // sound; a malformed payload is not evidence of a downgrade.
            if let raw = obj["stages"] {
                guard let stages = raw as? [[String: Any]], stages.count <= 600 else { return .skip }
                var intervals = [(Int64, Int64)]()
                for stage in stages {
                    guard let a = timestamp(stage["startTime"]), let b = timestamp(stage["endTime"]),
                          a >= s, b <= e, a < b, let type = stage["type"] as? String,
                          ["AWAKE", "ASLEEP", "RESTLESS"].contains(type) else { return .skip }
                    intervals.append((a,b))
                }
                intervals.sort { ($0.0,$0.1) < ($1.0,$1.1) }
                guard zip(intervals, intervals.dropFirst()).allSatisfy({ $0.0.1 <= $0.1.0 }) else { return .skip }
            }
            return .invalidate(id: id, kind: sleepKind, accountNamespace: accountNamespace(accountID))
        }
        // Recognized v4 modes outside our supported walking/running/cycling
        // set. Do not invalidate for an arbitrary malformed/unknown enum value.
        guard let obj = root["exercise"] as? [String: Any], let type = obj["exerciseType"] as? String,
              ["HIKING", "SWIMMING", "YOGA", "WEIGHTLIFTING", "OTHER"].contains(type),
              let (s,e) = interval(obj), e > s, e - s <= 86_400_000,
              let observed = obj["interval"] as? [String: Any],
              timestampIsInRange(observed["startTime"], start: start, end: end),
              let metrics = obj["metricsSummary"] as? [String: Any],
              workoutMetrics(metrics) != nil,
              obj["activeDuration"].map({ activeDurationMs($0, span: e - s) != nil }) != false else { return .skip }
        return .invalidate(id: id, kind: "workoutSessionV1", accountNamespace: accountNamespace(accountID))
    }

    static func map(_ data: Data, metric: GoogleHealthMetric, accountID: String,
                    start: Date, end: Date, timeZone: TimeZone) -> HealthRecord? {
        guard !accountID.isEmpty, accountID.utf8.count <= 512, data.count <= 512 * 1024,
              let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let lo = epochMs(start), let hi = epochMs(end), lo < hi else { return nil }
        // V4 names are optional for most sample types. Preserve source+time
        // identity for unnamed readouts, so corrections and overlapping imports upsert.
        let names = ["name", "dataPointName"].compactMap { root[$0] }
        guard names.allSatisfy({ $0 is String }) else { return nil }
        let suppliedName = names.compactMap { $0 as? String }.contains(where: { !$0.isEmpty })
        let name = validNamedSuffix(root, metric: metric, account: accountID)
        guard !suppliedName || name != nil else { return nil }
        let provenance = root["dataSource"] as? [String: Any] ?? [:]
        guard let sourceBytes = try? JSONSerialization.data(withJSONObject: provenance, options: [.sortedKeys]),
              sourceBytes.count <= 8192 else { return nil }
        let sourceTag = sourceBytes.base64EncodedString()
        func row(_ kind: String, _ startMs: Int64, _ endMs: Int64, _ values: [String: Double],
                 quality: String = "measured", payload: Data? = nil, dayMetric: Bool = false) -> HealthRecord? {
            let dateOverlap: Bool
            if dayMetric {
                var cal = Calendar(identifier: .gregorian); cal.timeZone = timeZone
                let dayStart = Date(timeIntervalSince1970: Double(startMs) / 1000)
                let dayEnd = cal.date(byAdding: .day, value: 1, to: dayStart) ?? dayStart
                dateOverlap = startMs < hi && dayEnd > start
            } else {
                dateOverlap = startMs < hi && (endMs > lo || (startMs == endMs && startMs >= lo))
            }
            guard dateOverlap else { return nil }
            let civilDay = dayMetric ? calendarDate(values: values) : nil
            if dayMetric && civilDay == nil { return nil }
            let identity: String
            if let name { identity = "named:" + name }
            else if let c = civilDay {
                identity = "day:\(c.year ?? 0)-\(c.month ?? 0)-\(c.day ?? 0):" + sourceTag
            } else {
                // Sleep/exercise sessions need stable server IDs to support
                // updates to their boundaries without leaving obsolete rows.
                guard metric != .sleep && metric != .exercise else { return nil }
                identity = "sample:\(startMs):" + sourceTag
            }
            let id = ownedIdentifier(accountID: accountID, metric: metric, identity: identity)
            let storedStart: Int64
            let storedEnd: Int64
            if let civilDay, let anchor = calendarAnchorMs(civilDay) { storedStart = anchor; storedEnd = anchor }
            else { storedStart = startMs; storedEnd = endMs }
            let record = HealthRecord(id: id, kind: kind, startMs: storedStart, endMs: storedEnd,
                                      values: values, source: source, quality: quality,
                                      payloadBase64: payload?.base64EncodedString(),
                                      googleAccountNamespace: accountNamespace(accountID),
                                      googleLegacyRecordID: identifier(account: accountID, metric: metric, name: identity))
            return (try? record.validate()) == nil ? nil : record
        }
        switch metric {
        case .spo2:
            guard let obj = root["oxygenSaturation"] as? [String: Any], let t = sampleTime(obj),
                  let v = number(obj["percentage"]) else { return nil }
            return row("spo2", t, t, ["percent": v])
        case .hrv:
            guard let obj = root["heartRateVariability"] as? [String: Any], let t = sampleTime(obj),
                  let v = number(obj["rootMeanSquareOfSuccessiveDifferencesMilliseconds"]) else { return nil }
            // RMSSD is not SDNN. Do not infer RR samples or export RMSSD to HealthKit SDNN.
            return row("hrv", t, t, ["rmssdMs": v])
        case .restingHeartRate, .respiratoryRate:
            let isHR = metric == .restingHeartRate
            guard let obj = root[isHR ? "dailyRestingHeartRate" : "dailyRespiratoryRate"] as? [String: Any],
                  let civil = obj["date"] as? [String: Any],
                  let y = number(civil["year"]), let m = number(civil["month"]), let d = number(civil["day"]),
                  let t = day(obj, timeZone: timeZone),
                  let v = number(obj[isHR ? "beatsPerMinute" : "breathsPerMinute"]) else { return nil }
            return row(isHR ? "restingHeartRate" : "respiratoryRate", t, t,
                       [isHR ? "bpm" : "breathsPerMinute": v, "calendarYear": y, "calendarMonth": m, "calendarDay": d], dayMetric: true)
        case .vo2Max:
            guard let obj = root["vo2Max"] as? [String: Any], let t = sampleTime(obj),
                  obj["measurementMethod"] as? String == "METABOLIC_CART", let v = number(obj["vo2Max"]) else { return nil }
            return row("vo2Max", t, t, ["mlKgMin": v])
        case .sleep:
            guard let obj = root["sleep"] as? [String: Any], let (s, e) = interval(obj),
                  let observed = obj["interval"] as? [String: Any],
                  timestampIsInRange(observed["endTime"], start: start, end: end),
                  wearableFamily(root), obj["type"] == nil || obj["type"] as? String == "STAGES",
                  let rawStages = obj["stages"] as? [[String: Any]], (1...600).contains(rawStages.count) else { return nil }
            let codes = ["AWAKE": 0, "LIGHT": 1, "DEEP": 2, "REM": 3]
            var stages = [Stage]()
            for item in rawStages {
                guard let a = timestamp(item["startTime"]), let b = timestamp(item["endTime"]),
                      a >= s, b <= e, a < b,
                      let label = item["type"] as? String else { return nil }
                // Classic/unknown stages are not silently equated to a modern stage.
                stages.append(.init(startMs: a, endMs: b, stage: codes[label] ?? 4))
            }
            stages.sort { ($0.startMs, $0.endMs) < ($1.startMs, $1.endMs) }
            guard zip(stages, stages.dropFirst()).allSatisfy({ $0.0.endMs <= $0.1.startMs }),
                  stages.contains(where: { $0.stage != 4 }),
                  obj["type"] != nil || stages.contains(where: { (1...3).contains($0.stage) }),
                  let payload = try? HealthWire.encode(stages.map { [$0.startMs - s, $0.endMs - s, Int64($0.stage)] }) else { return nil }
            return row(sleepKind, s, e, ["stageCount": Double(stages.count)], quality: "estimated", payload: payload)
        case .exercise:
            guard let obj = root["exercise"] as? [String: Any], let (s, e) = interval(obj), s < e,
                  let observed = obj["interval"] as? [String: Any],
                  timestampIsInRange(observed["startTime"], start: start, end: end),
                  wearableFamily(root), let type = obj["exerciseType"] as? String else { return nil }
            // page() uses the google-wearables reconcile endpoint. A contradictory explicit
            // family is rejected; do not turn unknown modes into walking.
            let modes = ["WALKING": 0, "RUNNING": 1, "BIKING": 2]
            guard let mode = modes[type] else { return nil }
            var values = ["workoutType": Double(mode), "durationSec": Double(e - s) / 1000]
            if let supplied = obj["activeDuration"] {
                guard let duration = activeDurationMs(supplied, span: e - s) else { return nil }
                values["activeDurationMs"] = duration
            }
            if let raw = obj["metricsSummary"] {
                guard let metrics = raw as? [String: Any], let measured = workoutMetrics(metrics) else { return nil }
                values.merge(measured) { _, new in new }
            }
            return row("workoutSessionV1", s, e, values)
        case .ecg:
            guard let obj = root["electrocardiogram"] as? [String: Any],
                  let observedInterval = obj["interval"] as? [String: Any],
                  // The v4 ECG list endpoint supports only a lower-bound start
                  // filter. Reject every start outside the original half-open query.
                  // Do not use the provider end or the synthesized 30-second end
                  // for inclusion: an older trace can overlap into the requested range.
                  timestampIsInRange(observedInterval["startTime"], start: start, end: end),
                  let (s, reportedEnd) = interval(obj),
                  let rate = number(obj["samplingFrequencyHertz"]), rate == 250 || rate == 500,
                  let factor = number(obj["millivoltsScalingFactor"]), factor.rounded() == factor, (1...Double(Int32.max)).contains(factor),
                  let waveform = obj["waveformSamples"] as? [Any], waveform.count == Int(30 * rate) else { return nil }
            let durationMs = Int64(Double(waveform.count) / rate * 1000)
            let e = s + durationMs
            guard reportedEnd == s || abs(reportedEnd - e) <= 4 else { return nil }
            var bytes = Data(capacity: waveform.count * 2)
            for value in waveform {
                guard let raw = number(value), raw.rounded() == raw, (Double(Int32.min)...Double(Int32.max)).contains(raw),
                      let uV = Int16(exactly: (raw * 1000 / factor).rounded()) else { return nil }
                let bits = UInt16(bitPattern: uV)
                bytes.append(UInt8(truncatingIfNeeded: bits))
                bytes.append(UInt8(truncatingIfNeeded: bits >> 8))
            }
            var values = ["sampleRateHz": rate, "durationSec": Double(durationMs) / 1000]
            // Use provider average only as independent corroboration for optional
            // rhythm metrics; no clinical label, inferred BPM or provider SQI.
            if let classification = obj["resultClassification"] as? String,
               classification == "NORMAL_SINUS_RHYTHM",
               let bpm = number(obj["beatsPerMinuteAvg"]), (30...200).contains(bpm), bpm.rounded() == bpm {
                values["providerBpm"] = bpm
                // The old pre-release schema stored providerBpm for AF too.
                // Only this new explicit evidence bit enables interpretation.
                values["googleNormalRhythmEligible"] = 1
            }
            return row("ecg", s, e, values, payload: bytes)
        }
    }

    static func stages(_ record: HealthRecord) -> [Stage]? {
        guard record.source == source, record.kind == sleepKind, let data = record.payloadBase64.flatMap({ Data(base64Encoded: $0) }),
              let rows = try? JSONDecoder().decode([[Int64]].self, from: data), (1...600).contains(rows.count),
              record.startMs >= 0, record.endMs > record.startMs, record.endMs <= 9_007_199_254_740_991 else { return nil }
        let span = record.endMs - record.startMs
        var stages = [Stage]()
        for item in rows {
            guard item.count == 3, (0...span).contains(item[0]), (0...span).contains(item[1]),
                  item[1] > item[0], (0...4).contains(item[2]) else { return nil }
            stages.append(.init(startMs: record.startMs + item[0], endMs: record.startMs + item[1], stage: Int(item[2])))
        }
        return stages
    }

    static func sleepWindows(_ record: HealthRecord) -> [HealthSleepStageWindow] {
        guard record.googleAccountNamespace != nil, (try? record.validate()) != nil,
              let stages = stages(record) else { return [] }
        let types: [HealthSleepStage] = [.awake, .light, .deep, .rem, .unknown]
        return stages.enumerated().map { i, stage in
            .init(recordID: identifier(account: record.id, metric: .sleep, name: String(i)),
                  start: Date(timeIntervalSince1970: Double(stage.startMs)/1000),
                  end: Date(timeIntervalSince1970: Double(stage.endMs)/1000), stage: types[stage.stage],
                  isV2: false, stageModelVersion: "Google Health")
        }
    }

    // Confident match only: same mode, each boundary within 2 minutes and >=90%
    // reciprocal overlap. Multiple possible matches are not collapsed.
    static func matchesWorkout(_ a: HealthRecord, _ b: HealthRecord) -> Bool {
        guard a.isWorkoutSession, b.isWorkoutSession, a.source != b.source,
              a.source == source || b.source == source,
              (a.source == source ? a.googleAccountNamespace : b.googleAccountNamespace).map(HealthWire.uuid) == true,
              a.values["workoutType"] == b.values["workoutType"],
              a.endMs > a.startMs, b.endMs > b.startMs,
              abs(a.startMs - b.startMs) <= 120_000, abs(a.endMs - b.endMs) <= 120_000 else { return false }
        let overlap = Double(min(a.endMs, b.endMs) - max(a.startMs, b.startMs))
        return overlap >= 0.9 * Double(max(a.endMs - a.startMs, b.endMs - b.startMs))
    }

    /// Scope before latest, history, or dedup. Nil/unverified means no cloud
    /// records at all. Legacy ownerless rows remain on disk, not in any account.
    static func recordsForAccount(_ records: [HealthRecord], namespace: String?) -> [HealthRecord] {
        let verified = namespace.flatMap { HealthWire.uuid($0) ? $0 : nil }
        return records.filter { row in
            guard row.source == source else { return true }
            guard let verified else { return false }
            return row.googleAccountNamespace == verified
        }
    }

    static func canonicalWorkouts(_ records: [HealthRecord], namespace: String?) -> [HealthRecord] {
        let scoped = recordsForAccount(records, namespace: namespace)
        let native = scoped.filter { $0.isWorkoutSession && $0.source != source }
        let cloud = scoped.filter { $0.isWorkoutSession && $0.source == source }
        let duplicates = Set(cloud.compactMap { candidate -> String? in
            let matches = native.filter { matchesWorkout(candidate, $0) }
            guard matches.count == 1, cloud.filter({ matchesWorkout(matches[0], $0) }).count == 1 else { return nil }
            // A correction or later native import may make an old persisted
            // pair ambiguous. Keep both visible; never reassign a durable link.
            if let link = candidate.googleWorkoutLinkID, link != matches[0].id { return nil }
            return candidate.id
        })
        return scoped.filter { !duplicates.contains($0.id) }
    }
}
