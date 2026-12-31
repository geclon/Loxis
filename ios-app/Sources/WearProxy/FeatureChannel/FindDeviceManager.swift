import Combine
import Foundation
#if os(iOS)
import AudioToolbox
import AVFoundation
#endif

@MainActor
public final class FindDeviceManager: ObservableObject {
    @Published public private(set) var connection = FeatureConnectionState(connected: false, agreedFeatures: [])
    @Published public private(set) var outgoingStatus: FeatureStatus?
    @Published public private(set) var outgoingActive = false
    @Published public private(set) var incomingActive = false
    @Published public private(set) var lastErrorOrStatusText: String?

    public var isConnected: Bool { connection.connected }
    public var canFindWatch: Bool { isConnected && connection.agreedFeatures.contains(.findWatch) }

    private let transport: FeatureChannelTransport
    private let sendStartTimeout: TimeInterval
    private let responseTimeout: TimeInterval
    private let cooldownInterval: TimeInterval
    private let now: () -> TimeInterval
    private let startAudio: (UInt8) -> Bool
    private let stopAudio: () -> Void
    private let vibrate: () -> Void
    private let onLog: ((String) -> Void)?
    private var observer: UUID?
    private var lastSuccessfulStart: TimeInterval?
    private var incomingStop: DispatchWorkItem?
    private var vibrationTimer: DispatchSourceTimer?
    private var outgoingWork: DispatchWorkItem?
    private var outgoingRequest: UUID?

    public init(
        transport: FeatureChannelTransport,
        sendStartTimeout: TimeInterval = 2,
        responseTimeout: TimeInterval = 5,
        cooldownInterval: TimeInterval = 2,
        now: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        startAudio: ((UInt8) -> Bool)? = nil,
        stopAudio: (() -> Void)? = nil,
        vibrate: (() -> Void)? = nil,
        onLog: ((String) -> Void)? = nil
    ) {
        let audio = FindChime()
        self.transport = transport
        self.sendStartTimeout = max(0, sendStartTimeout)
        self.responseTimeout = max(0, responseTimeout)
        self.cooldownInterval = cooldownInterval
        self.now = now
        self.startAudio = startAudio ?? { audio.start(durationSec: $0) }
        self.stopAudio = stopAudio ?? { audio.stop() }
        self.vibrate = vibrate ?? { FindChime.vibrate() }
        self.onLog = onLog

        observer = transport.observeConnection { [weak self] state in
            featureMainAsync { self?.connectionChanged(state) }
        }
        transport.onFind { [weak self] request, reply in
            featureMainAsync { reply(self?.startIncomingFind(request) ?? .unavailable) }
        }
        transport.onFindStop { [weak self] in
            featureMainAsync { self?.stopIncomingFind() }
        }
    }

    deinit {
        if let observer { transport.removeConnectionObserver(observer) }
        incomingStop?.cancel()
        vibrationTimer?.cancel()
        outgoingWork?.cancel()
    }

    public func findWatch(mode: UInt8, durationSec: UInt8) {
        guard canFindWatch else { report(.unavailable); return }
        let request = FeatureFind(mode: mode, durationSec: durationSec)
        guard request.isValid else { report(.invalid); return }
        guard !outgoingActive else { report(.busy); return }

        let id = beginOutgoing(active: true)
        let now = self.now
        let startDeadline = now() + sendStartTimeout
        let startWatchdog = scheduleOutgoingTimeout(after: sendStartTimeout)
        let window = FeatureDispatchWindow(
            canStart: { !startWatchdog.isCancelled && now() < startDeadline },
            onStarted: { [weak self, responseTimeout] in
                let responseDeadline = now() + responseTimeout
                startWatchdog.cancel()
                featureMainAsync {
                    guard let self, self.outgoingRequest == id else { return }
                    self.scheduleOutgoingTimeout(after: max(0, responseDeadline - now()))
                }
            },
            deadline: startDeadline
        )
        transport.find(request, window: window) { [weak self] status in
            featureMainAsync {
                guard let self, self.outgoingRequest == id else { return }
                self.finishOutgoing(status, remainsActive: status == .ok)
                if status == .ok {
                    self.scheduleOutgoing(after: TimeInterval(durationSec)) { [weak self] in
                        self?.outgoingActive = false
                    }
                }
            }
        }
    }

    public func stopFindWatch() {
        guard canFindWatch else { report(.unavailable); return }
        let id = beginOutgoing(active: outgoingActive)
        scheduleOutgoingTimeout(after: sendStartTimeout + responseTimeout)
        transport.findStop { [weak self] status in
            featureMainAsync {
                guard let self, self.outgoingRequest == id else { return }
                self.finishOutgoing(status)
            }
        }
    }

    public func stopIncomingFind() {
        lastSuccessfulStart = nil
        stopAlertPlayback()
    }

    private func stopAlertPlayback() {
        guard incomingActive else { return }
        incomingStop?.cancel()
        incomingStop = nil
        vibrationTimer?.cancel()
        vibrationTimer = nil
        stopAudio()
        incomingActive = false
        onLog?("Find iPhone finished")
    }

    private func startIncomingFind(_ request: FeatureFind) -> FeatureStatus {
        guard request.isValid else { return .invalid }
        guard !incomingActive else { return .busy }
        if let lastSuccessfulStart, now() - lastSuccessfulStart < cooldownInterval { return .busy }

        let playsSound = request.mode & 1 != 0
        if playsSound && !startAudio(request.durationSec) {
            stopAudio()
            onLog?("Find iPhone: audio unavailable")
            return .unavailable
        }

        incomingActive = true
        lastSuccessfulStart = now()
        let duration = TimeInterval(request.durationSec)
        let stop = DispatchWorkItem { [weak self] in
            MainActor.assumeIsolated { self?.stopAlertPlayback() }
        }
        incomingStop = stop
        DispatchQueue.main.asyncAfter(deadline: .now() + duration, execute: stop)
        if request.mode & 2 != 0 {
            vibrate()
            let timer = DispatchSource.makeTimerSource(queue: .main)
            timer.schedule(deadline: .now() + .milliseconds(900), repeating: .milliseconds(900))
            timer.setEventHandler { [weak self] in
                MainActor.assumeIsolated {
                    guard let self, self.incomingActive else { return }
                    self.vibrate()
                }
            }
            vibrationTimer = timer
            timer.resume()
        }
        onLog?("Find iPhone started")
        return .ok
    }

    private func connectionChanged(_ state: FeatureConnectionState) {
        guard connection != state else { return }
        connection = state
        if !state.connected { stopIncomingFind() }
        if !canFindWatch && (outgoingActive || outgoingRequest != nil) {
            finishOutgoing(.unavailable)
        }
    }

    private func beginOutgoing(active: Bool) -> UUID {
        let id = UUID()
        outgoingRequest = id
        outgoingActive = active
        outgoingStatus = nil
        lastErrorOrStatusText = LoxisL10n.tr("find.waiting_watch")
        return id
    }

    @discardableResult
    private func scheduleOutgoingTimeout(after delay: TimeInterval) -> DispatchWorkItem {
        scheduleOutgoing(after: delay) { [weak self] in
            self?.finishOutgoing(.failed, text: LoxisL10n.tr("find.timeout_watch"), logText: "timed out")
        }
    }

    @discardableResult
    private func scheduleOutgoing(after delay: TimeInterval, _ action: @escaping @MainActor () -> Void) -> DispatchWorkItem {
        outgoingWork?.cancel()
        let work = DispatchWorkItem { MainActor.assumeIsolated { action() } }
        outgoingWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
        return work
    }

    private func finishOutgoing(
        _ status: FeatureStatus,
        remainsActive: Bool = false,
        text: String? = nil,
        logText: String? = nil
    ) {
        outgoingWork?.cancel()
        outgoingWork = nil
        outgoingRequest = nil
        outgoingActive = remainsActive
        report(status, text: text, logText: logText)
    }

    private func report(_ status: FeatureStatus, text: String? = nil, logText: String? = nil) {
        outgoingStatus = status
        lastErrorOrStatusText = text ?? status.displayText
        onLog?("Find Watch: \(logText ?? status.logName)")
    }
}

private final class FindChime {
    #if os(iOS)
    private var player: AVAudioPlayer?
    private static let wav: Data = {
        let sampleRate: UInt32 = 22_050
        let sampleCount = sampleRate
        let byteCount = sampleCount * 2
        var wav = Data("RIFF".utf8)
        func appendLE<T: FixedWidthInteger>(_ value: T) {
            var littleEndian = value.littleEndian
            withUnsafeBytes(of: &littleEndian) { wav.append(contentsOf: $0) }
        }
        appendLE(UInt32(36) + byteCount)
        wav.append(contentsOf: "WAVEfmt ".utf8)
        appendLE(UInt32(16))
        appendLE(UInt16(1)) // PCM
        appendLE(UInt16(1)) // Mono
        appendLE(sampleRate)
        appendLE(sampleRate * 2)
        appendLE(UInt16(2))
        appendLE(UInt16(16))
        wav.append(contentsOf: "data".utf8)
        appendLE(byteCount)

        for index in 0..<sampleCount {
            let time = Double(index) / Double(sampleRate)
            let noteTime = time.truncatingRemainder(dividingBy: 0.5)
            let frequency = time < 0.5 ? 880.0 : 1174.66
            let envelope = max(0, min(noteTime / 0.015, (0.36 - noteTime) / 0.10, 1))
            let sample = Int16(28_000 * envelope * sin(2 * .pi * frequency * noteTime))
            appendLE(sample)
        }
        return wav
    }()
    #endif

    func start(durationSec: UInt8) -> Bool {
        #if os(iOS)
        guard let player = try? AVAudioPlayer(data: Self.wav) else { return false }
        self.player = player
        player.volume = 1.0
        player.numberOfLoops = Int(durationSec) - 1
        return player.play()
        #else
        return false
        #endif
    }

    func stop() {
        #if os(iOS)
        player?.stop()
        player = nil
        #endif
    }

    static func vibrate() {
        #if os(iOS)
        AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
        #endif
    }
}
