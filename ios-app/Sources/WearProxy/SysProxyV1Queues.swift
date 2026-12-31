import Foundation

// MARK: - Bounded Datagram Queue

/// Bounded FIFO queue used to retain recent un-answered UDP/DNS datagrams for fallback replay
/// or pre-ready buffering without unbounded memory growth.
public struct GW7BoundedDatagramQueue: Equatable {
    public let capacity: Int
    public private(set) var items: [Data] = []

    public init(capacity: Int) {
        self.capacity = max(1, capacity)
    }

    public var isEmpty: Bool { items.isEmpty }
    public var count: Int { items.count }

    public mutating func append(_ datagram: Data) {
        if items.count >= capacity {
            items.removeFirst(items.count - capacity + 1)
        }
        items.append(datagram)
    }

    public mutating func drainAll() -> [Data] {
        let drained = items
        items.removeAll()
        return drained
    }

    public mutating func removeAll() {
        items.removeAll()
    }
}

// MARK: - O(1) Byte Chunk Queue

/// O(1) amortized FIFO byte queue that tracks optional per-stream pending byte counts
/// and supports zero-copy head inspection for `OutputStream.write`.
public struct GW7ByteChunkQueue {
    private var chunks: [(streamId: UInt32?, data: Data)] = []
    private var headIndex: Int = 0
    private var headOffset: Int = 0
    public private(set) var totalBytes: Int = 0
    private var pendingBytesByStream: [UInt32: Int] = [:]

    public init() {}

    public var isEmpty: Bool { totalBytes == 0 }
    public var isHeadPartiallyConsumed: Bool { headIndex < chunks.count && headOffset > 0 }
    var retainedBytes: Int { totalBytes + headOffset }

    public mutating func append(_ data: Data, streamId: UInt32? = nil) {
        guard !data.isEmpty else { return }
        chunks.append((streamId: streamId, data: data))
        totalBytes += data.count
        if let streamId = streamId {
            pendingBytesByStream[streamId, default: 0] += data.count
        }
    }

    public func peekHeadSlice(maxLength: Int) -> Data? {
        guard maxLength > 0, headIndex < chunks.count else { return nil }
        let headData = chunks[headIndex].data
        let remaining = headData.count - headOffset
        guard remaining > 0 else { return nil }
        let len = min(maxLength, remaining)
        let start = headData.index(headData.startIndex, offsetBy: headOffset)
        let end = headData.index(start, offsetBy: len)
        return Data(headData[start..<end])
    }

    public func withHeadUnsafeBytes(maxLength: Int, _ body: (UnsafePointer<UInt8>, Int) -> Int) -> Int {
        guard maxLength > 0, headIndex < chunks.count else { return 0 }
        let headData = chunks[headIndex].data
        let remaining = headData.count - headOffset
        guard remaining > 0 else { return 0 }
        let len = min(maxLength, remaining)
        return headData.withUnsafeBytes { rawBuf in
            guard let base = rawBuf.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return 0 }
            return body(base.advanced(by: headOffset), len)
        }
    }

    public mutating func consume(bytes: Int) {
        guard bytes > 0, totalBytes > 0 else { return }
        var remainingToConsume = min(bytes, totalBytes)

        while remainingToConsume > 0 && headIndex < chunks.count {
            let chunk = chunks[headIndex]
            let available = chunk.data.count - headOffset
            if available <= 0 {
                chunks[headIndex] = (nil, Data())
                headIndex += 1
                headOffset = 0
                continue
            }
            let step = min(remainingToConsume, available)
            headOffset += step
            totalBytes -= step
            remainingToConsume -= step
            if let streamId = chunk.streamId, let current = pendingBytesByStream[streamId] {
                let updated = current - step
                if updated > 0 {
                    pendingBytesByStream[streamId] = updated
                } else {
                    pendingBytesByStream.removeValue(forKey: streamId)
                }
            }
            if headOffset >= chunk.data.count {
                chunks[headIndex] = (nil, Data())
                headIndex += 1
                headOffset = 0
            }
        }

        if headIndex >= chunks.count || totalBytes == 0 {
            chunks.removeAll()
            headIndex = 0
            headOffset = 0
            totalBytes = 0
            pendingBytesByStream.removeAll()
        } else if headIndex >= 32 && headIndex * 2 >= chunks.count {
            chunks.removeFirst(headIndex)
            headIndex = 0
        }
    }

    public func pendingBytes(for streamId: UInt32) -> Int {
        pendingBytesByStream[streamId] ?? 0
    }

    public mutating func removeAll() {
        chunks.removeAll()
        headIndex = 0
        headOffset = 0
        totalBytes = 0
        pendingBytesByStream.removeAll()
    }

    /// Discards all unstarted queued chunks while preserving any in-flight partial head frame
    /// so L2CAP framing stays intact. Returns the number of bytes removed.
    @discardableResult
    public mutating func purgeUnstartedChunks() -> Int {
        guard totalBytes > 0 else { return 0 }
        if headOffset == 0 || headIndex >= chunks.count {
            let removed = totalBytes
            removeAll()
            return removed
        }
        let headChunk = chunks[headIndex]
        let remainingHead = max(0, headChunk.data.count - headOffset)
        let removed = totalBytes - remainingHead
        chunks = [headChunk]
        headIndex = 0
        totalBytes = remainingHead
        pendingBytesByStream.removeAll()
        if let streamId = headChunk.streamId, remainingHead > 0 {
            pendingBytesByStream[streamId] = remainingHead
        }
        return removed
    }
}
