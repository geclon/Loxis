import Foundation
#if os(iOS)
import CoreBluetooth
#endif
import XCTest
@testable import WearProxy

final class FeatureChannelProtocolTests: XCTestCase {
    private let golden = [
        "0101000000000000000006000100ffa70300",
        "0102020000000000000005000125000000",
        "0110000001000000000003005a0201",
        "012000000201000034120200030a",
        "01210200030000003412010000",
        "012200000400000000000000",
        "013000000500000035120d000403020104030203c3a9e29883",
        "01310200060000003512010002",
        "01320000070000003612040004030201",
        "01330200080000003612010005",
        "014000000900000037120600000300e282ac",
        "014102000a0000003712010003",
        "015000000b0000000000040001020001",
        "015102000c000000381202000601",
        "013400000e0000003912070000000000000000",
        "013502000f000000391209000001000000ff7fffff",
        "01600000100000003a12010000",
        "01610200110000003a12010000",
        "011100000d0000000000010056",
        "0162000012000000000037005746443a424c45327c3132397c746f6b656e7c31313131313131312d313131312d313131312d313131312d313131313131313131313131",
    ]

    private func hex(_ value: String) -> Data {
        var result = Data()
        var index = value.startIndex
        while index < value.endIndex {
            let end = value.index(index, offsetBy: 2)
            result.append(UInt8(value[index..<end], radix: 16)!)
            index = end
        }
        return result
    }

    func testPhoneBatteryIsOneByteAndRequiresBothPeers() throws {
        let type = FeatureFrameType.phoneBattery
        let legacy = FeatureMask(rawValue: 0x1ff)
        XCTAssertEqual(try FeatureFrame(hex(golden[18])).payload, .phoneBattery(86, nil))
        XCTAssertTrue(type.allows(fromWatch: false, mask: .all))
        XCTAssertFalse(type.allows(fromWatch: true, mask: .all))
        for (watch, phone) in [(legacy, FeatureMask.all), (FeatureMask.all, legacy)] {
            let ready = try FeatureNegotiation.ready(for: FeatureNegotiation.hello(supported: watch), supported: phone)
            let agreed = try FeatureNegotiation.agreed(from: ready, offered: watch)
            XCTAssertEqual(agreed, legacy)
            XCTAssertFalse(type.allows(fromWatch: false, mask: agreed))
        }
        let header = try FeatureHeader(type: type, sequence: 1, requestId: 0, payloadLength: 1)
        for percent: UInt8 in [0, 100, 255] {
            let value = try FeatureFrame(header: header, payload: Data([percent]))
            XCTAssertEqual(value.payload, .phoneBattery(percent == 255 ? nil : Int(percent), nil))
        }
        let twoByteHeader = try FeatureHeader(type: type, sequence: 2, requestId: 0, payloadLength: 2)
        XCTAssertEqual(try FeatureFrame(header: twoByteHeader, payload: Data([72, 1])).payload, .phoneBattery(72, true))
        XCTAssertEqual(try FeatureFrame(header: twoByteHeader, payload: Data([100, 2])).payload, .phoneBattery(100, true))
        XCTAssertEqual(try FeatureFrame(header: twoByteHeader, payload: Data([55, 0])).payload, .phoneBattery(55, false))
        XCTAssertEqual(try FeatureFrame(header: twoByteHeader, payload: Data([55, 255])).payload, .phoneBattery(55, nil))
        XCTAssertThrowsError(try FeatureFrame(header: twoByteHeader, payload: Data([55, 3])))
        for bad in ["", "65", "fe", "0103", "010000"] {
            XCTAssertThrowsError(try FeatureFrame(header: header, payload: hex(bad)))
        }
        XCTAssertThrowsError(try FeatureHeader(type: type, sequence: 1, requestId: 1, payloadLength: 1))
    }

    func testBatteryPayloadVectorsAndDirection() throws {
        let vectors: [(String, Int?, UInt8, Bool?)] = [
            ("000000", 0, 0, false), ("550101", 85, 1, true),
            ("640201", 100, 2, true), ("550301", 85, 3, true), ("ffffff", nil, 255, nil)
        ]
        for (bytes, level, charging, power) in vectors {
            let packet = try FeatureFrame(hex("011000000100000000000300" + bytes))
            guard case .battery(let value) = packet.payload else { return XCTFail("Expected battery") }
            XCTAssertEqual(value.level, level)
            XCTAssertEqual(value.charging, charging)
            XCTAssertEqual(value.externalPower, power)
        }
        for invalid in ["650101", "550401", "550102", "5501", "55010100"] {
            XCTAssertNil(FeatureBattery(hex(invalid)))
        }
        XCTAssertTrue(FeatureFrameType.battery.allows(fromWatch: true, mask: .battery))
        XCTAssertFalse(FeatureFrameType.battery.allows(fromWatch: false, mask: .all))
        XCTAssertFalse(FeatureFrameType.battery.allows(fromWatch: true, mask: []))
    }

    func testDirectFileDropNegotiatedOnlyPhoneToWatch() throws {
        let legacy = FeatureMask.all.subtracting(.directFileDrop)
        let type = FeatureFrameType.directFileDrop
        XCTAssertTrue(type.allows(fromWatch: false, mask: .all))
        XCTAssertFalse(type.allows(fromWatch: true, mask: .all))
        for (watch, phone) in [(legacy, FeatureMask.all), (.all, legacy)] {
            let ready = try FeatureNegotiation.ready(for: FeatureNegotiation.hello(supported: watch), supported: phone)
            let mask = try FeatureNegotiation.agreed(from: ready, offered: watch)
            XCTAssertFalse(type.allows(fromWatch: false, mask: mask))
        }
        XCTAssertThrowsError(try FeatureHeader(type: type, sequence: 1, requestId: 1, payloadLength: 20))
    }

    func testGoldenVectors() throws {
        let frames = try golden.map { try FeatureFrame(hex($0)) }
        XCTAssertEqual(frames.map(\.header.type), FeatureFrameType.allCases)
        XCTAssertEqual(frames.map(\.bytes), golden.map(hex))
        XCTAssertEqual(FeatureNegotiation.hello(supported: .all), Data(frames[0].bytes.dropFirst(12)))
        XCTAssertEqual(frames[2].payload, .battery(try XCTUnwrap(FeatureBattery(Data([90, 2, 1])))))
        XCTAssertEqual(frames[3].payload, .find(FeatureFind(mode: 3, durationSec: 10)))
        guard case .notification(let notification) = frames[6].payload else { return XCTFail("Expected notification") }
        XCTAssertEqual(notification.notificationId, 0x01020304)
        XCTAssertEqual(notification.source, "é")
        XCTAssertEqual(notification.summary, "☃")
        XCTAssertEqual(frames[8].payload, .dismiss(FeatureDismiss(notificationId: 0x01020304)))
        XCTAssertEqual(frames[10].payload, .clipboardPush(FeatureClipboard(text: "€")))
        XCTAssertEqual(frames[12].payload, .quietState(FeatureQuietState(quietEnabled: true, focusStatus: 2,
            source: 0, applyWatchDnd: true)))
        XCTAssertEqual(frames[13].payload, .quietAck(FeatureQuietAck(status: .failed, effectiveQuietEnabled: true)))
        XCTAssertNoThrow(try FeatureHeader(type: .quietState, sequence: 13, requestId: 0x1238, payloadLength: 4))
    }

    func testClipboardPartsPreserveSplitUTF8AndRequireNegotiationForWideValues() throws {
        let text = String(repeating: "x", count: 118) + "🧭" + String(repeating: "ї", count: 4035)
        let parts = try FeatureClipboard.parts(text, id: 0x12345678)
        XCTAssertEqual(parts.count, 69)
        XCTAssertEqual(Data(parts[0].bytes.prefix(9)), hex("017856341200200000"))
        XCTAssertThrowsError(try FeatureClipboard.parts(text + "x", id: 1))
        XCTAssertEqual(try FeatureClipboard.parts("abc", id: 1), [FeatureClipboard(text: "abc")])
        var incoming = ClipboardAssembly()
        var fragments = FeatureFragments()
        for (index, part) in parts.enumerated() {
            let header = try FeatureHeader(type: .clipboardPush, sequence: 1, requestId: 1,
                                           payloadLength: part.bytes.count)
            let frame = header.bytes + part.bytes
            let wire = Data([0]) + frame
            XCTAssertThrowsError(try fragments.append(wire, now: 0) { _ in })
            let parsed = try fragments.append(wire, now: 0, wideClipboard: true) { _ in }
            XCTAssertEqual(parsed, frame)
            guard case .clipboardPush(let value) = try FeatureFrame.parseIncoming(frame).payload else {
                return XCTFail("Expected clipboard part")
            }
            XCTAssertEqual(try incoming.append(value, now: Double(index)), index + 1 == parts.count ? text : nil)
        }
        XCTAssertThrowsError(try incoming.append(parts[1], now: 100))
        XCTAssertNil(try incoming.append(parts[0], now: 101))
        XCTAssertThrowsError(try incoming.append(parts[1], now: 122))
        var cursor = FeatureSendCursor()
        XCTAssertTrue(try cursor.acknowledge(Data([255, 0]), frameSize: 140, wide: true))
    }

    func testRejectsMalformedFrames() throws {
        let mutations: [(Int, Int, UInt8)] = [
            (3, 0, 2), (3, 1, 255), (3, 2, 2), (3, 3, 1),
            (0, 4, 1), (0, 8, 1), (0, 12, 2), (1, 12, 2), (4, 2, 0), (3, 11, 1),
            (3, 12, 0), (3, 13, 11), (2, 12, 101), (2, 13, 4), (2, 14, 2),
            (6, 16, 5), (6, 17, 4), (6, 17, 2), (6, 18, 25), (6, 19, 97), (6, 20, 255),
            (7, 12, 7), (10, 12, 1), (10, 13, 0), (10, 15, 255),
            (12, 12, 2), (12, 13, 3), (12, 14, 4), (12, 15, 16), (13, 13, 2)
        ]
        for (index, offset, value) in mutations {
            var frame = hex(golden[index])
            frame[offset] = value
            XCTAssertThrowsError(try FeatureFrame(frame), "vector \(index) byte \(offset)")
        }
        let find = hex(golden[3])
        XCTAssertThrowsError(try FeatureFrame(find + Data([0])))
        XCTAssertThrowsError(try FeatureFrame(Data(find.dropLast())))
        for (index, range) in [(3, 8..<10), (2, 4..<8), (6, 12..<16), (8, 12..<16)] {
            var frame = hex(golden[index])
            frame.resetBytes(in: range)
            XCTAssertThrowsError(try FeatureFrame(frame))
        }
    }

    func testParseIncomingAllowsRequestsThatNeedInvalidReplies() throws {
        for payload in [Data([0, 5]), Data([1, 11]), Data([255, 255])] {
            let header = try FeatureHeader(type: .find, sequence: 1, requestId: 1, payloadLength: payload.count)
            let bytes = header.bytes + payload
            let frame = try FeatureFrame.parseIncoming(bytes)
            XCTAssertEqual(frame.payload, .find(FeatureFind(mode: payload[0], durationSec: payload[1])))
            XCTAssertThrowsError(try FeatureFrame(bytes))
            XCTAssertThrowsError(try FeatureFrame(header: header, payload: payload))
        }

        let header = try FeatureHeader(type: .clipboardPush, sequence: 2, requestId: 2, payloadLength: 3)
        let empty = Data([0, 0, 0])
        XCTAssertEqual(try FeatureFrame.parseIncoming(header.bytes + empty).payload, .clipboardPush(FeatureClipboard(text: "")))
        XCTAssertThrowsError(try FeatureFrame(header: header, payload: empty))
        XCTAssertThrowsError(try FeatureFrame(header.bytes + empty))
        XCTAssertThrowsError(try FeatureFrame.parseIncoming(header.bytes + Data([0, 1, 0])))
        XCTAssertThrowsError(try FeatureFrame.parseIncoming(header.bytes + Data([1, 0, 0])))
    }

    func testNegotiationAndDirection() throws {
        let offered: FeatureMask = [.battery, .findPhone, .quietMode]
        let hello = FeatureNegotiation.hello(supported: offered, versions: 3)
        XCTAssertEqual(hello, hex("030025000000"))
        let ready = try FeatureNegotiation.ready(for: hello, supported: FeatureMask.all.subtracting(.quietMode))
        XCTAssertEqual(ready, hex("0105000000"))
        XCTAssertEqual(try FeatureNegotiation.agreed(from: ready, offered: offered), [.battery, .findPhone])
        XCTAssertThrowsError(try FeatureNegotiation.ready(for: hello, supported: .clipboard))
        XCTAssertThrowsError(try FeatureNegotiation.ready(for: FeatureNegotiation.hello(supported: offered, versions: 2),
                                                           supported: offered))
        XCTAssertThrowsError(try FeatureNegotiation.agreed(from: hex("0108000000"), offered: offered))
        XCTAssertTrue(FeatureFrameType.find.allows(fromWatch: true, mask: offered))
        XCTAssertTrue(FeatureFrameType.findResult.allows(fromWatch: false, mask: offered))
        XCTAssertFalse(FeatureFrameType.find.allows(fromWatch: false, mask: offered))
        XCTAssertFalse(FeatureFrameType.notification.allows(fromWatch: false, mask: .all))
        XCTAssertFalse(FeatureFrameType.dismiss.allows(fromWatch: true, mask: .all))
    }

    func testMaximumFrameAndAckOrder() throws {
        let clipboard = FeatureClipboard(text: String(repeating: "x", count: 125)).bytes
        let header = try FeatureHeader(type: .clipboardPush, sequence: 1, requestId: .max, payloadLength: clipboard.count)
        let bytes = try FeatureFrame(header: header, payload: clipboard).bytes
        XCTAssertEqual(bytes.count, 140)
        var receiver = FeatureFragments()
        var cursor = FeatureSendCursor()
        for index in 0..<8 {
            XCTAssertEqual(cursor.index, index)
            let value = FeatureFragments.value(bytes, index: index)
            XCTAssertEqual(value.count, index == 7 ? 8 : 20)
            let complete = try receiver.append(value, now: Double(index) / 8) { XCTAssertEqual($0, header) }
            XCTAssertEqual(complete, index == 7 ? bytes : nil)
            XCTAssertThrowsError(try cursor.acknowledge(Data([0xff, UInt8(index + 1)]), frameSize: bytes.count))
            XCTAssertEqual(cursor.index, index)
            let ack = FeatureFragments.ack(index: index)
            XCTAssertEqual(ack, Data([0xff, UInt8(index)]))
            XCTAssertEqual(try cursor.acknowledge(ack, frameSize: bytes.count), index == 7)
        }
        XCTAssertNil(receiver.deadline)
        _ = try receiver.append(FeatureFragments.value(bytes, index: 0), now: 0) { _ in }
        XCTAssertThrowsError(try receiver.append(FeatureFragments.value(bytes, index: 2), now: 1) { _ in })
        XCTAssertThrowsError(try receiver.append(FeatureFragments.value(bytes, index: 1), now: 6) { _ in })
    }

    func testSequenceRateAndPeerLimits() throws {
        var sequence = FeatureReceiveSequence()
        let first = try FeatureHeader(type: .findStop, sequence: 1, payloadLength: 0)
        let second = try FeatureHeader(type: .findStop, sequence: 2, payloadLength: 0)
        XCTAssertTrue(sequence.expects(first))
        XCTAssertFalse(sequence.expects(second))
        sequence.advance()
        XCTAssertFalse(sequence.expects(first))
        XCTAssertTrue(sequence.expects(second))
        var limits = FeatureLimits()
        for _ in 0..<8 { XCTAssertTrue(limits.frame(first, now: 0)) }
        XCTAssertFalse(limits.frame(first, now: 0))
        XCTAssertFalse(limits.frame(first, now: 0.166))
        XCTAssertTrue(limits.frame(first, now: 0.167))
        XCTAssertTrue(limits.att(20, now: 0))
        XCTAssertFalse(limits.att(2, now: 0.124))
        XCTAssertTrue(limits.att(20, now: 0.125))
        let battery = try FeatureHeader(type: .battery, sequence: 1, payloadLength: 3)
        XCTAssertTrue(limits.frame(battery, now: 1))
        XCTAssertFalse(limits.frame(battery, now: 30.999))
        XCTAssertTrue(limits.frame(battery, now: 31))
        limits.resetBattery(fast: true)
        XCTAssertTrue(limits.frame(battery, now: 32))
        XCTAssertFalse(limits.frame(battery, now: 34.999))
        XCTAssertTrue(limits.frame(battery, now: 35))
        let watch = UUID()
        let other = UUID()
        XCTAssertTrue(FeaturePeerGuard.matchesWatch(watch, activeWatch: watch, keepAliveSubscribers: [other]))
        XCTAssertFalse(FeaturePeerGuard.matchesWatch(watch, activeWatch: nil, keepAliveSubscribers: []))
        XCTAssertTrue(FeaturePeerGuard.matchesWatch(watch, activeWatch: nil, keepAliveSubscribers: [watch]))
        XCTAssertFalse(FeaturePeerGuard.matchesWatch(watch, activeWatch: nil, keepAliveSubscribers: [watch, other]))
        XCTAssertFalse(FeaturePeerGuard.allows(watch, encryptedSubscribers: [watch], matchesWatch: true, pinned: other))
        XCTAssertFalse(FeaturePeerGuard.allows(watch, encryptedSubscribers: [], matchesWatch: true, pinned: nil))
    }

    func testTXAdmissionReservesSpaceForInFlightAndAsyncReplies() {
        var tx = FeatureTxQueue<Int>()
        for value in 1...5 {
            XCTAssertTrue(tx.offer(value, inFlight: true, reserved: 2))
        }
        XCTAssertFalse(tx.hasRoom(inFlight: true, reserved: 2))
        XCTAssertFalse(tx.offer(6, inFlight: true, reserved: 2))
        XCTAssertTrue(tx.offer(6, priority: true, inFlight: true, reserved: 1))
        XCTAssertTrue(tx.offer(7, priority: true, inFlight: true))
        XCTAssertEqual(tx.removeAll { $0 == 6 || $0 == 3 }, [6, 3])
        XCTAssertTrue(tx.offer(8, priority: true, inFlight: true, reserved: 1))
        XCTAssertEqual(tx.items, [7, 8, 1, 2, 4, 5])
    }

    func testQueueAndRequestLifecycle() throws {
        var tx = FeatureTxQueue<Int>()
        for id in 0..<8 { XCTAssertTrue(tx.offer(id)) }
        XCTAssertFalse(tx.offer(8))
        XCTAssertEqual(tx.first, 0)
        tx.removeFirst()
        XCTAssertTrue(tx.offer(8))
        XCTAssertEqual(tx.first, 1)
        tx.removeFirst()
        XCTAssertFalse(tx.offer(9, priority: true, inFlight: true))
        XCTAssertTrue(tx.offer(9, priority: true))
        XCTAssertEqual(tx.first, 9)
        tx.clear()
        XCTAssertNil(tx.first)

        var requests = FeatureRequests<String>()
        let first = try XCTUnwrap(requests.reserve(reply: .findResult, completion: "find"))
        let second = try XCTUnwrap(requests.reserve(reply: .quietAck, completion: "quiet"))
        XCTAssertEqual(first, 1)
        XCTAssertEqual(second, 2)
        XCTAssertNil(requests.match(first, reply: .findResult))
        requests.sent(first, now: 0.1)
        requests.sent(second, now: 0.2)
        XCTAssertNil(requests.match(second, reply: .clipboardAck))
        XCTAssertEqual(requests.match(second, reply: .quietAck), "quiet")
        XCTAssertNil(requests.match(second, reply: .quietAck))
        XCTAssertTrue(requests.expire(5.099).isEmpty)
        XCTAssertEqual(requests.expire(5.1), ["find"])
        _ = requests.reserve(reply: .clipboardAck, completion: "clipboard")
        XCTAssertEqual(requests.clear(), ["clipboard"])
        XCTAssertEqual(requests.reserve(reply: .clipboardAck, completion: "new session"), 1)
    }

    func testFinderAndHandshakePassWhileInternetTrafficDefersPayloads() {
        for type in [FeatureFrameType.hello, .ready, .find, .findResult, .findStop, .quietState] {
            XCTAssertTrue(type.passesTrafficGate(internetIsIdle: { false }), "\(type)")
        }
        for type in [FeatureFrameType.notification, .clipboardPush] {
            XCTAssertFalse(type.passesTrafficGate(internetIsIdle: { false }), "\(type)")
            XCTAssertTrue(type.passesTrafficGate(internetIsIdle: { true }), "\(type)")
            XCTAssertTrue(type.passesTrafficGate(started: true, internetIsIdle: { false }), "\(type)")
        }
    }

    func testBulkDropAdmissionAndLockContention() {
        let lock = NSLock()
        lock.lock()
        let rejected = expectation(description: "returns while the TX lock is held")
        DispatchQueue.global().async {
            XCTAssertFalse(WearSysProxyV1Session.withBulkDropLock(lock) {
                XCTFail("read contended state")
                return true
            })
            rejected.fulfill()
        }
        wait(for: [rejected], timeout: 1)
        lock.unlock()
        XCTAssertTrue(WearSysProxyV1Session.withBulkDropLock(lock) { true })

        var scheduler = GW7FairTxScheduler()
        var coalescer = GW7L2capTxCoalescer()
        func allows(open: Bool = true, closed: Bool = false, last: Double = 0) -> Bool {
            WearSysProxyV1Session.permitsBulkDrop(isOpen: open, txClosed: closed,
                scheduler: scheduler, coalescer: coalescer, lastTraffic: last, minIdleSeconds: 0.25, now: 2)
        }
        XCTAssertFalse(allows(open: false))
        XCTAssertFalse(allows(closed: true))
        XCTAssertFalse(allows(last: 1.751))
        XCTAssertTrue(allows(last: 1.75))
        _ = scheduler.enqueue(Data(repeating: 0, count: 1_024), priority: .control)
        XCTAssertFalse(allows())
        scheduler = GW7FairTxScheduler(globalHighWaterBytes: 30, globalLowWaterBytes: 15)
        _ = scheduler.enqueue(Data(repeating: 0, count: 32), priority: .data(flowKey: .tcp(1), isPriority: false))
        XCTAssertTrue(scheduler.isGlobalBackpressured)
        XCTAssertFalse(allows())
        scheduler = GW7FairTxScheduler()
        _ = scheduler.enqueue(Data(repeating: 0, count: 16), priority: .control)
        _ = coalescer.stage(from: &scheduler)
        XCTAssertTrue(coalescer.hasPendingBytes)
        XCTAssertFalse(allows())
    }

    func testFeatureRetryDelayEndsWhenBothRolesLoseTheFailedPeer() {
        let watch = UUID()
        let other = UUID()
        for first in [FeatureAttempt.LinkLoss.watchDisconnected, .indicationsUnsubscribed] {
            let second: FeatureAttempt.LinkLoss = first == .watchDisconnected
                ? .indicationsUnsubscribed : .watchDisconnected
            var attempt = FeatureAttempt()
            attempt.failed(at: 10, peerID: watch)
            XCTAssertFalse(attempt.recordLoss(first, peerID: watch, at: 11))
            XCTAssertFalse(attempt.recordLoss(first, peerID: watch, at: 12))
            XCTAssertFalse(attempt.recordLoss(second, peerID: other, at: 13))
            XCTAssertFalse(attempt.canStart(at: 14))
            XCTAssertTrue(attempt.recordLoss(second, peerID: watch, at: 15))
            XCTAssertTrue(attempt.canStart(at: 15))
            XCTAssertFalse(attempt.canStart(at: 15, admit: { false }))
            XCTAssertFalse(attempt.recordLoss(second, peerID: watch, at: 16))
        }
    }

    func testFeatureRetryDelayDoesNotMixLossesAcrossFailures() {
        let watch = UUID()
        var attempt = FeatureAttempt()
        attempt.failed(at: 0, peerID: watch)
        XCTAssertFalse(attempt.recordLoss(.watchDisconnected, peerID: watch, at: 1))
        XCTAssertFalse(attempt.canStart(at: 29.9))
        XCTAssertTrue(attempt.canStart(at: 30))
        attempt.failed(at: 31, peerID: watch)
        XCTAssertFalse(attempt.recordLoss(.indicationsUnsubscribed, peerID: watch, at: 32))
        XCTAssertFalse(attempt.canStart(at: 60.9))
        XCTAssertTrue(attempt.canStart(at: 61))
    }

    #if os(iOS)
    func testOnlyCompleteEncryptedFeatureServiceIsReusable() {
        let channel = FeatureChannel(queue: DispatchQueue(label: "test.feature.restore"))
        let service = channel.registerPendingService()
        channel.resetService()
        XCTAssertTrue(FeatureChannel.canRestore(service))
        service.characteristics = []
        XCTAssertFalse(FeatureChannel.canRestore(service))
    }

    func testRestorationReportsMissingEncryptionWithoutAcceptingService() {
        let channel = FeatureChannel(queue: DispatchQueue(label: "test.feature.encryption"))
        let service = channel.registerPendingService()
        let plainInput = CBMutableCharacteristic(type: FeatureChannel.inputID, properties: [.write],
                                                 value: nil, permissions: [.writeable])
        let plainOutput = CBMutableCharacteristic(type: FeatureChannel.outputID, properties: [.indicate],
                                                  value: nil, permissions: [])
        let original = service.characteristics ?? []
        XCTAssertEqual(original.count, 2)
        guard original.count == 2 else { return }
        service.characteristics = [plainInput, original[1]]
        XCTAssertEqual(FeatureChannel.restorationFailure(service), "missing writeEncryptionRequired")
        XCTAssertFalse(FeatureChannel.canRestore(service))
        service.characteristics = [original[0], plainOutput]
        XCTAssertEqual(FeatureChannel.restorationFailure(service), "missing indicateEncryptionRequired")
        XCTAssertFalse(FeatureChannel.canRestore(service))
    }

    func testAdvertisingTimeoutKeepsCurrentFeatureRegistration() {
        let queue = DispatchQueue(label: "test.feature.registration")
        let channel = FeatureChannel(queue: queue)
        let service = channel.registerPendingService()
        XCTAssertTrue(channel.isWaitingForServiceRegistration)

        channel.stopWaitingForServiceRegistration()
        XCTAssertFalse(channel.isWaitingForServiceRegistration)
        XCTAssertTrue(channel.didAdd(service, error: nil))

        channel.resetService()
        let secondService = channel.registerPendingService()
        XCTAssertTrue(channel.isWaitingForServiceRegistration)
        XCTAssertFalse(channel.didAdd(service, error: nil))
        XCTAssertTrue(channel.didAdd(secondService, error: nil))
        XCTAssertFalse(channel.isWaitingForServiceRegistration)
    }
    #endif
}
