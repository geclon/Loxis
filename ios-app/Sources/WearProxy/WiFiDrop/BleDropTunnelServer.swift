import Foundation

public protocol WearSysProxyLoopbackWriter: AnyObject, Sendable {
    /// Accepts the entire buffer. False means it was buffered and the caller must wait for onWritable.
    func write(_ data: Data) -> Bool
    func close()
    func reportHelloAckPeerTimeout(after elapsed: TimeInterval)
}

public extension WearSysProxyLoopbackWriter {
    func reportHelloAckPeerTimeout(after elapsed: TimeInterval) {}
}

public struct WearSysProxyLoopbackCallbacks {
    public let onData: (Data) -> Void
    public let onClose: () -> Void
    public let onWritable: () -> Void
    /// Overrides onClose when the Watch sends a SysProxy CLOSE for this stream.
    public let onPeerClose: (() -> Void)?

    public init(onData: @escaping (Data) -> Void, onClose: @escaping () -> Void,
                onWritable: @escaping () -> Void, onPeerClose: (() -> Void)? = nil) {
        self.onData = onData
        self.onClose = onClose
        self.onWritable = onWritable
        self.onPeerClose = onPeerClose
    }
}

public protocol WearSysProxyLoopbackHandler: AnyObject {
    func handleLoopbackConnect(streamId: UInt32, writer: any WearSysProxyLoopbackWriter) -> WearSysProxyLoopbackCallbacks?
}

public struct BleWatchPeer: Equatable, Sendable {
    public let deviceName: String
    public let hasAllFilesAccess: Bool
    public let hasMediaAccess: Bool
    public let chunkSize: Int
}

public final class BleDropTunnelServer: WearSysProxyLoopbackHandler, @unchecked Sendable {
    public enum TunnelError: LocalizedError {
        case disconnected, invalidMessage, overloaded, timedOut

        public var errorDescription: String? {
            switch self {
            case .disconnected: return LoxisL10n.tr("ble.drop.disconnected")
            case .invalidMessage: return LoxisL10n.tr("ble.drop.invalid_message")
            case .overloaded: return LoxisL10n.tr("ble.drop.busy")
            case .timedOut: return LoxisL10n.tr("ble.drop.timeout")
            }
        }
    }

    private struct Hello: Decodable {
        let token: String
        let deviceName: String
        let hasAllFilesAccess: Bool
        let hasMediaAccess: Bool
        let chunkSize: Int
        let directGrant: String?
    }

    private struct DirectAuthorization {
        let expectedToken: String
        let expectedGrant: String
        let expiry: TimeInterval
        let isRouteCurrent: () -> Bool
    }

    private typealias Reply = CheckedContinuation<(Data, HTTPURLResponse), Error>

    private struct OutboundFrame {
        let type: LDropBleFrameType
        let requestID: Int32
        let data: Data
    }

    struct HelloAckDelivery {
        var acceptedHelloUptime: TimeInterval?
        var receivedPostHelloBytes = false

        func peerTimeout(at closeUptime: TimeInterval) -> TimeInterval? {
            guard let acceptedHelloUptime, !receivedPostHelloBytes else { return nil }
            let elapsed = closeUptime - acceptedHelloUptime
            return elapsed >= 6.0 ? elapsed : nil
        }
    }

    private final class Connection {
        let id: UUID
        let writer: any WearSysProxyLoopbackWriter
        let reader = LDropBleFrameReader()
        let direct: DirectAuthorization?
        var isRouteCurrent: Bool { direct?.isRouteCurrent() ?? true }
        var peer: BleWatchPeer?
        var helloAckDelivery = HelloAckDelivery()
        var rejected = false
        var paused = false
        var outbound: [OutboundFrame] = []
        var queuedBytes = 0
        var nextRequestID: Int32 = 1
        var pending: [Int32: (operation: UUID, reply: Reply, active: Bool)] = [:]
        var inbound: [Int32: Bool] = [:]

        init(id: UUID, writer: any WearSysProxyLoopbackWriter, direct: DirectAuthorization?) {
            self.id = id
            self.writer = writer
            self.direct = direct
        }
    }

    private final class InputBufferBudget: @unchecked Sendable {
        private let lock = NSLock()
        private var queuedBytes = 0
        private var exceeded = false

        enum Reservation { case accepted, overflow, closed }

        func reserve(_ count: Int) -> Reservation {
            lock.lock()
            defer { lock.unlock() }
            guard !exceeded else { return .closed }
            guard count <= BleDropTunnelServer.maxQueuedBytes - queuedBytes else {
                exceeded = true
                return .overflow
            }
            queuedBytes += count
            return .accepted
        }

        func release(_ count: Int) {
            lock.lock()
            queuedBytes -= count
            lock.unlock()
        }
    }

    private final class Cancellation: @unchecked Sendable {
        private let lock = NSLock()
        private var cancelled = false

        var isCancelled: Bool {
            lock.lock()
            defer { lock.unlock() }
            return cancelled
        }

        func cancel() {
            lock.lock()
            cancelled = true
            lock.unlock()
        }
    }

    private let queue = DispatchQueue(label: "com.loxis.app.ldrop.tunnel")
    private let workers = DispatchQueue(label: "com.loxis.app.ldrop.requests", qos: .userInitiated, attributes: .concurrent)
    private let validateToken: @Sendable (String) -> Bool
    private let deviceName: String
    private let onRequest: @Sendable (WiFiDropHTTPRequest) -> WiFiDropHTTPResponse
    private let onPeerConnected: (@Sendable (BleWatchPeer) -> Void)?
    private let onPeerDisconnected: (@Sendable () -> Void)?
    private let onActivity: (@Sendable () -> Void)?
    private let onLog: (@Sendable (String) -> Void)?
    private var connection: Connection?
    private static let maxPendingRequests = 16
    private static let maxQueuedBytes = 2 * 1024 * 1024

    public init(validateToken: @escaping @Sendable (String) -> Bool, deviceName: String,
                onRequest: @escaping @Sendable (WiFiDropHTTPRequest) -> WiFiDropHTTPResponse,
                onPeerConnected: (@Sendable (BleWatchPeer) -> Void)? = nil,
                onPeerDisconnected: (@Sendable () -> Void)? = nil,
                onActivity: (@Sendable () -> Void)? = nil,
                onLog: (@Sendable (String) -> Void)? = nil) {
        self.validateToken = validateToken
        self.deviceName = deviceName
        self.onRequest = onRequest
        self.onPeerConnected = onPeerConnected
        self.onPeerDisconnected = onPeerDisconnected
        self.onActivity = onActivity
        self.onLog = onLog
    }

    public func handleLoopbackConnect(streamId: UInt32, writer: any WearSysProxyLoopbackWriter)
        -> WearSysProxyLoopbackCallbacks? {
        connect(writer: writer, direct: nil)
    }

    func handleDirectConnect(writer: any WearSysProxyLoopbackWriter, expectedToken: String,
                             expectedGrant: String, expiry: TimeInterval,
                             isRouteCurrent: @escaping () -> Bool) -> WearSysProxyLoopbackCallbacks? {
        connect(writer: writer, direct: DirectAuthorization(expectedToken: expectedToken, expectedGrant: expectedGrant,
                    expiry: expiry, isRouteCurrent: isRouteCurrent))
    }

    private func connect(writer: any WearSysProxyLoopbackWriter, direct: DirectAuthorization?)
        -> WearSysProxyLoopbackCallbacks? {
        let id = UUID()
        let budget = InputBufferBudget()
        queue.async {
            if let direct {
                guard direct.expiry > ProcessInfo.processInfo.systemUptime, direct.isRouteCurrent() else {
                    writer.close()
                    return
                }
                // A routed, one-use direct grant takes precedence over a stale
                // legacy TCP connection while opening a new local file session.
                if let old = self.connection, old.direct == nil { self.finish(old, closeWriter: true) }
            }
            guard self.connection == nil else {
                writer.close()
                return
            }
            self.connection = Connection(id: id, writer: writer, direct: direct)
            self.queue.asyncAfter(deadline: .now() + 12) { [weak self] in
                guard let self, let connection = self.connection, connection.id == id,
                      connection.peer == nil else { return }
                self.finish(connection, closeWriter: true)
            }
        }
        return WearSysProxyLoopbackCallbacks(onData: { [weak self] data in
            guard !data.isEmpty else { return }
            switch budget.reserve(data.count) {
            case .accepted: self?.receive(data, connectionID: id, budget: budget)
            case .overflow: writer.close()
            case .closed: break
            }
        }, onClose: { [weak self] in
            self?.closed(connectionID: id)
        }, onWritable: { [weak self] in
            self?.resume(connectionID: id)
        }, onPeerClose: { [weak self] in
            self?.closed(connectionID: id, peerCloseUptime: ProcessInfo.processInfo.systemUptime)
        })
    }

    public func waitForConnectedPeer(timeoutSeconds: TimeInterval, requiredDirect: Bool? = nil) async -> BleWatchPeer? {
        let deadline = ProcessInfo.processInfo.systemUptime + max(0, timeoutSeconds)
        while !Task.isCancelled {
            let peer: BleWatchPeer? = await withCheckedContinuation { continuation in
                queue.async {
                    guard let connection = self.connection, connection.isRouteCurrent,
                          requiredDirect == nil || requiredDirect == (connection.direct != nil) else {
                        continuation.resume(returning: nil); return
                    }
                    continuation.resume(returning: connection.peer)
                }
            }
            if let peer { return Task.isCancelled ? nil : peer }
            let remaining = deadline - ProcessInfo.processInfo.systemUptime
            guard remaining > 0 else { break }
            try? await Task.sleep(nanoseconds: UInt64(min(remaining, 0.1) * 1_000_000_000))
        }
        return nil
    }

    public func disconnectActiveTunnel() {
        queue.async {
            if let connection = self.connection { self.finish(connection, closeWriter: true) }
        }
    }

    public func sendRequest(method: String, target: String, headers: [String: String], body: Data, timeout: TimeInterval = 60) async throws
        -> (Data, HTTPURLResponse) {
        try Task.checkCancellation()
        let payload = try LDropBleFraming.encodeHttpRequest(method: method, target: target, headers: headers, body: body)
        let operation = UUID()
        let cancellation = Cancellation()
        let active = Self.isTransferTraffic(method: method, path: target)
        let response: (Data, HTTPURLResponse) = try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { reply in
                queue.async {
                    guard !cancellation.isCancelled else { reply.resume(throwing: CancellationError()); return }
                    guard let connection = self.connection, connection.peer != nil, connection.isRouteCurrent else {
                        reply.resume(throwing: TunnelError.disconnected)
                        return
                    }
                    guard connection.pending.count < Self.maxPendingRequests else {
                        reply.resume(throwing: TunnelError.overloaded)
                        return
                    }
                    let id = connection.nextRequestID
                    connection.nextRequestID = id &+ 2
                    connection.pending[id] = (operation, reply, active)
                    if active { self.onActivity?() }
                    self.send(.httpRequest, id: id, payload: payload, on: connection)
                    self.queue.asyncAfter(deadline: .now() + timeout) { [weak self] in
                        self?.cancelRequest(operation, failure: TunnelError.timedOut)
                    }
                }
            }
        } onCancel: {
            cancellation.cancel()
            self.queue.async { self.cancelRequest(operation, failure: CancellationError()) }
        }
        try Task.checkCancellation()
        return response
    }

    private func cancelRequest(_ operation: UUID, failure: Error) {
        guard let connection, let id = connection.pending.first(where: { $0.value.operation == operation })?.key,
              let pending = connection.pending.removeValue(forKey: id) else { return }
        if let index = connection.outbound.firstIndex(where: { $0.type == .httpRequest && $0.requestID == id }) {
            connection.queuedBytes -= connection.outbound.remove(at: index).data.count
        }
        send(.cancel, id: id, on: connection)
        pending.reply.resume(throwing: failure)
    }

    private func receive(_ data: Data, connectionID: UUID, budget: InputBufferBudget) {
        queue.async {
            defer { budget.release(data.count) }
            guard let connection = self.connection, connection.id == connectionID, !connection.rejected else { return }
            do {
                let hadAcceptedHello = connection.peer != nil
                let frames = try connection.reader.feed(data)
                for frame in frames {
                    guard self.connection === connection, !connection.rejected else { break }
                    guard connection.isRouteCurrent else { throw TunnelError.disconnected }
                    try self.handle(frame, on: connection)
                }
                // A single TCP payload can contain HELLO and bytes from the next frame.
                let receivedBytesAfterHello = frames.count > 1 || connection.reader.hasPartialFrame
                if hadAcceptedHello || (connection.peer != nil && receivedBytesAfterHello) {
                    connection.helloAckDelivery.receivedPostHelloBytes = true
                }
            } catch {
                self.onLog?("L Drop BLE protocol error")
                self.finish(connection, closeWriter: true)
            }
        }
    }

    private func handle(_ frame: LDropBleFrame, on connection: Connection) throws {
        guard connection.peer != nil else {
            guard frame.type == .hello, frame.requestId == 0 else { throw TunnelError.invalidMessage }
            try handleHello(frame.payload, on: connection)
            return
        }
        let id = frame.requestId
        switch frame.type {
        case .httpRequest:
            guard id != 0, id & 1 == 0, connection.inbound[id] == nil else { throw TunnelError.invalidMessage }
            let request = try LDropBleFraming.decodeHttpRequest(frame.payload)
            guard connection.inbound.count < Self.maxPendingRequests else {
                sendResponse(.error(503, "tunnel_busy"), id: id, on: connection)
                return
            }
            let active = Self.isTransferTraffic(method: request.method, path: request.path)
            if active { onActivity?() }
            connection.inbound[id] = true
            let connectionID = connection.id
            workers.async {
                let shouldRun = self.queue.sync {
                    self.connection?.id == connectionID && self.connection?.inbound[id] == true &&
                        self.connection?.isRouteCurrent == true
                }
                let response = shouldRun ? self.onRequest(request) : nil
                self.queue.async {
                    guard let current = self.connection, current.id == connectionID,
                          current.inbound.removeValue(forKey: id) == true, current.isRouteCurrent, let response else { return }
                    if active { self.onActivity?() }
                    self.sendResponse(response, id: id, on: current)
                }
            }
        case .httpResponse:
            guard id & 1 == 1 else { throw TunnelError.invalidMessage }
            guard let pending = connection.pending[id] else { return }
            let response = try LDropBleFraming.decodeHttpResponse(frame.payload)
            guard let http = HTTPURLResponse(url: LDropBleConstants.bleBaseURL, statusCode: response.statusCode,
                                             httpVersion: "HTTP/1.1", headerFields: response.headers) else {
                throw TunnelError.invalidMessage
            }
            connection.pending.removeValue(forKey: id)
            if pending.active { onActivity?() }
            pending.reply.resume(returning: (response.body, http))
        case .cancel:
            if connection.inbound[id] != nil { connection.inbound[id] = false }
        case .ping:
            send(.pong, id: id, payload: frame.payload, on: connection)
        case .pong:
            break
        case .hello, .helloAck:
            throw TunnelError.invalidMessage
        }
    }

    private func handleHello(_ payload: Data, on connection: Connection) throws {
        guard let hello = try? JSONDecoder().decode(Hello.self, from: payload),
              hello.chunkSize > 0, validateToken(hello.token),
              connection.direct.map({ $0.expectedToken == hello.token &&
                  $0.expectedGrant == hello.directGrant && ProcessInfo.processInfo.systemUptime <= $0.expiry &&
                  $0.isRouteCurrent() }) ?? (hello.directGrant == nil) else {
            connection.rejected = true
            send(.helloAck, id: 0, payload: Data(#"{"ok":false}"#.utf8), on: connection)
            if !connection.paused { closeRejectedPeerAfterReply(connection) }
            return
        }
        let ack = try JSONSerialization.data(withJSONObject: [
            "ok": true, "deviceName": deviceName, "chunkSize": LDropBleConstants.chunkSize
        ])
        send(.helloAck, id: 0, payload: ack, on: connection)
        guard self.connection === connection else { return }
        let peer = BleWatchPeer(deviceName: hello.deviceName, hasAllFilesAccess: hello.hasAllFilesAccess,
                                hasMediaAccess: hello.hasMediaAccess, chunkSize: hello.chunkSize)
        connection.peer = peer
        onPeerConnected?(peer)
    }

    private func closeRejectedPeerAfterReply(_ connection: Connection) {
        // The watch can close as soon as it receives the rejection. Allow a grace period
        // for queued L2CAP data before forcing close, which purges unsent TCP frames.
        let id = connection.id
        queue.asyncAfter(deadline: .now() + 1) { [weak self] in
            guard let self, let current = self.connection, current.id == id else { return }
            self.finish(current, closeWriter: true)
        }
    }

    static func isTransferTraffic(method: String, path: String) -> Bool {
        let route = path.split(separator: "?", maxSplits: 1).first ?? ""
        return method != "GET" || !(route.hasSuffix("/offers") || route.hasSuffix("/info"))
    }

    private func sendResponse(_ response: WiFiDropHTTPResponse, id: Int32, on connection: Connection) {
        do {
            let payload = try LDropBleFraming.encodeHttpResponse(statusCode: response.statusCode,
                                                                headers: response.headers, body: response.body)
            send(.httpResponse, id: id, payload: payload, on: connection)
        } catch {
            let payload = try? LDropBleFraming.encodeHttpResponse(statusCode: 413, headers: [:], body: Data())
            send(.httpResponse, id: id, payload: payload ?? Data(), on: connection)
        }
    }

    private func send(_ type: LDropBleFrameType, id: Int32, payload: Data = Data(), on connection: Connection) {
        guard let data = try? LDropBleFraming.encodeFrame(type: type, requestId: id, payload: payload),
              connection.queuedBytes + data.count <= Self.maxQueuedBytes else {
            onLog?("L Drop BLE send queue limit exceeded")
            finish(connection, closeWriter: true)
            return
        }
        let frame = OutboundFrame(type: type, requestID: id, data: data)
        if type == .cancel {
            // Send as soon as the writer resumes, ahead of unrelated queued requests.
            connection.outbound.insert(frame, at: 0)
        } else {
            connection.outbound.append(frame)
        }
        connection.queuedBytes += data.count
        drain(connection)
    }

    private func drain(_ connection: Connection) {
        guard connection.isRouteCurrent else { finish(connection, closeWriter: true); return }
        while !connection.paused, !connection.outbound.isEmpty {
            let frame = connection.outbound.removeFirst()
            connection.queuedBytes -= frame.data.count
            if frame.type == .helloAck, !connection.rejected {
                connection.helloAckDelivery.acceptedHelloUptime = ProcessInfo.processInfo.systemUptime
            }
            connection.paused = !connection.writer.write(frame.data)
        }
    }

    private func resume(connectionID: UUID) {
        queue.async {
            guard let connection = self.connection, connection.id == connectionID else { return }
            connection.paused = false
            self.drain(connection)
            if connection.rejected, !connection.paused { self.closeRejectedPeerAfterReply(connection) }
        }
    }

    private func closed(connectionID: UUID, peerCloseUptime: TimeInterval? = nil) {
        queue.async {
            guard let connection = self.connection, connection.id == connectionID else { return }
            if let peerCloseUptime, let elapsed = connection.helloAckDelivery.peerTimeout(at: peerCloseUptime) {
                connection.writer.reportHelloAckPeerTimeout(after: elapsed)
            }
            self.finish(connection, closeWriter: false)
        }
    }

    private func finish(_ connection: Connection, closeWriter: Bool) {
        guard self.connection === connection else { return }
        self.connection = nil
        if closeWriter { connection.writer.close() }
        for pending in connection.pending.values { pending.reply.resume(throwing: TunnelError.disconnected) }
        connection.pending.removeAll()
        if connection.peer != nil { onPeerDisconnected?() }
    }
}
