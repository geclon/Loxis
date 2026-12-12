import Combine
import Foundation

@MainActor
public final class ReminderSyncCoordinator: ObservableObject {
    @Published public private(set) var authorizationStatus: ReminderAuthorization
    @Published public private(set) var isSyncing = false
    @Published public private(set) var lastOutcome: WatchSyncOutcome?
    @Published public private(set) var total = 0
    @Published public private(set) var upserts = 0
    @Published public private(set) var deletions = 0
    @Published public private(set) var status = ""
    @Published public var autoSyncEnabled: Bool {
        didSet {
            defaults.set(autoSyncEnabled, forKey: Self.autoKey)
            if autoSyncEnabled {
                if !oldValue { observeReminderChanges() }
                scheduleAutoSync()
            } else {
                if oldValue { reader.stopObservingChanges() }
                debounce?.cancel()
                debounce = nil
                autoSyncDue = false
            }
        }
    }

    private static let autoKey = "gw7_reminders_auto_sync"
    private let reader: any ReminderReading
    private let store: ReminderSyncStateStore
    private let deviceId: String
    private let defaults: UserDefaults
    private let upload: (Data, String, Bool) async throws -> ReminderDeltaAck
    private let onLog: (String) -> Void
    private var debounce: Task<Void, Never>?
    private var autoSyncDue = false

    public init(reader: any ReminderReading, store: ReminderSyncStateStore, deviceId: String,
                defaults: UserDefaults = .standard,
                upload: @escaping (Data, String, Bool) async throws -> ReminderDeltaAck,
                onLog: @escaping (String) -> Void = { _ in }) {
        self.reader = reader
        self.store = store
        self.deviceId = deviceId
        self.defaults = defaults
        self.upload = upload
        self.onLog = onLog
        authorizationStatus = reader.authorizationStatus
        autoSyncEnabled = defaults.bool(forKey: Self.autoKey)
        total = (try? store.load().records.values.filter { !$0.removeFlag }.count) ?? 0
        if autoSyncEnabled {
            observeReminderChanges()
            scheduleAutoSync()
        }
    }

    private func observeReminderChanges() {
        reader.observeChanges { [weak self] in self?.scheduleAutoSync() }
    }

    public func refreshAuthorization() {
        let previous = authorizationStatus
        authorizationStatus = reader.authorizationStatus
        if previous != authorizationStatus { scheduleAutoSync() }
    }

    public func becameActive() {
        refreshAuthorization()
        scheduleAutoSync()
    }

    public func requestAccess() async {
        do { try await reader.requestAccess() }
        catch {
            status = LoxisL10n.tr("reminders.sync.access_failed")
            onLog("Reminders authorization failed")
        }
        refreshAuthorization()
    }

    private func scheduleAutoSync() {
        debounce?.cancel()
        autoSyncDue = false
        guard autoSyncEnabled, reader.authorizationStatus == .authorized else { return }
        debounce = Task { [weak self] in
            do { try await Task.sleep(nanoseconds: 2_500_000_000) }
            catch { return }
            guard let self else { return }
            self.debounce = nil
            if self.isSyncing { self.autoSyncDue = true }
            else { await self.syncNow(manual: false) }
        }
    }

    public func syncNow(manual: Bool) async {
        guard !isSyncing, manual || autoSyncEnabled else { return }
        authorizationStatus = reader.authorizationStatus
        guard authorizationStatus == .authorized else { return }
        debounce?.cancel()
        debounce = nil
        autoSyncDue = false
        lastOutcome = nil
        isSyncing = true
        defer {
            isSyncing = false
            if autoSyncDue {
                autoSyncDue = false
                Task { [weak self] in await self?.syncNow(manual: false) }
            }
        }
        upserts = 0
        deletions = 0
        status = LoxisL10n.tr("reminders.sync.syncing")
        do {
            var state = try store.load()
            let reminders = try await reader.readReminders()
            refreshAuthorization()
            guard authorizationStatus == .authorized else {
                status = LoxisL10n.tr("reminders.sync.access_needed")
                lastOutcome = .paused
                return
            }
            total = reminders.count
            if state.pending != nil, manual || autoSyncEnabled {
                state = try await sendPending(state, manual: manual)
            }
            guard state.pending == nil else {
                status = LoxisL10n.tr("reminders.sync.paused")
                lastOutcome = .paused
                return
            }
            let batches = try ComputeReminderDelta.batches(for: reminders, previous: state, deviceId: deviceId)
            for batch in batches {
                guard reader.authorizationStatus == .authorized, manual || autoSyncEnabled else {
                    status = LoxisL10n.tr("reminders.sync.paused")
                    lastOutcome = .paused
                    return
                }
                state.stage(batch)
                try store.save(state)
                state = try await sendPending(state, manual: manual)
            }
            status = upserts == 0 && deletions == 0
                ? LoxisL10n.tr("reminders.sync.unchanged")
                : LoxisL10n.tr("reminders.sync.synced")
            lastOutcome = upserts == 0 && deletions == 0 ? .unchanged : .changed(updated: upserts, deleted: deletions)
            onLog("Reminders synced upserts=\(upserts) deletions=\(deletions)")
        } catch {
            status = LoxisL10n.tr("reminders.sync.failed")
            lastOutcome = .failed
            onLog("Reminders sync failed")
        }
    }

    private func sendPending(_ state: ReminderSyncState, manual: Bool) async throws -> ReminderSyncState {
        guard let batch = state.pending else { return state }
        let data = try ComputeReminderDelta.encoder().encode(batch)
        let ack = try await upload(data, batch.batchId, manual)
        var next = state
        try next.acknowledge(ack, sha256: WiFiDropCrypto.sha256Hex(of: data))
        try store.save(next)
        upserts += ack.appliedUpserts
        deletions += ack.appliedDeletions
        return next
    }
}
