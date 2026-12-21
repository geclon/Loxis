import Foundation
import XCTest
@testable import WearProxy

final class WatchTransferDestinationTests: XCTestCase {
    func testReconnectRequiresSameAuthenticatedWatchAndTransport() {
        let peer = UUID()
        let selected = WatchTransferDestination(connection: UUID(), mode: .wifiFast, authenticatedPeer: peer)
        XCTAssertTrue(selected.permits(.init(connection: UUID(), mode: .wifiFast, authenticatedPeer: peer)))
        XCTAssertFalse(selected.permits(.init(connection: UUID(), mode: .wifiFast, authenticatedPeer: UUID())))
        XCTAssertFalse(selected.permits(.init(connection: UUID(), mode: .wifiFast, authenticatedPeer: nil)))
        XCTAssertFalse(selected.permits(.init(connection: UUID(), mode: .bluetoothPowerSaving, authenticatedPeer: peer)))
    }

    func testLegacySessionCannotBeResumedOnANewConnection() {
        let selected = WatchTransferDestination(connection: UUID(), mode: .bluetoothPowerSaving, authenticatedPeer: nil)
        XCTAssertTrue(selected.permits(selected))
        XCTAssertFalse(selected.permits(.init(connection: UUID(), mode: .bluetoothPowerSaving, authenticatedPeer: nil)))
        XCTAssertFalse(selected.permits(.init(connection: UUID(), mode: .bluetoothPowerSaving, authenticatedPeer: UUID())))
        XCTAssertFalse(selected.permits(.init(connection: selected.connection, mode: .wifiFast, authenticatedPeer: nil)))
    }
}
