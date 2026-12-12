import Combine

/// Single log line entry with a stable identity for smooth SwiftUI `LazyVStack` diffing.
public struct BridgeLogEntry: Identifiable, Equatable {
    public let id: Int
    public let text: String
}

/// Isolated observable store for high-frequency traffic metrics (4 Hz) so metric ticks
/// do not invalidate the entire `ContentView` hierarchy.
@MainActor
public final class BridgeMetricsStore: ObservableObject {
    @Published public var activeStreams: Int = 0
    @Published public var bytesDown: Int64 = 0
    @Published public var bytesUp: Int64 = 0
}

/// Isolated observable store for capped UI log lines (max 250) so log appends
/// do not invalidate unrelated dashboard cards. `BridgeLogSnapshotStorage` keeps
/// a longer recent history for export and `WiFiLogServer`.
@MainActor
public final class BridgeLogsStore: ObservableObject {
    public static let maxUILogLines = 250

    @Published public private(set) var entries: [BridgeLogEntry] = []
    @Published public private(set) var totalCount: Int = 0
    private var nextID: Int = 0

    public func append(_ line: String) {
        appendBatch([line])
    }

    public func appendBatch(_ lines: [String]) {
        guard !lines.isEmpty else { return }
        var updated = entries
        for line in lines {
            nextID &+= 1
            updated.append(BridgeLogEntry(id: nextID, text: line))
        }
        if updated.count > Self.maxUILogLines {
            updated.removeFirst(updated.count - Self.maxUILogLines)
        }
        entries = updated
        totalCount += lines.count
    }

    public func clear() {
        entries.removeAll()
        totalCount = 0
    }
}
