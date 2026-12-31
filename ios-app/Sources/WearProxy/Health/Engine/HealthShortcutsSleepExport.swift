import Foundation
import CryptoKit

enum HealthShortcutsSleepValue: String, Codable, Sendable {
    case asleep = "Asleep"
    case awake = "Awake"
}

/// A coarse wellness estimate only. These are the two values supported by the
/// free Shortcuts Log Health Sample action, not Apple Health's detailed stages.
struct HealthShortcutsSleepInterval: Equatable, Sendable {
    let id: String
    let sessionKey: String
    let startDate: Date
    let endDate: Date
    let sleepValue: HealthShortcutsSleepValue
}

private enum SleepShortcutIdentity {
    static func hash(_ text: String) -> String {
        SHA256.hash(data: Data(text.utf8)).map { String(format: "%02x", $0) }.joined()
    }
    static func valid(_ hash: String) -> Bool {
        hash.utf8.count == 64 && hash.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }
}

/// Consume only a fully proven, explicit-completion V4 score assessment from
/// the real dashboard path. Never use heuristic, imported, recovered, partial
/// prefix, motion-only or unknown stages; never bridge a missing epoch.
enum HealthShortcutsSleepExportPlan {
    private static let epochMs: Int64 = 30_000

    private static func isV4(_ label: String?) -> Bool {
        guard let label else { return false }
        return label == CoreMLSleepStageV2.v4Label ||
            [SleepVariant.m1, .m2, .m3, .m4].contains { $0.modelLabel == label }
    }

    private static func ms(_ date: Date) -> Int64? {
        Int64(exactly: (date.timeIntervalSince1970 * 1000).rounded())
    }

    static func intervals(assessment: HealthSleepScoreAssessment, windows: [HealthSleepStageWindow],
                          records: [HealthRecord], eligibleIDs: Set<String>, now: Date) -> [HealthShortcutsSleepInterval] {
        guard assessment.completion == .explicit, assessment.reason == nil, assessment.value != nil,
              assessment.observedEpochs == assessment.expectedEpochs, (1...1440).contains(assessment.expectedEpochs),
              let markerID = assessment.sessionID, eligibleIDs.contains(markerID),
              let start = assessment.start, let end = assessment.end, start < end, end <= now,
              let startMs = ms(start), let endMs = ms(end), startMs >= 0,
              endMs - startMs == Int64(assessment.expectedEpochs) * epochMs,
              isV4(assessment.stageModelVersion) else { return [] }

        let markers = records.filter { $0.id == markerID }
        guard markers.count == 1, let marker = markers.first, marker.kind == "sleepSession",
              marker.source == "wear", marker.quality == "measured", (try? marker.validate()) != nil,
              marker.startMs <= startMs, (startMs - marker.startMs) % epochMs == 0,
              marker.endMs == endMs else { return [] }

        // Match the actual capture grid and provenance, including any excluded
        // pre-bed slots. A score alone is not a substitute for these rows.
        let capture = records.filter { $0.kind == "sleepEpoch" && $0.values["sessionMs"] == Double(marker.startMs) }
            .sorted { $0.startMs < $1.startMs }
        guard Double(capture.count) == marker.values["epochs"],
              Set(capture.map(\.id)).count == capture.count,
              capture.enumerated().allSatisfy({ i, row in
                  eligibleIDs.contains(row.id) && row.source == marker.source &&
                      row.startMs == marker.startMs + Int64(i) * epochMs &&
                      row.endMs - row.startMs == epochMs && (try? row.validate()) != nil
              }) else { return [] }

        let stages = windows.filter { $0.end > start && $0.start < end }
            .sorted { ($0.start, $0.end, $0.recordID) < ($1.start, $1.end, $1.recordID) }
        let scoring = capture.filter { $0.startMs >= startMs }
        guard stages.count == assessment.expectedEpochs, scoring.count == stages.count else { return [] }

        let sessionKey = SleepShortcutIdentity.hash("loxis.sleep.shortcut.session.v1:" + marker.id)
        var runs = [(start: Int64, end: Int64, value: HealthShortcutsSleepValue)]()
        for (slot, window) in zip(scoring, stages) {
            guard slot.quality == "measured", (slot.values["accSamples"] ?? 0) >= 675,
                  let motion = slot.values["motionVariance"], motion.isFinite, motion >= 0,
                  SleepStageComparison.qualifiedBPM(slot) != nil,
                  window.isV2, window.stageModelVersion == assessment.stageModelVersion,
                  window.recordID == slot.id,
                  window.start == Date(timeIntervalSince1970: Double(slot.startMs) / 1000),
                  window.end == Date(timeIntervalSince1970: Double(slot.endMs) / 1000)
            else { return [] }
            let value: HealthShortcutsSleepValue
            switch window.stage {
            case .awake: value = .awake
            case .light, .deep, .rem: value = .asleep
            case .unknown: return []
            }
            if let last = runs.last, last.end == slot.startMs, last.value == value {
                runs[runs.count - 1].end = slot.endMs
            } else {
                runs.append((slot.startMs, slot.endMs, value))
            }
        }
        guard runs.contains(where: { $0.value == .asleep }) else { return [] }
        return runs.map { run in
            .init(id: SleepShortcutIdentity.hash("loxis.sleep.shortcut.interval.v1:\(sessionKey):\(run.start):\(run.end):\(run.value.rawValue)"),
                  sessionKey: sessionKey,
                  startDate: Date(timeIntervalSince1970: Double(run.start) / 1000),
                  endDate: Date(timeIntervalSince1970: Double(run.end) / 1000),
                  sleepValue: run.value)
        }
    }
}

/// Separate, bounded, opaque receipt ledger. Preparing pending intervals does
/// not mutate any durable state. A receipt authorizes one specific interval
/// of one complete plan, issued only under an exact current content version.
/// The acknowledgement can survive content-only updates (Apple has already
/// logged the row), but never a changed authorization or reset. Apple Log and
/// this ack are not atomic: interruption after Apple's success can duplicate.
enum HealthShortcutsSleepExportLedger {
    struct Pending: Equatable, Sendable {
        let interval: HealthShortcutsSleepInterval
        let receipt: String
    }

    enum Failure: LocalizedError {
        case invalidLedger, invalidReceipt, changedPlan, full
        var errorDescription: String? {
            switch self {
            case .invalidLedger: return "Loxis sleep export receipts could not be read. Check Apple Health before resetting sleep export."
            case .invalidReceipt: return "This sleep export receipt expired or is invalid. Check Apple Health before repeating the log."
            case .changedPlan: return "Previously logged sleep was re-estimated. Check Apple Health before resetting or repeating sleep export."
            case .full: return "Loxis sleep export receipt storage is full. Check Apple Health before resetting sleep export."
            }
        }
    }

    private struct Session: Codable {
        let plan: String
        var acknowledged: Set<String>
    }
    private struct State: Codable {
        let revision: String
        var sessions: [String: Session]
    }

    private static let key = "loxis_health_shortcuts_sleep_receipts_v1"
    private static let lock = NSLock()
    // Process-local signing key: no key/permission state is created on disk
    // by a read. A new process or rotated dashboard epoch expires old receipts.
    private static let signingKey = SymmetricKey(size: .bits256)
    private static let sessionLimit = 4096
    private static let receiptLimit = 32_768
    private static let pendingLimit = 256
    private static let storageLimit = 4 * 1024 * 1024

    private static func load(_ defaults: UserDefaults) throws -> State {
        guard let data = defaults.data(forKey: key) else {
            guard defaults.object(forKey: key) == nil else { throw Failure.invalidLedger }
            return .init(revision: "initial", sessions: [:])
        }
        guard data.count <= storageLimit,
              let state = try? JSONDecoder().decode(State.self, from: data),
              state.revision == "initial" || HealthWire.uuid(state.revision),
              state.sessions.count <= sessionLimit,
              state.sessions.allSatisfy({ session, value in
                  SleepShortcutIdentity.valid(session) && SleepShortcutIdentity.valid(value.plan) &&
                      !value.acknowledged.isEmpty && value.acknowledged.allSatisfy(SleepShortcutIdentity.valid)
              }),
              state.sessions.values.reduce(0, { $0 + $1.acknowledged.count }) <= receiptLimit
        else { throw Failure.invalidLedger }
        return state
    }

    private static func save(_ state: State, _ defaults: UserDefaults) throws {
        let data = try JSONEncoder().encode(state)
        guard data.count <= storageLimit else { throw Failure.full }
        defaults.set(data, forKey: key)
    }

    private static func message(_ body: String, _ authorization: UUID, _ revision: String) -> Data {
        Data("loxis.sleep.shortcut.receipt.v1:\(authorization.uuidString):\(revision):\(body)".utf8)
    }

    static func pending(_ intervals: [HealthShortcutsSleepInterval], version: HealthDashboardSnapshotVersion,
                        defaults: UserDefaults = .standard) throws -> [Pending] {
        lock.lock(); defer { lock.unlock() }
        let state = try load(defaults)
        let ordered = intervals.sorted { ($0.startDate, $0.endDate, $0.id) < ($1.startDate, $1.endDate, $1.id) }
        guard Set(ordered.map(\.id)).count == ordered.count,
              ordered.enumerated().allSatisfy({ i, interval in
                  SleepShortcutIdentity.valid(interval.id) && SleepShortcutIdentity.valid(interval.sessionKey) &&
                      interval.startDate < interval.endDate &&
                      (i == 0 || ordered[i-1].endDate <= interval.startDate)
              }) else { throw Failure.changedPlan }
        let groups = Dictionary(grouping: ordered, by: \.sessionKey)
        var plans = [String: String]()
        for (session, rows) in groups {
            let plan = SleepShortcutIdentity.hash("loxis.sleep.shortcut.plan.v1:" + rows.map(\.id).joined(separator: ":"))
            if let old = state.sessions[session], old.plan != plan { throw Failure.changedPlan }
            plans[session] = plan
        }
        let waiting = ordered.filter { state.sessions[$0.sessionKey]?.acknowledged.contains($0.id) != true }
        let count = state.sessions.values.reduce(0) { $0 + $1.acknowledged.count }
        let batch = Array(waiting.prefix(pendingLimit))
        let newSessions = Set(batch.map(\.sessionKey)).subtracting(state.sessions.keys)
        guard count + batch.count <= receiptLimit, state.sessions.count + newSessions.count <= sessionLimit
        else { throw Failure.full }
        // Sign the opaque original content stamp too, without exposing the
        // dashboard UUID. A later acknowledgement proves this exact issuance.
        let contentStamp = SleepShortcutIdentity.hash("loxis.sleep.shortcut.content.v1:" + version.content.uuidString)
        return try batch.map { interval in
            guard let plan = plans[interval.sessionKey] else { throw Failure.invalidLedger }
            let body = [interval.sessionKey, plan, interval.id, contentStamp].joined(separator: ".")
            let mac = HMAC<SHA256>.authenticationCode(for: message(body, version.authorization, state.revision), using: signingKey)
            return .init(interval: interval, receipt: body + "." + Data(mac).base64EncodedString())
        }
    }

    @discardableResult
    static func acknowledge(_ receipt: String, version: HealthDashboardSnapshotVersion,
                            defaults: UserDefaults = .standard) throws -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard receipt.utf8.count == 304 else { throw Failure.invalidReceipt }
        let parts = receipt.split(separator: ".", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 5, parts.prefix(4).allSatisfy(SleepShortcutIdentity.valid),
              let tag = Data(base64Encoded: parts[4]), tag.count == 32,
              tag.base64EncodedString() == parts[4] else { throw Failure.invalidReceipt }
        var state = try load(defaults)
        let body = parts.prefix(4).joined(separator: ".")
        // Do not require that the logged interval's original content version
        // is still current: it is safe to acknowledge the prior successful
        // write after unrelated sync, but not after an authorization transition.
        guard HMAC<SHA256>.isValidAuthenticationCode(tag, authenticating: message(body, version.authorization, state.revision), using: signingKey)
        else { throw Failure.invalidReceipt }
        let session = parts[0], plan = parts[1], id = parts[2]
        if let old = state.sessions[session] {
            guard old.plan == plan else { throw Failure.changedPlan }
            if old.acknowledged.contains(id) { return false }
        }
        let count = state.sessions.values.reduce(0) { $0 + $1.acknowledged.count }
        guard count < receiptLimit, state.sessions[session] != nil || state.sessions.count < sessionLimit
        else { throw Failure.full }
        var entry = state.sessions[session] ?? .init(plan: plan, acknowledged: [])
        entry.acknowledged.insert(id)
        state.sessions[session] = entry
        try save(state, defaults)
        return true
    }

    /// Never deletes samples in Apple Health. A fresh revision also invalidates
    /// all receipts issued before an intentional reset or a local data erase.
    static func reset(defaults: UserDefaults = .standard) throws {
        lock.lock(); defer { lock.unlock() }
        try save(.init(revision: UUID().uuidString.lowercased(), sessions: [:]), defaults)
    }
}
