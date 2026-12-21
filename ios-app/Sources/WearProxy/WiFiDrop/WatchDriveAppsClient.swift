import Foundation

public struct WatchDriveApp: Decodable, Identifiable, Sendable {
    public var id: String { packageName }
    public let packageName: String
    public let name: String
    public let versionName: String
    public let versionCode: Int64
    public let size: Int64
    public let permissions: [String]
    public let icon: String
    public let system: Bool
    public let canUninstall: Bool
    public let minSdk: Int?
    public let targetSdk: Int?
    public let installedVersionCode: Int64?
    public let compatible: Bool?
    public let reason: String?
}

public struct WatchDriveAppsPage: Decodable, Sendable {
    public let apps: [WatchDriveApp]
    public let hasMore: Bool
}

private struct WatchDriveAppRequest: Decodable {
    let requested: Bool
}

extension WatchFileManagerClient {
    public func watchApps(offset: Int) async throws -> WatchDriveAppsPage {
        let page = try await get(WatchDriveAppsPage.self, "fs/apps",
                                 query: ["offset": String(offset), "limit": "16"])
        guard !page.hasMore || !page.apps.isEmpty else { throw WatchFSError.invalidResponse }
        return page
    }

    public func apkInfo(path: String) async throws -> WatchDriveApp {
        let (data, response) = try await send("GET", "fs/apk-info", query: ["path": path], timeout: 120)
        try requireSuccess(response)
        let apk = try decode(WatchDriveApp.self, data)
        guard apk.compatible != nil, apk.minSdk != nil, apk.targetSdk != nil else {
            throw WatchFSError.invalidResponse
        }
        return apk
    }

    public func requestAppInstallation(path: String) async throws {
        let response: WatchDriveAppRequest = try await drivePost("fs/install-apk", ["path": path])
        guard response.requested else { throw WatchFSError.invalidResponse }
    }

    public func requestAppRemoval(packageName: String) async throws {
        let response: WatchDriveAppRequest = try await drivePost("fs/uninstall-app", ["packageName": packageName])
        guard response.requested else { throw WatchFSError.invalidResponse }
    }
}
