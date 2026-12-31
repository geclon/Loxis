import Foundation

public enum ReminderAuthorization: Equatable, Sendable {
    case notDetermined, authorized, unavailable
}

@MainActor
public protocol ReminderReading: AnyObject {
    var authorizationStatus: ReminderAuthorization { get }
    func requestAccess() async throws
    func readReminders() async throws -> [ReminderSnapshot]
    func observeChanges(_ handler: @escaping @MainActor () -> Void)
    func stopObservingChanges()
}

public extension ReminderReading {
    func stopObservingChanges() {}
}

#if canImport(EventKit) && os(iOS)
import EventKit

@MainActor
public final class SystemReminderReader: ReminderReading {
    private lazy var store = EKEventStore()
    private var observer: NSObjectProtocol?
    private enum ReadError: Error { case unavailable }

    public init() {}

    deinit {
        if let observer { NotificationCenter.default.removeObserver(observer) }
    }

    public var authorizationStatus: ReminderAuthorization {
        let status = EKEventStore.authorizationStatus(for: .reminder)
        if status == .notDetermined { return .notDetermined }
        if #available(iOS 17.0, *) {
            return status == .fullAccess ? .authorized : .unavailable
        }
        return status == .authorized ? .authorized : .unavailable
    }

    public func requestAccess() async throws {
        if #available(iOS 17.0, *) {
            _ = try await store.requestFullAccessToReminders()
        } else {
            _ = try await store.requestAccess(to: .reminder)
        }
    }

    public func readReminders() async throws -> [ReminderSnapshot] {
        guard authorizationStatus == .authorized else { throw ReadError.unavailable }
        let predicate = store.predicateForReminders(in: nil)
        return try await withCheckedThrowingContinuation { continuation in
            _ = store.fetchReminders(matching: predicate) { reminders in
                guard let reminders else {
                    continuation.resume(throwing: ReadError.unavailable)
                    return
                }
                continuation.resume(returning: reminders.map(Self.snapshot))
            }
        }
    }

    public func observeChanges(_ handler: @escaping @MainActor () -> Void) {
        stopObservingChanges()
        observer = NotificationCenter.default.addObserver(forName: .EKEventStoreChanged, object: nil, queue: .main) { _ in
            Task { @MainActor in handler() }
        }
    }

    public func stopObservingChanges() {
        if let observer { NotificationCenter.default.removeObserver(observer) }
        observer = nil
    }

    private nonisolated static func snapshot(_ reminder: EKReminder) -> ReminderSnapshot {
        var dueAtMs: Int64?
        var dueDay: String?
        if let due = reminder.dueDateComponents {
            var calendar = due.calendar ?? Calendar(identifier: .gregorian)
            let allDay = due.hour == nil && due.minute == nil && due.second == nil
            let utc = TimeZone(secondsFromGMT: 0)!
            calendar.timeZone = allDay ? utc : (due.timeZone ?? .current)
            var components = due
            components.timeZone = calendar.timeZone
            if let date = calendar.date(from: components) {
                dueAtMs = millis(date)
                if allDay {
                    let formatter = ISO8601DateFormatter()
                    formatter.formatOptions = [.withFullDate]
                    formatter.timeZone = utc
                    dueDay = formatter.string(from: date)
                }
            }
        }
        return ReminderSnapshot(reminderId: reminder.calendarItemIdentifier, title: reminder.title ?? "",
                                notes: reminder.notes, dueAtMs: dueAtMs, dueDay: dueDay,
                                priority: reminder.priority, isCompleted: reminder.isCompleted,
                                calendarTitle: reminder.calendar.title, lastModifiedMs: reminder.lastModifiedDate.map(millis))
    }

    private nonisolated static func millis(_ date: Date) -> Int64 {
        Int64((date.timeIntervalSince1970 * 1_000).rounded())
    }
}
#endif
