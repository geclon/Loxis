import Foundation
import CoreFoundation

// MARK: - Dedicated L2CAP I/O RunLoop Thread

final class L2CAPRunLoopThread: Thread {
    private let stateLock = NSLock()
    private let readySemaphore = DispatchSemaphore(value: 0)
    private var cfRunLoop: CFRunLoop?
    private var keepAlivePort: Port?
    private var retryTimer: CFRunLoopTimer?
    private var isStarted = false
    private var isStopped = false

    override init() {
        super.init()
        name = "com.loxis.app.l2cap.io"
        qualityOfService = .userInteractive
    }

    func startAndWait() {
        stateLock.lock()
        guard !isStarted && !isStopped else {
            stateLock.unlock()
            return
        }
        isStarted = true
        stateLock.unlock()
        start()
        readySemaphore.wait()
    }

    override func main() {
        let currentRunLoop = RunLoop.current
        let currentCFRunLoop = CFRunLoopGetCurrent()
        let port = NSMachPort()
        currentRunLoop.add(port, forMode: .default)

        stateLock.lock()
        let stoppedEarly = isStopped
        if !stoppedEarly {
            cfRunLoop = currentCFRunLoop
            keepAlivePort = port
        }
        stateLock.unlock()

        readySemaphore.signal()

        if stoppedEarly {
            currentRunLoop.remove(port, forMode: .default)
            return
        }

        while !isCancelled {
            stateLock.lock()
            let stopped = isStopped
            stateLock.unlock()
            if stopped { break }

            autoreleasepool {
                _ = currentRunLoop.run(mode: .default, before: .distantFuture)
            }
        }

        currentRunLoop.remove(port, forMode: .default)
        stateLock.lock()
        keepAlivePort = nil
        cfRunLoop = nil
        stateLock.unlock()
    }

    @discardableResult
    func perform(_ block: @escaping () -> Void) -> Bool {
        stateLock.lock()
        guard !isStopped, let rl = cfRunLoop else {
            stateLock.unlock()
            return false
        }
        CFRunLoopPerformBlock(rl, CFRunLoopMode.commonModes.rawValue, block)
        CFRunLoopWakeUp(rl)
        stateLock.unlock()
        return true
    }

    @discardableResult
    func perform(after delay: TimeInterval, _ block: @escaping () -> Void) -> Bool {
        stateLock.lock()
        guard !isStopped, let rl = cfRunLoop else {
            stateLock.unlock()
            return false
        }
        let fireDate = CFAbsoluteTimeGetCurrent() + max(0.0, delay)
        let timer = CFRunLoopTimerCreateWithHandler(kCFAllocatorDefault, fireDate, 0, 0, 0) { _ in
            block()
        }
        if let timer = timer {
            if let previous = retryTimer {
                CFRunLoopTimerInvalidate(previous)
            }
            retryTimer = timer
            CFRunLoopAddTimer(rl, timer, .commonModes)
            CFRunLoopWakeUp(rl)
        }
        stateLock.unlock()
        return timer != nil
    }

    func stop() {
        stateLock.lock()
        guard !isStopped else {
            stateLock.unlock()
            return
        }
        isStopped = true
        let rl = cfRunLoop
        let port = keepAlivePort
        let timer = retryTimer
        retryTimer = nil
        stateLock.unlock()

        cancel()
        if let timer = timer {
            CFRunLoopTimerInvalidate(timer)
        }
        port?.invalidate()
        if let rl = rl {
            CFRunLoopPerformBlock(rl, CFRunLoopMode.commonModes.rawValue) {
                CFRunLoopStop(CFRunLoopGetCurrent())
            }
            CFRunLoopStop(rl)
            CFRunLoopWakeUp(rl)
        }
    }
}
