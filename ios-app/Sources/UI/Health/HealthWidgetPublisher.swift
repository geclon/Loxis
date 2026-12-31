import Foundation
import WidgetKit

/// Only committed, current-peer inputs. Never starts a sensor, scans the inbox
/// or computes a score. All sync/publisher lock nesting is sync -> publisher.
final class HealthWidgetPublisher: @unchecked Sendable {
    static let shared = HealthWidgetPublisher()
    static let enabledKey = "health.widgets.optInV1"
    static let goalKey = "health.widgets.goalV1"
    // Not in the App Group. The extension can see only a random publication nonce.
    private static let receiptKey = "health.widgets.privatePublicationReceipt.v2"
    private var build: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "unknown" }
    private let lock = NSLock()
    private let io = DispatchQueue(label: "loxis.health.widget.publication", qos: .utility)
    private var observers: [NSObjectProtocol] = []
    private var draft: HealthWidgetSnapshot?
    private var origin: String?
    private var draftZone: String?
    private var stepLedger = HealthWidgetStepLedger()
    // This private replay scope rotates on every full reset or origin change.
    // Only the verified same-peer sleep -> basic transition below carries it across.
    private var basicScope = UUID().uuidString
    private var scoreProof: HealthWidgetScoreProof?
    private var version: HealthDashboardSnapshotVersion?
    private var fence = HealthWidgetWriteFence()

    private func locked<T>(_ f: () -> T) -> T { lock.lock(); defer { lock.unlock() }; return f() }
    private var enabled: Bool { UserDefaults.standard.bool(forKey: Self.enabledKey) }
    private var goal: Int {
        let g = UserDefaults.standard.integer(forKey: Self.goalKey)
        return (500...100_000).contains(g) ? g : 8_000
    }
    @MainActor func start(protectedDataAvailable: Bool) {
        guard observers.isEmpty else { return }
        let nc = NotificationCenter.default
        func observe(_ name: String, _ f: @escaping @Sendable (HealthWidgetPublisher, Notification) -> Void) {
            observers.append(nc.addObserver(forName: .init(name), object: nil, queue: nil) { [weak self] note in
                guard let self, (note.object as? HealthPhoneSync) === HealthPhoneSync.shared else { return }
                f(self, note)
            })
        }
        observe("Loxis.health.widgetDataInvalidated") { p, _ in p.invalidate() }
        observe("Loxis.health.widgetScoreInputsInvalidated") { p, _ in p.invalidateScores() }
        observe("Loxis.health.widgetSleepConsentRevoked") { p, note in
            guard let old = note.userInfo?["previousVersion"] as? HealthDashboardSnapshotVersion,
                  let new = note.userInfo?["version"] as? HealthDashboardSnapshotVersion,
                  let previousOrigin = note.userInfo?["previousOrigin"] as? String else { p.invalidate(); return }
            p.sleepRevoked(previous: old, origin: previousOrigin, current: new)
        }
        observe("Loxis.health.widgetAuthorityRestored") { p, _ in p.restore() }
        observe("Loxis.health.widgetContentCommitted") { p, note in
            guard let v = note.userInfo?["version"] as? HealthDashboardSnapshotVersion,
                  let rows = note.userInfo?["records"] as? [HealthRecord] else { return }
            p.committed(rows, version: v)
        }
        HealthWidgetDisk.retireLegacyFile()
        let alreadyAvailable = HealthPhoneSync.shared.isProtectedHealthDataAvailable
        HealthPhoneSync.shared.updateProtectedDataAvailability(protectedDataAvailable)
        // The first protected-data transition restores via the synchronous authority
        // notification above. An already-unlocked process needs that check here.
        if !protectedDataAvailable { invalidate() } else if alreadyAvailable { restore() }
    }

    func setEnabled(_ value: Bool) {
        let changed = locked {
            UserDefaults.standard.set(value, forKey: Self.enabledKey)
            return resetLocked()
        }
        if changed { reload() }
    }
    func unlocked() { locked { HealthWidgetDisk.retireLegacyFile(); HealthWidgetDisk.retryRevokedDeletion() } }
    func setGoal(_ n: Int) {
        guard (500...100_000).contains(n) else { return }
        UserDefaults.standard.set(n, forKey: Self.goalKey)
    }
    private func resetLocked() -> Bool {
        let hadDraft = draft != nil
        fence.advance(); version = nil; draft = nil; scoreProof = nil; origin = nil; draftZone = nil
        stepLedger = HealthWidgetStepLedger(); basicScope = UUID().uuidString
        UserDefaults.standard.removeObject(forKey: Self.receiptKey)
        return HealthWidgetDisk.clear() || hadDraft
    }
    private func invalidate() {
        if locked({ resetLocked() }) { reload() }
    }
    private func invalidateScores(for expected: HealthDashboardSnapshotVersion? = nil) {
        let changed = HealthPhoneSync.shared.restoreWidgetContext { v, source, _ in
            guard expected == nil || expected == v else { return false }
            return locked {
                if let basic = draft?.removingScores() { draft = basic }
                scoreProof = nil
                // Trailing writes take the draft again under this same lock. A basic-only
                // write must survive a dashboard refresh while Sleep Features is off.
                let persisted = HealthWidgetDisk.read()
                if let persisted, persisted.snapshot.removingScores() == nil { return false }
                guard persisted != nil || HealthWidgetDisk.currentGeneration() != nil else { return false }
                let cal = Calendar.current
                if enabled, version == v, origin == source, draftZone == cal.timeZone.identifier,
                   let basic = draft?.visible(at: Date(), calendar: cal) {
                    return saveLocked(basic, source: source, revision: nil)
                }
                // No exact current proof for the basic draft: revoke the old marker now.
                UserDefaults.standard.removeObject(forKey: Self.receiptKey)
                return HealthWidgetDisk.clear()
            }
        } unavailable: { locked { resetLocked() } }
        if changed { reload() }
    }
    private func sleepRevoked(previous: HealthDashboardSnapshotVersion, origin oldOrigin: String,
                             current: HealthDashboardSnapshotVersion) {
        let changed = HealthPhoneSync.shared.withWidgetContext(current) { source, revision in
            locked {
                let cal = Calendar.current
                guard enabled, current.content == previous.content, version == previous, origin == oldOrigin,
                      draftZone == cal.timeZone.identifier, revision == nil,
                      let visible = draft?.visible(at: Date(), calendar: cal) else { return resetLocked() }
                fence.advance()
                let basic = visible.removingScores() ?? visible
                origin = source; version = current; draft = basic; scoreProof = nil
                // Synchronous fresh marker also invalidates in-flight extension readers.
                return saveLocked(basic, source: source, revision: nil)
            }
        } ?? false
        if changed { reload() }
    }
    /// Caller holds the current sync context and the publisher lock, in that order.
    private func saveLocked(_ s: HealthWidgetSnapshot, source: String, revision: String?) -> Bool {
        let p = HealthWidgetPublication(generation: UUID(), snapshot: s)
        guard let receipt = p.receipt(origin: source, scoreProof: revision, build: build, calendar: .current)
        else { return resetLocked() }
        do {
            // Receipt first: a crash between files cannot make an old snapshot match.
            UserDefaults.standard.set(receipt, forKey: Self.receiptKey)
            try HealthWidgetDisk.save(p)
            draft = s
        } catch { _ = resetLocked() }
        return true
    }
    private func reload() {
        for kind in HealthWidgetDisk.kinds { WidgetCenter.shared.reloadTimelines(ofKind: kind) }
    }
    private func restore() {
        let didClear = HealthPhoneSync.shared.restoreWidgetContext { v, source, revision in
            locked {
                let now = Date(), cal = Calendar.current
                guard enabled, let p = HealthWidgetDisk.read(),
                      let s = p.restored(receipt: UserDefaults.standard.stringArray(forKey: Self.receiptKey),
                                         origin: source, scoreProof: revision, build: build, now: now, calendar: cal)
                else { return resetLocked() }
                draft = s; version = v; origin = source; draftZone = cal.timeZone.identifier
                stepLedger = HealthWidgetStepLedger(); basicScope = UUID().uuidString
                scoreProof = HealthWidgetScoreProof(origin: source, revision: revision)
                return false
            }
        } unavailable: { locked { resetLocked() } }
        if didClear { reload() }
    }

    private func committed(_ rows: [HealthRecord], version v: HealthDashboardSnapshotVersion) {
        let now = Date(), cal = Calendar.current
        let token: UInt64? = HealthPhoneSync.shared.withWidgetContext(v) { source, revision -> UInt64? in
            locked {
                guard enabled else { return nil }
                let sameOrigin = origin == source && draftZone == cal.timeZone.identifier
                let prev = sameOrigin ? draft?.visible(at: now, calendar: cal) : nil
                if !sameOrigin { stepLedger = HealthWidgetStepLedger(); basicScope = UUID().uuidString }
                var s = HealthWidgetSnapshot(at: now, calendar: cal)
                s.goal = goal; s.heartRate = prev?.heartRate; s.heartAt = prev?.heartAt
                s.battery = prev?.battery; s.batteryAt = prev?.batteryAt
                // Restore can display its verified scalar with the original timestamp;
                // it has no replay anchor and must not be stamped fresh on a later commit.
                s.steps = stepLedger.ingest(rows, origin: basicScope, now: now, calendar: cal)
                let currentProof = HealthWidgetScoreProof(origin: source, revision: revision)
                if currentProof?.retains(scoreProof) == true { s.energy = prev?.energy; s.sleep = prev?.sleep }
                for r in rows {
                    let t = Date(timeIntervalSince1970: Double(r.endMs) / 1000)
                    guard HealthLocalImportPolicy.isNative(r.source), r.quality == "measured", t >= s.dayStart, t <= now else { continue }
                    if r.kind == "heartRate", let bpm = r.values["bpm"], bpm.isFinite, (1...300).contains(bpm),
                       now.timeIntervalSince(t) < HealthWidgetSnapshot.vitalLifetime,
                       s.heartAt.map({ t >= $0 }) ?? true {
                        s.heartRate = Int(bpm.rounded()); s.heartAt = t
                    }
                }
                draft = s; version = v; origin = source; draftZone = cal.timeZone.identifier; scoreProof = currentProof
                return fence.advance()
            }
        } ?? nil
        if let token { schedule(token: token, version: v) }
    }

    @MainActor func offerDashboard(_ loaded: HealthSnapshotHost.Snapshot, now: Date, calendar: Calendar) {
        guard locked({ enabled }) else { return }
        guard loaded.sleepFeaturesAuthorized, loaded.unreadableHeaderCount == 0 else {
            invalidateScores(for: loaded.version)
            return
        }
        guard locked({ version == loaded.version && draft != nil }) else { return }
        let sleep = loaded.dashboard.latestNight.flatMap { n -> Int? in
            guard n.end <= now, calendar.isDate(n.end, inSameDayAs: now),
                  n.scoreAssessment.completion == .explicit || n.scoreAssessment.completion == .recovered
            else { return nil }
            return n.scoreAssessment.value
        }
        let energy = loaded.dashboard.energyDays.last(where: { calendar.isDate($0.id, inSameDayAs: now) })?.displayedScore
        let token: UInt64? = HealthPhoneSync.shared.withWidgetContext(loaded.version, establishScoreProof: sleep != nil || energy != nil) { source, revision -> UInt64? in
            locked {
                guard enabled, version == loaded.version, origin == source, var s = draft,
                      draftZone == calendar.timeZone.identifier, s.dayStart == calendar.startOfDay(for: now) else { return nil }
                let proof = HealthWidgetScoreProof(origin: source, revision: revision)
                guard (sleep == nil && energy == nil || proof != nil),
                      s.sleep != sleep || s.energy != energy || proof != scoreProof else { return nil }
                s.sleep = sleep; s.energy = energy
                guard s.isValid else { return nil }
                draft = s; scoreProof = proof
                return fence.advance()
            }
        } ?? nil
        if let token { schedule(token: token, version: loaded.version) }
    }
    private func schedule(token: UInt64, version v: HealthDashboardSnapshotVersion) {
        io.asyncAfter(deadline: .now() + 0.5) { [weak self] in
            guard let self, self.locked({ self.fence.permits(token, enabled: self.enabled) }) else { return }
            Task { @MainActor in
                guard self.locked({ self.fence.permits(token, enabled: self.enabled) }) else { return }
                let b = BridgeController.shared.cachedBatteryForHealthWidget
                let level = b?.battery.level, measured = b?.receivedAt
                self.io.async {
                    let saved = HealthPhoneSync.shared.withWidgetContext(v) { source, revision in
                        self.locked {
                            guard self.fence.permits(token, enabled: self.enabled), self.version == v, self.origin == source,
                                  self.draftZone == Calendar.current.timeZone.identifier,
                                  var s = self.draft?.visible(at: Date(), calendar: .current) else { return false }
                            if s.sleep != nil || s.energy != nil {
                                guard HealthWidgetScoreProof(origin: source, revision: revision)?.retains(self.scoreProof) == true else {
                                    return self.resetLocked()
                                }
                            }
                            if let n = level, let t = measured, t <= s.updated, t >= s.dayStart,
                               s.batteryAt.map({ t >= $0 }) ?? true,
                               Date().timeIntervalSince(t) < HealthWidgetSnapshot.vitalLifetime {
                                s.battery = n; s.batteryAt = t
                            }
                            return self.saveLocked(s, source: source, revision: revision)
                        }
                    } ?? false
                    if saved { self.reload() }
                }
            }
        }
    }
}
