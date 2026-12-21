import Foundation
import XCTest
@testable import WearProxy

final class LoxisReleaseTests: XCTestCase {
    private func asset(_ tag: String, draft: Bool = false, host: String = "github.com") -> [String: Any] {
        ["tag_name": tag, "draft": draft, "assets": [[
            "name": "Loxis.ipa", "state": "uploaded", "size": 1024,
            "browser_download_url": "https://\(host)/geclon/Loxis/releases/download/\(tag)/Loxis.ipa"
        ]]]
    }

    private func check(_ items: [[String: Any]], installed: String = "v1.0.0-beta.3-test.3") throws -> LoxisRelease? {
        try LoxisRelease.available(in: JSONSerialization.data(withJSONObject: items), installed: installed)
    }

    func testNewerPublicBetaAndSideStoreLink() throws {
        let release = try XCTUnwrap(check([asset("v1.0.0-beta.3"), asset("v1.0.0-beta.2")]))
        let url = try XCTUnwrap(URLComponents(url: release.sideStoreURL, resolvingAgainstBaseURL: false))
        XCTAssertEqual(url.scheme, "sidestore")
        XCTAssertEqual(url.host, "install")
        XCTAssertEqual(url.queryItems?.first?.name, "url")
        XCTAssertEqual(url.queryItems?.first?.value,
                       "https://github.com/geclon/Loxis/releases/download/v1.0.0-beta.3/Loxis.ipa")
    }

    func testNoRollbackAndNumericOrdering() throws {
        XCTAssertNil(try check([asset("v1.0.0-beta.2"), asset("v1.0.0-beta.3-test.3")]))
        XCTAssertNil(try check([asset("v1.0.0-beta.3-test.12")], installed: "v1.0.0-beta.3"))
        XCTAssertEqual(try check([asset("v1.0.0-beta.10"), asset("v1.0.0-beta.9")])?.tag, "v1.0.0-beta.10")
        XCTAssertEqual(try check([asset("v1.0.0"), asset("v1.0.0-beta.10")])?.tag, "v1.0.0")
        XCTAssertNil(try check([asset("v1.0.0-beta.10")], installed: "v1.0.0"))
    }

    func testRejectsDraftsForeignAssetsAndMalformedResponses() throws {
        XCTAssertThrowsError(try check([asset("v2.0.0", draft: true)]))
        XCTAssertThrowsError(try check([asset("v2.0.0", host: "github.com.example.org")]))
        XCTAssertThrowsError(try check([asset("v2.0.0/../x")]))
        XCTAssertThrowsError(try check([asset("v2.0.0")], installed: "unknown"))
        XCTAssertThrowsError(try check([]))
        XCTAssertThrowsError(try LoxisRelease.available(in: Data("error".utf8), installed: "v1.0.0"))
    }

    func testWatchDownloadPrefersDirectAPKAndNewestVersion() throws {
        func watchAssets(_ tag: String, names: [String]) -> [String: Any] {
            ["tag_name": tag, "draft": false, "assets": names.map { name in
                ["name": name, "state": "uploaded", "size": 1024,
                 "browser_download_url": "https://github.com/geclon/Loxis/releases/download/\(tag)/\(name)"]
            }]
        }
        let new = watchAssets("v1.0.0-beta.10", names: ["Loxis-Watch.zip", "Loxis-WearOS.apk"])
        let old = watchAssets("v1.0.0-beta.9", names: ["Loxis-WearOS.apk"])
        let latest = try LoxisRelease.latestWatchDownload(in: JSONSerialization.data(withJSONObject: [old, new]))
        XCTAssertEqual(latest.tag, "v1.0.0-beta.10")
        XCTAssertEqual(latest.name, "Loxis-WearOS.apk")
        XCTAssertFalse(latest.isArchive)

        let zip = watchAssets("v1.0.0-beta.11", names: ["Loxis-Watch.zip"])
        let fallback = try LoxisRelease.latestWatchDownload(in: JSONSerialization.data(withJSONObject: [zip, new]))
        XCTAssertTrue(fallback.isArchive)
        XCTAssertEqual(fallback.tag, "v1.0.0-beta.11")
        XCTAssertThrowsError(try LoxisRelease.latestWatchDownload(in: JSONSerialization.data(withJSONObject: [asset("v1.0.0")])))
    }
}
