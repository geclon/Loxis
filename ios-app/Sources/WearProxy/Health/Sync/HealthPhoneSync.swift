import Foundation
#if canImport(Darwin)
import Darwin
#elseif canImport(Glibc)
import Glibc
#endif

/// Disk-queue confined. A delete marker is made durable *before* removing its record.
final class HealthInbox {
    let dir: URL
    private let consentDirectory: URL
    private let fm = FileManager.default
    private let beforePublish: (() -> Void)?
    private var usage: (count: Int, bytes: Int)?
    private var summaryCache: [String: HealthRecord]?
    private var deletedCache: Set<String>?
    private var dirSyncPending = false
    private var commitsSinceDirSync = 0
    private static let deferredDirSyncBatch = 32
    private static let limit = 32_768

    init(_ dir: URL, consentDirectory: URL? = nil, beforePublish: (() -> Void)? = nil) {
        self.dir = dir
        self.consentDirectory = consentDirectory ?? dir.appendingPathComponent("consent", isDirectory: true)
        self.beforePublish = beforePublish
    }

    private var tombstones: URL { consentDirectory.appendingPathComponent("deleted-ids.json") }
    private func file(_ id: String) -> URL { dir.appendingPathComponent(id).appendingPathExtension("json") }
    private func prepare(_ directory: URL) throws {
        #if os(iOS)
        try fm.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.protectionKey: FileProtectionType.complete])
        var url = directory, rv = URLResourceValues()
        rv.isExcludedFromBackup = true
        try url.setResourceValues(rv)
        #else
        try fm.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        #endif
    }
    private func durableWrite(_ data: Data, to url: URL, sync: Bool = true) throws {
        #if os(iOS)
        try data.write(to: url, options: [.atomic, .completeFileProtection])
        #else
        try data.write(to: url, options: .atomic)
        #endif
        if sync { try syncFile(url) }
    }
    private func syncFile(_ url: URL) throws {
        let handle = try FileHandle(forUpdating: url)
        defer { try? handle.close() }
        try handle.synchronize()
    }
    private func syncDirectory(_ url: URL) throws {
        #if canImport(Darwin) || canImport(Glibc)
        let fd = open(url.path, O_RDONLY)
        guard fd >= 0 else { throw CocoaError(.fileWriteUnknown) }
        defer { _ = close(fd) }
        guard fsync(fd) == 0 else { throw CocoaError(.fileWriteUnknown) }
        #endif
    }
    private func deletedIDs() throws -> Set<String> {
        if let deletedCache { return deletedCache }
        let result: Set<String>
        do {
            let bytes = try Data(contentsOf: tombstones)
            guard bytes.count <= Self.limit * 40 + 2 else { throw HealthWire.Error.invalid }
            let ids = try JSONDecoder().decode([String].self, from: bytes)
            guard ids.count <= Self.limit, ids.allSatisfy(HealthWire.uuid) else { throw HealthWire.Error.invalid }
            result = Set(ids)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
            result = []
        }
        deletedCache = result
        return result
    }
    private func recordFiles() throws -> [URL] {
        guard fm.fileExists(atPath: dir.path) else { return [] }
        return try fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.fileSizeKey])
            .filter { $0.pathExtension == "json" && HealthWire.uuid($0.deletingPathExtension().lastPathComponent) }
    }
    // Read only the index fields into persistent UI summaries. A cold cache may
    // need to scan protected JSON files, but does not decode/retain ECG, PPG or
    // beat buffers on that path.
    private struct Header: Decodable {
        let id, kind, source, quality: String
        let startMs, endMs: Int64
        let values: [String:Double]
        var record: HealthRecord {
            .init(id:id,kind:kind,startMs:startMs,endMs:endMs,values:values,source:source,quality:quality)
        }
    }
    func record(_ id: String, headerOnly:Bool = false) throws -> HealthRecord? {
        guard HealthWire.uuid(id) else { throw HealthWire.Error.invalid }
        guard !(try deletedIDs()).contains(id) else { return nil }
        do {
            let handle = try FileHandle(forReadingFrom:file(id))
            defer { try? handle.close() }
            guard let data = try handle.read(upToCount: HealthWire.maxBytes + 1), (1...HealthWire.maxBytes).contains(data.count) else {
                throw HealthWire.Error.invalid
            }
            let decoder = JSONDecoder()
            let row = headerOnly ? try decoder.decode(Header.self,from:data).record : try decoder.decode(HealthRecord.self,from:data)
            // Unshipped experimental V2 records may have a different provenance
            // or shape. Quarantine them without hiding unrelated legacy records.
            do { try row.validate() } catch { if row.isSleepFeature { return nil }; throw error }
            guard row.id == id else { throw HealthWire.Error.invalid }
            return row
        }
        catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile { return nil }
    }
    func summaries() throws -> [HealthRecord] {
        if summaryCache == nil {
            var result = [String: HealthRecord]()
            for url in try recordFiles() {
                if let r = try record(url.deletingPathExtension().lastPathComponent,headerOnly:true) { result[r.id] = r }
            }
            summaryCache = result
        }
        return summaryCache!.values.sorted { ($0.startMs, $0.id) > ($1.startMs, $1.id) }
    }
    // Reopen only complete contiguous nights for the model. Headers for an
    // incomplete night still prevent misleading legacy stage fallback. Never
    // load ECG / PPG payloads for this computation or put raw beats in UI state.
    func dashboardRecords(_ rows: [HealthRecord], nowMs: Int64? = nil, stillAllowed: () -> Bool) throws -> [HealthRecord] {
        let resolved = CoreMLSleepStageV2.resolvedMarkers(records: rows, markers: rows.filter { $0.kind == "sleepSession" }, nowMs: nowMs)
        let markers = Dictionary(grouping: resolved, by: { $0.startMs })
        let groups = Dictionary(grouping: rows.filter { $0.kind == "sleepEpoch" }, by: { $0.values["sessionMs"] })
        var full = [String:HealthRecord]()
        for (start, entries) in markers {
            guard stillAllowed() else { return rows.filter { !$0.isSleepFeature } }
            guard entries.count == 1, let marker = entries.first, let group = groups[Double(start)],
                  marker.values["epochs"] == Double(group.count), (1...1440).contains(group.count) else { continue }
            let ordered = group.sorted { $0.startMs < $1.startMs }
            guard ordered.enumerated().allSatisfy({ $0.element.startMs == start + Int64($0.offset) * 30_000 }) else { continue }
            var complete = [HealthRecord]()
            for r in ordered {
                guard stillAllowed() else { return rows.filter { !$0.isSleepFeature } }
                guard let value = try record(r.id), value.withoutPayload == r else { break }
                complete.append(value)
            }
            if complete.count == ordered.count { for r in complete { full[r.id] = r } }
        }
        return rows.map { full[$0.id] ?? $0 }
    }

    func records() throws -> [HealthRecord] {
        try recordFiles().compactMap { try record($0.deletingPathExtension().lastPathComponent) }
            .sorted { ($0.startMs, $0.id) > ($1.startMs, $1.id) }
    }

    // Stage and fsync off the session lock. Only the final same-directory rename is
    // serialized with consent changes; a revoked generation cannot publish staged bytes.
    // When deferDirSync is true (bulk sleepEpoch streaming), coalesce directory fsyncs
    // to once per 32 records and flushDir() unconditionally at pull completion.
    @discardableResult func commit(_ row: HealthRecord, deferDirSync: Bool = false) throws -> Bool {
        try commitBatch([row], deferDirSync: deferDirSync)
    }

    // Stage and publish 1..16 records in one disk work item. All rows are validated and
    // conflict-checked before writing any file. Each written file is fsync'd and the
    // directory is fsync'd once per batch before returning so ACKs are crash-safe.
    @discardableResult func commitBatch(_ rows: [HealthRecord], deferDirSync: Bool = false,
                                        publish: (HealthRecord, () throws -> Void) throws -> Void = { _, body in try body() }) throws -> Bool {
        guard !rows.isEmpty else { return false }
        for row in rows { try row.validate() }
        let deleted = try deletedIDs()
        var toWrite = [HealthRecord]()
        var seenInBatch = [String: HealthRecord]()
        var existingNonEpoch = [URL]()
        var needsTombstoneSync = false
        for row in rows {
            if let earlier = seenInBatch[row.id] {
                guard earlier == row else { throw HealthWire.Error.invalid }
                continue
            }
            seenInBatch[row.id] = row
            if deleted.contains(row.id) {
                needsTombstoneSync = true
                continue
            }
            if let existing = try record(row.id) {
                guard existing == row else { throw HealthWire.Error.invalid }
                if !deferDirSync && row.kind != "sleepEpoch" { existingNonEpoch.append(file(row.id)) }
            } else {
                guard !fm.fileExists(atPath: file(row.id).path) else { throw HealthWire.Error.invalid }
                toWrite.append(row)
            }
        }
        if needsTombstoneSync {
            try syncFile(tombstones)
            try syncDirectory(consentDirectory)
        }
        for url in existingNonEpoch {
            try syncFile(url)
        }
        var inserted = false
        if !toWrite.isEmpty {
            try prepare(dir)
            if usage == nil {
                let files = try recordFiles()
                usage = (files.count, try files.reduce(0) { try $0 + ($1.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0) })
            }
            var stagedCount = 0
            var stagedBytes = 0
            var encoded = [(HealthRecord, Data)]()
            encoded.reserveCapacity(toWrite.count)
            for row in toWrite {
                let data = try HealthWire.encode(row)
                stagedCount += 1
                stagedBytes += data.count
                encoded.append((row, data))
            }
            guard let used = usage, used.count + stagedCount <= Self.limit,
                  used.bytes + stagedBytes <= 64 * 1024 * 1024 else { throw HealthWire.Error.full }
            let staging = dir.appendingPathComponent(".incoming")
            for (row, data) in encoded {
                let target = file(row.id)
                defer { try? fm.removeItem(at: staging) }
                try durableWrite(data, to: staging, sync: true)
                beforePublish?()
                try publish(row) { try self.fm.moveItem(at: staging, to: target) }
                inserted = true
                if let current = usage { usage = (current.count + 1, current.bytes + data.count) }
                summaryCache?[row.id] = row.withoutPayload
            }
        }
        for row in rows where !deleted.contains(row.id) {
            summaryCache?[row.id] = row.withoutPayload
        }
        if !toWrite.isEmpty || !existingNonEpoch.isEmpty {
            try syncDirectory(dir)
            dirSyncPending = false
            commitsSinceDirSync = 0
        }
        return inserted
    }
    func flushDir() throws {
        guard dirSyncPending else { return }
        if fm.fileExists(atPath: dir.path) { try syncDirectory(dir) }
        dirSyncPending = false
        commitsSinceDirSync = 0
    }
    func delete(id: String) throws {
        guard HealthWire.uuid(id) else { throw HealthWire.Error.invalid }
        var deleted = try deletedIDs()
        if !deleted.contains(id) {
            // Never evict a marker and silently resurrect a previously deleted UUID.
            guard deleted.count < Self.limit else { throw HealthWire.Error.full }
            deleted.insert(id)
            try prepare(consentDirectory)
            do {
                try durableWrite(try JSONEncoder().encode(deleted.sorted()), to: tombstones)
                try syncDirectory(consentDirectory)
            } catch { deletedCache = nil; summaryCache = nil; throw error }
            deletedCache = deleted
        } else {
            // A previous delete may have failed between atomic replace and directory fsync.
            try syncFile(tombstones)
            try syncDirectory(consentDirectory)
        }
        summaryCache?.removeValue(forKey: id)
        let url = file(id)
        if fm.fileExists(atPath: url.path) {
            let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize
            try fm.removeItem(at: url)
            if let used = usage, let size { usage = (used.count - 1, used.bytes - size) } else { usage = nil }
            try syncDirectory(dir)
        }
    }
    // Deletes records strictly older than retention cutoffs without writing deletion tombstones.
    // A 14-day + 1-hour floor guarantees expired watch queue records can never resurrect.
    // Bulky raw sleep/waveform transport kinds cap at 16 days (matching HealthAnalytics' lookback).
    func pruneExpired(retentionDays: Int, now: Date = Date()) throws -> Int {
        guard retentionDays > 0 else { return 0 }
        let nowMs = Int64(now.timeIntervalSince1970 * 1000)
        let floorCutoffMs = nowMs - (14 * 86_400_000 + 3_600_000)
        let normalCutoffMs = min(floorCutoffMs, nowMs - Int64(retentionDays) * 86_400_000)
        let rawCutoffMs = min(floorCutoffMs, nowMs - Int64(min(retentionDays, 16)) * 86_400_000)
        let rawKinds: Set<String> = ["sleepEpoch", "sleepSession", "overnightWindow", "ppg"]
        let rows = try summaries()
        var removed = 0
        for row in rows {
            let cutoff = rawKinds.contains(row.kind) ? rawCutoffMs : normalCutoffMs
            guard row.endMs < cutoff else { continue }
            let url = file(row.id)
            if fm.fileExists(atPath: url.path) {
                let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize
                try fm.removeItem(at: url)
                if let used = usage, let size { usage = (max(0, used.count - 1), max(0, used.bytes - size)) }
                else { usage = nil }
                removed += 1
            }
            summaryCache?.removeValue(forKey: row.id)
        }
        if removed > 0, fm.fileExists(atPath: dir.path) {
            try syncDirectory(dir)
        }
        return removed
    }
    func erase() throws {
        defer { summaryCache = nil; usage = nil; deletedCache = nil }
        if fm.fileExists(atPath: dir.path) { try fm.removeItem(at: dir); try syncDirectory(dir.deletingLastPathComponent()) }
        if fm.fileExists(atPath: tombstones.path) { try fm.removeItem(at: tombstones); try syncDirectory(consentDirectory) }
    }
}

public struct HealthSettingsProposal: Codable, Equatable, Sendable {
    public var hr = "EVERY_10_MIN_STILL"
    public var stress = "MANUAL_ONLY"
    public var sleep = 1
    public var oxygen = 1
    public var temperature = 1
    public var start = -1
    public var end = -1
    public var high = 0
    public var low = 0
    public init() {}
}

// Session state is protected by lock. The inbox and profile files are confined to disk.
public final class HealthPhoneSync: @unchecked Sendable {
    public static let shared=HealthPhoneSync()
    public static let didChange=Notification.Name("LoxisHealthLocalDidChange")
    private let lock=NSRecursiveLock()
    // Orders an epoch change against publishing a *staged* record. No UI getter
    // takes this gate. In particular no state lock is held during data writes/fsync.
    private let publicationGate = NSRecursiveLock()
    private var approvedPeer: String?
    private var approvedSleepPeer: String?
    private var erasing = false
    private var dataObservers: [NSObjectProtocol] = []
    private let disk=DispatchQueue(label:"loxis.health.inbox",qos:.utility)
    private var deliveryIssue: String?
    func report(_ text: String?) { locked { deliveryIssue = text } }
    public var deliveryFailure: String {
        locked {
            guard let live else { return "Watch disconnected. Reconnect the watch." }
            guard allowed(live) else { return "Enable Health sync for this watch on the iPhone." }
            return deliveryIssue ?? "Request interrupted. Check the watch connection and retry."
        }
    }
    typealias Pull = (UUID, UUID, @escaping (Bool) -> Void) -> Void
    private var pull: Pull?
    private var pulling: UUID?
    private var lastPullFailed = false
    private var lastPrunedAt: TimeInterval?
    private static let pruneThrottleSeconds: TimeInterval = 6 * 3600
    public static let retentionOptions = [14, 30, 90, 0]
    private static let retentionKey = "loxis_health_retention_days_v1"
    private var lastSuccess: (peer: UUID, date: Date)?
    public var isSyncing: Bool { locked { pulling == epoch } }
    public var allowMarkerlessRecovery: Bool { locked { pulling != epoch && !lastPullFailed } }
    public var lastSync: Date? { locked { lastSuccess?.peer == live ? lastSuccess?.date : nil } }
    public var canSync: Bool { locked { live.map(allowed) == true } }

    func installPull(_ start: @escaping Pull) {
        locked { pull = start }
    }

    public func syncNow(completion: ((Bool) -> Void)? = nil) {
        let (peer, authorization, start) = locked { (live, epoch, pull) }
        guard let peer, let start, authorizationToken(peer) == authorization else {
            completion?(false)
            return
        }
        start(peer, authorization) { [weak self] ok in
            completion?(ok && self?.authorizationToken(peer) == authorization)
        }
    }

    func pullStarted(_ authorization: UUID) {
        locked {
            guard epoch == authorization else { return }
            pulling = authorization
            changed()
        }
    }

    func pullFinished(_ authorization: UUID, success: Bool) {
        disk.async { [weak self] in
            try? self?.inbox.flushDir()
        }
        var shouldAutoPrune = false
        locked {
            guard pulling == authorization else { return }
            pulling = nil
            lastPullFailed = !success
            if success, let live, epoch == authorization, allowed(live) {
                lastSuccess = (live, Date())
            }
            if success {
                let nowUptime = ProcessInfo.processInfo.systemUptime
                if lastPrunedAt == nil || nowUptime - (lastPrunedAt ?? 0) >= Self.pruneThrottleSeconds {
                    lastPrunedAt = nowUptime
                    shouldAutoPrune = true
                }
            }
            changed(immediate: true)
        }
        if shouldAutoPrune {
            disk.async { [weak self] in
                guard let self else { return }
                let removed = (try? self.inbox.pruneExpired(retentionDays: self.retentionDays)) ?? 0
                if removed > 0 {
                    self.locked { self.contentRevision = UUID() }
                    self.changed(immediate: true)
                }
            }
        }
    }

    private var live:UUID?
    private var send:((Data,UUID,@escaping(Bool)->Void)->Void)?
    private let defaults: UserDefaults
    private let inbox:HealthInbox
    private let consentDirectory:URL
    private var epoch=UUID()
    private var contentRevision=UUID()
    private static let key="loxis_health_consented_peer_v1"
    private static let sleepKey="loxis_health_sleep_features_peer_v2"
    init(defaults:UserDefaults = .standard, root:URL?=nil, beforePublish: (() -> Void)? = nil) {
        self.defaults=defaults
        let base=root ?? FileManager.default.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0]
        consentDirectory=base.appendingPathComponent("LoxisHealthConsent",isDirectory:true)
        inbox=HealthInbox(base.appendingPathComponent("LoxisHealthRecords",isDirectory:true), consentDirectory:consentDirectory, beforePublish:beforePublish)
        approvedPeer = persistedPin()
        approvedSleepPeer = persistedSleepPeer(approvedPeer)
        #if os(iOS)
        let center = NotificationCenter.default
        dataObservers.append(center.addObserver(forName: Notification.Name("UIApplicationProtectedDataWillBecomeUnavailable"), object: nil, queue: nil) { [weak self] _ in self?.refreshPin(available: false) })
        dataObservers.append(center.addObserver(forName: Notification.Name("UIApplicationProtectedDataDidBecomeAvailable"), object: nil, queue: nil) { [weak self] _ in self?.refreshPin(available: true) })
        #endif
    }
    deinit { for observer in dataObservers { NotificationCenter.default.removeObserver(observer) } }
    private func gate<T>(_ body: () throws -> T) rethrows -> T {
        publicationGate.lock(); defer { publicationGate.unlock() }; return try body()
    }
    private func refreshPin(available: Bool) {
        var shouldSync = false
        gate {
            let pin = available ? persistedPin() : nil
            let sleep = persistedSleepPeer(pin)
            locked {
                approvedPeer = pin
                approvedSleepPeer = sleep
                epoch = UUID()
                pulling = nil
                shouldSync = available && live.map(allowed) == true
            }
        }
        changed()
        if shouldSync { syncNow() }
    }
    private func locked<T>(_ body:()throws->T) rethrows -> T { lock.lock(); defer{lock.unlock()};return try body() }
    private var pendingChangeWork: DispatchWorkItem?
    private var lastChangePostedAt: TimeInterval = 0
    private static let pullChangeThrottleSeconds: TimeInterval = 1.5
    private func changed(immediate: Bool = true) {
        if immediate || !isSyncing {
            locked {
                pendingChangeWork?.cancel()
                pendingChangeWork = nil
                lastChangePostedAt = ProcessInfo.processInfo.systemUptime
            }
            DispatchQueue.main.async { NotificationCenter.default.post(name: Self.didChange, object: nil) }
            return
        }
        let now = ProcessInfo.processInfo.systemUptime
        let scheduled: (TimeInterval, DispatchWorkItem)? = locked {
            guard pendingChangeWork == nil else { return nil }
            let remaining = Self.pullChangeThrottleSeconds - (now - lastChangePostedAt)
            let wait = max(0.25, remaining)
            let item = DispatchWorkItem { [weak self] in
                guard let self else { return }
                self.locked {
                    self.pendingChangeWork = nil
                    self.lastChangePostedAt = ProcessInfo.processInfo.systemUptime
                }
                NotificationCenter.default.post(name: Self.didChange, object: nil)
            }
            pendingChangeWork = item
            return (wait, item)
        }
        if let (delay, item) = scheduled {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: item)
        }
    }
    // A restored UserDefaults alone must never reactivate sharing on a new phone.
    private var receipt:URL {consentDirectory.appendingPathComponent("approved-peer")}
    private func persistedPin()->String? {
        guard let pin=defaults.string(forKey:Self.key) else {return nil}
        #if os(iOS)
        guard (try? String(contentsOf:receipt,encoding:.utf8))==pin else {return nil}
        #endif
        return pin
    }
    private var sleepReceipt:URL { consentDirectory.appendingPathComponent("sleep-features-peer") }
    private func persistedSleepPeer(_ pin:String?) -> String? {
        guard let pin, defaults.string(forKey:Self.sleepKey) == pin,
              (try? String(contentsOf:sleepReceipt,encoding:.utf8)) == pin else { return nil }
        return pin
    }
    private func forgetSleepPeer() {
        defaults.removeObject(forKey:Self.sleepKey)
        try? FileManager.default.removeItem(at:sleepReceipt)
    }
    private func pin(_ peer:UUID)throws {
        #if os(iOS)
        try FileManager.default.createDirectory(at:consentDirectory,withIntermediateDirectories:true,
            attributes:[.protectionKey:FileProtectionType.complete])
        var dir=consentDirectory;var resources=URLResourceValues();resources.isExcludedFromBackup=true
        try dir.setResourceValues(resources)
        try Data(peer.uuidString.utf8).write(to:receipt,options:[.atomic,.completeFileProtection])
        #endif
        if defaults.string(forKey:Self.key) != peer.uuidString { defaults.removeObject(forKey:"loxis_health_raw"); forgetSleepPeer() }
        defaults.set(peer.uuidString,forKey:Self.key)
    }
    public var isEnabled: Bool { locked { approvedPeer != nil } }
    public var candidatePeerId: String? { locked { live?.uuidString } }
    @discardableResult public func setEnabled(_ enabled: Bool, expectedPeerId: String? = nil) -> Bool {
        let updated = gate { () -> Bool in
            if enabled {
                guard let peer = locked({ erasing ? nil : live }), peer.uuidString == expectedPeerId else { return false }
                do { try pin(peer) } catch { return false }
                let sleep = persistedSleepPeer(peer.uuidString)
                locked { approvedPeer = peer.uuidString; approvedSleepPeer = sleep; epoch = UUID(); pulling = nil; lastPullFailed = false }
            } else {
                locked { approvedPeer = nil; approvedSleepPeer = nil; lastSuccess = nil; epoch = UUID(); pulling = nil; lastPullFailed = false }
                forgetSleepPeer()
                defaults.removeObject(forKey: Self.key)
                defaults.removeObject(forKey: "loxis_health_raw")
                try? FileManager.default.removeItem(at: receipt)
            }
            return true
        }
        if updated { changed(); if enabled { syncNow() } }
        return updated
    }
    public var rawExportEnabled: Bool {
        get { locked { approvedPeer != nil && defaults.bool(forKey:"loxis_health_raw") } }
        set {
            gate {
                defaults.set(newValue && isEnabled, forKey:"loxis_health_raw")
                locked { epoch = UUID(); pulling = nil }
            }
            changed()
        }
    }
    public var sleepFeaturesEnabled: Bool {
        locked { approvedPeer != nil && approvedSleepPeer == approvedPeer }
    }
    /// A separate, default-off opt-in for timed heartbeat features, not raw PPG.
    /// Revocation invalidates an in-flight ATT pull before staged bytes can publish.
    @discardableResult public func setSleepFeaturesEnabled(_ enabled:Bool, expectedPeerId:String?) -> Bool {
        let changedConsent = gate { () -> Bool in
            if enabled {
                guard let peer = locked({ erasing ? nil : live }), peer.uuidString == expectedPeerId,
                      allowed(peer), persistedPin() == peer.uuidString else { return false }
                do {
                    #if os(iOS)
                    // The containing consent directory is backup-excluded by pin().
                    try Data(peer.uuidString.utf8).write(to:sleepReceipt,options:[.atomic,.completeFileProtection])
                    #else
                    try FileManager.default.createDirectory(at:consentDirectory,withIntermediateDirectories:true,attributes:[.posixPermissions:0o700])
                    try Data(peer.uuidString.utf8).write(to:sleepReceipt,options:.atomic)
                    #endif
                } catch { return false }
                defaults.set(peer.uuidString,forKey:Self.sleepKey)
                locked { approvedSleepPeer = peer.uuidString; epoch = UUID(); pulling = nil }
            } else {
                locked { approvedSleepPeer = nil; epoch = UUID(); pulling = nil }
                forgetSleepPeer()
            }
            return true
        }
        if changedConsent { changed(); syncNow() }
        return changedConsent
    }
    public var dashboardAuthorization: UUID { locked { epoch } }
    public var dashboardContentRevision:UUID { locked { contentRevision } }
    public func dashboardSnapshot(now: Date = Date(), allowMarkerlessRecovery: Bool? = nil) throws -> (summaries:[HealthRecord], analyticsRecords:[HealthRecord], contentRevision:UUID) {
        let revision = dashboardAuthorization
        let recovery = allowMarkerlessRecovery ?? self.allowMarkerlessRecovery
        let nowMs = Int64(now.timeIntervalSince1970 * 1000)
        return try disk.sync {
            let rows = try inbox.summaries()
            func permitted() -> Bool { locked { revision == epoch && sleepFeaturesEnabled } }
            let analytics = permitted() ? try inbox.dashboardRecords(rows, nowMs: recovery ? nowMs : nil, stillAllowed: permitted) : []
            return (rows,permitted() ? analytics : rows.filter { !$0.isSleepFeature }, dashboardContentRevision)
        }
    }
    private static let settingsKey = "loxis_health_settings_proposal_v1"
    public func loadSavedSettingsProposal() -> HealthSettingsProposal {
        guard let bytes = defaults.data(forKey: Self.settingsKey),
              let proposal = try? JSONDecoder().decode(HealthSettingsProposal.self, from: bytes) else { return HealthSettingsProposal() }
        return proposal
    }
    public func saveSettingsProposal(_ proposal: HealthSettingsProposal) {
        if let bytes = try? JSONEncoder().encode(proposal) { defaults.set(bytes, forKey: Self.settingsKey) }
    }
    public var retentionDays: Int {
        get {
            guard defaults.object(forKey: Self.retentionKey) != nil else { return 30 }
            let stored = defaults.integer(forKey: Self.retentionKey)
            return Self.retentionOptions.contains(stored) ? stored : 30
        }
        set {
            let valid = Self.retentionOptions.contains(newValue) ? newValue : 30
            defaults.set(valid, forKey: Self.retentionKey)
        }
    }
    @discardableResult
    public func pruneExpired(now: Date = Date()) -> Int {
        let days = retentionDays
        let removed = disk.sync { (try? inbox.pruneExpired(retentionDays: days, now: now)) ?? 0 }
        if removed > 0 {
            locked { contentRevision = UUID() }
            changed(immediate: true)
        }
        return removed
    }
    public func deleteRecord(id: String) throws {
        try disk.sync {
            defer { locked { contentRevision = UUID() } }
            try inbox.delete(id: id)
        }
        changed()
    }
    public func summaries()throws->[HealthRecord]{try disk.sync{try inbox.summaries()}}
    public func record(id:String)throws->HealthRecord? {
        let revision = dashboardAuthorization
        return try disk.sync {
            guard let row = try inbox.record(id) else { return nil }
            return row.isSleepFeature && (revision != dashboardAuthorization || !sleepFeaturesEnabled) ? row.withoutPayload : row
        }
    }
    public func records()throws->[HealthRecord] {
        try disk.sync { try inbox.records().map { $0.isSleepFeature ? $0.withoutPayload : $0 } }
    }
    private var profileURL: URL { consentDirectory.appendingPathComponent("body-profile.json") }

    public func localProfile() throws -> HealthUserProfile? {
        try disk.sync {
            guard FileManager.default.fileExists(atPath: profileURL.path) else { return nil }
            let p = try JSONDecoder().decode(HealthUserProfile.self, from: Data(contentsOf:profileURL))
            guard p.valid else { throw HealthWire.Error.invalid }
            return p
        }
    }
    public func saveProfile(_ profile: HealthUserProfile) throws {
        guard profile.valid, ["male","female"].contains(profile.sex) else { throw HealthWire.Error.invalid }
        try disk.sync {
            try FileManager.default.createDirectory(at:consentDirectory, withIntermediateDirectories:true)
            let data = try HealthWire.encode(profile)
            #if os(iOS)
            var directory = consentDirectory
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try directory.setResourceValues(flags)
            try data.write(to: profileURL, options:[.atomic,.completeFileProtection])
            #else
            try data.write(to: profileURL, options:.atomic)
            #endif
        }
    }
    public func erase()throws {
        gate { locked { erasing = true }; _ = setEnabled(false) }
        defer { gate { locked { erasing = false } } }
        defaults.removeObject(forKey: Self.settingsKey)
        try disk.sync {
            if FileManager.default.fileExists(atPath: profileURL.path) { try FileManager.default.removeItem(at: profileURL) }
            defer { locked { contentRevision = UUID() } }
            try inbox.erase()
        }
        changed()
    }
    func connected(_ id:UUID?,sender:((Data,UUID,@escaping(Bool)->Void)->Void)?=nil){
        gate { locked { live=id;send=sender;epoch=UUID();pulling=nil } };changed()
        if id != nil && canSync { syncNow() }
    }
    func authorizationToken(_ peer:UUID)->UUID? {locked {allowed(peer) ? epoch:nil}}
    func allowed(_ peer:UUID)->Bool {locked {live==peer && approvedPeer==peer.uuidString}}
    enum Delivery: Equatable {
        case saved(String), rejected, unavailable
    }

    enum BatchDelivery: Equatable {
        case savedSingle(String), savedBatch, rejected(recordCount: Int), unavailable
    }

    func persist(_ data: Data, from peer: UUID, completion: @escaping (String?) -> Void) {
        receive(data, from: peer) { result in
            if case let .saved(id) = result { completion(id) } else { completion(nil) }
        }
    }

    func receive(_ data: Data, from peer: UUID, expectedAuthorization:UUID? = nil, negotiatedSleep:Bool = false, completion: @escaping (Delivery) -> Void) {
        receiveBatch(data, from: peer, expectedAuthorization: expectedAuthorization, negotiatedSleep: negotiatedSleep, allowBatch: false) { result in
            switch result {
            case .savedSingle(let id): completion(.saved(id))
            case .savedBatch, .rejected: completion(.rejected)
            case .unavailable: completion(.unavailable)
            }
        }
    }

    func receiveBatch(_ data: Data, from peer: UUID, expectedAuthorization:UUID? = nil, negotiatedSleep:Bool = false, allowBatch: Bool = true, completion: @escaping (BatchDelivery) -> Void) {
        guard let gen = authorizationToken(peer), expectedAuthorization == nil || gen == expectedAuthorization else { completion(.unavailable); return }
        // No decoded payload or file operation is performed under the state lock.
        disk.async(execute: DispatchWorkItem {
            func current(_ row: HealthRecord? = nil) -> Bool {
                self.locked {
                    self.epoch == gen && self.allowed(peer) &&
                    (row?.kind != "ppg" || self.rawExportEnabled) &&
                    (row?.isSleepFeature != true || (negotiatedSleep && self.sleepFeaturesEnabled))
                }
            }
            guard current(), self.persistedPin() == peer.uuidString else { completion(.unavailable); return }
            guard let rows = try? HealthWire.decodeRecords(data), !rows.isEmpty,
                  allowBatch || rows.count == 1 else { completion(.rejected(recordCount: 0)); return }
            guard current() else { completion(.unavailable); return }
            // No receipt for an unsolicited V2 record. A streaming peer may skip
            // it (without deleting it) or fall back to single-record mode for a batch.
            if rows.contains(where: { $0.isSleepFeature && (!negotiatedSleep || !self.sleepFeaturesEnabled) }) {
                completion(.rejected(recordCount: rows.count)); return
            }
            guard rows.allSatisfy({ current($0) }) else { completion(.unavailable); return }
            do {
                let deferDir = self.isSyncing && rows.allSatisfy { $0.kind == "sleepEpoch" }
                let inserted = try self.inbox.commitBatch(rows, deferDirSync: deferDir) { row, publish in
                    try self.gate {
                        guard current(row) else { throw HealthWire.Error.disabled }
                        try publish()
                    }
                }
                if inserted {
                    self.locked { self.contentRevision = UUID() }
                    let hasNonEpoch = rows.contains { $0.kind != "sleepEpoch" }
                    if hasNonEpoch || !self.isSyncing {
                        self.changed(immediate: hasNonEpoch)
                    }
                }
                guard rows.allSatisfy({ current($0) }) else { completion(.unavailable); return }
                completion(rows.count == 1 ? .savedSingle(rows[0].id) : .savedBatch)
            } catch HealthWire.Error.invalid { completion(.rejected(recordCount: rows.count)) }
            catch { completion(.unavailable) }
        })
    }
    public func requestMeasurement(_ kind:String,expectedPeerId:String,completion:@escaping(Bool)->Void){
        submit(try? HealthWire.remote(kind,nil),expectedPeerId,completion)
    }
    public func sendProfile(_ p:HealthUserProfile,expectedPeerId:String,completion:@escaping(Bool)->Void){
        submit(try? HealthWire.remote(nil,p),expectedPeerId,completion)
    }
    public func proposeSettings(_ settings: HealthSettingsProposal, expectedPeerId: String, completion: @escaping (Bool) -> Void) {
        struct Request: Encodable {
            let v = 1
            let type = "settings"
            let requestId = UUID().uuidString.lowercased()
            let settings: HealthSettingsProposal
        }
        submit(try? HealthWire.encode(Request(settings: settings)), expectedPeerId, completion)
    }
    private func submit(_ data:Data?,_ expected:String,_ done:@escaping(Bool)->Void){
        report(nil)
        let (fn,authorization)=locked {(live?.uuidString==expected && live.map(allowed)==true ? send:nil,epoch)}
        guard let data,let fn else {done(false);return};fn(data,authorization,done)
    }
}
