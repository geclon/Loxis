import Foundation

public struct GoogleHealthImportSummary: Equatable, Sendable {
    public var imported = 0
    public var skipped = 0
    public var failedMetrics: [String] = []
    /// A bounded catch-up stopped before the requested end. Sync again to resume.
    public var hasMore = false
}

/// Persist the start of the first unfinished chunk. Only a fully drained, durably
/// applied chunk can move this position forward.
struct GoogleHealthImportPosition: Codable, Equatable, Sendable {
    let next: Date
    let completed: Bool
}

@MainActor public final class GoogleHealthImportService {
    public static let shared = GoogleHealthImportService()
    private var running = false
    private var selectionSaving = false

    /// Called at app launch/unlock; a legacy row or unverified connection never
    /// selects an owner. Credentials remain in the client's protected Keychain.
    public func restoreVisibleAccount() {
        let local = HealthPhoneSync.shared
        let snapshot = try? GoogleHealthClient.shared.snapshot()
        let account = snapshot.flatMap { !$0.needsReconnect && $0.clientRegistrationValid ? $0.accountID : nil }
        local.setActiveGoogleAccount(account: account)
    }

    public func selectedMetrics(accountID: String) async throws -> Set<GoogleHealthMetric>? {
        let client = GoogleHealthClient.shared
        let local = HealthPhoneSync.shared
        let snapshot = try client.snapshot()
        guard snapshot.accountID == accountID, !snapshot.needsReconnect, snapshot.clientRegistrationValid
        else { throw GoogleHealthError.reconnectRequired }
        local.setActiveGoogleAccount(account: accountID)
        let authorization = local.cloudImportAuthorization
        let generation = client.authorizationGeneration
        let selection = try await local.googleSelection(account: accountID, authorization: authorization)
        guard generation == client.authorizationGeneration, authorization == local.cloudImportAuthorization
        else { throw GoogleHealthError.cancelled }
        return selection
    }

    /// User confirmed exact local choices. OAuth grants can be broader: they
    /// never infer local consent. Saving a new selection cancels an old import.
    public func saveSelection(_ metrics: Set<GoogleHealthMetric>, accountID: String) async throws {
        guard !selectionSaving else { throw GoogleHealthError.cancelled }
        let client = GoogleHealthClient.shared
        let local = HealthPhoneSync.shared
        let snapshot = try client.snapshot()
        guard snapshot.accountID == accountID, !snapshot.needsReconnect, snapshot.clientRegistrationValid
        else { throw GoogleHealthError.reconnectRequired }
        selectionSaving = true
        defer { selectionSaving = false }
        local.setActiveGoogleAccount(account: accountID)
        local.cancelCloudImport()
        let authorization = local.cloudImportAuthorization
        let generation = client.authorizationGeneration
        try await local.setGoogleSelection(metrics, account: accountID, authorization: authorization)
        guard generation == client.authorizationGeneration, authorization == local.cloudImportAuthorization
        else { throw GoogleHealthError.cancelled }
    }

    public func sync(start: Date, end: Date, timeZone: TimeZone = .current) async throws -> GoogleHealthImportSummary {
        let client = GoogleHealthClient.shared
        let local = HealthPhoneSync.shared
        let initial = try client.snapshot()
        guard let account = initial.accountID, !initial.needsReconnect, initial.clientRegistrationValid
        else { throw GoogleHealthError.reconnectRequired }
        guard !running, !selectionSaving else { throw GoogleHealthError.cancelled }
        local.setActiveGoogleAccount(account: account)
        let clientGeneration = client.authorizationGeneration
        let authorization = local.cloudImportAuthorization
        func globallyAllowed() -> Bool {
            guard local.isProtectedHealthDataAvailable, local.cloudImportAuthorization == authorization,
                  client.authorizationGeneration == clientGeneration,
                  let current = try? client.snapshot() else { return false }
            return current.accountID == account && !current.needsReconnect && current.clientRegistrationValid
        }
        guard !running, !selectionSaving, globallyAllowed() else { throw GoogleHealthError.cancelled }
        let selected = try await local.googleSelection(account: account, authorization: authorization) ?? []
        guard !running, !selectionSaving, globallyAllowed() else { throw GoogleHealthError.cancelled }
        guard selected.contains(where: { initial.scopes.contains($0.scope) }) else { throw GoogleHealthError.noScopes }
        // Independently of a watch connection, apply local retention before any
        // capacity check. No history is removed when retention is set to Never.
        let retention = local.retentionDays
        let now = Date()
        defer { local.notifyGoogleImportChanged() }
        let floor = retention > 0 ? now.addingTimeInterval(-Double(retention) * 86400) : nil
        return try await withTaskCancellationHandler {
            try await syncRanges(start: start, end: end, timeZone: timeZone, account: account,
                scopes: initial.scopes, selectedMetrics: selected, retentionFloor: floor, globalAllowed: globallyAllowed,
            metricAllowed: { metric in
                selected.contains(metric) && (try? client.snapshot().scopes.contains(metric.scope)) == true
            }, page: { metric, lo, hi, token in
                try await client.page(metric, start: lo, end: hi, timeZone: timeZone, pageToken: token)
            }, load: { metric in
                try await local.googleImportPosition(account: account, metric: metric, authorization: authorization)
            }, advance: { metric, position in
                try await local.setGoogleImportPosition(position, account: account, metric: metric, authorization: authorization)
            }, apply: { action in
                try await local.applyGoogleImport(action, authorization: authorization, now: now)
            }, prepare: {
                try await local.prepareGoogleImport(authorization: authorization, now: now)
            })
        } onCancel: {
            // A staged asynchronous disk operation must not publish after this
            // task is cancelled. Do not invalidate a newer authorization.
            local.cancelCloudImport(authorization: authorization)
        }
    }

    // Compatibility seam for existing fixture coverage of bounded fixed ranges.
    // Production uses persistent positions and the tri-state action path above.
    func syncPages(start: Date, end: Date, timeZone: TimeZone, account: String,
                   scopes: Set<GoogleHealthScope>,
                   page: (GoogleHealthMetric, String?) async throws -> GoogleHealthPage,
                   stillAllowed: (GoogleHealthMetric) -> Bool,
                   save: (HealthRecord) throws -> Bool,
                   maxPages: Int = 128) async throws -> GoogleHealthImportSummary {
        try await syncRanges(start: start, end: end, timeZone: timeZone, account: account,
            scopes: scopes, selectedMetrics: Set(GoogleHealthMetric.allCases.filter { scopes.contains($0.scope) }),
            globalAllowed: { true }, metricAllowed: stillAllowed,
            page: { metric, _, _, token in try await page(metric, token) },
            load: { _ in nil }, advance: { _, _ in },
            apply: { action in
                if case .upsert(let row) = action { return try save(row) }
                return false
            }, maxPages: maxPages, maxChunks: 1, chunkSeconds: 90 * 86400)
    }

    func syncRanges(start: Date, end: Date, timeZone: TimeZone, account: String,
                    scopes: Set<GoogleHealthScope>,
                    selectedMetrics: Set<GoogleHealthMetric>,
                    retentionFloor: Date? = nil,
                    globalAllowed: () -> Bool, metricAllowed: (GoogleHealthMetric) -> Bool,
                    page: (GoogleHealthMetric, Date, Date, String?) async throws -> GoogleHealthPage,
                    load: (GoogleHealthMetric) async throws -> GoogleHealthImportPosition?,
                    advance: (GoogleHealthMetric, GoogleHealthImportPosition) async throws -> Void,
                    apply: (GoogleHealthMapAction) async throws -> Bool,
                    prepare: () async throws -> Void = {},
                    maxPages: Int = 128, maxChunks: Int = 4, chunkSeconds: TimeInterval = 7 * 86400) async throws -> GoogleHealthImportSummary {
        guard !running, !account.isEmpty, !scopes.isEmpty,
              start.timeIntervalSince1970.isFinite, end.timeIntervalSince1970.isFinite,
              start < end, end.timeIntervalSince(start) <= 90 * 86400,
              end <= Date().addingTimeInterval(60), maxPages > 0, maxChunks > 0,
              chunkSeconds > 0, chunkSeconds <= 90 * 86400,
              retentionFloor?.timeIntervalSince1970.isFinite != false else { throw GoogleHealthError.badResponse }

        guard selectedMetrics.contains(where: { scopes.contains($0.scope) }) else { throw GoogleHealthError.noScopes }
        running = true
        defer { running = false }
        func ensureAccount() throws {
            try Task.checkCancellation()
            guard globalAllowed() else { throw GoogleHealthError.cancelled }
        }
        func ensureMetric(_ metric: GoogleHealthMetric) throws {
            try ensureAccount()
            guard metricAllowed(metric) else { throw GoogleHealthError.missingScope }
        }
        try ensureAccount()
        try await prepare()
        try ensureAccount()
        var result = GoogleHealthImportSummary()

        for metric in GoogleHealthMetric.allCases where selectedMetrics.contains(metric) && scopes.contains(metric.scope) {
            try ensureAccount()
            do {
                // All metrics were granted when this sync began. Keep their
                // local unfinished anchor even if refresh withdraws a scope
                // before that metric reaches its first network request.
                let position = try await load(metric)
                try ensureAccount()
                var lo = start
                if let position, position.next.timeIntervalSince1970.isFinite, position.next <= end {
                    // Retry an unfinished chunk from its durable start. When caught
                    // up, overlap at least one day (and the requested fresh lookback)
                    // for source corrections and civil-date boundaries.
                    let previous = position.completed ? position.next.addingTimeInterval(-86400) : position.next
                    lo = min(lo, previous)
                }
                if let retentionFloor { lo = max(lo, retentionFloor) }
                guard lo < end else { continue }

                // Anchor before the first request so a failed initial sync is not
                // forgotten if the app closes and the seven-day UI range moves.
                try await advance(metric, .init(next: lo, completed: false))
                try ensureMetric(metric)

                for _ in 0..<maxChunks where lo < end {
                    let hi = min(end, lo.addingTimeInterval(chunkSeconds))
                    var token: String?
                    var tokens = Set<String>()
                    var completed = false
                    for _ in 0..<maxPages {
                        try ensureMetric(metric)
                        let response = try await page(metric, lo, hi, token)
                        try ensureAccount()
                        guard response.accountID == account else { throw GoogleHealthError.cancelled }
                        try ensureMetric(metric)
                        for data in response.points {
                            try ensureMetric(metric)
                            let action = GoogleHealthMapper.action(data, metric: metric, accountID: account,
                                                                   start: lo, end: hi, timeZone: timeZone)
                            switch action {
                            case .skip: result.skipped += 1
                            default:
                                if try await apply(action) { result.imported += 1 }
                                else { result.skipped += 1 }
                                try ensureMetric(metric)
                            }
                            // Production disk commits already suspend; also yield on
                            // long pages with malformed/skipped points.
                            if (result.imported + result.skipped) % 16 == 0 { await Task.yield() }
                        }
                        guard let next = response.nextPageToken, !next.isEmpty else { completed = true; break }
                        guard next.utf8.count <= 8192, tokens.insert(next).inserted else { throw GoogleHealthError.badResponse }
                        token = next
                    }
                    guard completed else { throw GoogleHealthError.badResponse }
                    try ensureMetric(metric)
                    try await advance(metric, .init(next: hi, completed: hi == end))
                    try ensureMetric(metric)
                    lo = hi
                }
                if lo < end { result.hasMore = true }
            } catch is CancellationError {
                throw CancellationError()
            } catch let error as GoogleHealthError where error == .cancelled || error == .reconnectRequired || error == .accountNotLinked || error == .unregisteredRedirect {
                throw error
            } catch {
                // A withdrawn scope (including after refresh), unsuccessful page,
                // or full store does not consume the unfinished range. Other
                // still-granted metrics remain independent.
                try ensureAccount()
                result.failedMetrics.append(metric.rawValue)
            }
            await Task.yield()
        }
        try ensureAccount()
        return result
    }
}
