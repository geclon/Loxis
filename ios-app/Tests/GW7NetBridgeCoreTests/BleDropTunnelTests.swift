import Foundation
import XCTest
@testable import WearProxy

private final class MockLoopbackWriter: WearSysProxyLoopbackWriter, @unchecked Sendable {
    private let lock = NSLock()
    private let reader = LDropBleFrameReader()
    private var frames: [LDropBleFrame] = []
    private var pausesAfterWrite = false
    private var didClose = false

    func write(_ data: Data) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        do { frames.append(contentsOf: try reader.feed(data)) }
        catch { XCTFail("Unexpected invalid test frame: \(error)") }
        return !pausesAfterWrite
    }

    func close() {
        lock.lock()
        didClose = true
        lock.unlock()
    }

    func setPaused(_ value: Bool) {
        lock.lock()
        pausesAfterWrite = value
        lock.unlock()
    }

    var isClosed: Bool {
        lock.lock()
        defer { lock.unlock() }
        return didClose
    }

    func popFrame() -> LDropBleFrame? {
        lock.lock()
        defer { lock.unlock() }
        return frames.isEmpty ? nil : frames.removeFirst()
    }

    func nextFrame() async throws -> LDropBleFrame {
        for _ in 0..<400 {
            if let frame = popFrame() { return frame }
            try await Task.sleep(nanoseconds: 5_000_000)
        }
        return try XCTUnwrap(popFrame(), "Timed out waiting for an L Drop frame")
    }
}

final class BleDropTunnelTests: XCTestCase {
    private let chunkSize = 32_768

    func testHelloAckPeerTimeoutRequiresAnAcceptedHelloAndNoPostHelloBytes() throws {
        var delivery = BleDropTunnelServer.HelloAckDelivery()
        XCTAssertNil(delivery.peerTimeout(at: 17.9))

        delivery.acceptedHelloUptime = 10
        XCTAssertNil(delivery.peerTimeout(at: 12))
        XCTAssertEqual(delivery.peerTimeout(at: 16), 6)
        XCTAssertEqual(try XCTUnwrap(delivery.peerTimeout(at: 17.9)), 7.9, accuracy: 0.000_001)

        delivery.receivedPostHelloBytes = true
        XCTAssertNil(delivery.peerTimeout(at: 17.9))
    }

    func testTokenAuthenticatesWithoutPINAndRejectsUnknownToken() async throws {
        let (engine, _) = try makeEngine()
        let token = try XCTUnwrap(engine.startBleSessionIfNeeded())
        XCTAssertNil(engine.snapshot().pin)
        let tunnel = makeTunnel(engine)
        defer { tunnel.disconnectActiveTunnel() }

        let badWriter = MockLoopbackWriter()
        let badConnection = try XCTUnwrap(tunnel.handleLoopbackConnect(streamId: 2, writer: badWriter))
        try hello("invalid_token", through: badConnection)
        let rejected = try await badWriter.nextFrame()
        XCTAssertEqual(rejected.type, .helloAck)
        XCTAssertEqual((try JSONSerialization.jsonObject(with: rejected.payload) as? [String: Bool])?["ok"], false)
        let badPeer = await tunnel.waitForConnectedPeer(timeoutSeconds: 0)
        XCTAssertNil(badPeer)
        for _ in 0..<100 where !badWriter.isClosed {
            try await Task.sleep(nanoseconds: 20_000_000)
        }
        XCTAssertTrue(badWriter.isClosed)

        let (_, writer) = try await connect(tunnel, token: token)
        XCTAssertFalse(writer.isClosed)
        let peer = await tunnel.waitForConnectedPeer(timeoutSeconds: 0)
        XCTAssertEqual(peer?.deviceName, "Watch")
        XCTAssertEqual(peer?.hasAllFilesAccess, false)
        XCTAssertEqual(peer?.hasMediaAccess, true)
        XCTAssertEqual(peer?.chunkSize, chunkSize)
    }

    func testDirectTunnelRequiresFreshGrantInAdditionToTokenAndRejectsExpired() async throws {
        let (engine, _) = try makeEngine()
        let token = try XCTUnwrap(engine.startBleSessionIfNeeded())
        let tunnel = makeTunnel(engine)
        defer { tunnel.disconnectActiveTunnel() }
        let grant = UUID().uuidString
        for (supplied, expiry, expected) in [
            (nil as String?, ProcessInfo.processInfo.systemUptime + 20, false),
            ("wrong", ProcessInfo.processInfo.systemUptime + 20, false),
            (grant, ProcessInfo.processInfo.systemUptime + 20, true)
        ] {
            let writer = MockLoopbackWriter()
            let connection = try XCTUnwrap(tunnel.handleDirectConnect(writer: writer,
                expectedToken: token, expectedGrant: grant, expiry: expiry, isRouteCurrent: { true }))
            try hello(token, through: connection, grant: supplied)
            let response = try await writer.nextFrame()
            let metadata = try XCTUnwrap(JSONSerialization.jsonObject(with: response.payload) as? [String: Any])
            XCTAssertEqual(metadata["ok"] as? Bool, expected)
            if expected {
                let directPeer = await tunnel.waitForConnectedPeer(timeoutSeconds: 0, requiredDirect: true)
                let legacyPeer = await tunnel.waitForConnectedPeer(timeoutSeconds: 0, requiredDirect: false)
                XCTAssertNotNil(directPeer)
                XCTAssertNil(legacyPeer)
            }
            connection.onClose()
        }
    }

    func testExpiredOrRevokedDirectGrantDoesNotAdmitConnection() async throws {
        let (engine, _) = try makeEngine()
        let token = try XCTUnwrap(engine.startBleSessionIfNeeded())
        let tunnel = makeTunnel(engine)
        for (expiry, current) in [(ProcessInfo.processInfo.systemUptime - 1, true),
                                  (ProcessInfo.processInfo.systemUptime + 20, false)] {
            let writer = MockLoopbackWriter()
            let grant = UUID().uuidString
            let connection = try XCTUnwrap(tunnel.handleDirectConnect(writer: writer,
                expectedToken: token, expectedGrant: grant, expiry: expiry, isRouteCurrent: { current }))
            try hello(token, through: connection, grant: grant)
            for _ in 0..<100 where !writer.isClosed { try await Task.sleep(nanoseconds: 5_000_000) }
            XCTAssertTrue(writer.isClosed)
            XCTAssertNil(writer.popFrame())
            let peer = await tunnel.waitForConnectedPeer(timeoutSeconds: 0)
            XCTAssertNil(peer)
        }
    }

    func testBidirectionalFileTransferWithVerifiedSHA256AndChunkLimits() async throws {
        let (engine, root) = try makeEngine()
        let token = try XCTUnwrap(engine.startBleSessionIfNeeded())
        let tunnel = makeTunnel(engine)
        let (connection, writer) = try await connect(tunnel, token: token)
        defer { tunnel.disconnectActiveTunnel() }
        let file = Data(repeating: 0xa2, count: chunkSize) + Data([13, 10, 255])
        let hash = WiFiDropCrypto.sha256Hex(of: file)
        let offer = try JSONSerialization.data(withJSONObject: [
            "transferId": "watch_upload", "fileName": "incoming.bin", "totalSize": file.count, "sha256": hash
        ])
        let accepted = try await watchRequest(connection, writer, id: 2, token: token, method: "POST",
                                             route: "transfers/offer", body: offer)
        XCTAssertEqual(accepted.statusCode, 200)
        let overflow = try await watchRequest(connection, writer, id: 4, token: token, method: "PUT",
            route: "transfers/watch_upload/chunk", headers: uploadHeaders(file, offset: 0, total: file.count, hash: hash), body: file)
        XCTAssertEqual(overflow.statusCode, 413)
        var offset = 0
        for (index, bytes) in [Data(file.prefix(chunkSize)), Data(file.dropFirst(chunkSize))].enumerated() {
            let response = try await watchRequest(connection, writer, id: Int32(6 + index * 2), token: token, method: "PUT",
                route: "transfers/watch_upload/chunk", headers: uploadHeaders(bytes, offset: offset, total: file.count, hash: hash),
                body: bytes)
            XCTAssertEqual(response.statusCode, 200)
            let ack = try JSONDecoder().decode(WiFiDropChunkAck.self, from: response.body)
            offset += bytes.count
            XCTAssertEqual(ack.nextOffset, UInt64(offset))
            if offset == file.count { XCTAssertEqual(ack.verifiedSha256, hash) }
        }
        let saved = try XCTUnwrap(engine.listReceivedFiles().first)
        XCTAssertEqual(try Data(contentsOf: saved), file)

        let source = root.appendingPathComponent("outgoing.bin")
        try file.write(to: source)
        let client = makeClient(tunnel, token: token)
        let upload = Task {
            try await client.uploadFileResumable(fileURL: source, dirPath: "@loxisdrop",
                                                 fileName: "outgoing.bin", transferId: "phone_upload")
        }
        defer { upload.cancel() }
        let (initial, initRequest) = try await phoneRequest(writer, id: 1)
        XCTAssertEqual(initRequest.path, "/api/v1/fs/upload/init")
        XCTAssertEqual(initRequest.headers["authorization"], "Bearer \(token)")
        let meta = try XCTUnwrap(JSONSerialization.jsonObject(with: initRequest.body) as? [String: Any])
        XCTAssertEqual(meta["dirPath"] as? String, "@loxisdrop")
        XCTAssertEqual(meta["sha256"] as? String, hash)
        try reply(to: initial, through: connection, json: [
            "transferId": "phone_upload", "nextOffset": 0, "totalSize": file.count,
            "isComplete": false, "chunkSize": 2 * chunkSize
        ])
        var received = Data()
        for (index, expectedLength) in [chunkSize, 3].enumerated() {
            let (frame, request) = try await phoneRequest(writer, id: Int32(3 + index * 2))
            XCTAssertEqual(request.path, "/api/v1/fs/upload/chunk")
            XCTAssertEqual(request.queryItems, [URLQueryItem(name: "transferId", value: "phone_upload")])
            XCTAssertEqual(request.body.count, expectedLength)
            XCTAssertEqual(request.headers["x-transfer-offset"], String(received.count))
            XCTAssertEqual(request.headers["x-transfer-chunk-sha256"], WiFiDropCrypto.sha256Hex(of: request.body))
            received.append(request.body)
            var ack: [String: Any] = [
                "nextOffset": received.count, "totalSize": file.count, "isComplete": received.count == file.count
            ]
            if received.count == file.count { ack["verifiedSha256"] = WiFiDropCrypto.sha256Hex(of: received) }
            try reply(to: frame, through: connection, json: ack)
        }
        try await upload.value
        XCTAssertEqual(received, file)
    }

    func testContactAndReminderDeltasUse32KiBChunksOverBluetooth() async throws {
        let (engine, _) = try makeEngine()
        let token = try XCTUnwrap(engine.startBleSessionIfNeeded())
        let tunnel = makeTunnel(engine)
        let (connection, writer) = try await connect(tunnel, token: token)
        defer { tunnel.disconnectActiveTunnel() }
        let client = makeClient(tunnel, token: token)
        let data = Data(repeating: 0x30, count: chunkSize + 13)
        let hash = WiFiDropCrypto.sha256Hex(of: data)
        for (index, route) in ["contacts", "reminders"].enumerated() {
            let upload = Task {
                if route == "contacts" {
                    return try await client.uploadContactDelta(data, batchId: route).verifiedSha256
                }
                return try await client.uploadReminderDelta(data, batchId: route).verifiedSha256
            }
            defer { upload.cancel() }
            var bytes = Data()
            for (chunk, length) in [chunkSize, 13].enumerated() {
                let (frame, request) = try await phoneRequest(writer, id: Int32(1 + index * 4 + chunk * 2))
                XCTAssertEqual(request.path, "/api/v1/\(route)/delta/chunk")
                XCTAssertEqual(request.headers["x-loxis-offset"], String(bytes.count))
                XCTAssertEqual(request.body.count, length)
                XCTAssertEqual(request.headers["x-loxis-sha256"], hash)
                XCTAssertEqual(request.headers["x-loxis-chunk-sha256"], WiFiDropCrypto.sha256Hex(of: request.body))
                bytes.append(request.body)
                if chunk == 0 {
                    try reply(to: frame, through: connection, json: [
                        "nextOffset": bytes.count, "totalSize": data.count, "isComplete": false
                    ])
                } else {
                    try reply(to: frame, through: connection, json: [
                        "status": "ok", "batchId": route, "appliedUpserts": 1, "appliedDeletions": 0,
                        "verifiedSha256": WiFiDropCrypto.sha256Hex(of: bytes), "syncBackend": "test"
                    ])
                }
            }
            let verified = try await upload.value
            XCTAssertEqual(verified, hash)
            XCTAssertEqual(bytes, data)
        }
    }

    func testOfferAndInfoPollingDoNotReportTransferActivity() {
        XCTAssertFalse(BleDropTunnelServer.isTransferTraffic(method: "GET", path: "/api/v1/offers"))
        XCTAssertFalse(BleDropTunnelServer.isTransferTraffic(method: "GET", path: "/api/v1/watch/info?revision=1"))
        XCTAssertTrue(BleDropTunnelServer.isTransferTraffic(method: "PUT", path: "/api/v1/fs/upload/chunk"))
        XCTAssertTrue(BleDropTunnelServer.isTransferTraffic(method: "GET", path: "/api/v1/fs/download"))
    }

    func testBackpressureCancellationAndCloseOfPendingRequest() async throws {
        let (engine, _) = try makeEngine()
        let token = try XCTUnwrap(engine.startBleSessionIfNeeded())
        let tunnel = makeTunnel(engine)
        let writer = MockLoopbackWriter()
        writer.setPaused(true)
        let (connection, _) = try await connect(tunnel, token: token, writer: writer)
        defer { tunnel.disconnectActiveTunnel() }

        // While HELLO_ACK is backpressured, a PONG and then the phone request must wait.
        connection.onData(try LDropBleFraming.encodeFrame(type: .ping, requestId: 10))
        let request = Task {
            try await tunnel.sendRequest(method: "PUT", target: "/api/v1/fs/upload/chunk", headers: [:],
                                         body: Data(repeating: 7, count: chunkSize))
        }
        defer { request.cancel() }
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertNil(writer.popFrame())
        writer.setPaused(false)
        connection.onWritable()
        let pong = try await writer.nextFrame()
        XCTAssertEqual(pong.type, .pong)
        XCTAssertEqual(pong.requestId, 10)
        let (frame, _) = try await phoneRequest(writer, id: 1)
        request.cancel()
        let cancellation = try await writer.nextFrame()
        XCTAssertEqual(cancellation.type, .cancel)
        XCTAssertEqual(cancellation.requestId, frame.requestId)
        do {
            _ = try await request.value
            XCTFail("A cancelled request succeeded")
        } catch is CancellationError {}

        let pending = Task {
            try await tunnel.sendRequest(method: "GET", target: "/api/v1/fs/containers", headers: [:], body: Data())
        }
        defer { pending.cancel() }
        _ = try await phoneRequest(writer, id: 3)
        connection.onClose()
        do {
            _ = try await pending.value
            XCTFail("A request survived tunnel close")
        } catch BleDropTunnelServer.TunnelError.disconnected {}
    }

    private func makeEngine() throws -> (WiFiFileTransferEngine, URL) {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        let engine = WiFiFileTransferEngine(destinationDirectory: root.appendingPathComponent("LoxisDrop"),
            stagingDirectory: root.appendingPathComponent("staging"), deviceName: "Phone", autoAcceptTransfers: true)
        addTeardownBlock {
            engine.stopSession()
            try FileManager.default.removeItem(at: root)
        }
        return (engine, root)
    }

    private func makeTunnel(_ engine: WiFiFileTransferEngine) -> BleDropTunnelServer {
        BleDropTunnelServer(validateToken: { engine.validateBleSessionToken($0) }, deviceName: "Phone",
                            onRequest: { engine.handleRequest($0, chunkSizeOverride: 32_768) })
    }

    private func makeClient(_ tunnel: BleDropTunnelServer, token: String) -> WatchFileManagerClient {
        WatchFileManagerClient(baseURL: LDropBleConstants.bleBaseURL, token: token,
                               transport: BleWatchHttpTransport(tunnel: tunnel), maxChunkSize: chunkSize)
    }

    private func hello(_ token: String, through connection: WearSysProxyLoopbackCallbacks, grant: String? = nil) throws {
        var metadata: [String: Any] = [
            "token": token, "deviceName": "Watch", "hasAllFilesAccess": false, "hasMediaAccess": true, "chunkSize": chunkSize
        ]
        if let grant { metadata["directGrant"] = grant }
        let payload = try JSONSerialization.data(withJSONObject: metadata)
        let frame = try LDropBleFraming.encodeFrame(type: .hello, requestId: 0, payload: payload)
        connection.onData(frame.prefix(11))
        connection.onData(frame.dropFirst(11))
    }

    private func connect(_ tunnel: BleDropTunnelServer, token: String, writer: MockLoopbackWriter = MockLoopbackWriter())
        async throws -> (WearSysProxyLoopbackCallbacks, MockLoopbackWriter) {
        let connection = try XCTUnwrap(tunnel.handleLoopbackConnect(streamId: 4, writer: writer))
        try hello(token, through: connection)
        let ack = try await writer.nextFrame()
        XCTAssertEqual(ack.type, .helloAck)
        XCTAssertEqual(ack.requestId, 0)
        let metadata = try XCTUnwrap(JSONSerialization.jsonObject(with: ack.payload) as? [String: Any])
        XCTAssertEqual(metadata["ok"] as? Bool, true)
        XCTAssertEqual(metadata["deviceName"] as? String, "Phone")
        XCTAssertEqual(metadata["chunkSize"] as? Int, chunkSize)
        return (connection, writer)
    }

    private func watchRequest(_ connection: WearSysProxyLoopbackCallbacks, _ writer: MockLoopbackWriter, id: Int32,
                              token: String, method: String, route: String, headers: [String: String] = [:],
                              body: Data = Data()) async throws -> WiFiDropHTTPResponse {
        let payload = try LDropBleFraming.encodeHttpRequest(method: method, target: "/api/v1/" + route,
            headers: headers.merging(["Authorization": "Bearer \(token)"]) { _, token in token }, body: body)
        connection.onData(try LDropBleFraming.encodeFrame(type: .httpRequest, requestId: id, payload: payload))
        let frame = try await writer.nextFrame()
        XCTAssertEqual(frame.type, .httpResponse)
        XCTAssertEqual(frame.requestId, id)
        return try LDropBleFraming.decodeHttpResponse(frame.payload)
    }

    private func phoneRequest(_ writer: MockLoopbackWriter, id: Int32) async throws -> (LDropBleFrame, WiFiDropHTTPRequest) {
        let frame = try await writer.nextFrame()
        XCTAssertEqual(frame.type, .httpRequest)
        XCTAssertEqual(frame.requestId, id)
        return (frame, try LDropBleFraming.decodeHttpRequest(frame.payload))
    }

    private func reply(to frame: LDropBleFrame, through connection: WearSysProxyLoopbackCallbacks,
                       json: [String: Any]) throws {
        let response = try LDropBleFraming.encodeHttpResponse(statusCode: 200, headers: ["Content-Type": "application/json"],
                                                             body: JSONSerialization.data(withJSONObject: json))
        connection.onData(try LDropBleFraming.encodeFrame(type: .httpResponse, requestId: frame.requestId, payload: response))
    }

    private func uploadHeaders(_ bytes: Data, offset: Int, total: Int, hash: String) -> [String: String] {
        [
            "X-Transfer-Offset": String(offset), "X-Transfer-Total-Size": String(total),
            "X-Transfer-File-Sha256": hash, "X-Transfer-Chunk-Sha256": WiFiDropCrypto.sha256Hex(of: bytes)
        ]
    }
}
