import XCTest
@testable import WearProxy

final class PixelWatchCapabilitiesTests: XCTestCase {
    func testLegacyJSONWithoutPassiveStillDecodes() throws {
        let original = WatchCapabilities(manufacturer: "Samsung", model: "SM-L300", device: "watch",
            osVersion: "16", sdkInt: 36, supportedMeasures: ["ecg"], supportedSensors: ["barometer"])
        let encoded = try JSONEncoder().encode(original)
        let restored = try JSONDecoder().decode(WatchCapabilities.self, from: encoded)
        XCTAssertNil(restored.whsPassive)
        XCTAssertEqual(restored.displayName, "Galaxy Watch7")
        XCTAssertTrue(restored.supportsMeasure("ecg"))
        XCTAssertTrue(restored.supportsVitalKind("floors"))
    }

    func testPixelNamesDoNotGrantPrivateCapabilities() {
        for name in ["Pixel Watch", "Google Pixel Watch 2", "Pixel Watch 3 (45mm)", "Pixel Watch 4"] {
            let watch = WatchCapabilities(manufacturer: "Google", model: name, device: "other",
                osVersion: "16", sdkInt: 36, supportedMeasures: [], supportedSensors: ["publicSkinTemp"],
                whsPassive: ["heartRate", "steps", "sleepDetection"])
            XCTAssertTrue(watch.isPixelWatch)
            XCTAssertTrue(watch.displayName.hasPrefix("Pixel Watch"))
            XCTAssertTrue(watch.supportsVitalKind("heartRate"))
            XCTAssertTrue(watch.supportsVitalKind("steps"))
            XCTAssertFalse(watch.supportsMeasure("heartRate"))
            for kind in ["ecg", "bia", "mfbia", "hrv", "spo2", "skinTemp", "stress", "vo2Max"] {
                XCTAssertFalse(watch.supportsMeasure(kind))
                XCTAssertFalse(watch.supportsVitalKind(kind))
            }
        }
    }

    func testCachedCapabilitiesDoNotAuthorizeNewPeer() throws {
        let suite = "PixelCaps-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let galaxy = WatchCapabilities(manufacturer: "Samsung", model: "SM-L300", device: "watch",
            osVersion: "16", sdkInt: 36, supportedMeasures: ["ecg"], supportedSensors: [])
        defaults.set(try JSONEncoder().encode(galaxy), forKey: WatchCapabilitiesStore.storageKey)
        XCTAssertEqual(WatchCapabilitiesStore.load(defaults: defaults), galaxy)
        XCTAssertNil(WatchCapabilitiesStore.load(forPeerID: "peerA", defaults: defaults))
        XCTAssertNil(WatchCapabilitiesStore.latestReported(from: []))
        WatchCapabilitiesStore.save(galaxy, peerID: "peerA", defaults: defaults)
        XCTAssertTrue(WatchCapabilitiesStore.load(forPeerID: "peerA", defaults: defaults)?.supportsMeasure("ecg") == true)
        XCTAssertNil(WatchCapabilitiesStore.load(forPeerID: "peerB", defaults: defaults))
    }

    func testPerPeerSwitchReturnsOriginalVerifiedReport() throws {
        let suite = "PixelCaps-switch-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let galaxy = WatchCapabilities(manufacturer: "Samsung", model: "SM-L300", device: "watch",
            osVersion: "16", sdkInt: 36, supportedMeasures: ["ecg"], supportedSensors: [])
        let pixel = WatchCapabilities(manufacturer: "Google", model: "Pixel Watch 4", device: "pixel",
            osVersion: "16", sdkInt: 36, supportedMeasures: ["heartRate"], supportedSensors: [])
        WatchCapabilitiesStore.save(galaxy, peerID: "A", defaults: defaults)
        WatchCapabilitiesStore.save(pixel, peerID: "B", defaults: defaults)
        XCTAssertEqual(WatchCapabilitiesStore.load(forPeerID: "A", defaults: defaults), galaxy)
        XCTAssertEqual(WatchCapabilitiesStore.load(forPeerID: "B", defaults: defaults), pixel)
        XCTAssertFalse(WatchCapabilitiesStore.load(forPeerID: "B", defaults: defaults)?.supportsMeasure("ecg") ?? true)
        XCTAssertNil(WatchCapabilitiesStore.load(forPeerID: "C", defaults: defaults))
        // Saving an offline/unbound report cannot change the existing peer reports.
        WatchCapabilitiesStore.save(pixel, defaults: defaults)
        XCTAssertEqual(WatchCapabilitiesStore.load(forPeerID: "A", defaults: defaults), galaxy)
        XCTAssertEqual(WatchCapabilitiesStore.load(forPeerID: "B", defaults: defaults), pixel)
        WatchCapabilitiesStore.clear(defaults: defaults)
        XCTAssertNil(WatchCapabilitiesStore.load(forPeerID: "A", defaults: defaults))
        XCTAssertNil(WatchCapabilitiesStore.load(forPeerID: "B", defaults: defaults))
    }

    func testUpgradeRetainsOnlyExplicitlyBoundLegacyReport() throws {
        struct OldReport: Codable {
            let peerID: String?
            let capabilities: WatchCapabilities
        }
        let suite = "PixelCaps-upgrade-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let galaxy = WatchCapabilities(manufacturer: "Samsung", model: "SM-L300", device: "watch",
            osVersion: "16", sdkInt: 36, supportedMeasures: ["ecg"], supportedSensors: [])
        let pixel = WatchCapabilities(manufacturer: "Google", model: "Pixel Watch 4", device: "pixel",
            osVersion: "16", sdkInt: 36, supportedMeasures: ["heartRate"], supportedSensors: [])
        defaults.set(try JSONEncoder().encode(OldReport(peerID: nil, capabilities: galaxy)),
                     forKey: WatchCapabilitiesStore.storageKey)
        XCTAssertEqual(WatchCapabilitiesStore.load(defaults: defaults), galaxy)
        XCTAssertNil(WatchCapabilitiesStore.load(forPeerID: "A", defaults: defaults))
        defaults.set(try JSONEncoder().encode(OldReport(peerID: "A", capabilities: galaxy)),
                     forKey: WatchCapabilitiesStore.storageKey)
        XCTAssertEqual(WatchCapabilitiesStore.load(forPeerID: "A", defaults: defaults), galaxy)
        XCTAssertNil(WatchCapabilitiesStore.load(forPeerID: "B", defaults: defaults))
        WatchCapabilitiesStore.save(pixel, peerID: "B", defaults: defaults)
        XCTAssertEqual(WatchCapabilitiesStore.load(forPeerID: "A", defaults: defaults), galaxy)
        XCTAssertEqual(WatchCapabilitiesStore.load(forPeerID: "B", defaults: defaults), pixel)
    }

    func testCacheIsBoundedAndEvictedPeerCannotInheritAnotherReport() throws {
        let suite = "PixelCaps-bound-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let caps = WatchCapabilities(manufacturer: "Google", model: "Pixel Watch 4", device: "pixel",
            osVersion: "16", sdkInt: 36, supportedMeasures: ["heartRate"], supportedSensors: [])
        for n in 0..<10 { WatchCapabilitiesStore.save(caps, peerID: "peer" + String(n), defaults: defaults) }
        XCTAssertNil(WatchCapabilitiesStore.load(forPeerID: "peer0", defaults: defaults))
        XCTAssertNil(WatchCapabilitiesStore.load(forPeerID: "peer1", defaults: defaults))
        XCTAssertEqual(WatchCapabilitiesStore.load(forPeerID: "peer2", defaults: defaults), caps)
        XCTAssertEqual(WatchCapabilitiesStore.load(forPeerID: "peer9", defaults: defaults), caps)
        WatchCapabilitiesStore.save(caps, peerID: "peer0", defaults: defaults)
        XCTAssertEqual(WatchCapabilitiesStore.load(forPeerID: "peer0", defaults: defaults), caps)
        XCTAssertNil(WatchCapabilitiesStore.load(forPeerID: "peer2", defaults: defaults))
    }

    func testReportSelectionUsesWireOrderEvenWhenWatchClockMovesBackward() throws {
        let old = WatchCapabilities(manufacturer: "Google", model: "Pixel Watch 4", device: "pixel",
            osVersion: "16", sdkInt: 36, supportedMeasures: ["heartRate", "ecg"], supportedSensors: [])
        let fresh = WatchCapabilities(manufacturer: "Google", model: "Pixel Watch 4", device: "pixel",
            osVersion: "16", sdkInt: 36, supportedMeasures: ["heartRate"], supportedSensors: [])
        let a = HealthRecord(id: UUID().uuidString, kind: "watchCapabilitiesV1",
            startMs: 2_000, endMs: 2_000, values: ["version": 1], source: "wear", quality: "measured",
            payloadBase64: try JSONEncoder().encode(old).base64EncodedString())
        let b = HealthRecord(id: UUID().uuidString, kind: "watchCapabilitiesV1",
            startMs: 1_000, endMs: 1_000, values: ["version": 1], source: "wear", quality: "measured",
            payloadBase64: try JSONEncoder().encode(fresh).base64EncodedString())
        XCTAssertEqual(WatchCapabilitiesStore.latestReported(from: [a, b]), fresh)
    }

    func testRawPublicStepCounterButNotInferredFloors() {
        let watch = WatchCapabilities(manufacturer: "Google", model: "Pixel Watch 4", device: "unknown",
            osVersion: "16", sdkInt: 36, supportedMeasures: [], supportedSensors: ["stepCounter", "barometer"])
        XCTAssertTrue(watch.supportsVitalKind("steps"))
        XCTAssertFalse(watch.supportsVitalKind("floors"))
        XCTAssertFalse(watch.supportsVitalKind("calories"))
        XCTAssertFalse(watch.supportsVitalKind("distance"))
    }

    func testCodenameAndUnknownPassiveRemainConservative() throws {
        let watch = WatchCapabilities(manufacturer: "Google", model: "eos", device: "eos",
            osVersion: "15", sdkInt: 35, supportedMeasures: [], supportedSensors: [],
            whsPassive: [])
        XCTAssertEqual(watch.displayName, "Google Pixel Watch")
        XCTAssertFalse(watch.supportsVitalKind("steps"))
        XCTAssertFalse(watch.supportsMeasure("ecg"))
        XCTAssertEqual(try JSONDecoder().decode(WatchCapabilities.self, from: JSONEncoder().encode(watch)).whsPassive, [])
        let other = WatchCapabilities(manufacturer: "Other", model: "eos", device: "eos",
            osVersion: "15", sdkInt: 35, supportedMeasures: [], supportedSensors: [])
        XCTAssertFalse(other.isPixelWatch)
        XCTAssertNil(other.whsPassive)
        XCTAssertFalse(WatchCapabilitiesStore.supportsVitalKind("respiratoryRate", capabilities: nil))
    }
}
