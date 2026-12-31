import Foundation
import Network

/// Disposition after an `NWConnection` receive completion, distinguishing UDP datagram boundaries from TCP EOF.
public enum GW7ReceiveDisposition: Equatable {
    case close
    case continueReceiving

    public static func evaluate(isUDP: Bool, isComplete: Bool, hasError: Bool) -> GW7ReceiveDisposition {
        if hasError {
            return .close
        }
        if isUDP {
            // Network.framework sets isComplete = true at the end of every UDP datagram.
            return .continueReceiving
        }
        return isComplete ? .close : .continueReceiving
    }
}

/// FIFO of already-completed socket reads waiting for a full-frame admission to TX.
struct GW7DeferredTcpReceives {
    struct Receive {
        let data: Data
        var isTerminal: Bool
    }

    let maxBytes: Int
    let maxCount: Int
    private(set) var bytes = 0
    private(set) var streamIds = [UInt32]()
    private var receives = [UInt32: Receive]()

    init(maxBytes: Int, maxCount: Int) {
        self.maxBytes = maxBytes
        self.maxCount = maxCount
    }

    subscript(streamId: UInt32) -> Receive? { receives[streamId] }

    mutating func append(streamId: UInt32, data: Data, isTerminal: Bool) -> Bool {
        guard receives[streamId] == nil, streamIds.count < maxCount, data.count <= maxBytes - bytes else {
            return false
        }
        receives[streamId] = Receive(data: data, isTerminal: isTerminal)
        bytes += data.count
        streamIds.append(streamId)
        return true
    }

    mutating func markTerminal(streamId: UInt32) {
        receives[streamId]?.isTerminal = true
    }

    mutating func remove(streamId: UInt32) {
        guard let receive = receives.removeValue(forKey: streamId) else { return }
        bytes -= receive.data.count
        streamIds.removeAll { $0 == streamId }
    }
}

/// Direct TCP/UDP stream router for Wear OS Native SysProxy V1 (`NWConnection` multiplexing without TUN/DHCP).
public final class UserSpaceNatRouter {
    public static let directTcpIdleTimeoutSeconds: TimeInterval = 600.0
    public static let directUdpIdleTimeoutSeconds: TimeInterval = 15.0
    public static let directTcpWaitingTimeoutSeconds: TimeInterval = 15.0
    public static let directTcpMaxPendingBytes = 524288
    public static let directTcpReceiveMaxLength = 16_377
    public static let earlyAckMaxPendingBytes = 65_536

    public static func isImmediateFailureWaitingError(_ error: NWError) -> Bool {
        switch error {
        case .posix(let code):
            switch code {
            case .ECONNREFUSED, .EHOSTUNREACH, .ENETUNREACH, .EADDRNOTAVAIL:
                return true
            default:
                return false
            }
        default:
            return false
        }
    }

    private let routerQueue: DispatchQueue
    private let routerQueueKey = DispatchSpecificKey<ObjectIdentifier>()
    private let onMetricsUpdate: (Int, Int64, Int64) -> Void
    private let onLog: (String) -> Void
    public var verboseLogging: Bool = false

    private var bytesDown: Int64 = 0
    private var bytesUp: Int64 = 0
    private var lastMetricsPublishTime: TimeInterval = 0
    private var lastPublishedActiveCount: Int = -1

    // MARK: - Flow Tracking

    private final class DirectStreamFlow {
        let streamId: UInt32
        var connection: NWConnection
        let isUDP: Bool
        var remoteHost: String
        let remotePort: UInt16
        let fallbackHost: String?
        let nwParameters: NWParameters
        let verboseLogging: Bool
        var hasTriedFallback = false
        var lastActivity: TimeInterval
        var idleDeadline: TimeInterval {
            let timeout = isUDP ? UserSpaceNatRouter.directUdpIdleTimeoutSeconds : UserSpaceNatRouter.directTcpIdleTimeoutSeconds
            return lastActivity + timeout
        }
        var isConnected = false
        var hasNotifiedConnected = false
        var isClosed = false
        var isReceiveInFlight = false
        var isFlowPaused = false
        var waitingTimeoutItem: DispatchWorkItem?
        var gracefulCloseTimeoutItem: DispatchWorkItem?
        var pendingData: [(data: Data, alreadyAcked: Bool)] = []
        var pendingDataBytes: Int = 0
        var inFlightSends: Int = 0
        var inFlightBytes: Int = 0
        var pendingCloseAfterSend = false
        var isClosingGracefully = false
        let onConnected: ((Bool) -> Void)?
        let onAckReady: (() -> Void)?
        let onData: (Data) -> Void
        let onClose: () -> Void

        init(
            streamId: UInt32,
            connection: NWConnection,
            isUDP: Bool,
            remoteHost: String,
            remotePort: UInt16,
            fallbackHost: String?,
            nwParameters: NWParameters,
            verboseLogging: Bool,
            onConnected: ((Bool) -> Void)?,
            onAckReady: (() -> Void)?,
            onData: @escaping (Data) -> Void,
            onClose: @escaping () -> Void
        ) {
            self.streamId = streamId
            self.connection = connection
            self.isUDP = isUDP
            self.remoteHost = remoteHost
            self.remotePort = remotePort
            self.fallbackHost = fallbackHost
            self.nwParameters = nwParameters
            self.verboseLogging = verboseLogging
            self.onConnected = onConnected
            self.onAckReady = onAckReady
            self.onData = onData
            self.onClose = onClose
            self.lastActivity = ProcessInfo.processInfo.systemUptime
        }
    }

    private var directFlows: [UInt32: DirectStreamFlow] = [:]
    private var isDirectReceivePaused = false
    /// Evaluated on `routerQueue`: returns `true` when a stream is still in the interactive tier and may keep
    /// reading while Global TX backpressure pauses bulk streams.
    public var interactiveReceiveBypass: ((UInt32) -> Bool)?
    var admitTcpData: ((UInt32, Data) -> Bool)?
    // Bound payload retention separately from the 256 KiB scheduler/staging cap.
    private var deferredTcpReceives = GW7DeferredTcpReceives(
        maxBytes: GW7L2capTxCoalescer.defaultMaxRetainedFrameBytes - GW7FairTxScheduler.defaultGlobalHighWaterBytes,
        maxCount: 128
    )
    private var cleanupTimer: DispatchSourceTimer?
    private var scheduledCleanup: TimeInterval?

    // MARK: - Initialization

    public init(
        queue: DispatchQueue = DispatchQueue(label: "com.loxis.app.natrouter", qos: .userInitiated),
        onMetricsUpdate: @escaping (Int, Int64, Int64) -> Void,
        onLog: @escaping (String) -> Void
    ) {
        self.routerQueue = queue
        self.onMetricsUpdate = onMetricsUpdate
        self.onLog = onLog
        queue.setSpecific(key: routerQueueKey, value: ObjectIdentifier(self))
    }

    private func runOnRouterQueue(_ block: @escaping () -> Void) {
        if DispatchQueue.getSpecific(key: routerQueueKey) == ObjectIdentifier(self) {
            block()
        } else {
            routerQueue.async(execute: block)
        }
    }

    deinit {
        cleanupTimer?.cancel()
        for flow in directFlows.values {
            cancelDirectFlow(flow)
        }
    }

    public func shutdown() {
        routerQueue.async {
            self.cancelCleanupTimer()

            for flow in self.directFlows.values {
                self.cancelDirectFlow(flow)
            }
            self.directFlows.removeAll()
            self.isDirectReceivePaused = false
        }
    }

    static func makeDirectTcpParameters() -> NWParameters {
        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.connectionTimeout = 15
        tcpOptions.noDelay = true
        tcpOptions.enableFastOpen = false
        tcpOptions.enableKeepalive = true
        tcpOptions.keepaliveIdle = 30
        return NWParameters(tls: nil, tcp: tcpOptions)
    }

    // MARK: - Direct Stream Multiplexing (sysproxy V1 mode, no TUN/DHCP)

    /// Opens a direct TCP or UDP stream via NWConnection for a given streamId without TUN or DHCP.
    public func openDirectStream(
        streamId: UInt32,
        remoteHost: String,
        remotePort: UInt16,
        isUDP: Bool = false,
        fallbackHost: String? = nil,
        isPriority: Bool = false,
        verboseLogging: Bool = false,
        onConnected: ((Bool) -> Void)? = nil,
        onAckReady: (() -> Void)? = nil,
        onData: @escaping (Data) -> Void,
        onClose: @escaping () -> Void
    ) {
        runOnRouterQueue {
            if let previous = self.directFlows.removeValue(forKey: streamId) {
                self.cancelDirectFlow(previous)
            }

            guard let nwPort = NWEndpoint.Port(rawValue: remotePort) else {
                if self.directFlows.isEmpty { self.cancelCleanupTimer() }
                self.onLog("⚠️ [DirectStream #\(streamId)] Invalid port: \(remotePort)")
                onConnected?(false)
                self.publishMetrics()
                return
            }

            let params: NWParameters = isUDP ? .udp : Self.makeDirectTcpParameters()
            params.serviceClass = isPriority ? .responsiveData : .bestEffort
            let endpoint = NWEndpoint.hostPort(host: NWEndpoint.Host(remoteHost), port: nwPort)
            let connection = NWConnection(to: endpoint, using: params)
            let flow = DirectStreamFlow(
                streamId: streamId,
                connection: connection,
                isUDP: isUDP,
                remoteHost: remoteHost,
                remotePort: remotePort,
                fallbackHost: fallbackHost,
                nwParameters: params,
                verboseLogging: verboseLogging,
                onConnected: onConnected,
                onAckReady: onAckReady,
                onData: onData,
                onClose: onClose
            )
            self.directFlows[streamId] = flow
            self.scheduleCleanup(at: flow.idleDeadline)
            self.startDirectConnection(flow: flow, connection: connection)
            self.publishMetrics(force: true)
        }
    }

    private func startDirectConnection(flow: DirectStreamFlow, connection: NWConnection) {
        connection.stateUpdateHandler = { [weak self, weak flow, weak connection] state in
            guard let self = self, let flow = flow, let connection = connection, !flow.isClosed,
                  self.directFlows[flow.streamId] === flow,
                  flow.connection === connection else { return }
            self.handleDirectConnectionState(state, flow: flow, connection: connection)
        }

        connection.start(queue: self.routerQueue)
    }

    private func handleDirectConnectionState(_ state: NWConnection.State, flow: DirectStreamFlow, connection: NWConnection) {
        guard !flow.isClosed,
              self.directFlows[flow.streamId] === flow,
              flow.connection === connection else { return }

        switch state {
        case .ready:
            flow.waitingTimeoutItem?.cancel()
            flow.waitingTimeoutItem = nil
            flow.isConnected = true
            flow.lastActivity = ProcessInfo.processInfo.systemUptime
            if !flow.pendingData.isEmpty {
                let buffered = flow.pendingData
                flow.pendingData.removeAll()
                flow.pendingDataBytes = 0
                for entry in buffered {
                    self.sendDirectChunk(entry.data, on: flow, alreadyAcked: entry.alreadyAcked)
                }
            }
            if self.verboseLogging || flow.verboseLogging {
                self.onLog("✅ [DirectStream #\(flow.streamId)] Connected to \(flow.remoteHost):\(flow.remotePort) (\(flow.isUDP ? "UDP" : "TCP"))")
            }
            guard !flow.isClosed else { return }
            if !flow.hasNotifiedConnected {
                flow.hasNotifiedConnected = true
                flow.onConnected?(true)
            }

            if flow.pendingCloseAfterSend && flow.pendingData.isEmpty && flow.inFlightSends == 0 {
                self.performGracefulClose(flow: flow)
                return
            }

            self.startDirectReceive(flow: flow)

        case .waiting(let err):
            if !flow.isConnected && Self.isImmediateFailureWaitingError(err) {
                flow.waitingTimeoutItem?.cancel()
                flow.waitingTimeoutItem = nil
                self.onLog("⚠️ [DirectStream #\(flow.streamId)] Connection failed (\(flow.remoteHost):\(flow.remotePort)): \(err.localizedDescription)")
                let shouldNotify = !flow.pendingCloseAfterSend && !flow.isClosingGracefully
                if !flow.hasNotifiedConnected && shouldNotify && flow.fallbackHost != nil && !flow.hasTriedFallback {
                    self.fallbackDirectFlowToSecondary(flow: flow)
                    return
                }
                if !flow.hasNotifiedConnected {
                    flow.hasNotifiedConnected = true
                    if shouldNotify {
                        flow.onConnected?(false)
                    }
                }
                self.removeDirectFlow(streamId: flow.streamId, expectedFlow: flow, notifyCallback: false)
                return
            }
            self.onLog("⏳ [DirectStream #\(flow.streamId)] Waiting for network (\(flow.remoteHost):\(flow.remotePort)): \(err.localizedDescription)")
            if flow.waitingTimeoutItem == nil && !flow.isConnected {
                let timeoutItem = DispatchWorkItem { [weak self, weak flow, weak connection] in
                    guard let self = self, let flow = flow, let connection = connection, !flow.isClosed, !flow.isConnected,
                          self.directFlows[flow.streamId] === flow,
                          flow.connection === connection else { return }
                    flow.waitingTimeoutItem = nil
                    self.onLog("❌ [DirectStream #\(flow.streamId)] Timed out waiting for network (\(flow.remoteHost):\(flow.remotePort))")
                    if !flow.hasNotifiedConnected && !flow.pendingCloseAfterSend && !flow.isClosingGracefully,
                       flow.fallbackHost != nil && !flow.hasTriedFallback {
                        self.fallbackDirectFlowToSecondary(flow: flow)
                        return
                    }
                    if !flow.hasNotifiedConnected {
                        flow.hasNotifiedConnected = true
                        if !flow.pendingCloseAfterSend && !flow.isClosingGracefully {
                            flow.onConnected?(false)
                        }
                    }
                    self.removeDirectFlow(streamId: flow.streamId, expectedFlow: flow, notifyCallback: false)
                }
                flow.waitingTimeoutItem = timeoutItem
                self.routerQueue.asyncAfter(deadline: .now() + Self.directTcpWaitingTimeoutSeconds, execute: timeoutItem)
            }

        case .failed(let err):
            flow.waitingTimeoutItem?.cancel()
            flow.waitingTimeoutItem = nil
            self.onLog("⚠️ [DirectStream #\(flow.streamId)] Error from \(flow.remoteHost):\(flow.remotePort): \(err.localizedDescription)")
            let shouldNotify = !flow.pendingCloseAfterSend && !flow.isClosingGracefully
            if !flow.hasNotifiedConnected {
                if shouldNotify && flow.fallbackHost != nil && !flow.hasTriedFallback {
                    self.fallbackDirectFlowToSecondary(flow: flow)
                    return
                }
                flow.hasNotifiedConnected = true
                if shouldNotify {
                    flow.onConnected?(false)
                }
                self.removeDirectFlow(streamId: flow.streamId, expectedFlow: flow, notifyCallback: false)
            } else {
                self.finishDirectUpstreamClose(flow: flow, notifyCallback: shouldNotify)
            }

        case .cancelled:
            flow.waitingTimeoutItem?.cancel()
            flow.waitingTimeoutItem = nil
            let shouldNotify = flow.hasNotifiedConnected && !flow.pendingCloseAfterSend && !flow.isClosingGracefully
            self.finishDirectUpstreamClose(flow: flow, notifyCallback: shouldNotify)

        default:
            break
        }
    }

    private func fallbackDirectFlowToSecondary(flow: DirectStreamFlow) {
        guard !flow.isClosed, !flow.hasTriedFallback, let fbHost = flow.fallbackHost,
              let nwPort = NWEndpoint.Port(rawValue: flow.remotePort) else { return }

        flow.hasTriedFallback = true
        flow.waitingTimeoutItem?.cancel()
        flow.waitingTimeoutItem = nil

        let oldConnection = flow.connection
        let endpoint = NWEndpoint.hostPort(host: NWEndpoint.Host(fbHost), port: nwPort)
        let newConnection = NWConnection(to: endpoint, using: flow.nwParameters)
        flow.remoteHost = fbHost
        flow.connection = newConnection
        flow.lastActivity = ProcessInfo.processInfo.systemUptime
        oldConnection.stateUpdateHandler = nil
        oldConnection.cancel()

        self.startDirectConnection(flow: flow, connection: newConnection)
        self.onLog("🔄 [DirectStream #\(flow.streamId)] Fallback -> \(fbHost):\(flow.remotePort)")
    }

    private func sendDirectChunk(_ data: Data, on flow: DirectStreamFlow, alreadyAcked: Bool) {
        flow.inFlightSends += 1
        flow.inFlightBytes += data.count
        flow.connection.send(content: data, completion: .contentProcessed { [weak self, weak flow] err in
            guard let self = self, let flow = flow, !flow.isClosed, self.directFlows[flow.streamId] === flow else { return }
            flow.inFlightSends -= 1
            flow.inFlightBytes -= data.count
            if let err = err {
                self.onLog("⚠️ [DirectStream #\(flow.streamId)] Failed to send to \(flow.remoteHost):\(flow.remotePort): \(err.localizedDescription)")
                let shouldNotify = !flow.pendingCloseAfterSend && !flow.isClosingGracefully
                self.finishDirectUpstreamClose(flow: flow, notifyCallback: shouldNotify)
                return
            }
            flow.lastActivity = ProcessInfo.processInfo.systemUptime
            if !alreadyAcked {
                flow.onAckReady?()
            }
            if flow.pendingCloseAfterSend && flow.pendingData.isEmpty && flow.inFlightSends == 0 {
                self.performGracefulClose(flow: flow)
            }
        })
    }

    /// Sends data directly to an established direct stream's NWConnection.
    public func sendDirectStreamData(streamId: UInt32, data: Data) {
        runOnRouterQueue {
            guard let flow = self.directFlows[streamId], !flow.isClosed,
                  !flow.pendingCloseAfterSend, !flow.isClosingGracefully else { return }
            if !flow.isConnected && data.count > Self.directTcpMaxPendingBytes - flow.pendingDataBytes {
                self.onLog("⚠️ [DirectStream #\(streamId)] Pending buffer limit exceeded (\(Self.directTcpMaxPendingBytes)B) for \(flow.remoteHost):\(flow.remotePort)")
                guard !flow.isClosed else { return }
                if !flow.hasNotifiedConnected {
                    flow.hasNotifiedConnected = true
                    flow.onConnected?(false)
                    self.removeDirectFlow(streamId: streamId, expectedFlow: flow, notifyCallback: false)
                } else {
                    self.removeDirectFlow(streamId: streamId, expectedFlow: flow)
                }
                return
            }
            flow.lastActivity = ProcessInfo.processInfo.systemUptime
            self.bytesUp += Int64(data.count)
            let canEarlyAck = data.count <= Self.earlyAckMaxPendingBytes - flow.pendingDataBytes - flow.inFlightBytes

            if flow.isConnected {
                self.sendDirectChunk(data, on: flow, alreadyAcked: canEarlyAck)
            } else {
                flow.pendingData.append((data: data, alreadyAcked: canEarlyAck))
                flow.pendingDataBytes += data.count
            }
            if canEarlyAck {
                flow.onAckReady?()
            }
            self.publishMetrics()
        }
    }

    /// Pauses or resumes socket reads across all direct streams (used for TX buffer backpressure).
    public func setDirectStreamsPaused(_ paused: Bool) {
        runOnRouterQueue {
            self.isDirectReceivePaused = paused
            if !paused {
                for flow in self.directFlows.values {
                    self.startDirectReceive(flow: flow)
                }
            }
        }
    }

    /// Pauses or resumes socket reads for a single direct stream (used for per-stream WINDOW flow control).
    public func setDirectStreamPaused(streamId: UInt32, paused: Bool) {
        runOnRouterQueue {
            guard let flow = self.directFlows[streamId], !flow.isClosed else { return }
            guard flow.isFlowPaused != paused else { return }
            flow.isFlowPaused = paused
            if !paused {
                self.startDirectReceive(flow: flow)
            }
        }
    }

    /// Low water for one flow can admit its saved read while other flows are still backpressured.
    func resumeDirectStreamAfterBackpressure(streamId: UInt32) {
        runOnRouterQueue {
            self.setDirectStreamPaused(streamId: streamId, paused: false)
            self.retryDeferredTcpReceives(streamId: streamId)
        }
    }

    /// Resumes socket reads for a stream if it is currently ready to receive (e.g. granted interactive burst).
    public func resumeDirectStream(streamId: UInt32) {
        runOnRouterQueue {
            guard let flow = self.directFlows[streamId], !flow.isClosed else { return }
            self.startDirectReceive(flow: flow)
        }
    }

    /// Closes a direct stream. When `notifyCallback` is `false` (Watch `0x02 CLOSE`) on a TCP stream,
    /// performs a graceful half-close (flushing any buffered/in-flight writes and sending TCP FIN) before cancelling.
    public func closeDirectStream(streamId: UInt32, notifyCallback: Bool = true) {
        runOnRouterQueue {
            if notifyCallback {
                self.removeDirectFlow(streamId: streamId, notifyCallback: true)
                return
            }
            guard let flow = self.directFlows[streamId], !flow.isClosed else { return }
            if flow.isUDP {
                self.removeDirectFlow(streamId: streamId, notifyCallback: false)
                return
            }
            if flow.isClosingGracefully {
                return
            }
            self.deferredTcpReceives.remove(streamId: streamId)
            if !flow.isConnected && flow.pendingData.isEmpty {
                self.removeDirectFlow(streamId: streamId, notifyCallback: false)
            } else if flow.isConnected && flow.pendingData.isEmpty && flow.inFlightSends == 0 {
                self.performGracefulClose(flow: flow)
            } else {
                flow.pendingCloseAfterSend = true
                if flow.gracefulCloseTimeoutItem == nil {
                    let timeoutItem = DispatchWorkItem { [weak self, weak flow] in
                        guard let self = self, let flow = flow, !flow.isClosed, self.directFlows[flow.streamId] === flow else { return }
                        self.removeDirectFlow(streamId: flow.streamId, expectedFlow: flow, notifyCallback: false)
                    }
                    flow.gracefulCloseTimeoutItem = timeoutItem
                    self.routerQueue.asyncAfter(deadline: .now() + 2.0, execute: timeoutItem)
                }
            }
        }
    }

    private func performGracefulClose(flow: DirectStreamFlow) {
        guard !flow.isClosed, !flow.isClosingGracefully, directFlows[flow.streamId] === flow else { return }
        flow.isClosingGracefully = true
        flow.gracefulCloseTimeoutItem?.cancel()

        let timeoutItem = DispatchWorkItem { [weak self, weak flow] in
            guard let self = self, let flow = flow, !flow.isClosed, self.directFlows[flow.streamId] === flow else { return }
            self.removeDirectFlow(streamId: flow.streamId, expectedFlow: flow, notifyCallback: false)
        }
        flow.gracefulCloseTimeoutItem = timeoutItem
        routerQueue.asyncAfter(deadline: .now() + 1.0, execute: timeoutItem)

        flow.connection.send(content: nil, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { [weak self, weak flow] _ in
            guard let self = self, let flow = flow, !flow.isClosed, self.directFlows[flow.streamId] === flow else { return }
            self.removeDirectFlow(streamId: flow.streamId, expectedFlow: flow, notifyCallback: false)
        })
    }

    private func startDirectReceive(flow: DirectStreamFlow) {
        guard !flow.isClosed,
              flow.isConnected,
              !flow.isReceiveInFlight,
              flow.isUDP || deferredTcpReceives[flow.streamId] == nil,
              !isDirectReceivePaused || (!flow.isUDP && interactiveReceiveBypass?(flow.streamId) == true),
              !flow.isFlowPaused,
              !flow.pendingCloseAfterSend,
              !flow.isClosingGracefully,
              directFlows[flow.streamId] === flow else {
            return
        }
        flow.isReceiveInFlight = true

        if flow.isUDP {
            flow.connection.receiveMessage { [weak self, weak flow] content, _, isComplete, error in
                guard let self = self, let flow = flow, !flow.isClosed, self.directFlows[flow.streamId] === flow else { return }
                flow.isReceiveInFlight = false

                if let content = content, !content.isEmpty {
                    flow.lastActivity = ProcessInfo.processInfo.systemUptime
                    self.bytesDown += Int64(content.count)
                    self.publishMetrics()
                    flow.onData(content)
                }

                if let error = error {
                    self.onLog("⚠️ [DirectStream #\(flow.streamId)] UDP receive failed from \(flow.remoteHost):\(flow.remotePort): \(error.localizedDescription)")
                }
                switch GW7ReceiveDisposition.evaluate(isUDP: true, isComplete: isComplete, hasError: error != nil) {
                case .close:
                    self.removeDirectFlow(streamId: flow.streamId, expectedFlow: flow)
                case .continueReceiving:
                    self.startDirectReceive(flow: flow)
                }
            }
            return
        }

        flow.connection.receive(minimumIncompleteLength: 1, maximumLength: Self.directTcpReceiveMaxLength) { [weak self, weak flow] content, _, isComplete, error in
            guard let self = self, let flow = flow, !flow.isClosed, self.directFlows[flow.streamId] === flow else { return }
            flow.isReceiveInFlight = false

            if let error = error {
                self.onLog("⚠️ [DirectStream #\(flow.streamId)] TCP receive failed from \(flow.remoteHost):\(flow.remotePort): \(error.localizedDescription)")
            }
            let isTerminal = GW7ReceiveDisposition.evaluate(
                isUDP: false, isComplete: isComplete, hasError: error != nil
            ) == .close
            if let content = content, !content.isEmpty,
               !flow.pendingCloseAfterSend, !flow.isClosingGracefully {
                flow.lastActivity = ProcessInfo.processInfo.systemUptime
                self.bytesDown += Int64(content.count)
                self.publishMetrics()
                if let admitTcpData = self.admitTcpData {
                    guard admitTcpData(flow.streamId, content) else {
                        // Keep the already-completed socket read, with no second read in flight.
                        if !self.deferredTcpReceives.append(
                            streamId: flow.streamId, data: content, isTerminal: isTerminal
                        ) {
                            self.onLog("⚠️ [DirectStream #\(flow.streamId)] Deferred TCP receive limit reached; closing flow")
                            self.removeDirectFlow(streamId: flow.streamId, expectedFlow: flow)
                        }
                        return
                    }
                } else {
                    flow.onData(content)
                }
            }

            self.finishTcpReceive(flow: flow, isTerminal: isTerminal)
        }
    }

    func retryDeferredTcpReceives(streamId: UInt32? = nil) {
        runOnRouterQueue {
            guard let admitTcpData = self.admitTcpData else { return }
            // Try the oldest completions first, but let another stream use capacity if one cannot fit.
            let streamIds = streamId.map { [$0] } ?? self.deferredTcpReceives.streamIds
            for streamId in streamIds {
                guard let flow = self.directFlows[streamId], let receive = self.deferredTcpReceives[streamId] else { continue }
                guard admitTcpData(streamId, receive.data) else { continue }
                self.deferredTcpReceives.remove(streamId: streamId)
                self.finishTcpReceive(flow: flow, isTerminal: receive.isTerminal)
            }
        }
    }

    private func finishTcpReceive(flow: DirectStreamFlow, isTerminal: Bool) {
        if isTerminal {
            let shouldNotify = !flow.pendingCloseAfterSend && !flow.isClosingGracefully
            finishDirectUpstreamClose(flow: flow, notifyCallback: shouldNotify)
        } else {
            startDirectReceive(flow: flow)
        }
    }

    private func finishDirectUpstreamClose(flow: DirectStreamFlow, notifyCallback: Bool) {
        if notifyCallback && deferredTcpReceives[flow.streamId] != nil {
            deferredTcpReceives.markTerminal(streamId: flow.streamId)
        } else {
            removeDirectFlow(streamId: flow.streamId, expectedFlow: flow, notifyCallback: notifyCallback)
        }
    }

    private func cancelDirectFlow(_ flow: DirectStreamFlow) {
        deferredTcpReceives.remove(streamId: flow.streamId)
        flow.isClosed = true
        flow.waitingTimeoutItem?.cancel()
        flow.waitingTimeoutItem = nil
        flow.gracefulCloseTimeoutItem?.cancel()
        flow.gracefulCloseTimeoutItem = nil
        flow.pendingData.removeAll()
        flow.pendingDataBytes = 0
        flow.inFlightBytes = 0
        flow.inFlightSends = 0
        flow.connection.stateUpdateHandler = nil
        flow.connection.cancel()
    }

    private func removeDirectFlow(streamId: UInt32, expectedFlow: DirectStreamFlow? = nil, notifyCallback: Bool = true) {
        guard let flow = directFlows[streamId], expectedFlow == nil || flow === expectedFlow else { return }
        directFlows.removeValue(forKey: streamId)
        if directFlows.isEmpty { cancelCleanupTimer() }
        cancelDirectFlow(flow)
        if notifyCallback {
            flow.onClose()
        }
        publishMetrics(force: true)
    }

    private func publishMetrics(force: Bool = false) {
        let active = directFlows.count
        let now = ProcessInfo.processInfo.systemUptime
        if force || active != lastPublishedActiveCount || (now - lastMetricsPublishTime) >= 0.25 {
            lastPublishedActiveCount = active
            lastMetricsPublishTime = now
            onMetricsUpdate(active, bytesDown, bytesUp)
        }
    }

    private func cancelCleanupTimer() {
        cleanupTimer?.cancel()
        cleanupTimer = nil
        scheduledCleanup = nil
    }

    private func scheduleCleanup(at deadline: TimeInterval) {
        if let scheduledCleanup = scheduledCleanup, scheduledCleanup <= deadline { return }

        cleanupTimer?.cancel()
        let timer = DispatchSource.makeTimerSource(queue: routerQueue)
        let delay = max(0, deadline - ProcessInfo.processInfo.systemUptime)
        timer.schedule(deadline: .now() + delay, leeway: .seconds(1))
        timer.setEventHandler { [weak self] in
            self?.expireIdleFlows()
        }
        cleanupTimer = timer
        scheduledCleanup = deadline
        timer.resume()
    }

    private func expireIdleFlows() {
        cancelCleanupTimer()
        let now = ProcessInfo.processInfo.systemUptime
        let expiredFlows = directFlows.values.filter { $0.idleDeadline <= now }
        for flow in expiredFlows where flow.idleDeadline <= now {
            removeDirectFlow(streamId: flow.streamId, expectedFlow: flow)
        }

        // Activity only moves a deadline later, so packet callbacks need not reschedule the timer.
        if let nextDeadline = directFlows.values.lazy.map(\.idleDeadline).min() {
            scheduleCleanup(at: nextDeadline)
        }
    }
}
