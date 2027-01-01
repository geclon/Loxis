#if os(iOS)
import CoreBluetooth
import Foundation

/// A short-lived encrypted CoC owned by a separate peripheral manager. In
/// particular, didPublishL2CAPChannel never has to guess which service asked
/// for the dynamic PSM. All state except StreamWriter lives on the BLE queue.
final class DirectBleDropListener: NSObject, CBPeripheralManagerDelegate {
    private let queue: DispatchQueue
    private let currentRoute: () -> FileControlRoute?
    private let handler: () -> BleDropTunnelServer?
    private var peripheral: CBPeripheralManager?
    private var route: FileControlRoute?
    private var psm: CBL2CAPPSM = 0
    private var publishing = false
    private var completion: ((UInt16?) -> Void)?
    private var stream: DirectBleDropStream?
    private var watchdog: DispatchSourceTimer?
    private struct Grant {
        let token: String
        let nonce: String
        let expiry: TimeInterval
    }
    private var grant: Grant?
    private var streamRoute: FileControlRoute?

    func active(for route: FileControlRoute) -> Bool {
        streamRoute == route && stream != nil && currentRoute() == route
    }

    func makeGrant(token: String, route: FileControlRoute) -> (String, Data)? {
        guard isPrepared(for: route), stream == nil else { return nil }
        let nonce = UUID().uuidString
        guard let payload = WiFiDropBleSignal.encodeDirectBleWake(psm: psm, token: token, grant: nonce) else { return nil }
        grant = Grant(token: token, nonce: nonce, expiry: ProcessInfo.processInfo.systemUptime + 20)
        return (nonce, payload)
    }

    func isGrantCurrent(_ nonce: String, route: FileControlRoute) -> Bool {
        isPrepared(for: route) && grant?.nonce == nonce &&
            (grant?.expiry ?? 0) > ProcessInfo.processInfo.systemUptime
    }


    init(queue: DispatchQueue, currentRoute: @escaping () -> FileControlRoute?,
         handler: @escaping () -> BleDropTunnelServer?) {
        self.queue = queue
        self.currentRoute = currentRoute
        self.handler = handler
    }

    func isPrepared(for route: FileControlRoute) -> Bool {
        self.route == route && currentRoute() == route && psm != 0
    }

    func prepare(for route: FileControlRoute, completion: @escaping (UInt16?) -> Void) {
        guard currentRoute() == route else { completion(nil); return }
        if isPrepared(for: route) { completion(psm); return }
        stop()
        self.route = route
        self.completion = completion
        let pm = CBPeripheralManager(delegate: self, queue: queue,
                                     options: [CBPeripheralManagerOptionShowPowerAlertKey: false])
        peripheral = pm
        queue.asyncAfter(deadline: .now() + 8) { [weak self, weak pm] in
            guard let self, let pm, self.peripheral === pm, self.psm == 0 else { return }
            self.stop()
        }
        let timer = DispatchSource.makeTimerSource(queue: queue)
        timer.schedule(deadline: .now() + 1, repeating: .seconds(1), leeway: .milliseconds(100))
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            if self.currentRoute() != self.route ||
                (self.stream == nil && self.grant.map { $0.expiry <= ProcessInfo.processInfo.systemUptime } == true) {
                self.stop()
            }
        }
        watchdog = timer
        timer.resume()
    }

    func stop() {
        watchdog?.cancel()
        watchdog = nil
        let done = completion
        completion = nil
        let pm = peripheral
        peripheral = nil
        pm?.delegate = nil
        if psm != 0, pm?.state == .poweredOn { pm?.unpublishL2CAPChannel(psm) }
        psm = 0
        publishing = false
        route = nil
        grant = nil
        streamRoute = nil
        let previous = stream
        stream = nil
        previous?.close()
        done?(nil)
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        guard self.peripheral === peripheral else { return }
        switch peripheral.state {
        case .poweredOn:
            guard currentRoute() == route, psm == 0, !publishing else { return }
            publishing = true
            peripheral.publishL2CAPChannel(withEncryption: true)
        case .unknown: break
        case .resetting: if psm != 0 || publishing { stop() }
        default: stop()
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didPublishL2CAPChannel psm: CBL2CAPPSM, error: Error?) {
        guard self.peripheral === peripheral, publishing else { return }
        publishing = false
        guard error == nil, psm != 0, currentRoute() == route else { stop(); return }
        self.psm = psm
        let done = completion
        completion = nil
        done?(psm)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didOpen channel: CBL2CAPChannel?, error: Error?) {
        guard let channel else { return }
        guard self.peripheral === peripheral, error == nil, psm != 0, channel.psm == psm,
              let route, currentRoute() == route, let central = channel.peer as? CBCentral,
              central.identifier == route.peer, channel.inputStream != nil, channel.outputStream != nil,
              stream == nil, let grant, grant.expiry > ProcessInfo.processInfo.systemUptime,
              let handler = handler() else {
            channel.inputStream?.close()
            channel.outputStream?.close()
            return
        }
        self.grant = nil // Single use; a retry needs a freshly issued grant.
        let connectionID = UUID()
        let connection = DirectBleDropStream(channel: channel, onClose: { [weak self] in
            self?.queue.async { [weak self] in
                guard let self, self.stream?.id == connectionID else { return }
                self.stop()
            }
        }, id: connectionID)
        guard let callbacks = handler.handleDirectConnect(writer: connection,
            expectedToken: grant.token, expectedGrant: grant.nonce, expiry: grant.expiry,
            isRouteCurrent: { [weak self, weak connection] in connection?.isLive == true && self?.currentRoute() == route }) else {
            connection.close()
            return
        }
        stream = connection
        streamRoute = route
        connection.start(callbacks)
    }
}

/// Reuses the existing L Drop framing, proof-of-token and request approval.
/// The existing server resumes only once the one bounded output buffer drains.
private final class DirectBleDropStream: NSObject, StreamDelegate, WearSysProxyLoopbackWriter, @unchecked Sendable {
    let id: UUID
    private let channel: CBL2CAPChannel
    private let io = L2CAPRunLoopThread()
    private let lock = NSLock()
    private var closed = false
    private var callbacks: WearSysProxyLoopbackCallbacks?
    private var pending = Data()
    private var offset = 0
    private var pendingID = UUID()
    private let onClose: () -> Void

    init(channel: CBL2CAPChannel, onClose: @escaping () -> Void, id: UUID) {
        self.channel = channel
        self.onClose = onClose
        self.id = id
    }

    var isLive: Bool { lock.withLock { !closed } }

    func start(_ callbacks: WearSysProxyLoopbackCallbacks) {
        lock.lock()
        let active = !closed
        if active { self.callbacks = callbacks }
        lock.unlock()
        guard active else { callbacks.onClose(); return }
        io.startAndWait()
        guard io.perform({ [self] in
            guard lock.withLock({ !closed }) else { return }
            channel.inputStream?.delegate = self
            channel.outputStream?.delegate = self
            channel.inputStream?.schedule(in: .current, forMode: .common)
            channel.outputStream?.schedule(in: .current, forMode: .common)
            channel.inputStream?.open()
            channel.outputStream?.open()
        }) else { close(); return }
    }

    func write(_ data: Data) -> Bool {
        if data.isEmpty { return true }
        // At most one encoded L Drop frame in memory at this boundary.
        let admitted = lock.withLock { () -> Bool in
            guard !closed, pending.isEmpty, data.count <= 2 * 1024 * 1024 else { return false }
            pending = data
            pendingID = UUID()
            offset = 0
            return true
        }
        guard admitted, io.perform({ [self] in drain() }) else { close(); return false }
        // A stream that stops producing writable events must not pin the
        // server's pending operation forever. A new frame gets its own ID.
        let writeID = lock.withLock { pendingID }
        _ = io.perform(after: 30) { [weak self] in
            guard let self, self.lock.withLock({ self.pendingID == writeID && !self.pending.isEmpty }) else { return }
            self.close()
        }
        return false
    }

    private func drain() {
        guard let output = channel.outputStream else { close(); return }
        while output.hasSpaceAvailable {
            let result = lock.withLock { () -> (Int, (() -> Void)?) in
                guard !closed, offset < pending.count else { return (0, nil) }
                let n = pending.withUnsafeBytes { bytes -> Int in
                    guard let base = bytes.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                    return output.write(base.advanced(by: offset), maxLength: min(pending.count - offset, 16_384))
                }
                guard n > 0 else { return (n, nil) }
                offset += n
                guard offset == pending.count else { return (n, nil) }
                pending = Data()
                offset = 0
                return (n, callbacks?.onWritable)
            }
            if result.0 < 0 { close(); return }
            if let done = result.1 { done(); return }
            if result.0 == 0 { return }
        }
    }

    func stream(_ aStream: Stream, handle eventCode: Stream.Event) {
        if eventCode.contains(.errorOccurred) || eventCode.contains(.endEncountered) { close(); return }
        if eventCode.contains(.hasSpaceAvailable) || (eventCode.contains(.openCompleted) && aStream === channel.outputStream) { drain() }
        if eventCode.contains(.hasBytesAvailable), let input = aStream as? InputStream {
            var buffer = [UInt8](repeating: 0, count: 16_384)
            while input.hasBytesAvailable {
                guard let receiver = lock.withLock({ closed ? nil : callbacks?.onData }) else { return }
                let n = input.read(&buffer, maxLength: 16_384)
                if n < 0 { close(); return }
                guard n > 0 else { break }
                receiver(Data(buffer.prefix(n)))
            }
        }
    }

    func close() {
        let result = lock.withLock { () -> (Bool, WearSysProxyLoopbackCallbacks?) in
            guard !closed else { return (false, nil) }
            closed = true
            let previous = callbacks
            callbacks = nil
            pending = Data()
            return (true, previous)
        }
        guard result.0 else { return }
        let streams = [channel.inputStream as Stream?, channel.outputStream as Stream?].compactMap { $0 }
        let finish = { [io] in
            for stream in streams {
                stream.remove(from: .current, forMode: .common)
                stream.delegate = nil
                stream.close()
            }
            io.stop()
        }
        if !io.perform(finish) { finish() }
        result.1?.onClose()
        onClose()
    }
}
#endif
