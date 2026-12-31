import Foundation

public enum EcwTbwBand: String, Equatable, Sendable {
    case lower
    case balanced
    case elevated
}

public enum PhaseAngleBand: String, Equatable, Sendable {
    case low
    case typical
    case strong
}

/// Wellness-only multi-frequency bioimpedance reading (non-diagnostic).
public struct MfBiaReading: Equatable, Identifiable, Sendable {
    public let id: String
    public let date: Date
    public let z5k: Double
    public let z10k: Double?
    public let z50k: Double?
    public let z250k: Double
    public let phaseAngle50kDeg: Double
    public let phaseAngle5kDeg: Double?
    public let phaseAngle10kDeg: Double?
    public let phaseAngle250kDeg: Double?

    /// Raw high-to-low frequency impedance ratio (`Z_250k / Z_5k`), typical wellness range ~0.74...0.84.
    public var impedanceRatio250To5: Double {
        z250k / z5k
    }

    /// Estimated ECW/TBW wellness index (`0.5 * (Z_250k / Z_5k)` clamped to `0.25...0.55`).
    /// For fitness & wellness tracking only; not a clinical fluid-balance measurement.
    public var estimatedEcwTbwRatio: Double {
        min(0.55, max(0.25, 0.5 * impedanceRatio250To5))
    }

    public var ecwTbwBand: EcwTbwBand {
        let ratio = estimatedEcwTbwRatio
        if ratio < 0.36 { return .lower }
        if ratio > 0.40 { return .elevated }
        return .balanced
    }

    public init(
        id: String,
        date: Date,
        z5k: Double,
        z10k: Double? = nil,
        z50k: Double? = nil,
        z250k: Double,
        phaseAngle50kDeg: Double,
        phaseAngle5kDeg: Double? = nil,
        phaseAngle10kDeg: Double? = nil,
        phaseAngle250kDeg: Double? = nil
    ) {
        self.id = id
        self.date = date
        self.z5k = z5k
        self.z10k = z10k
        self.z50k = z50k
        self.z250k = z250k
        self.phaseAngle50kDeg = phaseAngle50kDeg
        self.phaseAngle5kDeg = phaseAngle5kDeg
        self.phaseAngle10kDeg = phaseAngle10kDeg
        self.phaseAngle250kDeg = phaseAngle250kDeg
    }

    public static func parse(_ record: HealthRecord) -> MfBiaReading? {
        guard record.kind == "mfbia",
              let z5k = record.values["impedance5KOhm"], z5k.isFinite, z5k > 0,
              let z250k = record.values["impedance250KOhm"], z250k.isFinite, z250k > 0,
              let phase50 = record.values["impedance50KDegrees"], phase50.isFinite else {
            return nil
        }
        return MfBiaReading(
            id: record.id,
            date: Date(timeIntervalSince1970: Double(record.endMs) / 1_000.0),
            z5k: z5k,
            z10k: record.values["impedance10KOhm"].flatMap { $0.isFinite && $0 > 0 ? $0 : nil },
            z50k: record.values["impedance50KOhm"].flatMap { $0.isFinite && $0 > 0 ? $0 : nil },
            z250k: z250k,
            phaseAngle50kDeg: phase50,
            phaseAngle5kDeg: record.values["impedance5KDegrees"].flatMap { $0.isFinite ? $0 : nil },
            phaseAngle10kDeg: record.values["impedance10KDegrees"].flatMap { $0.isFinite ? $0 : nil },
            phaseAngle250kDeg: record.values["impedance250KDegrees"].flatMap { $0.isFinite ? $0 : nil }
        )
    }
}

public struct MfBiaTrendSummary: Equatable, Sendable {
    public let latest: MfBiaReading
    public let history: [MfBiaReading]
    public let phaseAngle50kDeltaDeg: Double?
    public let ecwTbwDelta: Double?
    public let phaseAngleBand: PhaseAngleBand

    public static func analyze(records: [HealthRecord]) -> MfBiaTrendSummary? {
        let history = records
            .compactMap(MfBiaReading.parse)
            .sorted { ($0.date, $0.id) < ($1.date, $1.id) }
        guard let latest = history.last else { return nil }

        let prior = history.dropLast()
        let phaseDelta: Double?
        let ecwDelta: Double?
        if !prior.isEmpty {
            let count = Double(prior.count)
            let meanPhase = prior.reduce(0.0) { $0 + $1.phaseAngle50kDeg } / count
            let meanEcw = prior.reduce(0.0) { $0 + $1.estimatedEcwTbwRatio } / count
            phaseDelta = latest.phaseAngle50kDeg - meanPhase
            ecwDelta = latest.estimatedEcwTbwRatio - meanEcw
        } else {
            phaseDelta = nil
            ecwDelta = nil
        }

        let band: PhaseAngleBand
        if latest.phaseAngle50kDeg < 5.0 {
            band = .low
        } else if latest.phaseAngle50kDeg >= 7.0 {
            band = .strong
        } else {
            band = .typical
        }

        return MfBiaTrendSummary(
            latest: latest,
            history: history,
            phaseAngle50kDeltaDeg: phaseDelta,
            ecwTbwDelta: ecwDelta,
            phaseAngleBand: band
        )
    }
}
