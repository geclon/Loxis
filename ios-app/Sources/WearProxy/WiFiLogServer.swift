import Foundation
import Network
#if canImport(Darwin)
import Darwin
#endif

/// Lightweight built-in HTTP server over Wi-Fi/local network for remote diagnostics (`GET /logs`, `GET /status`, `POST /clear`).
public final class WiFiLogServer {
    public static let defaultPorts: [UInt16] = [8088, 18088]
    private static let maxRequestBytes = 65536

    private let serverQueue = DispatchQueue(label: "com.loxis.app.wifilogserver", qos: .utility)
    private let stateLock = NSLock()
    private let preferredPorts: [UInt16]
    private let logsProvider: () -> [String]
    private let statusProvider: () -> [String: Any]
    private let onClear: () -> Void
    private let onURLChange: ((String?) -> Void)?
    private let onLog: ((String) -> Void)?

    private var listener: NWListener?
    private var activeConnections: [ObjectIdentifier: NWConnection] = [:]
    private var isStopped = true
    private var portIndex = 0
    private var hasBecomeReady = false
    private var _activePort: UInt16?
    private var _accessToken: String?
    private var expiry: DispatchWorkItem?

    public private(set) var accessToken: String? {
        get {
            stateLock.lock()
            defer { stateLock.unlock() }
            return _accessToken
        }
        set {
            stateLock.lock()
            defer { stateLock.unlock() }
            _accessToken = newValue
        }
    }

    public private(set) var activePort: UInt16? {
        get {
            stateLock.lock()
            defer { stateLock.unlock() }
            return _activePort
        }
        set {
            stateLock.lock()
            _activePort = newValue
            stateLock.unlock()
        }
    }

    public var currentURL: String? {
        guard let port = activePort, let ip = Self.localWiFiIPv4() else {
            return nil
        }
        return "http://\(ip):\(port)"
    }

    public init(
        preferredPorts: [UInt16] = WiFiLogServer.defaultPorts,
        logsProvider: @escaping () -> [String],
        statusProvider: @escaping () -> [String: Any],
        onClear: @escaping () -> Void,
        onURLChange: ((String?) -> Void)? = nil,
        onLog: ((String) -> Void)? = nil
    ) {
        self.preferredPorts = preferredPorts
        self.logsProvider = logsProvider
        self.statusProvider = statusProvider
        self.onClear = onClear
        self.onURLChange = onURLChange
        self.onLog = onLog
    }

    public convenience init(
        port: UInt16,
        logsProvider: @escaping () -> [String],
        statusProvider: @escaping () -> [String: Any],
        onClear: @escaping () -> Void,
        onURLChange: ((String?) -> Void)? = nil,
        onLog: ((String) -> Void)? = nil
    ) {
        self.init(
            preferredPorts: [port],
            logsProvider: logsProvider,
            statusProvider: statusProvider,
            onClear: onClear,
            onURLChange: onURLChange,
            onLog: onLog
        )
    }

    deinit {
        listener?.cancel()
        for (_, conn) in activeConnections {
            conn.cancel()
        }
    }

    public func start() {
        serverQueue.async { [weak self] in
            guard let self = self else { return }
            guard self.isStopped else { return }
            self.isStopped = false
            let token = UUID().uuidString
            self.accessToken = token
            let expiry = DispatchWorkItem { [weak self] in
                guard let self, self.accessToken == token else { return }
                self.stopOnServerQueue()
            }
            self.expiry = expiry
            self.serverQueue.asyncAfter(deadline: .now() + 15 * 60, execute: expiry)
            self.portIndex = 0
            self.startNextListener()
        }
    }

    public func stop() {
        serverQueue.async { [weak self] in
            self?.stopOnServerQueue()
        }
    }

    private func stopOnServerQueue() {
        guard !isStopped || listener != nil || !activeConnections.isEmpty else { return }
        isStopped = true
        expiry?.cancel()
        expiry = nil
        accessToken = nil
        listener?.cancel()
        listener = nil
        for (_, conn) in activeConnections {
            conn.cancel()
        }
        activeConnections.removeAll()
        activePort = nil
        onURLChange?(nil)
    }

    private func startNextListener() {
        guard !isStopped else { return }
        let portsToTry = preferredPorts.isEmpty ? [0] : preferredPorts
        guard portIndex < portsToTry.count else {
            stopOnServerQueue()
            onLog?("⚠️ Wi-Fi log server: could not bind to a port (\(portsToTry.map(String.init).joined(separator: ", ")))")
            return
        }

        let requestedPort = portsToTry[portIndex]
        portIndex += 1
        hasBecomeReady = false

        do {
            let params = NWParameters.tcp
            let newListener: NWListener
            if requestedPort == 0 {
                newListener = try NWListener(using: params)
            } else if let nwPort = NWEndpoint.Port(rawValue: requestedPort) {
                newListener = try NWListener(using: params, on: nwPort)
            } else {
                startNextListener()
                return
            }

            listener = newListener
            newListener.newConnectionHandler = { [weak self] connection in
                self?.handleNewConnection(connection)
            }
            newListener.stateUpdateHandler = { [weak self, weak newListener] state in
                guard let self = self, !self.isStopped, self.listener === newListener else { return }
                switch state {
                case .ready:
                    self.hasBecomeReady = true
                    let boundPort = newListener?.port?.rawValue ?? (requestedPort > 0 ? requestedPort : nil)
                    self.activePort = boundPort
                    self.onURLChange?(self.currentURL)

                case .failed(let error):
                    newListener?.cancel()
                    if self.listener === newListener {
                        self.listener = nil
                    }
                    if !self.hasBecomeReady && self.portIndex < portsToTry.count {
                        self.startNextListener()
                    } else {
                        self.stopOnServerQueue()
                        self.onLog?("⚠️ Wi-Fi log server stopped: \(error.localizedDescription)")
                    }

                case .cancelled:
                    if self.listener === newListener {
                        self.listener = nil
                        self.activePort = nil
                    }

                default:
                    break
                }
            }
            newListener.start(queue: serverQueue)
        } catch {
            if portIndex < portsToTry.count {
                startNextListener()
            } else {
                stopOnServerQueue()
                onLog?("⚠️ Wi-Fi log server failed to start: \(error.localizedDescription)")
            }
        }
    }

    private func handleNewConnection(_ connection: NWConnection) {
        guard !isStopped else {
            connection.cancel()
            return
        }
        let id = ObjectIdentifier(connection)
        activeConnections[id] = connection

        connection.stateUpdateHandler = { [weak self, weak connection] state in
            guard let self = self, let connection = connection else { return }
            switch state {
            case .ready:
                self.receiveHTTPRequest(on: connection, id: id, buffer: Data())
            case .failed, .cancelled:
                self.activeConnections.removeValue(forKey: id)
            default:
                break
            }
        }

        connection.start(queue: serverQueue)
    }

    private func receiveHTTPRequest(on connection: NWConnection, id: ObjectIdentifier, buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self, weak connection] content, _, isComplete, error in
            guard let self = self, let connection = connection, !self.isStopped else { return }
            var nextBuffer = buffer
            if let content = content, !content.isEmpty {
                nextBuffer.append(content)
            }

            let hasEndOfHeaders = nextBuffer.range(of: Data("\r\n\r\n".utf8)) != nil
                || nextBuffer.range(of: Data("\n\n".utf8)) != nil

            if hasEndOfHeaders || isComplete || error != nil || nextBuffer.count >= Self.maxRequestBytes {
                if nextBuffer.isEmpty && (isComplete || error != nil) {
                    connection.cancel()
                    self.activeConnections.removeValue(forKey: id)
                    return
                }
                let responseData = self.handleHTTPRequest(nextBuffer)
                connection.send(content: responseData, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { [weak self, weak connection] _ in
                    connection?.cancel()
                    self?.activeConnections.removeValue(forKey: id)
                })
            } else {
                self.receiveHTTPRequest(on: connection, id: id, buffer: nextBuffer)
            }
        }
    }

    /// Handles a raw HTTP/1.x request payload and produces a complete HTTP response frame.
    public func handleHTTPRequest(_ raw: Data) -> Data {
        guard !raw.isEmpty,
              let rawText = String(data: raw, encoding: .utf8) ?? String(data: raw, encoding: .ascii) else {
            return makeHTTPResponse(
                status: "400 Bad Request",
                contentType: "text/plain; charset=utf-8",
                body: Data("Bad Request\n".utf8)
            )
        }

        let normalized = rawText.replacingOccurrences(of: "\r\n", with: "\n")
        guard let headerEnd = normalized.range(of: "\n\n") else {
            return makeHTTPResponse(
                status: "400 Bad Request",
                contentType: "text/plain; charset=utf-8",
                body: Data("Bad Request\n".utf8)
            )
        }
        let headerLines = normalized[..<headerEnd.lowerBound].split(separator: "\n")
        let parts = headerLines.first?.split(separator: " ") ?? []
        guard parts.count == 3 else {
            return makeHTTPResponse(
                status: "400 Bad Request",
                contentType: "text/plain; charset=utf-8",
                body: Data("Bad Request\n".utf8)
            )
        }

        let authHeaders = headerLines.dropFirst().compactMap { line -> String? in
            let fields = line.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
            guard fields.count == 2, fields[0].lowercased() == "authorization" else { return nil }
            return fields[1].trimmingCharacters(in: .whitespaces)
        }
        guard let accessToken, authHeaders == ["Bearer \(accessToken)"] else {
            return makeHTTPResponse(
                status: "401 Unauthorized",
                contentType: "text/plain; charset=utf-8",
                body: Data("Authorization required\n".utf8),
                extraHeaders: ["WWW-Authenticate: Bearer"]
            )
        }

        let method = parts[0].uppercased()
        let target = String(parts[1])
        let path = target.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? target

        if (method == "GET" || method == "HEAD") && (path == "/" || path == "/logs") {
            var lines = logsProvider()
            if let tail = Self.parseTailParameter(from: target) {
                lines = tail > 0 ? Array(lines.suffix(tail)) : []
            }
            let bodyString = DiagnosticLogText.render(lines, secrets: [accessToken])
            let bodyData = Data(bodyString.utf8)
            return makeHTTPResponse(
                status: "200 OK",
                contentType: "text/plain; charset=utf-8",
                body: method == "HEAD" ? Data() : bodyData,
                explicitContentLength: bodyData.count,
                extraHeaders: path == "/logs" ? ["Content-Disposition: attachment; filename=\"Loxis-iPhone-logs.txt\""] : []
            )
        }

        if method == "GET" && path == "/status" {
            let statusDict = statusProvider()
            let jsonData: Data
            if JSONSerialization.isValidJSONObject(statusDict),
               let encoded = try? JSONSerialization.data(withJSONObject: statusDict, options: [.sortedKeys]) {
                jsonData = encoded
            } else {
                jsonData = Data("{}".utf8)
            }
            return makeHTTPResponse(
                status: "200 OK",
                contentType: "application/json; charset=utf-8",
                body: jsonData
            )
        }

        if method == "POST" && path == "/clear" {
            onClear()
            return makeHTTPResponse(
                status: "200 OK",
                contentType: "text/plain; charset=utf-8",
                body: Data("OK: logs cleared\n".utf8)
            )
        }

        return makeHTTPResponse(
            status: "404 Not Found",
            contentType: "text/plain; charset=utf-8",
            body: Data("Not Found\n".utf8)
        )
    }

    private static func parseTailParameter(from target: String) -> Int? {
        guard let components = URLComponents(string: target),
              let value = components.queryItems?.first(where: { $0.name == "tail" })?.value,
              let parsed = Int(value) else {
            return nil
        }
        return parsed
    }

    private func makeHTTPResponse(
        status: String,
        contentType: String,
        body: Data,
        explicitContentLength: Int? = nil,
        extraHeaders: [String] = []
    ) -> Data {
        let contentLength = explicitContentLength ?? body.count
        var lines = [
            "HTTP/1.1 \(status)",
            "Content-Type: \(contentType)"
        ]
        if !status.hasPrefix("204") {
            lines.append("Content-Length: \(contentLength)")
        }
        lines.append(contentsOf: [
            "Cache-Control: no-store",
            "Connection: close"
        ])
        lines.append(contentsOf: extraHeaders)
        let header = lines.joined(separator: "\r\n") + "\r\n\r\n"
        var result = Data(header.utf8)
        result.append(body)
        return result
    }

    /// Returns the local Wi-Fi/LAN IPv4 address (`en0` preferred, falling back to `en*` / `bridge*`),
    /// excluding loopback (`127.*`) and link-local (`169.254.*`) addresses.
    public static func localWiFiIPv4() -> String? {
        #if canImport(Darwin)
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else {
            return nil
        }
        defer { freeifaddrs(ifaddr) }

        var en0Address: String?
        var fallbackAddress: String?

        var ptr: UnsafeMutablePointer<ifaddrs>? = firstAddr
        while let current = ptr {
            defer { ptr = current.pointee.ifa_next }
            let interface = current.pointee
            guard let addr = interface.ifa_addr else { continue }
            guard addr.pointee.sa_family == UInt8(AF_INET) else { continue }

            let flags = Int32(interface.ifa_flags)
            let isUp = (flags & IFF_UP) != 0
            let isLoopback = (flags & IFF_LOOPBACK) != 0
            guard isUp && !isLoopback else { continue }

            let name = String(cString: interface.ifa_name)
            var sin = addr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee }
            var buffer = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            guard inet_ntop(AF_INET, &sin.sin_addr, &buffer, socklen_t(INET_ADDRSTRLEN)) != nil else {
                continue
            }
            let ip = String(cString: buffer)
            guard !ip.hasPrefix("127."), !ip.hasPrefix("169.254.") else { continue }

            if name == "en0" {
                en0Address = ip
                break
            } else if (name.hasPrefix("en") || name.hasPrefix("bridge")) && fallbackAddress == nil {
                fallbackAddress = ip
            }
        }

        return en0Address ?? fallbackAddress
        #else
        return nil
        #endif
    }
}
