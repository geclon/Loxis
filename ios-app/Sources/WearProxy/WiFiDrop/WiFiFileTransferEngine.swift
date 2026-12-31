import Foundation

public enum WiFiDropOfferError: Error {
    case sessionUnavailable, invalidFile, fileTooLarge
}

public final class WiFiFileTransferEngine: @unchecked Sendable {
    private let lock = NSLock()
    private let destinationDirectory: URL
    private let stagingDirectory: URL
    private let deviceName: String
    private let onStateChange: ((WiFiDropServerSnapshot) -> Void)?
    private let onLog: ((String) -> Void)?

    private var isRunning = false
    private var automaticallyAcceptsTransfers: Bool
    private var connectedWatch: WiFiDropWatchPeer?
    private var sessionID = UUID()
    private var pin: String?
    private var failedPinAttempts = 0
    private var issuedTokens: Set<String> = []
    private var bleToken: String?
    private var pairTokens: [String: String] = [:]
    private var pairRequests: [String: WiFiDropPairRequest] = [:]
    private var transfers: [String: WiFiDropTransferRecord] = [:]
    private var transferOrder: [String] = []
    private var outgoingFileURLs: [String: URL] = [:]
    private var dirty = false
    private var logs: [String] = []
    static let pendingPairLifetime: TimeInterval = 120
    private let maxPendingPairs = 32
    private let maxClosedPairRequests = 128

    public init(destinationDirectory: URL, stagingDirectory: URL, deviceName: String, autoAcceptTransfers: Bool = false,
                onStateChange: ((WiFiDropServerSnapshot) -> Void)? = nil, onLog: ((String) -> Void)? = nil) {
        self.destinationDirectory = destinationDirectory
        self.stagingDirectory = stagingDirectory
        self.deviceName = deviceName
        self.automaticallyAcceptsTransfers = autoAcceptTransfers
        self.onStateChange = onStateChange
        self.onLog = onLog
    }

    public var autoAcceptTransfers: Bool {
        get { update { automaticallyAcceptsTransfers } }
        set { update { automaticallyAcceptsTransfers = newValue } }
    }

    public func startSession() {
        update {
            startSessionLocked()
            if pin == nil {
                pin = String(format: "%04d", Int32.random(in: 0...9999))
                dirty = true
            }
        }
    }

    private func startSessionLocked() {
        guard !isRunning else { return }
        sessionID = UUID()
        failedPinAttempts = 0
        transfers.removeAll()
        transferOrder.removeAll()
        isRunning = true
        dirty = true
    }

    public func startBleSessionIfNeeded() -> String? {
        update {
            startSessionLocked()
            return issueBleTokenLocked()
        }
    }

    public func validateBleSessionToken(_ token: String) -> Bool {
        update { isRunning && bleToken == token }
    }

    public func stopSession() {
        update {
            guard isRunning else { return }
            isRunning = false
            pin = nil
            connectedWatch = nil
            issuedTokens.removeAll()
            bleToken = nil
            pairTokens.removeAll()
            pairRequests.removeAll()
            for id in transferOrder {
                guard var record = transfers[id], record.status.isActive else { continue }
                record.status = .cancelled
                discardStaging(for: record)
                save(record)
            }
            dirty = true
        }
    }

    public func issueBleSessionToken() -> String? {
        update {
            guard isRunning else { return nil }
            return issueBleTokenLocked()
        }
    }

    private func issueBleTokenLocked() -> String {
        if let bleToken { return bleToken }
        let token = issueToken()
        bleToken = token
        return token
    }

    public func approvePairRequest(_ id: String) {
        update {
            expirePairs()
            guard var request = pairRequests[id], request.status == .pending else { return }
            request.status = .approved
            pairRequests[id] = request
            issueToken(for: id)
            dirty = true
        }
    }

    public func declinePairRequest(_ id: String) {
        update {
            expirePairs()
            guard var request = pairRequests[id], request.status == .pending else { return }
            request.status = .declined
            pairRequests[id] = request
            dirty = true
        }
    }

    public func createOutgoingOffer(fileURL: URL, displayName: String,
                                    mimeType: String?) throws -> WiFiDropTransferRecord {
        let activeSession = try update {
            guard isRunning else { throw WiFiDropOfferError.sessionUnavailable }
            return sessionID
        }
        let id = UUID().uuidString.lowercased()
        let staged = stagingDirectory.appendingPathComponent("\(id).outgoing")
        let manager = FileManager.default
        _ = try fileSize(at: fileURL)
        try manager.createDirectory(at: stagingDirectory, withIntermediateDirectories: true)
        do {
            try manager.copyItem(at: fileURL, to: staged)
            let size = try fileSize(at: staged)
            let hash = try WiFiDropCrypto.sha256Hex(ofFileAt: staged)
            return try update {
                guard isRunning, sessionID == activeSession else { throw WiFiDropOfferError.sessionUnavailable }
                let record = WiFiDropTransferRecord(transferId: id, direction: .phoneToWatch,
                    fileName: WiFiDropFileSanitizer.sanitize(displayName), totalSize: size, sha256: hash,
                    mimeType: mimeType ?? "application/octet-stream", senderName: deviceName)
                outgoingFileURLs[id] = staged
                save(record)
                return record
            }
        } catch {
            try? manager.removeItem(at: staged)
            throw error
        }
    }

    public func approveIncomingTransfer(_ id: String) {
        update {
            guard var record = transfers[id], record.direction == .watchToPhone,
                  record.status == .pendingApproval else { return }
            record.status = .accepted
            save(record)
        }
    }

    public func declineIncomingTransfer(_ id: String) {
        update {
            guard var record = transfers[id], record.direction == .watchToPhone,
                  record.status == .pendingApproval else { return }
            record.status = .declined
            discardStaging(for: record)
            save(record)
        }
    }

    public func cancelTransfer(_ id: String) {
        update {
            guard var record = transfers[id], record.status.isActive else { return }
            record.status = .cancelled
            discardStaging(for: record)
            save(record)
        }
    }

    public func listReceivedFiles() -> [URL] {
        let urls = (try? FileManager.default.contentsOfDirectory(at: destinationDirectory,
            includingPropertiesForKeys: [.isRegularFileKey], options: [.skipsHiddenFiles])) ?? []
        return urls.filter { (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true }
            .sorted { $0.lastPathComponent.localizedStandardCompare($1.lastPathComponent) == .orderedAscending }
    }

    public func snapshot() -> WiFiDropServerSnapshot {
        update {
            expirePairs()
            return makeSnapshot()
        }
    }

    public func handleRequest(_ request: WiFiDropHTTPRequest, chunkSizeOverride: Int? = nil) -> WiFiDropHTTPResponse {
        update {
            expirePairs()
            return route(request, chunkSize: chunkSizeOverride.map { min(WiFiDropProtocol.maxChunkSize, max(1, $0)) })
        }
    }

    private func update<T>(_ operation: () throws -> T) rethrows -> T {
        lock.lock()
        defer {
            let snapshot = dirty && onStateChange != nil ? makeSnapshot() : nil
            let messages = logs
            dirty = false
            logs.removeAll()
            lock.unlock()
            if let snapshot { onStateChange?(snapshot) }
            for message in messages { onLog?(message) }
        }
        return try operation()
    }

    private func makeSnapshot() -> WiFiDropServerSnapshot {
        var snapshot = WiFiDropServerSnapshot()
        snapshot.isRunning = isRunning
        snapshot.pin = pin
        snapshot.connectedWatch = connectedWatch
        snapshot.pairRequests = pairRequests.values.sorted { $0.createdAt < $1.createdAt }
        snapshot.transfers = transferOrder.reversed().compactMap { transfers[$0] }
        return snapshot
    }

    private func save(_ record: WiFiDropTransferRecord, verification: Bool? = nil) {
        let previous = transfers[record.id]
        if previous == nil { transferOrder.append(record.id) }
        if onLog != nil, previous?.status != record.status || verification != nil {
            // The filename is sanitized when the record is created.
            let result = verification.map { $0 ? " SHA-256=verified" : " SHA-256=mismatch" } ?? ""
            logs.append("L Drop \(record.direction.rawValue) \(record.fileName) \(record.totalSize) B \(record.status.rawValue)\(result)")
        }
        transfers[record.id] = record
        dirty = true
    }

    private func fileSize(at url: URL) throws -> UInt64 {
        let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard values.isRegularFile == true, values.isSymbolicLink != true,
              let size = values.fileSize, size >= 0 else { throw WiFiDropOfferError.invalidFile }
        guard UInt64(size) <= WiFiDropProtocol.maxFileSize else { throw WiFiDropOfferError.fileTooLarge }
        return UInt64(size)
    }

    private func partURL(for id: String) -> URL {
        stagingDirectory.appendingPathComponent("\(id).part")
    }

    private func discardStaging(for record: WiFiDropTransferRecord) {
        if record.direction == .watchToPhone {
            try? FileManager.default.removeItem(at: partURL(for: record.id))
        } else if let staged = outgoingFileURLs.removeValue(forKey: record.id) {
            try? FileManager.default.removeItem(at: staged)
        }
    }

    private func expirePairs() {
        let cutoff = Date().addingTimeInterval(-Self.pendingPairLifetime)
        for var pair in Array(pairRequests.values) where pair.status == .pending && pair.createdAt <= cutoff {
            pair.status = .expired
            pairRequests[pair.id] = pair
            dirty = true
        }
    }

    @discardableResult
    private func issueToken(for id: String) -> String {
        let token = issueToken()
        pairTokens[id] = token
        return token
    }

    private func issueToken() -> String {
        var generator = SystemRandomNumberGenerator()
        var token: String
        repeat {
            token = (0..<16).map { _ in String(format: "%02x", UInt8.random(in: .min ... .max, using: &generator)) }.joined()
        } while !issuedTokens.insert(token).inserted
        return token
    }

    private func route(_ request: WiFiDropHTTPRequest, chunkSize: Int?) -> WiFiDropHTTPResponse {
        let path = request.path.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        guard path.starts(with: ["", "api", "v1"]) else { return .error(404, "not_found") }
        let endpoint = Array(path.dropFirst(3))
        let method = request.method
        if method == "GET", endpoint == ["info"] {
            return .json(200, ["protocol": WiFiDropProtocol.protocolVersion, "deviceName": deviceName,
                              "chunkSize": chunkSize ?? WiFiDropProtocol.defaultChunkSize, "requiresPairing": chunkSize == nil])
        }
        if method == "POST", endpoint == ["pair", "request"] {
            guard isRunning, chunkSize == nil, pin != nil else { return .error(503, "session_unavailable") }
            return requestPair(request.body)
        }
        if method == "GET", endpoint.count == 2, endpoint[0] == "pair" {
            guard let pair = pairRequests[endpoint[1]] else { return .error(404, "pair_not_found") }
            var result = ["pairId": pair.id, "status": pair.status.rawValue]
            if pair.status == .approved { result["token"] = pairTokens[pair.id] }
            return .json(200, result)
        }

        let authorization = request.headers["authorization"]?.split(separator: " ") ?? []
        guard isRunning, authorization.count == 2, authorization[0].lowercased() == "bearer",
              issuedTokens.contains(String(authorization[1])) else {
            return .json(401, ["error": "unauthorized"], headers: ["WWW-Authenticate": "Bearer"])
        }

        if method == "GET", endpoint == ["offers"] { return listOffers() }
        if method == "POST", endpoint == ["transfers", "offer"] { return receiveOffer(request.body) }
        if method == "POST", endpoint == ["watch", "register"] { return registerWatch(request) }
        guard endpoint.count == 3 else { return .error(404, "not_found") }
        let id = endpoint[1]
        switch (method, endpoint[0], endpoint[2]) {
        case ("POST", "offers", "accept"): return acceptOffer(id, chunkSize: chunkSize ?? WiFiDropProtocol.defaultChunkSize)
        case ("POST", "offers", "decline"): return declineOffer(id)
        case ("GET", "transfers", "chunk"): return downloadChunk(id, request: request, chunkSize: chunkSize)
        case ("POST", "transfers", "complete"): return completeDownload(id, body: request.body)
        case ("GET", "transfers", "status"):
            guard let record = transfers[id] else { return .error(404, "transfer_not_found") }
            return transferStatus(record)
        case ("PUT", "transfers", "chunk"): return uploadChunk(id, request: request, maxLength: chunkSize ?? WiFiDropProtocol.maxChunkSize)
        default: return .error(404, "not_found")
        }
    }

    private struct WatchRegistration: Decodable {
        let deviceName: String
        let host: String?
        let port: Int
        let token: String
        let hasAllFilesAccess: Bool
    }

    private func registerWatch(_ request: WiFiDropHTTPRequest) -> WiFiDropHTTPResponse {
        guard let input = try? JSONDecoder().decode(WatchRegistration.self, from: request.body),
              !input.deviceName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              WatchFileManagerClient.isValidToken(input.token) else { return .error(400, "invalid_registration") }
        let suppliedHost = input.host?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard let host = suppliedHost.isEmpty ? request.remoteAddress : suppliedHost,
              (try? WatchFileManagerClient.endpointURL(host: host, port: input.port)) != nil else {
            return .error(400, "invalid_watch_endpoint")
        }
        connectedWatch = WiFiDropWatchPeer(deviceName: input.deviceName, host: host, port: input.port,
            token: input.token, hasAllFilesAccess: input.hasAllFilesAccess, registeredAt: Date())
        dirty = true
        return .json(200, ["status": "registered"])
    }

    private struct PairBody: Decodable {
        let deviceName: String
        let pin: String?
    }

    private func requestPair(_ body: Data) -> WiFiDropHTTPResponse {
        guard let input = try? JSONDecoder().decode(PairBody.self, from: body) else {
            return .error(400, "invalid_request")
        }
        let id = UUID().uuidString.lowercased()
        if let candidate = input.pin, !candidate.isEmpty {
            if failedPinAttempts >= WiFiDropProtocol.maxFailedPinAttempts {
                return .json(429, ["error": "too_many_attempts", "remainingAttempts": 0])
            }
            guard candidate == pin else {
                failedPinAttempts += 1
                let remaining = WiFiDropProtocol.maxFailedPinAttempts - failedPinAttempts
                return .json(remaining == 0 ? 429 : 403,
                             ["error": remaining == 0 ? "too_many_attempts" : "invalid_pin", "remainingAttempts": remaining])
            }
            failedPinAttempts = 0
            pairRequests[id] = WiFiDropPairRequest(pairId: id, deviceName: input.deviceName, status: .approved, createdAt: Date())
            dirty = true
            return .json(200, ["pairId": id, "status": "approved", "token": issueToken(for: id), "deviceName": deviceName])
        }
        let pending = pairRequests.values.filter { $0.status == .pending }
        if pending.count >= maxPendingPairs, var oldest = pending.min(by: { $0.createdAt < $1.createdAt }) {
            oldest.status = .expired
            pairRequests[oldest.id] = oldest
        }
        let closed = pairRequests.values.filter { $0.status == .expired || $0.status == .declined }
        if closed.count > maxClosedPairRequests {
            for pair in closed.sorted(by: { $0.createdAt > $1.createdAt }).dropFirst(maxClosedPairRequests) {
                pairRequests.removeValue(forKey: pair.id)
            }
        }
        pairRequests[id] = WiFiDropPairRequest(pairId: id, deviceName: String(input.deviceName.prefix(128)),
                                              status: .pending, createdAt: Date())
        dirty = true
        return .json(202, ["pairId": id, "status": "pending"])
    }

    private func listOffers() -> WiFiDropHTTPResponse {
        let offers: [[String: Any]] = transferOrder.compactMap { id in
            guard let record = transfers[id], record.direction == .phoneToWatch, record.status.isActive else { return nil }
            return ["transferId": id, "direction": record.direction.rawValue, "fileName": record.fileName,
                    "totalSize": record.totalSize, "sha256": record.sha256, "mimeType": record.mimeType,
                    "senderName": record.senderName, "status": record.status.rawValue, "transferredBytes": record.transferredBytes]
        }
        return .json(200, offers)
    }

    private func acceptOffer(_ id: String, chunkSize: Int) -> WiFiDropHTTPResponse {
        guard var record = transfers[id], record.direction == .phoneToWatch else {
            return .error(404, "transfer_not_found")
        }
        guard record.status != .declined, record.status != .cancelled else {
            return .json(409, ["error": "invalid_state", "status": record.status.rawValue])
        }
        if record.status == .pendingApproval {
            record.status = .accepted
            save(record)
        }
        return .json(200, ["transferId": id, "status": "accepted", "fileName": record.fileName,
                          "totalSize": record.totalSize, "sha256": record.sha256, "chunkSize": chunkSize])
    }

    private func declineOffer(_ id: String) -> WiFiDropHTTPResponse {
        guard var record = transfers[id], record.direction == .phoneToWatch else {
            return .error(404, "transfer_not_found")
        }
        record.status = .declined
        discardStaging(for: record)
        save(record)
        return .json(200, ["transferId": id, "status": "declined"])
    }

    private func downloadChunk(_ id: String, request: WiFiDropHTTPRequest, chunkSize: Int?) -> WiFiDropHTTPResponse {
        guard var record = transfers[id], record.direction == .phoneToWatch else {
            return .error(404, "transfer_not_found")
        }
        guard record.status == .accepted || record.status == .transferring else {
            return .error(409, "transfer_not_accepted")
        }
        let rawOffset = request.queryItems.first { $0.name == "offset" }?.value ?? "0"
        guard let offset = UInt64(rawOffset) else { return .error(400, "invalid_offset") }
        guard offset <= record.totalSize else { return .error(416, "offset_out_of_range") }
        let rawLength = request.queryItems.first { $0.name == "length" }?.value
        let requestedLength = rawLength.flatMap { Int($0) } ?? chunkSize ?? WiFiDropProtocol.defaultChunkSize
        let length = min(chunkSize ?? WiFiDropProtocol.maxChunkSize, max(1, requestedLength))
        let count = Int(min(UInt64(length), record.totalSize - offset))
        var data = Data()
        if count > 0 {
            do {
                guard let url = outgoingFileURLs[id] else { throw WiFiDropOfferError.invalidFile }
                let file = try FileHandle(forReadingFrom: url)
                defer { try? file.close() }
                try file.seek(toOffset: offset)
                data = try file.read(upToCount: count) ?? Data()
                guard data.count == count else { throw WiFiDropOfferError.invalidFile }
            } catch {
                return failIO(&record)
            }
            record.status = .transferring
            record.transferredBytes = max(record.transferredBytes, offset + UInt64(count))
            save(record)
        }
        let next = offset + UInt64(count)
        return WiFiDropHTTPResponse(statusCode: 200, headers: [
            "Content-Type": "application/octet-stream", "X-Transfer-Offset": String(offset),
            "X-Transfer-Total-Size": String(record.totalSize), "X-Transfer-Next-Offset": String(next),
            "X-Transfer-Chunk-Sha256": data.isEmpty ? WiFiDropProtocol.emptySha256 : WiFiDropCrypto.sha256Hex(of: data),
            "X-Transfer-File-Sha256": record.sha256, "X-Transfer-Complete": next == record.totalSize ? "true" : "false"
        ], body: data)
    }

    private struct CompletionBody: Decodable {
        let verifiedSha256: String
        let receivedBytes: UInt64
    }

    private func completeDownload(_ id: String, body: Data) -> WiFiDropHTTPResponse {
        guard var record = transfers[id], record.direction == .phoneToWatch else {
            return .error(404, "transfer_not_found")
        }
        guard record.status == .accepted || record.status == .transferring || record.status == .completed else {
            return .error(409, "transfer_not_accepted")
        }
        guard let input = try? JSONDecoder().decode(CompletionBody.self, from: body) else {
            return .error(400, "invalid_request")
        }
        guard input.verifiedSha256.lowercased() == record.sha256, input.receivedBytes == record.totalSize else {
            save(record, verification: false)
            return .json(422, ["status": "failed", "verified": false, "error": "checksum_mismatch"])
        }
        if record.status != .completed {
            record.status = .completed
            record.transferredBytes = record.totalSize
            discardStaging(for: record)
            save(record, verification: true)
        }
        return .json(200, ["status": "completed", "verified": true])
    }

    private struct OfferBody: Decodable {
        let transferId: String
        let fileName: String
        let totalSize: UInt64
        let sha256: String
        let mimeType: String?
        let senderName: String?
    }

    private func receiveOffer(_ body: Data) -> WiFiDropHTTPResponse {
        guard let input = try? JSONDecoder().decode(OfferBody.self, from: body), !input.transferId.isEmpty,
              input.transferId.utf8.allSatisfy({
                  (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0) || $0 == 45 || $0 == 95
              }), WiFiDropCrypto.isValidSha256Hex(input.sha256) else {
            return .error(400, "invalid_offer")
        }
        guard input.totalSize <= WiFiDropProtocol.maxFileSize else { return .error(413, "file_too_large") }
        let id = input.transferId
        let hash = input.sha256.lowercased()
        if let existing = transfers[id] {
            guard existing.direction == .watchToPhone, existing.sha256 == hash, existing.totalSize == input.totalSize else {
                return .error(409, "transfer_conflict")
            }
            if existing.status.isActive || existing.status == .completed {
                return transferStatus(existing, code: existing.status == .pendingApproval ? 202 : 200)
            }
        }
        var record = WiFiDropTransferRecord(transferId: id, direction: .watchToPhone,
            fileName: WiFiDropFileSanitizer.sanitize(input.fileName), totalSize: input.totalSize, sha256: hash,
            mimeType: input.mimeType ?? "application/octet-stream", senderName: input.senderName ?? "Wear OS Watch")
        if automaticallyAcceptsTransfers { record.status = .accepted }
        save(record)
        return transferStatus(record, code: automaticallyAcceptsTransfers ? 200 : 202)
    }

    private func transferStatus(_ record: WiFiDropTransferRecord, code: Int = 200) -> WiFiDropHTTPResponse {
        var result: [String: Any] = ["transferId": record.id, "status": record.status.rawValue,
            "nextOffset": record.transferredBytes, "totalSize": record.totalSize, "isComplete": record.status == .completed]
        if let filename = record.savedFileName { result["savedFileName"] = filename }
        return .json(code, result)
    }

    private func uploadChunk(_ id: String, request: WiFiDropHTTPRequest, maxLength: Int) -> WiFiDropHTTPResponse {
        guard var record = transfers[id], record.direction == .watchToPhone else {
            return .error(404, "transfer_not_found")
        }
        guard record.status == .accepted || record.status == .transferring else {
            return .error(409, "transfer_not_accepted")
        }
        let headers = request.headers
        guard let rawOffset = headers["x-transfer-offset"], let offset = UInt64(rawOffset),
              let rawSize = headers["x-transfer-total-size"], UInt64(rawSize) == record.totalSize,
              headers["x-transfer-file-sha256"]?.lowercased() == record.sha256,
              let chunkHash = headers["x-transfer-chunk-sha256"], WiFiDropCrypto.isValidSha256Hex(chunkHash) else {
            return .error(400, "invalid_chunk_headers")
        }
        let data = request.body
        guard data.count <= maxLength else { return .error(413, "body_too_large") }
        guard offset == record.transferredBytes else { return chunkAck(409, record, error: "offset_mismatch") }
        let next = offset + UInt64(data.count)
        guard next <= record.totalSize else {
            return .json(400, ["error": "exceeds_total_size", "nextOffset": record.transferredBytes])
        }
        guard WiFiDropCrypto.sha256Hex(of: data) == chunkHash.lowercased() else {
            return chunkAck(422, record, error: "chunk_checksum_mismatch")
        }

        do {
            let part = partURL(for: id)
            try writeChunk(data, at: offset, to: part)
            record.transferredBytes = next
            record.status = .transferring
            guard next == record.totalSize else {
                save(record)
                return chunkAck(200, record)
            }
            let hash = try WiFiDropCrypto.sha256Hex(ofFileAt: part)
            guard hash == record.sha256 else {
                discardStaging(for: record)
                record.transferredBytes = 0
                record.status = .failed
                record.errorMessage = "file_checksum_mismatch"
                save(record, verification: false)
                return chunkAck(422, record, error: "file_checksum_mismatch")
            }
            let manager = FileManager.default
            try manager.createDirectory(at: destinationDirectory, withIntermediateDirectories: true)
            let destination = WiFiDropFileSanitizer.uniqueDestinationURL(in: destinationDirectory, fileName: record.fileName)
            try manager.moveItem(at: part, to: destination)
            record.status = .completed
            record.savedFileName = destination.lastPathComponent
            record.savedURL = destination
            save(record, verification: true)
            return chunkAck(200, record, verifiedSha256: hash)
        } catch {
            return failIO(&record)
        }
    }

    private func writeChunk(_ data: Data, at offset: UInt64, to url: URL) throws {
        if offset == 0 {
            try FileManager.default.createDirectory(at: stagingDirectory, withIntermediateDirectories: true)
            try Data().write(to: url, options: .atomic)
        }
        let file = try FileHandle(forUpdating: url)
        defer { try? file.close() }
        guard try file.seekToEnd() == offset else { throw WiFiDropOfferError.invalidFile }
        try file.seek(toOffset: offset)
        try file.write(contentsOf: data)
    }

    private func failIO(_ record: inout WiFiDropTransferRecord) -> WiFiDropHTTPResponse {
        discardStaging(for: record)
        record.transferredBytes = 0
        record.status = .failed
        record.errorMessage = "file_io_error"
        save(record)
        return .error(500, "file_io_error")
    }

    private func chunkAck(_ code: Int, _ record: WiFiDropTransferRecord,
                          verifiedSha256: String? = nil, error: String? = nil) -> WiFiDropHTTPResponse {
        let ack = WiFiDropChunkAck(nextOffset: record.transferredBytes, totalSize: record.totalSize,
                                 isComplete: record.status == .completed, verifiedSha256: verifiedSha256,
                                 savedFileName: record.savedFileName, error: error)
        return WiFiDropHTTPResponse(statusCode: code, headers: ["Content-Type": "application/json"],
                                   body: (try? JSONEncoder().encode(ack)) ?? Data())
    }
}
