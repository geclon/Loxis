import Foundation
import XCTest
@testable import WearProxy

final class SysProxyV1DNSFailureTests: XCTestCase {
    private let query = Data([0x12, 0x34, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 1, 97, 0, 0, 1, 0, 1])

    private func state() -> GW7DnsFailoverState {
        GW7DnsFailoverState(upstreamHost: "8.8.8.8", fallbackHost: "1.1.1.1", isDnsUdp: true)
    }

    func testOnlyFinalV1DNSFailureReturnsOriginalQueryOnce() {
        var s = state()
        s.armQuery(datagram: query, txId: 0x1234, now: 0, timeout: 1)
        XCTAssertEqual(s.takeTerminalV1DNSQueries(version: .v1, remotePort: 53), [])
        XCTAssertEqual(s.triggerFailover(now: 1)?.replayDatagrams, [query])
        XCTAssertEqual(s.takeTerminalV1DNSQueries(version: nil, remotePort: 53), [])
        XCTAssertEqual(s.takeTerminalV1DNSQueries(version: .v15, remotePort: 53), [])
        XCTAssertEqual(s.takeTerminalV1DNSQueries(version: .v1, remotePort: 443), [])
        let remote = Data([192, 168, 1, 1])
        let frames = s.takeTerminalV1DNSQueries(version: .v1, remotePort: 53).map {
            SysProxyV1StreamReader().udpFailure(source: nil, remoteIpv4: remote, remotePort: 53, payload: $0)
        }
        XCTAssertEqual(frames, [Data([7, 192, 168, 1, 1, 0, 53, 0, 19]) + query])
        XCTAssertEqual(s.takeTerminalV1DNSQueries(version: .v1, remotePort: 53), [])
    }

    func testNoFailureAfterAnsweredRetransmissionOrMalformedPacket() {
        var s = state()
        for _ in 0..<2 { s.armQuery(datagram: query, txId: 0x1234, now: 0, timeout: 1) }
        let malformed = Data([0xFE, 0xED])
        s.armQuery(datagram: malformed, txId: nil, now: 0, timeout: 1)
        XCTAssertNotNil(s.triggerFailover(now: 1))
        let key = WearSysProxyV1Session.parseDnsQuestionKey(from: query, isResponse: false)
        XCTAssertTrue(s.markResponseReceived(txId: 0x1234, questionKey: key, isResponsePacket: true,
                                            now: 2, retireRetransmissions: true))
        XCTAssertEqual(s.takeTerminalV1DNSQueries(version: .v1, remotePort: 53), [])
    }

    func testMixedFlowRefusesExhaustedQueryWithoutStoppingRetryOfAnother() {
        var s = state()
        var next = query
        next[1] = 0x35
        s.armQuery(datagram: query, txId: 0x1234, now: 0, timeout: 1)
        XCTAssertNotNil(s.triggerFailover(now: 1))
        s.armQuery(datagram: next, txId: 0x1235, now: 1.5, timeout: 1)
        XCTAssertEqual(s.takeTerminalV1DNSQueries(version: .v1, remotePort: 53), [query])
        XCTAssertEqual(s.triggerFailover(now: 2)?.replayDatagrams, [next])
    }
}
