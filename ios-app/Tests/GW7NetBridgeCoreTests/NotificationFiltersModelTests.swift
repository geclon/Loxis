import Foundation
import XCTest
@testable import WearProxy

final class NotificationFiltersModelTests: XCTestCase {
    @MainActor
    func testRequestsOnlyWhenThePageIsVisibleOnACompatibleConnection() {
        let transport = FilterTransport()
        let model = NotificationFiltersModel(transport: transport)
        model.setVisible(true)
        XCTAssertEqual(model.phase, .disconnected)

        transport.connect(features: .notifications)
        XCTAssertEqual(model.phase, .unsupported)
        model.refresh()
        model.setApp(id: 0, enabled: false)
        XCTAssertTrue(transport.requests.isEmpty)

        model.setVisible(false)
        transport.connect(features: .notificationFilters)
        XCTAssertEqual(model.phase, .idle)
        XCTAssertTrue(transport.requests.isEmpty)

        model.setVisible(true)
        XCTAssertEqual(model.phase, .loading)
        XCTAssertEqual(transport.requests, [.page(revision: 0, offset: 0)])
        model.setVisible(false)
        XCTAssertEqual(model.phase, .idle)
        transport.respond(page: FeatureFilterPage(revision: 1, options: 0, nextOffset: nil, apps: []))
        XCTAssertEqual(model.phase, .idle)

        model.setVisible(true)
        XCTAssertEqual(model.phase, .loading)
        XCTAssertEqual(transport.requests, [.page(revision: 0, offset: 0), .page(revision: 0, offset: 0)])
        transport.respond(page: FeatureFilterPage(revision: 2, options: 0, nextOffset: nil, apps: []))
        guard case .ready(let initial) = model.phase else { return XCTFail("Expected an empty snapshot") }
        XCTAssertEqual(initial.revision, 2)

        model.setVisible(false)
        model.setVisible(true)
        guard case .ready(let cached) = model.phase else { return XCTFail("Expected cached snapshot without reload") }
        XCTAssertEqual(cached.revision, 2)
        XCTAssertEqual(transport.requests.count, 2)

        model.refresh()
        XCTAssertTrue(model.isRefreshing)
        guard case .ready = model.phase else { return XCTFail("Expected ready snapshot to stay visible while refreshing") }
        XCTAssertEqual(transport.requests.count, 3)
        model.setVisible(false)
        XCTAssertFalse(model.isRefreshing)
        transport.respond(page: FeatureFilterPage(revision: 3, options: 0, nextOffset: nil, apps: []))
        guard case .ready(let afterCanceledRefresh) = model.phase else { return XCTFail("Expected previous snapshot") }
        XCTAssertEqual(afterCanceledRefresh.revision, 2)

        model.setVisible(true)
        model.refresh()
        XCTAssertTrue(model.isRefreshing)
        transport.respond(page: FeatureFilterPage(revision: 4, options: 0, nextOffset: nil, apps: []))
        XCTAssertFalse(model.isRefreshing)
        guard case .ready(let refreshed) = model.phase else { return XCTFail("Expected refreshed snapshot") }
        XCTAssertEqual(refreshed.revision, 4)

        transport.disconnect()
        XCTAssertEqual(model.phase, .disconnected)
        transport.connect(features: .notificationFilters)
        XCTAssertEqual(model.phase, .loading)
        transport.respond(page: FeatureFilterPage(revision: 5, options: 0, nextOffset: nil, apps: []))
        guard case .ready(let reconnected) = model.phase else { return XCTFail("Expected fresh snapshot after reconnect") }
        XCTAssertEqual(reconnected.revision, 5)
    }

    @MainActor
    func testConnectionRowTracksOnlyCurrentWatchAcknowledgement() {
        let transport = FilterTransport()
        let model = NotificationFiltersModel(transport: transport)
        let page = FeatureFilterPage(revision: 1, options: 0, nextOffset: nil, apps: [])
        model.setVisible(true)
        XCTAssertEqual(model.statusKey, "watch.filters.waiting")
        transport.connect(features: .notificationFilters)
        transport.respond(page: page)
        XCTAssertEqual(model.statusKey, "watch.filters.connected")
        model.setOption(.social, enabled: true)
        XCTAssertEqual(model.statusKey, "watch.filters.saving")
        transport.respond()
        XCTAssertEqual(model.statusKey, "watch.filters.applied")
        model.setOption(.social, enabled: false)
        XCTAssertEqual(model.statusKey, "watch.filters.saving")
        transport.respond(status: .failed)
        XCTAssertEqual(model.statusKey, "watch.filters.error")
        transport.respond(page: page)
        XCTAssertNotEqual(model.statusKey, "watch.filters.applied")
        model.setOption(.social, enabled: true)
        transport.disconnect()
        transport.connect(features: .notificationFilters)
        transport.respond()
        XCTAssertNotEqual(model.statusKey, "watch.filters.applied")
        transport.respond(page: page)
        XCTAssertEqual(model.statusKey, "watch.filters.connected")
    }

    @MainActor
    func testPaginatesAndFindsAppsByLocalizedName() async {
        let transport = FilterTransport()
        let model = NotificationFiltersModel(transport: transport, pageDelayNanoseconds: 0)
        transport.connect(features: .notificationFilters)
        model.setVisible(true)
        let news = FeatureFilterApp(id: 0, name: "News", enabled: true)
        let cafe = FeatureFilterApp(id: 1, name: "Café", enabled: false)
        let pagination = expectation(description: "Request second page")
        transport.onRequest = { pagination.fulfill() }
        transport.respond(page: FeatureFilterPage(revision: 12, options: 0, nextOffset: 1, apps: [news]))
        await fulfillment(of: [pagination], timeout: 2)
        transport.onRequest = nil

        XCTAssertEqual(transport.requests, [.page(revision: 0, offset: 0), .page(revision: 12, offset: 1)])
        transport.respond(page: FeatureFilterPage(revision: 12, options: 0, nextOffset: nil, apps: [cafe]))
        guard case .ready(let snapshot) = model.phase else { return XCTFail("Expected a complete snapshot") }
        XCTAssertEqual(snapshot.apps, [cafe, news])
        XCTAssertEqual(snapshot.matchingApps(" CaFe "), [cafe])
        XCTAssertEqual(snapshot.matchingApps("  "), [cafe, news])
    }

    @MainActor
    func testSerializesWritesAndPreservesCallAndUnchangedOptionBits() {
        let transport = FilterTransport()
        let model = NotificationFiltersModel(transport: transport)
        transport.connect(features: .notificationFilters)
        model.setVisible(true)
        let app = FeatureFilterApp(id: 0, name: "Mail", enabled: true)
        let options: UInt16 = 0b0101_0000_0000_0110
        transport.respond(page: FeatureFilterPage(revision: 12, options: options, nextOffset: nil, apps: [app]))

        model.setOption(.voicemail, enabled: true)
        model.setApp(id: 0, enabled: false)
        XCTAssertTrue(model.isSaving)
        XCTAssertFalse(model.hasAppliedChange)
        guard case .ready(let pending) = model.phase else { return XCTFail("Expected last acknowledged state") }
        XCTAssertFalse(pending.isEnabled(.voicemail), "A queued write is not an acknowledgment")
        XCTAssertEqual(transport.requests, [
            .page(revision: 0, offset: 0),
            .options(revision: 12, value: options | (1 << 3))
        ])
        transport.respond()
        XCTAssertFalse(model.isSaving)
        XCTAssertTrue(model.hasAppliedChange)

        model.setApp(id: 0, enabled: false)
        XCTAssertEqual(transport.requests.last, .app(revision: 12, id: 0, enabled: false))
        transport.respond(status: .failed)
        XCTAssertTrue(model.changeFailed)
        XCTAssertFalse(model.hasAppliedChange)
        guard case .ready(let snapshot) = model.phase else { return XCTFail("Expected prior app state") }
        XCTAssertEqual(snapshot.apps, [app])
        XCTAssertTrue(snapshot.isEnabled(.voicemail))
        XCTAssertTrue(model.isRefreshing)
        XCTAssertEqual(transport.requests.last, .page(revision: 0, offset: 0))
        transport.respond(page: .init(revision: 13, options: options, nextOffset: nil, apps: [app]))
        XCTAssertFalse(model.hasAppliedChange)
        XCTAssertFalse(model.isRefreshing)
    }

    @MainActor
    func testStaleWriteReloadsWithoutApplyingTheOldAppID() {
        let transport = FilterTransport()
        let model = NotificationFiltersModel(transport: transport)
        model.setVisible(true)
        transport.connect(features: .notificationFilters)
        let app = FeatureFilterApp(id: 0, name: "News", enabled: true)
        transport.respond(page: FeatureFilterPage(revision: 12, options: 0, nextOffset: nil, apps: [app]))

        model.setApp(id: 0, enabled: false)
        transport.respond(status: .notFound)
        XCTAssertEqual(transport.requests, [
            .page(revision: 0, offset: 0), .app(revision: 12, id: 0, enabled: false),
            .page(revision: 0, offset: 0)
        ])
        let replacement = FeatureFilterApp(id: 0, name: "Mail", enabled: true)
        transport.respond(page: FeatureFilterPage(revision: 13, options: 0, nextOffset: nil, apps: [replacement]))
        guard case .ready(let snapshot) = model.phase else { return XCTFail("Expected fresh snapshot") }
        XCTAssertEqual(snapshot.apps, [replacement])
        XCTAssertTrue(model.changeFailed)
    }

    @MainActor
    func testDisconnectAndReconnectDiscardsOldReply() {
        let transport = FilterTransport()
        let model = NotificationFiltersModel(transport: transport)
        model.setVisible(true)
        transport.connect(features: .notificationFilters)
        transport.disconnect()
        XCTAssertEqual(model.phase, .disconnected)
        transport.connect(features: .notificationFilters)

        transport.respond(page: FeatureFilterPage(revision: 1, options: 0, nextOffset: nil, apps: []))
        XCTAssertEqual(model.phase, .loading)
        transport.respond(page: FeatureFilterPage(revision: 2, options: 0, nextOffset: nil, apps: []))
        guard case .ready(let snapshot) = model.phase else { return XCTFail("Expected current snapshot") }
        XCTAssertEqual(snapshot.revision, 2)
    }
}

private final class FilterTransport: NotificationFilterTransport {
    private var connection = FeatureConnectionState(connected: false, agreedFeatures: [])
    private var connectionObserver: ((FeatureConnectionState) -> Void)?
    private var completions: [(FeatureStatus, FeatureFilterPage?) -> Void] = []
    private(set) var requests: [FeatureFilterRequest] = []
    var onRequest: (() -> Void)?

    func connect(features: FeatureMask) {
        connection = FeatureConnectionState(connected: true, agreedFeatures: features)
        connectionObserver?(connection)
    }

    func disconnect() {
        connection = FeatureConnectionState(connected: false, agreedFeatures: [])
        connectionObserver?(connection)
    }

    func respond(status: FeatureStatus = .ok, page: FeatureFilterPage? = nil) {
        let reply = completions.removeFirst()
        reply(status, page)
    }

    func observeConnection(_ observer: @escaping (FeatureConnectionState) -> Void) -> UUID {
        connectionObserver = observer
        observer(connection)
        return UUID()
    }

    func removeConnectionObserver(_ id: UUID) { connectionObserver = nil }

    func notificationFilters(_ request: FeatureFilterRequest, completion: @escaping (FeatureStatus, FeatureFilterPage?) -> Void) {
        requests.append(request)
        completions.append(completion)
        onRequest?()
    }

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
    func onBattery(_ handler: ((FeatureBattery) -> Void)?) {}
}
