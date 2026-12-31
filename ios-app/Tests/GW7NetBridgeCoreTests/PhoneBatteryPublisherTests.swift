import Foundation
import XCTest
@testable import WearProxy

final class PhoneBatteryPublisherTests: XCTestCase {
    func testWearProxyHasNoUIKitOrSwiftUIImports() throws {
        let sourceRoot = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("Sources/WearProxy")
        let files = try XCTUnwrap(FileManager.default.enumerator(
            at: sourceRoot, includingPropertiesForKeys: nil, options: [.skipsHiddenFiles]
        ))
        let forbiddenImport = try NSRegularExpression(
            pattern: #"(?m)^[ \t]*(?:@(?:_exported|preconcurrency)[ \t]+)?import[ \t]+(?:(?:class|enum|func|let|protocol|struct|typealias|var)[ \t]+)?(?:UIKit|SwiftUI)\b"#
        )
        var scanned = 0
        for case let fileURL as URL in files where fileURL.pathExtension == "swift" {
            let code = try String(contentsOf: fileURL, encoding: .utf8)
            let range = NSRange(code.startIndex..<code.endIndex, in: code)
            XCTAssertNil(forbiddenImport.firstMatch(in: code, range: range), fileURL.path)
            scanned += 1
        }
        XCTAssertGreaterThan(scanned, 0)
    }

    @MainActor
    func testOnlyNegotiatedPhoneBatteryStartsMonitoringAndPublishesInitialLevel() {
        let harness = PhoneBatteryHarness(level: 0.456)
        let publisher = harness.makePublisher()

        harness.transport.publish(connected: true, features: [.battery, .findPhone])
        publisher.refresh()
        XCTAssertEqual(harness.monitoringChanges, [])
        XCTAssertTrue(harness.submissions.isEmpty)
        XCTAssertEqual(harness.reads, 0)

        harness.transport.publish(connected: true, features: [.battery, .phoneBattery])
        XCTAssertEqual(harness.monitoringChanges, [true])
        XCTAssertEqual(harness.levels, [46])

        harness.level = 0.459
        publisher.refresh()
        harness.transport.publish(connected: true, features: .phoneBattery)
        XCTAssertEqual(harness.levels, [46])
        XCTAssertTrue(harness.deadlines.isEmpty)

        harness.transport.publish(connected: false)
        XCTAssertEqual(harness.monitoringChanges, [true, false])
        harness.level = 0.47
        publisher.refresh()
        XCTAssertEqual(harness.levels, [46])
    }

    @MainActor
    func testRapidChangesCoalesceAndReturningToLastSentLevelCancelsTheTimer() {
        let harness = PhoneBatteryHarness(level: 0.50)
        let publisher = harness.makePublisher()
        harness.transport.publish(connected: true, features: .phoneBattery)

        harness.advance(to: 2)
        harness.level = 0.60
        publisher.refresh()
        XCTAssertEqual(harness.deadlines, [30])

        harness.advance(to: 4)
        harness.level = 0.50
        publisher.refresh()
        XCTAssertTrue(harness.deadlines.isEmpty)

        harness.level = 0.95
        publisher.refresh()
        harness.advance(to: 8)
        harness.level = 1
        publisher.refresh()
        XCTAssertEqual(harness.levels, [50])
        XCTAssertEqual(harness.deadlines, [30])

        harness.advance(to: 30)
        XCTAssertEqual(harness.levels, [50, 100])
        XCTAssertTrue(harness.deadlines.isEmpty)

        harness.advance(to: 90)
        XCTAssertEqual(harness.levels, [50, 100])
        XCTAssertEqual(harness.reads, 5)
    }

    @MainActor
    func testUnknownIsSentAtMostOnceAndZeroPercentIsAValidChange() {
        let harness = PhoneBatteryHarness(level: -1)
        let publisher = harness.makePublisher()
        harness.transport.publish(connected: true, features: .phoneBattery)
        XCTAssertEqual(harness.levels, [nil])

        harness.level = .nan
        publisher.refresh()
        harness.level = .infinity
        publisher.refresh()
        harness.level = 1.1
        publisher.refresh()
        XCTAssertTrue(harness.deadlines.isEmpty)

        harness.level = 0
        publisher.refresh()
        harness.advance(to: 30)
        XCTAssertEqual(harness.levels, [nil, 0])
    }

    @MainActor
    func testBusyRetriesAreBoundedAndUseTheLatestLevel() {
        let harness = PhoneBatteryHarness(level: 0.20)
        harness.status = .busy
        let publisher = harness.makePublisher()
        harness.transport.publish(connected: true, features: .phoneBattery)
        XCTAssertEqual(harness.deadlines, [1])

        harness.level = 0.21
        publisher.refresh()
        harness.advance(to: 1)
        XCTAssertEqual(harness.deadlines, [2])
        harness.advance(to: 2)
        XCTAssertEqual(harness.deadlines, [3])
        harness.advance(to: 3)
        XCTAssertTrue(harness.deadlines.isEmpty)
        harness.advance(to: 60)
        XCTAssertEqual(harness.levels, [20, 21, 21, 21])

        harness.status = .ok
        harness.level = 0.22
        publisher.refresh()
        XCTAssertEqual(harness.levels, [20, 21, 21, 21, 22])
    }

    @MainActor
    func testForegroundRefreshCanRecoverAnUnsentLevelWithoutRepeatingSuccess() {
        let harness = PhoneBatteryHarness(level: 0.62)
        harness.status = .failed
        let publisher = harness.makePublisher()
        harness.transport.publish(connected: true, features: .phoneBattery)
        XCTAssertEqual(harness.levels, [62])

        harness.status = .ok
        publisher.refresh()
        XCTAssertEqual(harness.levels, [62])
        publisher.refresh(retryUnsent: true)
        XCTAssertEqual(harness.levels, [62, 62])
        publisher.refresh(retryUnsent: true)
        XCTAssertEqual(harness.levels, [62, 62])
        XCTAssertTrue(harness.deadlines.isEmpty)
    }

    @MainActor
    func testReleasingPublisherCancelsPendingSendAndRestoresOnlyOwnedMonitoring() {
        let harness = PhoneBatteryHarness(level: 0.40)
        var publisher: PhoneBatteryPublisher? = harness.makePublisher()
        harness.transport.publish(connected: true, features: .phoneBattery)
        harness.level = 0.41
        publisher?.refresh()
        XCTAssertEqual(harness.deadlines, [30])
        XCTAssertTrue(harness.submissions[0].maySend())

        publisher = nil
        XCTAssertEqual(harness.monitoringChanges, [true, false])
        XCTAssertTrue(harness.deadlines.isEmpty)
        XCTAssertFalse(harness.submissions[0].maySend())
        XCTAssertEqual(harness.transport.observerCount, 0)

        harness.monitoring = true
        publisher = harness.makePublisher()
        harness.transport.publish(connected: true, features: .phoneBattery)
        harness.transport.publish(connected: false)
        XCTAssertTrue(harness.monitoring)
        XCTAssertEqual(harness.monitoringChanges, [true, false])
        publisher = nil
    }

    @MainActor
    func testReconnectInvalidatesStaleSubmissionsAndTheirCompletions() async throws {
        let harness = PhoneBatteryHarness(level: 0.70)
        harness.status = nil
        let publisher = harness.makePublisher()
        harness.transport.publish(connected: true, features: .phoneBattery)
        let first = try XCTUnwrap(harness.submissions.first)
        XCTAssertTrue(first.maySend())
        harness.level = 0.71

        let observer = try XCTUnwrap(harness.transport.observer)
        let queued = DispatchSemaphore(value: 0)
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            DispatchQueue.global().async {
                observer(.init(connected: false, agreedFeatures: []))
                observer(.init(connected: true, agreedFeatures: .phoneBattery))
                first.complete(.busy)
                DispatchQueue.main.async { continuation.resume() }
                queued.signal()
            }
            XCTAssertEqual(queued.wait(timeout: .now() + 2), .success)
            XCTAssertFalse(first.maySend())
            XCTAssertEqual(harness.levels, [70])
        }

        XCTAssertEqual(harness.levels, [70, 71])
        let second = try XCTUnwrap(harness.submissions.last)
        XCTAssertTrue(second.maySend())
        second.complete(.ok)
        publisher.refresh()
        XCTAssertTrue(harness.deadlines.isEmpty)
    }

    @MainActor
    func testDeviceEventsPreserveCoalescingChargingPriorityAndForegroundRetry() {
        let harness = PhoneBatteryHarness(level: 0.5, batteryState: 0)
        let publisher = harness.makePublisher()
        publisher.receive(.chargingStateChanged)
        XCTAssertTrue(harness.submissions.isEmpty)

        harness.transport.publish(connected: true, features: [.phoneBattery, .phoneBatteryState])
        harness.advance(to: 1)
        harness.level = 0.51
        publisher.receive(.levelChanged)
        publisher.receive(.chargingStateChanged) // Unchanged state cannot bypass the rate limit.
        XCTAssertEqual(harness.levels, [50])
        XCTAssertEqual(harness.deadlines, [30])

        harness.status = .failed
        harness.batteryState = 1
        publisher.receive(.chargingStateChanged)
        XCTAssertEqual(harness.levels, [50, 51])
        XCTAssertTrue(harness.deadlines.isEmpty)
        harness.status = .ok
        publisher.receive(.appBecameActive)
        publisher.receive(.appBecameActive)
        XCTAssertEqual(harness.levels, [50, 51, 51])
        XCTAssertEqual(harness.states, [0, 1, 1])

        harness.transport.publish(connected: false)
        let reads = harness.reads
        publisher.receive(.levelChanged)
        publisher.receive(.chargingStateChanged)
        publisher.receive(.appBecameActive)
        XCTAssertEqual(harness.reads, reads)
        XCTAssertEqual(harness.monitoringChanges, [true, false])
        harness.transport.publish(connected: true, features: [.phoneBattery, .phoneBatteryState])
        XCTAssertEqual(harness.levels, [50, 51, 51, 51])
    }

    @MainActor
    func testBatteryStateChangeRetriesPreviouslyFailedLevel() {
        let harness = PhoneBatteryHarness(level: 0.75)
        harness.status = .failed
        let publisher = harness.makePublisher()
        harness.transport.publish(connected: true, features: .phoneBattery)
        XCTAssertEqual(harness.levels, [75])

        harness.status = .ok
        publisher.refresh(retryUnsent: true)
        XCTAssertEqual(harness.levels, [75, 75])
    }

    @MainActor
    func testChargingStateChangePublishesImmediatelyWithoutWaitingCooldown() {
        let harness = PhoneBatteryHarness(level: 0.72, batteryState: 0)
        let publisher = harness.makePublisher()
        harness.transport.publish(connected: true, features: [.phoneBattery, .phoneBatteryState])
        XCTAssertEqual(harness.levels, [72])
        XCTAssertEqual(harness.states, [0])

        harness.advance(to: 2)
        harness.batteryState = 1
        publisher.refresh(retryUnsent: true, immediate: true)
        XCTAssertEqual(harness.levels, [72, 72])
        XCTAssertEqual(harness.states, [0, 1])
        XCTAssertTrue(harness.deadlines.isEmpty)
    }
}

@MainActor
private final class PhoneBatteryHarness {
    struct Submission {
        let percent: Int?
        let chargingState: UInt8?
        let maySend: () -> Bool
        let complete: (FeatureStatus) -> Void
    }

    let transport = PhoneBatteryTransport()
    var level: Float
    var batteryState: UInt8?
    var monitoring = false
    var status: FeatureStatus? = .ok
    private(set) var reads = 0
    private(set) var monitoringChanges: [Bool] = []
    private(set) var submissions: [Submission] = []
    private var now: TimeInterval = 0
    private var scheduled: [(time: TimeInterval, work: DispatchWorkItem)] = []

    var levels: [Int?] { submissions.map(\.percent) }
    var states: [UInt8?] { submissions.map(\.chargingState) }
    var deadlines: [TimeInterval] { scheduled.filter { !$0.work.isCancelled }.map { $0.time } }

    init(level: Float, batteryState: UInt8? = nil) {
        self.level = level
        self.batteryState = batteryState
    }

    func makePublisher() -> PhoneBatteryPublisher {
        PhoneBatteryPublisher(
            transport: transport,
            isMonitoring: { self.monitoring },
            setMonitoring: { active in
                self.monitoring = active
                self.monitoringChanges.append(active)
            },
            readLevel: {
                XCTAssertTrue(self.monitoring)
                self.reads += 1
                return self.level
            },
            readState: { self.batteryState },
            send: { percent, state, maySend, complete in
                self.submissions.append(Submission(percent: percent, chargingState: state, maySend: maySend, complete: complete))
                if let status = self.status { complete(status) }
            },
            now: { self.now },
            schedule: { delay, action in
                let work = DispatchWorkItem { MainActor.assumeIsolated { action() } }
                self.scheduled.append((self.now + delay, work))
                return work
            }
        )
    }

    func advance(to time: TimeInterval) {
        now = time
        let due = scheduled.filter { $0.time <= time }
        scheduled.removeAll { $0.work.isCancelled || $0.time <= time }
        for item in due where !item.work.isCancelled { item.work.perform() }
    }
}

private final class PhoneBatteryTransport: FeatureChannelTransport {
    private var state = FeatureConnectionState(connected: false, agreedFeatures: [])
    private var observers: [UUID: (FeatureConnectionState) -> Void] = [:]

    var observer: ((FeatureConnectionState) -> Void)? { observers.values.first }
    var observerCount: Int { observers.count }

    func publish(connected: Bool, features: FeatureMask = []) {
        state = FeatureConnectionState(connected: connected, agreedFeatures: features)
        for observer in observers.values { observer(state) }
    }

    func observeConnection(_ observer: @escaping (FeatureConnectionState) -> Void) -> UUID {
        let id = UUID()
        observers[id] = observer
        observer(state)
        return id
    }

    func removeConnectionObserver(_ id: UUID) { observers.removeValue(forKey: id) }
    func onBattery(_ handler: ((FeatureBattery) -> Void)?) {}
    func find(_ value: FeatureFind, window: FeatureDispatchWindow?, completion: @escaping (FeatureStatus) -> Void) {}
    func findStop(completion: ((FeatureStatus) -> Void)?) {}
    func dismiss(_ value: FeatureDismiss, completion: @escaping (FeatureStatus) -> Void) {}
    func clipboardPush(_ value: FeatureClipboard, completion: @escaping (FeatureStatus) -> Void) {}
    func quietState(_ value: FeatureQuietState, completion: @escaping (FeatureQuietAck) -> Void) {}
    func quietSnapshot(_ value: FeatureQuietState, completion: ((FeatureStatus) -> Void)?) {}
    func onFind(_ handler: ((FeatureFind, @escaping (FeatureStatus) -> Void) -> Void)?) {}
    func onFindStop(_ handler: (() -> Void)?) {}
    func onNotification(_ handler: ((FeatureNotification, @escaping (FeatureStatus) -> Void) -> Void)?) {}
    func onClipboardPush(_ handler: ((FeatureClipboard, @escaping (FeatureStatus) -> Void) -> Void)?) {}
    func onQuietState(_ handler: ((FeatureQuietState, Bool, @escaping (FeatureQuietAck) -> Void) -> Void)?) {}
}
