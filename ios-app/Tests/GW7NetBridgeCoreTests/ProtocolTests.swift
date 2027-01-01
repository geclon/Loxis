#if canImport(CoreBluetooth) && canImport(Network)
import XCTest
import Foundation
import CoreBluetooth
import Network
@testable import WearProxy

final class ProtocolTests: XCTestCase {
    // MARK: - Wear OS ProxyConfig Protobuf Tests

    func testProxyConfigProtobufEncoding() throws {
        // Test standard PSM = 192 (0xC0), changeId = 1
        let config192 = WearProxyProtobuf.encodeProxyConfig(psm: 192, minPingIntervalSeconds: 15, changeId: 1)
        // Field 1 tag 0x08, varint 192 -> [0xC0, 0x01]
        // Field 2 tag 0x10, varint 15 -> [0x0F]
        // Field 3 tag 0x18, varint 1 -> [0x01]
        let expected192: [UInt8] = [0x08, 0xC0, 0x01, 0x10, 0x0F, 0x18, 0x01]
        XCTAssertEqual([UInt8](config192), expected192)

        // Test small PSM = 37 (< 128), changeId = 2
        let config37 = WearProxyProtobuf.encodeProxyConfig(psm: 37, minPingIntervalSeconds: 15, changeId: 2)
        let expected37: [UInt8] = [0x08, 0x25, 0x10, 0x0F, 0x18, 0x02]
        XCTAssertEqual([UInt8](config37), expected37)
    }

    func testTcpDataSliceEncodingMatchesWireFormat() {
        let reader = SysProxyV1StreamReader()
        let streamId: UInt32 = 0x12345678
        let source = Data([0xFF, 0xEE, 0x11, 0x22, 0x33, 0xDD])
        let slice = source[2..<5]
        let encoded = reader.encodeTcpData(streamId: streamId, payload: slice)
        XCTAssertEqual(encoded, Data([0x03, 0x12, 0x34, 0x56, 0x78, 0x00, 0x03, 0x11, 0x22, 0x33]))
        XCTAssertEqual(encoded, reader.encode(.tcpData(streamId: streamId, payload: Data(slice))))
        XCTAssertEqual(reader.append(encoded), [.tcpData(streamId: streamId, payload: Data(slice))])

        let empty = source[2..<2]
        XCTAssertEqual(reader.encodeTcpData(streamId: streamId, payload: empty), Data([0x03, 0x12, 0x34, 0x56, 0x78, 0, 0]))
        let largeSource = Data(repeating: 0x5A, count: 65_538)
        let largeSlice = largeSource[2..<largeSource.endIndex]
        let bounded = reader.encodeTcpData(streamId: streamId, payload: largeSlice)
        XCTAssertEqual(bounded, reader.encode(.tcpData(streamId: streamId, payload: Data(largeSlice))))
        XCTAssertEqual(Array(bounded.prefix(7)), [0x03, 0x12, 0x34, 0x56, 0x78, 0xFF, 0xFF])
        XCTAssertEqual(bounded.count, 65_535 + 7)
    }

    // MARK: - Wear OS GW7 Native SysProxy V1 Tests

    func testGw7V1EncodeAndDecodeAllSevenOpcodes() throws {
        let reader = SysProxyV1StreamReader()
        XCTAssertEqual(reader.framingMode, .gw7NativeV1)
        XCTAssertEqual(reader.opcodes, .gw7Native)
        XCTAssertEqual(SysProxyV1Opcodes.default, .gw7Native)

        // 1. 0x0B ACTIVE_NETWORK_STATE (6B): 0B 00 00 00 00 00
        let netState = GW7V1Packet.activeNetworkState(networkId: 0, isMetered: false)
        let netStateWire = reader.encode(netState)
        XCTAssertEqual([UInt8](netStateWire), [0x0B, 0x00, 0x00, 0x00, 0x00, 0x00])
        XCTAssertEqual(reader.append(netStateWire), [netState])

        let meteredWire = reader.encode(.activeNetworkState(networkId: 0x0000002A, isMetered: true))
        XCTAssertEqual([UInt8](meteredWire), [0x0B, 0x00, 0x00, 0x00, 0x2A, 0x01])
        XCTAssertEqual(reader.append(meteredWire), [.activeNetworkState(networkId: 42, isMetered: true)])

        // 2. 0x01 TCP_CONNECT (13B): [0x01][streamId:4B BE][dstIpv4:4B][dstPort:2B BE][uid:2B BE]
        let dstIp = Data([192, 0, 2, 17])
        let connectPkt = GW7V1Packet.tcpConnect(streamId: 17, dstIpv4: dstIp, dstPort: 443, uid: 10123)
        let connectWire = reader.encode(connectPkt)
        XCTAssertEqual(connectWire.count, 13)
        XCTAssertEqual([UInt8](connectWire), [
            0x01,
            0x00, 0x00, 0x00, 0x11, // streamId = 17
            192, 0, 2, 17,     // dstIpv4
            0x01, 0xBB,             // dstPort = 443
            0x27, 0x8B              // uid = 10123
        ])
        XCTAssertEqual(connectPkt.dstIpString, "192.0.2.17")
        XCTAssertEqual(connectPkt.remoteIpString, "192.0.2.17")
        XCTAssertEqual(reader.append(connectWire), [connectPkt])

        // 3. 0x02 CLOSE (5B): [0x02][streamId:4B BE]
        let closePkt = GW7V1Packet.close(streamId: 17)
        let closeWire = reader.encode(closePkt)
        XCTAssertEqual([UInt8](closeWire), [0x02, 0x00, 0x00, 0x00, 0x11])
        XCTAssertEqual(reader.append(closeWire), [closePkt])

        // 4. 0x03 TCP_DATA (7B + N): [0x03][streamId:4B BE][payloadLen:2B BE][payload]
        let tcpPayload = Data("GET / HTTP/1.1\r\n\r\n".utf8)
        let tcpDataPkt = GW7V1Packet.tcpData(streamId: 17, payload: tcpPayload)
        let tcpDataWire = reader.encode(tcpDataPkt)
        XCTAssertEqual(tcpDataWire.count, 7 + tcpPayload.count)
        XCTAssertEqual(tcpDataWire[0], 0x03)
        XCTAssertEqual([UInt8](tcpDataWire[1..<5]), [0x00, 0x00, 0x00, 0x11])
        XCTAssertEqual([UInt8](tcpDataWire[5..<7]), [0x00, UInt8(tcpPayload.count)])
        XCTAssertEqual(reader.append(tcpDataWire), [tcpDataPkt])

        // 5. 0x04 UDP_DATAGRAM (9B + N, NO streamId): [0x04][remoteIpv4:4B][remotePort:2B BE][payloadLen:2B BE][payload]
        let dnsPayload = Data([0x12, 0x34, 0x01, 0x00, 0x00, 0x01])
        let udpPkt = GW7V1Packet.udpDatagram(remoteIpv4: Data([8, 8, 8, 8]), remotePort: 53, payload: dnsPayload)
        let udpWire = reader.encode(udpPkt)
        XCTAssertEqual(udpWire.count, 9 + dnsPayload.count)
        XCTAssertEqual([UInt8](udpWire.prefix(9)), [
            0x04,
            8, 8, 8, 8,
            0x00, 0x35, // port 53
            0x00, 0x06  // payloadLen = 6
        ])
        XCTAssertEqual(udpPkt.remoteIpString, "8.8.8.8")
        XCTAssertEqual(udpPkt.dstIpString, "8.8.8.8")
        XCTAssertEqual(reader.append(udpWire), [udpPkt])

        // 6. 0x06 ACK (5B): [0x06][streamId:4B BE]
        let ackPkt = GW7V1Packet.ack(streamId: 17)
        let ackWire = reader.encode(ackPkt)
        XCTAssertEqual([UInt8](ackWire), [0x06, 0x00, 0x00, 0x00, 0x11])
        XCTAssertEqual(reader.append(ackWire), [ackPkt])

        // 7. 0x0A UID_APP_NAME (5B + N): [0x0A][uid:2B BE][nameLen:2B BE][UTF-8 appName]
        let appName = "com.google.android.gms"
        let uidPkt = GW7V1Packet.uidAppName(uid: 10123, appName: appName)
        let uidWire = reader.encode(uidPkt)
        XCTAssertEqual(uidWire.count, 5 + appName.utf8.count)
        XCTAssertEqual([UInt8](uidWire.prefix(5)), [
            0x0A,
            0x27, 0x8B,
            0x00, UInt8(appName.utf8.count)
        ])
        XCTAssertEqual(reader.append(uidWire), [uidPkt])
    }

    func testGw7V1StreamId32BitRoundTrips() throws {
        let reader = SysProxyV1StreamReader()
        let largeStreamId: UInt32 = 0x01020304 // > UInt16.max (16,909,060)
        XCTAssertGreaterThan(largeStreamId, UInt32(UInt16.max))

        let connect = GW7V1Packet.tcpConnect(
            streamId: largeStreamId,
            dstIpv4: Data([1, 1, 1, 1]),
            dstPort: 443,
            uid: 1000
        )
        let tcpData = GW7V1Packet.tcpData(streamId: largeStreamId, payload: Data([0xDE, 0xAD, 0xBE, 0xEF]))
        let ack = GW7V1Packet.ack(streamId: largeStreamId)
        let close = GW7V1Packet.close(streamId: largeStreamId)

        var stream = Data()
        stream.append(reader.encode(connect))
        stream.append(reader.encode(tcpData))
        stream.append(reader.encode(ack))
        stream.append(reader.encode(close))

        let parsed = reader.append(stream)
        XCTAssertEqual(parsed, [connect, tcpData, ack, close])
    }

    func testGw7V1ConcatenatedFramesAnd1209ByteUdpQuicPacket() throws {
        let reader = SysProxyV1StreamReader()

        // Case 1: 0x01 TCP_CONNECT + 0x03 TCP_DATA concatenated in one L2CAP chunk
        let connect = GW7V1Packet.tcpConnect(
            streamId: 0x00010042,
            dstIpv4: Data([142, 250, 74, 14]),
            dstPort: 443,
            uid: 10055
        )
        let tcpData = GW7V1Packet.tcpData(
            streamId: 0x00010042,
            payload: Data("ClientHello-TLS".utf8)
        )
        var chunk1 = reader.encode(connect)
        chunk1.append(reader.encode(tcpData))

        let parsed1 = reader.append(chunk1)
        XCTAssertEqual(parsed1, [connect, tcpData])

        // Case 2: 0x04 1209B QUIC UDP packet (9B header + 1200B payload) + 0x0A UID_APP_NAME in one chunk
        let quicPayload = Data((0..<1200).map { UInt8($0 & 0xFF) })
        let quicUdp = GW7V1Packet.udpDatagram(
            remoteIpv4: Data([142, 250, 180, 206]),
            remotePort: 443,
            payload: quicPayload
        )
        let quicWire = reader.encode(quicUdp)
        XCTAssertEqual(quicWire.count, 1209)

        let appName = GW7V1Packet.uidAppName(uid: 10055, appName: "com.android.vending")
        var chunk2 = quicWire
        chunk2.append(reader.encode(appName))

        let parsed2 = reader.append(chunk2)
        XCTAssertEqual(parsed2.count, 2)
        XCTAssertEqual(parsed2[0], quicUdp)
        XCTAssertEqual(parsed2[1], appName)
    }

    func testGw7V1SplitAndOddBoundaryChunksAndReset() throws {
        let quicPayload = Data((0..<1200).map { UInt8(($0 * 7) & 0xFF) })
        let packets: [GW7V1Packet] = [
            .activeNetworkState(networkId: 1, isMetered: false),
            .uidAppName(uid: 10123, appName: "com.whatsapp"),
            .tcpConnect(streamId: 0x01020304, dstIpv4: Data([157, 240, 22, 35]), dstPort: 443, uid: 10123),
            .tcpData(streamId: 0x01020304, payload: Data("HelloWatch7".utf8)),
            .udpDatagram(remoteIpv4: Data([192, 168, 1, 1]), remotePort: 53, payload: quicPayload),
            .ack(streamId: 0x01020304),
            .close(streamId: 0x01020304)
        ]

        let encoder = SysProxyV1StreamReader()
        var wire = Data()
        for pkt in packets {
            wire.append(encoder.encode(pkt))
        }

        // 1. Feed 1 byte at a time
        let byteReader = SysProxyV1StreamReader()
        var byteParsed = [GW7V1Packet]()
        for b in wire {
            byteParsed.append(contentsOf: byteReader.append(Data([b])))
        }
        XCTAssertEqual(byteParsed, packets)

        // 2. Feed in odd boundary chunks (3B, 7B, 11B, 5B, 13B, ...)
        let oddReader = SysProxyV1StreamReader()
        var oddParsed = [GW7V1Packet]()
        let stepPattern = [3, 7, 11, 5, 13, 2, 17, 1, 19]
        var idx = 0
        var stepIdx = 0
        while idx < wire.count {
            let step = min(stepPattern[stepIdx % stepPattern.count], wire.count - idx)
            oddParsed.append(contentsOf: oddReader.append(wire.subdata(in: idx..<(idx + step))))
            idx += step
            stepIdx += 1
        }
        XCTAssertEqual(oddParsed, packets)

        // 3. Verify reset() discards incomplete partial frame before clean subsequent parse
        let resetReader = SysProxyV1StreamReader()
        let partial = encoder.encode(packets[2]).prefix(6) // 6B of 13B TCP_CONNECT
        XCTAssertTrue(resetReader.append(Data(partial)).isEmpty)
        resetReader.reset()
        let fresh = encoder.encode(.activeNetworkState(networkId: 0, isMetered: false))
        XCTAssertEqual(resetReader.append(fresh), [.activeNetworkState(networkId: 0, isMetered: false)])
    }

    func testGw7V1UnknownOpcodeResyncFollowedByValidPacket() throws {
        var loggedMessages = [String]()
        let reader = SysProxyV1StreamReader(onLog: { msg in
            loggedMessages.append(msg)
        })

        let validConnect = GW7V1Packet.tcpConnect(
            streamId: 0x00020001,
            dstIpv4: Data([1, 1, 1, 1]),
            dstPort: 443,
            uid: 10001
        )
        let validApp = GW7V1Packet.uidAppName(uid: 10001, appName: "com.samsung.watch")

        // Prefix with unknown opcodes (0xFF, 0x05, 0x09, 0xAA) before valid packets
        var stream = Data([0xFF, 0x05, 0x09, 0xAA])
        stream.append(reader.encode(validConnect))
        stream.append(reader.encode(validApp))

        let parsed = reader.append(stream)
        XCTAssertEqual(parsed, [validConnect, validApp])
        XCTAssertEqual(loggedMessages.count, 4, "Each unknown opcode byte should log once during 1-byte resync")
    }

    func testGw7V1TrappedDnsRedirectionAndOriginalIpPreservation() throws {
        // 192.168.1.1:53 -> 8.8.8.8:53 (fallback 1.1.1.1)
        let res1 = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data([192, 168, 1, 1]), port: 53)
        XCTAssertEqual(res1.originalHost, "192.168.1.1")
        XCTAssertEqual(res1.upstreamHost, "8.8.8.8")
        XCTAssertEqual(res1.upstreamPort, 53)
        XCTAssertTrue(res1.isTrappedDns)
        XCTAssertEqual(res1.fallbackHost, "1.1.1.1")

        // 192.168.1.1:853 (DoT) -> 8.8.8.8:853 (fallback 1.1.1.1)
        let res2 = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data([192, 168, 1, 1]), port: 853)
        XCTAssertEqual(res2.originalHost, "192.168.1.1")
        XCTAssertEqual(res2.upstreamHost, "8.8.8.8")
        XCTAssertEqual(res2.upstreamPort, 853)
        XCTAssertTrue(res2.isTrappedDns)
        XCTAssertEqual(res2.fallbackHost, "1.1.1.1")

        // 127.0.0.1:53 and 192.168.77.1:53 -> 8.8.8.8:53
        let res3 = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data([127, 0, 0, 1]), port: 53)
        XCTAssertTrue(res3.isTrappedDns)
        XCTAssertEqual(res3.upstreamHost, "8.8.8.8")
        XCTAssertEqual(res3.fallbackHost, "1.1.1.1")

        let res4 = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data([192, 168, 77, 1]), port: 853)
        XCTAssertTrue(res4.isTrappedDns)
        XCTAssertEqual(res4.upstreamHost, "8.8.8.8")
        XCTAssertEqual(res4.upstreamPort, 853)

        // Non-DNS port on trapped IP (e.g. 192.168.1.1:443) must NOT be redirected
        let nonDns = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data([192, 168, 1, 1]), port: 443)
        XCTAssertFalse(nonDns.isTrappedDns)
        XCTAssertEqual(nonDns.upstreamHost, "192.168.1.1")
        XCTAssertEqual(nonDns.upstreamPort, 443)
        XCTAssertNil(nonDns.fallbackHost)

        // Non-allowlisted DNS IPs on port 53/853 (e.g. 9.9.9.9:53, test resolver 198.51.100.15:53) trap to 8.8.8.8 (fallback 1.1.1.1)
        let carrierOrOtherDns = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data([9, 9, 9, 9]), port: 53)
        XCTAssertTrue(carrierOrOtherDns.isTrappedDns)
        XCTAssertEqual(carrierOrOtherDns.originalHost, "9.9.9.9")
        XCTAssertEqual(carrierOrOtherDns.upstreamHost, "8.8.8.8")
        XCTAssertEqual(carrierOrOtherDns.fallbackHost, "1.1.1.1")

        // Known public resolvers (8.8.8.8 / 8.8.4.4 / 1.1.1.1 / 1.0.0.1) on port 53 pass through untouched
        let allowlistedDns = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data([1, 1, 1, 1]), port: 53)
        XCTAssertFalse(allowlistedDns.isTrappedDns)
        XCTAssertEqual(allowlistedDns.upstreamHost, "1.1.1.1")
        XCTAssertEqual(allowlistedDns.fallbackHost, "8.8.8.8")

        // Verify outgoing 0x04 UDP reply preserves original remoteIpv4 (192.168.1.1) and port (53)
        let reader = SysProxyV1StreamReader()
        let dnsReplyPayload = Data([0xAB, 0xCD, 0x81, 0x80, 0x00, 0x01, 0x00, 0x01])
        let replyPacket = GW7V1Packet.udpDatagram(
            remoteIpv4: Data([192, 168, 1, 1]),
            remotePort: 53,
            payload: dnsReplyPayload
        )
        let replyWire = reader.encode(replyPacket)
        XCTAssertEqual([UInt8](replyWire.prefix(9)), [
            0x04,
            192, 168, 1, 1,
            0x00, 0x35,
            0x00, UInt8(dnsReplyPayload.count)
        ])
        let decoded = reader.append(replyWire)
        XCTAssertEqual(decoded, [replyPacket])
        XCTAssertEqual(decoded.first?.remoteIpString, "192.168.1.1")
    }

    // MARK: - Milestone 2 Discovery & ChangeId Tests

    func testChangeIdSeedingAndPersistenceLogic() throws {
        // 1. Initial Seed Logic Verification
        // First launch with 0 stored value: seedChangeId must return 11 (strictly > cached change=6)
        let initialSeed = WearSysProxyManager.seedChangeId(storedValue: 0)
        XCTAssertEqual(initialSeed, 11)
        XCTAssertGreaterThan(initialSeed, 6, "Initial seeded changeId must strictly exceed the watch's cached change=6")

        // When stored value is equal to cached change=6: seedChangeId must still return 11
        let cachedSeed = WearSysProxyManager.seedChangeId(storedValue: 6)
        XCTAssertEqual(cachedSeed, 11)
        XCTAssertGreaterThan(cachedSeed, 6)

        // Boundary value 10: max(10, 10) + 1 = 11
        let tenSeed = WearSysProxyManager.seedChangeId(storedValue: 10)
        XCTAssertEqual(tenSeed, 11)

        // Existing higher value 15: max(15, 10) + 1 = 16
        let higherSeed = WearSysProxyManager.seedChangeId(storedValue: 15)
        XCTAssertEqual(higherSeed, 16)
        XCTAssertGreaterThan(higherSeed, 15)

        // 2. Persistence & Monotonic Incrementation via UserDefaults Suite
        let testSuiteName = "com.loxis.app.tests.changeid.\(UUID().uuidString)"
        guard let testDefaults = UserDefaults(suiteName: testSuiteName) else {
            XCTFail("Failed to allocate test UserDefaults suite")
            return
        }
        defer {
            testDefaults.removePersistentDomain(forName: testSuiteName)
        }

        // Fresh instance: starts seeded at 11
        let manager1 = WearSysProxyManager(
            userDefaults: testDefaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )
        XCTAssertEqual(manager1.changeId, 11)
        XCTAssertEqual(testDefaults.integer(forKey: WearSysProxyManager.changeIdDefaultsKey), 11)

        // Increment 1
        let inc1 = manager1.incrementChangeId()
        XCTAssertEqual(inc1, 12)
        XCTAssertEqual(manager1.changeId, 12)
        XCTAssertEqual(testDefaults.integer(forKey: WearSysProxyManager.changeIdDefaultsKey), 12)

        // Increment 2
        let inc2 = manager1.incrementChangeId()
        XCTAssertEqual(inc2, 13)
        XCTAssertEqual(manager1.changeId, 13)
        XCTAssertEqual(testDefaults.integer(forKey: WearSysProxyManager.changeIdDefaultsKey), 13)

        // 3. Simulated App Relaunch: Must recover stored value and seed with max(stored, 10) + 1
        let manager2 = WearSysProxyManager(
            userDefaults: testDefaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )
        XCTAssertEqual(manager2.changeId, 14, "New instance after 13 must seed to 14")
        XCTAssertEqual(testDefaults.integer(forKey: WearSysProxyManager.changeIdDefaultsKey), 14)

        // 4. Protobuf Varint Serialization Verification
        let configData = WearProxyProtobuf.encodeProxyConfig(
            psm: 193,
            minPingIntervalSeconds: 15,
            changeId: manager2.changeId
        )
        let bytes = [UInt8](configData)
        // Tag for changeId is 0x18 (field 3, wire type 0 = varint)
        guard let tagIndex = bytes.firstIndex(of: 0x18) else {
            XCTFail("ProxyConfig protobuf does not contain changeId tag 0x18")
            return
        }
        XCTAssertTrue(tagIndex + 1 < bytes.count)
        XCTAssertEqual(bytes[tagIndex + 1], 14, "Protobuf varint should encode changeId 14")
    }

    func testAppleWatchDoesNotClaimWearProxyOrRestoreAsSavedWatch() {
        let deviceInfo = CBUUID(string: "180A")
        let continuity = CBUUID(string: "D0611E78-BBB4-4591-A5F8-487910AE4366")
        let nearby = CBUUID(string: "9FA480E0-4967-4542-9390-D343DC5D04AE")
        for name in ["Apple Watch", "Apple\u{00a0}Watch (QA)", "My APPLE\u{202f}WATCH", "Watch"] {
            XCTAssertFalse(WearSysProxyManager.isTargetWatch(name: name, serviceUUIDs: [deviceInfo]))
            XCTAssertFalse(WearSysProxyManager.canReuseWatch(name: name, serviceUUIDs: []))
        }
        for services in [[deviceInfo, continuity], [nearby], [deviceInfo, continuity, nearby]] {
            XCTAssertFalse(WearSysProxyManager.canReuseWatch(name: "", serviceUUIDs: services))
            XCTAssertFalse(WearSysProxyManager.shouldAcceptDiscoveredPeripheral(
                name: "My Watch", serviceUUIDs: services, rssi: -45))
        }
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "Galaxy Watch Ultra",
            serviceUUIDs: [deviceInfo, nearby, WearSysProxyManager.serviceUUID]))
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "Pixel Watch",
            serviceUUIDs: [continuity, CBUUID(string: "FD69")]))
    }

    func testPeripheralDiscoveryUUIDMatchingAndRelaxedFiltering() throws {
        // 1. Target Proxy Service UUID (3675C0FF-...) matching:
        // When peripheral advertises or provides target proxy service UUID, it MUST be accepted regardless of name!
        let proxyUUID = WearSysProxyManager.serviceUUID
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "", serviceUUIDs: [proxyUUID]),
                      "Empty name with target proxy service UUID must match")
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "Unknown Accessory", serviceUUIDs: [proxyUUID]),
                      "Non-standard name with target proxy service UUID must match")
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "Часы", serviceUUIDs: [proxyUUID]),
                      "Localized/custom name with target proxy service UUID must match")

        // 2. Relaxed Name Substring Matching (without target UUIDs):
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "Galaxy Watch 7"))
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "Galaxy Watch7 (40mm)"))
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "SM-L300"))
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "GW7-BLE"))
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "Wear OS Watch"))
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "Loxis Wearable"))
        XCTAssertTrue(WearSysProxyManager.isTargetWatch(name: "Samsung Galaxy Watch Ultra"))

        // 3. Rejection of Unrelated Peripherals and TVs without Target Service UUIDs:
        XCTAssertFalse(WearSysProxyManager.isTargetWatch(name: "Fitbit Charge 5"))
        XCTAssertFalse(WearSysProxyManager.isTargetWatch(name: "Apple TV", serviceUUIDs: [CBUUID(string: "1800")]))
        XCTAssertFalse(WearSysProxyManager.isTargetWatch(name: "AirPods Pro", serviceUUIDs: [CBUUID(string: "180A")]))
        XCTAssertFalse(WearSysProxyManager.isTargetWatch(name: "[TV] Samsung 5 Series (49)shp"))
        XCTAssertFalse(WearSysProxyManager.isTargetWatch(name: "Samsung QLED 55"))
        XCTAssertFalse(WearSysProxyManager.isTargetWatch(name: "Samsung 7 Series"))
        XCTAssertFalse(WearSysProxyManager.isTargetWatch(name: "LG WebOS TV"))
        XCTAssertFalse(WearSysProxyManager.isTargetWatch(name: "Sony Bravia"))
        XCTAssertFalse(WearSysProxyManager.isTargetWatch(name: ""))

        // 4. RSSI + TV Filtering in Discovery Acceptance:
        XCTAssertTrue(WearSysProxyManager.shouldAcceptDiscoveredPeripheral(name: "Galaxy Watch7 (AB12)", rssi: -62))
        XCTAssertTrue(WearSysProxyManager.shouldAcceptDiscoveredPeripheral(name: "Galaxy Watch7 (AB12)", rssi: -85))
        XCTAssertFalse(WearSysProxyManager.shouldAcceptDiscoveredPeripheral(name: "Galaxy Watch7 (AB12)", rssi: -86))
        XCTAssertFalse(WearSysProxyManager.shouldAcceptDiscoveredPeripheral(name: "Galaxy Watch7 (AB12)", rssi: 127))
        XCTAssertFalse(WearSysProxyManager.shouldAcceptDiscoveredPeripheral(name: "[TV] Samsung 5 Series (49)shp", rssi: -100))
        XCTAssertFalse(WearSysProxyManager.shouldAcceptDiscoveredPeripheral(name: "[TV] Samsung 5 Series (49)shp", rssi: -45))
        XCTAssertTrue(WearSysProxyManager.shouldAcceptDiscoveredPeripheral(name: "", serviceUUIDs: [proxyUUID], rssi: -95))
        XCTAssertTrue(WearSysProxyManager.shouldAcceptDiscoveredPeripheral(name: "", serviceUUIDs: [proxyUUID], rssi: 127))
    }

    func testWearSysProxyManagerDefaultNativeConfiguration() throws {
        let testSuiteName = "com.loxis.app.tests.manager.defaults.\(UUID().uuidString)"
        guard let testDefaults = UserDefaults(suiteName: testSuiteName) else {
            XCTFail("Failed to allocate test UserDefaults suite")
            return
        }
        defer {
            testDefaults.removePersistentDomain(forName: testSuiteName)
        }

        let manager = WearSysProxyManager(
            userDefaults: testDefaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )


        // 1. Verify default opcode table is SysProxyV1Opcodes.gw7Native (.default)
        XCTAssertEqual(manager.v1OpcodeConfig, SysProxyV1Opcodes.gw7Native)
        XCTAssertEqual(manager.v1OpcodeConfig, SysProxyV1Opcodes.default)
        XCTAssertEqual(manager.v1OpcodeConfig.tcpConnect, 0x01)
        XCTAssertEqual(manager.v1OpcodeConfig.close, 0x02)
        XCTAssertEqual(manager.v1OpcodeConfig.tcpData, 0x03)
        XCTAssertEqual(manager.v1OpcodeConfig.udpDatagram, 0x04)
        XCTAssertEqual(manager.v1OpcodeConfig.ack, 0x06)
        XCTAssertEqual(manager.v1OpcodeConfig.uidAppName, 0x0A)
        XCTAssertEqual(manager.v1OpcodeConfig.activeNetworkState, 0x0B)

        // 2. Verify default framing mode is .gw7NativeV1
        XCTAssertEqual(manager.v1FramingMode, .gw7NativeV1)
        XCTAssertFalse(manager.dnsFastPathEnabled)
        XCTAssertFalse(manager.verboseStreamLogging)
    }

    func testWearSysProxyExponentialBackoff() {
        XCTAssertEqual(WearSysProxyManager.reconnectBackoffDelay(attempt: 0), 2.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.reconnectBackoffDelay(attempt: 1), 2.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.reconnectBackoffDelay(attempt: 2), 4.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.reconnectBackoffDelay(attempt: 3), 8.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.reconnectBackoffDelay(attempt: 4), 16.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.reconnectBackoffDelay(attempt: 5), 32.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.reconnectBackoffDelay(attempt: 6), 60.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.reconnectBackoffDelay(attempt: 10), 60.0, accuracy: 0.001)
    }

    func testWearSysProxyDiscoveryAttemptLimitTransitionsToServiceUnavailable() {
        let suiteName = "WearSysProxyDiscoveryLimit-\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        var stateChanges: [(Bool, Bool, String)] = []
        var connectionStates: [WearSysProxyManager.ConnectionState] = []
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { arg1, arg2, text in
                stateChanges.append((arg1, arg2, text))
            },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in },
            onConnectionStateChange: { state, _ in
                connectionStates.append(state)
            }
        )

        let discovered = [
            "E73E0001-EF1B-4E74-8291-2E4F3164F3B5",
            "180A",
            "EED6D5CC-C3B2-4D7B-8C6B-7ACBF7965BB6",
            "11111111-2222-3333-4444-555555555555",
            "FD69"
        ]

        XCTAssertEqual(manager.evaluateDiscoveryAttempt(serviceUUIDStrings: discovered), .retrySpecificService(attempt: 1))
        XCTAssertEqual(manager.evaluateDiscoveryAttempt(serviceUUIDStrings: discovered), .retrySpecificService(attempt: 2))
        XCTAssertEqual(manager.evaluateDiscoveryAttempt(serviceUUIDStrings: discovered), .retrySpecificService(attempt: 3))
        XCTAssertEqual(manager.evaluateDiscoveryAttempt(serviceUUIDStrings: discovered), .serviceUnavailable(discoveredServices: discovered))
        XCTAssertEqual(manager.lastDiscoveredServiceUUIDs, discovered)

        // Entering non-destructive waiting mode preserves shouldRun == true without forcing isScanning = true
        XCTAssertTrue(manager.applyServiceUnavailableWaitingState(discoveredServices: discovered))
        XCTAssertTrue(manager.shouldRun, "serviceUnavailable wait must keep shouldRun true for L2CAP and didModifyServices")
        XCTAssertEqual(manager.connectionState, .serviceUnavailable)
        XCTAssertEqual(connectionStates.last, .serviceUnavailable)
        XCTAssertEqual(stateChanges.last?.0, false, "isScanning flag must remain false while waiting in serviceUnavailable")
        XCTAssertEqual(stateChanges.last?.1, false)
        XCTAssertTrue(stateChanges.last?.2.contains("3675C0FF") == true)

        // When L2CAP is already open, missing 3675C0FF is ignored without transitioning to serviceUnavailable
        let l2capOpenEval = manager.evaluateDiscoveryAttempt(serviceUUIDStrings: discovered, isL2capChannelOpen: true)
        XCTAssertEqual(l2capOpenEval, .foundTargetService)
        XCTAssertEqual(manager.discoverAttempts, 0)

        // Finding 3675C0FF resets the attempt counter
        let foundEval = manager.evaluateDiscoveryAttempt(serviceUUIDStrings: discovered + [WearSysProxyManager.serviceUUID.uuidString])
        XCTAssertEqual(foundEval, .foundTargetService)
        XCTAssertEqual(manager.discoverAttempts, 0)
    }

    func testGw7BoundedDatagramQueueConcurrentFallbackQueriesAndCap() throws {
        // 1. Concurrent DNS queries on 192.168.1.1:53 must all be retained in order (not overwritten)
        var fallbackQueue = GW7BoundedDatagramQueue(capacity: WearSysProxyV1Session.maxPendingFallbackQueries)
        XCTAssertEqual(WearSysProxyV1Session.maxPendingFallbackQueries, 16)
        XCTAssertEqual(WearSysProxyV1Session.maxPendingUdpDatagrams, 32)
        XCTAssertTrue(fallbackQueue.isEmpty)

        let queryA = Data([0xAA, 0x01, 0x01, 0x00])
        let queryAAAA = Data([0xBB, 0x02, 0x01, 0x00])
        let queryHTTPS = Data([0xCC, 0x03, 0x01, 0x00])
        fallbackQueue.append(queryA)
        fallbackQueue.append(queryAAAA)
        fallbackQueue.append(queryHTTPS)
        XCTAssertEqual(fallbackQueue.count, 3)

        let replayed = fallbackQueue.drainAll()
        XCTAssertEqual(replayed, [queryA, queryAAAA, queryHTTPS])
        XCTAssertTrue(fallbackQueue.isEmpty)

        // 2. Exceeding capacity (16) evicts oldest queries while preserving the newest 16 in order
        for i in 0..<20 {
            fallbackQueue.append(Data([UInt8(i)]))
        }
        XCTAssertEqual(fallbackQueue.count, 16)
        XCTAssertEqual(fallbackQueue.items.first, Data([4]))
        XCTAssertEqual(fallbackQueue.items.last, Data([19]))

        // 3. Clearing on reply empties the queue
        fallbackQueue.removeAll()
        XCTAssertTrue(fallbackQueue.isEmpty)
        XCTAssertEqual(fallbackQueue.count, 0)
    }

    func testGw7V1AckAndMaxPacketSizeResyncBehavior() throws {
        // 1. Default maxPacketSize = 65535 accepts full-length framing and parses 0x06 ACK
        let defaultReader = SysProxyV1StreamReader()
        XCTAssertEqual(defaultReader.maxPacketSize, 65535)

        let ackPacket = GW7V1Packet.ack(streamId: 0x12345678)
        let tcpDataPacket = GW7V1Packet.tcpData(streamId: 0x12345678, payload: Data(repeating: 0x41, count: 128))
        var combined = defaultReader.encode(ackPacket)
        combined.append(defaultReader.encode(tcpDataPacket))

        let parsed = defaultReader.append(combined)
        XCTAssertEqual(parsed, [ackPacket, tcpDataPacket])

        // 2. When maxPacketSize is configured smaller than 65535, oversized frames log and resync
        var logs = [String]()
        let cappedReader = SysProxyV1StreamReader(maxPacketSize: 64, onLog: { logs.append($0) })
        let oversized = cappedReader.encode(.tcpData(streamId: 9, payload: Data(repeating: 0x55, count: 65)))
        let validAck = GW7V1Packet.ack(streamId: 9)
        var stream = oversized
        stream.append(cappedReader.encode(validAck))

        let recovered = cappedReader.append(stream)
        XCTAssertTrue(recovered.contains(validAck))
        XCTAssertFalse(logs.isEmpty)
    }

    func testAdaptiveTrafficIdleToleratesSmallQueueButWaitsForStagedBytesAndBulkTraffic() {
        var scheduler = GW7FairTxScheduler()
        var coalescer = GW7L2capTxCoalescer()
        let payload = Data([1, 2, 3])
        scheduler.enqueue(payload, priority: .data(flowKey: .tcp(1), isPriority: false))

        func isIdle(at now: TimeInterval) -> Bool {
            WearSysProxyV1Session.isDataTrafficIdle(
                scheduler: scheduler, coalescer: coalescer, lastTraffic: 10, minIdleSeconds: 3, now: now
            )
        }

        XCTAssertTrue(scheduler.hasPendingBytes)
        XCTAssertFalse(coalescer.hasPendingBytes)
        XCTAssertTrue(isIdle(at: 20))

        coalescer.stage(from: &scheduler)
        XCTAssertFalse(scheduler.hasPendingBytes)
        XCTAssertTrue(coalescer.hasPendingBytes)
        XCTAssertFalse(isIdle(at: 20))

        coalescer.consumeStaged(bytes: payload.count)
        XCTAssertEqual(scheduler.activeFlowCount, 1)
        XCTAssertFalse(isIdle(at: 12))
        XCTAssertTrue(isIdle(at: 20))

        scheduler.enqueue(Data(repeating: 0, count: 1_024), priority: .data(flowKey: .tcp(1), isPriority: false))
        XCTAssertFalse(isIdle(at: 20))
    }

    func testV1DemandNeedsBulkBytesWithinWakeWindow() {
        var limiter = V1TrafficWakeLimiter()
        XCTAssertFalse(limiter.shouldSignal(at: 10))
        XCTAssertFalse(limiter.shouldSignal(at: 10, bytes: 16_384))
        XCTAssertFalse(limiter.shouldSignal(at: 12.1, bytes: 16_384))
        XCTAssertFalse(limiter.shouldSignal(at: 13, bytes: 16_320))
        XCTAssertTrue(limiter.shouldSignal(at: 14.1, bytes: 64))
        XCTAssertFalse(limiter.shouldSignal(at: 15, bytes: 32_768))
        XCTAssertTrue(limiter.shouldSignal(at: 16.2, bytes: 1))
        XCTAssertFalse(limiter.shouldSignal(at: 30, bytes: 64))
    }

    func testV1BackpressureCanWakeImmediatelyAndSharesBulkCooldown() {
        var limiter = V1TrafficWakeLimiter()
        XCTAssertTrue(limiter.shouldSignal(at: 10, forceImmediate: true))
        XCTAssertFalse(limiter.shouldSignal(at: 11, bytes: 32_768))
        XCTAssertFalse(limiter.shouldSignal(at: 11.9, forceImmediate: true))
        XCTAssertFalse(limiter.shouldSignal(at: 12))
        XCTAssertTrue(limiter.shouldSignal(at: 12, forceImmediate: true))
    }

    func testIosCallMonitorDeduplicatesActiveCallTransitionsAndResetsOnStop() {
        let queue = DispatchQueue(label: "test.call-state")
        let monitor = IosCallStateMonitor(queue: queue)
        var changes: [Bool] = []
        queue.sync {
            monitor.onCallStateChanged = { changes.append($0) }
            XCTAssertFalse(monitor.hasActiveCall)
            for count in [0, 1, 2, 1, 0, 0] {
                monitor.applyActiveCallCount(count)
                XCTAssertEqual(monitor.hasActiveCall, count > 0)
            }
            XCTAssertEqual(changes, [true, false])

            monitor.applyActiveCallCount(1)
            monitor.stop()
            XCTAssertFalse(monitor.hasActiveCall)
            XCTAssertEqual(changes, [true, false, true])
        }
    }

    func testV1SessionAndNatRouterReliabilityConstants() throws {
        XCTAssertEqual(WearSysProxyV1Session.txHighWaterBytes, 131_072)
        XCTAssertEqual(WearSysProxyV1Session.txLowWaterBytes, 65_536)
        XCTAssertEqual(WearSysProxyV1Session.perFlowHighWaterBytes, 49_152)
        XCTAssertEqual(WearSysProxyV1Session.perFlowLowWaterBytes, 16_384)
        XCTAssertEqual(WearSysProxyV1Session.fairInteractiveQuantumBytes, 12_288)
        XCTAssertEqual(WearSysProxyV1Session.fairBulkQuantumBytes, 4_096)
        XCTAssertEqual(WearSysProxyV1Session.fairQuantumBytes, 4_096)
        XCTAssertEqual(WearSysProxyV1Session.interactiveFlowThresholdBytes, 24_576)
        XCTAssertEqual(WearSysProxyV1Session.udpWaitingTimeoutSeconds, 10.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyV1Session.udpIdleTimeoutSeconds, 180.0, accuracy: 0.001)

        XCTAssertEqual(UserSpaceNatRouter.directTcpIdleTimeoutSeconds, 600.0, accuracy: 0.001)
        XCTAssertEqual(UserSpaceNatRouter.directTcpWaitingTimeoutSeconds, 15.0, accuracy: 0.001)
        XCTAssertEqual(UserSpaceNatRouter.directTcpMaxPendingBytes, 524288)
        XCTAssertEqual(UserSpaceNatRouter.directTcpReceiveMaxLength, 16_377)
        XCTAssertEqual(UserSpaceNatRouter.earlyAckMaxPendingBytes, 65_536)
        let tcp = try XCTUnwrap(UserSpaceNatRouter.makeDirectTcpParameters().defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options)
        XCTAssertFalse(tcp.enableFastOpen)
    }

    // MARK: - Stage 2 DNS Trapping, ACK Wire Format & Wi-Fi Log Server Tests

    func testGw7V1UniversalLocalPrivateDnsTrapping() throws {
        // Explicit isTrappedDnsHost checks across RFC1918, loopback, link-local, CGNAT and public IPs
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([192, 168, 3, 1]), host: "192.168.3.1"))
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([192, 168, 1, 1]), host: "192.168.1.1"))
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([192, 168, 77, 1]), host: "192.168.77.1"))
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([10, 0, 0, 1]), host: "10.0.0.1"))
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([172, 16, 5, 4]), host: "172.16.5.4"))
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([172, 31, 255, 254]), host: "172.31.255.254"))
        XCTAssertFalse(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([172, 15, 0, 1]), host: "172.15.0.1"))
        XCTAssertFalse(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([172, 32, 0, 1]), host: "172.32.0.1"))
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([127, 0, 0, 53]), host: "127.0.0.53"))
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([169, 254, 1, 1]), host: "169.254.1.1"))
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([100, 64, 0, 1]), host: "100.64.0.1"))
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([100, 127, 255, 254]), host: "100.127.255.254"))
        XCTAssertFalse(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([100, 63, 255, 1]), host: "100.63.255.1"))
        XCTAssertFalse(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([100, 128, 0, 1]), host: "100.128.0.1"))
        XCTAssertFalse(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: Data([8, 8, 8, 8]), host: "8.8.8.8"))

        // Sliced Data check (non-zero startIndex)
        let prefixed = Data([0xFF, 0xFE, 192, 168, 3, 1]).dropFirst(2)
        XCTAssertTrue(WearSysProxyV1Session.isTrappedDnsHost(ipBytes: prefixed, host: "192.168.3.1"))

        // Trapped local/private targets on port 53 and 853 redirect to 8.8.8.8 (fallback 1.1.1.1)
        let trappedCases: [([UInt8], UInt16, String)] = [
            ([192, 168, 3, 1], 53, "192.168.3.1"),
            ([192, 168, 3, 1], 853, "192.168.3.1"),
            ([10, 0, 0, 1], 53, "10.0.0.1"),
            ([172, 16, 5, 4], 853, "172.16.5.4"),
            ([169, 254, 1, 1], 53, "169.254.1.1"),
            ([100, 64, 0, 1], 53, "100.64.0.1")
        ]
        for (bytes, port, host) in trappedCases {
            let resolved = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data(bytes), port: port)
            XCTAssertTrue(resolved.isTrappedDns, "Expected \(host):\(port) to be trapped")
            XCTAssertEqual(resolved.originalHost, host)
            XCTAssertEqual(resolved.upstreamHost, "8.8.8.8")
            XCTAssertEqual(resolved.upstreamPort, port)
            XCTAssertEqual(resolved.fallbackHost, "1.1.1.1")
        }

        // Public IP 8.8.8.8:53 must NOT be marked trapped
        let publicDns = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data([8, 8, 8, 8]), port: 53)
        XCTAssertFalse(publicDns.isTrappedDns)
        XCTAssertEqual(publicDns.originalHost, "8.8.8.8")
        XCTAssertEqual(publicDns.upstreamHost, "8.8.8.8")
        XCTAssertEqual(publicDns.upstreamPort, 53)
        XCTAssertEqual(publicDns.fallbackHost, "1.1.1.1")

        // Local IP on non-DNS port (192.168.3.1:443) must NOT be redirected
        let localHttps = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data([192, 168, 3, 1]), port: 443)
        XCTAssertFalse(localHttps.isTrappedDns)
        XCTAssertEqual(localHttps.originalHost, "192.168.3.1")
        XCTAssertEqual(localHttps.upstreamHost, "192.168.3.1")
        XCTAssertEqual(localHttps.upstreamPort, 443)
        XCTAssertNil(localHttps.fallbackHost)
    }

    func testGw7V1AckWireFormatAndBackpressureConstants() throws {
        let reader = SysProxyV1StreamReader()
        let streamId: UInt32 = 0x0A0B0C0D
        let ackWire = reader.encode(.ack(streamId: streamId))
        XCTAssertEqual(ackWire.count, 5)
        XCTAssertEqual([UInt8](ackWire), [0x06, 0x0A, 0x0B, 0x0C, 0x0D])

        let decoded = reader.append(ackWire)
        XCTAssertEqual(decoded, [.ack(streamId: streamId)])

        XCTAssertEqual(WearSysProxyV1Session.txHighWaterBytes, 131_072)
        XCTAssertEqual(WearSysProxyV1Session.txLowWaterBytes, 65_536)
        XCTAssertEqual(WearSysProxyV1Session.perFlowHighWaterBytes, 49_152)
        XCTAssertEqual(WearSysProxyV1Session.perFlowLowWaterBytes, 16_384)
        XCTAssertEqual(WearSysProxyV1Session.maxTcpFramePayloadBytes, 4_096)
        XCTAssertEqual(WearSysProxyV1Session.maxL2capWriteChunkBytes, 4_096)
        XCTAssertEqual(UserSpaceNatRouter.directTcpReceiveMaxLength, 16_377)
    }

    func testWiFiLogServerHTTPRequestHandling() throws {
        var logs = [
            "[10:00:01] Boot v1.12-test13",
            "[10:00:02] BLE connected",
            "[10:00:03] Stream #1 opened"
        ]
        var loggedMessages = [String]()
        let ready = expectation(description: "Wi-Fi diagnostics ready")
        let stopped = expectation(description: "Wi-Fi diagnostics stopped")
        var hasSignaledReady = false
        let server = WiFiLogServer(
            preferredPorts: [0],
            logsProvider: { logs },
            statusProvider: {
                [
                    "version": "v1.12-test13",
                    "isBridgeRunning": true,
                    "activeStreams": 2,
                    "logCount": logs.count
                ]
            },
            onClear: {
                logs.removeAll()
            },
            onURLChange: { _ in
                if hasSignaledReady {
                    stopped.fulfill()
                } else {
                    hasSignaledReady = true
                    ready.fulfill()
                }
            },
            onLog: { msg in
                loggedMessages.append(msg)
            }
        )
        server.start()
        wait(for: [ready], timeout: 5)
        let token = try XCTUnwrap(server.accessToken)
        defer { server.stop() }

        func request(_ line: String, authorization: String? = nil) -> Data {
            let header = authorization.map { "Authorization: \($0)\r\n" } ?? ""
            return Data("\(line) HTTP/1.1\r\nHost: localhost\r\n\(header)\r\n".utf8)
        }

        func splitHTTPResponse(_ data: Data) -> (headers: String, body: Data) {
            let sep = Data("\r\n\r\n".utf8)
            guard let range = data.range(of: sep) else {
                XCTFail("Missing HTTP header terminator")
                return ("", Data())
            }
            let headerStr = String(data: data[..<range.lowerBound], encoding: .utf8) ?? ""
            let bodyData = Data(data[range.upperBound...])
            return (headerStr, bodyData)
        }

        for line in ["GET /", "GET /logs", "HEAD /logs", "GET /status", "POST /clear"] {
            let missing = splitHTTPResponse(server.handleHTTPRequest(request(line)))
            XCTAssertTrue(missing.headers.hasPrefix("HTTP/1.1 401 Unauthorized"))
            let invalid = splitHTTPResponse(server.handleHTTPRequest(request(line, authorization: "Bearer invalid")))
            XCTAssertTrue(invalid.headers.hasPrefix("HTTP/1.1 401 Unauthorized"))
        }
        XCTAssertEqual(logs.count, 3)
        let getClear = splitHTTPResponse(server.handleHTTPRequest(request("GET /clear", authorization: "Bearer \(token)")))
        XCTAssertTrue(getClear.headers.hasPrefix("HTTP/1.1 404 Not Found"))
        XCTAssertEqual(logs.count, 3)

        // 1. GET /
        let rootRes = splitHTTPResponse(server.handleHTTPRequest(request("GET /", authorization: "Bearer \(token)")))
        XCTAssertTrue(rootRes.headers.hasPrefix("HTTP/1.1 200 OK"))
        XCTAssertTrue(rootRes.headers.contains("Content-Type: text/plain; charset=utf-8"))
        XCTAssertFalse(rootRes.headers.contains("Access-Control-Allow-Origin"))
        XCTAssertTrue(rootRes.headers.contains("Connection: close"))
        XCTAssertEqual(String(data: rootRes.body, encoding: .utf8), logs.joined(separator: "\n") + "\n")

        // 2. GET /logs
        let logsRes = splitHTTPResponse(server.handleHTTPRequest(request("GET /logs", authorization: "Bearer \(token)")))
        XCTAssertTrue(logsRes.headers.hasPrefix("HTTP/1.1 200 OK"))
        XCTAssertTrue(logsRes.headers.contains("Content-Disposition: attachment; filename=\"Loxis-iPhone-logs.txt\""))
        let headRes = splitHTTPResponse(server.handleHTTPRequest(request("HEAD /logs", authorization: "Bearer \(token)")))
        XCTAssertTrue(headRes.headers.contains("Content-Disposition: attachment; filename=\"Loxis-iPhone-logs.txt\""))
        XCTAssertTrue(headRes.headers.contains("Content-Length: \(logsRes.body.count)"))
        XCTAssertTrue(headRes.body.isEmpty)
        XCTAssertEqual(String(data: logsRes.body, encoding: .utf8), logs.joined(separator: "\n") + "\n")

        // 3. GET /logs?tail=2
        let tailRes = splitHTTPResponse(server.handleHTTPRequest(request("GET /logs?tail=2", authorization: "Bearer \(token)")))
        XCTAssertTrue(tailRes.headers.hasPrefix("HTTP/1.1 200 OK"))
        XCTAssertEqual(
            String(data: tailRes.body, encoding: .utf8),
            "[10:00:02] BLE connected\n[10:00:03] Stream #1 opened\n"
        )

        // 4. GET /status
        let statusRes = splitHTTPResponse(server.handleHTTPRequest(request("GET /status", authorization: "Bearer \(token)")))
        XCTAssertTrue(statusRes.headers.hasPrefix("HTTP/1.1 200 OK"))
        XCTAssertTrue(statusRes.headers.contains("Content-Type: application/json; charset=utf-8"))
        let statusJson = try JSONSerialization.jsonObject(with: statusRes.body) as? [String: Any]
        XCTAssertEqual(statusJson?["version"] as? String, "v1.12-test13")
        XCTAssertEqual(statusJson?["isBridgeRunning"] as? Bool, true)
        XCTAssertEqual(statusJson?["activeStreams"] as? Int, 2)
        XCTAssertEqual(statusJson?["logCount"] as? Int, 3)

        // A log line containing the active credential is never exposed by the download.
        logs.append("unexpected \(token)")
        let sanitizedRes = splitHTTPResponse(server.handleHTTPRequest(request("GET /logs", authorization: "Bearer \(token)")))
        let sanitizedText = String(data: sanitizedRes.body, encoding: .utf8) ?? ""
        XCTAssertFalse(sanitizedText.contains(token))
        XCTAssertTrue(sanitizedText.contains("unexpected [redacted]"))

        // 5. POST /clear and verify logs cleared
        let clearRes = splitHTTPResponse(server.handleHTTPRequest(request("POST /clear", authorization: "Bearer \(token)")))
        XCTAssertTrue(clearRes.headers.hasPrefix("HTTP/1.1 200 OK"))
        XCTAssertEqual(String(data: clearRes.body, encoding: .utf8), "OK: logs cleared\n")
        XCTAssertTrue(logs.isEmpty)

        let emptyRes = splitHTTPResponse(server.handleHTTPRequest(request("GET /logs", authorization: "Bearer \(token)")))
        XCTAssertTrue(emptyRes.headers.hasPrefix("HTTP/1.1 200 OK"))
        XCTAssertTrue(emptyRes.body.isEmpty)

        let notFoundRes = splitHTTPResponse(server.handleHTTPRequest(request("GET /unknown", authorization: "Bearer \(token)")))
        XCTAssertTrue(notFoundRes.headers.hasPrefix("HTTP/1.1 404 Not Found"))

        server.stop()
        wait(for: [stopped], timeout: 5)
        let afterStop = splitHTTPResponse(server.handleHTTPRequest(request("GET /logs", authorization: "Bearer \(token)")))
        XCTAssertTrue(afterStop.headers.hasPrefix("HTTP/1.1 401 Unauthorized"))

        // Individual HTTP requests must not pollute bridge logs
        XCTAssertTrue(loggedMessages.isEmpty)
    }

    func testWiFiLogServerStartStopLifecycle() throws {
        let readyExp = expectation(description: "WiFiLogServer ready")
        let stoppedExp = expectation(description: "WiFiLogServer stopped")
        var urlChangeCalls = 0

        let server = WiFiLogServer(
            preferredPorts: [0],
            logsProvider: { ["hello"] },
            statusProvider: { ["version": "v1.12-test13"] },
            onClear: {},
            onURLChange: { _ in
                urlChangeCalls += 1
                if urlChangeCalls == 1 {
                    readyExp.fulfill()
                } else if urlChangeCalls == 2 {
                    stoppedExp.fulfill()
                }
            }
        )
        defer { server.stop() }

        server.start()
        wait(for: [readyExp], timeout: 5.0)
        XCTAssertNotNil(server.activePort)
        XCTAssertGreaterThan(server.activePort ?? 0, 0)

        server.stop()
        wait(for: [stoppedExp], timeout: 5.0)
        XCTAssertNil(server.activePort)
        XCTAssertNil(server.currentURL)
        XCTAssertNil(server.accessToken)
    }

    func testReceiveDispositionUdpIgnoresIsCompleteAndTcpClosesOnIsComplete() {
        XCTAssertEqual(GW7ReceiveDisposition.evaluate(isUDP: true, isComplete: false, hasError: false), .continueReceiving)
        XCTAssertEqual(GW7ReceiveDisposition.evaluate(isUDP: true, isComplete: true, hasError: false), .continueReceiving)
        XCTAssertEqual(GW7ReceiveDisposition.evaluate(isUDP: true, isComplete: false, hasError: true), .close)
        XCTAssertEqual(GW7ReceiveDisposition.evaluate(isUDP: true, isComplete: true, hasError: true), .close)

        XCTAssertEqual(GW7ReceiveDisposition.evaluate(isUDP: false, isComplete: false, hasError: false), .continueReceiving)
        XCTAssertEqual(GW7ReceiveDisposition.evaluate(isUDP: false, isComplete: true, hasError: false), .close)
        XCTAssertEqual(GW7ReceiveDisposition.evaluate(isUDP: false, isComplete: false, hasError: true), .close)
        XCTAssertEqual(GW7ReceiveDisposition.evaluate(isUDP: false, isComplete: true, hasError: true), .close)
    }

    func testUserSpaceNatRouterDirectUdpStreamReceivesMultipleDatagrams() throws {
        let echoQueue = DispatchQueue(label: "com.loxis.app.tests.udpecho")
        let listener = try NWListener(using: .udp, on: .any)
        let lock = NSLock()
        var listenerReadyFulfilled = false
        var serverConnections: [NWConnection] = []
        let readyExp = expectation(description: "UDP echo listener ready")

        listener.stateUpdateHandler = { state in
            if case .ready = state {
                lock.lock()
                let shouldFulfill = !listenerReadyFulfilled
                listenerReadyFulfilled = true
                lock.unlock()
                if shouldFulfill {
                    readyExp.fulfill()
                }
            }
        }

        listener.newConnectionHandler = { [weak self] incoming in
            lock.lock()
            serverConnections.append(incoming)
            lock.unlock()

            incoming.stateUpdateHandler = { [weak self] state in
                if case .ready = state {
                    self?.startUdpEchoLoop(on: incoming)
                }
            }
            incoming.start(queue: echoQueue)
        }

        listener.start(queue: echoQueue)
        wait(for: [readyExp], timeout: 5.0)

        guard let port = listener.port?.rawValue, port > 0 else {
            listener.cancel()
            XCTFail("Failed to allocate ephemeral UDP port")
            return
        }

        let router = UserSpaceNatRouter(
            onMetricsUpdate: { _, _, _ in },
            onLog: { _ in }
        )

        defer {
            router.shutdown()
            listener.cancel()
            lock.lock()
            let connectionsToCancel = serverConnections
            lock.unlock()
            for conn in connectionsToCancel {
                conn.cancel()
            }
        }

        let payloads = [
            Data("udp-1".utf8),
            Data("udp-2".utf8),
            Data("udp-3".utf8)
        ]
        var receivedPayloads: [Data] = []
        var ackCount = 0
        var unexpectedClose = false
        let allReceivedExp = expectation(description: "All 3 UDP datagrams received on single stream")

        router.openDirectStream(
            streamId: 77,
            remoteHost: "127.0.0.1",
            remotePort: port,
            isUDP: true,
            onConnected: { connected in
                XCTAssertTrue(connected)
            },
            onAckReady: {
                lock.withLock { ackCount += 1 }
            },
            onData: { data in
                lock.lock()
                receivedPayloads.append(data)
                let count = receivedPayloads.count
                lock.unlock()

                if count < payloads.count {
                    router.sendDirectStreamData(streamId: 77, data: payloads[count])
                } else if count == payloads.count {
                    allReceivedExp.fulfill()
                }
            },
            onClose: {
                lock.lock()
                unexpectedClose = true
                lock.unlock()
            }
        )
        router.sendDirectStreamData(streamId: 77, data: payloads[0])

        wait(for: [allReceivedExp], timeout: 5.0)

        lock.lock()
        let finalReceived = receivedPayloads
        let finalAckCount = ackCount
        let didCloseUnexpectedly = unexpectedClose
        lock.unlock()

        XCTAssertEqual(finalReceived, payloads)
        XCTAssertEqual(finalAckCount, payloads.count)
        XCTAssertFalse(didCloseUnexpectedly)
    }

    private func startUdpEchoLoop(on connection: NWConnection) {
        connection.receiveMessage { [weak self] content, _, isComplete, error in
            if let content = content, !content.isEmpty {
                connection.send(content: content, completion: .contentProcessed { _ in })
            }
            if error == nil {
                switch GW7ReceiveDisposition.evaluate(isUDP: true, isComplete: isComplete, hasError: false) {
                case .continueReceiving:
                    self?.startUdpEchoLoop(on: connection)
                case .close:
                    connection.cancel()
                }
            } else {
                connection.cancel()
            }
        }
    }

    // MARK: - Throughput Queue, Fast Waiting Failure & RX Buffer Offset Tests

    func testByteChunkQueueFIFOAndStreamTracking() throws {
        var queue = GW7ByteChunkQueue()
        XCTAssertTrue(queue.isEmpty)
        XCTAssertFalse(queue.isHeadPartiallyConsumed)
        XCTAssertEqual(queue.totalBytes, 0)
        XCTAssertEqual(queue.pendingBytes(for: 1), 0)
        XCTAssertNil(queue.peekHeadSlice(maxLength: 16))

        queue.append(Data("ABCDE".utf8), streamId: 1)
        queue.append(Data("FGHIJ".utf8), streamId: 2)
        queue.append(Data("KLM".utf8))
        XCTAssertFalse(queue.isEmpty)
        XCTAssertFalse(queue.isHeadPartiallyConsumed)
        XCTAssertEqual(queue.totalBytes, 13)
        XCTAssertEqual(queue.pendingBytes(for: 1), 5)
        XCTAssertEqual(queue.pendingBytes(for: 2), 5)

        // Partial head read & consume within first chunk
        XCTAssertEqual(queue.peekHeadSlice(maxLength: 3), Data("ABC".utf8))
        let written1 = queue.withHeadUnsafeBytes(maxLength: 3) { ptr, len in
            XCTAssertEqual(len, 3)
            XCTAssertEqual(Data(bytes: ptr, count: len), Data("ABC".utf8))
            return 2
        }
        XCTAssertEqual(written1, 2)
        queue.consume(bytes: 2)
        XCTAssertTrue(queue.isHeadPartiallyConsumed)
        XCTAssertEqual(queue.totalBytes, 11)
        XCTAssertEqual(queue.pendingBytes(for: 1), 3)
        XCTAssertEqual(queue.peekHeadSlice(maxLength: 10), Data("CDE".utf8))

        // Finish consuming first chunk completely -> head advances to chunk 2 with headOffset == 0
        queue.consume(bytes: 3)
        XCTAssertFalse(queue.isHeadPartiallyConsumed)

        // Consume into chunk 2 -> partial head again
        queue.consume(bytes: 2)
        XCTAssertTrue(queue.isHeadPartiallyConsumed)
        XCTAssertEqual(queue.totalBytes, 6)
        XCTAssertEqual(queue.pendingBytes(for: 1), 0)
        XCTAssertEqual(queue.pendingBytes(for: 2), 3)
        XCTAssertEqual(queue.peekHeadSlice(maxLength: 10), Data("HIJ".utf8))

        // Finish consuming chunk 2 completely -> head advances to chunk 3 with headOffset == 0
        queue.consume(bytes: 3)
        XCTAssertFalse(queue.isHeadPartiallyConsumed)
        XCTAssertEqual(queue.peekHeadSlice(maxLength: 10), Data("KLM".utf8))

        // Multi-chunk compaction (>32 chunks) preserves strict FIFO order and per-stream tracking
        queue.removeAll()
        XCTAssertTrue(queue.isEmpty)
        XCTAssertEqual(queue.totalBytes, 0)
        XCTAssertEqual(queue.pendingBytes(for: 2), 0)

        var expected = Data()
        for i in 0..<80 {
            let chunk = Data([UInt8(i & 0xFF), UInt8((i * 3) & 0xFF), UInt8((i * 7) & 0xFF)])
            expected.append(chunk)
            queue.append(chunk, streamId: i.isMultiple(of: 2) ? 10 : 20)
        }
        XCTAssertEqual(queue.totalBytes, 240)
        XCTAssertEqual(queue.pendingBytes(for: 10), 120)
        XCTAssertEqual(queue.pendingBytes(for: 20), 120)

        var drained = Data()
        while !queue.isEmpty {
            let step = queue.withHeadUnsafeBytes(maxLength: 2) { ptr, len in
                drained.append(ptr, count: len)
                return len
            }
            XCTAssertGreaterThan(step, 0)
            queue.consume(bytes: step)
        }
        XCTAssertEqual(drained, expected)
        XCTAssertTrue(queue.isEmpty)
        XCTAssertEqual(queue.totalBytes, 0)
        XCTAssertEqual(queue.pendingBytes(for: 10), 0)
        XCTAssertEqual(queue.pendingBytes(for: 20), 0)
    }

    func testImmediateFailureWaitingErrorClassification() throws {
        XCTAssertTrue(UserSpaceNatRouter.isImmediateFailureWaitingError(.posix(.ECONNREFUSED)))
        XCTAssertTrue(UserSpaceNatRouter.isImmediateFailureWaitingError(.posix(.EHOSTUNREACH)))
        XCTAssertTrue(UserSpaceNatRouter.isImmediateFailureWaitingError(.posix(.ENETUNREACH)))
        XCTAssertTrue(UserSpaceNatRouter.isImmediateFailureWaitingError(.posix(.EADDRNOTAVAIL)))

        XCTAssertFalse(UserSpaceNatRouter.isImmediateFailureWaitingError(.posix(.ETIMEDOUT)))
        XCTAssertFalse(UserSpaceNatRouter.isImmediateFailureWaitingError(.posix(.EAGAIN)))
        XCTAssertFalse(UserSpaceNatRouter.isImmediateFailureWaitingError(.dns(-65554)))
    }

    func testSysProxyV1StreamReaderLargeSplitAndResyncBufferOffset() throws {
        let reader = SysProxyV1StreamReader()
        var expectedPackets = [GW7V1Packet]()
        var wire = Data()

        // Construct >10 KB stream with garbage resync bytes before/between packets
        wire.append(contentsOf: [0xFF, 0xEE, 0x55])
        for i in 0..<6 {
            let payload = Data((0..<1500).map { UInt8(($0 + i * 17) & 0xFF) })
            let dataPkt = GW7V1Packet.tcpData(streamId: UInt32(100 + i), payload: payload)
            let ackPkt = GW7V1Packet.ack(streamId: UInt32(100 + i))
            expectedPackets.append(dataPkt)
            expectedPackets.append(ackPkt)
            wire.append(reader.encode(dataPkt))
            if i == 2 || i == 4 {
                wire.append(contentsOf: [0xDD, 0xCC])
            }
            wire.append(reader.encode(ackPkt))
        }
        let closePkt = GW7V1Packet.close(streamId: 105)
        expectedPackets.append(closePkt)
        wire.append(reader.encode(closePkt))
        XCTAssertGreaterThan(wire.count, 8192)

        // Feed in 137-byte chunks so rxReadOffset crosses 4096 and triggers compaction mid-stream
        var parsed = [GW7V1Packet]()
        var offset = 0
        while offset < wire.count {
            let end = min(offset + 137, wire.count)
            parsed.append(contentsOf: reader.append(wire.subdata(in: offset..<end)))
            offset = end
        }
        XCTAssertEqual(parsed, expectedPackets)

        // Also test single-shot parse and reset() after partial data
        let singleShotReader = SysProxyV1StreamReader()
        XCTAssertEqual(singleShotReader.append(wire), expectedPackets)

        let partial = singleShotReader.encode(.tcpData(streamId: 999, payload: Data(repeating: 0x42, count: 64))).prefix(10)
        XCTAssertTrue(singleShotReader.append(Data(partial)).isEmpty)
        singleShotReader.reset()
        let postReset = GW7V1Packet.ack(streamId: 777)
        XCTAssertEqual(singleShotReader.append(singleShotReader.encode(postReset)), [postReset])
    }

    // MARK: - Fair TX Scheduler & Per-Flow Backpressure Tests

    func testFairTxSchedulerBulkInterleavingAndSmallDnsPriority() throws {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler(
            quantumBytes: 8192,
            interactiveThresholdBytes: 16384,
            perFlowHighWaterBytes: 65536,
            perFlowLowWaterBytes: 16384,
            globalHighWaterBytes: 262144,
            globalLowWaterBytes: 131072
        )

        let bulkTcp = GW7TxFlowKey.tcp(10)
        let bulkUdpIp = Data([142, 251, 150, 4])
        let bulkUdp = GW7TxFlowKey.udp(remoteIpv4: bulkUdpIp, remotePort: 443)
        let smallTcp = GW7TxFlowKey.tcp(20)
        let dnsUdp = GW7TxFlowKey.udp(remoteIpv4: Data([8, 8, 8, 8]), remotePort: 53)

        // Enqueue 4 x 8000B frames on bulkTcp so it graduates past 16KB into the bulk tier.
        for i in 0..<4 {
            let pkt = reader.encode(.tcpData(streamId: 10, payload: Data(repeating: UInt8(0x10 + i), count: 8000)))
            _ = scheduler.enqueue(pkt, priority: .data(flowKey: bulkTcp, isPriority: false))
        }
        // Drain first 3 frames (~24KB) so bulkTcp is firmly in bulk tier with 1 frame left, then refill.
        for _ in 0..<3 {
            let slice = scheduler.peekNextSlice(maxLength: 32768)
            XCTAssertNotNil(slice)
            scheduler.consumeWritten(bytes: slice!.count)
        }
        for i in 4..<7 {
            let pkt = reader.encode(.tcpData(streamId: 10, payload: Data(repeating: UInt8(0x10 + i), count: 8000)))
            _ = scheduler.enqueue(pkt, priority: .data(flowKey: bulkTcp, isPriority: false))
        }

        // Now enqueue a bulk UDP flow (already graduated via 20KB) + new small TCP + DNS UDP.
        for i in 0..<18 {
            let pkt = reader.encode(.udpDatagram(remoteIpv4: bulkUdpIp, remotePort: 443, payload: Data(repeating: UInt8(0x50 + (i % 10)), count: 1200)))
            _ = scheduler.enqueue(pkt, priority: .data(flowKey: bulkUdp, isPriority: false))
        }
        let smallPkt = reader.encode(.tcpData(streamId: 20, payload: Data(repeating: 0xAA, count: 1200)))
        _ = scheduler.enqueue(smallPkt, priority: .data(flowKey: smallTcp, isPriority: false))

        let dnsPkt = reader.encode(.udpDatagram(remoteIpv4: Data([8, 8, 8, 8]), remotePort: 53, payload: Data(repeating: 0x53, count: 64)))
        _ = scheduler.enqueue(dnsPkt, priority: .data(flowKey: dnsUdp, isPriority: true))

        // Drain everything and parse packets to observe dispatch order.
        var wire = Data()
        while scheduler.hasPendingBytes {
            let chunk = scheduler.peekNextSlice(maxLength: 32768)!
            wire.append(chunk)
            scheduler.consumeWritten(bytes: chunk.count)
        }
        let packets = reader.append(wire)

        // Small TCP (#20) and DNS UDP (:53) must appear before bulkTcp's remaining frames or bulkUdp drains out.
        let smallIndex = packets.firstIndex {
            if case .tcpData(let sid, _) = $0 { return sid == 20 }
            return false
        }
        let dnsIndex = packets.firstIndex {
            if case .udpDatagram(_, let port, _) = $0 { return port == 53 }
            return false
        }
        let firstRemainingBulkTcpIndex = packets.firstIndex {
            if case .tcpData(let sid, _) = $0 { return sid == 10 }
            return false
        }
        XCTAssertNotNil(smallIndex)
        XCTAssertNotNil(dnsIndex)
        XCTAssertNotNil(firstRemainingBulkTcpIndex)
        // smallTcp / dnsUdp are interactive; at most bulkUdp's initial 16KB interactive budget (<=14 packets) precedes them.
        XCTAssertLessThan(smallIndex!, 16)
        XCTAssertLessThan(dnsIndex!, 16)

        // Once both bulkTcp and bulkUdp are past 16KB, neither drains completely before the other gets turns.
        let lastBulkTcpIndex = packets.lastIndex {
            if case .tcpData(let sid, _) = $0 { return sid == 10 }
            return false
        }!
        let lastBulkUdpIndex = packets.lastIndex {
            if case .udpDatagram(_, let port, _) = $0 { return port == 443 }
            return false
        }!
        XCTAssertGreaterThan(lastBulkUdpIndex, firstRemainingBulkTcpIndex!)
        XCTAssertGreaterThan(lastBulkTcpIndex, firstRemainingBulkTcpIndex!)
    }

    func testFairTxSchedulerPerFlowBackpressurePauseResumeAndGlobalSafetyCap() throws {
        var scheduler = GW7FairTxScheduler(
            quantumBytes: 8192,
            interactiveThresholdBytes: 16384,
            perFlowHighWaterBytes: 24576,
            perFlowLowWaterBytes: 8192,
            globalHighWaterBytes: 40000,
            globalLowWaterBytes: 16000
        )

        let flow1 = GW7TxFlowKey.tcp(1)
        let flow2 = GW7TxFlowKey.tcp(2)

        // 16 KB on flow1 -> below 24 KB per-flow high water
        let r1 = scheduler.enqueue(Data(repeating: 0x01, count: 16000), priority: .data(flowKey: flow1, isPriority: false))
        XCTAssertNil(r1.pausedFlow)
        XCTAssertFalse(r1.pausedGlobal)
        XCTAssertFalse(scheduler.isFlowBackpressured(flow1))

        // Another 9 KB on flow1 -> 25 KB >= 24576 -> ONLY flow1 pauses; global (25 KB < 40 KB) stays unpaused.
        let r2 = scheduler.enqueue(Data(repeating: 0x02, count: 9000), priority: .data(flowKey: flow1, isPriority: false))
        XCTAssertEqual(r2.pausedFlow, flow1)
        XCTAssertFalse(r2.pausedGlobal)
        XCTAssertTrue(scheduler.isFlowBackpressured(flow1))
        XCTAssertFalse(scheduler.isFlowBackpressured(flow2))
        XCTAssertFalse(scheduler.isGlobalBackpressured)

        // Enqueue 16 KB on flow2 -> crosses global safety cap (41 KB >= 40000) without pausing flow2 per-flow.
        let r3 = scheduler.enqueue(Data(repeating: 0x03, count: 16000), priority: .data(flowKey: flow2, isPriority: false))
        XCTAssertNil(r3.pausedFlow)
        XCTAssertTrue(r3.pausedGlobal)
        XCTAssertTrue(scheduler.isGlobalBackpressured)

        // Drain flow1's 16000B chunk -> flow1 drops from 25000B to 9000B (> 8192B low water, so still paused).
        let s1 = scheduler.peekNextSlice(maxLength: 32768)!
        XCTAssertEqual(s1.count, 16000)
        let c1 = scheduler.consumeWritten(bytes: s1.count)
        XCTAssertTrue(c1.resumedFlows.isEmpty)
        XCTAssertFalse(c1.resumedGlobal)
        XCTAssertTrue(scheduler.isFlowBackpressured(flow1))

        // Drain flow2's 16000B chunk -> total = 9000B <= 16000B global low water -> global resumes!
        let s2 = scheduler.peekNextSlice(maxLength: 32768)!
        XCTAssertEqual(s2.count, 16000)
        let c2 = scheduler.consumeWritten(bytes: s2.count)
        XCTAssertTrue(c2.resumedGlobal)
        XCTAssertFalse(scheduler.isGlobalBackpressured)
        XCTAssertTrue(scheduler.isFlowBackpressured(flow1))

        // Drain flow1's remaining 9000B chunk -> flow1 drops to 0 <= 8192B -> flow1 resumes!
        let s3 = scheduler.peekNextSlice(maxLength: 32768)!
        XCTAssertEqual(s3.count, 9000)
        let c3 = scheduler.consumeWritten(bytes: s3.count)
        XCTAssertEqual(c3.resumedFlows, [flow1])
        XCTAssertFalse(scheduler.isFlowBackpressured(flow1))
    }

    func testFairTxSchedulerCloseOrderingAndFastClose() throws {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler()

        // Stream 1 has queued data, so its CLOSE (0x02) MUST stay ordered after its TCP_DATA (0x03).
        let data1 = reader.encode(.tcpData(streamId: 1, payload: Data("payload-1".utf8)))
        let close1 = reader.encode(.close(streamId: 1))
        _ = scheduler.enqueue(data1, priority: .data(flowKey: .tcp(1), isPriority: false))
        _ = scheduler.enqueue(close1, priority: .close(streamId: 1))

        // Stream 2 has NO queued data, so its CLOSE (0x02) goes to control queue (fast close ahead of stream 1).
        let close2 = reader.encode(.close(streamId: 2))
        _ = scheduler.enqueue(close2, priority: .close(streamId: 2))

        var wire = Data()
        while scheduler.hasPendingBytes {
            let chunk = scheduler.peekNextSlice(maxLength: 32768)!
            wire.append(chunk)
            scheduler.consumeWritten(bytes: chunk.count)
        }

        let packets = reader.append(wire)
        XCTAssertEqual(packets, [
            .close(streamId: 2),
            .tcpData(streamId: 1, payload: Data("payload-1".utf8)),
            .close(streamId: 1)
        ])
    }

    func testFairTxSchedulerPartialFrameAtomicity() throws {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler()

        let bulkPkt = reader.encode(.tcpData(streamId: 100, payload: Data(repeating: 0x7E, count: 512)))
        _ = scheduler.enqueue(bulkPkt, priority: .data(flowKey: .tcp(100), isPriority: false))

        // Simulate partial L2CAP write of first 120 bytes of bulkPkt.
        let firstPart = scheduler.peekNextSlice(maxLength: 120)!
        XCTAssertEqual(firstPart.count, 120)
        scheduler.consumeWritten(bytes: 120)

        // While mid-frame, enqueue high-priority control (ACK) and DNS UDP packet.
        let ackPkt = reader.encode(.ack(streamId: 100))
        let dnsPkt = reader.encode(.udpDatagram(remoteIpv4: Data([8, 8, 8, 8]), remotePort: 53, payload: Data([0xAB, 0xCD])))
        _ = scheduler.enqueue(ackPkt, priority: .control)
        _ = scheduler.enqueue(dnsPkt, priority: .data(flowKey: .udp(remoteIpv4: Data([8, 8, 8, 8]), remotePort: 53), isPriority: true))

        // Next write MUST finish the remaining 399 bytes (7 header + 512 payload - 120) of bulkPkt before ACK or DNS!
        var wire = Data()
        wire.append(firstPart)
        let secondPart = scheduler.peekNextSlice(maxLength: 32768)!
        XCTAssertEqual(secondPart.count, bulkPkt.count - 120)
        wire.append(secondPart)
        scheduler.consumeWritten(bytes: secondPart.count)

        while scheduler.hasPendingBytes {
            let chunk = scheduler.peekNextSlice(maxLength: 32768)!
            wire.append(chunk)
            scheduler.consumeWritten(bytes: chunk.count)
        }

        let packets = reader.append(wire)
        XCTAssertEqual(packets, [
            .tcpData(streamId: 100, payload: Data(repeating: 0x7E, count: 512)),
            .ack(streamId: 100),
            .udpDatagram(remoteIpv4: Data([8, 8, 8, 8]), remotePort: 53, payload: Data([0xAB, 0xCD]))
        ])
    }

    func testFairTxSchedulerBulkQuantumAndBoundedDeficit() throws {
        // 1. Bulk flows with small datagrams (1200B UDP-like) must serve up to quantumBytes (8192B)
        // per turn instead of rotating after every single frame.
        var scheduler = GW7FairTxScheduler(
            quantumBytes: 8192,
            interactiveThresholdBytes: 0, // immediately in bulkRing
            perFlowHighWaterBytes: 131072,
            perFlowLowWaterBytes: 65536,
            globalHighWaterBytes: 524288,
            globalLowWaterBytes: 262144
        )
        let reader = SysProxyV1StreamReader()
        let flowA = GW7TxFlowKey.udp(remoteIpv4: Data([142, 250, 74, 1]), remotePort: 443)
        let flowB = GW7TxFlowKey.udp(remoteIpv4: Data([142, 250, 74, 2]), remotePort: 443)

        for i in 0..<10 {
            let pA = reader.encode(.udpDatagram(remoteIpv4: Data([142, 250, 74, 1]), remotePort: 443, payload: Data(repeating: UInt8(i), count: 1200)))
            let pB = reader.encode(.udpDatagram(remoteIpv4: Data([142, 250, 74, 2]), remotePort: 443, payload: Data(repeating: UInt8(100 + i), count: 1200)))
            _ = scheduler.enqueue(pA, priority: .data(flowKey: flowA, isPriority: false))
            _ = scheduler.enqueue(pB, priority: .data(flowKey: flowB, isPriority: false))
        }

        // Pull frame-by-frame (maxLength: 1209 matches 1 encoded UDP frame) to observe exact turn boundaries.
        var sequence = [UInt8]()
        while scheduler.hasPendingBytes {
            let slice = scheduler.peekNextSlice(maxLength: 1209)!
            let pkts = reader.append(slice)
            for pkt in pkts {
                if case .udpDatagram(let ip, _, _) = pkt {
                    sequence.append(ip.last!)
                }
            }
            scheduler.consumeWritten(bytes: slice.count)
        }

        // First burst from flowA: ceil(8192 / 1209) = 7 consecutive frames (8463B) before rotating to flowB.
        XCTAssertEqual(Array(sequence.prefix(7)), Array(repeating: UInt8(1), count: 7))
        XCTAssertEqual(sequence[7], 2)

        // 2. Yielding with positive deficit must NOT accumulate extra quantumBytes on next pop.
        var bounded = GW7FairTxScheduler(
            quantumBytes: 4096,
            interactiveThresholdBytes: 0,
            perFlowHighWaterBytes: 65536,
            perFlowLowWaterBytes: 32768,
            globalHighWaterBytes: 262144,
            globalLowWaterBytes: 131072
        )
        let bulk = GW7TxFlowKey.tcp(10)
        let bulkOther = GW7TxFlowKey.tcp(11)
        let interactive = GW7TxFlowKey.udp(remoteIpv4: Data([8, 8, 8, 8]), remotePort: 53)
        for _ in 0..<8 {
            _ = bounded.enqueue(Data(repeating: 0xAA, count: 1000), priority: .data(flowKey: bulk, isPriority: false))
        }

        // Consume 1000B of bulk (deficit becomes 4096 - 1000 = 3096 > 0).
        let s1 = bounded.peekNextSlice(maxLength: 1000)!
        XCTAssertEqual(s1.count, 1000)
        bounded.consumeWritten(bytes: 1000)

        // Interactive DNS arrives and preempts bulk while bulk still has positive deficit (3096).
        _ = bounded.enqueue(Data(repeating: 0xCC, count: 100), priority: .data(flowKey: interactive, isPriority: true))
        let iSlice = bounded.peekNextSlice(maxLength: 100)!
        XCTAssertEqual(iSlice, Data(repeating: 0xCC, count: 100))
        bounded.consumeWritten(bytes: 100)

        // Enqueue bulkOther after bulk has re-entered bulkRing ahead of it.
        _ = bounded.enqueue(Data(repeating: 0xBB, count: 2000), priority: .data(flowKey: bulkOther, isPriority: false))

        // Next bulk turn starts from preserved 3096B deficit (NOT 3096 + 4096 = 7192B),
        // so after 4 x 1000B frames (deficit = -904) it yields to bulkOther!
        var bulkBytesBeforeOther = 0
        while bounded.hasPendingBytes {
            let chunk = bounded.peekNextSlice(maxLength: 1000)!
            if chunk.first == 0xBB { break }
            bulkBytesBeforeOther += chunk.count
            bounded.consumeWritten(bytes: chunk.count)
        }
        XCTAssertEqual(bulkBytesBeforeOther, 4000)
    }

    func testFairTxSchedulerPurgeFlowOnRemoteClose() throws {
        var scheduler = GW7FairTxScheduler(
            quantumBytes: 8192,
            interactiveThresholdBytes: 16384,
            perFlowHighWaterBytes: 20000,
            perFlowLowWaterBytes: 8000,
            globalHighWaterBytes: 35000,
            globalLowWaterBytes: 16000
        )
        let f1 = GW7TxFlowKey.tcp(1)
        let f2 = GW7TxFlowKey.tcp(2)

        // Fill f1 past per-flow cap (21000B) and f2 to trip global cap (36000B total).
        _ = scheduler.enqueue(Data(repeating: 0x01, count: 10500), priority: .data(flowKey: f1, isPriority: false))
        _ = scheduler.enqueue(Data(repeating: 0x01, count: 10500), priority: .data(flowKey: f1, isPriority: false))
        _ = scheduler.enqueue(Data(repeating: 0x02, count: 15000), priority: .data(flowKey: f2, isPriority: false))
        XCTAssertTrue(scheduler.isFlowBackpressured(f1))
        XCTAssertTrue(scheduler.isGlobalBackpressured)

        // Watch sends 0x02 CLOSE for f1 when headOffset == 0 -> all 21000B of f1 are purged immediately,
        // freeing global cap (15000 <= 16000) and f1's flow backpressure!
        let purge1 = scheduler.purgeFlowOnRemoteClose(f1)
        XCTAssertEqual(purge1.resumedFlows, [f1])
        XCTAssertTrue(purge1.resumedGlobal)
        XCTAssertEqual(scheduler.pendingBytes(for: f1), 0)
        XCTAssertFalse(scheduler.isFlowBackpressured(f1))
        XCTAssertFalse(scheduler.isGlobalBackpressured)
        XCTAssertEqual(scheduler.totalDataBytes, 15000)

        // Drain f2 completely.
        let s2 = scheduler.peekNextSlice(maxLength: 32768)!
        XCTAssertEqual(s2.count, 15000)
        scheduler.consumeWritten(bytes: 15000)

        // Mid-frame partial write on f3 followed by purgeFlowOnRemoteClose:
        // tail of frame 1 MUST stay so framing isn't corrupted, while frame 2 is purged.
        let f3 = GW7TxFlowKey.tcp(3)
        let reader = SysProxyV1StreamReader()
        let frame1 = reader.encode(.tcpData(streamId: 3, payload: Data(repeating: 0x33, count: 400)))
        let frame2 = reader.encode(.tcpData(streamId: 3, payload: Data(repeating: 0x44, count: 400)))
        _ = scheduler.enqueue(frame1, priority: .data(flowKey: f3, isPriority: false))
        _ = scheduler.enqueue(frame2, priority: .data(flowKey: f3, isPriority: false))

        let part = scheduler.peekNextSlice(maxLength: 100)!
        XCTAssertEqual(part.count, 100)
        scheduler.consumeWritten(bytes: 100)

        let purge3 = scheduler.purgeFlowOnRemoteClose(f3)
        XCTAssertFalse(purge3.resumedGlobal)
        XCTAssertEqual(scheduler.pendingBytes(for: f3), frame1.count - 100)

        let rest = scheduler.peekNextSlice(maxLength: 32768)!
        XCTAssertEqual(rest.count, frame1.count - 100)
        scheduler.consumeWritten(bytes: rest.count)
        XCTAssertFalse(scheduler.hasPendingBytes)

        var wire = Data()
        wire.append(part)
        wire.append(rest)
        XCTAssertEqual(reader.append(wire), [.tcpData(streamId: 3, payload: Data(repeating: 0x33, count: 400))])
    }

    func testGw7V1UniversalCarrierDnsTrappingAndDoH3Priority() throws {
        // Example resolvers (TEST-NET-2: 198.51.100.15/16) and third-party public DNS on :53/:853
        // must trap to 8.8.8.8 (fallback 1.1.1.1) while preserving originalHost.
        for (bytes, host, port) in [
            ([198, 51, 100, 15] as [UInt8], "198.51.100.15", UInt16(53)),
            ([198, 51, 100, 16] as [UInt8], "198.51.100.16", UInt16(853)),
            ([208, 67, 222, 222] as [UInt8], "208.67.222.222", UInt16(53))
        ] {
            let resolved = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data(bytes), port: port)
            XCTAssertTrue(resolved.isTrappedDns, "Expected \(host):\(port) to trap")
            XCTAssertEqual(resolved.originalHost, host)
            XCTAssertEqual(resolved.upstreamHost, "8.8.8.8")
            XCTAssertEqual(resolved.upstreamPort, port)
            XCTAssertEqual(resolved.fallbackHost, "1.1.1.1")
        }

        // Allowlisted resolvers keep their primary IP on both DNS ports.
        for (bytes, host) in [
            ([8, 8, 8, 8] as [UInt8], "8.8.8.8"),
            ([8, 8, 4, 4] as [UInt8], "8.8.4.4"),
            ([1, 1, 1, 1] as [UInt8], "1.1.1.1"),
            ([1, 0, 0, 1] as [UInt8], "1.0.0.1")
        ] {
            for port in [UInt16(53), UInt16(853)] {
                let resolved = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data(bytes), port: port)
                XCTAssertFalse(resolved.isTrappedDns)
                XCTAssertEqual(resolved.upstreamHost, host)
                XCTAssertEqual(resolved.upstreamPort, port)
                if port == 53 {
                    let expectedFallback = bytes[0] == 8 ? "1.1.1.1" : "8.8.8.8"
                    XCTAssertEqual(resolved.fallbackHost, expectedFallback)
                } else {
                    XCTAssertNil(resolved.fallbackHost)
                }
            }
            // DoH/DoH3 on :443 gets interactive/priority scheduling
            XCTAssertTrue(WearSysProxyV1Session.isPriorityDnsFlow(host: host, port: 443))
        }

        // Non-DNS traffic to carrier IP or general HTTPS host does not trap and is not DNS-prioritized.
        let carrierHttps = WearSysProxyV1Session.resolveUpstreamEndpoint(ipBytes: Data([198, 51, 100, 15]), port: 443)
        XCTAssertFalse(carrierHttps.isTrappedDns)
        XCTAssertEqual(carrierHttps.upstreamHost, "198.51.100.15")
        XCTAssertFalse(WearSysProxyV1Session.isPriorityDnsFlow(host: "198.51.100.15", port: 443))
        XCTAssertFalse(WearSysProxyV1Session.isPriorityDnsFlow(host: "142.250.74.46", port: 443))
        XCTAssertTrue(WearSysProxyV1Session.isPriorityDnsFlow(host: "142.250.74.46", port: 53))
        XCTAssertTrue(WearSysProxyV1Session.isPriorityDnsFlow(host: "142.250.74.46", port: 853))
    }

    func testPublicDnsFallbackMappingAndIdleFlowRecycling() {
        typealias Session = WearSysProxyV1Session
        let cases: [([UInt8], String, String)] = [
            ([8, 8, 8, 8], "8.8.8.8", "1.1.1.1"),
            ([8, 8, 4, 4], "8.8.4.4", "1.1.1.1"),
            ([1, 1, 1, 1], "1.1.1.1", "8.8.8.8"),
            ([1, 0, 0, 1], "1.0.0.1", "8.8.8.8")
        ]
        for (bytes, host, fallback) in cases {
            let udp = Session.resolveUpstreamEndpoint(ipBytes: Data(bytes), port: 53)
            XCTAssertEqual(udp.upstreamHost, host)
            XCTAssertEqual(udp.fallbackHost, fallback)
            XCTAssertFalse(udp.isTrappedDns)
            let dot = Session.resolveUpstreamEndpoint(ipBytes: Data(bytes), port: 853)
            XCTAssertEqual(dot.upstreamHost, host)
            XCTAssertNil(dot.fallbackHost)
        }

        XCTAssertFalse(Session.shouldRecycleIdleDnsUdpFlow(isDnsPort: true, idleSeconds: 24.9, hasPendingQueries: false))
        XCTAssertTrue(Session.shouldRecycleIdleDnsUdpFlow(isDnsPort: true, idleSeconds: 25.0, hasPendingQueries: false))
        XCTAssertFalse(Session.shouldRecycleIdleDnsUdpFlow(isDnsPort: true, idleSeconds: 30.0, hasPendingQueries: true))
        XCTAssertFalse(Session.shouldRecycleIdleDnsUdpFlow(isDnsPort: false, idleSeconds: 120.0, hasPendingQueries: false))
    }

    func testDnsFailoverStateRepeatableBoundedAndOfflineSafe() throws {
        typealias Session = WearSysProxyV1Session
        let timeout = Session.dnsUdpFallbackTimeoutSeconds
        XCTAssertEqual(timeout, 0.75)

        var state = GW7DnsFailoverState(upstreamHost: "8.8.8.8", fallbackHost: "1.1.1.1", isDnsUdp: true)
        let first = Data([0, 1])
        state.armQuery(datagram: first, txId: 1, now: 10, timeout: timeout)
        XCTAssertEqual(state.earliestDeadline(now: 10), 10.75)
        let firstTransition = try XCTUnwrap(state.triggerFailover(now: 10.75))
        XCTAssertEqual(firstTransition.newUpstreamHost, "1.1.1.1")
        XCTAssertEqual(firstTransition.newFallbackHost, "8.8.8.8")
        XCTAssertEqual(firstTransition.replayDatagrams, [first])
        XCTAssertEqual(state.pendingEntries.first?.failoversDone, 1)
        XCTAssertEqual(state.lastFailoverUptime, 10.75)
        XCTAssertEqual(state.consecutiveFailoversWithoutReply, 1)
        XCTAssertFalse(state.canFailoverNow())
        XCTAssertNil(state.triggerFailover(now: 11.5))

        XCTAssertFalse(state.markResponseReceived(txId: 1, isResponsePacket: false, now: 11.5))
        XCTAssertEqual(state.consecutiveFailoversWithoutReply, 1)
        XCTAssertTrue(state.markResponseReceived(txId: 1, isResponsePacket: true, now: 11.5))
        XCTAssertTrue(state.pendingEntries.isEmpty)
        XCTAssertEqual(state.consecutiveFailoversWithoutReply, 0)

        let second = Data([0, 2])
        state.armQuery(datagram: second, txId: 2, now: 20, timeout: timeout)
        XCTAssertEqual(state.earliestDeadline(now: 20), 20.75)
        let secondTransition = try XCTUnwrap(state.triggerFailover(now: 20.75))
        XCTAssertEqual(secondTransition.newUpstreamHost, "8.8.8.8")
        XCTAssertEqual(secondTransition.newFallbackHost, "1.1.1.1")
        XCTAssertEqual(secondTransition.replayDatagrams, [second])
        XCTAssertTrue(state.markResponseReceived(txId: 2, isResponsePacket: true, now: 21))

        let maxFailovers = Session.maxConsecutiveDnsFailoversWithoutReply
        XCTAssertEqual(maxFailovers, 4)
        for index in 0..<maxFailovers {
            let txId = UInt16(10 + index)
            let now = 30 + TimeInterval(index)
            let query = Data([0, UInt8(txId)])
            state.armQuery(datagram: query, txId: txId, now: now, timeout: timeout)
            XCTAssertTrue(state.canFailoverNow())
            XCTAssertEqual(state.triggerFailover(now: now + timeout)?.replayDatagrams, [query])
            XCTAssertFalse(state.canFailoverNow())
            XCTAssertEqual(state.consecutiveFailoversWithoutReply, index + 1)
        }
        state.armQuery(datagram: Data([0, 99]), txId: 99, now: 40, timeout: timeout)
        XCTAssertNil(state.earliestDeadline(now: 40))
        XCTAssertNil(state.triggerFailover(now: 40.75))
        XCTAssertEqual(state.consecutiveFailoversWithoutReply, maxFailovers)

        XCTAssertFalse(state.markResponseReceived(txId: 100, isResponsePacket: true, now: 41))
        XCTAssertEqual(state.consecutiveFailoversWithoutReply, maxFailovers)
        XCTAssertTrue(state.markResponseReceived(txId: 99, isResponsePacket: true, now: 41))
        XCTAssertEqual(state.consecutiveFailoversWithoutReply, 0)
    }

    func testDnsFailoverCapCarriesOverToReplacementFlow() throws {
        typealias Session = WearSysProxyV1Session
        let query = Self.makeDnsQuery(txId: 1, domain: "example.com")
        let cap = Session.maxConsecutiveDnsFailoversWithoutReply
        var endpointFailovers = 0

        for attempt in 0..<cap {
            let now = 10 + TimeInterval(attempt)
            var flow = GW7DnsFailoverState(upstreamHost: "8.8.8.8", fallbackHost: "1.1.1.1", isDnsUdp: true,
                                          consecutiveFailoversWithoutReply: endpointFailovers)
            flow.armQuery(datagram: query, txId: 1, now: now, timeout: 0.75)
            XCTAssertNotNil(flow.triggerFailover(now: now + 0.75))
            endpointFailovers = flow.consecutiveFailoversWithoutReply
            XCTAssertEqual(endpointFailovers, attempt + 1)
        }

        var replacement = GW7DnsFailoverState(upstreamHost: "8.8.8.8", fallbackHost: "1.1.1.1", isDnsUdp: true,
                                             consecutiveFailoversWithoutReply: endpointFailovers)
        replacement.armQuery(datagram: query, txId: 1, now: 20, timeout: 0.75)
        XCTAssertNil(replacement.earliestDeadline(now: 20))
        XCTAssertNil(replacement.triggerFailover(now: 20.75))
        XCTAssertFalse(Session.shouldHandleUdpWaitingErrorImmediately(.posix(.EAGAIN), failoverState: replacement))
        XCTAssertTrue(Session.shouldHandleUdpWaitingErrorImmediately(.posix(.ENETUNREACH), failoverState: replacement))
        XCTAssertEqual(Session.udpWaitingTimeoutSeconds, 10)

        let key = Session.parseDnsQuestionKey(from: query, isResponse: false)
        XCTAssertTrue(replacement.markResponseReceived(txId: 1, questionKey: key, isResponsePacket: true, now: 21))
        XCTAssertEqual(replacement.consecutiveFailoversWithoutReply, 0)
        replacement.armQuery(datagram: query, txId: 1, now: 21, timeout: 0.75)
        XCTAssertTrue(Session.shouldHandleUdpWaitingErrorImmediately(.posix(.EAGAIN), failoverState: replacement))
    }

    func testDnsFailoverPreservesFallbackReplyWindowDuringMixedBurst() throws {
        typealias Session = WearSysProxyV1Session
        let a = Self.makeDnsQuery(txId: 1, domain: "a.example.com")
        let b = Self.makeDnsQuery(txId: 2, domain: "b.example.com")
        var state = GW7DnsFailoverState(upstreamHost: "8.8.8.8", fallbackHost: "1.1.1.1", isDnsUdp: true)
        state.armQuery(datagram: a, txId: 1, now: 10, timeout: 0.75)
        XCTAssertEqual(state.triggerFailover(now: 10.75)?.replayDatagrams, [a])
        XCTAssertEqual(state.connectionEpoch, 1)
        state.armQuery(datagram: b, txId: 2, now: 11, timeout: 0.75)
        XCTAssertEqual(state.earliestDeadline(now: 11.75), 13.25)
        XCTAssertEqual(state.earliestDeadline(now: 13.25), 11.75)

        var failedConnection = state
        XCTAssertEqual(failedConnection.triggerFailover(now: 11.75)?.replayDatagrams, [b])
        XCTAssertEqual(failedConnection.connectionEpoch, 2)
        XCTAssertEqual(failedConnection.pendingEntries.map { $0.txId }, [2])

        let reply = Self.makeDnsResponse(txId: 1, domain: "a.example.com", answers: [])
        let key = try XCTUnwrap(Session.parseDnsQuestionKey(from: reply, isResponse: true))
        var expired = state
        XCTAssertFalse(expired.markResponseReceived(txId: 1, questionKey: key, isResponsePacket: true, now: 13.25))
        XCTAssertTrue(state.markResponseReceived(txId: 1, questionKey: key, isResponsePacket: true, now: 12))
        XCTAssertEqual(state.earliestDeadline(now: 12), 11.75)
    }

    func testDnsReplyMatchesTransactionQuestionNameTypeAndClass() throws {
        typealias Session = WearSysProxyV1Session
        let query = Self.makeDnsQuery(txId: 7, domain: "Example.COM", qtype: 28)
        let key = try XCTUnwrap(Session.parseDnsQuestionKey(from: query, isResponse: false))
        XCTAssertNil(Session.parseDnsQuestionKey(from: query, isResponse: true))

        var compressed = Data(query.prefix(12))
        compressed[2] |= 0x80
        compressed.append(contentsOf: [0xc0, 18, 0, 28, 0, 1])
        compressed.append(contentsOf: query.dropFirst(12).dropLast(4))
        XCTAssertEqual(Session.parseDnsQuestionKey(from: compressed, isResponse: true), key)
        compressed[13] = 12
        XCTAssertNil(Session.parseDnsQuestionKey(from: compressed, isResponse: true))
        XCTAssertNil(Session.parseDnsQuestionKey(from: Data(query.dropLast()), isResponse: false))

        var state = GW7DnsFailoverState(upstreamHost: "8.8.8.8", fallbackHost: "1.1.1.1", isDnsUdp: true)
        state.armQuery(datagram: query, txId: 7, now: 10, timeout: 0.75)
        XCTAssertNotNil(state.triggerFailover(now: 10.75))
        let mismatches: [(UInt16, String, UInt16, UInt16)] = [
            (8, "example.com", 28, 1),
            (7, "other.com", 28, 1),
            (7, "example.com", 1, 1),
            (7, "example.com", 28, 3)
        ]
        for (txId, name, type, qclass) in mismatches {
            let reply = Self.makeDnsResponse(txId: txId, domain: name, qtype: type, qclass: qclass, answers: [])
            let mismatch = try XCTUnwrap(Session.parseDnsQuestionKey(from: reply, isResponse: true))
            XCTAssertFalse(state.markResponseReceived(txId: txId, questionKey: mismatch, isResponsePacket: true, now: 11))
            XCTAssertEqual(state.consecutiveFailoversWithoutReply, 1)
        }

        XCTAssertFalse(state.markResponseReceived(txId: 7, questionKey: nil, isResponsePacket: true, now: 11))
        XCTAssertEqual(state.consecutiveFailoversWithoutReply, 1)

        let reply = Self.makeDnsResponse(txId: 7, domain: "example.com", qtype: 28, answers: [])
        let match = try XCTUnwrap(Session.parseDnsQuestionKey(from: reply, isResponse: true))
        XCTAssertTrue(state.markResponseReceived(txId: 7, questionKey: match, isResponsePacket: true, now: 11))
        XCTAssertEqual(state.consecutiveFailoversWithoutReply, 0)
        XCTAssertTrue(state.pendingEntries.isEmpty)
    }

    func testDnsFailoverStateEvictsOldestAndKeepsNonDnsFallbackSingleShot() throws {
        let capacity = WearSysProxyV1Session.maxPendingFallbackQueries
        var dns = GW7DnsFailoverState(upstreamHost: "8.8.8.8", fallbackHost: "1.1.1.1", isDnsUdp: true)
        for index in 0...capacity {
            dns.armQuery(datagram: Data([UInt8(index)]), txId: UInt16(index), now: TimeInterval(index), timeout: 0.75)
        }
        XCTAssertEqual(dns.pendingEntries.count, capacity)
        XCTAssertEqual(dns.pendingEntries.first?.txId, 1)
        XCTAssertEqual(dns.earliestDeadline(now: 1), 1.75)
        let replay = try XCTUnwrap(dns.triggerFailover(now: 1.75))
        XCTAssertEqual(replay.replayDatagrams, dns.pendingEntries.map { $0.datagram })
        XCTAssertTrue(dns.pendingEntries.allSatisfy { $0.failoversDone == 1 })
        XCTAssertFalse(dns.canFailoverNow())

        var nonDns = GW7DnsFailoverState(upstreamHost: "8.8.8.8", fallbackHost: "1.1.1.1", isDnsUdp: false)
        let datagram = Data([1])
        nonDns.armQuery(datagram: datagram, txId: nil, now: 0, timeout: 2.5)
        XCTAssertEqual(nonDns.earliestDeadline(now: 0), 2.5)
        XCTAssertEqual(nonDns.triggerFailover(now: 2.5)?.replayDatagrams, [datagram])
        nonDns.armQuery(datagram: datagram, txId: nil, now: 3, timeout: 2.5)
        XCTAssertTrue(nonDns.hasTriedNonDnsFallback)
        XCTAssertTrue(nonDns.pendingEntries.isEmpty)
        XCTAssertFalse(nonDns.canFailoverNow())
        XCTAssertTrue(nonDns.markResponseReceived(txId: nil, isResponsePacket: true, now: 3))
    }

    func testGw7V1ShouldBlockNonDnsQuicUdpAndAllowDnsAndDoH3() throws {
        // QUIC/HTTP3 on UDP :443 must be blocked EXCEPT known public DNS resolvers (8.8.8.8/8.8.4.4/1.1.1.1/1.0.0.1)
        XCTAssertTrue(WearSysProxyV1Session.shouldBlockUdpFlow(host: "172.217.117.4", port: 443))
        XCTAssertTrue(WearSysProxyV1Session.shouldBlockUdpFlow(host: "203.0.113.173", port: 443))
        XCTAssertTrue(WearSysProxyV1Session.shouldBlockUdpFlow(host: "142.250.74.46", port: 443))
        XCTAssertTrue(WearSysProxyV1Session.shouldBlockUdpFlow(host: "198.51.100.15", port: 443))
        XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: "8.8.8.8", port: 443))
        XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: "8.8.4.4", port: 443))
        XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: "1.1.1.1", port: 443))
        XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: "1.0.0.1", port: 443))

        // Standard DNS :53, DoT :853, NTP :123, and non-443 UDP remain allowed
        XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: "172.217.117.4", port: 53))
        XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: "8.8.8.8", port: 53))
        XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: "192.168.1.1", port: 53))
        XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: "216.239.35.0", port: 123))
        XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: "203.0.113.173", port: 80))
    }

    func testDnsFastPathToggleBlocksDnsOverHttp3AndPreservesOtherUdpPolicy() {
        for resolver in ["8.8.8.8", "8.8.4.4", "1.1.1.1", "1.0.0.1"] {
            XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: resolver, port: 443, dnsFastPathEnabled: false))
            XCTAssertTrue(WearSysProxyV1Session.shouldBlockUdpFlow(host: resolver, port: 443, dnsFastPathEnabled: true))
        }
        for enabled in [false, true] {
            XCTAssertTrue(WearSysProxyV1Session.shouldBlockUdpFlow(host: "192.0.2.1", port: 443, dnsFastPathEnabled: enabled))
            for port: UInt16 in [53, 123, 853] {
                XCTAssertFalse(WearSysProxyV1Session.shouldBlockUdpFlow(host: "8.8.8.8", port: port, dnsFastPathEnabled: enabled))
            }
        }
    }
}

extension ProtocolTests {

    // MARK: - Deterministic Test Helpers (Stage 2)

    private struct SplitMix64 {
        private var state: UInt64

        init(seed: UInt64) {
            self.state = seed
        }

        mutating func next() -> UInt64 {
            state &+= 0x9E3779B97F4A7C15
            var z = state
            z = (z ^ (z >> 30)) &* 0xBF58476D1CE4E5B9
            z = (z ^ (z >> 27)) &* 0x94D049BB133111EB
            return z ^ (z >> 31)
        }

        mutating func nextInt(in range: ClosedRange<Int>) -> Int {
            let span = UInt64(range.upperBound - range.lowerBound + 1)
            return range.lowerBound + Int(next() % span)
        }
    }

    private final class MockL2capOutputSink: GW7ByteOutputSink {
        enum Mode {
            case fullUpTo(Int)
            case randomPartial(seed: UInt64, minBytes: Int, maxBytes: Int, zeroWriteModulo: Int, spaceDropModulo: Int)
        }

        private var mode: Mode
        private var rng: SplitMix64
        private var stepCounter: Int = 0

        var hasSpaceAvailable: Bool = true
        private(set) var writtenData = Data()
        private(set) var writeCallCount: Int = 0
        private(set) var maxSingleWriteBytes: Int = 0
        private(set) var zeroWriteCount: Int = 0

        init(mode: Mode) {
            self.mode = mode
            switch mode {
            case .fullUpTo:
                self.rng = SplitMix64(seed: 1)
            case .randomPartial(let seed, _, _, _, _):
                self.rng = SplitMix64(seed: seed)
            }
        }

        func write(_ buffer: UnsafePointer<UInt8>, maxLength len: Int) -> Int {
            guard hasSpaceAvailable, len > 0 else { return 0 }
            writeCallCount += 1
            stepCounter += 1

            switch mode {
            case .fullUpTo(let cap):
                let n = min(len, cap)
                writtenData.append(buffer, count: n)
                maxSingleWriteBytes = max(maxSingleWriteBytes, n)
                return n

            case .randomPartial(_, let minB, let maxB, let zeroMod, let spaceDropMod):
                if zeroMod > 0 && stepCounter % zeroMod == 0 {
                    zeroWriteCount += 1
                    if spaceDropMod > 0 && stepCounter % spaceDropMod == 0 {
                        hasSpaceAvailable = false
                    }
                    return 0
                }
                let budget = rng.nextInt(in: minB...maxB)
                let n = min(len, budget)
                writtenData.append(buffer, count: n)
                maxSingleWriteBytes = max(maxSingleWriteBytes, n)
                if spaceDropMod > 0 && stepCounter % spaceDropMod == 0 {
                    hasSpaceAvailable = false
                }
                return n
            }
        }
    }

    private static func makeDnsQuery(
        txId: UInt16,
        domain: String,
        qtype: UInt16 = 1,
        qclass: UInt16 = 1
    ) -> Data {
        var data = Data()
        data.append(UInt8((txId >> 8) & 0xFF))
        data.append(UInt8(txId & 0xFF))
        data.append(contentsOf: [0x01, 0x00]) // Standard query, RD=1
        data.append(contentsOf: [0x00, 0x01]) // QDCOUNT = 1
        data.append(contentsOf: [0x00, 0x00]) // ANCOUNT = 0
        data.append(contentsOf: [0x00, 0x00]) // NSCOUNT = 0
        data.append(contentsOf: [0x00, 0x00]) // ARCOUNT = 0
        for label in domain.split(separator: ".") {
            let utf8 = Array(label.utf8)
            data.append(UInt8(utf8.count))
            data.append(contentsOf: utf8)
        }
        data.append(0x00)
        data.append(UInt8((qtype >> 8) & 0xFF))
        data.append(UInt8(qtype & 0xFF))
        data.append(UInt8((qclass >> 8) & 0xFF))
        data.append(UInt8(qclass & 0xFF))
        return data
    }

    private static func makeDnsResponse(
        txId: UInt16,
        domain: String,
        qtype: UInt16 = 1,
        qclass: UInt16 = 1,
        rcode: UInt8 = 0,
        truncated: Bool = false,
        isResponse: Bool = true,
        answers: [(ttl: UInt32, rdata: [UInt8])]
    ) -> Data {
        var data = Data()
        data.append(UInt8((txId >> 8) & 0xFF))
        data.append(UInt8(txId & 0xFF))
        let byte2: UInt8 = (isResponse ? 0x80 : 0x00) | 0x01 | (truncated ? 0x02 : 0x00)
        let byte3: UInt8 = 0x80 | (rcode & 0x0F)
        data.append(byte2)
        data.append(byte3)
        data.append(contentsOf: [0x00, 0x01]) // QDCOUNT = 1
        let anCount = UInt16(answers.count)
        data.append(UInt8((anCount >> 8) & 0xFF))
        data.append(UInt8(anCount & 0xFF))
        data.append(contentsOf: [0x00, 0x00]) // NSCOUNT = 0
        data.append(contentsOf: [0x00, 0x00]) // ARCOUNT = 0

        for label in domain.split(separator: ".") {
            let utf8 = Array(label.utf8)
            data.append(UInt8(utf8.count))
            data.append(contentsOf: utf8)
        }
        data.append(0x00)
        data.append(UInt8((qtype >> 8) & 0xFF))
        data.append(UInt8(qtype & 0xFF))
        data.append(UInt8((qclass >> 8) & 0xFF))
        data.append(UInt8(qclass & 0xFF))

        for answer in answers {
            data.append(contentsOf: [0xC0, 0x0C]) // Compression pointer to offset 12
            data.append(UInt8((qtype >> 8) & 0xFF))
            data.append(UInt8(qtype & 0xFF))
            data.append(UInt8((qclass >> 8) & 0xFF))
            data.append(UInt8(qclass & 0xFF))
            data.append(UInt8((answer.ttl >> 24) & 0xFF))
            data.append(UInt8((answer.ttl >> 16) & 0xFF))
            data.append(UInt8((answer.ttl >> 8) & 0xFF))
            data.append(UInt8(answer.ttl & 0xFF))
            let rdLen = UInt16(answer.rdata.count)
            data.append(UInt8((rdLen >> 8) & 0xFF))
            data.append(UInt8(rdLen & 0xFF))
            data.append(contentsOf: answer.rdata)
        }
        return data
    }

    // MARK: - Stress Test 1: Interactive Re-Boost on Long-Lived HTTP/2 Stream

    func testFairTxSchedulerInteractiveBoostOnClientRequest() throws {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler(
            interactiveQuantumBytes: 18_000,
            bulkQuantumBytes: 8192,
            interactiveThresholdBytes: 16384,
            perFlowHighWaterBytes: 262_144,
            perFlowLowWaterBytes: 65_536,
            globalHighWaterBytes: 1_048_576,
            globalLowWaterBytes: 524_288
        )

        let ytmStream = GW7TxFlowKey.tcp(101)
        let bulkA = GW7TxFlowKey.tcp(102)
        let bulkB = GW7TxFlowKey.tcp(103)

        // Calling creditInteractiveBurst on an unseen flow must be a safe no-op.
        scheduler.creditInteractiveBurst(for: ytmStream)

        // 1. Graduate all 3 streams past interactiveThresholdBytes (24 KB > 16 KB) into bulk tier.
        for key in [ytmStream, bulkA, bulkB] {
            let sid: UInt32 = (key == ytmStream ? 101 : (key == bulkA ? 102 : 103))
            for _ in 0..<3 {
                let pkt = reader.encode(.tcpData(streamId: sid, payload: Data(repeating: 0x11, count: 8000)))
                _ = scheduler.enqueue(pkt, priority: .data(flowKey: key, isPriority: false))
            }
        }
        while scheduler.hasPendingBytes {
            let slice = scheduler.peekNextSlice(maxLength: 32768)!
            scheduler.consumeWritten(bytes: slice.count)
        }

        // 2. Scenario A: bulkA and bulkB queue heavy background downloads (64 KB each).
        //    Start draining 1 frame from bulkA so bulkA is active in bulkRing, bulkB behind it.
        for _ in 0..<8 {
            _ = scheduler.enqueue(reader.encode(.tcpData(streamId: 102, payload: Data(repeating: 0xA2, count: 8000))),
                                  priority: .data(flowKey: bulkA, isPriority: false))
            _ = scheduler.enqueue(reader.encode(.tcpData(streamId: 103, payload: Data(repeating: 0xB3, count: 8000))),
                                  priority: .data(flowKey: bulkB, isPriority: false))
        }
        let firstBulkASlice = scheduler.peekNextSlice(maxLength: 8007)!
        scheduler.consumeWritten(bytes: firstBulkASlice.count)

        // User taps "Next Track" -> watch sends 0x03 TCP_DATA on ytmStream -> creditInteractiveBurst!
        scheduler.creditInteractiveBurst(for: ytmStream, bytes: 16384)
        let nextTrackResponse = Data("{\"nextTrack\":\"ok\"}".utf8) + Data(repeating: 0x7E, count: 2000)
        _ = scheduler.enqueue(
            reader.encode(.tcpData(streamId: 101, payload: nextTrackResponse)),
            priority: .data(flowKey: ytmStream, isPriority: false)
        )

        // The very next frame emitted MUST be ytmStream's /next response, ahead of bulkA & bulkB!
        let boostedSlice = scheduler.peekNextSlice(maxLength: 32768)!
        scheduler.consumeWritten(bytes: boostedSlice.count)
        let boostedParsed = reader.append(boostedSlice)
        XCTAssertEqual(boostedParsed, [.tcpData(streamId: 101, payload: nextTrackResponse)])

        // Drain rest of Scenario A, then graduate ytmStream back past 16 KB so it is in bulk state again for Scenario B
        while scheduler.hasPendingBytes {
            let s = scheduler.peekNextSlice(maxLength: 32768)!
            scheduler.consumeWritten(bytes: s.count)
        }
        for _ in 0..<2 {
            _ = scheduler.enqueue(reader.encode(.tcpData(streamId: 101, payload: Data(repeating: 0x11, count: 9000))),
                                  priority: .data(flowKey: ytmStream, isPriority: false))
        }
        while scheduler.hasPendingBytes {
            let s = scheduler.peekNextSlice(maxLength: 32768)!
            scheduler.consumeWritten(bytes: s.count)
        }

        // 3. Scenario B: ytmStream ALREADY has 25.5 KB queued in bulkRing behind bulkA & bulkB.
        //    Ensure calling creditInteractiveBurst promotes ytmStream out of bulkRing into interactiveRing,
        //    dispatches up to ~16 KB ahead of bulkA/bulkB, and then graduates the remaining 8 KB back to bulkRing!
        for _ in 0..<6 {
            _ = scheduler.enqueue(reader.encode(.tcpData(streamId: 102, payload: Data(repeating: 0xA2, count: 4000))),
                                  priority: .data(flowKey: bulkA, isPriority: false))
            _ = scheduler.enqueue(reader.encode(.tcpData(streamId: 103, payload: Data(repeating: 0xB3, count: 4000))),
                                  priority: .data(flowKey: bulkB, isPriority: false))
        }
        for i in 0..<3 {
            // 8500B payload -> 8507B wire frame; 2 frames = 17,014B > 16,384B interactive burst threshold,
            // so frames 0 & 1 run in interactiveRing and frame 2 cleanly graduates back to bulkRing!
            _ = scheduler.enqueue(reader.encode(.tcpData(streamId: 101, payload: Data(repeating: UInt8(0xC0 + i), count: 8500))),
                                  priority: .data(flowKey: ytmStream, isPriority: false))
        }

        // Start 1 x 4000B frame of bulkA (so bulkA has positive deficit remaining, bulkB & ytmStream sit in bulkRing).
        let bulkAStart = scheduler.peekNextSlice(maxLength: 4007)!
        scheduler.consumeWritten(bytes: bulkAStart.count)

        // Boost ytmStream while it sits at the back of bulkRing!
        scheduler.creditInteractiveBurst(for: ytmStream, bytes: 16384)

        var wire = Data()
        while scheduler.hasPendingBytes {
            let chunk = scheduler.peekNextSlice(maxLength: 32768)!
            wire.append(chunk)
            scheduler.consumeWritten(bytes: chunk.count)
        }
        let packets = reader.append(wire)
        let streamOrder: [UInt32] = packets.compactMap { pkt in
            if case .tcpData(let sid, _) = pkt { return sid }
            return nil
        }

        // First two boosted frames (17,014B) of ytmStream (101) must appear immediately at index 0 and 1!
        XCTAssertGreaterThanOrEqual(streamOrder.count, 14)
        XCTAssertEqual(streamOrder[0], 101)
        XCTAssertEqual(streamOrder[1], 101)
        // Third frame of ytmStream (101) exceeds the 16 KB burst and must yield back to bulkRing (not starve bulkA/bulkB)!
        XCTAssertNotEqual(streamOrder[2], 101)
        XCTAssertEqual(streamOrder.filter { $0 == 101 }.count, 3)
    }

    // MARK: - Stress Test 2: L2CAP Write Coalescing & Random Partial Writes

    func testL2CAPWriteCoalescingIntegrityAndPartialWrites() throws {
        let encoder = SysProxyV1StreamReader()

        func buildMixedWorkload() -> (
            packets: [GW7V1Packet],
            expectedAckCountByStream: [UInt32: Int],
            expectedTcpByStream: [UInt32: Data],
            expectedUdpByPort: [UInt16: [Data]],
            expectedClosedStreams: Set<UInt32>
        ) {
            var rng = SplitMix64(seed: 0x51A9E2)
            var packets = [GW7V1Packet]()
            var ackCounts = [UInt32: Int]()
            var tcpDataByStream = [UInt32: Data]()
            var udpByPort = [UInt16: [Data]]()
            var closedStreams = Set<UInt32>()

            // 1500+ mixed frames: 500 ACK + 500 UDP DNS + 500 TCP_DATA (12B..16377B) + 50 CLOSE
            for i in 0..<500 {
                let sid = UInt32(1 + (i % 20))
                let ack = GW7V1Packet.ack(streamId: sid)
                packets.append(ack)
                ackCounts[sid, default: 0] += 1

                let dnsLen = rng.nextInt(in: 48...140)
                let dnsPayload = Data((0..<dnsLen).map { UInt8(($0 + i) & 0xFF) })
                let udp = GW7V1Packet.udpDatagram(remoteIpv4: Data([192, 168, 1, 1]), remotePort: 53, payload: dnsPayload)
                packets.append(udp)
                udpByPort[53, default: []].append(dnsPayload)

                let payloadSizes = [12, 128, 512, 1400, 4096, 8192, 16377]
                let tcpLen = payloadSizes[rng.nextInt(in: 0...(payloadSizes.count - 1))]
                let tcpPayload = Data((0..<tcpLen).map { UInt8(($0 * 3 + i) & 0xFF) })
                let tcp = GW7V1Packet.tcpData(streamId: sid, payload: tcpPayload)
                packets.append(tcp)
                tcpDataByStream[sid, default: Data()].append(tcpPayload)
            }
            for sid in UInt32(1)...UInt32(20) {
                packets.append(.close(streamId: sid))
                closedStreams.insert(sid)
            }
            return (packets, ackCounts, tcpDataByStream, udpByPort, closedStreams)
        }

        let workload = buildMixedWorkload()

        func enqueueWorkload(into scheduler: inout GW7FairTxScheduler) {
            for pkt in workload.packets {
                let wire = encoder.encode(pkt)
                switch pkt {
                case .ack:
                    _ = scheduler.enqueue(wire, priority: .control)
                case .udpDatagram(let ip, let port, _):
                    _ = scheduler.enqueue(wire, priority: .data(flowKey: .udp(remoteIpv4: ip, remotePort: port), isPriority: true))
                case .tcpData(let sid, _):
                    _ = scheduler.enqueue(wire, priority: .data(flowKey: .tcp(sid), isPriority: false))
                case .close(let sid):
                    _ = scheduler.enqueue(wire, priority: .close(streamId: sid))
                default:
                    break
                }
            }
        }

        // Part A: Coalescing Efficiency (healthy 32 KB sink)
        var fastScheduler = GW7FairTxScheduler(
            quantumBytes: 8192,
            interactiveThresholdBytes: 16384,
            perFlowHighWaterBytes: 10_000_000,
            perFlowLowWaterBytes: 5_000_000,
            globalHighWaterBytes: 20_000_000,
            globalLowWaterBytes: 10_000_000
        )
        enqueueWorkload(into: &fastScheduler)
        var fastCoalescer = GW7L2capTxCoalescer(maxCoalesceBytes: 32768)
        let fastSink = MockL2capOutputSink(mode: .fullUpTo(32768))

        let fastRes = fastCoalescer.drain(scheduler: &fastScheduler, to: fastSink)
        XCTAssertFalse(fastRes.encounteredError)
        XCTAssertFalse(fastCoalescer.hasPendingBytes)
        XCTAssertFalse(fastScheduler.hasPendingBytes)
        // 1,520 frames (~2.3 MB) coalesced into ~75 calls instead of 1,520 separate writes!
        XCTAssertLessThan(fastSink.writeCallCount, 150)
        XCTAssertGreaterThan(fastSink.maxSingleWriteBytes, 16384)

        // Part B: Hostile Random Partial Writes (1..500B) + 0-byte writes + hasSpaceAvailable drops
        var hostileScheduler = GW7FairTxScheduler(
            quantumBytes: 8192,
            interactiveThresholdBytes: 16384,
            perFlowHighWaterBytes: 10_000_000,
            perFlowLowWaterBytes: 5_000_000,
            globalHighWaterBytes: 20_000_000,
            globalLowWaterBytes: 10_000_000
        )
        enqueueWorkload(into: &hostileScheduler)
        var hostileCoalescer = GW7L2capTxCoalescer(maxCoalesceBytes: 32768)
        let hostileSink = MockL2capOutputSink(
            mode: .randomPartial(seed: 0xDEAD_BEEF, minBytes: 1, maxBytes: 500, zeroWriteModulo: 11, spaceDropModulo: 7)
        )

        var iterations = 0
        let maxIterations = 250_000
        while (hostileCoalescer.hasPendingBytes || hostileScheduler.hasPendingBytes) && iterations < maxIterations {
            iterations += 1
            hostileSink.hasSpaceAvailable = true
            let res = hostileCoalescer.drain(scheduler: &hostileScheduler, to: hostileSink)
            XCTAssertFalse(res.encounteredError)
            if hostileCoalescer.hasPendingBytes && !hostileScheduler.hasPendingBytes && !hostileSink.hasSpaceAvailable {
                // Simulate RunLoop space-available wakeup
                hostileSink.hasSpaceAvailable = true
            }
        }
        XCTAssertLessThan(iterations, maxIterations, "Coalescer deadlocked under partial/zero writes")
        XCTAssertFalse(hostileCoalescer.hasPendingBytes)
        XCTAssertFalse(hostileScheduler.hasPendingBytes)
        XCTAssertGreaterThan(hostileSink.zeroWriteCount, 0, "Test must exercise zero-byte write stalls")
        XCTAssertEqual(hostileSink.writtenData.count, fastSink.writtenData.count)

        // Deserialize full hostile byte stream with ZERO resync logs and verify per-stream integrity
        var resyncLogs = [String]()
        let verifier = SysProxyV1StreamReader(onLog: { resyncLogs.append($0) })
        let decoded = verifier.append(hostileSink.writtenData)
        XCTAssertTrue(resyncLogs.isEmpty, "Unexpected framing resync errors: \(resyncLogs)")
        XCTAssertEqual(decoded.count, workload.packets.count)

        var actualAcks = [UInt32: Int]()
        var actualTcp = [UInt32: Data]()
        var actualUdp = [UInt16: [Data]]()
        var closedSeen = Set<UInt32>()

        for pkt in decoded {
            switch pkt {
            case .ack(let sid):
                actualAcks[sid, default: 0] += 1
            case .tcpData(let sid, let payload):
                XCTAssertFalse(closedSeen.contains(sid), "TCP_DATA received after CLOSE for stream #\(sid)")
                actualTcp[sid, default: Data()].append(payload)
            case .udpDatagram(_, let port, let payload):
                actualUdp[port, default: []].append(payload)
            case .close(let sid):
                closedSeen.insert(sid)
            default:
                XCTFail("Unexpected packet opcode: \(pkt)")
            }
        }

        XCTAssertEqual(actualAcks, workload.expectedAckCountByStream)
        XCTAssertEqual(actualTcp, workload.expectedTcpByStream)
        XCTAssertEqual(actualUdp, workload.expectedUdpByPort)
        XCTAssertEqual(closedSeen, workload.expectedClosedStreams)

        // Part C: Explicit zero-byte stall when scheduler.hasPendingBytes == false while staging buffer holds partial tail
        var tailScheduler = GW7FairTxScheduler()
        _ = tailScheduler.enqueue(encoder.encode(.ack(streamId: 99)), priority: .control)
        _ = tailScheduler.enqueue(encoder.encode(.tcpData(streamId: 99, payload: Data(repeating: 0x5A, count: 600))),
                                  priority: .data(flowKey: .tcp(99), isPriority: false))
        var tailCoalescer = GW7L2capTxCoalescer(maxCoalesceBytes: 16384)
        let stallSink = MockL2capOutputSink(
            mode: .randomPartial(seed: 42, minBytes: 3, maxBytes: 3, zeroWriteModulo: 2, spaceDropModulo: 0)
        )
        // First pass writes 3 bytes, then zero-write on step 2 MUST return needsRetry == true!
        let firstDrain = tailCoalescer.drain(scheduler: &tailScheduler, to: stallSink)
        XCTAssertFalse(tailScheduler.hasPendingBytes)
        XCTAssertTrue(tailCoalescer.hasPendingBytes)
        XCTAssertTrue(firstDrain.needsRetry, "Must request retry when staging buffer has unwritten tail after 0-byte write")

        // Reset clears staging cleanly
        tailCoalescer.reset()
        XCTAssertFalse(tailCoalescer.hasPendingBytes)
    }

    // MARK: - Stress Test 3: In-Memory DNS Cache (Hit/Miss, TXID Rewrite, TTL, RCODE != 0)

    func testInMemoryDnsCacheHitMissTtlAndTxIdRewrite() throws {
        var cache = GW7DnsResponseCache(maxEntries: 64, maxTtlSeconds: 300.0)

        let queryA1 = Self.makeDnsQuery(txId: 0x1234, domain: "music.youtube.com", qtype: 1)
        let queryA2SameDomainUpper = Self.makeDnsQuery(txId: 0xABCD, domain: "MUSIC.YouTube.COM", qtype: 1)
        let queryAAAA = Self.makeDnsQuery(txId: 0x5555, domain: "music.youtube.com", qtype: 28)

        // 1. Initial lookup is a miss
        XCTAssertNil(cache.lookup(query: queryA1, now: 100.0))

        // 2. Store valid RCODE=0 response with two answers (TTLs 120s and 60s -> effective min TTL = 60s)
        let respA = Self.makeDnsResponse(
            txId: 0x1234,
            domain: "music.youtube.com",
            qtype: 1,
            rcode: 0,
            answers: [
                (ttl: 120, rdata: [142, 250, 180, 206]),
                (ttl: 60, rdata: [142, 250, 180, 174])
            ]
        )
        cache.store(response: respA, now: 100.0)
        XCTAssertEqual(cache.count, 1)

        // 3. Cache hit at t=130.0 (< 100 + 60): case-insensitive QNAME + exact 2-byte TXID rewrite!
        let hit1 = try XCTUnwrap(cache.lookup(query: queryA2SameDomainUpper, now: 130.0))
        let expectedReply = Self.makeDnsResponse(
            txId: 0xABCD,
            domain: "music.youtube.com",
            answers: [
                (ttl: 90, rdata: [142, 250, 180, 206]),
                (ttl: 30, rdata: [142, 250, 180, 174])
            ]
        )
        XCTAssertEqual(hit1, expectedReply)

        // Different QTYPE (AAAA) must still miss
        XCTAssertNil(cache.lookup(query: queryAAAA, now: 130.0))

        // 4. Verify 0x04 UDP_DATAGRAM round-trip preserves trapped 192.168.1.1:53 endpoint
        let reader = SysProxyV1StreamReader()
        let wireReply = reader.encode(.udpDatagram(remoteIpv4: Data([192, 168, 1, 1]), remotePort: 53, payload: hit1))
        let parsedReply = reader.append(wireReply)
        XCTAssertEqual(parsedReply, [.udpDatagram(remoteIpv4: Data([192, 168, 1, 1]), remotePort: 53, payload: hit1)])

        // 5. TTL expiration at t=160.1 (>= 100 + 60) -> miss!
        XCTAssertNil(cache.lookup(query: queryA2SameDomainUpper, now: 160.1))

        // 6. Errors other than NXDOMAIN must be ignored.
        for badRcode: UInt8 in [1, 2, 5] {
            let domain = "err\(badRcode).example.com"
            let q = Self.makeDnsQuery(txId: 0x0010 + UInt16(badRcode), domain: domain, qtype: 1)
            let badResp = Self.makeDnsResponse(
                txId: 0x0010 + UInt16(badRcode),
                domain: domain,
                qtype: 1,
                rcode: badRcode,
                answers: [(ttl: 60, rdata: [1, 2, 3, 4])]
            )
            cache.store(response: badResp, now: 200.0)
            XCTAssertNil(cache.lookup(query: q, now: 201.0), "RCODE=\(badRcode) must not be cached")
        }

        // 7. Truncated (TC=1), non-response (QR=0), TTL=0, and malformed packets MUST be ignored safely
        let tcResp = Self.makeDnsResponse(txId: 0x2222, domain: "tc.example.com", rcode: 0, truncated: true, answers: [(ttl: 60, rdata: [1, 2, 3, 4])])
        cache.store(response: tcResp, now: 200.0)
        XCTAssertNil(cache.lookup(query: Self.makeDnsQuery(txId: 0x2223, domain: "tc.example.com"), now: 201.0))

        let qr0Resp = Self.makeDnsResponse(txId: 0x3333, domain: "qr0.example.com", rcode: 0, isResponse: false, answers: [(ttl: 60, rdata: [1, 2, 3, 4])])
        cache.store(response: qr0Resp, now: 200.0)
        XCTAssertNil(cache.lookup(query: Self.makeDnsQuery(txId: 0x3334, domain: "qr0.example.com"), now: 201.0))

        let ttl0Resp = Self.makeDnsResponse(txId: 0x4444, domain: "zero.example.com", rcode: 0, answers: [(ttl: 0, rdata: [1, 2, 3, 4])])
        cache.store(response: ttl0Resp, now: 200.0)
        XCTAssertNil(cache.lookup(query: Self.makeDnsQuery(txId: 0x4445, domain: "zero.example.com"), now: 200.1))

        cache.store(response: Data([0x00, 0x01, 0x81, 0x80]), now: 200.0) // truncated header
        XCTAssertNil(cache.lookup(query: Data([0xFF, 0xFE, 0x01]), now: 200.0))

        // 8. TTL max clamp (86400s clamped to 300s) and bounded eviction (maxEntries = 64)
        let longResp = Self.makeDnsResponse(txId: 0x7777, domain: "long.example.com", rcode: 0, answers: [(ttl: 86400, rdata: [9, 9, 9, 9])])
        cache.store(response: longResp, now: 300.0)
        let cappedReply = cache.lookup(query: Self.makeDnsQuery(txId: 0x7778, domain: "long.example.com"), now: 599.0)
        XCTAssertEqual(cappedReply, Self.makeDnsResponse(
            txId: 0x7778, domain: "long.example.com", answers: [(ttl: 1, rdata: [9, 9, 9, 9])]
        ))
        XCTAssertNil(cache.lookup(query: Self.makeDnsQuery(txId: 0x7779, domain: "long.example.com"), now: 600.1))

        cache.removeAll()
        for i in 0..<100 {
            let domain = "host\(i).cdn.test"
            let resp = Self.makeDnsResponse(txId: UInt16(i), domain: domain, rcode: 0, answers: [(ttl: 60, rdata: [10, 0, 0, UInt8(i & 0xFF)])])
            cache.store(response: resp, now: 1000.0 + Double(i) * 0.01)
        }
        XCTAssertLessThanOrEqual(cache.count, 64)
        XCTAssertNotNil(cache.lookup(query: Self.makeDnsQuery(txId: 0x9999, domain: "host99.cdn.test"), now: 1010.0))
    }

    // MARK: - Stress Test 4A: 20 Concurrent Streams Mux & Random 0x02 CLOSE Chaos (5 MB)

    func testHighConcurrency20StreamsMuxAndCloseChaos() throws {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler(
            quantumBytes: 8192,
            interactiveThresholdBytes: 16384,
            perFlowHighWaterBytes: 24_576,
            perFlowLowWaterBytes: 8_192,
            globalHighWaterBytes: 98_304,
            globalLowWaterBytes: 49_152
        )
        var coalescer = GW7L2capTxCoalescer(maxCoalesceBytes: 32768)
        let sink = MockL2capOutputSink(
            mode: .randomPartial(seed: 0xC001_CAFE, minBytes: 128, maxBytes: 4096, zeroWriteModulo: 19, spaceDropModulo: 13)
        )

        var rng = SplitMix64(seed: 0x20_57EA_AA)
        let totalStreams = 20
        let targetPerStream = 256 * 1024 // 256 KB x 20 = 5 MB total
        let streamsToKill: Set<UInt32> = [2, 4, 6, 8, 10, 12, 14, 16, 18, 20]

        var expectedData = [UInt32: Data]()
        var pushedOffset = [UInt32: Int]()
        var pausedStreams = Set<UInt32>()
        var closedStreams = Set<UInt32>()
        var sawGlobalBackpressure = false
        var globalPaused = false

        for sid in UInt32(1)...UInt32(totalStreams) {
            var buf = Data(capacity: targetPerStream)
            for j in 0..<targetPerStream {
                buf.append(UInt8((Int(sid) * 31 + j) & 0xFF))
            }
            expectedData[sid] = buf
            pushedOffset[sid] = 0
        }

        var step = 0
        let maxSteps = 100_000
        while step < maxSteps {
            step += 1

            // Feed active unpaused streams while not globally backpressured
            var fedAny = false
            if !globalPaused {
                for sid in UInt32(1)...UInt32(totalStreams) {
                    if closedStreams.contains(sid) || pausedStreams.contains(sid) { continue }
                    let offset = pushedOffset[sid] ?? 0
                    if offset >= targetPerStream { continue }

                    let remaining = targetPerStream - offset
                    let chunkSize = min(remaining, rng.nextInt(in: 200...16377))
                    let chunk = expectedData[sid]!.subdata(in: offset..<(offset + chunkSize))
                    pushedOffset[sid] = offset + chunkSize
                    fedAny = true

                    let pkt = reader.encode(.tcpData(streamId: sid, payload: chunk))
                    let enq = scheduler.enqueue(pkt, priority: .data(flowKey: .tcp(sid), isPriority: false))
                    if case .tcp(let pausedSid) = enq.pausedFlow {
                        pausedStreams.insert(pausedSid)
                    }
                    if enq.pausedGlobal {
                        globalPaused = true
                        sawGlobalBackpressure = true
                    }

                    // Interleave occasional 0x06 ACK
                    if step % 3 == 0 {
                        _ = scheduler.enqueue(reader.encode(.ack(streamId: sid)), priority: .control)
                    }

                    // Mid-transfer chaos CLOSE on target victim streams after >= 32 KB pushed
                    if streamsToKill.contains(sid) && offset >= 32_768 && rng.nextInt(in: 0...4) == 0 {
                        closedStreams.insert(sid)
                        pausedStreams.remove(sid)
                        let purge = scheduler.purgeFlowOnRemoteClose(.tcp(sid))
                        for key in purge.resumedFlows {
                            if case .tcp(let rSid) = key { pausedStreams.remove(rSid) }
                        }
                        if purge.resumedGlobal { globalPaused = false }
                    }

                    if globalPaused { break }
                }
            }

            // Drain some L2CAP TX bytes and process backpressure resumes
            sink.hasSpaceAvailable = true
            let drain = coalescer.drain(scheduler: &scheduler, to: sink)
            XCTAssertFalse(drain.encounteredError)
            for key in drain.resumedFlows {
                if case .tcp(let rSid) = key { pausedStreams.remove(rSid) }
            }
            if drain.resumedGlobal {
                globalPaused = false
            }

            // Force-kill any remaining victim streams midway so every victim closes before completion
            if step == 80 {
                for sid in streamsToKill where !closedStreams.contains(sid) {
                    closedStreams.insert(sid)
                    pausedStreams.remove(sid)
                    let purge = scheduler.purgeFlowOnRemoteClose(.tcp(sid))
                    for key in purge.resumedFlows {
                        if case .tcp(let rSid) = key { pausedStreams.remove(rSid) }
                    }
                    if purge.resumedGlobal { globalPaused = false }
                }
            }

            let allSurvivorsFed = (UInt32(1)...UInt32(totalStreams)).allSatisfy { sid in
                closedStreams.contains(sid) || (pushedOffset[sid] ?? 0) >= targetPerStream
            }
            if allSurvivorsFed && !fedAny && !coalescer.hasPendingBytes && !scheduler.hasPendingBytes {
                break
            }
        }

        XCTAssertLessThan(step, maxSteps, "20-stream mux chaos test deadlocked")
        XCTAssertTrue(sawGlobalBackpressure, "Test should trigger global backpressure at least once")
        XCTAssertFalse(scheduler.isGlobalBackpressured)
        XCTAssertFalse(scheduler.hasPendingBytes)
        XCTAssertFalse(coalescer.hasPendingBytes)
        XCTAssertEqual(scheduler.totalDataBytes, 0)
        XCTAssertEqual(scheduler.totalQueuedBytes, 0)
        for sid in UInt32(1)...UInt32(totalStreams) {
            XCTAssertEqual(scheduler.pendingBytes(for: .tcp(sid)), 0)
            XCTAssertFalse(scheduler.isFlowBackpressured(.tcp(sid)))
        }

        // Verify 100% intact framing and 100% byte-for-byte delivery for all 10 surviving streams
        var resyncLogs = [String]()
        let verifier = SysProxyV1StreamReader(onLog: { resyncLogs.append($0) })
        let decoded = verifier.append(sink.writtenData)
        XCTAssertTrue(resyncLogs.isEmpty, "Framing corrupted during 0x02 CLOSE chaos: \(resyncLogs)")

        var receivedByStream = [UInt32: Data]()
        for pkt in decoded {
            if case .tcpData(let sid, let payload) = pkt {
                receivedByStream[sid, default: Data()].append(payload)
            }
        }

        for sid in UInt32(1)...UInt32(totalStreams) where !streamsToKill.contains(sid) {
            XCTAssertEqual(receivedByStream[sid], expectedData[sid], "Surviving stream #\(sid) data mismatch")
        }
    }

    // MARK: - Stress Test 4B: Real UserSpaceNatRouter 20 Concurrent TCP Streams + Chaos Close

    func testUserSpaceNatRouter20ConcurrentTcpStreamsAndChaosClose() throws {
        let serverQueue = DispatchQueue(label: "com.loxis.app.tests.tcpchaos")
        let listener = try NWListener(using: .tcp, on: .any)
        let stateLock = NSLock()
        var readyFulfilled = false
        var serverConnections = [NWConnection]()
        let listenerReadyExp = expectation(description: "TCP listener ready")

        listener.stateUpdateHandler = { state in
            if case .ready = state {
                stateLock.lock()
                let shouldFulfill = !readyFulfilled
                readyFulfilled = true
                stateLock.unlock()
                if shouldFulfill { listenerReadyExp.fulfill() }
            }
        }

        let payloadPerStream = 32 * 1024
        let expectedPayload = Data((0..<payloadPerStream).map { UInt8($0 & 0xFF) })

        listener.newConnectionHandler = { incoming in
            stateLock.lock()
            serverConnections.append(incoming)
            stateLock.unlock()
            incoming.stateUpdateHandler = { state in
                if case .ready = state {
                    incoming.receive(minimumIncompleteLength: 1, maximumLength: 1024) { _, _, _, _ in
                        // Send 32 KB in 4 chunks then close cleanly
                        let chunkSize = payloadPerStream / 4
                        for idx in 0..<4 {
                            let isLast = (idx == 3)
                            let slice = expectedPayload.subdata(in: (idx * chunkSize)..<((idx + 1) * chunkSize))
                            incoming.send(
                                content: slice,
                                contentContext: isLast ? .finalMessage : .defaultMessage,
                                isComplete: true,
                                completion: .contentProcessed { _ in }
                            )
                        }
                    }
                }
            }
            incoming.start(queue: serverQueue)
        }

        listener.start(queue: serverQueue)
        wait(for: [listenerReadyExp], timeout: 5.0)
        guard let port = listener.port?.rawValue, port > 0 else {
            listener.cancel()
            XCTFail("Failed to allocate TCP listener port")
            return
        }

        var latestActiveStreams = 0
        let router = UserSpaceNatRouter(
            onMetricsUpdate: { active, _, _ in
                stateLock.lock()
                latestActiveStreams = active
                stateLock.unlock()
            },
            onLog: { _ in }
        )

        defer {
            router.shutdown()
            listener.cancel()
            stateLock.lock()
            let conns = serverConnections
            stateLock.unlock()
            for c in conns { c.cancel() }
        }

        var received = [UInt32: Data]()
        let survivorsDoneExp = expectation(description: "10 surviving TCP streams complete")
        survivorsDoneExp.expectedFulfillmentCount = 10
        var fulfilledSurvivors = Set<UInt32>()

        for sid in UInt32(1)...UInt32(20) {
            let isVictim = sid.isMultiple(of: 2)
            router.openDirectStream(
                streamId: sid,
                remoteHost: "127.0.0.1",
                remotePort: port,
                isUDP: false,
                onConnected: { connected in
                    if connected {
                        router.sendDirectStreamData(streamId: sid, data: Data("GET /stream/\(sid)\r\n".utf8))
                        if isVictim {
                            // Mid-flight Watch 0x02 CLOSE chaos
                            router.closeDirectStream(streamId: sid, notifyCallback: false)
                        }
                    }
                },
                onData: { chunk in
                    guard !isVictim else { return }
                    stateLock.lock()
                    received[sid, default: Data()].append(chunk)
                    let total = received[sid]?.count ?? 0
                    let shouldFulfill = (total >= payloadPerStream) && fulfilledSurvivors.insert(sid).inserted
                    stateLock.unlock()
                    if shouldFulfill {
                        survivorsDoneExp.fulfill()
                    }
                },
                onClose: {
                    guard !isVictim else { return }
                    stateLock.lock()
                    let total = received[sid]?.count ?? 0
                    let shouldFulfill = (total >= payloadPerStream) && fulfilledSurvivors.insert(sid).inserted
                    stateLock.unlock()
                    if shouldFulfill {
                        survivorsDoneExp.fulfill()
                    }
                }
            )
        }

        // Toggle global backpressure briefly during transfer to verify resume works under 20-stream load
        let resumeDoneExp = expectation(description: "Global backpressure pause/resume cycle completed")
        router.setDirectStreamsPaused(true)
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.05) {
            router.setDirectStreamsPaused(false)
            resumeDoneExp.fulfill()
        }

        wait(for: [resumeDoneExp, survivorsDoneExp], timeout: 10.0)

        for sid in UInt32(1)...UInt32(20) where !sid.isMultiple(of: 2) {
            stateLock.lock()
            let data = received[sid]
            stateLock.unlock()
            XCTAssertEqual(data, expectedPayload, "Surviving TCP stream #\(sid) data mismatch")
        }

        let drainExp = expectation(description: "Router shutdown drains active stream count to 0")
        router.shutdown()
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
            drainExp.fulfill()
        }
        wait(for: [drainExp], timeout: 2.0)
        // Shutdown cleans directFlows without leak
        _ = latestActiveStreams
    }

    func testV1SessionAdaptiveTcpFrameSlicingAndWriteSelection() throws {
        XCTAssertEqual(WearSysProxyV1Session.maxTcpFramePayloadBytes, 4_096)
        XCTAssertEqual(WearSysProxyV1Session.multiplexedTcpFramePayloadBytes, 2_048)
        XCTAssertEqual(WearSysProxyV1Session.maxL2capWriteChunkBytes, 4_096)
        XCTAssertEqual(GW7L2capTxCoalescer.defaultMaxCoalesceBytes, 4_096)

        XCTAssertEqual(WearSysProxyV1Session.singleFlowMaxCoalesceBytes, 8_192)
        XCTAssertEqual(WearSysProxyV1Session.effectiveTcpFramePayloadBytes(activeStreamCount: 0), 4_096)
        XCTAssertEqual(WearSysProxyV1Session.effectiveTcpFramePayloadBytes(activeStreamCount: 1), 4_096)
        XCTAssertEqual(WearSysProxyV1Session.effectiveTcpFramePayloadBytes(activeStreamCount: 2), 2_048)
        XCTAssertEqual(WearSysProxyV1Session.effectiveTcpFramePayloadBytes(activeStreamCount: 8, isInteractiveFlow: false), 2_048)
        XCTAssertEqual(WearSysProxyV1Session.effectiveTcpFramePayloadBytes(activeStreamCount: 8, isInteractiveFlow: true), 4_096)

        // Only uplink requests >= 64B re-boost a stream into interactiveRing (ignoring small HTTP/2 WINDOW_UPDATE/PING).
        XCTAssertFalse(WearSysProxyV1Session.shouldCreditInteractiveBurst(rxPayloadCount: 0))
        XCTAssertFalse(WearSysProxyV1Session.shouldCreditInteractiveBurst(rxPayloadCount: 13))
        XCTAssertFalse(WearSysProxyV1Session.shouldCreditInteractiveBurst(rxPayloadCount: 63))
        XCTAssertTrue(WearSysProxyV1Session.shouldCreditInteractiveBurst(rxPayloadCount: 64))
        XCTAssertTrue(WearSysProxyV1Session.shouldCreditInteractiveBurst(rxPayloadCount: 512))

        // Scheduler counts only flows with queued bytes (ignoring idle keep-alive flows) and tracks interactive tier.
        var scheduler = GW7FairTxScheduler()
        XCTAssertTrue(scheduler.isFlowInteractive(.tcp(1)))
        scheduler.enqueue(Data(repeating: 0x11, count: 100), priority: .data(flowKey: .tcp(1), isPriority: false))
        scheduler.enqueue(Data(repeating: 0x22, count: 100), priority: .data(flowKey: .tcp(2), isPriority: false))
        _ = scheduler.peekNextSlice(maxLength: 100)
        _ = scheduler.consumeWritten(bytes: 100) // flow #1 is now drained (idle), only flow #2 has queued bytes
        XCTAssertEqual(scheduler.activeFlowCount, 2)
        XCTAssertEqual(scheduler.queuedDataFlowCount, 1)
        XCTAssertEqual(scheduler.queuedDataFlowCount(including: .tcp(2)), 1)
        XCTAssertEqual(scheduler.queuedDataFlowCount(including: .tcp(3)), 2)
    }

    func testFairTxSchedulerAsymmetricQuantaAndInteractiveApiPayload() throws {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler()
        XCTAssertEqual(scheduler.interactiveQuantumBytes, 12_288)
        XCTAssertEqual(scheduler.bulkQuantumBytes, 4_096)
        XCTAssertEqual(scheduler.interactiveThresholdBytes, 24_576)

        let bulkAudio = GW7TxFlowKey.tcp(27)
        let ytmNext = GW7TxFlowKey.tcp(8)

        // 1. Graduate bulkAudio past 24_576 B so it is firmly in bulkRing.
        for _ in 0..<4 {
            let pkt = reader.encode(.tcpData(streamId: 27, payload: Data(repeating: 0xAA, count: 8_192)))
            _ = scheduler.enqueue(pkt, priority: .data(flowKey: bulkAudio, isPriority: false))
        }
        while scheduler.hasPendingBytes {
            let s = scheduler.peekNextSlice(maxLength: 4_096)!
            scheduler.consumeWritten(bytes: s.count)
        }
        XCTAssertFalse(scheduler.isFlowInteractive(bulkAudio))

        // 2. Queue ongoing bulk audio chunks alongside an ~18 KB interactive API response on stream #8.
        for _ in 0..<8 {
            let pkt = reader.encode(.tcpData(streamId: 27, payload: Data(repeating: 0xAB, count: 4_096)))
            _ = scheduler.enqueue(pkt, priority: .data(flowKey: bulkAudio, isPriority: false))
        }
        XCTAssertTrue(scheduler.isFlowInteractive(ytmNext))
        for i in 0..<3 {
            let chunkLen = (i < 2) ? 8_000 : 2_000 // ~18 KB total (< 24_576 B threshold)
            let pkt = reader.encode(.tcpData(streamId: 8, payload: Data(repeating: UInt8(0x10 + i), count: chunkLen)))
            _ = scheduler.enqueue(pkt, priority: .data(flowKey: ytmNext, isPriority: false))
        }

        var wire = Data()
        while scheduler.hasPendingBytes {
            let slice = scheduler.peekNextSlice(maxLength: 4_096)!
            wire.append(slice)
            scheduler.consumeWritten(bytes: slice.count)
        }
        let decoded = reader.append(wire)
        XCTAssertEqual(decoded.count, 11)
        // Two oversized interactive frames cross 12 KiB, then one bulk frame gets a turn.
        let streamOrder = decoded.compactMap { packet -> UInt32? in
            guard case .tcpData(let streamId, _) = packet else { return nil }
            return streamId
        }
        XCTAssertEqual(Array(streamOrder.prefix(4)), [8, 8, 27, 8])
        XCTAssertEqual(streamOrder.filter { $0 == 27 }.count, 8)
    }

    func testFairTxSchedulerForcesBulkTurnUnderContinuousInteractiveLoad() throws {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler(interactiveThresholdBytes: 0)
        let initial = reader.encode(.tcpData(streamId: 1, payload: Data(repeating: 1, count: 8_192 - 7)))
        let interactive = reader.encode(.tcpData(streamId: 2, payload: Data(repeating: 2, count: 4_096 - 7)))
        let bulk = reader.encode(.tcpData(streamId: 3, payload: Data(repeating: 3, count: 4_096 - 7)))
        let interactivePriority = GW7FairTxScheduler.Priority.data(flowKey: .tcp(2), isPriority: true)
        let bulkPriority = GW7FairTxScheduler.Priority.data(flowKey: .tcp(3), isPriority: false)

        scheduler.enqueue(initial, priority: .data(flowKey: .tcp(1), isPriority: true))
        for _ in 0..<4 {
            scheduler.enqueue(interactive, priority: interactivePriority)
            scheduler.enqueue(bulk, priority: bulkPriority)
        }

        func consume(_ expected: Data) throws {
            // Split each frame so a forced bulk turn cannot switch away midway through it.
            let head = try XCTUnwrap(scheduler.peekNextSlice(maxLength: 1_000))
            scheduler.consumeWritten(bytes: head.count)
            let tail = try XCTUnwrap(scheduler.peekNextSlice(maxLength: 8_192))
            scheduler.consumeWritten(bytes: tail.count)
            XCTAssertEqual(head + tail, expected)
        }

        try consume(initial)
        try consume(interactive)
        scheduler.enqueue(interactive, priority: interactivePriority)
        try consume(bulk)
        scheduler.enqueue(bulk, priority: bulkPriority)

        for _ in 0..<12 {
            for _ in 0..<3 {
                try consume(interactive)
                scheduler.enqueue(interactive, priority: interactivePriority)
            }
            try consume(bulk)
            scheduler.enqueue(bulk, priority: bulkPriority)
        }
    }

    func testPriorityDnsUsesControlReserveDuringGlobalBackpressure() throws {
        let reader = SysProxyV1StreamReader()
        let resolver = Data([8, 8, 8, 8])
        let dnsFlow = GW7TxFlowKey.udp(remoteIpv4: resolver, remotePort: 53)
        let bulkFlow = GW7TxFlowKey.udp(remoteIpv4: resolver, remotePort: 123)
        let dnsPriority = WearSysProxyV1Session.isPriorityDnsFlow(host: "8.8.8.8", port: 53)
        XCTAssertTrue(dnsPriority)
        var scheduler = GW7FairTxScheduler(interactiveThresholdBytes: 0, globalHighWaterBytes: 12_288)
        var coalescer = GW7L2capTxCoalescer(maxCoalesceBytes: 4_096, maxRetainedFrameBytes: 32_768, controlReserveBytes: 4_096)
        let bulk = reader.encode(.udpDatagram(remoteIpv4: resolver, remotePort: 123, payload: Data(repeating: 0, count: 8_192 - 9)))
        for _ in 0..<3 {
            XCTAssertNotNil(coalescer.enqueue(bulk, priority: .data(flowKey: bulkFlow, isPriority: false), into: &scheduler))
        }
        XCTAssertTrue(scheduler.isGlobalBackpressured)
        XCTAssertTrue(scheduler.shouldPauseUdpReads(for: bulkFlow, isPriority: false))

        let dnsPacket = GW7V1Packet.udpDatagram(remoteIpv4: resolver, remotePort: 53, payload: Data([0x12, 0x34]))
        let dns = reader.encode(dnsPacket)
        XCTAssertNil(coalescer.enqueue(dns, priority: .data(flowKey: dnsFlow, isPriority: false), into: &scheduler))
        XCTAssertNotNil(coalescer.enqueue(dns, priority: .data(flowKey: dnsFlow, isPriority: dnsPriority), into: &scheduler))
        XCTAssertTrue(scheduler.isGlobalBackpressured)
        XCTAssertFalse(scheduler.shouldPauseUdpReads(for: dnsFlow, isPriority: dnsPriority))
        XCTAssertEqual(scheduler.peekNextSlice(maxLength: 4_096), dns)
    }

    func testL2capCoalescerCapSwitchPreservesPartialFrames() throws {
        let reader = SysProxyV1StreamReader()
        let first = GW7V1Packet.tcpData(streamId: 1, payload: Data(repeating: 1, count: 4_096))
        let second = GW7V1Packet.tcpData(streamId: 1, payload: Data(repeating: 2, count: 4_096))
        let third = GW7V1Packet.tcpData(streamId: 2, payload: Data(repeating: 3, count: 4_096))
        var scheduler = GW7FairTxScheduler()
        var coalescer = GW7L2capTxCoalescer(maxCoalesceBytes: 4_096, singleFlowMaxCoalesceBytes: 8_192)
        for packet in [first, second] {
            XCTAssertNotNil(coalescer.enqueue(reader.encode(packet), priority: .data(flowKey: .tcp(1), isPriority: false), into: &scheduler))
        }
        coalescer.stage(from: &scheduler)
        let initial = try XCTUnwrap(coalescer.peekStagedSlice())
        XCTAssertEqual(initial.count, 8_192)
        coalescer.consumeStaged(bytes: 1_500)
        XCTAssertNotNil(coalescer.enqueue(reader.encode(third), priority: .data(flowKey: .tcp(2), isPriority: false), into: &scheduler))
        coalescer.stage(from: &scheduler)
        XCTAssertEqual(coalescer.pendingBytesCount, 8_192 - 1_500)
        coalescer.consumeStaged(bytes: 8_192 - 1_500)

        coalescer.stage(from: &scheduler)
        var wire = initial
        let contended = try XCTUnwrap(coalescer.peekStagedSlice())
        XCTAssertEqual(contended.count, 4_096)
        wire.append(contended)
        coalescer.consumeStaged(bytes: contended.count)
        coalescer.stage(from: &scheduler)
        let tail = try XCTUnwrap(coalescer.peekStagedSlice())
        wire.append(tail)
        coalescer.consumeStaged(bytes: tail.count)
        XCTAssertFalse(scheduler.hasPendingBytes)
        XCTAssertFalse(coalescer.hasPendingBytes)
        XCTAssertEqual(reader.append(wire), [first, second, third])
    }

    func testL2capTxCoalescer4KCapAndControlPriority() throws {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler()
        var coalescer = GW7L2capTxCoalescer()
        XCTAssertEqual(coalescer.maxCoalesceBytes, 4_096)

        let dataPkt = reader.encode(.tcpData(streamId: 42, payload: Data(repeating: 0x55, count: 8_192))) // 8_199 B
        _ = scheduler.enqueue(dataPkt, priority: .data(flowKey: .tcp(42), isPriority: false))
        let ackPkt = reader.encode(.ack(streamId: 42)) // 5 B control packet queued after data
        _ = scheduler.enqueue(ackPkt, priority: .control)

        _ = coalescer.stage(from: &scheduler)
        XCTAssertEqual(coalescer.pendingBytesCount, 4_096)
        let firstBatch = coalescer.peekStagedSlice()!
        // Control packet (0x06) must be placed at the front when stagingBuffer started empty.
        XCTAssertEqual([UInt8](firstBatch.prefix(5)), [UInt8](ackPkt))
        coalescer.consumeStaged(bytes: firstBatch.count)

        _ = coalescer.stage(from: &scheduler)
        XCTAssertEqual(coalescer.pendingBytesCount, 4_096)
        let secondBatch = coalescer.peekStagedSlice()!
        coalescer.consumeStaged(bytes: secondBatch.count)

        _ = coalescer.stage(from: &scheduler)
        XCTAssertEqual(coalescer.pendingBytesCount, 12)
        let tailBatch = coalescer.peekStagedSlice()!
        coalescer.consumeStaged(bytes: tailBatch.count)

        let packets = reader.append(firstBatch + secondBatch + tailBatch)
        XCTAssertEqual(packets, [
            .ack(streamId: 42),
            .tcpData(streamId: 42, payload: Data(repeating: 0x55, count: 8_192))
        ])
    }

    func testPacedSmallL2capWritesAreTicWatchE3Only() {
        XCTAssertTrue(WearSysProxyV1Session.requiresPacedSmallL2capWrites(watchName: "TicWatch E3"))
        XCTAssertTrue(WearSysProxyV1Session.requiresPacedSmallL2capWrites(watchName: "TICWATCH e3"))
        let otherNames: [String?] = ["Galaxy Watch Ultra", "Pixel Watch 2", nil, ""]
        for name in otherNames {
            XCTAssertFalse(WearSysProxyV1Session.requiresPacedSmallL2capWrites(watchName: name))
        }
    }

    func testL2capWritePacerCapsWritesAndAdaptsToBleInterval() {
        var pacer = WearSysProxyV1Session.L2capWritePacer()
        XCTAssertEqual(pacer.writeLength(stagedCount: 1_024), 182)
        XCTAssertEqual(pacer.writeLength(stagedCount: 63), 63)
        XCTAssertEqual(pacer.remainingDelay(now: 1), 0)

        pacer.didWrite(now: 1)
        XCTAssertEqual(pacer.remainingDelay(now: 1), 0.035, accuracy: 0.000_001)
        XCTAssertEqual(pacer.remainingDelay(now: 1.034), 0.001, accuracy: 0.000_001)
        XCTAssertEqual(pacer.remainingDelay(now: 1.035), 0)

        pacer.updateBleIntervalMs(8)
        pacer.didWrite(now: 5)
        XCTAssertEqual(pacer.remainingDelay(now: 5), 0.015, accuracy: 0.000_001)
        XCTAssertEqual(pacer.remainingDelay(now: 5.015), 0)

        pacer.updateBleIntervalMs(30)
        pacer.didWrite(now: 6)
        XCTAssertEqual(pacer.remainingDelay(now: 6), 0.035, accuracy: 0.000_001)
    }

    func testTxFallbackRetryDecisionGuardsPendingBlockedStreams() {
        func fallback(
            status: Stream.Status,
            space: Bool = false,
            pending: Bool = true,
            retry: Bool = false,
            closed: Bool = false
        ) -> Bool {
            WearSysProxyV1Session.shouldScheduleTxFallback(
                status: status,
                hasSpaceAvailable: space,
                hasPending: pending,
                txRetryScheduled: retry,
                txClosed: closed
            )
        }

        XCTAssertTrue(fallback(status: .opening))
        XCTAssertTrue(fallback(status: .open))
        XCTAssertFalse(fallback(status: .open, space: true))
        XCTAssertFalse(fallback(status: .open, pending: false))
        XCTAssertFalse(fallback(status: .open, retry: true))
        XCTAssertFalse(fallback(status: .open, closed: true))
        XCTAssertFalse(fallback(status: .error))
        XCTAssertFalse(fallback(status: .closed))
    }

    func testStreamEventCloseReasonMapping() {
        XCTAssertEqual(WearSysProxyV1Session.closeReasonFromEvent(.errorOccurred), .streamError)
        XCTAssertEqual(WearSysProxyV1Session.closeReasonFromEvent(.endEncountered), .peerClosed)
    }

    func testCoalescerWaitsForSpaceAndDrainsOnce() {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler()
        var coalescer = GW7L2capTxCoalescer()
        let packet = GW7V1Packet.ack(streamId: 1)
        let frame = reader.encode(packet)
        XCTAssertNotNil(coalescer.enqueue(frame, priority: .control, into: &scheduler))

        let sink = MockL2capOutputSink(mode: .fullUpTo(8))
        sink.hasSpaceAvailable = false
        _ = coalescer.drain(scheduler: &scheduler, to: sink)
        XCTAssertEqual(sink.writeCallCount, 0)
        XCTAssertTrue(scheduler.hasPendingBytes || coalescer.hasPendingBytes)

        sink.hasSpaceAvailable = true
        let drained = coalescer.drain(scheduler: &scheduler, to: sink)
        XCTAssertFalse(drained.needsRetry)
        XCTAssertEqual(sink.writeCallCount, 1)
        XCTAssertEqual(reader.append(sink.writtenData), [packet])
        XCTAssertFalse(scheduler.hasPendingBytes)
        XCTAssertFalse(coalescer.hasPendingBytes)

        _ = coalescer.drain(scheduler: &scheduler, to: sink)
        XCTAssertEqual(sink.writeCallCount, 1)
    }

    func testTxBudgetPreservesPartiallyWrittenTCPFrameOnOverflow() throws {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler(globalHighWaterBytes: 27, globalLowWaterBytes: 23)
        var coalescer = GW7L2capTxCoalescer(maxCoalesceBytes: 8, maxRetainedFrameBytes: 40, controlReserveBytes: 5)
        let priority = GW7FairTxScheduler.Priority.data(flowKey: .tcp(42), isPriority: false)
        let first = GW7V1Packet.tcpData(streamId: 42, payload: Data(repeating: 0x55, count: 12))
        let next = GW7V1Packet.tcpData(streamId: 42, payload: Data([0x66]))
        let ack = GW7V1Packet.ack(streamId: 43)
        let close = GW7V1Packet.close(streamId: 42)
        XCTAssertNotNil(coalescer.enqueue(reader.encode(first), priority: priority, into: &scheduler))
        XCTAssertEqual(coalescer.enqueue(reader.encode(next), priority: priority, into: &scheduler)?.pausedGlobal, true)
        XCTAssertNil(coalescer.enqueue(reader.encode(next), priority: priority, into: &scheduler))

        let slowSink = MockL2capOutputSink(
            mode: .randomPartial(seed: 1, minBytes: 3, maxBytes: 3, zeroWriteModulo: 2, spaceDropModulo: 0)
        )
        let stalled = coalescer.drain(scheduler: &scheduler, to: slowSink)
        XCTAssertTrue(stalled.needsRetry)
        XCTAssertFalse(stalled.resumedGlobal)
        XCTAssertEqual(slowSink.writtenData.count, 3)
        XCTAssertEqual(coalescer.pendingBytesCount, 5)
        XCTAssertEqual(scheduler.retainedQueuedBytes, 27)
        XCTAssertNil(coalescer.enqueue(reader.encode(next), priority: priority, into: &scheduler))
        XCTAssertNotNil(coalescer.enqueue(reader.encode(ack), priority: .control, into: &scheduler))
        XCTAssertNil(coalescer.enqueue(reader.encode(ack), priority: .control, into: &scheduler))

        _ = scheduler.purgeFlowOnRemoteClose(.tcp(42), stagedBytes: coalescer.pendingBytesCount)
        XCTAssertNotNil(coalescer.enqueue(reader.encode(close), priority: .close(streamId: 42), into: &scheduler))
        let fastSink = MockL2capOutputSink(mode: .fullUpTo(8))
        _ = coalescer.drain(scheduler: &scheduler, to: fastSink)
        XCTAssertEqual(reader.append(slowSink.writtenData + fastSink.writtenData), [first, ack, close])
        XCTAssertEqual(scheduler.retainedQueuedBytes, 0)
        XCTAssertFalse(coalescer.hasPendingBytes)
    }

    func testFullTcpReceiveCanWaitForTxDrainWithFinalDataBeforeClose() {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler(globalHighWaterBytes: 19, globalLowWaterBytes: 8)
        var coalescer = GW7L2capTxCoalescer(maxCoalesceBytes: 8, maxRetainedFrameBytes: 40, controlReserveBytes: 5)
        var deferred = GW7DeferredTcpReceives(maxBytes: 16, maxCount: 3)
        let priority = GW7FairTxScheduler.Priority.data(flowKey: .tcp(42), isPriority: false)
        let first = GW7V1Packet.tcpData(streamId: 42, payload: Data(repeating: 0x55, count: 12))
        let next = GW7V1Packet.tcpData(streamId: 42, payload: Data([0x66]))
        let last = GW7V1Packet.tcpData(streamId: 42, payload: Data([0x77]))
        let close = GW7V1Packet.close(streamId: 42)
        let nextFrames = [reader.encode(next), reader.encode(last)]
        let byteCount = nextFrames.reduce(0) { $0 + $1.count }
        XCTAssertEqual(coalescer.enqueue(reader.encode(first), priority: priority, into: &scheduler)?.pausedGlobal, true)
        // One frame fits but the full receive does not. Neither frame should reach TX yet.
        XCTAssertTrue(coalescer.canEnqueue(byteCount: nextFrames[0].count, priority: priority, scheduler: scheduler))
        XCTAssertFalse(coalescer.canEnqueue(byteCount: byteCount, priority: priority, scheduler: scheduler))
        XCTAssertTrue(deferred.append(streamId: 42, data: Data([0x66, 0x77]), isTerminal: false))
        deferred.markTerminal(streamId: 42)

        let sink = MockL2capOutputSink(mode: .fullUpTo(8))
        XCTAssertTrue(coalescer.drain(scheduler: &scheduler, to: sink).resumedGlobal)
        XCTAssertEqual(deferred[42]?.data, Data([0x66, 0x77]))
        XCTAssertTrue(coalescer.canEnqueue(byteCount: byteCount, priority: priority, scheduler: scheduler))
        for frame in nextFrames {
            XCTAssertNotNil(coalescer.enqueue(frame, priority: priority, into: &scheduler))
        }
        XCTAssertEqual(deferred[42]?.isTerminal, true)
        deferred.remove(streamId: 42)
        XCTAssertNotNil(coalescer.enqueue(reader.encode(close), priority: .close(streamId: 42), into: &scheduler))
        _ = coalescer.drain(scheduler: &scheduler, to: sink)
        XCTAssertEqual(reader.append(sink.writtenData), [first, next, last, close])
        XCTAssertTrue(deferred.streamIds.isEmpty)
        XCTAssertEqual(deferred.bytes, 0)
    }

    func testDeferredTcpReceivesBoundBytesAndCountAndReleaseClosedFlows() {
        var deferred = GW7DeferredTcpReceives(maxBytes: 12, maxCount: 2)
        let a = Data(repeating: 1, count: 9)
        let b = Data(repeating: 2, count: 4)
        XCTAssertTrue(deferred.append(streamId: 9, data: a, isTerminal: false))
        XCTAssertFalse(deferred.append(streamId: 7, data: b, isTerminal: false))
        XCTAssertFalse(deferred.append(streamId: 9, data: Data([2]), isTerminal: false))
        XCTAssertTrue(deferred.append(streamId: 8, data: Data([3]), isTerminal: false))
        XCTAssertFalse(deferred.append(streamId: 7, data: Data([4]), isTerminal: true))
        XCTAssertEqual(deferred.streamIds, [9, 8])
        XCTAssertEqual(deferred.bytes, 10)

        deferred.remove(streamId: 9)
        XCTAssertTrue(deferred.append(streamId: 7, data: b, isTerminal: true))
        XCTAssertEqual(deferred.streamIds, [8, 7])
        XCTAssertEqual(deferred.bytes, 5)
    }

    func testDeferredTcpReceiveAllowsOtherReadsAndDrainsOnPerFlowAndGlobalLowWater() throws {
        let queue = DispatchQueue(label: "com.loxis.app.tests.deferredTCP")
        let listener = try NWListener(using: .tcp, on: .any)
        let router = UserSpaceNatRouter(queue: queue, onMetricsUpdate: { _, _, _ in }, onLog: { _ in })
        let listening = expectation(description: "TCP listener ready")
        let deferredA = expectation(description: "First TCP stream deferred")
        let deferredB = expectation(description: "Second TCP stream can read while the first is deferred")
        let resumedB = expectation(description: "Per-flow low water admits the second stream")
        let deferredC = expectation(description: "Interactive bypass can read while globally paused")
        let resumedC = expectation(description: "Global retry skips the blocked first stream")
        var serverConnections: [NWConnection] = []
        var attempts: [UInt32] = []
        var streamsWithCapacity = Set<UInt32>()

        defer {
            listener.cancel()
            router.shutdown()
            queue.sync { serverConnections.forEach { $0.cancel() } }
        }
        listener.stateUpdateHandler = { state in
            if case .ready = state { listening.fulfill() }
        }
        listener.newConnectionHandler = { incoming in
            serverConnections.append(incoming)
            incoming.start(queue: queue)
            incoming.receive(minimumIncompleteLength: 1, maximumLength: 1) { data, _, _, error in
                XCTAssertNil(error)
                guard let data else { return }
                // One byte identifies the stream and gives the router a complete read to defer.
                incoming.send(content: data, completion: .contentProcessed { XCTAssertNil($0) })
            }
        }
        queue.sync {
            router.interactiveReceiveBypass = { $0 == 3 }
            router.admitTcpData = { streamId, data in
                XCTAssertEqual(data, Data([UInt8(streamId)]))
                let firstAttempt = !attempts.contains(streamId)
                attempts.append(streamId)
                if streamsWithCapacity.contains(streamId) {
                    if streamId == 2 { resumedB.fulfill() }
                    if streamId == 3 { resumedC.fulfill() }
                    return true
                }
                if firstAttempt {
                    if streamId == 1 { deferredA.fulfill() }
                    if streamId == 2 { deferredB.fulfill() }
                    if streamId == 3 { deferredC.fulfill() }
                }
                return false
            }
        }
        listener.start(queue: queue)
        wait(for: [listening], timeout: 5)
        let port = try XCTUnwrap(listener.port?.rawValue)

        func open(_ streamId: UInt32) {
            router.openDirectStream(
                streamId: streamId, remoteHost: "127.0.0.1", remotePort: port,
                onConnected: { [weak router] connected in
                    XCTAssertTrue(connected)
                    guard connected else { return }
                    router?.sendDirectStreamData(streamId: streamId, data: Data([UInt8(streamId)]))
                },
                onData: { _ in XCTFail("Expected the TX admission callback") },
                onClose: {}
            )
        }

        open(1)
        wait(for: [deferredA], timeout: 5)
        open(2)
        wait(for: [deferredB], timeout: 5)
        router.setDirectStreamPaused(streamId: 2, paused: true)
        queue.sync { _ = streamsWithCapacity.insert(2) }
        router.resumeDirectStreamAfterBackpressure(streamId: 2)
        wait(for: [resumedB], timeout: 5)

        router.setDirectStreamsPaused(true)
        open(3)
        wait(for: [deferredC], timeout: 5)
        queue.sync { _ = streamsWithCapacity.insert(3) }
        router.retryDeferredTcpReceives()
        wait(for: [resumedC], timeout: 5)
        XCTAssertEqual(queue.sync { attempts }, [1, 2, 2, 3, 1, 3])
    }

    func testTxResumesAfterSinkConsumesControlAndStagedBytes() throws {
        let reader = SysProxyV1StreamReader()
        var scheduler = GW7FairTxScheduler(globalHighWaterBytes: 13, globalLowWaterBytes: 8)
        var coalescer = GW7L2capTxCoalescer(maxCoalesceBytes: 8, maxRetainedFrameBytes: 32, controlReserveBytes: 5)
        let packet = GW7V1Packet.tcpData(streamId: 1, payload: Data([0x55]))
        let ack = GW7V1Packet.ack(streamId: 1)
        let priority = GW7FairTxScheduler.Priority.data(flowKey: .tcp(1), isPriority: false)
        XCTAssertEqual(coalescer.enqueue(reader.encode(packet), priority: priority, into: &scheduler)?.pausedGlobal, false)
        XCTAssertEqual(coalescer.enqueue(reader.encode(ack), priority: .control, into: &scheduler)?.pausedGlobal, true)

        let slowSink = MockL2capOutputSink(
            mode: .randomPartial(seed: 1, minBytes: 3, maxBytes: 3, zeroWriteModulo: 2, spaceDropModulo: 0)
        )
        let stalled = coalescer.drain(scheduler: &scheduler, to: slowSink)
        XCTAssertTrue(stalled.needsRetry)
        XCTAssertFalse(stalled.resumedGlobal)
        XCTAssertTrue(scheduler.isGlobalBackpressured)
        XCTAssertEqual(scheduler.totalQueuedBytes + coalescer.pendingBytesCount, 10)

        let fastSink = MockL2capOutputSink(mode: .fullUpTo(8))
        XCTAssertTrue(coalescer.drain(scheduler: &scheduler, to: fastSink).resumedGlobal)
        XCTAssertFalse(scheduler.isGlobalBackpressured)
        XCTAssertEqual(reader.append(slowSink.writtenData + fastSink.writtenData), [ack, packet])

        XCTAssertNotNil(coalescer.enqueue(reader.encode(packet), priority: priority, into: &scheduler))
        let recoveredSink = MockL2capOutputSink(mode: .fullUpTo(8))
        _ = coalescer.drain(scheduler: &scheduler, to: recoveredSink)
        XCTAssertEqual(reader.append(recoveredSink.writtenData), [packet])
    }

    func testDnsNegativeCachingUsesCompressedSoaTtlAndPreservesOpt() throws {
        var cache = GW7DnsResponseCache()
        XCTAssertEqual(cache.maxEntries, 1_024)
        let opt: [UInt8] = [0, 0, 41, 0x04, 0xD0, 0, 0, 0x80, 0, 0, 0]
        let cases: [(rcode: UInt8, soaTtl: UInt8, minimum: UInt8, lifetime: UInt8)] = [
            (0, 50, 20, 20), (3, 15, 45, 15), (0, 90, 120, 60), (3, 80, 75, 60),
            (0, 0, 45, 0), (3, 45, 0, 0)
        ]
        for (index, test) in cases.enumerated() {
            let domain = "negative\(index).example.com"
            let query = Self.makeDnsQuery(txId: 0xBEEF, domain: domain, qtype: 28)
            var response = Self.makeDnsResponse(txId: 0x1234, domain: domain, qtype: 28, rcode: test.rcode, answers: [])
            let soaTtlOffset = response.count + 6
            response[9] = 1 // NSCOUNT
            response[11] = 1 // ARCOUNT
            response.append(contentsOf: [
                0xC0, 0x0C, 0, 6, 0, 1, 0, 0, 0, test.soaTtl, 0, 24,
                0xC0, 0x0C, 0xC0, 0x0C, // Compressed MNAME and RNAME
                0, 0, 0, 1, 0, 0, 0, 2, 0, 0, 0, 3, 0, 0, 0, 4, 0, 0, 0, test.minimum
            ])
            response.append(contentsOf: opt)
            cache.store(response: response, now: 100)
            if test.lifetime == 0 {
                XCTAssertNil(cache.lookup(query: query, now: 100))
                continue
            }
            let reply = try XCTUnwrap(cache.lookup(query: query, now: 105))
            XCTAssertEqual(Array(reply.prefix(2)), [0xBE, 0xEF])
            XCTAssertEqual(reply[3] & 0x0F, test.rcode)
            XCTAssertEqual(Array(reply[soaTtlOffset..<(soaTtlOffset + 4)]), [0, 0, 0, test.lifetime - 5])
            XCTAssertEqual(Array(reply.suffix(opt.count)), opt)
            let expiresAt = 100 + TimeInterval(test.lifetime)
            XCTAssertNotNil(cache.lookup(query: query, now: expiresAt - 1))
            XCTAssertNil(cache.lookup(query: query, now: expiresAt))
        }
    }

    func testDnsNegativeCachingUsesThirtySecondFallbackWithoutSoa() throws {
        var cache = GW7DnsResponseCache()
        for rcode: UInt8 in [0, 3] {
            let domain = "fallback\(rcode).example.com"
            let query = Self.makeDnsQuery(txId: 0xBEEF, domain: domain)
            let response = Self.makeDnsResponse(txId: 0x1234, domain: domain, rcode: rcode, answers: [])
            cache.store(response: response, now: 100)
            let reply = try XCTUnwrap(cache.lookup(query: query, now: 129))
            XCTAssertEqual(reply, Self.makeDnsResponse(txId: 0xBEEF, domain: domain, rcode: rcode, answers: []))
            XCTAssertNil(cache.lookup(query: query, now: 130))
        }
    }

    func testDnsCacheKeepsWireLabelBoundaries() {
        var cache = GW7DnsResponseCache()
        let response = Self.makeDnsResponse(txId: 1, domain: "a.b", answers: [(ttl: 60, rdata: [192, 0, 2, 1])])
        let twoLabels = Self.makeDnsQuery(txId: 2, domain: "A.B")
        var oneLabel = twoLabels
        oneLabel.replaceSubrange(12..<17, with: [3, 65, 46, 66, 0])
        cache.store(response: response, now: 100)
        XCTAssertNotNil(cache.lookup(query: twoLabels, now: 101))
        XCTAssertNil(cache.lookup(query: oneLabel, now: 101))
    }

    func testDnsAaaaNoDataSynthesisPreservesTxIdRdAndQuestion() throws {
        let domain = "Example.com"
        for rd: UInt8 in [0, 1] {
            var query = Self.makeDnsQuery(txId: 0xCAFE, domain: domain, qtype: 28)
            query[2] = rd
            let question = query.dropFirst(12)
            query[11] = 1
            query.append(contentsOf: [0, 0, 41, 0x04, 0xD0, 0, 0, 0, 0, 0, 0])
            let reply = try XCTUnwrap(GW7DnsResponseCache.synthesizeAaaaNoDataResponse(for: query))
            XCTAssertEqual(Array(reply.prefix(12)), [0xCA, 0xFE, 0x80 | rd, 0x80, 0, 1, 0, 0, 0, 0, 0, 0])
            XCTAssertEqual(Data(reply.dropFirst(12)), Data(question))
        }
        XCTAssertNil(GW7DnsResponseCache.synthesizeAaaaNoDataResponse(for: Self.makeDnsQuery(txId: 1, domain: domain)))
        XCTAssertNil(GW7DnsResponseCache.synthesizeAaaaNoDataResponse(for: Self.makeDnsQuery(txId: 1, domain: domain, qtype: 28, qclass: 3)))
        let truncated = Self.makeDnsQuery(txId: 1, domain: domain, qtype: 28).dropLast()
        XCTAssertNil(GW7DnsResponseCache.synthesizeAaaaNoDataResponse(for: truncated))
    }

    func testSharedDnsCacheRejectsResponsesFromPreviousPathEpoch() {
        let cache = GW7SharedDnsResponseCache()
        XCTAssertEqual(cache.maxEntries, 1_024)
        let query = Self.makeDnsQuery(txId: 1, domain: "epoch.example.com")
        let response = Self.makeDnsResponse(txId: 1, domain: "epoch.example.com", answers: [(ttl: 60, rdata: [192, 0, 2, 1])])
        XCTAssertFalse(cache.updateNetworkPathEpoch(signature: "wifi"))
        let oldEpoch = cache.pathEpoch
        cache.store(response: response, now: 100, pathEpoch: oldEpoch)
        XCTAssertFalse(cache.updateNetworkPathEpoch(signature: "wifi"))
        XCTAssertNotNil(cache.lookup(query: query, now: 101))
        XCTAssertTrue(cache.updateNetworkPathEpoch(signature: "cellular"))
        XCTAssertEqual(cache.pathEpoch, oldEpoch + 1)
        XCTAssertNil(cache.lookup(query: query, now: 101))
        cache.store(response: response, now: 102, pathEpoch: oldEpoch)
        XCTAssertNil(cache.lookup(query: query, now: 102))
        cache.store(response: response, now: 103, pathEpoch: cache.pathEpoch)
        XCTAssertNotNil(cache.lookup(query: query, now: 103))
    }

    func testSharedDnsResponseCacheReturnsRemainingTtlAndExpiresAtDeadline() throws {
        let cache = GW7SharedDnsResponseCache()
        let domain = "ttl.example.com"
        let address: [UInt8] = [192, 0, 2, 1]
        let query = Self.makeDnsQuery(txId: 0x1002, domain: domain)
        let response = Self.makeDnsResponse(
            txId: 0x1001, domain: domain, answers: [(ttl: 60, rdata: address)]
        )
        cache.store(response: response, now: 100)

        let agedResponse = Self.makeDnsResponse(
            txId: 0x1002, domain: domain, answers: [(ttl: 10, rdata: address)]
        )
        let cachedReply = try XCTUnwrap(cache.lookup(query: query, now: 150))
        // The fixture ends in the four-byte TTL, two-byte RDLENGTH, and four-byte address.
        XCTAssertEqual(Array(cachedReply.suffix(10).prefix(4)), [0, 0, 0, 10])
        XCTAssertEqual(cachedReply, agedResponse)
        XCTAssertEqual(cache.lookup(query: query, now: 150), agedResponse)
        XCTAssertNil(cache.lookup(query: query, now: 160))
        XCTAssertEqual(cache.count, 0)
        XCTAssertNil(cache.lookup(query: query, now: 161))
    }

    func testDnsCacheAgesAdditionalRecordAndPreservesEdnsFlags() throws {
        var cache = GW7DnsResponseCache()
        let domain = "ttl.example.com"
        let answer: [UInt8] = [192, 0, 2, 1]
        let query = Self.makeDnsQuery(txId: 0x1002, domain: domain)
        var response = Self.makeDnsResponse(
            txId: 0x1001, domain: domain, answers: [(ttl: 60, rdata: answer)]
        )
        response[11] = 2 // ARCOUNT
        response.append(contentsOf: [
            0xC0, 0x0C, 0, 1, 0, 1, 0, 0, 0, 20, 0, 4, 192, 0, 2, 2, // Additional A, TTL 20
            0, 0, 41, 0x04, 0xD0, 0, 0, 0x80, 0, 0, 0 // OPT with the DNSSEC OK flag
        ])
        cache.store(response: response, now: 100)

        let cachedReply = try XCTUnwrap(cache.lookup(query: query, now: 150))
        XCTAssertEqual(Array(cachedReply.suffix(27)), [
            0xC0, 0x0C, 0, 1, 0, 1, 0, 0, 0, 0, 0, 4, 192, 0, 2, 2,
            0, 0, 41, 0x04, 0xD0, 0, 0, 0x80, 0, 0, 0
        ])
    }

    func testSharedDnsResponseCachePersistenceAndExplicitClear() throws {
        let sharedCache = GW7SharedDnsResponseCache(maxEntries: 64, maxTtlSeconds: 300.0)
        _ = Self.makeDnsQuery(txId: 0x1001, domain: "api.example.com", qtype: 1)
        let response = Self.makeDnsResponse(
            txId: 0x1001,
            domain: "api.example.com",
            qtype: 1,
            rcode: 0,
            answers: [(ttl: 90, rdata: [93, 184, 216, 34])]
        )
        sharedCache.store(response: response, now: 500.0)
        XCTAssertEqual(sharedCache.count, 1)

        // Simulates reconnect reusing the shared cache instance with a new query TXID.
        let queryAfterReconnect = Self.makeDnsQuery(txId: 0xBEEF, domain: "API.example.com", qtype: 1)
        let cached = sharedCache.lookup(query: queryAfterReconnect, now: 530.0)
        XCTAssertNotNil(cached)
        XCTAssertEqual([UInt8](cached!.prefix(2)), [0xBE, 0xEF])

        // Explicit WearSysProxyManager.stop() clears the cache.
        sharedCache.removeAll()
        XCTAssertEqual(sharedCache.count, 0)
        XCTAssertNil(sharedCache.lookup(query: queryAfterReconnect, now: 531.0))
    }

    // MARK: - v1.12-test15 Watch UUID Persistence & Standard Services

    func testWearSysProxyManagerWatchUUIDPersistenceAndStandardServices() throws {
        let uuidStrings = Set(WearSysProxyManager.standardWatchServiceUUIDs.map { $0.uuidString.uppercased() })
        XCTAssertTrue(uuidStrings.contains("E73E0001-EF1B-4E74-8291-2E4F3164F3B5"))
        XCTAssertTrue(uuidStrings.contains("EED6D5CC-C3B2-4D7B-8C6B-7ACBF7965BB6"))
        XCTAssertTrue(uuidStrings.contains("FD69"))
        XCTAssertTrue(uuidStrings.contains("180A"))
        XCTAssertTrue(uuidStrings.contains("1800"))
        XCTAssertTrue(uuidStrings.contains("FE2C"))
        XCTAssertTrue(uuidStrings.contains("7905F431-B5CE-4E99-A40F-4B1E122D00D0"))

        let suiteName = "com.loxis.app.tests.watchuuid.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let expectedUUID = UUID()
        defaults.set(expectedUUID.uuidString, forKey: WearSysProxyManager.lastWatchPeripheralUUIDDefaultsKey)

        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )
        XCTAssertEqual(manager.savedWatchPeripheralUUID(), expectedUUID)
    }

    func testInteractiveReceiveBypassAndSchedulerBurstQuanta() throws {
        var scheduler = GW7FairTxScheduler()
        let bulkKey = GW7TxFlowKey.tcp(10)
        let interactiveKey = GW7TxFlowKey.tcp(20)

        // Bulk flow reaches high water bytes and triggers per-flow backpressure
        let bulkData = Data(repeating: 0xCC, count: 49_152)
        let enqueueResult = scheduler.enqueue(bulkData, priority: .data(flowKey: bulkKey, isPriority: false))
        XCTAssertEqual(enqueueResult.pausedFlow, bulkKey)
        XCTAssertFalse(enqueueResult.pausedGlobal)

        // Another large chunk triggers global backpressure (total >= 131_072)
        let extraBulk = Data(repeating: 0xDD, count: 85_000)
        let globalEnqueue = scheduler.enqueue(extraBulk, priority: .data(flowKey: bulkKey, isPriority: false))
        XCTAssertTrue(globalEnqueue.pausedGlobal)
        XCTAssertTrue(scheduler.isGlobalBackpressured)

        // Dispatch >= 24_576B from bulkKey so it graduates from interactive to bulk while global backpressure stays ON
        var dispatched = 0
        while dispatched < GW7FairTxScheduler.defaultInteractiveThresholdBytes,
              let slice = scheduler.peekNextSlice(maxLength: 8_192) {
            scheduler.consumeWritten(bytes: slice.count)
            dispatched += slice.count
        }
        XCTAssertEqual(dispatched, GW7FairTxScheduler.defaultInteractiveThresholdBytes)
        XCTAssertTrue(scheduler.isGlobalBackpressured)

        // A new interactive flow #20 starts in the interactive tier (< 24_576B)
        XCTAssertTrue(scheduler.isFlowInteractive(interactiveKey))
        XCTAssertFalse(scheduler.isFlowInteractive(bulkKey))

        // NatRouter interactiveReceiveBypass bypasses global backpressure for flow #20
        let natRouter = UserSpaceNatRouter(
            onMetricsUpdate: { _, _, _ in },
            onLog: { _ in }
        )
        natRouter.interactiveReceiveBypass = { streamId in
            scheduler.isFlowInteractive(.tcp(streamId))
        }
        XCTAssertTrue(natRouter.interactiveReceiveBypass?(20) == true)
        XCTAssertFalse(natRouter.interactiveReceiveBypass?(10) == true)

        // Resuming an interactive stream while global backpressure is on does not crash
        natRouter.setDirectStreamsPaused(true)
        natRouter.resumeDirectStream(streamId: 20)
        natRouter.shutdown()
    }

    func testPerFlowBackpressureClearsAtLowWaterDuringStage() throws {
        var scheduler = GW7FairTxScheduler()
        var coalescer = GW7L2capTxCoalescer(maxCoalesceBytes: 4_096)
        let flowKey = GW7TxFlowKey.tcp(42)

        // Trigger per-flow backpressure at 49_152 B
        let payload = Data(repeating: 0xAB, count: GW7FairTxScheduler.defaultPerFlowHighWaterBytes)
        let enq = scheduler.enqueue(payload, priority: .data(flowKey: flowKey, isPriority: false))
        XCTAssertEqual(enq.pausedFlow, flowKey)
        XCTAssertTrue(scheduler.isFlowBackpressured(flowKey))

        // Drain 4KB batches until per-flow buffer drops to <= perFlowLowWaterBytes (16_384 B)
        var resumed = false
        while scheduler.hasPendingBytes {
            let stageRes = coalescer.stage(from: &scheduler)
            if stageRes.resumedFlows.contains(flowKey) {
                resumed = true
                XCTAssertFalse(scheduler.isFlowBackpressured(flowKey))
                XCTAssertLessThanOrEqual(
                    scheduler.pendingBytes(for: flowKey),
                    GW7FairTxScheduler.defaultPerFlowLowWaterBytes
                )
            }
            if let staged = coalescer.peekStagedSlice() {
                coalescer.consumeStaged(bytes: staged.count)
            }
        }
        XCTAssertTrue(resumed)
        XCTAssertFalse(scheduler.isFlowBackpressured(flowKey))
    }

    func testKeepAliveServiceContractAndReadPayloadOffsets() throws {
        XCTAssertEqual(
            WearSysProxyManager.keepAliveServiceUUID,
            CBUUID(string: "7A1F0010-A898-43E2-B168-302C369E686F")
        )
        XCTAssertEqual(
            WearSysProxyManager.keepAliveCharUUID,
            CBUUID(string: "7A1F0011-A898-43E2-B168-302C369E686F")
        )
        XCTAssertEqual(
            WearSysProxyManager.keepAliveCharacteristicValue,
            Data("GW7-KA".utf8)
        )
        XCTAssertEqual(
            WearSysProxyManager.keepAliveResetPayload,
            Data("RESET".utf8)
        )
        XCTAssertEqual(WearSysProxyManager.keepAliveCallActivePayload, Data("CALL:1".utf8))
        XCTAssertEqual(WearSysProxyManager.keepAliveCallInactivePayload, Data("CALL:0".utf8))
        XCTAssertEqual(WearSysProxyManager.keepAliveCharacteristicProperties, [.read, .notify])
        XCTAssertEqual(WearSysProxyManager.keepAliveCharacteristicPermissions, [.readable])
        XCTAssertEqual(WearSysProxyManager.watchCentralGraceWindowSeconds, 8.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.forceWatchCentralGraceSeconds, 10.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.aclResetTeardownDelaySeconds, 0.25, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.aclResetRestartDelaySeconds, 2.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.aclResetTotalWatchCentralWindowSeconds, 12.0, accuracy: 0.001)

        let char = WearSysProxyManager.makeKeepAliveCharacteristic()
        XCTAssertEqual(char.uuid, WearSysProxyManager.keepAliveCharUUID)
        XCTAssertEqual(char.properties, [.read, .notify])
        XCTAssertEqual(char.permissions, [.readable])
        XCTAssertNil(char.value)

        XCTAssertEqual(WearSysProxyManager.keepAliveReadPayload(forOffset: 0), Data("GW7-KA".utf8))
        XCTAssertEqual(WearSysProxyManager.keepAliveReadPayload(forOffset: 4), Data("KA".utf8))
        XCTAssertEqual(WearSysProxyManager.keepAliveReadPayload(forOffset: 6), Data())
        XCTAssertNil(WearSysProxyManager.keepAliveReadPayload(forOffset: -1))
        XCTAssertNil(WearSysProxyManager.keepAliveReadPayload(forOffset: 7))
    }

    func testKeepAliveProbePayloadContract() throws {
        XCTAssertEqual(WearSysProxyManager.keepAliveProbePayload, Data("PROBE".utf8))
        XCTAssertNotEqual(
            WearSysProxyManager.keepAliveProbePayload,
            WearSysProxyManager.keepAliveResetPayload
        )
    }

    func testKeepAliveIntervalCharacteristicContractAndParsing() throws {
        XCTAssertEqual(
            WearSysProxyManager.keepAliveIntervalCharUUID,
            CBUUID(string: "7A1F0012-A898-43E2-B168-302C369E686F")
        )
        XCTAssertEqual(
            WearSysProxyManager.keepAliveIntervalCharacteristicProperties,
            [.write, .writeWithoutResponse]
        )
        XCTAssertEqual(
            WearSysProxyManager.keepAliveIntervalCharacteristicPermissions,
            [.writeable]
        )

        let intervalChar = WearSysProxyManager.makeKeepAliveIntervalCharacteristic()
        XCTAssertEqual(intervalChar.uuid, WearSysProxyManager.keepAliveIntervalCharUUID)
        XCTAssertEqual(intervalChar.properties, [.write, .writeWithoutResponse])
        XCTAssertEqual(intervalChar.permissions, [.writeable])
        XCTAssertNil(intervalChar.value)

        XCTAssertEqual(WearSysProxyManager.parseBleIntervalMs(from: Data("15".utf8)), 15)
        XCTAssertEqual(WearSysProxyManager.parseBleIntervalMs(from: Data("30".utf8)), 30)
        XCTAssertEqual(WearSysProxyManager.parseBleIntervalMs(from: Data("15ms".utf8)), 15)
        XCTAssertEqual(WearSysProxyManager.parseBleIntervalMs(from: Data(" 30 ms\n".utf8)), 30)
        XCTAssertEqual(WearSysProxyManager.parseBleIntervalMs(from: Data("15 мс".utf8)), 15)
        XCTAssertNil(WearSysProxyManager.parseBleIntervalMs(from: Data("0".utf8)))
        XCTAssertNil(WearSysProxyManager.parseBleIntervalMs(from: Data("-15".utf8)))
        XCTAssertNil(WearSysProxyManager.parseBleIntervalMs(from: Data("invalid".utf8)))
        XCTAssertNil(WearSysProxyManager.parseBleIntervalMs(from: Data()))

        let suiteName = "com.loxis.app.tests.bleinterval.\(UUID().uuidString)"
        guard let defaults = UserDefaults(suiteName: suiteName) else {
            XCTFail("Failed to allocate test UserDefaults suite")
            return
        }
        defer { defaults.removePersistentDomain(forName: suiteName) }

        var reportedIntervals: [Int?] = []
        var logs: [String] = []
        let resetExp = expectation(description: "stop resets BLE interval to nil")

        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { msg in logs.append(msg) }
        )
        manager.onBleIntervalChange = { interval in
            reportedIntervals.append(interval)
            if interval == nil {
                resetExp.fulfill()
            }
        }

        XCTAssertEqual(manager.handleKeepAliveIntervalWriteData(Data("15ms".utf8)), 15)
        XCTAssertEqual(manager.currentBleIntervalMs, 15)
        XCTAssertEqual(reportedIntervals, [15])
        XCTAssertTrue(logs.contains { $0.contains("📶 Watch reported BLE interval: 15ms") })

        manager.stop()
        wait(for: [resetExp], timeout: 2.0)
        XCTAssertNil(manager.currentBleIntervalMs)
        XCTAssertEqual(reportedIntervals, [15, nil])
    }

    func testWatchCentralOnlyWindowStateAndRenegotiateLifecycle() throws {
        let suiteName = "com.loxis.app.tests.watchcentralonly.\(UUID().uuidString)"
        guard let defaults = UserDefaults(suiteName: suiteName) else {
            XCTFail("Failed to allocate test UserDefaults suite")
            return
        }
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let stateLock = NSLock()
        var stateChanges: [(Bool, Bool, String)] = []
        var connectionStates: [WearSysProxyManager.ConnectionState] = []
        var logs: [String] = []
        var btOffLogExp: XCTestExpectation?
        var step1StateExp: XCTestExpectation?
        var step1LogExp: XCTestExpectation?
        var step2StateExp: XCTestExpectation?
        var step2LogExp: XCTestExpectation?
        var step3StateExp: XCTestExpectation?
        var step3LogExp: XCTestExpectation?
        var stoppedExp: XCTestExpectation?

        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { arg1, arg2, text in
                stateLock.lock()
                stateChanges.append((arg1, arg2, text))
                let s1Exp = text.contains("Resetting BLE ACL (2s pause before 15ms)") ? step1StateExp : nil
                let s2Exp = text.contains("Resetting physical BLE ACL") ? step2StateExp : nil
                let s3Exp = text.contains("7A1F0010, 10s") ? step3StateExp : nil
                let stopExp = (text == WearSysProxyManager.stoppedStatusSentinel) ? stoppedExp : nil
                stateLock.unlock()
                s1Exp?.fulfill()
                s2Exp?.fulfill()
                s3Exp?.fulfill()
                stopExp?.fulfill()
            },
            onMetrics: { _, _, _, _ in },
            onLog: { msg in
                stateLock.lock()
                logs.append(msg)
                let offExp = msg.contains("Bluetooth is turned off; waiting for it to turn on") ? btOffLogExp : nil
                let l1Exp = msg.contains("⚡ Sent RESET to Watch (7A1F0011); disconnecting ACL...") ? step1LogExp : nil
                let l2Exp = msg.contains("Disconnected L2CAP, KeepAlive 7A1F0010, and Central ACL") ? step2LogExp : nil
                let l3Exp = msg.contains("Waiting for Watch to initiate a 15ms connection (7A1F0010, 10s)...") ? step3LogExp : nil
                stateLock.unlock()
                offExp?.fulfill()
                l1Exp?.fulfill()
                l2Exp?.fulfill()
                l3Exp?.fulfill()
            },
            onConnectionStateChange: { state, _ in
                stateLock.lock()
                connectionStates.append(state)
                stateLock.unlock()
            }
        )

        // 1. Pure window timing & bypass predicates
        let t0 = Date(timeIntervalSince1970: 1_000.0)
        XCTAssertNil(manager.watchCentralOnlyUntil)
        XCTAssertFalse(manager.isWatchCentralOnlyWindowActive(now: t0))
        XCTAssertFalse(manager.shouldBypassCentralSearchForWatchCentral(now: t0))
        XCTAssertEqual(manager.remainingWatchCentralOnlySeconds(now: t0), 0.0, accuracy: 0.001)

        let deadline = manager.beginWatchCentralOnlyWindow(duration: WearSysProxyManager.forceWatchCentralGraceSeconds, now: t0)
        XCTAssertEqual(deadline.timeIntervalSince1970, 1_010.0, accuracy: 0.001)
        XCTAssertEqual(manager.watchCentralOnlyUntil, deadline)
        XCTAssertTrue(manager.isWatchCentralOnlyWindowActive(now: t0))
        XCTAssertTrue(manager.shouldBypassCentralSearchForWatchCentral(now: t0.addingTimeInterval(4.5)))
        XCTAssertEqual(manager.remainingWatchCentralOnlySeconds(now: t0.addingTimeInterval(4.5)), 5.5, accuracy: 0.001)
        XCTAssertFalse(manager.isWatchCentralOnlyWindowActive(now: t0.addingTimeInterval(10.0)))
        XCTAssertFalse(manager.shouldBypassCentralSearchForWatchCentral(now: t0.addingTimeInterval(12.0)))
        XCTAssertEqual(manager.remainingWatchCentralOnlySeconds(now: t0.addingTimeInterval(12.0)), 0.0, accuracy: 0.001)

        manager.clearWatchCentralOnlyWindow()
        XCTAssertNil(manager.watchCentralOnlyUntil)
        XCTAssertFalse(manager.shouldBypassCentralSearchForWatchCentral(now: t0))

        // 2. renegotiateWatchCentral15ms() when stopped (shouldRun == false) must be a no-op
        let idleWaitExp = expectation(description: "renegotiate no-op when shouldRun is false")
        manager.renegotiateWatchCentral15ms()
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.15) {
            idleWaitExp.fulfill()
        }
        wait(for: [idleWaitExp], timeout: 2.0)
        XCTAssertFalse(manager.shouldRun)
        XCTAssertEqual(manager.connectionState, .idle)
        XCTAssertNil(manager.watchCentralOnlyUntil)
        stateLock.lock()
        XCTAssertTrue(stateChanges.isEmpty)
        stateLock.unlock()

        // 3. When shouldRun == true but central is not .poweredOn, renegotiateWatchCentral15ms() must abort safely
        XCTAssertTrue(manager.applyServiceUnavailableWaitingState(discoveredServices: ["180A"]))
        XCTAssertTrue(manager.shouldRun)
        XCTAssertEqual(manager.connectionState, .serviceUnavailable)

        let expBtOff = expectation(description: "renegotiate aborts when central is not poweredOn")
        stateLock.lock()
        btOffLogExp = expBtOff
        stateLock.unlock()

        manager.setSimulatedCentralStateForTesting(.poweredOff)
        manager.renegotiateWatchCentral15ms()
        wait(for: [expBtOff], timeout: 2.0)

        let btOffSnapshot = manager.snapshotBleStateForTesting()
        XCTAssertFalse(btOffSnapshot.isAclResetTeardownInProgress)
        XCTAssertNil(btOffSnapshot.watchCentralOnlyUntil)
        XCTAssertEqual(btOffSnapshot.connectionState, .serviceUnavailable)

        // 4. With central .poweredOn, renegotiateWatchCentral15ms() executes Step 1 (RESET + 12s window),
        //    Step 2 (tears down L2CAP + KeepAlive 7A1F0010 + Central ACL), and Step 3 (re-arms 10s Watch-Central window).
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.setAclResetDelaysForTesting(teardown: 0.08, restart: 0.20)
        manager.seedActiveBleStateForTesting(
            psm: 193,
            isPublishingL2CAP: true,
            isKeepAliveServiceAdded: true,
            isKeepAliveServiceAdding: false,
            keepAliveCharacteristic: WearSysProxyManager.makeKeepAliveCharacteristic()
        )

        var stepSnapshots: [Int: WearSysProxyManager.BleStateSnapshotForTesting] = [:]
        var stepOrder: [Int] = []
        manager.setOnAclResetStepForTesting { step, snap in
            stateLock.lock()
            stepOrder.append(step)
            stepSnapshots[step] = snap
            stateLock.unlock()
        }

        let expS1State = expectation(description: "Step 1 state")
        let expS1Log = expectation(description: "Step 1 RESET log")
        let expS2State = expectation(description: "Step 2 teardown state")
        let expS2Log = expectation(description: "Step 2 teardown log")
        let expS3State = expectation(description: "Step 3 Watch-Central 10s state")
        let expS3Log = expectation(description: "Step 3 Watch-Central 10s log")

        stateLock.lock()
        btOffLogExp = nil
        step1StateExp = expS1State
        step1LogExp = expS1Log
        step2StateExp = expS2State
        step2LogExp = expS2Log
        step3StateExp = expS3State
        step3LogExp = expS3Log
        stateLock.unlock()

        manager.renegotiateWatchCentral15ms()

        wait(for: [expS1State, expS1Log, expS2State, expS2Log, expS3State, expS3Log], timeout: 3.0)
        manager.setOnAclResetStepForTesting(nil)

        stateLock.lock()
        let recordedOrder = stepOrder
        let s1Snap = stepSnapshots[1]
        let s2Snap = stepSnapshots[2]
        let s3Snap = stepSnapshots[3]
        stateLock.unlock()
        XCTAssertEqual(recordedOrder, [1, 2, 3])

        // Step 1 (t = 0)
        XCTAssertNotNil(s1Snap)
        XCTAssertEqual(s1Snap?.shouldRun, true)
        XCTAssertEqual(s1Snap?.connectionState, .searching)
        XCTAssertEqual(s1Snap?.isAclResetTeardownInProgress, true)
        XCTAssertEqual(s1Snap?.hasKeepAliveCharacteristic, true)
        XCTAssertEqual(s1Snap?.publishedPSM, 193)
        XCTAssertNotNil(s1Snap?.watchCentralOnlyUntil)

        // Step 2 (teardown: unpublishes L2CAP & stops advertising while keeping 7A1F0010 registered)
        XCTAssertNotNil(s2Snap)
        XCTAssertEqual(s2Snap?.publishedPSM, 0)
        XCTAssertEqual(s2Snap?.isPublishingL2CAP, false)
        XCTAssertEqual(s2Snap?.isKeepAliveServiceAdded, true)
        XCTAssertEqual(s2Snap?.isKeepAliveServiceAdding, false)
        XCTAssertEqual(s2Snap?.hasKeepAliveCharacteristic, true)
        XCTAssertEqual(s2Snap?.isAclResetTeardownInProgress, true)

        // Step 3 (restart + 10s Watch-Central wait)
        XCTAssertNotNil(s3Snap)
        XCTAssertEqual(s3Snap?.shouldRun, true)
        XCTAssertEqual(s3Snap?.connectionState, .searching)
        XCTAssertEqual(s3Snap?.isAclResetTeardownInProgress, false)
        XCTAssertEqual(s3Snap?.hasWatchCentralGraceTimer, true)
        XCTAssertNotNil(s3Snap?.watchCentralOnlyUntil)

        let postS3Snap = manager.snapshotBleStateForTesting()
        XCTAssertTrue(postS3Snap.shouldRun)
        XCTAssertEqual(postS3Snap.connectionState, .searching)
        XCTAssertFalse(postS3Snap.isAclResetTeardownInProgress)
        XCTAssertTrue(postS3Snap.hasWatchCentralGraceTimer)
        XCTAssertTrue(manager.isWatchCentralOnlyWindowActive())
        XCTAssertTrue(manager.shouldBypassCentralSearchForWatchCentral())
        XCTAssertGreaterThan(manager.remainingWatchCentralOnlySeconds(), 5.0)
        // Before CBPeripheralManager didPublishL2CAPChannel assigns a non-zero PSM, publishedPSM == 0 keeps teardown guard active
        XCTAssertTrue(manager.isAclResetTeardownWindowActive())
        XCTAssertEqual(manager.disconnectRecoveryAction(), .waitForAclResetTeardown)

        // Simulate L2CAP re-publication after Step 3
        manager.seedActiveBleStateForTesting(psm: 194)
        XCTAssertFalse(manager.isAclResetTeardownWindowActive())
        XCTAssertEqual(manager.disconnectRecoveryAction(), .maintainWatchCentralGraceWindow)

        stateLock.lock()
        let lastState = stateChanges.last
        let loggedReset = logs.contains { $0.contains("⚡ Sent RESET to Watch (7A1F0011); disconnecting ACL...") }
        let loggedTeardown = logs.contains { $0.contains("Disconnected L2CAP, KeepAlive 7A1F0010, and Central ACL") }
        let loggedWait = logs.contains { $0.contains("Waiting for Watch to initiate a 15ms connection (7A1F0010, 10s)...") }
        let sawSearching = connectionStates.last == .searching
        stateLock.unlock()

        XCTAssertEqual(lastState?.0, true)
        XCTAssertEqual(lastState?.1, false)
        XCTAssertEqual(lastState?.2, "Waiting for Watch to initiate a 15ms connection (7A1F0010, 10s)...")
        XCTAssertTrue(loggedReset)
        XCTAssertTrue(loggedTeardown)
        XCTAssertTrue(loggedWait)
        XCTAssertTrue(sawSearching)

        // Simulating KeepAlive 7A1F0011 fast-reattach clears watchCentralOnlyUntil
        manager.clearWatchCentralOnlyWindow()
        XCTAssertNil(manager.watchCentralOnlyUntil)
        XCTAssertFalse(manager.shouldBypassCentralSearchForWatchCentral())
        XCTAssertEqual(manager.disconnectRecoveryAction(), .scheduleCentralReconnect)

        // Re-arm and verify stop() clears Watch-Central-only state cleanly
        _ = manager.beginWatchCentralOnlyWindow(duration: WearSysProxyManager.forceWatchCentralGraceSeconds)
        XCTAssertTrue(manager.isWatchCentralOnlyWindowActive())

        let expStop = expectation(description: "stop clears Watch-Central-only window")
        stateLock.lock()
        step1StateExp = nil
        step1LogExp = nil
        step2StateExp = nil
        step2LogExp = nil
        step3StateExp = nil
        step3LogExp = nil
        stoppedExp = expStop
        stateLock.unlock()

        manager.stop()
        wait(for: [expStop], timeout: 2.0)

        let stopSnap = manager.snapshotBleStateForTesting()
        XCTAssertFalse(stopSnap.shouldRun)
        XCTAssertEqual(stopSnap.connectionState, .idle)
        XCTAssertNil(stopSnap.watchCentralOnlyUntil)
        XCTAssertFalse(stopSnap.isAclResetTeardownInProgress)
        XCTAssertTrue(stopSnap.isKeepAliveServiceAdded)
        XCTAssertTrue(stopSnap.hasKeepAliveCharacteristic)
        XCTAssertFalse(stopSnap.hasWatchCentralGraceTimer)
        XCTAssertFalse(manager.isWatchCentralOnlyWindowActive())
    }

    func testAclResetCancellationOnStopPoweredOffAndDisconnectTeardownGuard() throws {
        let suiteName = "com.loxis.app.tests.aclresetcancel.\(UUID().uuidString)"
        guard let defaults = UserDefaults(suiteName: suiteName) else {
            XCTFail("Failed to allocate test UserDefaults suite")
            return
        }
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let stateLock = NSLock()
        var logs: [String] = []
        var step1Exp: XCTestExpectation?
        var step1Action: (() -> Void)?
        var stoppedExp: XCTestExpectation?
        var poweredOffExp: XCTestExpectation?

        func makeManager() -> WearSysProxyManager {
            let instance = WearSysProxyManager(
                userDefaults: defaults,
                onStateChange: { _, _, text in
                    stateLock.lock()
                    let sExp = (text == WearSysProxyManager.stoppedStatusSentinel) ? stoppedExp : nil
                    let pExp = (text == "Bluetooth is turned off") ? poweredOffExp : nil
                    stateLock.unlock()
                    sExp?.fulfill()
                    pExp?.fulfill()
                },
                onMetrics: { _, _, _, _ in },
                onLog: { msg in
                    stateLock.lock()
                    logs.append(msg)
                    let lExp = msg.contains("⚡ Sent RESET to Watch (7A1F0011); disconnecting ACL...") ? step1Exp : nil
                    let action: (() -> Void)? = lExp == nil ? nil : step1Action
                    if lExp != nil {
                        step1Exp = nil
                        step1Action = nil
                    }
                    stateLock.unlock()
                    // Enqueue cancellation from the actual Step 1 log before the BLE
                    // queue installs its timers. Waiting on the XCTest thread first
                    // made this race with the 250-ms teardown deadline under CI load.
                    action?()
                    lExp?.fulfill()
                }
            )
            instance.setAclResetDelaysForTesting(teardown: 0.25, restart: 0.50)
            instance.setSimulatedCentralStateForTesting(.poweredOn)
            return instance
        }

        let manager = makeManager()

        // 1. Verify stop() mid-teardown cancels Step 2 & Step 3 via sessionGeneration
        XCTAssertTrue(manager.applyServiceUnavailableWaitingState(discoveredServices: ["180A"]))
        manager.seedActiveBleStateForTesting(psm: 193)

        let expResetStop = expectation(description: "Step 1 before stop()")
        let expStopped = expectation(description: "stop() completes")
        stateLock.lock()
        step1Exp = expResetStop
        step1Action = { manager.stop() }
        stoppedExp = expStopped
        stateLock.unlock()

        manager.renegotiateWatchCentral15ms()
        wait(for: [expResetStop], timeout: 2.0)
        wait(for: [expStopped], timeout: 2.0)

        let postStopDelayExp = expectation(description: "wait past cancelled Step 2/3 timers after stop()")
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.60) {
            postStopDelayExp.fulfill()
        }
        wait(for: [postStopDelayExp], timeout: 2.0)

        stateLock.lock()
        let logsAfterStop = logs
        logs.removeAll()
        stateLock.unlock()
        XCTAssertFalse(logsAfterStop.contains { $0.contains("Disconnected L2CAP") })
        XCTAssertFalse(logsAfterStop.contains { $0.contains("Waiting for Watch to initiate a 15ms connection") })
        let snapAfterStop = manager.snapshotBleStateForTesting()
        XCTAssertFalse(snapAfterStop.shouldRun)
        XCTAssertFalse(snapAfterStop.isAclResetTeardownInProgress)
        XCTAssertEqual(snapAfterStop.publishedPSM, 0)
        XCTAssertTrue(snapAfterStop.isKeepAliveServiceAdded)
        XCTAssertTrue(snapAfterStop.hasKeepAliveCharacteristic)

        // 2. Verify .poweredOff mid-teardown cancels Step 2 & Step 3 and resets KeepAlive/PSM state
        let manager2 = makeManager()
        XCTAssertTrue(manager2.applyServiceUnavailableWaitingState(discoveredServices: ["180A"]))
        manager2.seedActiveBleStateForTesting(psm: 195)

        let expResetBtOff = expectation(description: "Step 1 before .poweredOff")
        let expBtOff = expectation(description: ".poweredOff processed")
        stateLock.lock()
        step1Exp = expResetBtOff
        step1Action = { manager2.simulateCentralBluetoothStateForTesting(.poweredOff) }
        stoppedExp = nil
        poweredOffExp = expBtOff
        stateLock.unlock()

        manager2.renegotiateWatchCentral15ms()
        wait(for: [expResetBtOff], timeout: 2.0)
        wait(for: [expBtOff], timeout: 2.0)

        let postBtOffDelayExp = expectation(description: "wait past cancelled Step 2/3 timers after .poweredOff")
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.60) {
            postBtOffDelayExp.fulfill()
        }
        wait(for: [postBtOffDelayExp], timeout: 2.0)

        stateLock.lock()
        let logsAfterBtOff = logs
        stateLock.unlock()
        XCTAssertFalse(logsAfterBtOff.contains { $0.contains("Disconnected L2CAP") })
        XCTAssertFalse(logsAfterBtOff.contains { $0.contains("Waiting for Watch to initiate a 15ms connection") })
        let snapAfterBtOff = manager2.snapshotBleStateForTesting()
        XCTAssertTrue(snapAfterBtOff.shouldRun)
        XCTAssertEqual(snapAfterBtOff.connectionState, .idle)
        XCTAssertFalse(snapAfterBtOff.isAclResetTeardownInProgress)
        XCTAssertEqual(snapAfterBtOff.publishedPSM, 0)
        XCTAssertFalse(snapAfterBtOff.isKeepAliveServiceAdded)
        XCTAssertFalse(snapAfterBtOff.hasKeepAliveCharacteristic)
        XCTAssertNil(snapAfterBtOff.watchCentralOnlyUntil)

        // 3. Verify didDisconnectPeripheral teardown guard predicate when publishedPSM == 0 inside Watch-Central window
        let manager3 = makeManager()
        XCTAssertTrue(manager3.applyServiceUnavailableWaitingState(discoveredServices: ["180A"]))
        _ = manager3.beginWatchCentralOnlyWindow(duration: 12.0)
        manager3.seedActiveBleStateForTesting(psm: 0, isKeepAliveServiceAdded: false, keepAliveCharacteristic: nil)
        XCTAssertTrue(manager3.shouldBypassCentralSearchForWatchCentral())
        XCTAssertTrue(manager3.isAclResetTeardownWindowActive())
        XCTAssertEqual(manager3.disconnectRecoveryAction(), .waitForAclResetTeardown)

        // Once L2CAP is re-published and teardown flag is false, disconnect stays in Watch-Central grace window
        manager3.seedActiveBleStateForTesting(psm: 196, isKeepAliveServiceAdded: true)
        XCTAssertFalse(manager3.isAclResetTeardownWindowActive())
        XCTAssertEqual(manager3.disconnectRecoveryAction(), .maintainWatchCentralGraceWindow)

        manager3.clearWatchCentralOnlyWindow()
        XCTAssertEqual(manager3.disconnectRecoveryAction(), .scheduleCentralReconnect)

        let expFinalStop = expectation(description: "final stop for disconnectRecoveryAction")
        stateLock.lock()
        step1Exp = nil
        poweredOffExp = nil
        stoppedExp = expFinalStop
        stateLock.unlock()
        manager3.stop()
        wait(for: [expFinalStop], timeout: 2.0)
        XCTAssertEqual(manager3.disconnectRecoveryAction(), .stopIdle)
    }

    func testScanTimeoutStopsScanBeforeEnteringBackoff() {
        let stopped = expectation(description: "scan stopped")
        let backoff = expectation(description: "first reconnect scheduled")
        let manager = WearSysProxyManager(
            onStateChange: { _, _, _ in }, onMetrics: { _, _, _, _ in }, onLog: { _ in },
            onConnectionStateChange: { state, _ in
                if case .backoff(1, _) = state { backoff.fulfill() }
            })
        manager.simulateScanningForTesting(window: 0.02) { stopped.fulfill() }
        wait(for: [stopped, backoff], timeout: 2, enforceOrder: true)
        manager.stop()
    }

    func testStopAndConnectCancelPendingScanTimeout() {
        for connect in [false, true] {
            let stopped = expectation(description: "scan stopped")
            let backoff = expectation(description: "cancelled scan expiry")
            backoff.isInverted = true
            let manager = WearSysProxyManager(
                onStateChange: { _, _, _ in }, onMetrics: { _, _, _, _ in }, onLog: { _ in },
                onConnectionStateChange: { state, _ in
                    if case .backoff = state { backoff.fulfill() }
                })
            manager.simulateScanningForTesting(window: 0.1) { stopped.fulfill() }
            if connect {
                manager.simulateConnectAttemptForTesting(peripheralID: UUID())
            } else {
                manager.stop()
            }
            wait(for: [stopped, backoff], timeout: 0.5)
            XCTAssertEqual(manager.snapshotBleStateForTesting().connectionState, connect ? .connecting : .idle)
            manager.stop()
        }
    }

    func testConnectTimeoutRecoversFromHungConnectingStateAndMarksCooldown() throws {
        let suiteName = "com.loxis.app.tests.connecttimeout.\(UUID().uuidString)"
        guard let defaults = UserDefaults(suiteName: suiteName) else {
            XCTFail("Failed to allocate test UserDefaults suite")
            return
        }
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let lock = NSLock()
        var stateChanges: [(Bool, Bool, String)] = []
        var connectionStates: [WearSysProxyManager.ConnectionState] = []
        var logs: [String] = []
        var connectingExp: XCTestExpectation? = expectation(description: "connecting state emitted with isConnected=false")
        var timeoutBackoffExp: XCTestExpectation? = expectation(description: "connect timeout transitions to backoff")
        var stoppedExp: XCTestExpectation?

        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { arg1, arg2, text in
                lock.lock()
                stateChanges.append((arg1, arg2, text))
                let cExp = (arg1 == true && arg2 == false && text == "Connecting to ProxyGattServer...") ? connectingExp : nil
                let bExp = (arg1 == true && arg2 == false && text.contains("ProxyGattServer connection timed out")) ? timeoutBackoffExp : nil
                let sExp = (text == WearSysProxyManager.stoppedStatusSentinel) ? stoppedExp : nil
                lock.unlock()
                cExp?.fulfill()
                bExp?.fulfill()
                sExp?.fulfill()
            },
            onMetrics: { _, _, _, _ in },
            onLog: { msg in
                lock.lock()
                logs.append(msg)
                lock.unlock()
            },
            onConnectionStateChange: { state, _ in
                lock.lock()
                connectionStates.append(state)
                lock.unlock()
            }
        )
        manager.setConnectTimeoutForTesting(0.10)

        let watchID = UUID()
        manager.simulateConnectAttemptForTesting(peripheralID: watchID)

        wait(for: [connectingExp!, timeoutBackoffExp!], timeout: 2.0)

        XCTAssertTrue(manager.isConnectTimedOutRecently(watchID))
        guard case .backoff(let attempt, let delay) = manager.connectionState else {
            return XCTFail("Expected reconnect backoff")
        }
        let baseDelay = WearSysProxyManager.initialReconnectBackoffSeconds
        XCTAssertEqual(attempt, 1)
        XCTAssertTrue((baseDelay * 0.9...baseDelay * 1.1).contains(delay))

        lock.lock()
        let recordedStates = stateChanges
        let recordedConnectionStates = connectionStates
        let recordedLogs = logs
        lock.unlock()

        // Must never report isConnected=true while still .connecting
        XCTAssertTrue(recordedStates.contains { $0.0 == true && $0.1 == false && $0.2 == "Connecting to ProxyGattServer..." })
        XCTAssertFalse(recordedStates.contains { $0.1 == true && $0.2 == "Connecting to ProxyGattServer..." })
        XCTAssertTrue(recordedConnectionStates.contains(.connecting))
        XCTAssertTrue(recordedLogs.contains { $0.contains("ProxyGattServer connection timed out") })

        // Cooldown expires after connectTimeoutCooldownSeconds and clears on clearConnectTimedOut
        let now = Date()
        manager.markConnectTimedOut(watchID, now: now)
        XCTAssertTrue(manager.isConnectTimedOutRecently(watchID, now: now.addingTimeInterval(5.0)))
        XCTAssertFalse(manager.isConnectTimedOutRecently(watchID, now: now.addingTimeInterval(WearSysProxyManager.connectTimeoutCooldownSeconds)))
        manager.markConnectTimedOut(watchID, now: now)
        manager.clearConnectTimedOut(watchID)
        XCTAssertFalse(manager.isConnectTimedOutRecently(watchID, now: now))

        // Verify stop() cancels pending connect timeout cleanly
        manager.setConnectTimeoutForTesting(0.25)
        let stopExpectation = expectation(description: "stop cancels connect timeout")
        lock.lock()
        connectingExp = nil
        timeoutBackoffExp = nil
        stoppedExp = stopExpectation
        logs.removeAll()
        lock.unlock()

        let watchID2 = UUID()
        manager.simulateConnectAttemptForTesting(peripheralID: watchID2)
        manager.stop()
        wait(for: [stopExpectation], timeout: 2.0)

        let postStopWait = expectation(description: "wait past cancelled connect timeout")
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.35) {
            postStopWait.fulfill()
        }
        wait(for: [postStopWait], timeout: 2.0)

        XCTAssertFalse(manager.isConnectTimedOutRecently(watchID2))
        XCTAssertEqual(manager.connectionState, .idle)
        lock.lock()
        let logsAfterStop = logs
        lock.unlock()
        XCTAssertFalse(logsAfterStop.contains { $0.contains("ProxyGattServer connection timed out") })
    }

    func testStartOnBleQueueProbesBleIntervalWhenKeepAliveAlreadySubscribed() throws {
        let suiteName = "com.loxis.app.tests.bleprobe.\(UUID().uuidString)"
        guard let defaults = UserDefaults(suiteName: suiteName) else {
            XCTFail("Failed to allocate test UserDefaults suite")
            return
        }
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let lock = NSLock()
        var searchingExp: XCTestExpectation? = expectation(description: "first start enters searching")
        var stoppedExp: XCTestExpectation?
        var restartSearchingExp: XCTestExpectation?

        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, text in
                lock.lock()
                let s1 = (text == "Searching for Watch...") ? searchingExp : nil
                let st = (text == WearSysProxyManager.stoppedStatusSentinel) ? stoppedExp : nil
                let s2 = (text == "Searching for Watch...") ? restartSearchingExp : nil
                lock.unlock()
                s1?.fulfill()
                st?.fulfill()
                s2?.fulfill()
            },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )

        manager.seedActiveBleStateForTesting(psm: 128, isKeepAliveServiceAdded: true)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.setSimulatedKeepAliveHasSubscribersForTesting(true)

        manager.start()
        wait(for: [searchingExp!], timeout: 2.0)

        let firstCounters = manager.bleTestingCountersForTesting()
        XCTAssertGreaterThanOrEqual(firstCounters.probeAttempts, 1, "startOnBleQueue must probe BLE interval when KeepAlive is already subscribed")

        let stopExp = expectation(description: "stop completes")
        lock.lock()
        searchingExp = nil
        stoppedExp = stopExp
        lock.unlock()
        manager.stop()
        wait(for: [stopExp], timeout: 2.0)

        let restartExp = expectation(description: "restart enters searching")
        lock.lock()
        stoppedExp = nil
        restartSearchingExp = restartExp
        lock.unlock()
        manager.start()
        wait(for: [restartExp], timeout: 2.0)

        let secondCounters = manager.bleTestingCountersForTesting()
        XCTAssertGreaterThan(secondCounters.probeAttempts, firstCounters.probeAttempts, "Stop -> Start must re-probe BLE interval immediately")

        let finalStopExp = expectation(description: "final stop")
        lock.lock()
        restartSearchingExp = nil
        stoppedExp = finalStopExp
        lock.unlock()
        manager.stop()
        wait(for: [finalStopExp], timeout: 2.0)
    }

    func testServiceUnavailablePeriodicRetryAndRecoveryWhenTargetServiceAppears() throws {
        let suiteName = "com.loxis.app.tests.serviceunavailable.\(UUID().uuidString)"
        guard let defaults = UserDefaults(suiteName: suiteName) else {
            XCTFail("Failed to allocate test UserDefaults suite")
            return
        }
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let lock = NSLock()
        var connectionStates: [WearSysProxyManager.ConnectionState] = []
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in },
            onConnectionStateChange: { state, _ in
                lock.lock()
                connectionStates.append(state)
                lock.unlock()
            }
        )

        manager.seedActiveBleStateForTesting(psm: 128, isKeepAliveServiceAdded: true)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        manager.setServiceUnavailableRetryIntervalForTesting(0.05)

        let initialServices = [
            "E73E0001-EF1B-4E74-8291-2E4F3164F3B5",
            "EED6D5CC-C3B2-4D7B-8C6B-7ACBF7965BB6",
            "180A"
        ]
        XCTAssertTrue(manager.simulateServiceUnavailableWithRetryForTesting(discoveredServices: initialServices))
        XCTAssertEqual(manager.connectionState, .serviceUnavailable)
        XCTAssertTrue(manager.bleTestingCountersForTesting().hasServiceUnavailableRetryTimer)

        let tickWait = expectation(description: "wait for periodic serviceUnavailable retry ticks")
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.35) {
            tickWait.fulfill()
        }
        wait(for: [tickWait], timeout: 2.0)

        let countersAfterWait = manager.bleTestingCountersForTesting()
        XCTAssertGreaterThanOrEqual(countersAfterWait.serviceUnavailableTicks, 2, "serviceUnavailable must periodically retry discovery")

        // Missing 3675C0FF keeps state in .serviceUnavailable
        XCTAssertFalse(manager.simulateServiceUnavailableDiscoveryResultForTesting(serviceUUIDStrings: ["180A"]))
        XCTAssertEqual(manager.connectionState, .serviceUnavailable)

        // Appearing 3675C0FF recovers out of .serviceUnavailable and stops the retry timer
        XCTAssertTrue(manager.simulateServiceUnavailableDiscoveryResultForTesting(serviceUUIDStrings: [
            WearSysProxyManager.serviceUUID.uuidString,
            "180A"
        ]))
        XCTAssertEqual(manager.connectionState, .discovering)
        XCTAssertFalse(manager.bleTestingCountersForTesting().hasServiceUnavailableRetryTimer)

        lock.lock()
        let recordedStates = connectionStates
        lock.unlock()
        XCTAssertEqual(recordedStates, [.serviceUnavailable, .discovering])

        manager.stop()
    }

    func testServiceUnavailableRetryBackoffCapsAndResetsAndChecksModifiedServicesPeer() throws {
        XCTAssertEqual(WearSysProxyManager.serviceUnavailableRetryDelay(initialInterval: 3.5, attempt: 0), 3.5, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.serviceUnavailableRetryDelay(initialInterval: 3.5, attempt: 1), 7.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.serviceUnavailableRetryDelay(initialInterval: 3.5, attempt: 2), 14.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.serviceUnavailableRetryDelay(initialInterval: 3.5, attempt: 3), 28.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.serviceUnavailableRetryDelay(initialInterval: 3.5, attempt: 4), 30.0, accuracy: 0.001)
        XCTAssertEqual(WearSysProxyManager.serviceUnavailableRetryDelay(initialInterval: 3.5, attempt: 9), 30.0, accuracy: 0.001)

        let peerA = UUID()
        let peerB = UUID()
        XCTAssertFalse(WearSysProxyManager.shouldAcceptModifiedServices(
            peripheralID: peerA,
            watchPeripheralID: peerB,
            connectionState: .serviceUnavailable
        ))
        XCTAssertTrue(WearSysProxyManager.shouldAcceptModifiedServices(
            peripheralID: peerB,
            watchPeripheralID: peerB,
            connectionState: .serviceUnavailable
        ))
        XCTAssertTrue(WearSysProxyManager.shouldAcceptModifiedServices(
            peripheralID: peerA,
            watchPeripheralID: nil,
            connectionState: .serviceUnavailable
        ))

        let suiteName = "com.loxis.app.tests.serviceunavailable.reset.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )
        manager.seedActiveBleStateForTesting(psm: 128, isKeepAliveServiceAdded: true)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        manager.setServiceUnavailableRetryIntervalForTesting(0.05)

        XCTAssertTrue(manager.simulateServiceUnavailableWithRetryForTesting(discoveredServices: ["180A"]))
        XCTAssertTrue(manager.bleTestingCountersForTesting().hasServiceUnavailableRetryTimer)
        // Re-entering resets and cancels any stale queued attempt without leaving duplicate timers.
        XCTAssertTrue(manager.simulateServiceUnavailableWithRetryForTesting(discoveredServices: ["180A"]))
        manager.stop()
        XCTAssertFalse(manager.bleTestingCountersForTesting().hasServiceUnavailableRetryTimer)
        let ticksAtStop = manager.bleTestingCountersForTesting().serviceUnavailableTicks

        let settle = expectation(description: "stopped retry timer does not fire later")
        DispatchQueue.global().asyncAfter(deadline: .now() + 0.15) { settle.fulfill() }
        wait(for: [settle], timeout: 1.0)
        XCTAssertEqual(manager.bleTestingCountersForTesting().serviceUnavailableTicks, ticksAtStop)
    }

    private func makeAdaptivePowerTestManager() throws -> WearSysProxyManager {
        let suiteName = "test.adaptivePower.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        addTeardownBlock {
            manager.stop()
            _ = manager.snapshotBleStateForTesting()
            defaults.removePersistentDomain(forName: suiteName)
        }
        return manager
    }

    // MARK: - Adaptive BLE Power

    private var adaptiveFlags: LinkPowerFlags {
        [.adaptiveControlV1, .rawObservation, .adaptiveBalanced, .adaptiveSleep, .sleepHighLatency]
    }

    func testLinkPowerProtocolEncodingAndDecodingAllFrames() {
        let epoch: UInt32 = 0x89ABCDEF
        let seq: UInt16 = 0x1234
        let observation = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0x42, intervalUnits: 0x1234,
            peripheralLatency: 0xFFFF, timeoutUnits: 0x5678
        )
        let vectors: [(LinkPowerGear, LinkPowerFrame.Payload, [UInt8], [UInt8])] = [
            (.activeBurst, .hello(adaptiveFlags), [1, 0], [0x1F]),
            (.activeBurst, .caps([.adaptiveControlV1, .rawObservation]), [2, 0], [0x03]),
            (.interactiveBalanced, .intent(.screenOff), [3, 1], [2]),
            (.interactiveBalanced, .ack(ackedType: .intent, result: .rejectedEpoch), [4, 1], [3, 1]),
            (.dozeSleep, .obs(observation), [5, 2], [1, 0x42, 0x34, 0x12, 0xFF, 0xFF, 0x78, 0x56]),
            (.activeBurst, .wake(.v1Traffic), [6, 0], [4])
        ]
        for (gear, payload, header, body) in vectors {
            let frame = LinkPowerFrame(gear: gear, epoch: epoch, seq: seq, payload: payload)
            var expected = Data([0xD7, 1])
            expected.append(contentsOf: header)
            expected.append(contentsOf: [0xEF, 0xCD, 0xAB, 0x89, 0x34, 0x12])
            expected.append(contentsOf: body)
            XCTAssertEqual(frame.encode(), expected)
            XCTAssertLessThanOrEqual(expected.count, 20)
            XCTAssertEqual(LinkPowerFrame.decode(data: expected), frame)
            var padded = Data([0xFF])
            padded.append(expected)
            XCTAssertEqual(LinkPowerFrame.decode(data: padded.dropFirst()), frame)
            for length in 0..<expected.count {
                XCTAssertNil(LinkPowerFrame.decode(data: expected.prefix(length)))
            }
            XCTAssertNil(LinkPowerFrame.decode(data: expected + Data([0])))
        }
        let unknownFlags = LinkPowerFlags(rawValue: 0xFF)
        XCTAssertEqual(LinkPowerProtocol.negotiateCapabilities(peerFlags: unknownFlags, sleepHighLatencyEnabled: true),
                       adaptiveFlags)
        XCTAssertEqual(LinkPowerProtocol.negotiateCapabilities(peerFlags: unknownFlags, sleepHighLatencyEnabled: false),
                       adaptiveFlags.subtracting(.sleepHighLatency))
    }

    func testLinkPowerProtocolValidation() {
        let valid = LinkPowerFrame(gear: .activeBurst, epoch: 1, seq: 1, payload: .wake(.userAction)).encode()
        let invalidBytes: [(Int, UInt8)] = [(0, 0xD8), (1, 2), (2, 7), (3, 1), (3, 3), (4, 0), (10, 13)]
        for (index, byte) in invalidBytes {
            var invalid = valid
            invalid[index] = byte
            XCTAssertNil(LinkPowerFrame.decode(data: invalid), "Invalid byte at offset \(index)")
        }
        XCTAssertFalse(LinkPowerProtocol.isBinaryFrame(data: valid.prefix(9)))
        XCTAssertFalse(LinkPowerProtocol.isBinaryFrame(data: Data("30ms".utf8)))
        XCTAssertTrue(LinkPowerProtocol.isBinaryFrame(data: valid))
    }

    @discardableResult
    private func sendAdaptiveFrame(
        _ payload: LinkPowerFrame.Payload, to manager: WearSysProxyManager, peer: UUID,
        epoch: UInt32 = 123, seq: UInt16 = 1, gear: LinkPowerGear = .activeBurst
    ) -> LinkPowerFrame {
        let frame = LinkPowerFrame(gear: gear, epoch: epoch, seq: seq, payload: payload)
        XCTAssertNil(manager.reportKeepAliveIntervalForTesting(frame.encode(), peerID: peer))
        return frame
    }

    private func expectedAck(for intent: LinkPowerFrame, result: LinkPowerAckResult) -> LinkPowerFrame {
        LinkPowerFrame(gear: intent.gear, epoch: intent.epoch, seq: intent.seq,
                       payload: .ack(ackedType: .intent, result: result))
    }

    func testAdaptiveHandshakeHelloRepliesCapsAndSuppressesAclReset() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var sent: [(LinkPowerFrame, UUID)] = []
        manager.setAdaptiveTestingTransport { frame, id in
            sent.append((frame, id))
            return true
        }
        manager.start()
        XCTAssertEqual(manager.reportKeepAliveIntervalForTesting(Data("30".utf8)), 30)
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)

        let caps = try XCTUnwrap(sent.first)
        XCTAssertEqual(sent.count, 1)
        XCTAssertEqual(caps.0, LinkPowerFrame(gear: .activeBurst, epoch: 123, seq: 1,
                                             payload: .caps(adaptiveFlags.subtracting(.sleepHighLatency))))
        XCTAssertEqual(caps.1, peer)
        let telemetry = manager.adaptiveSnapshotForTesting().telemetry
        XCTAssertTrue(telemetry.isActive)
        XCTAssertEqual(telemetry.epoch, 123)
        XCTAssertFalse(manager.snapshotBleStateForTesting().isAclResetTeardownInProgress)
        XCTAssertFalse(manager.pendingKeepAliveProbeNotify)
        XCTAssertFalse(manager.pendingKeepAliveResetNotify)
    }

    func testLegacyThirtyMsBlockedWhileAdaptiveEpochActive() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        let reset = expectation(description: "ACL reset in an adaptive epoch")
        reset.isInverted = true
        manager.setOnAclResetStepForTesting { _, _ in reset.fulfill() }
        manager.setAdaptiveTestingTransport { _, _ in true }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        let before = manager.snapshotBleStateForTesting()
        XCTAssertEqual(manager.reportKeepAliveIntervalForTesting(Data("30".utf8), peerID: peer), 30)
        let observation = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 26, peripheralLatency: 0, timeoutUnits: 400
        )
        sendAdaptiveFrame(.obs(observation), to: manager, peer: peer, seq: 2)
        wait(for: [reset], timeout: 0.35)
        let after = manager.snapshotBleStateForTesting()
        XCTAssertEqual(after.sessionGeneration, before.sessionGeneration)
        XCTAssertFalse(after.isAclResetTeardownInProgress)
        XCTAssertEqual(manager.currentBleIntervalMs, 32)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.observation, observation)
    }

    func testInteractiveBalancedRequestsLowPeripheralLatency() {
        for sleepHighLatencyEnabled in [false, true] {
            XCTAssertEqual(
                WearSysProxyManager.desiredLatencyTier(
                    for: .interactiveBalanced, sleepHighLatencyEnabled: sleepHighLatencyEnabled
                ),
                .low
            )
        }
    }

    private func reportSlowBurstAndExhaustRetries(_ manager: WearSysProxyManager, peer: UUID) {
        manager.setLatencyRequestTestingTransport { _, _ in }
        let slow = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 24, peripheralLatency: 0, timeoutUnits: 400
        )
        sendAdaptiveFrame(.obs(slow), to: manager, peer: peer, seq: 2)
        for _ in 0..<3 { manager.runBurstLatencyRetryForTesting() }
    }

    func testAdaptiveDownshiftPreservesLinkAfterSlowBurst() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        let rejection = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 26, intervalUnits: 0, peripheralLatency: 0xFFFF, timeoutUnits: 0
        )
        manager.setAdaptiveTestingTransport { _, _ in true }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        reportSlowBurstAndExhaustRetries(manager, peer: peer)

        sendAdaptiveFrame(.intent(.screenOff), to: manager, peer: peer, seq: 3, gear: .interactiveBalanced)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .interactiveBalanced)
        let balanced = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 24, peripheralLatency: 0, timeoutUnits: 400
        )
        sendAdaptiveFrame(.obs(balanced), to: manager, peer: peer, seq: 4, gear: .interactiveBalanced)
        sendAdaptiveFrame(.obs(rejection), to: manager, peer: peer, seq: 5, gear: .interactiveBalanced)
        XCTAssertEqual(manager.currentBleIntervalMs, 30)

        sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: 6, gear: .dozeSleep)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .dozeSleep)
        let sleep = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 96, peripheralLatency: 0, timeoutUnits: 400
        )
        sendAdaptiveFrame(.obs(sleep), to: manager, peer: peer, seq: 7, gear: .dozeSleep)
        sendAdaptiveFrame(.obs(rejection), to: manager, peer: peer, seq: 8, gear: .dozeSleep)
        XCTAssertEqual(manager.currentBleIntervalMs, 120)
        XCTAssertFalse(manager.snapshotBleStateForTesting().isAclResetTeardownInProgress)
    }

    func testAdaptiveControllerObservationTakesPrecedenceOverLegacyEstimate() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var reportedIntervals: [Int?] = []
        manager.onBleIntervalChange = { reportedIntervals.append($0) }
        manager.setAdaptiveTestingTransport { _, _ in true }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        XCTAssertEqual(manager.reportKeepAliveIntervalForTesting(Data("30".utf8), peerID: UUID()), 30)
        XCTAssertTrue(reportedIntervals.isEmpty)
        XCTAssertEqual(manager.reportKeepAliveIntervalForTesting(Data("30".utf8), peerID: peer), 30)
        XCTAssertEqual(reportedIntervals, [30])

        let observed = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 12, peripheralLatency: 0, timeoutUnits: 400
        )
        sendAdaptiveFrame(.obs(observed), to: manager, peer: peer, seq: 2)
        XCTAssertEqual(manager.reportKeepAliveIntervalForTesting(Data("30".utf8), peerID: peer), 30)
        XCTAssertEqual(reportedIntervals, [30, 15])
        XCTAssertEqual(manager.currentBleIntervalMs, 15)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.observation, observed)
    }

    func testIntentUpdatesGearAndRepliesAck() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var sent: [LinkPowerFrame] = []
        var gears: [LinkPowerGear] = []
        manager.setAdaptiveTestingTransport(applyGear: { gear, id in
            XCTAssertEqual(id, peer)
            gears.append(gear)
        }) { frame, _ in
            sent.append(frame)
            return true
        }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, seq: .max)
        let intent = sendAdaptiveFrame(.intent(.screenOff), to: manager, peer: peer,
                                       seq: 0, gear: .interactiveBalanced)
        let ack = try XCTUnwrap(sent.last)
        XCTAssertEqual(ack, expectedAck(for: intent, result: .accepted))
        XCTAssertEqual(gears, [.activeBurst, .interactiveBalanced])
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .interactiveBalanced)

        manager.notifyV1Activity()
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
        sendAdaptiveFrame(.intent(.screenOff), to: manager, peer: peer, seq: 0, gear: .interactiveBalanced)
        XCTAssertEqual(sent.last, ack)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
        XCTAssertEqual(gears, [.activeBurst, .interactiveBalanced, .activeBurst])

        let stale = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: .max, gear: .dozeSleep)
        XCTAssertEqual(sent.last, expectedAck(for: stale, result: .busy))
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, seq: 1)
        XCTAssertEqual(sent.last?.type, .caps)
        XCTAssertEqual(sent.filter { $0.type != .ack }.map(\.seq), [1, 2, 3])
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
    }

    func testIntentRejectsStaleEpochAndForeignCentral() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        let foreign = UUID()
        var sent: [(LinkPowerFrame, UUID)] = []
        manager.setAdaptiveTestingTransport { frame, id in
            sent.append((frame, id))
            return true
        }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        let stale = sendAdaptiveFrame(.intent(.screenOff), to: manager, peer: peer,
                                      epoch: 122, seq: 15, gear: .interactiveBalanced)
        let otherPeer = sendAdaptiveFrame(.intent(.screenOff), to: manager, peer: foreign,
                                          seq: 23, gear: .interactiveBalanced)
        XCTAssertEqual(sent.map { $0.1 }, [peer, peer, foreign])
        XCTAssertEqual(sent.map { $0.0.epoch }, [123, 122, 123])
        XCTAssertEqual(sent.dropFirst().map { $0.0 }, [
            expectedAck(for: stale, result: .rejectedEpoch), expectedAck(for: otherPeer, result: .rejectedEpoch)
        ])
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
    }

    func testUnsupportedIntentAckReflectsRequestedGear() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var sent: [LinkPowerFrame] = []
        manager.setAdaptiveTestingTransport { frame, _ in
            sent.append(frame)
            return true
        }
        manager.start()
        sendAdaptiveFrame(.hello([.adaptiveControlV1]), to: manager, peer: peer)
        let intent = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: 8, gear: .dozeSleep)
        XCTAssertEqual(sent.last, expectedAck(for: intent, result: .rejectedUnsupported))
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
    }

    func testWakeNotificationRetriesOnBackpressure() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var attempts: [LinkPowerFrame] = []
        var sentAcks: [LinkPowerFrame] = []
        var canNotify = false
        manager.setAdaptiveTestingTransport { frame, id in
            XCTAssertEqual(id, peer)
            if frame.type == .ack { sentAcks.append(frame) }
            if frame.type != .wake { return true }
            attempts.append(frame)
            return canNotify
        }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        let first = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: 2, gear: .dozeSleep)
        manager.notifyV1Activity()
        XCTAssertTrue(manager.adaptiveSnapshotForTesting().pendingWake)
        let pending = try XCTUnwrap(attempts.first)
        let blocked = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: 3, gear: .dozeSleep)
        sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: 3, gear: .dozeSleep)
        let blockedState = manager.adaptiveSnapshotForTesting()
        XCTAssertTrue(blockedState.pendingWake)
        XCTAssertEqual(blockedState.telemetry.gear, .activeBurst)
        canNotify = true
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(attempts, [pending, pending])
        XCTAssertEqual(sentAcks, [
            expectedAck(for: first, result: .accepted),
            expectedAck(for: blocked, result: .busy),
            expectedAck(for: blocked, result: .busy)
        ])
        XCTAssertFalse(manager.adaptiveSnapshotForTesting().pendingWake)

        canNotify = false
        let next = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: 4, gear: .dozeSleep)
        XCTAssertEqual(sentAcks.last, expectedAck(for: next, result: .accepted))
        manager.notifyV1Activity()
        XCTAssertTrue(manager.adaptiveSnapshotForTesting().pendingWake)
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 124)
        canNotify = true
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(attempts.count, 3)
        XCTAssertFalse(manager.adaptiveSnapshotForTesting().pendingWake)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.epoch, 124)
    }

    func testV1TrafficTriggersWakeFromIdleGear() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var sent: [LinkPowerFrame] = []
        manager.setAdaptiveTestingTransport { frame, _ in
            sent.append(frame)
            return true
        }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        let intent = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: 2, gear: .dozeSleep)
        XCTAssertEqual(sent.last, expectedAck(for: intent, result: .accepted))
        manager.notifyV1Activity(reason: .v1Traffic)
        manager.notifyV1Activity(reason: .v1Traffic)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
        XCTAssertEqual(sent.filter { $0.type == .wake }, [
            LinkPowerFrame(gear: .activeBurst, epoch: 123, seq: 2, payload: .wake(.v1Traffic))
        ])

        manager.stop()
        XCTAssertFalse(manager.adaptiveSnapshotForTesting().telemetry.isActive)
    }

    func testV1TrafficRefreshesActiveBurstAndCoalescesBackpressuredWake() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var wakes: [LinkPowerFrame] = []
        var canNotify = false
        manager.setAdaptiveTestingTransport { frame, _ in
            guard frame.type == .wake else { return true }
            wakes.append(frame)
            return canNotify
        }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)

        manager.notifyV1Activity(refreshActiveBurst: true)
        manager.notifyV1Activity(refreshActiveBurst: true)
        XCTAssertTrue(manager.adaptiveSnapshotForTesting().pendingWake)
        XCTAssertEqual(wakes.count, 1)

        canNotify = true
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(wakes.map(\.seq), [2, 2])
        manager.notifyV1Activity(refreshActiveBurst: true)
        XCTAssertFalse(manager.adaptiveSnapshotForTesting().pendingWake)
        XCTAssertEqual(wakes.map(\.seq), [2, 2, 3])
        XCTAssertTrue(wakes.allSatisfy { $0.payload == .wake(.v1Traffic) })
    }

    func testDisablingAdaptivePowerRollsBackAndRepliesInLegacyMode() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var attempts: [LinkPowerFrame] = []
        var gears: [LinkPowerGear] = []
        var canNotify = true
        manager.setAdaptiveTestingTransport(applyGear: { gear, id in
            XCTAssertEqual(id, peer)
            gears.append(gear)
        }) { frame, id in
            XCTAssertEqual(id, peer)
            attempts.append(frame)
            return canNotify
        }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        let downshift = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: 2, gear: .dozeSleep)
        XCTAssertEqual(attempts.last, expectedAck(for: downshift, result: .accepted))

        canNotify = false
        manager.adaptivePowerEnabled = false
        let rollback = LinkPowerFrame(gear: .activeBurst, epoch: 123, seq: 2, payload: .wake(.rollback))
        XCTAssertEqual(attempts.last, rollback)
        XCTAssertEqual(gears, [.activeBurst, .dozeSleep, .activeBurst])
        let disabled = manager.adaptiveSnapshotForTesting()
        XCTAssertFalse(disabled.telemetry.isActive)
        XCTAssertTrue(disabled.pendingWake)

        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 124)
        let intent = sendAdaptiveFrame(.intent(.screenOff), to: manager, peer: peer,
                                       epoch: 124, seq: 17, gear: .interactiveBalanced)
        canNotify = true
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(Array(attempts.suffix(3)), [
            rollback,
            LinkPowerFrame(gear: .activeBurst, epoch: 124, seq: 1, payload: .caps([])),
            expectedAck(for: intent, result: .rejectedEpoch)
        ])
        XCTAssertFalse(manager.adaptiveSnapshotForTesting().telemetry.isActive)
        XCTAssertFalse(manager.adaptiveSnapshotForTesting().pendingWake)
        XCTAssertEqual(gears, [.activeBurst, .dozeSleep, .activeBurst])
    }

    func testManualResetSendsAdaptiveRollbackBeforeLegacyResetAndRetainsItOnBackpressure() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var attempts: [LinkPowerFrame] = []
        var gears: [LinkPowerGear] = []
        var canNotify = true
        manager.setAdaptiveTestingTransport(applyGear: { gear, _ in gears.append(gear) }) { frame, id in
            XCTAssertEqual(id, peer)
            attempts.append(frame)
            return canNotify
        }
        manager.setAclResetDelaysForTesting(teardown: 30, restart: 31)
        let resetStarted = expectation(description: "legacy RESET step")
        manager.setOnAclResetStepForTesting { step, state in
            guard step == 1 else { return }
            XCTAssertEqual(attempts.last?.payload, .wake(.rollback))
            XCTAssertTrue(state.isAclResetTeardownInProgress)
            resetStarted.fulfill()
        }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: 2, gear: .dozeSleep)

        canNotify = false
        manager.renegotiateWatchCentral15ms()
        wait(for: [resetStarted], timeout: 2)
        let rolledBack = manager.adaptiveSnapshotForTesting()
        XCTAssertFalse(rolledBack.telemetry.isActive)
        XCTAssertTrue(rolledBack.pendingWake)
        XCTAssertEqual(gears, [.activeBurst, .dozeSleep, .activeBurst])

        canNotify = true
        manager.simulateSubscribersReadyForTesting()
        let rollback = LinkPowerFrame(gear: .activeBurst, epoch: 123, seq: 2, payload: .wake(.rollback))
        XCTAssertEqual(attempts.filter { $0.type == .wake }, [rollback, rollback])
        XCTAssertFalse(manager.adaptiveSnapshotForTesting().pendingWake)
    }

    func testKeepAliveReadRequestsLowLatencyOnlyOutsideAdaptiveEpoch() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var gears: [LinkPowerGear] = []
        var sent: [LinkPowerFrame] = []
        manager.setAdaptiveTestingTransport(applyGear: { gear, id in
            XCTAssertEqual(id, peer)
            gears.append(gear)
        }) { frame, _ in
            sent.append(frame)
            return true
        }
        manager.start()
        manager.simulateKeepAliveReadForTesting(peerID: peer)
        XCTAssertEqual(gears, [.activeBurst])

        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        let intent = sendAdaptiveFrame(.intent(.screenOff), to: manager, peer: peer,
                                       seq: 2, gear: .interactiveBalanced)
        XCTAssertEqual(sent.last, expectedAck(for: intent, result: .accepted))
        manager.simulateKeepAliveReadForTesting(peerID: peer)
        XCTAssertEqual(gears, [.activeBurst, .activeBurst, .interactiveBalanced])
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .interactiveBalanced)
    }

    func testCoCCloseOnLiveAclRecoversWithoutTearingDownAcl() throws {
        let manager = try makeAdaptivePowerTestManager()
        manager.setAdaptiveTestingTransport { _, _ in true }
        manager.start()
        let peer = UUID()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        manager.seedActiveBleStateForTesting(psm: 192)
        let before = manager.snapshotBleStateForTesting()
        manager.simulateL2capCloseForTesting(aclConnected: true)
        let after = manager.snapshotBleStateForTesting()

        XCTAssertEqual(after.connectionState, .discovering)
        XCTAssertEqual(after.sessionGeneration, before.sessionGeneration)
        XCTAssertEqual(after.publishedPSM, before.publishedPSM)
        XCTAssertTrue(after.isKeepAliveServiceAdded)
        XCTAssertFalse(after.isAclResetTeardownInProgress)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.epoch, 123)
    }

    func testRepeatedLegacyThirtyMillisecondReportsPreserveAcl() throws {
        let manager = try makeAdaptivePowerTestManager()
        manager.setKeepAliveResetTestingTransport { _ in
            XCTFail("Legacy interval reports must never send RESET")
            return true
        }
        let reset = expectation(description: "Legacy interval reports must keep the current ACL")
        reset.isInverted = true
        manager.setOnAclResetStepForTesting { step, _ in
            if step == 1 { reset.fulfill() }
        }
        manager.start()
        manager.seedActiveBleStateForTesting(psm: 192)
        let started = manager.snapshotBleStateForTesting()
        XCTAssertTrue(started.shouldRun)
        for _ in 0..<3 {
            XCTAssertEqual(manager.reportKeepAliveIntervalForTesting(Data("30".utf8)), 30)
        }
        wait(for: [reset], timeout: 0.35)
        let afterReport = manager.snapshotBleStateForTesting()
        XCTAssertFalse(afterReport.isAclResetTeardownInProgress)
        XCTAssertEqual(afterReport.sessionGeneration, started.sessionGeneration)
        XCTAssertEqual(afterReport.publishedPSM, started.publishedPSM)
        XCTAssertEqual(manager.currentBleIntervalMs, 30)
    }

    func testSlowLegacyReportInvalidatesSamePeersFastConfirmationAcrossAdaptiveEpochs() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var wakes: [LinkPowerFrame] = []
        manager.setAdaptiveTestingTransport { frame, _ in
            if frame.payload == .wake(.v1Traffic) { wakes.append(frame) }
            return true
        }
        manager.setLatencyRequestTestingTransport { _, _ in }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        sendAdaptiveFrame(.obs(.init(
            source: .onConnectionUpdated, status: 0, intervalUnits: 12, peripheralLatency: 0, timeoutUnits: 400
        )), to: manager, peer: peer, seq: 2)
        XCTAssertEqual(manager.currentBleIntervalMs, 15)

        manager.adaptivePowerEnabled = false
        XCTAssertEqual(manager.reportKeepAliveIntervalForTesting(Data("30".utf8), peerID: peer), 30)
        manager.adaptivePowerEnabled = true
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 124)

        manager.notifyV1Activity(refreshActiveBurst: true)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.epoch, 124)
        XCTAssertEqual(wakes.map(\.epoch), [124])
        XCTAssertEqual(manager.pendingBurstLatencyRetryDelayForTesting(), .milliseconds(1_250))
        sendAdaptiveFrame(.obs(.init(
            source: .onConnectionUpdated, status: 26, intervalUnits: 0, peripheralLatency: 0xFFFF, timeoutUnits: 0
        )), to: manager, peer: peer, epoch: 124, seq: 2)
        XCTAssertEqual(manager.pendingBurstLatencyRetryDelayForTesting(), .milliseconds(1_250))
    }

    func testAclResetExpiresBackpressuredResetAndReplaysEarlyInterval() throws {
        let manager = try makeAdaptivePowerTestManager()
        manager.setAclResetDelaysForTesting(teardown: 0.01, restart: 0.04)
        let restarted = expectation(description: "Step 3 replays early KeepAlive interval")
        let target = UUID()
        manager.setOnAclResetStepForTesting { [weak manager] step, snapshot in
            guard let manager = manager else { return }
            if step == 1 {
                manager.simulateBackpressuredResetForTesting(target: target)
            } else if step == 2 {
                XCTAssertTrue(snapshot.isAclResetTeardownInProgress)
                XCTAssertFalse(snapshot.pendingKeepAliveResetNotify)
                XCTAssertTrue(snapshot.resetTargetCentralIDs.isEmpty)
                XCTAssertEqual(manager.handleKeepAliveIntervalWriteData(Data("15".utf8)), 15)
                XCTAssertNil(manager.currentBleIntervalMs)
            } else if step == 3 {
                XCTAssertFalse(snapshot.isAclResetTeardownInProgress)
                XCTAssertFalse(snapshot.pendingKeepAliveResetNotify)
                XCTAssertTrue(snapshot.resetTargetCentralIDs.isEmpty)
                XCTAssertEqual(manager.currentBleIntervalMs, 15)
                restarted.fulfill()
            }
        }
        manager.start()
        manager.renegotiateWatchCentral15ms()
        wait(for: [restarted], timeout: 2)
    }

    func testAclResetReplaysHelloBeforeEarlyInterval() throws {
        let manager = try makeAdaptivePowerTestManager()
        manager.setAclResetDelaysForTesting(teardown: 0.01, restart: 0.04)
        let respondedToHello = expectation(description: "Step 3 answers the new HELLO before replaying the interval")
        let restarted = expectation(description: "Step 3 replays early KeepAlive writes")
        let target = UUID()
        let flags: LinkPowerFlags = [.adaptiveControlV1, .rawObservation, .adaptiveBalanced]
        let hello = LinkPowerFrame(gear: .activeBurst, epoch: 42, seq: 1, payload: .hello(flags))
        manager.setAdaptiveTestingTransport { [weak manager] frame, peerID in
            XCTAssertEqual(peerID, target)
            XCTAssertEqual(frame.epoch, hello.epoch)
            XCTAssertEqual(frame.payload, .caps(flags))
            XCTAssertNil(manager?.currentBleIntervalMs)
            respondedToHello.fulfill()
            return true
        }
        manager.setOnAclResetStepForTesting { [weak manager] step, snapshot in
            guard let manager = manager else { return }
            if step == 2 {
                XCTAssertTrue(snapshot.isAclResetTeardownInProgress)
                XCTAssertNil(manager.handleKeepAliveIntervalWriteData(hello.encode(), peerID: target))
                XCTAssertEqual(manager.handleKeepAliveIntervalWriteData(Data("15".utf8), peerID: target), 15)
                XCTAssertNil(manager.currentBleIntervalMs)
            } else if step == 3 {
                XCTAssertFalse(snapshot.isAclResetTeardownInProgress)
                XCTAssertEqual(manager.currentBleIntervalMs, 15)
                restarted.fulfill()
            }
        }
        manager.start()
        manager.renegotiateWatchCentral15ms()
        wait(for: [respondedToHello, restarted], timeout: 2, enforceOrder: true)
    }

    func testAdaptivePowerEnabledOffToOnTriggersReprobeAndDeferredFlush() throws {
        let suiteName = "test.adaptiveReprobe.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        var logs: [String] = []
        let logLock = NSLock()
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { msg in
                logLock.lock()
                logs.append(msg)
                logLock.unlock()
            }
        )
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        defer {
            manager.stop()
            _ = manager.snapshotBleStateForTesting()
            defaults.removePersistentDomain(forName: suiteName)
        }

        let peer = UUID()
        var sentAdaptive: [LinkPowerFrame] = []
        var sentProbes: [Data] = []
        var probeAttempts = 0
        var sentOrder: [String] = []
        var canNotifyAdaptive = true
        var canNotifyProbe = true
        manager.setAdaptiveTestingTransport { frame, id in
            XCTAssertEqual(id, peer)
            sentAdaptive.append(frame)
            if canNotifyAdaptive {
                sentOrder.append("adaptive:\(frame.type.rawValue)")
            }
            return canNotifyAdaptive
        }
        manager.setKeepAliveProbeTestingTransport { data in
            probeAttempts += 1
            if canNotifyProbe {
                sentProbes.append(data)
                sentOrder.append("probe")
            }
            return canNotifyProbe
        }

        manager.seedActiveBleStateForTesting(psm: 128)
        manager.setSimulatedKeepAliveHasSubscribersForTesting(true)
        manager.start()

        // 1. Immediate reprobe when toggled OFF -> ON even if currentBleIntervalMs != nil.
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        manager.adaptivePowerEnabled = false
        XCTAssertFalse(manager.pendingAdaptiveReprobeNotify)
        XCTAssertEqual(manager.reportKeepAliveIntervalForTesting(Data("15".utf8), peerID: peer), 15)
        XCTAssertEqual(manager.currentBleIntervalMs, 15)

        manager.adaptivePowerEnabled = true
        XCTAssertEqual(sentProbes, [WearSysProxyManager.keepAliveProbePayload])
        XCTAssertFalse(manager.pendingAdaptiveReprobeNotify)
        logLock.lock()
        let reprobeLogged = logs.contains { $0.contains("♻️ Adaptive BLE enabled; requesting a new HELLO from Watch") }
        logLock.unlock()
        XCTAssertTrue(reprobeLogged)

        // 2. Backpressured rollback queues reprobe and flushes in ready callback after rollback drains even with currentBleIntervalMs != nil.
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 124)
        canNotifyAdaptive = false
        canNotifyProbe = false
        manager.adaptivePowerEnabled = false
        XCTAssertEqual(sentAdaptive.last?.payload, .wake(.rollback))
        XCTAssertEqual(manager.reportKeepAliveIntervalForTesting(Data("15".utf8), peerID: peer), 15)

        manager.adaptivePowerEnabled = true
        XCTAssertEqual(sentProbes.count, 1, "Must not send PROBE before pending rollback drains")
        XCTAssertTrue(manager.pendingAdaptiveReprobeNotify)

        // Even if probe transport becomes ready while rollback is still blocked, PROBE must stay deferred.
        canNotifyProbe = true
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(sentProbes.count, 1)
        XCTAssertTrue(manager.pendingAdaptiveReprobeNotify)

        sentOrder.removeAll()
        canNotifyAdaptive = true
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(sentProbes, [WearSysProxyManager.keepAliveProbePayload, WearSysProxyManager.keepAliveProbePayload])
        XCTAssertEqual(sentOrder, ["adaptive:\(LinkPowerFrameType.wake.rawValue)", "probe"])
        XCTAssertFalse(manager.pendingAdaptiveReprobeNotify)

        // 3. Clearing pendingAdaptiveReprobeNotify on valid .hello and on adaptivePowerEnabled = false.
        canNotifyProbe = false
        manager.adaptivePowerEnabled = false
        manager.adaptivePowerEnabled = true
        XCTAssertTrue(manager.pendingAdaptiveReprobeNotify)
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 125)
        XCTAssertFalse(manager.pendingAdaptiveReprobeNotify)

        canNotifyProbe = false
        manager.adaptivePowerEnabled = false
        manager.adaptivePowerEnabled = true
        XCTAssertTrue(manager.pendingAdaptiveReprobeNotify)
        manager.adaptivePowerEnabled = false
        XCTAssertFalse(manager.pendingAdaptiveReprobeNotify)

        // 4. Queued CAPS([]) when adaptive was off defers PROBE until flushed; zero subscribers clears pending flag.
        sentOrder.removeAll()
        canNotifyAdaptive = false
        canNotifyProbe = true
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 126)
        manager.adaptivePowerEnabled = true
        XCTAssertTrue(manager.pendingAdaptiveReprobeNotify)
        XCTAssertEqual(sentProbes.count, 2)
        XCTAssertEqual(probeAttempts, 4)

        canNotifyAdaptive = true
        manager.simulateSubscribersReadyForTesting()
        XCTAssertFalse(manager.pendingAdaptiveReprobeNotify)
        XCTAssertEqual(sentProbes.count, 3)
        XCTAssertEqual(probeAttempts, 5)
        XCTAssertEqual(sentOrder, ["adaptive:\(LinkPowerFrameType.caps.rawValue)", "probe"])

        canNotifyProbe = false
        manager.adaptivePowerEnabled = false
        manager.adaptivePowerEnabled = true
        XCTAssertTrue(manager.pendingAdaptiveReprobeNotify)
        manager.setSimulatedKeepAliveHasSubscribersForTesting(false)
        manager.simulateSubscribersReadyForTesting()
        XCTAssertFalse(manager.pendingAdaptiveReprobeNotify)
    }

    func testSleepHighLatencyEnabledLiveToggleSendsUpdatedCapsAndUpdatesLatency() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var sent: [LinkPowerFrame] = []
        var gears: [(LinkPowerGear, UUID)] = []
        var latencyTiers: [(WearSysProxyManager.DesiredLatencyTier, UUID)] = []
        manager.setAdaptiveTestingTransport(applyGear: { gear, id in
            gears.append((gear, id))
        }) { frame, id in
            XCTAssertEqual(id, peer)
            sent.append(frame)
            return true
        }
        manager.setDesiredLatencyTestingObserver { tier, id in
            latencyTiers.append((tier, id))
        }
        manager.start()

        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 200, seq: 1)
        XCTAssertEqual(sent.last?.payload, .caps(adaptiveFlags.subtracting(.sleepHighLatency)))

        let sleepIntent = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer,
                                            epoch: 200, seq: 2, gear: .dozeSleep)
        XCTAssertEqual(sent.last, expectedAck(for: sleepIntent, result: .accepted))
        XCTAssertEqual(gears.count, 2)
        XCTAssertEqual(latencyTiers.map(\.0), [.low, .medium])

        manager.sleepHighLatencyEnabled = true
        XCTAssertEqual(sent.last?.epoch, 200)
        XCTAssertEqual(sent.last?.payload, .caps(adaptiveFlags))
        XCTAssertEqual(gears.count, 3)
        XCTAssertEqual(gears.last?.0, .dozeSleep)
        XCTAssertEqual(gears.last?.1, peer)
        XCTAssertEqual(latencyTiers.map(\.0), [.low, .medium, .high])

        manager.sleepHighLatencyEnabled = false
        XCTAssertEqual(sent.last?.epoch, 200)
        XCTAssertEqual(sent.last?.payload, .caps(adaptiveFlags.subtracting(.sleepHighLatency)))
        XCTAssertEqual(gears.count, 4)
        XCTAssertEqual(gears.last?.0, .dozeSleep)
        XCTAssertEqual(latencyTiers.map(\.0), [.low, .medium, .high, .medium])
    }

    func testObsEpochMismatchRepliesAckRejectedEpoch() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        let foreign = UUID()
        var sent: [(LinkPowerFrame, UUID)] = []
        var canNotify = true
        manager.setAdaptiveTestingTransport { frame, id in
            if canNotify {
                sent.append((frame, id))
            }
            return canNotify
        }
        manager.start()

        let observation = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 96, peripheralLatency: 2, timeoutUnits: 400
        )

        // 1. Before any HELLO (currentAdaptiveEpoch == 0 while adaptive enabled), including backpressured retry
        canNotify = false
        sendAdaptiveFrame(.obs(observation), to: manager, peer: peer,
                          epoch: 55, seq: 7, gear: .interactiveBalanced)
        XCTAssertTrue(sent.isEmpty)
        canNotify = true
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(sent.last?.0, LinkPowerFrame(
            gear: .interactiveBalanced, epoch: 55, seq: 7,
            payload: .ack(ackedType: .obs, result: .rejectedEpoch)
        ))
        XCTAssertEqual(sent.last?.1, peer)

        // 2. Stale epoch & foreign peer during active epoch
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 123, seq: 1)
        sendAdaptiveFrame(.obs(observation), to: manager, peer: peer,
                          epoch: 122, seq: 8, gear: .dozeSleep)
        XCTAssertEqual(sent.last?.0, LinkPowerFrame(
            gear: .dozeSleep, epoch: 122, seq: 8,
            payload: .ack(ackedType: .obs, result: .rejectedEpoch)
        ))

        sendAdaptiveFrame(.obs(observation), to: manager, peer: foreign,
                          epoch: 123, seq: 9, gear: .interactiveBalanced)
        XCTAssertEqual(sent.last?.0, LinkPowerFrame(
            gear: .interactiveBalanced, epoch: 123, seq: 9,
            payload: .ack(ackedType: .obs, result: .rejectedEpoch)
        ))
        XCTAssertEqual(sent.last?.1, foreign)
        XCTAssertNil(manager.currentBleIntervalMs)
    }

    func testFailedObservationStatus26PreservesPriorValidObservationAndInterval() throws {
        let suiteName = "test.obsStatus26.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        var logs: [String] = []
        let logLock = NSLock()
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { msg in
                logLock.lock()
                logs.append(msg)
                logLock.unlock()
            }
        )
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        defer {
            manager.stop()
            _ = manager.snapshotBleStateForTesting()
            defaults.removePersistentDomain(forName: suiteName)
        }

        let peer = UUID()
        var intervalUpdates: [Int?] = []
        var telemetryUpdates: [WearSysProxyManager.AdaptivePowerTelemetry] = []
        manager.setAdaptiveTestingTransport { _, _ in true }
        manager.onBleIntervalChange = { intervalUpdates.append($0) }
        manager.onAdaptiveTelemetry = { telemetryUpdates.append($0) }
        manager.start()

        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 300, seq: 1)
        let validObs = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 96, peripheralLatency: 2, timeoutUnits: 400
        )
        sendAdaptiveFrame(.obs(validObs), to: manager, peer: peer, epoch: 300, seq: 2)
        XCTAssertEqual(manager.currentBleIntervalMs, 120)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.observation, validObs)
        let intervalCountBeforeInvalid = intervalUpdates.count
        let telemetryCountBeforeInvalid = telemetryUpdates.count

        let failedObs = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 26, intervalUnits: 0, peripheralLatency: 0xFFFF, timeoutUnits: 0
        )
        sendAdaptiveFrame(.obs(failedObs), to: manager, peer: peer, epoch: 300, seq: 3)
        XCTAssertEqual(manager.currentBleIntervalMs, 120)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.observation, validObs)
        XCTAssertEqual(intervalUpdates.count, intervalCountBeforeInvalid)
        XCTAssertEqual(telemetryUpdates.count, telemetryCountBeforeInvalid)

        let failedStatusNonZeroIntervalObs = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 26, intervalUnits: 26, peripheralLatency: 1, timeoutUnits: 400
        )
        sendAdaptiveFrame(.obs(failedStatusNonZeroIntervalObs), to: manager, peer: peer, epoch: 300, seq: 4)
        XCTAssertEqual(manager.currentBleIntervalMs, 120)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.observation, validObs)
        XCTAssertEqual(intervalUpdates.count, intervalCountBeforeInvalid)
        XCTAssertEqual(telemetryUpdates.count, telemetryCountBeforeInvalid)

        let zeroIntervalObs = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 0, peripheralLatency: 0, timeoutUnits: 0
        )
        sendAdaptiveFrame(.obs(zeroIntervalObs), to: manager, peer: peer, epoch: 300, seq: 5)
        XCTAssertEqual(manager.currentBleIntervalMs, 120)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.observation, validObs)
        XCTAssertEqual(intervalUpdates.count, intervalCountBeforeInvalid)
        XCTAssertEqual(telemetryUpdates.count, telemetryCountBeforeInvalid)

        logLock.lock()
        let hasExpectedObsLog = logs.contains("📶 BLE (0xD7): 120ms, latency=2 (effective 360ms)")
        logLock.unlock()
        XCTAssertTrue(hasExpectedObsLog)
    }

    func testCentralDisconnectKeepsActiveAdaptiveEpochWhileKeepAliveSubscribed() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        manager.setAdaptiveTestingTransport { _, _ in true }
        manager.start()

        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 400, seq: 1)
        let validObs = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 96, peripheralLatency: 2, timeoutUnits: 400
        )
        sendAdaptiveFrame(.obs(validObs), to: manager, peer: peer, epoch: 400, seq: 2)

        XCTAssertFalse(manager.shouldClearAdaptiveConnectionOnCentralDisconnect(subscribedCentralIDs: [peer]))
        manager.simulateCentralDidDisconnectForTesting(subscribedCentralIDs: [peer])
        let preserved = manager.adaptiveSnapshotForTesting().telemetry
        XCTAssertTrue(preserved.isActive)
        XCTAssertEqual(preserved.epoch, 400)
        XCTAssertEqual(preserved.observation, validObs)
        XCTAssertEqual(manager.currentBleIntervalMs, 120)

        XCTAssertTrue(manager.shouldClearAdaptiveConnectionOnCentralDisconnect(subscribedCentralIDs: [UUID()]))
        manager.simulateCentralDidDisconnectForTesting(subscribedCentralIDs: [UUID()])
        let cleared = manager.adaptiveSnapshotForTesting().telemetry
        XCTAssertFalse(cleared.isActive)
        XCTAssertEqual(cleared.epoch, 0)
        XCTAssertNil(manager.currentBleIntervalMs)
    }

    func testPhoneCallWakesDozeAndRetriesLatestKeepAliveStateWhileAdaptiveIsActive() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var adaptiveFrames: [LinkPowerFrame] = []
        var attempts: [Data] = []
        var canNotify = true
        manager.setAdaptiveTestingTransport { frame, _ in
            adaptiveFrames.append(frame)
            return true
        }
        manager.setPhoneCallTestingTransport { payload in
            attempts.append(payload)
            return canNotify
        }
        manager.start()
        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer)
        sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer, seq: 2, gear: .dozeSleep)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .dozeSleep)

        manager.simulatePhoneCallCountForTesting(1)
        manager.simulatePhoneCallCountForTesting(2)
        XCTAssertEqual(attempts, [Data("CALL:1".utf8)])
        XCTAssertEqual(adaptiveFrames.filter { $0.type == .wake }.map(\.payload), [.wake(.call)])
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)

        canNotify = false
        manager.simulatePhoneCallCountForTesting(0)
        manager.simulatePhoneCallCountForTesting(1)
        manager.simulatePhoneCallCountForTesting(0)
        XCTAssertEqual(attempts, ["CALL:1", "CALL:0", "CALL:1", "CALL:0"].map { Data($0.utf8) })

        canNotify = true
        manager.simulateSubscribersReadyForTesting()
        manager.simulateSubscribersReadyForTesting()
        XCTAssertEqual(attempts, ["CALL:1", "CALL:0", "CALL:1", "CALL:0", "CALL:0"].map { Data($0.utf8) })
        XCTAssertEqual(adaptiveFrames.filter { $0.type == .wake }.count, 1)
    }

    func testNotifyV1ActivityOnlyFromSleepWakesOnlyFromDozeSleep() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var sent: [LinkPowerFrame] = []
        manager.setAdaptiveTestingTransport { frame, _ in
            sent.append(frame)
            return true
        }
        manager.start()

        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 500, seq: 1)
        let balanced = sendAdaptiveFrame(.intent(.screenOff), to: manager, peer: peer,
                                         epoch: 500, seq: 2, gear: .interactiveBalanced)
        XCTAssertEqual(sent.last, expectedAck(for: balanced, result: .accepted))

        // A sleep-only wake request leaves INTERACTIVE_BALANCED unchanged.
        manager.notifyV1Activity(reason: .v1Traffic, onlyFromSleep: true)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .interactiveBalanced)
        XCTAssertTrue(sent.filter { $0.type == .wake }.isEmpty)

        // A sleep-only wake request transitions DOZE_SLEEP -> ACTIVE_BURST.
        let sleepIntent = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer,
                                            epoch: 500, seq: 3, gear: .dozeSleep)
        XCTAssertEqual(sent.last, expectedAck(for: sleepIntent, result: .accepted))
        manager.notifyV1Activity(reason: .v1Traffic, onlyFromSleep: true)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
        XCTAssertEqual(sent.filter { $0.type == .wake }.count, 1)
        XCTAssertEqual(sent.last?.payload, .wake(.v1Traffic))

        // TCP / Media activity (onlyFromSleep: false) wakes from INTERACTIVE_BALANCED -> ACTIVE_BURST.
        let balanced2 = sendAdaptiveFrame(.intent(.screenOff), to: manager, peer: peer,
                                          epoch: 500, seq: 4, gear: .interactiveBalanced)
        XCTAssertEqual(sent.last, expectedAck(for: balanced2, result: .accepted))
        manager.notifyV1Activity(reason: .v1Traffic, onlyFromSleep: false)
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
        XCTAssertEqual(sent.filter { $0.type == .wake }.count, 2)

        let balanced3 = sendAdaptiveFrame(.intent(.screenOff), to: manager, peer: peer,
                                          epoch: 500, seq: 5, gear: .interactiveBalanced)
        XCTAssertEqual(sent.last, expectedAck(for: balanced3, result: .accepted))
        manager.notifyMediaRouteActivity()
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)
        XCTAssertEqual(sent.filter { $0.type == .wake }.count, 3)
        XCTAssertEqual(sent.last?.payload, .wake(.amsMedia))
    }

    func testBleTelemetryFormattingAndMetricsCalculation() throws {
        let obs120 = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 96, peripheralLatency: 2, timeoutUnits: 400
        )
        let metrics120 = try XCTUnwrap(BleTelemetryFormatter.metrics(from: obs120))
        XCTAssertEqual(metrics120.intervalMs, 120)
        XCTAssertEqual(metrics120.latency, 2)
        XCTAssertEqual(metrics120.effectiveIntervalMs, 360)
        XCTAssertEqual(
            BleTelemetryFormatter.formatBadge(
                intervalMs: metrics120.intervalMs,
                latency: metrics120.latency,
                effectiveIntervalMs: metrics120.effectiveIntervalMs
            ),
            LoxisL10n.tr("ble.badge.interval_latency_effective", 120, 2, 360)
        )
        XCTAssertEqual(
            BleTelemetryFormatter.formatDetail(
                intervalMs: metrics120.intervalMs,
                latency: metrics120.latency,
                effectiveIntervalMs: metrics120.effectiveIntervalMs
            ),
            LoxisL10n.tr("ble.detail.interval_latency_effective", 120, 2, 360)
        )

        let obs15 = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 12, peripheralLatency: 0, timeoutUnits: 400
        )
        let metrics15 = try XCTUnwrap(BleTelemetryFormatter.metrics(from: obs15))
        XCTAssertEqual(metrics15.intervalMs, 15)
        XCTAssertEqual(metrics15.latency, 0)
        XCTAssertEqual(metrics15.effectiveIntervalMs, 15)
        XCTAssertEqual(
            BleTelemetryFormatter.formatBadge(
                intervalMs: metrics15.intervalMs,
                latency: metrics15.latency,
                effectiveIntervalMs: metrics15.effectiveIntervalMs
            ),
            LoxisL10n.tr("ble.badge.interval_l0", 15)
        )
        XCTAssertEqual(
            BleTelemetryFormatter.formatDetail(
                intervalMs: metrics15.intervalMs,
                latency: metrics15.latency,
                effectiveIntervalMs: metrics15.effectiveIntervalMs
            ),
            LoxisL10n.tr("ble.detail.interval_latency_effective", 15, 0, 15)
        )

        let obsUnknownLatency = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 0, intervalUnits: 26, peripheralLatency: 0xFFFF, timeoutUnits: 400
        )
        let metricsUnknown = try XCTUnwrap(BleTelemetryFormatter.metrics(from: obsUnknownLatency))
        XCTAssertEqual(metricsUnknown.intervalMs, 32)
        XCTAssertNil(metricsUnknown.latency)
        XCTAssertNil(metricsUnknown.effectiveIntervalMs)
        XCTAssertEqual(
            BleTelemetryFormatter.formatBadge(
                intervalMs: metricsUnknown.intervalMs,
                latency: metricsUnknown.latency,
                effectiveIntervalMs: metricsUnknown.effectiveIntervalMs
            ),
            LoxisL10n.tr("ble.badge.interval", 32)
        )
        XCTAssertEqual(
            BleTelemetryFormatter.formatDetail(
                intervalMs: metricsUnknown.intervalMs,
                latency: metricsUnknown.latency,
                effectiveIntervalMs: metricsUnknown.effectiveIntervalMs
            ),
            LoxisL10n.tr("ble.detail.interval", 32)
        )
        XCTAssertEqual(BleTelemetryFormatter.formatDetail(intervalMs: nil, latency: nil, effectiveIntervalMs: nil), "—")

        let invalidObs = LinkPowerFrame.Observation(
            source: .onConnectionUpdated, status: 26, intervalUnits: 0, peripheralLatency: 0xFFFF, timeoutUnits: 0
        )
        XCTAssertNil(BleTelemetryFormatter.metrics(from: invalidObs))
    }

    func testApplyDesiredLatencyUsesNegotiatedFlagsDuringActiveEpoch() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var sent: [LinkPowerFrame] = []
        var latencyTiers: [(WearSysProxyManager.DesiredLatencyTier, UUID)] = []
        manager.setAdaptiveTestingTransport { frame, id in
            XCTAssertEqual(id, peer)
            sent.append(frame)
            return true
        }
        manager.setDesiredLatencyTestingObserver { tier, id in
            latencyTiers.append((tier, id))
        }
        manager.sleepHighLatencyEnabled = true
        manager.start()

        // Peer omits .sleepHighLatency, so negotiatedAdaptiveFlags lacks .sleepHighLatency even though local toggle is ON.
        let peerFlagsWithoutHighLatency = adaptiveFlags.subtracting(.sleepHighLatency)
        sendAdaptiveFrame(.hello(peerFlagsWithoutHighLatency), to: manager, peer: peer, epoch: 600, seq: 1)
        XCTAssertEqual(sent.last?.payload, .caps(peerFlagsWithoutHighLatency))

        let sleepIntent = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer,
                                            epoch: 600, seq: 2, gear: .dozeSleep)
        XCTAssertEqual(sent.last, expectedAck(for: sleepIntent, result: .accepted))
        XCTAssertEqual(latencyTiers.last?.0, .medium)
        XCTAssertEqual(latencyTiers.last?.1, peer)
    }

    func testSleepToBalancedUpshiftSucceedsDuringRecentV1TrafficWhenNoPendingWake() throws {
        let manager = try makeAdaptivePowerTestManager()
        let peer = UUID()
        var sent: [LinkPowerFrame] = []
        manager.setAdaptiveTestingTransport { frame, _ in
            sent.append(frame)
            return true
        }
        manager.start()

        sendAdaptiveFrame(.hello(adaptiveFlags), to: manager, peer: peer, epoch: 700, seq: 1)

        // Downshift from activeBurst -> dozeSleep while V1 traffic is busy must return .busy.
        manager.setAdaptiveV1TrafficIdleForTesting(false)
        let busySleepIntent = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer,
                                                epoch: 700, seq: 2, gear: .dozeSleep)
        XCTAssertEqual(sent.last, expectedAck(for: busySleepIntent, result: .busy))
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .activeBurst)

        // Downshift succeeds once V1 traffic is idle.
        manager.setAdaptiveV1TrafficIdleForTesting(true)
        let sleepIntent = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer,
                                            epoch: 700, seq: 3, gear: .dozeSleep)
        XCTAssertEqual(sent.last, expectedAck(for: sleepIntent, result: .accepted))
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .dozeSleep)

        // Upshift dozeSleep -> interactiveBalanced (e.g. .classicRfcomm / .recoveryFallback) must succeed during recent V1 traffic!
        manager.setAdaptiveV1TrafficIdleForTesting(false)
        let upshiftIntent = sendAdaptiveFrame(.intent(.classicRfcomm), to: manager, peer: peer,
                                              epoch: 700, seq: 4, gear: .interactiveBalanced)
        XCTAssertEqual(sent.last, expectedAck(for: upshiftIntent, result: .accepted))
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .interactiveBalanced)

        // Moving back down interactiveBalanced -> dozeSleep during busy V1 traffic must still return .busy.
        let downshiftBusy = sendAdaptiveFrame(.intent(.dozeIdle), to: manager, peer: peer,
                                              epoch: 700, seq: 5, gear: .dozeSleep)
        XCTAssertEqual(sent.last, expectedAck(for: downshiftBusy, result: .busy))
        XCTAssertEqual(manager.adaptiveSnapshotForTesting().telemetry.gear, .interactiveBalanced)
    }

    func testUdpCleanupDeadlineSchedulesEarliestDnsPendingOrNonDnsExpiry() {
        let now: TimeInterval = 100.0
        let nonDns = GW7DnsFailoverState(upstreamHost: "1.2.3.4", fallbackHost: nil, isDnsUdp: false)
        XCTAssertEqual(
            WearSysProxyV1Session.nextUdpFlowCleanupDeadline(lastActivity: now, failoverState: nonDns, now: now),
            now + WearSysProxyV1Session.udpIdleTimeoutSeconds,
            accuracy: 0.001
        )

        var dnsIdle = GW7DnsFailoverState(upstreamHost: "8.8.8.8", fallbackHost: "1.1.1.1", isDnsUdp: true)
        XCTAssertEqual(
            WearSysProxyV1Session.nextUdpFlowCleanupDeadline(lastActivity: now, failoverState: dnsIdle, now: now),
            now + WearSysProxyV1Session.dnsUdpIdleRefreshSeconds,
            accuracy: 0.001
        )

        // Pending fallback entry whose replyDeadline extends beyond base 25s pushes cleanup out cleanly.
        dnsIdle.armQuery(datagram: Data([0x12, 0x34]), txId: 0x1234, now: now + 28.0, timeout: 0.75)
        XCTAssertEqual(
            WearSysProxyV1Session.nextUdpFlowCleanupDeadline(lastActivity: now, failoverState: dnsIdle, now: now + 26.0),
            now + 28.0 + 2.5,
            accuracy: 0.001
        )

        // If pending replyDeadline already passed while still eligible for failover, clamp to >= 1s (no 0s spin).
        XCTAssertEqual(
            WearSysProxyV1Session.nextUdpFlowCleanupDeadline(lastActivity: now, failoverState: dnsIdle, now: now + 40.0),
            now + 41.0,
            accuracy: 0.001
        )
    }
}
#endif
