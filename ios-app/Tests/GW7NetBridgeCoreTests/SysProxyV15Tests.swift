import Foundation
import XCTest
@testable import WearProxy

final class SysProxyV15Tests: XCTestCase {
    private let hello = Data([0x10, 0, 0, 0, 5, 0, 0])
    private let done = Data([0x12, 0, 0, 0, 5, 0, 0])
    private let source = SysProxyUdpSource(ipv4: Data([192, 168, 167, 239]), port: 0xABCD, uid: 10001)
    private let remote = Data([8, 8, 8, 8])

    func testHandshakeAndDatagramAtEverySplit() {
        // Wear OS 7 serializer layout with synthetic port, UID and payload.
        let udp = Data([0x0E, 192, 168, 167, 239, 0xAB, 0xCD, 8, 8, 8, 8,
                        0, 53, 0x11, 0x27, 0, 4, 0, 65, 0, 1])
        let datagram = GW7V1Packet.udpV15(source: source, remoteIpv4: remote, remotePort: 53,
                                          payload: Data([0, 65, 0, 1]))
        let stream = hello + udp + done + udp
        for cut in 0...stream.count {
            let reader = SysProxyV1StreamReader()
            let first = reader.append(stream.prefix(cut))
            if cut < 7 { XCTAssertNil(reader.detectedVersion) }
            let rest = reader.append(stream.dropFirst(cut))
            XCTAssertEqual(first + rest, [.handshake, datagram, .handshakeDone, datagram])
            XCTAssertEqual(reader.detectedVersion, .v15)
            XCTAssertEqual(reader.encode(.handshakeAck), Data([0x11, 0, 0, 0, 5, 0, 0]))
            XCTAssertEqual(reader.encode(datagram), udp)
        }
    }

    func testV15SharedTcpAndControlBytewise() {
        let reader = SysProxyV1StreamReader()
        let packets: [GW7V1Packet] = [
            .handshake, .handshakeDone, .ping(timestamp: 0x12345678),
            .tcpConnect(streamId: 42, dstIpv4: remote, dstPort: 443, uid: 10001),
            .uidAppName(uid: 10001, appName: "test"), .tcpData(streamId: 42, payload: Data([0x10, 0x0E])),
            .ack(streamId: 42), .close(streamId: 42), .activeNetworkState(networkId: 0, isMetered: true)
        ]
        let bytes = packets.reduce(into: Data()) { $0.append(reader.encode($1)) }
        XCTAssertEqual(bytes.flatMap { reader.append(Data([$0])) }, packets)
        XCTAssertEqual(reader.encode(.ping(timestamp: 0x12345678)), Data([5, 0x12, 0x34, 0x56, 0x78]))
        XCTAssertEqual(reader.encode(.activeNetworkState(networkId: 0, isMetered: true)), Data([11, 0, 0, 0, 0, 1]))
    }

    func testV1LockAndReset() {
        let reader = SysProxyV1StreamReader()
        let v1 = GW7V1Packet.udpDatagram(remoteIpv4: remote, remotePort: 53, payload: hello)
        XCTAssertEqual(reader.append(reader.encode(v1)), [v1])
        XCTAssertEqual(reader.detectedVersion, .v1)
        XCTAssertFalse(reader.append(hello).contains(.handshake))
        reader.reset()
        XCTAssertNil(reader.detectedVersion)
        XCTAssertEqual(reader.append(hello), [.handshake])
        reader.reset()
        XCTAssertEqual(reader.append(reader.encode(v1)), [v1])
        XCTAssertEqual(reader.detectedVersion, .v1)
    }

    func testAutomaticSelectionAfterReconnectWithPartialHelloAndLeadingNoise() {
        let reader = SysProxyV1StreamReader()
        for _ in 0..<3 {
            XCTAssertEqual(reader.append(Data([0xff, 0xfe]) + hello.prefix(3)), [])
            XCTAssertNil(reader.detectedVersion)
            XCTAssertEqual(reader.append(hello.dropFirst(3) + done), [.handshake, .handshakeDone])
            XCTAssertEqual(reader.detectedVersion, .v15)
            reader.reset()
            let packet = GW7V1Packet.tcpData(streamId: 7, payload: hello)
            XCTAssertEqual(reader.append(reader.encode(packet)), [packet])
            XCTAssertEqual(reader.detectedVersion, .v1)
            reader.reset()
        }
    }

    func testV1SelectionRequiresCompleteFrameAtEverySplit() {
        let fixtures: [GW7V1Packet] = [
            .tcpConnect(streamId: 42, dstIpv4: remote, dstPort: 443, uid: 10001),
            .close(streamId: 42), .tcpData(streamId: 42, payload: hello),
            .udpDatagram(remoteIpv4: remote, remotePort: 53, payload: hello),
            .ack(streamId: 42), .uidAppName(uid: 10001, appName: "test"),
            .activeNetworkState(networkId: 0, isMetered: true)
        ]
        for packet in fixtures {
            let encoded = SysProxyV1StreamReader().encode(packet)
            for split in 0..<encoded.count {
                let reader = SysProxyV1StreamReader()
                XCTAssertEqual(reader.append(encoded.prefix(split)), [])
                XCTAssertNil(reader.detectedVersion)
                XCTAssertFalse(reader.isProtocolReady)
                XCTAssertEqual(reader.append(encoded.dropFirst(split)), [packet])
                XCTAssertEqual(reader.detectedVersion, .v1)
                XCTAssertTrue(reader.isProtocolReady)
            }
        }
    }

    func testPartialLegacyFrameDoesNotSurviveReconnectOrConfirmANewSession() {
        let reader = SysProxyV1StreamReader()
        let legacy = reader.encode(.tcpData(streamId: 42, payload: hello))
        XCTAssertEqual(reader.append(legacy.dropLast()), [])
        XCTAssertNil(reader.detectedVersion)
        reader.reset()
        XCTAssertEqual(reader.append(hello), [.handshake])
        XCTAssertEqual(reader.detectedVersion, .v15)
        XCTAssertFalse(reader.isProtocolReady)
        XCTAssertEqual(reader.append(done.dropLast()), [])
        XCTAssertFalse(reader.isProtocolReady)
        XCTAssertEqual(reader.append(done.suffix(1)), [.handshakeDone])
        XCTAssertTrue(reader.isProtocolReady)
        reader.reset()
        XCTAssertNil(reader.detectedVersion)
        XCTAssertFalse(reader.isProtocolReady)
    }

    func testTwoWatchPortsNeverShareSchedulerKey() {
        let other = SysProxyUdpSource(ipv4: source.ipv4, port: 2048, uid: source.uid)
        let a = GW7TxFlowKey.udp(remoteIpv4: remote, remotePort: 53, source: source)
        let b = GW7TxFlowKey.udp(remoteIpv4: remote, remotePort: 53, source: other)
        XCTAssertNotEqual(a, b)
        XCTAssertNotEqual(a, .udp(remoteIpv4: remote, remotePort: 53))
    }

    func testOversizeDatagramSkipsItsBodyAndResumes() {
        let reader = SysProxyV1StreamReader(maxPacketSize: 2)
        let bad = reader.encode(.udpV15(source: source, remoteIpv4: remote, remotePort: 53, payload: hello))
        XCTAssertEqual(reader.append(hello + bad + done), [.handshake, .handshakeDone])
    }

    func testDiagnosticFramesPreserveBoundaries() {
        let reader = SysProxyV1StreamReader()
        let bytes = Data([8, 0, 0, 0, 1, 0, 0, 0, 2, 12, 0, 0, 0, 2, 0, 0, 0, 2,
                          13, 0, 0, 0, 2, 0, 2, 0x01, 0x10])
        let packets: [GW7V1Packet] = [.pull(id: 1, size: 2), .push(id: 2, size: 2),
                                      .pushData(id: 2, payload: Data([1, 16]))]
        XCTAssertEqual(reader.append(hello + bytes + done), [.handshake] + packets + [.handshakeDone])
        XCTAssertEqual(packets.reduce(into: Data()) { $0.append(reader.encode($1)) }, bytes)
        XCTAssertEqual(reader.pullResponse(id: 1, size: 2), Data([9, 0, 0, 0, 1, 0, 2, 97, 97]))
        XCTAssertNil(reader.pullResponse(id: 1, size: UInt32.max))
    }

    func testFailedDatagramOmitsUid() {
        let reader = SysProxyV1StreamReader()
        let failure = reader.udpFailure(source: source, remoteIpv4: remote, remotePort: 53, payload: Data([42]))
        XCTAssertEqual(failure, Data([15, 192, 168, 167, 239, 0xAB, 0xCD, 8, 8, 8, 8, 0, 53, 0, 1, 42]))
        XCTAssertEqual(reader.udpFailure(source: nil, remoteIpv4: remote, remotePort: 53, payload: Data([42])),
                       Data([7, 8, 8, 8, 8, 0, 53, 0, 1, 42]))
    }

    func testHexDiagnosticIsOptInAndBounded() {
        var messages: [String] = []
        let reader = SysProxyV1StreamReader(onLog: { messages.append($0) })
        _ = reader.append(hello + Data([0xFF, 0xFE]))
        XCTAssertFalse(messages.contains { $0.contains("FF FE") })
        reader.verboseDiagnostics = true
        _ = reader.append(Data(repeating: 0xFE, count: 200))
        let dumps = messages.filter { $0.contains("buffered") }
        XCTAssertEqual(dumps.count, 3)
        XCTAssertEqual(dumps.first?.components(separatedBy: " FE").count, 129)
    }

    func testKeepAliveMatchesWatchSetting() throws {
        let data = try XCTUnwrap(WearProxyProtobuf.keepAliveProxyConfig(psm: 192, changeId: 100))
        XCTAssertEqual(data.prefix(4), Data("PSM:".utf8))
        XCTAssertEqual(data.dropFirst(4).base64EncodedString(), "CMABEA8YZA==")
        XCTAssertNil(WearProxyProtobuf.keepAliveProxyConfig(psm: 0, changeId: 100))
        XCTAssertNil(WearProxyProtobuf.keepAliveProxyConfig(psm: 192, changeId: 0))
        let largest = try XCTUnwrap(WearProxyProtobuf.keepAliveProxyConfig(psm: 255, changeId: Int(Int32.max)))
        XCTAssertLessThanOrEqual(largest.count, 20)
    }
}
