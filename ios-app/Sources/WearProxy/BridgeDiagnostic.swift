import Foundation
#if canImport(Darwin)
import Darwin
#endif
#if canImport(CoreBluetooth)
import CoreBluetooth
#endif

public enum DiagnosticSeverity: String, Equatable, Sendable {
    case info
    case warning
    case error
}

public enum DiagnosticActionKind: String, Equatable, Sendable {
    case none
    case openSettings
    case retryBridge
    case openWatchStorageHint
}

public enum HealthAuthorizationStatus: Equatable, Sendable {
    case notDetermined
    case denied
    case authorized
}

public enum DiagnosticCode: String, CaseIterable, Equatable, Sendable {
    // Bluetooth / SysProxy / L2CAP
    case bluetoothPoweredOff
    case bluetoothUnauthorized
    case bluetoothUnsupported
    case bluetoothResetting
    case watchNotFound
    case sysProxyServiceUnavailable
    case sysProxyInvalidHandle
    case l2capPublishFailed
    case l2capOpenFailed
    case l2capChannelClosed

    // Wi-Fi Drop / Watch File Browser
    case wifiUnavailable
    case wifiDifferentNetworksOrTimeout
    case localNetworkDenied
    case wifiDropWrongPin
    case wifiDropPinLocked
    case wifiDropUnauthorized
    case wifiDropFileTooLarge
    case bluetoothDropUnavailable
    case watchStorageAccessRestricted
    case wifiDropListenerUnavailable
    case wifiDropChecksumMismatch
    case wifiDropInvalidEndpoint
    case wifiDropTransferFailed

    // Permissions
    case notificationsNotDetermined
    case notificationsDenied
    case contactsNotDetermined
    case contactsDenied
    case contactsRestricted
    case contactsLimited
    case remindersNotDetermined
    case remindersDenied
    case healthPermissionDenied
}

extension DiagnosticCode {
    public var isInternetProxyOnly: Bool {
        switch self {
        case .sysProxyServiceUnavailable, .sysProxyInvalidHandle, .l2capPublishFailed, .l2capOpenFailed, .l2capChannelClosed:
            return true
        default: return false
        }
    }
}

public struct BridgeDiagnostic: Equatable, Sendable {
    public let code: DiagnosticCode
    public let severity: DiagnosticSeverity
    public let title: String
    public let hint: String
    public let action: DiagnosticActionKind

    public var localizationKey: String {
        "diag.\(code.rawValue)"
    }

    public init(
        code: DiagnosticCode,
        severity: DiagnosticSeverity,
        title: String,
        hint: String,
        action: DiagnosticActionKind
    ) {
        self.code = code
        self.severity = severity
        self.title = title
        self.hint = hint
        self.action = action
    }
}

public enum BridgeDiagnosticMapper {
    public static func isLocalNetworkPolicyDenied(dnsErrorCode: Int32) -> Bool {
        dnsErrorCode == Int32(-65555)
    }

    public static func diagnostic(
        for code: DiagnosticCode,
        remainingAttempts: Int? = nil
    ) -> BridgeDiagnostic {
        let entry = catalogEntry(for: code, remainingAttempts: remainingAttempts)
        return BridgeDiagnostic(
            code: code,
            severity: entry.severity,
            title: entry.title,
            hint: entry.hint,
            action: entry.action
        )
    }

    #if canImport(CoreBluetooth)
    public static func mapBluetoothState(_ state: CBManagerState) -> BridgeDiagnostic? {
        switch state {
        case .poweredOff:
            return diagnostic(for: .bluetoothPoweredOff)
        case .unauthorized:
            return diagnostic(for: .bluetoothUnauthorized)
        case .unsupported:
            return diagnostic(for: .bluetoothUnsupported)
        case .resetting:
            return diagnostic(for: .bluetoothResetting)
        case .poweredOn, .unknown:
            return nil
        @unknown default:
            return nil
        }
    }
    #endif

    public static func mapWatchFSError(_ error: Error) -> BridgeDiagnostic {
        if let fsError = error as? WatchFSError {
            switch fsError {
            case .invalidEndpoint:
                return diagnostic(for: .wifiDropInvalidEndpoint)
            case .invalidResponse, .incompatibleProtocol:
                return diagnostic(for: .wifiDifferentNetworksOrTimeout)
            case .invalidPIN:
                return diagnostic(for: .wifiDropWrongPin)
            case .pairingRejected(let remaining):
                if remaining == 0 {
                    return diagnostic(for: .wifiDropPinLocked)
                }
                return diagnostic(for: .wifiDropWrongPin, remainingAttempts: remaining)
            case .unauthorized:
                return diagnostic(for: .wifiDropUnauthorized)
            case .transferInProgress:
                return diagnostic(for: .wifiDropTransferFailed)
            case .http(let status):
                if status == 401 || status == 403 {
                    return diagnostic(for: .wifiDropUnauthorized)
                }
                if status == 413 {
                    return diagnostic(for: .wifiDropFileTooLarge)
                }
                return diagnostic(for: .wifiDropTransferFailed)
            case .chunkChecksumMismatch, .fileChecksumMismatch:
                return diagnostic(for: .wifiDropChecksumMismatch)
            case .invalidLocalFile:
                return diagnostic(for: .wifiDropTransferFailed)
            }
        }

        if let offerError = error as? WiFiDropOfferError {
            switch offerError {
            case .fileTooLarge:
                return diagnostic(for: .wifiDropFileTooLarge)
            case .sessionUnavailable, .invalidFile:
                return diagnostic(for: .wifiDropTransferFailed)
            }
        }

        if let urlError = error as? URLError {
            if isLocalNetworkPolicyError(urlError as NSError) {
                return diagnostic(for: .localNetworkDenied)
            }
            switch urlError.code {
            case .notConnectedToInternet, .networkConnectionLost:
                return diagnostic(for: .wifiUnavailable)
            case .timedOut, .cannotFindHost, .cannotConnectToHost, .dnsLookupFailed:
                return diagnostic(for: .wifiDifferentNetworksOrTimeout)
            default:
                return diagnostic(for: .wifiDropTransferFailed)
            }
        }

        let nsError = error as NSError
        if isLocalNetworkPolicyError(nsError) {
            return diagnostic(for: .localNetworkDenied)
        }
        return diagnostic(for: .wifiDropTransferFailed)
    }

    public static func mapWiFiDropServerError(_ errorCode: String?) -> BridgeDiagnostic? {
        guard let errorCode, !errorCode.isEmpty else { return nil }
        switch errorCode {
        case "local_network_denied":
            return diagnostic(for: .localNetworkDenied)
        case "listener_unavailable":
            return diagnostic(for: .wifiDropListenerUnavailable)
        default:
            return diagnostic(for: .wifiDropTransferFailed)
        }
    }

    public static func mapNotificationAuthorization(
        _ status: WatchNotificationBridge.Authorization
    ) -> BridgeDiagnostic? {
        switch status {
        case .notDetermined:
            return diagnostic(for: .notificationsNotDetermined)
        case .denied, .unavailable:
            return diagnostic(for: .notificationsDenied)
        case .authorized:
            return nil
        }
    }

    public static func mapContactsAuthorization(
        _ status: ContactAuthorizationStatus
    ) -> BridgeDiagnostic? {
        switch status {
        case .authorized:
            return nil
        case .notDetermined:
            return diagnostic(for: .contactsNotDetermined)
        case .denied:
            return diagnostic(for: .contactsDenied)
        case .restricted:
            return diagnostic(for: .contactsRestricted)
        case .limited:
            return diagnostic(for: .contactsLimited)
        }
    }

    public static func mapRemindersAuthorization(
        _ status: ReminderAuthorization
    ) -> BridgeDiagnostic? {
        switch status {
        case .authorized:
            return nil
        case .notDetermined:
            return diagnostic(for: .remindersNotDetermined)
        case .unavailable:
            return diagnostic(for: .remindersDenied)
        }
    }

    public static func mapHealthAuthorization(
        _ status: HealthAuthorizationStatus
    ) -> BridgeDiagnostic? {
        switch status {
        case .authorized, .notDetermined:
            return nil
        case .denied:
            return diagnostic(for: .healthPermissionDenied)
        }
    }

    private static func isLocalNetworkPolicyError(_ error: NSError) -> Bool {
        if error.domain == NSPOSIXErrorDomain && (error.code == Int(EPERM) || error.code == Int(EACCES)) {
            return true
        }
        if error.domain == "kCFErrorDomainCFNetwork" && error.code == Int(Int32(-65555)) {
            return true
        }
        if let underlying = error.userInfo[NSUnderlyingErrorKey] as? NSError {
            return isLocalNetworkPolicyError(underlying)
        }
        return false
    }

    private struct CatalogEntry {
        let severity: DiagnosticSeverity
        let title: String
        let hint: String
        let action: DiagnosticActionKind
    }

    private static func catalogEntry(
        for code: DiagnosticCode,
        remainingAttempts: Int?
    ) -> CatalogEntry {
        let key = "diag.\(code.rawValue)"
        let title = LoxisL10n.tr("\(key).title")
        let baseHint = LoxisL10n.tr("\(key).hint")
        let hint: String
        if code == .wifiDropWrongPin, let remainingAttempts {
            hint = baseHint + " " + LoxisL10n.tr("diag.wifiDropWrongPin.remaining_attempts", remainingAttempts)
        } else {
            hint = baseHint
        }
        let meta = metadata(for: code)
        return CatalogEntry(
            severity: meta.severity,
            title: title,
            hint: hint,
            action: meta.action
        )
    }

    private static func metadata(for code: DiagnosticCode) -> (severity: DiagnosticSeverity, action: DiagnosticActionKind) {
        switch code {
        case .bluetoothPoweredOff: return (.error, .none)
        case .bluetoothUnauthorized: return (.error, .openSettings)
        case .bluetoothUnsupported: return (.error, .none)
        case .bluetoothResetting: return (.warning, .none)
        case .watchNotFound: return (.warning, .retryBridge)
        case .sysProxyServiceUnavailable: return (.warning, .retryBridge)
        case .sysProxyInvalidHandle: return (.warning, .retryBridge)
        case .l2capPublishFailed: return (.error, .retryBridge)
        case .l2capOpenFailed: return (.warning, .retryBridge)
        case .l2capChannelClosed: return (.warning, .retryBridge)
        case .wifiUnavailable: return (.error, .none)
        case .wifiDifferentNetworksOrTimeout: return (.warning, .retryBridge)
        case .localNetworkDenied: return (.error, .openSettings)
        case .wifiDropWrongPin: return (.warning, .none)
        case .wifiDropPinLocked: return (.error, .none)
        case .wifiDropUnauthorized: return (.warning, .none)
        case .wifiDropFileTooLarge: return (.error, .none)
        case .bluetoothDropUnavailable: return (.warning, .retryBridge)
        case .watchStorageAccessRestricted: return (.info, .openWatchStorageHint)
        case .wifiDropListenerUnavailable: return (.error, .openSettings)
        case .wifiDropChecksumMismatch: return (.error, .none)
        case .wifiDropInvalidEndpoint: return (.error, .none)
        case .wifiDropTransferFailed: return (.error, .none)
        case .notificationsNotDetermined: return (.info, .none)
        case .notificationsDenied: return (.warning, .openSettings)
        case .contactsNotDetermined: return (.info, .none)
        case .contactsDenied: return (.warning, .openSettings)
        case .contactsRestricted: return (.warning, .none)
        case .contactsLimited: return (.warning, .openSettings)
        case .remindersNotDetermined: return (.info, .none)
        case .remindersDenied: return (.warning, .openSettings)
        case .healthPermissionDenied: return (.warning, .openSettings)
        }
    }
}
