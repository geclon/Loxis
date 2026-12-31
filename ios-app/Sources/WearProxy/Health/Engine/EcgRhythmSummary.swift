import Foundation

/// Strictly wellness rhythm regularity band (never a medical diagnosis).
public enum EcgRegularityBand: String, Equatable, Sendable {
    case regular
    case variable
    case inconclusive
}

public struct EcgRhythmSummary: Equatable, Sendable {
    public let beatCount: Int
    public let validRRCount: Int
    public let medianRRMs: Double?
    public let meanBPM: Double?
    public let rrStdDevMs: Double?
    public let rmssdMs: Double?
    public let cvPercent: Double?
    public let irregularPairPercent: Double?
    public let band: EcgRegularityBand
    public let rrIntervalsMs: [Double]

    public init(
        beatCount: Int,
        validRRCount: Int,
        medianRRMs: Double?,
        meanBPM: Double?,
        rrStdDevMs: Double?,
        rmssdMs: Double?,
        cvPercent: Double?,
        irregularPairPercent: Double?,
        band: EcgRegularityBand,
        rrIntervalsMs: [Double]
    ) {
        self.beatCount = beatCount
        self.validRRCount = validRRCount
        self.medianRRMs = medianRRMs
        self.meanBPM = meanBPM
        self.rrStdDevMs = rrStdDevMs
        self.rmssdMs = rmssdMs
        self.cvPercent = cvPercent
        self.irregularPairPercent = irregularPairPercent
        self.band = band
        self.rrIntervalsMs = rrIntervalsMs
    }

    static func analyze(trace: ECGTrace) -> EcgRhythmSummary {
        if !trace.fromGoogleHealth && !trace.fromFileImport {
            return analyze(samples: trace.samples, sampleRateHz: trace.rate, signalQuality: trace.signalQuality)
        }
        // Google does not supply the Loxis SQI. Require readable provider
        // corroboration, concentrated QRS-like slopes, and every detected RR
        // pair to survive the detector. Uncertain input stays waveform-only.
        let unavailable = EcgRhythmSummary(beatCount: 0, validRRCount: 0, medianRRMs: nil, meanBPM: nil,
            rrStdDevMs: nil, rmssdMs: nil, cvPercent: nil, irregularPairPercent: nil,
            band: .inconclusive, rrIntervalsMs: [])
        if trace.fromFileImport {
            // The importer verifies explicit time/voltage calibration, NOT signal quality.
            // This waveform-only estimate is not a provider classification or a saved HR sample.
            guard trace.rate == 250, trace.samples.count == 7_500, trace.signalQuality != .poor,
                  !trace.samples.contains(Int16.min), !trace.samples.contains(Int16.max) else { return unavailable }
            let result = analyze(samples: trace.samples, sampleRateHz: trace.rate,
                                 signalQuality: nil, confirmPeaks: { confirmedFilePeaks($0, samples: trace.samples) })
            guard result.band != .inconclusive, result.validRRCount >= 10,
                  result.validRRCount == result.beatCount - 1 else { return unavailable }
            return result
        }
        guard let providerBPM = trace.googleProviderBPM, trace.samples.count >= Int(trace.rate * 25),
              !trace.samples.contains(Int16.min), !trace.samples.contains(Int16.max) else { return unavailable }
        let amplitude = trace.samples.sorted()
        let n = amplitude.count
        let span = Int(amplitude[Int(Double(n) * 0.99)]) - Int(amplitude[Int(Double(n) * 0.01)])
        let slopes = zip(trace.samples, trace.samples.dropFirst()).map { abs(Int($0.0) - Int($0.1)) }.sorted()
        let m = slopes.count
        let high = slopes[min(m - 1, Int(Double(m) * 0.99))]
        let median = slopes[m / 2]
        guard (80...8_000).contains(span), high >= 10, high >= 4 * max(1, median) else { return unavailable }
        let result = analyze(samples: trace.samples, sampleRateHz: trace.rate)
        guard result.band != .inconclusive, result.validRRCount >= 10,
              result.validRRCount == result.beatCount - 1,
              let bpm = result.meanBPM, abs(bpm - providerBPM) <= max(5, providerBPM * 0.10),
              Double(result.beatCount) >= trace.duration * providerBPM / 60 - 2 else { return unavailable }
        return result
    }

    public static func analyze(record: HealthRecord) -> EcgRhythmSummary? {
        guard let trace = try? ECGTrace(record: record) else { return nil }
        return analyze(trace: trace)
    }

    public static func analyze(
        samples: [Int16],
        sampleRateHz: Double,
        signalQuality: ECGSignalQuality? = nil
    ) -> EcgRhythmSummary {
        analyze(samples: samples, sampleRateHz: sampleRateHz, signalQuality: signalQuality, confirmPeaks: nil)
    }

    // File input has no SQI. Check the *same* candidates used for the RR summary.
    // Bounds below use the only supported calibrated archive format: 250 Hz, integer microvolts.
    private static func confirmedFilePeaks(_ candidates: [Int], samples: [Int16]) -> [Int]? {
        // A truncated first/last complex need not disqualify the observed interior.
        // Remove only edge candidates lacking flanks; never bridge an unconfirmed interior candidate.
        let peaks = candidates.filter { $0 >= 32 && $0 <= samples.count - 17 }
        guard peaks.count >= 11, let first = peaks.first, let last = peaks.last,
              last - first >= samples.count * 9 / 10 else { return nil }
        let slopes = zip(samples, samples.dropFirst()).map { abs(Int($0.1) - Int($0.0)) }.sorted()
        let noiseSlope = max(1, slopes[slopes.count / 2])
        guard slopes[slopes.count * 99 / 100] >= max(10, 4 * noiseSlope) else { return nil }
        var positive = 0
        for candidate in peaks {
            // The integrated energy envelope can lag the physical apex. Locate the
            // strongest deflection relative to nearby flanks, not to zero/packet DC.
            let lo = max(0, candidate - 26), hi = min(samples.count - 1, candidate + 10)
            let a = max(0, candidate - 45), b = min(samples.count - 1, candidate + 31)
            guard lo - a >= 6, b - hi >= 6 else { return nil }
            let flanks = (Array(samples[a..<lo]) + Array(samples[(hi + 1)...b])).sorted()
            let baseline = Int(flanks[flanks.count / 2])
            let magnitude: (Int) -> Int = { abs(Int(samples[$0]) - baseline) }
            guard let apex = (lo...hi).max(by: { magnitude($0) < magnitude($1) }) else { return nil }
            let amplitude = magnitude(apex)
            let flankSpread = Int(flanks[flanks.count * 9 / 10]) - Int(flanks[flanks.count / 10])
            guard (100...6_000).contains(amplitude), amplitude >= 4 * max(1, flankSpread) else { return nil }
            let sign = Int(samples[apex]) >= baseline ? 1 : -1
            if sign > 0 { positive += 1 }
            let deflection: (Int) -> Int = { sign * (Int(samples[$0]) - baseline) }
            var left = apex, right = apex
            while left > a && deflection(left - 1) * 2 >= amplitude { left -= 1 }
            while right < b && deflection(right + 1) * 2 >= amplitude { right += 1 }
            // 12–100 ms at half height, with an actual rise and fall; single-sample
            // impulses and broad motion/step edges are not evidence of a beat.
            guard left > a, right < b, (3...25).contains(right - left + 1) else { return nil }
            // Half-height width alone also accepts digital rectangles. Require a
            // resolved shoulder on BOTH sides of this same raw deflection before
            // it first returns to baseline range. A jump from top to baseline
            // has no intermediate amplitude, irrespective of plateau length.
            func hasShoulder(toward limit: Int, step: Int) -> Bool {
                var i = apex
                var sawIntermediate = false
                while i != limit {
                    i += step
                    let level = deflection(i) * 5
                    if level <= amplitude { return sawIntermediate }
                    if level < amplitude * 4 { sawIntermediate = true }
                }
                return false
            }
            guard hasShoulder(toward: a, step: -1), hasShoulder(toward: b, step: 1) else { return nil }
            var topRun = 1
            for i in (left + 1)...right {
                topRun = samples[i] == samples[i - 1] ? topRun + 1 : 1
                if topRun >= 4 && deflection(i) * 10 >= amplitude * 9 { return nil }
            }
        }
        return max(positive, peaks.count - positive) * 10 >= peaks.count * 9 ? peaks : nil
    }

    private static func analyze(samples: [Int16], sampleRateHz: Double,
                                signalQuality: ECGSignalQuality?, confirmPeaks: (([Int]) -> [Int]?)?) -> EcgRhythmSummary {
        let minSamples = Int(sampleRateHz * 10.0)
        guard signalQuality != .poor,
              sampleRateHz.isFinite, sampleRateHz >= 50,
              samples.count >= minSamples else {
            return EcgRhythmSummary(
                beatCount: 0,
                validRRCount: 0,
                medianRRMs: nil,
                meanBPM: nil,
                rrStdDevMs: nil,
                rmssdMs: nil,
                cvPercent: nil,
                irregularPairPercent: nil,
                band: .inconclusive,
                rrIntervalsMs: []
            )
        }

        let n = samples.count
        var raw = [Double](repeating: 0, count: n)
        var mean = 0.0
        for i in 0..<n {
            let v = Double(samples[i])
            raw[i] = v
            mean += v
        }
        mean /= Double(n)
        for i in 0..<n { raw[i] -= mean }

        // Derivative + squared energy (Pan-Tompkins style).
        var squared = [Double](repeating: 0, count: n)
        for i in 1..<n {
            let d = raw[i] - raw[i - 1]
            squared[i] = d * d
        }

        // Moving-window integration (~120 ms window).
        let window = max(1, Int((0.12 * sampleRateHz).rounded()))
        var integrated = [Double](repeating: 0, count: n)
        var running = 0.0
        for i in 0..<n {
            running += squared[i]
            if i >= window { running -= squared[i - window] }
            integrated[i] = running / Double(window)
        }

        // Adaptive threshold based on upper energy distribution.
        let sortedEnergy = integrated.sorted()
        let p95 = sortedEnergy[min(n - 1, Int(Double(n) * 0.95))]
        let p50 = sortedEnergy[n / 2]
        guard p95 > 0, p95 > p50 * 2.0 else {
            return EcgRhythmSummary(
                beatCount: 0,
                validRRCount: 0,
                medianRRMs: nil,
                meanBPM: nil,
                rrStdDevMs: nil,
                rmssdMs: nil,
                cvPercent: nil,
                irregularPairPercent: nil,
                band: .inconclusive,
                rrIntervalsMs: []
            )
        }

        let threshold = p50 + 0.35 * (p95 - p50)
        let refractory = max(1, Int((0.26 * sampleRateHz).rounded()))
        let refineRadius = max(1, Int((0.04 * sampleRateHz).rounded()))

        var peaks: [Int] = []
        var i = 1
        while i < n - 1 {
            if integrated[i] > threshold && integrated[i] >= integrated[i - 1] && integrated[i] >= integrated[i + 1] {
                let lo = max(0, i - refineRadius)
                let hi = min(n - 1, i + refineRadius)
                var bestIdx = lo
                var bestMag = abs(raw[lo])
                if lo < hi {
                    for j in (lo + 1)...hi {
                        let mag = abs(raw[j])
                        if mag > bestMag {
                            bestMag = mag
                            bestIdx = j
                        }
                    }
                }
                if let last = peaks.last {
                    if bestIdx - last >= refractory {
                        peaks.append(bestIdx)
                    } else if bestMag > abs(raw[last]) {
                        peaks[peaks.count - 1] = bestIdx
                    }
                } else {
                    peaks.append(bestIdx)
                }
                i += refractory
            } else {
                i += 1
            }
        }

        if let confirmPeaks { peaks = confirmPeaks(peaks) ?? [] }
        guard peaks.count >= 2 else {
            return EcgRhythmSummary(
                beatCount: peaks.count,
                validRRCount: 0,
                medianRRMs: nil,
                meanBPM: nil,
                rrStdDevMs: nil,
                rmssdMs: nil,
                cvPercent: nil,
                irregularPairPercent: nil,
                band: .inconclusive,
                rrIntervalsMs: []
            )
        }

        // Plausible R-R intervals (300...2000 ms).
        var plausible: [Double] = []
        plausible.reserveCapacity(peaks.count - 1)
        for idx in 1..<peaks.count {
            let rrMs = Double(peaks[idx] - peaks[idx - 1]) / sampleRateHz * 1_000.0
            if (300.0...2_000.0).contains(rrMs) {
                plausible.append(rrMs)
            }
        }

        guard !plausible.isEmpty else {
            return EcgRhythmSummary(
                beatCount: peaks.count,
                validRRCount: 0,
                medianRRMs: nil,
                meanBPM: nil,
                rrStdDevMs: nil,
                rmssdMs: nil,
                cvPercent: nil,
                irregularPairPercent: nil,
                band: .inconclusive,
                rrIntervalsMs: []
            )
        }

        // Reject isolated outlier spikes (> 2x median).
        let sortedPlausible = plausible.sorted()
        let rawMedian = sortedPlausible[sortedPlausible.count / 2]
        let validRR = plausible.filter { $0 <= rawMedian * 2.0 }

        guard validRR.count >= 8 else {
            let med = validRR.isEmpty ? nil : validRR.sorted()[validRR.count / 2]
            return EcgRhythmSummary(
                beatCount: peaks.count,
                validRRCount: validRR.count,
                medianRRMs: med,
                meanBPM: med.map { 60_000.0 / $0 },
                rrStdDevMs: nil,
                rmssdMs: nil,
                cvPercent: nil,
                irregularPairPercent: nil,
                band: .inconclusive,
                rrIntervalsMs: validRR
            )
        }

        let count = Double(validRR.count)
        let meanRR = validRR.reduce(0.0, +) / count
        let sortedValid = validRR.sorted()
        let medianRR: Double
        if sortedValid.count % 2 == 0 {
            medianRR = 0.5 * (sortedValid[sortedValid.count / 2 - 1] + sortedValid[sortedValid.count / 2])
        } else {
            medianRR = sortedValid[sortedValid.count / 2]
        }
        let variance = validRR.reduce(0.0) { $0 + ($1 - meanRR) * ($1 - meanRR) } / count
        let sdnn = sqrt(variance)
        let cvPercent = meanRR > 0 ? (sdnn / meanRR) * 100.0 : 0.0

        var diffSqSum = 0.0
        var irregularPairs = 0
        let pairCount = validRR.count - 1
        for idx in 1..<validRR.count {
            let prev = validRR[idx - 1]
            let curr = validRR[idx]
            let diff = abs(curr - prev)
            diffSqSum += diff * diff
            if diff > 120.0 || (prev > 0 && diff / prev > 0.15) {
                irregularPairs += 1
            }
        }
        let rmssd = sqrt(diffSqSum / Double(pairCount))
        let irregularPairPercent = (Double(irregularPairs) / Double(pairCount)) * 100.0
        let band: EcgRegularityBand = (cvPercent <= 10.0 && irregularPairPercent <= 15.0) ? .regular : .variable

        return EcgRhythmSummary(
            beatCount: peaks.count,
            validRRCount: validRR.count,
            medianRRMs: medianRR,
            meanBPM: meanRR > 0 ? 60_000.0 / meanRR : nil,
            rrStdDevMs: sdnn,
            rmssdMs: rmssd,
            cvPercent: cvPercent,
            irregularPairPercent: irregularPairPercent,
            band: band,
            rrIntervalsMs: validRR
        )
    }
}
