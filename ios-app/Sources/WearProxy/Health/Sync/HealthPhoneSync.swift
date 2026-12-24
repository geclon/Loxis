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
    private func durableWrite(_ data: Data, to url: URL) throws {
        #if os(iOS)
        try data.write(to: url, options: [.atomic, .completeFileProtection])
        #else
        try data.write(to: url, options: .atomic)
        #endif
        try syncFile(url)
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
    private func summary(_ r: HealthRecord) -> HealthRecord {
        .init(id:r.id,kind:r.kind,startMs:r.startMs,endMs:r.endMs,values:r.values,source:r.source,quality:r.quality)
    }
    func record(_ id: String) throws -> HealthRecord? {
        guard HealthWire.uuid(id) else { throw HealthWire.Error.invalid }
        guard !(try deletedIDs()).contains(id) else { return nil }
        do {
            let row = try JSONDecoder().decode(HealthRecord.self, from: Data(contentsOf: file(id)))
            guard row.id == id else { throw HealthWire.Error.invalid }
            return row
        }
        catch let error as CocoaError where error.code == .fileReadNoSuchFile { return nil }
    }
    func summaries() throws -> [HealthRecord] {
        if summaryCache == nil {
            var result = [String: HealthRecord]()
            for url in try recordFiles() {
                if let r = try record(url.deletingPathExtension().lastPathComponent) { result[r.id] = summary(r) }
            }
            summaryCache = result
        }
        return summaryCache!.values.sorted { ($0.startMs, $0.id) > ($1.startMs, $1.id) }
    }
    func records() throws -> [HealthRecord] {
        try recordFiles().compactMap { try record($0.deletingPathExtension().lastPathComponent) }
            .sorted { ($0.startMs, $0.id) > ($1.startMs, $1.id) }
    }

    // Stage and fsync off the session lock. Only the final same-directory rename is
    // serialized with consent changes; a revoked generation cannot publish staged bytes.
    func commit(_ row: HealthRecord, publish: (() throws -> Void) throws -> Void = { try $0() }) throws {
        try row.validate()
        if try deletedIDs().contains(row.id) { try syncFile(tombstones); try syncDirectory(consentDirectory); return } // replay after local deletion: ACK, don't import
        try prepare(dir)
        let target = file(row.id)
        if let existing = try record(row.id) {
            guard existing == row else { throw HealthWire.Error.invalid }
            try syncFile(target)
        } else {
            if usage == nil {
                let files = try recordFiles()
                usage = (files.count, try files.reduce(0) { try $0 + ($1.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0) })
            }
            let data = try HealthWire.encode(row)
            guard let used = usage, used.count < Self.limit, used.bytes + data.count <= 64 * 1024 * 1024 else { throw HealthWire.Error.full }
            let staging = dir.appendingPathComponent(".incoming")
            defer { try? fm.removeItem(at: staging) }
            try durableWrite(data, to: staging)
            beforePublish?()
            try publish { try self.fm.moveItem(at: staging, to: target) }
            usage = (used.count + 1, used.bytes + data.count)
        }
        try syncDirectory(dir)
        summaryCache?[row.id] = summary(row)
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
    private var lastSuccess: (peer: UUID, date: Date)?
    public var isSyncing: Bool { locked { pulling == epoch } }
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
        locked {
            guard pulling == authorization else { return }
            pulling = nil
            if success, let live, epoch == authorization, allowed(live) {
                lastSuccess = (live, Date())
            }
            changed()
        }
    }

    private var live:UUID?
    private var send:((Data,UUID,@escaping(Bool)->Void)->Void)?
    private let defaults: UserDefaults
    private let inbox:HealthInbox
    private let consentDirectory:URL
    private var epoch=UUID()
    private static let key="loxis_health_consented_peer_v1"
    init(defaults:UserDefaults = .standard, root:URL?=nil, beforePublish: (() -> Void)? = nil) {
        self.defaults=defaults
        let base=root ?? FileManager.default.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0]
        consentDirectory=base.appendingPathComponent("LoxisHealthConsent",isDirectory:true)
        inbox=HealthInbox(base.appendingPathComponent("LoxisHealthRecords",isDirectory:true), consentDirectory:consentDirectory, beforePublish:beforePublish)
        approvedPeer = persistedPin()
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
        gate {
            let pin = available ? persistedPin() : nil
            locked { approvedPeer = pin; epoch = UUID(); pulling = nil }
        }
        changed()
    }
    private func locked<T>(_ body:()throws->T) rethrows -> T { lock.lock(); defer{lock.unlock()};return try body() }
    private func changed(){ DispatchQueue.main.async { NotificationCenter.default.post(name:Self.didChange,object:nil) } }
    // A restored UserDefaults alone must never reactivate sharing on a new phone.
    private var receipt:URL {consentDirectory.appendingPathComponent("approved-peer")}
    private func persistedPin()->String? {
        guard let pin=defaults.string(forKey:Self.key) else {return nil}
        #if os(iOS)
        guard (try? String(contentsOf:receipt,encoding:.utf8))==pin else {return nil}
        #endif
        return pin
    }
    private func pin(_ peer:UUID)throws {
        #if os(iOS)
        try FileManager.default.createDirectory(at:consentDirectory,withIntermediateDirectories:true,
            attributes:[.protectionKey:FileProtectionType.complete])
        var dir=consentDirectory;var resources=URLResourceValues();resources.isExcludedFromBackup=true
        try dir.setResourceValues(resources)
        try Data(peer.uuidString.utf8).write(to:receipt,options:[.atomic,.completeFileProtection])
        #endif
        if defaults.string(forKey:Self.key) != peer.uuidString {defaults.removeObject(forKey:"loxis_health_raw")}
        defaults.set(peer.uuidString,forKey:Self.key)
    }
    public var isEnabled: Bool { locked { approvedPeer != nil } }
    public var candidatePeerId: String? { locked { live?.uuidString } }
    @discardableResult public func setEnabled(_ enabled: Bool, expectedPeerId: String? = nil) -> Bool {
        let updated = gate { () -> Bool in
            if enabled {
                guard let peer = locked({ erasing ? nil : live }), peer.uuidString == expectedPeerId else { return false }
                do { try pin(peer) } catch { return false }
                locked { approvedPeer = peer.uuidString; epoch = UUID(); pulling = nil }
            } else {
                locked { approvedPeer = nil; lastSuccess = nil; epoch = UUID(); pulling = nil }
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
    private static let settingsKey = "loxis_health_settings_proposal_v1"
    public func loadSavedSettingsProposal() -> HealthSettingsProposal {
        guard let bytes = defaults.data(forKey: Self.settingsKey),
              let proposal = try? JSONDecoder().decode(HealthSettingsProposal.self, from: bytes) else { return HealthSettingsProposal() }
        return proposal
    }
    public func saveSettingsProposal(_ proposal: HealthSettingsProposal) {
        if let bytes = try? JSONEncoder().encode(proposal) { defaults.set(bytes, forKey: Self.settingsKey) }
    }
    public func deleteRecord(id: String) throws {
        try disk.sync { try inbox.delete(id: id) }
        changed()
    }
    public func summaries()throws->[HealthRecord]{try disk.sync{try inbox.summaries()}}
    public func record(id:String)throws->HealthRecord?{try disk.sync{try inbox.record(id)}}
    public func records()throws->[HealthRecord]{try disk.sync{try inbox.records()}}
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

    func persist(_ data: Data, from peer: UUID, completion: @escaping (String?) -> Void) {
        receive(data, from: peer) { result in
            if case let .saved(id) = result { completion(id) } else { completion(nil) }
        }
    }

    func receive(_ data: Data, from peer: UUID, completion: @escaping (Delivery) -> Void) {
        guard let gen = authorizationToken(peer) else { completion(.unavailable); return }
        // No decoded payload or file operation is performed under the state lock.
        disk.async(execute: DispatchWorkItem {
            func current(_ kind: String? = nil) -> Bool {
                self.locked { self.epoch == gen && self.allowed(peer) && (kind != "ppg" || self.rawExportEnabled) }
            }
            guard current(), self.persistedPin() == peer.uuidString else { completion(.unavailable); return }
            guard let row = try? HealthWire.decodeRecords(data).first else { completion(.rejected); return }
            guard current(row.kind) else { completion(.unavailable); return }
            do {
                try self.inbox.commit(row) { publish in
                    try self.gate {
                        guard current(row.kind) else { throw HealthWire.Error.disabled }
                        try publish()
                    }
                }
                guard current(row.kind) else { completion(.unavailable); return }
                self.changed()
                completion(.saved(row.id))
            } catch HealthWire.Error.invalid { completion(.rejected) }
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
