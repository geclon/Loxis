#if canImport(CoreBluetooth)
import CoreBluetooth
import Foundation
import XCTest
@testable import WearProxy

final class WearSysProxyKeepAlivePeerIdentityTests: XCTestCase {
    private let watch = UUID(), other = UUID()

    func testUnrelatedPCReadIsNotEvidenceEvenIfReusableOrWatchLike() {
        for name in ["DAREK_KOMP", "Galaxy Watch", ""] {
            let reusable = WearSysProxyManager.canReuseWatch(name: name, serviceUUIDs: [CBUUID(string: "180A")])
            XCTAssertTrue(reusable)
            XCTAssertFalse(WearSysProxyManager.isVerifiedKeepAlivePeer(
                other, subscribed: nil, live: nil, saved: nil, hasWearService: false, reusable: reusable))
        }
    }

    func testPositiveEvidenceAndKnownRenamedWatchReconnect() {
        let reusable = WearSysProxyManager.canReuseWatch(name: "Darek", serviceUUIDs: [])
        XCTAssertTrue(WearSysProxyManager.isVerifiedKeepAlivePeer(
            watch, subscribed: nil, live: nil, saved: watch, hasWearService: false, reusable: reusable))
        XCTAssertTrue(WearSysProxyManager.isVerifiedKeepAlivePeer(
            watch, subscribed: nil, live: nil, saved: nil, hasWearService: true, reusable: reusable))
        XCTAssertTrue(WearSysProxyManager.isVerifiedKeepAlivePeer(
            watch, subscribed: watch, live: nil, saved: nil, hasWearService: false, reusable: reusable))
    }

    func testDualCandidatesNeverRetargetCurrentOrSavedPeerFromRead() {
        XCTAssertFalse(WearSysProxyManager.isVerifiedKeepAlivePeer(
            other, subscribed: watch, live: nil, saved: other, hasWearService: true, reusable: true))
        XCTAssertFalse(WearSysProxyManager.isVerifiedKeepAlivePeer(
            other, subscribed: nil, live: watch, saved: other, hasWearService: true, reusable: true))
        XCTAssertFalse(WearSysProxyManager.isVerifiedKeepAlivePeer(
            other, subscribed: nil, live: nil, saved: watch, hasWearService: true, reusable: true))
        XCTAssertTrue(WearSysProxyManager.isVerifiedKeepAlivePeer(
            watch, subscribed: watch, live: watch, saved: other, hasWearService: false, reusable: true))
    }

    func testStaleSelectionWithoutCurrentSubscriptionCannotAuthorizeRead() throws {
        let suite = "test.keepAlivePeerIdentity.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        let manager = WearSysProxyManager(userDefaults: defaults,
            onStateChange: { _, _, _ in }, onMetrics: { _, _, _, _ in }, onLog: { _ in })
        defer { manager.stop(); defaults.removePersistentDomain(forName: suite) }
        manager.onBleQueue {
            manager.connector.selectedSubscriberID = other
            XCTAssertNil(manager.connector.subscribedWatchID)
            XCTAssertFalse(manager.connector.isVerifiedKeepAlivePeer(other))
            manager.saveWatchPeripheralUUID(watch)
            XCTAssertTrue(manager.connector.isVerifiedKeepAlivePeer(watch))
            XCTAssertFalse(manager.connector.isVerifiedKeepAlivePeer(other))
        }
    }

    func testRawProvisionalCannotStarveActualWearOrClaimSelectedSlot() {
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            other, subscribed: nil, live: nil, saved: nil, currentLegacy: nil,
            hasWearService: false, featureConfirmed: false, reusable: true, isSubscribed: true), .provisional)
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            watch, subscribed: nil, live: nil, saved: nil, currentLegacy: nil,
            hasWearService: true, featureConfirmed: false, reusable: true, isSubscribed: true), .confirmed)
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            other, subscribed: watch, live: nil, saved: nil, currentLegacy: nil,
            hasWearService: false, featureConfirmed: true, reusable: true, isSubscribed: true), .rejected)
    }

    func testSettingsOnlyFirstPairRequiresCompletedFeatureHandshakeAndActualSubscription() {
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            watch, subscribed: nil, live: nil, saved: nil, currentLegacy: nil,
            hasWearService: false, featureConfirmed: false, reusable: true, isSubscribed: true), .provisional)
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            watch, subscribed: nil, live: nil, saved: nil, currentLegacy: nil,
            hasWearService: false, featureConfirmed: true, reusable: true, isSubscribed: true), .confirmed)
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            watch, subscribed: nil, live: nil, saved: nil, currentLegacy: nil,
            hasWearService: false, featureConfirmed: true, reusable: true, isSubscribed: false), .rejected)
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            watch, subscribed: nil, live: nil, saved: nil, currentLegacy: nil,
            hasWearService: true, featureConfirmed: true, reusable: false, isSubscribed: true), .rejected)
    }

    func testVerifiedReplacementCannotDisplaceCurrentKnownLegacyOrLivePeer() {
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            watch, subscribed: nil, live: nil, saved: other, currentLegacy: other,
            hasWearService: true, featureConfirmed: true, reusable: true, isSubscribed: true), .rejected)
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            watch, subscribed: nil, live: other, saved: nil, currentLegacy: nil,
            hasWearService: true, featureConfirmed: true, reusable: true, isSubscribed: true), .rejected)
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            watch, subscribed: nil, live: nil, saved: other, currentLegacy: nil,
            hasWearService: false, featureConfirmed: true, reusable: true, isSubscribed: true), .rejected)
        XCTAssertEqual(WearSysProxyManager.keepAliveSubscriberAdmission(
            watch, subscribed: nil, live: nil, saved: other, currentLegacy: nil,
            hasWearService: true, featureConfirmed: false, reusable: true, isSubscribed: true), .confirmed)
    }

    func testActualConnectorCannotNegotiateUnsubscribedUnknownOrPoisonSavedID() throws {
        let suite = "test.featurePeerPromotion.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        let manager = WearSysProxyManager(userDefaults: defaults,
            onStateChange: { _, _, _ in }, onMetrics: { _, _, _, _ in }, onLog: { _ in })
        defer { manager.stop(); defaults.removePersistentDomain(forName: suite) }
        manager.onBleQueue {
            manager.shouldRun = true
            XCTAssertFalse(manager.connector.canNegotiateFeaturePeer(other))
            XCTAssertFalse(manager.connector.confirmNegotiatedFeaturePeer(other))
            XCTAssertNil(manager.connector.selectedSubscriberID)
            manager.saveWatchPeripheralUUID(watch)
            XCTAssertTrue(manager.connector.canNegotiateFeaturePeer(watch))
            XCTAssertTrue(manager.connector.confirmNegotiatedFeaturePeer(watch))
            XCTAssertFalse(manager.connector.canNegotiateFeaturePeer(other))
            XCTAssertFalse(manager.connector.confirmNegotiatedFeaturePeer(other))
            XCTAssertEqual(manager.savedWatchPeripheralUUID(), watch)
            XCTAssertNil(manager.connector.selectedSubscriberID)
        }
    }

    func testExcludedAppleIdentityCannotOverrideReusability() {
        let reusable = WearSysProxyManager.canReuseWatch(name: "Apple Watch", serviceUUIDs: [])
        XCTAssertFalse(WearSysProxyManager.isVerifiedKeepAlivePeer(
            watch, subscribed: watch, live: watch, saved: watch, hasWearService: true, reusable: reusable))
    }
}
#endif
