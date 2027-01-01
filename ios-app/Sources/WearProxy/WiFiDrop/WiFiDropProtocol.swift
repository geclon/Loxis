import Foundation
import CryptoKit
import Network

public enum WiFiDropProtocol {
    public static let protocolVersion = "loxis-wifidrop-v1"
    public static let serviceType = "_loxisdrop._tcp"
    public static let preferredPorts: [UInt16] = [8099, 18099, 0]
    public static let defaultChunkSize = 2_097_152
    public static let maxChunkSize = 4_194_304
    public static let maxFileSize: UInt64 = 536_870_912
    public static let idleTimeoutSeconds: TimeInterval = 900
    public static let maxFailedPinAttempts = 5
    public static let maxHeaderBytes = 16_384
    public static let maxConcurrentConnections = 8
    public static let emptySha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
}

public enum LDropTransportMode: String, CaseIterable, Codable, Sendable {
    case bluetoothPowerSaving = "bluetooth"
    case wifiFast = "wifi"
}

public enum WiFiDropBleSignal {
    public static let bleWakeRequestPayload = Data("WFD:BLE_REQ".utf8)

    public static func encodeBleWake(token: String) -> Data? {
        guard !token.isEmpty, token.utf8.allSatisfy({ (33...126).contains($0) && $0 != 124 }) else { return nil }
        return Data("WFD:BLE|\(token)".utf8)
    }

    public static func parseBleWake(_ data: Data) -> String? {
        let prefix = Data("WFD:BLE|".utf8)
        guard data.starts(with: prefix), let token = String(data: data.dropFirst(prefix.count), encoding: .utf8),
              encodeBleWake(token: token) != nil else { return nil }
        return token
    }

    /// Direct encrypted Bluetooth L2CAP channel; never a SysProxy TCP route.
    public static func encodeDirectBleWake(psm: UInt16, token: String, grant: String) -> Data? {
        guard psm != 0, encodeBleWake(token: token) != nil, token.utf8.count <= 64,
              UUID(uuidString: grant)?.uuidString == grant else { return nil }
        return Data("WFD:BLE2|\(psm)|\(token)|\(grant)".utf8)
    }

    public static func parseDirectBleWake(_ data: Data) -> (psm: UInt16, token: String, grant: String)? {
        guard let text = String(data: data, encoding: .utf8) else { return nil }
        let fields = text.split(separator: "|", omittingEmptySubsequences: false)
        guard fields.count == 4, fields[0] == "WFD:BLE2",
              let psm = UInt16(fields[1]), String(psm) == fields[1],
              encodeDirectBleWake(psm: psm, token: String(fields[2]), grant: String(fields[3])) == data else { return nil }
        return (psm, String(fields[2]), String(fields[3]))
    }

    public static func isBleWakeRequest(_ data: Data) -> Bool { data == bleWakeRequestPayload }

    public static let wakeRequestPayload = Data("WFD:REQ".utf8)
    public static let sleepPayload = Data("WFD:0".utf8)

    public static func encodeWake(host: String, port: Int, token: String) -> Data? {
        let octets = host.split(separator: ".", omittingEmptySubsequences: false)
        guard octets.count == 4, octets.allSatisfy({ octet in
            (1...3).contains(octet.utf8.count) && octet.utf8.allSatisfy { (48...57).contains($0) } &&
                UInt8(octet) != nil
        }),
              (1...65535).contains(port), !token.isEmpty,
              token.utf8.allSatisfy({ (33...126).contains($0) && $0 != 124 }) else { return nil }
        return Data("WFD:1|\(host)|\(port)|\(token)".utf8)
    }

    public static func parseWake(_ data: Data) -> (host: String, port: Int, token: String)? {
        guard let text = String(data: data, encoding: .utf8) else { return nil }
        let parts = text.split(separator: "|", omittingEmptySubsequences: false)
        guard parts.count == 4, parts[0] == "WFD:1",
              parts[2].utf8.allSatisfy({ (48...57).contains($0) }),
              let port = Int(parts[2]) else { return nil }
        let host = String(parts[1])
        let token = String(parts[3])
        guard encodeWake(host: host, port: port, token: token) != nil else { return nil }
        return (host, port, token)
    }

    public static func isSleep(_ data: Data) -> Bool { data == sleepPayload }
    public static func isWakeRequest(_ data: Data) -> Bool { data == wakeRequestPayload }
}

public enum WiFiDropDirection: String, Codable, Sendable {
    case phoneToWatch = "phone_to_watch"
    case watchToPhone = "watch_to_phone"
}

public enum WiFiDropTransferStatus: String, Codable, Sendable {
    case pendingApproval = "pending_approval"
    case accepted, declined, transferring, completed, failed, cancelled

    public var isActive: Bool {
        self == .pendingApproval || self == .accepted || self == .transferring
    }
}

public enum WiFiDropPairStatus: String, Codable, Sendable {
    case pending, approved, declined, expired
}

public struct WiFiDropTransferRecord: Identifiable, Equatable, Sendable {
    public var id: String { transferId }
    public let transferId: String
    public let direction: WiFiDropDirection
    public let fileName: String
    public let totalSize: UInt64
    public let sha256: String
    public let mimeType: String
    public let senderName: String
    public internal(set) var status: WiFiDropTransferStatus = .pendingApproval
    public internal(set) var transferredBytes: UInt64 = 0
    public internal(set) var savedFileName: String?
    public internal(set) var savedURL: URL?
    public internal(set) var errorMessage: String?
}

public struct WiFiDropPairRequest: Identifiable, Equatable, Sendable {
    public var id: String { pairId }
    public let pairId: String
    public let deviceName: String
    public internal(set) var status: WiFiDropPairStatus
    public let createdAt: Date
}

public struct WiFiDropServerSnapshot: Equatable, Sendable {
    public internal(set) var isRunning = false
    public internal(set) var isStarting = false
    public internal(set) var pin: String?
    public internal(set) var currentURL: URL?
    public internal(set) var isBonjourAdvertised = false
    public internal(set) var pairRequests: [WiFiDropPairRequest] = []
    public internal(set) var transfers: [WiFiDropTransferRecord] = []
    public internal(set) var errorMessage: String?
    public internal(set) var connectedWatch: WiFiDropWatchPeer?
    public internal(set) var discoveredWatches: [WiFiDropDiscoveredWatch] = []

    public init() {}
}

public struct WiFiDropWatchPeer: Equatable, Sendable {
    public let deviceName: String
    public let host: String
    public let port: Int
    public let token: String
    public let hasAllFilesAccess: Bool
    public let registeredAt: Date
}

public struct WiFiDropDiscoveredWatch: Identifiable, Equatable, Sendable {
    public var id: NWEndpoint { endpoint }
    public let name: String
    public let endpoint: NWEndpoint
}

public struct WiFiDropChunkAck: Codable, Sendable {
    public let nextOffset: UInt64
    public let totalSize: UInt64
    public let isComplete: Bool
    public var verifiedSha256: String? = nil
    public var savedFileName: String? = nil
    public var savedPath: String? = nil
    public var error: String? = nil
}

public enum WiFiDropCrypto {
    public static func sha256Hex(ofFileAt url: URL) throws -> String {
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        var hasher = SHA256()
        while let data = try file.read(upToCount: WiFiDropProtocol.defaultChunkSize), !data.isEmpty {
            hasher.update(data: data)
        }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined()
    }

    public static func sha256Hex(of data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    public static func isValidSha256Hex(_ value: String) -> Bool {
        value.utf8.count == 64 && value.utf8.allSatisfy {
            (48...57).contains($0) || (65...70).contains($0) || (97...102).contains($0)
        }
    }
}

public enum WiFiDropFileSanitizer {
    private static let trimCharacters = CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "."))

    public static func sanitize(_ rawName: String) -> String {
        guard let leaf = rawName.unicodeScalars.split(whereSeparator: { $0 == "/" || $0 == "\\" }).last else {
            return "file.bin"
        }
        let clean = String(String.UnicodeScalarView(leaf.filter {
            !CharacterSet.controlCharacters.contains($0)
        })).trimmingCharacters(in: trimCharacters)
        return clean.isEmpty ? "file.bin" : boundedName(clean)
    }

    public static func uniqueDestinationURL(in directory: URL, fileName: String) -> URL {
        let name = sanitize(fileName)
        var candidate = directory.appendingPathComponent(name, isDirectory: false)
        var index = 1
        while FileManager.default.fileExists(atPath: candidate.path)
            || (try? FileManager.default.destinationOfSymbolicLink(atPath: candidate.path)) != nil {
            candidate = directory.appendingPathComponent(boundedName(name, suffix: " (\(index))"), isDirectory: false)
            index += 1
        }
        return candidate
    }

    private static func boundedName(_ name: String, suffix: String = "") -> String {
        let ext = (name as NSString).pathExtension
        let stem = (name as NSString).deletingPathExtension
        let extensionText = ext.isEmpty ? "" : "." + prefix(ext, byteLimit: 126 - suffix.utf8.count)
        let stemText = prefix(stem, byteLimit: 128 - suffix.utf8.count - extensionText.utf8.count)
        return (stemText.isEmpty ? "_" : stemText) + suffix + extensionText
    }

    private static func prefix(_ value: String, byteLimit: Int) -> String {
        var remaining = byteLimit
        return String(value.prefix { character in
            remaining -= character.utf8.count
            return remaining >= 0
        })
    }
}

public struct WiFiDropHTTPRequest: Sendable {
    public let method: String
    public let path: String
    public let httpVersion: String
    public let queryItems: [URLQueryItem]
    public let headers: [String: String]
    public let body: Data
    public let remoteAddress: String?

    public init(method: String, path: String, queryItems: [URLQueryItem] = [],
                headers: [String: String] = [:], body: Data = Data(), remoteAddress: String? = nil,
                httpVersion: String = "HTTP/1.1") {
        self.method = method
        self.path = path
        self.httpVersion = httpVersion
        self.queryItems = queryItems
        self.headers = Dictionary(headers.map { ($0.key.lowercased(), $0.value) },
                                  uniquingKeysWith: { first, _ in first })
        self.body = body
        self.remoteAddress = remoteAddress
    }
}

public struct WiFiDropHTTPResponse: Sendable {
    public let statusCode: Int
    public let headers: [String: String]
    public let body: Data

    public init(statusCode: Int, headers: [String: String] = [:], body: Data = Data()) {
        self.statusCode = statusCode
        self.headers = headers
        self.body = body
    }

    static func json(_ statusCode: Int, _ object: Any, headers: [String: String] = [:]) -> Self {
        let data = (try? JSONSerialization.data(withJSONObject: object)) ?? Data("{}".utf8)
        return Self(statusCode: statusCode, headers: headers.merging(["Content-Type": "application/json"]) { _, value in value },
                    body: data)
    }

    static func error(_ statusCode: Int, _ message: String) -> Self {
        json(statusCode, ["error": message])
    }

    public func serialize(keepAlive: Bool = false) -> Data {
        let reason: String
        switch statusCode {
        case 200: reason = "OK"
        case 202: reason = "Accepted"
        case 400: reason = "Bad Request"
        case 401: reason = "Unauthorized"
        case 403: reason = "Forbidden"
        case 404: reason = "Not Found"
        case 409: reason = "Conflict"
        case 413: reason = "Payload Too Large"
        case 416: reason = "Range Not Satisfiable"
        case 422: reason = "Unprocessable Entity"
        case 429: reason = "Too Many Requests"
        case 431: reason = "Request Header Fields Too Large"
        case 503: reason = "Service Unavailable"
        default: reason = "Internal Server Error"
        }
        let connection = keepAlive ? "keep-alive" : "close"
        var head = "HTTP/1.1 \(statusCode) \(reason)\r\nContent-Length: \(body.count)\r\nConnection: \(connection)\r\n"
        for (name, value) in headers.sorted(by: { $0.key < $1.key })
        where !["content-length", "connection"].contains(name.lowercased()) {
            head += "\(name): \(value)\r\n"
        }
        var output = Data((head + "\r\n").utf8)
        output.append(body)
        return output
    }
}

public enum WiFiDropHTTPParseResult: Sendable {
    case needMoreData
    case complete(WiFiDropHTTPRequest, consumedBytes: Int)
    case invalid(status: String, message: String)
}

public enum WiFiDropHTTPParser {
    private static let crlfEnd = Data([13, 10, 13, 10])
    private static let lfEnd = Data([10, 10])

    public static func parse(_ buffer: Data, remoteAddress: String? = nil) -> WiFiDropHTTPParseResult {
        let prefix = buffer.prefix(WiFiDropProtocol.maxHeaderBytes)
        let delimiters = [prefix.range(of: crlfEnd), prefix.range(of: lfEnd)].compactMap { $0 }
        guard let end = delimiters.min(by: { $0.lowerBound < $1.lowerBound }) else {
            return buffer.count >= WiFiDropProtocol.maxHeaderBytes
                ? .invalid(status: "431 Request Header Fields Too Large", message: "headers_too_large") : .needMoreData
        }
        let badRequest = WiFiDropHTTPParseResult.invalid(status: "400 Bad Request", message: "invalid_request")
        guard let head = String(data: buffer[buffer.startIndex..<end.lowerBound], encoding: .utf8) else {
            return badRequest
        }
        let lines = head.replacingOccurrences(of: "\r\n", with: "\n").components(separatedBy: "\n")
        let requestLine = lines[0].split(separator: " ", omittingEmptySubsequences: false)
        guard requestLine.count == 3, !requestLine[0].isEmpty, requestLine[1].first == "/",
              !requestLine[1].hasPrefix("//"), requestLine[2] == "HTTP/1.1" || requestLine[2] == "HTTP/1.0",
              let target = URLComponents(string: String(requestLine[1])), target.fragment == nil else {
            return badRequest
        }
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { return badRequest }
            let name = line[..<colon].lowercased()
            let value = line[line.index(after: colon)...].trimmingCharacters(in: CharacterSet(charactersIn: " \t"))
            guard !name.isEmpty, name.utf8.allSatisfy({
                (97...122).contains($0) || (48...57).contains($0) || "!#$%&'*+-.^_`|~".utf8.contains($0)
            }), !value.utf8.contains(where: { ($0 < 32 && $0 != 9) || $0 == 127 }) else { return badRequest }
            if headers[name] != nil, name == "content-length" || name == "authorization" {
                return badRequest
            }
            if name == "connection", let previous = headers[name] {
                headers[name] = previous + "," + value
            } else {
                headers[name] = value
            }
        }
        guard headers["transfer-encoding"] == nil else { return badRequest }
        let length = headers["content-length"] ?? "0"
        guard !length.isEmpty, length.utf8.allSatisfy({ (48...57).contains($0) }) else { return badRequest }
        guard let bodyLength = Int(length), bodyLength <= WiFiDropProtocol.maxChunkSize else {
            return .invalid(status: "413 Payload Too Large", message: "body_too_large")
        }
        guard buffer.endIndex - end.upperBound >= bodyLength else { return .needMoreData }
        let bodyEnd = end.upperBound + bodyLength
        let request = WiFiDropHTTPRequest(method: String(requestLine[0]), path: target.percentEncodedPath,
                                          queryItems: target.queryItems ?? [], headers: headers,
                                          body: Data(buffer[end.upperBound..<bodyEnd]), remoteAddress: remoteAddress,
                                          httpVersion: String(requestLine[2]))
        return .complete(request, consumedBytes: bodyEnd - buffer.startIndex)
    }
}
