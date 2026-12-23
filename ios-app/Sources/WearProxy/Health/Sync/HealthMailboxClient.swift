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
        let t=DispatchWorkItem{[weak self] in guard let self,self.token==expected,self.phase != .idle else {return};self.stalled=self.watch;self.clear()}
        timeout=t;manager?.bleQueue.asyncAfter(deadline:.now()+30,execute:t)
    }
    private var ch:CBCharacteristic?
    private enum Phase {case idle,confirming,discovering,rewinding,reading,advancing,saving,acknowledging}
    private var phase=Phase.idle, token=UUID(), cursor=HealthReadCursor()
    private var authorization:UUID?
    private var confirmation:(Data,(Bool)->Void)?
    func authorize(_ id:UUID,done:@escaping(Bool)->Void){writeProof(Data([5]),for:id,done:done)}
    func confirm(_ data:Data,for id:UUID,done:@escaping(Bool)->Void){
        writeProof(Data([4])+Data(SHA256.hash(data:data).prefix(16)),for:id,done:done)
    }
    private func writeProof(_ proof:Data,for id:UUID,done:@escaping(Bool)->Void){
        guard phase == .idle,let p=manager?.connector.watchPeripheral,p !== stalled,p.identifier==id,valid(p),
              let service=p.services?.first(where:{$0.uuid==Self.service}) else {done(false);return}
        watch=p;authorization=HealthPhoneSync.shared.authorizationToken(p.identifier);confirmation=(proof,done)
        if let c=service.characteristics?.first(where:{$0.uuid==Self.mailbox}) {start(p,c)}
        else {phase = .discovering;arm();p.discoverCharacteristics([Self.mailbox],for:service)}
    }
    private func valid(_ w:CBPeripheral)->Bool {
        guard let m=manager,m.shouldRun,m.connector.watchPeripheral===w,w.state == .connected,
              let current=HealthPhoneSync.shared.authorizationToken(w.identifier), (authorization == nil || current==authorization),
              m.featureChannel.activeFileControlRoute(generation:m.sessionGeneration)?.peer==w.identifier else {return false}
        return true
    }
    func clear() {timeout?.cancel();timeout=nil;let done=confirmation?.1;confirmation=nil;defer{done?(false)};phase = .idle;watch=nil;ch=nil;token=UUID();cursor=HealthReadCursor();authorization=nil}
    func disconnect(_ p:CBPeripheral){if p===stalled {stalled=nil};if p===watch {clear()}}
    func sessionEnded(){if phase != .idle {stalled=watch};clear()}
    func start(_ id:UUID)->Bool {
        guard let p=manager?.connector.watchPeripheral,p !== stalled,p.identifier==id,valid(p) else {return false}
        if phase != .idle { return p===watch }
        guard let s=p.services?.first(where:{$0.uuid==Self.service}) else {return false}
        watch=p;authorization=HealthPhoneSync.shared.authorizationToken(p.identifier)
        if let c=s.characteristics?.first(where:{$0.uuid==Self.mailbox}) {start(p,c)}
        else {phase = .discovering;arm();p.discoverCharacteristics([Self.mailbox],for:s)}
        return true
    }
    func discovered(_ p:CBPeripheral,_ s:CBService,_ error:Swift.Error?) {
        guard phase == .discovering,watch===p else {return}
        guard valid(p),error==nil,let c=s.characteristics?.first(where:{$0.uuid==Self.mailbox}) else {clear();return}
        start(p,c)
    }
    private func start(_ p:CBPeripheral,_ c:CBCharacteristic){
        guard c.properties.contains(.read),c.properties.contains(.write),p.maximumWriteValueLength(for:.withResponse)>=17 else {clear();return}
        ch=c;cursor=HealthReadCursor();arm()
        if let (proof,_) = confirmation {phase = .confirming;p.writeValue(proof,for:c,type:.withResponse);return}
        phase = .rewinding;p.writeValue(Data([3,HealthPhoneSync.shared.rawExportEnabled ? 1:0]),for:c,type:.withResponse)
    }
    func written(_ p:CBPeripheral,_ c:CBCharacteristic,_ e:Swift.Error?) {
        guard p===watch,c===ch else {return}
        if phase == .confirming {
            let done=confirmation?.1;confirmation=nil
            let ok=e==nil && valid(p);clear();done?(ok);return
        }
        guard e==nil,valid(p),phase == .rewinding || phase == .advancing || phase == .acknowledging else {clear();return}
        phase = .reading;arm();p.readValue(for:c)
    }
    func read(_ p:CBPeripheral,_ c:CBCharacteristic,_ e:Swift.Error?) {
        guard p===watch,c===ch else {return}
        guard e==nil,valid(p),phase == .reading,let v=c.value else {clear();return}
        if v==Data([0]) {clear();return}
        guard let complete=try? cursor.accept(v) else {clear();return}
        if !complete {
            phase = .advancing;arm()
            p.writeValue(cursor.next,for:c,type:.withResponse);return
        }
        phase = .saving;arm();let t=token
        HealthPhoneSync.shared.persist(cursor.buffer,from:p.identifier){ [weak self,weak p,weak c] id in
            self?.manager?.bleQueue.async { [weak self,weak p,weak c] in
                guard let self,let p,let c,self.token==t,self.watch===p,self.ch===c else {return}
                guard let id,let u=UUID(uuidString:id),self.valid(p) else {self.clear();return}
                var bytes=u.uuid
                self.phase = .acknowledging;self.arm();self.cursor=HealthReadCursor()
                p.writeValue(Data([2])+withUnsafeBytes(of:&bytes){Data($0)},for:c,type:.withResponse)
            }
        }
    }
}
#endif
