import Foundation

public enum LDropBleConstants {
    public static let loopbackIPv4 = Data([198, 18, 0, 254])
    public static let loopbackPort: UInt16 = 8098
    public static let chunkSize = 32_768
    public static let maxFramePayload = 524_288
    public static let headerSize = 12
    public static let bleBaseURL = URL(string: "http://ble.loxis.local")!
}

public enum LDropBleFrameType: UInt8, Sendable {
    case hello = 1, helloAck = 2, httpRequest = 3, httpResponse = 4, cancel = 5, ping = 6, pong = 7
}

public struct LDropBleFrame: Equatable, Sendable {
    public let type: LDropBleFrameType
    public let requestId: Int32
    public let payload: Data

    public init(type: LDropBleFrameType, requestId: Int32, payload: Data) {
        self.type = type
        self.requestId = requestId
        self.payload = payload
    }
}

public enum LDropBleFraming {
    public enum FramingError: String, LocalizedError {
        case invalidMagic = "Invalid L Drop frame magic"
        case invalidVersion = "Unsupported L Drop frame version"
        case invalidType = "Unknown L Drop frame type"
        case invalidPayloadSize = "Invalid L Drop payload size"
        case invalidMetadata = "Invalid L Drop HTTP metadata"
        case invalidTarget = "Invalid L Drop HTTP target"

        public var errorDescription: String? { rawValue }
    }

    private struct RequestMetadata: Codable {
        let method: String
        let target: String
        let headers: [String: String]
    }

    private struct ResponseMetadata: Codable {
        let statusCode: Int
        let headers: [String: String]
    }

    public static func encodeFrame(type: LDropBleFrameType, requestId: Int32, payload: Data = Data()) throws -> Data {
        guard payload.count <= LDropBleConstants.maxFramePayload else { throw FramingError.invalidPayloadSize }
        var data = Data([0x4c, 0x44, 1, type.rawValue])
        append(UInt32(bitPattern: requestId), to: &data)
        append(UInt32(payload.count), to: &data)
        data.append(payload)
        return data
    }

    public static func encodeHttpRequest(method: String, target: String, headers: [String: String], body: Data) throws -> Data {
        try encodeHTTP(RequestMetadata(method: method, target: target, headers: headers), body: body)
    }

    public static func decodeHttpRequest(_ payload: Data) throws -> WiFiDropHTTPRequest {
        let (meta, body) = try decodeHTTP(RequestMetadata.self, payload: payload)
        guard meta.target.hasPrefix("/"), !meta.target.hasPrefix("//"),
              let target = URLComponents(string: meta.target), target.fragment == nil else {
            throw FramingError.invalidTarget
        }
        return WiFiDropHTTPRequest(method: meta.method, path: target.percentEncodedPath,
                                   queryItems: target.queryItems ?? [], headers: meta.headers, body: body)
    }

    public static func encodeHttpResponse(statusCode: Int, headers: [String: String], body: Data) throws -> Data {
        try encodeHTTP(ResponseMetadata(statusCode: statusCode, headers: headers), body: body)
    }

    public static func decodeHttpResponse(_ payload: Data) throws -> WiFiDropHTTPResponse {
        let (meta, body) = try decodeHTTP(ResponseMetadata.self, payload: payload)
        return WiFiDropHTTPResponse(statusCode: meta.statusCode, headers: meta.headers, body: body)
    }

    private static func encodeHTTP<T: Encodable>(_ metadata: T, body: Data) throws -> Data {
        let json = try JSONEncoder().encode(metadata)
        guard body.count <= LDropBleConstants.maxFramePayload - 4 - json.count else {
            throw FramingError.invalidPayloadSize
        }
        var data = Data()
        append(UInt32(json.count), to: &data)
        data.append(json)
        data.append(body)
        return data
    }

    private static func decodeHTTP<T: Decodable>(_ type: T.Type, payload: Data) throws -> (T, Data) {
        guard (4...LDropBleConstants.maxFramePayload).contains(payload.count) else {
            throw FramingError.invalidPayloadSize
        }
        let length = Int(readUInt32(payload, offset: 0))
        guard length > 0, length <= payload.count - 4 else { throw FramingError.invalidMetadata }
        let json = payload.dropFirst(4).prefix(length)
        guard String(data: json, encoding: .utf8) != nil,
              let metadata = try? JSONDecoder().decode(type, from: json) else { throw FramingError.invalidMetadata }
        return (metadata, Data(payload.dropFirst(4 + length)))
    }

    private static func append(_ value: UInt32, to data: inout Data) {
        var bigEndian = value.bigEndian
        withUnsafeBytes(of: &bigEndian) { data.append(contentsOf: $0) }
    }

    fileprivate static func readUInt32(_ data: Data, offset: Int) -> UInt32 {
        data.dropFirst(offset).prefix(4).reduce(0) { ($0 << 8) | UInt32($1) }
    }
}

public final class LDropBleFrameReader {
    private var header = Data()
    private var payload = Data()
    private var expected: (type: LDropBleFrameType, id: Int32, length: Int)?

    var hasPartialFrame: Bool { !header.isEmpty || expected != nil }

    public init() {}

    public func feed(_ bytes: Data) throws -> [LDropBleFrame] {
        var input = bytes[...]
        var frames: [LDropBleFrame] = []
        while !input.isEmpty {
            if expected == nil {
                let count = min(input.count, LDropBleConstants.headerSize - header.count)
                header.append(input.prefix(count))
                input = input.dropFirst(count)
                guard header.count == LDropBleConstants.headerSize else { break }
                guard header.prefix(2) == Data([0x4c, 0x44]) else { throw LDropBleFraming.FramingError.invalidMagic }
                guard header[2] == 1 else { throw LDropBleFraming.FramingError.invalidVersion }
                guard let type = LDropBleFrameType(rawValue: header[3]) else { throw LDropBleFraming.FramingError.invalidType }
                let length = Int(LDropBleFraming.readUInt32(header, offset: 8))
                guard length <= LDropBleConstants.maxFramePayload else { throw LDropBleFraming.FramingError.invalidPayloadSize }
                expected = (type, Int32(bitPattern: LDropBleFraming.readUInt32(header, offset: 4)), length)
                header.removeAll(keepingCapacity: true)
            }
            guard let frame = expected else { break }
            let count = min(input.count, frame.length - payload.count)
            payload.append(input.prefix(count))
            input = input.dropFirst(count)
            if payload.count == frame.length {
                frames.append(LDropBleFrame(type: frame.type, requestId: frame.id, payload: payload))
                expected = nil
                payload = Data()
            }
        }
        return frames
    }
}
