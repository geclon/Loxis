import Foundation

/// All three processes use the document group of the installed File Provider.
/// SideStore updates that plist value when creating the device's provisioning profiles.
enum DriveAppGroup {
    static var accessibleIdentifier: String? {
        let bundle = Bundle.main
        let extensionInfo = bundle.object(forInfoDictionaryKey: "NSExtension") as? [String: Any]
        let directGroup = extensionInfo?["NSExtensionFileProviderDocumentGroup"] as? String

        #if DRIVE_HOST
        let pluginDirectory: URL? = bundle.builtInPlugInsURL
        #else
        let pluginDirectory: URL? = bundle.bundleURL.deletingLastPathComponent()
        #endif
        let providerURL = pluginDirectory?.appendingPathComponent("DriveFiles.appex", isDirectory: true)
        let siblingGroup = providerURL
            .flatMap { Bundle(url: $0)?.object(forInfoDictionaryKey: "NSExtension") as? [String: Any] }
            .flatMap { $0["NSExtensionFileProviderDocumentGroup"] as? String }

        // Older sideloaders may record the re-signed groups separately.
        // The native Xcode build's group is already in the File Provider plist.
        let declaredGroups = [directGroup, siblingGroup].compactMap { $0 }
        let reportedGroups = bundle.object(forInfoDictionaryKey: "ALTAppGroups") as? [String] ?? []
        let relatedGroups = reportedGroups.filter { candidate in
            declaredGroups.contains { candidate == $0 || candidate.hasPrefix($0 + ".") }
        }
        let candidates = declaredGroups + relatedGroups
        var checked = Set<String>()
        for group in candidates where group.hasPrefix("group.") && checked.insert(group).inserted {
            if FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) != nil {
                return group
            }
        }
        return nil
    }
}
