#if os(iOS)
import SwiftUI
import UIKit
import UserNotifications

@MainActor
final class LoxisAppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        #if DRIVE_HOST
        DriveAppGroup.rememberHostLanguage()
        #endif
        HealthWidgetPublisher.shared.start(protectedDataAvailable: application.isProtectedDataAvailable)
        UNUserNotificationCenter.current().delegate = self
        if application.isProtectedDataAvailable { GoogleHealthImportService.shared.restoreVisibleAccount() }
        BridgeController.shared.restoreBridgeOnLaunch()
        if let url = launchOptions?[.url] as? URL {
            BridgeController.shared.handleIncomingSharedURL(url)
        }
        return true
    }

    func applicationProtectedDataWillBecomeUnavailable(_ application: UIApplication) {
        HealthPhoneSync.shared.updateProtectedDataAvailability(false)
    }

    func applicationProtectedDataDidBecomeAvailable(_ application: UIApplication) {
        HealthWidgetPublisher.shared.unlocked()
        HealthPhoneSync.shared.updateProtectedDataAvailability(application.isProtectedDataAvailable)
        if application.isProtectedDataAvailable { GoogleHealthImportService.shared.restoreVisibleAccount() }
    }

    func application(_ app: UIApplication, open url: URL,
                     options: [UIApplication.OpenURLOptionsKey: Any] = [:]) -> Bool {
        BridgeController.shared.handleIncomingSharedURL(url)
        return true
    }

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter, willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .list, .sound, .badge])
    }

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let identifier = response.actionIdentifier
        let userInfo = response.notification.request.content.userInfo
        DispatchQueue.main.async {
            BridgeController.shared.handleNotificationResponse(actionIdentifier: identifier, userInfo: userInfo)
            completionHandler()
        }
    }
}

@main
@MainActor
struct LoxisApp: App {
    @UIApplicationDelegateAdaptor(LoxisAppDelegate.self) private var appDelegate
    @StateObject private var bridge = BridgeController.shared
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            ContentView(bridge: bridge)
                .onOpenURL { url in bridge.handleIncomingSharedURL(url) }
                .task(id: scenePhase) {
                    #if DRIVE_HOST
                    if scenePhase == .active { DriveAppGroup.rememberHostLanguage() }
                    #endif
                }
        }
    }
}
#endif
