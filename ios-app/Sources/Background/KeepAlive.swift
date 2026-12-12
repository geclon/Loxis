import Foundation
import AVFoundation

#if os(iOS)
import UIKit

@MainActor
final class BLEBurstBackgroundAssertion {
    typealias Begin = @MainActor (@escaping @MainActor @Sendable () -> Void) -> UIBackgroundTaskIdentifier
    private let begin: Begin
    private let end: @MainActor (UIBackgroundTaskIdentifier) -> Void
    private let idleGrace: UInt64
    private var taskID = UIBackgroundTaskIdentifier.invalid
    private var idleTask: Task<Void, Never>?
    private var generation = 0
    private var wasBurst = false
    private var hadTraffic = false

    init(idleGrace: UInt64 = 3_000_000_000,
         begin: @escaping Begin = { expire in
             UIApplication.shared.beginBackgroundTask(withName: "Loxis BLE Burst", expirationHandler: expire)
         },
         end: @escaping @MainActor (UIBackgroundTaskIdentifier) -> Void = { UIApplication.shared.endBackgroundTask($0) }) {
        self.idleGrace = idleGrace
        self.begin = begin
        self.end = end
    }

    func update(eligible: Bool, burst: Bool, sleeping: Bool, traffic: Bool, wake: Bool = false) {
        let newDemand = wake || (burst && !wasBurst) || (traffic && !hadTraffic)
        wasBurst = eligible && burst
        hadTraffic = eligible && traffic
        guard eligible, traffic || !sleeping else {
            finish()
            return
        }
        if newDemand && taskID == .invalid {
            let current = generation
            taskID = begin { [weak self] in
                guard let self, self.generation == current else { return }
                self.finish()
            }
        }
        guard taskID != .invalid else { return }
        if traffic || newDemand {
            idleTask?.cancel()
            idleTask = nil
        }
        if !traffic && idleTask == nil {
            let delay = idleGrace
            idleTask = Task { [weak self] in
                try? await Task.sleep(nanoseconds: delay)
                guard !Task.isCancelled else { return }
                self?.finish()
            }
        }
    }

    private func finish() {
        idleTask?.cancel()
        idleTask = nil
        guard taskID != .invalid else { return }
        let finished = taskID
        taskID = .invalid
        generation &+= 1
        end(finished)
    }
}
#endif

protocol KeepAlivePlayer: AnyObject {
    var isPlaying: Bool { get }
    func play() -> Bool
    func stop()
}

extension AVAudioPlayer: KeepAlivePlayer {}

/// Background keep-alive helper for iOS / LiveContainer.
///
/// Keeps the process alive when the screen is locked or the app is minimized
/// by running a continuous zero-volume (0.0) 8,000 Hz 60-second silent audio loop
/// configured with `AVAudioSession.CategoryOptions.mixWithOthers`.
public final class SilentAudioKeepAlive {
    public static let shared = SilentAudioKeepAlive()

    public var isRunning: Bool { player?.isPlaying == true && !isInterrupted }

    private let activateSession: () throws -> Void
    private let deactivateSession: () throws -> Void
    private let makePlayer: () throws -> KeepAlivePlayer
    private let notifications: NotificationCenter
    private var player: KeepAlivePlayer?
    private var isInterrupted = false
    private var sessionActivated = false
    private var interruptionObserver: NSObjectProtocol?
    private var resetObserver: NSObjectProtocol?

    public convenience init() {
        self.init(
            activateSession: {
                let session = AVAudioSession.sharedInstance()
                try session.setCategory(.playback, mode: .default, options: [.mixWithOthers])
                try session.setActive(true)
            },
            deactivateSession: {
                try AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            },
            makePlayer: {
                let data = SilentAudioKeepAlive.generateSilentWav(durationSeconds: 60.0, sampleRate: 8000)
                let player = try AVAudioPlayer(data: data)
                player.numberOfLoops = -1
                player.volume = 0.0
                return player
            },
            notifications: .default
        )
    }

    init(
        activateSession: @escaping () throws -> Void,
        deactivateSession: @escaping () throws -> Void,
        makePlayer: @escaping () throws -> KeepAlivePlayer,
        notifications: NotificationCenter
    ) {
        self.activateSession = activateSession
        self.deactivateSession = deactivateSession
        self.makePlayer = makePlayer
        self.notifications = notifications
    }

    deinit {
        stop()
    }

    /// Starts playback if needed. An active interruption owns its own recovery attempt.
    @discardableResult
    public func start() -> Bool {
        if isRunning { return true }
        guard !isInterrupted else { return false }
        guard startPlayback(context: "start") else { return false }
        if resetObserver == nil {
            setupObservers()
        }
        return true
    }

    private func startPlayback(context: String) -> Bool {
        do {
            try activateSession()
            sessionActivated = true
            if player == nil {
                player = try makePlayer()
            }
            guard let player, player.play(), player.isPlaying else {
                print("[SilentAudioKeepAlive] Playback failed (\(context)).")
                stop()
                return false
            }
            print("[SilentAudioKeepAlive] Playback active (\(context)).")
            return true
        } catch {
            print("[SilentAudioKeepAlive] Playback failed (\(context)): \(error)")
            stop()
            return false
        }
    }

    /// Stops playback, including any pending interruption recovery.
    public func stop() {
        removeObservers()
        isInterrupted = false
        player?.stop()
        player = nil
        guard sessionActivated else { return }
        sessionActivated = false

        do {
            try deactivateSession()
        } catch {
            print("[SilentAudioKeepAlive] Failed to deactivate audio session: \(error)")
        }
    }

    private func setupObservers() {
        interruptionObserver = notifications.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: nil,
            queue: .main
        ) { [weak self] notification in
            guard let self, self.interruptionObserver != nil,
                  let typeValue = notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: typeValue) else {
                return
            }

            switch type {
            case .began:
                self.isInterrupted = true
            case .ended:
                guard self.isInterrupted else { return }
                self.isInterrupted = false
                _ = self.startPlayback(context: "interruption ended")
            @unknown default:
                break
            }
        }

        resetObserver = notifications.addObserver(
            forName: AVAudioSession.mediaServicesWereResetNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            guard let self, self.resetObserver != nil else { return }
            self.player = nil
            self.sessionActivated = false
            guard !self.isInterrupted else { return }
            _ = self.startPlayback(context: "media services reset")
        }
    }

    private func removeObservers() {
        if let observer = interruptionObserver {
            notifications.removeObserver(observer)
            interruptionObserver = nil
        }
        if let observer = resetObserver {
            notifications.removeObserver(observer)
            resetObserver = nil
        }
    }

    // MARK: - Silent WAV Generation

    /// Generates a valid 16-bit PCM Mono WAV byte array in memory containing silence (all zeros).
    private static func generateSilentWav(durationSeconds: Double = 60.0, sampleRate: Int = 8000) -> Data {
        let numChannels: UInt16 = 1
        let bitsPerSample: UInt16 = 16
        let bytesPerSample = Int(bitsPerSample / 8)
        let totalSamples = Int(Double(sampleRate) * durationSeconds)
        let subchunk2Size = UInt32(totalSamples * Int(numChannels) * bytesPerSample)
        let chunkSize = 36 + subchunk2Size
        let byteRate = UInt32(sampleRate * Int(numChannels) * bytesPerSample)
        let blockAlign = UInt16(numChannels * UInt16(bytesPerSample))

        var data = Data()
        data.reserveCapacity(44 + Int(subchunk2Size))

        // "RIFF" chunk descriptor
        data.append(contentsOf: [0x52, 0x49, 0x46, 0x46]) // "RIFF"
        var chunkSizeLE = chunkSize.littleEndian
        data.append(Data(bytes: &chunkSizeLE, count: 4))
        data.append(contentsOf: [0x57, 0x41, 0x56, 0x45]) // "WAVE"

        // "fmt " sub-chunk
        data.append(contentsOf: [0x66, 0x6D, 0x74, 0x20]) // "fmt "
        var subchunk1SizeLE: UInt32 = UInt32(16).littleEndian
        data.append(Data(bytes: &subchunk1SizeLE, count: 4))
        var audioFormatLE: UInt16 = UInt16(1).littleEndian // PCM = 1
        data.append(Data(bytes: &audioFormatLE, count: 2))
        var numChannelsLE = numChannels.littleEndian
        data.append(Data(bytes: &numChannelsLE, count: 2))
        var sampleRateLE = UInt32(sampleRate).littleEndian
        data.append(Data(bytes: &sampleRateLE, count: 4))
        var byteRateLE = byteRate.littleEndian
        data.append(Data(bytes: &byteRateLE, count: 4))
        var blockAlignLE = blockAlign.littleEndian
        data.append(Data(bytes: &blockAlignLE, count: 2))
        var bitsPerSampleLE = bitsPerSample.littleEndian
        data.append(Data(bytes: &bitsPerSampleLE, count: 2))

        // "data" sub-chunk
        data.append(contentsOf: [0x64, 0x61, 0x74, 0x61]) // "data"
        var subchunk2SizeLE = subchunk2Size.littleEndian
        data.append(Data(bytes: &subchunk2SizeLE, count: 4))

        // Zeroes (silence)
        data.append(Data(repeating: 0, count: Int(subchunk2Size)))
        return data
    }
}
