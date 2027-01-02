import Combine
import Foundation
import SwiftUI
import UIKit

// Pure display totals are computed once per published night on the snapshot
// worker, not every time SwiftUI redraws a selected night's cards.
struct SleepNightDisplayStatistics {
    let startDate, endDate: Date
    let deepMinutes, remMinutes, coreMinutes, awakeMinutes: Double

    init(night: HealthNightSummary) {
        var start = night.windows.lazy.map(\.start).min()
        var end = max(night.end, night.windows.lazy.map(\.end).max() ?? night.end)
        var deep = 0.0, rem = 0.0, core = 0.0, awake = 0.0
        for window in night.stageWindows {
            start = min(start ?? window.start, window.start)
            end = max(end, window.end)
            let seconds = max(0, window.end.timeIntervalSince(window.start))
            switch window.stage {
            case .deep: deep += seconds
            case .rem: rem += seconds
            case .light: core += seconds
            case .awake: awake += seconds
            case .unknown: break
            }
        }
        startDate = start ?? night.end.addingTimeInterval(-night.stageCoverage.expectedSeconds)
        endDate = end
        deepMinutes = deep / 60; remMinutes = rem / 60
        coreMinutes = core / 60; awakeMinutes = awake / 60
    }
}

@MainActor
final class HealthSnapshotHost: ObservableObject {
    enum State: Equatable {
        case loading, protected, loaded, failed
    }

    struct Snapshot {
        // Content can be recomputed under the same storage version when a
        // markerless night settles. In-flight trends must not publish over it.
        let analysisID = UUID()
        let records: [HealthRecord]
        let measurements: [HealthRecord]
        let displayVitals: [HealthRecord]
        let latestNightTemperature: HealthNightTemperatureTileReading?
        let visibleHistoryCount: Int
        let dashboard: HealthDashboardSummary
        let sleepNights: [HealthNightSummary]
        let sleepStatistics: [SleepNightDisplayStatistics]
        let version: HealthDashboardSnapshotVersion
        let presentationRevision: UUID
        let unreadableHeaderCount: Int
        let sleepFeaturesAuthorized: Bool
    }

    @Published private(set) var state = State.loading
    @Published private(set) var snapshot: Snapshot?
    @Published private(set) var privacyGeneration = UUID()
    @Published private(set) var isRefreshing = false
    // Not exposed to SwiftUI while inactive. Only reused under the same
    // protected-data/consent/presentation fence, never across a real lock.
    private var suspendedSnapshot: Snapshot?
    private var requestedSleepSessionID: String?

    private let sync = HealthPhoneSync.shared
    private var activated = false
    private var automaticPullRequested = false
    private var phase = ScenePhase.inactive
    private var protectedDataLocked = false
    private var authorization: UUID?
    private var appleVisibilityGeneration: UInt64?
    private var presentationRevision: UUID?
    private var stageCache = HealthV2NightCache()
    private var trendMonthCache = [HealthTrendPeriod: TrendMonthValues]()
    private var loadedAt: Date?
    private var loadedDay: Date?
    private var loadedZone: String?
    private var loadedAllowMarkerless = true
    private var snapshotGeneration = UUID()
    private var readTask: Task<Void, Never>?
    private var markerlessRecoveryTask: Task<Void, Never>?
    private var pendingRefresh = false
    private var pendingRetry = false

    var hasRetryableAnalysis: Bool {
        guard let snapshot else { return false }
        return snapshot.unreadableHeaderCount > 0 || snapshot.dashboard.hasRetryableV2Failure
    }

    var sleepPlaceholderState: State {
        if state == .loaded, (snapshot?.unreadableHeaderCount ?? 0) > 0 { return .failed }
        return state
    }

    var sleepEmptyKey: String {
        snapshot?.sleepFeaturesAuthorized == false ? "health.snapshot.sleep_disabled" : "health.snapshot.empty"
    }

    func requestSleepSelection(_ sessionID: String) {
        requestedSleepSessionID = sessionID
    }

    func takeRequestedSleepSelection() -> String? {
        defer { requestedSleepSessionID = nil }
        return requestedSleepSessionID
    }

    private var canRead: Bool {
        phase == .active && !protectedDataLocked && UIApplication.shared.isProtectedDataAvailable
    }

    /// Start only after the user first opens Health. The owner and its
    /// lifecycle observers then survive tab and navigation reconstruction.
    func activate(_ phase: ScenePhase) {
        guard !activated else { return }
        activated = true
        sceneChanged(phase)
    }

    /// SwiftUI may recreate the dashboard task on a tab revisit. Only one
    /// automatic watch pull is needed per active scene cycle; manual refresh
    /// and the bridge's normal background sync remain independent.
    func claimAutomaticPull() -> Bool {
        guard activated, canRead, !automaticPullRequested else { return false }
        automaticPullRequested = true
        return true
    }

    func sceneChanged(_ phase: ScenePhase) {
        if self.phase != phase {
            self.phase = phase
            if phase != .active {
                automaticPullRequested = false
                if protectedDataLocked || !UIApplication.shared.isProtectedDataAvailable {
                    invalidate(as: .protected, privacy: true)
                } else {
                    // Switching apps is not a consent change. Hide the UI,
                    // cancel work, keep the immutable in-memory snapshot.
                    if let snapshot { suspendedSnapshot = snapshot }
                    snapshotGeneration = UUID()
                    readTask?.cancel()
                    cancelMarkerlessRecoveryRefresh()
                    snapshot = nil
                    state = .protected
                    isRefreshing = false
                    pendingRefresh = true
                }
                return
            }
        }
        guard phase == .active else { return }
        checkAuthorization()
        if canRead, let cached = suspendedSnapshot {
            suspendedSnapshot = nil
            _ = sync.withCurrentDashboardPresentation(cached.version, revision: cached.presentationRevision) {
                // Never display yesterday's time-relative dashboard as fresh.
                guard loadedDay == Calendar.current.startOfDay(for: Date()),
                      loadedZone == Calendar.current.timeZone.identifier else { return }
                snapshot = cached
                state = .loaded
            }
        }
        requestRefresh()
    }

    func protectedDataWillBecomeUnavailable() {
        guard !protectedDataLocked else { return }
        protectedDataLocked = true
        invalidate(as: .protected, privacy: true)
    }

    func protectedDataDidBecomeAvailable() {
        protectedDataLocked = false
        requestRefresh(retry: true)
    }

    func willEnterForeground() {
        pendingRefresh = true
        // An ordinary foreground event must not force a full epoch rehydrate.
        pendingRetry = pendingRetry || hasRetryableAnalysis
    }

    func syncChanged() {
        checkAuthorization()
        requestRefresh()
    }

    func discardSnapshot() {
        invalidate(as: canRead ? .loading : .protected)
        requestRefresh()
    }

    /// Account scope is a privacy boundary, not an ordinary change in data.
    /// Discard loaded headers and cancel in-flight hydration before the new
    /// owner's snapshot is allowed to publish.
    func googleAccountChanged() {
        invalidate(as: canRead ? .loading : .protected, privacy: true)
        requestRefresh(retry: true)
    }

    func appleSourceVisibilityChanged() {
        appleVisibilityGeneration = sync.appleImportGeneration
        requestedSleepSessionID = nil
        invalidate(as: canRead ? .loading : .protected, privacy: true)
        requestRefresh(retry: true)
    }

    func requestRefresh(retry: Bool = false) {
        pendingRefresh = true
        pendingRetry = pendingRetry || retry
        startReadIfNeeded()
    }

    private func invalidate(as newState: State, privacy: Bool = false) {
        snapshotGeneration = UUID()
        if privacy {
            privacyGeneration = UUID()
            sync.discardDashboardHydrationCache()
        }
        readTask?.cancel()
        cancelMarkerlessRecoveryRefresh()
        snapshot = nil
        suspendedSnapshot = nil
        isRefreshing = false
        stageCache = HealthV2NightCache()
        trendMonthCache.removeAll()
        loadedAt = nil
        loadedDay = nil
        loadedZone = nil
        state = newState
        pendingRefresh = true
    }

    private func cancelMarkerlessRecoveryRefresh() {
        markerlessRecoveryTask?.cancel()
        markerlessRecoveryTask = nil
    }

    private func scheduleMarkerlessRecoveryRefresh(for loaded: Snapshot, loadedAt: Date, generation: UUID) {
        cancelMarkerlessRecoveryRefresh()
        guard sync.allowMarkerlessRecovery, let night = loaded.dashboard.latestNight,
              night.hasV2Capture, night.stageWindows.isEmpty,
              night.v2Diagnostics.isEmpty ||
                  night.v2Diagnostics.contains(where: { $0.reason == .missingMarker })
        else { return }
        let threshold = night.end.addingTimeInterval(Double(CoreMLSleepStageV2.settledGapMs) / 1000)
        guard loadedAt < threshold else { return }
        let version = loaded.version
        markerlessRecoveryTask = Task { [weak self] in
            let delay = max(0, threshold.timeIntervalSince(Date()))
            guard delay.isFinite, delay <= 601 else { return }
            let nanoseconds = UInt64((delay * 1_000_000_000).rounded(.up))
            try? await Task.sleep(nanoseconds: nanoseconds)
            guard let self, !Task.isCancelled, generation == self.snapshotGeneration,
                  self.canRead, self.state == .loaded, self.snapshot?.version == version,
                  self.loadedAt.map { $0 < threshold } == true,
                  self.sync.allowMarkerlessRecovery else { return }
            self.markerlessRecoveryTask = nil
            self.requestRefresh()
        }
    }

    private func checkAuthorization() {
        let current = sync.dashboardSnapshotVersion.authorization
        let apple = sync.appleImportGeneration
        let presentation = sync.dashboardPresentationRevision
        if authorization.map({ $0 != current }) == true || appleVisibilityGeneration.map({ $0 != apple }) == true ||
            presentationRevision.map({ $0 != presentation }) == true {
            requestedSleepSessionID = nil
            invalidate(as: canRead ? .loading : .protected, privacy: true)
        }
        authorization = current
        appleVisibilityGeneration = apple
        presentationRevision = presentation
    }

    private func startReadIfNeeded() {
        guard activated, pendingRefresh else { return }
        checkAuthorization()
        guard canRead else {
            if state != .protected { invalidate(as: .protected, privacy: true) }
            return
        }
        // A cancelled worker may still be unwinding a synchronous disk read.
        // Keep the slot occupied so a pending request cannot start a parallel read.
        guard readTask == nil else { return }
        // Keep an already published snapshot visible during an ordinary retry.
        // Privacy and deletion invalidations explicitly clear it first.
        if snapshot == nil {
            state = .loading
        }
        isRefreshing = true
        readTask = Task { [weak self] in
            guard let self else { return }
            let retry = self.pendingRetry
            self.pendingRetry = false
            self.pendingRefresh = false
            await self.loadSnapshot(retry: retry)
            if Task.isCancelled {
                self.pendingRetry = self.pendingRetry || retry
                self.pendingRefresh = true
            }
            self.readTask = nil
            self.isRefreshing = false
            self.startReadIfNeeded()
        }
    }

    struct TrendMonthValues: Sendable {
        let version: HealthDashboardSnapshotVersion
        let civilDay: Date
        let zone: String
        let recovery: Bool
        let energy: [HealthTrendObservation]
        let temperature: [HealthTrendObservation]
        let period: HealthTrendPeriod
    }

    func currentTrendMonth(now: Date, period: HealthTrendPeriod) -> TrendMonthValues? {
        guard let cache = trendMonthCache[period], canRead, state == .loaded,
              appleVisibilityGeneration == sync.appleImportGeneration,
              snapshot?.sleepFeaturesAuthorized == true, snapshot?.version == cache.version,
              sync.isCurrentDashboardSnapshot(cache.version, requiresSleepFeatures: true),
              cache.civilDay == Calendar.current.startOfDay(for: now),
              cache.zone == Calendar.current.timeZone.identifier,
              cache.recovery == sync.allowMarkerlessRecovery else { return nil }
        return cache
    }

    /// Only a visible extended Energy/temperature chart requests this bounded read.
    /// Never starts a watch read, sync, export, timer or background polling.
    @discardableResult func loadTrendMonth(now: Date, period: HealthTrendPeriod) async -> Bool {
        guard period == .month || period == .week else { return false }
        if currentTrendMonth(now: now, period: period) != nil { return true }
        guard !Task.isCancelled, canRead, state == .loaded, let visible = snapshot,
              visible.sleepFeaturesAuthorized, visible.unreadableHeaderCount == 0,
              sync.isCurrentDashboardSnapshot(visible.version, requiresSleepFeatures: true) else { return false }
        let version = visible.version, analysisID = visible.analysisID, generation = snapshotGeneration, apple = sync.appleImportGeneration
        let calendar = Calendar.current, recovery = sync.allowMarkerlessRecovery, previous = stageCache
        let worker = Task.detached(priority: .utility) {
            try Task.checkCancellation()
            let raw = try HealthPhoneSync.shared.dashboardSnapshotWithDiagnostics(now: now,
                allowMarkerlessRecovery: recovery, trendMonth: period == .month, trendWeekTemperature: period == .week, reuseHydratedEpochs: true)
            guard raw.version == version, raw.provenance.authorizedPeerPresent, raw.unreadableHeaderCount == 0,
                  HealthPhoneSync.shared.isCurrentDashboardSnapshot(version, requiresSleepFeatures: true)
            else { throw CancellationError() }
            try Task.checkCancellation()
            var cache = HealthV2NightCache()
            let dashboard = HealthAnalytics.dashboard(records: raw.analyticsRecords, now: now, calendar: calendar,
                allowMarkerlessRecovery: recovery, profile: raw.profile, scoreEligibleIDs: raw.scoreEligibleIDs,
                boundedObservationIDs: raw.provenance.boundedObservationIDs, hydration: raw.hydration, unreadableHeaderCount: raw.unreadableHeaderCount,
                trendMonth: period == .month, trendWeekTemperature: period == .week,
                v2Inference: .init(run: { validation in
                    guard !Task.isCancelled,
                          HealthPhoneSync.shared.isCurrentDashboardSnapshot(version, requiresSleepFeatures: true)
                    else { return .init(stages: [], diagnostics: []) }
                    return cache.infer(validation, reusing: previous, authorization: version.authorization,
                                       scoreEligibleIDs: raw.scoreEligibleIDs)
                }))
            try Task.checkCancellation()
            return TrendMonthValues(version: version, civilDay: calendar.startOfDay(for: now),
                zone: calendar.timeZone.identifier, recovery: recovery,
                energy: HealthTrendSeries.observations(records: [], nights: [], energy: dashboard.energyDays,
                    metric: .energy, now: now, calendar: calendar),
                temperature: HealthTrendSeries.observations(records: [], nights: dashboard.nights, energy: [],
                    metric: .temp, now: now, calendar: calendar), period: period)
        }
        do {
            let result = try await withTaskCancellationHandler { try await worker.value } onCancel: { worker.cancel() }
            guard !Task.isCancelled, canRead, state == .loaded, generation == snapshotGeneration,
                  snapshot?.version == version, snapshot?.analysisID == analysisID, apple == sync.appleImportGeneration, sync.allowMarkerlessRecovery == recovery,
                  calendar.timeZone.identifier == Calendar.current.timeZone.identifier,
                  calendar.isDate(now, inSameDayAs: Date()) else { return false }
            return sync.withCurrentDashboardSnapshot(version, requiresSleepFeatures: true) {
                trendMonthCache[period] = result; return true
            } ?? false
        } catch { return false }
    }

    private func loadSnapshot(retry: Bool) async {
        guard canRead, !Task.isCancelled else {
            cancelMarkerlessRecoveryRefresh()
            return
        }
        let version = sync.dashboardSnapshotVersion, apple = sync.appleImportGeneration
        guard version.authorization == authorization, apple == appleVisibilityGeneration else {
            cancelMarkerlessRecoveryRefresh()
            pendingRefresh = true
            pendingRetry = pendingRetry || retry
            return
        }
        let now = Date(), calendar = Calendar.current
        let day = calendar.startOfDay(for: now)
        let recovery = sync.allowMarkerlessRecovery
        let settledSinceLoad = snapshot?.dashboard.latestNight.map { night in
            guard recovery, night.hasV2Capture, night.stageWindows.isEmpty, let loadedAt else { return false }
            let threshold = night.end.addingTimeInterval(Double(CoreMLSleepStageV2.settledGapMs) / 1000)
            return loadedAt < threshold && now >= threshold
        } ?? false
        if let snapshot, snapshot.version == version,
           snapshot.presentationRevision == sync.dashboardPresentationRevision,
           loadedDay == day, loadedZone == calendar.timeZone.identifier,
           loadedAllowMarkerless == recovery, !settledSinceLoad, !(retry && hasRetryableAnalysis) {
            if let loadedAt { scheduleMarkerlessRecoveryRefresh(for: snapshot, loadedAt: loadedAt, generation: snapshotGeneration) }
            maybeAutoExportToAppleHealth(records: snapshot.measurements, version: version, forcePermissionCheck: retry)
            return
        }

        let generation = snapshotGeneration
        let previousCache = stageCache
        let worker = Task.detached(priority: .utility) {
            let mayRead = await MainActor.run { self.canRead && self.snapshotGeneration == generation }
            guard mayRead else { throw CancellationError() }
            try Task.checkCancellation()
            let snapshot = try HealthPhoneSync.shared.dashboardSnapshotWithDiagnostics(now: now, allowMarkerlessRecovery: recovery, reuseHydratedEpochs: !retry)
            try Task.checkCancellation()
            let headers = snapshot.summaries.sorted { $0.endMs > $1.endMs }
            let ordinary = headers.filter { !$0.isSleepFeature }
            let nightTemperature = HealthNightTemperatureTileReading.latestAuthorized(in: headers,
                scoreEligibleIDs: snapshot.scoreEligibleIDs,
                authorized: snapshot.provenance.authorizedPeerPresent,
                unreadableHeaders: snapshot.provenance.unreadableHeaderCount, now: now)
            let sleepHR = SleepHeartRateDisplay.records(headers: headers, hydrated: snapshot.analyticsRecords, existing: ordinary)
            let stressHRV = Self.derivedStressHrvRecords(from: ordinary)
            let vitals = (sleepHR.isEmpty && stressHRV.isEmpty)
                ? ordinary
                : (ordinary + sleepHR + stressHRV).sorted { $0.endMs > $1.endMs }
            let historyCount = HealthHistoryBuilder.visibleCount(from: headers, calendar: calendar)
            var nextCache = HealthV2NightCache()
            try Task.checkCancellation()
            let result = HealthAnalytics.dashboard(records: snapshot.analyticsRecords, now: now, calendar: calendar,
                                                   allowMarkerlessRecovery: recovery, profile: snapshot.profile,
                                                   scoreEligibleIDs: snapshot.scoreEligibleIDs,
                                                   boundedObservationIDs: snapshot.provenance.boundedObservationIDs, hydration: snapshot.hydration,
                                                   unreadableHeaderCount: snapshot.provenance.unreadableHeaderCount,
                                                   v2Inference: .init(run: { validation in
                guard !Task.isCancelled else { return .init(stages: [], diagnostics: []) }
                return nextCache.infer(validation, reusing: previousCache, authorization: snapshot.version.authorization,
                                       scoreEligibleIDs: snapshot.scoreEligibleIDs)
            }))
            try Task.checkCancellation()
            let nights = result.nights.isEmpty ? (result.latestNight.map { [$0] } ?? [])
                : result.nights.sorted { $0.end < $1.end }
            let sleepStatistics = nights.map { SleepNightDisplayStatistics(night: $0) }
            try Task.checkCancellation()
            return (Snapshot(records: headers, measurements: ordinary, displayVitals: vitals,
                             latestNightTemperature: nightTemperature,
                             visibleHistoryCount: historyCount, dashboard: result,
                             sleepNights: nights, sleepStatistics: sleepStatistics, version: snapshot.version,
                             presentationRevision: snapshot.presentationRevision,
                             unreadableHeaderCount: snapshot.provenance.unreadableHeaderCount,
                             sleepFeaturesAuthorized: snapshot.provenance.authorizedPeerPresent), nextCache)
        }
        do {
            let (loaded, cache) = try await withTaskCancellationHandler {
                try await worker.value
            } onCancel: {
                worker.cancel()
            }
            guard !Task.isCancelled, generation == snapshotGeneration, apple == sync.appleImportGeneration, canRead else {
                cancelMarkerlessRecoveryRefresh()
                return
            }
            // Native append-only receipts may advance content while inference runs.
            // Publish the coherent as-of snapshot for display, then refresh.
            // All export, widget and trend consumers keep the strict content fence.
            guard loaded.version.authorization == version.authorization,
                  loaded.presentationRevision == presentationRevision,
                  sync.withCurrentDashboardPresentation(loaded.version, revision: loaded.presentationRevision, {
                guard recovery == sync.allowMarkerlessRecovery else { return false }
                trendMonthCache.removeAll()
                snapshot = loaded
                stageCache = cache
                loadedAt = now
                loadedDay = day
                loadedZone = calendar.timeZone.identifier
                loadedAllowMarkerless = recovery
                state = .loaded
                return true
            }) == true else {
                cancelMarkerlessRecoveryRefresh()
                checkAuthorization()
                pendingRefresh = true
                pendingRetry = pendingRetry || retry
                return
            }
            scheduleMarkerlessRecoveryRefresh(for: loaded, loadedAt: now, generation: generation)
            if sync.isCurrentDashboardSnapshot(loaded.version) {
                HealthWidgetPublisher.shared.offerDashboard(loaded, now: now, calendar: calendar)
                maybeAutoExportToAppleHealth(records: loaded.measurements, version: loaded.version, forcePermissionCheck: retry)
            } else {
                pendingRefresh = true
            }
        } catch is CancellationError {
            cancelMarkerlessRecoveryRefresh()
            pendingRefresh = true
            pendingRetry = pendingRetry || retry
        } catch {
            cancelMarkerlessRecoveryRefresh()
            guard !Task.isCancelled, generation == snapshotGeneration, canRead else { return }
            guard version == sync.dashboardSnapshotVersion, recovery == sync.allowMarkerlessRecovery else {
                checkAuthorization()
                pendingRefresh = true
                pendingRetry = pendingRetry || retry
                return
            }
            if let visible = snapshot,
               sync.withCurrentDashboardPresentation(visible.version, revision: visible.presentationRevision, { true }) == true {
                state = .loaded
            } else {
                snapshot = nil
                stageCache = HealthV2NightCache()
                trendMonthCache.removeAll()
                state = .failed
            }
        }
    }

    /// Display-only HRV records derived from Stress checks that already measured RMSSD/SDNN.
    /// Never persisted, deleted, or exported to Apple Health.
    nonisolated private static func derivedStressHrvRecords(from existing: [HealthRecord]) -> [HealthRecord] {
        let realHrvTimes = existing.filter { $0.kind == "hrv" && $0.source != "googleHealth" }.map(\.endMs)
        let toleranceMs: Int64 = 30_000
        var derived: [HealthRecord] = []
        for row in existing where row.kind == "stress" {
            let rmssd = row.values["rmssdMs"].flatMap { $0.isFinite && $0 > 0 ? $0 : nil }
            let sdnn = row.values["sdnnMs"].flatMap { $0.isFinite && $0 > 0 ? $0 : nil }
            guard rmssd != nil || sdnn != nil else { continue }
            if realHrvTimes.contains(where: { abs($0 - row.endMs) <= toleranceMs }) { continue }
            var values: [String: Double] = [:]
            if let rmssd { values["rmssdMs"] = rmssd }
            if let sdnn { values["sdnnMs"] = sdnn }
            derived.append(HealthRecord(
                id: "stress-hrv-\(row.id)",
                kind: "hrv",
                startMs: row.startMs,
                endMs: row.endMs,
                values: values,
                source: "stress",
                quality: "measured"
            ))
        }
        return derived
    }

    private func maybeAutoExportToAppleHealth(records: [HealthRecord], version: HealthDashboardSnapshotVersion,
                                             forcePermissionCheck: Bool = false) {
        guard UserDefaults.standard.bool(forKey: HealthAppleSyncPrefs.autoExportKey), sync.isEnabled,
              !records.isEmpty, let key = sync.beginAutoExport(version, forcePermissionCheck: forcePermissionCheck) else { return }
        Task {
            defer { sync.finishAutoExport(key, version: version) }
            let stillRequested: @Sendable () -> Bool = {
                UserDefaults.standard.bool(forKey: HealthAppleSyncPrefs.autoExportKey) &&
                    HealthPhoneSync.shared.autoExportKey(for: version) == key
            }
            do {
                let health = HealthKitManager()
                let plan = try await health.automaticAuthorizationPlan(records: records, snapshotVersion: version,
                                                                       isStillRequested: stillRequested)
                guard stillRequested(), let pending = sync.pendingAutoExportIDs(key, version: version,
                        authorizedIDs: plan.authorizedIDs) else { throw HealthKitManager.Failure.staleSnapshot }
                if pending.isEmpty, plan.waitingTypeCount == 0 { return }
                let result: HealthExportReport
                if pending.isEmpty {
                    result = .init(submitted: 0, skipped: 0)
                } else {
                    result = try await health.export(records: records, snapshotVersion: version, requiresWatchSync: true,
                        isStillRequested: stillRequested, onlyIDs: pending, onSaved: { ids in
                            HealthPhoneSync.shared.acknowledgeAutoExport(key, version: version, ids: ids)
                        })
                }
                // Publish neither old status nor a completed dedup key if a
                // read, reconnect, owner or consent change invalidated the export.
                _ = sync.withCurrentDashboardSnapshot(version, requiresWatchSync: true) {
                    guard stillRequested() else { return }
                    if result.submitted > 0 {
                        UserDefaults.standard.set(Date(), forKey: HealthAppleSyncPrefs.lastExportKey)
                    }
                    let summary = result.submitted > 0
                        ? LoxisL10n.tr("health.feature.auto_sync_samples", "\(result.submitted)", "\(result.skipped)")
                        : LoxisL10n.tr("health.feature.auto_sync_status", result.statusSummary)
                    let waiting = plan.waitingTypeCount > 0
                        ? " · " + LoxisL10n.tr("health.feature.health_permission_waiting", "\(plan.waitingTypeCount)")
                        : ""
                    UserDefaults.standard.set(summary + waiting, forKey: HealthAppleSyncPrefs.lastExportStatusKey)
                }
            } catch HealthKitManager.Failure.staleSnapshot {
                // A later valid snapshot can retry.
            } catch HealthKitManager.Failure.unavailable {
                _ = sync.withCurrentDashboardSnapshot(version, requiresWatchSync: true) {
                    guard stillRequested() else { return }
                    UserDefaults.standard.set(
                        LoxisL10n.tr("health.feature.export_unavailable"),
                        forKey: HealthAppleSyncPrefs.lastExportStatusKey)
                }
            } catch {
                _ = sync.withCurrentDashboardSnapshot(version, requiresWatchSync: true) {
                    guard stillRequested() else { return }
                    UserDefaults.standard.set(
                        LoxisL10n.tr("health.feature.auto_sync_failed", error.localizedDescription),
                        forKey: HealthAppleSyncPrefs.lastExportStatusKey)
                }
            }
        }
    }
}

@MainActor
private struct HealthSnapshotLifecycle: ViewModifier {
    @Environment(\.scenePhase) private var phase
    let host: HealthSnapshotHost

    func body(content: Content) -> some View {
        let center = NotificationCenter.default
        content
            .onAppear { host.sceneChanged(phase) }
            .onChange(of: phase) { host.sceneChanged($0) }
            .onReceive(center.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
                host.protectedDataWillBecomeUnavailable()
            }
            .onReceive(center.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
                host.protectedDataDidBecomeAvailable()
            }
            .onReceive(center.publisher(for: UIApplication.willEnterForegroundNotification)) { _ in
                host.willEnterForeground()
            }
            .onReceive(center.publisher(for: HealthPhoneSync.googleAccountVisibilityDidChange)) { _ in
                host.googleAccountChanged()
            }
            .onReceive(center.publisher(for: HealthPhoneSync.appleImportVisibilityDidChange, object: HealthPhoneSync.shared)) { _ in
                host.appleSourceVisibilityChanged()
            }
            .onReceive(center.publisher(for: HealthPhoneSync.didChange)) { _ in
                host.syncChanged()
            }
    }
}

extension View {
    @MainActor
    func healthSnapshotLifecycle(_ host: HealthSnapshotHost) -> some View {
        modifier(HealthSnapshotLifecycle(host: host))
    }
}

@MainActor
struct HealthSnapshotPlaceholder: View {
    let state: HealthSnapshotHost.State
    var emptyKey = "health.snapshot.empty"
    let retry: () -> Void

    var body: some View {
        Group {
            switch state {
            case .loading:
                ProgressView(LoxisL10n.tr("health.snapshot.loading"))
            case .protected:
                Label(LoxisL10n.tr("health.snapshot.protected"), systemImage: "lock.fill")
            case .loaded:
                Text(LoxisL10n.tr(emptyKey))
            case .failed:
                VStack(spacing: 12) {
                    Label(LoxisL10n.tr("health.snapshot.failure"), systemImage: "exclamationmark.circle")
                    Button(LoxisL10n.tr("health.snapshot.retry"), action: retry)
                        .buttonStyle(.bordered)
                        .frame(minHeight: 44)
                }
            }
        }
        .font(.subheadline)
        .foregroundStyle(.secondary)
        .multilineTextAlignment(.center)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .padding(20)
    }
}
