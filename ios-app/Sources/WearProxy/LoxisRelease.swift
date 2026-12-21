import Foundation

/// Loxis test builds and public betas can share CFBundleShortVersionString.
/// Compare the tag baked into the app, independently of SideStore re-signing.
struct LoxisRelease: Equatable {
    static let releases = URL(string: "https://github.com/geclon/Loxis/releases")!
    static let feed = URL(string: "https://api.github.com/repos/geclon/Loxis/releases?per_page=20")!

    let tag: String
    let ipa: URL

    struct WatchDownload: Equatable {
        let tag: String
        let url: URL
        let name: String
        let size: Int
        let sha256: String?

        var isArchive: Bool { name == "Loxis-Watch.zip" }
    }

    static let maximumWatchDownloadSize = 128 * 1024 * 1024

    var sideStoreURL: URL {
        var components = URLComponents()
        components.scheme = "sidestore"
        components.host = "install"
        components.queryItems = [URLQueryItem(name: "url", value: ipa.absoluteString)]
        return components.url!
    }

    private struct Release: Decodable {
        let tag_name: String
        let draft: Bool
        let assets: [Asset]
        struct Asset: Decodable {
            let name: String
            let state: String
            let size: Int
            let browser_download_url: String
            let digest: String?
        }
    }

    enum CheckError: Error { case invalidInstalledTag, invalidFeed }

    static func available(in data: Data, installed: String) throws -> Self? {
        guard var newest = rank(installed) else { throw CheckError.invalidInstalledTag }
        var result: Self?
        var foundIPA = false
        for release in try JSONDecoder().decode([Release].self, from: data) where !release.draft {
            let tag = release.tag_name
            guard let candidate = rank(tag),
                  let expected = URL(string: "\(releases.absoluteString)/download/\(tag)/Loxis.ipa"),
                  release.assets.contains(where: {
                      $0.name == "Loxis.ipa" && $0.state == "uploaded" && $0.size > 0 &&
                      $0.browser_download_url == expected.absoluteString
                  }) else { continue }
            foundIPA = true
            guard newest.lexicographicallyPrecedes(candidate) else { continue }
            newest = candidate
            result = Self(tag: tag, ipa: expected)
        }
        guard foundIPA else { throw CheckError.invalidFeed }
        return result
    }

    static func latestWatchDownload(in data: Data) throws -> WatchDownload {
        var newest: [Int] = []
        var result: WatchDownload?
        for release in try JSONDecoder().decode([Release].self, from: data) where !release.draft {
            guard let candidate = rank(release.tag_name), newest.lexicographicallyPrecedes(candidate) else { continue }
            for name in ["Loxis-WearOS.apk", "Loxis-Watch.zip"] {
                guard let asset = release.assets.first(where: { $0.name == name }),
                      asset.state == "uploaded", (1...maximumWatchDownloadSize).contains(asset.size),
                      let url = URL(string: "\(releases.absoluteString)/download/\(release.tag_name)/\(name)"),
                      asset.browser_download_url == url.absoluteString else { continue }
                let sha256 = asset.digest.flatMap { $0.hasPrefix("sha256:") ? String($0.dropFirst(7)).lowercased() : nil }
                if asset.digest != nil && (sha256?.utf8.count != 64 || sha256?.utf8.allSatisfy({
                    (48...57).contains($0) || (97...102).contains($0)
                }) != true) { continue }
                newest = candidate
                result = WatchDownload(tag: release.tag_name, url: url, name: name, size: asset.size, sha256: sha256)
                break
            }
        }
        guard let result else { throw CheckError.invalidFeed }
        return result
    }

    // A test of beta N precedes the published beta N, which precedes stable.
    private static func rank(_ tag: String) -> [Int]? {
        let pattern = #"^v([0-9]+)\.([0-9]+)\.([0-9]+)(?:-beta\.([0-9]+)(?:-test\.([0-9]+))?)?\z"#
        guard tag.utf8.count <= 64, let regex = try? NSRegularExpression(pattern: pattern),
              let match = regex.firstMatch(in: tag, range: NSRange(tag.startIndex..., in: tag)) else { return nil }
        var parts = [Int]()
        for index in 1...5 {
            let range = match.range(at: index)
            if range.location == NSNotFound {
                parts.append(Int.max)
            } else {
                guard let slice = Range(range, in: tag), let number = Int(tag[slice]), number < Int.max else { return nil }
                parts.append(number)
            }
        }
        return parts
    }
}
