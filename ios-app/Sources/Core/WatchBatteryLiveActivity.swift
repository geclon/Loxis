#if os(iOS)
import ActivityKit
import OSLog
import UIKit

@available(iOS 16.2, *)
@MainActor
final class WatchBatteryLiveActivity {
    static let shared = WatchBatteryLiveActivity()
    static let enabledKey = "watchBatteryLiveActivityEnabled"

    private typealias BatteryActivity = Activity<WatchBatteryActivityAttributes>
    private typealias ContentState = WatchBatteryActivityAttributes.ContentState

    private static let activityIDKey = "watchBatteryLiveActivityID"
    private static let startedAtKey = "watchBatteryLiveActivityStartedAt"
    private static let retryInterval: TimeInterval = 60
    private static let maximumDuration: TimeInterval = 8 * 60 * 60
    private static let unavailable = ContentState(
        level: nil, isCharging: false, chargingStatus: nil, externalPower: nil
    )

    private let log = Logger(subsystem: "com.loxis.app", category: "watch-battery-activity")
    private let defaults = UserDefaults.standard
    private var latest: WatchBatteryBridge.Snapshot?
    private var tracked: BatteryActivity?
    private var stateTask: Task<Void, Never>?
    private var lastAttempt: Date?
    private var needsSync = false
    private var syncTask: Task<Void, Never>?

    private init() {}

    func sync(_ snapshot: WatchBatteryBridge.Snapshot?, allowStart: Bool = false) {
        latest = snapshot
        // Foregrounding and the settings switch can retry immediately. Regular
        // battery frames must not keep requesting an activity if iOS refuses it.
        if allowStart { lastAttempt = nil }
        scheduleSync()
    }

    private func scheduleSync() {
        needsSync = true
        guard syncTask == nil else { return }

        // Serialize updates and dismissal so a later preference change always wins.
        syncTask = Task {
            while needsSync {
                needsSync = false
                await reconcile()
            }
            syncTask = nil
        }
    }

    private func reconcile() async {
        let activities = BatteryActivity.activities
        guard defaults.bool(forKey: Self.enabledKey),
              ActivityAuthorizationInfo().areActivitiesEnabled else {
            forgetActivity()
            lastAttempt = nil
            for activity in activities { await activity.end(nil, dismissalPolicy: .immediate) }
            return
        }

        let expectedID = defaults.string(forKey: Self.activityIDKey)
        let current = tracked ?? activities.first { $0.id == expectedID }
        if let current, !isOngoing(current) {
            let startedAt = defaults.object(forKey: Self.startedAtKey) as? Date
            let expired = current.activityState == .ended &&
                (startedAt.map { Date().timeIntervalSince($0) >= Self.maximumDuration } ?? false)
            if expired {
                forgetActivity()
                lastAttempt = nil
            } else if current.activityState == .ended || current.activityState == .dismissed {
                // ActivityKit does not identify who removed it. Don't recreate
                // an early/dismissed session until the user opts in again.
                pauseAfterRemoval()
                return
            } else {
                return
            }
        } else if current == nil, expectedID != nil {
            // After process loss, disappearance without state cannot distinguish
            // expiry from a swipe on the Lock Screen. Preserve the user's choice.
            if UIApplication.shared.applicationState == .active { pauseAfterRemoval() }
            return
        }

        if let activity = current.flatMap({ isOngoing($0) ? $0 : nil })
            ?? activities.first(where: isOngoing) {
            track(activity)
            for extra in activities where extra.id != activity.id && isOngoing(extra) {
                await extra.end(nil, dismissalPolicy: .immediate)
            }
            let content = batteryContent(at: Date())
            if activity.content.state != content.state || activity.content.staleDate != content.staleDate {
                await activity.update(content)
            }
            return
        }

        // Existing BLE callbacks are allowed to update/end an activity, but
        // ActivityKit permits this local request only while the app is active.
        let now = Date()
        let content = batteryContent(at: now)
        guard UIApplication.shared.applicationState == .active, content.state.level != nil,
              lastAttempt.map({ now.timeIntervalSince($0) >= Self.retryInterval }) ?? true else { return }
        lastAttempt = now
        do {
            let activity = try BatteryActivity.request(attributes: .init(), content: content, pushType: nil)
            track(activity, startedAt: now)
        } catch {
            log.error("Could not start watch battery Live Activity: \(String(describing: error), privacy: .public)")
        }
    }

    private func batteryContent(at now: Date) -> ActivityContent<ContentState> {
        guard let latest, latest.receivedAt <= now else {
            return ActivityContent(state: Self.unavailable, staleDate: nil)
        }
        // The watch sends on change, not periodically. The bridge invalidates
        // the snapshot on disconnect. Bound even a suspended app's last reading
        // to one activity lifespan, so the Lock Screen cannot keep showing it indefinitely.
        let expiration = latest.receivedAt.addingTimeInterval(Self.maximumDuration)
        guard expiration > now else {
            return ActivityContent(state: Self.unavailable, staleDate: nil)
        }
        let battery = latest.battery
        return ActivityContent(state: ContentState(
            level: battery.level, isCharging: battery.charging == 1,
            chargingStatus: battery.charging, externalPower: battery.externalPower
        ), staleDate: expiration)
    }

    private func isOngoing(_ activity: BatteryActivity) -> Bool {
        activity.activityState == .active || activity.activityState == .stale
    }

    private func track(_ activity: BatteryActivity, startedAt: Date? = nil) {
        guard tracked?.id != activity.id else { return }
        stateTask?.cancel()
        if defaults.string(forKey: Self.activityIDKey) != activity.id || startedAt != nil {
            defaults.set(activity.id, forKey: Self.activityIDKey)
            if let startedAt {
                defaults.set(startedAt, forKey: Self.startedAtKey)
            } else {
                defaults.removeObject(forKey: Self.startedAtKey)
            }
        }
        tracked = activity
        stateTask = Task { [weak self] in
            for await state in activity.activityStateUpdates {
                guard !Task.isCancelled, let self, self.tracked?.id == activity.id else { return }
                if state == .ended || state == .dismissed {
                    self.scheduleSync()
                    return
                }
            }
        }
    }

    private func forgetActivity() {
        stateTask?.cancel()
        stateTask = nil
        tracked = nil
        defaults.removeObject(forKey: Self.activityIDKey)
        defaults.removeObject(forKey: Self.startedAtKey)
    }

    private func pauseAfterRemoval() {
        forgetActivity()
        lastAttempt = nil
        defaults.set(false, forKey: Self.enabledKey)
        scheduleSync()
    }
}
#endif
