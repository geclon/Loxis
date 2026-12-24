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
        if let p=payloadBase64 {
            guard kind=="ecg" || kind=="ppg", (4...32768).contains(p.utf8.count),
                  let d=Data(base64Encoded:p),d.base64EncodedString()==p,kind != "ecg" || d.count%2==0 else { throw HealthWire.Error.invalid }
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
struct HealthReadCursor {
    private(set) var buffer=Data()
    private var total=0
    // Extended rewind also negotiates sequential reads. The no-response
    // capacity excludes three ATT bytes. A with-response write can be long.
    static func rewind(raw: Bool, writeCapacity: Int?) -> Data {
        var request = Data([3,raw ? 1 : 0])
        if let writeCapacity {
            let mtu = min(514,max(20,writeCapacity)) + 3
            request.append(UInt8(truncatingIfNeeded: mtu))
            request.append(UInt8(mtu >> 8))
        }
        return request
    }
    mutating func accept(_ value:Data)throws->Bool {
        let b=[UInt8](value)
        guard (6...181).contains(b.count),b[0]==1 else {throw HealthWire.Error.invalid}
        let pos=Int(b[1]) | Int(b[2])<<8, n=Int(b[3]) | Int(b[4])<<8
        guard pos==buffer.count,(1...HealthWire.maxBytes).contains(n),(pos==0 || n==total),
              pos<n,b.count-5<=min(176,n-pos) else {throw HealthWire.Error.invalid}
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
    static let kinds=measures.union(["steps","distance","floors","calories","overnightWindow","ppg","sleepState"])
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
              Set(obj.keys)==["records","type","v"], let rows=obj["records"] as? [[String:Any]],rows.count==1 else { throw Error.invalid }
        let required:Set<String>=["id","kind","startMs","endMs","values","source","quality"]
        for row in rows { guard Set(row.keys)==required || Set(row.keys)==required.union(["payloadBase64"]) else { throw Error.invalid } }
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
