import Foundation

public struct HealthRecord: Codable, Equatable, Identifiable, Sendable {
    public let id, kind: String
    public let startMs, endMs: Int64
    public let values: [String:Double]
    public let source, quality: String
    public let payloadBase64: String?
    public init(id: String, kind: String, startMs: Int64, endMs: Int64, values: [String:Double],
                source: String, quality: String, payloadBase64: String? = nil) {
        self.id=id; self.kind=kind; self.startMs=startMs; self.endMs=endMs; self.values=values
        self.source=source; self.quality=quality; self.payloadBase64=payloadBase64
    }
    public func validate() throws {
        guard HealthWire.uuid(id), HealthWire.kinds.contains(kind), startMs>=0, endMs>=startMs,
              ["wear","samsung","estimated","manual"].contains(source),
              ["measured","estimated","unknown"].contains(quality), values.count<=48 else { throw HealthWire.Error.invalid }
        for (k,v) in values {
            guard (1...48).contains(k.utf8.count), let a=k.utf8.first, HealthWire.alpha(a),
                  k.utf8.allSatisfy({ HealthWire.alpha($0) || (48...57).contains($0) }), v.isFinite else { throw HealthWire.Error.invalid }
        }
        if isSleepFeature { try validateSleepFeature(); return }
        if let p=payloadBase64 {
            guard ["ecg","ppg"].contains(kind), (4...32768).contains(p.utf8.count),
                  let d=Data(base64Encoded:p),d.count <= 24 * 1024,d.base64EncodedString()==p,
                  kind != "ecg" || d.count%2==0 else { throw HealthWire.Error.invalid }
        }
    }
    var isSleepFeature: Bool { kind == "sleepEpoch" || kind == "sleepSession" }
    var withoutPayload: HealthRecord {
        guard payloadBase64 != nil else { return self }
        return .init(id:id,kind:kind,startMs:startMs,endMs:endMs,values:values,source:source,quality:quality)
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
            guard quality == "measured", payloadBase64 == nil, Set(values.keys) == ["epochs"],
                  span % ms == 0, (1...1440).contains(span / ms),
                  values["epochs"] == Double(span / ms) else { throw HealthWire.Error.invalid }
            return
        }
        let keys: Set<String> = ["sessionMs","accSamples","motionVariance","hrMedianBpm","hrMinBpm","sdnnMs","rmssdMs"]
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

struct HealthReadCursor {
    private(set) var buffer=Data()
    private var total=0
    // Extended rewind also negotiates sequential reads. The no-response
    // capacity excludes three ATT bytes. A with-response write can be long.
    static func rewind(raw: Bool, writeCapacity: Int?, sleepV2: Bool = false, largeFrames: Bool = false, batchRecords: Bool = false) -> Data {
        let large = largeFrames && writeCapacity != nil
        let batch = batchRecords && writeCapacity != nil
        var request = Data([3, (raw ? 1 : 0) | (sleepV2 ? 2 : 0) | (large ? 4 : 0) | (batch ? 8 : 0)])
        if let writeCapacity {
            let mtu = min(514,max(20,writeCapacity)) + 3
            request.append(UInt8(truncatingIfNeeded: mtu))
            request.append(UInt8(mtu >> 8))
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
    static let kinds=measures.union(["steps","distance","floors","calories","overnightWindow","ppg","sleepState","sleepEpoch","sleepSession"])
    static func alpha(_ x:UInt8)->Bool { (65...90).contains(x) || (97...122).contains(x) }
    static func uuid(_ s:String)->Bool { s.utf8.count == 36 && UUID(uuidString:s)?.uuidString.lowercased()==s }
    static func encode<T:Encodable>(_ value:T) throws -> Data {
        let e=JSONEncoder();e.outputFormatting=[.sortedKeys,.withoutEscapingSlashes]
        return try e.encode(value)
    }
    private struct Records: Codable { let records:[HealthRecord]; let type:String; let v:Int }
    static func records(_ record:HealthRecord)throws->Data {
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
            guard Set(row.keys) == required || (Set(row.keys) == required.union(["payloadBase64"]) && row["payloadBase64"] is String)
            else { throw Error.invalid }
        }
        let msg=try JSONDecoder().decode(Records.self,from:d)
        guard msg.v==1,msg.type=="records" else { throw Error.invalid }
        try msg.records.forEach {try $0.validate()}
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
