#if os(iOS)
import CoreBluetooth
import Foundation

/// Transport and worker callbacks run on the peripheral manager's delegate queue.
/// Event completions report queue admission. Request completions report the peer response or a local failure.
public final class FeatureChannel {
    static let serviceID = CBUUID(string: "AC6E85A1-D3CF-4B2A-A915-42A71F3CB0A0")
    static let inputID = CBUUID(string: "AC6E85A2-D3CF-4B2A-A915-42A71F3CB0A0")
    static let outputID = CBUUID(string: "AC6E85A3-D3CF-4B2A-A915-42A71F3CB0A0")

    public struct Connection: Equatable {
        public let connected: Bool
        public let agreedFeatures: FeatureMask
    }

    public typealias StatusCompletion = (FeatureStatus) -> Void
    public typealias QuietCompletion = (FeatureQuietAck) -> Void

    private enum Phase { case idle, ready, active }

    private struct Outbound {
        let type: FeatureFrameType
        let payload: Data
        let requestId: UInt16
        let window: FeatureDispatchWindow?
        let deadline: TimeInterval
    }

    private struct Transfer {
        let frame: FeatureFrame
        let deadline: TimeInterval
        let window: FeatureDispatchWindow?
        var started = false
        var cursor = FeatureSendCursor()
        var awaitingAck = false
        var waitingForPlatform = false
        var charged = false
        var wide = false
    }

    private final class ReplyState {
        // Accessed only on the channel queue.
        var replied = false
    }

    var matchesWatch: (UUID) -> Bool = { _ in false }
    // The owner may promote first-use encrypted subscribers only after the
    // complete READY acknowledgement, never on plaintext KeepAlive traffic.
    var confirmFeaturePeer: ((UUID) -> Bool)?
    var canUseLink: () -> Bool = { false }
    var isInternetIdle: (TimeInterval) -> Bool = { _ in false }
    private let queue: DispatchQueue
    private let supportedFeatures: FeatureMask
    private var rxLimits = FeatureLimits()
    private var txLimits = FeatureLimits()
    private var fragments = FeatureFragments()
    private var tx = FeatureTxQueue<Outbound>()
    private var transfer: Transfer?
    private var requests = FeatureRequests<(FeaturePayload?) -> Void>()
    private var phase = Phase.idle
    private var sessionToken = UUID()
    private var pendingAsyncReplies = 0
    private var agreed: FeatureMask = []
    private var attempt = FeatureAttempt()
    private var rxSequence = FeatureReceiveSequence()
    private var txSequence: UInt64 = 1
    // The indication subscription belongs to the BLE link and can span multiple sessions.
    struct Subscriber {
        let identifier: UUID
        let maximumUpdateValueLength: Int
        let encryptedSubscribers: () -> [UUID]
        let indicate: (Data) -> Bool
    }
    private var peer: Subscriber?
    private var wake: DispatchWorkItem?
    private weak var manager: CBPeripheralManager?
    private var service: CBMutableService?
    private var input: CBMutableCharacteristic?
    private var output: CBMutableCharacteristic?
    private var enabled = false
    private var registrationAttempted = false
    private var registrationWaitEnded = false
    var isConnected: Bool { phase == .active }
    var isWaitingForHello: Bool { enabled && phase == .idle }
    func activeFileControlRoute(generation: Int) -> FileControlRoute? {
        guard phase == .active, let peer, isAllowed(peer) else { return nil }
        return FileControlRoute(peer: peer.identifier, epoch: sessionToken, generation: generation)
    }
    var isWaitingForServiceRegistration: Bool { service != nil && !enabled && !registrationWaitEnded }
    private var observers: [UUID: (Connection) -> Void] = [:]
    private var findHandler: ((FeatureFind, @escaping StatusCompletion) -> Void)?
    private var findStopHandler: (() -> Void)?
    private var notificationHandler: ((FeatureNotification, @escaping StatusCompletion) -> Void)?
    private var clipboardHandler: ((FeatureClipboard, @escaping StatusCompletion) -> Void)?
    private var quietHandler: ((FeatureQuietState, Bool, @escaping QuietCompletion) -> Void)?
    var authorizeHealth: ((UUID,@escaping(Bool)->Void)->Void)?
    var confirmHealth: ((Data,UUID,@escaping(Bool)->Void)->Void)?
    var beginHealthCommand: (() -> Void)?
    var endHealthCommand: (() -> Void)?
    var isHealthWatch:(UUID)->Bool = {_ in false}
    private var publishedHealthPeer:UUID?
    var healthSessionEnded: (() -> Void)?
    var healthReady: ((UUID)->Bool)?
    private var lastAttTxTime: TimeInterval = 0
    private var lastAttRefillLimited = false
    // A watch stages one command digest. Keep the complete preflight → chunks
    // → protected confirmation transaction together, even on consecutive taps.
    // No record transfer uses this FIFO, so a large pull cannot hold the queue.
    private var healthCommandActive = false
    private var healthCommands: [() -> Void] = []

    private func pumpHealthCommands() {
        guard !healthCommandActive, !healthCommands.isEmpty else { return }
        healthCommandActive = true
        healthCommands.removeFirst()()
    }

    func healthConnected() {
        guard phase == .active, agreed.contains(.health), let p = peer,
              isAllowed(p), isHealthWatch(p.identifier) else {
            if publishedHealthPeer != nil {
                publishedHealthPeer = nil
                HealthPhoneSync.shared.connected(nil)
                healthSessionEnded?()
            }
            return
        }
        guard publishedHealthPeer != p.identifier else { return }
        if publishedHealthPeer != nil {
            publishedHealthPeer = nil
            HealthPhoneSync.shared.connected(nil)
            healthSessionEnded?()
        }
        publishedHealthPeer = p.identifier
        let token = sessionToken
        HealthPhoneSync.shared.connected(p.identifier) { [weak self] data, authorization, done in
            guard let queue = self?.queue else { done(false); return }
            queue.async { [weak self] in
                guard let self, self.healthCommands.count < 8 else { done(false); return }
                func valid() -> Bool {
                    self.sessionToken == token && self.phase == .active && self.agreed.contains(.health) &&
                    self.peer?.identifier == p.identifier && self.publishedHealthPeer == p.identifier &&
                    self.isAllowed(p) && self.isHealthWatch(p.identifier) &&
                    HealthPhoneSync.shared.authorizationToken(p.identifier) == authorization
                }
                guard valid() else { done(false); return }
                self.healthCommands.append {
                    self.beginHealthCommand?()
                    func finish(_ ok: Bool) {
                        self.endHealthCommand?()
                        done(ok && valid())
                        self.healthCommandActive = false
                        self.pumpHealthCommands()
                    }
                    func part(_ at: Int) {
                        guard valid() else { finish(false); return }
                        let end = min(at + 120, data.count)
                        let flags = UInt8((at == 0 ? 1 : 0) | (end == data.count ? 2 : 0))
                        let chunk = Data([flags, UInt8(truncatingIfNeeded: at), UInt8(at >> 8)]) + data.subdata(in: at..<end)
                        self.sendStatus(.health, chunk, window: FeatureDispatchWindow(canStart: valid)) { status in
                            guard status == .ok, valid() else { finish(false); return }
                            if end < data.count { part(end); return }
                            guard let confirm = self.confirmHealth else { finish(false); return }
                            confirm(data, p.identifier, finish)
                        }
                    }
                    guard valid(), let authorize = self.authorizeHealth else { finish(false); return }
                    authorize(p.identifier) { ok in
                        if ok { part(0) } else { finish(false) }
                    }
                }
                self.pumpHealthCommands()
            }
        }
    }
    private var batteryHandler: ((FeatureBattery) -> Void)?

    public init(queue: DispatchQueue, supportedFeatures: FeatureMask = .all) {
        self.queue = queue
        self.supportedFeatures = supportedFeatures.intersection(.all)
    }

    @discardableResult
    public func observeConnection(_ observer: @escaping (Connection) -> Void) -> UUID {
        let id = UUID()
        queue.async {
            self.observers[id] = observer
            observer(self.connection)
        }
        return id
    }

    public func removeConnectionObserver(_ id: UUID) {
        queue.async { self.observers.removeValue(forKey: id) }
    }

    public func onFind(_ handler: ((FeatureFind, @escaping StatusCompletion) -> Void)?) {
        queue.async { self.findHandler = handler }
    }

    public func onFindStop(_ handler: (() -> Void)?) {
        queue.async { self.findStopHandler = handler }
    }

    public func onNotification(_ handler: ((FeatureNotification, @escaping StatusCompletion) -> Void)?) {
        queue.async { self.notificationHandler = handler }
    }

    public func onClipboardPush(_ handler: ((FeatureClipboard, @escaping StatusCompletion) -> Void)?) {
        queue.async { self.clipboardHandler = handler }
    }

    /// The second argument is true for a request and false for a snapshot.
    public func onQuietState(_ handler: ((FeatureQuietState, Bool, @escaping QuietCompletion) -> Void)?) {
        queue.async { self.quietHandler = handler }
    }

    public func onBattery(_ handler: ((FeatureBattery) -> Void)?) {
        queue.async { self.batteryHandler = handler }
    }

    public func find(_ value: FeatureFind, window: FeatureDispatchWindow?, completion: @escaping StatusCompletion) {
        sendStatus(.find, value.bytes, window: window, completion: completion)
    }

    public func findStop(completion: StatusCompletion? = nil) {
        sendEvent(.findStop, Data(), completion: completion)
    }

    public func dismiss(_ value: FeatureDismiss, completion: @escaping StatusCompletion) {
        sendStatus(.dismiss, value.bytes, completion: completion)
    }

    public func clipboardPush(_ value: FeatureClipboard, completion: @escaping StatusCompletion) {
        sendStatus(.clipboardPush, value.bytes, completion: completion)
    }

    public func quietState(_ value: FeatureQuietState, completion: @escaping QuietCompletion) {
        queue.async {
            self.sendRequest(.quietState, value.bytes, failure: { status in
                completion(FeatureQuietAck(status: status, effectiveQuietEnabled: value.quietEnabled))
            }, response: { payload in
                if case .quietAck(let ack)? = payload { completion(ack) }
            })
        }
    }

    public func notificationFilters(_ request: FeatureFilterRequest,
                                    completion: @escaping (FeatureStatus, FeatureFilterPage?) -> Void) {
        queue.async {
            self.sendRequest(.filterRequest, request.bytes, failure: { completion($0, nil) }) { payload in
                guard case .filterReply(let status, let page)? = payload,
                      status != .ok || request.accepts(page) else {
                    completion(.invalid, nil)
                    return
                }
                completion(status, page)
            }
        }
    }

    /// Percentage byte plus optional charging state byte (0 unplugged, 1 charging, 2 full, 255 unknown).
    public func phoneBattery(_ level: Int?, chargingState: UInt8? = nil, maySend: @escaping () -> Bool = { true },
                             completion: StatusCompletion? = nil) {
        queue.async {
            if let level, !(0...100).contains(level) {
                completion?(.invalid)
                return
            }
            if let chargingState, chargingState > 2, chargingState != 255 {
                completion?(.invalid)
                return
            }
            var payload = Data([UInt8(level ?? 255)])
            if self.agreed.contains(.phoneBatteryState), let chargingState {
                payload.append(chargingState)
            }
            let status = self.enqueue(.phoneBattery, payload, requestId: 0,
                                      window: FeatureDispatchWindow(canStart: maySend))
            completion?(status)
            self.pump()
        }
    }

    public func quietSnapshot(_ value: FeatureQuietState, completion: StatusCompletion? = nil) {
        sendEvent(.quietState, value.bytes, completion: completion)
    }

    private var now: TimeInterval { ProcessInfo.processInfo.systemUptime }

    private var connection: Connection {
        Connection(connected: phase == .active, agreedFeatures: phase == .active ? agreed : [])
    }

    public var onLog: ((String) -> Void)?

    private func publishConnection() {
        let state = connection
        onLog?(state.connected ? "FeatureChannel connected" : "FeatureChannel disconnected")
        for observer in observers.values { observer(state) }
    }

    func installIfNeeded(on manager: CBPeripheralManager) {
        guard !registrationAttempted else { return }
        let service = registerPendingService()
        self.manager = manager
        manager.add(service)
    }

    @discardableResult
    func registerPendingService() -> CBMutableService {
        registrationAttempted = true
        let service = CBMutableService(type: Self.serviceID, primary: true)
        let input = CBMutableCharacteristic(type: Self.inputID, properties: [.write], value: nil,
                                            permissions: [.writeEncryptionRequired])
        // CoreBluetooth owns the CCCD for indicate characteristics.
        let output = CBMutableCharacteristic(type: Self.outputID, properties: [.indicate, .indicateEncryptionRequired],
                                             value: nil, permissions: [])
        service.characteristics = [input, output]
        self.service = service
        self.input = input
        self.output = output
        return service
    }

    func stopWaitingForServiceRegistration() {
        registrationWaitEnded = true
    }

    func didAdd(_ service: CBService, error: Error?) -> Bool {
        guard service === self.service else { return false }
        if error == nil {
            enabled = true
        } else {
            resetService()
            registrationAttempted = true
        }
        return true
    }

    static func restorationFailure(_ service: CBMutableService) -> String? {
        guard service.uuid == serviceID else { return "unexpected service UUID" }
        guard service.isPrimary else { return "service is not primary" }
        guard let characteristics = service.characteristics else { return "missing characteristics" }
        guard characteristics.count == 2 else { return "characteristic count=\(characteristics.count)" }
        guard let input = characteristics.first(where: { $0.uuid == inputID }) as? CBMutableCharacteristic
        else { return "missing or immutable input" }
        guard let output = characteristics.first(where: { $0.uuid == outputID }) as? CBMutableCharacteristic
        else { return "missing or immutable output" }
        guard input.properties.contains(.write) else { return "missing write property" }
        guard input.permissions.contains(.writeEncryptionRequired) else { return "missing writeEncryptionRequired" }
        guard output.properties.contains(.indicate) else { return "missing indicate property" }
        guard output.properties.contains(.indicateEncryptionRequired) else { return "missing indicateEncryptionRequired" }
        return nil
    }

    static func canRestore(_ service: CBMutableService) -> Bool {
        restorationFailure(service) == nil
    }

    func hasRegistration(on owner: CBPeripheralManager) -> Bool {
        guard manager === owner, enabled, let service else { return false }
        if let reason = Self.restorationFailure(service) {
            onLog?("Feature GATT registration no longer valid: \(reason)")
            return false
        }
        return true
    }

    func restore(_ service: CBMutableService, on manager: CBPeripheralManager) -> Bool {
        if let reason = Self.restorationFailure(service) {
            onLog?("Feature GATT restoration rejected: \(reason)")
            return false
        }
        guard let input = service.characteristics?.first(where: { $0.uuid == Self.inputID }) as? CBMutableCharacteristic,
              let output = service.characteristics?.first(where: { $0.uuid == Self.outputID }) as? CBMutableCharacteristic else { return false }
        resetService()
        self.manager = manager
        self.service = service
        self.input = input
        self.output = output
        enabled = true
        registrationAttempted = true
        return true
    }

    func resetLink() {
        endSession()
        attempt = FeatureAttempt()
    }

    func resetService() {
        resetLink()
        enabled = false
        registrationAttempted = false
        registrationWaitEnded = false
        service = nil
        input = nil
        output = nil
        manager = nil
    }

    func endSession() {
        let wasActive = phase == .active
        if publishedHealthPeer != nil { publishedHealthPeer=nil;HealthPhoneSync.shared.connected(nil);healthSessionEnded?() }
        phase = .idle
        sessionToken = UUID()
        pendingAsyncReplies = 0
        agreed = []
        peer = nil
        tx.clear()
        transfer = nil
        fragments = FeatureFragments()
        wake?.cancel()
        wake = nil
        rxSequence = FeatureReceiveSequence()
        txSequence = 1
        lastAttTxTime = 0
        lastAttRefillLimited = false
        let completions = requests.clear()
        if wasActive { publishConnection() }
        for completion in completions { completion(nil) }
    }

    func unsubscribed(_ central: CBCentral, characteristic: CBCharacteristic) {
        guard characteristic === output else { return }
        recordLinkLoss(.indicationsUnsubscribed, peerID: central.identifier)
        if central.identifier == peer?.identifier { endSession() }
    }

    func recordLinkLoss(_ event: FeatureAttempt.LinkLoss, peerID: UUID) {
        if attempt.recordLoss(event, peerID: peerID, at: now) {
            onLog?("Feature retry delay cleared after Watch disconnect and indication unsubscribe")
        }
    }

    func validatePeer() {
        if let peer, !isAllowed(peer) { endSession() }
    }

    func receive(_ request: CBATTRequest) -> CBATTError.Code {
        guard request.characteristic === input, let output, let manager else { return .writeNotPermitted }
        let central = request.central
        let subscriber = Subscriber(identifier: central.identifier, maximumUpdateValueLength: central.maximumUpdateValueLength,
            encryptedSubscribers: { output.subscribedCentrals?.map(\.identifier) ?? [] },
            indicate: { [weak manager] value in
                manager?.updateValue(value, for: output, onSubscribedCentrals: [central]) ?? false
            })
        return receive(request.value, offset: request.offset, from: subscriber)
    }

    func receive(_ data: Data?, offset: Int, from central: Subscriber) -> CBATTError.Code {
        let time = now
        guard enabled, central.maximumUpdateValueLength >= 20, isAllowed(central) else { return .writeNotPermitted }
        cancelUnstartedTransfer(at: time)
        if expired(at: time) { fail(at: time) }
        guard offset == 0, let value = data,
              (2...(agreed.contains(.clipboardParts) ? 141 : 20)).contains(value.count) else {
            if peer != nil { fail(at: time) }
            return offset == 0 ? .invalidAttributeValueLength : .invalidOffset
        }

        if value.first == 0xFF {
            guard var current = transfer, current.awaitingAck,
                  let finished = try? current.cursor.acknowledge(value, frameSize: current.frame.header.frameSize, wide: current.wide) else {
                if peer != nil { fail(at: time) }
                return .unlikelyError
            }
            current.awaitingAck = false
            if finished {
                transfer = nil
                if phase == .ready {
                    guard confirmFeaturePeer?(central.identifier) ?? true else {
                        fail(at: time)
                        return .writeNotPermitted
                    }
                    phase = .active
                    healthConnected()
                    publishConnection()
                } else {
                    if current.frame.header.type.reply != nil {
                        requests.sent(current.frame.header.requestId, now: time)
                    }
                }
            } else {
                transfer = current
            }
            return .success
        }

        let header = value.first == 0 ? (try? FeatureHeader(Data(value.dropFirst()))) : nil
        let hello = header?.type == .hello && fragments.deadline == nil
        guard canUseLink() else { return .insufficientResources }
        if hello {
            guard attempt.canStart(at: time) else { return .insufficientResources }
        } else {
            guard phase == .active else { return .writeNotPermitted }
            // Once a first fragment is accepted, finish the frame even if internet traffic resumes.
            if let header, !header.type.passesTrafficGate(internetIsIdle: { isInternetIdle(time) }) {
                return .insufficientResources
            }
        }

        do {
            for completion in requests.expire(time) { completion(nil) }
            if hello {
                let start = try FeatureFrame(Data(value.dropFirst()))
                let payload = try FeatureNegotiation.ready(
                    for: Data(start.bytes.dropFirst(FeatureHeader.size)), supported: supportedFeatures
                )
                guard rxLimits.frame(start.header, now: time) else { return .insufficientResources }
                endSession()
                peer = central
                agreed = try FeatureNegotiation.agreed(from: payload, offered: supportedFeatures)
                phase = .ready
                rxLimits.resetBattery(fast: agreed.contains(.fastWatchBattery))
                let ready = try makeFrame(.ready, payload, sequence: 0, requestId: 0)
                transfer = Transfer(frame: ready, deadline: time + FeatureAttempt.timeout, window: nil)
            } else {
                if let header {
                    guard fragments.deadline == nil, rxSequence.expects(header),
                          header.type.allows(fromWatch: true, mask: agreed) else { throw FeatureChannelError.invalid }
                    if header.type.reply != nil, header.requestId != 0,
                       !tx.hasRoom(inFlight: transfer != nil, reserved: pendingAsyncReplies) {
                        return .insufficientResources
                    }
                    guard rxLimits.frame(header, now: time) else { return .insufficientResources }
                }
                if let bytes = try fragments.append(value, now: time, wideClipboard: agreed.contains(.clipboardParts), admit: { _ in }) {
                    let frame = try FeatureFrame.parseIncoming(bytes)
                    rxSequence.advance()
                    try dispatch(frame)
                }
            }
            return .success
        } catch {
            fail(at: time)
            return .unlikelyError
        }
    }

    private func isAllowed(_ central: Subscriber) -> Bool {
        FeaturePeerGuard.allows(central.identifier,
                               encryptedSubscribers: central.encryptedSubscribers(),
                               matchesWatch: matchesWatch(central.identifier), pinned: peer?.identifier)
    }

    private func dispatch(_ frame: FeatureFrame) throws {
        let id = frame.header.requestId
        func reply(_ type: FeatureFrameType, _ payload: Data) throws {
            guard enqueue(type, payload, requestId: id) == .ok else { throw FeatureChannelError.invalid }
        }
        let encodeStatus: (FeatureStatus) -> Data = { Data([$0.rawValue]) }
        switch frame.payload {
        case .find(let value):
            if !value.isValid {
                try reply(.findResult, encodeStatus(.invalid))
            } else if let findHandler {
                findHandler(value, asyncReply(.findResult, requestId: id, encode: encodeStatus))
            } else {
                try reply(.findResult, encodeStatus(.unavailable))
            }
        case .health(let b):
            let ok=b==Data([0]) && peer.map { isAllowed($0) && HealthPhoneSync.shared.allowed($0.identifier) && healthReady?($0.identifier)==true } == true
            try reply(.healthReply,encodeStatus(ok ? .ok : .denied))
        case .findStop: findStopHandler?()
        case .notification(let value):
            if let notificationHandler {
                notificationHandler(value, asyncReply(.notificationAck, requestId: id, encode: encodeStatus))
            } else {
                try reply(.notificationAck, encodeStatus(.unavailable))
            }
        case .clipboardPush(let value):
            if (value.part == nil && value.text.isEmpty) || (value.part != nil && !agreed.contains(.clipboardParts)) {
                try reply(.clipboardAck, encodeStatus(.invalid))
            } else if let clipboardHandler {
                clipboardHandler(value, asyncReply(.clipboardAck, requestId: id, encode: encodeStatus))
            } else {
                try reply(.clipboardAck, encodeStatus(.unavailable))
            }
        case .quietState(let value):
            if let quietHandler {
                quietHandler(value, id != 0, asyncReply(.quietAck, requestId: id, encode: { $0.bytes }))
            } else if id != 0 {
                try reply(.quietAck, FeatureQuietAck(status: .unavailable, effectiveQuietEnabled: value.quietEnabled).bytes)
            }
        case .battery(let value): batteryHandler?(value)
        case .status, .quietAck, .filterReply: requests.match(id, reply: frame.header.type)?(frame.payload)
        default: throw FeatureChannelError.invalid
        }
    }

    private func asyncReply<Value>(_ type: FeatureFrameType, requestId: UInt16,
                                  encode: @escaping (Value) -> Data) -> (Value) -> Void {
        guard requestId != 0 else { return { _ in } }
        let token = sessionToken
        let state = ReplyState()
        pendingAsyncReplies += 1
        return { [weak self] value in
            self?.queue.async { [weak self] in
                guard let self, self.sessionToken == token, self.phase == .active, !state.replied else { return }
                state.replied = true
                // The queued reply takes the slot reserved for this handler.
                self.pendingAsyncReplies -= 1
                guard self.enqueue(type, encode(value), requestId: requestId) == .ok else {
                    self.fail(at: self.now)
                    return
                }
                self.pump()
            }
        }
    }

    private func makeFrame(_ type: FeatureFrameType, _ payload: Data, sequence: UInt32,
                           requestId: UInt16) throws -> FeatureFrame {
        let header = try FeatureHeader(type: type, sequence: sequence, requestId: requestId, payloadLength: payload.count)
        return try FeatureFrame(header: header, payload: payload)
    }

    // Called only on this delegate queue. Bind the encrypted indication to
    // the exact authenticated route, not the legacy KeepAlive characteristic.
    func supportsDirectFileDrop(route: FileControlRoute, generation: Int) -> Bool {
        agreed.contains(.directFileDrop) && activeFileControlRoute(generation: generation) == route
    }

    func sendDirectFileDrop(_ payload: Data, route: FileControlRoute, generation: Int,
                            isGrantCurrent: @escaping () -> Bool) -> Bool {
        guard supportsDirectFileDrop(route: route, generation: generation) else { return false }
        let deadline = now + 12
        let window = FeatureDispatchWindow(canStart: { [weak self] in
            self?.activeFileControlRoute(generation: generation) == route && isGrantCurrent()
        }, deadline: deadline)
        guard enqueue(.directFileDrop, payload, requestId: 0, window: window) == .ok else { return false }
        pump()
        return true
    }

    private func enqueue(_ type: FeatureFrameType, _ payload: Data, requestId: UInt16,
                         window: FeatureDispatchWindow? = nil) -> FeatureStatus {
        guard phase == .active, txSequence <= UInt64(UInt32.max), type.allows(fromWatch: false, mask: agreed) else {
            return .unavailable
        }
        guard canStart(window, at: now) else { return .failed }
        guard (try? makeFrame(type, payload, sequence: 1, requestId: requestId)) != nil else { return .invalid }
        let deadline = min(now + FeatureAttempt.transferTimeout, window?.deadline ?? .infinity)
        let item = Outbound(type: type, payload: payload, requestId: requestId, window: window, deadline: deadline)
        // Leave a slot available for the incoming frame's reply while assembling it.
        let reserved = pendingAsyncReplies + (fragments.deadline == nil ? 0 : 1)
        let isControlRequest = type.isFinder || type == .health || type == .directFileDrop || (type == .quietState && requestId != 0)
        guard tx.offer(item, priority: type.flags == 2 || isControlRequest,
                       inFlight: transfer != nil, reserved: reserved) else { return .busy }
        return .ok
    }

    private func sendEvent(_ type: FeatureFrameType, _ payload: Data, completion: StatusCompletion?) {
        queue.async {
            let status = self.enqueue(type, payload, requestId: 0)
            completion?(status)
            self.pump()
        }
    }

    private func sendStatus(_ type: FeatureFrameType, _ payload: Data, window: FeatureDispatchWindow? = nil,
                            completion: @escaping StatusCompletion) {
        queue.async {
            self.sendRequest(type, payload, window: window, failure: completion) { payload in
                if case .status(let status)? = payload { completion(status) }
            }
        }
    }

    private func sendRequest(_ type: FeatureFrameType, _ payload: Data, window: FeatureDispatchWindow? = nil,
                             failure: @escaping StatusCompletion, response: @escaping (FeaturePayload?) -> Void) {
        guard let reply = type.reply, let id = requests.reserve(reply: reply, completion: { payload in
            if let payload { response(payload) } else { failure(.failed) }
        }) else {
            failure(.busy)
            return
        }
        let status = enqueue(type, payload, requestId: id, window: window)
        if status != .ok {
            _ = requests.remove(id)
            failure(status)
        }
        pump()
    }

    private func fail(at time: TimeInterval) {
        onLog?("Feature session failed: phase=\(phase), pendingIndication=\(transfer?.awaitingAck == true)")
        attempt.failed(at: time, peerID: peer?.identifier)
        endSession()
    }

    private func canStart(_ window: FeatureDispatchWindow?, at time: TimeInterval) -> Bool {
        guard let window else { return true }
        if let deadline = window.deadline, time >= deadline { return false }
        return window.canStart()
    }

    private func cancelUnstartedTransfer(at time: TimeInterval) {
        guard phase == .active, let current = transfer, !current.started,
              time >= current.deadline || !canStart(current.window, at: time) else { return }
        transfer = nil
        txSequence -= 1
        requests.remove(current.frame.header.requestId)?(nil)
    }

    private func expired(at time: TimeInterval) -> Bool {
        [fragments.deadline, transfer?.deadline].compactMap { $0 }.contains { time >= $0 }
    }

    func platformReady() {
        transfer?.waitingForPlatform = false
        pump()
    }

    func pump() {
        wake?.cancel()
        wake = nil
        let time = now
        cancelUnstartedTransfer(at: time)
        if expired(at: time) { fail(at: time); return }
        for completion in requests.expire(time) { completion(nil) }
        let expiredItems = tx.removeAll { time >= $0.deadline || !canStart($0.window, at: time) }
        for item in expiredItems { requests.remove(item.requestId)?(nil) }
        let queuedDeadline = tx.items.map(\.deadline).min()
        var retry: TimeInterval?
        if transfer == nil, let queuedDeadline {
            // Allocate a sequence only after admission. A deferred frame must not block the finder.
            if canUseLink(), let index = tx.items.firstIndex(where: { item in
                item.type.passesTrafficGate(internetIsIdle: { isInternetIdle(time) })
            }) {
                let item = tx.remove(at: index)
                guard txSequence <= UInt64(UInt32.max),
                      let frame = try? makeFrame(item.type, item.payload, sequence: UInt32(txSequence),
                                                 requestId: item.requestId) else { fail(at: time); return }
                txSequence += 1
                transfer = Transfer(frame: frame, deadline: time + FeatureAttempt.transferTimeout, window: item.window)
            } else {
                retry = FeatureAttempt.retryAt(time, before: queuedDeadline)
            }
        }
        if var current = transfer, !current.awaitingAck, !current.waitingForPlatform, let peer {
            lastAttRefillLimited = false
            guard isAllowed(peer) else { endSession(); return }
            let length = 1 + current.frame.header.frameSize
            current.wide = agreed.contains(.clipboardParts) && current.frame.header.type == .clipboardPush
                && current.cursor.index == 0 && (21...141).contains(length) && length <= peer.maximumUpdateValueLength
            let value = current.wide ? Data([0]) + current.frame.bytes
                : FeatureFragments.value(current.frame.bytes, index: current.cursor.index)
            if (current.started || canStart(current.window, at: now)), canUseLink(),
               current.frame.header.type.passesTrafficGate(started: current.started,
                                                          internetIsIdle: { isInternetIdle(time) }) {
                if !current.charged { current.charged = txLimits.frame(current.frame.header, now: time) }
                if current.charged, txLimits.att(value.count, now: time, wideClipboard: current.wide) {
                    lastAttTxTime = time
                    lastAttRefillLimited = false
                    current.awaitingAck = peer.indicate(value)
                    current.waitingForPlatform = !current.awaitingAck
                    if current.awaitingAck, !current.started {
                        current.started = true
                        current.window?.onStarted()
                    }
                } else if current.charged {
                    lastAttRefillLimited = true
                }
            }
            if !current.awaitingAck && !current.waitingForPlatform {
                if lastAttRefillLimited {
                    // Token bucket refills 1 ATT op every 125 ms. Wake right after refill
                    // instead of wasting a flat 250 ms retry interval per fragment.
                    retry = min(current.deadline, max(time + 0.005, lastAttTxTime + 0.127))
                } else {
                    retry = FeatureAttempt.retryAt(time, before: current.deadline)
                }
            }
            transfer = current
        }
        let startDeadline = transfer?.started == false ? transfer?.window?.deadline : nil
        let nextQueuedDeadline = tx.items.map(\.deadline).min()
        let deadlines = [retry, fragments.deadline, transfer?.deadline, requests.deadline, nextQueuedDeadline, startDeadline]
        if let deadline = deadlines.compactMap({ $0 }).min() {
            let task = DispatchWorkItem { [weak self] in self?.pump() }
            wake = task
            queue.asyncAfter(deadline: .now() + max(0, deadline - now), execute: task)
        }
    }
}
#endif
