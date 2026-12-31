import Foundation
import XCTest
#if canImport(Darwin)
import Darwin
#endif
#if canImport(CoreBluetooth)
import CoreBluetooth
#endif
@testable import WearProxy

final class BridgeDiagnosticTests: XCTestCase {
    func testAllDiagnosticCodesProvideNonEmptyTitleHintAndUniqueLocalizationKey() {
        var keys = Set<String>()
        for code in DiagnosticCode.allCases {
            let diagnostic = BridgeDiagnosticMapper.diagnostic(for: code)
            XCTAssertEqual(diagnostic.code, code)
            XCTAssertFalse(diagnostic.title.isEmpty, "Empty title for \(code)")
            XCTAssertFalse(diagnostic.hint.isEmpty, "Empty hint for \(code)")
            XCTAssertTrue(diagnostic.localizationKey.hasPrefix("diag."))
            XCTAssertTrue(keys.insert(diagnostic.localizationKey).inserted, "Duplicate key \(diagnostic.localizationKey)")
        }
    }

    func testBluetoothDropUnavailableIsRetryable() {
        let diagnostic = BridgeDiagnosticMapper.diagnostic(for: .bluetoothDropUnavailable)
        XCTAssertEqual(diagnostic.severity, .warning)
        XCTAssertEqual(diagnostic.action, .retryBridge)
        XCTAssertEqual(diagnostic.localizationKey, "diag.bluetoothDropUnavailable")
    }

    func testOpenSettingsIsLimitedToAppPermissions() {
        let noActionCodes: [DiagnosticCode] = [
            .bluetoothPoweredOff, .bluetoothUnsupported, .wifiUnavailable, .contactsRestricted
        ]
        for code in noActionCodes {
            XCTAssertEqual(BridgeDiagnosticMapper.diagnostic(for: code).action, .none, "Unexpected action for \(code)")
        }

        let settingsCodes = DiagnosticCode.allCases.filter {
            BridgeDiagnosticMapper.diagnostic(for: $0).action == .openSettings
        }
        XCTAssertEqual(Set(settingsCodes), Set<DiagnosticCode>([
            .bluetoothUnauthorized, .localNetworkDenied, .wifiDropListenerUnavailable,
            .notificationsDenied, .contactsDenied, .contactsLimited, .remindersDenied, .healthPermissionDenied
        ]))
    }

    #if canImport(CoreBluetooth)
    func testBluetoothStateMapping() {
        XCTAssertEqual(BridgeDiagnosticMapper.mapBluetoothState(.poweredOff)?.code, .bluetoothPoweredOff)
        XCTAssertEqual(BridgeDiagnosticMapper.mapBluetoothState(.unauthorized)?.code, .bluetoothUnauthorized)
        XCTAssertEqual(BridgeDiagnosticMapper.mapBluetoothState(.unsupported)?.code, .bluetoothUnsupported)
        XCTAssertEqual(BridgeDiagnosticMapper.mapBluetoothState(.resetting)?.code, .bluetoothResetting)
        XCTAssertNil(BridgeDiagnosticMapper.mapBluetoothState(.poweredOn))
        XCTAssertNil(BridgeDiagnosticMapper.mapBluetoothState(.unknown))
    }

    func testWearSysProxyManagerEmitsAndClearsDiagnostics() throws {
        let suiteName = "test.diagnostics.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        var observed: [BridgeDiagnostic?] = []
        let manager = WearSysProxyManager(
            userDefaults: defaults,
            onStateChange: { _, _, _ in },
            onMetrics: { _, _, _, _ in },
            onLog: { _ in },
            onDiagnosticChange: { observed.append($0) }
        )
        addTeardownBlock {
            manager.stop()
            _ = manager.snapshotBleStateForTesting()
            defaults.removePersistentDomain(forName: suiteName)
        }

        manager.simulateCentralBluetoothStateForTesting(.poweredOff)
        _ = manager.snapshotBleStateForTesting()
        XCTAssertEqual(manager.currentDiagnostic?.code, .bluetoothPoweredOff)

        manager.simulateCentralBluetoothStateForTesting(.unauthorized)
        _ = manager.snapshotBleStateForTesting()
        XCTAssertEqual(manager.currentDiagnostic?.code, .bluetoothUnauthorized)

        XCTAssertTrue(manager.simulateServiceUnavailableWithRetryForTesting(discoveredServices: ["180A"]))
        XCTAssertEqual(manager.currentDiagnostic?.code, .sysProxyServiceUnavailable)
        XCTAssertEqual(manager.currentDiagnostic?.action, .retryBridge)

        manager.stop()
        _ = manager.snapshotBleStateForTesting()
        XCTAssertNil(manager.currentDiagnostic)
        XCTAssertTrue(observed.contains { $0?.code == .bluetoothPoweredOff })
        XCTAssertTrue(observed.contains { $0?.code == .sysProxyServiceUnavailable })
        XCTAssertEqual(observed.last, .some(nil))
    }
    #endif

    func testWatchFSErrorAndNetworkMapping() {
        XCTAssertEqual(BridgeDiagnosticMapper.mapWatchFSError(WatchFSError.invalidEndpoint).code, .wifiDropInvalidEndpoint)
        XCTAssertEqual(BridgeDiagnosticMapper.mapWatchFSError(WatchFSError.invalidPIN).code, .wifiDropWrongPin)
        let wrongPin = BridgeDiagnosticMapper.mapWatchFSError(WatchFSError.pairingRejected(remainingAttempts: 2))
        XCTAssertEqual(wrongPin.code, .wifiDropWrongPin)
        XCTAssertTrue(wrongPin.hint.contains("2"))
        XCTAssertEqual(
            BridgeDiagnosticMapper.mapWatchFSError(WatchFSError.pairingRejected(remainingAttempts: 0)).code,
            .wifiDropPinLocked
        )
        XCTAssertEqual(BridgeDiagnosticMapper.mapWatchFSError(WatchFSError.unauthorized).code, .wifiDropUnauthorized)
        XCTAssertEqual(BridgeDiagnosticMapper.mapWatchFSError(WatchFSError.fileChecksumMismatch).code, .wifiDropChecksumMismatch)
        XCTAssertEqual(BridgeDiagnosticMapper.mapWatchFSError(WatchFSError.http(413)).code, .wifiDropFileTooLarge)
        XCTAssertEqual(BridgeDiagnosticMapper.mapWatchFSError(WiFiDropOfferError.fileTooLarge).code, .wifiDropFileTooLarge)

        XCTAssertEqual(
            BridgeDiagnosticMapper.mapWatchFSError(URLError(.notConnectedToInternet)).code,
            .wifiUnavailable
        )
        XCTAssertEqual(
            BridgeDiagnosticMapper.mapWatchFSError(URLError(.timedOut)).code,
            .wifiDifferentNetworksOrTimeout
        )
        XCTAssertEqual(
            BridgeDiagnosticMapper.mapWatchFSError(URLError(.cannotConnectToHost)).code,
            .wifiDifferentNetworksOrTimeout
        )

        let policyError = NSError(domain: NSPOSIXErrorDomain, code: Int(EPERM))
        XCTAssertEqual(BridgeDiagnosticMapper.mapWatchFSError(policyError).code, .localNetworkDenied)

        let cfPolicyError = NSError(domain: "kCFErrorDomainCFNetwork", code: Int(Int32(-65555)))
        XCTAssertEqual(BridgeDiagnosticMapper.mapWatchFSError(cfPolicyError).code, .localNetworkDenied)
    }

    func testLocalNetworkPolicyDnsCodeAndServerErrorMapping() {
        XCTAssertTrue(BridgeDiagnosticMapper.isLocalNetworkPolicyDenied(dnsErrorCode: -65555))
        XCTAssertFalse(BridgeDiagnosticMapper.isLocalNetworkPolicyDenied(dnsErrorCode: -65537))
        XCTAssertFalse(BridgeDiagnosticMapper.isLocalNetworkPolicyDenied(dnsErrorCode: 0))

        XCTAssertEqual(BridgeDiagnosticMapper.mapWiFiDropServerError("local_network_denied")?.code, .localNetworkDenied)
        XCTAssertEqual(BridgeDiagnosticMapper.mapWiFiDropServerError("listener_unavailable")?.code, .wifiDropListenerUnavailable)
        XCTAssertNil(BridgeDiagnosticMapper.mapWiFiDropServerError(nil))
        XCTAssertNil(BridgeDiagnosticMapper.mapWiFiDropServerError(""))
    }

    func testPermissionDiagnosticMappings() {
        XCTAssertNil(BridgeDiagnosticMapper.mapNotificationAuthorization(.authorized))
        XCTAssertEqual(BridgeDiagnosticMapper.mapNotificationAuthorization(.notDetermined)?.code, .notificationsNotDetermined)
        XCTAssertEqual(BridgeDiagnosticMapper.mapNotificationAuthorization(.denied)?.code, .notificationsDenied)

        XCTAssertNil(BridgeDiagnosticMapper.mapContactsAuthorization(.authorized))
        XCTAssertEqual(BridgeDiagnosticMapper.mapContactsAuthorization(.denied)?.code, .contactsDenied)
        XCTAssertEqual(BridgeDiagnosticMapper.mapContactsAuthorization(.restricted)?.code, .contactsRestricted)
        XCTAssertEqual(BridgeDiagnosticMapper.mapContactsAuthorization(.limited)?.code, .contactsLimited)

        XCTAssertNil(BridgeDiagnosticMapper.mapRemindersAuthorization(.authorized))
        XCTAssertEqual(BridgeDiagnosticMapper.mapRemindersAuthorization(.notDetermined)?.code, .remindersNotDetermined)
        XCTAssertEqual(BridgeDiagnosticMapper.mapRemindersAuthorization(.unavailable)?.code, .remindersDenied)

        XCTAssertNil(BridgeDiagnosticMapper.mapHealthAuthorization(.authorized))
        XCTAssertNil(BridgeDiagnosticMapper.mapHealthAuthorization(.notDetermined))
        XCTAssertEqual(BridgeDiagnosticMapper.mapHealthAuthorization(.denied)?.code, .healthPermissionDenied)
    }
}
