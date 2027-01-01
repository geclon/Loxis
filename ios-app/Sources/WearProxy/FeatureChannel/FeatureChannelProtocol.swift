import Foundation

public enum FeatureChannelError: Error, Equatable {
    case invalid, expired
}

public struct FeatureMask: OptionSet, Equatable, Sendable {
    public let rawValue: UInt32
    public init(rawValue: UInt32) { self.rawValue = rawValue }

    public static let battery = Self(rawValue: 0x01)
    public static let findWatch = Self(rawValue: 0x02)
    public static let findPhone = Self(rawValue: 0x04)
    public static let notifications = Self(rawValue: 0x08)
    public static let clipboard = Self(rawValue: 0x10)
    public static let quietMode = Self(rawValue: 0x20)
    public static let workMode = Self(rawValue: 0x40)
    public static let sleepPowerSaving = Self(rawValue: 0x80)
    public static let clipboardParts = Self(rawValue: 0x100)
    public static let phoneBattery = Self(rawValue: 0x200)
    public static let notificationFilters = Self(rawValue: 0x400)
    public static let phoneBatteryState = Self(rawValue: 0x2000)
    public static let health = Self(rawValue: 0x10000)
    public static let directFileDrop = Self(rawValue: 0x20000)
    public static let fastWatchBattery = Self(rawValue: 0x8000)
    public static let all: Self = [.battery, .findWatch, .findPhone, .notifications, .clipboard, .quietMode, .workMode, .sleepPowerSaving, .clipboardParts, .phoneBattery, .notificationFilters, .phoneBatteryState, .fastWatchBattery, .health, .directFileDrop]
}

public enum FeatureStatus: UInt8, Equatable, Sendable {
    case ok = 0, invalid, busy, denied, unavailable, notFound, failed
}

public enum FeatureFrameType: UInt8, CaseIterable {
    case hello = 0x01, ready = 0x02, battery = 0x10
    case find = 0x20, findResult = 0x21, findStop = 0x22
    case notification = 0x30, notificationAck = 0x31, dismiss = 0x32, dismissAck = 0x33
    case clipboardPush = 0x40, clipboardAck = 0x41, quietState = 0x50, quietAck = 0x51
    case filterRequest = 0x34, filterReply = 0x35
    case health = 0x60, healthReply = 0x61
    case phoneBattery = 0x11
    case directFileDrop = 0x62

    public var isHandshake: Bool { self == .hello || self == .ready }

    var isFinder: Bool { self == .find || self == .findResult || self == .findStop }

    func passesTrafficGate(started: Bool = false, internetIsIdle: () -> Bool) -> Bool {
        // Small control frames are rate-limited regardless of internet traffic.
        guard !started, self == .notification || self == .clipboardPush else { return true }
        return internetIsIdle()
    }

    public var flags: UInt8 {
        switch self {
        case .ready, .findResult, .notificationAck, .dismissAck, .clipboardAck, .quietAck, .filterReply, .healthReply: return 2
        default: return 0
        }
    }

    var lengths: ClosedRange<Int> {
        switch self {
        case .hello: return 6...6
        case .ready: return 5...5
        case .battery: return 3...3
        case .health: return 1...123
        case .directFileDrop: return 1...128
        case .phoneBattery: return 1...2
        case .find, .quietAck: return 2...2
        case .filterRequest: return 7...8
        case .filterReply: return 1...128
        case .findStop: return 0...0
        case .notification: return 8...128
        case .dismiss, .quietState: return 4...4
        case .clipboardPush: return 3...128
        default: return 1...1
        }
    }

    var requestIds: ClosedRange<UInt16> {
        switch self {
        case .hello, .ready, .battery, .phoneBattery, .findStop, .directFileDrop: return 0...0
        case .quietState: return 0...UInt16.max
        default: return 1...UInt16.max
        }
    }

    var reply: Self? {
        switch self {
        case .health: return .healthReply
        case .find: return .findResult
        case .notification: return .notificationAck
        case .dismiss: return .dismissAck
        case .clipboardPush: return .clipboardAck
        case .filterRequest: return .filterReply
        case .quietState: return .quietAck
        default: return nil
        }
    }

    func allows(fromWatch: Bool, mask: FeatureMask) -> Bool {
        switch self {
        case .health, .healthReply: return mask.contains(.health)
        case .directFileDrop: return !fromWatch && mask.contains(.directFileDrop)
        case .hello: return fromWatch
        case .ready: return !fromWatch
        case .battery: return fromWatch && mask.contains(.battery)
        case .phoneBattery: return !fromWatch && mask.contains(.phoneBattery)
        case .find, .findStop: return mask.contains(fromWatch ? .findPhone : .findWatch)
        case .findResult: return mask.contains(fromWatch ? .findWatch : .findPhone)
        case .filterRequest: return !fromWatch && mask.contains(.notificationFilters)
        case .filterReply: return fromWatch && mask.contains(.notificationFilters)
        case .notification, .dismissAck: return fromWatch && mask.contains(.notifications)
        case .dismiss, .notificationAck: return !fromWatch && mask.contains(.notifications)
        case .clipboardPush, .clipboardAck: return mask.contains(.clipboard)
        case .quietState, .quietAck: return mask.contains(.quietMode)
        }
    }
}

public struct FeatureHeader: Equatable {
    public static let size = 12
    public let type: FeatureFrameType
    public let sequence: UInt32
    public let requestId: UInt16
    public let payloadLength: Int
    public var frameSize: Int { Self.size + payloadLength }

    public var bytes: Data {
        Data([1, type.rawValue, type.flags, 0]) + Self.littleEndian(sequence, count: 4)
            + Self.littleEndian(UInt32(requestId), count: 2) + Self.littleEndian(UInt32(payloadLength), count: 2)
    }

    public init(type: FeatureFrameType, sequence: UInt32 = 0, requestId: UInt16 = 0, payloadLength: Int) throws {
        guard (sequence == 0) == type.isHandshake, type.requestIds.contains(requestId),
              type.lengths.contains(payloadLength) else { throw FeatureChannelError.invalid }
        self.type = type
        self.sequence = sequence
        self.requestId = requestId
        self.payloadLength = payloadLength
    }

    public init(_ bytes: Data) throws {
        let b = Array(bytes.prefix(Self.size))
        guard b.count == Self.size, b[0] == 1, b[3] == 0,
              let type = FeatureFrameType(rawValue: b[1]), b[2] == type.flags else {
            throw FeatureChannelError.invalid
        }
        try self.init(type: type, sequence: Self.readLE(b[4..<8]), requestId: UInt16(Self.readLE(b[8..<10])),
                      payloadLength: Int(Self.readLE(b[10..<12])))
    }

    static func littleEndian(_ value: UInt32, count: Int) -> Data {
        Data((0..<count).map { UInt8(truncatingIfNeeded: value >> ($0 * 8)) })
    }

    static func readLE<C: Collection>(_ bytes: C) -> UInt32 where C.Element == UInt8 {
        bytes.enumerated().reduce(0) { $0 | (UInt32($1.element) << ($1.offset * 8)) }
    }
}

public struct FeatureFind: Equatable {
    public let mode: UInt8
    public let durationSec: UInt8

    var isValid: Bool { (1...3).contains(mode) && (1...10).contains(durationSec) }

    public init(mode: UInt8, durationSec: UInt8) {
        self.mode = mode
        self.durationSec = durationSec
    }

    var bytes: Data { Data([mode, durationSec]) }
}

public struct FeatureBattery: Equatable {
    public let level: Int?
    public let charging: UInt8
    public let externalPower: Bool?

    public init?(_ payload: Data) {
        let b = Array(payload)
        guard b.count == 3, b[0] <= 100 || b[0] == 255,
              b[1] <= 3 || b[1] == 255, b[2] <= 1 || b[2] == 255 else { return nil }
        level = b[0] == 255 ? nil : Int(b[0])
        charging = b[1]
        externalPower = b[2] == 255 ? nil : b[2] == 1
    }
}

private func decodeFeatureUTF8<Bytes: Collection>(_ bytes: Bytes) -> String? where Bytes.Element == UInt8 {
    let text = String(decoding: bytes, as: UTF8.self)
    return text.utf8.elementsEqual(bytes) ? text : nil
}

public struct FeatureNotification: Equatable {
    public let notificationId: UInt32
    public let category: UInt8
    public let source: String?
    public let summary: String?

    init(_ b: [UInt8]) throws {
        let flags = b[5]
        let sourceLength = Int(b[6])
        let summaryLength = Int(b[7])
        notificationId = FeatureHeader.readLE(b[0..<4])
        category = b[4]
        guard notificationId != 0, category <= 4, flags <= 3, sourceLength <= 24, summaryLength <= 96,
              8 + sourceLength + summaryLength == b.count,
              flags & 1 != 0 || sourceLength == 0, flags & 2 != 0 || summaryLength == 0,
              let source = decodeFeatureUTF8(b[8..<8 + sourceLength]),
              let summary = decodeFeatureUTF8(b[8 + sourceLength..<b.count]) else {
            throw FeatureChannelError.invalid
        }
        self.source = flags & 1 != 0 ? source : nil
        self.summary = flags & 2 != 0 ? summary : nil
    }
}

public struct FeatureDismiss: Equatable {
    public let notificationId: UInt32
    public init(notificationId: UInt32) { self.notificationId = notificationId }
    var bytes: Data { FeatureHeader.littleEndian(notificationId, count: 4) }
}

public struct FeatureClipboard: Equatable {
    public let text: String
    static let maxBytes = 8192
    static let partSize = 119 // 128-byte payload minus format, transfer ID, total and offset.
    struct Part: Equatable {
        let id: UInt32
        let total: Int
        let offset: Int
        let data: Data
    }
    let part: Part?

    public init(text: String) {
        self.text = text
        part = nil
    }

    init(part: Part) {
        text = ""
        self.part = part
    }

    static func parts(_ text: String, id: UInt32) throws -> [FeatureClipboard] {
        let total = text.utf8.count
        guard id != 0, (1...maxBytes).contains(total) else { throw FeatureChannelError.invalid }
        if total <= 125 { return [Self(text: text)] }
        let data = Data(text.utf8)
        return stride(from: 0, to: total, by: partSize).map { offset in
            let end = min(offset + partSize, total)
            return Self(part: Part(id: id, total: total, offset: offset, data: data.subdata(in: offset..<end)))
        }
    }

    var bytes: Data {
        if let part {
            var payload = Data([1])
            payload.append(FeatureHeader.littleEndian(part.id, count: 4))
            payload.append(FeatureHeader.littleEndian(UInt32(part.total), count: 2))
            payload.append(FeatureHeader.littleEndian(UInt32(part.offset), count: 2))
            payload.append(part.data)
            return payload
        }
        let text = Data(text.utf8)
        guard (1...125).contains(text.count) else { return Data() }
        return Data([0]) + FeatureHeader.littleEndian(UInt32(text.count), count: 2) + text
    }
}

// A partial transfer is never visible to the clipboard or retained across BLE sessions.
struct ClipboardAssembly {
    static let timeout: TimeInterval = 20
    private var id: UInt32 = 0
    private var total = 0
    private var bytes = Data()
    private var deadline: TimeInterval = 0

    mutating func append(_ value: FeatureClipboard, now: TimeInterval) throws -> String? {
        guard let part = value.part else {
            self = Self()
            guard (1...125).contains(value.text.utf8.count) else { throw FeatureChannelError.invalid }
            return value.text
        }
        if part.offset == 0 {
            self = Self()
            id = part.id
            total = part.total
        }
        guard id == part.id, total == part.total, bytes.count == part.offset,
              part.offset == 0 || now < deadline else {
            self = Self()
            throw FeatureChannelError.invalid
        }
        bytes.append(part.data)
        deadline = now + Self.timeout
        guard bytes.count == total else { return nil }
        defer { self = Self() }
        guard let text = decodeFeatureUTF8(bytes) else { throw FeatureChannelError.invalid }
        return text
    }
}

public struct FeatureQuietState: Equatable {
    public let quietEnabled: Bool
    public let focusStatus: UInt8
    public let source: UInt8
    public let applyWatchDnd: Bool
    public let shortcutTriggered: Bool
    public let workMode: Bool
    public let sleepPowerSaving: Bool

    public init(quietEnabled: Bool, focusStatus: UInt8, source: UInt8,
                applyWatchDnd: Bool = false, shortcutTriggered: Bool = false, workMode: Bool = false,
                sleepPowerSaving: Bool = false) {
        self.quietEnabled = quietEnabled
        self.focusStatus = focusStatus
        self.source = source
        self.applyWatchDnd = applyWatchDnd
        self.shortcutTriggered = shortcutTriggered
        self.workMode = workMode
        self.sleepPowerSaving = sleepPowerSaving
    }

    var bytes: Data {
        let flags: UInt8 = (applyWatchDnd ? 1 : 0) | (shortcutTriggered ? 2 : 0) | (workMode ? 4 : 0) | (sleepPowerSaving ? 8 : 0)
        return Data([quietEnabled ? 1 : 0, focusStatus, source, flags])
    }
}

public struct FeatureQuietAck: Equatable {
    public let status: FeatureStatus
    public let effectiveQuietEnabled: Bool

    public init(status: FeatureStatus, effectiveQuietEnabled: Bool) {
        self.status = status
        self.effectiveQuietEnabled = effectiveQuietEnabled
    }

    var bytes: Data { Data([status.rawValue, effectiveQuietEnabled ? 1 : 0]) }
}

public enum FeaturePayload: Equatable {
    case hello(versionsMask: UInt16, watchFeatures: FeatureMask)
    case ready(agreedFeatures: FeatureMask)
    case health(Data)
    case directFileDrop(Data)
    case battery(FeatureBattery)
    case filterRequest(FeatureFilterRequest)
    case filterReply(FeatureStatus, FeatureFilterPage?)
    case phoneBattery(Int?, Bool?)
    case find(FeatureFind)
    case findStop
    case notification(FeatureNotification)
    case dismiss(FeatureDismiss)
    case clipboardPush(FeatureClipboard)
    case quietState(FeatureQuietState)
    case quietAck(FeatureQuietAck)
    case status(FeatureStatus)
}

public struct FeatureFrame: Equatable {
    public let header: FeatureHeader
    public let payload: FeaturePayload
    public let bytes: Data

    public static func parseIncoming(_ bytes: Data) throws -> FeatureFrame {
        try FeatureFrame(bytes, incoming: true)
    }

    public init(_ bytes: Data, incoming: Bool = false) throws {
        let header = try FeatureHeader(bytes)
        guard bytes.count == header.frameSize else { throw FeatureChannelError.invalid }
        try self.init(header: header, payload: Data(bytes.dropFirst(FeatureHeader.size)), incoming: incoming)
    }

    public init(header: FeatureHeader, payload: Data, incoming: Bool = false) throws {
        guard header.payloadLength == payload.count else { throw FeatureChannelError.invalid }
        self.header = header
        self.payload = try Self.decode(header.type, Array(payload), incoming: incoming)
        self.bytes = header.bytes + payload
    }

    private static func decode(_ type: FeatureFrameType, _ b: [UInt8], incoming: Bool) throws -> FeaturePayload {
        switch type {
        case .hello:
            let versions = UInt16(FeatureHeader.readLE(b[0..<2]))
            guard versions & 1 != 0 else { throw FeatureChannelError.invalid }
            return .hello(versionsMask: versions, watchFeatures: FeatureMask(rawValue: FeatureHeader.readLE(b[2..<6])))
        case .ready:
            let agreed = FeatureMask(rawValue: FeatureHeader.readLE(b[1..<5]))
            guard b[0] == 1, !agreed.isEmpty else { throw FeatureChannelError.invalid }
            return .ready(agreedFeatures: agreed)
        case .battery:
            guard let value = FeatureBattery(Data(b)) else { throw FeatureChannelError.invalid }
            return .battery(value)
        case .phoneBattery:
            guard b[0] <= 100 || b[0] == 255 else { throw FeatureChannelError.invalid }
            let level = b[0] == 255 ? nil : Int(b[0])
            if b.count == 1 { return .phoneBattery(level, nil) }
            guard b[1] <= 2 || b[1] == 255 else { throw FeatureChannelError.invalid }
            let charging: Bool? = b[1] == 255 ? nil : (b[1] == 1 || b[1] == 2)
            return .phoneBattery(level, charging)
        case .find:
            let value = FeatureFind(mode: b[0], durationSec: b[1])
            guard incoming || value.isValid else { throw FeatureChannelError.invalid }
            return .find(value)
        case .health: return .health(Data(b))
        case .directFileDrop: return .directFileDrop(Data(b))
        case .findStop: return .findStop
        case .filterRequest: return .filterRequest(try FeatureFilterRequest(b))
        case .filterReply: return try FeatureFilterPage.decode(b)
        case .notification: return .notification(try FeatureNotification(b))
        case .dismiss:
            let id = FeatureHeader.readLE(b)
            guard id != 0 else { throw FeatureChannelError.invalid }
            return .dismiss(FeatureDismiss(notificationId: id))
        case .clipboardPush:
            if b[0] == 1 {
                guard b.count >= 10 else { throw FeatureChannelError.invalid }
                let id = FeatureHeader.readLE(b[1..<5])
                let total = Int(FeatureHeader.readLE(b[5..<7]))
                let offset = Int(FeatureHeader.readLE(b[7..<9]))
                let size = FeatureClipboard.partSize
                guard id != 0, (126...FeatureClipboard.maxBytes).contains(total),
                      offset < total, offset % size == 0, b.count == 9 + min(size, total - offset)
                else { throw FeatureChannelError.invalid }
                return .clipboardPush(FeatureClipboard(part: .init(id: id, total: total,
                    offset: offset, data: Data(b.dropFirst(9)))))
            }
            let length = Int(FeatureHeader.readLE(b[1..<3]))
            guard b[0] == 0, ((incoming ? 0 : 1)...125).contains(length), b.count == 3 + length,
                  let text = decodeFeatureUTF8(b.dropFirst(3)) else { throw FeatureChannelError.invalid }
            return .clipboardPush(FeatureClipboard(text: text))
        case .quietState:
            guard b[0] <= 1, b[1] <= 2, b[2] <= 3, b[3] <= 15 else { throw FeatureChannelError.invalid }
            return .quietState(FeatureQuietState(quietEnabled: b[0] == 1, focusStatus: b[1], source: b[2],
                applyWatchDnd: b[3] & 1 != 0, shortcutTriggered: b[3] & 2 != 0, workMode: b[3] & 4 != 0,
                sleepPowerSaving: b[3] & 8 != 0))
        case .quietAck:
            guard let status = FeatureStatus(rawValue: b[0]), b[1] <= 1 else { throw FeatureChannelError.invalid }
            return .quietAck(FeatureQuietAck(status: status, effectiveQuietEnabled: b[1] == 1))
        default:
            guard let status = FeatureStatus(rawValue: b[0]) else { throw FeatureChannelError.invalid }
            return .status(status)
        }
    }
}

public enum FeatureNegotiation {
    public static func hello(supported: FeatureMask, versions: UInt16 = 1) -> Data {
        FeatureHeader.littleEndian(UInt32(versions), count: 2) + FeatureHeader.littleEndian(supported.rawValue, count: 4)
    }

    public static func ready(for hello: Data, supported: FeatureMask) throws -> Data {
        let b = Array(hello)
        guard b.count == 6, FeatureHeader.readLE(b[0..<2]) & 1 != 0 else { throw FeatureChannelError.invalid }
        let agreed = FeatureMask(rawValue: FeatureHeader.readLE(b[2..<6])).intersection(supported).intersection(.all)
        guard !agreed.isEmpty else { throw FeatureChannelError.invalid }
        return Data([1]) + FeatureHeader.littleEndian(agreed.rawValue, count: 4)
    }

    public static func agreed(from ready: Data, offered: FeatureMask) throws -> FeatureMask {
        let b = Array(ready)
        guard b.count == 5, b[0] == 1 else { throw FeatureChannelError.invalid }
        let agreed = FeatureMask(rawValue: FeatureHeader.readLE(b[1..<5]))
        guard !agreed.isEmpty, agreed.isSubset(of: offered.intersection(.all)) else { throw FeatureChannelError.invalid }
        return agreed
    }
}

public enum FeaturePeerGuard {
    public static func matchesWatch(_ central: UUID, activeWatch: UUID?, keepAliveSubscribers: [UUID]) -> Bool {
        if let activeWatch { return activeWatch == central }
        return keepAliveSubscribers == [central]
    }

    public static func allows(_ central: UUID, encryptedSubscribers: [UUID],
                       matchesWatch: Bool, pinned: UUID?) -> Bool {
        matchesWatch && encryptedSubscribers.contains(central) && (pinned == nil || pinned == central)
    }
}

public struct FeatureReceiveSequence {
    private var next: UInt64 = 1
    public init() {}
    public func expects(_ header: FeatureHeader) -> Bool { !header.type.isHandshake && UInt64(header.sequence) == next }
    public mutating func advance() { next += 1 }
}

public struct FeatureAttempt {
    public static let timeout: TimeInterval = 6
    static let requestTimeout: TimeInterval = 5
    static let transferTimeout: TimeInterval = 6
    public private(set) var nextAttempt: TimeInterval = 0
    enum LinkLoss { case watchDisconnected, indicationsUnsubscribed }
    private var failedPeer: UUID?
    private var firstLoss: LinkLoss?

    public init() {}
    public func canStart(at now: TimeInterval, admit: () -> Bool = { true }) -> Bool { now >= nextAttempt && admit() }
    public static func retryAt(_ now: TimeInterval, before deadline: TimeInterval) -> TimeInterval {
        min(now + 0.25, deadline)
    }
    public mutating func failed(at now: TimeInterval, peerID: UUID? = nil) {
        nextAttempt = now + 30
        failedPeer = peerID
        firstLoss = nil
    }

    // A central disconnect can leave the reverse GATT connection alive,
    // and a CCCD toggle alone does not end the link. Require both callbacks.
    mutating func recordLoss(_ event: LinkLoss, peerID: UUID, at now: TimeInterval) -> Bool {
        guard failedPeer == peerID, now < nextAttempt else { return false }
        guard let firstLoss, firstLoss != event else {
            self.firstLoss = event
            return false
        }
        self = FeatureAttempt()
        return true
    }
}

public struct FeatureFragments {
    public static func value(_ frame: Data, index: Int) -> Data {
        precondition((0...7).contains(index) && index * 19 < frame.count)
        let start = index * 19
        return Data([UInt8(index)]) + frame.dropFirst(start).prefix(19)
    }

    public static func ack(index: Int) -> Data {
        precondition((0...7).contains(index))
        return Data([0xFF, UInt8(index)])
    }

    public static func acknowledges(_ value: Data, index: Int) -> Bool {
        (0...7).contains(index) && value == ack(index: index)
    }

    public private(set) var deadline: TimeInterval?
    private var bytes = Data()
    private var expected = 0
    private var index = 0

    public init() {}

    public mutating func append(_ value: Data, now: TimeInterval,
                                wideClipboard: Bool = false,
                                admit: (FeatureHeader) throws -> Void) throws -> Data? {
        if wideClipboard, index == 0, value.first == 0, (21...141).contains(value.count) {
            let frame = Data(value.dropFirst())
            let header = try FeatureHeader(frame)
            guard header.type == .clipboardPush, header.frameSize == frame.count else {
                throw FeatureChannelError.invalid
            }
            try admit(header)
            return frame
        }
        guard (2...20).contains(value.count), index <= 7, value.first == UInt8(index) else {
            throw FeatureChannelError.invalid
        }
        if index == 0 {
            let header = try FeatureHeader(Data(value.dropFirst()))
            guard value.count == 1 + min(19, header.frameSize) else { throw FeatureChannelError.invalid }
            try admit(header)
            expected = header.frameSize
            deadline = now + FeatureAttempt.transferTimeout
        }
        guard let deadline, now < deadline else { throw FeatureChannelError.expired }
        guard value.count == 1 + min(19, expected - bytes.count) else { throw FeatureChannelError.invalid }
        bytes.append(contentsOf: value.dropFirst())
        index += 1
        guard bytes.count == expected else { return nil }
        let frame = bytes
        self = Self()
        return frame
    }
}

struct FeatureBucket {
    let capacity: Double
    let rate: Double
    private var tokens: Double
    private var updated: TimeInterval?

    init(_ capacity: Double, _ rate: Double) {
        self.capacity = capacity
        self.rate = rate
        tokens = capacity
    }

    mutating func take(_ amount: Int, now: TimeInterval) -> Bool {
        if let updated {
            tokens = min(capacity, tokens + max(0, now - updated) * rate)
        }
        updated = now
        guard tokens + 1e-9 >= Double(amount) else { return false }
        tokens = max(0, tokens - Double(amount))
        return true
    }
}

public struct FeatureLimits {
    private var overallFrames = FeatureBucket(8, 6)
    private var overallBytes = FeatureBucket(768, 512)
    private var handshakeFrames = FeatureBucket(4, 1)
    private var handshakeBytes = FeatureBucket(256, 64)
    private var batteryFrames = FeatureBucket(1, 1.0 / 30)
    private var batteryBytes = FeatureBucket(15, 15.0 / 30)
    private var operations = FeatureBucket(1, 8)
    private var valueBytes = FeatureBucket(20, 160)

    public init() {}

    public mutating func resetBattery(fast: Bool = false) {
        let interval: Double = fast ? 3 : 30
        batteryFrames = FeatureBucket(1, 1.0 / interval)
        batteryBytes = FeatureBucket(15, 15.0 / interval)
    }

    public mutating func frame(_ header: FeatureHeader, now: TimeInterval) -> Bool {
        var next = self
        guard next.overallFrames.take(1, now: now), next.overallBytes.take(header.frameSize, now: now) else {
            return false
        }
        if header.type == .battery {
            guard next.batteryFrames.take(1, now: now), next.batteryBytes.take(header.frameSize, now: now) else {
                return false
            }
        } else if header.type.isHandshake {
            guard next.handshakeFrames.take(1, now: now), next.handshakeBytes.take(header.frameSize, now: now) else {
                return false
            }
        }
        self = next
        return true
    }

    public mutating func att(_ count: Int, now: TimeInterval, wideClipboard: Bool = false) -> Bool {
        var next = self
        // The frame bucket charges all bytes. A wide write still costs one ATT operation.
        let cost = wideClipboard ? min(count, 20) : count
        guard next.operations.take(1, now: now), next.valueBytes.take(cost, now: now) else { return false }
        self = next
        return true
    }
}

struct FeatureSendCursor {
    private(set) var index = 0

    mutating func advance(frameSize: Int) -> Bool {
        index += 1
        return index * 19 >= frameSize
    }

    mutating func acknowledge(_ value: Data, frameSize: Int, wide: Bool = false) throws -> Bool {
        guard FeatureFragments.acknowledges(value, index: index) else { throw FeatureChannelError.invalid }
        return wide || advance(frameSize: frameSize)
    }
}

struct FeatureTxQueue<T> {
    private(set) var items: [T] = []
    private var priorityCount = 0
    var first: T? { items.first }
    var count: Int { items.count }

    func hasRoom(inFlight: Bool, reserved: Int = 0) -> Bool {
        count + (inFlight ? 1 : 0) + reserved < 8
    }

    mutating func offer(_ item: T, priority: Bool = false, inFlight: Bool = false, reserved: Int = 0) -> Bool {
        guard hasRoom(inFlight: inFlight, reserved: reserved) else { return false }
        if priority {
            items.insert(item, at: priorityCount)
            priorityCount += 1
        } else {
            items.append(item)
        }
        return true
    }

    mutating func removeFirst() {
        remove(at: 0)
    }

    @discardableResult
    mutating func remove(at index: Int) -> T {
        if index < priorityCount { priorityCount -= 1 }
        return items.remove(at: index)
    }

    mutating func removeAll(where shouldRemove: (T) -> Bool) -> [T] {
        var removed: [T] = []
        var remainingPriority = priorityCount
        for index in items.indices.reversed() where shouldRemove(items[index]) {
            removed.append(items.remove(at: index))
            if index < priorityCount { remainingPriority -= 1 }
        }
        priorityCount = remainingPriority
        return removed.reversed()
    }

    mutating func clear() {
        items.removeAll()
        priorityCount = 0
    }
}

struct FeatureRequests<T> {
    private struct Pending {
        let reply: FeatureFrameType
        let completion: T
        var deadline: TimeInterval?
    }

    private var pending: [UInt16: Pending] = [:]
    private var next: UInt16 = 1
    var deadline: TimeInterval? { pending.values.compactMap(\.deadline).min() }

    mutating func reserve(reply: FeatureFrameType, completion: T) -> UInt16? {
        for _ in 0..<UInt16.max {
            let id = next
            next = next == UInt16.max ? 1 : next + 1
            if pending[id] == nil {
                pending[id] = Pending(reply: reply, completion: completion)
                return id
            }
        }
        return nil
    }

    mutating func sent(_ id: UInt16, now: TimeInterval) {
        pending[id]?.deadline = now + FeatureAttempt.requestTimeout
    }

    mutating func remove(_ id: UInt16) -> T? { pending.removeValue(forKey: id)?.completion }

    mutating func match(_ id: UInt16, reply: FeatureFrameType) -> T? {
        guard pending[id]?.reply == reply, pending[id]?.deadline != nil else { return nil }
        return remove(id)
    }

    mutating func expire(_ now: TimeInterval) -> [T] {
        let ids = pending.compactMap { id, request in request.deadline.map { now >= $0 } == true ? id : nil }
        return ids.compactMap { remove($0) }
    }

    mutating func clear() -> [T] {
        let completions = pending.values.map(\.completion)
        pending.removeAll()
        next = 1
        return completions
    }
}
