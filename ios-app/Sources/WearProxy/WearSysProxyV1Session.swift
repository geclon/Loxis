import Foundation
import CoreBluetooth
import Network

/// Resolved upstream target for trapped DNS/DoT endpoints vs direct endpoints.
public struct GW7UpstreamEndpoint: Equatable {
    public let originalHost: String
    public let upstreamHost: String
    public let upstreamPort: UInt16
    public let isTrappedDns: Bool
    public let fallbackHost: String?

    public init(
        originalHost: String,
        upstreamHost: String,
        upstreamPort: UInt16,
        isTrappedDns: Bool,
        fallbackHost: String?
    ) {
        self.originalHost = originalHost
        self.upstreamHost = upstreamHost
        self.upstreamPort = upstreamPort
        self.isTrappedDns = isTrappedDns
        self.fallbackHost = fallbackHost
    }
}

// MARK: - WearSysProxyV1Session

struct V1TrafficWakeLimiter {
    private static let wakeByteThreshold = 32_768
    private static let wakeWindowSeconds: TimeInterval = 2.0
    private static let refreshInterval: TimeInterval = 2.0
    private var windowStart: TimeInterval?
    private var accumulatedBytes = 0
    private var lastSignal: TimeInterval?

    mutating func shouldSignal(at now: TimeInterval, bytes: Int = 0, forceImmediate: Bool = false) -> Bool {
        guard bytes > 0 || forceImmediate else { return false }
        if windowStart.map({ now - $0 > Self.wakeWindowSeconds }) ?? true {
            windowStart = now
            accumulatedBytes = 0
        }
        accumulatedBytes += min(max(bytes, 0), Self.wakeByteThreshold - accumulatedBytes)
        guard forceImmediate || accumulatedBytes >= Self.wakeByteThreshold else { return false }
        if let lastSignal, now - lastSignal < Self.refreshInterval { return false }
        lastSignal = now
        windowStart = nil
        accumulatedBytes = 0
        return true
    }
}

/// Wear OS Native Companion SysProxy V1 Session over BLE L2CAP using the GW7 Native V1 protocol.
public final class WearSysProxyV1Session: NSObject, StreamDelegate {
    private let sessionQueue = DispatchQueue(label: "com.loxis.app.v1session", qos: .userInitiated)
    public let channel: CBL2CAPChannel
    public var opcodes: SysProxyV1Opcodes
    public let streamReader: SysProxyV1StreamReader

    private let onStateChange: (Bool, Bool, String) -> Void
    private let onMetrics: (Int, Int64, Int64, Int) -> Void
    private let onLog: (String) -> Void
    private let onClose: () -> Void
    public let onTrafficWake: ((LinkPowerReason, Bool) -> Void)?
    private var trafficWakeLimiter = V1TrafficWakeLimiter()

    private var natRouter: UserSpaceNatRouter?
    public private(set) var isOpen = false

    public enum CloseReason: String, Equatable, Sendable {
        case localStop
        case peerClosed
        case streamError
        case txStallWatchdog
        case peerDeliveryTimeout
    }

    public private(set) var closeReason: CloseReason = .localStop
    private var _isChannelOpen = false
    public var isChannelOpen: Bool {
        txLock.lock()
        defer { txLock.unlock() }
        return _isChannelOpen
    }
    private var isStopped = false

    // Stream TX & Backpressure (L2CAP InputStream/OutputStream I/O runs on dedicated L2CAPRunLoopThread)
    public static let txHighWaterBytes = GW7FairTxScheduler.defaultGlobalHighWaterBytes
    public static let txLowWaterBytes = GW7FairTxScheduler.defaultGlobalLowWaterBytes
    public static let perFlowHighWaterBytes = GW7FairTxScheduler.defaultPerFlowHighWaterBytes
    public static let perFlowLowWaterBytes = GW7FairTxScheduler.defaultPerFlowLowWaterBytes
    public static let fairInteractiveQuantumBytes = GW7FairTxScheduler.defaultInteractiveQuantumBytes
    public static let fairBulkQuantumBytes = GW7FairTxScheduler.defaultBulkQuantumBytes
    public static let fairQuantumBytes = GW7FairTxScheduler.defaultQuantumBytes
    public static let interactiveFlowThresholdBytes = GW7FairTxScheduler.defaultInteractiveThresholdBytes
    public static let maxTcpFramePayloadBytes = 4_096
    public static let multiplexedTcpFramePayloadBytes = 2_048
    public static let maxL2capWriteChunkBytes = 4_096
    public static let singleFlowMaxCoalesceBytes = 8_192
    public static let interactiveBurstMinRxPayloadBytes = 64

    /// Returns `true` when an uplink `TCP_DATA` payload from Watch is large enough to represent an application
    /// request (e.g., HTTP/2 `HEADERS`) rather than a small control/WINDOW_UPDATE/PING frame on a bulk download.
    public static func shouldCreditInteractiveBurst(rxPayloadCount: Int) -> Bool {
        rxPayloadCount >= interactiveBurstMinRxPayloadBytes
    }
    private static let maxRxDrainBytesPerPass = 131072
    private static let zeroWriteRetryDelaysSeconds: [TimeInterval] = [0.002, 0.008, 0.025, 0.100]
    private static let txFallbackRetryDelaySeconds: TimeInterval = 0.25
    // The former watchdog needed 8 seconds without progress plus two more 2-second checks.
    private static let txStallTimeoutSeconds: TimeInterval = 12.0
    private static let backpressureLogThrottleSeconds: TimeInterval = 5.0
    private static let flowBackpressureLogThrottleSeconds: TimeInterval = 10.0
    private var ioThread: L2CAPRunLoopThread?
    // Accessed only on the I/O run loop, including stream delegate callbacks.
    private var isDrainingTxOnIO = false
    private var txScheduler = GW7FairTxScheduler()
    private var txCoalescer = GW7L2capTxCoalescer(
        maxCoalesceBytes: WearSysProxyV1Session.maxL2capWriteChunkBytes,
        singleFlowMaxCoalesceBytes: WearSysProxyV1Session.singleFlowMaxCoalesceBytes
    )
    private let dnsCache: GW7SharedDnsResponseCache
    public private(set) var dnsFastPathEnabled: Bool
    public private(set) var verboseStreamLogging: Bool

    /// Uses `4_096 B` V1 frames for single flows and interactive/new flows (e.g. YTM new track),
    /// and slices bulk flows to `2_048 B` only when `activeStreamCount > 1` (flows with really queued data;
    /// idle sockets are not counted).
    public static func effectiveTcpFramePayloadBytes(activeStreamCount: Int, isInteractiveFlow: Bool = false) -> Int {
        if isInteractiveFlow || activeStreamCount <= 1 {
            return maxTcpFramePayloadBytes
        }
        return multiplexedTcpFramePayloadBytes
    }
    private var txClosed = false
    private var txDrainScheduled = false
    private var txRetryScheduled = false
    private var txPacer: L2capWritePacer?
    private var consecutiveZeroWriteRetries: Int = 0
    private var lastTxWriteResult: Int?
    private var lastOutStreamEventCode: String?
    private var lastOutStreamEventUptime: TimeInterval?
    private var lastTxFrameOpcode: UInt8?
    private var lastRxFrameOpcode: UInt8?
    private var txStallDiagnosticsLogged = false
    private var lastTxProgressUptime: TimeInterval = 0
    private var txStallWatchdogTimer: DispatchSourceTimer?
    private var pendingGlobalResume = false
    private var pendingFlowResumes = Set<GW7TxFlowKey>()
    private var resumeDrainScheduled = false
    private var lastBackpressureLogTime: TimeInterval?
    private var suppressedBackpressureTransitions: Int = 0
    private var lastFlowBackpressureLogTime: TimeInterval?
    private var suppressedFlowBackpressureLogs: Int = 0
    private var lastFlowBackpressureOffLogTime: TimeInterval?
    private var suppressedFlowBackpressureOffLogs: Int = 0
    private let txLock = NSLock()
    private var lastBulkTrafficUptimeLocked: TimeInterval = 0
    private var rxScratchBuffer = [UInt8](repeating: 0, count: 32768)

    // Deadline-driven idle UDP flow cleanup
    private var udpCleanupTimer: DispatchSourceTimer?
    private var scheduledUdpCleanupDeadline: TimeInterval?
    private static let trappedDnsTimeoutSeconds: TimeInterval = 2.5
    public static let udpWaitingTimeoutSeconds: TimeInterval = 10.0
    public static let udpIdleTimeoutSeconds: TimeInterval = 180.0
    public static let dnsUdpIdleRefreshSeconds: TimeInterval = 25.0
    public static let dnsUdpFallbackTimeoutSeconds: TimeInterval = 0.75
    public static let maxDnsQueryFailoverAttempts = 1
    public static let maxConsecutiveDnsFailoversWithoutReply = 4
    public static let maxPendingFallbackQueries = 16
    public static let maxPendingUdpDatagrams = 32

    // Per-session diagnostics & UID metadata
    private var uidAppNames: [UInt16: String] = [:]
    private let internalLoopbackHandler: (any WearSysProxyLoopbackHandler)?
    private var internalLoopbackStreams: [UInt32: InternalLoopbackStream] = [:]
    private var isGlobalTxPausedForLoopback = false
    private let sessionQueueKey = DispatchSpecificKey<UInt8>()

    public static func requiresPacedSmallL2capWrites(watchName: String?) -> Bool {
        watchName?.localizedCaseInsensitiveContains("ticwatch e3") == true
    }

    struct L2capWritePacer {
        static let maxWriteBytes = 182
        static let fastWriteInterval: TimeInterval = 0.015
        static let standardWriteInterval: TimeInterval = 0.035
        private var currentWriteInterval: TimeInterval
        private var nextAllowedWriteUptime: TimeInterval = 0

        init(bleIntervalMs: Int? = nil) {
            currentWriteInterval = Self.interval(forBleIntervalMs: bleIntervalMs)
        }

        static func interval(forBleIntervalMs ms: Int?) -> TimeInterval {
            guard let ms, ms > 0 else { return standardWriteInterval }
            // Keep one 182 B SDU (8 x 23 B K-frames) separated so bluetoothd does not coalesce into a 300 B SDU.
            return ms <= 15 ? fastWriteInterval : standardWriteInterval
        }

        var writeInterval: TimeInterval { currentWriteInterval }

        mutating func updateBleIntervalMs(_ ms: Int?) {
            currentWriteInterval = Self.interval(forBleIntervalMs: ms)
        }

        func remainingDelay(now: TimeInterval) -> TimeInterval {
            max(0, nextAllowedWriteUptime - now)
        }

        func writeLength(stagedCount: Int) -> Int {
            min(stagedCount, Self.maxWriteBytes)
        }

        mutating func didWrite(now: TimeInterval) {
            nextAllowedWriteUptime = now + currentWriteInterval
        }
    }

    private final class LoopbackWriter: WearSysProxyLoopbackWriter, @unchecked Sendable {
        weak var session: WearSysProxyV1Session?
        let id: UInt32

        init(session: WearSysProxyV1Session, id: UInt32) {
            self.session = session
            self.id = id
        }

        func write(_ data: Data) -> Bool {
            guard let session else { return false }
            let write = {
                guard session.internalLoopbackStreams[self.id]?.writer === self else { return false }
                return session.writeLoopbackData(streamId: self.id, data: data)
            }
            if DispatchQueue.getSpecific(key: session.sessionQueueKey) != nil { return write() }
            return session.sessionQueue.sync(execute: write)
        }

        func close() {
            guard let session else { return }
            session.sessionQueue.async {
                guard session.internalLoopbackStreams[self.id]?.writer === self else { return }
                session.sendStreamClose(streamId: self.id)
            }
        }

        func reportHelloAckPeerTimeout(after elapsed: TimeInterval) {
            guard let session else { return }
            session.sessionQueue.async {
                guard session.isOpen, !session.isStopped else { return }
                let seconds = String(format: "%.1f", elapsed)
                session.onLog("⚠️ [SysProxy V1] L Drop HELLO_ACK peer timeout (\(seconds)s with no post-HELLO RX); closing L2CAP session for recovery")
                session.stopOnSessionQueue(reason: .peerDeliveryTimeout)
            }
        }
    }

    private final class InternalLoopbackStream {
        let writer: LoopbackWriter
        let callbacks: WearSysProxyLoopbackCallbacks
        var pendingTxChunks: [Data] = []
        var pendingTxBytes = 0
        var isPaused = false
        var isClosed = false
        var retryScheduled = false
        var waitingForWritable = false

        init(writer: LoopbackWriter, callbacks: WearSysProxyLoopbackCallbacks) {
            self.writer = writer
            self.callbacks = callbacks
        }
    }

    private var activeTcpStreams = Set<UInt32>()
    private var priorityTcpStreams = Set<UInt32>()
    private var loggedFirstTcpRx = Set<UInt32>()
    private var loggedFirstTcpTx = Set<UInt32>()
    private var loggedFirstTcpAck = Set<UInt32>()
    private var streamRxBytes: [UInt32: Int64] = [:]
    private var streamTxBytes: [UInt32: Int64] = [:]
    private var streamRxPackets: [UInt32: Int] = [:]
    private var streamTxPackets: [UInt32: Int] = [:]
    private var streamAckSent: [UInt32: Int] = [:]
    private var streamAckReceived: [UInt32: Int] = [:]

    // Metrics (TCP from natRouter + UDP tracked here)
    private var tcpActiveStreams: Int = 0
    private var tcpBytesDown: Int64 = 0
    private var tcpBytesUp: Int64 = 0
    private var udpBytesDown: Int64 = 0
    private var udpBytesUp: Int64 = 0
    private var lastMetricsPublishTime: TimeInterval = 0
    private var lastPublishedActiveStreams: Int = -1

    // V1.5 adds a Watch socket identity to each remote endpoint.
    private struct UdpFlowKey: Hashable {
        let remoteIpv4: Data
        let remotePort: UInt16
        let source: SysProxyUdpSource?

        var txKey: GW7TxFlowKey {
            .udp(remoteIpv4: remoteIpv4, remotePort: remotePort, source: source)
        }

        func reply(_ payload: Data) -> GW7V1Packet {
            if let source {
                return .udpV15(source: source, remoteIpv4: remoteIpv4, remotePort: remotePort, payload: payload)
            }
            return .udpDatagram(remoteIpv4: remoteIpv4, remotePort: remotePort, payload: payload)
        }
    }

    private struct DnsEndpointFailoverKey: Hashable {
        let ipBytes: Data
        let port: UInt16
        let pathEpoch: UInt64
    }

    private var dnsEndpointFailoverCounts: [DnsEndpointFailoverKey: Int] = [:]
    private var dnsFailoverPathEpoch: UInt64?

    private final class UdpFlow {
        let key: UdpFlowKey
        let originalIpBytes: Data
        let originalPort: UInt16
        let originalHost: String
        let upstreamPort: UInt16
        var failoverState: GW7DnsFailoverState
        var upstreamHost: String { return failoverState.upstreamHost }
        var hasPendingFallbackQueries: Bool { return !failoverState.pendingEntries.isEmpty }
        var connection: NWConnection
        var lastActivity: TimeInterval
        var isReady = false
        var isReceivePending = false
        var isClosed = false
        var isPausedForBackpressure = false
        var hasLoggedFirstRx = false
        var hasLoggedFirstTx = false
        let dnsPathEpoch: UInt64
        var waitingTimerItem: DispatchWorkItem?
        var pendingDatagrams = GW7BoundedDatagramQueue(capacity: WearSysProxyV1Session.maxPendingUdpDatagrams)
        var fallbackTimerItem: DispatchWorkItem?
        var fallbackTimerDeadline: TimeInterval?

        init(
            key: UdpFlowKey,
            originalIpBytes: Data,
            originalPort: UInt16,
            originalHost: String,
            upstreamHost: String,
            upstreamPort: UInt16,
            fallbackHost: String?,
            dnsPathEpoch: UInt64,
            consecutiveFailoversWithoutReply: Int,
            connection: NWConnection
        ) {
            self.key = key
            self.originalIpBytes = originalIpBytes
            self.originalPort = originalPort
            self.originalHost = originalHost
            self.upstreamPort = upstreamPort
            self.dnsPathEpoch = dnsPathEpoch
            self.failoverState = GW7DnsFailoverState(
                upstreamHost: upstreamHost,
                fallbackHost: fallbackHost,
                isDnsUdp: originalPort == 53 || upstreamPort == 53,
                consecutiveFailoversWithoutReply: consecutiveFailoversWithoutReply
            )
            self.connection = connection
            self.lastActivity = ProcessInfo.processInfo.systemUptime
        }
    }

    private var udpFlows: [UdpFlowKey: UdpFlow] = [:]
    private var loggedBlockedUdpFlows = Set<UdpFlowKey>()

    public static let trappedDnsHosts: Set<String> = ["192.168.1.1", "127.0.0.1", "192.168.77.1"]
    public static let publicDnsResolvers: Set<String> = ["8.8.8.8", "8.8.4.4", "1.1.1.1", "1.0.0.1"]

    /// Blocks QUIC/HTTP3 (`0x04 UDP_DATAGRAM` on `:443`) except known public DNS resolvers (`8.8.8.8`, `8.8.4.4`,
    /// `1.1.1.1`, `1.0.0.1`) so Cronet/YTM/Browser fall back to multiplexed TCP `:443` while Watch DNS avoids
    /// opening dozens of heavy TCP DoT `:853` TLS handshakes on every reconnect.
    public static func shouldBlockUdpFlow(host: String, port: UInt16, dnsFastPathEnabled: Bool = false) -> Bool {
        guard port == 443 else { return false }
        if dnsFastPathEnabled {
            return true
        }
        return !Self.publicDnsResolvers.contains(host)
    }

    /// Returns `true` for standard DNS (`:53`), DoT (`:853`), and DoH/DoH3 (`:443`) targeting known public resolvers.
    public static func isPriorityDnsFlow(host: String, port: UInt16) -> Bool {
        port == 53 || port == 853 || (port == 443 && publicDnsResolvers.contains(host))
    }

    /// Returns `true` when the target host/IPv4 is in `trappedDnsHosts` or any local/private IPv4 range
    /// (RFC1918 `10/8`, `172.16/12`, `192.168/16`; loopback `127/8`; link-local `169.254/16`; CGNAT `100.64/10`).
    public static func isTrappedDnsHost(ipBytes: Data, host: String) -> Bool {
        if trappedDnsHosts.contains(host) {
            return true
        }
        guard ipBytes.count == 4 else { return false }
        let start = ipBytes.startIndex
        let b0 = ipBytes[start]
        let b1 = ipBytes[start + 1]
        if b0 == 10 { return true }
        if b0 == 172 && (16...31).contains(b1) { return true }
        if b0 == 192 && b1 == 168 { return true }
        if b0 == 127 { return true }
        if b0 == 169 && b1 == 254 { return true }
        if b0 == 100 && (64...127).contains(b1) { return true }
        return false
    }

    /// Redirects watch DNS/DoT (`:53` / `:853`) traffic targeting local/private or non-allowlisted carrier DNS IPs
    /// to `8.8.8.8` (with `1.1.1.1` fallback) while retaining `originalHost` for reply encapsulation.
    public static func resolveUpstreamEndpoint(ipBytes: Data, port: UInt16) -> GW7UpstreamEndpoint {
        let originalHost = GW7V1Packet.formatIPv4(ipBytes)
        let isDnsPort = (port == 53 || port == 853)
        if isDnsPort && (isTrappedDnsHost(ipBytes: ipBytes, host: originalHost) || !publicDnsResolvers.contains(originalHost)) {
            return GW7UpstreamEndpoint(
                originalHost: originalHost,
                upstreamHost: "8.8.8.8",
                upstreamPort: port,
                isTrappedDns: true,
                fallbackHost: "1.1.1.1"
            )
        }
        let fallbackHost: String?
        if port == 53 {
            let isCloudflare = originalHost == "1.1.1.1" || originalHost == "1.0.0.1"
            fallbackHost = isCloudflare ? "8.8.8.8" : "1.1.1.1"
        } else {
            fallbackHost = nil
        }
        return GW7UpstreamEndpoint(
            originalHost: originalHost,
            upstreamHost: originalHost,
            upstreamPort: port,
            isTrappedDns: false,
            fallbackHost: fallbackHost
        )
    }

    public static func shouldRecycleIdleDnsUdpFlow(
        isDnsPort: Bool,
        idleSeconds: TimeInterval,
        hasPendingQueries: Bool
    ) -> Bool {
        return isDnsPort && !hasPendingQueries && idleSeconds >= dnsUdpIdleRefreshSeconds
    }

    internal static func nextUdpFlowCleanupDeadline(
        lastActivity: TimeInterval,
        failoverState: GW7DnsFailoverState,
        now: TimeInterval
    ) -> TimeInterval {
        guard failoverState.isDnsUdp else {
            return lastActivity + udpIdleTimeoutSeconds
        }
        let baseDeadline = lastActivity + dnsUdpIdleRefreshSeconds
        guard let pendingDeadline = failoverState.latestPendingReplyCleanupDeadline(now: now) else {
            return baseDeadline
        }
        return max(baseDeadline, pendingDeadline)
    }

    private func recordDataTraffic(
        bytes: Int = 0,
        isControlOrDns: Bool = false,
        at now: TimeInterval = ProcessInfo.processInfo.systemUptime
    ) {
        txLock.lock()
        if !isControlOrDns && bytes > 0 {
            lastBulkTrafficUptimeLocked = now
        }
        let forceWake = !isControlOrDns && txScheduler.totalQueuedBytes >= 16_384
        txLock.unlock()

        if !isControlOrDns, let onTrafficWake,
           trafficWakeLimiter.shouldSignal(at: now, bytes: bytes, forceImmediate: forceWake) {
            onTrafficWake(.v1Traffic, false)
        }
    }

    public func isInternetTrafficIdleForBulkDrop(
        minIdleSeconds: TimeInterval = 0.25,
        now: TimeInterval = ProcessInfo.processInfo.systemUptime
    ) -> Bool {
        Self.withBulkDropLock(txLock) {
            Self.permitsBulkDrop(
                isOpen: isOpen, txClosed: txClosed, scheduler: txScheduler, coalescer: txCoalescer,
                lastTraffic: lastBulkTrafficUptimeLocked, minIdleSeconds: minIdleSeconds, now: now
            )
        }
    }

    static func withBulkDropLock(_ lock: NSLock, check: () -> Bool) -> Bool {
        guard lock.try() else { return false }
        defer { lock.unlock() }
        return check()
    }

    static func permitsBulkDrop(
        isOpen: Bool, txClosed: Bool, scheduler: GW7FairTxScheduler, coalescer: GW7L2capTxCoalescer,
        lastTraffic: TimeInterval, minIdleSeconds: TimeInterval, now: TimeInterval
    ) -> Bool {
        guard isOpen, !txClosed, !scheduler.isGlobalBackpressured else { return false }
        return isDataTrafficIdle(scheduler: scheduler, coalescer: coalescer, lastTraffic: max(0, lastTraffic),
                                 minIdleSeconds: minIdleSeconds, now: now)
    }

    public func isDataTrafficIdle(
        minIdleSeconds: TimeInterval,
        now: TimeInterval = ProcessInfo.processInfo.systemUptime
    ) -> Bool {
        txLock.lock()
        defer { txLock.unlock() }
        return Self.isDataTrafficIdle(
            scheduler: txScheduler, coalescer: txCoalescer,
            lastTraffic: lastBulkTrafficUptimeLocked, minIdleSeconds: minIdleSeconds, now: now
        )
    }

    static func isDataTrafficIdle(
        scheduler: GW7FairTxScheduler, coalescer: GW7L2capTxCoalescer,
        lastTraffic: TimeInterval, minIdleSeconds: TimeInterval, now: TimeInterval
    ) -> Bool {
        guard scheduler.totalQueuedBytes < 1_024, !coalescer.hasPendingBytes else { return false }
        return lastTraffic == 0 || now - lastTraffic >= minIdleSeconds
    }

    public init(
        channel: CBL2CAPChannel,
        opcodes: SysProxyV1Opcodes = .gw7Native,
        framingMode: SysProxyV1FramingMode = .gw7NativeV1,
        sharedDnsCache: GW7SharedDnsResponseCache = GW7SharedDnsResponseCache(),
        dnsFastPathEnabled: Bool = false,
        verboseStreamLogging: Bool = false,
        pacedSmallL2capWrites: Bool = false,
        initialBleIntervalMs: Int? = nil,
        internalLoopbackHandler: (any WearSysProxyLoopbackHandler)? = nil,
        onStateChange: @escaping (Bool, Bool, String) -> Void,
        onMetrics: @escaping (Int, Int64, Int64, Int) -> Void,
        onLog: @escaping (String) -> Void,
        onTrafficWake: ((LinkPowerReason, Bool) -> Void)? = nil,
        onClose: @escaping () -> Void
    ) {
        self.channel = channel
        self.opcodes = opcodes
        self.dnsCache = sharedDnsCache
        self.dnsFastPathEnabled = dnsFastPathEnabled
        self.verboseStreamLogging = verboseStreamLogging
        self.txPacer = pacedSmallL2capWrites ? L2capWritePacer(bleIntervalMs: initialBleIntervalMs) : nil
        self.streamReader = SysProxyV1StreamReader(
            framingMode: framingMode,
            opcodes: opcodes,
            onLog: onLog
        )
        self.onStateChange = onStateChange
        self.onMetrics = onMetrics
        self.onLog = onLog
        self.onTrafficWake = onTrafficWake
        self.onClose = onClose
        self.internalLoopbackHandler = internalLoopbackHandler
        super.init()
        self.streamReader.verboseDiagnostics = verboseStreamLogging
        sessionQueue.setSpecific(key: sessionQueueKey, value: 1)
    }

    public func setDnsFastPathEnabled(_ enabled: Bool) {
        sessionQueue.async {
            self.dnsFastPathEnabled = enabled
        }
    }

    public func setVerboseStreamLogging(_ enabled: Bool) {
        sessionQueue.async {
            self.verboseStreamLogging = enabled
            self.streamReader.verboseDiagnostics = enabled
            self.natRouter?.verboseLogging = enabled
        }
    }

    public func updateBleIntervalMs(_ ms: Int?) {
        txLock.lock()
        txPacer?.updateBleIntervalMs(ms)
        txLock.unlock()
    }

    deinit {
        txStallWatchdogTimer?.cancel()
        udpCleanupTimer?.cancel()
        natRouter?.shutdown()
        for flow in udpFlows.values {
            flow.waitingTimerItem?.cancel()
            flow.waitingTimerItem = nil
            flow.fallbackTimerItem?.cancel()
            flow.connection.stateUpdateHandler = nil
            flow.connection.cancel()
        }
        if !isStopped {
            Self.closeChannelStreams(channel, on: ioThread)
        }
    }

    public func configureOpcodes(_ opcodes: SysProxyV1Opcodes) {
        sessionQueue.async {
            self.opcodes = opcodes
            self.streamReader.opcodes = opcodes
            self.onLog("⚙️ Updated SysProxy V1 opcode table")
        }
    }

    public func setFramingMode(_ mode: SysProxyV1FramingMode) {
        sessionQueue.async {
            self.streamReader.framingMode = mode
        }
    }

    public func start() {
        sessionQueue.async {
            self.txLock.lock()
            let hasIoThread = self.ioThread != nil
            self.txLock.unlock()
            guard !self.isStopped, !self.isOpen, !hasIoThread else { return }
            self.onLog("Opening SysProxy channel with automatic V1 / V1.5 detection")

            self.natRouter = UserSpaceNatRouter(
                // Admit each receive to TX before the router can arm another read.
                queue: self.sessionQueue,
                onMetricsUpdate: { [weak self] active, down, up in
                    guard let self = self, !self.isStopped else { return }
                    self.tcpActiveStreams = active
                    self.tcpBytesDown = down
                    self.tcpBytesUp = up
                    self.publishMetrics()
                },
                onLog: { [weak self] msg in
                    self?.onLog(msg)
                }
            )
            self.natRouter?.verboseLogging = self.verboseStreamLogging
            self.natRouter?.admitTcpData = { [weak self] streamId, data in
                self?.sendStreamData(streamId: streamId, data: data, deferOnBackpressure: true) ?? true
            }
            // New/interactive streams (first `interactiveThresholdBytes`, e.g. YTM new track) keep reading
            // under Global backpressure; only bulk streams are paused.
            self.natRouter?.interactiveReceiveBypass = { [weak self] streamId in
                guard let self = self else { return false }
                self.txLock.lock()
                let interactive = self.txScheduler.isFlowInteractive(.tcp(streamId))
                self.txLock.unlock()
                return interactive
            }

            let io = L2CAPRunLoopThread()
            self.txLock.lock()
            self.ioThread = io
            self.txLock.unlock()
            io.startAndWait()

            _ = io.perform { [weak self] in
                guard let self = self else { return }
                self.txLock.lock()
                let alreadyClosed = self.txClosed
                self.txLock.unlock()
                guard !alreadyClosed else { return }

                let rl = RunLoop.current
                self.channel.inputStream?.delegate = self
                self.channel.outputStream?.delegate = self
                self.channel.inputStream?.schedule(in: rl, forMode: .common)
                self.channel.outputStream?.schedule(in: rl, forMode: .common)
                self.channel.inputStream?.open()
                self.channel.outputStream?.open()

                self.sessionQueue.async {
                    guard !self.isStopped else { return }
                    self.txLock.lock()
                    self.isOpen = true
                    self._isChannelOpen = true
                    self.lastTxProgressUptime = ProcessInfo.processInfo.systemUptime
                    self.consecutiveZeroWriteRetries = 0
                    self.txLock.unlock()
                    // Both protocols accept network state. V1 may wait for it
                    // before sending any traffic. Only peer bytes select the version.
                    self.sendActiveNetworkState(isMetered: true)
                }
            }
        }
    }

    public func stop() {
        sessionQueue.async {
            self.stopOnSessionQueue()
        }
    }

    private func stopOnSessionQueue(reason: CloseReason = .localStop) {
        guard !isStopped else { return }
        closeReason = reason
        isStopped = true
        txLock.lock()
        isOpen = false
        txLock.unlock()
        cancelUdpCleanupTimer()
        txStallWatchdogTimer?.cancel()
        txStallWatchdogTimer = nil

        natRouter?.shutdown()
        natRouter = nil

        for (_, flow) in udpFlows {
            flow.isClosed = true
            flow.isPausedForBackpressure = false
            flow.waitingTimerItem?.cancel()
            flow.waitingTimerItem = nil
            flow.fallbackTimerItem?.cancel()
            flow.fallbackTimerItem = nil
            flow.fallbackTimerDeadline = nil
            flow.pendingDatagrams.removeAll()
            flow.connection.stateUpdateHandler = nil
            flow.connection.cancel()
        }
        udpFlows.removeAll()
        pendingPulls.removeAll()
        dnsEndpointFailoverCounts.removeAll()
        loggedBlockedUdpFlows.removeAll()
        uidAppNames.removeAll()
        for streamId in Array(internalLoopbackStreams.keys) {
            removeLoopbackStream(streamId)
            purgeUnstartedTcpFrames(streamId: streamId)
        }
        isGlobalTxPausedForLoopback = false
        activeTcpStreams.removeAll()
        priorityTcpStreams.removeAll()
        loggedFirstTcpRx.removeAll()
        loggedFirstTcpTx.removeAll()
        loggedFirstTcpAck.removeAll()
        streamRxBytes.removeAll()
        streamTxBytes.removeAll()
        streamRxPackets.removeAll()
        streamTxPackets.removeAll()
        streamAckSent.removeAll()
        streamAckReceived.removeAll()
        tcpActiveStreams = 0
        publishMetrics(force: true)

        streamReader.reset()

        txLock.lock()
        _isChannelOpen = false
        txClosed = true
        txDrainScheduled = false
        txRetryScheduled = false
        pendingGlobalResume = false
        pendingFlowResumes.removeAll()
        resumeDrainScheduled = false
        lastBackpressureLogTime = nil
        suppressedBackpressureTransitions = 0
        lastFlowBackpressureLogTime = nil
        suppressedFlowBackpressureLogs = 0
        txScheduler.removeAll()
        txCoalescer.reset()
        let io = ioThread
        ioThread = nil
        txLock.unlock()

        Self.closeChannelStreams(channel, on: io)
        onClose()
    }

    private static func closeChannelStreams(_ channel: CBL2CAPChannel, on io: L2CAPRunLoopThread?) {
        let streams = [channel.inputStream as Stream?, channel.outputStream as Stream?].compactMap { $0 }
        let scheduled = io?.perform { [weak io] in
            for stream in streams {
                stream.remove(from: .current, forMode: .common)
                stream.delegate = nil
                stream.close()
            }
            io?.stop()
        } ?? false
        if !scheduled {
            for stream in streams {
                stream.delegate = nil
                stream.close()
            }
            io?.stop()
        }
    }

    // MARK: - StreamDelegate

    public func stream(_ aStream: Stream, handle eventCode: Stream.Event) {
        txLock.lock()
        if aStream === channel.outputStream {
            lastOutStreamEventCode = String(describing: eventCode)
            lastOutStreamEventUptime = ProcessInfo.processInfo.systemUptime
        }
        txLock.unlock()

        if eventCode.contains(.openCompleted) && aStream === channel.outputStream {
            drainTxBufferOnIO()
        }
        if eventCode.contains(.hasBytesAvailable), let input = aStream as? InputStream {
            readAvailableBytes(from: input)
        }
        if eventCode.contains(.hasSpaceAvailable) {
            drainTxBufferOnIO()
        }
        if eventCode.contains(.errorOccurred) || eventCode.contains(.endEncountered) {
            let errDesc = aStream.streamError?.localizedDescription
            let reason = Self.closeReasonFromEvent(eventCode)
            sessionQueue.async {
                if let errDesc = errDesc {
                    self.onLog("🔌 L2CAP V1 stream closed or channel failed: \(errDesc)")
                } else {
                    self.onLog("🔌 L2CAP V1 stream closed or channel failed")
                }
                self.stopOnSessionQueue(reason: reason)
            }
        }
    }

    private func readAvailableBytes(from input: InputStream) {
        guard input.hasBytesAvailable else { return }
        let maxLen = rxScratchBuffer.count
        var combined = Data()
        var totalRead = 0
        while totalRead < Self.maxRxDrainBytesPerPass && input.hasBytesAvailable {
            let remainingBudget = Self.maxRxDrainBytesPerPass - totalRead
            let readLen = min(maxLen, remainingBudget)
            let n = rxScratchBuffer.withUnsafeMutableBytes { rawBuf -> Int in
                guard let base = rawBuf.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return -1 }
                return input.read(base, maxLength: readLen)
            }
            if n > 0 {
                totalRead += n
                rxScratchBuffer.withUnsafeBytes { rawBuf in
                    if let base = rawBuf.baseAddress?.assumingMemoryBound(to: UInt8.self) {
                        combined.append(base, count: n)
                    }
                }
            } else if n == 0 {
                break
            } else {
                let errDesc = input.streamError?.localizedDescription ?? "unknown error"
                sessionQueue.async {
                    self.onLog("⚠️ [SysProxy V1] L2CAP RX read failed: \(errDesc)")
                }
                break
            }
        }
        if !combined.isEmpty {
            sessionQueue.async {
                self.processIncomingL2capBytes(combined)
            }
        }
        if totalRead >= Self.maxRxDrainBytesPerPass && input.hasBytesAvailable {
            txLock.lock()
            let closed = txClosed
            let io = ioThread
            txLock.unlock()
            if !closed {
                _ = io?.perform { [weak self] in
                    self?.readAvailableBytes(from: input)
                }
            }
        }
    }

    private func processIncomingL2capBytes(_ chunk: Data) {
        guard !isStopped else { return }
        let detecting = streamReader.detectedVersion == nil
        let packets = streamReader.append(chunk)
        if detecting, streamReader.isProtocolReady, streamReader.detectedVersion == .v1 {
            onLog("SysProxy V1 selected from native frame")
            onStateChange(true, true, "Wear OS SysProxy V1 active")
        }
        for packet in packets {
            handleIncomingPacket(packet)
        }
    }

    // A diagnostic pull specifies a UInt32 transfer size. Produce one bounded
    // frame at a time and yield to the same backpressure as application data.
    private var pendingPulls: [UInt32: UInt32] = [:]

    private func pumpPull(id: UInt32) {
        let key = GW7TxFlowKey.diagnostic(id)
        while let remaining = pendingPulls[id], remaining > 0, !isStopped {
            txLock.lock()
            let paused = txScheduler.isGlobalBackpressured || txScheduler.isFlowBackpressured(key)
            txLock.unlock()
            if paused { return }
            let size = min(remaining, 16_384)
            guard let frame = streamReader.pullResponse(id: id, size: size),
                  writeStream(frame, priority: .data(flowKey: key, isPriority: false)) else { break }
            pendingPulls[id] = remaining - size
        }
        pendingPulls.removeValue(forKey: id)
        txLock.lock()
        txScheduler.markFlowClosed(key)
        txLock.unlock()
    }

    // MARK: - Native packet dispatcher

    private func handleIncomingPacket(_ packet: GW7V1Packet) {
        guard !isStopped else { return }
        txLock.lock()
        lastRxFrameOpcode = Self.frameOpcode(for: packet, opcodes: opcodes)
        txLock.unlock()
        switch packet {
        case .pull(let id, let size):
            guard pendingPulls[id] == nil, pendingPulls.count < 4 else { return }
            pendingPulls[id] = size
            pumpPull(id: id)
        case .push, .pushData:
            break // Watch measures its own write throughput. No echo.
        case .handshake:
            onLog("SysProxy V1.5 hello (version 5)")
            guard writeStream(streamReader.encode(.handshakeAck), priority: .control) else {
                stopOnSessionQueue(reason: .streamError)
                return
            }
        case .handshakeDone:
            onLog("SysProxy V1.5 handshake completed")
            onStateChange(true, true, "Wear OS SysProxy V1.5 active")
            sendActiveNetworkState(isMetered: true)
        case .handshakeAck:
            break // Phone-to-Watch only
        case .ping:
            _ = writeStream(streamReader.encode(packet), priority: .control)
        case .udpV15(let source, let ip, let port, let payload):
            handleUdpDatagram(remoteIpv4: ip, remotePort: port, payload: payload, source: source)

        case .tcpConnect(let streamId, let dstIpv4, let dstPort, let uid):
            handleTcpConnect(streamId: streamId, dstIpv4: dstIpv4, dstPort: dstPort, uid: uid)

        case .close(let streamId):
            handleClose(streamId: streamId)

        case .tcpData(let streamId, let payload):
            handleTcpData(streamId: streamId, payload: payload)

        case .udpDatagram(let remoteIpv4, let remotePort, let payload):
            handleUdpDatagram(remoteIpv4: remoteIpv4, remotePort: remotePort, payload: payload)

        case .ack(let streamId):
            streamAckReceived[streamId, default: 0] += 1
            if loggedFirstTcpAck.insert(streamId).inserted && verboseStreamLogging {
                onLog("📩 [SysProxy V1 #\(streamId)] Received ACK (0x06)")
            }

        case .uidAppName(let uid, let appName):
            uidAppNames[uid] = appName
            if verboseStreamLogging {
                onLog("📱 [SysProxy V1] UID \(uid) -> \(appName)")
            }

        case .activeNetworkState(let networkId, let isMetered):
            onLog("📡 [SysProxy V1] Received ACTIVE_NETWORK_STATE (netId=\(networkId), metered=\(isMetered))")
        }
    }

    private func handleTcpConnect(streamId: UInt32, dstIpv4: Data, dstPort: UInt16, uid: UInt16) {
        removeLoopbackStream(streamId)
        clearStreamDiagnostics(for: streamId)
        purgeUnstartedTcpFrames(streamId: streamId)

        if dnsFastPathEnabled && dstPort == 853 {
            natRouter?.closeDirectStream(streamId: streamId, notifyCallback: false)
            if verboseStreamLogging {
                onLog("🚫 [SysProxy V1 #\(streamId)] Blocked DoT on port 853 (DNS Fast-Path) -> CLOSE")
            }
            let pkt = streamReader.encode(.close(streamId: streamId))
            _ = writeStream(pkt, priority: .close(streamId: streamId))
            return
        }

        activeTcpStreams.insert(streamId)

        if dstIpv4 == LDropBleConstants.loopbackIPv4 && dstPort == LDropBleConstants.loopbackPort {
            let writer = LoopbackWriter(session: self, id: streamId)
            guard let callbacks = internalLoopbackHandler?.handleLoopbackConnect(streamId: streamId, writer: writer) else {
                sendStreamClose(streamId: streamId)
                return
            }
            internalLoopbackStreams[streamId] = InternalLoopbackStream(writer: writer, callbacks: callbacks)
            return
        }

        let resolved = Self.resolveUpstreamEndpoint(ipBytes: dstIpv4, port: dstPort)
        let isPriority = Self.isPriorityDnsFlow(host: resolved.upstreamHost, port: resolved.upstreamPort)
        if isPriority {
            priorityTcpStreams.insert(streamId)
        }
        let appSuffix = uidAppNames[uid].map { " [\($0)]" } ?? " [uid=\(uid)]"

        if verboseStreamLogging {
            if resolved.isTrappedDns {
                onLog("🔀 [SysProxy V1 #\(streamId)] TCP_CONNECT\(appSuffix) \(resolved.originalHost):\(dstPort) -> \(resolved.upstreamHost):\(resolved.upstreamPort)")
            } else {
                onLog("🌐 [SysProxy V1 #\(streamId)] TCP_CONNECT\(appSuffix) \(resolved.upstreamHost):\(resolved.upstreamPort)")
            }
        }

        // Watch streams 0x03 immediately after 0x01 without waiting for a connect ACK.
        // Never send 0x02 on success (0x02 is CLOSE in GW7 V1); send 0x02 only on failure/close.
        natRouter?.openDirectStream(
            streamId: streamId,
            remoteHost: resolved.upstreamHost,
            remotePort: resolved.upstreamPort,
            isUDP: false,
            fallbackHost: resolved.isTrappedDns ? resolved.fallbackHost : nil,
            isPriority: isPriority,
            onConnected: { [weak self] success in
                guard let self = self, self.isOpen, self.activeTcpStreams.contains(streamId) else { return }
                if success {
                    if self.verboseStreamLogging {
                        self.onLog("✅ [SysProxy V1 #\(streamId)] TCP connected (\(resolved.upstreamHost):\(resolved.upstreamPort))")
                    }
                } else {
                    self.onLog("❌ [SysProxy V1 #\(streamId)] TCP connection failed (\(resolved.upstreamHost):\(resolved.upstreamPort))")
                    self.sendStreamClose(streamId: streamId)
                }
            },
            onAckReady: { [weak self] in
                self?.sendStreamAck(streamId: streamId)
            },
            onData: { [weak self] chunk in
                _ = self?.sendStreamData(streamId: streamId, data: chunk)
            },
            onClose: { [weak self] in
                guard let self = self, self.activeTcpStreams.contains(streamId) else { return }
                if self.verboseStreamLogging {
                    self.onLog("🔌 [SysProxy V1 #\(streamId)] TCP closed")
                }
                self.sendStreamClose(streamId: streamId)
            }
        )
    }

    private func handleTcpData(streamId: UInt32, payload: Data) {
        guard activeTcpStreams.contains(streamId) else { return }
        let loopback = internalLoopbackStreams[streamId]
        if !payload.isEmpty {
            // The HTTP layer reports adaptive activity so L Drop polling can stay idle.
            recordDataTraffic(bytes: payload.count, isControlOrDns: loopback != nil)
        }
        streamRxBytes[streamId, default: 0] += Int64(payload.count)
        streamRxPackets[streamId, default: 0] += 1
        if loggedFirstTcpRx.insert(streamId).inserted && verboseStreamLogging {
            onLog("📥 [SysProxy V1 #\(streamId)] First TCP RX from Watch (\(payload.count)B)")
        }
        if Self.shouldCreditInteractiveBurst(rxPayloadCount: payload.count) {
            txLock.lock()
            txScheduler.creditInteractiveBurst(for: .tcp(streamId))
            txLock.unlock()
            if loopback == nil { natRouter?.resumeDirectStream(streamId: streamId) }
        }
        if let loopback {
            loopback.callbacks.onData(payload)
            sendStreamAck(streamId: streamId)
            return
        }
        natRouter?.sendDirectStreamData(streamId: streamId, data: payload)
    }

    private func handleClose(streamId: UInt32) {
        let stats = streamStatsSummary(for: streamId)
        if verboseStreamLogging {
            onLog("🔌 [SysProxy V1 #\(streamId)] Received CLOSE (0x02) from Watch \(stats)")
        }
        let wasLoopback = removeLoopbackStream(streamId, closedByPeer: true)
        clearStreamDiagnostics(for: streamId)
        if !wasLoopback { natRouter?.closeDirectStream(streamId: streamId, notifyCallback: false) }
        purgeUnstartedTcpFrames(streamId: streamId)
    }

    @discardableResult
    private func removeLoopbackStream(_ streamId: UInt32, closedByPeer: Bool = false) -> Bool {
        guard let loopback = internalLoopbackStreams.removeValue(forKey: streamId) else { return false }
        loopback.isClosed = true
        loopback.pendingTxChunks.removeAll()
        loopback.pendingTxBytes = 0
        if closedByPeer, let onPeerClose = loopback.callbacks.onPeerClose {
            onPeerClose()
        } else {
            loopback.callbacks.onClose()
        }
        return true
    }

    private func writeLoopbackData(streamId: UInt32, data: Data) -> Bool {
        guard isOpen, let loopback = internalLoopbackStreams[streamId] else { return false }
        guard data.count <= 2 * LDropBleConstants.maxFramePayload - loopback.pendingTxBytes else {
            closeTcpFlowAfterTxFailure(streamId)
            return false
        }
        var remaining = data[...]
        while !remaining.isEmpty {
            let chunk = remaining.prefix(UserSpaceNatRouter.directTcpReceiveMaxLength)
            loopback.pendingTxChunks.append(Data(chunk))
            loopback.pendingTxBytes += chunk.count
            remaining = remaining.dropFirst(chunk.count)
        }
        let writable = drainLoopbackStream(loopback)
        loopback.waitingForWritable = !writable
        return writable
    }

    private func resumeLoopbackStream(_ loopback: InternalLoopbackStream) {
        guard drainLoopbackStream(loopback), loopback.waitingForWritable else { return }
        loopback.waitingForWritable = false
        loopback.callbacks.onWritable()
    }

    private func drainLoopbackStream(_ loopback: InternalLoopbackStream) -> Bool {
        while !loopback.isClosed, !loopback.isPaused, !isGlobalTxPausedForLoopback,
              let chunk = loopback.pendingTxChunks.first {
            guard sendStreamData(streamId: loopback.writer.id, data: chunk, deferOnBackpressure: true) else {
                loopback.isPaused = true
                scheduleLoopbackRetry(loopback)
                return false
            }
            guard !loopback.isClosed else { return false }
            loopback.pendingTxChunks.removeFirst()
            loopback.pendingTxBytes -= chunk.count
        }
        return !loopback.isClosed && !loopback.isPaused && !isGlobalTxPausedForLoopback
            && loopback.pendingTxChunks.isEmpty
    }

    private func scheduleLoopbackRetry(_ loopback: InternalLoopbackStream) {
        guard !loopback.retryScheduled else { return }
        loopback.retryScheduled = true
        // Retained TX storage can hit its hard limit between low-water notifications.
        sessionQueue.asyncAfter(deadline: .now() + .milliseconds(50)) { [weak self, weak loopback] in
            guard let self, let loopback, !loopback.isClosed else { return }
            loopback.retryScheduled = false
            guard loopback.isPaused else { return }
            if self.isGlobalTxPausedForLoopback {
                self.scheduleLoopbackRetry(loopback)
                return
            }
            self.txLock.lock()
            let flowPaused = self.txScheduler.isFlowBackpressured(.tcp(loopback.writer.id))
            self.txLock.unlock()
            guard !flowPaused else { return }
            loopback.isPaused = false
            self.resumeLoopbackStream(loopback)
        }
    }

    private func purgeUnstartedTcpFrames(streamId: UInt32) {
        var shouldProcessResumes = false
        txLock.lock()
        let purgeResult = txScheduler.purgeFlowOnRemoteClose(.tcp(streamId), stagedBytes: txCoalescer.pendingBytesCount)
        if !purgeResult.resumedFlows.isEmpty || purgeResult.resumedGlobal {
            shouldProcessResumes = recordBackpressureResumesLocked(
                flows: purgeResult.resumedFlows,
                resumedGlobal: purgeResult.resumedGlobal
            )
        }
        txLock.unlock()
        if shouldProcessResumes {
            processPendingBackpressureResumes()
        }
    }

    // MARK: - UDP Datagram Handling (0x04, no streamId)

    private static func makeUdpParameters(isDns: Bool) -> NWParameters {
        let params = NWParameters.udp
        if isDns {
            params.serviceClass = .responsiveData
        }
        return params
    }

    private static func parseDnsTxId(from payload: Data, isResponse: Bool) -> UInt16? {
        guard payload.count >= 12 else { return nil }
        let start = payload.startIndex
        guard ((payload[start + 2] & 0x80) != 0) == isResponse else { return nil }
        return (UInt16(payload[start]) << 8) | UInt16(payload[start + 1])
    }

    public static func parseDnsQuestionKey(from payload: Data, isResponse: Bool) -> Data? {
        guard parseDnsTxId(from: payload, isResponse: isResponse) != nil else { return nil }
        let start = payload.startIndex
        guard payload[start + 4] != 0 || payload[start + 5] != 0 else { return nil }

        var offset = 12
        var questionFieldsOffset: Int?
        var visitedOffsets = Set<Int>()
        var name = Data()
        while offset < payload.count {
            let length = Int(payload[start + offset])
            if length & 0xc0 == 0xc0 {
                guard offset + 1 < payload.count, visitedOffsets.count < 16,
                      visitedOffsets.insert(offset).inserted else { return nil }
                if questionFieldsOffset == nil {
                    questionFieldsOffset = offset + 2
                }
                let target = ((length & 0x3f) << 8) | Int(payload[start + offset + 1])
                guard target >= 12, target < payload.count else { return nil }
                offset = target
            } else if length == 0 {
                let fields = questionFieldsOffset ?? (offset + 1)
                guard fields + 4 <= payload.count else { return nil }
                name.append(0)
                name.append(contentsOf: payload[(start + fields)..<(start + fields + 4)])
                return name
            } else {
                guard length <= 63, offset + 1 + length <= payload.count,
                      name.count + 1 + length < 255 else { return nil }
                name.append(UInt8(length))
                for index in (offset + 1)..<(offset + 1 + length) {
                    let byte = payload[start + index]
                    name.append((65...90).contains(byte) ? byte + 32 : byte)
                }
                offset += 1 + length
            }
        }
        return nil
    }

    @discardableResult
    private func refreshDnsFailoverPathEpoch() -> UInt64 {
        let epoch = dnsCache.pathEpoch
        if dnsFailoverPathEpoch != epoch {
            dnsEndpointFailoverCounts.removeAll()
            dnsFailoverPathEpoch = epoch
        }
        return epoch
    }

    internal func dnsPathDidChange() {
        sessionQueue.async { [weak self] in
            self?.refreshDnsFailoverPathEpoch()
        }
    }

    private func syncDnsEndpointFailoverCount(for flow: UdpFlow) {
        guard flow.failoverState.isDnsUdp, flow.dnsPathEpoch == refreshDnsFailoverPathEpoch() else { return }
        let key = DnsEndpointFailoverKey(ipBytes: flow.originalIpBytes, port: flow.originalPort, pathEpoch: flow.dnsPathEpoch)
        let count = flow.failoverState.consecutiveFailoversWithoutReply
        dnsEndpointFailoverCounts[key] = count == 0 ? nil : count
    }

    private func handleUdpDatagram(remoteIpv4: Data, remotePort: UInt16, payload: Data, source: SysProxyUdpSource? = nil) {
        guard remoteIpv4.count == 4, !payload.isEmpty else { return }

        let resolved = Self.resolveUpstreamEndpoint(ipBytes: remoteIpv4, port: remotePort)
        let key = UdpFlowKey(remoteIpv4: remoteIpv4, remotePort: remotePort, source: source)
        if Self.shouldBlockUdpFlow(host: resolved.upstreamHost, port: resolved.upstreamPort, dnsFastPathEnabled: dnsFastPathEnabled) {
            let endpoint = UdpFlowKey(remoteIpv4: remoteIpv4, remotePort: remotePort, source: nil)
            if loggedBlockedUdpFlows.insert(endpoint).inserted {
                onLog("🚫 QUIC UDP blocked (\(resolved.originalHost):\(remotePort)) -> forcing TCP fallback")
            }
            return
        }

        guard let nwPort = NWEndpoint.Port(rawValue: resolved.upstreamPort) else {
            onLog("⚠️ [SysProxy V1 UDP] Invalid UDP port: \(resolved.upstreamPort)")
            return
        }

        let isDns = remotePort == 53 || resolved.upstreamPort == 53
        recordDataTraffic(bytes: isDns ? 0 : payload.count, isControlOrDns: isDns)
        udpBytesUp += Int64(payload.count)

        if dnsFastPathEnabled, resolved.upstreamPort == 53,
           let fastReply = GW7DnsResponseCache.synthesizeAaaaNoDataResponse(for: payload) ?? dnsCache.lookup(query: payload) {
            let flowKey = key.txKey
            let pkt = streamReader.encode(key.reply(fastReply))
            if writeStream(pkt, priority: .data(flowKey: flowKey, isPriority: true)) {
                if udpFlows[key] == nil {
                    txLock.lock()
                    txScheduler.markFlowClosed(flowKey)
                    txLock.unlock()
                }
                udpBytesDown += Int64(fastReply.count)
                publishMetrics()
                return
            }
        }

        let pathEpoch = refreshDnsFailoverPathEpoch()
        if let existing = udpFlows[key], resolved.upstreamPort == 53, existing.dnsPathEpoch != pathEpoch {
            closeUdpFlow(key: key, expectedFlow: existing)
        }
        let now = ProcessInfo.processInfo.systemUptime
        if let existing = udpFlows[key], !existing.isClosed,
           shouldRecycleIdleDnsUdpFlow(existing, now: now) {
            closeUdpFlow(key: key, expectedFlow: existing)
        }
        if let existing = udpFlows[key], !existing.isClosed {
            existing.lastActivity = now
            if !existing.hasLoggedFirstRx {
                existing.hasLoggedFirstRx = true
                if verboseStreamLogging {
                    let label = remotePort == 53 ? "DNS query" : "First RX"
                    onLog("📥 [SysProxy V1 UDP] \(label) -> \(resolved.originalHost):\(remotePort) (\(payload.count)B)")
                }
            }
            sendDatagramOnFlow(existing, payload: payload)
            publishMetrics()
            return
        }

        let endpoint = NWEndpoint.hostPort(host: NWEndpoint.Host(resolved.upstreamHost), port: nwPort)
        let udpParams = Self.makeUdpParameters(isDns: resolved.upstreamPort == 53)
        let connection = NWConnection(to: endpoint, using: udpParams)
        let failoverKey = DnsEndpointFailoverKey(ipBytes: remoteIpv4, port: remotePort, pathEpoch: pathEpoch)
        let flow = UdpFlow(
            key: key,
            originalIpBytes: remoteIpv4,
            originalPort: remotePort,
            originalHost: resolved.originalHost,
            upstreamHost: resolved.upstreamHost,
            upstreamPort: resolved.upstreamPort,
            fallbackHost: resolved.fallbackHost,
            dnsPathEpoch: pathEpoch,
            consecutiveFailoversWithoutReply: dnsEndpointFailoverCounts[failoverKey] ?? 0,
            connection: connection
        )
        udpFlows[key] = flow
        scheduleUdpCleanupIfNeeded(now: ProcessInfo.processInfo.systemUptime)

        if verboseStreamLogging {
            if resolved.isTrappedDns {
                onLog("🔀 [SysProxy V1 UDP] New DNS flow \(resolved.originalHost):\(remotePort) -> \(resolved.upstreamHost):\(resolved.upstreamPort)")
            } else {
                onLog("🌐 [SysProxy V1 UDP] New flow \(resolved.originalHost):\(remotePort)")
            }
        }
        flow.hasLoggedFirstRx = true
        if verboseStreamLogging {
            let rxLabel = remotePort == 53 ? "DNS query" : "First RX"
            onLog("📥 [SysProxy V1 UDP] \(rxLabel) -> \(resolved.originalHost):\(remotePort) (\(payload.count)B)")
        }

        publishMetrics()
        startUdpConnection(flow: flow, connection: connection, initialDatagrams: [payload])
    }

    private func startUdpConnection(
        flow: UdpFlow,
        connection: NWConnection,
        initialDatagrams: [Data],
        armFallbackTimers: Bool = true
    ) {
        flow.isReady = false
        flow.isReceivePending = false
        flow.isPausedForBackpressure = false
        for datagram in initialDatagrams {
            flow.pendingDatagrams.append(datagram)
            if armFallbackTimers {
                armDnsFallbackTimerIfNeeded(for: flow, datagram: datagram)
            }
        }

        connection.stateUpdateHandler = { [weak self, weak flow, weak connection] state in
            guard let self = self, let flow = flow, let connection = connection,
                  !flow.isClosed, flow.connection === connection else { return }
            switch state {
            case .ready:
                flow.waitingTimerItem?.cancel()
                flow.waitingTimerItem = nil
                flow.isReady = true
                flow.lastActivity = ProcessInfo.processInfo.systemUptime
                let queued = flow.pendingDatagrams.drainAll()
                for datagram in queued {
                    self.writeDatagram(datagram, to: connection, flow: flow)
                }
                let flowKey = flow.key.txKey
                let isPriority = Self.isPriorityDnsFlow(host: flow.upstreamHost, port: flow.upstreamPort)
                self.txLock.lock()
                let backpressured = self.txScheduler.shouldPauseUdpReads(for: flowKey, isPriority: isPriority)
                self.txLock.unlock()
                if backpressured {
                    flow.isPausedForBackpressure = true
                } else {
                    self.receiveUdpDatagrams(flow: flow, connection: connection)
                }

            case .waiting(let error):
                flow.isReady = false
                if Self.shouldHandleUdpWaitingErrorImmediately(error, failoverState: flow.failoverState) {
                    self.handleUdpConnectionError(error, flow: flow)
                } else if flow.waitingTimerItem == nil {
                    let item = DispatchWorkItem { [weak self, weak flow, weak connection] in
                        guard let self = self, let flow = flow, let connection = connection,
                              !flow.isClosed, !flow.isReady, flow.connection === connection else { return }
                        if self.streamReader.detectedVersion == .v1, flow.originalPort == 53, flow.key.source == nil {
                            self.handleUdpConnectionError(.posix(.ETIMEDOUT), flow: flow)
                        } else {
                            self.closeUdpFlow(key: flow.key, expectedFlow: flow)
                        }
                    }
                    flow.waitingTimerItem = item
                    self.sessionQueue.asyncAfter(deadline: .now() + Self.udpWaitingTimeoutSeconds, execute: item)
                }

            case .failed(let error):
                self.handleUdpConnectionError(error, flow: flow)

            case .cancelled:
                if flow.connection === connection {
                    self.closeUdpFlow(key: flow.key, expectedFlow: flow)
                }

            default:
                break
            }
        }

        connection.start(queue: sessionQueue)
    }

    private func sendDatagramOnFlow(_ flow: UdpFlow, payload: Data) {
        armDnsFallbackTimerIfNeeded(for: flow, datagram: payload)
        if flow.isReady {
            writeDatagram(payload, to: flow.connection, flow: flow)
        } else {
            flow.pendingDatagrams.append(payload)
        }
    }

    private func writeDatagram(_ payload: Data, to connection: NWConnection, flow: UdpFlow) {
        connection.send(content: payload, completion: .contentProcessed { [weak self, weak flow, weak connection] error in
            guard let self = self, let flow = flow, let connection = connection,
                  !flow.isClosed, flow.connection === connection else { return }
            if let error = error {
                self.handleUdpConnectionError(error, flow: flow, failedPayload: payload)
            }
        })
    }

    internal static func shouldHandleUdpWaitingErrorImmediately(_ error: NWError, failoverState: GW7DnsFailoverState) -> Bool {
        UserSpaceNatRouter.isImmediateFailureWaitingError(error) || failoverState.canFailoverNow()
    }

    private func handleUdpConnectionError(_ error: NWError, flow: UdpFlow, failedPayload: Data? = nil) {
        onLog("⚠️ [SysProxy V1 UDP] Error from \(flow.upstreamHost):\(flow.upstreamPort): \(error.localizedDescription)")
        if flow.key.source == nil, isOpen, !isStopped, flow.dnsPathEpoch == dnsCache.pathEpoch {
            let queries = flow.failoverState.takeTerminalV1DNSQueries(
                version: streamReader.detectedVersion, remotePort: flow.originalPort
            )
            for query in queries {
                let frame = streamReader.udpFailure(source: nil, remoteIpv4: flow.originalIpBytes,
                                                    remotePort: flow.originalPort, payload: query)
                _ = writeStream(frame, priority: .data(flowKey: flow.key.txKey, isPriority: true))
            }
        }
        if flow.failoverState.canFailoverNow() {
            fallbackUdpFlowToSecondary(flow: flow)
        } else {
            if let source = flow.key.source, let failed = failedPayload ?? flow.pendingDatagrams.items.first {
                let failure = streamReader.udpFailure(source: source, remoteIpv4: flow.originalIpBytes,
                                                      remotePort: flow.originalPort, payload: failed)
                _ = writeStream(failure, priority: .data(flowKey: flow.key.txKey, isPriority: false))
            }
            closeUdpFlow(key: flow.key, expectedFlow: flow)
        }
    }

    private func armDnsFallbackTimerIfNeeded(for flow: UdpFlow, datagram: Data) {
        guard flow.failoverState.fallbackHost != nil else { return }
        let now = ProcessInfo.processInfo.systemUptime
        let isDnsUdp = flow.failoverState.isDnsUdp
        flow.failoverState.armQuery(
            datagram: datagram,
            txId: isDnsUdp ? Self.parseDnsTxId(from: datagram, isResponse: false) : nil,
            now: now,
            timeout: isDnsUdp ? Self.dnsUdpFallbackTimeoutSeconds : Self.trappedDnsTimeoutSeconds
        )
        rescheduleDnsFallbackTimer(for: flow, now: now)
    }

    private func rescheduleDnsFallbackTimer(for flow: UdpFlow, now: TimeInterval = ProcessInfo.processInfo.systemUptime) {
        guard let earliestDeadline = flow.failoverState.earliestDeadline(now: now) else {
            flow.fallbackTimerItem?.cancel()
            flow.fallbackTimerItem = nil
            flow.fallbackTimerDeadline = nil
            return
        }
        if flow.fallbackTimerDeadline == earliestDeadline, flow.fallbackTimerItem != nil {
            return
        }
        flow.fallbackTimerItem?.cancel()
        flow.fallbackTimerDeadline = earliestDeadline
        let delay = max(0.0, earliestDeadline - now)
        let item = DispatchWorkItem { [weak self, weak flow] in
            guard let self = self, let flow = flow, !flow.isClosed,
                  flow.fallbackTimerDeadline == earliestDeadline else { return }
            flow.fallbackTimerItem = nil
            flow.fallbackTimerDeadline = nil
            let now = ProcessInfo.processInfo.systemUptime
            guard let deadline = flow.failoverState.earliestDeadline(now: now) else { return }
            guard deadline <= now else {
                self.rescheduleDnsFallbackTimer(for: flow, now: now)
                return
            }
            self.onLog("⏱️ [SysProxy V1 UDP] Timed out at \(flow.upstreamHost):\(flow.upstreamPort); falling back to alternate DNS")
            self.fallbackUdpFlowToSecondary(flow: flow)
        }
        flow.fallbackTimerItem = item
        sessionQueue.asyncAfter(deadline: .now() + delay, execute: item)
    }

    private func fallbackUdpFlowToSecondary(flow: UdpFlow) {
        let now = ProcessInfo.processInfo.systemUptime
        guard !flow.isClosed, let port = NWEndpoint.Port(rawValue: flow.upstreamPort),
              let transition = flow.failoverState.triggerFailover(now: now) else { return }

        syncDnsEndpointFailoverCount(for: flow)
        flow.waitingTimerItem?.cancel()
        flow.waitingTimerItem = nil
        flow.pendingDatagrams.removeAll()
        flow.connection.stateUpdateHandler = nil
        flow.connection.cancel()

        let udpParams = Self.makeUdpParameters(isDns: flow.failoverState.isDnsUdp)
        let host = NWEndpoint.Host(transition.newUpstreamHost)
        let endpoint = NWEndpoint.hostPort(host: host, port: port)
        let newConnection = NWConnection(to: endpoint, using: udpParams)
        flow.connection = newConnection
        flow.lastActivity = now

        onLog("🔄 [SysProxy V1 UDP] Fallback DNS (\(transition.replayDatagrams.count) datagrams): \(flow.originalHost):\(flow.originalPort) -> \(transition.newUpstreamHost):\(flow.upstreamPort)")
        startUdpConnection(
            flow: flow,
            connection: newConnection,
            initialDatagrams: transition.replayDatagrams,
            armFallbackTimers: false
        )
        rescheduleDnsFallbackTimer(for: flow)
    }

    private func receiveUdpDatagrams(flow: UdpFlow, connection: NWConnection) {
        guard !flow.isClosed, flow.isReady, !flow.isReceivePending,
              !flow.isPausedForBackpressure, flow.connection === connection else { return }

        flow.isReceivePending = true
        connection.receiveMessage { [weak self, weak flow, weak connection] content, _, isComplete, error in
            guard let self = self, let flow = flow, let connection = connection,
                  !flow.isClosed, flow.connection === connection else { return }
            flow.isReceivePending = false

            if let content = content, !content.isEmpty {
                let now = ProcessInfo.processInfo.systemUptime
                flow.lastActivity = now
                let isDnsUdp = flow.failoverState.isDnsUdp
                self.recordDataTraffic(bytes: isDnsUdp ? 0 : content.count, isControlOrDns: isDnsUdp, at: now)

                self.udpBytesDown += Int64(content.count)
                let txId = isDnsUdp ? Self.parseDnsTxId(from: content, isResponse: true) : nil
                let shouldCache = flow.failoverState.markResponseReceived(
                    txId: txId,
                    questionKey: isDnsUdp ? Self.parseDnsQuestionKey(from: content, isResponse: true) : nil,
                    isResponsePacket: !isDnsUdp || txId != nil,
                    now: now,
                    retireRetransmissions: flow.key.source == nil && self.streamReader.detectedVersion == .v1
                )
                if isDnsUdp && shouldCache {
                    self.syncDnsEndpointFailoverCount(for: flow)
                    self.dnsCache.store(response: content, pathEpoch: flow.dnsPathEpoch)
                }
                self.rescheduleDnsFallbackTimer(for: flow, now: now)

                if !flow.hasLoggedFirstTx {
                    flow.hasLoggedFirstTx = true
                    if self.verboseStreamLogging {
                        let label = flow.originalPort == 53 ? "DNS response" : "First TX"
                        self.onLog("📤 [SysProxy V1 UDP] \(label) <- \(flow.originalHost):\(flow.originalPort) (\(content.count)B)")
                    }
                }

                // Preserve the original tuple, including the local socket for 0x0E.
                let flowKey = flow.key.txKey
                let isPriority = Self.isPriorityDnsFlow(host: flow.upstreamHost, port: flow.upstreamPort)
                let pkt = self.streamReader.encode(flow.key.reply(content))
                _ = self.writeStream(pkt, priority: .data(flowKey: flowKey, isPriority: isPriority))
                self.publishMetrics()
            }

            if let error = error {
                self.handleUdpConnectionError(error, flow: flow)
            } else {
                switch GW7ReceiveDisposition.evaluate(isUDP: true, isComplete: isComplete, hasError: false) {
                case .close:
                    self.closeUdpFlow(key: flow.key, expectedFlow: flow)
                case .continueReceiving:
                    let flowKey = flow.key.txKey
                    let isPriority = Self.isPriorityDnsFlow(host: flow.upstreamHost, port: flow.upstreamPort)
                    self.txLock.lock()
                    let backpressured = self.txScheduler.shouldPauseUdpReads(for: flowKey, isPriority: isPriority)
                    self.txLock.unlock()
                    if backpressured {
                        flow.isPausedForBackpressure = true
                        return
                    }
                    self.receiveUdpDatagrams(flow: flow, connection: connection)
                }
            }
        }
    }

    private func closeUdpFlow(key: UdpFlowKey, expectedFlow: UdpFlow? = nil) {
        if let expectedFlow = expectedFlow, udpFlows[key] !== expectedFlow {
            expectedFlow.isClosed = true
            expectedFlow.waitingTimerItem?.cancel()
            expectedFlow.waitingTimerItem = nil
            expectedFlow.fallbackTimerItem?.cancel()
            expectedFlow.fallbackTimerItem = nil
            expectedFlow.fallbackTimerDeadline = nil
            expectedFlow.pendingDatagrams.removeAll()
            expectedFlow.connection.stateUpdateHandler = nil
            expectedFlow.connection.cancel()
            return
        }
        if let flow = udpFlows.removeValue(forKey: key) {
            if udpFlows.isEmpty {
                cancelUdpCleanupTimer()
            }
            flow.isClosed = true
            flow.waitingTimerItem?.cancel()
            flow.waitingTimerItem = nil
            flow.fallbackTimerItem?.cancel()
            flow.fallbackTimerItem = nil
            flow.fallbackTimerDeadline = nil
            flow.pendingDatagrams.removeAll()
            flow.connection.stateUpdateHandler = nil
            flow.connection.cancel()
            txLock.lock()
            txScheduler.markFlowClosed(flow.key.txKey)
            txLock.unlock()
            publishMetrics()
        }
    }

    // MARK: - Outbound Transmission

    public func sendData(streamId: UInt32, data: Data) {
        sessionQueue.async {
            _ = self.sendStreamData(streamId: streamId, data: data)
        }
    }

    public func sendClose(streamId: UInt32) {
        sessionQueue.async {
            self.sendStreamClose(streamId: streamId)
        }
    }

    @discardableResult
    private func sendStreamData(streamId: UInt32, data: Data, deferOnBackpressure: Bool = false) -> Bool {
        guard isOpen, activeTcpStreams.contains(streamId), !data.isEmpty else { return true }

        let flowKey = GW7TxFlowKey.tcp(streamId)
        let isPriority = priorityTcpStreams.contains(streamId)
        let priority = GW7FairTxScheduler.Priority.data(flowKey: flowKey, isPriority: isPriority)
        txLock.lock()
        let activeDataFlows = txScheduler.queuedDataFlowCount(including: flowKey)
        let isInteractiveFlow = isPriority || txScheduler.isFlowInteractive(flowKey)
        let framePayloadLimit = Self.effectiveTcpFramePayloadBytes(
            activeStreamCount: activeDataFlows,
            isInteractiveFlow: isInteractiveFlow
        )
        let frameCount = (data.count - 1) / framePayloadLimit + 1
        let mustDefer = deferOnBackpressure && !txCoalescer.canEnqueue(
            byteCount: data.count + frameCount * SysProxyV1StreamReader.tcpDataHeaderBytes,
            priority: priority,
            scheduler: txScheduler
        )
        txLock.unlock()
        // This session queue owns all enqueues. The I/O queue can only free scheduler capacity
        // before the frames below are enqueued, so the entire socket read fits or none is queued.
        if mustDefer { return false }

        recordDataTraffic(bytes: data.count, isControlOrDns: internalLoopbackStreams[streamId] != nil)
        // This log records submission to the TX queue, not a completed L2CAP write.
        if loggedFirstTcpTx.insert(streamId).inserted && verboseStreamLogging {
            onLog("📤 [SysProxy V1 #\(streamId)] First TCP TX to Watch (\(data.count)B)")
        }

        var offset = data.startIndex
        while offset < data.endIndex {
            let remaining = data.distance(from: offset, to: data.endIndex)
            let chunkLen = min(remaining, framePayloadLimit)
            let nextOffset = data.index(offset, offsetBy: chunkLen)
            let pkt = streamReader.encodeTcpData(streamId: streamId, payload: data[offset..<nextOffset])
            guard writeStream(pkt, priority: priority) else {
                closeTcpFlowAfterTxFailure(streamId)
                return true
            }
            streamTxBytes[streamId, default: 0] += Int64(chunkLen)
            streamTxPackets[streamId, default: 0] += 1
            offset = nextOffset
        }
        return true
    }

    private func closeTcpFlowAfterTxFailure(_ streamId: UInt32) {
        onLog("⚠️ [SysProxy V1 #\(streamId)] Could not queue TCP data; closing flow")
        let wasLoopback = removeLoopbackStream(streamId)
        purgeUnstartedTcpFrames(streamId: streamId)
        if !wasLoopback { natRouter?.closeDirectStream(streamId: streamId) }
        if activeTcpStreams.contains(streamId) {
            sendStreamClose(streamId: streamId)
        }
    }

    private func sendStreamAck(streamId: UInt32) {
        guard isOpen, activeTcpStreams.contains(streamId) else { return }
        let pkt = streamReader.encode(.ack(streamId: streamId))
        if writeStream(pkt, priority: .control) {
            streamAckSent[streamId, default: 0] += 1
        }
    }

    private func sendActiveNetworkState(networkId: UInt32 = 0, isMetered: Bool = false) {
        let netState = streamReader.encode(.activeNetworkState(networkId: networkId, isMetered: isMetered))
        let hex = netState.map { String(format: "%02X", $0) }.joined(separator: " ")
        onLog("📡 [SysProxy V1] Sending ACTIVE_NETWORK_STATE (isMetered=\(isMetered): \(hex))")
        _ = writeStream(netState, priority: .control)
    }

    private func sendStreamClose(streamId: UInt32) {
        guard activeTcpStreams.contains(streamId) else { return }
        let stats = streamStatsSummary(for: streamId)
        if removeLoopbackStream(streamId) { purgeUnstartedTcpFrames(streamId: streamId) }
        clearStreamDiagnostics(for: streamId)
        guard isOpen else { return }
        if verboseStreamLogging {
            onLog("🔌 [SysProxy V1 #\(streamId)] Sent CLOSE (0x02) \(stats)")
        }
        let pkt = streamReader.encode(.close(streamId: streamId))
        _ = writeStream(pkt, priority: .close(streamId: streamId))
    }

    private func streamStatsSummary(for streamId: UInt32) -> String {
        let rxBytes = streamRxBytes[streamId] ?? 0
        let rxPackets = streamRxPackets[streamId] ?? 0
        let txBytes = streamTxBytes[streamId] ?? 0
        let txPackets = streamTxPackets[streamId] ?? 0
        let ackSent = streamAckSent[streamId] ?? 0
        let ackRecv = streamAckReceived[streamId] ?? 0
        return "(RX=\(rxBytes)B/\(rxPackets)p, TX=\(txBytes)B/\(txPackets)p, ACK=↑\(ackSent)/↓\(ackRecv))"
    }

    private func clearStreamDiagnostics(for streamId: UInt32) {
        activeTcpStreams.remove(streamId)
        priorityTcpStreams.remove(streamId)
        loggedFirstTcpRx.remove(streamId)
        loggedFirstTcpTx.remove(streamId)
        loggedFirstTcpAck.remove(streamId)
        streamRxBytes.removeValue(forKey: streamId)
        streamTxBytes.removeValue(forKey: streamId)
        streamRxPackets.removeValue(forKey: streamId)
        streamTxPackets.removeValue(forKey: streamId)
        streamAckSent.removeValue(forKey: streamId)
        streamAckReceived.removeValue(forKey: streamId)
    }

    private func publishMetrics(force: Bool = false) {
        let totalActive = tcpActiveStreams + udpFlows.count
        let now = ProcessInfo.processInfo.systemUptime
        if force || totalActive != lastPublishedActiveStreams || (now - lastMetricsPublishTime) >= 0.25 {
            lastPublishedActiveStreams = totalActive
            lastMetricsPublishTime = now
            let totalDown = tcpBytesDown + udpBytesDown
            let totalUp = tcpBytesUp + udpBytesUp
            onMetrics(totalActive, totalDown, totalUp, -1)
        }
    }

    // MARK: - Stream TX / Backpressure

    /// Must be called while holding `txLock`.
    private func consumeBackpressureLogMessageLocked(_ baseMessage: String) -> String? {
        let now = ProcessInfo.processInfo.systemUptime
        let shouldEmit: Bool
        if let lastTime = lastBackpressureLogTime {
            shouldEmit = (now - lastTime) >= Self.backpressureLogThrottleSeconds
        } else {
            shouldEmit = true
        }
        if shouldEmit {
            let suppressed = suppressedBackpressureTransitions
            suppressedBackpressureTransitions = 0
            lastBackpressureLogTime = now
            if suppressed > 0 {
                return "\(baseMessage) (+\(suppressed) suppressed)"
            }
            return baseMessage
        }
        suppressedBackpressureTransitions += 1
        return nil
    }

    private static func describeFlowKey(_ flowKey: GW7TxFlowKey) -> String {
        switch flowKey {
        case .tcp(let sid):
            return "#\(sid)"
        case .diagnostic(let id):
            return "Diagnostic \(id)"
        case .udp(let ip, let port, _):
            return "UDP \(GW7V1Packet.formatIPv4(ip)):\(port)"
        }
    }

    /// Must be called while holding `txLock`.
    private func consumeFlowBackpressureLogMessageLocked(_ baseMessage: String, isOff: Bool = false) -> String? {
        let now = ProcessInfo.processInfo.systemUptime
        let lastTime = isOff ? lastFlowBackpressureOffLogTime : lastFlowBackpressureLogTime
        let shouldEmit: Bool
        if let lastTime = lastTime {
            shouldEmit = (now - lastTime) >= Self.flowBackpressureLogThrottleSeconds
        } else {
            shouldEmit = true
        }
        if shouldEmit {
            let suppressed: Int
            if isOff {
                suppressed = suppressedFlowBackpressureOffLogs
                suppressedFlowBackpressureOffLogs = 0
                lastFlowBackpressureOffLogTime = now
            } else {
                suppressed = suppressedFlowBackpressureLogs
                suppressedFlowBackpressureLogs = 0
                lastFlowBackpressureLogTime = now
            }
            if suppressed > 0 {
                return "\(baseMessage) (+\(suppressed) suppressed)"
            }
            return baseMessage
        }
        if isOff {
            suppressedFlowBackpressureOffLogs += 1
        } else {
            suppressedFlowBackpressureLogs += 1
        }
        return nil
    }

    /// Must be called while holding `txLock`.
    private func recordBackpressureResumesLocked(flows: [GW7TxFlowKey], resumedGlobal: Bool) -> Bool {
        for flowKey in flows {
            pendingFlowResumes.insert(flowKey)
        }
        if resumedGlobal {
            pendingGlobalResume = true
        }
        guard !resumeDrainScheduled else { return false }
        resumeDrainScheduled = true
        return true
    }

    private func writeStream(_ data: Data, priority: GW7FairTxScheduler.Priority) -> Bool {
        guard !data.isEmpty else { return true }

        var pausedFlow: GW7TxFlowKey?
        var shouldPauseGlobal = false
        var flowPauseLogMessage: String?
        var globalPauseLogMessage: String?
        var shouldScheduleDrain = false

        txLock.lock()
        guard !txClosed, channel.outputStream != nil else {
            txLock.unlock()
            return false
        }
        let wasEmpty = !txScheduler.hasPendingBytes && !txCoalescer.hasPendingBytes
        guard let enqueueResult = txCoalescer.enqueue(data, priority: priority, into: &txScheduler) else {
            txLock.unlock()
            switch priority {
            case .data:
                // A rejected UDP datagram stays whole. The TCP caller closes its flow.
                break
            case .control, .close:
                onLog("⚠️ [SysProxy V1] TX control budget exhausted; reconnecting L2CAP")
                stopOnSessionQueue(reason: .streamError)
            }
            return false
        }
        if let opcode = data.first {
            lastTxFrameOpcode = opcode
        }
        let becameNonempty = wasEmpty && (txScheduler.hasPendingBytes || txCoalescer.hasPendingBytes)
        if becameNonempty {
            lastTxProgressUptime = ProcessInfo.processInfo.systemUptime
            txStallDiagnosticsLogged = false
        }
        if let flowKey = enqueueResult.pausedFlow {
            pendingFlowResumes.remove(flowKey)
            pausedFlow = flowKey
            let flowDesc = Self.describeFlowKey(flowKey)
            flowPauseLogMessage = consumeFlowBackpressureLogMessageLocked(
                "⚠️ [SysProxy V1] Per-flow TX backpressure ON (\(flowDesc), flowBuf=\(txScheduler.pendingBytes(for: flowKey))B, total=\(txScheduler.totalDataBytes)B)"
            )
        }
        if enqueueResult.pausedGlobal {
            pendingGlobalResume = false
            shouldPauseGlobal = true
            globalPauseLogMessage = consumeBackpressureLogMessageLocked(
                "⚠️ [SysProxy V1] L2CAP TX global backpressure ON (buffer=\(txScheduler.totalQueuedBytes + txCoalescer.pendingBytesCount)B)"
            )
        }
        if !txDrainScheduled && (!txRetryScheduled || (becameNonempty && txPacer != nil)) {
            txDrainScheduled = true
            shouldScheduleDrain = true
        }
        txLock.unlock()

        if becameNonempty {
            armTxStallWatchdog(after: Self.txStallTimeoutSeconds)
        }
        if let flowPauseLogMessage = flowPauseLogMessage {
            onLog(flowPauseLogMessage)
        }
        if let globalPauseLogMessage = globalPauseLogMessage {
            onLog(globalPauseLogMessage)
        }
        if let pausedFlow = pausedFlow {
            switch pausedFlow {
            case .tcp(let streamId):
                if let loopback = internalLoopbackStreams[streamId] { loopback.isPaused = true }
                else { natRouter?.setDirectStreamPaused(streamId: streamId, paused: true) }
            case .diagnostic:
                break
            case .udp(let remoteIpv4, let remotePort, let source):
                let udpKey = UdpFlowKey(remoteIpv4: remoteIpv4, remotePort: remotePort, source: source)
                udpFlows[udpKey]?.isPausedForBackpressure = true
            }
        }
        if shouldPauseGlobal {
            isGlobalTxPausedForLoopback = true
            natRouter?.setDirectStreamsPaused(true)
        }
        if shouldScheduleDrain {
            scheduleDrainOnIO()
        }
        return true
    }

    private func scheduleDrainOnIO() {
        txLock.lock()
        let io = ioThread
        txLock.unlock()
        let scheduled = io?.perform { [weak self] in
            self?.drainTxBufferOnIO()
        } ?? false
        if !scheduled {
            txLock.lock()
            txDrainScheduled = false
            txLock.unlock()
        }
    }

    private func drainTxBufferOnIO() {
        guard !isDrainingTxOnIO else { return }
        isDrainingTxOnIO = true
        defer { isDrainingTxOnIO = false }

        var shouldScheduleResume = false
        var shouldScheduleRetry = false
        var zeroWrite = false
        var didPacedWrite = false
        var retryDelay: TimeInterval = Self.zeroWriteRetryDelaysSeconds[0]
        var streamWriteError: Error?
        var shouldStopOnError = false

        txLock.lock()
        txDrainScheduled = false
        guard !txClosed, let out = channel.outputStream else {
            txCoalescer.reset()
            txLock.unlock()
            return
        }

        let status = out.streamStatus
        var finalStatus = status
        if status == .error || status == .closed {
            streamWriteError = out.streamError
            shouldStopOnError = true
            txLock.unlock()
        } else if status != .open {
            txLock.unlock()
        } else {
            while out.streamStatus == .open && out.hasSpaceAvailable {
                if let pacer = txPacer, pacer.remainingDelay(now: ProcessInfo.processInfo.systemUptime) > 0 {
                    break
                }
                let stageResult = txCoalescer.stage(from: &txScheduler)
                if !stageResult.resumedFlows.isEmpty || stageResult.resumedGlobal {
                    if recordBackpressureResumesLocked(
                        flows: stageResult.resumedFlows,
                        resumedGlobal: stageResult.resumedGlobal
                    ) {
                        shouldScheduleResume = true
                    }
                }

                guard let chunkToWrite = txCoalescer.peekStagedSlice(), !chunkToWrite.isEmpty else {
                    break
                }

                guard out.streamStatus == .open, out.hasSpaceAvailable else {
                    break
                }
                let writeLength = txPacer?.writeLength(stagedCount: chunkToWrite.count) ?? chunkToWrite.count
                txLock.unlock()

                let written = chunkToWrite.withUnsafeBytes { rawBuf -> Int in
                    guard let base = rawBuf.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return 0 }
                    return out.write(base, maxLength: writeLength)
                }

                txLock.lock()
                lastTxWriteResult = written
                if txClosed {
                    txCoalescer.reset()
                    break
                }

                if written > 0 {
                    lastTxProgressUptime = ProcessInfo.processInfo.systemUptime
                    consecutiveZeroWriteRetries = 0
                    txCoalescer.consumeStaged(bytes: written)
                    if txScheduler.resumeGlobalIfDrained(stagedBytes: txCoalescer.pendingBytesCount),
                       recordBackpressureResumesLocked(flows: [], resumedGlobal: true) {
                        shouldScheduleResume = true
                    }
                    if txPacer != nil {
                        txPacer?.didWrite(now: lastTxProgressUptime)
                        didPacedWrite = true
                        break
                    }
                } else if written == 0 {
                    zeroWrite = true
                    let hasPending = txScheduler.hasPendingBytes || txCoalescer.hasPendingBytes
                    if out.hasSpaceAvailable && hasPending && !txRetryScheduled {
                        let idx = min(consecutiveZeroWriteRetries, Self.zeroWriteRetryDelaysSeconds.count - 1)
                        retryDelay = Self.zeroWriteRetryDelaysSeconds[idx]
                        consecutiveZeroWriteRetries = min(idx + 1, Self.zeroWriteRetryDelaysSeconds.count - 1)
                        txRetryScheduled = true
                        shouldScheduleRetry = true
                    }
                    break
                } else {
                    streamWriteError = out.streamError
                    shouldStopOnError = true
                    break
                }
            }
            if !txClosed {
                finalStatus = out.streamStatus
                if finalStatus == .error || finalStatus == .closed {
                    streamWriteError = out.streamError
                    shouldStopOnError = true
                }
            }
            txLock.unlock()
        }

        if shouldStopOnError {
            let errDesc = streamWriteError?.localizedDescription ?? "stream error"
            sessionQueue.async { [weak self] in
                guard let self = self else { return }
                self.onLog("❌ [SysProxy V1] L2CAP TX write failed: \(errDesc)")
                self.stopOnSessionQueue(reason: .streamError)
            }
            return
        }

        txLock.lock()
        let hasPending = !txClosed && (txScheduler.hasPendingBytes || txCoalescer.hasPendingBytes)
        let shouldScheduleFallback = Self.shouldScheduleTxFallback(
            status: finalStatus,
            hasSpaceAvailable: out.hasSpaceAvailable,
            hasPending: hasPending,
            txRetryScheduled: txRetryScheduled,
            txClosed: txClosed
        )
        let pacingDelay = txPacer?.remainingDelay(now: ProcessInfo.processInfo.systemUptime) ?? 0
        if (hasPending || (didPacedWrite && txRetryScheduled)),
           didPacedWrite || (!txRetryScheduled && pacingDelay > 0) {
            // A writable callback may have made progress while an older retry was armed.
            // Replace that timer with the pacing deadline on the same I/O run loop.
            retryDelay = pacingDelay
            txRetryScheduled = true
            shouldScheduleRetry = true
        } else if shouldScheduleFallback {
            retryDelay = Self.txFallbackRetryDelaySeconds
            txRetryScheduled = true
            shouldScheduleRetry = true
        }
        let isBlocked = hasPending && (finalStatus != .open || !out.hasSpaceAvailable || zeroWrite)
        if !isBlocked {
            txStallDiagnosticsLogged = false
        }
        let shouldLogStall = isBlocked && !txStallDiagnosticsLogged
        if shouldLogStall {
            txStallDiagnosticsLogged = true
        }
        txLock.unlock()

        if shouldScheduleRetry {
            txLock.lock()
            let io = ioThread
            txLock.unlock()
            let scheduled = io?.perform(after: retryDelay) { [weak self] in
                guard let self = self else { return }
                self.txLock.lock()
                self.txRetryScheduled = false
                guard !self.txClosed else {
                    self.txLock.unlock()
                    return
                }
                let hasPending = self.txScheduler.hasPendingBytes || self.txCoalescer.hasPendingBytes
                let shouldSchedule = hasPending && !self.txDrainScheduled
                if shouldSchedule {
                    self.txDrainScheduled = true
                }
                self.txLock.unlock()
                if shouldSchedule {
                    self.drainTxBufferOnIO()
                }
            } ?? false
            if !scheduled {
                txLock.lock()
                txRetryScheduled = false
                txLock.unlock()
            }
        }

        if shouldLogStall {
            txLock.lock()
            let diagnostics = txDiagnosticsLocked()
            txLock.unlock()
            onLog("⚠️ [SysProxy V1] L2CAP TX blocked; \(diagnostics)")
        }

        if shouldScheduleResume {
            sessionQueue.async { [weak self] in
                self?.processPendingBackpressureResumes()
            }
        }
    }

    static func shouldScheduleTxFallback(
        status: Stream.Status,
        hasSpaceAvailable: Bool,
        hasPending: Bool,
        txRetryScheduled: Bool,
        txClosed: Bool
    ) -> Bool {
        guard hasPending, !txClosed, !txRetryScheduled,
              status != .error, status != .closed else { return false }
        return status != .open || !hasSpaceAvailable
    }

    static func closeReasonFromEvent(_ eventCode: Stream.Event) -> CloseReason {
        eventCode.contains(.errorOccurred) ? .streamError : .peerClosed
    }

    private static func frameOpcode(for packet: GW7V1Packet, opcodes: SysProxyV1Opcodes) -> UInt8 {
        switch packet {
        case .handshake: return 0x10
        case .handshakeAck: return 0x11
        case .handshakeDone: return 0x12
        case .pull: return 0x08
        case .push: return 0x0C
        case .pushData: return 0x0D
        case .ping: return 0x05
        case .udpV15: return 0x0E
        case .activeNetworkState: return opcodes.activeNetworkState
        case .tcpConnect: return opcodes.tcpConnect
        case .close: return opcodes.close
        case .tcpData: return opcodes.tcpData
        case .udpDatagram: return opcodes.udpDatagram
        case .ack: return opcodes.ack
        case .uidAppName: return opcodes.uidAppName
        }
    }

    private func txDiagnosticsLocked() -> String {
        let out = channel.outputStream
        let status = out.map { String(describing: $0.streamStatus) } ?? "nil"
        let hasSpace = out?.hasSpaceAvailable ?? false
        let now = ProcessInfo.processInfo.systemUptime
        let writeResult = lastTxWriteResult.map { String(describing: $0) } ?? "none"
        let eventAge = lastOutStreamEventUptime.map { String(format: "%.2f", now - $0) } ?? "none"
        let txOpcode = lastTxFrameOpcode.map { String(format: "0x%02X", $0) } ?? "none"
        let rxOpcode = lastRxFrameOpcode.map { String(format: "0x%02X", $0) } ?? "none"
        return "streamStatus=\(status) hasSpaceAvailable=\(hasSpace) queuedBytes=\(txScheduler.totalQueuedBytes) stagedBytes=\(txCoalescer.pendingBytesCount) txDrainScheduled=\(txDrainScheduled) txRetryScheduled=\(txRetryScheduled) lastWrite=\(writeResult) lastOutStreamEvent=\(lastOutStreamEventCode ?? "none") eventAgeSeconds=\(eventAge) lastTxOpcode=\(txOpcode) lastRxOpcode=\(rxOpcode)"
    }

    private func processPendingBackpressureResumes() {
        guard isOpen, !isStopped else { return }
        txLock.lock()
        resumeDrainScheduled = false
        let shouldResumeGlobal = pendingGlobalResume && !txScheduler.isGlobalBackpressured
        pendingGlobalResume = false
        let candidateFlows = pendingFlowResumes
        pendingFlowResumes.removeAll()
        var flowsToResume = [GW7TxFlowKey]()
        flowsToResume.reserveCapacity(candidateFlows.count)
        for key in candidateFlows where !txScheduler.isFlowBackpressured(key) {
            flowsToResume.append(key)
        }
        let resumeLogMessage = shouldResumeGlobal
            ? consumeBackpressureLogMessageLocked("✅ [SysProxy V1] L2CAP TX global backpressure OFF")
            : nil
        var flowResumeLogMessages = [String]()
        for key in flowsToResume {
            let flowDesc = Self.describeFlowKey(key)
            if let msg = consumeFlowBackpressureLogMessageLocked(
                "✅ [SysProxy V1] Per-flow TX backpressure OFF (\(flowDesc), flowBuf=\(txScheduler.pendingBytes(for: key))B, total=\(txScheduler.totalDataBytes)B)",
                isOff: true
            ) {
                flowResumeLogMessages.append(msg)
            }
        }
        txLock.unlock()

        for msg in flowResumeLogMessages {
            onLog(msg)
        }

        if shouldResumeGlobal { isGlobalTxPausedForLoopback = false }

        var loopbacksToResume = Set<UInt32>()
        if shouldResumeGlobal { loopbacksToResume.formUnion(internalLoopbackStreams.keys) }
        for key in flowsToResume {
            switch key {
            case .tcp(let streamId):
                if let loopback = internalLoopbackStreams[streamId] {
                    loopback.isPaused = false
                    loopbacksToResume.insert(streamId)
                } else {
                    natRouter?.resumeDirectStreamAfterBackpressure(streamId: streamId)
                }
            case .diagnostic(let id):
                pumpPull(id: id)
            case .udp(let remoteIpv4, let remotePort, let source):
                let udpKey = UdpFlowKey(remoteIpv4: remoteIpv4, remotePort: remotePort, source: source)
                if let flow = udpFlows[udpKey],
                   !flow.isClosed,
                   flow.isReady,
                   flow.isPausedForBackpressure {
                    let isPriority = Self.isPriorityDnsFlow(host: flow.upstreamHost, port: flow.upstreamPort)
                    txLock.lock()
                    // A TCP low-water retry can refill the global queue during this pass.
                    let globalStillUnpaused = !txScheduler.isGlobalBackpressured
                    txLock.unlock()
                    if globalStillUnpaused || isPriority {
                        flow.isPausedForBackpressure = false
                        receiveUdpDatagrams(flow: flow, connection: flow.connection)
                    }
                }
            }
        }

        for streamId in loopbacksToResume {
            guard let loopback = internalLoopbackStreams[streamId] else { continue }
            resumeLoopbackStream(loopback)
        }

        if shouldResumeGlobal {
            for id in Array(pendingPulls.keys) { pumpPull(id: id) }
            natRouter?.retryDeferredTcpReceives()
            guard !isStopped else { return }
            txLock.lock()
            // A retry can refill the queue. A newer low-water transition will schedule another pass.
            let shouldUnpauseReceives = !txScheduler.isGlobalBackpressured && !pendingGlobalResume
            txLock.unlock()
            guard shouldUnpauseReceives else { return }
            if let resumeLogMessage = resumeLogMessage {
                onLog(resumeLogMessage)
            }
            natRouter?.setDirectStreamsPaused(false)
            for flow in udpFlows.values {
                let udpKey = flow.key.txKey
                txLock.lock()
                let flowBlocked = txScheduler.isFlowBackpressured(udpKey)
                txLock.unlock()
                if !flowBlocked && !flow.isClosed && flow.isReady && flow.isPausedForBackpressure {
                    flow.isPausedForBackpressure = false
                    receiveUdpDatagrams(flow: flow, connection: flow.connection)
                }
            }
        }
    }

    private func armTxStallWatchdog(after delay: TimeInterval) {
        guard txStallWatchdogTimer == nil else { return }

        let timer = DispatchSource.makeTimerSource(queue: sessionQueue)
        timer.schedule(deadline: .now() + delay, leeway: .milliseconds(200))
        timer.setEventHandler { [weak self] in
            self?.checkTxStall()
        }
        txStallWatchdogTimer = timer
        timer.resume()
    }

    private func checkTxStall() {
        txStallWatchdogTimer?.cancel()
        txStallWatchdogTimer = nil
        guard isOpen, !isStopped else { return }

        txLock.lock()
        let hasPending = !txClosed && (txScheduler.hasPendingBytes || txCoalescer.hasPendingBytes)
        let lastProgress = lastTxProgressUptime
        let stalledFor = ProcessInfo.processInfo.systemUptime - lastProgress
        let diagnostics = (hasPending && stalledFor >= Self.txStallTimeoutSeconds) ? txDiagnosticsLocked() : ""
        txLock.unlock()
        guard hasPending else { return }

        if stalledFor >= Self.txStallTimeoutSeconds {
            let stalledSeconds = Int(stalledFor.rounded())
            onLog("⚠️ [SysProxy V1] L2CAP TX stall watchdog (\(stalledSeconds)s without progress); closing L2CAP session for recovery; \(diagnostics)")
            stopOnSessionQueue(reason: .txStallWatchdog)
        } else {
            armTxStallWatchdog(after: Self.txStallTimeoutSeconds - stalledFor)
        }
    }

    private func shouldRecycleIdleDnsUdpFlow(_ flow: UdpFlow, now: TimeInterval) -> Bool {
        let idleSeconds = now - flow.lastActivity
        if flow.failoverState.isDnsUdp && idleSeconds >= Self.dnsUdpIdleRefreshSeconds {
            // Keep transaction IDs for late fallback replies during the flow's idle window.
            flow.failoverState.discardExpiredUnansweredQueries(now: now)
        }
        return Self.shouldRecycleIdleDnsUdpFlow(
            isDnsPort: flow.failoverState.isDnsUdp,
            idleSeconds: idleSeconds,
            hasPendingQueries: flow.hasPendingFallbackQueries
        )
    }

    private func cancelUdpCleanupTimer() {
        udpCleanupTimer?.cancel()
        udpCleanupTimer = nil
        scheduledUdpCleanupDeadline = nil
    }

    private func scheduleUdpCleanupIfNeeded(now: TimeInterval) {
        guard isOpen, !isStopped else { return }
        guard let nextDeadline = udpFlows.values.lazy.map({
            Self.nextUdpFlowCleanupDeadline(lastActivity: $0.lastActivity, failoverState: $0.failoverState, now: now)
        }).min() else {
            cancelUdpCleanupTimer()
            return
        }
        if let scheduledUdpCleanupDeadline, scheduledUdpCleanupDeadline <= nextDeadline {
            return
        }
        cancelUdpCleanupTimer()
        let timer = DispatchSource.makeTimerSource(queue: sessionQueue)
        let delay = max(0, nextDeadline - now)
        timer.schedule(deadline: .now() + delay, leeway: .seconds(1))
        timer.setEventHandler { [weak self] in
            self?.expireIdleUdpFlows()
        }
        udpCleanupTimer = timer
        scheduledUdpCleanupDeadline = nextDeadline
        timer.resume()
    }

    private func expireIdleUdpFlows() {
        cancelUdpCleanupTimer()
        guard isOpen, !isStopped else { return }
        let now = ProcessInfo.processInfo.systemUptime

        var staleKeys = [UdpFlowKey]()
        for (key, flow) in udpFlows {
            let shouldClose = flow.failoverState.isDnsUdp
                ? shouldRecycleIdleDnsUdpFlow(flow, now: now)
                : now - flow.lastActivity > Self.udpIdleTimeoutSeconds
            if shouldClose {
                staleKeys.append(key)
            }
        }
        for key in staleKeys {
            closeUdpFlow(key: key)
        }
        scheduleUdpCleanupIfNeeded(now: now)
    }
}
