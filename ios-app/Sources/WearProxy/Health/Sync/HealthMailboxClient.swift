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
    private var stalledAt: TimeInterval?
    private static let stalledCooldownSeconds: TimeInterval = 10.0
    private enum Callback { case services, characteristics, read, write }
    private var outstanding: Callback?
    private var late: Callback?
    private var timeout: DispatchWorkItem?
    private func clearStalled() {
        stalled = nil
        stalledAt = nil
        late = nil
    }
    private func isBlockedByStall(_ p: CBPeripheral) -> Bool {
        guard p === stalled else { return false }
        guard let stalledAt, ProcessInfo.processInfo.systemUptime - stalledAt >= Self.stalledCooldownSeconds else {
            return true
        }
        clearStalled()
        return false
    }
    private func arm(_ callback: Callback?, timeoutSeconds: TimeInterval = 30) {
        outstanding = callback
        timeout?.cancel()
        let expected = UUID()
        token = expected
        let task = DispatchWorkItem { [weak self] in
            guard let self, self.token == expected, self.phase != .idle else { return }
            self.fail("Health sync timed out. Reconnect the watch and try again.")
        }
        timeout = task
        manager?.bleQueue.asyncAfter(deadline: .now() + timeoutSeconds, execute: task)
    }
    private func quarantineOutstanding() {
        guard let outstanding else { return }
        stalled = watch
        stalledAt = ProcessInfo.processInfo.systemUptime
        late = outstanding
    }
    // A late response from a prior Feature session drains its own operation.
    // Disk work has no ATT callback and cannot stall a new session.
    private func consume(_ callback: Callback, _ p: CBPeripheral, _ characteristic: CBCharacteristic? = nil) -> Bool {
        if p === stalled, late == callback {
            clearStalled()
            return false
        }
        // A service invalidation can be followed by a late completion for an
        // obsolete characteristic on the same still-connected peripheral.
        guard watch === p, outstanding == callback, characteristic == nil || characteristic === ch else { return false }
        outstanding = nil
        return true
    }
    private var ch:CBCharacteristic?
    // Successful protected ATT writes are evidence only for this exact live
    // peripheral and consent epoch. Never cache a permission across reconnects.
    private var verifiedSession: (peer: UUID, auth: UUID)?
    private weak var verifiedWatch: CBPeripheral?
    private weak var verifiedCharacteristic: CBCharacteristic?
    private var saveID: UUID?

    private func forgetVerification() {
        verifiedSession = nil
        verifiedWatch = nil
        verifiedCharacteristic = nil
    }

    private func verifiedMailbox(for p: CBPeripheral) -> CBCharacteristic? {
        // If `isStalled` timed out a prior ATT callback, quarantine only that late
        // callback for a bounded window instead of permanently blacklisting the peripheral.
        if let stalled {
            if p === stalled {
                guard let stalledAt, ProcessInfo.processInfo.systemUptime - stalledAt >= Self.stalledCooldownSeconds else {
                    return nil
                }
                clearStalled()
            }
        }
        guard let verifiedSession, verifiedWatch === p, verifiedSession.peer == p.identifier,
              verifiedSession.auth == HealthPhoneSync.shared.authorizationToken(p.identifier),
              let c = verifiedCharacteristic, valid(p),
              p.services?.contains(where: { service in
                  service.uuid == Self.service && service.characteristics?.contains(where: { $0 === c }) == true
              }) == true else { return nil }
        return c
    }
    private enum Phase {case idle,confirming,discoveringService,discovering,requestingCapabilities,rewinding,reading,advancing,saving,paused,acknowledging}
    private var phase=Phase.idle, token=UUID(), cursor=HealthReadCursor()
    private var authorization:UUID?
    private var pulling = false
    // Bounded aggregate diagnostics only, no health samples or record IDs.
    private var savedSingles = 0
    private var savedBatches = 0
    private var rejectedEnvelopes = 0
    private var repeatPull = false
    private var pullDeferred = false
    private var commandActive = false
    private var commandSafetyTimer: DispatchWorkItem?
    private var completions: [(Bool) -> Void] = []
    private var confirmation:(Data,(Bool)->Void)?
    private var queuedProof: (Data, (Bool) -> Void)?
    private enum Next { case rewind, read, advance, receipt(Data), waitForSave, empty }
    private var resume: Next = .rewind
    private var pullMode: HealthPullMode = .legacyStreaming
    private var largeFrames = true
    private var batchRecords = true
    private var nightStats = true
    private var observationRequested = false
    private var wakeRequested = false
    private var rewindRequestsWake = false
    private var wakeNegotiated = false
    private var observationNegotiated = false
    private var energyContextRequested = false
    private var energyContextNegotiated = false
    private var temperatureRequested = false
    private var rewindFlags: UInt8 = 0
    private var temperatureNegotiated = false
    private var lastBurstWakeAt: TimeInterval = 0
    private var skipped = false
    var isPullActive: Bool { pulling && phase != .idle }

    private func wakeLinkForPull(force: Bool = false) {
        let now = ProcessInfo.processInfo.systemUptime
        guard force || now - lastBurstWakeAt >= 8.0 else { return }
        lastBurstWakeAt = now
        manager?.adaptive.handleV1Activity(reason: .v1Traffic, onlyFromSleep: false, refreshActiveBurst: true)
    }

    /// Briefly yield background record pulls while an interactive Health command
    /// (authorize → FeatureChannel chunks → confirm) uses the shared BLE link.
    func beginCommand() {
        commandActive = true
        commandSafetyTimer?.cancel()
        let task = DispatchWorkItem { [weak self] in
            self?.endCommand()
        }
        commandSafetyTimer = task
        manager?.bleQueue.asyncAfter(deadline: .now() + 8, execute: task)
    }

    func endCommand() {
        commandSafetyTimer?.cancel()
        commandSafetyTimer = nil
        guard commandActive else { return }
        commandActive = false
        if phase == .paused, let p = watch, let c = ch, pulling, valid(p) {
            perform(resume, p, c)
        } else if phase == .idle, pulling, pullDeferred,
                  let p = manager?.connector.watchPeripheral, !isBlockedByStall(p), valid(p) {
            pullDeferred = false
            begin(p)
        }
    }

    // Serialize the encrypted proof with ATT operations. Keep the exact next
    // operation and cursor across both preflight and confirmation.
    private func perform(_ next: Next, _ p: CBPeripheral, _ c: CBCharacteristic) {
        guard valid(p) else { clear(); return }
        if let pending = queuedProof {
            queuedProof = nil
            confirmation = pending
        }
        if let (proof, _) = confirmation {
            resume = next
            phase = .confirming
            arm(.write, timeoutSeconds: 10)
            p.writeValue(proof, for:c, type:.withResponse)
            return
        }
        if commandActive, case .waitForSave = next {
            phase = .saving
            arm(nil)
            return
        }
        if commandActive {
            switch next {
            case .empty:
                if !repeatPull {
                    finish(success: !skipped)
                    return
                }
            default:
                break
            }
            resume = next
            phase = .paused
            arm(nil, timeoutSeconds: 10)
            return
        }
        switch next {
        case .rewind:
            if pulling, let authorization,
               let replay = HealthPhoneSync.shared.capabilityReplayRequest(peer: p.identifier, authorization: authorization) {
                phase = .requestingCapabilities
                arm(.write)
                p.writeValue(replay, for: c, type: .withResponse)
                return
            }
            cursor = HealthReadCursor()
            let capacity = pullMode.streaming ? p.maximumWriteValueLength(for:.withoutResponse) : nil
            observationNegotiated = false
            temperatureNegotiated = false
            energyContextNegotiated = false
            wakeNegotiated = false
            let request = HealthReadCursor.rewind(raw: HealthPhoneSync.shared.rawExportEnabled, writeCapacity: capacity, sleepV2: pullMode.sleep, largeFrames: largeFrames && pullMode.streaming, batchRecords: batchRecords && pullMode.streaming, nightStats: nightStats, sleepObservation: observationRequested, overnightTemperature: temperatureRequested, energyContext: energyContextRequested && HealthPhoneSync.shared.sleepFeaturesEnabled, wakeEvidence: wakeRequested)
            rewindRequestsWake = request.count == 5
            rewindFlags = request[1]
            phase = .rewinding
            arm(.write)
            p.writeValue(request, for:c, type:.withResponse)
        case .read:
            if pulling { wakeLinkForPull() }
            phase = .reading
            arm(.read)
            p.readValue(for:c)
        case .advance:
            phase = .advancing
            arm(.write)
            p.writeValue(cursor.next, for:c, type:.withResponse)
        case .receipt(let data):
            phase = .acknowledging
            arm(.write)
            p.writeValue(data, for:c, type:.withResponse)
        case .waitForSave:
            phase = .saving
            arm(nil)
        case .empty:
            if repeatPull {
                repeatPull = false
                perform(.rewind,p,c)
            } else {
                finish(success: !skipped)
            }
        }
    }
    // Called on bleQueue. This elides only the redundant preflight. confirm()
    // still writes the payload digest over the protected ATT mailbox every time.
    func authorize(_ id: UUID, done: @escaping (Bool) -> Void) {
        if let p = manager?.connector.watchPeripheral, p.identifier == id, verifiedMailbox(for: p) != nil {
            done(true)
            return
        }
        writeProof(Data([5]), for: id, done: done)
    }
    func confirm(_ data:Data,for id:UUID,done:@escaping(Bool)->Void){
        writeProof(Data([4])+Data(SHA256.hash(data:data).prefix(16)),for:id,done:done)
    }
    private func writeProof(_ proof:Data,for id:UUID,done:@escaping(Bool)->Void){
        guard let p = manager?.connector.watchPeripheral, !isBlockedByStall(p), p.identifier == id, valid(p) else {
            HealthPhoneSync.shared.report("Watch disconnected or session expired. Reconnect the paired watch.")
            done(false)
            return
        }
        if phase != .idle {
            guard watch === p, confirmation == nil, queuedProof == nil else {
                HealthPhoneSync.shared.report("Another watch command is pending. Try again in a moment.")
                done(false)
                return
            }
            queuedProof = (proof,done)
            // Disk I/O or paused pull isn't an outstanding ATT operation. Use that idle interval
            // for the proof; the durable receipt/read remains ordered after it.
            if (phase == .saving || phase == .paused), let c = ch {
                perform(phase == .paused ? resume : .waitForSave, p, c)
            }
            return
        }
        confirmation = (proof,done)
        begin(p)
    }
    private func fail(_ reason: String) {
        manager?.logMessage("Health mailbox: " + reason)
        HealthPhoneSync.shared.report(reason)
        clear()
    }
    private func begin(_ p: CBPeripheral) {
        watch = p
        authorization = HealthPhoneSync.shared.authorizationToken(p.identifier)
        guard authorization != nil else { fail("Health sync is off on the iPhone."); return }
        pullMode = HealthPhoneSync.shared.sleepFeaturesEnabled ? .sleepStreaming : .legacyStreaming
        nightStats = true
        observationRequested = pullMode.sleep && pullMode.streaming
        wakeRequested = observationRequested
        temperatureRequested = observationRequested
        energyContextRequested = observationRequested
        observationNegotiated = false
        guard valid(p) else { clear(); return }
        if pulling { wakeLinkForPull(force: true) }
        if let c = verifiedMailbox(for: p) { start(p,c) }
        else { forgetVerification(); resolve(p, completed: false) }
    }
    private func resolve(_ p: CBPeripheral, completed: Bool) {
        let service = p.services?.first { $0.uuid == Self.service }
        let mailbox = service?.characteristics?.first { $0.uuid == Self.mailbox }
        switch HealthDiscovery.next(service: service != nil, characteristic: mailbox != nil, completed: completed) {
        case .service:
            phase = .discoveringService
            arm(.services)
            p.discoverServices([Self.service])
        case .characteristic:
            guard let service else { clear(); return }
            phase = .discovering
            arm(.characteristics)
            p.discoverCharacteristics([Self.mailbox], for: service)
        case .ready:
            guard let mailbox else { clear(); return }
            start(p, mailbox)
        case .unavailable:
            fail("Watch Health service unavailable. Open Loxis on the watch and retry.")
        }
    }
    func discoveredServices(_ p: CBPeripheral, _ error: Swift.Error?) -> Bool {
        guard consume(.services,p), phase == .discoveringService else { return false }
        if valid(p), error == nil {
            resolve(p, completed: true)
        } else {
            fail("Watch Health service discovery failed. Reconnect the watch.")
        }
        return true
    }
    private func valid(_ w:CBPeripheral)->Bool {
        guard let m=manager,m.shouldRun,m.connector.watchPeripheral===w,w.state == .connected,
              let current=HealthPhoneSync.shared.authorizationToken(w.identifier), (authorization == nil || current==authorization),
              m.featureChannel.activeFileControlRoute(generation:m.sessionGeneration)?.peer==w.identifier else {return false}
        return true
    }
    func clear() {
        quarantineOutstanding()
        forgetVerification()
        finish(success: false)
    }

    private func finish(success: Bool) {
        let callbacks = completions
        completions.removeAll()
        if pulling, let authorization {
            manager?.logMessage("Health pull finished: success=\(success) singles=\(savedSingles) batches=\(savedBatches) rejected=\(rejectedEnvelopes)")
            HealthPhoneSync.shared.pullFinished(authorization, success: success)
        }
        savedSingles = 0
        savedBatches = 0
        rejectedEnvelopes = 0
        pulling = false
        pullDeferred = false
        commandActive = false
        commandSafetyTimer?.cancel()
        commandSafetyTimer = nil
        saveID = nil
        repeatPull = false
        timeout?.cancel()
        timeout = nil
        outstanding = nil
        resume = .rewind
        pullMode = .legacyStreaming
        largeFrames = true
        batchRecords = true
        observationRequested = false
        observationNegotiated = false
        energyContextRequested = false
        energyContextNegotiated = false
        temperatureRequested = false
        temperatureNegotiated = false
        rewindFlags = 0
        wakeRequested = false
        rewindRequestsWake = false
        wakeNegotiated = false
        lastBurstWakeAt = 0
        skipped = false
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
    func disconnect(_ p: CBPeripheral) {
        if p === verifiedWatch { forgetVerification() }
        if p === watch { clear() }
        if p === stalled { clearStalled() }
    }
    func sessionEnded() { clear() }
    // Only called on bleQueue. Join an active pull, or wait for the current
    // command proof to finish before touching its characteristic.
    func start(_ id: UUID, completion: ((Bool) -> Void)? = nil) -> Bool {
        guard let p = manager?.connector.watchPeripheral, !isBlockedByStall(p), p.identifier == id,
              valid(p), let consent = HealthPhoneSync.shared.authorizationToken(id),
              phase == .idle || watch === p else { return false }
        if let completion { completions.append(completion) }
        if !pulling {
            pulling = true
            manager?.logMessage("Health pull started")
            HealthPhoneSync.shared.pullStarted(consent)
        } else if phase == .reading || phase == .confirming {
            // A new commit can race an outstanding empty read.
            repeatPull = true
        }
        if phase == .idle {
            if commandActive { pullDeferred = true }
            else { begin(p) }
        }
        return true
    }
    func discovered(_ p:CBPeripheral,_ s:CBService,_ error:Swift.Error?) {
        guard s.uuid == Self.service, consume(.characteristics,p), phase == .discovering else {return}
        guard valid(p),error==nil,let c=s.characteristics?.first(where:{$0.uuid==Self.mailbox}) else {fail("Watch Health mailbox unavailable. Reconnect the watch.");return}
        start(p,c)
    }
    private func start(_ p:CBPeripheral,_ c:CBCharacteristic){
        guard c.properties.contains(.read),c.properties.contains(.write),p.maximumWriteValueLength(for:.withResponse)>=17 else {clear();return}
        ch = c
        perform(.rewind,p,c)
    }
    func written(_ p:CBPeripheral,_ c:CBCharacteristic,_ e:Swift.Error?) {
        guard consume(.write,p,c) else { return }
        guard valid(p), let authorization else { clear(); return }
        if e == nil {
            verifiedSession = (p.identifier, authorization)
            verifiedWatch = p
            verifiedCharacteristic = c
        } else {
            forgetVerification()
        }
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
            let proofKind = confirmation?.0.first
            let done = confirmation?.1
            confirmation = nil
            let ok = valid(p)
            if ok && pulling {
                if proofKind == 5 && commandActive && queuedProof == nil {
                    // Preflight succeeded for an interactive command; let FeatureChannel
                    // send its frame before resuming background pull reads.
                    phase = .paused
                    arm(nil, timeoutSeconds: 10)
                } else {
                    perform(resume, p, c)
                }
            }
            else if ok { finish(success: true) }
            else { clear() }
            done?(ok)
            return
        }
        guard valid(p) else { clear(); return }
        if phase == .requestingCapabilities {
            if let error = e as NSError? {
                guard error.domain == CBATTErrorDomain,
                      [CBATTError.Code.unlikelyError, .requestNotSupported, .invalidAttributeValueLength]
                        .contains(where: { $0.rawValue == error.code }) else {
                    fail("Watch rejected the capability refresh. Check the paired device and retry.")
                    return
                }
                // Legacy watches may reject the additive opcode. Never downgrade
                // encryption or authorization errors; normal protected rewind follows.
                HealthPhoneSync.shared.capabilityReplayUnsupported(peer: p.identifier, authorization: authorization)
            }
            perform(.rewind, p, c)
            return
        }
        // Older watches do not recognize the five-byte rewind. Remove only its extension;
        // never retry a security error or drop an already supported feature.
        if phase == .rewinding, rewindRequestsWake, let error = e as NSError?, error.domain == CBATTErrorDomain,
           HealthObservationFraming.retryWithoutObservation(attCode: error.code) {
            wakeRequested = false
            perform(.rewind, p, c)
            return
        }
        // Drop the newest rejected flag first on the same protected rewind.
        if phase == .rewinding, let error = e as NSError?, error.domain == CBATTErrorDomain,
           let flag = HealthObservationFraming.downgradeFlag(in: rewindFlags, attCode: error.code) {
            if flag == HealthReadCursor.energyContextFlag { energyContextRequested = false }
            else if flag == HealthReadCursor.overnightTemperatureFlag { temperatureRequested = false }
            else { observationRequested = false }
            perform(.rewind, p, c)
            return
        }
        if phase == .rewinding, nightStats, pullMode.sleep, let error = e as NSError?,
           error.domain == CBATTErrorDomain,
           [CBATTError.Code.unlikelyError, .requestNotSupported, .invalidAttributeValueLength].contains(where: { $0.rawValue == error.code }) {
            nightStats = false
            observationRequested = false
            observationNegotiated = false
            perform(.rewind, p, c)
            return
        }
        if phase == .rewinding, batchRecords, pullMode.streaming, let error = e as NSError?,
           error.domain == CBATTErrorDomain, error.code == CBATTError.Code.unlikelyError.rawValue {
            // An older watch rejects flag bit 8 (batchRecords). Fall back cleanly to 1-record streaming.
            batchRecords = false
            perform(.rewind, p, c)
            return
        }
        if phase == .rewinding, largeFrames, pullMode.streaming, let error = e as NSError?,
           error.domain == CBATTErrorDomain, error.code == CBATTError.Code.unlikelyError.rawValue {
            // An older watch rejects flag bit 4. Fall back cleanly to 176-byte streaming.
            largeFrames = false
            perform(.rewind, p, c)
            return
        }
        if phase == .rewinding, let fallback = pullMode.fallback, let error = e as NSError?,
           error.domain == CBATTErrorDomain,
           [CBATTError.Code.unlikelyError, .requestNotSupported, .invalidAttributeValueLength].contains(where: { $0.rawValue == error.code }) {
            // A framing downgrade never changes the protected transport or pin.
            // Never retry an authorization/encryption error as legacy framing.
            pullMode = fallback
            observationRequested = false
            observationNegotiated = false
            perform(.rewind,p,c)
            return
        }
        guard e == nil else { fail("Watch transfer interrupted. Retry sync."); return }
        if phase == .rewinding {
            // No observation is accepted until the corresponding extended ATT write succeeds.
            energyContextNegotiated = rewindFlags & 0x92 == 0x92 && HealthPhoneSync.shared.sleepFeaturesEnabled
            temperatureNegotiated = rewindFlags & HealthReadCursor.overnightTemperatureFlag != 0
            observationNegotiated = rewindFlags & 0x20 != 0
            wakeNegotiated = rewindRequestsWake && observationNegotiated && HealthPhoneSync.shared.sleepFeaturesEnabled
        }
        perform(.read,p,c)
    }

    func read(_ p:CBPeripheral,_ c:CBCharacteristic,_ e:Swift.Error?) {
        guard consume(.read,p,c), phase == .reading else { return }
        guard e == nil, valid(p), let frame = c.value else { clear(); return }
        if frame == Data([0]) {
            guard cursor.buffer.isEmpty else { fail("Incomplete health record. Retry sync."); return }
            perform(.empty,p,c)
            return
        }
        repeatPull = false
        guard let complete = try? cursor.accept(frame) else { fail("Invalid health transfer. Retry sync."); return }
        if !complete {
            perform(pullMode.streaming ? .read : .advance,p,c)
            return
        }
        phase = .saving
        arm(nil)
        let t = UUID()
        saveID = t
        guard let queue = manager?.bleQueue, let authorization else { clear(); return }
        let envelope = cursor.buffer
        let wasBatch = batchRecords && pullMode.streaming
        HealthPhoneSync.shared.receiveBatch(envelope,from:p.identifier,expectedAuthorization:authorization,negotiatedSleep:pullMode.sleep,negotiatedObservation:observationNegotiated,negotiatedTemperature:temperatureNegotiated,negotiatedEnergyContext:energyContextNegotiated,negotiatedWakeEvidence:wakeNegotiated) { [weak self,weak p,weak c] result in
            queue.async(execute: DispatchWorkItem { [weak self,weak p,weak c] in
                guard let self, let p, let c, self.saveID == t, self.watch === p, self.ch === c else { return }
                self.saveID = nil
                guard self.valid(p) else { self.clear(); return }
                let receipt: Data
                switch result {
                case .savedSingle(let id):
                    self.savedSingles += 1
                    guard let u = UUID(uuidString:id) else { self.clear(); return }
                    var bytes = u.uuid
                    receipt = Data([2]) + withUnsafeBytes(of:&bytes) { Data($0) }
                case .savedBatch:
                    self.savedBatches += 1
                    receipt = Data([7]) + Data(SHA256.hash(data:envelope).prefix(16))
                case .rejected(let count):
                    self.rejectedEnvelopes += 1
                    if wasBatch {
                        // Fall back to single-record mode on any batch rejection (including JSON
                        // decode failures with count == 0) so 0x06 is only sent in single-record mode.
                        self.batchRecords = false
                        self.cursor = HealthReadCursor()
                        if self.phase == .confirming {
                            self.resume = .rewind
                        } else {
                            self.perform(.rewind, p, c)
                        }
                        return
                    }
                    _ = count
                    HealthPhoneSync.shared.report("A rejected record was left on the watch.")
                    guard self.pullMode.streaming else { self.clear(); return }
                    self.skipped = true
                    receipt = Data([6]) + Data(SHA256.hash(data:envelope).prefix(16))
                case .unavailable:
                    self.fail("Could not save health data. Unlock iPhone and check available storage.")
                    return
                }
                self.cursor = HealthReadCursor()
                if self.phase == .confirming {
                    // Proof won the race. Its write callback will send this receipt.
                    self.resume = .receipt(receipt)
                } else {
                    self.perform(.receipt(receipt),p,c)
                }
            })
        }
    }
}
#endif
