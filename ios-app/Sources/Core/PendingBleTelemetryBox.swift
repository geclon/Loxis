import Foundation

final class PendingBleTelemetryBox: @unchecked Sendable {
    enum Event {
        case interval(Int?)
        case adaptive(WearSysProxyManager.AdaptivePowerTelemetry)
    }

    private let lock = NSLock()
    private var events: [Event] = []
    private var isAcceptingEvents = true

    func append(_ event: Event) {
        lock.lock()
        if isAcceptingEvents {
            events.append(event)
        }
        lock.unlock()
    }

    func drain() -> [Event] {
        lock.lock()
        let drained = events
        events.removeAll(keepingCapacity: true)
        lock.unlock()
        return drained
    }

    func stopAndClear() {
        lock.lock()
        isAcceptingEvents = false
        events.removeAll()
        lock.unlock()
    }

    func resumeAcceptingEvents() {
        lock.lock()
        isAcceptingEvents = true
        lock.unlock()
    }
}
