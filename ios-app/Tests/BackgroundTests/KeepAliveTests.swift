import AVFoundation
import XCTest
import UIKit

final class KeepAliveTests: XCTestCase {
    @MainActor
    func testBLEAssertionEndsOnSleepOrLossOfEligibility() {
        var begins = 0
        var ended: [UIBackgroundTaskIdentifier] = []
        var expire: (@MainActor () -> Void)?
        let assertion = BLEBurstBackgroundAssertion(begin: { handler in
            begins += 1
            expire = handler
            return UIBackgroundTaskIdentifier(rawValue: begins)
        }, end: { ended.append($0) })

        assertion.update(eligible: false, burst: true, sleeping: false, traffic: true)
        XCTAssertEqual(begins, 0)
        assertion.update(eligible: true, burst: true, sleeping: false, traffic: false)
        assertion.update(eligible: true, burst: false, sleeping: true, traffic: true)
        XCTAssertEqual(begins, 1)
        XCTAssertTrue(ended.isEmpty)
        let firstExpiration = expire
        assertion.update(eligible: true, burst: false, sleeping: true, traffic: false)
        XCTAssertEqual(ended.map(\.rawValue), [1])

        assertion.update(eligible: true, burst: false, sleeping: false, traffic: true)
        firstExpiration?()
        XCTAssertEqual(ended.count, 1)
        expire?()
        assertion.update(eligible: true, burst: false, sleeping: false, traffic: true)
        XCTAssertEqual(begins, 2)
        XCTAssertEqual(ended.map(\.rawValue), [1, 2])
        assertion.update(eligible: true, burst: false, sleeping: false, traffic: false, wake: true)
        assertion.update(eligible: false, burst: false, sleeping: false, traffic: false)
        XCTAssertEqual(ended.map(\.rawValue), [1, 2, 3])
    }

    @MainActor
    func testBLEAssertionCancelsIdleGraceWhileTrafficFlows() async {
        var ended = 0
        let assertion = BLEBurstBackgroundAssertion(idleGrace: 10_000_000,
            begin: { _ in UIBackgroundTaskIdentifier(rawValue: 1) }, end: { _ in ended += 1 })
        assertion.update(eligible: true, burst: true, sleeping: false, traffic: false)
        assertion.update(eligible: true, burst: true, sleeping: false, traffic: true)
        try? await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(ended, 0)
        assertion.update(eligible: true, burst: true, sleeping: false, traffic: false)
        try? await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(ended, 1)
        assertion.update(eligible: true, burst: true, sleeping: false, traffic: false)
        XCTAssertEqual(ended, 1)
    }

    func testRejectedStartCleansUpAndAllowsExplicitRetry() {
        let fixture = Fixture()
        fixture.nextPlaySucceeds = false

        XCTAssertFalse(fixture.audio.start())
        XCTAssertFalse(fixture.audio.isRunning)
        XCTAssertEqual(fixture.deactivations, 1)
        fixture.postReset()
        XCTAssertEqual(fixture.players.count, 1)

        fixture.nextPlaySucceeds = true
        XCTAssertTrue(fixture.audio.start())
        XCTAssertTrue(fixture.audio.isRunning)
        XCTAssertEqual(fixture.players.count, 2)
    }

    func testActivationErrorLeavesPlaybackInactive() {
        let fixture = Fixture()
        fixture.failActivation = true

        XCTAssertFalse(fixture.audio.start())
        XCTAssertFalse(fixture.audio.isRunning)
        XCTAssertTrue(fixture.players.isEmpty)
        XCTAssertEqual(fixture.deactivations, 0)
    }

    func testResetRebuildsPlayerAndFailedResetDoesNotLoop() {
        let fixture = Fixture()
        XCTAssertTrue(fixture.audio.start())
        fixture.postReset()
        XCTAssertTrue(fixture.audio.isRunning)
        XCTAssertEqual(fixture.players.count, 2)

        fixture.nextPlaySucceeds = false
        fixture.postReset()
        XCTAssertFalse(fixture.audio.isRunning)
        XCTAssertEqual(fixture.deactivations, 1)
        fixture.postReset()
        XCTAssertEqual(fixture.players.count, 3)
    }

    func testInterruptionResumesOnceAndStopCancelsPendingRecovery() {
        let fixture = Fixture()
        XCTAssertTrue(fixture.audio.start())

        fixture.postInterruption(.began)
        XCTAssertFalse(fixture.audio.isRunning)
        XCTAssertFalse(fixture.audio.start())
        fixture.postInterruption(.ended)
        fixture.postInterruption(.ended)
        XCTAssertTrue(fixture.audio.isRunning)
        XCTAssertEqual(fixture.players[0].playCalls, 2)

        fixture.postInterruption(.began)
        fixture.audio.stop()
        fixture.postInterruption(.ended)
        XCTAssertFalse(fixture.audio.isRunning)
        XCTAssertEqual(fixture.players[0].playCalls, 2)
    }

    func testFailedInterruptionResumeClearsPlayback() {
        let fixture = Fixture()
        XCTAssertTrue(fixture.audio.start())
        fixture.players[0].playSucceeds = false
        fixture.postInterruption(.began)
        fixture.postInterruption(.ended)

        XCTAssertFalse(fixture.audio.isRunning)
        XCTAssertEqual(fixture.deactivations, 1)
        fixture.postInterruption(.ended)
        XCTAssertEqual(fixture.players[0].playCalls, 2)
    }
}

private final class Fixture {
    let notifications = NotificationCenter()
    var nextPlaySucceeds = true
    var failActivation = false
    var deactivations = 0
    var players: [Player] = []

    lazy var audio = SilentAudioKeepAlive(
        activateSession: { [weak self] in
            if self?.failActivation == true { throw ActivationError.rejected }
        },
        deactivateSession: { [weak self] in self?.deactivations += 1 },
        makePlayer: { [unowned self] in
            let player = Player(playSucceeds: self.nextPlaySucceeds)
            self.players.append(player)
            return player
        },
        notifications: notifications
    )

    func postReset() {
        notifications.post(name: AVAudioSession.mediaServicesWereResetNotification, object: nil)
    }

    func postInterruption(_ type: AVAudioSession.InterruptionType) {
        notifications.post(
            name: AVAudioSession.interruptionNotification,
            object: nil,
            userInfo: [AVAudioSessionInterruptionTypeKey: type.rawValue]
        )
    }

    enum ActivationError: Error {
        case rejected
    }
}

private final class Player: KeepAlivePlayer {
    var playSucceeds: Bool
    var isPlaying = false
    var playCalls = 0

    init(playSucceeds: Bool) {
        self.playSucceeds = playSucceeds
    }

    func play() -> Bool {
        playCalls += 1
        isPlaying = playSucceeds
        return playSucceeds
    }

    func stop() {
        isPlaying = false
    }
}

