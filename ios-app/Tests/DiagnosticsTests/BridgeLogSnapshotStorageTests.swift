import XCTest

final class BridgeLogSnapshotStorageTests: XCTestCase {
    private let storage = BridgeLogSnapshotStorage()
    private let limit = 2_000

    func testFullBufferRetainsNewestEntriesInOrderAcrossWraparound() {
        for index in 0..<limit {
            storage.appendLog("entry \(index)")
        }
        XCTAssertEqual(storage.readLogs(), (0..<limit).map { "entry \($0)" })
        XCTAssertEqual(logCount, limit)

        storage.appendLog("entry \(limit)")
        XCTAssertEqual(storage.readLogs(), (1...limit).map { "entry \($0)" })
        XCTAssertEqual(logCount, limit)

        let last = 2 * limit + 3
        for index in (limit + 1)...last {
            storage.appendLog("entry \(index)")
        }
        XCTAssertEqual(storage.readLogs(), ((last - limit + 1)...last).map { "entry \($0)" })
        XCTAssertEqual(logCount, limit)
    }

    func testDefaultSnapshotStatusIsOff() {
        let snapshot = BridgeStatusSnapshot()
        XCTAssertEqual(snapshot.wearProxyStatus, "Off")
        XCTAssertEqual(snapshot.adaptiveGear, "Off")
    }

    func testStatusUpdatePreservesRetainedCount() {
        storage.appendLog("first")
        storage.appendLog("second")

        storage.updateStatus(BridgeStatusSnapshot(
            bleIntervalMs: 120,
            bleLatency: 2,
            bleEffectiveIntervalMs: 360,
            adaptiveGear: "Сон",
            adaptiveEpoch: 42,
            activeStreams: 7
        ))

        let status = storage.readStatusDictionary()
        XCTAssertEqual(status["activeStreams"] as? Int, 7)
        XCTAssertEqual(status["logCount"] as? Int, 2)
        XCTAssertEqual(status["bleIntervalMs"] as? Int, 120)
        XCTAssertEqual(status["bleLatency"] as? Int, 2)
        XCTAssertEqual(status["bleEffectiveIntervalMs"] as? Int, 360)
        XCTAssertEqual(status["adaptiveGear"] as? String, "Сон")
        XCTAssertEqual(status["adaptiveEpoch"] as? Int64, 42)
        XCTAssertTrue(JSONSerialization.isValidJSONObject(status))
    }

    func testClearResetsCountAndOrderBeforeRefill() {
        for _ in 0...limit {
            storage.appendLog("old entry")
        }
        storage.clearLogs()

        XCTAssertTrue(storage.readLogs().isEmpty)
        XCTAssertEqual(logCount, 0)
        storage.updateStatus(BridgeStatusSnapshot(activeStreams: 7))
        XCTAssertEqual(logCount, 0)

        for index in 0...limit {
            storage.appendLog("new entry \(index)")
        }
        XCTAssertEqual(storage.readLogs(), (1...limit).map { "new entry \($0)" })
        XCTAssertEqual(logCount, limit)
    }

    private var logCount: Int? {
        storage.readStatusDictionary()["logCount"] as? Int
    }
}
