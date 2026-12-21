import XCTest
@testable import WearProxy

final class BridgeLinkPresentationTests: XCTestCase {
    private func state(running: Bool = true, scanning: Bool = false, bluetooth: Bool = false,
                       proxy: Bool = false, controls: Bool = false, enabled: Bool = true,
                       unavailable: Bool = false) -> BridgeLinkPresentation {
        BridgeLinkPresentation(running: running, scanning: scanning, bluetoothLinked: bluetooth,
                               proxyNegotiated: proxy, controlsReady: controls, internetEnabled: enabled,
                               serviceUnavailable: unavailable)
    }

    func testProxyAndControlsAreIndependentAndNeitherVerifiesInternet() {
        let cases: [(Bool, Bool, BridgeLinkPresentation.Headline)] = [
            (false, false, .connected), (true, false, .proxyReady),
            (false, true, .controlsReady), (true, true, .bothReady)
        ]
        for (proxy, controls, expected) in cases {
            let s = state(bluetooth: true, proxy: proxy, controls: controls)
            XCTAssertEqual(s.headline, expected)
            XCTAssertTrue(s.bluetoothConfirmed)
            XCTAssertEqual(s.proxyStatusKey, proxy ? "bridge.connection.proxy_ready" : "bridge.connection.bt_unconfirmed")
            XCTAssertEqual(s.controlsStatusKey, controls ? "bridge.connection.controls_ready" : "bridge.connection.controls_not_ready")
            XCTAssertEqual(s.internetStatusKey, "bridge.connection.internet_unverified")
        }
    }

    func testActiveDetailDistinguishesFirstConnectionFromControlsRecovery() {
        let proxyOnly = state(proxy: true).headline
        XCTAssertEqual(proxyOnly.activeDetailKey(controlsWereReady: false), "bridge.status.proxy_ready")
        XCTAssertEqual(proxyOnly.activeDetailKey(controlsWereReady: true), "bridge.status.proxy_controls_reconnecting")
        XCTAssertEqual(state(controls: true).headline.activeDetailKey(controlsWereReady: true), "bridge.status.controls_ready")
        XCTAssertEqual(state(proxy: true, controls: true).headline.activeDetailKey(controlsWereReady: true), "bridge.status.both_ready")
        XCTAssertNil(state(bluetooth: true).headline.activeDetailKey(controlsWereReady: true))
        XCTAssertNil(state(scanning: true).headline.activeDetailKey(controlsWereReady: false))
    }

    func testIntentionallyOffMasksStaleProxyReadinessButPreservesControls() {
        let s = state(proxy: true, controls: true, enabled: false, unavailable: true)
        XCTAssertEqual(s.headline, .controlsReady)
        XCTAssertTrue(s.bluetoothConfirmed)
        XCTAssertFalse(s.proxyReady)
        XCTAssertEqual(s.proxyStatusKey, "watch.common.disabled")
        XCTAssertEqual(s.internetStatusKey, "watch.common.disabled")
        let waiting = state(proxy: true, enabled: false, unavailable: true)
        XCTAssertFalse(waiting.bluetoothConfirmed)
        XCTAssertEqual(waiting.headline, .waitingControls)
    }

    func testSearchingAndStoppedDoNotImplyBluetoothOrVerification() {
        XCTAssertEqual(state(scanning: true).headline, .scanning)
        XCTAssertFalse(state(scanning: true).bluetoothConfirmed)
        XCTAssertEqual(state(unavailable: true).headline, .serviceUnavailable)
        XCTAssertEqual(state(running: false, enabled: false).headline, .disconnected)
    }
}
