import Combine
import Foundation

@MainActor
public final class ClipboardBridge: ObservableObject {
    @Published public var isEnabled = true {
        didSet {
            if !isEnabled { resetTransfer() }
        }
    }
    @Published public private(set) var sendStatus: FeatureStatus?
    @Published public private(set) var sendStatusText: String?
    @Published public private(set) var lastSentByteCount = 0
    @Published public private(set) var completedParts = 0
    @Published public private(set) var totalParts = 0
    public var isSending: Bool { sendStatus == nil && lastSentByteCount > 0 }
    @Published public private(set) var receivedText: String?
    @Published public private(set) var receivedAt: Date?

    private let transport: FeatureChannelTransport
    private let readClipboard: () -> String?
    private let writeClipboard: (String) -> Void
    private let now: () -> Date
    private let onLog: ((String) -> Void)?
    private var sendID: UUID?
    private var observer: UUID?
    private var supportsParts = false
    private var incoming = ClipboardAssembly()
    private var expiry: DispatchWorkItem?

    public init(
        transport: FeatureChannelTransport,
        readClipboard: (() -> String?)? = nil,
        writeClipboard: ((String) -> Void)? = nil,
        now: @escaping () -> Date = { Date() },
        onLog: ((String) -> Void)? = nil
    ) {
        self.transport = transport
        self.readClipboard = readClipboard ?? { nil }
        self.writeClipboard = writeClipboard ?? { _ in }
        self.now = now
        self.onLog = onLog

        observer = transport.observeConnection { [weak self] state in
            featureMainAsync {
                guard let self else { return }
                self.supportsParts = state.connected && state.agreedFeatures.contains(.clipboardParts)
                if !state.connected { self.resetTransfer() }
            }
        }
        transport.onClipboardPush { [weak self] value, reply in
            featureMainAsync { reply(self?.receive(value) ?? .unavailable) }
        }
    }

    deinit {
        if let observer { transport.removeConnectionObserver(observer) }
        expiry?.cancel()
    }

    public func sendClipboard() {
        guard sendID == nil else { return }
        sendStatus = nil
        lastSentByteCount = 0
        completedParts = 0
        totalParts = 0
        guard isEnabled else {
            finish(.unavailable)
            return
        }
        guard let text = readClipboard(), !text.isEmpty else {
            sendStatusText = LoxisL10n.tr("clipboard.empty")
            return
        }
        let count = text.utf8.count
        guard count <= (supportsParts ? FeatureClipboard.maxBytes : 125) else {
            sendStatus = .invalid
            sendStatusText = supportsParts ? LoxisL10n.tr("clipboard.limit", FeatureClipboard.maxBytes)
                : LoxisL10n.tr("clipboard.legacy")
            return
        }
        guard let parts = try? FeatureClipboard.parts(text, id: UInt32.random(in: 1...UInt32.max)) else {
            finish(.invalid)
            return
        }
        let id = UUID()
        sendID = id
        lastSentByteCount = count
        totalParts = parts.count
        sendStatusText = LoxisL10n.tr("clipboard.waiting_watch")
        sendPart(parts, index: 0, id: id)
    }

    private func sendPart(_ parts: [FeatureClipboard], index: Int, id: UUID) {
        transport.clipboardPush(parts[index]) { [weak self] status in
            featureMainAsync {
                guard let self, self.sendID == id else { return }
                guard status == .ok else { self.finish(status); return }
                self.completedParts = index + 1
                if index + 1 == parts.count {
                    self.finish(.ok)
                } else {
                    self.sendPart(parts, index: index + 1, id: id)
                }
            }
        }
    }

    public func cancelSend() {
        guard sendID != nil else { return }
        sendID = nil
        sendStatus = .unavailable
        sendStatusText = LoxisL10n.tr("clipboard.stopped")
    }

    private func finish(_ status: FeatureStatus) {
        sendID = nil
        sendStatus = status
        sendStatusText = status == .ok ? LoxisL10n.tr("clipboard.sent_to_watch") : status.displayText
        onLog?("Clipboard to Watch: \(status.logName)")
    }

    public func copyReceivedToClipboard() {
        if let receivedText { writeClipboard(receivedText) }
    }

    public func clearReceived() {
        clearPartial()
        receivedText = nil
        receivedAt = nil
    }

    private func resetTransfer() {
        clearPartial()
        if sendID != nil { finish(.unavailable) }
    }

    private func clearPartial() {
        expiry?.cancel()
        expiry = nil
        incoming = ClipboardAssembly()
    }

    private func receive(_ value: FeatureClipboard) -> FeatureStatus {
        guard isEnabled else { return .unavailable }
        guard value.part == nil || supportsParts else { return .invalid }
        expiry?.cancel()
        expiry = nil
        do {
            if let text = try incoming.append(value, now: ProcessInfo.processInfo.systemUptime) {
                receivedText = text
                receivedAt = now()
                onLog?("Clipboard received from Watch")
            } else {
                let task = DispatchWorkItem { [weak self] in
                    featureMainAsync { self?.clearPartial() }
                }
                expiry = task
                DispatchQueue.main.asyncAfter(deadline: .now() + ClipboardAssembly.timeout, execute: task)
            }
            return .ok
        } catch {
            clearPartial()
            return .invalid
        }
    }
}
