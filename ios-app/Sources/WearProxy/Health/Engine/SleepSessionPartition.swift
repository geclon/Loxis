import Foundation

struct SleepSessionPartition {
    enum Role: Equatable {
        case main, legacy, nap, diagnostic, unresolved
    }

    struct Session {
        let startMs: Int64
        let endMs: Int64
        let epochs: [HealthRecord]
        let markers: [HealthRecord]
        let context: HealthRecord?
        let role: Role
        let isAmbiguous: Bool
        var start: Date { Date(timeIntervalSince1970: Double(startMs) / 1000) }
        var end: Date { Date(timeIntervalSince1970: Double(endMs) / 1000) }
        var zone: TimeZone? { context?.timeZoneIdentifier.flatMap(TimeZone.init(identifier:)) }
        var preEpochs: Int { Int(context?.values["preEpochs"] ?? 0) }
        var activeEpochs: Int { Int(context?.values["activeEpochs"] ?? 0) }

        var napInterval: DateInterval {
            DateInterval(start: start.addingTimeInterval(Double(preEpochs) * 30), end: end)
        }

        var napEpisode: EnergySleepEpisode? {
            guard role == .nap, zone != nil else { return nil }
            let interval = napInterval
            return .init(start: interval.start, end: interval.end, isNap: true,
                         durationMinutes: interval.duration / 60, segments: [interval])
        }

        // The sidecar proves terminal grid coverage for a nap. Below the
        // staging threshold no inference marker is constructed.
        var napInferenceMarker: HealthRecord? {
            guard role == .nap, activeEpochs >= 120, let context else { return nil }
            return markers.first ?? .init(id: context.id, kind: "sleepSession",
                startMs: startMs, endMs: endMs, values: ["epochs": Double(epochs.count), "preEpochs": Double(preEpochs)],
                source: "wear", quality: "measured")
        }
    }

    let sessions: [Session]

    init(records: [HealthRecord], authorizedIDs: Set<String>) {
        let recordsByID = Dictionary(grouping: records, by: \.id)
        var byStart: [Int64: [HealthRecord]] = [:]
        var conflictingStarts = Set<Int64>()
        for rows in recordsByID.values {
            guard let first = rows.first else { continue }
            let conflict = rows.dropFirst().contains { $0 != first }
            for row in conflict ? rows : [first] {
                guard let start = Self.sessionStart(row) else { continue }
                if conflict { conflictingStarts.insert(start) }
                byStart[start, default: []].append(row)
            }
        }

        let starts = byStart.keys.sorted()
        let ends = starts.map { start in
            byStart[start]?.map { $0.sleepObservationEvidence?.actualStopMs ?? $0.endMs }.max() ?? start
        }
        var priorEnd: Int64 = -1
        sessions = starts.enumerated().map { index, start in
            let rows = byStart[start] ?? []
            let end = ends[index]
            let overlaps = start < priorEnd || (index + 1 < starts.count && starts[index + 1] < end)
            priorEnd = max(priorEnd, end)
            let epochs = rows.filter { $0.kind == "sleepEpoch" }.sorted { $0.startMs < $1.startMs }
            let markers = rows.filter { $0.kind == "sleepSession" }
            let observations = rows.filter(\.isSleepObservation)
            let contexts = rows.filter { $0.kind == "sleepContextV1" }
            let context: HealthRecord?
            let role: Role
            let isAmbiguous = overlaps || conflictingStarts.contains(start) || contexts.count > 1 ||
                (!contexts.isEmpty && (markers.count > 1 || !observations.isEmpty))
            if isAmbiguous {
                context = nil
                role = .unresolved
            } else if contexts.isEmpty {
                context = nil
                // Keep legacy staging/recovery, including incomplete observations.
                role = .legacy
            } else if contexts.count == 1, let candidate = contexts.first,
                      observations.isEmpty, markers.count <= 1, candidate.endMs == end,
                      rows.allSatisfy({ authorizedIDs.contains($0.id) && (try? $0.validate()) != nil }),
                      !epochs.isEmpty, Int64(epochs.count) * 30_000 == end - start,
                      epochs.enumerated().allSatisfy({ $0.element.startMs == start + Int64($0.offset) * 30_000 }),
                      markers.allSatisfy({ $0.endMs == end && ($0.values["preEpochs"] ?? 0) == candidate.values["preEpochs"] }) {
                context = candidate
                let active = Int(candidate.values["activeEpochs"] ?? 0)
                let pre = Int(candidate.values["preEpochs"] ?? 0)
                let confirmation = candidate.values["confirmation"]
                switch Int(candidate.values["role"] ?? -1) {
                case 2 where active >= 40 && (confirmation == 1 || confirmation == 2):
                    let qualified = epochs.dropFirst(pre).allSatisfy {
                        $0.quality == "measured" && ($0.values["accSamples"] ?? 0) >= 675 && $0.values["motionVariance"] != nil
                    }
                    role = qualified ? .nap : .unresolved
                case 1 where active >= 60 && confirmation != 0 && markers.count == 1:
                    role = .main
                default:
                    let diagnostic = active < 40 || candidate.values["role"] == 0 ||
                        (active < 60 && confirmation == 0)
                    role = diagnostic ? .diagnostic : .unresolved
                }
            } else {
                context = nil
                role = .unresolved
            }
            return Session(startMs: start, endMs: end, epochs: epochs, markers: markers,
                           context: context, role: role, isAmbiguous: isAmbiguous)
        }
    }

    static func sessionStart(_ row: HealthRecord) -> Int64? {
        switch row.kind {
        case "sleepEpoch": return row.values["sessionMs"].flatMap { Int64(exactly: $0) }
        case "sleepSession", "sleepObservationV1", "sleepContextV1": return row.startMs
        default: return nil
        }
    }
}
