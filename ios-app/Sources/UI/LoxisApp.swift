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
        UNUserNotificationCenter.current().delegate = self
        BridgeController.shared.restoreBridgeOnLaunch()
        if let url = launchOptions?[.url] as? URL {
            BridgeController.shared.handleIncomingSharedURL(url)
        }
        return true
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

    var body: some Scene {
        WindowGroup {
            ContentView(bridge: bridge)
                .onOpenURL { url in bridge.handleIncomingSharedURL(url) }
        }
    }
}
#endif
