import Foundation

#if canImport(CallKit) && os(iOS)
import CallKit
#endif

/// Access the monitor and its callback on the serial queue supplied at initialization.
public final class IosCallStateMonitor: NSObject {
    public private(set) var hasActiveCall = false
    public var onCallStateChanged: ((Bool) -> Void)?

    #if canImport(CallKit) && os(iOS)
    private let queue: DispatchQueue
    private var observer: CXCallObserver?
    #endif

    public init(queue: DispatchQueue = .main) {
        #if canImport(CallKit) && os(iOS)
        self.queue = queue
        #endif
        super.init()
    }

    public func start() {
        #if canImport(CallKit) && os(iOS)
        guard observer == nil else { return }
        let observer = CXCallObserver()
        self.observer = observer
        observer.setDelegate(self, queue: queue)
        updateCallState(from: observer)
        #endif
    }

    public func stop() {
        #if canImport(CallKit) && os(iOS)
        observer?.setDelegate(nil, queue: nil)
        observer = nil
        #endif
        hasActiveCall = false
    }

    internal func applyActiveCallCount(_ count: Int) {
        let active = count > 0
        guard hasActiveCall != active else { return }
        hasActiveCall = active
        onCallStateChanged?(active)
    }

    #if canImport(CallKit) && os(iOS)
    private func updateCallState(from observer: CXCallObserver) {
        applyActiveCallCount(observer.calls.contains { !$0.hasEnded } ? 1 : 0)
    }
    #endif
}

#if canImport(CallKit) && os(iOS)
extension IosCallStateMonitor: CXCallObserverDelegate {
    public func callObserver(_ callObserver: CXCallObserver, callChanged call: CXCall) {
        guard observer === callObserver else { return }
        updateCallState(from: callObserver)
    }
}
#endif
