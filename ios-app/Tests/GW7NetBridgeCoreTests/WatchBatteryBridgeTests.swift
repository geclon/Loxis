import Combine
import Foundation
import XCTest
@testable import WearProxy

final class WatchBatteryBridgeTests: XCTestCase {
    @MainActor
    func testNegotiationDoesNotCreateASnapshotAndBatteryIsStoredWithoutSubscribers() throws {
        let transport = BatteryTransport()
        transport.publishConnection(connected: true, features: .battery)
        let bridge = WatchBatteryBridge(transport: transport)
        XCTAssertNil(bridge.snapshot)

        let battery = try XCTUnwrap(FeatureBattery(Data([85, 1, 1])))
        let before = Date()
        transport.batteryHandler?(battery)

        let snapshot = try XCTUnwrap(bridge.snapshot)
        XCTAssertEqual(snapshot.battery, battery)
        XCTAssertGreaterThanOrEqual(snapshot.receivedAt, before)
        XCTAssertLessThanOrEqual(snapshot.receivedAt, Date())
    }

    @MainActor
    func testBatteryRequiresNegotiationAndDisconnectClearsTheLastSnapshot() throws {
        let transport = BatteryTransport()
        let bridge = WatchBatteryBridge(transport: transport)
        let battery = try XCTUnwrap(FeatureBattery(Data([0, 0, 0])))

        transport.batteryHandler?(battery)
        XCTAssertNil(bridge.snapshot)
        transport.publishConnection(connected: true, features: .findPhone)
        transport.batteryHandler?(battery)
        XCTAssertNil(bridge.snapshot)

        transport.publishConnection(connected: true, features: .battery)
        transport.batteryHandler?(battery)
        XCTAssertEqual(bridge.snapshot?.battery.level, 0)
        transport.publishConnection(connected: true, features: [.battery, .findPhone])
        XCTAssertEqual(bridge.snapshot?.battery, battery)

        transport.publishConnection(connected: false)
        XCTAssertNil(bridge.snapshot)
        transport.batteryHandler?(battery)
        XCTAssertNil(bridge.snapshot)
        transport.publishConnection(connected: true, features: .battery)
        XCTAssertNil(bridge.snapshot)

        let unknown = try XCTUnwrap(FeatureBattery(Data([255, 255, 255])))
        transport.batteryHandler?(unknown)
        XCTAssertEqual(bridge.snapshot?.battery, unknown)
        XCTAssertNil(bridge.snapshot?.battery.level)
    }

    @MainActor
    func testBatteryCallbackUpdatesSubscribersOnMainThread() async throws {
        let transport = BatteryTransport()
        transport.publishConnection(connected: true, features: .battery)
        let bridge = WatchBatteryBridge(transport: transport)
        let battery = try XCTUnwrap(FeatureBattery(Data([72, 1, 1])))
        let handler = try XCTUnwrap(transport.batteryHandler)
        var received: [FeatureBattery] = []
        let subscription = bridge.$snapshot.compactMap { $0?.battery }.sink { value in
            XCTAssertTrue(Thread.isMainThread)
            received.append(value)
        }
        defer { subscription.cancel() }

        await runOnTransportQueue { handler(battery) }

        XCTAssertEqual(received, [battery])
    }

    @MainActor
    func testQueuedBatteryFromPreviousSessionIsDiscarded() async throws {
        let transport = BatteryTransport()
        transport.publishConnection(connected: true, features: .battery)
        let bridge = WatchBatteryBridge(transport: transport)
        let initial = try XCTUnwrap(FeatureBattery(Data([76, 0, 0])))
        let stale = try XCTUnwrap(FeatureBattery(Data([75, 0, 0])))
        let fresh = try XCTUnwrap(FeatureBattery(Data([79, 1, 1])))
        let handler = try XCTUnwrap(transport.batteryHandler)
        let observer = try XCTUnwrap(transport.connectionObserver)
        handler(initial)
        var received: [FeatureBattery?] = []
        let subscription = bridge.$snapshot.dropFirst().sink { received.append($0?.battery) }
        defer { subscription.cancel() }

        await runOnTransportQueue {
            handler(stale)
            observer(FeatureConnectionState(connected: false, agreedFeatures: []))
            observer(FeatureConnectionState(connected: true, agreedFeatures: .battery))
            handler(fresh)
        }

        XCTAssertEqual(received, [nil, fresh])
        XCTAssertEqual(bridge.snapshot?.battery, fresh)
    }

    @MainActor
    func testReleasingBridgeClearsOnlyItsObserverAndHandler() {
        let transport = BatteryTransport()
        let otherObserverID = transport.observeConnection { _ in }
        var bridge: WatchBatteryBridge? = WatchBatteryBridge(transport: transport)
        weak var retainedBridge = bridge
        XCTAssertNotNil(retainedBridge)
        XCTAssertEqual(transport.observerCount, 2)
        XCTAssertNotNil(transport.batteryHandler)
        bridge = nil

        XCTAssertNil(retainedBridge)
        XCTAssertNil(transport.batteryHandler)
        XCTAssertEqual(transport.removedObserverIDs.count, 1)
        XCTAssertFalse(transport.removedObserverIDs.contains(otherObserverID))
        XCTAssertEqual(transport.observerCount, 1)
    }

    @MainActor
    private func runOnTransportQueue(_ work: @escaping () -> Void) async {
        let queued = DispatchSemaphore(value: 0)
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            DispatchQueue.global().async {
                work()
                DispatchQueue.main.async { continuation.resume() }
                queued.signal()
            }
            // Queue all callbacks before allowing the main actor to apply any of them.
            XCTAssertEqual(queued.wait(timeout: .now() + 2), .success)
        }
    }
}

private final class BatteryTransport: FeatureChannelTransport {
    private var state = FeatureConnectionState(connected: false, agreedFeatures: [])
    private var observers: [UUID: (FeatureConnectionState) -> Void] = [:]
    private(set) var removedObserverIDs: [UUID] = []
    private(set) var batteryHandler: ((FeatureBattery) -> Void)?

    var observerCount: Int { observers.count }
    var connectionObserver: ((FeatureConnectionState) -> Void)? { observers.values.first }

    func publishConnection(connected: Bool, features: FeatureMask = []) {
        state = FeatureConnectionState(connected: connected, agreedFeatures: features)
        for observer in observers.values { observer(state) }
    }

    func observeConnection(_ observer: @escaping (FeatureConnectionState) -> Void) -> UUID {
        let id = UUID()
        observers[id] = observer
        observer(state)
        return id
    }

    func removeConnectionObserver(_ id: UUID) {
        observers.removeValue(forKey: id)
        removedObserverIDs.append(id)
    }

    func onBattery(_ handler: ((FeatureBattery) -> Void)?) { batteryHandler = handler }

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
