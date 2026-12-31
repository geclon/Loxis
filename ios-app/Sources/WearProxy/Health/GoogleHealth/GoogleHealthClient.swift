import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
#if canImport(CryptoKit)
import CryptoKit
#endif

// All mutable session state is serialized on the main actor; only opaque JSON
// data points cross into the import layer. No Health records or UI live here.
@MainActor public final class GoogleHealthClient {
    public static let shared = GoogleHealthClient(store: GoogleHealthKeychain(), http: GoogleHealthURLSession(),
        onInvalidate: { HealthPhoneSync.shared.cancelCloudImport() },
        onConnectionChanged: { HealthPhoneSync.shared.setActiveGoogleAccount(account: $0) })
    private struct Pending {
        let clientID: String, scheme: String, state: String, verifier: String
        let scopes: Set<GoogleHealthScope>, expiresAt: Date
        let expectedAccountID: String?
        var redirect: String { scheme + ":" + GoogleHealthOAuth.callbackPath }
    }
    private struct TokenReply: Decodable {
        let access_token: String, token_type: String, expires_in: Double
        let refresh_token: String?, scope: String?
    }
    private struct TokenError: Decodable { let error: String }
    private struct IdentityReply: Decodable { let healthUserId: String }

    private let store: GoogleHealthCredentialStore
    private let http: GoogleHealthHTTP
    private let schemes: () -> Set<String>
    private let now: () -> Date
    private let makeChallenge: (String) throws -> String
    private let wait: (Double) async throws -> Void
    private let onInvalidate: () -> Void
    private let onConnectionChanged: (String?) -> Void
    private var pending: Pending?
    private var epoch: UInt64 = 0
    var authorizationGeneration: UInt64 { epoch }
    private var unlinkInFlight = false
    private var refreshTask: (id: UUID, task: Task<GoogleHealthCredentials, Error>)?
    // If storage fails after revocation/disconnect, block further reads in this
    // process, rather than reusing a token which should no longer be usable.
    private var storageBlocked = false

    init(store: GoogleHealthCredentialStore, http: GoogleHealthHTTP,
         schemes: @escaping () -> Set<String> = GoogleHealthOAuth.registeredSchemes,
         now: @escaping () -> Date = Date.init,
         makeChallenge: @escaping (String) throws -> String = GoogleHealthClient.pkceChallenge,
         wait: @escaping (Double) async throws -> Void = { try await Task.sleep(nanoseconds: UInt64($0 * 1_000_000_000)) },
         onInvalidate: @escaping () -> Void = {},
         onConnectionChanged: @escaping (String?) -> Void = { _ in }) {
        self.store = store; self.http = http; self.schemes = schemes
        self.now = now; self.makeChallenge = makeChallenge; self.wait = wait; self.onInvalidate = onInvalidate
        self.onConnectionChanged = onConnectionChanged
    }

    nonisolated static func pkceChallenge(_ verifier: String) throws -> String {
        #if canImport(CryptoKit)
        return GoogleHealthOAuth.base64URL(Data(SHA256.hash(data: Data(verifier.utf8))))
        #else
        throw GoogleHealthError.clientID
        #endif
    }

    public func begin(clientID: String, scopes: Set<GoogleHealthScope>) throws -> GoogleHealthAuthorization {
        // A delayed project-wide revocation must never invalidate a newly
        // authorized account. Complete unlink before opening any new consent.
        guard !unlinkInFlight else { throw GoogleHealthError.cancelled }
        let id = clientID.trimmingCharacters(in: .whitespacesAndNewlines)
        let scheme = try GoogleHealthOAuth.scheme(for: id)
        guard schemes().contains(scheme) else { throw GoogleHealthError.unregisteredRedirect }
        guard !scopes.isEmpty else { throw GoogleHealthError.noScopes }
        // Reconnect (including a revoked-token tombstone) is consent for the
        // previously verified account, not an implicit account switch.
        let expectedAccountID = try credentials()?.accountID
        let p = Pending(clientID: id, scheme: scheme, state: GoogleHealthOAuth.randomString(),
                        verifier: GoogleHealthOAuth.randomString(), scopes: scopes,
                        expiresAt: now().addingTimeInterval(600), expectedAccountID: expectedAccountID)
        let challenge = try makeChallenge(p.verifier)
        var c = URLComponents()
        c.scheme = "https"; c.host = "accounts.google.com"; c.path = "/o/oauth2/v2/auth"
        c.queryItems = [
            URLQueryItem(name: "client_id", value: id),
            URLQueryItem(name: "redirect_uri", value: p.redirect),
            URLQueryItem(name: "response_type", value: "code"),
            URLQueryItem(name: "scope", value: scopes.map(\.rawValue).sorted().joined(separator: " ")),
            URLQueryItem(name: "state", value: p.state),
            URLQueryItem(name: "code_challenge", value: challenge),
            URLQueryItem(name: "code_challenge_method", value: "S256"),
            URLQueryItem(name: "access_type", value: "offline"),
            URLQueryItem(name: "prompt", value: "consent select_account")
        ]
        guard let url = c.url else { throw GoogleHealthError.badResponse }
        invalidateOperations()
        pending = p
        return GoogleHealthAuthorization(url: url, callbackScheme: scheme)
    }

    public func finish(callback: URL) async throws {
        guard let p = pending else { throw GoogleHealthError.invalidCallback }
        pending = nil // one-shot, including denial, invalid state and replay.
        let generation = epoch
        guard now() < p.expiresAt,
              let c = URLComponents(url: callback, resolvingAgainstBaseURL: false),
              c.scheme == p.scheme, c.path == GoogleHealthOAuth.callbackPath,
              c.host == nil, c.user == nil, c.password == nil, c.port == nil, c.fragment == nil,
              callback.absoluteString.utf8.count <= 16_384 else { throw GoogleHealthError.invalidCallback }
        let items = c.queryItems ?? []
        func value(_ name: String) throws -> String? {
            let all = items.filter { $0.name == name }
            guard all.count <= 1 else { throw GoogleHealthError.invalidCallback }
            if let item = all.first {
                guard let v = item.value, !v.isEmpty else { throw GoogleHealthError.invalidCallback }
                return v
            }
            return nil
        }
        guard try value("state") == p.state else { throw GoogleHealthError.invalidCallback }
        let code = try value("code"), error = try value("error")
        if let error = error, code == nil {
            if error == "access_denied" { throw GoogleHealthError.accessDenied }
            throw GoogleHealthError.invalidCallback
        }
        guard let code = code, code.utf8.count <= 8192, error == nil else { throw GoogleHealthError.invalidCallback }
        try requireRegisteredClientID(p.clientID)
        let reply = try await token([
            ("grant_type", "authorization_code"), ("client_id", p.clientID),
            ("redirect_uri", p.redirect), ("code", code), ("code_verifier", p.verifier)
        ], clientID: p.clientID, generation: generation)
        // Google's token reply lists the actually granted scopes. Never assume an
        // unreported initial consent granted all requested permissions.
        guard let scope = reply.scope else { throw GoogleHealthError.badResponse }
        let granted = Self.grantedScopes(scope).intersection(p.scopes)
        guard !granted.isEmpty else { throw GoogleHealthError.accessDenied }
        let expiry = now().addingTimeInterval(reply.expires_in)
        let account = try await identity(access: reply.access_token, clientID: p.clientID, generation: generation)
        try verify(generation)
        // Never adopt a different account behind Reconnect. Do not revoke its
        // new server-side grant automatically: Google revocation is project-wide.
        if let expected = p.expectedAccountID, expected != account {
            throw GoogleHealthError.accountMismatch
        }
        guard try self.credentials()?.accountID == p.expectedAccountID else {
            throw GoogleHealthError.cancelled
        }
        try requireRegisteredClientID(p.clientID)
        let credentials = GoogleHealthCredentials(clientID: p.clientID, accountID: account,
            scopes: granted, access: reply.access_token, refresh: reply.refresh_token,
            expiry: expiry, needsReconnect: false)
        invalidateOperations()
        try persist(credentials)
        storageBlocked = false
        onConnectionChanged(account)
    }

    public func cancelAuthorization() {
        pending = nil
        invalidateOperations()
    }

    public func disconnect() throws {
        pending = nil
        invalidateOperations()
        storageBlocked = true
        onConnectionChanged(nil)
        try store.remove()
        storageBlocked = false
    }

    /// Explicit user-confirmed disconnect. Google revokes all grants to the
    /// OAuth project for this account; the UI must disclose that scope first.
    /// https://developers.google.com/identity/protocols/oauth2/web-server#tokenrevoke
    ///
    /// Cancel and remove local credentials before the first suspension. Keep
    /// the old token only in this request's memory; never retry/postpone it.
    public func unlink() async throws -> GoogleHealthDisconnectOutcome {
        guard !unlinkInFlight else { throw GoogleHealthError.cancelled }
        unlinkInFlight = true
        defer { unlinkInFlight = false }
        let old = try? credentials()
        try disconnect()
        guard let old = old else { return .localOnly }
        // A refresh token is valid for revocation even after the access token
        // expires; never refresh merely to revoke. Fall back to the access token.
        guard let token = [old.refresh, old.access].compactMap({ $0 }).first(where: Self.validToken) else {
            return .localOnly
        }
        var request = URLRequest(url: URL(string: "https://oauth2.googleapis.com/revoke")!)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.httpBody = try GoogleHealthOAuth.form([("token", token)])
        do {
            // No bearer header/query token, redirects, retries or stale local
            // state writes. Only HTTP 200 confirms completed server revocation.
            let result = try await http.send(request, limit: 64 * 1024)
            return result.status == 200 && result.body.count <= 64 * 1024 ? .revoked : .localOnly
        } catch {
            // Offline, timeout or cancellation: local disconnect is complete.
            // UI must offer manual Google Account access removal instructions.
            return .localOnly
        }
    }

    public func snapshot() throws -> GoogleHealthConnection {
        guard let c = try credentials() else {
            onConnectionChanged(nil)
            return GoogleHealthConnection(clientID: nil, scopes: [], accountID: nil, needsReconnect: false,
                                          clientRegistrationValid: false)
        }
        let registered = isRegisteredClientID(c.clientID)
        let needsReconnect = !registered || c.needsReconnect || (c.expiry <= now() && c.refresh == nil)
        if needsReconnect { onConnectionChanged(nil) }
        return GoogleHealthConnection(clientID: c.clientID, scopes: c.scopes, accountID: c.accountID,
                                      needsReconnect: needsReconnect, clientRegistrationValid: registered)
    }

    public func page(_ metric: GoogleHealthMetric, start: Date, end: Date, timeZone: TimeZone,
                     pageToken: String? = nil) async throws -> GoogleHealthPage {
        let url = try metric.url(start: start, end: end, timeZone: timeZone, pageToken: pageToken)
        let generation = epoch
        guard let initial = try credentials() else { throw GoogleHealthError.reconnectRequired }
        try requireRegisteredClientID(initial.clientID)
        guard !initial.needsReconnect else { throw GoogleHealthError.reconnectRequired }
        guard initial.scopes.contains(metric.scope) else { throw GoogleHealthError.missingScope }
        let first = try await activeCredentials(generation: generation)
        guard first.scopes.contains(metric.scope) else { throw GoogleHealthError.missingScope }
        var response = try await get(url, access: first.access, clientID: first.clientID, generation: generation)
        if response.status == 401 {
            let refreshed = try await activeCredentials(generation: generation, rejectedAccess: first.access)
            guard refreshed.scopes.contains(metric.scope) else { throw GoogleHealthError.missingScope }
            response = try await get(url, access: refreshed.access, clientID: refreshed.clientID, generation: generation)
            if response.status == 401 {
                try verify(generation)
                // A rejected freshly refreshed token cannot be retried forever.
                if let c = try credentials(), c.access == refreshed.access { try invalidate(c) }
                throw GoogleHealthError.reconnectRequired
            }
        }
        try verify(generation)
        guard let current = try credentials(), current.accountID == initial.accountID, !current.needsReconnect else {
            throw GoogleHealthError.reconnectRequired
        }
        try requireRegisteredClientID(current.clientID)
        guard current.scopes.contains(metric.scope) else { throw GoogleHealthError.missingScope }
        if Self.isAccountNotLinked(response) {
            try invalidate(current)
            throw GoogleHealthError.accountNotLinked
        }
        if response.status == 403 { throw GoogleHealthError.missingScope }
        try Self.checkStatus(response.status)
        guard let root = try? JSONSerialization.jsonObject(with: response.body) as? [String: Any],
              root["error"] == nil else { throw GoogleHealthError.badResponse }
        let objects: [[String: Any]]
        if let raw = root["dataPoints"] {
            guard let rows = raw as? [[String: Any]], rows.count <= 250 else { throw GoogleHealthError.badResponse }
            objects = rows
        } else { objects = [] } // protobuf JSON omits empty repeated fields
        var next: String?
        if let raw = root["nextPageToken"] {
            guard let value = raw as? String, value.utf8.count <= 8192 else { throw GoogleHealthError.badResponse }
            if !value.isEmpty {
                guard value != pageToken else { throw GoogleHealthError.badResponse }
                next = value
            }
        }
        do {
            let points = try objects.map { try JSONSerialization.data(withJSONObject: $0, options: [.sortedKeys]) }
            return GoogleHealthPage(points: points, nextPageToken: next, accountID: initial.accountID)
        } catch { throw GoogleHealthError.badResponse }
    }

    private func invalidateOperations() {
        epoch &+= 1
        refreshTask?.task.cancel()
        refreshTask = nil
        onInvalidate()
    }
    private func verify(_ generation: UInt64) throws {
        guard generation == epoch, !Task.isCancelled else { throw GoogleHealthError.cancelled }
    }
    private func isRegisteredClientID(_ clientID: String) -> Bool {
        guard let scheme = try? GoogleHealthOAuth.scheme(for: clientID) else { return false }
        return schemes().contains(scheme)
    }
    private func requireRegisteredClientID(_ clientID: String) throws {
        guard isRegisteredClientID(clientID) else {
            onConnectionChanged(nil)
            throw GoogleHealthError.unregisteredRedirect
        }
    }
    private func credentials() throws -> GoogleHealthCredentials? {
        guard !storageBlocked else {
            onConnectionChanged(nil)
            throw GoogleHealthError.storage
        }
        do {
            guard let bytes = try store.read() else { return nil }
            let decoded = try JSONDecoder().decode(GoogleHealthCredentials.self, from: bytes)
            guard Self.validAccountID(decoded.accountID) else { throw GoogleHealthError.storage }
            return decoded
        } catch {
            onConnectionChanged(nil)
            throw GoogleHealthError.storage
        }
    }
    private func persist(_ c: GoogleHealthCredentials) throws {
        do { try store.write(JSONEncoder().encode(c)) }
        catch {
            // The old grant may already have been rotated. Do not let a failed
            // storage write leave an apparently valid/visible active account.
            storageBlocked = true
            onConnectionChanged(nil)
            invalidateOperations()
            throw GoogleHealthError.storage
        }
    }
    private func invalidate(_ old: GoogleHealthCredentials) throws {
        invalidateOperations()
        var c = old
        c.access = ""; c.refresh = nil; c.expiry = .distantPast; c.needsReconnect = true
        storageBlocked = true
        onConnectionChanged(nil)
        do {
            try persist(c)
            storageBlocked = false
        } catch {
            // Best effort to erase obsolete secrets; keep the process blocked if
            // Keychain cannot persist the tombstone.
            try? store.remove()
            throw GoogleHealthError.storage
        }
    }

    private func activeCredentials(generation: UInt64, rejectedAccess: String? = nil) async throws -> GoogleHealthCredentials {
        try verify(generation)
        guard let old = try credentials() else { throw GoogleHealthError.reconnectRequired }
        try requireRegisteredClientID(old.clientID)
        guard !old.needsReconnect else { throw GoogleHealthError.reconnectRequired }
        if let inflight = refreshTask {
            let c = try await inflight.task.value
            try verify(generation)
            try requireRegisteredClientID(c.clientID)
            return c
        }
        if old.expiry.timeIntervalSince(now()) > 60 && old.access != rejectedAccess { return old }
        guard let refresh = old.refresh, !refresh.isEmpty else {
            // Do not reject a still valid short-lived token merely for lacking
            // an offline grant. Never reuse one reported rejected by the API.
            if rejectedAccess == nil && old.expiry > now() { return old }
            try invalidate(old); throw GoogleHealthError.reconnectRequired
        }
        let id = UUID()
        let task = Task { @MainActor [weak self] () throws -> GoogleHealthCredentials in
            guard let self = self else { throw GoogleHealthError.cancelled }
            defer { if self.refreshTask?.id == id { self.refreshTask = nil } }
            do {
                let t = try await self.token([("grant_type", "refresh_token"), ("client_id", old.clientID),
                                            ("refresh_token", refresh)], clientID: old.clientID, generation: generation)
                var c = old
                if let scope = t.scope { c.scopes.formIntersection(Self.grantedScopes(scope)) }
                guard !c.scopes.isEmpty else { throw GoogleHealthError.reconnectRequired }
                c.access = t.access_token
                c.refresh = t.refresh_token ?? refresh
                c.expiry = self.now().addingTimeInterval(t.expires_in)
                try self.verify(generation)
                try self.requireRegisteredClientID(c.clientID)
                try self.persist(c)
                self.onConnectionChanged(c.accountID)
                return c
            } catch GoogleHealthError.reconnectRequired {
                try self.verify(generation)
                try self.invalidate(old)
                throw GoogleHealthError.reconnectRequired
            }
        }
        refreshTask = (id, task)
        let c = try await task.value
        try verify(generation)
        try requireRegisteredClientID(c.clientID)
        return c
    }

    private func token(_ params: [(String, String)], clientID: String, generation: UInt64) async throws -> TokenReply {
        try verify(generation)
        try requireRegisteredClientID(clientID)
        var request = URLRequest(url: URL(string: "https://oauth2.googleapis.com/token")!)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.httpBody = try GoogleHealthOAuth.form(params)
        let response = try await send(request, limit: 64 * 1024, generation: generation)
        try requireRegisteredClientID(clientID)
        if response.status == 400 || response.status == 401 {
            if (try? JSONDecoder().decode(TokenError.self, from: response.body).error) == "invalid_grant" {
                throw GoogleHealthError.reconnectRequired
            }
            throw GoogleHealthError.accessDenied
        }
        try Self.checkStatus(response.status)
        guard let t = try? JSONDecoder().decode(TokenReply.self, from: response.body),
              t.token_type.lowercased() == "bearer", Self.validToken(t.access_token),
              t.refresh_token.map(Self.validToken) ?? true,
              t.expires_in.isFinite, t.expires_in > 0, t.expires_in <= 86400 * 2 else { throw GoogleHealthError.badResponse }
        return t
    }
    private static func validAccountID(_ id: String) -> Bool {
        (1...63).contains(id.utf8.count) &&
        id.utf8.allSatisfy { (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 45 }
    }
    private static func validToken(_ s: String) -> Bool {
        !s.isEmpty && s.utf8.count <= 16_384 && s.utf8.allSatisfy { (33...126).contains($0) }
    }
    private static func grantedScopes(_ text: String) -> Set<GoogleHealthScope> {
        Set(text.split(whereSeparator: \.isWhitespace).compactMap { GoogleHealthScope(rawValue: String($0)) })
    }

    private func identity(access: String, clientID: String, generation: UInt64) async throws -> String {
        let response = try await get(URL(string: "https://health.googleapis.com/v4/users/me/identity")!,
                                     access: access, clientID: clientID, generation: generation, limit: 64 * 1024)
        if Self.isAccountNotLinked(response) { throw GoogleHealthError.accountNotLinked }
        try Self.checkStatus(response.status)
        guard let id = try? JSONDecoder().decode(IdentityReply.self, from: response.body).healthUserId,
              Self.validAccountID(id) else {
            throw GoogleHealthError.badResponse
        }
        return id
    }
    private func send(_ request: URLRequest, limit: Int, generation: UInt64) async throws -> GoogleHealthHTTPResponse {
        try verify(generation)
        let response: GoogleHealthHTTPResponse
        do { response = try await http.send(request, limit: limit) }
        catch let e as GoogleHealthError { throw e }
        catch is CancellationError { throw GoogleHealthError.cancelled }
        catch { throw GoogleHealthError.offline }
        try verify(generation)
        guard response.body.count <= limit else { throw GoogleHealthError.badResponse }
        return response
    }
    private func get(_ url: URL, access: String, clientID: String, generation: UInt64,
                     limit: Int = 8 * 1024 * 1024) async throws -> GoogleHealthHTTPResponse {
        guard Self.validToken(access) else { throw GoogleHealthError.reconnectRequired }
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        request.setValue("Bearer " + access, forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        for attempt in 0...2 {
            try requireRegisteredClientID(clientID)
            let response = try await send(request, limit: limit, generation: generation)
            try requireRegisteredClientID(clientID)
            if !(response.status == 429 || (500...599).contains(response.status)) || attempt == 2 { return response }
            let fallback = Double(1 << attempt)
            let delay = retryDelay(response.retryAfter) ?? fallback
            // Respect long server delays by returning a typed error for a later
            // manual sync, instead of shortening Retry-After or hanging the UI.
            if delay > 10 { return response }
            do { try await wait(max(fallback, delay)) }
            catch { throw GoogleHealthError.cancelled }
            try verify(generation)
        }
        throw GoogleHealthError.server
    }
    private func retryDelay(_ header: String?) -> Double? {
        guard let header = header else { return nil }
        if let seconds = Double(header), seconds.isFinite, seconds >= 0 { return seconds }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(secondsFromGMT: 0)
        formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
        if let date = formatter.date(from: header) { return max(0, date.timeIntervalSince(now())) }
        return nil
    }
    // Only the documented structured reason for the Health API's specific
    // FAILED_PRECONDITION becomes actionable. Never display remote text or
    // follow the response's metadata redirect URI.
    private static func isAccountNotLinked(_ response: GoogleHealthHTTPResponse) -> Bool {
        guard response.status == 400,
              let root = try? JSONSerialization.jsonObject(with: response.body) as? [String: Any],
              let error = root["error"] as? [String: Any],
              error["status"] as? String == "FAILED_PRECONDITION",
              let details = error["details"] as? [[String: Any]] else { return false }
        return details.contains {
            $0["@type"] as? String == "type.googleapis.com/google.rpc.ErrorInfo" &&
            $0["reason"] as? String == "ACCOUNT_NOT_LINKED" &&
            $0["domain"] as? String == "health.googleapis.com"
        }
    }
    private static func checkStatus(_ status: Int) throws {
        switch status {
        case 200: return
        case 401: throw GoogleHealthError.reconnectRequired
        case 403: throw GoogleHealthError.missingScope
        case 429: throw GoogleHealthError.rateLimited
        case 500...599: throw GoogleHealthError.server
        default: throw GoogleHealthError.badResponse
        }
    }
}
