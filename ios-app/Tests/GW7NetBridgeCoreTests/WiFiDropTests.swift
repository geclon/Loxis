import Foundation
import CoreBluetooth
import Network
import XCTest
@testable import WearProxy

final class WiFiDropTests: XCTestCase {
    private var root: URL!
    private var staging: URL!
    private var destination: URL!
    private var engine: WiFiFileTransferEngine!

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        staging = root.appendingPathComponent("staging", isDirectory: true)
        destination = root.appendingPathComponent("LoxisDrop", isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        engine = WiFiFileTransferEngine(destinationDirectory: destination, stagingDirectory: staging, deviceName: "iPhone")
        engine.startSession()
    }

    override func tearDownWithError() throws {
        engine.stopSession()
        try FileManager.default.removeItem(at: root)
    }

    func testDirectBluetoothWakeRequiresCanonicalPsmAndGrant() throws {
        let grant = "11111111-1111-1111-1111-111111111111"
        let data = try XCTUnwrap(WiFiDropBleSignal.encodeDirectBleWake(psm: 129, token: "token", grant: grant))
        XCTAssertEqual(data, Data("WFD:BLE2|129|token|\(grant)".utf8))
        XCTAssertEqual(WiFiDropBleSignal.parseDirectBleWake(data)?.psm, 129)
        XCTAssertEqual(WiFiDropBleSignal.parseDirectBleWake(data)?.grant, grant)
        XCTAssertNil(WiFiDropBleSignal.parseBleWake(data))
        for invalid in ["WFD:BLE2|0|token|\(grant)", "WFD:BLE2|0129|token|\(grant)",
                        "WFD:BLE2|65536|token|\(grant)", "WFD:BLE2|129|token|invalid",
                        "WFD:BLE2|129|a b|\(grant)", "WFD:BLE2|129|token|\(grant)|x"] {
            XCTAssertNil(WiFiDropBleSignal.parseDirectBleWake(Data(invalid.utf8)))
        }
    }

    func testBleSignalMatchesWatchWireFormat() throws {
        let token = "0123456789abcdef0123456789abcdef"
        let encoded = try XCTUnwrap(WiFiDropBleSignal.encodeWake(host: "192.168.1.35", port: 8099, token: token))
        XCTAssertEqual(encoded, Data("WFD:1|192.168.1.35|8099|0123456789abcdef0123456789abcdef".utf8))
        let wake = try XCTUnwrap(WiFiDropBleSignal.parseWake(encoded))
        XCTAssertEqual(wake.host, "192.168.1.35")
        XCTAssertEqual(wake.port, 8099)
        XCTAssertEqual(wake.token, token)
        XCTAssertEqual(WiFiDropBleSignal.parseWake(Data("WFD:1|192.168.001.35|08099|!".utf8))?.port, 8099)
        XCTAssertEqual(WiFiDropBleSignal.sleepPayload, Data("WFD:0".utf8))
        XCTAssertEqual(WiFiDropBleSignal.wakeRequestPayload, Data("WFD:REQ".utf8))
        XCTAssertTrue(WiFiDropBleSignal.isSleep(Data("WFD:0".utf8)))
        XCTAssertTrue(WiFiDropBleSignal.isWakeRequest(Data("WFD:REQ".utf8)))
        XCTAssertFalse(WiFiDropBleSignal.isSleep(Data("WFD:0\n".utf8)))
        XCTAssertFalse(WiFiDropBleSignal.isWakeRequest(Data("WFD:REQ\r".utf8)))
        XCTAssertFalse(WiFiDropBleSignal.isSleep(encoded))
        XCTAssertFalse(WiFiDropBleSignal.isWakeRequest(encoded))
    }

    func testBluetoothWakeSignalMatchesWatchWireFormat() throws {
        let encoded = try XCTUnwrap(WiFiDropBleSignal.encodeBleWake(token: "token"))
        XCTAssertEqual(encoded, Data("WFD:BLE|token".utf8))
        XCTAssertEqual(WiFiDropBleSignal.parseBleWake(encoded), "token")
        XCTAssertEqual(WiFiDropBleSignal.bleWakeRequestPayload, Data("WFD:BLE_REQ".utf8))
        XCTAssertTrue(WiFiDropBleSignal.isBleWakeRequest(Data("WFD:BLE_REQ".utf8)))
        XCTAssertFalse(WiFiDropBleSignal.isBleWakeRequest(Data("WFD:BLE_REQ\n".utf8)))
        XCTAssertFalse(WiFiDropBleSignal.isWakeRequest(WiFiDropBleSignal.bleWakeRequestPayload))
        for invalid in ["", "bad|token", "bad token", "bad\n"] {
            XCTAssertNil(WiFiDropBleSignal.encodeBleWake(token: invalid))
            XCTAssertNil(WiFiDropBleSignal.parseBleWake(Data("WFD:BLE|\(invalid)".utf8)))
        }
    }

    func testBleServerStartsWithoutListenerAndStopsWhenIdle() async throws {
        let server = WiFiFileTransferServer(destinationDirectory: destination, stagingDirectory: staging,
                                            deviceName: "Phone")
        let token = try XCTUnwrap(server.ensureBleSessionToken())
        let port = await server.listeningPort
        XCTAssertNil(port)
        XCTAssertTrue(server.isRunning)
        XCTAssertTrue(server.validateBleSessionToken(token))
        server.stopBleSessionIfNoWifiListener()
        _ = await server.listeningPort
        XCTAssertFalse(server.isRunning)
        XCTAssertFalse(server.validateBleSessionToken(token))
    }

    func testBleChunkOverrideAdvertisesAndCapsDownloadSize() throws {
        let token = try XCTUnwrap(engine.issueBleSessionToken())
        let bytes = Data(repeating: 0x12, count: 50_000)
        let file = root.appendingPathComponent("offer.bin")
        try bytes.write(to: file)
        let offer = try engine.createOutgoingOffer(fileURL: file, displayName: "offer.bin", mimeType: nil)
        let size = 32_768
        XCTAssertEqual(try object(call("GET", "info", chunkSizeOverride: size))["chunkSize"] as? Int, size)
        XCTAssertEqual(try object(call("GET", "info", chunkSizeOverride: 0))["chunkSize"] as? Int, 1)
        XCTAssertEqual(try object(call("GET", "info"))["chunkSize"] as? Int, WiFiDropProtocol.defaultChunkSize)
        let accepted = call("POST", "offers/\(offer.id)/accept", token: token, chunkSizeOverride: size)
        XCTAssertEqual(try object(accepted)["chunkSize"] as? Int, size)
        let response = call("GET", "transfers/\(offer.id)/chunk", token: token,
                            query: ["offset": "0", "length": "50000"], chunkSizeOverride: size)
        XCTAssertEqual(response.statusCode, 200)
        XCTAssertEqual(response.body, bytes.prefix(size))
    }

    func testBleSignalRejectsMalformedWakePayloads() {
        let host = "192.168.1.35"
        for invalid in ["", "192.168.3", "192.168.3.256", "192.168.1.35\n", "192.168.1.35\r",
                        "192.168.1.35|", "192.168.3. 35", "watch.local", "::1"] {
            XCTAssertNil(WiFiDropBleSignal.encodeWake(host: invalid, port: 8099, token: "token"))
            XCTAssertNil(WiFiDropBleSignal.parseWake(Data("WFD:1|\(invalid)|8099|token".utf8)))
        }
        for invalid in [0, -1, 65_536] {
            XCTAssertNil(WiFiDropBleSignal.encodeWake(host: host, port: invalid, token: "token"))
        }
        for invalid in ["", "0", "-1", "+1", "65536", " 8099", "8099\n"] {
            XCTAssertNil(WiFiDropBleSignal.parseWake(Data("WFD:1|\(host)|\(invalid)|token".utf8)))
        }
        for invalid in ["", "abc|def", "abc def", "abc\r", "\u{7f}", "токен"] {
            XCTAssertNil(WiFiDropBleSignal.encodeWake(host: host, port: 8099, token: invalid))
            XCTAssertNil(WiFiDropBleSignal.parseWake(Data("WFD:1|\(host)|8099|\(invalid)".utf8)))
        }
        XCTAssertNil(WiFiDropBleSignal.parseWake(WiFiDropBleSignal.sleepPayload))
        XCTAssertNil(WiFiDropBleSignal.parseWake(WiFiDropBleSignal.wakeRequestPayload))
        XCTAssertNil(WiFiDropBleSignal.parseWake(Data([0xff])))
    }

    func testBleSessionTokenAuthenticatesAndIsRevokedOnStop() throws {
        let token = try XCTUnwrap(engine.issueBleSessionToken())
        XCTAssertEqual(token.utf8.count, 32)
        XCTAssertTrue(token.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) })
        XCTAssertEqual(engine.issueBleSessionToken(), token)
        XCTAssertEqual(call("GET", "offers", token: token).statusCode, 200)

        engine.stopSession()
        XCTAssertNil(engine.issueBleSessionToken())
        XCTAssertEqual(call("GET", "offers", token: token).statusCode, 401)

        engine.startSession()
        let replacement = try XCTUnwrap(engine.issueBleSessionToken())
        XCTAssertNotEqual(replacement, token)
        XCTAssertEqual(call("GET", "offers", token: token).statusCode, 401)
        XCTAssertEqual(call("GET", "offers", token: replacement).statusCode, 200)
    }

    func testLocalFileControlUsesMatchingAuthenticatedLinkWithoutInternet() {
        let peer = UUID()
        let controls = FileControlRoute(peer: peer, epoch: UUID(), generation: 1)
        let proxy = FileControlRoute(peer: peer, epoch: UUID(), generation: 1)
        XCTAssertEqual(FileControlRoute.select(subscriber: peer, feature: controls, proxy: nil), controls)
        XCTAssertEqual(FileControlRoute.select(subscriber: peer, feature: nil, proxy: proxy), proxy)
        XCTAssertNil(FileControlRoute.select(subscriber: peer, feature: nil, proxy: nil))
        XCTAssertNil(FileControlRoute.select(subscriber: UUID(), feature: controls, proxy: nil))
        XCTAssertNil(FileControlRoute.select(subscriber: nil, feature: controls, proxy: proxy))
        XCTAssertNil(FileControlRoute.select(subscriber: peer, feature: controls,
            proxy: .init(peer: UUID(), epoch: UUID(), generation: 1)))
        XCTAssertNotEqual(controls, .init(peer: peer, epoch: controls.epoch, generation: 2))
        XCTAssertNotEqual(controls, .init(peer: peer, epoch: UUID(), generation: 1))
    }

    func testKeepAliveIntervalWriteDispatchesWakeRequestWithoutChangingBLEState() throws {
        let suite = "WiFiDropTests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        let manager = WearSysProxyManager(userDefaults: defaults, onStateChange: { _, _, _ in },
                                          onMetrics: { _, _, _, _ in }, onLog: { _ in })
        defer {
            manager.stop()
            _ = manager.snapshotBleStateForTesting()
            defaults.removePersistentDomain(forName: suite)
        }
        manager.setSimulatedCentralStateForTesting(.poweredOn)
        manager.setSimulatedPeripheralStateForTesting(.poweredOn)
        var sentAdaptiveFrames: [LinkPowerFrame] = []
        manager.setAdaptiveTestingTransport { frame, _ in
            sentAdaptiveFrames.append(frame)
            return true
        }
        var wakeRequests = 0
        var bluetoothWakeRequests = 0
        var reportedIntervals: [Int?] = []
        manager.onWiFiDropWakeRequest = { _ in wakeRequests += 1 }
        manager.onBleDropWakeRequest = { _ in bluetoothWakeRequests += 1 }
        manager.onBleIntervalChange = { reportedIntervals.append($0) }
        manager.start()

        let peer = UUID()
        let hello = LinkPowerFrame(gear: .activeBurst, epoch: 42, seq: 1,
                                  payload: .hello([.adaptiveControlV1, .rawObservation]))
        XCTAssertNil(manager.reportKeepAliveIntervalForTesting(hello.encode(), peerID: peer))
        XCTAssertEqual(manager.reportKeepAliveIntervalForTesting(Data("15".utf8), peerID: peer), 15)
        let before = manager.adaptiveSnapshotForTesting()
        let intervalsBefore = reportedIntervals
        let framesBefore = sentAdaptiveFrames
        XCTAssertTrue(before.telemetry.isActive)
        XCTAssertEqual(manager.currentBleIntervalMs, 15)

        XCTAssertNil(manager.reportKeepAliveIntervalForTesting(Data("WFD:REQ".utf8), peerID: peer))
        XCTAssertNil(manager.reportKeepAliveIntervalForTesting(Data("WFD:REQ\n".utf8), peerID: peer))
        XCTAssertNil(manager.reportKeepAliveIntervalForTesting(WiFiDropBleSignal.bleWakeRequestPayload, peerID: peer))
        XCTAssertEqual(wakeRequests, 0)
        XCTAssertEqual(bluetoothWakeRequests, 0)
        let route = FileControlRoute(peer: peer, epoch: UUID(), generation: 1)
        manager.onBleQueue {
            XCTAssertTrue(manager.keepAlive.routeFileWake(WiFiDropBleSignal.wakeRequestPayload,
                                                          sender: peer, authenticated: route))
            XCTAssertTrue(manager.keepAlive.routeFileWake(WiFiDropBleSignal.bleWakeRequestPayload,
                                                          sender: peer, authenticated: route))
        }
        XCTAssertEqual(wakeRequests, 1)
        XCTAssertEqual(bluetoothWakeRequests, 1)
        XCTAssertEqual(reportedIntervals, intervalsBefore)
        XCTAssertEqual(sentAdaptiveFrames, framesBefore)
        XCTAssertEqual(manager.currentBleIntervalMs, 15)
        let after = manager.adaptiveSnapshotForTesting()
        XCTAssertEqual(after.telemetry, before.telemetry)
        XCTAssertEqual(after.pendingWake, before.pendingWake)
    }

    func testHTTPParserPreservesBinaryBodyAndExactLengthAcrossPackets() throws {
        let body = Data([0, 255, 13, 10, 13, 10, 0, 128])
        let head = Data("PUT /api/v1/transfers/a/chunk?offset=0 HTTP/1.1\r\nContent-Length: 8\r\nAuThOrIzAtIoN: Bearer test\r\n\r\n".utf8)
        let packet = head + body
        for length in [1, head.count - 1, head.count, packet.count - 1] {
            guard case .needMoreData = WiFiDropHTTPParser.parse(packet.prefix(length)) else {
                return XCTFail("Expected more bytes at \(length)")
            }
        }
        let prefixed = Data([255]) + packet + Data([1, 2])
        guard case let .complete(request, consumed) = WiFiDropHTTPParser.parse(prefixed.dropFirst()) else {
            return XCTFail("Expected a complete request")
        }
        XCTAssertEqual(consumed, packet.count)
        XCTAssertEqual(request.path, "/api/v1/transfers/a/chunk")
        XCTAssertEqual(request.method, "PUT")
        XCTAssertEqual(request.httpVersion, "HTTP/1.1")
        XCTAssertEqual(request.queryItems, [URLQueryItem(name: "offset", value: "0")])
        XCTAssertEqual(request.headers["authorization"], "Bearer test")
        XCTAssertEqual(request.body, body)

        let response = WiFiDropHTTPResponse(statusCode: 200, headers: ["Content-Type": "application/octet-stream"], body: body)
        let wire = response.serialize()
        let end = try XCTUnwrap(wire.range(of: Data([13, 10, 13, 10])))
        let responseHead = String(decoding: wire[..<end.lowerBound], as: UTF8.self)
        XCTAssertTrue(responseHead.hasPrefix("HTTP/1.1 200 OK\r\n"))
        XCTAssertTrue(responseHead.contains("Content-Length: 8\r\n"))
        XCTAssertTrue(responseHead.contains("Connection: close\r\n"))
        XCTAssertEqual(Data(wire[end.upperBound...]), body)
    }

    func testHTTPParserRejectsOversizedAndInvalidFraming() {
        assertInvalid(Data(repeating: 65, count: WiFiDropProtocol.maxHeaderBytes), status: "431")
        for length in [String(WiFiDropProtocol.maxChunkSize + 1), "999999999999999999999999999999999"] {
            assertInvalid(Data("PUT / HTTP/1.1\r\nContent-Length: \(length)\r\n\r\n".utf8), status: "413")
        }
        for length in ["-1", "+8", "abc", ""] {
            assertInvalid(Data("PUT / HTTP/1.1\r\nContent-Length: \(length)\r\n\r\n".utf8), status: "400")
        }
        assertInvalid(Data("PUT / HTTP/1.1\r\nContent-Length: 0\r\ncontent-length: 1\r\n\r\n".utf8), status: "400")
        assertInvalid(Data("PUT / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n".utf8), status: "400")

        let body = Data(repeating: 255, count: WiFiDropProtocol.maxChunkSize)
        let head = Data("PUT / HTTP/1.0\nContent-Length: \(body.count)\n\n".utf8)
        guard case let .complete(request, consumed) = WiFiDropHTTPParser.parse(head + body) else {
            return XCTFail("Expected a maximum-sized body with LF framing")
        }
        XCTAssertEqual(consumed, head.count + body.count)
        XCTAssertEqual(request.httpVersion, "HTTP/1.0")
        XCTAssertEqual(request.body, body)
    }

    func testServerReusesOneConnectionForSequentialHTTP11Requests() async throws {
        let ready = expectation(description: "Wi-Fi Drop server ready")
        ready.assertForOverFulfill = false
        let server = WiFiFileTransferServer(destinationDirectory: destination, stagingDirectory: staging,
                                            deviceName: "Wi-Fi Drop test", preferredPorts: [0],
                                            onSnapshotChange: { if $0.isRunning { ready.fulfill() } })
        server.start()
        defer { server.stop() }
        await fulfillment(of: [ready], timeout: 5)
        let listeningPort = await server.listeningPort
        let port = try XCTUnwrap(listeningPort)
        let connection = NWConnection(host: "127.0.0.1", port: port, using: .tcp)
        connection.start(queue: DispatchQueue(label: "WiFiDropTests.keepAlive"))
        defer { connection.cancel() }

        await assertHTTPReply(on: connection, request: "GET /api/v1/info HTTP/1.1\r\nHost: localhost\r\n\r\n",
                              status: "200 OK", connectionHeader: "keep-alive")
        await assertHTTPReply(on: connection, request: "GET /api/v1/offers HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n",
                              status: "401 Unauthorized", connectionHeader: "close")
    }

    private func assertHTTPReply(on connection: NWConnection, request: String,
                                 status: String, connectionHeader: String) async {
        let reply = expectation(description: "Complete HTTP response with status \(status)")
        @Sendable func receive(_ buffer: Data) {
            connection.receive(minimumIncompleteLength: 1, maximumLength: 4096) { data, _, isComplete, error in
                var bytes = buffer
                if let data { bytes.append(data) }
                if let end = bytes.range(of: Data([13, 10, 13, 10])) {
                    let header = String(decoding: bytes[..<end.lowerBound], as: UTF8.self)
                    let lines = header.components(separatedBy: "\r\n")
                    let lengthPrefix = "Content-Length: "
                    if let field = lines.first(where: { $0.hasPrefix(lengthPrefix) }),
                       let length = Int(field.dropFirst(lengthPrefix.count)),
                       bytes.count - end.upperBound >= length {
                        XCTAssertEqual(lines.first, "HTTP/1.1 \(status)")
                        XCTAssertTrue(lines.contains("Connection: \(connectionHeader)"))
                        XCTAssertEqual(bytes.count - end.upperBound, length)
                        reply.fulfill()
                        return
                    }
                }
                if isComplete || error != nil {
                    XCTFail("Incomplete HTTP response: \(String(describing: error))")
                    reply.fulfill()
                } else {
                    receive(bytes)
                }
            }
        }
        connection.send(content: Data(request.utf8), completion: .contentProcessed { error in
            if let error {
                XCTFail("Could not send HTTP request: \(error)")
                reply.fulfill()
            } else {
                receive(Data())
            }
        })
        await fulfillment(of: [reply], timeout: 5)
    }

    func testFileNameSanitizationAndCollisions() throws {
        XCTAssertEqual(WiFiDropFileSanitizer.sanitize("../../etc/passwd"), "passwd")
        XCTAssertEqual(WiFiDropFileSanitizer.sanitize("..\\..\\folder\\pic.jpg"), "pic.jpg")
        XCTAssertFalse(WiFiDropFileSanitizer.sanitize("private/\u{0301}photo.jpg").contains("/"))
        XCTAssertEqual(WiFiDropFileSanitizer.sanitize(" .ph\u{0}o\n\u{1}to.jpg. "), "photo.jpg")
        for name in ["", ".", "..", "/../", "\u{0}"] {
            XCTAssertEqual(WiFiDropFileSanitizer.sanitize(name), "file.bin")
        }
        let longName = WiFiDropFileSanitizer.sanitize(String(repeating: "📸", count: 128) + ".jpg")
        XCTAssertLessThanOrEqual(longName.utf8.count, 128)
        XCTAssertTrue(longName.hasSuffix(".jpg"))
        try Data().write(to: root.appendingPathComponent("photo.jpg"))
        let first = WiFiDropFileSanitizer.uniqueDestinationURL(in: root, fileName: "photo.jpg")
        XCTAssertEqual(first.lastPathComponent, "photo (1).jpg")
        try Data().write(to: first)
        let second = WiFiDropFileSanitizer.uniqueDestinationURL(in: root, fileName: "photo.jpg")
        XCTAssertEqual(second.lastPathComponent, "photo (2).jpg")
        try Data().write(to: root.appendingPathComponent(longName))
        let renamed = WiFiDropFileSanitizer.uniqueDestinationURL(in: root, fileName: longName).lastPathComponent
        XCTAssertLessThanOrEqual(renamed.utf8.count, 128)
        XCTAssertTrue(renamed.hasSuffix(" (1).jpg"))
    }

    func testInfoPINPairingAuthenticationAndSessionRevocation() throws {
        let info = call("GET", "info")
        let details = try object(info)
        XCTAssertEqual(info.statusCode, 200)
        XCTAssertEqual(details["protocol"] as? String, "loxis-wifidrop-v1")
        XCTAssertEqual(details["deviceName"] as? String, "iPhone")
        XCTAssertEqual(details["chunkSize"] as? Int, 2_097_152)
        XCTAssertEqual(details["requiresPairing"] as? Bool, true)

        for (method, route) in [("GET", "offers"), ("POST", "offers/abc/accept"), ("POST", "offers/abc/decline"),
                                ("GET", "transfers/abc/chunk"), ("POST", "transfers/abc/complete"),
                                ("POST", "transfers/offer"), ("GET", "transfers/abc/status"), ("PUT", "transfers/abc/chunk")] {
            let response = call(method, route)
            XCTAssertEqual(response.statusCode, 401, route)
            XCTAssertEqual(response.headers["WWW-Authenticate"], "Bearer")
            XCTAssertEqual(try object(response)["error"] as? String, "unauthorized")
        }
        XCTAssertEqual(call("GET", "offers", token: "invalid").statusCode, 401)
        let token = try pairByPIN()
        XCTAssertEqual(call("GET", "offers", token: token).statusCode, 200)
        engine.stopSession()
        engine.startSession()
        XCTAssertEqual(call("GET", "offers", token: token).statusCode, 401)
    }

    func testWrongPINLockoutAndSuccessfulPINResetsAttempts() throws {
        let pin = try XCTUnwrap(engine.snapshot().pin)
        let wrong = pin == "0000" ? "0001" : "0000"
        func submit(_ candidate: String) -> WiFiDropHTTPResponse {
            call("POST", "pair/request", json: ["deviceName": "Watch", "pin": candidate])
        }
        XCTAssertEqual(try object(submit(wrong))["remainingAttempts"] as? Int, 4)
        XCTAssertEqual(submit(pin).statusCode, 200)
        for remaining in [4, 3, 2, 1, 0] {
            let response = submit(wrong)
            let body = try object(response)
            XCTAssertEqual(response.statusCode, remaining == 0 ? 429 : 403)
            XCTAssertEqual(body["remainingAttempts"] as? Int, remaining)
            XCTAssertEqual(body["error"] as? String, remaining == 0 ? "too_many_attempts" : "invalid_pin")
        }
        XCTAssertEqual(submit(pin).statusCode, 429)
    }

    func testOneTapPairApprovalDeclineAndPendingLimit() throws {
        let pending = call("POST", "pair/request", json: ["deviceName": "Watch", "pin": NSNull()])
        XCTAssertEqual(pending.statusCode, 202)
        let id = try XCTUnwrap(object(pending)["pairId"] as? String)
        let pendingStatus = try object(call("GET", "pair/\(id)"))
        XCTAssertEqual(pendingStatus["status"] as? String, "pending")
        XCTAssertNil(pendingStatus["token"])
        engine.approvePairRequest(id)
        let status = call("GET", "pair/\(id)")
        XCTAssertEqual(status.statusCode, 200)
        let approved = try object(status)
        XCTAssertEqual(approved["status"] as? String, "approved")
        XCTAssertEqual(call("GET", "offers", token: try XCTUnwrap(approved["token"] as? String)).statusCode, 200)

        let decline = call("POST", "pair/request", json: ["deviceName": "Other Watch", "pin": ""])
        let declineID = try XCTUnwrap(object(decline)["pairId"] as? String)
        engine.declinePairRequest(declineID)
        let declined = try object(call("GET", "pair/\(declineID)"))
        XCTAssertEqual(declined["status"] as? String, "declined")
        XCTAssertNil(declined["token"])
        XCTAssertEqual(call("GET", "pair/missing").statusCode, 404)

        let first = call("POST", "pair/request", json: ["deviceName": "First"])
        let firstID = try XCTUnwrap(object(first)["pairId"] as? String)
        for _ in 0..<32 {
            XCTAssertEqual(call("POST", "pair/request", json: ["deviceName": "Watch"]).statusCode, 202)
        }
        XCTAssertEqual(engine.snapshot().pairRequests.filter { $0.status == .pending }.count, 32)
        XCTAssertEqual(try object(call("GET", "pair/\(firstID)"))["status"] as? String, "expired")
    }

    func testAutoAcceptOffersReturnAcceptedImmediately() throws {
        engine.autoAcceptTransfers = true
        let token = try pairByPIN()
        let data = Data([1, 2])
        let hash = WiFiDropCrypto.sha256Hex(of: data)
        let offer = offerBody("automatic", size: data.count, hash: hash)
        let response = call("POST", "transfers/offer", token: token, json: offer)
        XCTAssertEqual(response.statusCode, 200)
        let reply = try object(response)
        XCTAssertEqual(reply["transferId"] as? String, "automatic")
        XCTAssertEqual(reply["status"] as? String, "accepted")
        XCTAssertEqual(reply["nextOffset"] as? Int, 0)
        XCTAssertEqual(reply["totalSize"] as? Int, 2)
        XCTAssertEqual(reply["isComplete"] as? Bool, false)
        XCTAssertEqual(engine.snapshot().transfers.first?.status, .accepted)
        XCTAssertTrue(try ack(put("transfers/automatic", token, offset: 0, size: 2, hash: hash, body: data)).isComplete)
    }

    func testWatchRegistrationRequiresAuthAndUsesRemoteIPv4ForMissingOrEmptyHost() throws {
        let token = try pairByPIN()
        let registration: [String: Any] = ["deviceName": "Galaxy Watch", "port": 8100,
                                           "token": "watch-token", "hasAllFilesAccess": true]
        XCTAssertEqual(call("POST", "watch/register", json: registration, remoteAddress: "172.20.10.2").statusCode, 401)
        XCTAssertNil(engine.snapshot().connectedWatch)
        for host in [nil, "", "192.168.1.12"] as [String?] {
            var body = registration
            body["host"] = host
            let response = call("POST", "watch/register", token: token, json: body, remoteAddress: "172.20.10.2")
            XCTAssertEqual(response.statusCode, 200)
            XCTAssertEqual(try object(response)["status"] as? String, "registered")
            let peer = try XCTUnwrap(engine.snapshot().connectedWatch)
            XCTAssertEqual(peer.host, host.flatMap { $0.isEmpty ? nil : $0 } ?? "172.20.10.2")
            XCTAssertEqual(peer.port, 8100)
            XCTAssertEqual(peer.deviceName, "Galaxy Watch")
            XCTAssertEqual(peer.token, "watch-token")
            XCTAssertTrue(peer.hasAllFilesAccess)
        }
        engine.stopSession()
        XCTAssertNil(engine.snapshot().connectedWatch)
    }

    func testResumableUploadAndCompletedOfferAreIdempotent() throws {
        let token = try pairByPIN()
        let first = Data([0, 255, 13, 10, 13, 10])
        let second = Data([128, 42, 0])
        let expected = first + second
        let hash = WiFiDropCrypto.sha256Hex(of: expected)
        let route = "transfers/upload_1"
        let offer = offerBody("upload_1", fileName: "../photo.jpg", size: expected.count, hash: hash.uppercased())
        XCTAssertEqual(call("POST", "transfers/offer", token: token, json: offer).statusCode, 202)
        XCTAssertEqual(call("POST", "transfers/offer", token: token, json: offer).statusCode, 202)
        XCTAssertEqual(put(route, token, offset: 0, size: expected.count, hash: hash, body: first).statusCode, 409)
        engine.approveIncomingTransfer("upload_1")

        let accepted = try object(call("GET", route + "/status", token: token))
        XCTAssertEqual(accepted["status"] as? String, "accepted")
        XCTAssertEqual(accepted["nextOffset"] as? Int, 0)
        let initial = put(route, token, offset: 0, size: expected.count, hash: hash, body: first)
        XCTAssertEqual(initial.statusCode, 200)
        XCTAssertEqual(try ack(initial).nextOffset, UInt64(first.count))
        let duplicate = put(route, token, offset: 0, size: expected.count, hash: hash, body: first)
        XCTAssertEqual(duplicate.statusCode, 409)
        XCTAssertEqual(try ack(duplicate).error, "offset_mismatch")
        XCTAssertEqual(try ack(duplicate).nextOffset, UInt64(first.count))

        let resume = call("POST", "transfers/offer", token: token, json: offer)
        XCTAssertEqual(resume.statusCode, 200)
        XCTAssertEqual(try object(resume)["status"] as? String, "transferring")
        XCTAssertEqual(try object(resume)["nextOffset"] as? Int, first.count)
        let changed = offerBody("upload_1", size: expected.count + 1, hash: hash)
        XCTAssertEqual(call("POST", "transfers/offer", token: token, json: changed).statusCode, 409)

        let corrupt = put(route, token, offset: first.count, size: expected.count, hash: hash, body: second,
                          chunkHash: WiFiDropProtocol.emptySha256)
        XCTAssertEqual(corrupt.statusCode, 422)
        XCTAssertEqual(try ack(corrupt).error, "chunk_checksum_mismatch")
        XCTAssertEqual(try ack(corrupt).nextOffset, UInt64(first.count))
        let overflow = put(route, token, offset: first.count, size: expected.count, hash: hash, body: second + Data([0]))
        XCTAssertEqual(overflow.statusCode, 400)
        XCTAssertEqual(try object(overflow)["error"] as? String, "exceeds_total_size")
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        try Data([1]).write(to: destination.appendingPathComponent("photo.jpg"))
        let finish = put(route, token, offset: first.count, size: expected.count, hash: hash, body: second)
        XCTAssertEqual(finish.statusCode, 200)
        let completed = try ack(finish)
        XCTAssertTrue(completed.isComplete)
        XCTAssertEqual(completed.nextOffset, UInt64(expected.count))
        XCTAssertEqual(completed.verifiedSha256, hash)
        XCTAssertEqual(completed.savedFileName, "photo (1).jpg")
        XCTAssertEqual(try Data(contentsOf: destination.appendingPathComponent("photo (1).jpg")), expected)
        XCTAssertFalse(FileManager.default.fileExists(atPath: staging.appendingPathComponent("upload_1.part").path))
        XCTAssertEqual(engine.listReceivedFiles().count, 2)
        let reoffer = try object(call("POST", "transfers/offer", token: token, json: offer))
        XCTAssertEqual(reoffer["status"] as? String, "completed")
        XCTAssertEqual(reoffer["savedFileName"] as? String, "photo (1).jpg")
        XCTAssertEqual(reoffer["isComplete"] as? Bool, true)
        XCTAssertEqual(put(route, token, offset: first.count, size: expected.count, hash: hash, body: second).statusCode, 409)
    }

    func testInvalidOfferAndFullFileChecksumFailure() throws {
        let token = try pairByPIN()
        let data = Data("wrong bytes".utf8)
        let hash = WiFiDropCrypto.sha256Hex(of: Data("right bytes".utf8))
        for body in [offerBody("../escape", size: data.count, hash: hash), offerBody("bad", size: 0, hash: "no")] {
            XCTAssertEqual(call("POST", "transfers/offer", token: token, json: body).statusCode, 400)
        }
        let oversized = offerBody("big", size: Int(WiFiDropProtocol.maxFileSize) + 1, hash: hash)
        XCTAssertEqual(call("POST", "transfers/offer", token: token, json: oversized).statusCode, 413)
        let offer = offerBody("corrupt", size: data.count, hash: hash)
        XCTAssertEqual(call("POST", "transfers/offer", token: token, json: offer).statusCode, 202)
        engine.approveIncomingTransfer("corrupt")
        let failure = put("transfers/corrupt", token, offset: 0, size: data.count, hash: hash, body: data)
        XCTAssertEqual(failure.statusCode, 422)
        XCTAssertEqual(try ack(failure).error, "file_checksum_mismatch")
        XCTAssertEqual(try ack(failure).nextOffset, 0)
        XCTAssertEqual(engine.snapshot().transfers.first?.status, .failed)
        XCTAssertEqual(engine.snapshot().transfers.first?.errorMessage, "file_checksum_mismatch")
        XCTAssertFalse(FileManager.default.fileExists(atPath: staging.appendingPathComponent("corrupt.part").path))
        XCTAssertTrue(engine.listReceivedFiles().isEmpty)
    }

    func testDownloadResumeVerificationAndDecline() throws {
        let token = try pairByPIN()
        let file = root.appendingPathComponent("source")
        let data = Data((0..<32).map { UInt8($0) })
        try data.write(to: file)
        let offer = try engine.createOutgoingOffer(fileURL: file, displayName: "photo.jpg", mimeType: "image/jpeg")
        let id = offer.id
        let route = "transfers/\(id)"
        let offers = call("GET", "offers", token: token)
        let items = try XCTUnwrap(JSONSerialization.jsonObject(with: offers.body) as? [[String: Any]])
        XCTAssertEqual(items.first?["transferId"] as? String, id)
        XCTAssertEqual(items.first?["direction"] as? String, "phone_to_watch")
        XCTAssertEqual(items.first?["mimeType"] as? String, "image/jpeg")
        XCTAssertEqual(items.first?["senderName"] as? String, "iPhone")
        XCTAssertEqual(items.first?["status"] as? String, "pending_approval")
        XCTAssertEqual(call("GET", route + "/chunk", token: token).statusCode, 409)
        let accept = call("POST", "offers/\(id)/accept", token: token)
        XCTAssertEqual(accept.statusCode, 200)
        XCTAssertEqual(try object(accept)["chunkSize"] as? Int, WiFiDropProtocol.defaultChunkSize)
        try Data([8]).write(to: file)

        let first = call("GET", route + "/chunk", token: token, query: ["length": "10"])
        XCTAssertEqual(first.body, Data(data.prefix(10)))
        XCTAssertEqual(first.headers["X-Transfer-Offset"], "0")
        XCTAssertEqual(first.headers["X-Transfer-Total-Size"], "32")
        XCTAssertEqual(first.headers["X-Transfer-Next-Offset"], "10")
        XCTAssertEqual(first.headers["X-Transfer-Complete"], "false")
        XCTAssertEqual(first.headers["X-Transfer-Chunk-Sha256"], WiFiDropCrypto.sha256Hex(of: first.body))

        let resumed = call("GET", route + "/chunk", token: token, query: ["offset": "8", "length": "999999"])
        XCTAssertEqual(resumed.statusCode, 200)
        XCTAssertEqual(resumed.body, Data(data.dropFirst(8)))
        XCTAssertEqual(resumed.headers["X-Transfer-Next-Offset"], "32")
        XCTAssertEqual(resumed.headers["X-Transfer-Complete"], "true")
        XCTAssertEqual(resumed.headers["X-Transfer-File-Sha256"], offer.sha256)
        let eof = call("GET", route + "/chunk", token: token, query: ["offset": "32"])
        XCTAssertEqual(eof.statusCode, 200)
        XCTAssertEqual(eof.headers["X-Transfer-Chunk-Sha256"], WiFiDropProtocol.emptySha256)
        XCTAssertTrue(eof.body.isEmpty)
        XCTAssertEqual(call("GET", route + "/chunk", token: token, query: ["offset": "33"]).statusCode, 416)

        let badCompletion = call("POST", route + "/complete", token: token,
                                 json: ["verifiedSha256": offer.sha256, "receivedBytes": data.count - 1])
        XCTAssertEqual(badCompletion.statusCode, 422)
        XCTAssertEqual(try object(badCompletion)["error"] as? String, "checksum_mismatch")
        let complete = ["verifiedSha256": offer.sha256.uppercased(), "receivedBytes": data.count] as [String: Any]
        for _ in 0..<2 {
            let finished = call("POST", route + "/complete", token: token, json: complete)
            XCTAssertEqual(finished.statusCode, 200)
            XCTAssertEqual(try object(finished)["verified"] as? Bool, true)
        }
        XCTAssertEqual(engine.snapshot().transfers.first?.status, .completed)
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: staging.path).isEmpty)
        let next = try engine.createOutgoingOffer(fileURL: file, displayName: "other.jpg", mimeType: nil)
        XCTAssertEqual(call("POST", "offers/\(next.id)/decline", token: token).statusCode, 200)
        XCTAssertEqual(call("POST", "offers/\(next.id)/accept", token: token).statusCode, 409)
        XCTAssertEqual(call("GET", "transfers/\(next.id)/chunk", token: token).statusCode, 409)
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: staging.path).isEmpty)
    }

    func testEmptyUploadAndDownload() throws {
        let token = try pairByPIN()
        let hash = WiFiDropProtocol.emptySha256
        let input = offerBody("zero", fileName: "empty.bin", size: 0, hash: hash)
        XCTAssertEqual(call("POST", "transfers/offer", token: token, json: input).statusCode, 202)
        engine.approveIncomingTransfer("zero")
        let uploaded = put("transfers/zero", token, offset: 0, size: 0, hash: hash, body: Data())
        XCTAssertEqual(uploaded.statusCode, 200)
        XCTAssertTrue(try ack(uploaded).isComplete)
        XCTAssertEqual(try ack(uploaded).verifiedSha256, hash)
        let saved = try XCTUnwrap(engine.listReceivedFiles().first)
        XCTAssertTrue(try Data(contentsOf: saved).isEmpty)

        let outgoing = try engine.createOutgoingOffer(fileURL: saved, displayName: "empty.bin", mimeType: nil)
        XCTAssertEqual(outgoing.sha256, hash)
        XCTAssertEqual(call("POST", "offers/\(outgoing.id)/accept", token: token).statusCode, 200)
        let downloaded = call("GET", "transfers/\(outgoing.id)/chunk", token: token)
        XCTAssertEqual(downloaded.statusCode, 200)
        XCTAssertTrue(downloaded.body.isEmpty)
        XCTAssertEqual(downloaded.headers["X-Transfer-Offset"], "0")
        XCTAssertEqual(downloaded.headers["X-Transfer-Total-Size"], "0")
        XCTAssertEqual(downloaded.headers["X-Transfer-Next-Offset"], "0")
        XCTAssertEqual(downloaded.headers["X-Transfer-Chunk-Sha256"], hash)
        XCTAssertEqual(downloaded.headers["X-Transfer-File-Sha256"], hash)
        XCTAssertEqual(downloaded.headers["X-Transfer-Complete"], "true")
        XCTAssertEqual(call("POST", "transfers/\(outgoing.id)/complete", token: token,
                            json: ["receivedBytes": 0, "verifiedSha256": hash]).statusCode, 200)
    }

    func testStoppingSessionCancelsActiveTransfersAndCleansStaging() throws {
        let token = try pairByPIN()
        let data = Data([0, 1])
        let hash = WiFiDropCrypto.sha256Hex(of: data)
        let offer = offerBody("partial", size: data.count, hash: hash)
        XCTAssertEqual(call("POST", "transfers/offer", token: token, json: offer).statusCode, 202)
        engine.approveIncomingTransfer("partial")
        XCTAssertEqual(put("transfers/partial", token, offset: 0, size: 2, hash: hash, body: Data([0])).statusCode, 200)
        let source = root.appendingPathComponent("source")
        try data.write(to: source)
        _ = try engine.createOutgoingOffer(fileURL: source, displayName: "staged.bin", mimeType: nil)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: staging.path).count, 2)
        engine.stopSession()
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: staging.path).isEmpty)
        XCTAssertEqual(engine.snapshot().transfers.map(\.status), [.cancelled, .cancelled])
        XCTAssertNil(engine.snapshot().pin)
    }

    func testLifecycleLogsContainOnlySanitizedMetadata() throws {
        var logs: [String] = []
        engine.stopSession()
        engine = WiFiFileTransferEngine(destinationDirectory: destination, stagingDirectory: staging,
                                        deviceName: "iPhone", onLog: { logs.append($0) })
        engine.startSession()
        let token = try pairByPIN()
        let source = root.appendingPathComponent("source")
        let contents = "private file contents"
        let data = Data(contents.utf8)
        try data.write(to: source)
        let offer = try engine.createOutgoingOffer(fileURL: source, displayName: "/private/root/photo.jpg", mimeType: nil)
        XCTAssertEqual(call("POST", "offers/\(offer.id)/accept", token: token).statusCode, 200)
        XCTAssertEqual(call("GET", "transfers/\(offer.id)/chunk", token: token).body, data)
        XCTAssertEqual(call("POST", "transfers/\(offer.id)/complete", token: token,
                            json: ["receivedBytes": data.count, "verifiedSha256": offer.sha256]).statusCode, 200)
        XCTAssertEqual(logs.count, 4)
        XCTAssertTrue(logs.allSatisfy { $0.contains("phone_to_watch photo.jpg \(data.count) B") })
        XCTAssertTrue(logs.last?.contains("completed SHA-256=verified") == true)
        for secret in [contents, source.path, "/private/root", token, offer.sha256] {
            XCTAssertFalse(logs.contains { $0.contains(secret) })
        }
    }

    private func assertInvalid(_ input: Data, status: String, file: StaticString = #filePath, line: UInt = #line) {
        guard case let .invalid(actual, _) = WiFiDropHTTPParser.parse(input) else {
            return XCTFail("Expected an invalid request", file: file, line: line)
        }
        XCTAssertTrue(actual.hasPrefix(status + " "), file: file, line: line)
    }

    private func pairByPIN() throws -> String {
        let pin = try XCTUnwrap(engine.snapshot().pin)
        XCTAssertEqual(pin.utf8.count, 4)
        XCTAssertTrue(pin.utf8.allSatisfy { (48...57).contains($0) })
        let response = call("POST", "pair/request", json: ["deviceName": "Watch", "pin": pin])
        XCTAssertEqual(response.statusCode, 200)
        let pair = try object(response)
        XCTAssertEqual(pair["status"] as? String, "approved")
        XCTAssertEqual(pair["deviceName"] as? String, "iPhone")
        let token = try XCTUnwrap(pair["token"] as? String)
        XCTAssertEqual(token.utf8.count, 32)
        XCTAssertTrue(token.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) })
        let id = try XCTUnwrap(pair["pairId"] as? String)
        XCTAssertEqual(try object(call("GET", "pair/\(id)"))["token"] as? String, token)
        return token
    }

    private func call(_ method: String, _ route: String, token: String? = nil, json: [String: Any]? = nil,
                      query: [String: String] = [:], headers: [String: String] = [:], body: Data = Data(),
                      remoteAddress: String? = nil, chunkSizeOverride: Int? = nil) -> WiFiDropHTTPResponse {
        var headers = headers
        if let token { headers["AuThOrIzAtIoN"] = "Bearer \(token)" }
        var requestBody = body
        if let json {
            do {
                requestBody = try JSONSerialization.data(withJSONObject: json)
            } catch {
                XCTFail("Could not encode the test request: \(error)")
                return WiFiDropHTTPResponse(statusCode: 500)
            }
        }
        return engine.handleRequest(WiFiDropHTTPRequest(method: method, path: "/api/v1/" + route,
            queryItems: query.map { URLQueryItem(name: $0.key, value: $0.value) }, headers: headers,
            body: requestBody, remoteAddress: remoteAddress), chunkSizeOverride: chunkSizeOverride)
    }

    private func offerBody(_ id: String, fileName: String = "file.bin", size: Int, hash: String) -> [String: Any] {
        ["transferId": id, "fileName": fileName, "totalSize": size, "sha256": hash]
    }

    private func put(_ route: String, _ token: String, offset: Int, size: Int, hash: String, body: Data,
                     chunkHash: String? = nil) -> WiFiDropHTTPResponse {
        call("PUT", route + "/chunk", token: token, headers: [
            "X-Transfer-Offset": String(offset), "X-Transfer-Total-Size": String(size),
            "X-Transfer-File-Sha256": hash.uppercased(),
            "X-Transfer-Chunk-Sha256": (chunkHash ?? WiFiDropCrypto.sha256Hex(of: body)).uppercased()
        ], body: body)
    }

    private func object(_ response: WiFiDropHTTPResponse) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: response.body) as? [String: Any])
    }

    private func ack(_ response: WiFiDropHTTPResponse) throws -> WiFiDropChunkAck {
        try JSONDecoder().decode(WiFiDropChunkAck.self, from: response.body)
    }
}
