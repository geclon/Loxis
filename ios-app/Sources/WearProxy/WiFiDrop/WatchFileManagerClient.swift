import Foundation
import Network
import Darwin

public struct ContactDeltaAck: Decodable, Equatable, Sendable {
    public let status: String
    public let batchId: String
    public let appliedUpserts: Int
    public let appliedDeletions: Int
    public let verifiedSha256: String
    public let syncBackend: String
}

public struct WatchContactsStatus: Decodable, Equatable, Sendable {
    public let contactCount: Int
    public let writeContactsGranted: Bool
    public let lastBatchId: String?
    public let lastSyncedMs: Int64
}

public struct WatchFSInfo: Decodable, Sendable {
    public let driveDeviceId: String?
    public let `protocol`: String
    public let deviceName: String
    public let chunkSize: Int
    public let hasAllFilesAccess: Bool
    public let hasMediaAccess: Bool?
    public let storageTotalBytes: UInt64
    public let storageFreeBytes: UInt64
    public let requiresAuth: Bool
}

public struct WatchFSPairResponse: Decodable, Sendable {
    public let status: String?
    public let token: String?
    public let deviceName: String?
    public let error: String?
    public let remainingAttempts: Int?
}

public struct WatchFSContainer: Decodable, Identifiable, Sendable {
    public let id: String
    public let title: String
    public let path: String
    public let exists: Bool
    public let itemCount: Int
    public let readOnly: Bool?
}

public struct WatchFSListResponse: Decodable, Sendable {
    public let path: String
    public let parentPath: String?
    public let hasMediaAccess: Bool?
    public let hasAllFilesAccess: Bool
    public let storageFreeBytes: UInt64
    public let storageTotalBytes: UInt64
    public let items: [WatchFSItem]
}

public struct WatchFSRenameResponse: Decodable, Sendable {
    public let path: String
    public let name: String
    public let skipped: Bool?
}

public struct WatchFSItem: Decodable, Identifiable, Sendable {
    public var id: String { path }
    public let name: String
    public let path: String
    public let isDirectory: Bool
    public let size: UInt64
    public let modifiedMs: Int64
    public let mimeType: String?
    public let hasThumbnail: Bool
}

public struct WatchFSMeta: Decodable, Sendable {
    public let name: String
    public let path: String
    public let totalSize: UInt64
    public let sha256: String
    public let mimeType: String?
    public let modifiedMs: Int64
    public let chunkSize: Int
}

public struct WatchFSTransferUpdate: Sendable {
    public let bytesTransferred: UInt64
    public let totalSize: UInt64
    public let isVerified: Bool
}

public enum WatchFSError: LocalizedError {
    case invalidEndpoint, invalidResponse, incompatibleProtocol, invalidPIN
    case pairingRejected(remainingAttempts: Int?), unauthorized, transferInProgress
    case http(Int), chunkChecksumMismatch, fileChecksumMismatch, invalidLocalFile

    public var errorDescription: String? {
        switch self {
        case .invalidEndpoint: return LoxisL10n.tr("watchfs.error.invalid_endpoint")
        case .invalidResponse: return LoxisL10n.tr("watchfs.error.invalid_response")
        case .incompatibleProtocol: return LoxisL10n.tr("watchfs.error.incompatible_protocol")
        case .invalidPIN: return LoxisL10n.tr("watchfs.error.invalid_pin")
        case .pairingRejected(let attempts):
            if let attempts { return LoxisL10n.tr("watchfs.error.pairing_rejected_attempts", attempts) }
            return LoxisL10n.tr("watchfs.error.pairing_rejected")
        case .unauthorized: return LoxisL10n.tr("watchfs.error.unauthorized")
        case .transferInProgress: return LoxisL10n.tr("watchfs.error.transfer_in_progress")
        case .http(let status): return LoxisL10n.tr("watchfs.error.http_status", status)
        case .chunkChecksumMismatch: return LoxisL10n.tr("watchfs.error.chunk_checksum_mismatch")
        case .fileChecksumMismatch: return LoxisL10n.tr("watchfs.error.file_checksum_mismatch")
        case .invalidLocalFile: return LoxisL10n.tr("watchfs.error.invalid_local_file")
        }
    }
}

public protocol WatchHttpTransport: Sendable {
    func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse)
}

public final class WatchURLSessionTransport: NSObject, WatchHttpTransport, URLSessionTaskDelegate, @unchecked Sendable {
    private let session: URLSession

    public override init() {
        let config = URLSessionConfiguration.ephemeral
        // Watch file traffic is local; a queue explicitly selected as Wi-Fi must not
        // consume a cellular route if the local network changes mid-transfer.
        config.allowsCellularAccess = false
        config.waitsForConnectivity = false
        config.httpMaximumConnectionsPerHost = 4
        config.timeoutIntervalForRequest = 20
        config.timeoutIntervalForResource = 180
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        session = URLSession(configuration: config)
        super.init()
    }

    deinit { session.invalidateAndCancel() }

    public func send(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        let (data, response) = try await session.data(for: request, delegate: self)
        guard let http = response as? HTTPURLResponse else { throw WatchFSError.invalidResponse }
        return (data, http)
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask,
                           willPerformHTTPRedirection response: HTTPURLResponse,
                           newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

public actor WatchFileManagerClient {
    public static let protocolVersion = "loxis-watchfs-v1"
    public static let serviceType = "_loxiswatch._tcp"

    public nonisolated let baseURL: URL
    private let transport: any WatchHttpTransport
    private let maxChunkSize: Int
    private var token: String?
    func hasAuthenticatedSession() -> Bool { token?.isEmpty == false }
    #if DRIVE_EXTENSIONS
    func driveSessionToken() -> String? { token }
    #endif
    private var activeUploads: Set<String> = []

    public init(baseURL: URL, token: String? = nil, transport: any WatchHttpTransport = WatchURLSessionTransport(),
                maxChunkSize: Int = WiFiDropProtocol.maxChunkSize) {
        self.maxChunkSize = min(WiFiDropProtocol.maxChunkSize, max(1, maxChunkSize))
        self.baseURL = baseURL
        self.transport = transport
        self.token = token
    }

    public static func endpointURL(host: String, port: Int) throws -> URL {
        guard (1...65535).contains(port), !host.isEmpty, host.utf8.count <= 253,
              host.utf8.allSatisfy({
                  (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 45 || $0 == 46
              }) else { throw WatchFSError.invalidEndpoint }
        var components = URLComponents()
        components.scheme = "http"
        components.host = host
        components.port = port
        guard let url = components.url else { throw WatchFSError.invalidEndpoint }
        return url
    }

    static func isValidToken(_ token: String) -> Bool {
        !token.isEmpty && token.utf8.allSatisfy { (33...126).contains($0) }
    }

    static func ipv4Address(from endpoint: NWEndpoint?) -> String? {
        guard let endpoint, case let .hostPort(host, _) = endpoint else { return nil }
        switch host {
        case let .ipv4(address): return address.rawValue.map { String($0) }.joined(separator: ".")
        case let .ipv6(address):
            let bytes = address.rawValue
            guard bytes.prefix(12).elementsEqual([0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 255, 255]) else { return nil }
            return bytes.suffix(4).map { String($0) }.joined(separator: ".")
        default: return nil
        }
    }

    public static func resolve(_ endpoint: NWEndpoint) async throws -> URL {
        if case let .hostPort(_, port) = endpoint, let address = ipv4Address(from: endpoint) {
            return try endpointURL(host: address, port: Int(port.rawValue))
        }
        let parameters = NWParameters.tcp
        (parameters.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options)?.version = .v4
        let connection = NWConnection(to: endpoint, using: parameters)
        let queue = DispatchQueue(label: "com.loxis.app.watchfs.resolve")
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<URL, Error>) in
                // State updates and the timeout run on the same serial queue.
                let finish: (Result<URL, Error>) -> Void = { result in
                    guard connection.stateUpdateHandler != nil else { return }
                    connection.stateUpdateHandler = nil
                    connection.cancel()
                    continuation.resume(with: result)
                }
                connection.stateUpdateHandler = { state in
                    switch state {
                    case .ready:
                        guard let remote = connection.currentPath?.remoteEndpoint,
                              case let .hostPort(_, port) = remote, let address = ipv4Address(from: remote) else {
                            finish(.failure(WatchFSError.invalidEndpoint))
                            return
                        }
                        finish(Result { try endpointURL(host: address, port: Int(port.rawValue)) })
                    case .failed(let error): finish(.failure(error))
                    case .cancelled: finish(.failure(CancellationError()))
                    default: break
                    }
                }
                connection.start(queue: queue)
                queue.asyncAfter(deadline: .now() + 10) { finish(.failure(WatchFSError.invalidEndpoint)) }
            }
        } onCancel: {
            connection.cancel()
        }
    }

    public func fetchInfo() async throws -> WatchFSInfo {
        let info = try await get(WatchFSInfo.self, "watch/info", authenticated: false)
        guard info.protocol == Self.protocolVersion else { throw WatchFSError.incompatibleProtocol }
        if !info.requiresAuth { token = nil }
        return info
    }

    @discardableResult
    public func pair(pin: String, deviceName: String = "iPhone") async throws -> WatchFSPairResponse {
        guard pin.utf8.count == 4, pin.utf8.allSatisfy({ (48...57).contains($0) }) else {
            throw WatchFSError.invalidPIN
        }
        let (data, response) = try await send("POST", "watch/pair", authenticated: false,
            json: ["deviceName": deviceName, "pin": pin])
        if [400, 401, 403, 429].contains(response.statusCode),
           let pair = try? decode(WatchFSPairResponse.self, data) { return pair }
        try requireSuccess(response)
        let pair = try decode(WatchFSPairResponse.self, data)
        if let token = pair.token, Self.isValidToken(token), pair.error == nil { self.token = token }
        return pair
    }

    public func fetchContactsStatus() async throws -> WatchContactsStatus {
        guard token != nil else { throw WatchFSError.unauthorized }
        return try await get(WatchContactsStatus.self, "contacts/status")
    }

    private struct DeltaChunkProgress: Decodable {
        let nextOffset: Int
        let totalSize: Int
        let isComplete: Bool
    }

    public func uploadContactDelta(_ data: Data, batchId: String, chunkSize: Int = 65_536) async throws -> ContactDeltaAck {
        try await uploadContactDelta(data, batchId: batchId, chunkSize: chunkSize, checkCanContinue: {})
    }

    func uploadContactDelta(_ data: Data, batchId: String, chunkSize: Int = 65_536,
                            checkCanContinue: @Sendable () async throws -> Void) async throws -> ContactDeltaAck {
        try await uploadDelta(data, batchId: batchId, path: "contacts/delta/chunk", chunkSize: chunkSize,
                              checkCanContinue: checkCanContinue) { (ack: ContactDeltaAck) in
            (ack.status, ack.batchId, ack.verifiedSha256, ack.appliedUpserts, ack.appliedDeletions)
        }
    }

    public func fetchRemindersStatus() async throws -> WatchRemindersStatus {
        guard token != nil else { throw WatchFSError.unauthorized }
        let status = try await get(WatchRemindersStatus.self, "reminders/status")
        guard status.wireProtocol == ReminderDeltaBatch.protocolName else { throw WatchFSError.invalidResponse }
        return status
    }

    public func uploadReminderDelta(_ data: Data, batchId: String, chunkSize: Int = 65_536) async throws -> ReminderDeltaAck {
        try await uploadReminderDelta(data, batchId: batchId, chunkSize: chunkSize, checkCanContinue: {})
    }

    func uploadReminderDelta(_ data: Data, batchId: String, chunkSize: Int = 65_536,
                             checkCanContinue: @Sendable () async throws -> Void) async throws -> ReminderDeltaAck {
        try await uploadDelta(data, batchId: batchId, path: "reminders/delta/chunk", chunkSize: chunkSize,
                              checkCanContinue: checkCanContinue) { (ack: ReminderDeltaAck) in
            (ack.status, ack.batchId, ack.verifiedSha256, ack.appliedUpserts, ack.appliedDeletions)
        }
    }

    private func uploadDelta<Ack: Decodable>(
        _ data: Data, batchId: String, path: String, chunkSize: Int,
        checkCanContinue: @Sendable () async throws -> Void,
        fields: (Ack) -> (status: String, batchId: String, sha256: String, upserts: Int, deletions: Int)
    ) async throws -> Ack {
        guard token != nil else { throw WatchFSError.unauthorized }
        guard !data.isEmpty, data.count <= 16 * 1024 * 1024, (1...4_194_304).contains(chunkSize),
              batchId.utf8.count <= 64, !batchId.isEmpty, batchId.utf8.allSatisfy({
                  (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 45 || $0 == 95
              }) else { throw WatchFSError.invalidLocalFile }
        let chunkSize = min(chunkSize, maxChunkSize)
        let hash = WiFiDropCrypto.sha256Hex(of: data)
        for offset in stride(from: 0, to: data.count, by: chunkSize) {
            try await checkCanContinue()
            let end = min(offset + chunkSize, data.count)
            let chunk = Data(data.dropFirst(offset).prefix(end - offset))
            let headers = [
                "Content-Type": "application/octet-stream", "X-Loxis-Batch-Id": batchId,
                "X-Loxis-Offset": String(offset), "X-Loxis-Total-Size": String(data.count),
                "X-Loxis-Sha256": hash, "X-Loxis-Chunk-Sha256": WiFiDropCrypto.sha256Hex(of: chunk)
            ]
            let (body, response) = try await send("POST", path, body: chunk, headers: headers)
            if response.statusCode == 422 {
                let error = try? decode(ErrorBody.self, body).error
                if error == "chunk_checksum_mismatch" { throw WatchFSError.chunkChecksumMismatch }
                if error == "file_checksum_mismatch" { throw WatchFSError.fileChecksumMismatch }
            }
            try requireSuccess(response)
            if let ack = try? decode(Ack.self, body) {
                let values = fields(ack)
                guard values.status == "ok", values.batchId == batchId, values.upserts >= 0,
                      values.deletions >= 0 else { throw WatchFSError.invalidResponse }
                guard values.sha256 == hash else { throw WatchFSError.fileChecksumMismatch }
                return ack
            }
            let progress = try decode(DeltaChunkProgress.self, body)
            guard end < data.count, !progress.isComplete, progress.nextOffset == end,
                  progress.totalSize == data.count else { throw WatchFSError.invalidResponse }
        }
        throw WatchFSError.invalidResponse
    }

    public func fetchContainers() async throws -> [WatchFSContainer] {
        try await get([WatchFSContainer].self, "fs/containers")
    }

    public func listDirectory(path: String) async throws -> WatchFSListResponse {
        try await get(WatchFSListResponse.self, "fs/list", query: ["path": path])
    }

    public func thumbnail(path: String) async throws -> Data {
        let (data, response) = try await send("GET", "fs/thumbnail", query: ["path": path])
        try requireSuccess(response)
        return data
    }

    public func fetchMetadata(path: String) async throws -> WatchFSMeta {
        try await get(WatchFSMeta.self, "fs/meta", query: ["path": path])
    }

    public func createDirectory(path: String, name: String) async throws {
        let (_, response) = try await send("POST", "fs/mkdir", json: ["path": path, "name": name])
        try requireSuccess(response)
    }

    public func renameItem(path: String, newName: String) async throws -> WatchFSRenameResponse {
        let (data, response) = try await send("POST", "fs/rename", json: ["path": path, "newName": newName])
        try requireSuccess(response)
        return try decode(WatchFSRenameResponse.self, data)
    }

    public enum DestinationAction: String, Sendable {
        case move, extract, copy
    }

    @discardableResult
    public func perform(_ action: DestinationAction, path: String, destinationDir: String,
                        conflict: WatchDriveConflict = .fail, entries: [String]? = nil) async throws -> WatchFSRenameResponse {
        var body: [String: Any] = ["path": path, "destinationDir": destinationDir]
        if conflict != .fail { body["conflict"] = conflict.rawValue }
        if let entries {
            guard action == .extract, !entries.isEmpty else { throw WatchFSError.invalidLocalFile }
            body["entries"] = entries
        }
        return try await drivePost("fs/" + action.rawValue, body)
    }

    public func deleteItem(path: String) async throws {
        let (_, response) = try await send("DELETE", "fs/item", query: ["path": path])
        try requireSuccess(response)
    }

    public func openOnWatch(path: String) async throws {
        let (_, response) = try await send("POST", "fs/open", json: ["path": path])
        try requireSuccess(response)
    }

    private static let maximumTextBytes = 128 * 1024

    public func readTextFile(path: String) async throws -> (text: String, sha256: String) {
        let meta = try await fetchMetadata(path: path)
        guard meta.path == path, meta.chunkSize > 0, WiFiDropCrypto.isValidSha256Hex(meta.sha256) else {
            throw WatchFSError.invalidResponse
        }
        guard meta.totalSize <= UInt64(Self.maximumTextBytes) else { throw WatchFSError.http(413) }
        let hash = meta.sha256.lowercased()
        var bytes = Data()
        bytes.reserveCapacity(Int(meta.totalSize))
        while UInt64(bytes.count) < meta.totalSize {
            let offset = UInt64(bytes.count)
            let length = min(Int(meta.totalSize - offset), meta.chunkSize, maxChunkSize)
            bytes.append(try await fetchDownloadChunk(path: path, offset: offset, length: length,
                                                      total: meta.totalSize, hash: hash))
        }
        guard WiFiDropCrypto.sha256Hex(of: bytes) == hash else { throw WatchFSError.fileChecksumMismatch }
        let text = String(decoding: bytes, as: UTF8.self)
        guard text.utf8.elementsEqual(bytes), !bytes.contains(0) else { throw WatchFSError.http(422) }
        return (text, hash)
    }

    public func replaceTextFile(path: String, text: String, expectedSHA256: String) async throws {
        guard text.utf8.count <= Self.maximumTextBytes else { throw WatchFSError.http(413) }
        let bytes = Data(text.utf8)
        guard !bytes.contains(0) else { throw WatchFSError.http(422) }
        guard WiFiDropCrypto.isValidSha256Hex(expectedSHA256) else { throw WatchFSError.invalidLocalFile }
        let hash = WiFiDropCrypto.sha256Hex(of: bytes)
        let (data, response) = try await send("PUT", "fs/text", query: ["path": path], body: bytes, headers: [
            "Content-Type": "text/plain; charset=utf-8",
            "X-Loxis-Original-Sha256": expectedSHA256.lowercased(),
            "X-Transfer-File-Sha256": hash
        ])
        try requireSuccess(response)
        guard try decode(TextWriteResponse.self, data).sha256.lowercased() == hash else {
            throw WatchFSError.fileChecksumMismatch
        }
    }

    public func requestLoxisUpdate(path: String) async throws {
        let (data, response) = try await send("POST", "fs/loxis-update", json: ["path": path])
        try requireSuccess(response)
        guard try decode(UpdateRequestResponse.self, data).pendingConfirmation else {
            throw WatchFSError.invalidResponse
        }
    }

    private struct TextWriteResponse: Decodable { let sha256: String }
    private struct UpdateRequestResponse: Decodable { let pendingConfirmation: Bool }

    private struct DownloadResume: Codable, Equatable {
        let path: String
        let sha256: String
        let totalSize: UInt64
    }

    static func downloadStagingPrefix(path: String) -> String {
        String(WiFiDropCrypto.sha256Hex(of: Data(path.utf8)).prefix(32))
    }

    public func downloadFileResumable(path: String, stagingDir: URL, destinationDir: URL,
                                      onProgress: @Sendable (WatchFSTransferUpdate) async -> Void = { _ in }) async throws -> URL {
        let meta = try await fetchMetadata(path: path)
        guard meta.path == path, meta.chunkSize > 0, WiFiDropCrypto.isValidSha256Hex(meta.sha256) else {
            throw WatchFSError.invalidResponse
        }
        let hash = meta.sha256.lowercased()
        let prefix = Self.downloadStagingPrefix(path: path)
        let part = stagingDir.appendingPathComponent(prefix + ".part")
        let sidecar = stagingDir.appendingPathComponent(prefix + ".meta")
        guard Self.downloads.insert(part.standardizedFileURL) else { throw WatchFSError.transferInProgress }
        defer { Self.downloads.remove(part.standardizedFileURL) }

        let manager = FileManager.default
        try manager.createDirectory(at: stagingDir, withIntermediateDirectories: true)
        let expected = DownloadResume(path: path, sha256: hash, totalSize: meta.totalSize)
        let saved = (try? Data(contentsOf: sidecar)).flatMap { try? JSONDecoder().decode(DownloadResume.self, from: $0) }
        let partSize = try? localFileSize(part)
        var offset: UInt64 = 0
        if saved == expected, let partSize, partSize <= meta.totalSize {
            offset = partSize
        } else {
            if manager.fileExists(atPath: part.path) { try manager.removeItem(at: part) }
            guard manager.createFile(atPath: part.path, contents: nil) else { throw WatchFSError.invalidLocalFile }
            try JSONEncoder().encode(expected).write(to: sidecar, options: .atomic)
        }
        await onProgress(.init(bytesTransferred: offset, totalSize: meta.totalSize, isVerified: false))
        do {
            let handle = try FileHandle(forWritingTo: part)
            defer { try? handle.close() }
            try handle.seek(toOffset: offset)
            while offset < meta.totalSize {
                let length = Int(min(meta.totalSize - offset, UInt64(min(meta.chunkSize, maxChunkSize))))
                let data = try await fetchDownloadChunk(path: path, offset: offset, length: length,
                                                        total: meta.totalSize, hash: hash)
                try Task.checkCancellation()
                do {
                    try handle.write(contentsOf: data)
                } catch {
                    // A partially written chunk must be fetched and verified again.
                    if (try? handle.truncate(atOffset: offset)) == nil { try? manager.removeItem(at: sidecar) }
                    throw error
                }
                offset += UInt64(data.count)
                await onProgress(.init(bytesTransferred: offset, totalSize: meta.totalSize, isVerified: false))
            }
        }
        try Task.checkCancellation()
        guard try WiFiDropCrypto.sha256Hex(ofFileAt: part) == hash else {
            try? manager.removeItem(at: part)
            try? manager.removeItem(at: sidecar)
            throw WatchFSError.fileChecksumMismatch
        }
        try manager.createDirectory(at: destinationDir, withIntermediateDirectories: true)
        let destination = try commitDownload(part, in: destinationDir, name: meta.name)
        try? manager.removeItem(at: sidecar)
        await onProgress(.init(bytesTransferred: offset, totalSize: meta.totalSize, isVerified: true))
        return destination
    }

    private func fetchDownloadChunk(path: String, offset: UInt64, length: Int, total: UInt64,
                                    hash: String) async throws -> Data {
        for _ in 0...3 {
            let (data, response) = try await send("GET", "fs/download",
                query: ["path": path, "offset": String(offset), "length": String(length)])
            try requireSuccess(response)
            guard !data.isEmpty, data.count <= length else { throw WatchFSError.invalidResponse }
            let next = offset + UInt64(data.count)
            guard response.value(forHTTPHeaderField: "X-Transfer-Offset") == String(offset),
                  response.value(forHTTPHeaderField: "X-Transfer-Total-Size") == String(total),
                  response.value(forHTTPHeaderField: "X-Transfer-Next-Offset") == String(next),
                  response.value(forHTTPHeaderField: "X-Transfer-Complete")?.lowercased() == String(next == total) else {
                throw WatchFSError.invalidResponse
            }
            guard response.value(forHTTPHeaderField: "X-Transfer-File-Sha256")?.lowercased() == hash else {
                throw WatchFSError.fileChecksumMismatch
            }
            if response.value(forHTTPHeaderField: "X-Transfer-Chunk-Sha256")?.lowercased() == WiFiDropCrypto.sha256Hex(of: data) {
                return data
            }
        }
        throw WatchFSError.chunkChecksumMismatch
    }

    private struct UploadInit: Decodable {
        let savedPath: String?
        let transferId: String
        let nextOffset: UInt64
        let totalSize: UInt64
        let isComplete: Bool
        let chunkSize: Int
        let verifiedSha256: String?
    }

    private struct OffsetConflict: Decodable { let nextOffset: UInt64 }
    private struct ErrorBody: Decodable { let error: String }

    public func uploadFileResumable(fileURL: URL, dirPath: String, fileName: String, transferId: String,
                                    onProgress: @Sendable (WatchFSTransferUpdate) async -> Void = { _ in }) async throws {
        _ = try await uploadWithReceipt(fileURL: fileURL, dirPath: dirPath, fileName: fileName,
                                        transferId: transferId, onProgress: onProgress)
    }

    func uploadWithReceipt(fileURL: URL, dirPath: String, fileName: String, transferId: String,
                           onProgress: @Sendable (WatchFSTransferUpdate) async -> Void) async throws -> String? {
        guard activeUploads.insert(transferId).inserted else { throw WatchFSError.transferInProgress }
        defer { activeUploads.remove(transferId) }
        let size = try localFileSize(fileURL)
        let hash = try WiFiDropCrypto.sha256Hex(ofFileAt: fileURL)
        let (initialData, initialResponse) = try await send("POST", "fs/upload/init",
            json: ["transferId": transferId, "dirPath": dirPath, "fileName": fileName, "totalSize": size, "sha256": hash])
        try requireSuccess(initialResponse)
        let initial = try decode(UploadInit.self, initialData)
        guard initial.transferId == transferId, initial.totalSize == size, initial.nextOffset <= size, initial.chunkSize > 0 else {
            throw WatchFSError.invalidResponse
        }
        var offset = initial.nextOffset
        await onProgress(.init(bytesTransferred: offset, totalSize: size, isVerified: false))
        if initial.isComplete {
            guard offset == size else { throw WatchFSError.invalidResponse }
            if let verified = initial.verifiedSha256 {
                guard verified.lowercased() == hash else { throw WatchFSError.fileChecksumMismatch }
                await onProgress(.init(bytesTransferred: size, totalSize: size, isVerified: true))
                return initial.savedPath
            }
        }

        let handle = try FileHandle(forReadingFrom: fileURL)
        defer { try? handle.close() }
        var consecutiveConflicts = 0
        while true {
            try Task.checkCancellation()
            let length = Int(min(size - offset, UInt64(min(initial.chunkSize, maxChunkSize))))
            try handle.seek(toOffset: offset)
            let chunk = length == 0 ? Data() : (try handle.read(upToCount: length) ?? Data())
            guard chunk.count == length else { throw WatchFSError.invalidLocalFile }
            let (data, response) = try await sendUploadChunk(chunk, id: transferId, offset: offset, total: size, hash: hash)
            if response.statusCode == 409 {
                let conflict = try decode(OffsetConflict.self, data)
                consecutiveConflicts += 1
                guard consecutiveConflicts <= 3, conflict.nextOffset <= size else { throw WatchFSError.http(409) }
                offset = conflict.nextOffset
                await onProgress(.init(bytesTransferred: offset, totalSize: size, isVerified: false))
                continue
            }
            try requireSuccess(response)
            let ack = try decode(WiFiDropChunkAck.self, data)
            guard ack.totalSize == size else { throw WatchFSError.invalidResponse }
            if ack.isComplete {
                guard ack.nextOffset == size, ack.verifiedSha256?.lowercased() == hash else {
                    throw WatchFSError.fileChecksumMismatch
                }
                await onProgress(.init(bytesTransferred: size, totalSize: size, isVerified: true))
                return ack.savedPath
            }
            guard !chunk.isEmpty, ack.nextOffset == offset + UInt64(chunk.count) else { throw WatchFSError.invalidResponse }
            offset = ack.nextOffset
            consecutiveConflicts = 0
            await onProgress(.init(bytesTransferred: offset, totalSize: size, isVerified: false))
        }
    }

    private func sendUploadChunk(_ chunk: Data, id: String, offset: UInt64, total: UInt64,
                                 hash: String) async throws -> (Data, HTTPURLResponse) {
        let headers = [
            "Content-Type": "application/octet-stream",
            "X-Transfer-Offset": String(offset), "X-Transfer-Total-Size": String(total),
            "X-Transfer-File-Sha256": hash, "X-Transfer-Chunk-Sha256": WiFiDropCrypto.sha256Hex(of: chunk)
        ]
        for _ in 0...3 {
            let (data, response) = try await send("PUT", "fs/upload/chunk", query: ["transferId": id],
                                                  body: chunk, headers: headers)
            guard response.statusCode == 422 else { return (data, response) }
            switch (try? decode(ErrorBody.self, data))?.error {
            case "chunk_checksum_mismatch": continue
            case "file_checksum_mismatch": throw WatchFSError.fileChecksumMismatch
            default: return (data, response)
            }
        }
        throw WatchFSError.chunkChecksumMismatch
    }

    private func localFileSize(_ url: URL) throws -> UInt64 {
        let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard values.isRegularFile == true, values.isSymbolicLink != true,
              let size = values.fileSize, size >= 0 else { throw WatchFSError.invalidLocalFile }
        return UInt64(size)
    }

    private static let downloads = DownloadStaging()

    private func commitDownload(_ part: URL, in directory: URL, name: String) throws -> URL {
        var source = part
        let manager = FileManager.default
        defer { if source != part { try? manager.removeItem(at: source) } }
        while true {
            let destination = WiFiDropFileSanitizer.uniqueDestinationURL(in: directory, fileName: name)
            let result = source.withUnsafeFileSystemRepresentation { sourcePath in
                destination.withUnsafeFileSystemRepresentation { destinationPath in
                    guard let sourcePath, let destinationPath else { return EINVAL }
                    return renamex_np(sourcePath, destinationPath, UInt32(RENAME_EXCL)) == 0 ? 0 : errno
                }
            }
            switch result {
            case 0:
                if source != part { try? manager.removeItem(at: part) }
                return destination
            case EEXIST:
                continue
            case EXDEV where source == part:
                source = directory.appendingPathComponent(".loxiswatch-\(UUID().uuidString).tmp")
                try manager.copyItem(at: part, to: source)
            default:
                throw NSError(domain: NSPOSIXErrorDomain, code: Int(result))
            }
        }
    }

    private final class DownloadStaging: @unchecked Sendable {
        private let lock = NSLock()
        private var active: Set<URL> = []

        func insert(_ url: URL) -> Bool {
            lock.lock()
            defer { lock.unlock() }
            return active.insert(url).inserted
        }

        func remove(_ url: URL) {
            lock.lock()
            defer { lock.unlock() }
            active.remove(url)
        }
    }

    func get<T: Decodable>(_ type: T.Type, _ route: String, query: [String: String] = [:],
                                   authenticated: Bool = true) async throws -> T {
        let (data, response) = try await send("GET", route, query: query, authenticated: authenticated)
        try requireSuccess(response)
        return try decode(type, data)
    }

    func send(_ method: String, _ route: String, query: [String: String] = [:], authenticated: Bool = true,
                      json: [String: Any]? = nil, body: Data? = nil,
                      headers: [String: String] = [:], timeout: TimeInterval? = nil) async throws -> (Data, HTTPURLResponse) {
        try Task.checkCancellation()
        guard var url = URLComponents(url: baseURL, resolvingAgainstBaseURL: false),
              url.scheme == "http" || url.scheme == "https", url.host != nil,
              url.user == nil, url.password == nil else { throw WatchFSError.invalidEndpoint }
        url.path = "/api/v1/" + route
        url.fragment = nil
        // Android query decoding treats a literal plus sign as a space.
        let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
        url.percentEncodedQueryItems = query.isEmpty ? nil : query.sorted { $0.key < $1.key }.map {
            URLQueryItem(name: $0.key, value: $0.value.addingPercentEncoding(withAllowedCharacters: unreserved))
        }
        guard let requestURL = url.url else { throw WatchFSError.invalidEndpoint }
        var request = URLRequest(url: requestURL)
        request.httpMethod = method
        if let timeout { request.timeoutInterval = timeout }
        if authenticated, let token {
            guard Self.isValidToken(token) else { throw WatchFSError.unauthorized }
            request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        }
        for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
        if let json {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONSerialization.data(withJSONObject: json)
        } else {
            request.httpBody = body
        }
        let response = try await transport.send(request)
        try Task.checkCancellation()
        return response
    }

    func requireSuccess(_ response: HTTPURLResponse) throws {
        switch response.statusCode {
        case 200..<300: return
        case 401: throw WatchFSError.unauthorized
        default: throw WatchFSError.http(response.statusCode)
        }
    }

    func decode<T: Decodable>(_ type: T.Type, _ data: Data) throws -> T {
        do { return try JSONDecoder().decode(type, from: data) }
        catch { throw WatchFSError.invalidResponse }
    }
}
