#if os(iOS)
import AppIntents
import Foundation

enum WatchFocusAutomationError: LocalizedError {
    case bridgeStopped, unsupported, denied, sleepOffDenied, unconfirmed, superseded

    var errorDescription: String? {
        switch self {
        case .bridgeStopped:
            return LoxisL10n.tr("focus.intent.error.bridge_stopped")
        case .unsupported:
            return LoxisL10n.tr("focus.intent.error.unsupported")
        case .denied:
            return LoxisL10n.tr("focus.intent.error.denied")
        case .superseded:
            return LoxisL10n.tr("focus.intent.error.superseded")
        case .sleepOffDenied:
            return LoxisL10n.tr("focus.intent.error.sleep_off_denied")
        case .unconfirmed:
            return LoxisL10n.tr("focus.intent.error.unconfirmed")
        }
    }
}

struct SetWatchWorkVibrationIntent: AppIntent {
    static let title: LocalizedStringResource = "Set Watch Work Vibration"
    static let description = IntentDescription("Sets vibration on your watch during Work Focus.")
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif

    @Parameter(title: "Enabled", default: true)
    var enabled: Bool

    @MainActor
    func perform() async throws -> some IntentResult {
        try await BridgeController.shared.applyWatchFocusAutomation(enabled: enabled, sleep: false, action: "SetWatchWorkVibration")
        return .result()
    }
}

struct SetWatchSleepPowerSavingIntent: AppIntent {
    static let title: LocalizedStringResource = "Set Watch Sleep Power Saving"
    static let description = IntentDescription("Sets power saving on your watch during Sleep Focus.")
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif

    @Parameter(title: "Enabled", default: true)
    var enabled: Bool

    @MainActor
    func perform() async throws -> some IntentResult {
        try await BridgeController.shared.applyWatchFocusAutomation(enabled: enabled, sleep: true, action: "SetWatchSleepPowerSaving")
        return .result()
    }
}

// Fixed actions bypass the legacy Enabled parameter in Shortcuts.
struct EnableWatchSleepPowerSavingIntent: AppIntent {
    static let title: LocalizedStringResource = "Enable Watch Sleep Power Saving"
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif

    @MainActor
    func perform() async throws -> some IntentResult {
        try await BridgeController.shared.applyWatchFocusAutomation(enabled: true, sleep: true, action: "EnableWatchSleepPowerSaving")
        return .result()
    }
}

struct DisableWatchSleepPowerSavingIntent: AppIntent {
    static let title: LocalizedStringResource = "Disable Watch Sleep Power Saving"
    static let openAppWhenRun = false
    #if compiler(>=6.2)
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }
    #endif

    @MainActor
    func perform() async throws -> some IntentResult {
        try await BridgeController.shared.applyWatchFocusAutomation(enabled: false, sleep: true, action: "DisableWatchSleepPowerSaving")
        return .result()
    }
}
#endif
