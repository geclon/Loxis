import Foundation
import XCTest
@testable import WearProxy

private actor WatchTransportStub: WatchHttpTransport {
    typealias Step = @Sendable (URLRequest) throws -> (Data, HTTPURLResponse)
    private var steps: [Step]

    init(_ steps: [Step]) { self.steps = steps }

    var remaining: Int { steps.count }

    func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        guard !steps.isEmpty else {
            XCTFail("Unexpected request to \(request.url?.path ?? "")")
            throw WatchFSError.invalidResponse
        }
        return try steps.removeFirst()(request)
    }
}

final class WatchFileManagerClientTests: XCTestCase {
    private let fixturePath = "DCIM/Фото +?#.jpg"
    private var root: URL!
    private var stage: URL { root.appendingPathComponent("stage", isDirectory: true) }
    private var destination: URL { root.appendingPathComponent("received", isDirectory: true) }

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try FileManager.default.removeItem(at: root)
    }

    func testUploadStagingPreservesExistingDestinationWhenCopyFails() throws {
        let source = root.appendingPathComponent("source")
        let staged = stage.appendingPathComponent("transfer")
        let original = Data([1, 2, 3])
        try original.write(to: source)
        try WatchUploadStaging.copy(from: source, to: staged)
        XCTAssertEqual(try Data(contentsOf: staged), original)

        try Data([4, 5, 6]).write(to: source)
        XCTAssertThrowsError(try WatchUploadStaging.copy(from: source, to: staged))
        XCTAssertEqual(try Data(contentsOf: staged), original)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: stage.path), ["transfer"])
    }

    func testInfoPairAndAuthenticatedFileOperations() async throws {
        let path = fixturePath
        let thumb = Data([0xFF, 0xD8, 0xFF, 0xD9])
        let transport = WatchTransportStub([
            { request in
                Self.check(request, "GET", "watch/info", token: nil)
                return try Self.json(request, ["protocol": "loxis-watchfs-v1", "deviceName": "Galaxy Watch",
                    "chunkSize": 262_144, "hasAllFilesAccess": true, "storageTotalBytes": 100,
                    "storageFreeBytes": 80, "requiresAuth": true])
            },
            { request in
                Self.check(request, "POST", "watch/pair", token: nil)
                let body = try Self.body(request)
                XCTAssertEqual(body["deviceName"] as? String, "My iPhone")
                XCTAssertEqual(body["pin"] as? String, "0007")
                return try Self.json(request, ["error": "invalid_pin", "remainingAttempts": 4], status: 403)
            },
            { request in
                Self.check(request, "POST", "watch/pair", token: nil)
                XCTAssertEqual(try Self.body(request)["pin"] as? String, "0012")
                return try Self.json(request, ["status": "approved", "token": "watch-token", "deviceName": "Galaxy Watch"])
            },
            { request in
                Self.check(request, "GET", "fs/containers")
                return try Self.json(request, [["id": "loxisdrop", "title": "LoxisDrop", "path": "@loxisdrop",
                                                "exists": true, "itemCount": 1]])
            },
            { request in
                Self.check(request, "GET", "fs/list", query: ["path": "DCIM"])
                return try Self.json(request, ["path": "DCIM", "parentPath": "", "hasAllFilesAccess": true,
                    "storageTotalBytes": 100, "storageFreeBytes": 80, "items": [["name": "Фото +?#.jpg",
                    "path": path, "isDirectory": false, "size": 4, "modifiedMs": 123, "mimeType": "image/jpeg",
                    "hasThumbnail": true]]])
            },
            { request in
                Self.check(request, "GET", "fs/thumbnail", query: ["path": path])
                XCTAssertTrue(request.url?.absoluteString.contains("%2B%3F%23") == true)
                return try Self.reply(request, data: thumb, headers: ["Content-Type": "image/jpeg"])
            },
            { request in
                Self.check(request, "POST", "fs/mkdir")
                let body = try Self.body(request)
                XCTAssertEqual(body["path"] as? String, "")
                XCTAssertEqual(body["name"] as? String, "Фото")
                return try Self.json(request, ["path": "Фото"])
            },
            { request in
                Self.check(request, "POST", "fs/open")
                XCTAssertEqual(try Self.body(request)["path"] as? String, path)
                return try Self.json(request, ["opened": true])
            },
            { request in
                Self.check(request, "POST", "fs/rename")
                let body = try Self.body(request)
                XCTAssertEqual(body["path"] as? String, path)
                XCTAssertEqual(body["newName"] as? String, "renamed.jpg")
                return try Self.json(request, ["path": "DCIM/renamed.jpg", "name": "renamed.jpg"])
            },
            { request in
                Self.check(request, "DELETE", "fs/item", query: ["path": path])
                return try Self.json(request, ["deleted": true])
            }
        ])
        let client = try makeClient(transport, token: nil)
        let info = try await client.fetchInfo()
        XCTAssertEqual(info.deviceName, "Galaxy Watch")
        XCTAssertTrue(info.requiresAuth)
        XCTAssertNil(info.hasMediaAccess)
        XCTAssertEqual(info.storageFreeBytes, 80)
        let rejected = try await client.pair(pin: "0007", deviceName: "My iPhone")
        XCTAssertEqual(rejected.remainingAttempts, 4)
        let paired = try await client.pair(pin: "0012", deviceName: "My iPhone")
        XCTAssertEqual(paired.token, "watch-token")
        let containers = try await client.fetchContainers()
        XCTAssertEqual(containers.first?.path, "@loxisdrop")
        XCTAssertNil(containers.first?.readOnly)
        let listing = try await client.listDirectory(path: "DCIM")
        XCTAssertEqual(listing.parentPath, "")
        XCTAssertNil(listing.hasMediaAccess)
        XCTAssertEqual(listing.items.first?.path, path)
        XCTAssertEqual(listing.items.first?.hasThumbnail, true)
        let image = try await client.thumbnail(path: path)
        XCTAssertEqual(image, thumb)
        try await client.createDirectory(path: "", name: "Фото")
        try await client.openOnWatch(path: path)
        let renamed = try await client.renameItem(path: path, newName: "renamed.jpg")
        XCTAssertEqual(renamed.path, "DCIM/renamed.jpg")
        XCTAssertEqual(renamed.name, "renamed.jpg")
        try await client.deleteItem(path: path)
        await assertFinished(transport)
    }

    func testMediaStoreCapabilitiesAnd32KiBDownloadCap() async throws {
        let path = "@media/images/image.jpg"
        let container = "@media/images"
        let bytes = Data(repeating: 0x55, count: 32_770)
        let hash = WiFiDropCrypto.sha256Hex(of: bytes)
        let transport = WatchTransportStub([
            { request in
                Self.check(request, "GET", "watch/info", token: nil)
                return try Self.json(request, ["protocol": "loxis-watchfs-v1", "deviceName": "Watch",
                    "chunkSize": 262_144, "hasAllFilesAccess": false, "hasMediaAccess": true,
                    "storageTotalBytes": 100, "storageFreeBytes": 80, "requiresAuth": true])
            },
            { request in
                Self.check(request, "GET", "fs/containers")
                return try Self.json(request, [["id": "dcim", "title": "Photos", "path": container,
                                                "exists": true, "itemCount": 1, "readOnly": true]])
            },
            { request in
                Self.check(request, "GET", "fs/list", query: ["path": container])
                return try Self.json(request, ["path": container, "hasAllFilesAccess": false, "hasMediaAccess": true,
                    "storageTotalBytes": 100, "storageFreeBytes": 80, "items": []])
            },
            Self.metadata(path, size: bytes.count, hash: hash, chunkSize: 262_144),
            Self.download(path, offset: 0, length: 32_768, file: bytes),
            Self.download(path, offset: 32_768, length: 2, file: bytes)
        ])
        let client = WatchFileManagerClient(baseURL: LDropBleConstants.bleBaseURL, token: "watch-token",
                                            transport: transport, maxChunkSize: 32_768)
        let info = try await client.fetchInfo()
        let containers = try await client.fetchContainers()
        let listing = try await client.listDirectory(path: container)
        XCTAssertEqual(info.hasMediaAccess, true)
        XCTAssertEqual(containers.first?.readOnly, true)
        XCTAssertEqual(listing.hasMediaAccess, true)
        let downloaded = try await client.downloadFileResumable(path: path, stagingDir: stage, destinationDir: destination)
        XCTAssertEqual(try Data(contentsOf: downloaded), bytes)
        await assertFinished(transport)
    }

    func testDownloadMultipleChunksAndRetryCorruptChunk() async throws {
        let data = Data([1, 2, 3, 4, 5, 6, 7])
        let path = fixturePath
        let hash = WiFiDropCrypto.sha256Hex(of: data)
        let transport = WatchTransportStub([
            Self.metadata(path, size: data.count, hash: hash),
            Self.download(path, offset: 0, length: 3, file: data, corrupt: true),
            Self.download(path, offset: 0, length: 3, file: data),
            Self.download(path, offset: 3, length: 3, file: data),
            Self.download(path, offset: 6, length: 1, file: data)
        ])
        let client = try makeClient(transport)
        let progress = TransferUpdates()
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: true)
        try Data([42]).write(to: destination.appendingPathComponent("photo.jpg"))
        let saved = try await client.downloadFileResumable(path: path, stagingDir: stage, destinationDir: destination) {
            await progress.append($0)
        }
        XCTAssertEqual(saved.lastPathComponent, "photo (1).jpg")
        XCTAssertEqual(try Data(contentsOf: saved), data)
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: stage.path).isEmpty)
        let updates = await progress.values
        XCTAssertEqual(updates.map(\.bytesTransferred), [0, 3, 6, 7, 7])
        XCTAssertEqual(updates.map(\.isVerified), [false, false, false, false, true])
        await assertFinished(transport)
    }

    func testDownloadResumesAtPartLengthAndRejectsWrongFullHash() async throws {
        let path = fixturePath
        let data = Data([1, 2, 3, 4, 5])
        let hash = WiFiDropCrypto.sha256Hex(of: data)
        try seedDownload(path: path, data: Data(data.prefix(2)), total: data.count, hash: hash)
        let resumeTransport = WatchTransportStub([
            Self.metadata(path, size: data.count, hash: hash),
            Self.download(path, offset: 2, length: 3, file: data)
        ])
        let client = try makeClient(resumeTransport)
        let saved = try await client.downloadFileResumable(path: path, stagingDir: stage, destinationDir: destination)
        XCTAssertEqual(try Data(contentsOf: saved), data)
        await assertFinished(resumeTransport)

        // A valid resume record can still point to a corrupted prefix.
        try seedDownload(path: path, data: Data([8, 9]), total: data.count, hash: hash)
        let badTransport = WatchTransportStub([
            Self.metadata(path, size: data.count, hash: hash),
            Self.download(path, offset: 2, length: 3, file: data)
        ])
        do {
            _ = try await makeClient(badTransport).downloadFileResumable(path: path, stagingDir: stage, destinationDir: destination)
            XCTFail("Corrupted prefix was published")
        } catch WatchFSError.fileChecksumMismatch {}
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: destination.path), ["photo.jpg"])
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath: stage.path).isEmpty)
        await assertFinished(badTransport)
    }

    func testDownloadZeroByteFile() async throws {
        let path = fixturePath
        let transport = WatchTransportStub([Self.metadata(path, size: 0, hash: WiFiDropProtocol.emptySha256)])
        let progress = TransferUpdates()
        let saved = try await makeClient(transport).downloadFileResumable(path: path, stagingDir: stage,
                                                                         destinationDir: destination) {
            await progress.append($0)
        }
        XCTAssertEqual(try Data(contentsOf: saved), Data())
        let updates = await progress.values
        XCTAssertEqual(updates.last?.isVerified, true)
        await assertFinished(transport)
    }

    func testUploadResumesResyncsAndRetriesChecksum() async throws {
        let data = Data([1, 2, 3, 4, 5, 6, 7, 8])
        let id = "upload-resume"
        let hash = WiFiDropCrypto.sha256Hex(of: data)
        let transport = WatchTransportStub([
            Self.uploadInit(id: id, hash: hash, size: data.count, offset: 2),
            Self.uploadChunk(id: id, hash: hash, offset: 2, file: data, replyOffset: 3, status: 409, error: "offset_mismatch"),
            Self.uploadChunk(id: id, hash: hash, offset: 3, file: data, replyOffset: 3, status: 422, error: "chunk_checksum_mismatch"),
            Self.uploadChunk(id: id, hash: hash, offset: 3, file: data, replyOffset: 6),
            Self.uploadChunk(id: id, hash: hash, offset: 6, file: data, replyOffset: 8, verifiedHash: hash)
        ])
        let progress = TransferUpdates()
        let file = try source(data)
        try await makeClient(transport).uploadFileResumable(fileURL: file, dirPath: "@loxisdrop", fileName: "photo.jpg",
                                                           transferId: id) { await progress.append($0) }
        let updates = await progress.values
        XCTAssertEqual(updates.map(\.bytesTransferred), [2, 3, 6, 8])
        XCTAssertEqual(updates.last?.isVerified, true)
        await assertFinished(transport)
    }

    func testUploadEmptyFileRequiresVerifiedFinalAcknowledgement() async throws {
        let data = Data()
        let id = "empty"
        let hash = WiFiDropProtocol.emptySha256
        let file = try source(data)
        let transport = WatchTransportStub([
            Self.uploadInit(id: id, hash: hash, size: 0, offset: 0),
            Self.uploadChunk(id: id, hash: hash, offset: 0, file: data, replyOffset: 0, verifiedHash: hash)
        ])
        let client = try makeClient(transport)
        try await client.uploadFileResumable(fileURL: file, dirPath: "@loxisdrop", fileName: "photo.jpg", transferId: id)
        await assertFinished(transport)

        let badTransport = WatchTransportStub([
            Self.uploadInit(id: id, hash: hash, size: 0, offset: 0),
            Self.uploadChunk(id: id, hash: hash, offset: 0, file: data, replyOffset: 0,
                             verifiedHash: WiFiDropCrypto.sha256Hex(of: Data([1])))
        ])
        do {
            try await makeClient(badTransport).uploadFileResumable(fileURL: file, dirPath: "@loxisdrop",
                                                                  fileName: "photo.jpg", transferId: id)
            XCTFail("Expected the Watch's final SHA-256 to be checked")
        } catch WatchFSError.fileChecksumMismatch {}
        await assertFinished(badTransport)
    }

    func testUploadResumedAtEndStillObtainsVerifiedAcknowledgement() async throws {
        let data = Data([1, 2, 3])
        let id = "complete"
        let hash = WiFiDropCrypto.sha256Hex(of: data)
        let transport = WatchTransportStub([
            Self.uploadInit(id: id, hash: hash, size: data.count, offset: data.count),
            Self.uploadChunk(id: id, hash: hash, offset: data.count, file: data, replyOffset: data.count, verifiedHash: hash)
        ])
        let file = try source(data)
        try await makeClient(transport).uploadFileResumable(fileURL: file, dirPath: "@loxisdrop",
                                                           fileName: "photo.jpg", transferId: id)
        await assertFinished(transport)
    }

    private actor TransferUpdates {
        private(set) var values: [WatchFSTransferUpdate] = []
        func append(_ update: WatchFSTransferUpdate) { values.append(update) }
    }

    private func makeClient(_ transport: WatchTransportStub, token: String? = "watch-token") throws -> WatchFileManagerClient {
        WatchFileManagerClient(baseURL: try WatchFileManagerClient.endpointURL(host: "192.168.1.5", port: 8100),
                               token: token, transport: transport)
    }

    private func assertFinished(_ transport: WatchTransportStub, file: StaticString = #filePath, line: UInt = #line) async {
        let remaining = await transport.remaining
        XCTAssertEqual(remaining, 0, file: file, line: line)
    }

    private func seedDownload(path: String, data: Data, total: Int, hash: String) throws {
        let prefix = WatchFileManagerClient.downloadStagingPrefix(path: path)
        try FileManager.default.createDirectory(at: stage, withIntermediateDirectories: true)
        try data.write(to: stage.appendingPathComponent(prefix + ".part"))
        let metadata = try JSONSerialization.data(withJSONObject: ["path": path, "sha256": hash, "totalSize": total])
        try metadata.write(to: stage.appendingPathComponent(prefix + ".meta"))
    }

    private func source(_ data: Data) throws -> URL {
        let file = root.appendingPathComponent("source")
        try data.write(to: file)
        return file
    }

    private static func check(_ request: URLRequest, _ method: String, _ route: String,
                              token: String? = "watch-token", query: [String: String] = [:],
                              file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(request.httpMethod, method, file: file, line: line)
        XCTAssertEqual(request.url?.path, "/api/v1/" + route, file: file, line: line)
        XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), token.map { "Bearer \($0)" }, file: file, line: line)
        let items = request.url.flatMap { URLComponents(url: $0, resolvingAgainstBaseURL: false)?.queryItems } ?? []
        XCTAssertEqual(Dictionary(items.map { ($0.name, $0.value ?? "") }, uniquingKeysWith: { first, _ in first }),
                       query, file: file, line: line)
    }

    private static func body(_ request: URLRequest) throws -> [String: Any] {
        XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/json")
        return try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(request.httpBody)) as? [String: Any])
    }

    private static func reply(_ request: URLRequest, data: Data, status: Int = 200,
                              headers: [String: String] = [:]) throws -> (Data, HTTPURLResponse) {
        let url = try XCTUnwrap(request.url)
        let response = try XCTUnwrap(HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1", headerFields: headers))
        return (data, response)
    }

    private static func json(_ request: URLRequest, _ body: Any, status: Int = 200) throws -> (Data, HTTPURLResponse) {
        try reply(request, data: JSONSerialization.data(withJSONObject: body), status: status,
                  headers: ["Content-Type": "application/json"])
    }

    private static func metadata(_ path: String, size: Int, hash: String, chunkSize: Int = 3) -> WatchTransportStub.Step {
        { request in
            check(request, "GET", "fs/meta", query: ["path": path])
            return try json(request, ["name": "photo.jpg", "path": path, "totalSize": size, "sha256": hash,
                                      "mimeType": "image/jpeg", "modifiedMs": 123, "chunkSize": chunkSize])
        }
    }

    private static func download(_ path: String, offset: Int, length: Int, file: Data,
                                 corrupt: Bool = false) -> WatchTransportStub.Step {
        { request in
            check(request, "GET", "fs/download", query: ["path": path, "offset": String(offset), "length": String(length)])
            let end = offset + length
            let chunk = file.subdata(in: offset..<end)
            let headers = [
                "X-Transfer-Offset": String(offset), "X-Transfer-Total-Size": String(file.count),
                "X-Transfer-Next-Offset": String(end), "X-Transfer-Complete": String(end == file.count),
                "X-Transfer-File-Sha256": WiFiDropCrypto.sha256Hex(of: file),
                "X-Transfer-Chunk-Sha256": WiFiDropCrypto.sha256Hex(of: chunk)
            ]
            return try reply(request, data: corrupt ? Data(repeating: 0, count: length) : chunk, headers: headers)
        }
    }

    private static func uploadInit(id: String, hash: String, size: Int, offset: Int) -> WatchTransportStub.Step {
        { request in
            check(request, "POST", "fs/upload/init")
            let input = try body(request)
            XCTAssertEqual(input["transferId"] as? String, id)
            XCTAssertEqual(input["dirPath"] as? String, "@loxisdrop")
            XCTAssertEqual(input["fileName"] as? String, "photo.jpg")
            XCTAssertEqual(input["sha256"] as? String, hash)
            XCTAssertEqual(input["totalSize"] as? Int, size)
            return try json(request, ["transferId": id, "nextOffset": offset, "totalSize": size,
                                      "isComplete": false, "chunkSize": 3])
        }
    }

    private static func uploadChunk(id: String, hash: String, offset: Int, file: Data, replyOffset: Int,
                                    status: Int = 200, error: String? = nil,
                                    verifiedHash: String? = nil) -> WatchTransportStub.Step {
        { request in
            check(request, "PUT", "fs/upload/chunk", query: ["transferId": id])
            let bytes = file.subdata(in: offset..<min(offset + 3, file.count))
            XCTAssertEqual(request.httpBody, bytes)
            XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "application/octet-stream")
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Transfer-Offset"), String(offset))
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Transfer-Total-Size"), String(file.count))
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Transfer-File-Sha256"), hash)
            XCTAssertEqual(request.value(forHTTPHeaderField: "X-Transfer-Chunk-Sha256"), WiFiDropCrypto.sha256Hex(of: bytes))
            var reply: [String: Any] = ["nextOffset": replyOffset, "totalSize": file.count, "isComplete": verifiedHash != nil]
            reply["error"] = error
            reply["verifiedSha256"] = verifiedHash
            return try json(request, reply, status: status)
        }
    }
}
