import Foundation

/// Pure Swift Protobuf encoder for Wear OS Companion ProxyConfig GATT characteristic.
public enum WearProxyProtobuf {

    /// KeepAlive notify only. Reads still return GW7-KA for older clients.
    static func keepAliveProxyConfig(psm: Int, changeId: Int) -> Data? {
        guard (0x80...0xFF).contains(psm), (1...Int(Int32.max)).contains(changeId) else { return nil }
        return Data("PSM:".utf8) + encodeProxyConfig(psm: psm, minPingIntervalSeconds: 15, changeId: changeId)
    }

    // MARK: - Varint Encoding

    public static func encodeVarint(_ value: UInt64) -> [UInt8] {
        var val = value
        var bytes = [UInt8]()
        while val >= 0x80 {
            bytes.append(UInt8((val & 0x7F) | 0x80))
            val >>= 7
        }
        bytes.append(UInt8(val & 0x7F))
        return bytes
    }

    // MARK: - ProxyConfig (BLE GATT Characteristic)

    /// Encodes ProxyConfig protobuf:
    /// - Field 1 (tag 0x08): psm (varint)
    /// - Field 2 (tag 0x10): minPingIntervalSeconds (varint, default 15)
    /// - Field 3 (tag 0x18): channelChangeId (varint)
    public static func encodeProxyConfig(psm: Int, minPingIntervalSeconds: Int = 15, changeId: Int = 1) -> Data {
        var payload = [UInt8]()

        // Field 1: psm
        payload.append(0x08)
        payload.append(contentsOf: encodeVarint(UInt64(psm)))

        // Field 2: minPingIntervalSeconds
        payload.append(0x10)
        payload.append(contentsOf: encodeVarint(UInt64(minPingIntervalSeconds)))

        // Field 3: channelChangeId
        payload.append(0x18)
        payload.append(contentsOf: encodeVarint(UInt64(changeId)))

        return Data(payload)
    }
}
