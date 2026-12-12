import Foundation

#if canImport(AVFoundation) && os(iOS)
import AVFoundation
import os
#endif

public struct IosMediaRouteSnapshot: Codable, Equatable {
    public let port: String
    public let type: String
    public let speaker: Bool
    public let airplay: Bool
    public let vol: Double

    public init(port: String, type: String, speaker: Bool, airplay: Bool, vol: Double) {
        self.port = port
        self.type = type
        self.speaker = speaker
        self.airplay = airplay
        self.vol = vol
    }
}

public enum IosMediaRouteCommand: Equatable {
    case speaker, defaultRoute, pingRoute, picker, unknown(String)
}

public final class IosMediaRouteCompanion {
    public static func parseCommand(_ data: Data) -> IosMediaRouteCommand {
        let command = String(decoding: data, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
        switch command {
        case "SPEAKER": return .speaker
        case "DEFAULT": return .defaultRoute
        case "PING_ROUTE": return .pingRoute
        case "PICKER": return .picker
        default: return .unknown(command)
        }
    }

    public static func encodeSnapshot(_ snapshot: IosMediaRouteSnapshot) -> Data? {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return try? encoder.encode(snapshot)
    }

    public static func mapPortType(_ rawType: String) -> (speaker: Bool, airplay: Bool) {
        switch rawType.lowercased() {
        case "speaker", "builtinspeaker": return (true, false)
        case "airplay": return (false, true)
        default: return (false, false)
        }
    }

    /// The app can present its route picker here when its scene is active.
    @MainActor public var onPickerRequested: (() -> Void)?

    // Lifecycle, snapshots and the state callback are confined to the manager's BLE queue.
    private let queue: DispatchQueue
    private var isRunning = false
    private(set) var snapshot = IosMediaRouteSnapshot(port: "", type: "", speaker: false, airplay: false, vol: 0)
    var onSnapshotChanged: ((IosMediaRouteSnapshot) -> Void)?
    var onMediaRouteActivity: (() -> Void)?

    #if canImport(AVFoundation) && os(iOS)
    private let logger = Logger(subsystem: "com.loxis.app", category: "media-route")
    private var routeObserver: NSObjectProtocol?
    private var volumeObserver: NSKeyValueObservation?
    #endif

    init(queue: DispatchQueue) {
        self.queue = queue
    }

    deinit {
        removeObservers()
    }

    func start() {
        guard !isRunning else { return }
        isRunning = true

        #if canImport(AVFoundation) && os(iOS)
        let session = AVAudioSession.sharedInstance()
        routeObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification, object: session, queue: nil
        ) { [weak self] _ in
            self?.scheduleRefresh()
        }
        volumeObserver = session.observe(\.outputVolume, options: [.new]) { [weak self] _, _ in
            self?.scheduleRefresh()
        }
        #endif

        refreshSnapshot(force: true)
    }

    func stop() {
        isRunning = false
        removeObservers()
    }

    func execute(_ command: IosMediaRouteCommand) {
        guard isRunning else { return }

        switch command {
        case .speaker:
            onMediaRouteActivity?()
            #if canImport(AVFoundation) && os(iOS)
            overrideOutput(.speaker)
            #endif
        case .defaultRoute:
            onMediaRouteActivity?()
            #if canImport(AVFoundation) && os(iOS)
            overrideOutput(.none)
            #endif
        case .picker:
            onMediaRouteActivity?()
            #if canImport(AVFoundation) && os(iOS)
            Task { @MainActor [weak self] in
                self?.onPickerRequested?()
            }
            #endif
        case .pingRoute, .unknown:
            break
        }

        refreshSnapshot(force: true)
    }

    private func removeObservers() {
        #if canImport(AVFoundation) && os(iOS)
        if let routeObserver {
            NotificationCenter.default.removeObserver(routeObserver)
            self.routeObserver = nil
        }
        volumeObserver?.invalidate()
        volumeObserver = nil
        #endif
    }

    private func refreshSnapshot(force: Bool = false) {
        guard isRunning else { return }

        #if canImport(AVFoundation) && os(iOS)
        let session = AVAudioSession.sharedInstance()
        let output = session.currentRoute.outputs.first
        let type = output?.portType.rawValue ?? ""
        let flags = Self.mapPortType(type)
        let current = IosMediaRouteSnapshot(
            port: output?.portName ?? "", type: type, speaker: flags.speaker,
            airplay: flags.airplay, vol: Double(session.outputVolume)
        )
        #else
        let current = snapshot
        #endif

        applySnapshot(current, force: force)
    }

    func applySnapshot(_ current: IosMediaRouteSnapshot, force: Bool = false) {
        guard force || current != snapshot else { return }
        snapshot = current
        onSnapshotChanged?(current)
    }

    #if canImport(AVFoundation) && os(iOS)
    private func scheduleRefresh() {
        queue.async { [weak self] in
            self?.refreshSnapshot()
        }
    }

    private func overrideOutput(_ port: AVAudioSession.PortOverride) {
        do {
            try AVAudioSession.sharedInstance().overrideOutputAudioPort(port)
        } catch {
            logger.error("Audio route override failed: \(error.localizedDescription, privacy: .public)")
        }
    }
    #endif
}
