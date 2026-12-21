import Foundation

/// Downloads the official release asset to a temporary APK, ready for L Drive.
enum WatchReleaseDownloader {
    private enum DownloadError: LocalizedError {
        case invalidRelease

        var errorDescription: String? { LoxisL10n.tr("watchfs.release.error") }
    }

    static func prepareLatestAPK() async throws -> URL {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 30
        config.timeoutIntervalForResource = 180
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }

        var request = URLRequest(url: LoxisRelease.feed, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20)
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        request.setValue("Loxis-iOS", forHTTPHeaderField: "User-Agent")
        let (feed, feedResponse) = try await session.data(for: request)
        guard let response = feedResponse as? HTTPURLResponse, response.statusCode == 200,
              response.url?.scheme == "https", response.url?.host == "api.github.com" else {
            throw DownloadError.invalidRelease
        }
        let asset: LoxisRelease.WatchDownload
        do { asset = try LoxisRelease.latestWatchDownload(in: feed) }
        catch { throw DownloadError.invalidRelease }

        let (download, downloadResponse) = try await session.download(from: asset.url)
        defer { try? FileManager.default.removeItem(at: download) }
        try Task.checkCancellation()
        guard let response = downloadResponse as? HTTPURLResponse, response.statusCode == 200,
              response.url?.scheme == "https", let host = response.url?.host,
              ["github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"].contains(host),
              try download.resourceValues(forKeys: [.fileSizeKey]).fileSize == asset.size else {
            throw DownloadError.invalidRelease
        }
        if let expected = asset.sha256, try WiFiDropCrypto.sha256Hex(ofFileAt: download) != expected {
            throw WatchFSError.fileChecksumMismatch
        }

        let manager = FileManager.default
        let directory = manager.temporaryDirectory.appendingPathComponent("loxis-apk-\(UUID())", isDirectory: true)
        let destination = directory.appendingPathComponent("Loxis-WearOS.apk")
        try manager.createDirectory(at: directory, withIntermediateDirectories: true)
        do {
            if asset.isArchive {
                let archive = try Data(contentsOf: download, options: .mappedIfSafe)
                let apk: Data
                do { apk = try WatchReleaseArchive.extractAPK(from: archive) }
                catch { throw DownloadError.invalidRelease }
                try apk.write(to: destination, options: .atomic)
            } else {
                try manager.moveItem(at: download, to: destination)
            }
            let descriptor = try FileHandle(forReadingFrom: destination)
            defer { try? descriptor.close() }
            guard try descriptor.read(upToCount: 4) == Data([0x50, 0x4b, 0x03, 0x04]) else {
                throw DownloadError.invalidRelease
            }
            try Task.checkCancellation()
            return destination
        } catch {
            try? manager.removeItem(at: directory)
            throw error
        }
    }
}
