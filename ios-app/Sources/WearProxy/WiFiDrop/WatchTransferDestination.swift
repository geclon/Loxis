import Foundation

/// A LAN URL can change on reconnect, and the Bluetooth endpoint is shared by
/// all watches. Neither is a peer identity. An old watch without a verified ID
/// may resume only on the very same live connection, never after a reconnect.
struct WatchTransferDestination {
    let connection: UUID
    let mode: LDropTransportMode
    let authenticatedPeer: UUID?

    func permits(_ current: Self) -> Bool {
        guard mode == current.mode else { return false }
        if let authenticatedPeer { return current.authenticatedPeer == authenticatedPeer }
        return connection == current.connection
    }
}
