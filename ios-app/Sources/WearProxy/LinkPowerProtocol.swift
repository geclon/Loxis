import Foundation

public enum LinkPowerFrameType: UInt8, Sendable {
    case hello = 1, caps, intent, ack, obs, wake
}

public enum LinkPowerGear: UInt8, Sendable {
    case activeBurst = 0, interactiveBalanced, dozeSleep

    internal var logName: String {
        switch self {
        case .activeBurst: return "activeBurst"
        case .interactiveBalanced: return "interactiveBalanced"
        case .dozeSleep: return "dozeSleep"
        }
    }
}

public enum LinkPowerReason: UInt8, Sendable {
    case `init` = 0, screenOn, screenOff, dozeIdle, v1Traffic, ancs, amsMedia
    case classicRfcomm, call, userAction, idleTimeout, recoveryFallback, rollback

    internal var logName: String {
        switch self {
        case .`init`: return "init"
        case .screenOn: return "screenOn"
        case .screenOff: return "screenOff"
        case .dozeIdle: return "dozeIdle"
        case .v1Traffic: return "v1Traffic"
        case .ancs: return "ancs"
        case .amsMedia: return "amsMedia"
        case .classicRfcomm: return "classicRfcomm"
        case .call: return "call"
        case .userAction: return "userAction"
        case .idleTimeout: return "idleTimeout"
        case .recoveryFallback: return "recoveryFallback"
        case .rollback: return "rollback"
        }
    }
}

public enum LinkPowerAckResult: UInt8, Sendable {
    case accepted = 0, rejectedEpoch, rejectedUnsupported, busy

    internal var logName: String {
        switch self {
        case .accepted: return "accepted"
        case .rejectedEpoch: return "rejectedEpoch"
        case .rejectedUnsupported: return "rejectedUnsupported"
        case .busy: return "busy"
        }
    }
}

public enum LinkPowerObsSource: UInt8, Sendable {
    case unknown = 0, onConnectionUpdated, rtt
}

public struct LinkPowerFlags: OptionSet, Sendable {
    public let rawValue: UInt8

    public init(rawValue: UInt8) { self.rawValue = rawValue }

    public static let adaptiveControlV1 = Self(rawValue: 0x01)
    public static let rawObservation = Self(rawValue: 0x02)
    public static let adaptiveBalanced = Self(rawValue: 0x04)
    public static let adaptiveSleep = Self(rawValue: 0x08)
    public static let sleepHighLatency = Self(rawValue: 0x10)
    // One-shot HELLO query / CAPS reply, independent of negotiated power modes.
    static let featureReprobe = Self(rawValue: 0x20)
}

public struct LinkPowerFrame: Equatable, Sendable {
    public struct Observation: Equatable, Sendable {
        public let source: LinkPowerObsSource
        public let status: UInt8
        public let intervalUnits: UInt16
        public let peripheralLatency: UInt16
        public let timeoutUnits: UInt16

        public init(source: LinkPowerObsSource, status: UInt8, intervalUnits: UInt16,
                    peripheralLatency: UInt16, timeoutUnits: UInt16) {
            self.source = source
            self.status = status
            self.intervalUnits = intervalUnits
            self.peripheralLatency = peripheralLatency
            self.timeoutUnits = timeoutUnits
        }
    }

    public enum Payload: Equatable, Sendable {
        case hello(LinkPowerFlags)
        case caps(LinkPowerFlags)
        case intent(LinkPowerReason)
        case ack(ackedType: LinkPowerFrameType, result: LinkPowerAckResult)
        case obs(Observation)
        case wake(LinkPowerReason)
    }

    public var type: LinkPowerFrameType {
        switch payload {
        case .hello: return .hello
        case .caps: return .caps
        case .intent: return .intent
        case .ack: return .ack
        case .obs: return .obs
        case .wake: return .wake
        }
    }

    public let gear: LinkPowerGear
    public let epoch: UInt32
    public let seq: UInt16
    public let payload: Payload

    public init(gear: LinkPowerGear, epoch: UInt32, seq: UInt16, payload: Payload) {
        if case .wake = payload {
            self.gear = .activeBurst
        } else {
            self.gear = gear
        }
        self.epoch = epoch
        self.seq = seq
        self.payload = payload
    }

    public func encode() -> Data {
        var bytes = Data([0xD7, 1, type.rawValue, gear.rawValue])
        func appendLE<T: FixedWidthInteger>(_ value: T) {
            withUnsafeBytes(of: value.littleEndian) { bytes.append(contentsOf: $0) }
        }
        appendLE(epoch)
        appendLE(seq)
        switch payload {
        case .hello(let flags), .caps(let flags):
            bytes.append(flags.rawValue)
        case .intent(let reason), .wake(let reason):
            bytes.append(reason.rawValue)
        case .ack(let type, let result):
            bytes.append(contentsOf: [type.rawValue, result.rawValue])
        case .obs(let observation):
            bytes.append(contentsOf: [observation.source.rawValue, observation.status])
            appendLE(observation.intervalUnits)
            appendLE(observation.peripheralLatency)
            appendLE(observation.timeoutUnits)
        }
        return bytes
    }

    public static func decode(data: Data) -> Self? {
        guard LinkPowerProtocol.isBinaryFrame(data: data), data.count <= 18 else { return nil }
        let bytes = Array(data)
        guard bytes[1] == 1, let type = LinkPowerFrameType(rawValue: bytes[2]),
              let gear = LinkPowerGear(rawValue: bytes[3]) else { return nil }

        func readUInt16(_ index: Int) -> UInt16 {
            UInt16(bytes[index]) | UInt16(bytes[index + 1]) << 8
        }
        let epoch = UInt32(readUInt16(4)) | UInt32(readUInt16(6)) << 16
        guard epoch != 0 else { return nil }

        let payload: Payload
        switch type {
        case .hello, .caps:
            guard bytes.count == 11 else { return nil }
            let flags = LinkPowerFlags(rawValue: bytes[10])
            payload = type == .hello ? .hello(flags) : .caps(flags)
        case .intent, .wake:
            guard bytes.count == 11, let reason = LinkPowerReason(rawValue: bytes[10]),
                  type != .wake || gear == .activeBurst else { return nil }
            payload = type == .intent ? .intent(reason) : .wake(reason)
        case .ack:
            guard bytes.count == 12, let ackedType = LinkPowerFrameType(rawValue: bytes[10]),
                  let result = LinkPowerAckResult(rawValue: bytes[11]) else { return nil }
            payload = .ack(ackedType: ackedType, result: result)
        case .obs:
            guard bytes.count == 18, let source = LinkPowerObsSource(rawValue: bytes[10]) else { return nil }
            payload = .obs(Observation(source: source, status: bytes[11], intervalUnits: readUInt16(12),
                                       peripheralLatency: readUInt16(14), timeoutUnits: readUInt16(16)))
        }
        return Self(gear: gear, epoch: epoch, seq: readUInt16(8), payload: payload)
    }
}

public enum LinkPowerProtocol {
    public static func isBinaryFrame(data: Data) -> Bool {
        data.count >= 10 && data.first == 0xD7
    }

    public static func negotiateCapabilities(peerFlags: LinkPowerFlags, sleepHighLatencyEnabled: Bool) -> LinkPowerFlags {
        var supported: LinkPowerFlags = [.adaptiveControlV1, .rawObservation, .adaptiveBalanced, .adaptiveSleep]
        if sleepHighLatencyEnabled { supported.insert(.sleepHighLatency) }
        return supported.intersection(peerFlags)
    }
}

public struct BleObservationMetrics: Equatable, Sendable {
    public let intervalMs: Int
    public let latency: Int?
    public let effectiveIntervalMs: Int?

    public init(intervalMs: Int, latency: Int?, effectiveIntervalMs: Int?) {
        self.intervalMs = intervalMs
        self.latency = latency
        self.effectiveIntervalMs = effectiveIntervalMs
    }
}

public enum BleTelemetryFormatter {
    public static func metrics(from observation: LinkPowerFrame.Observation?) -> BleObservationMetrics? {
        guard let observation, observation.status == 0, observation.intervalUnits > 0 else {
            return nil
        }
        let exactMs = Double(observation.intervalUnits) * 1.25
        let ms = Int(exactMs)
        let lat: Int? = observation.peripheralLatency == 0xFFFF ? nil : Int(observation.peripheralLatency)
        let effectiveMs = lat.map { Int((exactMs * Double($0 + 1)).rounded()) }
        return BleObservationMetrics(intervalMs: ms, latency: lat, effectiveIntervalMs: effectiveMs)
    }

    public static func formatBadge(intervalMs: Int, latency: Int?, effectiveIntervalMs: Int?) -> String {
        if let latency {
            if latency > 0 {
                let effective = effectiveIntervalMs ?? intervalMs * (latency + 1)
                return LoxisL10n.tr("ble.badge.interval_latency_effective", intervalMs, latency, effective)
            }
            return LoxisL10n.tr("ble.badge.interval_l0", intervalMs)
        }
        return LoxisL10n.tr("ble.badge.interval", intervalMs)
    }

    public static func formatDetail(intervalMs: Int?, latency: Int?, effectiveIntervalMs: Int?) -> String {
        guard let intervalMs else { return "—" }
        if let latency {
            let effective = effectiveIntervalMs ?? intervalMs * (latency + 1)
            return LoxisL10n.tr("ble.detail.interval_latency_effective", intervalMs, latency, effective)
        }
        return LoxisL10n.tr("ble.detail.interval", intervalMs)
    }
}
