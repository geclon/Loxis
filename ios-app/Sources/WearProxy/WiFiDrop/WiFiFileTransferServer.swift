import Foundation
import Network
import Darwin

public final class WiFiFileTransferServer: @unchecked Sendable {
    private let queue = DispatchQueue(label: "com.loxis.app.wifidrop.server", qos: .utility)
    private let engine: WiFiFileTransferEngine
    private let deviceName: String
    private let preferredPorts: [UInt16]
    private let onSnapshotChange: ((WiFiDropServerSnapshot) -> Void)?
    private let onFilesChange: (([URL]) -> Void)?
    private let onReceivedFile: ((URL) -> Void)?

    // Listener, connection, and publication state are confined to queue.
    private var listener: NWListener?
    private var watchBrowser: NWBrowser?
    private var discoveredWatches: [WiFiDropDiscoveredWatch] = []
    private var connections: [ObjectIdentifier: NWConnection] = [:]
    private var timer: DispatchSourceTimer?
    private var idleDeadline = DispatchTime.now()
    private var starting = false
    private var advertised = false
    private var serverURL: URL?
    private var serverError: String?
    private var lastSnapshot: WiFiDropServerSnapshot?
    private var receivedTransferIDs: Set<String> = []

    public init(destinationDirectory: URL, stagingDirectory: URL, deviceName: String,
                preferredPorts: [UInt16] = WiFiDropProtocol.preferredPorts,
                autoAcceptTransfers: Bool = false,
                onSnapshotChange: ((WiFiDropServerSnapshot) -> Void)? = nil,
                onFilesChange: (([URL]) -> Void)? = nil,
                onReceivedFile: ((URL) -> Void)? = nil, onLog: ((String) -> Void)? = nil) {
        self.deviceName = deviceName
        self.preferredPorts = preferredPorts
        self.onSnapshotChange = onSnapshotChange
        self.onFilesChange = onFilesChange
        self.onReceivedFile = onReceivedFile
        engine = WiFiFileTransferEngine(destinationDirectory: destinationDirectory, stagingDirectory: stagingDirectory,
                                        deviceName: deviceName, autoAcceptTransfers: autoAcceptTransfers, onLog: onLog)
    }

    deinit {
        timer?.cancel()
        listener?.cancel()
        watchBrowser?.cancel()
        for connection in connections.values { connection.cancel() }
        engine.stopSession()
    }

    public func start() { queue.async { self.startListening() } }
    public func stop() { queue.async { self.stopListening() } }
    public var isRunning: Bool { engine.snapshot().isRunning }

    public func ensureBleSessionToken() -> String? {
        queue.sync {
            serverError = nil
            let token = engine.startBleSessionIfNeeded()
            publish()
            return token
        }
    }

    public func validateBleSessionToken(_ token: String) -> Bool {
        engine.validateBleSessionToken(token)
    }

    public func handleBleTunnelRequest(_ request: WiFiDropHTTPRequest) -> WiFiDropHTTPResponse {
        let response = engine.handleRequest(request, chunkSizeOverride: LDropBleConstants.chunkSize)
        queue.async {
            if BleDropTunnelServer.isTransferTraffic(method: request.method, path: request.path) { self.noteActivity() }
            self.publish()
        }
        return response
    }

    public func stopBleSessionIfNoWifiListener() {
        queue.async {
            guard self.listener == nil, !self.starting else { return }
            self.engine.stopSession()
            self.publish()
        }
    }

    var listeningPort: NWEndpoint.Port? {
        get async {
            await withCheckedContinuation { continuation in
                queue.async { continuation.resume(returning: self.isRunning ? self.listener?.port : nil) }
            }
        }
    }

    public func startAndAwaitReady(timeoutSeconds: TimeInterval = 4.0) async
        -> (host: String, port: Int, token: String)? {
        guard !Task.isCancelled else { return nil }
        start()
        let deadline = ProcessInfo.processInfo.systemUptime + max(0, timeoutSeconds)
        while !Task.isCancelled {
            let state: (coordinates: (host: String, port: Int, token: String)?, listening: Bool) =
                await withCheckedContinuation { continuation in
                    queue.async {
                        let coordinates = self.bleCoordinates()
                        continuation.resume(returning: (coordinates, self.listener != nil || self.starting))
                    }
                }
            if let coordinates = state.coordinates { return Task.isCancelled ? nil : coordinates }
            let remaining = deadline - ProcessInfo.processInfo.systemUptime
            guard state.listening, remaining > 0 else { return nil }
            try? await Task.sleep(nanoseconds: UInt64(min(0.1, remaining) * 1_000_000_000))
        }
        return nil
    }

    private func bleCoordinates() -> (host: String, port: Int, token: String)? {
        guard isRunning, !starting else { return nil }
        updateURL()
        if serverURL != lastSnapshot?.currentURL { publish() }
        guard let host = serverURL?.host, let port = serverURL?.port,
              let token = engine.issueBleSessionToken() else { return nil }
        return (host, port, token)
    }

    public var autoAcceptTransfers: Bool {
        get { engine.autoAcceptTransfers }
        set { engine.autoAcceptTransfers = newValue }
    }

    public func toggle() {
        queue.async {
            if self.listener != nil || self.starting {
                self.stopListening()
            } else {
                self.startListening()
            }
        }
    }

    public func createOutgoingOffer(fileURL: URL, displayName: String,
                                    mimeType: String?) throws -> WiFiDropTransferRecord {
        queue.async { self.noteActivity() }
        defer {
            queue.async {
                self.noteActivity()
                self.publish()
            }
        }
        return try engine.createOutgoingOffer(fileURL: fileURL, displayName: displayName, mimeType: mimeType)
    }

    public func approvePairRequest(_ id: String) { perform { $0.approvePairRequest(id) } }
    public func declinePairRequest(_ id: String) { perform { $0.declinePairRequest(id) } }
    public func approveIncomingTransfer(_ id: String) { perform { $0.approveIncomingTransfer(id) } }
    public func declineIncomingTransfer(_ id: String) { perform { $0.declineIncomingTransfer(id) } }
    public func cancelTransfer(_ id: String) { perform { $0.cancelTransfer(id) } }

    public func refreshReceivedFiles() {
        queue.async { self.onFilesChange?(self.engine.listReceivedFiles()) }
    }

    private func perform(_ action: @escaping (WiFiFileTransferEngine) -> Void) {
        queue.async {
            self.noteActivity()
            action(self.engine)
            self.publish()
        }
    }

    private func startListening() {
        guard listener == nil, !starting else { return }
        starting = true
        serverError = nil
        publish()
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.setEventHandler { [weak self] in self?.timerFired() }
        self.timer = timer
        timer.resume()
        noteActivity()
        tryPort(at: 0)
    }

    private func tryPort(at index: Int) {
        advertised = false
        serverURL = nil
        var nextIndex = index
        while nextIndex < preferredPorts.count {
            let rawPort = preferredPorts[nextIndex]
            nextIndex += 1
            let params = NWParameters.tcp
            (params.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options)?.noDelay = true
            let port: NWEndpoint.Port? = rawPort == 0 ? .any : NWEndpoint.Port(rawValue: rawPort)
            guard let port,
                  let candidate = try? NWListener(using: params, on: port) else { continue }
            let fallbackIndex = nextIndex
            candidate.service = NWListener.Service(name: deviceName, type: WiFiDropProtocol.serviceType)
            listener = candidate
            candidate.stateUpdateHandler = { [weak self, weak candidate] state in
                guard let self, let candidate, self.listener === candidate else { return }
                switch state {
                case .ready:
                    self.engine.startSession()
                    self.startWatchBrowser()
                    self.starting = false
                    self.updateURL()
                    self.noteActivity()
                    self.publish()
                case .waiting(let error):
                    if case let .dns(code) = error,
                       BridgeDiagnosticMapper.isLocalNetworkPolicyDenied(dnsErrorCode: code) {
                        self.stopListening(error: "local_network_denied")
                    } else if case .posix(.EADDRINUSE) = error {
                        if self.starting {
                            self.listener = nil
                            candidate.cancel()
                            self.tryPort(at: fallbackIndex)
                        } else {
                            self.stopListening(error: "listener_unavailable")
                        }
                    }
                case .failed(let error):
                    if case let .dns(code) = error,
                       BridgeDiagnosticMapper.isLocalNetworkPolicyDenied(dnsErrorCode: code) {
                        self.stopListening(error: "local_network_denied")
                    } else if self.starting {
                        self.listener = nil
                        candidate.cancel()
                        self.tryPort(at: fallbackIndex)
                    } else {
                        self.stopListening(error: "listener_unavailable")
                    }
                default: break
                }
            }
            candidate.serviceRegistrationUpdateHandler = { [weak self, weak candidate] change in
                guard let self, let candidate, self.listener === candidate else { return }
                switch change {
                case .add:
                    self.advertised = true
                    self.updateURL()
                case .remove: self.advertised = false
                @unknown default: break
                }
                self.publish()
            }
            candidate.newConnectionHandler = { [weak self, weak candidate] connection in
                guard let self, let candidate, self.listener === candidate else {
                    connection.cancel()
                    return
                }
                self.accept(connection)
            }
            candidate.start(queue: queue)
            return
        }
        stopListening(error: "listener_unavailable")
    }

    private func stopListening(error: String? = nil) {
        let oldListener = listener
        listener = nil
        oldListener?.cancel()
        watchBrowser?.cancel()
        watchBrowser = nil
        discoveredWatches = []
        let oldConnections = connections.values
        connections.removeAll()
        for connection in oldConnections { connection.cancel() }
        timer?.cancel()
        timer = nil
        starting = false
        advertised = false
        serverURL = nil
        serverError = error
        engine.stopSession()
        publish()
    }

    private func startWatchBrowser() {
        guard watchBrowser == nil else { return }
        let browser = NWBrowser(for: .bonjour(type: WatchFileManagerClient.serviceType, domain: nil), using: .tcp)
        watchBrowser = browser
        browser.stateUpdateHandler = { [weak self, weak browser] state in
            guard let self, let browser, self.watchBrowser === browser else { return }
            switch state {
            case .waiting(let error), .failed(let error):
                if case let .dns(code) = error,
                   BridgeDiagnosticMapper.isLocalNetworkPolicyDenied(dnsErrorCode: code) {
                    self.serverError = "local_network_denied"
                    self.publish()
                }
            default:
                break
            }
        }
        browser.browseResultsChangedHandler = { [weak self, weak browser] results, _ in
            guard let self, let browser, self.watchBrowser === browser else { return }
            self.discoveredWatches = results.compactMap { result in
                guard case let .service(name, _, _, _) = result.endpoint else { return nil }
                return WiFiDropDiscoveredWatch(name: name, endpoint: result.endpoint)
            }.sorted {
                if $0.name == $1.name { return String(describing: $0.endpoint) < String(describing: $1.endpoint) }
                return $0.name < $1.name
            }
            self.publish()
        }
        browser.start(queue: queue)
    }

    private func noteActivity() {
        idleDeadline = .now() + WiFiDropProtocol.idleTimeoutSeconds
        scheduleTimer()
    }

    private func scheduleTimer(pairRequests: [WiFiDropPairRequest]? = nil) {
        guard let timer else { return }
        let pairs = pairRequests ?? lastSnapshot?.pairRequests ?? []
        let delay = pairs.first { $0.status == .pending }
            .map { max(0, $0.createdAt.addingTimeInterval(WiFiFileTransferEngine.pendingPairLifetime).timeIntervalSinceNow) }
        let deadline = delay.map { min(idleDeadline, DispatchTime.now() + $0) } ?? idleDeadline
        timer.schedule(deadline: deadline, leeway: .milliseconds(100))
    }

    private func timerFired() {
        guard timer != nil else { return }
        if DispatchTime.now() >= idleDeadline {
            stopListening()
        } else {
            publish()
        }
    }

    private func publish() {
        var snapshot = engine.snapshot()
        snapshot.isStarting = starting
        snapshot.currentURL = serverURL
        snapshot.isBonjourAdvertised = advertised
        snapshot.discoveredWatches = discoveredWatches
        snapshot.errorMessage = serverError
        scheduleTimer(pairRequests: snapshot.pairRequests)
        guard snapshot != lastSnapshot else { return }
        lastSnapshot = snapshot
        onSnapshotChange?(snapshot)
        let received = snapshot.transfers.filter {
            $0.direction == .watchToPhone && $0.status == .completed
        }
        let currentIDs = Set(received.map(\.id))
        if currentIDs != receivedTransferIDs {
            let previousIDs = receivedTransferIDs
            receivedTransferIDs = currentIDs
            onFilesChange?(engine.listReceivedFiles())
            for transfer in received where !previousIDs.contains(transfer.id) {
                if let url = transfer.savedURL { onReceivedFile?(url) }
            }
        }
    }

    private func accept(_ connection: NWConnection) {
        guard connections.count < WiFiDropProtocol.maxConcurrentConnections else {
            connection.cancel()
            return
        }
        let id = ObjectIdentifier(connection)
        connections[id] = connection
        connection.stateUpdateHandler = { [weak self, weak connection] state in
            guard let self, let connection else { return }
            switch state {
            case .failed, .cancelled: self.close(connection)
            default: break
            }
        }
        connection.start(queue: queue)
        receive(connection, buffer: Data(), requestCount: 1)
    }

    private func receive(_ connection: NWConnection, buffer: Data, requestCount: Int) {
        let remaining = WiFiDropProtocol.maxHeaderBytes + WiFiDropProtocol.maxChunkSize - buffer.count
        connection.receive(minimumIncompleteLength: 1, maximumLength: min(262_144, remaining)) {
            [weak self, weak connection] data, _, isComplete, error in
            guard let self, let connection, self.connections[ObjectIdentifier(connection)] != nil else { return }
            guard error == nil else { self.close(connection); return }
            var requestBytes = buffer
            if let data, !data.isEmpty {
                self.noteActivity()
                requestBytes.append(data)
            }
            self.process(connection, buffer: requestBytes, requestCount: requestCount, isComplete: isComplete)
        }
    }

    private func process(_ connection: NWConnection, buffer: Data, requestCount: Int, isComplete: Bool) {
        if buffer.isEmpty {
            if isComplete {
                close(connection)
            } else {
                receive(connection, buffer: buffer, requestCount: requestCount)
            }
            return
        }
        let remoteAddress = WatchFileManagerClient.ipv4Address(from: connection.endpoint)
            ?? WatchFileManagerClient.ipv4Address(from: connection.currentPath?.remoteEndpoint)
        switch WiFiDropHTTPParser.parse(buffer, remoteAddress: remoteAddress) {
        case .needMoreData:
            if isComplete || buffer.count == WiFiDropProtocol.maxHeaderBytes + WiFiDropProtocol.maxChunkSize {
                send(.error(400, "incomplete_request"), to: connection)
            } else {
                receive(connection, buffer: buffer, requestCount: requestCount)
            }
        case let .invalid(status, message):
            let code = status.split(separator: " ").first.flatMap { Int($0) } ?? 400
            send(.error(code, message), to: connection)
        case let .complete(request, consumedBytes):
            let options = (request.headers["connection"] ?? "").lowercased().split(separator: ",")
                .map { $0.trimmingCharacters(in: .whitespaces) }
            let remaining = consumedBytes == buffer.count ? Data() : buffer.dropFirst(consumedBytes)
            let keepAlive = requestCount < 256 && (!isComplete || !remaining.isEmpty) && !options.contains("close")
                && (request.httpVersion == "HTTP/1.1" || options.contains("keep-alive"))
            let response = engine.handleRequest(request)
            noteActivity()
            if serverURL == nil { updateURL() }
            publish()
            if keepAlive {
                send(response, to: connection) { server, connection in
                    server.process(connection, buffer: remaining, requestCount: requestCount + 1, isComplete: isComplete)
                }
            } else {
                send(response, to: connection)
            }
        }
    }

    private func send(_ response: WiFiDropHTTPResponse, to connection: NWConnection,
                      next: (@Sendable (WiFiFileTransferServer, NWConnection) -> Void)? = nil) {
        let keepAlive = next != nil
        connection.send(content: response.serialize(keepAlive: keepAlive),
                        contentContext: keepAlive ? .defaultMessage : .finalMessage, isComplete: true,
                        completion: .contentProcessed { [weak self, weak connection] error in
            guard let self, let connection, self.connections[ObjectIdentifier(connection)] != nil else { return }
            if error == nil, let next {
                next(self, connection)
            } else {
                self.close(connection)
            }
        })
    }

    private func close(_ connection: NWConnection) {
        guard connections.removeValue(forKey: ObjectIdentifier(connection)) != nil else { return }
        connection.stateUpdateHandler = nil
        connection.cancel()
    }

    private func updateURL() {
        guard let address = Self.localWiFiIPv4(), let port = listener?.port?.rawValue else {
            serverURL = nil
            return
        }
        serverURL = URL(string: "http://\(address):\(port)")
    }

    public static func localWiFiIPv4() -> String? {
        var interfaces: UnsafeMutablePointer<ifaddrs>?
        guard Darwin.getifaddrs(&interfaces) == 0, let head = interfaces else { return nil }
        defer { Darwin.freeifaddrs(head) }
        var cursor = interfaces
        var fallback: String?
        while let current = cursor {
            let interface = current.pointee
            cursor = interface.ifa_next
            guard let address = interface.ifa_addr, address.pointee.sa_family == UInt8(AF_INET),
                  interface.ifa_flags & UInt32(IFF_UP) != 0 else { continue }
            let name = String(cString: interface.ifa_name)
            guard name.hasPrefix("en") || name.hasPrefix("bridge") else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let hostLength = socklen_t(host.count)
            guard getnameinfo(address, socklen_t(address.pointee.sa_len), &host, hostLength,
                              nil, 0, NI_NUMERICHOST) == 0 else { continue }
            let ip = String(cString: host)
            guard !ip.hasPrefix("127."), !ip.hasPrefix("169.254.") else { continue }
            if name == "en0" { return ip }
            fallback = fallback ?? ip
        }
        return fallback
    }
}
