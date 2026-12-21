import Foundation

/// The Watch looks up replies by remote endpoint and delivers them to the
/// original local socket. Keep the Watch-first order in BOTH directions.
public struct SysProxyUdpSource: Hashable {
    public let ipv4: Data
    public let port: UInt16
    public let uid: UInt16

    public init(ipv4: Data, port: UInt16, uid: UInt16) {
        self.ipv4 = ipv4
        self.port = port
        self.uid = uid
    }
}

/// Confirmed Native Wear OS SysProxy V1 protocol packet (`version=1, expect_header=0`).
/// Integers are big-endian except the native little-endian UID in 0x0E.
public enum GW7V1Packet: Equatable {
    case handshake, handshakeAck, handshakeDone
    // Watch diagnostic requests share this stream with application traffic.
    case pull(id: UInt32, size: UInt32)
    case push(id: UInt32, size: UInt32)
    case pushData(id: UInt32, payload: Data)
    case ping(timestamp: UInt32)
    case udpV15(source: SysProxyUdpSource, remoteIpv4: Data, remotePort: UInt16, payload: Data)
    /// `0x0B` (`ACTIVE_NETWORK_STATE`, 6B): `[0x0B][networkId: 4B BE][isMetered: 1B]`
    case activeNetworkState(networkId: UInt32, isMetered: Bool)
    /// `0x01` (`TCP_CONNECT`, 13B): `[0x01][streamId: 4B BE][dstIpv4: 4B][dstPort: 2B BE][uid: 2B BE]`
    case tcpConnect(streamId: UInt32, dstIpv4: Data, dstPort: UInt16, uid: UInt16)
    /// `0x02` (`CLOSE`, 5B): `[0x02][streamId: 4B BE]`
    case close(streamId: UInt32)
    /// `0x03` (`TCP_DATA`, 7B + N): `[0x03][streamId: 4B BE][payloadLen: 2B BE][payload]`
    case tcpData(streamId: UInt32, payload: Data)
    /// `0x04` (`UDP_DATAGRAM`, 9B + N, NO streamId): `[0x04][remoteIpv4: 4B][remotePort: 2B BE][payloadLen: 2B BE][payload]`
    case udpDatagram(remoteIpv4: Data, remotePort: UInt16, payload: Data)
    /// `0x06` (`ACK`, 5B): `[0x06][streamId: 4B BE]`
    case ack(streamId: UInt32)
    /// `0x0A` (`UID_APP_NAME`, 5B + N): `[0x0A][uid: 2B BE][nameLen: 2B BE][UTF-8 appName]`
    case uidAppName(uid: UInt16, appName: String)

    /// Formats a 4-byte IPv4 buffer into dotted-quad notation.
    public static func formatIPv4(_ data: Data) -> String {
        guard data.count == 4 else { return "0.0.0.0" }
        let start = data.startIndex
        return "\(data[start]).\(data[start + 1]).\(data[start + 2]).\(data[start + 3])"
    }

    /// Destination IPv4 address string for `tcpConnect` or `udpDatagram` packets.
    public var dstIpString: String? {
        switch self {
        case .tcpConnect(_, let dstIpv4, _, _):
            return Self.formatIPv4(dstIpv4)
        case .udpDatagram(let remoteIpv4, _, _), .udpV15(_, let remoteIpv4, _, _):
            return Self.formatIPv4(remoteIpv4)
        default:
            return nil
        }
    }

    /// Remote IPv4 address string for `udpDatagram` or `tcpConnect` packets.
    public var remoteIpString: String? {
        switch self {
        case .udpDatagram(let remoteIpv4, _, _), .udpV15(_, let remoteIpv4, _, _):
            return Self.formatIPv4(remoteIpv4)
        case .tcpConnect(_, let dstIpv4, _, _):
            return Self.formatIPv4(dstIpv4)
        default:
            return nil
        }
    }
}

/// Opcode table for the confirmed Wear OS native SysProxy V1 protocol.
public struct SysProxyV1Opcodes: Equatable {
    public var tcpConnect: UInt8
    public var close: UInt8
    public var tcpData: UInt8
    public var udpDatagram: UInt8
    public var ack: UInt8
    public var uidAppName: UInt8
    public var activeNetworkState: UInt8

    public init(
        tcpConnect: UInt8 = 0x01,
        close: UInt8 = 0x02,
        tcpData: UInt8 = 0x03,
        udpDatagram: UInt8 = 0x04,
        ack: UInt8 = 0x06,
        uidAppName: UInt8 = 0x0A,
        activeNetworkState: UInt8 = 0x0B
    ) {
        self.tcpConnect = tcpConnect
        self.close = close
        self.tcpData = tcpData
        self.udpDatagram = udpDatagram
        self.ack = ack
        self.uidAppName = uidAppName
        self.activeNetworkState = activeNetworkState
    }

    public static let gw7Native = SysProxyV1Opcodes()
    public static let `default` = gw7Native
}

/// Supported message framing formats for SysProxy V1 streams.
public enum SysProxyV1FramingMode: Equatable {
    /// Confirmed Native Wear OS V1 variable-header big-endian protocol (`version=1, expect_header=0`).
    case gw7NativeV1
}

// MARK: - SysProxy V1 Stream Reader

/// Streaming codec for Wear OS SysProxy V1 and V1.5 (native version 5).
/// Handles arbitrary split/concatenated L2CAP chunks and resynchronizes 1 byte at a time on unknown opcodes.
public final class SysProxyV1StreamReader {
    public enum Version: Equatable { case v1, v15 }
    public private(set) var detectedVersion: Version?
    /// A transport connection alone is not evidence of a negotiated protocol.
    var isProtocolReady: Bool { detectedVersion != nil && !waitingForDone }
    public var verboseDiagnostics = false
    private var diagnosticBudget = 3
    private var waitingForDone = false
    private var rxBuffer = Data()
    private var rxReadOffset: Int = 0
    public var framingMode: SysProxyV1FramingMode
    public var opcodes: SysProxyV1Opcodes
    public var maxPacketSize: Int
    private let onLog: ((String) -> Void)?

    public init(
        framingMode: SysProxyV1FramingMode = .gw7NativeV1,
        opcodes: SysProxyV1Opcodes = .gw7Native,
        maxPacketSize: Int = 65535,
        onLog: ((String) -> Void)? = nil
    ) {
        self.framingMode = framingMode
        self.opcodes = opcodes
        self.maxPacketSize = maxPacketSize
        self.onLog = onLog
    }

    /// Resets the internal receive buffer.
    public func reset() {
        detectedVersion = nil
        waitingForDone = false
        diagnosticBudget = 3
        rxBuffer = Data()
        rxReadOffset = 0
    }

    /// Appends incoming bytes from the L2CAP channel and returns all fully parsed packets.
    public func append(_ chunk: Data) -> [GW7V1Packet] {
        guard !chunk.isEmpty else { return [] }
        rxBuffer.append(chunk)
        var packets = [GW7V1Packet]()

        while rxReadOffset < rxBuffer.count {
            let available = rxBuffer.count - rxReadOffset
            let start = rxBuffer.startIndex + rxReadOffset
            let opcode = rxBuffer[start]

            // Wear OS 7 sysproxy sends a 7-byte hello. Negotiate only at stream start.
            if detectedVersion == nil {
                if opcode == 0x10 && opcodes == .gw7Native {
                    guard available >= 7 else { return packets }
                    if readUInt32BE(at: start + 1) == 5 && readUInt16BE(at: start + 5) == 0 {
                        detectedVersion = .v15
                        waitingForDone = true
                        consume(7)
                        packets.append(.handshake)
                        continue
                    }
                }
            }

            switch opcode {
            case 0x12 where detectedVersion == .v15 && waitingForDone:
                guard available >= 7 else { return packets }
                let length = Int(readUInt16BE(at: start + 5))
                guard available >= 7 + length else { return packets }
                if readUInt32BE(at: start + 1) == 5 && !isLengthExceeded(length) {
                    waitingForDone = false
                    packets.append(.handshakeDone)
                } else {
                    logUnknown(at: start, count: available)
                }
                consume(7 + length)

            case 0x08 where detectedVersion == .v15, 0x0C where detectedVersion == .v15:
                guard available >= 9 else { return packets }
                let id = readUInt32BE(at: start + 1)
                let size = readUInt32BE(at: start + 5)
                packets.append(opcode == 8 ? .pull(id: id, size: size) : .push(id: id, size: size))
                consume(9)

            case 0x0D where detectedVersion == .v15:
                guard available >= 7 else { return packets }
                let length = Int(readUInt16BE(at: start + 5))
                guard available >= 7 + length else { return packets }
                if !isLengthExceeded(length) {
                    packets.append(.pushData(id: readUInt32BE(at: start + 1),
                                             payload: Data(rxBuffer[(start + 7)..<(start + 7 + length)])))
                }
                consume(7 + length)

            case 0x05 where detectedVersion == .v15:
                guard available >= 5 else { return packets }
                packets.append(.ping(timestamp: readUInt32BE(at: start + 1)))
                consume(5)

            case 0x0E where detectedVersion == .v15:
                guard available >= 17 else { return packets }
                let length = Int(readUInt16BE(at: start + 15))
                guard available >= 17 + length else { return packets }
                if isLengthExceeded(length) {
                    logUnknown(at: start, count: available)
                    consume(17 + length)
                    continue
                }
                let source = SysProxyUdpSource(
                    ipv4: Data(rxBuffer[(start + 1)..<(start + 5)]),
                    port: readUInt16BE(at: start + 5),
                    uid: readUInt16BE(at: start + 13).byteSwapped
                )
                packets.append(.udpV15(
                    source: source,
                    remoteIpv4: Data(rxBuffer[(start + 7)..<(start + 11)]),
                    remotePort: readUInt16BE(at: start + 11),
                    payload: Data(rxBuffer[(start + 17)..<(start + 17 + length)])
                ))
                consume(17 + length)

            case opcodes.tcpConnect:
                // [0x01][streamId: 4B BE][dstIpv4: 4B][dstPort: 2B BE][uid: 2B BE] -> 13B
                guard available >= 13 else { return packets }
                let streamId = readUInt32BE(at: start + 1)
                let dstIpv4 = Data(rxBuffer[(start + 5)..<(start + 9)])
                let dstPort = readUInt16BE(at: start + 9)
                let uid = readUInt16BE(at: start + 11)
                consume(13)
                packets.append(.tcpConnect(streamId: streamId, dstIpv4: dstIpv4, dstPort: dstPort, uid: uid))

            case opcodes.close:
                // [0x02][streamId: 4B BE] -> 5B
                guard available >= 5 else { return packets }
                let streamId = readUInt32BE(at: start + 1)
                consume(5)
                packets.append(.close(streamId: streamId))

            case opcodes.tcpData:
                // [0x03][streamId: 4B BE][payloadLen: 2B BE][payload] -> 7B + N
                guard available >= 7 else { return packets }
                let streamId = readUInt32BE(at: start + 1)
                let payloadLen = Int(readUInt16BE(at: start + 5))
                if isLengthExceeded(payloadLen) {
                    onLog?("⚠️ [SysProxy V1] Invalid TCP_DATA length (\(payloadLen)B > \(maxPacketSize)B) — skipping one byte to resync")
                    consume(1)
                    continue
                }
                let totalLen = 7 + payloadLen
                guard available >= totalLen else { return packets }
                let payload = payloadLen > 0 ? Data(rxBuffer[(start + 7)..<(start + totalLen)]) : Data()
                consume(totalLen)
                packets.append(.tcpData(streamId: streamId, payload: payload))

            case opcodes.udpDatagram:
                // [0x04][remoteIpv4: 4B][remotePort: 2B BE][payloadLen: 2B BE][payload] -> 9B + N (NO streamId)
                guard available >= 9 else { return packets }
                let remoteIpv4 = Data(rxBuffer[(start + 1)..<(start + 5)])
                let remotePort = readUInt16BE(at: start + 5)
                let payloadLen = Int(readUInt16BE(at: start + 7))
                if isLengthExceeded(payloadLen) {
                    onLog?("⚠️ [SysProxy V1] Invalid UDP_DATAGRAM length (\(payloadLen)B > \(maxPacketSize)B) — skipping one byte to resync")
                    consume(1)
                    continue
                }
                let totalLen = 9 + payloadLen
                guard available >= totalLen else { return packets }
                let payload = payloadLen > 0 ? Data(rxBuffer[(start + 9)..<(start + totalLen)]) : Data()
                consume(totalLen)
                packets.append(.udpDatagram(remoteIpv4: remoteIpv4, remotePort: remotePort, payload: payload))

            case opcodes.ack:
                // [0x06][streamId: 4B BE] -> 5B
                guard available >= 5 else { return packets }
                let streamId = readUInt32BE(at: start + 1)
                consume(5)
                packets.append(.ack(streamId: streamId))

            case opcodes.uidAppName:
                // [0x0A][uid: 2B BE][nameLen: 2B BE][UTF-8 appName] -> 5B + N
                guard available >= 5 else { return packets }
                let uid = readUInt16BE(at: start + 1)
                let nameLen = Int(readUInt16BE(at: start + 3))
                if isLengthExceeded(nameLen) {
                    onLog?("⚠️ [SysProxy V1] Invalid UID_APP_NAME length (\(nameLen)B > \(maxPacketSize)B) — skipping one byte to resync")
                    consume(1)
                    continue
                }
                let totalLen = 5 + nameLen
                guard available >= totalLen else { return packets }
                let nameData = nameLen > 0 ? Data(rxBuffer[(start + 5)..<(start + totalLen)]) : Data()
                let appName = String(data: nameData, encoding: .utf8) ?? ""
                consume(totalLen)
                packets.append(.uidAppName(uid: uid, appName: appName))

            case opcodes.activeNetworkState:
                // [0x0B][networkId: 4B BE][isMetered: 1B] -> 6B
                guard available >= 6 else { return packets }
                let networkId = readUInt32BE(at: start + 1)
                let isMetered = rxBuffer[start + 5] != 0
                consume(6)
                packets.append(.activeNetworkState(networkId: networkId, isMetered: isMetered))

            default:
                logUnknown(at: start, count: available)
                consume(1)
                continue
            }
            // Only a fully decoded legacy frame is evidence for V1. A partial
            // header stays buffered; never scan inside a pending frame's payload.
            if detectedVersion == nil { detectedVersion = .v1 }
        }

        return packets
    }

    private func logUnknown(at index: Int, count: Int) {
        var message = "SysProxy unknown frame " + String(format: "0x%02X", rxBuffer[index])
        if verboseDiagnostics && diagnosticBudget > 0 {
            diagnosticBudget -= 1
            let prefix = rxBuffer[index..<(index + min(count, 128))]
            message += " (\(count) buffered): " + prefix.map { String(format: "%02X", $0) }.joined(separator: " ")
        }
        onLog?(message)
    }

    /// The Watch has separate failure opcodes. The original datagram follows
    /// the endpoint(s) and the length. There is no UID in 0x0F.
    func udpFailure(source: SysProxyUdpSource?, remoteIpv4: Data, remotePort: UInt16, payload: Data) -> Data {
        var data = Data([source == nil ? 0x07 : 0x0F])
        if let source {
            appendIPv4(source.ipv4, to: &data)
            appendUInt16BE(source.port, to: &data)
        }
        appendIPv4(remoteIpv4, to: &data)
        appendUInt16BE(remotePort, to: &data)
        let bounded = payload.prefix(Int(UInt16.max))
        appendUInt16BE(UInt16(bounded.count), to: &data)
        data.append(bounded)
        return data
    }

    public func encode(_ packet: GW7V1Packet) -> Data {
        switch packet {
        case .handshake: return Data([0x10, 0, 0, 0, 5, 0, 0])
        case .handshakeAck: return Data([0x11, 0, 0, 0, 5, 0, 0])
        case .handshakeDone: return Data([0x12, 0, 0, 0, 5, 0, 0])
        case .pull(let id, let size), .push(let id, let size):
            var data = Data()
            if case .pull = packet { data.append(0x08) } else { data.append(0x0C) }
            appendUInt32BE(id, to: &data)
            appendUInt32BE(size, to: &data)
            return data
        case .pushData(let id, let payload):
            return encodeLengthFrame(opcode: 0x0D, streamId: id, payload: payload)
        case .ping(let timestamp):
            var data = Data([0x05])
            appendUInt32BE(timestamp, to: &data)
            return data
        case .udpV15(let source, let remoteIpv4, let remotePort, let payload):
            let bounded = payload.prefix(Int(UInt16.max))
            var data = Data(capacity: 17 + bounded.count)
            data.append(0x0E)
            appendIPv4(source.ipv4, to: &data)
            appendUInt16BE(source.port, to: &data)
            appendIPv4(remoteIpv4, to: &data)
            appendUInt16BE(remotePort, to: &data)
            appendUInt16BE(source.uid.byteSwapped, to: &data)
            appendUInt16BE(UInt16(bounded.count), to: &data)
            data.append(bounded)
            return data

        case .activeNetworkState(let networkId, let isMetered):
            var data = Data(capacity: 6)
            data.append(opcodes.activeNetworkState)
            appendUInt32BE(networkId, to: &data)
            data.append(isMetered ? 0x01 : 0x00)
            return data

        case .tcpConnect(let streamId, let dstIpv4, let dstPort, let uid):
            var data = Data(capacity: 13)
            data.append(opcodes.tcpConnect)
            appendUInt32BE(streamId, to: &data)
            appendIPv4(dstIpv4, to: &data)
            appendUInt16BE(dstPort, to: &data)
            appendUInt16BE(uid, to: &data)
            return data

        case .close(let streamId):
            var data = Data(capacity: 5)
            data.append(opcodes.close)
            appendUInt32BE(streamId, to: &data)
            return data

        case .tcpData(let streamId, let payload):
            return encodeTcpData(streamId: streamId, payload: payload)

        case .udpDatagram(let remoteIpv4, let remotePort, let payload):
            let bounded = payload.count > 65535 ? payload.prefix(65535) : payload
            var data = Data(capacity: 9 + bounded.count)
            data.append(opcodes.udpDatagram)
            appendIPv4(remoteIpv4, to: &data)
            appendUInt16BE(remotePort, to: &data)
            appendUInt16BE(UInt16(bounded.count), to: &data)
            data.append(bounded)
            return data

        case .ack(let streamId):
            var data = Data(capacity: 5)
            data.append(opcodes.ack)
            appendUInt32BE(streamId, to: &data)
            return data

        case .uidAppName(let uid, let appName):
            let nameData = Data(appName.utf8)
            let bounded = nameData.count > 65535 ? nameData.prefix(65535) : nameData
            var data = Data(capacity: 5 + bounded.count)
            data.append(opcodes.uidAppName)
            appendUInt16BE(uid, to: &data)
            appendUInt16BE(UInt16(bounded.count), to: &data)
            data.append(bounded)
            return data
        }
    }

    static let tcpDataHeaderBytes = 7

    /// Encodes a `0x03 TCP_DATA` frame directly from a `Data.SubSequence` in a single allocation.
    public func encodeTcpData(streamId: UInt32, payload: Data.SubSequence) -> Data {
        encodeLengthFrame(opcode: opcodes.tcpData, streamId: streamId, payload: payload)
    }

    // Diagnostic only. Never allocate an arbitrary peer-supplied UInt32.
    func pullResponse(id: UInt32, size: UInt32) -> Data? {
        guard size > 0, size <= min(maxPacketSize, 65534) else { return nil }
        return encodeLengthFrame(opcode: 0x09, streamId: id, payload: Data(repeating: 0x61, count: Int(size)))
    }

    private func encodeLengthFrame(opcode: UInt8, streamId: UInt32, payload: Data.SubSequence) -> Data {
        let boundedCount = min(payload.count, 65535)
        let bounded = payload.prefix(boundedCount)
        var data = Data(capacity: Self.tcpDataHeaderBytes + boundedCount)
        data.append(opcode)
        appendUInt32BE(streamId, to: &data)
        appendUInt16BE(UInt16(boundedCount), to: &data)
        data.append(bounded)
        return data
    }

    private func isLengthExceeded(_ length: Int) -> Bool {
        maxPacketSize < Int(UInt16.max) && length > maxPacketSize
    }

    private func readUInt16BE(at index: Int) -> UInt16 {
        (UInt16(rxBuffer[index]) << 8) | UInt16(rxBuffer[index + 1])
    }

    private func readUInt32BE(at index: Int) -> UInt32 {
        (UInt32(rxBuffer[index]) << 24) |
        (UInt32(rxBuffer[index + 1]) << 16) |
        (UInt32(rxBuffer[index + 2]) << 8) |
        UInt32(rxBuffer[index + 3])
    }

    private func consume(_ count: Int) {
        rxReadOffset += count
        if rxReadOffset >= rxBuffer.count {
            rxBuffer.removeAll(keepingCapacity: true)
            rxReadOffset = 0
        } else if rxReadOffset >= 4096 && rxReadOffset * 2 >= rxBuffer.count {
            rxBuffer.removeFirst(rxReadOffset)
            rxReadOffset = 0
        }
    }

    private func appendUInt16BE(_ value: UInt16, to data: inout Data) {
        data.append(UInt8((value >> 8) & 0xFF))
        data.append(UInt8(value & 0xFF))
    }

    private func appendUInt32BE(_ value: UInt32, to data: inout Data) {
        data.append(UInt8((value >> 24) & 0xFF))
        data.append(UInt8((value >> 16) & 0xFF))
        data.append(UInt8((value >> 8) & 0xFF))
        data.append(UInt8(value & 0xFF))
    }

    private func appendIPv4(_ ipv4: Data, to data: inout Data) {
        if ipv4.count == 4 {
            data.append(ipv4)
        } else {
            var fixed = [UInt8](repeating: 0, count: 4)
            for i in 0..<min(4, ipv4.count) {
                fixed[i] = ipv4[ipv4.index(ipv4.startIndex, offsetBy: i)]
            }
            data.append(contentsOf: fixed)
        }
    }
}
