import Foundation
import Combine

struct ContactSyncDeferredForCall: Error {}

@MainActor
public final class ContactSyncCoordinator: ObservableObject {
    @Published public private(set) var authorizationStatus: ContactAuthorizationStatus
    @Published public var autoSyncEnabled: Bool {
        didSet {
            defaults.set(autoSyncEnabled, forKey: Self.autoSyncKey)
            if autoSyncEnabled {
                if !oldValue { observeContactChanges() }
                scheduleAutoSync()
            } else {
                if oldValue { reader.stopObservingChanges() }
                autoSyncPending = false
            }
        }
    }
    @Published public private(set) var isSyncing = false
    @Published public private(set) var lastOutcome: WatchSyncOutcome?
    @Published public private(set) var totalTrackedCount = 0
    @Published public private(set) var lastUpsertsCount = 0
    @Published public private(set) var lastDeletionsCount = 0
    @Published public private(set) var lastSyncDate: Date?
    @Published public private(set) var lastStatusText = ""
    @Published public private(set) var hasActiveCall = false

    private static let autoSyncKey = "gw7_contacts_auto_sync"
    private let reader: any ContactReading
    private let store: ContactSyncStateStore
    private let deviceId: String
    private let defaults: UserDefaults
    private let isCallActive: () -> Bool
    private let upload: (Data, String, Bool) async throws -> ContactDeltaAck
    private let onLog: (String) -> Void
    private var autoSyncPending = false

    public init(reader: any ContactReading, store: ContactSyncStateStore, deviceId: String,
                defaults: UserDefaults = .standard, isCallActive: @escaping () -> Bool = { false },
                upload: @escaping (Data, String, Bool) async throws -> ContactDeltaAck,
                onLog: @escaping (String) -> Void = { _ in }) {
        self.reader = reader
        self.store = store
        self.deviceId = deviceId
        self.defaults = defaults
        self.isCallActive = isCallActive
        self.upload = upload
        self.onLog = onLog
        authorizationStatus = reader.authorizationStatus
        autoSyncEnabled = defaults.bool(forKey: Self.autoSyncKey)
        totalTrackedCount = (try? store.load().filter { $0.deviceId == deviceId && !$0.removeFlag }.count) ?? 0
        hasActiveCall = isCallActive()
        if autoSyncEnabled {
            observeContactChanges()
            if authorizationStatus == .authorized { scheduleAutoSync() }
        }
    }

    public func refreshAuthorization() { authorizationStatus = reader.authorizationStatus }

    public func requestAccess() async {
        do { try await reader.requestAccess() }
        catch {
            lastStatusText = LoxisL10n.tr("contacts.sync.access_failed")
            onLog("Contacts authorization error")
        }
        refreshAuthorization()
        if authorizationStatus == .authorized { scheduleAutoSync() }
    }

    public func updateCallState(_ active: Bool) {
        hasActiveCall = active
        if !active { onCallEnded() }
    }

    public func onCallEnded() {
        if autoSyncPending { scheduleAutoSync() }
    }

    private func observeContactChanges() {
        reader.observeChanges { [weak self] in self?.scheduleAutoSync() }
    }

    private func scheduleAutoSync() {
        guard autoSyncEnabled else { return }
        autoSyncPending = true
        Task { [weak self] in await self?.syncNow(manual: false) }
    }

    public func syncNow(manual: Bool) async {
        guard !isSyncing, manual || autoSyncEnabled else { return }
        refreshAuthorization()
        guard authorizationStatus == .authorized else {
            autoSyncPending = false
            return
        }
        if !manual, isCallActive() {
            autoSyncPending = true
            lastStatusText = LoxisL10n.tr("contacts.sync.after_call")
            lastOutcome = .paused
            onLog("Contacts sync deferred for call")
            return
        }

        autoSyncPending = false
        lastOutcome = nil
        isSyncing = true
        defer {
            isSyncing = false
            if autoSyncPending, !isCallActive() { scheduleAutoSync() }
        }
        lastUpsertsCount = 0
        lastDeletionsCount = 0
        lastStatusText = LoxisL10n.tr("contacts.sync.syncing")
        var records: [ContactSyncStateRecord] = []
        var inFlight: ContactSyncBatch?
        do {
            records = try store.load()
            let contacts = try await reader.readContacts()
            refreshAuthorization()
            guard authorizationStatus == .authorized else {
                lastStatusText = LoxisL10n.tr("contacts.sync.full_access_needed")
                lastOutcome = .paused
                return
            }
            let delta = ComputeContactDelta.prepare(contacts: contacts, deviceId: deviceId,
                                                    records: &records, nowMs: Self.nowMs)
            totalTrackedCount = records.filter { $0.deviceId == deviceId && !$0.removeFlag }.count
            if delta.upserts.isEmpty, delta.deletions.isEmpty {
                lastStatusText = LoxisL10n.tr("contacts.sync.unchanged")
                lastOutcome = .unchanged
                onLog("Contacts delta upserts=0 deletions=0")
                return
            }
            try store.save(records)
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
            for batch in try Self.transportBatches(delta, encoder: encoder) {
                if !manual, isCallActive() { throw ContactSyncDeferredForCall() }
                inFlight = batch
                let data = try encoder.encode(batch)
                let prefix = String(batch.batchId.prefix(8))
                onLog("Contacts batch=\(prefix) pending upserts=\(batch.upserts.count) deletions=\(batch.deletions.count)")
                let ack = try await upload(data, batch.batchId, manual)
                guard ack.status == "ok", ack.batchId == batch.batchId,
                      ack.verifiedSha256 == WiFiDropCrypto.sha256Hex(of: data),
                      ack.appliedUpserts == batch.upserts.count, ack.appliedDeletions == batch.deletions.count else {
                    throw WatchFSError.invalidResponse
                }
                var acknowledged = records
                ComputeContactDelta.markBatchAcked(batch, records: &acknowledged, nowMs: Self.nowMs)
                try store.save(acknowledged)
                records = acknowledged
                inFlight = nil
                lastUpsertsCount += ack.appliedUpserts
                lastDeletionsCount += ack.appliedDeletions
                lastSyncDate = Date()
                onLog("Contacts batch=\(prefix) sha256=verified status=ok upserts=\(ack.appliedUpserts) deletions=\(ack.appliedDeletions)")
            }
            lastStatusText = LoxisL10n.tr("contacts.sync.synced")
            lastOutcome = .changed(updated: lastUpsertsCount, deleted: lastDeletionsCount)
        } catch is ContactSyncDeferredForCall {
            autoSyncPending = true
            lastStatusText = LoxisL10n.tr("contacts.sync.after_call")
            lastOutcome = .paused
            onLog("Contacts sync deferred for call")
        } catch {
            if !manual, isCallActive() {
                autoSyncPending = true
                lastStatusText = LoxisL10n.tr("contacts.sync.after_call")
                lastOutcome = .paused
                onLog("Contacts sync deferred for call")
                return
            }
            if let batch = inFlight {
                ComputeContactDelta.markBatchFailed(batch, records: &records, nowMs: Self.nowMs)
                do { try store.save(records) }
                catch { onLog("Contacts state storage error") }
            }
            lastStatusText = LoxisL10n.tr("contacts.sync.failed")
            lastOutcome = .failed
            let prefix = inFlight.map { " batch=\($0.batchId.prefix(8))" } ?? ""
            onLog("Contacts sync error\(prefix)")
        }
    }

    private static var nowMs: Int64 { Int64(Date().timeIntervalSince1970 * 1_000) }

    private static func transportBatches(_ delta: ContactSyncBatch, encoder: JSONEncoder) throws -> [ContactSyncBatch] {
        // Keep room for the envelope and commas under the server's 16 MiB limit.
        let budget = 15 * 1024 * 1024
        var batches: [ContactSyncBatch] = []
        var upserts: [SyncedContact] = []
        var deletions: [String] = []
        var bytes = 0
        func flush() {
            guard !upserts.isEmpty || !deletions.isEmpty else { return }
            batches.append(ContactSyncBatch(batchId: batches.isEmpty ? delta.batchId : UUID().uuidString.lowercased(),
                deviceId: delta.deviceId, generatedAtMs: delta.generatedAtMs, upserts: upserts, deletions: deletions))
            upserts = []
            deletions = []
            bytes = 0
        }
        for contact in delta.upserts {
            let size = try encoder.encode(contact).count + 1
            if bytes + size > budget { flush() }
            upserts.append(contact)
            bytes += size
        }
        for id in delta.deletions {
            let size = try encoder.encode(id).count + 1
            if bytes + size > budget { flush() }
            deletions.append(id)
            bytes += size
        }
        flush()
        return batches
    }
}
