import Foundation

public enum GoogleHealthScope: String, CaseIterable, Codable, Hashable, Sendable {
    case sleep = "https://www.googleapis.com/auth/googlehealth.sleep.readonly"
    case vitals = "https://www.googleapis.com/auth/googlehealth.health_metrics_and_measurements.readonly"
    case activity = "https://www.googleapis.com/auth/googlehealth.activity_and_fitness.readonly"
    case ecg = "https://www.googleapis.com/auth/googlehealth.ecg.readonly"
}

public enum GoogleHealthMetric: String, CaseIterable, Codable, Hashable, Sendable {
    case sleep, spo2, hrv, restingHeartRate, respiratoryRate, vo2Max, ecg, exercise
    public var scope: GoogleHealthScope {
        switch self {
        case .sleep: return .sleep
        case .exercise, .vo2Max: return .activity
        case .ecg: return .ecg
        default: return .vitals
        }
    }
    var typeID: String {
        switch self {
        case .sleep: return "sleep"; case .spo2: return "oxygen-saturation"
        case .hrv: return "heart-rate-variability"; case .restingHeartRate: return "daily-resting-heart-rate"
        case .respiratoryRate: return "daily-respiratory-rate"; case .vo2Max: return "vo2-max"
        case .ecg: return "electrocardiogram"; case .exercise: return "exercise"
        }
    }
    var reconcile: Bool { self == .sleep || self == .exercise }
    var filterField: String {
        let prefix = typeID.replacingOccurrences(of: "-", with: "_")
        switch self {
        case .sleep: return prefix + ".interval.end_time"
        case .exercise: return prefix + ".interval.civil_start_time"
        case .ecg: return prefix + ".interval.start_time"
        case .restingHeartRate, .respiratoryRate: return prefix + ".date"
        default: return prefix + ".sample_time.physical_time"
        }
    }
    func url(start: Date, end: Date, timeZone: TimeZone, pageToken: String?) throws -> URL {
        guard start.timeIntervalSince1970.isFinite, end.timeIntervalSince1970.isFinite,
              start < end, end.timeIntervalSince(start) <= 367 * 86400,
              (pageToken?.utf8.count ?? 0) <= 8192 else { throw GoogleHealthError.badResponse }
        let lo: String, hi: String
        if self == .restingHeartRate || self == .respiratoryRate || self == .exercise {
            // Exercise is indexed by each source's civil time, not the phone's
            // current timezone. Use documented date-only literals and a bounded
            // UTC +/-14h envelope covering travel/DST; the mapper enforces the
            // exact physical start-time range before saving exercise records.
            let zone = self == .exercise ? TimeZone(secondsFromGMT: 0)! : timeZone
            let guardSeconds: TimeInterval = self == .exercise ? 14 * 3600 : 0
            let lowerDate = start.addingTimeInterval(-guardSeconds)
            let upperDate = end.addingTimeInterval(guardSeconds)
            let f = DateFormatter()
            f.locale = Locale(identifier: "en_US_POSIX"); f.calendar = Calendar(identifier: .gregorian)
            f.timeZone = zone
            f.dateFormat = "yyyy-MM-dd"
            lo = f.string(from: lowerDate)
            var calendar = Calendar(identifier: .gregorian); calendar.timeZone = zone
            let day = calendar.startOfDay(for: upperDate)
            guard let ceilDay = calendar.date(byAdding: .day, value: 1, to: day) else { throw GoogleHealthError.badResponse }
            hi = f.string(from: upperDate == day ? day : ceilDay)
        } else {
            let f = ISO8601DateFormatter(); f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
            lo = f.string(from: start); hi = f.string(from: end)
        }
        var components = URLComponents()
        components.scheme = "https"; components.host = "health.googleapis.com"
        components.path = "/v4/users/me/dataTypes/\(typeID)/dataPoints" + (reconcile ? ":reconcile" : "")
        // Google Health v4 ECG lists accept only an inclusive start-time bound.
        // The importer applies the exclusive end locally while draining pages.
        // https://developers.google.com/health/reference/rest/v4/users.dataTypes.dataPoints/list
        let lower = "\(filterField) >= \"\(lo)\""
        let filter = self == .ecg ? lower : lower + " AND \(filterField) < \"\(hi)\""
        var items = [URLQueryItem(name: "filter", value: filter),
                     URLQueryItem(name: "pageSize", value: self == .ecg ? "5" : reconcile ? "25" : "250")]
        if reconcile { items.append(URLQueryItem(name: "dataSourceFamily", value: "users/me/dataSourceFamilies/google-wearables")) }
        if let token = pageToken, !token.isEmpty { items.append(URLQueryItem(name: "pageToken", value: token)) }
        components.queryItems = items
        // URLComponents leaves plus signs literal; form-style query parsing may
        // reinterpret them as spaces and corrupt an opaque continuation token.
        components.percentEncodedQuery = components.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        guard let url = components.url else { throw GoogleHealthError.badResponse }
        return url
    }
}

public enum GoogleHealthError: Error, Equatable {
    case clientID, unregisteredRedirect, noScopes, invalidCallback, accessDenied, reconnectRequired
    case missingScope, offline, rateLimited, server, badResponse, storage, cancelled, accountNotLinked, accountMismatch
}
public enum GoogleHealthDisconnectOutcome: Equatable, Sendable {
    // Google confirmed revocation, or only this device's credentials were removed.
    case revoked, localOnly
}
public struct GoogleHealthAuthorization { public let url: URL; public let callbackScheme: String }
public struct GoogleHealthConnection {
    public let clientID: String?; public let scopes: Set<GoogleHealthScope>
    public let accountID: String?; public let needsReconnect: Bool
    // A stored OAuth grant is not usable in a build lacking its exact registered
    // reverse client ID. Retain account identity only for explicit unlink.
    public let clientRegistrationValid: Bool
}
public struct GoogleHealthPage {
    public let points: [Data]; public let nextPageToken: String?; public let accountID: String
}
struct GoogleHealthCredentials: Codable {
    let clientID: String, accountID: String
    var scopes: Set<GoogleHealthScope>, access: String, refresh: String?, expiry: Date, needsReconnect: Bool
}
protocol GoogleHealthCredentialStore {
    func read() throws -> Data?
    func write(_ bytes: Data) throws
    func remove() throws
}
