import Foundation

public final class BleWatchHttpTransport: WatchHttpTransport, @unchecked Sendable {
    private let tunnel: BleDropTunnelServer

    public init(tunnel: BleDropTunnelServer) {
        self.tunnel = tunnel
    }

    public func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        guard let url = request.url,
              let components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            throw WatchFSError.invalidEndpoint
        }
        var target = components.percentEncodedPath
        if let query = components.percentEncodedQuery { target += "?" + query }
        return try await tunnel.sendRequest(method: request.httpMethod ?? "GET", target: target,
                                            headers: request.allHTTPHeaderFields ?? [:],
                                            body: request.httpBody ?? Data(), timeout: max(60, min(120, request.timeoutInterval)))
    }
}
