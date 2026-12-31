import Foundation

// MARK: - Fair Multi-Flow TX Scheduler (DRR + Small/DNS Priority + Per-Flow Backpressure)

/// Identifies an outbound L2CAP TX flow queue: either a multiplexed TCP stream or a UDP remote endpoint.
public enum GW7TxFlowKey: Hashable {
    case tcp(UInt32)
    case diagnostic(UInt32)
    case udp(remoteIpv4: Data, remotePort: UInt16, source: SysProxyUdpSource? = nil)
}

/// Backpressure pause triggers produced when enqueueing an outbound frame.
public struct GW7FairTxSchedulerEnqueueResult: Equatable {
    public let pausedFlow: GW7TxFlowKey?
    public let pausedGlobal: Bool
}

/// Backpressure resume triggers produced when draining written bytes from the L2CAP stream.
public struct GW7FairTxSchedulerConsumeResult: Equatable {
    public let resumedFlows: [GW7TxFlowKey]
    public let resumedGlobal: Bool
}

/// Frame-atomic, two-tier Deficit Round-Robin (DRR) TX scheduler for GW7 SysProxy V1.
/// - Control queue (`0x06 ACK`, `0x0B ACTIVE_NETWORK_STATE`, fast `0x02 CLOSE`) has top priority.
/// - Interactive tier prioritizes DNS/DoT and the first `interactiveThresholdBytes` of every new flow.
/// - Bulk tier shares remaining bandwidth fairly across flows via DRR (`bulkQuantumBytes`), preventing bulk starvation,
///   while interactive flows share `interactiveRing` with a larger `interactiveQuantumBytes` (3:1 ratio).
/// - A partially written frame always finishes completely before switching to another queue.
public struct GW7FairTxScheduler {
    public static let defaultInteractiveQuantumBytes = 12_288
    public static let defaultBulkQuantumBytes = 4_096
    public static let defaultQuantumBytes = defaultBulkQuantumBytes
    public static let defaultInteractiveThresholdBytes = 24_576
    public static let defaultPerFlowHighWaterBytes = 49_152
    public static let defaultPerFlowLowWaterBytes = 16_384
    public static let defaultGlobalHighWaterBytes = 131_072
    public static let defaultGlobalLowWaterBytes = 65_536

    public enum Priority {
        case control
        case data(flowKey: GW7TxFlowKey, isPriority: Bool)
        case close(streamId: UInt32)
    }

    private enum RingState {
        case none
        case interactive
        case bulk
    }

    private enum ActiveSource: Equatable {
        case none
        case control
        case flow(GW7TxFlowKey)
    }

    private struct FlowState {
        var queue = GW7ByteChunkQueue()
        var deficit: Int = 0
        var lifetimeDispatchedBytes: Int = 0
        var isAlwaysPriority: Bool = false
        var isBackpressured: Bool = false
        var hasPendingClose: Bool = false
        var ringState: RingState = .none

        func isInteractive(threshold: Int) -> Bool {
            isAlwaysPriority || lifetimeDispatchedBytes < threshold
        }
    }

    public let interactiveQuantumBytes: Int
    public let bulkQuantumBytes: Int
    public var quantumBytes: Int { bulkQuantumBytes }
    public let interactiveThresholdBytes: Int
    public let perFlowHighWaterBytes: Int
    public let perFlowLowWaterBytes: Int
    public let globalHighWaterBytes: Int
    public let globalLowWaterBytes: Int

    private var controlQueue = GW7ByteChunkQueue()
    private var flows: [GW7TxFlowKey: FlowState] = [:]
    private var interactiveRing: [GW7TxFlowKey] = []
    private var bulkRing: [GW7TxFlowKey] = []
    private var activeSource: ActiveSource = .none
    private var activeFlowKey: GW7TxFlowKey?
    private var interactiveBytesSinceBulkTurn: Int = 0
    private var inForcedBulkTurn: Bool = false

    public private(set) var totalDataBytes: Int = 0
    public private(set) var isGlobalBackpressured: Bool = false

    public var hasQueuedInteractiveFlows: Bool {
        !interactiveRing.isEmpty
    }

    public init(
        quantumBytes: Int? = nil,
        interactiveQuantumBytes: Int? = nil,
        bulkQuantumBytes: Int? = nil,
        interactiveThresholdBytes: Int = GW7FairTxScheduler.defaultInteractiveThresholdBytes,
        perFlowHighWaterBytes: Int = GW7FairTxScheduler.defaultPerFlowHighWaterBytes,
        perFlowLowWaterBytes: Int = GW7FairTxScheduler.defaultPerFlowLowWaterBytes,
        globalHighWaterBytes: Int = GW7FairTxScheduler.defaultGlobalHighWaterBytes,
        globalLowWaterBytes: Int = GW7FairTxScheduler.defaultGlobalLowWaterBytes
    ) {
        self.interactiveQuantumBytes = max(
            1,
            interactiveQuantumBytes ?? quantumBytes ?? GW7FairTxScheduler.defaultInteractiveQuantumBytes
        )
        self.bulkQuantumBytes = max(
            1,
            bulkQuantumBytes ?? quantumBytes ?? GW7FairTxScheduler.defaultBulkQuantumBytes
        )
        self.interactiveThresholdBytes = max(0, interactiveThresholdBytes)
        self.perFlowHighWaterBytes = max(1, perFlowHighWaterBytes)
        self.perFlowLowWaterBytes = max(0, min(perFlowLowWaterBytes, self.perFlowHighWaterBytes))
        self.globalHighWaterBytes = max(1, globalHighWaterBytes)
        self.globalLowWaterBytes = max(0, min(globalLowWaterBytes, self.globalHighWaterBytes))
    }

    public var hasPendingBytes: Bool {
        !controlQueue.isEmpty || totalDataBytes > 0
    }

    public var controlBytes: Int {
        controlQueue.totalBytes
    }

    public var totalQueuedBytes: Int {
        controlQueue.totalBytes + totalDataBytes
    }

    var retainedQueuedBytes: Int {
        // Only the active head can have been partially moved into the staging buffer.
        let activeQueue = activeFlowKey.flatMap { flows[$0]?.queue }
        let retainedFlowPrefix = activeQueue.map { $0.retainedBytes - $0.totalBytes } ?? 0
        return controlQueue.retainedBytes + totalDataBytes + retainedFlowPrefix
    }

    public func pendingBytes(for key: GW7TxFlowKey) -> Int {
        flows[key]?.queue.totalBytes ?? 0
    }

    public func isFlowBackpressured(_ key: GW7TxFlowKey) -> Bool {
        flows[key]?.isBackpressured ?? false
    }

    func shouldPauseUdpReads(for key: GW7TxFlowKey, isPriority: Bool) -> Bool {
        isFlowBackpressured(key) || (isGlobalBackpressured && !isPriority)
    }

    public var activeFlowCount: Int {
        flows.count
    }

    /// Number of data flows currently holding queued outbound bytes.
    public var queuedDataFlowCount: Int {
        queuedDataFlowCount(including: nil)
    }

    /// Number of data flows currently holding queued outbound bytes (optionally counting `key` as active).
    public func queuedDataFlowCount(including key: GW7TxFlowKey?) -> Int {
        var count = 0
        for (flowKey, flow) in flows where !flow.queue.isEmpty {
            if flowKey != key {
                count += 1
            }
        }
        if key != nil {
            count += 1
        }
        return count
    }

    /// Returns `true` while `key` is in the interactive tier (`isAlwaysPriority` or below `interactiveThresholdBytes`).
    /// An unseen flow starts in the interactive tier whenever `interactiveThresholdBytes > 0`.
    public func isFlowInteractive(_ key: GW7TxFlowKey) -> Bool {
        guard let flow = flows[key] else {
            return interactiveThresholdBytes > 0
        }
        return flow.isInteractive(threshold: interactiveThresholdBytes)
    }

    /// Re-boosts an existing flow into the interactive tier (e.g. when the Watch sends a new HTTP/2 request
    /// on an already-established long-lived stream such as YouTube Music `/youtubei/v1/next`), moving it
    /// from `bulkRing` to `interactiveRing` immediately and granting up to `interactiveThresholdBytes` of burst credit.
    public mutating func creditInteractiveBurst(
        for key: GW7TxFlowKey,
        bytes: Int = GW7FairTxScheduler.defaultInteractiveThresholdBytes
    ) {
        guard var flow = flows[key] else { return }
        let credit = max(0, min(bytes, interactiveThresholdBytes))
        guard credit > 0 else { return }
        let targetDispatched = max(0, interactiveThresholdBytes - credit)
        flow.lifetimeDispatchedBytes = min(flow.lifetimeDispatchedBytes, targetDispatched)
        if flow.deficit < 0 {
            flow.deficit = 0
        }

        if flow.ringState == .bulk {
            bulkRing.removeAll { $0 == key }
            flow.ringState = .interactive
            if !interactiveRing.contains(key) {
                interactiveRing.append(key)
            }
        } else if flow.ringState == .none && activeFlowKey != key && !flow.queue.isEmpty {
            enqueueIntoRing(key: key, flow: &flow)
        }

        flows[key] = flow
    }

    @discardableResult
    public mutating func enqueue(
        _ data: Data, priority: Priority, stagedBytes: Int = 0
    ) -> GW7FairTxSchedulerEnqueueResult {
        guard !data.isEmpty else {
            return GW7FairTxSchedulerEnqueueResult(pausedFlow: nil, pausedGlobal: false)
        }

        let pausedFlow: GW7TxFlowKey?
        switch priority {
        case .control:
            controlQueue.append(data)
            pausedFlow = nil

        case .data(let flowKey, let isPriority):
            pausedFlow = enqueueFlowData(data, for: flowKey, isPriority: isPriority, isClose: false)

        case .close(let streamId):
            let flowKey = GW7TxFlowKey.tcp(streamId)
            if pendingBytes(for: flowKey) == 0 {
                controlQueue.append(data)
                if let existing = flows[flowKey], existing.queue.isEmpty, activeFlowKey != flowKey, existing.ringState == .none {
                    flows.removeValue(forKey: flowKey)
                }
                pausedFlow = nil
            } else {
                pausedFlow = enqueueFlowData(data, for: flowKey, isPriority: false, isClose: true)
            }
        }
        let pausedGlobal = !isGlobalBackpressured && totalQueuedBytes + stagedBytes >= globalHighWaterBytes
        if pausedGlobal {
            isGlobalBackpressured = true
        }
        return GW7FairTxSchedulerEnqueueResult(pausedFlow: pausedFlow, pausedGlobal: pausedGlobal)
    }

    private mutating func enqueueFlowData(
        _ data: Data,
        for flowKey: GW7TxFlowKey,
        isPriority: Bool,
        isClose: Bool
    ) -> GW7TxFlowKey? {
        var flow = flows[flowKey] ?? FlowState()
        flow.queue.append(data)
        totalDataBytes += data.count
        if isPriority {
            flow.isAlwaysPriority = true
            if flow.ringState == .bulk {
                bulkRing.removeAll { $0 == flowKey }
                flow.ringState = .none
                flow.deficit = max(0, flow.deficit)
            }
        }
        if isClose {
            flow.hasPendingClose = true
        }
        if activeFlowKey != flowKey && flow.ringState == .none {
            enqueueIntoRing(key: flowKey, flow: &flow)
        }

        var pausedFlow: GW7TxFlowKey?
        if !isClose && !flow.isBackpressured && flow.queue.totalBytes >= perFlowHighWaterBytes {
            flow.isBackpressured = true
            pausedFlow = flowKey
        }
        flows[flowKey] = flow

        return pausedFlow
    }

    public mutating func peekNextSlice(maxLength: Int) -> Data? {
        switch selectNextSource() {
        case .none:
            return nil
        case .control:
            return controlQueue.peekHeadSlice(maxLength: maxLength)
        case .flow(let key):
            return flows[key]?.queue.peekHeadSlice(maxLength: maxLength)
        }
    }

    public mutating func withNextWriteSlice(maxLength: Int, _ body: (UnsafePointer<UInt8>, Int) -> Int) -> Int {
        switch selectNextSource() {
        case .none:
            return 0
        case .control:
            return controlQueue.withHeadUnsafeBytes(maxLength: maxLength, body)
        case .flow(let key):
            return flows[key]?.queue.withHeadUnsafeBytes(maxLength: maxLength, body) ?? 0
        }
    }

    @discardableResult
    public mutating func consumeWritten(bytes: Int, stagedBytes: Int = 0) -> GW7FairTxSchedulerConsumeResult {
        guard bytes > 0 else {
            return GW7FairTxSchedulerConsumeResult(resumedFlows: [], resumedGlobal: false)
        }

        var resumedFlows = [GW7TxFlowKey]()

        switch activeSource {
        case .none:
            return GW7FairTxSchedulerConsumeResult(resumedFlows: [], resumedGlobal: false)

        case .control:
            controlQueue.consume(bytes: bytes)
            if !controlQueue.isHeadPartiallyConsumed {
                activeSource = .none
            }

        case .flow(let key):
            guard var flow = flows[key] else {
                activeSource = .none
                if activeFlowKey == key {
                    activeFlowKey = nil
                }
                return GW7FairTxSchedulerConsumeResult(resumedFlows: [], resumedGlobal: false)
            }
            let beforeBytes = flow.queue.totalBytes
            flow.queue.consume(bytes: bytes)
            let consumed = beforeBytes - flow.queue.totalBytes
            totalDataBytes = max(0, totalDataBytes - consumed)
            let wasInteractive = flow.isInteractive(threshold: interactiveThresholdBytes)
            flow.deficit -= consumed
            flow.lifetimeDispatchedBytes += consumed
            if wasInteractive {
                if !bulkRing.isEmpty {
                    interactiveBytesSinceBulkTurn += consumed
                } else {
                    interactiveBytesSinceBulkTurn = 0
                }
            }

            if flow.isBackpressured && flow.queue.totalBytes <= perFlowLowWaterBytes {
                flow.isBackpressured = false
                resumedFlows.append(key)
            }

            if flow.queue.isEmpty {
                flow.deficit = 0
                if activeFlowKey == key {
                    activeFlowKey = nil
                    inForcedBulkTurn = false
                }
                activeSource = .none
                if flow.hasPendingClose {
                    flows.removeValue(forKey: key)
                } else {
                    flows[key] = flow
                }
            } else if !flow.queue.isHeadPartiallyConsumed {
                activeSource = .none
                let stillInteractive = flow.isInteractive(threshold: interactiveThresholdBytes)
                let graduatedWithOtherWork = wasInteractive && !stillInteractive && (!interactiveRing.isEmpty || !bulkRing.isEmpty)
                if flow.deficit <= 0 || graduatedWithOtherWork {
                    enqueueIntoRing(key: key, flow: &flow)
                    if activeFlowKey == key {
                        activeFlowKey = nil
                        inForcedBulkTurn = false
                    }
                }
                flows[key] = flow
            } else {
                flows[key] = flow
            }
        }

        return GW7FairTxSchedulerConsumeResult(
            resumedFlows: resumedFlows,
            resumedGlobal: resumeGlobalIfDrained(stagedBytes: stagedBytes)
        )
    }

    mutating func resumeGlobalIfDrained(stagedBytes: Int) -> Bool {
        guard isGlobalBackpressured, totalQueuedBytes + stagedBytes <= globalLowWaterBytes else { return false }
        isGlobalBackpressured = false
        return true
    }

    /// Marks a flow as closed so its metadata is removed immediately if empty, or once its remaining frames drain.
    public mutating func markFlowClosed(_ key: GW7TxFlowKey) {
        guard var flow = flows[key] else { return }
        if flow.queue.isEmpty && activeFlowKey != key && flow.ringState == .none {
            flows.removeValue(forKey: key)
        } else {
            flow.hasPendingClose = true
            flows[key] = flow
        }
    }

    /// Purges all unstarted frames when the watch closes a flow, keeping any in-flight partial frame tail
    /// so L2CAP framing remains valid, and reports backpressure transitions cleared by the purge.
    @discardableResult
    public mutating func purgeFlowOnRemoteClose(
        _ key: GW7TxFlowKey, stagedBytes: Int = 0
    ) -> GW7FairTxSchedulerConsumeResult {
        guard var flow = flows[key] else {
            return GW7FairTxSchedulerConsumeResult(resumedFlows: [], resumedGlobal: false)
        }

        let removed = flow.queue.purgeUnstartedChunks()
        if removed > 0 {
            totalDataBytes = max(0, totalDataBytes - removed)
        }

        var resumedFlows = [GW7TxFlowKey]()
        if flow.isBackpressured && flow.queue.totalBytes <= perFlowLowWaterBytes {
            flow.isBackpressured = false
            resumedFlows.append(key)
        }

        if flow.queue.isEmpty {
            if activeFlowKey == key {
                activeFlowKey = nil
                inForcedBulkTurn = false
                if case .flow(let current) = activeSource, current == key {
                    activeSource = .none
                }
            }
            flows.removeValue(forKey: key)
            interactiveRing.removeAll { $0 == key }
            bulkRing.removeAll { $0 == key }
            if bulkRing.isEmpty {
                interactiveBytesSinceBulkTurn = 0
            }
        } else {
            flow.hasPendingClose = true
            flows[key] = flow
        }

        return GW7FairTxSchedulerConsumeResult(
            resumedFlows: resumedFlows,
            resumedGlobal: resumeGlobalIfDrained(stagedBytes: stagedBytes)
        )
    }

    public mutating func removeAll() {
        controlQueue.removeAll()
        flows.removeAll()
        interactiveRing.removeAll()
        bulkRing.removeAll()
        activeSource = .none
        activeFlowKey = nil
        interactiveBytesSinceBulkTurn = 0
        inForcedBulkTurn = false
        totalDataBytes = 0
        isGlobalBackpressured = false
    }

    private mutating func enqueueIntoRing(key: GW7TxFlowKey, flow: inout FlowState) {
        guard flow.ringState == .none else { return }
        if flow.isInteractive(threshold: interactiveThresholdBytes) {
            flow.ringState = .interactive
            interactiveRing.append(key)
        } else {
            flow.ringState = .bulk
            bulkRing.append(key)
        }
    }

    private mutating func selectNextSource() -> ActiveSource {
        // Frame-atomicity invariant: finish any partially written control or data frame before switching queues.
        if controlQueue.isHeadPartiallyConsumed {
            activeSource = .control
            return .control
        }
        if let current = activeFlowKey, let flow = flows[current], flow.queue.isHeadPartiallyConsumed {
            activeSource = .flow(current)
            return .flow(current)
        }

        if !controlQueue.isEmpty {
            activeSource = .control
            return .control
        }

        let bulkTurnDue = !bulkRing.isEmpty && interactiveBytesSinceBulkTurn >= interactiveQuantumBytes
        if let current = activeFlowKey {
            if var flow = flows[current], !flow.queue.isEmpty {
                let interactive = flow.isInteractive(threshold: interactiveThresholdBytes)
                let shouldYieldForInteractive = !interactive && !inForcedBulkTurn && !interactiveRing.isEmpty
                if !shouldYieldForInteractive && !(interactive && bulkTurnDue) && flow.deficit > 0 {
                    activeSource = .flow(current)
                    return .flow(current)
                }
                enqueueIntoRing(key: current, flow: &flow)
                flows[current] = flow
            }
            activeFlowKey = nil
            inForcedBulkTurn = false
        }

        if bulkTurnDue {
            if let picked = popNextFromRing(interactive: false) {
                interactiveBytesSinceBulkTurn = 0
                inForcedBulkTurn = true
                activeFlowKey = picked
                activeSource = .flow(picked)
                return .flow(picked)
            }
        }

        if let picked = popNextFromRing(interactive: true) {
            inForcedBulkTurn = false
            activeFlowKey = picked
            activeSource = .flow(picked)
            return .flow(picked)
        }
        if let picked = popNextFromRing(interactive: false) {
            interactiveBytesSinceBulkTurn = 0
            inForcedBulkTurn = false
            activeFlowKey = picked
            activeSource = .flow(picked)
            return .flow(picked)
        }

        inForcedBulkTurn = false
        activeSource = .none
        return .none
    }

    private mutating func popNextFromRing(interactive: Bool) -> GW7TxFlowKey? {
        while !(interactive ? interactiveRing.isEmpty : bulkRing.isEmpty) {
            let candidate = interactive ? interactiveRing.removeFirst() : bulkRing.removeFirst()
            guard var flow = flows[candidate] else { continue }
            flow.ringState = .none
            guard !flow.queue.isEmpty else {
                flow.deficit = 0
                if flow.hasPendingClose {
                    flows.removeValue(forKey: candidate)
                } else {
                    flows[candidate] = flow
                }
                continue
            }
            if flow.deficit <= 0 {
                flow.deficit += interactive ? interactiveQuantumBytes : bulkQuantumBytes
            }
            if flow.deficit > 0 {
                flows[candidate] = flow
                return candidate
            }
            enqueueIntoRing(key: candidate, flow: &flow)
            flows[candidate] = flow
        }
        return nil
    }
}
