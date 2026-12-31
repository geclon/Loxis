import Foundation

/// No L Drive credentials, cookies or user-provided authentication cross into a web download.
enum DriveWebDownload {
    static func address(_ text: String) throws -> URL {
        guard let url = URL(string: text.trimmingCharacters(in: .whitespacesAndNewlines)),
              url.scheme?.lowercased() == "https", let host = url.host, !host.isEmpty,
              url.user == nil, url.password == nil else { throw URLError(.badURL) }
        return url
    }

    static func prepare(_ link: String) async throws -> URL {
        let url = try address(link)
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil
        config.timeoutIntervalForResource = 900
        let delegate = DownloadGuard()
        let session = URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (source, response) = try await session.download(from: url)
        defer { try? FileManager.default.removeItem(at: source) }
        guard let http = response as? HTTPURLResponse, http.statusCode == 200,
              let finalURL = http.url, (try? address(finalURL.absoluteString)) != nil else {
            throw URLError(.badServerResponse)
        }
        let bytes = try source.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? -1
        guard bytes >= 0, UInt64(bytes) <= WiFiDropProtocol.maxFileSize else { throw WiFiDropOfferError.fileTooLarge }
        let name = WiFiDropFileSanitizer.sanitize(http.suggestedFilename ?? finalURL.lastPathComponent)
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
        do {
            let destination = folder.appendingPathComponent(name)
            try FileManager.default.moveItem(at: source, to: destination)
            return destination
        } catch {
            try? FileManager.default.removeItem(at: folder)
            throw error
        }
    }

    private final class DownloadGuard: NSObject, URLSessionDownloadDelegate, @unchecked Sendable {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            guard let url = request.url, (try? DriveWebDownload.address(url.absoluteString)) != nil else {
                completionHandler(nil)
                return
            }
            completionHandler(request)
        }

        func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask,
                        didWriteData bytesWritten: Int64, totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
            if max(totalBytesWritten, totalBytesExpectedToWrite) > Int64(WiFiDropProtocol.maxFileSize) {
                downloadTask.cancel()
            }
        }

        func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask,
                        didFinishDownloadingTo location: URL) {}
    }
}
