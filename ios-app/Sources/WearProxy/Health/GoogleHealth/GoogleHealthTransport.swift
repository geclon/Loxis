import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
#if canImport(Security)
import Security
#endif

struct GoogleHealthHTTPResponse {
    let status: Int
    let body: Data
    var retryAfter: String? = nil
}
protocol GoogleHealthHTTP {
    func send(_ request: URLRequest, limit: Int) async throws -> GoogleHealthHTTPResponse
}

// No redirects, persistent cookies, cached credentials, or automatic cross-origin replay.
private final class GoogleHealthNoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
final class GoogleHealthURLSession: GoogleHealthHTTP {
    private let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.httpShouldSetCookies = false
        c.httpCookieStorage = nil
        c.urlCredentialStorage = nil
        c.urlCache = nil
        c.requestCachePolicy = .reloadIgnoringLocalCacheData
        c.timeoutIntervalForRequest = 20
        c.timeoutIntervalForResource = 45
        return URLSession(configuration: c, delegate: GoogleHealthNoRedirect(), delegateQueue: nil)
    }()
    deinit { session.invalidateAndCancel() }

    func send(_ request: URLRequest, limit: Int) async throws -> GoogleHealthHTTPResponse {
        // Transport itself enforces host/path/method constraints, independent of its caller.
        guard let url = request.url, url.scheme == "https", url.port == nil,
              url.user == nil, url.password == nil, url.fragment == nil,
              (url.host == "health.googleapis.com" && url.path.hasPrefix("/v4/users/me/") && request.httpMethod == "GET"
                || url.host == "oauth2.googleapis.com" && ["/token", "/revoke"].contains(url.path)
                    && url.query == nil && request.httpMethod == "POST") else {
            throw GoogleHealthError.badResponse
        }
        #if canImport(Darwin)
        do {
            let (stream, response) = try await session.bytes(for: request)
            guard let http = response as? HTTPURLResponse else {
                stream.task.cancel(); throw GoogleHealthError.badResponse
            }
            if http.expectedContentLength > Int64(limit) {
                stream.task.cancel(); throw GoogleHealthError.badResponse
            }
            var data = Data()
            for try await byte in stream {
                if data.count >= limit {
                    stream.task.cancel(); throw GoogleHealthError.badResponse
                }
                data.append(byte)
            }
            return GoogleHealthHTTPResponse(status: http.statusCode, body: data,
                                            retryAfter: http.value(forHTTPHeaderField: "Retry-After"))
        } catch let error as GoogleHealthError { throw error }
        catch is CancellationError { throw GoogleHealthError.cancelled }
        catch let error as URLError where error.code == .cancelled { throw GoogleHealthError.cancelled }
        catch { throw GoogleHealthError.offline }
        #else
        // Non-Apple test builds use an injected transport. Do not silently enable a
        // less strictly bounded/redirect-controlled networking implementation.
        throw GoogleHealthError.offline
        #endif
    }
}

struct GoogleHealthKeychain: GoogleHealthCredentialStore {
    #if canImport(Security)
    private var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "com.loxis.app.google-health.oauth.v1",
         kSecAttrAccount as String: "active-connection",
         kSecAttrSynchronizable as String: false]
    }
    #endif
    func read() throws -> Data? {
        #if canImport(Security)
        var q = query
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data else { throw GoogleHealthError.storage }
        return data
        #else
        throw GoogleHealthError.storage
        #endif
    }
    func write(_ bytes: Data) throws {
        #if canImport(Security)
        let values: [String: Any] = [kSecValueData as String: bytes,
                                     kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        let status = SecItemUpdate(query as CFDictionary, values as CFDictionary)
        if status == errSecItemNotFound {
            let add = query.merging(values) { _, new in new }
            guard SecItemAdd(add as CFDictionary, nil) == errSecSuccess else { throw GoogleHealthError.storage }
        } else if status != errSecSuccess { throw GoogleHealthError.storage }
        #else
        throw GoogleHealthError.storage
        #endif
    }
    func remove() throws {
        #if canImport(Security)
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw GoogleHealthError.storage }
        #else
        throw GoogleHealthError.storage
        #endif
    }
}

enum GoogleHealthOAuth {
    static let callbackPath = "/oauth2callback"
    static func scheme(for clientID: String) throws -> String {
        let suffix = ".apps.googleusercontent.com"
        guard clientID.hasSuffix(suffix), clientID.utf8.count <= 256 else { throw GoogleHealthError.clientID }
        let prefix = clientID.dropLast(suffix.count)
        guard !prefix.isEmpty,
              prefix.utf8.allSatisfy({ (48...57).contains($0) || (97...122).contains($0) || $0 == 45 }),
              prefix.first != "-", prefix.last != "-" else { throw GoogleHealthError.clientID }
        return "com.googleusercontent.apps." + prefix
    }
    static func registeredSchemes() -> Set<String> {
        let types = Bundle.main.object(forInfoDictionaryKey: "CFBundleURLTypes") as? [[String: Any]] ?? []
        return Set(types.flatMap { $0["CFBundleURLSchemes"] as? [String] ?? [] })
    }
    static func randomString() -> String {
        var rng = SystemRandomNumberGenerator()
        return base64URL(Data((0..<32).map { _ in UInt8.random(in: 0...255, using: &rng) }))
    }
    static func base64URL(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
    static func form(_ parameters: [(String, String)]) throws -> Data {
        let allowed = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~")
        var fields: [String] = []
        for (key, value) in parameters {
            guard let k = key.addingPercentEncoding(withAllowedCharacters: allowed),
                  let v = value.addingPercentEncoding(withAllowedCharacters: allowed) else { throw GoogleHealthError.badResponse }
            fields.append(k + "=" + v)
        }
        return Data(fields.joined(separator: "&").utf8)
    }
}
