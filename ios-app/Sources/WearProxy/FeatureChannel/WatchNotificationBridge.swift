import Combine
import Foundation
#if os(iOS)
import UserNotifications
#endif

/// ANCS can omit either field and truncate its end. Mark the start of both
/// with the sequence recognized by existing Loxis watches, even under a new app ID.
struct LoxisNotificationText {
    private static let marker = "\u{200B}\u{2060}"
    let title: String
    let body: String

    init(title: String, body: String) {
        self.title = Self.marker + title
        self.body = Self.marker + body
    }
}

@MainActor
public final class WatchNotificationBridge: ObservableObject {
    public enum Authorization: Equatable, Sendable {
        case notDetermined, denied, authorized, unavailable

        public var displayText: String {
            switch self {
            case .notDetermined: return LoxisL10n.tr("notif.auth.not_determined")
            case .denied: return LoxisL10n.tr("notif.auth.denied")
            case .authorized: return LoxisL10n.tr("notif.auth.authorized")
            case .unavailable: return LoxisL10n.tr("notif.auth.unavailable")
            }
        }
    }

    public struct PostedNotification: Equatable {
        public let title: String
        public let body: String
        public let categoryIdentifier: String
        public let notificationId: UInt32
        public var threadIdentifier: String { "gw7.watch.forwarded" }
    }

    public static let dismissActionIdentifier = "gw7.watch.notification.dismiss"
    public static let notificationIDKey = "gw7_notification_id"

    @Published public var isEnabled = true
    @Published public private(set) var authorizationStatus: Authorization = .notDetermined
    @Published public private(set) var activeDismissCount = 0

    private struct ActiveDismiss {
        let id: UInt32
        let expires: TimeInterval
    }

    private static let categoryKeys: [(nameKey: String, bodyKey: String)] = [
        ("notif.category.general.name", "notif.category.general.body"),
        ("notif.category.message.name", "notif.category.message.body"),
        ("notif.category.call.name", "notif.category.call.body"),
        ("notif.category.alarm.name", "notif.category.alarm.body"),
        ("notif.category.health.name", "notif.category.health.body")
    ]

    private let transport: FeatureChannelTransport
    private let now: () -> TimeInterval
    private let readAuthorization: @MainActor () async -> Authorization
    private let requestAuthorization: @MainActor () async -> Void
    private let postNotification: (PostedNotification, @escaping (Bool) -> Void) -> Void
    private let onLog: ((String) -> Void)?
    private var activeDismisses: [ActiveDismiss] = []
    private var expiryWork: DispatchWorkItem?
    private var observer: UUID?
    private var authorizationRead: UUID?
    private var sessionEpoch: UInt64 = 0

    public init(
        transport: FeatureChannelTransport,
        now: @escaping () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        readAuthorization: (@MainActor () async -> Authorization)? = nil,
        requestAuthorization: (@MainActor () async -> Void)? = nil,
        postNotification: ((PostedNotification, @escaping (Bool) -> Void) -> Void)? = nil,
        onLog: ((String) -> Void)? = nil
    ) {
        self.transport = transport
        self.now = now
        self.readAuthorization = readAuthorization ?? { await Self.systemAuthorization() }
        self.requestAuthorization = requestAuthorization ?? { await Self.requestSystemAuthorization() }
        self.postNotification = postNotification ?? { Self.postToSystem($0, completion: $1) }
        self.onLog = onLog

        Self.registerCategories()
        observer = transport.observeConnection { [weak self] state in
            guard !state.connected else { return }
            featureMainAsync { self?.clearDismisses() }
        }
        transport.onNotification { [weak self] notification, reply in
            featureMainAsync {
                guard let self else {
                    reply(.unavailable)
                    return
                }
                self.receive(notification, reply: reply)
            }
        }
        Task { [weak self] in await self?.refreshAuthorizationStatus() }
    }

    deinit {
        if let observer { transport.removeConnectionObserver(observer) }
        expiryWork?.cancel()
    }

    public func requestPermission() async {
        await requestAuthorization()
        await refreshAuthorizationStatus()
    }

    public func refreshAuthorizationStatus() async {
        let read = UUID()
        authorizationRead = read
        let status = await readAuthorization()
        if authorizationRead == read { authorizationStatus = status }
        updateDismisses()
    }

    @discardableResult
    public func handleNotificationAction(identifier: String, userInfo: [AnyHashable: Any]) -> Bool {
        guard identifier == Self.dismissActionIdentifier,
              let value = userInfo[Self.notificationIDKey] as? Int64,
              let id = UInt32(exactly: value) else { return false }
        return dismissNotification(id: id)
    }

    @discardableResult
    public func dismissNotification(id: UInt32) -> Bool {
        updateDismisses()
        guard let index = activeDismisses.firstIndex(where: { $0.id == id }) else { return false }
        activeDismisses.remove(at: index)
        updateDismisses()
        transport.dismiss(FeatureDismiss(notificationId: id)) { [weak self] status in
            featureMainAsync { self?.onLog?("Watch notification dismissal: \(status.logName)") }
        }
        return true
    }

    private func receive(_ notification: FeatureNotification, reply: @escaping (FeatureStatus) -> Void) {
        guard isEnabled else { reply(.unavailable); return }
        switch authorizationStatus {
        case .denied: reply(.denied); return
        case .notDetermined, .unavailable: reply(.unavailable); return
        case .authorized: break
        }

        let categoryIndex = Int(notification.category)
        guard Self.categoryKeys.indices.contains(categoryIndex) else { reply(.invalid); return }
        let category = Self.categoryKeys[categoryIndex]
        let id = notification.notificationId
        let post = PostedNotification(
            title: Self.nonEmpty(notification.source) ?? LoxisL10n.tr(category.nameKey),
            body: (Self.nonEmpty(notification.summary) ?? LoxisL10n.tr(category.bodyKey)) + "\u{200B}\u{2060}",
            categoryIdentifier: Self.categoryIdentifier(categoryIndex),
            notificationId: id
        )

        let epoch = sessionEpoch
        postNotification(post) { [weak self] posted in
            featureMainAsync {
                guard let self else {
                    reply(.failed)
                    return
                }
                if posted, self.sessionEpoch == epoch {
                    self.updateDismisses()
                    self.activeDismisses.removeAll { $0.id == id }
                    if self.activeDismisses.count == 32 { self.activeDismisses.removeFirst() }
                    self.activeDismisses.append(ActiveDismiss(id: id, expires: self.now() + 600))
                    self.updateDismisses()
                }
                let status: FeatureStatus = posted ? .ok : .failed
                self.onLog?("Watch notification, category \(categoryIndex): \(status.logName)")
                reply(status)
            }
        }
    }

    private func clearDismisses() {
        sessionEpoch &+= 1
        activeDismisses.removeAll()
        updateDismisses()
    }

    private func updateDismisses() {
        let time = now()
        activeDismisses.removeAll { $0.expires <= time }
        if activeDismissCount != activeDismisses.count { activeDismissCount = activeDismisses.count }
        expiryWork?.cancel()
        expiryWork = nil
        guard let first = activeDismisses.first else { return }
        let work = DispatchWorkItem { [weak self] in
            MainActor.assumeIsolated { self?.updateDismisses() }
        }
        expiryWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + (first.expires - time), execute: work)
    }

    private static func nonEmpty(_ text: String?) -> String? {
        guard let text, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return text
    }

    private static func categoryIdentifier(_ index: Int) -> String {
        "gw7.watch.notification.category.\(index)"
    }

    private static func registerCategories() {
        #if os(iOS)
        let dismiss = UNNotificationAction(
            identifier: dismissActionIdentifier,
            title: LoxisL10n.tr("notif.action.dismiss_watch"),
            options: []
        )
        let registered = categoryKeys.indices.map {
            UNNotificationCategory(identifier: categoryIdentifier($0), actions: [dismiss],
                                   intentIdentifiers: [], options: [])
        }
        UNUserNotificationCenter.current().setNotificationCategories(Set(registered))
        #endif
    }

    private static func systemAuthorization() async -> Authorization {
        #if os(iOS)
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        switch settings.authorizationStatus {
        case .notDetermined: return .notDetermined
        case .denied: return .denied
        case .authorized, .provisional, .ephemeral: return .authorized
        @unknown default: return .unavailable
        }
        #else
        return .unavailable
        #endif
    }

    private static func requestSystemAuthorization() async {
        #if os(iOS)
        _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])
        #endif
    }

    private static func postToSystem(_ post: PostedNotification, completion: @escaping (Bool) -> Void) {
        #if os(iOS)
        let content = UNMutableNotificationContent()
        content.title = post.title
        content.body = post.body
        content.threadIdentifier = post.threadIdentifier
        content.sound = .default
        content.categoryIdentifier = post.categoryIdentifier
        content.userInfo = [notificationIDKey: Int64(post.notificationId)]
        let request = UNNotificationRequest(identifier: "gw7.watch.\(post.notificationId)", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request) { error in completion(error == nil) }
        #else
        completion(false)
        #endif
    }
}
