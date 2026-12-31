import Foundation

/// All three processes use the document group of the installed File Provider.
/// SideStore updates that plist value when creating the device's provisioning profiles.
enum DriveAppGroup {
    // The share extension is launched by another app. Follow the language chosen for
    // the containing Loxis app without reading or writing the host's preferences.
    private static let displayLanguageKey = "Loxis.share.language.v1"
    private static let supportedLanguages = ["en", "uk", "de", "es", "fr", "pl", "nl"]

    #if DRIVE_HOST
    static func rememberHostLanguage() {
        guard let id = accessibleIdentifier, let defaults = UserDefaults(suiteName: id),
              let language = Bundle.main.preferredLocalizations.first,
              supportedLanguages.contains(language),
              defaults.string(forKey: displayLanguageKey) != language else { return }
        defaults.set(language, forKey: displayLanguageKey)
    }
    #endif

    static var shareLanguageBundle: Bundle {
        guard let id = accessibleIdentifier,
              let language = UserDefaults(suiteName: id)?.string(forKey: displayLanguageKey),
              supportedLanguages.contains(language),
              let url = Bundle.main.url(forResource: language, withExtension: "lproj"),
              let localized = Bundle(url: url) else { return .main }
        return localized
    }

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
