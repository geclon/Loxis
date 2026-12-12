import Foundation

// MARK: - L2CAP TX Coalescer & Output Sink

/// Abstraction over `OutputStream` enabling deterministic partial-write and zero-write unit testing.
public protocol GW7ByteOutputSink: AnyObject {
    var hasSpaceAvailable: Bool { get }
    func write(_ buffer: UnsafePointer<UInt8>, maxLength len: Int) -> Int
}

extension OutputStream: GW7ByteOutputSink {}

/// Result of draining coalesced L2CAP TX batches to a byte sink.
public struct GW7L2capDrainResult: Equatable {
    public let resumedFlows: [GW7TxFlowKey]
    public let resumedGlobal: Bool
    public let needsRetry: Bool
    public let encounteredError: Bool

    public init(
        resumedFlows: [GW7TxFlowKey] = [],
        resumedGlobal: Bool = false,
        needsRetry: Bool = false,
        encounteredError: Bool = false
    ) {
        self.resumedFlows = resumedFlows
        self.resumedGlobal = resumedGlobal
        self.needsRetry = needsRetry
        self.encounteredError = encounteredError
    }
}

/// Staging buffer that coalesces multiple small control/data frames (`0x06 ACK`, `0x02 CLOSE`, `0x04 DNS`, `0x03 TCP_DATA`)
/// from `GW7FairTxScheduler` under `txLock`, draining `controlQueue` first when empty and allowing `sink.write` outside
/// `txLock` while preserving any unwritten tail across partial or 0-byte writes without deadlock.
public struct GW7L2capTxCoalescer {
    public static let defaultMaxCoalesceBytes = 4_096
    static let defaultMaxRetainedFrameBytes = 256 * 1_024
    static let defaultControlReserveBytes = 16 * 1_024

    public let maxCoalesceBytes: Int
    public let singleFlowMaxCoalesceBytes: Int?
    private let schedulerBudgetBytes: Int
    private let controlReserveBytes: Int
    private var stagingBuffer = Data()
    private var stagingReadOffset: Int = 0

    public init(
        maxCoalesceBytes: Int = GW7L2capTxCoalescer.defaultMaxCoalesceBytes,
        singleFlowMaxCoalesceBytes: Int? = nil
    ) {
        self.init(
            maxCoalesceBytes: maxCoalesceBytes,
            singleFlowMaxCoalesceBytes: singleFlowMaxCoalesceBytes,
            maxRetainedFrameBytes: Self.defaultMaxRetainedFrameBytes,
            controlReserveBytes: Self.defaultControlReserveBytes
        )
    }

    init(
        maxCoalesceBytes: Int,
        singleFlowMaxCoalesceBytes: Int? = nil,
        maxRetainedFrameBytes: Int,
        controlReserveBytes: Int
    ) {
        self.maxCoalesceBytes = max(1, maxCoalesceBytes)
        self.singleFlowMaxCoalesceBytes = singleFlowMaxCoalesceBytes.map { max(1, $0) }
        let maxEffectiveCoalesce = max(self.maxCoalesceBytes, self.singleFlowMaxCoalesceBytes ?? self.maxCoalesceBytes)
        schedulerBudgetBytes = max(0, maxRetainedFrameBytes - maxEffectiveCoalesce)
        self.controlReserveBytes = min(max(0, controlReserveBytes), schedulerBudgetBytes)
    }

    /// Reserves up to one whole staging buffer for I/O. A partially staged frame can still
    /// retain its entire original Data allocation in the scheduler until its last slice is staged.
    mutating func enqueue(
        _ frame: Data, priority: GW7FairTxScheduler.Priority, into scheduler: inout GW7FairTxScheduler
    ) -> GW7FairTxSchedulerEnqueueResult? {
        guard canEnqueue(byteCount: frame.count, priority: priority, scheduler: scheduler) else { return nil }
        return scheduler.enqueue(frame, priority: priority, stagedBytes: pendingBytesCount)
    }

    func canEnqueue(byteCount: Int, priority: GW7FairTxScheduler.Priority, scheduler: GW7FairTxScheduler) -> Bool {
        let limit: Int
        switch priority {
        case .data(_, let isPriority):
            limit = isPriority ? schedulerBudgetBytes : (schedulerBudgetBytes - controlReserveBytes)
        case .control, .close:
            limit = schedulerBudgetBytes
        }
        return byteCount <= limit - scheduler.retainedQueuedBytes
    }

    private func effectiveStageCap(for scheduler: GW7FairTxScheduler) -> Int {
        if let singleCap = singleFlowMaxCoalesceBytes,
           scheduler.controlBytes == 0,
           scheduler.queuedDataFlowCount <= 1 {
            return max(maxCoalesceBytes, singleCap)
        }
        return maxCoalesceBytes
    }

    public var pendingBytesCount: Int {
        max(0, stagingBuffer.count - stagingReadOffset)
    }

    public var hasPendingBytes: Bool {
        pendingBytesCount > 0
    }

    public mutating func reset() {
        stagingBuffer.removeAll(keepingCapacity: false)
        stagingReadOffset = 0
    }

    /// Stages ready slices from `scheduler` into `stagingBuffer` up to `maxCoalesceBytes` when the current
    /// staged batch has been fully consumed. Safe to call while holding `txLock`.
    @discardableResult
    public mutating func stage(from scheduler: inout GW7FairTxScheduler) -> GW7FairTxSchedulerConsumeResult {
        if pendingBytesCount == 0 {
            stagingBuffer.removeAll(keepingCapacity: true)
            stagingReadOffset = 0
        } else {
            return GW7FairTxSchedulerConsumeResult(resumedFlows: [], resumedGlobal: false)
        }

        var resumedFlows = [GW7TxFlowKey]()
        var resumedGlobal = false
        let initialTargetCap = effectiveStageCap(for: scheduler)

        while scheduler.hasPendingBytes {
            let targetCap = effectiveStageCap(for: scheduler)
            if stagingBuffer.count >= targetCap {
                break
            }
            if stagingBuffer.count > 0 && targetCap < initialTargetCap {
                break
            }
            let room = min(targetCap, initialTargetCap) - stagingBuffer.count
            guard room > 0 else { break }
            let staged = scheduler.withNextWriteSlice(maxLength: room) { bytes, count in
                stagingBuffer.append(bytes, count: count)
                return count
            }
            guard staged > 0 else { break }
            let consumeResult = scheduler.consumeWritten(bytes: staged, stagedBytes: stagingBuffer.count)
            for flow in consumeResult.resumedFlows where !resumedFlows.contains(flow) {
                resumedFlows.append(flow)
            }
            if consumeResult.resumedGlobal {
                resumedGlobal = true
            }
        }

        return GW7FairTxSchedulerConsumeResult(resumedFlows: resumedFlows, resumedGlobal: resumedGlobal)
    }

    /// Returns a zero-copy slice of the currently staged bytes ready to be written to the output sink.
    public func peekStagedSlice() -> Data? {
        let remaining = pendingBytesCount
        guard remaining > 0 else { return nil }
        let start = stagingBuffer.index(stagingBuffer.startIndex, offsetBy: stagingReadOffset)
        return stagingBuffer[start..<stagingBuffer.endIndex]
    }

    /// Advances the staged read offset after `written` bytes have been accepted by the output sink.
    public mutating func consumeStaged(bytes: Int) {
        guard bytes > 0 else { return }
        let step = min(bytes, pendingBytesCount)
        stagingReadOffset += step
        if stagingReadOffset >= stagingBuffer.count {
            stagingBuffer.removeAll(keepingCapacity: true)
            stagingReadOffset = 0
        }
    }

    /// Synchronously stages from `scheduler` and flushes to `sink` until `sink.hasSpaceAvailable` is false,
    /// all bytes are written, or a 0-byte stall / error occurs.
    public mutating func drain(scheduler: inout GW7FairTxScheduler, to sink: GW7ByteOutputSink) -> GW7L2capDrainResult {
        var resumedFlows = [GW7TxFlowKey]()
        var resumedGlobal = false
        var needsRetry = false
        var encounteredError = false

        while sink.hasSpaceAvailable && (hasPendingBytes || scheduler.hasPendingBytes) {
            if !hasPendingBytes {
                let stageRes = stage(from: &scheduler)
                for flow in stageRes.resumedFlows where !resumedFlows.contains(flow) {
                    resumedFlows.append(flow)
                }
                if stageRes.resumedGlobal {
                    resumedGlobal = true
                }
            }

            let remaining = pendingBytesCount
            guard remaining > 0 else { break }
            let readOffset = stagingReadOffset

            let written = stagingBuffer.withUnsafeBytes { rawBuf -> Int in
                guard let base = rawBuf.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return 0 }
                return sink.write(base.advanced(by: readOffset), maxLength: remaining)
            }

            if written > 0 {
                consumeStaged(bytes: written)
                if scheduler.resumeGlobalIfDrained(stagedBytes: pendingBytesCount) {
                    resumedGlobal = true
                }
            } else if written == 0 {
                if sink.hasSpaceAvailable && (hasPendingBytes || scheduler.hasPendingBytes) {
                    needsRetry = true
                }
                break
            } else {
                encounteredError = true
                break
            }
        }

        return GW7L2capDrainResult(
            resumedFlows: resumedFlows,
            resumedGlobal: resumedGlobal,
            needsRetry: needsRetry,
            encounteredError: encounteredError
        )
    }
}
