import Foundation
#if canImport(Darwin)
import Darwin
#elseif canImport(Glibc)
import Glibc
#endif

/// One protected immutable file per UUID. An exact duplicate is acknowledged; a conflicting UUID never is.
/// No eviction of old UUIDs behind the sender's back. At capacity, refuse new deliveries until explicit erase.
final class HealthInbox {
    let dir: URL
    init(_ dir:URL) { self.dir=dir }
    private let fm=FileManager.default
    private var usage:(count:Int,bytes:Int)?
    private var summaryCache:[String:HealthRecord]?
    private func summary(_ r:HealthRecord)->HealthRecord { .init(id:r.id,kind:r.kind,startMs:r.startMs,endMs:r.endMs,values:r.values,source:r.source,quality:r.quality) }
    func record(_ id:String)throws->HealthRecord? {
        guard HealthWire.uuid(id) else {throw HealthWire.Error.invalid};let url=dir.appendingPathComponent(id).appendingPathExtension("json")
        guard fm.fileExists(atPath:url.path) else {return nil}
        return try JSONDecoder().decode(HealthRecord.self,from:Data(contentsOf:url))
    }
    func summaries()throws->[HealthRecord]{
        if summaryCache==nil {
            var cache=[String:HealthRecord]()
            if fm.fileExists(atPath:dir.path) {
                for u in try fm.contentsOfDirectory(at:dir,includingPropertiesForKeys:nil) where u.pathExtension=="json" {
                    let id=u.deletingPathExtension().lastPathComponent
                    if let r=try record(id) {cache[id]=summary(r)}
                }
            };summaryCache=cache
        }
        return summaryCache!.values.sorted { ($0.startMs,$0.id)>($1.startMs,$1.id) }
    }
    func records() throws -> [HealthRecord] {
        guard fm.fileExists(atPath:dir.path) else {return []}
        return try fm.contentsOfDirectory(at:dir,includingPropertiesForKeys:nil)
            .filter{$0.pathExtension=="json"}.map { try JSONDecoder().decode(HealthRecord.self,from:Data(contentsOf:$0)) }
            .sorted { ($0.startMs,$0.id) > ($1.startMs,$1.id) }
    }
    func commit(_ r:HealthRecord)throws {
        try r.validate()
        #if os(iOS)
        let protection:[FileAttributeKey:Any] = [.protectionKey:FileProtectionType.complete]
        #else
        let protection:[FileAttributeKey:Any] = [.posixPermissions:0o700]
        #endif
        try fm.createDirectory(at:dir,withIntermediateDirectories:true,attributes:protection)
        #if os(iOS)
        var location=dir; var backup=URLResourceValues();backup.isExcludedFromBackup=true
        try location.setResourceValues(backup)
        #endif
        let url=dir.appendingPathComponent(r.id).appendingPathExtension("json")
        if fm.fileExists(atPath:url.path) {
            guard try JSONDecoder().decode(HealthRecord.self,from:Data(contentsOf:url))==r else {throw HealthWire.Error.invalid}
        } else {
            if usage==nil {
                let files=try fm.contentsOfDirectory(at:dir,includingPropertiesForKeys:[.fileSizeKey])
                usage=(files.count,try files.reduce(0,{try $0+($1.resourceValues(forKeys:[.fileSizeKey]).fileSize ?? 0)}))
            }
            let new=try HealthWire.encode(r)
            guard let used=usage,used.count<32768,used.bytes+new.count<=64*1024*1024 else {throw HealthWire.Error.full}
            #if os(iOS)
            try new.write(to:url,options:[.atomic,.completeFileProtection])
            #else
            try new.write(to:url,options:.atomic)
            #endif
            usage=(used.count+1,used.bytes+new.count)
        }
        let file=try FileHandle(forUpdating:url)
        defer {try? file.close()}
        try file.synchronize()
        #if canImport(Darwin) || canImport(Glibc)
        let fd=open(dir.path,O_RDONLY);guard fd>=0 else {throw CocoaError(.fileWriteUnknown)}
        defer { _=close(fd) };guard fsync(fd)==0 else {throw CocoaError(.fileWriteUnknown)}
        #endif
        summaryCache?[r.id]=summary(r)
    }
    func erase()throws { defer {summaryCache=nil;usage=nil}; if fm.fileExists(atPath:dir.path){try fm.removeItem(at:dir)} }
}

public struct HealthSettingsProposal: Encodable, Sendable {
    public var hr = "EVERY_10_MIN_STILL"
    public var stress = "MANUAL_ONLY"
    public var sleep = 0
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
    init(defaults:UserDefaults = .standard, root:URL?=nil) {
        self.defaults=defaults
        let base=root ?? FileManager.default.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0]
        consentDirectory=base.appendingPathComponent("LoxisHealthConsent",isDirectory:true)
        inbox=HealthInbox(base.appendingPathComponent("LoxisHealthRecords",isDirectory:true))
    }
    private func locked<T>(_ body:()throws->T) rethrows -> T { lock.lock(); defer{lock.unlock()};return try body() }
    private func changed(){ DispatchQueue.main.async { NotificationCenter.default.post(name:Self.didChange,object:nil) } }
    // A restored UserDefaults alone must never reactivate sharing on a new phone.
    private var receipt:URL {consentDirectory.appendingPathComponent("approved-peer")}
    private func pinned()->String? {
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
    public var isEnabled:Bool { locked{pinned() != nil} }
    public var candidatePeerId:String? { locked {live?.uuidString} }
    @discardableResult public func setEnabled(_ enabled:Bool,expectedPeerId:String?=nil)->Bool {
        let updated = locked {
            if enabled {guard let live, live.uuidString==expectedPeerId else {return false};do {try pin(live)} catch {return false}}
            else {try? FileManager.default.removeItem(at:receipt);defaults.removeObject(forKey:Self.key);defaults.removeObject(forKey:"loxis_health_raw")}
            if !enabled { lastSuccess = nil }
            epoch=UUID();changed();return true
        }
        if updated && enabled { syncNow() }
        return updated
    }
    public var rawExportEnabled:Bool {
        get {locked{isEnabled && defaults.bool(forKey:"loxis_health_raw")}}
        set {locked{defaults.set(newValue && isEnabled,forKey:"loxis_health_raw");epoch=UUID();changed()} }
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
        locked{ _=setEnabled(false) }
        try disk.sync {
            if FileManager.default.fileExists(atPath: profileURL.path) { try FileManager.default.removeItem(at: profileURL) }
            try inbox.erase()
        }
        changed()
    }
    func connected(_ id:UUID?,sender:((Data,UUID,@escaping(Bool)->Void)->Void)?=nil){
        locked { live=id;send=sender;epoch=UUID() };changed()
        if id != nil && canSync { syncNow() }
    }
    func authorizationToken(_ peer:UUID)->UUID? {locked {allowed(peer) ? epoch:nil}}
    func allowed(_ peer:UUID)->Bool {locked {live==peer && pinned()==peer.uuidString}}
    func persist(_ data:Data,from peer:UUID,completion:@escaping(String?)->Void){
        let gen=locked{epoch}
        disk.async(execute: DispatchWorkItem {
            let result:String?=try? self.locked {
                guard self.epoch==gen,self.allowed(peer),let r=try HealthWire.decodeRecords(data).first,
                      r.kind != "ppg" || self.rawExportEnabled else {throw HealthWire.Error.disabled}
                try self.inbox.commit(r);return r.id
            }
            if result != nil {self.changed()};completion(result)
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
