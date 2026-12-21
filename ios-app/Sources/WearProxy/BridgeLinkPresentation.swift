/// Evidence available to the iPhone dashboard. A negotiated proxy, feature HELLO/ACK,
/// or total byte count is not an end-to-end internet check by a watch app.
struct BridgeLinkPresentation {
    enum Headline: String {
        case disconnected = "bridge.status.disconnected"
        case scanning = "bridge.status.scanning"
        case connected = "bridge.status.connected"
        case proxyReady = "bridge.status.proxy_ready"
        case controlsReady = "bridge.status.controls_ready"
        case bothReady = "bridge.status.both_ready"
        case waitingControls = "bridge.status.waiting_controls"
        case serviceUnavailable = "bridge.status.service_unavailable"

        func activeDetailKey(controlsWereReady: Bool) -> String? {
            switch self {
            case .proxyReady where controlsWereReady:
                return "bridge.status.proxy_controls_reconnecting"
            case .proxyReady, .controlsReady, .bothReady:
                return rawValue
            default:
                return nil
            }
        }
    }

    let running: Bool
    let scanning: Bool
    let bluetoothLinked: Bool
    let proxyNegotiated: Bool
    let controlsReady: Bool
    let internetEnabled: Bool
    let serviceUnavailable: Bool

    var bluetoothConfirmed: Bool { bluetoothLinked || proxyReady || controlsReady }
    var proxyReady: Bool { internetEnabled && proxyNegotiated }
    var headline: Headline {
        if proxyReady { return controlsReady ? .bothReady : .proxyReady }
        if controlsReady { return .controlsReady }
        if internetEnabled && serviceUnavailable { return .serviceUnavailable }
        if bluetoothConfirmed { return .connected }
        if !internetEnabled && running { return .waitingControls }
        return scanning ? .scanning : .disconnected
    }
    var proxyStatusKey: String {
        guard internetEnabled else { return "watch.common.disabled" }
        return proxyReady ? "bridge.connection.proxy_ready" : "bridge.connection.bt_unconfirmed"
    }
    var controlsStatusKey: String {
        controlsReady ? "bridge.connection.controls_ready" : "bridge.connection.controls_not_ready"
    }
    var internetStatusKey: String {
        internetEnabled ? "bridge.connection.internet_unverified" : "watch.common.disabled"
    }
}
