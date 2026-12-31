import Foundation
import XCTest
@testable import WearProxy

final class FeatureBridgesTests: XCTestCase {
    @MainActor
    func testFindWatchRequiresNegotiationAndValidParameters() async {
        let transport = MockFeatureTransport()
        let manager = FindDeviceManager(transport: transport)

        manager.findWatch(mode: 1, durationSec: 5)
        XCTAssertEqual(manager.outgoingStatus, .unavailable)
        manager.stopFindWatch()
        XCTAssertEqual(manager.outgoingStatus, .unavailable)

        transport.connect(features: .findPhone)
        XCTAssertTrue(manager.isConnected)
        XCTAssertFalse(manager.canFindWatch)
        manager.findWatch(mode: 1, durationSec: 5)
        XCTAssertEqual(manager.outgoingStatus, .unavailable)

        transport.connect()
        manager.findWatch(mode: 0, durationSec: 5)
        XCTAssertEqual(manager.outgoingStatus, .invalid)
        manager.findWatch(mode: 1, durationSec: 11)
        XCTAssertEqual(manager.outgoingStatus, .invalid)
        XCTAssertTrue(transport.findRequests.isEmpty)
        XCTAssertEqual(transport.findStopCount, 0)

        manager.findWatch(mode: 3, durationSec: 10)
        XCTAssertEqual(transport.findRequests, [FeatureFind(mode: 3, durationSec: 10)])
        XCTAssertEqual(manager.outgoingStatus, .ok)
        XCTAssertTrue(manager.outgoingActive)
        manager.stopFindWatch()
        XCTAssertEqual(transport.findStopCount, 1)
        XCTAssertEqual(manager.outgoingStatus, .ok)
        XCTAssertFalse(manager.outgoingActive)
    }

    @MainActor
    func testFindWatchCancelsAfterTwoSecondsWithoutDispatch() async {
        let transport = MockFeatureTransport()
        transport.connect()
        transport.deferFindStart = true
        let timedOut = expectation(description: "Find start timed out")
        let manager = FindDeviceManager(transport: transport, onLog: { message in
            if message == "Find Watch: timed out" { timedOut.fulfill() }
        })

        let submitted = ProcessInfo.processInfo.systemUptime
        manager.findWatch(mode: 2, durationSec: 4)
        XCTAssertTrue(manager.outgoingActive)
        XCTAssertNil(manager.outgoingStatus)
        XCTAssertNotNil(transport.pendingFindStart)
        await fulfillment(of: [timedOut], timeout: 3.5)
        XCTAssertGreaterThanOrEqual(ProcessInfo.processInfo.systemUptime - submitted, 1.95)
        XCTAssertEqual(manager.outgoingStatus, .failed)
        XCTAssertFalse(manager.outgoingActive)
        XCTAssertEqual(manager.lastErrorOrStatusText, LoxisL10n.tr("find.timeout_watch"))

        transport.pendingFindStart?()
        XCTAssertTrue(transport.findRequests.isEmpty)
        XCTAssertEqual(manager.outgoingStatus, .failed)
    }

    @MainActor
    func testFindWatchTimesOutFiveSecondsAfterDispatchAndIgnoresLateResponse() async {
        let transport = MockFeatureTransport()
        transport.connect()
        transport.findResult = nil
        transport.deferFindStart = true
        let timedOut = expectation(description: "Find response timed out")
        let manager = FindDeviceManager(transport: transport, onLog: { message in
            if message == "Find Watch: timed out" { timedOut.fulfill() }
        })

        manager.findWatch(mode: 2, durationSec: 4)
        let started = ProcessInfo.processInfo.systemUptime
        transport.pendingFindStart?()
        XCTAssertEqual(transport.findRequests, [FeatureFind(mode: 2, durationSec: 4)])
        XCTAssertTrue(manager.outgoingActive)
        XCTAssertNil(manager.outgoingStatus)
        await fulfillment(of: [timedOut], timeout: 6.5)
        XCTAssertGreaterThanOrEqual(ProcessInfo.processInfo.systemUptime - started, 4.95)
        XCTAssertEqual(manager.outgoingStatus, .failed)
        XCTAssertFalse(manager.outgoingActive)
        XCTAssertEqual(manager.lastErrorOrStatusText, LoxisL10n.tr("find.timeout_watch"))

        transport.pendingFind?(.ok)
        XCTAssertEqual(manager.outgoingStatus, .failed)
        XCTAssertFalse(manager.outgoingActive)
    }

    @MainActor
    func testFindStopSupersedesPendingFindAndDisconnectClearsActivity() async {
        let transport = MockFeatureTransport()
        transport.connect()
        transport.findResult = nil
        let manager = FindDeviceManager(transport: transport)
        manager.findWatch(mode: 1, durationSec: 10)
        manager.stopFindWatch()
        transport.pendingFind?(.ok)
        XCTAssertFalse(manager.outgoingActive)
        XCTAssertEqual(manager.outgoingStatus, .ok)

        manager.findWatch(mode: 1, durationSec: 10)
        transport.disconnect()
        XCTAssertEqual(manager.outgoingStatus, .unavailable)
        XCTAssertFalse(manager.outgoingActive)
    }

    @MainActor
    func testIncomingFindValidationCooldownStopAndDisconnect() async {
        let transport = MockFeatureTransport()
        transport.connect()
        var audioStarts = 0
        var audioStops = 0
        var vibrations = 0
        let manager = FindDeviceManager(
            transport: transport, now: { 50 },
            startAudio: { _ in
                audioStarts += 1
                return true
            },
            stopAudio: { audioStops += 1 }, vibrate: { vibrations += 1 }
        )
        let valid = FeatureFind(mode: 3, durationSec: 10)

        for invalid in [FeatureFind(mode: 0, durationSec: 1), FeatureFind(mode: 4, durationSec: 1),
                        FeatureFind(mode: 1, durationSec: 0), FeatureFind(mode: 1, durationSec: 11)] {
            XCTAssertEqual(transport.receiveFind(invalid), .invalid)
        }
        XCTAssertEqual(audioStarts, 0)
        XCTAssertEqual(transport.receiveFind(valid), .ok)
        XCTAssertEqual(audioStarts, 1)
        XCTAssertEqual(vibrations, 1)
        XCTAssertTrue(manager.incomingActive)
        XCTAssertEqual(transport.receiveFind(valid), .busy)

        transport.findStopHandler?()
        XCTAssertFalse(manager.incomingActive)
        XCTAssertEqual(audioStops, 1)
        XCTAssertEqual(transport.receiveFind(valid), .ok)
        transport.disconnect()
        XCTAssertFalse(manager.incomingActive)
        XCTAssertEqual(audioStops, 2)
    }

    @MainActor
    func testFailedIncomingAudioDoesNotVibrateOrStartCooldown() async {
        let transport = MockFeatureTransport()
        transport.connect()
        var canPlay = false
        var stops = 0
        var vibrations = 0
        let manager = FindDeviceManager(
            transport: transport, now: { 20 }, startAudio: { _ in canPlay },
            stopAudio: { stops += 1 }, vibrate: { vibrations += 1 }
        )
        let value = FeatureFind(mode: 3, durationSec: 10)
        XCTAssertEqual(transport.receiveFind(value), .unavailable)
        XCTAssertFalse(manager.incomingActive)
        XCTAssertEqual(vibrations, 0)
        XCTAssertEqual(stops, 1)

        canPlay = true
        XCTAssertEqual(transport.receiveFind(value), .ok)
        XCTAssertTrue(manager.incomingActive)
        XCTAssertEqual(vibrations, 1)
        manager.stopIncomingFind()
        XCTAssertFalse(manager.incomingActive)
        XCTAssertEqual(stops, 2)
    }

    @MainActor
    func testIncomingFindAutoStops() async {
        let transport = MockFeatureTransport()
        transport.connect()
        let stopped = expectation(description: "Phone alert ended automatically")
        var time: TimeInterval = 50
        let manager = FindDeviceManager(
            transport: transport, now: { time }, startAudio: { _ in true }, stopAudio: { stopped.fulfill() }
        )
        XCTAssertEqual(transport.receiveFind(FeatureFind(mode: 1, durationSec: 1)), .ok)
        XCTAssertTrue(manager.incomingActive)
        await fulfillment(of: [stopped], timeout: 3)
        XCTAssertFalse(manager.incomingActive)
        time = 51.99
        XCTAssertEqual(transport.receiveFind(FeatureFind(mode: 1, durationSec: 1)), .busy)
        time = 52
        XCTAssertEqual(transport.receiveFind(FeatureFind(mode: 1, durationSec: 1)), .ok)
    }

    @MainActor
    func testNotificationAuthorizationAndEnableToggle() async throws {
        let transport = MockFeatureTransport()
        transport.connect()
        var authorization = WatchNotificationBridge.Authorization.notDetermined
        var requests = 0
        var posted: [WatchNotificationBridge.PostedNotification] = []
        let bridge = WatchNotificationBridge(
            transport: transport,
            readAuthorization: { authorization },
            requestAuthorization: {
                requests += 1
                authorization = .authorized
            },
            postNotification: { post, complete in
                posted.append(post)
                complete(true)
            }
        )
        let value = try notification(id: 100, category: 3)
        await bridge.refreshAuthorizationStatus()
        XCTAssertEqual(bridge.authorizationStatus, .notDetermined)
        XCTAssertEqual(requests, 0)
        XCTAssertEqual(transport.receiveNotification(value), .unavailable)
        authorization = .denied
        await bridge.refreshAuthorizationStatus()
        XCTAssertEqual(bridge.authorizationStatus, .denied)
        XCTAssertEqual(transport.receiveNotification(value), .denied)
        XCTAssertTrue(posted.isEmpty)
        await bridge.requestPermission()
        XCTAssertEqual(requests, 1)
        XCTAssertEqual(bridge.authorizationStatus, .authorized)
        bridge.isEnabled = false
        XCTAssertEqual(transport.receiveNotification(value), .unavailable)
        bridge.isEnabled = true
        XCTAssertEqual(transport.receiveNotification(value), .ok)
        XCTAssertEqual(posted.count, 1)
    }

    @MainActor
    func testNotificationCategoriesDismissActionAndLogPrivacy() async throws {
        let transport = MockFeatureTransport()
        transport.connect()
        var posted: [WatchNotificationBridge.PostedNotification] = []
        var logs: [String] = []
        let bridge = WatchNotificationBridge(
            transport: transport, readAuthorization: { .authorized },
            postNotification: { post, complete in
                posted.append(post)
                complete(true)
            },
            onLog: { logs.append($0) }
        )
        await bridge.refreshAuthorizationStatus()
        let categories = [
            "notif.category.general.name",
            "notif.category.message.name",
            "notif.category.call.name",
            "notif.category.alarm.name",
            "notif.category.health.name"
        ].map(LoxisL10n.tr)
        for (index, category) in categories.enumerated() {
            let id = UInt32(index + 1)
            let value = try notification(id: id, category: UInt8(index), source: "", summary: "  ")
            XCTAssertEqual(transport.receiveNotification(value), .ok)
            XCTAssertEqual(posted.last?.title, category)
            XCTAssertTrue(posted.last?.body.hasSuffix("\u{200B}\u{2060}") ?? false)
            XCTAssertEqual(posted.last?.threadIdentifier, "gw7.watch.forwarded")
            XCTAssertEqual(posted.last?.categoryIdentifier, "gw7.watch.notification.category.\(index)")
            XCTAssertEqual(posted.last?.notificationId, id)
        }
        let privateSource = "PRIVATE SOURCE"
        let privateSummary = "PRIVATE SUMMARY"
        let secret = try notification(id: 42, category: 1, source: privateSource, summary: privateSummary)
        XCTAssertEqual(transport.receiveNotification(secret), .ok)
        XCTAssertEqual(posted.last?.title, privateSource)
        XCTAssertEqual(posted.last?.body, privateSummary + "\u{200B}\u{2060}")

        let action = WatchNotificationBridge.dismissActionIdentifier
        let info = [WatchNotificationBridge.notificationIDKey: Int64(42)]
        XCTAssertFalse(bridge.handleNotificationAction(identifier: "other", userInfo: info))
        XCTAssertTrue(bridge.handleNotificationAction(identifier: action, userInfo: info))
        XCTAssertFalse(bridge.handleNotificationAction(identifier: action, userInfo: info))
        XCTAssertEqual(transport.dismissals, [FeatureDismiss(notificationId: 42)])
        XCTAssertEqual(bridge.activeDismissCount, 5)
        XCTAssertFalse(logs.joined().contains("42"))
        XCTAssertFalse(logs.joined().contains(privateSource))
        XCTAssertFalse(logs.joined().contains(privateSummary))
    }

    @MainActor
    func testNotificationAckWaitsForSystemPostCompletionAndPreservesCapOnFailure() async throws {
        let transport = MockFeatureTransport()
        transport.connect()
        var pendingCompletion: ((Bool) -> Void)?
        let bridge = WatchNotificationBridge(
            transport: transport,
            readAuthorization: { .authorized },
            postNotification: { _, complete in pendingCompletion = complete }
        )
        await bridge.refreshAuthorizationStatus()

        let handler = try XCTUnwrap(transport.notificationHandler)
        var acks: [FeatureStatus] = []
        handler(try notification(id: 77, category: 0)) { acks.append($0) }
        XCTAssertTrue(acks.isEmpty)
        XCTAssertEqual(bridge.activeDismissCount, 0)

        pendingCompletion?(false)
        XCTAssertEqual(acks, [.failed])
        XCTAssertEqual(bridge.activeDismissCount, 0)
        XCTAssertFalse(bridge.dismissNotification(id: 77))

        for id: UInt32 in 1...32 {
            handler(try notification(id: id, category: 1)) { acks.append($0) }
            pendingCompletion?(true)
            XCTAssertEqual(acks.last, .ok)
        }
        XCTAssertEqual(bridge.activeDismissCount, 32)

        handler(try notification(id: 33, category: 1)) { acks.append($0) }
        pendingCompletion?(false)
        XCTAssertEqual(acks.last, .failed)
        XCTAssertEqual(bridge.activeDismissCount, 32)
        XCTAssertTrue(bridge.dismissNotification(id: 1))
        XCTAssertEqual(bridge.activeDismissCount, 31)
    }

    @MainActor
    func testNotificationDismissCapacityTTLAndSessionBoundary() async throws {
        let transport = MockFeatureTransport()
        transport.connect()
        var time: TimeInterval = 0
        let bridge = WatchNotificationBridge(
            transport: transport, now: { time }, readAuthorization: { .authorized },
            postNotification: { _, complete in complete(true) }
        )
        await bridge.refreshAuthorizationStatus()
        for id: UInt32 in 1...33 {
            XCTAssertEqual(transport.receiveNotification(try notification(id: id)), .ok)
        }
        XCTAssertEqual(bridge.activeDismissCount, 32)
        XCTAssertFalse(bridge.dismissNotification(id: 1))
        time = 599.99
        XCTAssertTrue(bridge.dismissNotification(id: 2))
        time = 600
        XCTAssertFalse(bridge.dismissNotification(id: 3))
        XCTAssertEqual(bridge.activeDismissCount, 0)

        XCTAssertEqual(transport.receiveNotification(try notification(id: 50)), .ok)
        transport.disconnect()
        XCTAssertFalse(bridge.dismissNotification(id: 50))
        XCTAssertEqual(transport.dismissals.map(\.notificationId), [2])
    }

    @MainActor
    func testClipboardCancellationIgnoresLateAcknowledgements() async {
        let transport = MockFeatureTransport()
        transport.deferClipboardAck = true
        let bridge = ClipboardBridge(transport: transport, readClipboard: { String(repeating: "a", count: 400) })
        transport.connect()
        bridge.sendClipboard()
        let late = transport.pendingClipboard
        XCTAssertEqual(transport.clipboards.count, 1)
        bridge.cancelSend()
        XCTAssertFalse(bridge.isSending)
        bridge.sendClipboard()
        late?(.ok)
        XCTAssertEqual(transport.clipboards.count, 2)
        XCTAssertEqual(bridge.completedParts, 0)
        transport.disconnect()
        transport.pendingClipboard?(.ok)
        XCTAssertEqual(transport.clipboards.count, 2)
        XCTAssertEqual(bridge.sendStatus, .unavailable)
    }

    @MainActor
    func testClipboardRejectsOversizeAndClearsPartialOnDisconnect() async throws {
        let transport = MockFeatureTransport()
        let text = String(repeating: "ї", count: 100)
        var source = text
        let bridge = ClipboardBridge(transport: transport, readClipboard: { source })
        transport.connect(features: .clipboard)
        bridge.sendClipboard()
        XCTAssertEqual(bridge.sendStatus, .invalid)
        XCTAssertTrue(transport.clipboards.isEmpty)
        transport.connect()
        source = String(repeating: "a", count: 8193)
        bridge.sendClipboard()
        XCTAssertEqual(bridge.sendStatus, .invalid)
        XCTAssertTrue(transport.clipboards.isEmpty)
        let parts = try FeatureClipboard.parts(text, id: 42)
        XCTAssertEqual(transport.receiveClipboard(parts[0]), .ok)
        XCTAssertNil(bridge.receivedText)
        transport.disconnect()
        transport.connect()
        XCTAssertEqual(transport.receiveClipboard(parts[1]), .invalid)
        XCTAssertNil(bridge.receivedText)
        for part in parts { XCTAssertEqual(transport.receiveClipboard(part), .ok) }
        XCTAssertEqual(bridge.receivedText, text)
    }

    @MainActor
    func testClipboardManualSendCopyClearAndLogPrivacy() async throws {
        let transport = MockFeatureTransport()
        var pasteboard: String?
        var writes: [String] = []
        var logs: [String] = []
        let date = Date(timeIntervalSince1970: 42)
        let bridge = ClipboardBridge(
            transport: transport, readClipboard: { pasteboard }, writeClipboard: { writes.append($0) },
            now: { date }, onLog: { logs.append($0) }
        )
        bridge.sendClipboard()
        XCTAssertEqual(bridge.sendStatusText, LoxisL10n.tr("clipboard.empty"))
        pasteboard = ""
        bridge.sendClipboard()
        XCTAssertTrue(transport.clipboards.isEmpty)

        let privateSent = "PRIVATE SENT"
        pasteboard = privateSent + String(repeating: "😀", count: 40)
        transport.connect()
        bridge.sendClipboard()
        var assembly = ClipboardAssembly()
        let texts = try transport.clipboards.compactMap { try assembly.append($0, now: 1) }
        XCTAssertEqual(texts, [try XCTUnwrap(pasteboard)])
        XCTAssertEqual(bridge.sendStatus, .ok)
        XCTAssertEqual(bridge.lastSentByteCount, pasteboard?.utf8.count)
        XCTAssertEqual(bridge.completedParts, 2)

        let privateReceived = "PRIVATE RECEIVED"
        let incoming = FeatureClipboard(text: privateReceived)
        XCTAssertEqual(transport.receiveClipboard(incoming), .ok)
        XCTAssertEqual(bridge.receivedText, privateReceived)
        XCTAssertEqual(bridge.receivedAt, date)
        XCTAssertEqual(transport.receiveClipboard(FeatureClipboard(text: "")), .invalid)
        XCTAssertEqual(bridge.receivedText, privateReceived)
        XCTAssertEqual(bridge.receivedAt, date)
        XCTAssertTrue(writes.isEmpty)
        bridge.copyReceivedToClipboard()
        XCTAssertEqual(writes, [privateReceived])
        bridge.clearReceived()
        bridge.copyReceivedToClipboard()
        XCTAssertEqual(writes.count, 1)
        XCTAssertNil(bridge.receivedText)
        XCTAssertNil(bridge.receivedAt)

        bridge.isEnabled = false
        XCTAssertEqual(transport.receiveClipboard(incoming), .unavailable)
        XCTAssertNil(bridge.receivedText)
        XCTAssertFalse(logs.isEmpty)
        XCTAssertFalse(logs.joined().contains(privateSent))
        XCTAssertFalse(logs.joined().contains(privateReceived))
    }

    @MainActor
    func testIncomingTransportReplyFollowsMainActorUpdate() async throws {
        let transport = MockFeatureTransport()
        let bridge = ClipboardBridge(transport: transport)
        let handler = try XCTUnwrap(transport.clipboardHandler)
        let returned = DispatchSemaphore(value: 0)
        let status = await withCheckedContinuation { (continuation: CheckedContinuation<UInt8, Never>) in
            DispatchQueue.global().async {
                handler(FeatureClipboard(text: "From the transport queue")) { result in
                    continuation.resume(returning: result.rawValue)
                }
                returned.signal()
            }
            XCTAssertEqual(returned.wait(timeout: .now() + 1), .success)
            XCTAssertNil(bridge.receivedText)
        }
        XCTAssertEqual(status, FeatureStatus.ok.rawValue)
        XCTAssertEqual(bridge.receivedText, "From the transport queue")
    }

    @MainActor
    func testFocusMappingAndQuietStateRequestsAndSnapshots() async {
        let transport = MockFeatureTransport()
        var focus: (Bool, Bool?) = (false, true)
        let bridge = QuietModeBridge(transport: transport, readFocus: { focus })
        XCTAssertEqual(bridge.focusCode, 0)
        XCTAssertEqual(bridge.focusDisplayText, LoxisL10n.tr("focus.unknown"))
        focus = (true, nil)
        bridge.refreshFocusStatus()
        XCTAssertEqual(bridge.focusCode, 0)
        XCTAssertEqual(bridge.focusDisplayText, LoxisL10n.tr("focus.unknown"))

        focus = (true, false)
        transport.connect()
        XCTAssertEqual(bridge.focusCode, 1)
        XCTAssertEqual(bridge.focusDisplayText, LoxisL10n.tr("focus.off"))
        XCTAssertEqual(transport.quietSnapshots, [FeatureQuietState(quietEnabled: false, focusStatus: 1, source: 0)])

        focus = (true, true)
        bridge.refreshFocusStatus()
        XCTAssertEqual(bridge.focusCode, 2)
        XCTAssertEqual(bridge.focusDisplayText, LoxisL10n.tr("focus.active"))
        XCTAssertEqual(transport.quietSnapshots.last, FeatureQuietState(quietEnabled: false, focusStatus: 2, source: 2))

        transport.quietResult = FeatureQuietAck(status: .ok, effectiveQuietEnabled: false)
        bridge.setQuietMode(true)
        XCTAssertEqual(transport.quietRequests.last,
                       FeatureQuietState(quietEnabled: true, focusStatus: 2, source: 1, applyWatchDnd: true))
        XCTAssertFalse(bridge.isQuietModeEnabled)
        XCTAssertEqual(bridge.lastSyncStatus, .ok)

        let request = FeatureQuietState(quietEnabled: true, focusStatus: 1, source: 1)
        XCTAssertEqual(transport.receiveQuiet(request, true), FeatureQuietAck(status: .ok, effectiveQuietEnabled: true))
        XCTAssertTrue(bridge.isQuietModeEnabled)
        XCTAssertEqual(bridge.remoteFocusStatus, 1)
        let snapshot = FeatureQuietState(quietEnabled: false, focusStatus: 2, source: 0)
        XCTAssertEqual(transport.receiveQuiet(snapshot, false), FeatureQuietAck(status: .ok, effectiveQuietEnabled: true))
        XCTAssertTrue(bridge.isQuietModeEnabled)
        XCTAssertEqual(bridge.remoteFocusStatus, 2)
        XCTAssertEqual(transport.quietRequests.count, 1)

        transport.quietResult = nil
        bridge.applyWatchDnd = false
        XCTAssertEqual(transport.quietRequests.last,
                       FeatureQuietState(quietEnabled: true, focusStatus: 2, source: 1))
        bridge.applyWatchDnd = true
        XCTAssertEqual(transport.quietRequests.last,
                       FeatureQuietState(quietEnabled: true, focusStatus: 2, source: 1, applyWatchDnd: true))

        let watchDndOff = FeatureQuietState(quietEnabled: false, focusStatus: 1, source: 2)
        XCTAssertEqual(transport.receiveQuiet(watchDndOff, false),
                       FeatureQuietAck(status: .ok, effectiveQuietEnabled: false))
        XCTAssertFalse(bridge.isQuietModeEnabled)
        XCTAssertEqual(bridge.remoteFocusDisplayText, LoxisL10n.tr("focus.off"))
    }

    @MainActor
    func testQuietShortcutParsingExecutionAndOfflineSync() async throws {
        let transport = MockFeatureTransport()
        let bridge = QuietModeBridge(transport: transport, readFocus: { (false, nil) })
        bridge.applyWatchDnd = false
        let enable = try XCTUnwrap(URL(string: "LOXISDROP://QUIET?enabled=1"))
        let disable = try XCTUnwrap(URL(string: QuietModeBridge.disableShortcutURL))
        let toggle = try XCTUnwrap(URL(string: QuietModeBridge.toggleShortcutURL))
        XCTAssertEqual(QuietModeBridge.parseShortcutURL(enable), .enable)
        XCTAssertEqual(QuietModeBridge.parseShortcutURL(disable), .disable)
        XCTAssertEqual(QuietModeBridge.parseShortcutURL(toggle), .toggle)
        for string in ["https://quiet?enabled=1", "loxisdrop://share?enabled=1", "loxisdrop://quiet?enabled=2",
                       "loxisdrop://quiet", "loxisdrop://quiet?enabled=1&enabled=0", "loxisdrop://quiet/file?enabled=1"] {
            let url = try XCTUnwrap(URL(string: string))
            XCTAssertNil(QuietModeBridge.parseShortcutURL(url))
            XCTAssertFalse(bridge.handleShortcutURL(url))
        }

        XCTAssertTrue(bridge.handleShortcutURL(enable))
        XCTAssertTrue(bridge.isQuietModeEnabled)
        XCTAssertTrue(transport.quietRequests.isEmpty)
        transport.connect(features: .quietMode)
        XCTAssertEqual(transport.quietSnapshots.last, FeatureQuietState(quietEnabled: true, focusStatus: 0, source: 0))
        XCTAssertEqual(transport.quietRequests.last,
                       FeatureQuietState(quietEnabled: true, focusStatus: 0, source: 3, shortcutTriggered: true))
        XCTAssertTrue(bridge.handleShortcutURL(toggle))
        XCTAssertFalse(bridge.isQuietModeEnabled)
        XCTAssertTrue(bridge.handleShortcutURL(toggle))
        XCTAssertTrue(bridge.isQuietModeEnabled)
        XCTAssertTrue(bridge.handleShortcutURL(disable))
        XCTAssertFalse(bridge.isQuietModeEnabled)
    }

    @MainActor
    func testSleepShortcutKeepsLatestOfflineCommandAcrossBridgeRestart() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let offlineTransport = MockFeatureTransport()
        let offline = QuietModeBridge(transport: offlineTransport, defaults: defaults)
        XCTAssertTrue(offline.handleShortcutURL(try XCTUnwrap(URL(string: QuietModeBridge.enterSleepShortcutURL))))
        XCTAssertTrue(offline.handleShortcutURL(try XCTUnwrap(URL(string: QuietModeBridge.leaveSleepShortcutURL))))

        let transport = MockFeatureTransport()
        let bridge = QuietModeBridge(transport: transport, readFocus: { (false, nil) }, defaults: defaults)
        transport.connect(features: .quietMode)
        XCTAssertTrue(transport.quietRequests.isEmpty)
        transport.connect(features: [.quietMode, .sleepPowerSaving])
        XCTAssertEqual(transport.quietRequests, [
            FeatureQuietState(quietEnabled: false, focusStatus: 0, source: 3,
                              shortcutTriggered: true, sleepPowerSaving: true)
        ])
        transport.connect(features: .quietMode)
        transport.connect(features: [.quietMode, .sleepPowerSaving])
        XCTAssertEqual(transport.quietRequests.count, 1)
        XCTAssertFalse(bridge.isQuietModeEnabled)
    }

    @MainActor
    func testOnlyLatestSleepAndWorkReplayAfterDisconnect() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let transport = MockFeatureTransport()
        let bridge = QuietModeBridge(transport: transport, defaults: defaults)
        transport.connect(features: [.quietMode, .sleepPowerSaving, .workMode])
        transport.disconnect()
        bridge.setSleepPowerSaving(true)
        bridge.setWorkVibration(true)
        bridge.setSleepPowerSaving(false)
        bridge.setWorkVibration(false)
        XCTAssertTrue(transport.quietRequests.isEmpty)
        transport.quietResult = FeatureQuietAck(status: .ok, effectiveQuietEnabled: false)
        transport.connect(features: [.quietMode, .sleepPowerSaving, .workMode])
        XCTAssertEqual(transport.quietRequests.filter(\.sleepPowerSaving).map(\.quietEnabled), [false])
        XCTAssertEqual(transport.quietRequests.filter(\.workMode).map(\.quietEnabled), [false])
        transport.disconnect()
        transport.connect(features: [.quietMode, .sleepPowerSaving, .workMode])
        XCTAssertEqual(transport.quietRequests.count, 2)
    }

    @MainActor
    func testSleepOffSupersedesBusySleepOnBeforeRetry() async throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let transport = MockFeatureTransport()
        let bridge = QuietModeBridge(transport: transport, defaults: defaults)
        transport.connect(features: [.quietMode, .sleepPowerSaving])
        transport.quietResult = FeatureQuietAck(status: .busy, effectiveQuietEnabled: false)
        bridge.setSleepPowerSaving(true)
        transport.quietResult = FeatureQuietAck(status: .ok, effectiveQuietEnabled: false)
        bridge.setSleepPowerSaving(false)
        try await Task.sleep(nanoseconds: 1_250_000_000)
        XCTAssertEqual(transport.quietRequests.map(\.quietEnabled), [true, false])
        XCTAssertTrue(transport.quietRequests.allSatisfy { $0.sleepPowerSaving && !$0.workMode })
        XCTAssertEqual(bridge.sleepDeliveryStatus, .ok)
        XCTAssertFalse(bridge.hasPendingSleepPowerSaving)
    }

    @MainActor
    func testDeniedSleepOffDoesNotReplayAfterReconnect() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let transport = MockFeatureTransport()
        let bridge = QuietModeBridge(transport: transport, defaults: defaults)
        transport.connect(features: [.quietMode, .sleepPowerSaving])
        transport.quietResult = FeatureQuietAck(status: .denied, effectiveQuietEnabled: true)
        bridge.setSleepPowerSaving(false)
        XCTAssertEqual(bridge.sleepDeliveryStatus, .denied)
        XCTAssertFalse(bridge.hasPendingSleepPowerSaving)
        transport.connect(features: .quietMode)
        transport.connect(features: [.quietMode, .sleepPowerSaving])
        XCTAssertEqual(transport.quietRequests.map(\.quietEnabled), [false])
    }

    @MainActor
    func testSleepOffRetriesAfterATransientFailureOnTheSameChannel() async throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let transport = MockFeatureTransport()
        let bridge = QuietModeBridge(transport: transport, defaults: defaults)
        transport.connect(features: [.quietMode, .sleepPowerSaving])
        transport.quietResult = FeatureQuietAck(status: .failed, effectiveQuietEnabled: false)
        bridge.setSleepPowerSaving(false)
        XCTAssertTrue(bridge.hasPendingSleepPowerSaving)
        XCTAssertNil(bridge.sleepDeliveryStatus)
        XCTAssertEqual(transport.quietRequests.count, 1)

        transport.quietResult = FeatureQuietAck(status: .ok, effectiveQuietEnabled: false)
        try await Task.sleep(nanoseconds: 1_250_000_000)

        XCTAssertEqual(transport.quietRequests.count, 2)
        XCTAssertEqual(transport.quietRequests.first, transport.quietRequests.last)
        XCTAssertEqual(bridge.sleepDeliveryStatus, .ok)
        XCTAssertFalse(bridge.hasPendingSleepPowerSaving)
    }

    @MainActor
    func testWorkActionKeepsLatestOfflineCommandAcrossBridgeRestart() throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let offline = QuietModeBridge(transport: MockFeatureTransport(), defaults: defaults)
        offline.setWorkVibration(true)
        offline.setWorkVibration(false)
        XCTAssertTrue(offline.hasPendingWorkVibration)

        let transport = MockFeatureTransport()
        let bridge = QuietModeBridge(transport: transport, readFocus: { (false, nil) }, defaults: defaults)
        transport.connect(features: .quietMode)
        XCTAssertTrue(transport.quietRequests.isEmpty)
        transport.connect(features: [.quietMode, .workMode])
        XCTAssertEqual(transport.quietRequests, [
            FeatureQuietState(quietEnabled: false, focusStatus: 0, source: 3,
                              shortcutTriggered: true, workMode: true)
        ])
        XCTAssertFalse(bridge.hasPendingWorkVibration)
        XCTAssertEqual(bridge.workDeliveryStatus, .ok)

        transport.quietResult = FeatureQuietAck(status: .denied, effectiveQuietEnabled: false)
        bridge.setWorkVibration(true)
        XCTAssertEqual(bridge.workDeliveryStatus, .denied)
        XCTAssertTrue(bridge.hasPendingWorkVibration)
    }

    private func notification(
        id: UInt32, category: UInt8 = 0, source: String? = nil, summary: String? = nil
    ) throws -> FeatureNotification {
        let sourceBytes = Array((source ?? "").utf8)
        let summaryBytes = Array((summary ?? "").utf8)
        let flags: UInt8 = (source == nil ? 0 : 1) | (summary == nil ? 0 : 2)
        var bytes = (0..<4).map { UInt8(truncatingIfNeeded: id >> ($0 * 8)) }
        bytes += [category, flags, UInt8(sourceBytes.count), UInt8(summaryBytes.count)]
        return try FeatureNotification(bytes + sourceBytes + summaryBytes)
    }
}

private final class MockFeatureTransport: FeatureChannelTransport {
    private var connection = FeatureConnectionState(connected: false, agreedFeatures: [])
    private var observers: [UUID: (FeatureConnectionState) -> Void] = [:]
    var findHandler: ((FeatureFind, @escaping (FeatureStatus) -> Void) -> Void)?
    var findStopHandler: (() -> Void)?
    var notificationHandler: ((FeatureNotification, @escaping (FeatureStatus) -> Void) -> Void)?
    var clipboardHandler: ((FeatureClipboard, @escaping (FeatureStatus) -> Void) -> Void)?
    var quietHandler: ((FeatureQuietState, Bool, @escaping (FeatureQuietAck) -> Void) -> Void)?

    var findResult: FeatureStatus? = .ok
    var deferFindStart = false
    var pendingFindStart: (() -> Void)?
    var pendingFind: ((FeatureStatus) -> Void)?
    var quietResult: FeatureQuietAck?
    private(set) var findRequests: [FeatureFind] = []
    private(set) var findStopCount = 0
    private(set) var dismissals: [FeatureDismiss] = []
    var deferClipboardAck = false
    var pendingClipboard: ((FeatureStatus) -> Void)?
    private(set) var clipboards: [FeatureClipboard] = []
    private(set) var quietRequests: [FeatureQuietState] = []
    private(set) var quietSnapshots: [FeatureQuietState] = []

    func connect(features: FeatureMask = .all) {
        publish(FeatureConnectionState(connected: true, agreedFeatures: features))
    }

    func disconnect() {
        publish(FeatureConnectionState(connected: false, agreedFeatures: []))
    }

    private func publish(_ state: FeatureConnectionState) {
        connection = state
        for observer in observers.values { observer(state) }
    }

    func observeConnection(_ observer: @escaping (FeatureConnectionState) -> Void) -> UUID {
        let id = UUID()
        observers[id] = observer
        observer(connection)
        return id
    }

    func removeConnectionObserver(_ id: UUID) { observers.removeValue(forKey: id) }

    func find(_ value: FeatureFind, window: FeatureDispatchWindow?, completion: @escaping (FeatureStatus) -> Void) {
        let start = { [weak self] in
            guard let self else { return }
            self.pendingFindStart = nil
            guard window?.canStart() != false else { completion(.failed); return }
            self.findRequests.append(value)
            window?.onStarted()
            if let result = self.findResult { completion(result) } else { self.pendingFind = completion }
        }
        if deferFindStart { pendingFindStart = start } else { start() }
    }

    func findStop(completion: ((FeatureStatus) -> Void)?) {
        findStopCount += 1
        completion?(.ok)
    }

    func dismiss(_ value: FeatureDismiss, completion: @escaping (FeatureStatus) -> Void) {
        dismissals.append(value)
        completion(.ok)
    }

    func clipboardPush(_ value: FeatureClipboard, completion: @escaping (FeatureStatus) -> Void) {
        clipboards.append(value)
        if deferClipboardAck { pendingClipboard = completion }
        else { completion(.ok) }
    }

    func quietState(_ value: FeatureQuietState, completion: @escaping (FeatureQuietAck) -> Void) {
        quietRequests.append(value)
        completion(quietResult ?? FeatureQuietAck(status: .ok, effectiveQuietEnabled: value.quietEnabled))
    }

    func quietSnapshot(_ value: FeatureQuietState, completion: ((FeatureStatus) -> Void)?) {
        quietSnapshots.append(value)
        completion?(.ok)
    }

    // These helpers invoke the bridge on the main actor, where featureMainAsync runs inline.
    @MainActor
    func receiveFind(_ value: FeatureFind) -> FeatureStatus? {
        captureReply { findHandler?(value, $0) }
    }

    @MainActor
    func receiveNotification(_ value: FeatureNotification) -> FeatureStatus? {
        captureReply { notificationHandler?(value, $0) }
    }

    @MainActor
    func receiveClipboard(_ value: FeatureClipboard) -> FeatureStatus? {
        captureReply { clipboardHandler?(value, $0) }
    }

    @MainActor
    func receiveQuiet(_ value: FeatureQuietState, _ isRequest: Bool) -> FeatureQuietAck? {
        captureReply { quietHandler?(value, isRequest, $0) }
    }

    private func captureReply<Value>(_ handle: (@escaping (Value) -> Void) -> Void) -> Value? {
        var result: Value?
        handle { result = $0 }
        return result
    }

    func onFind(_ handler: ((FeatureFind, @escaping (FeatureStatus) -> Void) -> Void)?) { findHandler = handler }
    func onFindStop(_ handler: (() -> Void)?) { findStopHandler = handler }
    func onNotification(_ handler: ((FeatureNotification, @escaping (FeatureStatus) -> Void) -> Void)?) { notificationHandler = handler }
    func onClipboardPush(_ handler: ((FeatureClipboard, @escaping (FeatureStatus) -> Void) -> Void)?) { clipboardHandler = handler }
    func onQuietState(_ handler: ((FeatureQuietState, Bool, @escaping (FeatureQuietAck) -> Void) -> Void)?) { quietHandler = handler }
    func onBattery(_ handler: ((FeatureBattery) -> Void)?) {}
}
