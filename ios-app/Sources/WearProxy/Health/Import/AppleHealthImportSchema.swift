import Foundation
import CryptoKit

/// A narrow interchange schema; never decode arbitrary HealthRecord/HealthKit archives from a shortcut.
enum AppleHealthImportSchema {
    struct Sample: Codable, Sendable {
        let kind, sourceBundle: String
        let startMs, endMs: Int64
        let value: Double
        let unit: String
        let uuid: String?
        /// Source-reported workout duration in seconds, excluding pauses. Omit when unknown.
        var activeDurationSec: Double? = nil
    }
    private struct Envelope: Decodable { let v:Int; let samples:[Sample] }
    static let kinds: Set<String> = ["heartRate","restingHeartRate","hrv","spo2","respiratoryRate","vo2Max","sleepStage","workout"]
    static func allowedBundle(_ s:String) -> Bool {
        let lower = s.lowercased()
        guard (3...200).contains(s.utf8.count), s.contains("."), !s.hasPrefix("."), !s.hasSuffix("."),
              !s.contains(".."), lower != Bundle.main.bundleIdentifier?.lowercased(),
              lower != "com.loxis.app", !lower.hasPrefix("com.loxis."), lower != "com.apple.shortcuts",
              !lower.hasPrefix("com.apple.shortcuts."),
              s.utf8.allSatisfy({ HealthWire.alpha($0) || (48...57).contains($0) || $0 == 45 || $0 == 46 })
        else { return false }; return true
    }
    static func sourceID(_ input:String) -> String {
        var h = Array(SHA256.hash(data:Data(("Loxis.LocalApple.v1:" + input).utf8)).prefix(16))
        h[6] = h[6] & 0x0f | 0x80; h[8] = h[8] & 0x3f | 0x80
        return UUID(uuid:(h[0],h[1],h[2],h[3],h[4],h[5],h[6],h[7],h[8],h[9],h[10],h[11],h[12],h[13],h[14],h[15])).uuidString.lowercased()
    }
    static func hkID(_ uuid:UUID) -> String { sourceID("object:" + uuid.uuidString.lowercased()) }
    static func record(_ s:Sample, allowed:Set<String>) throws -> HealthRecord {
        guard allowed.contains(s.sourceBundle), allowedBundle(s.sourceBundle), kinds.contains(s.kind),
              s.startMs >= 0, s.endMs >= s.startMs, s.endMs <= 9_007_199_254_740_991,
              s.endMs - s.startMs <= 86_400_000, s.value.isFinite,
              s.activeDurationSec == nil || s.kind == "workout" else { throw HealthWire.Error.invalid }
        let id:String
        if let uuid = s.uuid { guard let parsed = UUID(uuidString:uuid) else { throw HealthWire.Error.invalid }; id = hkID(parsed) }
        else { id = sourceID("sample:\(s.sourceBundle):\(s.kind):\(s.startMs):\(s.endMs):\(s.unit):\(s.value == 0 ? 0 : s.value.bitPattern)") }
        let kind:String, values:[String:Double], quality:String
        switch (s.kind,s.unit) {
        case ("sleepStage","stage"): kind = "externalSleepStageV1"; values = ["stage":s.value]; quality = "estimated"
        case ("workout","mode"):
            // durationSec remains elapsed time for legacy records. It is not evidence of active time.
            let elapsed = Double(s.endMs - s.startMs) / 1000
            var metrics = ["workoutType":s.value, "durationSec":elapsed]
            if let active = s.activeDurationSec {
                guard active.isFinite, active > 0, active <= elapsed else { throw HealthWire.Error.invalid }
                metrics["activeDurationSec"] = active
            }
            kind = "workoutSessionV1"; values = metrics; quality = "measured"
        case ("heartRate","bpm"),("restingHeartRate","bpm"): kind = s.kind; values = ["bpm":s.value]; quality = "measured"
        case ("spo2","percent"): kind = s.kind; values = ["percent":s.value]; quality = "measured"
        case ("hrv","ms"): kind = s.kind; values = ["sdnnMs":s.value]; quality = "measured"
        case ("respiratoryRate","breaths/min"): kind = s.kind; values = ["breathsPerMinute":s.value]; quality = "measured"
        case ("vo2Max","ml/kg/min"): kind = s.kind; values = ["mlKgMin":s.value]; quality = "measured"
        default: throw HealthWire.Error.invalid
        }
        let row = HealthRecord(id:id,kind:kind,startMs:s.startMs,endMs:s.endMs,values:values,
                               source:"appleHealthImport",quality:quality,importSourceID:sourceID(s.sourceBundle))
        try row.validate(); return row
    }
    static let maxBytes = 131_072
    static let maxSamples = 128

    static func decodeSamples(_ data: Data) throws -> [Sample] {
        guard (1...maxBytes).contains(data.count) else { throw HealthWire.Error.full }
        try HealthWire.unambiguous(data)
        guard let obj = try JSONSerialization.jsonObject(with:data) as? [String:Any],
              Set(obj.keys) == ["v","samples"], let rows = obj["samples"] as? [[String:Any]], (1...maxSamples).contains(rows.count)
        else { throw HealthWire.Error.invalid }
        let required:Set<String> = ["kind","sourceBundle","startMs","endMs","value","unit"]
        for row in rows {
            var allowedKeys = required.union(["uuid"])
            if row["kind"] as? String == "workout" { allowedKeys.insert("activeDurationSec") }
            guard required.isSubset(of:Set(row.keys)), Set(row.keys).isSubset(of:allowedKeys) else { throw HealthWire.Error.invalid }
        }
        let envelope = try JSONDecoder().decode(Envelope.self,from:data)
        guard envelope.v == 1, envelope.samples.count == rows.count else { throw HealthWire.Error.invalid }
        return envelope.samples
    }

    static func parse(_ data: Data, allowed: Set<String>) throws -> [HealthRecord] {
        try decodeSamples(data).map { try record($0, allowed: allowed) }
    }

    /// Source candidates from a user-selected file. This does not grant access to a source.
    static func sourceCandidates(_ data: Data) throws -> [String] {
        let samples = try decodeSamples(data)
        let bundles = Set(samples.map(\.sourceBundle))
        guard bundles.count <= 32 else { throw HealthWire.Error.full }
        for sample in samples { _ = try record(sample, allowed: bundles) }
        return bundles.sorted()
    }
}

extension HealthLocalImportPolicy {
    /// Watch details (including route/splits) win on an unambiguous, strongly overlapping match.
    /// Projection rather than destructive deletion makes arrival order irrelevant.
    static func visibleWorkouts(in records:[HealthRecord]) -> [HealthRecord] {
        let native = records.filter { $0.isWorkoutSession && isNative($0.source) }
        guard !native.isEmpty else { return records }
        let sorted = native.sorted { $0.startMs < $1.startMs }
        return records.filter { row in
            guard row.source == "appleHealthImport", row.isWorkoutSession else { return true }
            var l = 0, r = sorted.count
            while l < r {
                let m = (l+r)/2
                if sorted[m].startMs < row.startMs-120_000 { l = m+1 } else { r = m }
            }
            var matches = 0
            for other in sorted[l...] {
                if other.startMs-row.startMs > 120_000 { break }
                guard other.values["workoutType"] == row.values["workoutType"], abs(other.endMs-row.endMs) <= 120_000 else { continue }
                let common = max(0,min(row.endMs,other.endMs)-max(row.startMs,other.startMs))
                let span = max(row.endMs,other.endMs)-min(row.startMs,other.startMs)
                if span > 0, Double(common)/Double(span) >= 0.9 { matches += 1; if matches > 1 { break } }
            }
            return matches != 1
        }
    }
}
