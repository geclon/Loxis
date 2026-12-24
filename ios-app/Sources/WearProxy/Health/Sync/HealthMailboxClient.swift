// Shared by command preflight and record pulls. An empty cache is not a negative discovery result.
enum HealthDiscovery: Equatable {
    case service, characteristic, ready, unavailable

    static func next(service: Bool, characteristic: Bool, completed: Bool) -> Self {
        guard service else { return completed ? .unavailable : .service }
        return characteristic ? .ready : .characteristic
    }
}

#if os(iOS)
import Foundation
import CoreBluetooth
import CryptoKit

/// Pull-only flow on the manager's existing connected peripheral. No scanning, pairing requests
/// or new connections. Never use a name match or the last-seen disconnected watch.
final class HealthMailboxClient {
    static let service=CBUUID(string:"c20c1c98-416d-49d4-beca-8af667cab701")
    static let mailbox=CBUUID(string:"c20c1c98-416d-49d4-beca-8af667cab702")
    weak var manager:WearSysProxyManager?
    private weak var watch:CBPeripheral?
    // After a lost callback, don't mistake an old ATT completion for a newer request.
    private weak var stalled:CBPeripheral?
    private var timeout:DispatchWorkItem?
    private func arm() {
        timeout?.cancel();let expected=token
        let t=DispatchWorkItem{[weak self] in guard let self,self.token==expected,self.phase != .idle else {return};self.stalled=self.watch;self.fail("Health sync timed out. Reconnect the watch and try again.")}
        timeout=t;manager?.bleQueue.asyncAfter(deadline:.now()+30,execute:t)
    }
    private var ch:CBCharacteristic?
    private enum Phase {case idle,confirming,discoveringService,discovering,rewinding,reading,advancing,saving,acknowledging}
    private var phase=Phase.idle, token=UUID(), cursor=HealthReadCursor()
    private var authorization:UUID?
    private var pulling = false
    private var repeatPull = false
    private var completions: [(Bool) -> Void] = []
    private var confirmation:(Data,(Bool)->Void)?
    private var queuedProof: (Data, (Bool) -> Void)?
    // A background pull can yield between ATT operations. The next pull rewinds the
    // unacknowledged record. Never interrupt a durable save or an in-flight write.
    private func yieldToCommand(_ p: CBPeripheral) -> Bool {
        guard let pending = queuedProof else { return false }
        queuedProof = nil
        confirmation = pending
        guard valid(p) else { clear(); return true }
        resolve(p, completed: true)
        return true
    }
    func authorize(_ id:UUID,done:@escaping(Bool)->Void){writeProof(Data([5]),for:id,done:done)}
    func confirm(_ data:Data,for id:UUID,done:@escaping(Bool)->Void){
        writeProof(Data([4])+Data(SHA256.hash(data:data).prefix(16)),for:id,done:done)
    }
    private func writeProof(_ proof:Data,for id:UUID,done:@escaping(Bool)->Void){
        if phase != .idle, confirmation == nil, queuedProof == nil, let watch,
           watch.identifier == id, valid(watch) {
            queuedProof = (proof,done)
            return
        }
        guard phase == .idle else {
            HealthPhoneSync.shared.report("Health records are transferring. Retry after sync finishes.")
            done(false)
            return
        }
        guard let p = manager?.connector.watchPeripheral, p !== stalled, p.identifier == id, valid(p) else {
            HealthPhoneSync.shared.report("Watch disconnected or session expired. Reconnect the paired watch.")
            done(false)
            return
        }
        confirmation = (proof,done)
        begin(p)
    }
    private func fail(_ reason: String) {
        HealthPhoneSync.shared.report(reason)
        clear()
    }
    private func begin(_ p: CBPeripheral) {
        watch = p
        authorization = HealthPhoneSync.shared.authorizationToken(p.identifier)
        guard authorization != nil else { fail("Health sync is off on the iPhone."); return }
        resolve(p, completed: false)
    }
    private func resolve(_ p: CBPeripheral, completed: Bool) {
        let service = p.services?.first { $0.uuid == Self.service }
        let mailbox = service?.characteristics?.first { $0.uuid == Self.mailbox }
        switch HealthDiscovery.next(service: service != nil, characteristic: mailbox != nil, completed: completed) {
        case .service:
            phase = .discoveringService
            arm()
            p.discoverServices([Self.service])
        case .characteristic:
            guard let service else { clear(); return }
            phase = .discovering
            arm()
            p.discoverCharacteristics([Self.mailbox], for: service)
        case .ready:
            guard let mailbox else { clear(); return }
            start(p, mailbox)
        case .unavailable:
            fail("Watch Health service unavailable. Open Loxis on the watch and retry.")
        }
    }
    func discoveredServices(_ p: CBPeripheral, _ error: Swift.Error?) {
        guard phase == .discoveringService, watch === p else { return }
        guard valid(p), error == nil else { fail("Watch Health service discovery failed. Reconnect the watch."); return }
        resolve(p, completed: true)
    }
    private func valid(_ w:CBPeripheral)->Bool {
        guard let m=manager,m.shouldRun,m.connector.watchPeripheral===w,w.state == .connected,
              let current=HealthPhoneSync.shared.authorizationToken(w.identifier), (authorization == nil || current==authorization),
              m.featureChannel.activeFileControlRoute(generation:m.sessionGeneration)?.peer==w.identifier else {return false}
        return true
    }
    func clear() { finish(success: false) }

    private func finish(success: Bool) {
        let callbacks = completions
        completions.removeAll()
        if pulling, let authorization {
            HealthPhoneSync.shared.pullFinished(authorization, success: success)
        }
        pulling = false
        repeatPull = false
        timeout?.cancel()
        timeout = nil
        let done = confirmation?.1
        let queued = queuedProof?.1
        confirmation = nil
        queuedProof = nil
        phase = .idle
        watch = nil
        ch = nil
        token = UUID()
        cursor = HealthReadCursor()
        authorization = nil
        done?(false)
        queued?(false)
        callbacks.forEach { $0(success) }
    }
    func disconnect(_ p:CBPeripheral){if p===stalled {stalled=nil};if p===watch {clear()}}
    func sessionEnded(){if phase != .idle {stalled=watch};clear()}
    // Only called on bleQueue. Join an active pull, or wait for the current
    // command proof to finish before touching its characteristic.
    func start(_ id: UUID, completion: ((Bool) -> Void)? = nil) -> Bool {
        guard let p = manager?.connector.watchPeripheral, p !== stalled, p.identifier == id,
              valid(p), let consent = HealthPhoneSync.shared.authorizationToken(id),
              phase == .idle || watch === p else { return false }
        if let completion { completions.append(completion) }
        if !pulling {
            pulling = true
            HealthPhoneSync.shared.pullStarted(consent)
        } else if phase == .reading {
            // A new commit can race an outstanding empty read.
            repeatPull = true
        }
        if phase == .idle { begin(p) }
        return true
    }
    func discovered(_ p:CBPeripheral,_ s:CBService,_ error:Swift.Error?) {
        guard phase == .discovering,watch===p,s.uuid==Self.service else {return}
        guard valid(p),error==nil,let c=s.characteristics?.first(where:{$0.uuid==Self.mailbox}) else {fail("Watch Health mailbox unavailable. Reconnect the watch.");return}
        start(p,c)
    }
    private func start(_ p:CBPeripheral,_ c:CBCharacteristic){
        guard c.properties.contains(.read),c.properties.contains(.write),p.maximumWriteValueLength(for:.withResponse)>=17 else {clear();return}
        ch=c;cursor=HealthReadCursor();arm()
        if let (proof,_) = confirmation {phase = .confirming;p.writeValue(proof,for:c,type:.withResponse);return}
        if yieldToCommand(p) { return }
        phase = .rewinding;p.writeValue(Data([3,HealthPhoneSync.shared.rawExportEnabled ? 1:0]),for:c,type:.withResponse)
    }
    func written(_ p:CBPeripheral,_ c:CBCharacteristic,_ e:Swift.Error?) {
        guard p===watch,c===ch else {return}
        if phase == .confirming {
            if let error = e as NSError? {
                if error.domain == CBATTErrorDomain && error.code == CBATTError.Code.insufficientAuthorization.rawValue {
                    fail("Health sync is off on the watch. Enable iPhone sync in Loxis Health.")
                } else if confirmation?.0.first == 4 {
                    fail("Watch did not confirm. Review any pending request on the watch and retry.")
                } else {
                    fail("Watch rejected the encrypted connection. Check the paired device and reconnect.")
                }
                return
            }
            let done = confirmation?.1
            confirmation = nil
            let ok = valid(p)
            if ok && pulling {
                // A command may have interrupted a partial record. Rewind the
                // unacknowledged queue before accepting more data.
                start(p, c)
            } else {
                clear()
            }
            done?(ok)
            return
        }
        guard e==nil,valid(p),phase == .rewinding || phase == .advancing || phase == .acknowledging else {clear();return}
        if yieldToCommand(p) { return }
        phase = .reading;arm();p.readValue(for:c)
    }
    func read(_ p:CBPeripheral,_ c:CBCharacteristic,_ e:Swift.Error?) {
        guard p===watch,c===ch else {return}
        guard e==nil,valid(p),phase == .reading,let v=c.value else {clear();return}
        if yieldToCommand(p) { return }
        if v == Data([0]) {
            if repeatPull {
                repeatPull = false
                start(p, c)
            } else {
                finish(success: true)
            }
            return
        }
        repeatPull = false
        guard let complete=try? cursor.accept(v) else {clear();return}
        if !complete {
            phase = .advancing;arm()
            p.writeValue(cursor.next,for:c,type:.withResponse);return
        }
        phase = .saving;arm();let t=token
        guard let queue = manager?.bleQueue else { clear(); return }
        HealthPhoneSync.shared.persist(cursor.buffer,from:p.identifier){ [weak self,weak p,weak c] id in
            queue.async(execute: DispatchWorkItem { [weak self,weak p,weak c] in
                guard let self,let p,let c,self.token==t,self.watch===p,self.ch===c else {return}
                guard let id,let u=UUID(uuidString:id),self.valid(p) else {self.clear();return}
                var bytes=u.uuid
                self.phase = .acknowledging;self.arm();self.cursor=HealthReadCursor()
                p.writeValue(Data([2])+withUnsafeBytes(of:&bytes){Data($0)},for:c,type:.withResponse)
            })
        }
    }
}
#endif
