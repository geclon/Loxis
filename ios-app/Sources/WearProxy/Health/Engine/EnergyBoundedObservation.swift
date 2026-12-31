import Foundation

/// UI-only index of the *observed interval*. An independently observed wake is
/// not a sensor-tail acknowledgment. This type cannot be passed to full Energy,
/// Sleep Score, Readiness, exports, widgets or their historical baselines.
struct EnergyBoundedObservation {
    enum Method: Equatable { case manual, passive }
    enum CardiacStatistic: Equatable { case directBPM, measuredBeatIntervals }
    let method: Method
    let cardiac: CardiacStatistic
    let endMs: Int64
    let stagedSleepMinutes: Double
    let medianBPM: Double
    let coveredPercent: Int

    static func capture(session: SleepSessionPartition.Session, proofs: [HealthRecord],
                        boundaries: [HealthRecord], grantIDs: Set<String>,
                        stages: [HealthSleepStageWindow]) -> Self? {
        let step: Int64 = 30_000, start = session.startMs
        // Partition.end includes the independently recorded command boundary,
        // even when the final sensor prefix stopped earlier or off grid.
        guard let end = session.epochs.map(\.endMs).max() else { return nil }
        guard !session.isAmbiguous, session.role == .main || session.role == .legacy,
              session.markers.count <= 1, proofs.count <= 1,
              start >= 0, end <= 9_007_199_254_740_991, end > start,
              end - start <= 43_200_000, start % step == 0, end % step == 0,
              !grantIDs.isEmpty, session.epochs.count == Int((end - start) / step),
              session.epochs.allSatisfy({ grantIDs.contains($0.id) && $0.source == "wear" &&
                  $0.kind == "sleepEpoch" && $0.values["sessionMs"] == Double(start) }),
              Set(session.epochs.map(\.id)).count == session.epochs.count else { return nil }
        let rows = session.epochs.sorted { $0.startMs < $1.startMs }
        guard rows.enumerated().allSatisfy({ index, row in
            row.startMs == start + Int64(index) * step && row.endMs == row.startMs + step
        }) else { return nil }

        // Only the first receipt recorded under the current original consent can
        // attest a state. An old/unbound or conflicting event in this interval
        // vetoes the estimate; don't select a convenient pair from a longer list.
        let nearby = boundaries.filter { $0.startMs >= start - 90_000 && $0.startMs <= end + 90_000 }
        let grouped = Dictionary(grouping: nearby, by: \.id)
        guard grouped.values.allSatisfy({ events in
            guard let first = events.first else { return false }
            return grantIDs.contains(first.id) && first.isNativeSleepBoundary &&
                events.allSatisfy({ $0 == first })
        }) else { return nil }
        let transitions = grouped.values.compactMap(\.first).sorted { $0.startMs < $1.startMs }
        let passive: (Int64, Int64)?
        if transitions.isEmpty || (proofs.count == 1 && transitions.count == 1) { passive = nil }
        else if transitions.count == 2, transitions[0].values["asleep"] == 1,
                transitions[1].values["asleep"] == 0, transitions[0].startMs < transitions[1].startMs {
            passive = (transitions[0].startMs, transitions[1].startMs)
        } else { return nil }

        let lo: Int64, hi: Int64, method: Method
        if let proof = proofs.first {
            guard session.markers.isEmpty, grantIDs.contains(proof.id), let p = proof.sleepObservationEvidence,
                  p.sessionMs == start, p.prefixEndMs == end, p.committedEpochs == rows.count else { return nil }
            // A system estimate of ASLEEP need not equal manual bedtime, but
            // materially conflicting intervals do not corroborate one another.
            if let passive, abs(p.bedMs - passive.0) > 30 * 60_000 ||
                abs(p.wakeMs - passive.1) > 10 * 60_000 { return nil }
            if transitions.count == 1, let event = transitions.first {
                let matchingEdge = event.values["asleep"] == 1 ? p.bedMs : p.wakeMs
                let tolerance: Int64 = event.values["asleep"] == 1 ? 30 * 60_000 : 10 * 60_000
                guard abs(event.startMs - matchingEdge) <= tolerance else { return nil }
            }
            lo = p.bedMs; hi = p.wakeMs; method = .manual
        } else if let passive {
            lo = passive.0; hi = passive.1; method = .passive
        } else { return nil }
        let span = hi - lo
        guard (2 * 3_600_000...12 * 3_600_000).contains(span), lo >= start - 90_000,
              hi <= end + 90_000, lo <= start + 3_600_000, end <= hi + 1_800_000 else { return nil }
        let predictions = Dictionary(grouping: stages, by: \.recordID)
        var known = 0, sleeping = 0, direct = [Double](), derived = [Double]()
        var directThirds = Set<Int>(), derivedThirds = Set<Int>()
        var lastCovered = lo
        for row in rows where row.startMs >= lo && row.endMs <= hi {
            guard let windows = predictions[row.id], windows.count == 1, let window = windows.first,
                  window.isV2, window.stageModelVersion == CoreMLSleepStageV2.v4Label,
                  window.start == Date(timeIntervalSince1970: Double(row.startMs) / 1000),
                  window.end == Date(timeIntervalSince1970: Double(row.endMs) / 1000)
            else { return nil }
            // Preserve holes; neither placeholder epochs nor inferred stages
            // over an unmeasured motion window contribute duration or coverage.
            guard row.quality == "measured", let samples = row.values["accSamples"], (675...750).contains(samples),
                  samples == samples.rounded(), let variance = row.values["motionVariance"],
                  variance.isFinite, variance >= 0, window.stage != .unknown else { continue }
            guard row.startMs - lastCovered <= 300_000 else { return nil }
            known += 1
            lastCovered = row.endMs
            if [.light, .deep, .rem].contains(window.stage) {
                sleeping += 1
                let third = min(2, Int((row.startMs - lo) * 3 / span))
                // hrBins means direct watch BPM (not pulse inferred from the IBI median).
                if let bins = row.values["hrBins"], (1...6).contains(bins), bins == bins.rounded(),
                   let bpm = SleepStageComparison.qualifiedBPM(row) {
                    direct.append(bpm); directThirds.insert(third)
                } else if row.values["hrBins"] == nil, let bpm = SleepHeartRateDisplay.ibiRate(row),
                          (35...190).contains(bpm) {
                    // For watches with real beat intervals instead of a BPM
                    // sensor. Never pool the two estimators in a night or baseline.
                    derived.append(bpm); derivedThirds.insert(third)
                }
            }
        }
        let coverage = Int(Int64(known) * step * 100 / span)
        guard hi - lastCovered <= 300_000, coverage >= 90, sleeping >= 120 else { return nil }
        let cardiac: CardiacStatistic, rates: [Double]
        if direct.count * 2 >= sleeping, directThirds.count == 3 {
            cardiac = .directBPM; rates = direct.sorted()
        } else if derived.count * 2 >= sleeping, derivedThirds.count == 3 {
            cardiac = .measuredBeatIntervals; rates = derived.sorted()
        } else { return nil }
        return .init(method: method, cardiac: cardiac, endMs: hi, stagedSleepMinutes: Double(sleeping) / 2,
                     medianBPM: (rates[(rates.count - 1) / 2] + rates[rates.count / 2]) / 2,
                     coveredPercent: coverage)
    }

    // No demographic prior or missing-day interpolation. Compare direct
    // observed sleeping BPM to two or more previous comparable nights. The
    // duration component uses only the observed staged minutes, not bed span.
    func estimate(previousNewestFirst previous: [Self]) -> EnergyOvernightEstimate? {
        var priorRates = [Double](), newer = endMs
        for older in previous.prefix(6) {
            guard older.method == method, older.cardiac == cardiac, older.endMs >= 0, older.endMs < newer,
                  (18 * 3_600_000...30 * 3_600_000).contains(newer - older.endMs),
                  (35...190).contains(older.medianBPM) else { break }
            priorRates.append(older.medianBPM)
            newer = older.endMs
        }
        guard priorRates.count >= 2, (35...190).contains(medianBPM),
              let duration = EnergyScoreSleepReserve.durationFactor(stagedSleepMinutes).flatMap(EnergyScoreScale.d)
        else { return nil }
        priorRates.sort()
        let n = priorRates.count, baseline = (priorRates[(n - 1) / 2] + priorRates[n / 2]) / 2
        guard let hr = EnergyScoreSleeping.rawHR(ratio: medianBPM / baseline),
              let value = EnergyScoreScale.b((37 * duration + 31 * hr) / 68) else { return nil }
        return .init(value: Int(value.rounded()), nights: n + 1, includesHR: true,
                     includesHRV: false, observedCoveragePercent: coveredPercent)
    }
}
