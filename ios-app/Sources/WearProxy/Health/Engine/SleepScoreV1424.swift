import Foundation

/// Independent implementation of the published/researched 1.4.24 mathematical
/// specification. This is an estimated wellness score, not a claim of identical
/// native Samsung results or equivalent sleep-stage classification.
enum SleepScoreV1424 {
    static let version = "1.4.24-reference-derived"

    static func score(_ input: SleepScoreInput) -> SleepScoreResult {
        if let reason = input.unavailableReason {
            return SleepScoreResult(value: nil, breakdown: nil, reason: reason,
                                    coverage: input.coverage, version: version)
        }
        // The strict input policy has established complete coverage and bed.
        guard let onset = input.stages.firstIndex(where: { $0.isSleep }) else {
            return SleepScoreResult(value: nil, breakdown: nil, reason: .noSleep,
                                    coverage: input.coverage, version: version)
        }
        let dt = input.epoch.seconds / 60
        var deep = 0, light = 0, rem = 0, wake = 0
        var wakeRun = 0, longWake = 0
        for stage in input.stages[onset...] {
            if stage.isWake {
                wake += 1
                wakeRun += 1
                continue
            }
            // A non-wake epoch closes the run. Never include a terminal run in
            // longWake; its observed wake still belongs in wake/efficiency.
            if Double(wakeRun) * dt >= 3 {
                longWake += wakeRun
            }
            wakeRun = 0
            switch stage {
            case .deep: deep += 1
            case .light: light += 1
            case .rem: rem += 1
            case .wake, .confirmedWake, .unknown: break
            }
        }

        let D = Double(deep) * dt
        let L = Double(light) * dt
        let R = Double(rem) * dt
        let W = Double(wake) * dt
        let longW = Double(longWake) * dt
        let latency = Double(onset) * dt
        let tst = D + L + R
        let accounted = tst + W
        let efficiency = 100 * tst / (accounted + latency)
        let d = 100 * D / tst
        let r = 100 * R / tst
        let w = 100 * W / accounted
        let wl = 100 * longW / accounted

        let kt = efficiency * durationFactor(tst)
        let kd = efficiency * deepKernel(d) / 0.94
        let kr = efficiency * remKernel(r) / 0.90
        let kw = (wakeKernel(w) + wakeKernel(wl)) / 2
        let kl = latency == 0 ? 100 : 100 * min(logistic(latency, 2, 0) - 0.425,
                                                 1 - logistic(latency, 30, 30),
                                                 0.5) / 0.5

        // Swift Int(Double) truncates toward zero. Each weighted component is
        // truncated separately (the zero-latency special case is exactly 16).
        let pt = Int(0.34 * kt)
        let pd = Int(0.18 * kd)
        let pr = Int(0.26 * kr)
        let pw = Int(0.06 * kw)
        let pl = latency == 0 ? 16 : Int(0.16 * kl)
        let points = max(1, min(99, pt + pd + pr + pw + pl))
        let breakdown = SleepScoreBreakdown(
            timeAsleepMinutes: tst, deepMinutes: D, lightMinutes: L, remMinutes: R,
            wakeMinutes: W, longWakeMinutes: longW, latencyMinutes: latency,
            efficiency: efficiency,
            durationScore: kt, deepScore: kd, remScore: kr, wakeScore: kw, latencyScore: kl,
            durationContribution: pt, deepContribution: pd, remContribution: pr,
            wakeContribution: pw, latencyContribution: pl
        )
        return SleepScoreResult(value: points, breakdown: breakdown, reason: nil,
                                coverage: input.coverage, version: version)
    }

    private static func deepKernel(_ percent: Double) -> Double {
        min(logistic(percent, 1.8, 5), 0.3 * (1 - logistic(percent, 10, 34)) + 0.7, 0.94)
    }

    private static func remKernel(_ percent: Double) -> Double {
        min(logistic(percent, 4, 11.3), 0.77 * (1 - logistic(percent, 15, 58.5)) + 0.23, 0.90)
    }

    /// UI-only stage-mix estimate, not the v1.4.24 full-night score. Duration,
    /// latency and wake-run contributions require boundaries we do not have.
    /// Normalize the two available factors, without granting unobserved points.
    static func recordedStageMix(deep: Int, rem: Int, asleep: Int, observed: Int) -> Int? {
        guard asleep > 0, observed >= asleep, deep >= 0, rem >= 0, deep + rem <= asleep else { return nil }
        let observedAsleepPercent = 100 * Double(asleep) / Double(observed)
        let d = 100 * Double(deep) / Double(asleep), r = 100 * Double(rem) / Double(asleep)
        let deepFactor = deepKernel(d) / 0.94, remFactor = remKernel(r) / 0.90
        return max(1, min(100, Int((observedAsleepPercent * (18 * deepFactor + 26 * remFactor) / 44).rounded())))
    }

    static func logistic(_ x: Double, _ k: Double, _ center: Double) -> Double {
        1 / (1 + exp(-(x - center) / k))
    }

    private static func durationFactor(_ minutes: Double) -> Double {
        if minutes < 420 {
            return (logistic(minutes, 45, 340) + 0.06) / 0.912652016
        }
        if minutes <= 540 { return 1 }
        let delta = minutes - 480
        return exp(-(delta * delta) / (2 * 180 * 180))
            / (180 * sqrt(2 * Double.pi) * 0.0020930001)
    }

    private static func wakeKernel(_ percentage: Double) -> Double {
        100 * min(1 - logistic(percentage, 8, 20), 0.7773) / 0.7773
    }
}
