import CoreBluetooth
import Foundation

#if os(iOS)
internal final class WearSysProxyFeatureBridge {
    weak var manager: WearSysProxyManager!
    let bleQueue: DispatchQueue

    init(queue: DispatchQueue) {
        bleQueue = queue
    }

    var featureL2CAPPeer: UUID? {
        didSet { proxyFileControlEpoch = UUID() }
    }
    private(set) var proxyFileControlEpoch = UUID()
    private var isReattachingHealthWatch = false
    var featureServiceAddTimeoutWorkItem: DispatchWorkItem?
    func prepareFeatureServiceForAdvertising(on pm: CBPeripheralManager) -> Bool {
        manager.featureChannel.installIfNeeded(on: pm)
        guard manager.featureChannel.isWaitingForServiceRegistration else { return true }
        if !pm.isAdvertising, featureServiceAddTimeoutWorkItem == nil {
            let timeout = DispatchWorkItem { [weak manager] in
                guard let manager else { return }
                manager.feature.featureServiceAddTimeoutWorkItem = nil
                manager.featureChannel.stopWaitingForServiceRegistration()
                manager.keepAlive.startKeepAliveAdvertisingIfNeeded()
            }
            featureServiceAddTimeoutWorkItem = timeout
            bleQueue.asyncAfter(deadline: .now() + 1.0, execute: timeout)
        }
        return false
    }

    func cancelFeatureServiceAddTimeout() {
        featureServiceAddTimeoutWorkItem?.cancel()
        featureServiceAddTimeoutWorkItem = nil
    }

    func configure() {
        manager.featureChannel.isHealthWatch = { [weak manager] id in
            guard let manager else { return false }
            if let w = manager.connector.watchPeripheral, w.identifier == id, w.state == .connected {
                return true
            }
            // Auto-heal central handle when L2CAP/KeepAlive already holds a live connection to `id`.
            // Guard against re-entrancy because `reattachConnectedPeripheralDuringLiveSession` calls `validatePeer()`.
            guard !manager.feature.isReattachingHealthWatch else { return false }
            manager.feature.isReattachingHealthWatch = true
            defer { manager.feature.isReattachingHealthWatch = false }
            manager.connector.ensureConnectedPeripheralForLivePeer(id)
            guard let w = manager.connector.watchPeripheral else { return false }
            return w.identifier == id && w.state == .connected
        }
        manager.featureChannel.healthSessionEnded = { [weak manager] in manager?.healthMailbox.sessionEnded() }
        manager.featureChannel.beginHealthCommand = { [weak manager] in manager?.healthMailbox.beginCommand() }
        manager.featureChannel.endHealthCommand = { [weak manager] in manager?.healthMailbox.endCommand() }
        manager.featureChannel.authorizeHealth = { [weak manager] id,done in
            guard let manager else {done(false);return};manager.healthMailbox.authorize(id,done:done)
        }
        manager.featureChannel.confirmHealth = { [weak manager] data,id,done in
            guard let manager else {done(false);return}
            manager.healthMailbox.confirm(data,for:id,done:done)
        }
        HealthPhoneSync.shared.installPull { [weak manager] id, authorization, done in
            guard let manager else { done(false); return }
            manager.bleQueue.async(execute: DispatchWorkItem { [weak manager] in
                guard let manager, HealthPhoneSync.shared.authorizationToken(id) == authorization,
                      manager.healthMailbox.start(id, completion: done) else {
                    done(false)
                    return
                }
            })
        }
        manager.featureChannel.healthReady = { [weak manager] id in manager?.healthMailbox.start(id) == true }
        manager.featureChannel.onLog = { [weak manager] message in manager?.logMessage(message) }
        manager.featureChannel.matchesWatch = { [weak manager] id in
            guard let manager, manager.shouldRun, !manager.acl.isAclResetTeardownInProgress else { return false }
            let watch = manager.feature.featureL2CAPPeer ??
                manager.connector.subscribedWatchID ??
                manager.connector.watchPeripheral?.identifier
            let subscribers = manager.keepAlive.keepAliveCharacteristic?.subscribedCentrals?.map(\.identifier) ?? []
            return FeaturePeerGuard.matchesWatch(id, activeWatch: watch, keepAliveSubscribers: subscribers)
        }
        manager.featureChannel.canUseLink = { [weak manager] in
            guard let manager else { return false }
            return manager.shouldRun && !manager.acl.isAclResetTeardownInProgress &&
                !manager.keepAlive.pendingKeepAliveResetNotify &&
                !manager.adaptive.pendingAdaptiveNotifications.contains(where: \.isEpochRollback)
        }
        manager.featureChannel.isInternetIdle = { [weak manager] now in
            guard let manager, !(manager.keepAlive.pendingKeepAliveProbeNotify && manager.keepAlive.currentBleIntervalMs == nil),
                  !manager.keepAlive.pendingAdaptiveReprobeNotify else { return false }
            return manager.l2cap.v1Session?.isInternetTrafficIdleForBulkDrop(minIdleSeconds: 0.25, now: now) ?? true
        }
    }

    func setPeer(_ peer: UUID?) {
        featureL2CAPPeer = peer
        if let peer {
            manager.connector.ensureConnectedPeripheralForLivePeer(peer)
        }
        validatePeer()
    }

    func validatePeer() {
        if let peer = featureL2CAPPeer ?? manager.connector.subscribedWatchID {
            manager.connector.ensureConnectedPeripheralForLivePeer(peer)
        }
        manager.featureChannel.validatePeer()
        manager.featureChannel.healthConnected()
    }
    func platformReady() { manager.featureChannel.platformReady() }

    func endSession() {
        featureL2CAPPeer = nil
        manager.featureChannel.endSession()
    }

    func resetLink() {
        featureL2CAPPeer = nil
        cancelFeatureServiceAddTimeout()
        manager.featureChannel.resetLink()
    }

    private weak var restorationOwner: CBPeripheralManager?
    private var restoredServices: [CBMutableService] = []

    func queueRestoredServices(_ services: [CBMutableService], on peripheral: CBPeripheralManager) {
        restorationOwner = peripheral
        restoredServices = services.filter { $0.uuid == FeatureChannel.serviceID }
        if peripheral.state == .poweredOn { applyRestoredServices(on: peripheral) }
    }

    func applyRestoredServices(on peripheral: CBPeripheralManager) {
        guard restorationOwner === peripheral, peripheral.state == .poweredOn else { return }
        restorationOwner = nil
        let services = restoredServices
        restoredServices = []
        var retainedService: CBMutableService?
        var removedCount = 0
        var seen = Set<ObjectIdentifier>()
        for service in services {
            guard seen.insert(ObjectIdentifier(service)).inserted else { continue }
            if retainedService == nil, manager.featureChannel.restore(service, on: peripheral) {
                retainedService = service
            } else {
                peripheral.remove(service)
                removedCount += 1
            }
        }
        manager.logMessage("Feature GATT restoration: retained=\(retainedService != nil), removed=\(removedCount)")
    }

    func didSubscribe(to characteristic: CBCharacteristic) -> Bool {
        guard characteristic.uuid == FeatureChannel.outputID else { return false }
        manager.logMessage("Feature GATT indication subscription enabled")
        return true
    }

    func didUnsubscribe(_ central: CBCentral, from characteristic: CBCharacteristic) -> Bool {
        manager.featureChannel.unsubscribed(central, characteristic: characteristic)
        guard characteristic.uuid == FeatureChannel.outputID else { return false }
        manager.logMessage("Feature GATT indication subscription disabled")
        return true
    }

    func didAdd(_ service: CBService, on peripheral: CBPeripheralManager, error: Error?) -> Bool {
        if service.uuid == FeatureChannel.serviceID {
            guard peripheral === manager.peripheralManager else { return true }
            guard manager.featureChannel.didAdd(service, error: error) else {
                if error == nil, let staleService = service as? CBMutableService {
                    peripheral.remove(staleService)
                }
                return true
            }
            cancelFeatureServiceAddTimeout()
            if let error { manager.logMessage("Feature GATT registration failed: \(error.localizedDescription)") }
            else { manager.logMessage("Feature GATT service registered") }
            manager.keepAlive.startKeepAliveAdvertisingIfNeeded()
            return true
        }
        return false
    }

    func didReceiveWrite(_ requests: [CBATTRequest], first: CBATTRequest, on peripheral: CBPeripheralManager) -> Bool {
        if requests.contains(where: { $0.characteristic.uuid == FeatureChannel.inputID }) {
            guard peripheral === manager.peripheralManager, requests.count == 1,
                  first.characteristic.uuid == FeatureChannel.inputID else {
                peripheral.respond(to: first, withResult: .invalidAttributeValueLength)
                return true
            }
            peripheral.respond(to: first, withResult: manager.featureChannel.receive(first))
            manager.featureChannel.pump()
            return true
        }
        return false
    }
}
#endif
