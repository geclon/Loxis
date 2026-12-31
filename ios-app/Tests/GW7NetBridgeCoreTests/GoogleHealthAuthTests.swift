import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
@testable import WearProxy

private final class TestGoogleStore: GoogleHealthCredentialStore {
    var value: Data?
    var failWrite = false
    func read() throws -> Data? { value }
    func write(_ bytes: Data) throws {
        if failWrite { throw GoogleHealthError.storage }
        value = bytes
    }
    func remove() throws { value = nil }
}
private final class TestGoogleHTTP: GoogleHealthHTTP {
    var requests: [URLRequest] = []
    var replies: [GoogleHealthHTTPResponse] = []
    var nextError: GoogleHealthError?
    var beforeReply: (@MainActor () -> Void)?
    func send(_ request: URLRequest, limit: Int) async throws -> GoogleHealthHTTPResponse {
        requests.append(request)
        await beforeReply?()
        if let error = nextError { nextError = nil; throw error }
        guard !replies.isEmpty else { throw GoogleHealthError.badResponse }
        return replies.removeFirst()
    }
    func append(_ body: [String: Any], status: Int = 200, retryAfter: String? = nil) throws {
        replies.append(GoogleHealthHTTPResponse(status: status,
            body: try JSONSerialization.data(withJSONObject: body), retryAfter: retryAfter))
    }
}
private final class TestGoogleClock {
    var date = Date(timeIntervalSince1970: 1_800_000_000)
    var delays: [Double] = []
}

final class GoogleHealthAuthTests: XCTestCase {
    private let clientID = "1234-example.apps.googleusercontent.com"
    private let callbackScheme = "com.googleusercontent.apps.1234-example"

    @MainActor private func harness(registered: Bool = true, onInvalidate: @escaping () -> Void = {},
                                    onConnectionChanged: @escaping (String?) -> Void = { _ in })
        -> (GoogleHealthClient, TestGoogleStore, TestGoogleHTTP, TestGoogleClock) {
        let s = TestGoogleStore(), h = TestGoogleHTTP(), clock = TestGoogleClock()
        let schemes = registered ? Set([callbackScheme]) : Set<String>()
        let c = GoogleHealthClient(store: s, http: h, schemes: { schemes }, now: { clock.date },
            // RFC 7636 vector exercises production CryptoKit separately below.
            // Linux transport tests inject this deterministic hash, not release code.
            makeChallenge: { _ in "fake-challenge-testing-only" },
            wait: { clock.delays.append($0) }, onInvalidate: onInvalidate,
            onConnectionChanged: onConnectionChanged)
        return (c, s, h, clock)
    }
    private func query(_ url: URL) -> [String: String] {
        Dictionary(uniqueKeysWithValues: (URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? [])
            .compactMap { item in item.value.map { (item.name, $0) } })
    }
    private func callback(_ a: GoogleHealthAuthorization, state: String? = nil, code: String? = "test-code",
                          error: String? = nil, path: String = "/oauth2callback") throws -> URL {
        var c = URLComponents()
        c.scheme = a.callbackScheme; c.path = path
        c.queryItems = [URLQueryItem(name: "state", value: state ?? query(a.url)["state"])]
        if let code = code { c.queryItems?.append(URLQueryItem(name: "code", value: code)) }
        if let error = error { c.queryItems?.append(URLQueryItem(name: "error", value: error)) }
        return try XCTUnwrap(c.url)
    }
    private func token(scopes: Set<GoogleHealthScope>, refresh: String? = "test-refresh",
                       access: String = "test-access") -> [String: Any] {
        var reply: [String: Any] = ["access_token": access, "token_type": "Bearer", "expires_in": 3600,
            "scope": scopes.map(\.rawValue).sorted().joined(separator: " ")]
        if let refresh = refresh { reply["refresh_token"] = refresh }
        return reply
    }
    @MainActor private func connect(_ c: GoogleHealthClient, http: TestGoogleHTTP,
                                     requested: Set<GoogleHealthScope> = [.sleep, .ecg],
                                     granted: Set<GoogleHealthScope> = [.sleep],
                                     account: String = "user-123") async throws {
        let auth = try c.begin(clientID: clientID, scopes: requested)
        try http.append(token(scopes: granted))
        try http.append(["healthUserId": account, "legacyUserId": "ignored"])
        try await c.finish(callback: callback(auth))
    }
    func testRFC7636S256() throws {
        #if canImport(CryptoKit)
        XCTAssertEqual(try GoogleHealthClient.pkceChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
                       "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
        #else
        throw XCTSkip("Production PKCE uses CryptoKit; no insecure test-platform fallback.")
        #endif
    }
    @MainActor func testAuthorizationRegisteredSchemeAndLeastPrivilege() throws {
        let (c, _, http, _) = harness()
        let a = try c.begin(clientID: clientID, scopes: [.vitals])
        let q = query(a.url)
        XCTAssertEqual(a.url.host, "accounts.google.com")
        XCTAssertEqual(a.callbackScheme, callbackScheme)
        XCTAssertEqual(q["redirect_uri"], callbackScheme + ":/oauth2callback")
        XCTAssertEqual(q["code_challenge_method"], "S256")
        XCTAssertEqual(q["response_type"], "code")
        XCTAssertEqual(q["scope"], GoogleHealthScope.vitals.rawValue)
        XCTAssertEqual(q["state"]?.count, 43)
        let another = try c.begin(clientID: clientID, scopes: [.vitals])
        XCTAssertNotEqual(query(another.url)["state"], q["state"])
        XCTAssertTrue(http.requests.isEmpty)
    }
    @MainActor func testInvalidOrUnregisteredClientIDCannotStart() throws {
        let (c, _, http, _) = harness(registered: false)
        XCTAssertThrowsError(try c.begin(clientID: clientID, scopes: [.sleep])) {
            XCTAssertEqual($0 as? GoogleHealthError, .unregisteredRedirect)
        }
        XCTAssertThrowsError(try c.begin(clientID: "bad/id.apps.googleusercontent.com", scopes: [.sleep])) {
            XCTAssertEqual($0 as? GoogleHealthError, .clientID)
        }
        let (registered, _, _, _) = harness()
        XCTAssertThrowsError(try registered.begin(clientID: clientID, scopes: [])) {
            XCTAssertEqual($0 as? GoogleHealthError, .noScopes)
        }
        XCTAssertTrue(http.requests.isEmpty)
    }
    @MainActor func testGenericBuildCannotReuseFreshOrExpiredStoredTokensButMayUnlink() async throws {
        let (configured, store, originalHTTP, clock) = harness()
        try await connect(configured, http: originalHTTP)
        let original = store.value
        let h = TestGoogleHTTP()
        var owners: [String?] = []
        // An updated generic IPA may retain Keychain from an earlier custom
        // build. Neither a valid access token nor a refresh token is sufficient.
        let generic = GoogleHealthClient(store: store, http: h,
            schemes: { ["com.loxis.app.google-health-unconfigured"] }, now: { clock.date },
            onConnectionChanged: { owners.append($0) })
        let connection = try generic.snapshot()
        XCTAssertFalse(connection.clientRegistrationValid)
        XCTAssertTrue(connection.needsReconnect)
        XCTAssertEqual(connection.accountID, "user-123")
        XCTAssertEqual(store.value, original)
        for advance in [0.0, 3601.0] {
            clock.date.addTimeInterval(advance)
            do {
                _ = try await generic.page(.sleep, start: clock.date.addingTimeInterval(-3600),
                                           end: clock.date, timeZone: .current)
                XCTFail("Unregistered stored client sent a data or refresh request")
            } catch { XCTAssertEqual(error as? GoogleHealthError, .unregisteredRedirect) }
            XCTAssertTrue(h.requests.isEmpty)
            XCTAssertEqual(store.value, original)
        }
        XCTAssertFalse(owners.isEmpty)
        XCTAssertTrue(owners.allSatisfy { $0 == nil })
        try h.append([:])
        let result = try await generic.unlink()
        XCTAssertEqual(result, .revoked)
        XCTAssertEqual(h.requests.count, 1)
        XCTAssertEqual(h.requests[0].url?.absoluteString, "https://oauth2.googleapis.com/revoke")
        XCTAssertNil(store.value)
    }

    @MainActor func testRegistrationDisappearsAfterConsentBeforeTokenExchange() async throws {
        let s = TestGoogleStore(), h = TestGoogleHTTP()
        var schemes: Set<String> = [callbackScheme]
        let c = GoogleHealthClient(store: s, http: h, schemes: { schemes },
                                   makeChallenge: { _ in "test-challenge" })
        let a = try c.begin(clientID: clientID, scopes: [.sleep])
        schemes.removeAll()
        do {
            try await c.finish(callback: callback(a))
            XCTFail("Unregistered callback exchanged a code")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .unregisteredRedirect) }
        XCTAssertTrue(h.requests.isEmpty)
        XCTAssertNil(s.value)
    }

    @MainActor func testRegistrationDisappearsBefore401Refresh() async throws {
        let s = TestGoogleStore(), h = TestGoogleHTTP(), clock = TestGoogleClock()
        var schemes: Set<String> = [callbackScheme]
        var active: String?
        let c = GoogleHealthClient(store: s, http: h, schemes: { schemes }, now: { clock.date },
            makeChallenge: { _ in "test-challenge" }, onConnectionChanged: { active = $0 })
        try await connect(c, http: h)
        XCTAssertEqual(active, "user-123")
        XCTAssertTrue(try c.snapshot().clientRegistrationValid)
        try h.append([:], status: 401)
        h.beforeReply = { schemes.removeAll() }
        do {
            _ = try await c.page(.sleep, start: clock.date.addingTimeInterval(-3600), end: clock.date, timeZone: .current)
            XCTFail("Retry or refresh used an unregistered client")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .unregisteredRedirect) }
        XCTAssertEqual(h.requests.count, 3) // token, identity, initial GET; no refresh
        XCTAssertNil(active)
        XCTAssertNotNil(s.value) // still can unlink old grant
    }

    @MainActor func testReconnectDifferentAccountIsRejectedAndKeepsOldCredentialsAndOwner() async throws {
        var active: String?
        let (c, store, h, clock) = harness(onConnectionChanged: { active = $0 })
        try await connect(c, http: h)
        let old = store.value
        XCTAssertEqual(active, "user-123")
        let attempt = try c.begin(clientID: clientID, scopes: [.sleep])
        try h.append(token(scopes: [.sleep], access: "different-account-token"))
        try h.append(["healthUserId": "different-user"])
        do {
            try await c.finish(callback: callback(attempt))
            XCTFail("Reconnect silently switched accounts")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .accountMismatch) }
        XCTAssertEqual(store.value, old)
        XCTAssertEqual(active, "user-123")
        XCTAssertEqual(try c.snapshot().accountID, "user-123")
        try h.append([:])
        let page = try await c.page(.sleep, start: clock.date.addingTimeInterval(-3600), end: clock.date, timeZone: .current)
        XCTAssertEqual(page.accountID, "user-123")
        XCTAssertEqual(h.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer test-access")
        XCTAssertFalse(h.requests.contains { $0.url?.path == "/revoke" })
    }

    @MainActor func testSameVerifiedAccountReconnectMayUpdateConsent() async throws {
        var active: String?
        let (c, _, h, _) = harness(onConnectionChanged: { active = $0 })
        try await connect(c, http: h)
        try await connect(c, http: h, requested: [.vitals], granted: [.vitals])
        let snapshot = try c.snapshot()
        XCTAssertEqual(snapshot.accountID, "user-123")
        XCTAssertEqual(snapshot.scopes, [.vitals])
        XCTAssertTrue(snapshot.clientRegistrationValid)
        XCTAssertEqual(active, "user-123")
    }

    @MainActor func testReconnectTombstoneCannotSwitchUntilExplicitUnlink() async throws {
        var active: String?
        let (c, store, h, clock) = harness(onConnectionChanged: { active = $0 })
        try await connect(c, http: h)
        clock.date.addTimeInterval(3601)
        try h.append(["error": "invalid_grant"], status: 400)
        do {
            _ = try await c.page(.sleep, start: clock.date.addingTimeInterval(-3600), end: clock.date, timeZone: .current)
            XCTFail("Invalid grant accepted")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .reconnectRequired) }
        let tombstone = store.value
        XCTAssertNil(active)
        let attempt = try c.begin(clientID: clientID, scopes: [.sleep])
        try h.append(token(scopes: [.sleep]))
        try h.append(["healthUserId": "new-account"])
        do {
            try await c.finish(callback: callback(attempt))
            XCTFail("Tombstoned Reconnect switched accounts")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .accountMismatch) }
        XCTAssertEqual(store.value, tombstone)
        XCTAssertNil(active)
        XCTAssertTrue(try c.snapshot().needsReconnect)
        let count = h.requests.count
        let result = try await c.unlink()
        XCTAssertEqual(result, .localOnly)
        XCTAssertEqual(h.requests.count, count)
        try await connect(c, http: h, account: "new-account")
        XCTAssertEqual(try c.snapshot().accountID, "new-account")
        XCTAssertEqual(active, "new-account")
    }

    @MainActor func testVerifiedOwnerNotActivatedWhenKeychainWriteFails() async throws {
        var owners: [String?] = []
        let (c, store, h, _) = harness(onConnectionChanged: { owners.append($0) })
        store.failWrite = true
        do {
            try await connect(c, http: h)
            XCTFail("Connection persisted despite storage failure")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .storage) }
        XCTAssertNil(store.value)
        XCTAssertFalse(owners.isEmpty)
        XCTAssertTrue(owners.allSatisfy { $0 == nil })
        XCTAssertThrowsError(try c.snapshot()) {
            XCTAssertEqual($0 as? GoogleHealthError, .storage)
        }
    }

    @MainActor func testStateMismatchConsumesAttemptAndCannotReplay() async throws {
        let (c, _, http, _) = harness()
        let a = try c.begin(clientID: clientID, scopes: [.sleep])
        do {
            try await c.finish(callback: callback(a, state: "different"))
            XCTFail("Unexpected consent")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .invalidCallback) }
        do {
            try await c.finish(callback: callback(a))
            XCTFail("Unexpected replay")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .invalidCallback) }
        XCTAssertTrue(http.requests.isEmpty)
    }
    @MainActor func testDuplicateStateCallbackAndWrongPathAreRejected() async throws {
        let (c, _, http, _) = harness()
        let first = try c.begin(clientID: clientID, scopes: [.sleep])
        let duplicate = try XCTUnwrap(URL(string: callback(first).absoluteString + "&state=duplicate"))
        do {
            try await c.finish(callback: duplicate)
            XCTFail("Ambiguous callback")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .invalidCallback) }
        let second = try c.begin(clientID: clientID, scopes: [.sleep])
        do {
            try await c.finish(callback: callback(second, path: "/other"))
            XCTFail("Wrong path accepted")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .invalidCallback) }
        XCTAssertTrue(http.requests.isEmpty)
    }
    @MainActor func testExpiredOrCancelledAuthorizationCannotExchange() async throws {
        let (c, _, http, clock) = harness()
        let a = try c.begin(clientID: clientID, scopes: [.sleep])
        clock.date.addTimeInterval(601)
        do { try await c.finish(callback: callback(a)); XCTFail("Expired callback accepted") }
        catch { XCTAssertEqual(error as? GoogleHealthError, .invalidCallback) }
        let b = try c.begin(clientID: clientID, scopes: [.sleep])
        c.cancelAuthorization()
        do { try await c.finish(callback: callback(b)); XCTFail("Cancelled callback accepted") }
        catch { XCTAssertEqual(error as? GoogleHealthError, .invalidCallback) }
        XCTAssertEqual(http.requests.count, 0)
    }
    @MainActor func testGrantPartialPermissionsAndStableIdentity() async throws {
        let (c, store, h, clock) = harness()
        try await connect(c, http: h)
        XCTAssertEqual(try c.snapshot().accountID, "user-123")
        XCTAssertEqual(try c.snapshot().scopes, [.sleep])
        XCTAssertFalse(try c.snapshot().needsReconnect)
        let tokenRequest = h.requests[0]
        XCTAssertEqual(tokenRequest.url?.absoluteString, "https://oauth2.googleapis.com/token")
        let form = String(data: try XCTUnwrap(tokenRequest.httpBody), encoding: .utf8) ?? ""
        XCTAssertTrue(form.contains("grant_type=authorization_code"))
        XCTAssertTrue(form.contains("code_verifier="))
        XCTAssertFalse(form.contains("client_secret"))
        XCTAssertEqual(h.requests[1].url?.absoluteString, "https://health.googleapis.com/v4/users/me/identity")
        XCTAssertEqual(h.requests[1].value(forHTTPHeaderField: "Authorization"), "Bearer test-access")
        do {
            _ = try await c.page(.ecg, start: clock.date.addingTimeInterval(-86400), end: clock.date, timeZone: .current)
            XCTFail("Denied ECG scope used")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .missingScope) }
        XCTAssertEqual(h.requests.count, 2)
        XCTAssertNotNil(store.value)
    }
    @MainActor func testDeniedNewConsentPreservesPreviousAccount() async throws {
        let (c, store, h, _) = harness()
        try await connect(c, http: h)
        let before = store.value
        let a = try c.begin(clientID: clientID, scopes: [.ecg])
        do {
            try await c.finish(callback: callback(a, code: nil, error: "access_denied"))
            XCTFail("Denied consent accepted")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .accessDenied) }
        XCTAssertEqual(store.value, before)
    }
    @MainActor func testMissingInitialScopeAndMalformedIdentityFailClosed() async throws {
        let (c, store, h, _) = harness()
        let a = try c.begin(clientID: clientID, scopes: [.sleep])
        var noScope = token(scopes: [.sleep])
        noScope.removeValue(forKey: "scope")
        try h.append(noScope)
        do { try await c.finish(callback: callback(a)); XCTFail("Unknown granted scope accepted") }
        catch { XCTAssertEqual(error as? GoogleHealthError, .badResponse) }
        XCTAssertNil(store.value)
        let b = try c.begin(clientID: clientID, scopes: [.sleep])
        try h.append(token(scopes: [.sleep]))
        try h.append(["healthUserId": "invalid/id"])
        do { try await c.finish(callback: callback(b)); XCTFail("Malformed identity accepted") }
        catch { XCTAssertEqual(error as? GoogleHealthError, .badResponse) }
        XCTAssertNil(store.value)
    }
    @MainActor func testInvalidGrantPurgesTokensButRetainsReconnectIdentity() async throws {
        let (c, store, h, clock) = harness()
        try await connect(c, http: h)
        clock.date.addTimeInterval(3601)
        try h.append(["error": "invalid_grant"], status: 400)
        do {
            _ = try await c.page(.sleep, start: clock.date.addingTimeInterval(-86400), end: clock.date, timeZone: .current)
            XCTFail("Invalid grant accepted")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .reconnectRequired) }
        let after = try c.snapshot()
        XCTAssertTrue(after.needsReconnect)
        XCTAssertEqual(after.accountID, "user-123")
        let persisted = try JSONDecoder().decode(GoogleHealthCredentials.self, from: XCTUnwrap(store.value))
        XCTAssertEqual(persisted.access, "")
        XCTAssertNil(persisted.refresh)
        try c.disconnect()
        XCTAssertNil(store.value)
        XCTAssertNil(try c.snapshot().accountID)
    }
    @MainActor func testRefreshOnceOn401AndKeepUnrotatedRefreshToken() async throws {
        let (c, store, h, clock) = harness()
        try await connect(c, http: h)
        try h.append([:], status: 401)
        try h.append(token(scopes: [.sleep], refresh: nil, access: "updated-access"))
        try h.append(["dataPoints": [["dataPointName": "sample"]], "nextPageToken": "page-2"])
        let p = try await c.page(.sleep, start: clock.date.addingTimeInterval(-86400), end: clock.date, timeZone: .current)
        XCTAssertEqual(p.accountID, "user-123")
        XCTAssertEqual(p.nextPageToken, "page-2")
        XCTAssertEqual(p.points.count, 1)
        XCTAssertEqual(h.requests.count, 5)
        XCTAssertEqual(h.requests.last?.value(forHTTPHeaderField: "Authorization"), "Bearer updated-access")
        let persisted = try JSONDecoder().decode(GoogleHealthCredentials.self, from: XCTUnwrap(store.value))
        XCTAssertEqual(persisted.refresh, "test-refresh")
    }
    @MainActor func testRefreshNarrowedScopeCannotReadRemovedGroup() async throws {
        let (c, _, h, clock) = harness()
        try await connect(c, http: h, granted: [.sleep, .ecg])
        clock.date.addTimeInterval(3601)
        try h.append(token(scopes: [.sleep], refresh: nil))
        do {
            _ = try await c.page(.ecg, start: clock.date.addingTimeInterval(-86400), end: clock.date, timeZone: .current)
            XCTFail("Removed scope used")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .missingScope) }
        XCTAssertEqual(try c.snapshot().scopes, [.sleep])
        XCTAssertEqual(h.requests.count, 3)
    }
    @MainActor func testRetry429AndServerFailureThenPaginationEncodedSafely() async throws {
        let (c, _, h, clock) = harness()
        try await connect(c, http: h)
        try h.append([:], status: 429, retryAfter: "2")
        try h.append([:], status: 503)
        try h.append(["dataPoints": [], "nextPageToken": "next"])
        let p = try await c.page(.sleep, start: clock.date.addingTimeInterval(-86400), end: clock.date,
                                 timeZone: .current, pageToken: "opaque+&evil=1")
        XCTAssertEqual(clock.delays, [2, 2])
        XCTAssertEqual(p.nextPageToken, "next")
        let last = try XCTUnwrap(h.requests.last?.url)
        XCTAssertEqual(query(last)["pageToken"], "opaque+&evil=1")
        XCTAssertNil(query(last)["evil"])
        XCTAssertTrue(last.absoluteString.contains("%2B"))
        try h.append([:], status: 429, retryAfter: "120")
        do {
            _ = try await c.page(.sleep, start: clock.date.addingTimeInterval(-86400), end: clock.date, timeZone: .current)
            XCTFail("Rate limit ignored")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .rateLimited) }
        XCTAssertEqual(clock.delays.count, 2)
    }
    @MainActor func testRejectedGroupDoesNotEraseOtherScopes() async throws {
        let (c, _, h, clock) = harness()
        try await connect(c, http: h, granted: [.sleep, .ecg])
        try h.append([:], status: 403)
        do {
            _ = try await c.page(.ecg, start: clock.date.addingTimeInterval(-86400), end: clock.date, timeZone: .current)
            XCTFail("Scope error ignored")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .missingScope) }
        try h.append([:])
        let p = try await c.page(.sleep, start: clock.date.addingTimeInterval(-86400), end: clock.date, timeZone: .current)
        XCTAssertTrue(p.points.isEmpty)
        XCTAssertFalse(try c.snapshot().needsReconnect)
    }
    @MainActor func testDisconnectCancelsOutstandingPageAndClearsTokens() async throws {
        let (c, store, h, clock) = harness()
        try await connect(c, http: h)
        try h.append(["dataPoints": [["dataPointName": "private"]]])
        h.beforeReply = { try? c.disconnect() }
        do {
            _ = try await c.page(.sleep, start: clock.date.addingTimeInterval(-86400), end: clock.date, timeZone: .current)
            XCTFail("Stale private data delivered after disconnect")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .cancelled) }
        XCTAssertNil(store.value)
    }
    @MainActor func testExplicitUnlinkClearsLocalStateBeforeRevokeAndBlocksNewConsentUntilReply() async throws {
        var invalidations = 0
        let (c, store, h, _) = harness(onInvalidate: { invalidations += 1 })
        try await connect(c, http: h)
        let generation = c.authorizationGeneration
        let previousInvalidations = invalidations
        try h.append([:])
        h.beforeReply = {
            XCTAssertNil(store.value, "No token may stay persisted during revocation")
            XCTAssertNil(try? c.snapshot().accountID)
            XCTAssertNotEqual(c.authorizationGeneration, generation)
            XCTAssertGreaterThan(invalidations, previousInvalidations)
            do {
                _ = try c.begin(clientID: self.clientID, scopes: [.sleep])
                XCTFail("New authorization started while revocation was in flight")
            } catch {
                XCTAssertEqual(error as? GoogleHealthError, .cancelled)
            }
        }
        let result = try await c.unlink()
        XCTAssertEqual(result, .revoked)
        h.beforeReply = nil
        XCTAssertEqual(h.requests.count, 3)
        let request = try XCTUnwrap(h.requests.last)
        XCTAssertEqual(request.url?.absoluteString, "https://oauth2.googleapis.com/revoke")
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/x-www-form-urlencoded")
        XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
        XCTAssertEqual(String(data: try XCTUnwrap(request.httpBody), encoding: .utf8), "token=test-refresh")
        // A new account may authorize after the old project's revocation returns.
        try await connect(c, http: h, account: "new-account")
        XCTAssertEqual(try c.snapshot().accountID, "new-account")
    }

    @MainActor func testOfflineUnlinkIsLocalOnlyWithoutRetryAndNeverRetainsToken() async throws {
        let (c, store, h, _) = harness()
        try await connect(c, http: h)
        h.nextError = .offline
        let result = try await c.unlink()
        XCTAssertEqual(result, .localOnly)
        XCTAssertNil(store.value)
        XCTAssertNil(try c.snapshot().accountID)
        XCTAssertEqual(h.requests.count, 3)
        XCTAssertEqual(h.requests.last?.url?.absoluteString, "https://oauth2.googleapis.com/revoke")
        XCTAssertNoThrow(try c.begin(clientID: clientID, scopes: [.sleep]))
    }

    @MainActor func testRevocationFailureWithAccessTokenFallbackRemainsLocalOnly() async throws {
        let (c, store, h, _) = harness()
        let a = try c.begin(clientID: clientID, scopes: [.sleep])
        try h.append(token(scopes: [.sleep], refresh: nil, access: "test+&access"))
        try h.append(["healthUserId": "user-123"])
        try await c.finish(callback: callback(a))
        try h.append(["error": "invalid_token"], status: 400)
        let result = try await c.unlink()
        XCTAssertEqual(result, .localOnly)
        XCTAssertNil(store.value)
        let request = try XCTUnwrap(h.requests.last)
        XCTAssertEqual(request.url?.absoluteString, "https://oauth2.googleapis.com/revoke")
        XCTAssertEqual(String(data: try XCTUnwrap(request.httpBody), encoding: .utf8), "token=test%2B%26access")
        XCTAssertEqual(h.requests.count, 3)
    }

    private func notLinkedReply() -> [String: Any] {
        ["error": ["code": 400, "status": "FAILED_PRECONDITION", "details": [
            ["@type": "type.googleapis.com/google.rpc.ErrorInfo", "reason": "ACCOUNT_NOT_LINKED",
             "domain": "health.googleapis.com", "metadata": ["redirect_uri": "https://untrusted.invalid"]]
        ]]]
    }

    @MainActor func testIdentityAccountNotLinkedDoesNotStoreTokensOrFollowRemoteRedirect() async throws {
        let (c, store, h, _) = harness()
        let a = try c.begin(clientID: clientID, scopes: [.sleep])
        try h.append(token(scopes: [.sleep]))
        try h.append(notLinkedReply(), status: 400)
        do {
            try await c.finish(callback: callback(a))
            XCTFail("Unlinked account accepted")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .accountNotLinked) }
        XCTAssertNil(store.value)
        XCTAssertNil(try c.snapshot().accountID)
        XCTAssertEqual(h.requests.count, 2)
    }

    @MainActor func testDataAccountNotLinkedInvalidatesExistingConnectionAndStopsSync() async throws {
        let (c, store, h, clock) = harness()
        try await connect(c, http: h)
        let generation = c.authorizationGeneration
        try h.append(notLinkedReply(), status: 400)
        do {
            _ = try await c.page(.sleep, start: clock.date.addingTimeInterval(-3600), end: clock.date, timeZone: .current)
            XCTFail("Unlinked account sync accepted")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .accountNotLinked) }
        XCTAssertNotEqual(c.authorizationGeneration, generation)
        XCTAssertTrue(try c.snapshot().needsReconnect)
        let tombstone = try JSONDecoder().decode(GoogleHealthCredentials.self, from: XCTUnwrap(store.value))
        XCTAssertEqual(tombstone.access, "")
        XCTAssertNil(tombstone.refresh)
        XCTAssertEqual(h.requests.count, 3)
    }

    @MainActor func testRepeatedPageTokenFailsClosed() async throws {
        let (c, _, h, clock) = harness()
        try await connect(c, http: h)
        try h.append(["nextPageToken": "same"])
        do {
            _ = try await c.page(.sleep, start: clock.date.addingTimeInterval(-86400), end: clock.date,
                                 timeZone: .current, pageToken: "same")
            XCTFail("Paging loop")
        } catch { XCTAssertEqual(error as? GoogleHealthError, .badResponse) }
    }
    func testECGUsesOnlyDocumentedStartTimeFilterOnEveryPage() throws {
        let start = Date(timeIntervalSince1970: 0), end = start.addingTimeInterval(3600)
        let zone = try XCTUnwrap(TimeZone(secondsFromGMT: 7200))
        let expected = "electrocardiogram.interval.start_time >= \"1970-01-01T00:00:00.000Z\""
        for token in [nil as String?, "next+&page=1"] {
            let url = try GoogleHealthMetric.ecg.url(start: start, end: end, timeZone: zone, pageToken: token)
            XCTAssertEqual(url.host, "health.googleapis.com")
            XCTAssertEqual(url.path, "/v4/users/me/dataTypes/electrocardiogram/dataPoints")
            XCTAssertEqual(query(url)["filter"], expected)
            XCTAssertEqual(query(url)["pageSize"], "5")
            XCTAssertEqual(query(url)["pageToken"], token)
            let encoded = try XCTUnwrap(URLComponents(url: url, resolvingAgainstBaseURL: false)?.percentEncodedQuery)
            XCTAssertTrue(encoded.contains("%20"))
            XCTAssertTrue(encoded.contains("%22"))
            XCTAssertTrue(encoded.contains("%3E"))
            XCTAssertFalse(encoded.contains("%3C"))
            XCTAssertFalse(encoded.contains("AND"))
            if token != nil { XCTAssertTrue(encoded.contains("%2B")) }
        }
    }

    func testExerciseCivilEnvelopeUsesDocumentedDateLiteralsAcrossDSTAndTravel() throws {
        let formatter = ISO8601DateFormatter()
        let start = try XCTUnwrap(formatter.date(from: "2026-03-29T23:15:00Z"))
        let end = try XCTUnwrap(formatter.date(from: "2026-03-30T00:15:00Z"))
        let east = try XCTUnwrap(TimeZone(identifier: "Europe/Kyiv"))
        let west = try XCTUnwrap(TimeZone(secondsFromGMT: -12 * 3600))
        let first = try GoogleHealthMetric.exercise.url(start: start, end: end, timeZone: east, pageToken: nil)
        let next = try GoogleHealthMetric.exercise.url(start: start, end: end, timeZone: west, pageToken: "next+page")
        let filter = "exercise.interval.civil_start_time >= \"2026-03-29\" AND exercise.interval.civil_start_time < \"2026-03-31\""
        XCTAssertEqual(query(first)["filter"], filter)
        XCTAssertEqual(query(next)["filter"], filter)
        XCTAssertEqual(query(next)["pageToken"], "next+page")
    }

    func testMetricEndpointScopeFilterMatrix() throws {
        let start = Date(timeIntervalSince1970: 0), end = start.addingTimeInterval(3600)
        let zone = try XCTUnwrap(TimeZone(secondsFromGMT: 7200))
        let matrix: [(GoogleHealthMetric, String, GoogleHealthScope, String)] = [
            (.sleep, "sleep/dataPoints:reconcile", .sleep, "sleep.interval.end_time"),
            (.spo2, "oxygen-saturation/dataPoints", .vitals, "oxygen_saturation.sample_time.physical_time"),
            (.hrv, "heart-rate-variability/dataPoints", .vitals, "heart_rate_variability.sample_time.physical_time"),
            (.restingHeartRate, "daily-resting-heart-rate/dataPoints", .vitals, "daily_resting_heart_rate.date"),
            (.respiratoryRate, "daily-respiratory-rate/dataPoints", .vitals, "daily_respiratory_rate.date"),
            (.vo2Max, "vo2-max/dataPoints", .activity, "vo2_max.sample_time.physical_time"),
            (.ecg, "electrocardiogram/dataPoints", .ecg, "electrocardiogram.interval.start_time"),
            (.exercise, "exercise/dataPoints:reconcile", .activity, "exercise.interval.civil_start_time")]
        for (metric, path, scope, field) in matrix {
            let url = try metric.url(start: start, end: end, timeZone: zone, pageToken: nil)
            XCTAssertEqual(url.host, "health.googleapis.com")
            XCTAssertEqual(url.path, "/v4/users/me/dataTypes/" + path)
            XCTAssertEqual(metric.scope, scope)
            XCTAssertTrue(query(url)["filter"]?.hasPrefix(field + " >= ") ?? false)
            XCTAssertEqual(query(url)["dataSourceFamily"], metric.reconcile ? "users/me/dataSourceFamilies/google-wearables" : nil)
        }
        let daily = try GoogleHealthMetric.restingHeartRate.url(start: start, end: end, timeZone: zone, pageToken: nil)
        XCTAssertEqual(query(daily)["filter"], "daily_resting_heart_rate.date >= \"1970-01-01\" AND daily_resting_heart_rate.date < \"1970-01-02\"")
        let exercise = try GoogleHealthMetric.exercise.url(start: start, end: end, timeZone: zone, pageToken: nil)
        XCTAssertEqual(query(exercise)["filter"],
            "exercise.interval.civil_start_time >= \"1969-12-31\" AND exercise.interval.civil_start_time < \"1970-01-02\"")
    }
}
