import Foundation

public enum WorkoutMode: Int, Codable, CaseIterable, Sendable {
    case walk = 0
    case run = 1
    case cycle = 2
    case indoorRun = 3
    case strength = 4
    case free = 5

    public var code: String {
        switch self {
        case .walk: return "walk"
        case .run: return "run"
        case .cycle: return "cycle"
        case .indoorRun: return "indoorRun"
        case .strength: return "strength"
        case .free: return "free"
        }
    }

    public var localizationKey: String {
        switch self {
        case .walk: return "health.workout.mode.walk"
        case .run: return "health.workout.mode.run"
        case .cycle: return "health.workout.mode.cycle"
        case .indoorRun: return "health.workout.mode.indoorRun"
        case .strength: return "health.workout.mode.strength"
        case .free: return "health.workout.mode.free"
        }
    }

    public var sfSymbol: String {
        switch self {
        case .walk: return "figure.walk"
        case .run: return "figure.run"
        case .cycle: return "figure.outdoor.cycle"
        case .indoorRun: return "figure.run"
        case .strength: return "dumbbell"
        case .free: return "figure.mixed.cardio"
        }
    }
}

public struct WorkoutRoutePoint: Equatable, Sendable {
    public let latitude: Double
    public let longitude: Double
    public let altitudeMeters: Double?
    public let elapsedSec: Double
    public let heartRateBpm: Double?
    public let fixTime: Date?
    public let horizontalAccuracy: Double?
    public let verticalAccuracy: Double?
    public let segmentID: Int?

    public init(
        latitude: Double,
        longitude: Double,
        altitudeMeters: Double? = nil,
        elapsedSec: Double,
        heartRateBpm: Double? = nil, fixTime: Date? = nil,
        horizontalAccuracy: Double? = nil, verticalAccuracy: Double? = nil, segmentID: Int? = nil
    ) {
        self.latitude = latitude
        self.longitude = longitude
        self.altitudeMeters = altitudeMeters
        self.elapsedSec = elapsedSec
        self.heartRateBpm = heartRateBpm
        self.fixTime = fixTime
        self.horizontalAccuracy = horizontalAccuracy
        self.verticalAccuracy = verticalAccuracy
        self.segmentID = segmentID
    }
}

public struct WorkoutSplit: Codable, Equatable, Sendable, Identifiable {
    public let km: Int
    public let durationSec: Double
    public let avgHrBpm: Double?
    public let elevationDeltaM: Double?

    public var id: Int { km }

    public init(km: Int, durationSec: Double, avgHrBpm: Double? = nil, elevationDeltaM: Double? = nil) {
        self.km = km
        self.durationSec = durationSec
        self.avgHrBpm = avgHrBpm
        self.elevationDeltaM = elevationDeltaM
    }
}

public struct WorkoutHeartRateZones: Equatable, Sendable {
    public let zone1Sec: Double
    public let zone2Sec: Double
    public let zone3Sec: Double
    public let zone4Sec: Double
    public let zone5Sec: Double

    public init(zone1Sec: Double, zone2Sec: Double, zone3Sec: Double, zone4Sec: Double, zone5Sec: Double) {
        self.zone1Sec = max(0, zone1Sec)
        self.zone2Sec = max(0, zone2Sec)
        self.zone3Sec = max(0, zone3Sec)
        self.zone4Sec = max(0, zone4Sec)
        self.zone5Sec = max(0, zone5Sec)
    }

    public var totalSec: Double {
        zone1Sec + zone2Sec + zone3Sec + zone4Sec + zone5Sec
    }

    public var fractions: [Double] {
        let total = totalSec
        guard total > 0 else { return [0, 0, 0, 0, 0] }
        return [zone1Sec / total, zone2Sec / total, zone3Sec / total, zone4Sec / total, zone5Sec / total]
    }
}

public struct WorkoutSessionSummary: Equatable, Identifiable, Sendable {
    public let id: String
    public let startDate: Date
    public let endDate: Date
    public let mode: WorkoutMode
    public let source: String
    public let durationSec: Double
    public let activeDurationMs: Double?
    public let distanceMeters: Double?
    public let elevationGainMeters: Double?
    public let avgHrBpm: Double?
    public let maxHrBpm: Double?
    public let caloriesKcal: Double?
    public let steps: Int?
    public let sweatLossMl: Double?
    public let zones: WorkoutHeartRateZones
    public let gpsPointsCount: Int
    public let route: [WorkoutRoutePoint]
    public let splits: [WorkoutSplit]
    public var isCooperFieldTest: Bool = false

    /// Apple imports store elapsed and measured active time separately; never credit pauses
    /// or synthesize active minutes for older imports that only have the interval endpoints.
    public var presentedDurationSec: Double? {
        if source == "appleHealthImport" { return activeDurationMs.map { $0 / 1000 } }
        return durationSec
    }

    /// A day containing an unknown active duration does not have a known total.
    public static func totalPresentedDurationSec(_ workouts: [Self]) -> Double? {
        var total = 0.0
        for workout in workouts {
            guard let duration = workout.presentedDurationSec else { return nil }
            total += duration
        }
        return total
    }

    private var paceDurationSec: Double? {
        if source == GoogleHealthMapper.source || source == "appleHealthImport" {
            // Imported wall-clock intervals include pauses. Without the explicitly
            // reported active duration, pace and moving speed are unknown.
            return activeDurationMs.flatMap { $0.isFinite && $0 > 0 ? $0 / 1000 : nil }
        }
        return durationSec
    }

    public var paceSecondsPerKm: Double? {
        guard let distance = distanceMeters, distance >= 50, let seconds = paceDurationSec, seconds > 0 else { return nil }
        return seconds / (distance / 1_000.0)
    }

    public var averageSpeedKmh: Double? {
        guard let distance = distanceMeters, distance > 0, let seconds = paceDurationSec, seconds > 0 else { return nil }
        return (distance / 1_000.0) / (seconds / 3_600.0)
    }

    private struct Payload: Decodable {
        let route: [[Double?]]?
        let routeFix: [[Double?]]?
        let fieldTest: String?
        let splits: [WorkoutSplit]?
    }

    public static func parse(_ record: HealthRecord) -> WorkoutSessionSummary? {
        guard record.kind == "workoutSessionV1",
              record.source != GoogleHealthMapper.source || record.googleAccountNamespace != nil,
              record.endMs > record.startMs,
              let rawMode = record.values["workoutType"],
              let modeInt = Int(exactly: rawMode),
              let mode = WorkoutMode(rawValue: modeInt),
              let durationSec = record.values["durationSec"],
              durationSec.isFinite, durationSec > 0 else {
            return nil
        }

        let activeDurationMs: Double?
        if record.source == "appleHealthImport" {
            guard (try? record.validate()) != nil else { return nil }
            activeDurationMs = record.values["activeDurationSec"].map { $0 * 1000 }
        } else {
            activeDurationMs = record.values["activeDurationMs"]
        }

        let startDate = Date(timeIntervalSince1970: Double(record.startMs) / 1_000.0)
        let endDate = Date(timeIntervalSince1970: Double(record.endMs) / 1_000.0)
        let zones = WorkoutHeartRateZones(
            zone1Sec: record.values["zone1Sec"] ?? 0,
            zone2Sec: record.values["zone2Sec"] ?? 0,
            zone3Sec: record.values["zone3Sec"] ?? 0,
            zone4Sec: record.values["zone4Sec"] ?? 0,
            zone5Sec: record.values["zone5Sec"] ?? 0
        )

        var route: [WorkoutRoutePoint] = []
        var splits: [WorkoutSplit] = []
        var isFieldTest = false
        if let encoded = record.payloadBase64,
           let data = Data(base64Encoded: encoded),
           let payload = try? JSONDecoder().decode(Payload.self, from: data) {
            isFieldTest = mode == .run && record.source == "wear" && payload.fieldTest == "cooper12"
            if let rawRoute = payload.route {
                route.reserveCapacity(rawRoute.count)
                for (i, row) in rawRoute.enumerated() {
                    guard row.count >= 4,
                          let lat = row[0], let lon = row[1], let elapsed = row[3],
                          lat.isFinite, lon.isFinite, elapsed.isFinite,
                          (-90.0...90.0).contains(lat), (-180.0...180.0).contains(lon) else {
                        continue
                    }
                    let alt = row[2].flatMap { $0.isFinite ? $0 : nil }
                    let hr = row.count >= 5 ? row[4].flatMap { $0.isFinite ? $0 : nil } : nil
                    let meta = payload.routeFix.flatMap { $0.count == rawRoute.count && $0[i].count == 4 ? $0[i] : nil }
                    let fixTime = meta.flatMap { $0[0] }.flatMap(Int64.init(exactly:)).flatMap { ms in
                        ms >= record.startMs && ms <= record.endMs ? Date(timeIntervalSince1970: Double(ms) / 1000) : nil
                    }
                    let segment = meta.flatMap { $0[3] }.flatMap(Int.init(exactly:)).flatMap { $0 > 0 ? $0 : nil }
                    func accuracy(_ i: Int) -> Double? { meta.flatMap { $0[i] }.flatMap { $0.isFinite && $0 >= 0 ? $0 : nil } }
                    route.append(WorkoutRoutePoint(
                        latitude: lat,
                        longitude: lon,
                        altitudeMeters: alt,
                        elapsedSec: elapsed,
                        heartRateBpm: hr,
                        fixTime: fixTime, horizontalAccuracy: accuracy(1), verticalAccuracy: accuracy(2), segmentID: segment
                    ))
                }
            }
            if let rawSplits = payload.splits {
                splits = rawSplits
            }
        }

        let gpsPointsCount = record.values["gpsPoints"].flatMap { Int(exactly: $0) } ?? route.count
        let steps = record.values["steps"].map { Int($0.rounded()) }

        return WorkoutSessionSummary(
            id: record.id,
            startDate: startDate,
            endDate: endDate,
            mode: mode,
            source: record.source,
            durationSec: durationSec,
            activeDurationMs: activeDurationMs,
            distanceMeters: record.values["distanceMeters"],
            elevationGainMeters: record.values["elevationGainMeters"],
            avgHrBpm: record.values["avgHrBpm"],
            maxHrBpm: record.values["maxHrBpm"],
            caloriesKcal: record.values["caloriesKcal"],
            steps: steps,
            sweatLossMl: record.values["sweatLossMl"],
            zones: zones,
            gpsPointsCount: gpsPointsCount,
            route: route,
            splits: splits, isCooperFieldTest: isFieldTest
        )
    }
}
