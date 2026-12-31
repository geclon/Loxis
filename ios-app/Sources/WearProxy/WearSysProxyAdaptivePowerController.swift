import CoreBluetooth
import Foundation

internal final class WearSysProxyAdaptivePowerController {
    weak var manager: WearSysProxyManager!
    let bleQueue: DispatchQueue

    init(queue: DispatchQueue) {
        bleQueue = queue
    }

    var _adaptivePowerEnabled = true
    var _sleepHighLatencyEnabled = false
    var adaptiveTelemetryHandler: ((WearSysProxyManager.AdaptivePowerTelemetry) -> Void)?

    var adaptivePowerEnabled: Bool {
        get { manager.onBleQueue { _adaptivePowerEnabled } }
        set {
            manager.onBleQueue {
                guard _adaptivePowerEnabled != newValue else { return }
                _adaptivePowerEnabled = newValue
                if !newValue {
                    manager.keepAlive.pendingAdaptiveReprobeNotify = false
                    if currentAdaptiveEpoch != 0, let peerID = activeAdaptiveCentralID {
                        sendAdaptiveRollback(to: peerID, central: activeAdaptiveCentral)
                    }
                    resetAdaptivePower(preserveRollback: true)
                } else if !isAdaptiveEpochActive {
                    manager.keepAlive.triggerAdaptiveReprobeIfNeeded()
                }
            }
        }
    }

    var sleepHighLatencyEnabled: Bool {
        get { manager.onBleQueue { _sleepHighLatencyEnabled } }
        set {
            manager.onBleQueue {
                guard _sleepHighLatencyEnabled != newValue else { return }
                _sleepHighLatencyEnabled = newValue
                guard isAdaptiveEpochActive, let peerID = activeAdaptiveCentralID else { return }
                negotiatedAdaptiveFlags = LinkPowerProtocol.negotiateCapabilities(
                    peerFlags: lastPeerAdaptiveFlags,
                    sleepHighLatencyEnabled: _sleepHighLatencyEnabled
                )
                manager.logMessage("⚙️ BLE 0xD7 CAPS updated (epoch=\(currentAdaptiveEpoch), flags=\(Self.formatFlagsHex(negotiatedAdaptiveFlags)))")
                sendAdaptiveNotification(.caps(negotiatedAdaptiveFlags), epoch: currentAdaptiveEpoch,
                                         to: peerID, central: activeAdaptiveCentral)
                applyDesiredConnectionLatency(for: activeAdaptiveCentral, peerID: peerID)
            }
        }
    }

    var onAdaptiveTelemetry: ((WearSysProxyManager.AdaptivePowerTelemetry) -> Void)? {
        get { manager.onBleQueue { adaptiveTelemetryHandler } }
        set {
            manager.onBleQueue {
                adaptiveTelemetryHandler = newValue
                publishAdaptiveTelemetry()
            }
        }
    }
    var currentAdaptiveEpoch: UInt32 = 0
    var isAdaptiveEpochActive: Bool { currentAdaptiveEpoch != 0 && _adaptivePowerEnabled }
    var activeAdaptiveCentral: CBCentral?
    var activeAdaptiveCentralID: UUID?
    var keepAliveCentral: CBCentral?
    var localAdaptiveSeq: UInt16 = 0
    var lastReceivedAdaptiveSeq: UInt16 = 0
    var lastAdaptiveHello: LinkPowerFrame?
    var lastAdaptiveIntent: (frame: LinkPowerFrame, result: LinkPowerAckResult)?
    var lastPeerAdaptiveFlags: LinkPowerFlags = []
    var negotiatedAdaptiveFlags: LinkPowerFlags = []
    var currentDesiredGear: LinkPowerGear = .activeBurst
    var lastAdaptiveObservation: LinkPowerFrame.Observation?

    struct AdaptiveNotification {
        let frame: LinkPowerFrame
        let centralID: UUID
        let sessionEpoch: UInt32

        var isEpochRollback: Bool { sessionEpoch == 0 && frame.payload == .wake(.rollback) }
    }

    // Keep wire sequence order when CoreBluetooth backpressures CAPS, ACK, or WAKE.
    var pendingAdaptiveNotifications: [AdaptiveNotification] = []
    var lastRequestedLatency: (centralID: UUID, tier: WearSysProxyManager.DesiredLatencyTier)?
    var burstLatencyRetry: DispatchWorkItem?
    var burstLatencyRetryCount = 0
    var slowBurstLatencyRetryRequested = false
    var confirmedBurstLatencyPeerID: UUID?
    var isBurstLatencyConfirmed: Bool {
        guard let activeAdaptiveCentralID else { return false }
        return activeAdaptiveCentralID == confirmedBurstLatencyPeerID
    }
    // Match the watch governor's retry budget and allow time for the controller update.
    static let burstLatencyRetryDelay: DispatchTimeInterval = .milliseconds(1_250)
    static let slowBurstLatencyRetryDelay: DispatchTimeInterval = .seconds(5)
    static let maxBurstLatencyRetries = 3
    var adaptiveNotifyForTesting: ((LinkPowerFrame, UUID) -> Bool)?
    var desiredGearForTesting: ((LinkPowerGear, UUID) -> Void)?
    var desiredLatencyForTesting: ((WearSysProxyManager.DesiredLatencyTier, UUID) -> Void)?
    var requestLatencyForTesting: ((WearSysProxyManager.DesiredLatencyTier, UUID) -> Void)?
    var simulatedV1DataTrafficIdleForTesting: Bool?
    func handleAdaptiveFrame(_ frame: LinkPowerFrame, from peerID: UUID, central: CBCentral?) {
        // Until teardown drops the old ACL, HELLO belongs to the link being reset.
        guard manager.shouldRun, !manager.acl.isAclResetTeardownInProgress else { return }
        let matchesEpoch = isAdaptiveEpochActive && frame.epoch == currentAdaptiveEpoch &&
            peerID == activeAdaptiveCentralID
        // Serial arithmetic allows a UInt16 stream to wrap without accepting old frames.
        let advance = frame.seq &- lastReceivedAdaptiveSeq
        let isNewSequence = advance != 0 && advance < 0x8000

        switch frame.payload {
        case .hello(let peerFlags):
            // Without an active power epoch, interval probes and restarts look
            // identical. Only answer an explicit query from the selected watch.
            #if os(iOS)
            let reprobe: LinkPowerFlags = peerFlags.contains(.featureReprobe) &&
                manager.featureChannel.isWaitingForHello && manager.featureChannel.matchesWatch(peerID)
                ? .featureReprobe : []
            #else
            let reprobe: LinkPowerFlags = []
            #endif
            guard _adaptivePowerEnabled else {
                manager.logMessage("🛡️ BLE 0xD7 HELLO (epoch=\(frame.epoch)) -> CAPS \(Self.formatFlagsHex(reprobe)) (adaptive power control disabled)")
                sendAdaptiveNotification(.caps(reprobe), epoch: frame.epoch, to: peerID, central: central)
                return
            }
            guard activeAdaptiveCentralID == nil || activeAdaptiveCentralID == peerID,
                  !matchesEpoch || isNewSequence || lastAdaptiveHello == frame else { return }
            let flags = LinkPowerProtocol.negotiateCapabilities(peerFlags: peerFlags,
                                                              sleepHighLatencyEnabled: _sleepHighLatencyEnabled)
            if flags.contains(.adaptiveControlV1) {
                if !matchesEpoch {
                    resetAdaptivePower(publish: false)
                    currentAdaptiveEpoch = frame.epoch
                    activeAdaptiveCentralID = peerID
                    activeAdaptiveCentral = central
                    keepAliveCentral = central
                    lastReceivedAdaptiveSeq = frame.seq
                    negotiatedAdaptiveFlags = flags
                    applyDesiredConnectionLatency(for: central, peerID: peerID)
                    publishAdaptiveTelemetry()
                } else if isNewSequence {
                    lastReceivedAdaptiveSeq = frame.seq
                }
                lastAdaptiveHello = frame
                negotiatedAdaptiveFlags = flags
                manager.keepAlive.stopBleIntervalProbeTimer()
                manager.keepAlive.pendingKeepAliveProbeNotify = false
                manager.keepAlive.pendingKeepAliveResetNotify = false
            }
            lastPeerAdaptiveFlags = peerFlags
            manager.keepAlive.pendingAdaptiveReprobeNotify = false
            let reply = flags.union(reprobe)
            manager.logMessage("🤝 BLE 0xD7 HELLO -> CAPS (epoch=\(frame.epoch), flags=\(Self.formatFlagsHex(reply)))")
            sendAdaptiveNotification(.caps(reply), epoch: frame.epoch, to: peerID, central: central)

        case .intent(let reason):
            let result: LinkPowerAckResult
            var isDuplicateRetry = false
            if !matchesEpoch {
                result = .rejectedEpoch
            } else if let lastAdaptiveIntent, lastAdaptiveIntent.frame == frame {
                // An ACK retry must not undo a local wake or reapply latency.
                result = lastAdaptiveIntent.result
                isDuplicateRetry = true
            } else if !isNewSequence {
                result = .busy
            } else {
                lastReceivedAdaptiveSeq = frame.seq
                let isPendingWakeBusy = frame.gear != .activeBurst && hasPendingWake(for: peerID)
                let isDownshiftTrafficBusy = frame.gear.rawValue > currentDesiredGear.rawValue &&
                    !isV1DataTrafficIdleForAdaptiveDownshift()
                if isPendingWakeBusy || isDownshiftTrafficBusy {
                    result = .busy
                } else if (frame.gear == .interactiveBalanced && !negotiatedAdaptiveFlags.contains(.adaptiveBalanced)) ||
                    (frame.gear == .dozeSleep && !negotiatedAdaptiveFlags.contains(.adaptiveSleep)) {
                    result = .rejectedUnsupported
                } else {
                    if frame.gear != currentDesiredGear {
                        if currentDesiredGear == .activeBurst {
                            confirmedBurstLatencyPeerID = nil
                        }
                        resetBurstLatencyRetry()
                    }
                    currentDesiredGear = frame.gear
                    applyDesiredConnectionLatency(for: central ?? activeAdaptiveCentral, peerID: peerID)
                    publishAdaptiveTelemetry()
                    result = .accepted
                }
                lastAdaptiveIntent = (frame, result)
            }
            if !isDuplicateRetry {
                manager.logMessage("🔄 BLE 0xD7 INTENT: gear=\(frame.gear.logName), reason=\(reason.logName) -> \(result.logName)")
            }
            sendAdaptiveNotification(.ack(ackedType: .intent, result: result), epoch: frame.epoch,
                                     to: peerID, central: central, seq: frame.seq, gear: frame.gear)

        case .obs(let observation):
            guard matchesEpoch else {
                if _adaptivePowerEnabled && frame.epoch != 0 {
                    manager.logMessage("⚠️ BLE 0xD7 OBS epoch mismatch (got=\(frame.epoch), cur=\(currentAdaptiveEpoch)) -> ACK(.rejectedEpoch)")
                    sendAdaptiveNotification(.ack(ackedType: .obs, result: .rejectedEpoch),
                                             epoch: frame.epoch, to: peerID, central: central,
                                             seq: frame.seq, gear: frame.gear)
                }
                return
            }
            guard isNewSequence else { return }
            lastReceivedAdaptiveSeq = frame.seq
            guard observation.status == 0 && observation.intervalUnits > 0 else {
                updateBurstLatencyRetry(for: observation)
                return
            }
            let previousObs = lastAdaptiveObservation
            let previousMs = previousObs.map { Int(Double($0.intervalUnits) * 1.25) }
            lastAdaptiveObservation = observation
            let ms = Int(Double(observation.intervalUnits) * 1.25)
            manager.keepAlive.currentBleIntervalMs = ms
            manager.l2cap.v1Session?.updateBleIntervalMs(ms)
            updateBurstLatencyRetry(for: observation)
            manager.onBleIntervalChange?(ms)
            publishAdaptiveTelemetry()
            if previousMs != ms || previousObs?.peripheralLatency != observation.peripheralLatency {
                if observation.peripheralLatency != 0xFFFF {
                    let lat = Int(observation.peripheralLatency)
                    let effMs = Int((Double(observation.intervalUnits) * 1.25 * Double(lat + 1)).rounded())
                    manager.logMessage("📶 BLE (0xD7): \(ms)ms, latency=\(lat) (effective \(effMs)ms)")
                } else {
                    manager.logMessage("📶 BLE (0xD7): \(ms)ms")
                }
            }

        case .caps, .ack, .wake:
            break
        }
    }

    var adaptiveTelemetry: WearSysProxyManager.AdaptivePowerTelemetry {
        WearSysProxyManager.AdaptivePowerTelemetry(epoch: currentAdaptiveEpoch, gear: currentDesiredGear,
                               observation: lastAdaptiveObservation)
    }

    func publishAdaptiveTelemetry() {
        adaptiveTelemetryHandler?(adaptiveTelemetry)
    }

    func resetAdaptivePower(publish: Bool = true, preserveRollback: Bool = false) {
        let wasActive = currentAdaptiveEpoch != 0
        currentAdaptiveEpoch = 0
        activeAdaptiveCentral = nil
        activeAdaptiveCentralID = nil
        localAdaptiveSeq = 0
        lastReceivedAdaptiveSeq = 0
        lastAdaptiveHello = nil
        lastAdaptiveIntent = nil
        lastPeerAdaptiveFlags = []
        negotiatedAdaptiveFlags = []
        currentDesiredGear = .activeBurst
        resetBurstLatencyRetry()
        lastAdaptiveObservation = nil
        manager.keepAlive.pendingAdaptiveReprobeNotify = false
        pendingAdaptiveNotifications.removeAll { !preserveRollback || !$0.isEpochRollback }
        if wasActive && publish { publishAdaptiveTelemetry() }
    }

    func clearAdaptiveConnection() {
        confirmedBurstLatencyPeerID = nil
        resetAdaptivePower()
        keepAliveCentral = nil
        lastRequestedLatency = nil
    }

    func applyDesiredConnectionLatency(for central: CBCentral?, peerID: UUID? = nil) {
        guard let id = central?.identifier ?? peerID else { return }
        let isActiveForPeer = isAdaptiveEpochActive && activeAdaptiveCentralID == id
        let gear = isActiveForPeer ? currentDesiredGear : .activeBurst
        let sleepHighLatency = isActiveForPeer ? negotiatedAdaptiveFlags.contains(.sleepHighLatency) : _sleepHighLatencyEnabled
        let tier = WearSysProxyManager.desiredLatencyTier(for: gear, sleepHighLatencyEnabled: sleepHighLatency)
        desiredGearForTesting?(gear, id)
        desiredLatencyForTesting?(tier, id)
        if lastRequestedLatency?.centralID != id || lastRequestedLatency?.tier != tier {
            _ = requestConnectionLatency(tier, for: central, peerID: id)
        }
        if isActiveForPeer, lastAdaptiveObservation != nil {
            scheduleBurstLatencyRetry()
        }
    }

    func requestConnectionLatency(_ tier: WearSysProxyManager.DesiredLatencyTier, for central: CBCentral?, peerID: UUID) -> Bool {
        if let requestLatencyForTesting {
            requestLatencyForTesting(tier, peerID)
            lastRequestedLatency = (peerID, tier)
            return true
        }
        #if os(iOS)
        guard let central, let peripheralManager = manager.peripheralManager, peripheralManager.state == .poweredOn else { return false }
        let targetLatency: CBPeripheralManagerConnectionLatency
        switch tier {
        case .low: targetLatency = .low
        case .medium: targetLatency = .medium
        case .high: targetLatency = .high
        }
        peripheralManager.setDesiredConnectionLatency(targetLatency, for: central)
        lastRequestedLatency = (peerID, tier)
        return true
        #else
        return false
        #endif
    }

    func updateBurstLatencyRetry(for observation: LinkPowerFrame.Observation) {
        guard observation.source == .onConnectionUpdated,
              observation.status != 0 || observation.intervalUnits > 0 else { return }
        if observation.status != 0 && isBurstLatencyConfirmed { return }
        // One unit is 1.25 ms. Use the same <=15 ms / latency 0 target as the watch.
        if observation.status == 0 {
            let confirmed = currentDesiredGear == .activeBurst &&
                (1...12).contains(observation.intervalUnits) && observation.peripheralLatency == 0
            confirmedBurstLatencyPeerID = confirmed ? activeAdaptiveCentralID : nil
        }
        if isBurstLatencyConfirmed {
            resetBurstLatencyRetry()
        } else if currentDesiredGear == .activeBurst {
            scheduleBurstLatencyRetry()
        }
    }

    func resetBurstLatencyRetry() {
        burstLatencyRetry?.cancel()
        burstLatencyRetry = nil
        burstLatencyRetryCount = 0
        slowBurstLatencyRetryRequested = false
    }

    var nextBurstLatencyRetryDelay: DispatchTimeInterval {
        burstLatencyRetryCount < Self.maxBurstLatencyRetries ? Self.burstLatencyRetryDelay : Self.slowBurstLatencyRetryDelay
    }

    func scheduleBurstLatencyRetry() {
        guard burstLatencyRetry == nil, manager.shouldRun, isAdaptiveEpochActive,
              currentDesiredGear == .activeBurst, !isBurstLatencyConfirmed,
              burstLatencyRetryCount < Self.maxBurstLatencyRetries || slowBurstLatencyRetryRequested,
              activeAdaptiveCentral != nil || requestLatencyForTesting != nil else { return }
        if burstLatencyRetryCount >= Self.maxBurstLatencyRetries {
            slowBurstLatencyRetryRequested = false
        }
        let work = DispatchWorkItem { [weak manager] in manager?.adaptive.reassertBurstLatency() }
        burstLatencyRetry = work
        if requestLatencyForTesting == nil {
            bleQueue.asyncAfter(deadline: .now() + nextBurstLatencyRetryDelay, execute: work)
        }
    }

    func reassertBurstLatency() {
        burstLatencyRetry = nil
        guard manager.shouldRun, isAdaptiveEpochActive, currentDesiredGear == .activeBurst,
              !isBurstLatencyConfirmed,
              let peerID = activeAdaptiveCentralID,
              requestConnectionLatency(.low, for: activeAdaptiveCentral, peerID: peerID) else { return }
        if burstLatencyRetryCount < Self.maxBurstLatencyRetries {
            burstLatencyRetryCount += 1
            manager.logMessage("🔄 BLE 0xD7: reasserted low connection latency (\(burstLatencyRetryCount)/\(Self.maxBurstLatencyRetries))")
        } else {
            manager.logMessage("🔄 BLE 0xD7: reasserted low connection latency during V1 traffic")
        }
        scheduleBurstLatencyRetry()
    }

    func applyLegacyKeepAliveReadLatency(for central: CBCentral?, peerID: UUID? = nil) {
        guard !isAdaptiveEpochActive else { return }
        applyDesiredConnectionLatency(for: central, peerID: peerID)
    }

    func hasPendingWake(for peerID: UUID) -> Bool {
        pendingAdaptiveNotifications.contains { $0.centralID == peerID && $0.frame.type == .wake }
    }

    func isV1DataTrafficIdleForAdaptiveDownshift() -> Bool {
        if let simulatedV1DataTrafficIdleForTesting { return simulatedV1DataTrafficIdleForTesting }
        #if os(iOS)
        if manager.healthMailbox.isPullActive { return false }
        #endif
        return manager.l2cap.v1Session?.isDataTrafficIdle(minIdleSeconds: 3.0) ?? true
    }

    func handleV1Activity(reason: LinkPowerReason, onlyFromSleep: Bool, refreshActiveBurst: Bool) {
        guard manager.shouldRun, !onlyFromSleep || currentDesiredGear == .dozeSleep else { return }
        guard isAdaptiveEpochActive, let peerID = activeAdaptiveCentralID else {
            applyDesiredConnectionLatency(for: keepAliveCentral)
            return
        }
        let previousGear = currentDesiredGear
        guard previousGear != .activeBurst || refreshActiveBurst else { return }
        if previousGear != .activeBurst {
            currentDesiredGear = .activeBurst
            applyDesiredConnectionLatency(for: activeAdaptiveCentral, peerID: peerID)
            publishAdaptiveTelemetry()
            manager.logMessage("⚡ BLE 0xD7 WAKE: \(previousGear.logName) -> \(LinkPowerGear.activeBurst.logName) (\(reason.logName))")
        }
        if reason == .v1Traffic && !isBurstLatencyConfirmed {
            // Carry traffic activity through the fast attempts until it can arm a slow retry.
            slowBurstLatencyRetryRequested = true
            scheduleBurstLatencyRetry()
        }
        guard !hasPendingWake(for: peerID) else { return }
        sendAdaptiveNotification(.wake(reason), epoch: currentAdaptiveEpoch, to: peerID, central: activeAdaptiveCentral)
    }

    func sendAdaptiveRollback(to peerID: UUID, central: CBCentral?) {
        // Supersede queued traffic from the closing epoch with its final WAKE.
        pendingAdaptiveNotifications.removeAll()
        let previousEpoch = currentAdaptiveEpoch
        currentDesiredGear = .activeBurst
        manager.logMessage("↩️ BLE 0xD7 ROLLBACK (epoch=\(previousEpoch)) -> legacy ACTIVE_BURST")
        sendAdaptiveNotification(.wake(.rollback), epoch: previousEpoch, to: peerID, central: central)
        applyDesiredConnectionLatency(for: central, peerID: peerID)
    }

    func sendAdaptiveNotification(_ payload: LinkPowerFrame.Payload, epoch: UInt32,
                                          to peerID: UUID, central: CBCentral?,
                                          seq: UInt16? = nil, gear: LinkPowerGear? = nil) {
        if seq == nil { localAdaptiveSeq &+= 1 }
        let frame = LinkPowerFrame(gear: gear ?? currentDesiredGear, epoch: epoch,
                                   seq: seq ?? localAdaptiveSeq, payload: payload)
        // A final rollback belongs to the post-reset queue, but carries the old epoch on the wire.
        let sessionEpoch = !_adaptivePowerEnabled || payload == .wake(.rollback) ? 0 : currentAdaptiveEpoch
        let notification = AdaptiveNotification(frame: frame, centralID: peerID, sessionEpoch: sessionEpoch)
        if pendingAdaptiveNotifications.isEmpty,
           transmitAdaptiveNotification(notification, to: central) { return }
        // Bound the queue and reserve one slot for a local WAKE.
        let limit = frame.type == .wake ? 32 : 31
        if pendingAdaptiveNotifications.count < limit { pendingAdaptiveNotifications.append(notification) }
    }

    func transmitAdaptiveNotification(_ notification: AdaptiveNotification, to central: CBCentral?) -> Bool {
        if let adaptiveNotifyForTesting {
            return adaptiveNotifyForTesting(notification.frame, notification.centralID)
        }
        guard let central, let peripheralManager = manager.peripheralManager, peripheralManager.state == .poweredOn,
              let char = manager.keepAlive.keepAliveCharacteristic else { return false }
        return peripheralManager.updateValue(notification.frame.encode(), for: char, onSubscribedCentrals: [central])
    }

    func flushAdaptiveNotifications() {
        let subscribers = manager.keepAlive.keepAliveCharacteristic?.subscribedCentrals ?? []
        while let notification = pendingAdaptiveNotifications.first {
            let central = subscribers.first { $0.identifier == notification.centralID }
            if notification.sessionEpoch != currentAdaptiveEpoch ||
                (central == nil && adaptiveNotifyForTesting == nil) {
                pendingAdaptiveNotifications.removeFirst()
                continue
            }
            guard transmitAdaptiveNotification(notification, to: central) else { return }
            pendingAdaptiveNotifications.removeFirst()
        }
    }

    static func formatFlagsHex(_ flags: LinkPowerFlags) -> String {
        String(format: "0x%02X", flags.rawValue)
    }

    func shouldClearAdaptiveConnectionOnCentralDisconnect(subscribedCentralIDs: [UUID]) -> Bool {
        guard let activeAdaptiveCentralID else { return true }
        return !subscribedCentralIDs.contains(activeAdaptiveCentralID)
    }
}
