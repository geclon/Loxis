import Foundation
import XCTest
@testable import WearProxy

final class BridgeDefaultsTests: XCTestCase {
    private func makeDefaults() throws -> UserDefaults {
        let suiteName = "test.bridgeDefaults.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        addTeardownBlock { defaults.removePersistentDomain(forName: suiteName) }
        return defaults
    }

    func testFreshDefaultsAndExplicitOverrides() throws {
        let defaults = try makeDefaults()
        XCTAssertFalse(BridgeDefaults.keepAliveEnabled(in: defaults))
        XCTAssertTrue(BridgeDefaults.sleepHighLatencyEnabled(in: defaults))

        defaults.set(true, forKey: BridgeDefaults.keepAliveKey)
        defaults.set(false, forKey: BridgeDefaults.sleepHighLatencyKey)
        XCTAssertTrue(BridgeDefaults.keepAliveEnabled(in: defaults))
        XCTAssertFalse(BridgeDefaults.sleepHighLatencyEnabled(in: defaults))
    }

    #if canImport(CoreBluetooth)
    func testDefaultSleepHighLatencyNegotiatesCapabilityAndSelectsHighDozeTier() throws {
        let defaults = try makeDefaults()
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in }
        )
        manager.sleepHighLatencyEnabled = BridgeDefaults.sleepHighLatencyEnabled(in: defaults)
        var sentFrames: [LinkPowerFrame] = []
        manager.setAdaptiveTestingTransport { frame, _ in
            sentFrames.append(frame)
            return true
        }
        let hello = LinkPowerFrame(
            gear: .activeBurst,
            epoch: 1,
            seq: 1,
            payload: .hello([.adaptiveControlV1, .rawObservation, .adaptiveBalanced, .adaptiveSleep, .sleepHighLatency])
        )
        let encodedHello = hello.encode()
        XCTAssertEqual(encodedHello.first, 0xD7)
        manager.onBleQueue {
            manager.shouldRun = true
            _ = manager.reportKeepAliveIntervalForTesting(encodedHello, peerID: UUID())
            guard let frame = sentFrames.first, case .caps(let flags) = frame.payload else {
                return XCTFail("Expected CAPS in response to HELLO")
            }
            XCTAssertTrue(flags.contains(.sleepHighLatency))
        }
        XCTAssertEqual(
            WearSysProxyManager.desiredLatencyTier(for: .dozeSleep, sleepHighLatencyEnabled: manager.sleepHighLatencyEnabled),
            .high
        )
        manager.stop()
        manager.onBleQueue {}
    }
    #endif
}
