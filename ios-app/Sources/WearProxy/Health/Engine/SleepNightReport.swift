import Foundation

/// Timing is retrospective. A recording boundary or a missing slot is not evidence of wake.
struct SleepBoundaries: Sendable {
    let onset: Date?
    let asleepBy: Date?
    let finalWake: Date?
    let latency: Double?
    let score: Int?

    init(start: Date, stages: [HealthSleepStage], bed: Date? = nil, allowReferenceScore: Bool = true,
         firstActiveIndex: Int = 0, estimated: Bool = false, allowFinalWake: Bool = true) {
        func time(_ i: Int) -> Date { start.addingTimeInterval(Double(i) * 30) }
        func sleeping(_ s: HealthSleepStage) -> Bool { s != .awake && s != .unknown }
        // Keep the entire grid for checking gaps, even when bedtime is inside an
        // epoch. Only full epochs on or after bedtime are eligible for onset.
        let activeStart = min(max(0, firstActiveIndex), stages.count)
        let firstEligible = max(activeStart, bed.map { marker in
            stages.indices.first(where: { time($0) >= marker }) ?? stages.endIndex
        } ?? activeStart)
        let first = stages.indices.dropFirst(firstEligible).first { i in
            guard sleeping(stages[i]), i + 10 <= stages.count else { return false }
            if stages[i..<(i+10)].allSatisfy(sleeping) { return true }
            guard !estimated, i + 20 <= stages.count else { return false }
            let long = stages[i..<(i+20)]
            return !long.contains(.unknown) && long.filter({ $0 == .awake }).count <= 1
        }
        guard let first else {
            onset = nil; asleepBy = nil; finalWake = nil; latency = nil; score = nil
            return
        }
        // A wake-to-sleep transition after a gap may be a later return to
        // sleep. It establishes "asleep by", not the night's exact onset.
        let evidenceStart = bed.map { max(0, min(first, Int(floor($0.timeIntervalSince(start) / 30)))) } ?? firstEligible
        let observed = first > firstEligible && stages[first - 1] == .awake &&
            (bed.map { $0 >= start } ?? true) && !stages[evidenceStart..<first].contains(.unknown)
        onset = observed ? time(first) : nil
        asleepBy = time(first)
        if !estimated, observed, let bed, bed >= start, bed <= time(first) {
            // A local wake-to-sleep transition does not establish time to first sleep
            // if an earlier epoch after bedtime was unobserved. Include any epoch
            // partially overlapping bedtime, but ignore gaps entirely before it.
            let bedIndex = max(0, min(first, Int(floor(bed.timeIntervalSince(start) / 30))))
            latency = stages[bedIndex..<first].contains(.unknown)
                ? nil : time(first).timeIntervalSince(bed) / 60
        } else { latency = nil }

        // A return to sleep overrides a short awakening. Never bridge unknown data.
        let after = (stages.lastIndex(where: sleeping) ?? first) + 1
        finalWake = allowFinalWake && after + 10 <= stages.count &&
            stages[after...].allSatisfy({ $0 == .awake }) ? time(after) : nil

        // The reference score uses its own evidence rules. The night report
        // requests timing only from its combined-signal view of the stages.
        guard !estimated, allowReferenceScore, let bed, bed >= time(activeStart),
              bed < time(stages.count),
              bed.timeIntervalSince(start).truncatingRemainder(dividingBy: 30) == 0 else {
            score = nil; return
        }
        let offset = Int(bed.timeIntervalSince(start) / 30)
        let scoring: [SleepScoreStage] = stages.dropFirst(offset).map {
            switch $0 {
            case .awake: return .wake
            case .light: return .light
            case .deep: return .deep
            case .rem: return .rem
            case .unknown: return .unknown
            }
        }
        score = SleepScoreV1424.score(.init(stages: scoring, epoch: .thirtySeconds,
            start: bed, end: time(stages.count), bed: bed, timeZone: TimeZone(secondsFromGMT: 0)!)).value
    }
}

extension CoreMLSleepStageV2.V4SessionEvidence {
    static func displayLabel(_ evidence: [Self]) -> String? {
        var counts: [Int: Int] = [:]
        var total = 0
        for row in evidence {
            guard row.timestamps.count == row.epochTier.count,
                  (0...row.epochTier.count).contains(row.preEpochs) else { continue }
            for case let tier? in row.epochTier.dropFirst(row.preEpochs) {
                counts[tier.rawValue, default: 0] += 1
                total += 1
            }
        }
        guard let dominant = counts.min(by: {
            $0.value == $1.value ? $0.key < $1.key : $0.value > $1.value
        }) else { return nil }
        let label = "SleepStageNet V4 M\(dominant.key)"
        guard counts.count > 1 else { return label }
        let percent = min(99, Int((Double(dominant.value) / Double(total) * 100).rounded()))
        return "\(label) (\(percent)%)"
    }
}

struct SleepNightReport: Sendable {
    let v4: SleepBoundaries?
    let estimatedTiming: SleepBoundaries? // local presentation only
    let modelLabel: String? // selected session only; never the whole-night tier union
    let timingInputMask: UInt8? // evidence for onset/wake, not the model tier
    let signals: [UInt8]
    let pre: Int
    let duration: Double
    let stats: [String: Double]
    let multiple: Bool
    let completion: HealthSleepCompletion

    init?(sessions: [CoreMLSleepStageV2.Session], runs: [HealthSleepStageWindow],
          v4Evidence: [CoreMLSleepStageV2.V4SessionEvidence] = []) {
        guard let session = sessions.max(by: { $0.records.count < $1.records.count }),
              let first = session.records.first else { return nil }
        let marker = session.marker
        multiple = sessions.count > 1
        completion = session.completion
        stats = marker.values
        let n = min(max(0, Int(exactly: marker.values["preEpochs"] ?? 0) ?? 0), session.records.count)
        pre = n
        let grid = session.records.map { Double($0.startMs) / 1000 }
        // Compare the full epoch grid, not array order or just overlapping dates.
        let matching = v4Evidence.filter { $0.preEpochs == n && $0.timestamps == grid }
        let tier = matching.count == 1 ? CoreMLSleepStageV2.V4SessionEvidence.displayLabel(matching) : nil
        if let tier {
            modelLabel = tier
        } else if n < session.records.count, let last = session.records.last {
            let start = Date(timeIntervalSince1970: grid[n])
            let end = Date(timeIntervalSince1970: Double(last.endMs) / 1000)
            let labels = Set(runs.filter { $0.isV2 && $0.end > start && $0.start < end }
                .compactMap(\.stageModelVersion))
            modelLabel = labels.count == 1 ? labels.first : nil
        } else { modelLabel = nil }
        duration = Double(session.records.count - n) / 120
        let signalFlags = session.records.indices.map { i -> UInt8 in
            var mask: UInt8 = session.motion[i] == nil ? 0 : 1
            if SleepStageComparison.qualifiedBPM(session.records[i]) != nil { mask |= 2 }
            if session.beats[i].count >= 6 { mask |= 4 }
            return mask
        }
        signals = signalFlags
        func boundaries(required: UInt8) -> SleepBoundaries? {
            let start = Date(timeIntervalSince1970: Double(first.startMs) / 1000)
            let bed = marker.values["bedMs"].map { Date(timeIntervalSince1970: $0 / 1000) }
            var index = 0
            var stages = [HealthSleepStage]()
            for i in session.records.indices {
                let at = start.addingTimeInterval(Double(i) * 30)
                while index < runs.count && runs[index].end <= at { index += 1 }
                let qualifies = signalFlags[i] & required == required
                stages.append(qualifies && index < runs.count && runs[index].start <= at ? runs[index].stage : .unknown)
            }
            // Timing requires at least 60 qualified epochs and 90% coverage
            // of the active recording.
            let active = stages.dropFirst(n)
            let known = active.filter { $0 != .unknown }.count
            guard known >= 60, known * 10 >= active.count * 9 else { return nil }
            let timing = SleepBoundaries(start: start, stages: stages, bed: bed, allowReferenceScore: false,
                firstActiveIndex: n, allowFinalWake: session.completion == .explicit)
            // Whole-session signal coverage does not prove the actual transition.
            // Try weaker evidence if this view cannot establish even "asleep by".
            return timing.asleepBy == nil ? nil : timing
        }
        if let combined = boundaries(required: 7) {
            v4 = combined
            timingInputMask = 7
        } else {
            let pulse = boundaries(required: 3)
            v4 = pulse
            timingInputMask = pulse == nil ? nil : 3
        }
        estimatedTiming = v4 == nil ? Self.estimate(session: session, runs: runs,
            evidence: matching.filter { $0.epochTier.count == grid.count }) : nil
    }

    private static func estimate(session: CoreMLSleepStageV2.Session, runs: [HealthSleepStageWindow],
                                 evidence: [CoreMLSleepStageV2.V4SessionEvidence]) -> SleepBoundaries? {
        guard evidence.count == 1, let evidence = evidence.first,
              let first = session.records.first, let last = session.records.last else { return nil }
        let epochMs = CoreMLSleepStageV2.epoch
        guard session.records.enumerated().allSatisfy({ i, record in
            record.startMs == first.startMs + Int64(i) * epochMs &&
                record.endMs == record.startMs + epochMs
        }) else { return nil }

        let dates = (evidence.timestamps + [Double(last.endMs) / 1000]).map(Date.init(timeIntervalSince1970:))
        let slots = Dictionary(uniqueKeysWithValues: dates.enumerated().map { ($0.element, $0.offset) })
        let start = dates[0]
        let end = dates[session.records.count]
        let relevant = runs.filter { $0.end > start && $0.start < end }.sorted { $0.start < $1.start }
        var stages = Array(repeating: HealthSleepStage.unknown, count: session.records.count)
        var previousEnd = 0
        for run in relevant {
            guard run.isV2, run.stageModelVersion == CoreMLSleepStageV2.v4Label,
                  let lower = slots[run.start], let upper = slots[run.end],
                  lower >= previousEnd, lower < upper else { return nil }
            for i in lower..<upper where session.motion[i] != nil && evidence.epochTier[i] != nil {
                stages[i] = run.stage
            }
            previousEnd = upper
        }
        let bed = session.marker.values["bedMs"].map { Date(timeIntervalSince1970: $0 / 1000) }
        let timing = SleepBoundaries(start: start, stages: stages, bed: bed,
            firstActiveIndex: evidence.preEpochs, estimated: true, allowFinalWake: session.completion == .explicit)
        return timing.asleepBy == nil ? nil : timing
    }
}


/// Local presentation only. Derive a BPM from genuine hydrated IBI when no
/// direct pulse bins are proven; never call an old header a direct measurement.
enum SleepHeartRateDisplay {
    enum Provenance: Int, Sendable {
        case unknown = 0, direct = 1, derived = 2, mixed = 3
        var labelKey: String {
            switch self {
            case .unknown: return "health.sleep.hr.unknown"
            case .direct: return "health.sleep.hr.direct"
            case .derived: return "health.sleep.hr.derived"
            case .mixed: return "health.sleep.hr.mixed"
            }
        }
    }
    private struct Point {
        let bpm: Double
        let provenance: Provenance
        let start, end: Int64
    }
    static func provenance(_ record: HealthRecord) -> Provenance? {
        guard record.source == "sleep" else { return nil }
        return record.values["sleepHRProvenance"].flatMap { Int(exactly: $0) }.flatMap(Provenance.init(rawValue:)) ?? .unknown
    }
    private static func median(_ values: [Double]) -> Double {
        let sorted = values.sorted(), mid = sorted.count / 2
        return sorted.count.isMultiple(of: 2) ? (sorted[mid - 1] + sorted[mid]) / 2 : sorted[mid]
    }
    private static func ibiRate(_ full: HealthRecord) -> Double? {
        guard (try? full.validate()) != nil, let payload = full.payloadBase64,
              let data = Data(base64Encoded: payload), data.count >= 24, data.count % 4 == 0 else { return nil }
        let bytes = [UInt8](data)
        var intervals = [Double]()
        for i in stride(from: 0, to: bytes.count, by: 4) {
            intervals.append(Double(Int(bytes[i+2]) | Int(bytes[i+3]) << 8))
        }
        let bpm = 60_000 / median(intervals)
        return (30...200).contains(bpm) ? bpm : nil
    }
    static func records(headers: [HealthRecord], hydrated: [HealthRecord], existing: [HealthRecord]) -> [HealthRecord] {
        let realTimes = existing.filter { $0.kind == "heartRate" }.map(\.endMs)
        let epochs = Dictionary(grouping: headers.filter { $0.kind == "sleepEpoch" }, by: \.startMs)
        let full = Dictionary(grouping: hydrated.filter { $0.kind == "sleepEpoch" }, by: \.id)
        var buckets = [Int64: [Point]]()
        let bucketMs: Int64 = 1_800_000
        for group in epochs.values {
            // Conflicting/overlapping epochs cannot manufacture another BPM.
            guard group.count == 1, let row = group.first, row.quality == "measured",
                  (try? row.validate(headerOnly: true)) != nil else { continue }
            let headerBPM = row.values["hrMedianBpm"].flatMap { (30...200).contains($0) ? $0 : nil }
            let bpm: Double, provenance: Provenance
            if let headerBPM, let bins = row.values["hrBins"], (1...6).contains(bins) {
                bpm = headerBPM; provenance = .direct
            } else if let records = full[row.id], records.count == 1, let record = records.first,
                      record.withoutPayload == row.withoutPayload, let derived = ibiRate(record) {
                bpm = derived; provenance = .derived
            } else if let headerBPM {
                bpm = headerBPM; provenance = .unknown
            } else { continue }
            buckets[row.startMs / bucketMs * bucketMs, default: []].append(.init(
                bpm: bpm, provenance: provenance, start: row.startMs, end: row.endMs))
        }
        return buckets.compactMap { bucket, points in
            guard let start = points.map(\.start).min(), let end = points.map(\.end).max() else { return nil }
            // Real independently recorded pulse takes precedence in this bucket.
            guard !realTimes.contains(where: { $0 > bucket && $0 <= bucket + bucketMs }) else { return nil }
            let distinct = Set(points.map(\.provenance.rawValue))
            let source = distinct.count == 1 ? (Provenance(rawValue: distinct.first ?? 0) ?? .unknown) : .mixed
            return .init(id: "sleep-hr-\(bucket)", kind: "heartRate", startMs: start, endMs: end,
                values: ["bpm": median(points.map(\.bpm)), "sleepHRProvenance": Double(source.rawValue),
                         "sleepHREpochs": Double(points.count)],
                source: "sleep", quality: "estimated")
        }.sorted { $0.endMs > $1.endMs }
    }
}
