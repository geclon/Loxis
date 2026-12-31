import Foundation

struct BridgeStatusSnapshot {
    static let appVersionTag = (Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String)
        .map { "v" + $0 } ?? "unknown"
    var version: String = BridgeStatusSnapshot.appVersionTag
    var isBridgeRunning: Bool = false
    var wearProxyConnected: Bool = false
    var wearProxyAuthenticated: Bool = false
    var wearProxyStatus: String = "Off"
    var wearProxyPsm: Int = 0
    var bleIntervalMs: Int? = nil
    var bleLatency: Int? = nil
    var bleEffectiveIntervalMs: Int? = nil
    var adaptiveGear: String = "Off"
    var adaptiveEpoch: Int64? = nil
    var activeStreams: Int = 0
    var bytesDown: Int64 = 0
    var bytesUp: Int64 = 0
    var wifiLogServerURL: String = ""

    func toDictionary(logCount: Int) -> [String: Any] {
        [
            "version": version,
            "isBridgeRunning": isBridgeRunning,
            "wearProxyConnected": wearProxyConnected,
            "wearProxyAuthenticated": wearProxyAuthenticated,
            "wearProxyStatus": wearProxyStatus,
            "wearProxyPsm": wearProxyPsm,
            "bleIntervalMs": bleIntervalMs ?? NSNull(),
            "bleLatency": bleLatency ?? NSNull(),
            "bleEffectiveIntervalMs": bleEffectiveIntervalMs ?? NSNull(),
            "adaptiveGear": adaptiveGear,
            "adaptiveEpoch": adaptiveEpoch ?? NSNull(),
            "activeStreams": activeStreams,
            "bytesDown": bytesDown,
            "bytesUp": bytesUp,
            "logCount": logCount,
            "wifiLogServerURL": wifiLogServerURL
        ]
    }
}

final class BridgeLogSnapshotStorage {
    // Keep eight screens of recent history for diagnosis and export.
    static let maxLogLines = 2_000

    private let logSnapshotLock = NSLock()
    private var snapshotLogs: [String] = []
    private var oldestLogIndex = 0
    private var snapshotStatus = BridgeStatusSnapshot()

    func appendLog(_ line: String) {
        logSnapshotLock.lock()
        defer { logSnapshotLock.unlock() }

        if snapshotLogs.count < Self.maxLogLines {
            snapshotLogs.append(line)
        } else {
            snapshotLogs[oldestLogIndex] = line
            oldestLogIndex = (oldestLogIndex + 1) % Self.maxLogLines
        }
    }

    func clearLogs() {
        logSnapshotLock.lock()
        defer { logSnapshotLock.unlock() }

        snapshotLogs.removeAll()
        oldestLogIndex = 0
    }

    func updateStatus(_ status: BridgeStatusSnapshot) {
        logSnapshotLock.lock()
        defer { logSnapshotLock.unlock() }

        snapshotStatus = status
    }

    func readLogs() -> [String] {
        logSnapshotLock.lock()
        defer { logSnapshotLock.unlock() }

        guard oldestLogIndex != 0 else { return snapshotLogs }
        var orderedLogs = Array(snapshotLogs[oldestLogIndex...])
        orderedLogs.append(contentsOf: snapshotLogs[..<oldestLogIndex])
        return orderedLogs
    }

    func readStatusDictionary() -> [String: Any] {
        logSnapshotLock.lock()
        defer { logSnapshotLock.unlock() }

        return snapshotStatus.toDictionary(logCount: snapshotLogs.count)
    }
}
