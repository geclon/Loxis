import Foundation

public protocol NotificationFilterTransport: FeatureChannelTransport {
    func notificationFilters(_ request: FeatureFilterRequest,
                             completion: @escaping (FeatureStatus, FeatureFilterPage?) -> Void)
}

#if os(iOS)
extension FeatureChannel: NotificationFilterTransport {}
#endif

public struct FeatureFilterApp: Equatable {
    public let id: UInt16
    public let name: String
    public let enabled: Bool

    public init(id: UInt16, name: String, enabled: Bool) {
        self.id = id
        self.name = name
        self.enabled = enabled
    }
}

public struct FeatureFilterPage: Equatable {
    public let revision: UInt32
    public let options: UInt16
    public let nextOffset: UInt16?
    public let apps: [FeatureFilterApp]

    public init(revision: UInt32, options: UInt16, nextOffset: UInt16?, apps: [FeatureFilterApp]) {
        self.revision = revision
        self.options = options
        self.nextOffset = nextOffset
        self.apps = apps
    }

    // Successful writes and all errors carry just the status. Pages are bounded to 128 bytes.
    static func decode(_ bytes: [UInt8]) throws -> FeaturePayload {
        guard let first = bytes.first, let status = FeatureStatus(rawValue: first) else {
            throw FeatureChannelError.invalid
        }
        if bytes.count == 1 { return .filterReply(status, nil) }
        guard status == .ok, (9...128).contains(bytes.count) else { throw FeatureChannelError.invalid }
        let revision = FeatureHeader.readLE(bytes[1..<5])
        let options = UInt16(FeatureHeader.readLE(bytes[5..<7]))
        let next = UInt16(FeatureHeader.readLE(bytes[7..<9]))
        guard revision != 0, options < 0x8000 else { throw FeatureChannelError.invalid }
        var index = 9
        var apps: [FeatureFilterApp] = []
        while index < bytes.count {
            guard index + 2 <= bytes.count else { throw FeatureChannelError.invalid }
            let id = UInt16(bytes[index])
            let flags = bytes[index + 1]
            let length = Int(flags & 127)
            index += 2
            guard (1...96).contains(length), index + length <= bytes.count,
                  let name = String(bytes: bytes[index..<(index + length)], encoding: .utf8),
                  apps.last.map({ $0.id + 1 == id }) ?? true else { throw FeatureChannelError.invalid }
            apps.append(.init(id: id, name: name, enabled: flags & 128 != 0))
            index += length
        }
        guard next == .max || (next < 256 && apps.last.map({ $0.id + 1 == next }) == true)
        else { throw FeatureChannelError.invalid }
        return .filterReply(.ok, .init(revision: revision, options: options,
                                      nextOffset: next == .max ? nil : next, apps: apps))
    }
}

public enum FeatureFilterRequest: Equatable {
    case page(revision: UInt32, offset: UInt16)
    case options(revision: UInt32, value: UInt16)
    case app(revision: UInt32, id: UInt16, enabled: Bool)

    var bytes: Data {
        func encode(_ opcode: UInt8, _ revision: UInt32, _ value: UInt16) -> Data {
            Data([opcode]) + FeatureHeader.littleEndian(revision, count: 4)
                + FeatureHeader.littleEndian(UInt32(value), count: 2)
        }
        switch self {
        case let .page(revision, offset): return encode(0, revision, offset)
        case let .options(revision, value): return encode(1, revision, value)
        case let .app(revision, id, enabled): return encode(2, revision, id) + Data([enabled ? 1 : 0])
        }
    }

    init(_ bytes: [UInt8]) throws {
        guard (7...8).contains(bytes.count) else { throw FeatureChannelError.invalid }
        let revision = FeatureHeader.readLE(bytes[1..<5])
        let value = UInt16(FeatureHeader.readLE(bytes[5..<7]))
        switch bytes[0] {
        case 0 where bytes.count == 7 && value < 256 && (revision != 0 || value == 0):
            self = .page(revision: revision, offset: value)
        case 1 where bytes.count == 7 && revision != 0 && value < 0x8000:
            self = .options(revision: revision, value: value)
        case 2 where bytes.count == 8 && revision != 0 && value < 256 && bytes[7] <= 1:
            self = .app(revision: revision, id: value, enabled: bytes[7] == 1)
        default: throw FeatureChannelError.invalid
        }
    }

    func accepts(_ page: FeatureFilterPage?) -> Bool {
        switch self {
        case let .page(revision, offset):
            guard let page, revision == 0 || page.revision == revision else { return false }
            return page.apps.first?.id == offset || (page.apps.isEmpty && offset == 0)
        case .options, .app: return page == nil
        }
    }
}
