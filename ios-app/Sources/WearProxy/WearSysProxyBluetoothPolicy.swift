import Foundation
import CoreBluetooth

extension WearSysProxyManager {
    public static let serviceUUID = CBUUID(string: "3675C0FF-21A6-4F96-9984-09D4F10C64F9")
    public static let configCharUUID = CBUUID(string: "C8625A0B-28C8-4460-874D-0CF9A7538B46")
    public static let pingCharUUID = CBUUID(string: "BEDA5ED3-F6EA-4EBA-81B6-71314980E3A8")
    public static let keepAliveServiceUUID = CBUUID(string: "7A1F0010-A898-43E2-B168-302C369E686F")
    public static let keepAliveCharUUID = CBUUID(string: "7A1F0011-A898-43E2-B168-302C369E686F")
    public static let keepAliveIntervalCharUUID = CBUUID(string: "7A1F0012-A898-43E2-B168-302C369E686F")
    public static let mediaRouteStateCharUUID = CBUUID(string: "7A1F0013-A898-43E2-B168-302C369E686F")
    public static let mediaRouteCmdCharUUID = CBUUID(string: "7A1F0014-A898-43E2-B168-302C369E686F")
    public static let keepAliveCharacteristicValue = Data("GW7-KA".utf8)
    public static let keepAliveResetPayload = Data("RESET".utf8)
    public static let keepAliveProbePayload = Data("PROBE".utf8)
    public static let keepAliveCallActivePayload = Data("CALL:1".utf8)
    public static let keepAliveCallInactivePayload = Data("CALL:0".utf8)
    public static let keepAliveCharacteristicProperties: CBCharacteristicProperties = [.read, .notify]
    public static let keepAliveCharacteristicPermissions: CBAttributePermissions = [.readable]
    public static let keepAliveIntervalCharacteristicProperties: CBCharacteristicProperties = [.write, .writeWithoutResponse]
    public static let keepAliveIntervalCharacteristicPermissions: CBAttributePermissions = [.writeable]

    public static func makeKeepAliveCharacteristic() -> CBMutableCharacteristic {
        CBMutableCharacteristic(
            type: keepAliveCharUUID,
            properties: keepAliveCharacteristicProperties,
            value: nil,
            permissions: keepAliveCharacteristicPermissions
        )
    }

    public static func makeKeepAliveIntervalCharacteristic() -> CBMutableCharacteristic {
        CBMutableCharacteristic(
            type: keepAliveIntervalCharUUID,
            properties: keepAliveIntervalCharacteristicProperties,
            value: nil,
            permissions: keepAliveIntervalCharacteristicPermissions
        )
    }

    static func makeKeepAliveService() -> CBMutableService {
        let service = CBMutableService(type: keepAliveServiceUUID, primary: true)
        service.characteristics = [
            makeKeepAliveCharacteristic(),
            makeKeepAliveIntervalCharacteristic(),
            CBMutableCharacteristic(type: mediaRouteStateCharUUID, properties: [.read, .notify],
                                    value: nil, permissions: [.readable]),
            CBMutableCharacteristic(type: mediaRouteCmdCharUUID, properties: [.write, .writeWithoutResponse],
                                    value: nil, permissions: [.writeable])
        ]
        return service
    }

    public static func parseBleIntervalMs(from data: Data) -> Int? {
        guard let raw = String(data: data, encoding: .utf8) else { return nil }
        var cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let lower = cleaned.lowercased()
        if lower.hasSuffix("ms") || lower.hasSuffix("мс") {
            cleaned = String(cleaned.dropLast(2)).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        guard let value = Int(cleaned), value > 0 else { return nil }
        return value
    }

    public static func keepAliveReadPayload(forOffset offset: Int) -> Data? {
        guard offset >= 0, offset <= keepAliveCharacteristicValue.count else {
            return nil
        }
        return keepAliveCharacteristicValue.subdata(in: offset..<keepAliveCharacteristicValue.count)
    }

    public static func reconnectBackoffDelay(attempt: Int) -> TimeInterval {
        guard attempt > 0 else { return initialReconnectBackoffSeconds }
        let shift = min(attempt - 1, 5)
        let delay = initialReconnectBackoffSeconds * pow(2.0, Double(shift))
        return min(delay, maxReconnectBackoffSeconds)
    }

    public static let minScanDiscoveryRssi = -85
    private static let excludedPeripheralNameTokens = [
        "[tv]", " tv", "tv ", "series", "soundbar", "qled", "crystal uhd",
        "monitor", "fridge", "washer", "bravia", "webos"
    ]
    private static let targetWatchNameTokens = [
        "galaxy watch", "watch", "sm-l300", "gw7", "loxis", "wear"
    ]

    public static func seedChangeId(storedValue: Int) -> Int {
        return max(storedValue, 10) + 1
    }

    internal enum DesiredLatencyTier: Equatable {
        case low, medium, high
    }

    internal static func desiredLatencyTier(for gear: LinkPowerGear, sleepHighLatencyEnabled: Bool) -> DesiredLatencyTier {
        switch gear {
        // Watch Central can select 30 ms for balanced without a CoreBluetooth medium holdoff.
        case .activeBurst, .interactiveBalanced: return .low
        case .dozeSleep: return sleepHighLatencyEnabled ? .high : .medium
        }
    }

    // Apple localizes the separator in "Apple Watch" (including U+00A0).
    // Its Device Information service alone is not evidence of Wear OS.
    static func isAppleWatchName(_ name: String) -> Bool {
        let compact = name.lowercased().filter { !$0.isWhitespace }
        return compact.contains("applewatch") || compact.contains("watch")
    }

    static let appleWatchServices: Set<CBUUID> = [
        CBUUID(string: "D0611E78-BBB4-4591-A5F8-487910AE4366"),
        CBUUID(string: "9FA480E0-4967-4542-9390-D343DC5D04AE")
    ]

    static func canReuseWatch(name: String, serviceUUIDs: [CBUUID]) -> Bool {
        guard !isAppleWatchName(name) else { return false }
        return appleWatchServices.isDisjoint(with: serviceUUIDs) ||
            serviceUUIDs.contains(serviceUUID) || serviceUUIDs.contains(where: wearSpecificServices.contains)
    }

    /// A readable KeepAlive attribute is not proof that its reader is a watch.
    /// Current bindings take precedence over service-based or persisted identity.
    static func isVerifiedKeepAlivePeer(
        _ sender: UUID, subscribed: UUID?, live: UUID?, saved: UUID?,
        hasWearService: Bool, reusable: Bool
    ) -> Bool {
        guard reusable else { return false }
        if let subscribed, subscribed != sender { return false }
        if let live, live != sender { return false }
        if subscribed == sender || live == sender { return true }
        if let saved { return sender == saved }
        return hasWearService
    }

    enum KeepAliveSubscriberAdmission: Equatable {
        case rejected, provisional, confirmed
    }

    /// A raw subscription can participate in encrypted Feature negotiation,
    /// but cannot claim the selected slot, request PSM, or alter BLE state.
    static func keepAliveSubscriberAdmission(
        _ sender: UUID, subscribed: UUID?, live: UUID?, saved: UUID?, currentLegacy: UUID?,
        hasWearService: Bool, featureConfirmed: Bool, reusable: Bool, isSubscribed: Bool
    ) -> KeepAliveSubscriberAdmission {
        guard reusable, isSubscribed else { return .rejected }
        if let subscribed, subscribed != sender { return .rejected }
        if let live, live != sender { return .rejected }
        if let currentLegacy, currentLegacy != sender { return .rejected }
        if subscribed == sender || live == sender || currentLegacy == sender || saved == sender {
            return .confirmed
        }
        // A different previously verified legacy watch can only be replaced by
        // current independent Wear service evidence, not an arbitrary subscriber.
        if hasWearService { return .confirmed }
        if saved != nil { return .rejected }
        return featureConfirmed ? .confirmed : .provisional
    }

    static func shouldReplaceWatch(current: UUID?, subscriber: UUID, hasProxy: Bool, liveChannel: Bool) -> Bool {
        guard let current, current != subscriber else { return false }
        return !hasProxy && !liveChannel
    }

    public static func isTargetWatch(name: String, serviceUUIDs: [CBUUID] = []) -> Bool {
        guard canReuseWatch(name: name, serviceUUIDs: serviceUUIDs) else { return false }
        // Accept if peripheral advertises ProxyGattServer (3675C0FF)
        if serviceUUIDs.contains(Self.serviceUUID) {
            return true
        }
        let lower = name.lowercased().trimmingCharacters(in: .whitespacesAndNewlines)
        guard !lower.isEmpty else { return false }
        if lower == "tv" || excludedPeripheralNameTokens.contains(where: { lower.contains($0) }) {
            return false
        }
        return targetWatchNameTokens.contains(where: { lower.contains($0) })
    }

    /// Rejects weak/noisy peripherals (e.g., RSSI -100 or unknown 127) unless our `3675C0FF` service UUID is
    /// advertised, while filtering out TVs and non-watch peripherals via `isTargetWatch`.
    public static func shouldAcceptDiscoveredPeripheral(
        name: String,
        serviceUUIDs: [CBUUID] = [],
        rssi: Int
    ) -> Bool {
        guard isTargetWatch(name: name, serviceUUIDs: serviceUUIDs) else {
            return false
        }
        if serviceUUIDs.contains(Self.serviceUUID) {
            return true
        }
        return rssi != 127 && rssi >= minScanDiscoveryRssi
    }

    static func serviceUnavailableRetryDelay(initialInterval: TimeInterval, attempt: Int) -> TimeInterval {
        let multiplier = 1 << min(attempt, 4)
        return min(30, max(0.05, initialInterval) * Double(multiplier))
    }

    internal static func shouldAcceptModifiedServices(
        peripheralID: UUID,
        watchPeripheralID: UUID?,
        connectionState: ConnectionState
    ) -> Bool {
        watchPeripheralID == peripheralID || (watchPeripheralID == nil && connectionState == .serviceUnavailable)
    }
}
