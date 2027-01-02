import Foundation
#if canImport(Darwin)
import Darwin
#elseif canImport(Glibc)
import Glibc
#endif

/// Disk-queue confined. A delete marker is made durable *before* removing its record.
final class HealthInbox {
    let dir: URL
    private let consentDirectory: URL
    private let fm = FileManager.default
    private let beforePublish: (() -> Void)?
    private var usage: (count: Int, bytes: Int)?
    private var summaryCache: [String: HealthRecord]?
    // Disk-queue confined, ephemeral and scoped to the active authorization.
    // Cache only fully validated sleep-epoch rows, never ECG/PPG or a proof.
    // A changed/replaced/missing file must traverse the original full reader.
    private struct EpochFileStamp: Equatable {
        let device, inode, size, mode: UInt64
        let modified: Date
    }
    private struct HydratedEpoch {
        let stamp: EpochFileStamp
        let record: HealthRecord
    }
    private static let hydratedEpochLimit = 4096
    private var hydratedEpochAuthorization: UUID?
    private var hydratedEpochs: [String: HydratedEpoch] = [:]

    func discardHydratedEpochs() {
        hydratedEpochAuthorization = nil
        hydratedEpochs.removeAll()
    }

    private func epochFileStamp(_ id: String) -> EpochFileStamp? {
        guard let attrs = try? fm.attributesOfItem(atPath: file(id).path),
              attrs[.type] as? FileAttributeType == .typeRegular,
              let device = attrs[.systemNumber] as? NSNumber,
              let inode = attrs[.systemFileNumber] as? NSNumber,
              let size = attrs[.size] as? NSNumber,
              let mode = attrs[.posixPermissions] as? NSNumber,
              let date = attrs[.modificationDate] as? Date else { return nil }
        return .init(device: device.uint64Value, inode: inode.uint64Value,
                     size: size.uint64Value, mode: mode.uint64Value, modified: date)
    }
    private(set) var unreadableHeaderCount = 0
    // Local-only provenance. An existing pre-upgrade record has no proof;
    // replay or switching peers must never retroactively bind it.
    private var scorePeerCache: [String: String] = [:]
    // New incomplete proof eligibility is scoped to the original protected
    // sleep grant, not merely the peer identifier.
    private var observationGrantCache: [String: String] = [:]
    private var deletedCache: Set<String>?
    private var dirSyncPending = false
    private var commitsSinceDirSync = 0
    private static let deferredDirSyncBatch = 32
    private static let limit = 32_768
    private let recordLimit: Int

    init(_ dir: URL, consentDirectory: URL? = nil, recordLimit: Int = 32_768,
         beforePublish: (() -> Void)? = nil) {
        self.dir = dir
        self.consentDirectory = consentDirectory ?? dir.appendingPathComponent("consent", isDirectory: true)
        self.beforePublish = beforePublish
        self.recordLimit = max(1, min(Self.limit, recordLimit))
    }

    private var tombstones: URL { consentDirectory.appendingPathComponent("deleted-ids.json") }
    private func file(_ id: String) -> URL { dir.appendingPathComponent(id).appendingPathExtension("json") }
    private func prepare(_ directory: URL) throws {
        #if os(iOS)
        try fm.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.protectionKey: FileProtectionType.complete])
        var url = directory, rv = URLResourceValues()
        rv.isExcludedFromBackup = true
        try url.setResourceValues(rv)
        #else
        try fm.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        #endif
    }
    private func durableWrite(_ data: Data, to url: URL, sync: Bool = true) throws {
        #if os(iOS)
        try data.write(to: url, options: [.atomic, .completeFileProtection])
        #else
        try data.write(to: url, options: .atomic)
        #endif
        if sync { try syncFile(url) }
    }
    private func syncFile(_ url: URL) throws {
        let handle = try FileHandle(forUpdating: url)
        defer { try? handle.close() }
        try handle.synchronize()
    }
    private func syncDirectory(_ url: URL) throws {
        #if canImport(Darwin) || canImport(Glibc)
        let fd = open(url.path, O_RDONLY)
        guard fd >= 0 else { throw CocoaError(.fileWriteUnknown) }
        defer { _ = close(fd) }
        guard fsync(fd) == 0 else { throw CocoaError(.fileWriteUnknown) }
        #endif
    }
    private func deletedIDs() throws -> Set<String> {
        if let deletedCache { return deletedCache }
        let result: Set<String>
        do {
            let bytes = try Data(contentsOf: tombstones)
            guard bytes.count <= Self.limit * 40 + 2 else { throw HealthWire.Error.invalid }
            let ids = try JSONDecoder().decode([String].self, from: bytes)
            guard ids.count <= Self.limit, ids.allSatisfy(HealthWire.uuid) else { throw HealthWire.Error.invalid }
            result = Set(ids)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
            result = []
        }
        deletedCache = result
        return result
    }
    private func recordFiles() throws -> [URL] {
        guard fm.fileExists(atPath: dir.path) else { return [] }
        return try fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.fileSizeKey])
            .filter { $0.pathExtension == "json" && HealthWire.uuid($0.deletingPathExtension().lastPathComponent) }
    }
    // Read only the index fields into persistent UI summaries. A cold cache may
    // need to scan protected JSON files, but does not decode/retain ECG, PPG or
    // beat buffers on that path.
    private struct Header: Decodable {
        let id, kind, source, quality: String
        let googleWorkoutLinkID, googleWorkoutCanonicalID: String?
        let googleAccountNamespace: String?
        let googleLegacyRecordID: String?
        let importSourceID: String?
        let startMs, endMs: Int64
        let values: [String:Double]
        let timeZoneIdentifier: String?
        let localScorePeer: String?
        let localObservationGrant: String?
        var record: HealthRecord {
            .init(id:id,kind:kind,startMs:startMs,endMs:endMs,values:values,source:source,quality:quality,timeZoneIdentifier:timeZoneIdentifier,
                  googleWorkoutLinkID:googleWorkoutLinkID,googleWorkoutCanonicalID:googleWorkoutCanonicalID,
                  googleAccountNamespace:googleAccountNamespace,googleLegacyRecordID:googleLegacyRecordID,importSourceID:importSourceID)
        }
    }
    func record(_ id: String, headerOnly:Bool = false, quarantineInvalidSleep: Bool = true) throws -> HealthRecord? {
        guard HealthWire.uuid(id) else { throw HealthWire.Error.invalid }
        guard !(try deletedIDs()).contains(id) else { return nil }
        do {
            let handle = try FileHandle(forReadingFrom:file(id))
            defer { try? handle.close() }
            guard let data = try handle.read(upToCount: HealthWire.maxBytes + 1), (1...HealthWire.maxBytes).contains(data.count) else {
                throw HealthWire.Error.invalid
            }
            let decoder = JSONDecoder()
            let header = headerOnly ? try decoder.decode(Header.self, from: data) : nil
            // Temperature carries its full closed schema in the header and must
            // also prove that no payload was stored alongside those values.
            let row: HealthRecord
            if let header, !["overnightTemperature", "sleepContextV1", "activityDayV1", "sleepState", "sleepEndObservedV1"].contains(header.kind) { row = header.record }
            else { row = try decoder.decode(HealthRecord.self, from: data) }
            // Unshipped experimental V2 records may have a different provenance
            // or shape. Quarantine them without hiding unrelated legacy records.
            do { try row.validate(headerOnly: headerOnly) } catch { if row.isSleepFeature && quarantineInvalidSleep { return nil }; throw error }
            guard row.id == id else { throw HealthWire.Error.invalid }
            if let header {
                if row.isSleepFeature || row.isNativeSleepBoundary, let peer = header.localScorePeer,
                   UUID(uuidString: peer)?.uuidString == peer {
                    scorePeerCache[id] = peer
                    if let grant = header.localObservationGrant, UUID(uuidString: grant)?.uuidString == grant {
                        observationGrantCache[id] = grant
                    } else { observationGrantCache.removeValue(forKey: id) }
                } else {
                    scorePeerCache.removeValue(forKey: id)
                    observationGrantCache.removeValue(forKey: id)
                }
            }
            return row
        }
        catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile { return nil }
    }
    func invalidateHeaders() {
        discardHydratedEpochs()
        summaryCache = nil
        deletedCache = nil
        scorePeerCache.removeAll()
        observationGrantCache.removeAll()
    }

    func summaries() throws -> [HealthRecord] {
        if let summaryCache {
            return summaryCache.values.sorted { ($0.startMs, $0.id) > ($1.startMs, $1.id) }
        }
        // A corrupt tombstone list is a global privacy/state failure, not an
        // individually corrupt row. Keep its original fail-closed behavior.
        _ = try deletedIDs()
        scorePeerCache.removeAll()
        observationGrantCache.removeAll()
        var result = [String: HealthRecord](), failures = 0
        var firstIOError: Error?
        let files = try recordFiles()
        for url in files {
            try Task.checkCancellation()
            do {
                if let r = try record(url.deletingPathExtension().lastPathComponent, headerOnly: true,
                                      quarantineInvalidSleep: false) { result[r.id] = r }
                else { failures += 1 }
            } catch is DecodingError {
                failures += 1
            } catch HealthWire.Error.invalid {
                failures += 1
            } catch {
                failures += 1
                if firstIOError == nil { firstIOError = error }
            }
        }
        unreadableHeaderCount = failures
        // Do not claim storage is empty when every file was inaccessible.
        if result.isEmpty, let error = firstIOError { throw error }
        // A partial scan is never cached. An explicit retry or a protected-data
        // availability notification causes the next snapshot to read the inbox again.
        if failures == 0 { summaryCache = result }
        return result.values.sorted { ($0.startMs, $0.id) > ($1.startMs, $1.id) }
    }
    /// Only rows atomically received with their original validated peer may
    /// enter the new score adapters. No persisted wire/digest changes.
    func scoreEligibleIDs(rows: [HealthRecord], peer: String) -> Set<String> {
        guard unreadableHeaderCount == 0 else { return [] }
        return Set(rows.lazy.filter { $0.isSleepFeature && !$0.isSleepObservation && !$0.isObservedRecordingEnd &&
            self.scorePeerCache[$0.id] == peer }.map(\.id))
    }

    func observationGrantIDs(rows: [HealthRecord], peer: String, grant: String) -> Set<String> {
        Set(rows.lazy.filter { ($0.kind == "sleepEpoch" || $0.isSleepObservation || $0.isObservedRecordingEnd || $0.isNativeSleepBoundary) &&
            self.scorePeerCache[$0.id] == peer && self.observationGrantCache[$0.id] == grant }.map(\.id))
    }

    // Reopen only complete contiguous nights for the model. Headers for an
    // incomplete night still prevent misleading legacy stage fallback. Never
    // load ECG / PPG payloads for this computation or put raw beats in UI state.
    func dashboardRecords(_ rows: [HealthRecord], nowMs: Int64? = nil, stillAllowed: () -> Bool) throws -> [HealthRecord] {
        try dashboardHydration(rows, nowMs: nowMs, stillAllowed: stillAllowed).records
    }

    struct DashboardHydration {
        let records: [HealthRecord]
        let hydration: [Int64: SleepV2Hydration]
        var observationProofIDs: Set<String> = []
    }

    /// Hydrate a complete strict/recovered group, or a separately proven
    /// incomplete prefix. An observation is never converted into a persisted
    /// completion marker. All prefix rows and the proof must have the same
    /// original peer/grant and must match their protected disk headers.
    func dashboardHydration(_ rows: [HealthRecord], nowMs: Int64? = nil,
                            observationGrantIDs: Set<String> = [], scoreEligibleIDs: Set<String> = [],
                            stillAllowed: () -> Bool,
                            readRecord: ((String) throws -> HealthRecord?)? = nil,
                            cacheAuthorization: UUID? = nil) throws -> DashboardHydration {
        if hydratedEpochAuthorization != cacheAuthorization || cacheAuthorization == nil {
            discardHydratedEpochs()
            hydratedEpochAuthorization = cacheAuthorization
        }
        let explicit = rows.filter { $0.kind == "sleepSession" }
        let resolved = CoreMLSleepStageV2.resolvedMarkers(records: rows, markers: explicit, nowMs: nowMs)
        let markerGroups = Dictionary(grouping: resolved, by: { $0.startMs })
        let groups = Dictionary(grouping: rows.filter { $0.kind == "sleepEpoch" }, by: { $0.values["sessionMs"] })
        let observations = Dictionary(grouping: rows.filter(\.isSleepObservation), by: \.startMs)
        struct Request {
            let start, end: Int64
            let count: Int
            let observation: HealthRecord?
        }
        var requests = [Int64: Request]()
        var full = [String:HealthRecord](), hydration = [Int64: SleepV2Hydration]()
        var proofIDs = Set<String>()
        // Existing strict/recovered completion hydration: preserve marker
        // ambiguity gating and compatibility with older short diagnostic sessions.
        for (start, entries) in markerGroups {
            hydration[start] = .notAttempted
            guard start >= 0, start % 30_000 == 0,
                  entries.count == 1, let marker = entries.first, let count = marker.values["epochs"].flatMap({ Int(exactly: $0) }),
                  marker.source == "wear", marker.quality == "measured", (1...1440).contains(count),
                  marker.endMs > start, marker.endMs - start == Int64(count) * 30_000 else { continue }
            requests[start] = .init(start: start, end: marker.endMs, count: count, observation: nil)
        }
        if !scoreEligibleIDs.isEmpty, rows.contains(where: { $0.kind == "sleepContextV1" }) {
            let partition = SleepSessionPartition(records: rows, authorizedIDs: scoreEligibleIDs)
            for session in partition.sessions where session.napInferenceMarker != nil {
                if requests[session.startMs] == nil {
                    requests[session.startMs] = .init(start: session.startMs, end: session.endMs,
                                                       count: session.epochs.count, observation: nil)
                    hydration[session.startMs] = .notAttempted
                }
            }
        }
        for (start, entries) in observations {
            hydration[start] = hydration[start] ?? .notAttempted
            // A missing/old-grant header stays visible as evidence that is not
            // yet verified. It cannot grant access to additional timed beats.
            guard entries.count == 1, let proof = entries.first, observationGrantIDs.contains(proof.id),
                  let value = proof.sleepObservationEvidence, let group = groups[Double(start)],
                  group.count == value.committedEpochs, group.allSatisfy({ observationGrantIDs.contains($0.id) }),
                  !explicit.contains(where: { start < $0.endMs && $0.startMs < value.prefixEndMs }) else { continue }
            // A settled markerless recovery can describe the same exact prefix.
            // It is preview only; prefer the separately typed observation request.
            if let existing = requests[start], existing.end != value.prefixEndMs || existing.count != value.committedEpochs {
                continue
            }
            requests[start] = .init(start: start, end: value.prefixEndMs, count: value.committedEpochs, observation: proof)
        }
        // Ambiguous overlapping proof/marker spans never reopen payloads.
        var spans = resolved.filter { $0.endMs > $0.startMs }.map { ($0.startMs, $0.endMs) }
        for req in requests.values where req.observation != nil {
            if !spans.contains(where: { $0.0 == req.start && $0.1 == req.end }) {
                spans.append((req.start, req.end))
            }
        }
        spans.sort { ($0.0, $0.1) < ($1.0, $1.1) }
        var overlapping = Set<Int64>(), latestEnd: Int64 = -1
        for (i, m) in spans.enumerated() {
            if m.0 < latestEnd || (i + 1 < spans.count && spans[i + 1].0 < m.1) { overlapping.insert(m.0) }
            latestEnd = max(latestEnd, m.1)
        }
        // Keep only the most recent bounded set of requested epochs in RAM.
        // Re-check every marker, grant, interval, header and durability fence.
        var cacheableIDs = Set<String>()
        if cacheAuthorization != nil {
            for request in requests.values.sorted(by: { $0.start > $1.start }) {
                guard !overlapping.contains(request.start), let group = groups[Double(request.start)],
                      group.count == request.count else { continue }
                guard cacheableIDs.count + group.count <= Self.hydratedEpochLimit else { break }
                cacheableIDs.formUnion(group.map(\.id))
            }
            hydratedEpochs = hydratedEpochs.filter { cacheableIDs.contains($0.key) }
        }
        func revoked() -> DashboardHydration {
            discardHydratedEpochs()
            return .init(records: rows.filter { !$0.isSleepFeature }, hydration: [:])
        }
        func read(_ id: String) throws -> HealthRecord? {
            try (readRecord ?? { try self.record($0, quarantineInvalidSleep: false) })(id)
        }
        func failure(_ error: Error) -> SleepV2Hydration {
            if error is DecodingError { return .invalidPayload }
            if let wire = error as? HealthWire.Error, case .invalid = wire { return .invalidPayload }
            return .readError
        }
        for (start, request) in requests {
            guard stillAllowed() else { return revoked() }
            guard !overlapping.contains(start), let group = groups[Double(start)], group.count == request.count else { continue }
            let ordered = group.sorted { $0.startMs < $1.startMs }
            guard ordered.enumerated().allSatisfy({ $0.element.startMs == start + Int64($0.offset) * 30_000 &&
                $0.element.endMs == $0.element.startMs + 30_000 }) else { continue }
            if let proof = request.observation {
                // The header path ignores payload fields. Reopen the actual
                // proof once and verify the complete (payload-free) object.
                do {
                    guard let decoded = try read(proof.id) else { hydration[start] = .missingRow; continue }
                    guard decoded == proof, decoded.sleepObservationEvidence != nil else {
                        hydration[start] = .headerMismatch; continue
                    }
                } catch {
                    hydration[start] = failure(error); continue
                }
            }
            var complete = [HealthRecord]()
            var validated = [String: HydratedEpoch]()
            for r in ordered {
                guard stillAllowed() else { return revoked() }
                do {
                    let cacheable = cacheableIDs.contains(r.id)
                    let stamp = cacheable ? epochFileStamp(r.id) : nil
                    if let stamp, let cached = hydratedEpochs[r.id], cached.stamp == stamp,
                       cached.record.withoutPayload == r {
                        complete.append(cached.record)
                        continue
                    }
                    // A permissionless/stat-less filesystem simply takes the cold path.
                    hydratedEpochs.removeValue(forKey: r.id)
                    guard let value = try read(r.id) else { hydration[start] = .missingRow; break }
                    guard value.withoutPayload == r else { hydration[start] = .headerMismatch; break }
                    complete.append(value)
                    if let stamp, stamp == epochFileStamp(r.id),
                       (value.payloadBase64?.utf8.count ?? 0) <= 2048 {
                        validated[r.id] = .init(stamp: stamp, record: value)
                    }
                } catch {
                    hydration[start] = failure(error); break
                }
            }
            guard stillAllowed() else { return revoked() }
            if complete.count == ordered.count {
                if request.observation != nil {
                    // A proof received before the last epoch may have been
                    // followed by deferred directory fsync. Do not certify its
                    // prefix until any outstanding durability fence succeeds.
                    do { try flushDir() }
                    catch { hydration[start] = .readError; continue }
                    guard stillAllowed() else { return revoked() }
                }
                hydration[start] = .loaded
                for r in complete { full[r.id] = r }
                hydratedEpochs.merge(validated) { _, new in new }
                if let proof = request.observation { proofIDs.insert(proof.id) }
            } else {
                for r in ordered { hydratedEpochs.removeValue(forKey: r.id) }
            }
        }
        guard stillAllowed() else { return revoked() }
        return .init(records: rows.map { full[$0.id] ?? $0 }, hydration: hydration, observationProofIDs: proofIDs)
    }

    func records() throws -> [HealthRecord] {
        try recordFiles().compactMap { try record($0.deletingPathExtension().lastPathComponent) }
            .sorted { ($0.startMs, $0.id) > ($1.startMs, $1.id) }
    }

    // Stage and fsync off the session lock. Only the final same-directory rename is
    // serialized with consent changes; a revoked generation cannot publish staged bytes.
    // Every non-tombstoned receipt syncs the directory, even after a duplicate-only retry.
    @discardableResult func commit(_ row: HealthRecord, deferDirSync: Bool = false) throws -> Bool {
        try commitBatch([row], deferDirSync: deferDirSync)
    }

    /// The only permissible duplicate difference is a missing measured active duration
    /// on an Apple workout. Legacy replays never erase evidence already stored.
    private func reconcileDuplicate(_ first: HealthRecord, _ second: HealthRecord, externalSource: String?) throws -> HealthRecord {
        if first == second { return first }
        guard externalSource == "appleHealthImport",
              first.source == "appleHealthImport", second.source == "appleHealthImport",
              first.isWorkoutSession, second.isWorkoutSession else { throw HealthWire.Error.invalid }
        let enriched = first.values["activeDurationSec"] == nil ? second : first
        let legacy = first.values["activeDurationSec"] == nil ? first : second
        guard enriched.values["activeDurationSec"] != nil, legacy.values["activeDurationSec"] == nil else { throw HealthWire.Error.invalid }
        var originalValues = enriched.values
        originalValues.removeValue(forKey: "activeDurationSec")
        let original = HealthRecord(id:enriched.id,kind:enriched.kind,startMs:enriched.startMs,endMs:enriched.endMs,
                                    values:originalValues,source:enriched.source,quality:enriched.quality,
                                    payloadBase64:enriched.payloadBase64,timeZoneIdentifier:enriched.timeZoneIdentifier,
                                    googleWorkoutLinkID:enriched.googleWorkoutLinkID,googleWorkoutCanonicalID:enriched.googleWorkoutCanonicalID,
                                    googleAccountNamespace:enriched.googleAccountNamespace,googleLegacyRecordID:enriched.googleLegacyRecordID,
                                    importSourceID:enriched.importSourceID)
        guard original == legacy else { throw HealthWire.Error.invalid }
        return enriched
    }

    // Stage and publish 1..16 records in one disk work item. All rows are validated and
    // conflict-checked before writing any file. Each written file is fsync'd and the
    // directory is fsync'd once per batch before returning so ACKs are crash-safe.
    @discardableResult func commitBatch(_ rows: [HealthRecord], deferDirSync: Bool = false,
                                        localScorePeer: String? = nil,
                                        localObservationGrant: String? = nil, externalSource: String? = nil,
                                        syncReceiptDirectory: ((URL) throws -> Void)? = nil,
                                        publish: (HealthRecord, () throws -> Void) throws -> Void = { _, body in try body() }) throws -> Bool {
        guard !rows.isEmpty else { return false }
        if let source = externalSource {
            guard ["appleHealthImport","fileImport"].contains(source), localScorePeer == nil,
                  localObservationGrant == nil, rows.count <= 128, rows.allSatisfy({ $0.source == source })
            else { throw HealthWire.Error.invalid }
        } else if !rows.allSatisfy({ HealthLocalImportPolicy.isNative($0.source) }) { throw HealthWire.Error.invalid }
        if let localScorePeer {
            guard UUID(uuidString: localScorePeer)?.uuidString == localScorePeer else {
                throw HealthWire.Error.invalid
            }
        }
        if let grant = localObservationGrant {
            guard localScorePeer != nil, UUID(uuidString: grant)?.uuidString == grant else { throw HealthWire.Error.invalid }
        }
        for row in rows { try row.validate() }
        let deleted = try deletedIDs()
        var toWrite = [(row: HealthRecord, replacingBytes: Int?)]()
        var resolved = [HealthRecord]()
        var seenInBatch = [String: Int]()
        var existingNonEpoch = [URL]()
        var needsTombstoneSync = false
        // Merge both replay orders before staging anything, including duplicates
        // within this batch. Keep first occurrence order for publication.
        for row in rows {
            if let index = seenInBatch[row.id] {
                resolved[index] = try reconcileDuplicate(resolved[index], row, externalSource:externalSource)
            } else {
                seenInBatch[row.id] = resolved.count
                resolved.append(row)
            }
        }
        for index in resolved.indices {
            let row = resolved[index]
            if deleted.contains(row.id) {
                needsTombstoneSync = true
                continue
            }
            if let existing = try record(row.id) {
                let preferred = try reconcileDuplicate(existing, row, externalSource:externalSource)
                resolved[index] = preferred
                if preferred != existing {
                    let target = file(row.id)
                    guard let size = try target.resourceValues(forKeys: [.fileSizeKey]).fileSize else { throw HealthWire.Error.invalid }
                    toWrite.append((preferred, size))
                } else if !deferDirSync && row.kind != "sleepEpoch" {
                    existingNonEpoch.append(file(row.id))
                }
            } else {
                guard !fm.fileExists(atPath: file(row.id).path) else { throw HealthWire.Error.invalid }
                toWrite.append((row, nil))
            }
        }
        if needsTombstoneSync {
            try syncFile(tombstones)
            try syncDirectory(consentDirectory)
        }
        for url in existingNonEpoch {
            try syncFile(url)
        }
        var inserted = false
        if !toWrite.isEmpty {
            try prepare(dir)
            if usage == nil {
                let files = try recordFiles()
                usage = (files.count, try files.reduce(0) { try $0 + ($1.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0) })
            }
            var stagedCount = 0
            var stagedBytes = 0
            var encoded = [(HealthRecord, Data, Int?)]()
            encoded.reserveCapacity(toWrite.count)
            for (row, replacingBytes) in toWrite {
                let data: Data
                if row.isSleepFeature || (row.isNativeSleepBoundary && localObservationGrant != nil), let localScorePeer {
                    // Same staged-file fsync and atomic rename as the row.
                    // The local-only field never enters BLE, exports, or HealthRecord.
                    var object = try JSONSerialization.jsonObject(with: HealthWire.encode(row)) as? [String: Any] ?? [:]
                    guard object["id"] as? String == row.id else { throw HealthWire.Error.invalid }
                    object["localScorePeer"] = localScorePeer
                    if row.kind == "sleepEpoch" || row.isSleepObservation || row.isObservedRecordingEnd || row.isNativeSleepBoundary, let localObservationGrant {
                        object["localObservationGrant"] = localObservationGrant
                    }
                    data = try JSONSerialization.data(withJSONObject: object, options: [.sortedKeys, .withoutEscapingSlashes])
                } else { data = try HealthWire.encode(row) }
                guard data.count <= HealthWire.maxBytes else { throw HealthWire.Error.full }
                stagedCount += replacingBytes == nil ? 1 : 0
                stagedBytes += data.count - (replacingBytes ?? 0)
                encoded.append((row, data, replacingBytes))
            }
            let capacity = externalSource == nil ? recordLimit : max(0, recordLimit - max(1,recordLimit/4))
            let byteLimit = (externalSource == nil ? 64 : 48) * 1024 * 1024
            guard let used = usage, used.count + stagedCount <= capacity,
                  used.bytes + stagedBytes <= byteLimit else { throw HealthWire.Error.full }
            let staging = dir.appendingPathComponent(".incoming")
            for (row, data, replacingBytes) in encoded {
                let target = file(row.id)
                defer { try? fm.removeItem(at: staging) }
                try durableWrite(data, to: staging, sync: true)
                beforePublish?()
                try publish(row) {
                    if replacingBytes != nil {
                        // The already validated local Apple workout remains intact
                        // until the same-directory atomic replacement is published.
                        #if canImport(Darwin) || canImport(Glibc)
                        guard rename(staging.path, target.path) == 0 else { throw CocoaError(.fileWriteUnknown) }
                        #else
                        _ = try self.fm.replaceItemAt(target, withItemAt: staging)
                        #endif
                    } else {
                        try self.fm.moveItem(at: staging, to: target)
                    }
                }
                inserted = true
                if let current = usage {
                    usage = (current.count + (replacingBytes == nil ? 1 : 0),
                             current.bytes + data.count - (replacingBytes ?? 0))
                }
                summaryCache?[row.id] = row.withoutPayload
                if row.isSleepFeature || (row.isNativeSleepBoundary && localObservationGrant != nil), let localScorePeer {
                    scorePeerCache[row.id] = localScorePeer
                    if row.kind == "sleepEpoch" || row.isSleepObservation || row.isObservedRecordingEnd || row.isNativeSleepBoundary, let localObservationGrant {
                        observationGrantCache[row.id] = localObservationGrant
                    }
                }
            }
        }
        for row in resolved where !deleted.contains(row.id) {
            summaryCache?[row.id] = row.withoutPayload
        }
        // A prior attempt may have renamed all payloads but failed its directory sync.
        // The replay then finds only duplicates. Do not ACK those epochs on sight.
        if resolved.contains(where: { !deleted.contains($0.id) }) {
            if let syncReceiptDirectory { try syncReceiptDirectory(dir) }
            else { try syncDirectory(dir) }
            dirSyncPending = false
            commitsSinceDirSync = 0
        }
        return inserted
    }
    // Local-only cloud upsert. Never overwrite a watch record or resurrect an
    // explicitly deleted cloud record on refresh. Server corrections preserve ID.
    @discardableResult func commitGoogle(_ row: HealthRecord,
                                         publish: (() throws -> Void) throws -> Void = { try $0() }) throws -> Bool {
        guard row.source == GoogleHealthMapper.source, let namespace = row.googleAccountNamespace,
              HealthWire.uuid(namespace) else { throw HealthWire.Error.invalid }
        try row.validate()
        let deleted = try deletedIDs()
        // Retain the user's explicit legacy deletion even though the owned
        // identity uses a new domain. Never read/adopt anonymous record values.
        if deleted.contains(row.id) || row.googleLegacyRecordID.map(deleted.contains) == true { return false }
        let old = try record(row.id)
        if let old, old.source != row.source || old.kind != row.kind ||
            old.googleAccountNamespace != namespace { throw HealthWire.Error.invalid }
        if old == nil && fm.fileExists(atPath: file(row.id).path) { throw HealthWire.Error.invalid }
        let oldValues = old?.values.filter { $0.key != "googleRevision" }
        var newValues = row.values.filter { $0.key != "googleRevision" }
        let link = old?.googleWorkoutLinkID ?? row.googleWorkoutLinkID
        let canonical = old?.googleWorkoutCanonicalID ?? row.googleWorkoutCanonicalID
        if let version = old?.values["googleWorkoutExportVersion"] { newValues["googleWorkoutExportVersion"] = version }
        if let old, old.startMs == row.startMs, old.endMs == row.endMs, old.quality == row.quality,
           oldValues == newValues, old.payloadBase64 == row.payloadBase64,
           old.googleWorkoutLinkID == link, old.googleWorkoutCanonicalID == canonical,
           old.googleAccountNamespace == namespace, old.googleLegacyRecordID == row.googleLegacyRecordID {
            try syncFile(file(row.id)); try syncDirectory(dir)
            return false
        }
        var values = newValues
        values["googleRevision"] = (old?.values["googleRevision"] ?? (old == nil ? 0 : 1)) + 1
        let revised = HealthRecord(id: row.id, kind: row.kind, startMs: row.startMs, endMs: row.endMs,
                                   values: values, source: row.source, quality: row.quality, payloadBase64: row.payloadBase64,
                                   googleWorkoutLinkID: link, googleWorkoutCanonicalID: canonical,
                                   googleAccountNamespace: namespace, googleLegacyRecordID: row.googleLegacyRecordID)
        try revised.validate()
        let data = try HealthWire.encode(revised)
        guard data.count <= HealthWire.maxBytes else { throw HealthWire.Error.full }
        try prepare(dir)
        if usage == nil {
            let files = try recordFiles()
            usage = (files.count, try files.reduce(0) { try $0 + ($1.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0) })
        }
        let target = file(row.id)
        let oldSize: Int
        if old != nil { oldSize = try target.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0 }
        else { oldSize = 0 }
        guard let used = usage, used.count + (old == nil ? 1 : 0) <= recordLimit,
              used.bytes - oldSize + data.count <= 64 * 1024 * 1024 else { throw HealthWire.Error.full }
        let staging = dir.appendingPathComponent(".incoming-google")
        defer { try? fm.removeItem(at: staging) }
        try durableWrite(data, to: staging)
        beforePublish?()
        try publish {
            // Same-directory atomic rename retains old bytes if staging fails.
            #if canImport(Darwin) || canImport(Glibc)
            guard rename(staging.path, target.path) == 0 else { throw CocoaError(.fileWriteUnknown) }
            #else
            if old != nil { _ = try fm.replaceItemAt(target, withItemAt: staging) }
            else { try fm.moveItem(at: staging, to: target) }
            #endif
            self.summaryCache?[row.id] = revised.withoutPayload
            self.usage = (used.count + (old == nil ? 1 : 0), used.bytes - oldSize + data.count)
        }
        try syncDirectory(dir)
        return true
    }
    /// A confirmed named upstream downgrade is not a user-delete tombstone.
    func invalidateGoogle(id: String, kind: String, accountNamespace: String, publish: (() throws -> Void) throws -> Void = { try $0() }) throws -> Bool {
        guard HealthWire.uuid(id) else { throw HealthWire.Error.invalid }
        guard let old = try record(id) else {
            // A prior removal may have failed after unlink but before directory
            // fsync. Re-confirm durability before advancing a repeated page.
            if fm.fileExists(atPath: dir.path) { try syncDirectory(dir) }
            return false
        }
        guard old.source == GoogleHealthMapper.source, old.kind == kind,
              old.googleAccountNamespace == accountNamespace else { return false }
        let url = file(id)
        let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize
        try publish {
            try fm.removeItem(at: url)
            summaryCache?.removeValue(forKey: id); hydratedEpochs.removeValue(forKey: id)
            if let used = usage, let size { usage = (max(0, used.count - 1), max(0, used.bytes - size)) }
            else { usage = nil }
        }
        try syncDirectory(dir)
        return true
    }

    private var googleSelectionsURL: URL { consentDirectory.appendingPathComponent("google-metric-selections-v1.json") }

    private func googleSelections() throws -> [String: [String]] {
        do {
            let handle = try FileHandle(forReadingFrom: googleSelectionsURL)
            defer { try? handle.close() }
            guard let data = try handle.read(upToCount: 65_537), data.count <= 65_536 else { throw HealthWire.Error.invalid }
            let values = try JSONDecoder().decode([String: [String]].self, from: data)
            guard values.count <= 32, values.allSatisfy({ HealthWire.uuid($0.key) &&
                $0.value.count == Set($0.value).count && $0.value.allSatisfy { GoogleHealthMetric(rawValue: $0) != nil } })
            else { throw HealthWire.Error.invalid }
            return values
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return [:]
        }
    }

    func googleSelection(namespace: String) throws -> Set<GoogleHealthMetric>? {
        try googleSelections()[namespace].map { Set($0.compactMap(GoogleHealthMetric.init(rawValue:))) }
    }

    func setGoogleSelection(_ metrics: Set<GoogleHealthMetric>, namespace: String,
                            publish: (() throws -> Void) throws -> Void) throws {
        guard HealthWire.uuid(namespace) else { throw HealthWire.Error.invalid }
        var all = try googleSelections()
        all[namespace] = metrics.map(\.rawValue).sorted()
        guard all.count <= 32 else { throw HealthWire.Error.full }
        try prepare(consentDirectory)
        let stage = consentDirectory.appendingPathComponent(".google-metric-selections-incoming")
        defer { try? fm.removeItem(at: stage) }
        try durableWrite(try JSONEncoder().encode(all), to: stage)
        try publish {
            #if canImport(Darwin) || canImport(Glibc)
            guard rename(stage.path, googleSelectionsURL.path) == 0 else { throw CocoaError(.fileWriteUnknown) }
            #else
            if fm.fileExists(atPath: googleSelectionsURL.path) { _ = try fm.replaceItemAt(googleSelectionsURL, withItemAt: stage) }
            else { try fm.moveItem(at: stage, to: googleSelectionsURL) }
            #endif
        }
        try syncDirectory(consentDirectory)
    }

    private var googlePositionsURL: URL { consentDirectory.appendingPathComponent("google-import-positions-v1.json") }

    private func googlePositions() throws -> [String: GoogleHealthImportPosition] {
        do {
            let handle = try FileHandle(forReadingFrom: googlePositionsURL)
            defer { try? handle.close() }
            guard let bytes = try handle.read(upToCount: 65_537), bytes.count <= 65_536 else { throw HealthWire.Error.invalid }
            let positions = try JSONDecoder().decode([String: GoogleHealthImportPosition].self, from: bytes)
            guard positions.count <= 256, positions.allSatisfy({ HealthWire.uuid($0.key) &&
                $0.value.next.timeIntervalSince1970.isFinite && $0.value.next.timeIntervalSince1970 >= 0 })
            else { throw HealthWire.Error.invalid }
            return positions
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return [:]
        }
    }

    func googlePosition(key: String) throws -> GoogleHealthImportPosition? {
        try googlePositions()[key]
    }

    func setGooglePosition(_ position: GoogleHealthImportPosition, key: String,
                           publish: (() throws -> Void) throws -> Void) throws {
        guard HealthWire.uuid(key), position.next.timeIntervalSince1970.isFinite,
              position.next.timeIntervalSince1970 >= 0 else { throw HealthWire.Error.invalid }
        var positions = try googlePositions()
        positions[key] = position
        // No eviction of unfinished ranges; fail explicitly if capacity is reached.
        guard positions.count <= 256 else { throw HealthWire.Error.full }
        try prepare(consentDirectory)
        let stage = consentDirectory.appendingPathComponent(".google-import-positions-incoming")
        defer { try? fm.removeItem(at: stage) }
        try durableWrite(try JSONEncoder().encode(positions), to: stage)
        try publish {
            #if canImport(Darwin) || canImport(Glibc)
            guard rename(stage.path, googlePositionsURL.path) == 0 else { throw CocoaError(.fileWriteUnknown) }
            #else
            if fm.fileExists(atPath: googlePositionsURL.path) { _ = try fm.replaceItemAt(googlePositionsURL, withItemAt: stage) }
            else { try fm.moveItem(at: stage, to: googlePositionsURL) }
            #endif
        }
        try syncDirectory(consentDirectory)
    }

    // One-to-one link, with whichever source existed first owning the stable
    // HealthKit identifier. A link is never moved silently to another workout.
    func linkGoogleWorkoutIfPossible(_ row: HealthRecord) throws -> HealthRecord {
        guard row.isWorkoutSession, row.source == GoogleHealthMapper.source,
              let namespace = row.googleAccountNamespace else { return row }
        let old = try record(row.id)
        guard old?.googleWorkoutLinkID == nil else { return row }
        let all = try summaries()
        let matching = all.filter { HealthLocalImportPolicy.isNative($0.source) && GoogleHealthMapper.matchesWorkout(row, $0) }
        guard matching.count == 1, let local = matching.first,
              !all.contains(where: { $0.id != row.id && $0.source == row.source && $0.googleAccountNamespace == namespace &&
                  ($0.googleWorkoutLinkID == local.id || GoogleHealthMapper.matchesWorkout($0, local)) }) else { return row }
        var values = row.values
        values["googleWorkoutExportVersion"] = old == nil ? 1 : (old?.values["googleRevision"] ?? 1) + 1
        return HealthRecord(id: row.id, kind: row.kind, startMs: row.startMs, endMs: row.endMs,
                            values: values, source: row.source, quality: row.quality, payloadBase64: row.payloadBase64,
                            googleWorkoutLinkID: local.id, googleWorkoutCanonicalID: old == nil ? local.id : row.id,
                            googleAccountNamespace: namespace, googleLegacyRecordID: row.googleLegacyRecordID)
    }

    func reconcileGoogleWorkoutLinks(_ watchRows: [HealthRecord], accountNamespace: String?,
                                     publish: (() throws -> Void) throws -> Void = { try $0() }) throws {
        guard let accountNamespace, watchRows.contains(where: { $0.isWorkoutSession }) else { return }
        let headers = try summaries().filter { cloud in cloud.isWorkoutSession && cloud.source == GoogleHealthMapper.source &&
            cloud.googleAccountNamespace != nil &&
            cloud.googleAccountNamespace == accountNamespace &&
            cloud.googleWorkoutLinkID == nil && watchRows.contains(where: { watch in GoogleHealthMapper.matchesWorkout(cloud, watch) }) }
        for h in headers {
            guard let cloud = try record(h.id) else { continue }
            let linked = try linkGoogleWorkoutIfPossible(cloud)
            if linked.googleWorkoutLinkID != nil { try commitGoogle(linked, publish: publish) }
        }
    }
    func flushDir() throws {
        guard dirSyncPending else { return }
        if fm.fileExists(atPath: dir.path) { try syncDirectory(dir) }
        dirSyncPending = false
        commitsSinceDirSync = 0
    }
    func delete(id: String) throws {
        guard HealthWire.uuid(id) else { throw HealthWire.Error.invalid }
        var deleted = try deletedIDs()
        if !deleted.contains(id) {
            // Never evict a marker and silently resurrect a previously deleted UUID.
            guard deleted.count < Self.limit else { throw HealthWire.Error.full }
            deleted.insert(id)
            try prepare(consentDirectory)
            do {
                try durableWrite(try JSONEncoder().encode(deleted.sorted()), to: tombstones)
                try syncDirectory(consentDirectory)
            } catch { deletedCache = nil; summaryCache = nil; discardHydratedEpochs(); throw error }
            deletedCache = deleted
        } else {
            // A previous delete may have failed between atomic replace and directory fsync.
            try syncFile(tombstones)
            try syncDirectory(consentDirectory)
        }
        summaryCache?.removeValue(forKey: id); hydratedEpochs.removeValue(forKey: id)
        scorePeerCache.removeValue(forKey: id)
        observationGrantCache.removeValue(forKey: id)
        let url = file(id)
        if fm.fileExists(atPath: url.path) {
            let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize
            try fm.removeItem(at: url)
            if let used = usage, let size { usage = (used.count - 1, used.bytes - size) } else { usage = nil }
            try syncDirectory(dir)
        }
    }
    // Deletes records strictly older than retention cutoffs without writing deletion tombstones.
    // A 14-day + 1-hour floor guarantees expired watch queue records can never resurrect.
    // Bulky raw sleep/waveform transport kinds cap at 16 days (matching HealthAnalytics' lookback).
    func pruneExpired(retentionDays: Int, now: Date = Date(), googleOnly: Bool = false,
                      beforeRemoval: @escaping () -> Void = {},
                      publish: (() throws -> Void) throws -> Void = { try $0() }) throws -> Int {
        guard retentionDays > 0 else { return 0 }
        let nowMs = Int64(now.timeIntervalSince1970 * 1000)
        let floorCutoffMs = nowMs - (14 * 86_400_000 + 3_600_000)
        let normalCutoffMs = min(floorCutoffMs, nowMs - Int64(retentionDays) * 86_400_000)
        let rawCutoffMs = min(floorCutoffMs, nowMs - Int64(min(retentionDays, 16)) * 86_400_000)
        let rawKinds: Set<String> = ["sleepEpoch", "sleepSession", "sleepObservationV1", "sleepEndObservedV1", "sleepContextV1", "overnightTemperature", "overnightWindow", "ppg"]
        let rows = try summaries()
        var removed = 0
        var started = false
        for row in rows {
            let google = row.source == GoogleHealthMapper.source
            guard !googleOnly || google else { continue }
            let cutoff = google ? nowMs - Int64(retentionDays) * 86_400_000 :
                (rawKinds.contains(row.kind) ? rawCutoffMs : normalCutoffMs)
            guard row.endMs < cutoff else { continue }
            try publish {
                if !started { beforeRemoval(); started = true }
                let url = file(row.id)
                if fm.fileExists(atPath: url.path) {
                    let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize
                    try fm.removeItem(at: url)
                    if let used = usage, let size { usage = (max(0, used.count - 1), max(0, used.bytes - size)) }
                    else { usage = nil }
                    removed += 1
                }
                summaryCache?.removeValue(forKey: row.id); hydratedEpochs.removeValue(forKey: row.id)
                scorePeerCache.removeValue(forKey: row.id)
                observationGrantCache.removeValue(forKey: row.id)
            }
        }
        if removed > 0, fm.fileExists(atPath: dir.path) {
            try syncDirectory(dir)
        }
        return removed
    }
    func erase() throws {
        defer { discardHydratedEpochs(); summaryCache = nil; usage = nil; deletedCache = nil; scorePeerCache.removeAll(); observationGrantCache.removeAll() }
        if fm.fileExists(atPath: dir.path) { try fm.removeItem(at: dir); try syncDirectory(dir.deletingLastPathComponent()) }
        if fm.fileExists(atPath: tombstones.path) { try fm.removeItem(at: tombstones); try syncDirectory(consentDirectory) }
        if fm.fileExists(atPath: googlePositionsURL.path) { try fm.removeItem(at: googlePositionsURL); try syncDirectory(consentDirectory) }
        if fm.fileExists(atPath: googleSelectionsURL.path) { try fm.removeItem(at: googleSelectionsURL); try syncDirectory(consentDirectory) }
    }
}

public struct HealthSettingsProposal: Codable, Equatable, Sendable {
    public var hr = "EVERY_10_MIN_STILL"
    public var stress = "MANUAL_ONLY"
    public var sleep = 1
    // Required legacy wire fields. These flags do not grant watch-local night temperature consent.
    public var oxygen = 1
    public var temperature = 1
    public var start = -1
    public var end = -1
    public var high = 0
    public var low = 0
    public init() {}
}

struct HealthAutoExportKey: Equatable, Sendable {
    let consent: UUID
    let content: UUID
}

/// One bounded, in-memory ledger for the original content and consent.
/// Identifiers are opaque HealthKit sync IDs, never physiological values.
/// They are recorded only after native HealthKit confirms a save.
struct HealthAutoExportProgress {
    private var key: HealthAutoExportKey?
    private var saved = Set<String>()
    private var checkedVersion: HealthDashboardSnapshotVersion?
    private(set) var inFlight: HealthDashboardSnapshotVersion?

    mutating func begin(_ key: HealthAutoExportKey, version: HealthDashboardSnapshotVersion,
                        forcePermissionCheck: Bool = false) -> Bool {
        guard inFlight == nil else { return false }
        if self.key != key {
            self.key = key
            saved.removeAll()
            checkedVersion = nil
        }
        guard forcePermissionCheck || checkedVersion != version else { return false }
        inFlight = version
        return true
    }

    func pending(_ key: HealthAutoExportKey, version: HealthDashboardSnapshotVersion,
                 authorizedIDs: Set<String>) -> Set<String>? {
        guard self.key == key, inFlight == version else { return nil }
        return authorizedIDs.subtracting(saved)
    }

    mutating func acknowledge(_ key: HealthAutoExportKey, version: HealthDashboardSnapshotVersion,
                              ids: Set<String>) {
        guard self.key == key, inFlight == version else { return }
        saved.formUnion(ids)
    }

    mutating func finish(_ key: HealthAutoExportKey, version: HealthDashboardSnapshotVersion) {
        guard inFlight == version else { return }
        inFlight = nil
        // Retry failures on explicit refresh/foreground or a new version.
        // A burst of identical link notifications is not a retry trigger.
        if self.key == key { checkedVersion = version }
    }

    mutating func invalidateCompleted() {
        key = nil
        saved.removeAll()
        checkedVersion = nil
    }
}

struct HealthDashboardSnapshotVersion: Equatable, Sendable {
    let authorization: UUID
    let content: UUID
}

// Session state is protected by lock. The inbox and profile files are confined to disk.
public final class HealthPhoneSync: @unchecked Sendable {
    public static let shared=HealthPhoneSync()
    public static let didChange=Notification.Name("LoxisHealthLocalDidChange")
    public static let googleAccountVisibilityDidChange = Notification.Name("LoxisGoogleHealthAccountVisibilityDidChange")
    private let lock=NSRecursiveLock()
    // Orders an epoch change against publishing a *staged* record. No UI getter
    // takes this gate. In particular no state lock is held during data writes/fsync.
    private let publicationGate = NSRecursiveLock()
    private var approvedPeer: String?
    private var approvedSleepPeer: String?
    private var approvedObservationGrant: String?
    private var erasing = false
    private var protectedDataAvailable = true
    private var protectionGeneration = UUID()
    public var isProtectedHealthDataAvailable: Bool { locked { protectedDataAvailable && !erasing } }

    private func dataAccessToken() throws -> UUID {
        try locked {
            guard protectedDataAvailable, !erasing else { throw CocoaError(.fileReadNoPermission) }
            return protectionGeneration
        }
    }
    private func checkDataAccess(_ token: UUID) throws {
        try locked {
            guard protectedDataAvailable, !erasing, token == protectionGeneration else { throw CocoaError(.fileReadNoPermission) }
        }
    }
    private var dataObservers: [NSObjectProtocol] = []
    private let disk=DispatchQueue(label:"loxis.health.inbox",qos:.utility)
    private var deliveryIssue: String?
    func report(_ text: String?) { locked { deliveryIssue = text } }
    public var deliveryFailure: String {
        locked {
            guard let live else { return LoxisL10n.tr("health.settings.delivery_disconnected") }
            guard allowed(live) else { return LoxisL10n.tr("health.settings.delivery_enable") }
            // Translate at the UI boundary. Mailbox reason strings stay unchanged.
            switch deliveryIssue ?? "" {
            case "Watch disconnected or session expired. Reconnect the paired watch.": return LoxisL10n.tr("health.settings.delivery_expired")
            case "Another watch command is pending. Try again in a moment.": return LoxisL10n.tr("health.settings.delivery_pending")
            case "A rejected record was left on the watch.": return LoxisL10n.tr("health.settings.delivery_rejected_record")
            case "Health sync timed out. Reconnect the watch and try again.": return LoxisL10n.tr("health.settings.delivery_timeout")
            case "Health sync is off on the iPhone.": return LoxisL10n.tr("health.settings.delivery_phone_off")
            case "Watch Health service unavailable. Open Loxis on the watch and retry.": return LoxisL10n.tr("health.settings.delivery_service_unavailable")
            case "Watch Health service discovery failed. Reconnect the watch.": return LoxisL10n.tr("health.settings.delivery_discovery_failed")
            case "Watch Health mailbox unavailable. Reconnect the watch.": return LoxisL10n.tr("health.settings.delivery_mailbox_unavailable")
            case "Health sync is off on the watch. Enable iPhone sync in Loxis Health.": return LoxisL10n.tr("health.settings.delivery_watch_off")
            case "Watch did not confirm. Review any pending request on the watch and retry.": return LoxisL10n.tr("health.settings.delivery_not_confirmed")
            case "Watch rejected the encrypted connection. Check the paired device and reconnect.": return LoxisL10n.tr("health.settings.delivery_encryption_rejected")
            case "Watch rejected the capability refresh. Check the paired device and retry.": return LoxisL10n.tr("health.settings.delivery_capability_rejected")
            case "Watch transfer interrupted. Retry sync.": return LoxisL10n.tr("health.settings.delivery_transfer_interrupted")
            case "Incomplete health record. Retry sync.": return LoxisL10n.tr("health.settings.delivery_incomplete_record")
            case "Invalid health transfer. Retry sync.": return LoxisL10n.tr("health.settings.delivery_invalid_transfer")
            case "Could not save health data. Unlock iPhone and check available storage.": return LoxisL10n.tr("health.settings.delivery_save_failed")
            default: return deliveryIssue ?? LoxisL10n.tr("health.settings.delivery_interrupted")
            }
        }
    }
    typealias Pull = (UUID, UUID, @escaping (Bool) -> Void) -> Void
    private var pull: Pull?
    private var pulling: UUID?
    private var lastPullFailed = false
    private var lastPrunedAt: TimeInterval?
    private var lastGooglePrunedAt: TimeInterval?
    private static let pruneThrottleSeconds: TimeInterval = 6 * 3600
    public static let retentionOptions = [14, 30, 90, 0]
    private static let retentionKey = "loxis_health_retention_days_v1"
    private var lastSuccess: (peer: UUID, date: Date)?
    public var isSyncing: Bool { locked { pulling == epoch } }
    public var allowMarkerlessRecovery: Bool { locked { pulling != epoch && !lastPullFailed } }
    public var lastSync: Date? { locked { lastSuccess?.peer == live ? lastSuccess?.date : nil } }
    public var canSync: Bool { locked { live.map(allowed) == true } }

    func installPull(_ start: @escaping Pull) {
        locked { pull = start }
    }

    public func syncNow(completion: ((Bool) -> Void)? = nil) {
        let (peer, authorization, start) = locked { (live, epoch, pull) }
        guard let peer, let start, authorizationToken(peer) == authorization else {
            completion?(false)
            return
        }
        start(peer, authorization) { [weak self] ok in
            completion?(ok && self?.authorizationToken(peer) == authorization)
        }
    }

    func pullStarted(_ authorization: UUID) {
        locked {
            guard epoch == authorization else { return }
            pulling = authorization
            changed()
        }
    }

    func pullFinished(_ authorization: UUID, success: Bool) {
        disk.async { [weak self] in
            try? self?.inbox.flushDir()
        }
        var shouldAutoPrune = false
        locked {
            guard pulling == authorization else { return }
            pulling = nil
            lastPullFailed = !success
            if success, let live, epoch == authorization, allowed(live) {
                lastSuccess = (live, Date())
            }
            if success {
                let nowUptime = ProcessInfo.processInfo.systemUptime
                if lastPrunedAt == nil || nowUptime - (lastPrunedAt ?? 0) >= Self.pruneThrottleSeconds {
                    lastPrunedAt = nowUptime
                    shouldAutoPrune = true
                }
            }
            changed(immediate: true)
        }
        if shouldAutoPrune {
            disk.async { [weak self] in
                guard let self else { return }
                _ = self.pruneOnDisk(retentionDays: self.retentionDays, now: Date())
            }
        }
    }

    private var live:UUID?
    private var send:((Data,UUID,@escaping(Bool)->Void)->Void)?
    private let defaults: UserDefaults
    private let inbox:HealthInbox
    private let consentDirectory:URL
    private var epoch=UUID()
    private var autoExportConsent=UUID()
    private var autoExportProgress = HealthAutoExportProgress()
    private var contentRevision=UUID()
    // Earlier coherent UI snapshots may survive native append-only receipts.
    // Every other content mutation fences display reuse; exports stay strict.
    private var presentationRevision=UUID()
    var dashboardPresentationRevision: UUID { locked { presentationRevision } }

    func withCurrentDashboardPresentation<T>(_ version: HealthDashboardSnapshotVersion,
                                              revision: UUID, _ action: () -> T) -> T? {
        locked {
            guard protectedDataAvailable, !erasing, version.authorization == epoch,
                  revision == presentationRevision else { return nil }
            return action()
        }
    }
    // Local cloud import does not need a BLE peer. An erase invalidates any in-flight import.
    private var appleSourceHashes = Set<String>()
    private var appleConfig = AppleImportConfiguration() {
        didSet { appleSourceHashes = appleConfig.allowedHashes }
    }
    public static let appleImportVisibilityDidChange = Notification.Name("LoxisAppleImportVisibilityDidChange")
    public var appleImportGeneration: UInt64 { locked { appleGeneration } }
    private var appleGeneration: UInt64 = 0
    private var fileGeneration: UInt64 = 0
    private static let widgetInvalidated = Notification.Name("Loxis.health.widgetDataInvalidated")
    private static let widgetCommitted = Notification.Name("Loxis.health.widgetContentCommitted")
    private var googleImportGeneration = UUID()
    private var activeGoogleNamespace: String?
    public var activeGoogleAccountNamespace: String? { locked { activeGoogleNamespace } }

    // Only verified, currently connected Google credentials may select an owner.
    // Lock/disconnect hide history without deleting the underlying protected rows.
    func setActiveGoogleAccount(account: String?) {
        let namespace = account.map(GoogleHealthMapper.accountNamespace)
        let mutation = gate {
            locked { () -> (changed: Bool, removedOwner: Bool) in
                let allowed = protectedDataAvailable && !erasing ? namespace : nil
                guard activeGoogleNamespace != allowed else { return (false, false) }
                let removedOwner = activeGoogleNamespace != nil
                activeGoogleNamespace = allowed
                googleImportGeneration = UUID()
                contentRevision = UUID(); presentationRevision = UUID()
                return (true, removedOwner)
            }
        }
        if mutation.changed {
            // First credential restoration on launch cannot change native scores.
            // A removal/switch is still a synchronous widget privacy boundary.
            if mutation.removedOwner { NotificationCenter.default.post(name: Self.widgetInvalidated, object: self) }
            // Privacy boundary event, separate from coalesced record changes.
            // Auth callbacks are on MainActor; deliver synchronously there.
            if Thread.isMainThread {
                NotificationCenter.default.post(name: Self.googleAccountVisibilityDidChange, object: nil)
            } else {
                DispatchQueue.main.async { NotificationCenter.default.post(name: Self.googleAccountVisibilityDidChange, object: nil) }
            }
            changed()
        }
    }

    private func cloudRowVisible(_ row: HealthRecord) -> Bool {
        if row.source == "appleHealthImport" {
            return protectedDataAvailable && !erasing && appleConfig.enabled && row.importSourceID.map(appleSourceHashes.contains) == true
        }
        return row.source != GoogleHealthMapper.source ||
            (activeGoogleNamespace != nil && row.googleAccountNamespace == activeGoogleNamespace)
    }

    private func checkGoogleOwner(_ namespace: String?, authorization: UUID) throws {
        try checkCloudImport(authorization)
        guard let namespace, locked({ activeGoogleNamespace == namespace }) else { throw GoogleHealthError.cancelled }
    }

    func googleSelection(account: String, authorization: UUID) async throws -> Set<GoogleHealthMetric>? {
        try await runOnDisk {
            let namespace = GoogleHealthMapper.accountNamespace(account)
            try self.checkGoogleOwner(namespace, authorization: authorization)
            let value = try self.inbox.googleSelection(namespace: namespace)
            try self.checkGoogleOwner(namespace, authorization: authorization)
            return value
        }
    }

    func setGoogleSelection(_ metrics: Set<GoogleHealthMetric>, account: String, authorization: UUID) async throws {
        try await runOnDisk {
            let namespace = GoogleHealthMapper.accountNamespace(account)
            try self.checkGoogleOwner(namespace, authorization: authorization)
            try self.inbox.setGoogleSelection(metrics, namespace: namespace) { body in
                try self.gate {
                    try self.checkGoogleOwner(namespace, authorization: authorization); try body()
                    NotificationCenter.default.post(name:Self.widgetInvalidated,object:self)
                }
            }
            try self.checkGoogleOwner(namespace, authorization: authorization)
        }
    }
    var cloudImportAuthorization: UUID { locked { googleImportGeneration } }

    // Synchronous auth invalidation must fence publication, not wait for disk.
    func cancelCloudImport(authorization: UUID? = nil) {
        gate {
            locked {
                if authorization == nil || authorization == googleImportGeneration { googleImportGeneration = UUID() }
            }
        }
    }

    private func checkCloudImport(_ authorization: UUID) throws {
        guard locked({ protectedDataAvailable && !erasing && googleImportGeneration == authorization })
        else { throw GoogleHealthError.cancelled }
    }

    private func runOnDisk<T: Sendable>(_ work: @escaping @Sendable () throws -> T) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            disk.async(execute: DispatchWorkItem {
                do { continuation.resume(returning: try work()) }
                catch { continuation.resume(throwing: error) }
            })
        }
    }

    func notifyGoogleImportChanged() { changed() }

    func prepareGoogleImport(authorization: UUID, now: Date) async throws {
        try await runOnDisk {
            try self.checkCloudImport(authorization)
            var invalidated = false
            defer { if invalidated { self.changed() } }
            _ = try self.inbox.pruneExpired(retentionDays: self.retentionDays, now: now, googleOnly: true,
                beforeRemoval: { self.locked { self.contentRevision = UUID(); self.presentationRevision = UUID() }; invalidated = true },
                publish: { removal in
                    try self.gate { try self.checkCloudImport(authorization); try removal() }
                })
            try self.checkCloudImport(authorization)
        }
    }

    private func positionKey(account: String, metric: GoogleHealthMetric) -> String {
        GoogleHealthMapper.identifier(account: account, metric: metric, name: "loxis-import-position-v1")
    }

    func googleImportPosition(account: String, metric: GoogleHealthMetric, authorization: UUID) async throws -> GoogleHealthImportPosition? {
        try await runOnDisk {
            let namespace = GoogleHealthMapper.accountNamespace(account)
            try self.checkGoogleOwner(namespace, authorization: authorization)
            let position = try self.inbox.googlePosition(key: self.positionKey(account: account, metric: metric))
            try self.checkGoogleOwner(namespace, authorization: authorization)
            return position
        }
    }

    func setGoogleImportPosition(_ position: GoogleHealthImportPosition, account: String,
                                 metric: GoogleHealthMetric, authorization: UUID) async throws {
        try await runOnDisk {
            let namespace = GoogleHealthMapper.accountNamespace(account)
            try self.checkGoogleOwner(namespace, authorization: authorization)
            try self.inbox.setGooglePosition(position, key: self.positionKey(account: account, metric: metric)) { body in
                try self.gate { try self.checkGoogleOwner(namespace, authorization: authorization); try body() }
            }
            try self.checkGoogleOwner(namespace, authorization: authorization)
        }
    }

    @discardableResult
    func importGoogle(_ row: HealthRecord, authorization: UUID) throws -> Bool {
        try disk.sync {
            try applyGoogleOnDisk(.upsert(row), authorization: authorization, now: nil, notify: true)
        }
    }

    // Production cloud sync yields during each staged durable disk write.
    func applyGoogleImport(_ action: GoogleHealthMapAction, authorization: UUID, now: Date) async throws -> Bool {
        try await runOnDisk {
            try self.applyGoogleOnDisk(action, authorization: authorization, now: now, notify: false)
        }
    }

    private func applyGoogleOnDisk(_ action: GoogleHealthMapAction, authorization: UUID,
                                   now: Date?, notify: Bool) throws -> Bool {
        try checkCloudImport(authorization)
        var published = false
        defer { if published && notify { changed() } }
        func publish(_ body: () throws -> Void) throws {
            try gate {
                try checkCloudImport(authorization)
                try body()
                locked { contentRevision = UUID(); presentationRevision = UUID() }
                published = true
            }
        }
        let result: Bool
        switch action {
        case .skip: return false
        case .upsert(let row):
            try checkGoogleOwner(row.googleAccountNamespace, authorization: authorization)
            if let now, retentionDays > 0 {
                let cutoff = now.addingTimeInterval(-Double(retentionDays) * 86400)
                if Double(row.endMs) < cutoff.timeIntervalSince1970 * 1000 { return false }
            }
            let candidate = try inbox.linkGoogleWorkoutIfPossible(row)
            result = try inbox.commitGoogle(candidate, publish: publish)
        case let .invalidate(id, kind, namespace):
            try checkGoogleOwner(namespace, authorization: authorization)
            result = try inbox.invalidateGoogle(id: id, kind: kind, accountNamespace: namespace, publish: publish)
        }
        try checkCloudImport(authorization)
        return result
    }
    private static let key="loxis_health_consented_peer_v1"
    private static let sleepKey="loxis_health_sleep_features_peer_v2"
    private static let observationGrantKey="loxis_health_sleep_observation_grant_v1"
    init(defaults:UserDefaults = .standard, root:URL?=nil, recordLimit: Int = 32_768,
         beforePublish: (() -> Void)? = nil) {
        self.defaults=defaults
        let base=root ?? FileManager.default.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0]
        consentDirectory=base.appendingPathComponent("LoxisHealthConsent",isDirectory:true)
        inbox=HealthInbox(base.appendingPathComponent("LoxisHealthRecords",isDirectory:true), consentDirectory:consentDirectory, recordLimit: recordLimit, beforePublish:beforePublish)
        #if os(iOS)
        // The app-side platform boundary supplies actual availability. Fixture
        // roots are isolated; a cold production process starts fail-closed.
        protectedDataAvailable = root != nil
        #endif
        if protectedDataAvailable { appleConfig = readAppleConfiguration(); appleSourceHashes = appleConfig.allowedHashes }
        approvedPeer = protectedDataAvailable ? persistedPin() : nil
        approvedSleepPeer = persistedSleepPeer(approvedPeer)
        approvedObservationGrant = persistedObservationGrant(approvedSleepPeer)
        #if os(iOS)
        let center = NotificationCenter.default
        dataObservers.append(center.addObserver(forName: Notification.Name("UIApplicationProtectedDataWillBecomeUnavailable"), object: nil, queue: nil) { [weak self] _ in self?.updateProtectedDataIfChanged(false) })
        dataObservers.append(center.addObserver(forName: Notification.Name("UIApplicationProtectedDataDidBecomeAvailable"), object: nil, queue: nil) { [weak self] _ in self?.updateProtectedDataIfChanged(true) })
        #endif
    }
    deinit { for observer in dataObservers { NotificationCenter.default.removeObserver(observer) } }
    private func gate<T>(_ body: () throws -> T) rethrows -> T {
        publicationGate.lock(); defer { publicationGate.unlock() }; return try body()
    }
    @MainActor public func updateProtectedDataAvailability(_ available: Bool) {
        updateProtectedDataIfChanged(available)
    }

    private func updateProtectedDataIfChanged(_ available: Bool) {
        if locked({ protectedDataAvailable != available }) { refreshPin(available: available) }
    }

    func refreshPin(available: Bool) {
        var shouldSync = false
        var invalidateWidget = !available
        gate {
            let pin = available ? persistedPin() : nil
            let sleep = persistedSleepPeer(pin)
            let observation = persistedObservationGrant(sleep)
            locked {
                if approvedPeer != pin || protectedDataAvailable != available {
                    invalidateWidget = true
                    autoExportConsent = UUID(); autoExportProgress.invalidateCompleted()
                }
                if protectedDataAvailable != available {
                    protectionGeneration = UUID()
                    appleGeneration &+= 1; fileGeneration &+= 1
                    appleConfig = available ? readAppleConfiguration() : AppleImportConfiguration()
                    googleImportGeneration = UUID()
                }
                protectedDataAvailable = available
                if !available { invalidateWidgetScoreInputs(); activeGoogleNamespace = nil }
                approvedPeer = pin
                approvedSleepPeer = sleep
                approvedObservationGrant = observation
                epoch = UUID()
                pulling = nil
                shouldSync = available && live.map(allowed) == true
            }
        }
        if invalidateWidget {
            let event = available ? Notification.Name("Loxis.health.widgetAuthorityRestored") : Self.widgetInvalidated
            NotificationCenter.default.post(name: event, object: self)
        }
        // Invalidate warmed summaries on lock AND unlock. Queued reads are
        // separately fenced by the original protection generation.
        disk.async { [weak self] in
            guard let self else { return }
            self.inbox.invalidateHeaders()
            if available && self.isProtectedHealthDataAvailable {
                let uptime = ProcessInfo.processInfo.systemUptime
                let shouldPrune = self.locked {
                    guard self.lastGooglePrunedAt == nil || uptime - (self.lastGooglePrunedAt ?? 0) >= Self.pruneThrottleSeconds
                    else { return false }
                    self.lastGooglePrunedAt = uptime
                    return true
                }
                if shouldPrune { _ = self.pruneOnDisk(retentionDays: self.retentionDays, now: Date(), googleOnly: true) }
            }
            self.changed()
        }
        changed()
        if shouldSync { syncNow() }
    }
    private func locked<T>(_ body:()throws->T) rethrows -> T { lock.lock(); defer{lock.unlock()};return try body() }
    private var pendingChangeWork: DispatchWorkItem?
    private var lastChangePostedAt: TimeInterval = 0
    private static let pullChangeThrottleSeconds: TimeInterval = 1.5
    private func changed(immediate: Bool = true) {
        if immediate || !isSyncing {
            locked {
                pendingChangeWork?.cancel()
                pendingChangeWork = nil
                lastChangePostedAt = ProcessInfo.processInfo.systemUptime
            }
            DispatchQueue.main.async { NotificationCenter.default.post(name: Self.didChange, object: nil) }
            return
        }
        let now = ProcessInfo.processInfo.systemUptime
        let scheduled: (TimeInterval, DispatchWorkItem)? = locked {
            guard pendingChangeWork == nil else { return nil }
            let remaining = Self.pullChangeThrottleSeconds - (now - lastChangePostedAt)
            let wait = max(0.25, remaining)
            let item = DispatchWorkItem { [weak self] in
                guard let self else { return }
                self.locked {
                    self.pendingChangeWork = nil
                    self.lastChangePostedAt = ProcessInfo.processInfo.systemUptime
                }
                NotificationCenter.default.post(name: Self.didChange, object: nil)
            }
            pendingChangeWork = item
            return (wait, item)
        }
        if let (delay, item) = scheduled {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: item)
        }
    }
    // A restored UserDefaults alone must never reactivate sharing on a new phone.
    private var receipt:URL {consentDirectory.appendingPathComponent("approved-peer")}
    private func persistedPin()->String? {
        guard let pin=defaults.string(forKey:Self.key) else {return nil}
        #if os(iOS)
        guard (try? String(contentsOf:receipt,encoding:.utf8))==pin else {return nil}
        #endif
        return pin
    }
    private var sleepReceipt:URL { consentDirectory.appendingPathComponent("sleep-features-peer") }
    private func persistedSleepPeer(_ pin:String?) -> String? {
        guard let pin, defaults.string(forKey:Self.sleepKey) == pin,
              (try? String(contentsOf:sleepReceipt,encoding:.utf8)) == pin else { return nil }
        return pin
    }
    private var observationReceipt: URL { consentDirectory.appendingPathComponent("sleep-observation-grant-v1") }
    private func persistedObservationGrant(_ peer: String?) -> String? {
        guard let peer, let grant = defaults.string(forKey: Self.observationGrantKey),
              UUID(uuidString: grant)?.uuidString == grant,
              (try? String(contentsOf: observationReceipt, encoding: .utf8)) == peer + ":" + grant else { return nil }
        return grant
    }
    /// Upgrade existing explicit sleep consent without silently creating a
    /// second permission. A negotiated sleep observation can bind only newly
    /// accepted rows; retries never rewrite older provenance.
    private func ensureObservationGrant(peer: UUID, authorization: UUID) throws -> String {
        try gate {
            guard locked({ epoch == authorization && allowed(peer) && sleepFeaturesEnabled }),
                  persistedPin() == peer.uuidString, persistedSleepPeer(peer.uuidString) == peer.uuidString
            else { throw HealthWire.Error.disabled }
            if let grant = persistedObservationGrant(peer.uuidString), locked({ approvedObservationGrant == grant }) {
                return grant
            }
            let grant = UUID().uuidString
            let bytes = Data((peer.uuidString + ":" + grant).utf8)
            #if os(iOS)
            try bytes.write(to: observationReceipt, options: [.atomic, .completeFileProtection])
            #else
            try bytes.write(to: observationReceipt, options: .atomic)
            #endif
            defaults.set(grant, forKey: Self.observationGrantKey)
            locked { approvedObservationGrant = grant }
            return grant
        }
    }
    private func forgetSleepPeer() {
        defaults.removeObject(forKey:Self.sleepKey)
        defaults.removeObject(forKey:Self.observationGrantKey)
        try? FileManager.default.removeItem(at:sleepReceipt)
        try? FileManager.default.removeItem(at:observationReceipt)
    }
    private func pin(_ peer:UUID)throws {
        #if os(iOS)
        try FileManager.default.createDirectory(at:consentDirectory,withIntermediateDirectories:true,
            attributes:[.protectionKey:FileProtectionType.complete])
        var dir=consentDirectory;var resources=URLResourceValues();resources.isExcludedFromBackup=true
        try dir.setResourceValues(resources)
        try Data(peer.uuidString.utf8).write(to:receipt,options:[.atomic,.completeFileProtection])
        #endif
        if defaults.string(forKey:Self.key) != peer.uuidString { defaults.removeObject(forKey:"loxis_health_raw"); forgetSleepPeer() }
        defaults.set(peer.uuidString,forKey:Self.key)
    }
    public var isEnabled: Bool { locked { approvedPeer != nil } }
    public var candidatePeerId: String? { locked { live?.uuidString } }
    @discardableResult public func setEnabled(_ enabled: Bool, expectedPeerId: String? = nil) -> Bool {
        let updated = gate { () -> Bool in
            if enabled {
                guard let peer = locked({ erasing || !protectedDataAvailable ? nil : live }), peer.uuidString == expectedPeerId else { return false }
                do { try pin(peer) } catch { return false }
                let sleep = persistedSleepPeer(peer.uuidString)
                let observation = persistedObservationGrant(sleep)
                locked { invalidateWidgetScoreInputs(); autoExportConsent = UUID(); autoExportProgress.invalidateCompleted(); approvedPeer = peer.uuidString; approvedSleepPeer = sleep; approvedObservationGrant = observation; epoch = UUID(); pulling = nil; lastPullFailed = false }
            } else {
                locked { invalidateWidgetScoreInputs(); autoExportConsent = UUID(); autoExportProgress.invalidateCompleted(); approvedPeer = nil; approvedSleepPeer = nil; approvedObservationGrant = nil; lastSuccess = nil; epoch = UUID(); pulling = nil; lastPullFailed = false; capabilityReplay = nil; capabilityReportAt = nil; capabilitySelectedPeer = nil }
                forgetSleepPeer()
                defaults.removeObject(forKey: Self.key)
                defaults.removeObject(forKey: "loxis_health_raw")
                try? FileManager.default.removeItem(at: receipt)
            }
            return true
        }
        if updated {
            discardDashboardHydrationCache()
            NotificationCenter.default.post(name: Self.widgetInvalidated, object: self)
            changed(); if enabled { syncNow() }
        }
        return updated
    }
    public var rawExportEnabled: Bool {
        get { locked { approvedPeer != nil && defaults.bool(forKey:"loxis_health_raw") } }
        set {
            gate {
                defaults.set(newValue && isEnabled, forKey:"loxis_health_raw")
                locked { epoch = UUID(); pulling = nil }
            }
            discardDashboardHydrationCache()
            changed()
        }
    }
    public var sleepFeaturesEnabled: Bool {
        locked { approvedPeer != nil && approvedSleepPeer == approvedPeer }
    }
    /// A separate, default-off opt-in for timed heartbeat features, not raw PPG.
    /// Revocation invalidates an in-flight ATT pull before staged bytes can publish.
    @discardableResult public func setSleepFeaturesEnabled(_ enabled:Bool, expectedPeerId:String?) -> Bool {
        let changedConsent = gate { () -> Bool in
            if enabled {
                guard let peer = locked({ erasing ? nil : live }), peer.uuidString == expectedPeerId,
                      allowed(peer), persistedPin() == peer.uuidString else { return false }
                do {
                    #if os(iOS)
                    // The containing consent directory is backup-excluded by pin().
                    try Data(peer.uuidString.utf8).write(to:sleepReceipt,options:[.atomic,.completeFileProtection])
                    #else
                    try FileManager.default.createDirectory(at:consentDirectory,withIntermediateDirectories:true,attributes:[.posixPermissions:0o700])
                    try Data(peer.uuidString.utf8).write(to:sleepReceipt,options:.atomic)
                    #endif
                } catch { return false }
                defaults.set(peer.uuidString,forKey:Self.sleepKey)
                let observation = persistedObservationGrant(peer.uuidString)
                locked { autoExportConsent = UUID(); autoExportProgress.invalidateCompleted(); approvedSleepPeer = peer.uuidString; approvedObservationGrant = observation; epoch = UUID(); pulling = nil }
            } else {
                locked {
                    let old = dashboardSnapshotVersion
                    let oldOrigin = withWidgetContext(old) { source, _ in source }
                    // Invalidate the old score proof even if the publisher is not running.
                    // Replace the shared marker under the same lock, after changing authority.
                    defaults.removeObject(forKey: Self.widgetEvidenceKey)
                    autoExportConsent = UUID(); autoExportProgress.invalidateCompleted(); approvedSleepPeer = nil
                    approvedObservationGrant = nil; epoch = UUID(); pulling = nil
                    let new = dashboardSnapshotVersion
                    if let oldOrigin, withWidgetContext(new, { _, _ in true }) == true {
                        // The basic peer and its grant were never changed by this transition.
                        NotificationCenter.default.post(name: .init("Loxis.health.widgetSleepConsentRevoked"), object: self,
                            userInfo: ["previousVersion": old, "previousOrigin": oldOrigin, "version": new])
                    } else {
                        NotificationCenter.default.post(name: Self.widgetInvalidated, object: self)
                    }
                }
                forgetSleepPeer()
            }
            return true
        }
        if changedConsent { discardDashboardHydrationCache(); changed(); syncNow() }
        return changedConsent
    }
    public var dashboardAuthorization: UUID { locked { epoch } }
    public var dashboardContentRevision:UUID { locked { contentRevision } }
    var dashboardSnapshotVersion: HealthDashboardSnapshotVersion {
        locked { .init(authorization: epoch, content: contentRevision) }
    }

    // App-private evidence only. The UI persists its receipt outside the App Group;
    // no stable identity, score input, or consent token enters extension storage.
    private static let widgetEvidenceKey = "loxis.health.widgetScoreInputRevision.v2"
    func withWidgetContext<T>(_ version: HealthDashboardSnapshotVersion, establishScoreProof: Bool = false,
                              _ body: (String, String?) -> T) -> T? {
        locked {
            guard protectedDataAvailable, !erasing, version.authorization == epoch, version.content == contentRevision,
                  let peer = approvedPeer, live == nil || live?.uuidString == peer else { return nil }
            let sleep = approvedSleepPeer == peer
            let source = [peer, sleep ? "sleep" : "basic", approvedObservationGrant ?? "-"].joined(separator: "|")
            var proof = sleep ? defaults.string(forKey: Self.widgetEvidenceKey) : nil
            if sleep && establishScoreProof && proof == nil {
                proof = UUID().uuidString
                defaults.set(proof, forKey: Self.widgetEvidenceKey)
            }
            return body(source, proof)
        }
    }
    // Snapshot the live version and decide the fail-closed path under the same
    // state lock; a competing native commit must not clear a newer good draft.
    func restoreWidgetContext<T>(_ body: (HealthDashboardSnapshotVersion, String, String?) -> T,
                                 unavailable: () -> T) -> T {
        locked {
            let v = dashboardSnapshotVersion
            return withWidgetContext(v) { body(v, $0, $1) } ?? unavailable()
        }
    }
    // Only standalone daily steps and pulse are known not to feed either score.
    // Unknown/future kinds therefore invalidate by default.
    static func widgetMayChangeScore(_ kind: String) -> Bool { kind != "steps" && kind != "heartRate" }
    private func invalidateWidgetScoreInputs() {
        locked {
            guard defaults.object(forKey: Self.widgetEvidenceKey) != nil else { return }
            defaults.removeObject(forKey: Self.widgetEvidenceKey)
            NotificationCenter.default.post(name: .init("Loxis.health.widgetScoreInputsInvalidated"), object: self)
        }
    }

    func autoExportKey(for version: HealthDashboardSnapshotVersion) -> HealthAutoExportKey? {
        withCurrentDashboardSnapshot(version, requiresWatchSync: true) {
            .init(consent: autoExportConsent, content: version.content)
        }
    }

    // Rotate the auto-export consent generation on an explicit toggle, even
    // if enabling again uses the same peer and unchanged content.
    func autoExportPreferenceChanged() { locked { autoExportConsent = UUID(); autoExportProgress.invalidateCompleted() }; changed() }

    func beginAutoExport(_ version: HealthDashboardSnapshotVersion, forcePermissionCheck: Bool = false) -> HealthAutoExportKey? {
        locked {
            guard let key = autoExportKey(for: version), autoExportProgress.begin(key, version: version,
                forcePermissionCheck: forcePermissionCheck) else { return nil }
            return key
        }
    }

    func pendingAutoExportIDs(_ key: HealthAutoExportKey, version: HealthDashboardSnapshotVersion,
                              authorizedIDs: Set<String>) -> Set<String>? {
        locked {
            guard autoExportKey(for: version) == key else { return nil }
            return autoExportProgress.pending(key, version: version, authorizedIDs: authorizedIDs)
        }
    }

    func acknowledgeAutoExport(_ key: HealthAutoExportKey, version: HealthDashboardSnapshotVersion, ids: Set<String>) {
        locked {
            // A native save confirmed after a connection-epoch change still
            // belongs to the original consent/content, not a new owner or grant.
            guard approvedPeer != nil, !erasing, key.consent == autoExportConsent,
                  key.content == contentRevision else { return }
            autoExportProgress.acknowledge(key, version: version, ids: ids)
        }
    }

    func finishAutoExport(_ key: HealthAutoExportKey, version: HealthDashboardSnapshotVersion) {
        let stale = locked {
            let stillCurrent = autoExportKey(for: version) == key
            autoExportProgress.finish(key, version: version)
            return !stillCurrent && approvedPeer != nil
        }
        if stale { changed() }
    }

    func withCurrentDashboardSnapshot<T>(_ version: HealthDashboardSnapshotVersion,
                                         requiresWatchSync: Bool = false,
                                         requiresSleepFeatures: Bool = false, _ action: () -> T) -> T? {
        locked {
            guard protectedDataAvailable, !erasing, version.authorization == epoch, version.content == contentRevision,
                  !requiresWatchSync || approvedPeer != nil,
                  !requiresSleepFeatures || sleepFeaturesEnabled else { return nil }
            return action()
        }
    }

    func isCurrentDashboardSnapshot(_ version: HealthDashboardSnapshotVersion, requiresSleepFeatures: Bool = false) -> Bool {
        withCurrentDashboardSnapshot(version, requiresSleepFeatures: requiresSleepFeatures) { true } ?? false
    }

    /// Sleep Shortcut estimates have a stronger gate than ordinary local
    /// metrics: an explicitly approved Sleep Features peer, with no currently
    /// connected different peer. Keep the version check and receipt operation
    /// under the same dashboard lock.
    var hasSleepShortcutAuthority: Bool {
        locked {
            guard protectedDataAvailable, !erasing, let peer = approvedPeer, approvedSleepPeer == peer
            else { return false }
            return live == nil || live?.uuidString == peer
        }
    }
    private func withCurrentSleepShortcutSnapshot<T>(_ version: HealthDashboardSnapshotVersion, _ body: () -> T) -> T? {
        locked {
            guard hasSleepShortcutAuthority else { return nil }
            return withCurrentDashboardSnapshot(version, requiresWatchSync: true, requiresSleepFeatures: true, body)
        }
    }
    func isCurrentSleepShortcutSnapshot(_ version: HealthDashboardSnapshotVersion) -> Bool {
        withCurrentSleepShortcutSnapshot(version) { true } ?? false
    }
    func pendingSleepShortcutIntervals(_ intervals: [HealthShortcutsSleepInterval], version: HealthDashboardSnapshotVersion)
        -> Result<[HealthShortcutsSleepExportLedger.Pending], Error>? {
        withCurrentSleepShortcutSnapshot(version) {
            Result { try HealthShortcutsSleepExportLedger.pending(intervals, version: version, defaults: defaults) }
        }
    }
    func acknowledgeSleepShortcutInterval(_ receipt: String, version: HealthDashboardSnapshotVersion) -> Result<Bool, Error>? {
        locked {
            guard version.authorization == epoch else { return nil }
            // Apple has already logged this interval. A subsequent content-only
            // revision cannot invalidate that write; do not create a duplicate
            // on the next run. The signed receipt still requires its original
            // authorization and reset revision, checked inside this lock.
            let current = dashboardSnapshotVersion
            return withCurrentSleepShortcutSnapshot(current) {
                Result { try HealthShortcutsSleepExportLedger.acknowledge(receipt, version: current, defaults: defaults) }
            }
        }
    }
    func resetSleepShortcutReceipts(version: HealthDashboardSnapshotVersion) -> Result<Void, Error>? {
        withCurrentDashboardSnapshot(version) {
            Result { try HealthShortcutsSleepExportLedger.reset(defaults: defaults) }
        }
    }

    // Ordinary local exports need no live watch. Bind the selected records to
    // their originating dashboard snapshot; do not mix data/protection epochs.
    private enum ShortcutReceiptPreparationError: LocalizedError {
        case incompleteHeaders
        case receiptEraseFailed
        var errorDescription: String? {
            switch self {
            case .incompleteHeaders:
                return "Loxis could not read every local health record. Nothing was prepared or marked as synced."
            case .receiptEraseFailed:
                return "Local health records were removed, but Shortcuts receipt history could not be securely erased. Unlock your iPhone and retry deleting local health data."
            }
        }
    }

    // Inspect the completeness of the same header scan that produced the
    // inputs. Do not hydrate any sleep epochs, ECG, BIA or raw waveforms.
    // The disk queue is entered before the dashboard lock (never vice versa).
    private func withCompleteShortcutHealthRows<T>(version: HealthDashboardSnapshotVersion,
                                                  _ body: ([HealthRecord]) throws -> T) -> Result<T, Error>? {
        do {
            let access = try dataAccessToken()
            return try disk.sync {
                try checkDataAccess(access)
                let rows = try inbox.summaries()
                let complete = inbox.unreadableHeaderCount == 0
                try checkDataAccess(access)
                return withCurrentDashboardSnapshot(version) {
                    Result {
                        try Task.checkCancellation()
                        guard complete else { throw ShortcutReceiptPreparationError.incompleteHeaders }
                        return try body(rows)
                    }
                }
            }
        } catch { return .failure(error) }
    }

    func pendingShortcutHealthSamples(version: HealthDashboardSnapshotVersion,
                                      now: Date = Date(), calendar: Calendar = .current)
        -> Result<[HealthShortcutPendingSample], Error>? {
        withCompleteShortcutHealthRows(version: version) { records in
            let eligible = records.filter {
                !$0.isSleepFeature && !$0.isProtectedSleepMetadata && HealthLocalImportPolicy.isNative($0.source)
            }
            return try HealthShortcutReceipts.pending(from: eligible, version: version, now: now,
                                                     calendar: calendar, defaults: defaults)
        }
    }

    func claimShortcutHealthSample(_ receipt: String, version: HealthDashboardSnapshotVersion,
                                   now: Date = Date()) -> Result<Bool, Error>? {
        withCompleteShortcutHealthRows(version: version) { _ in
            try HealthShortcutReceipts.claim(receipt, version: version, now: now, defaults: defaults)
        }
    }

    func acknowledgeShortcutHealthSample(_ receipt: String, version: HealthDashboardSnapshotVersion,
                                         now: Date = Date()) -> Result<Bool, Error>? {
        locked {
            guard version.authorization == epoch else { return nil }
            // Health may have written this one sample during a newer content
            // revision. The ledger still verifies the held receipt, auth and
            // reset generation. Do not acknowledge any sibling metric.
            let current = dashboardSnapshotVersion
            return withCurrentDashboardSnapshot(current) {
                Result { try HealthShortcutReceipts.acknowledge(receipt, version: current, now: now, defaults: defaults) }
            }
        }
    }

    func heldShortcutHealthSamples(version: HealthDashboardSnapshotVersion)
        -> Result<[HealthShortcutHeldSample], Error>? {
        withCurrentDashboardSnapshot(version) {
            Result { try HealthShortcutReceipts.held(defaults: defaults) }
        }
    }

    func resolveHeldShortcutHealthSample(_ id: UUID, metric: HealthShortcutMetric, wasLogged: Bool,
                                         version: HealthDashboardSnapshotVersion) -> Result<Void, Error>? {
        withCurrentDashboardSnapshot(version) {
            Result { try HealthShortcutReceipts.resolveHeld(id, metric: metric, wasLogged: wasLogged, defaults: defaults) }
        }
    }

    func needsLegacyShortcutDecision(version: HealthDashboardSnapshotVersion) -> Bool? {
        withCurrentDashboardSnapshot(version) { HealthShortcutReceipts.needsLegacyDecision(defaults: defaults) }
    }

    func continueFromLegacyShortcutCursor(version: HealthDashboardSnapshotVersion) -> Result<Void, Error>? {
        withCompleteShortcutHealthRows(version: version) { _ in
            try HealthShortcutReceipts.continueFromLegacy(defaults: defaults)
        }
    }

    func prepareShortcutsDelta(from records: [HealthRecord], now: Date = Date(), calendar: Calendar = .current)
        -> HealthShortcutsSyncLedger.PreparedDelta {
        HealthShortcutsSyncLedger.prepareDelta(from: records, now: now, calendar: calendar, defaults: defaults)
    }

    // The final live/protection/content check and ledger CAS/commit share the
    // dashboard lock. Once this returns true, a later publish belongs to a
    // subsequent delta; never reject an already committed result as stale.
    func commitShortcutsDelta(_ prepared: HealthShortcutsSyncLedger.PreparedDelta,
                              version: HealthDashboardSnapshotVersion, markAsSynced: Bool) -> Bool {
        withCurrentDashboardSnapshot(version) {
            HealthShortcutsSyncLedger.commit(prepared, markAsSynced: markAsSynced, defaults: defaults)
        } ?? false
    }

    public func dashboardSnapshot(now: Date = Date(), allowMarkerlessRecovery: Bool? = nil) throws -> (summaries:[HealthRecord], analyticsRecords:[HealthRecord], contentRevision:UUID, profile:HealthUserProfile?, scoreEligibleIDs:Set<String>) {
        let snapshot = try dashboardSnapshotWithDiagnostics(now: now, allowMarkerlessRecovery: allowMarkerlessRecovery)
        return (snapshot.summaries, snapshot.analyticsRecords, snapshot.contentRevision, snapshot.profile, snapshot.scoreEligibleIDs)
    }

    struct ProvenanceDiagnostics: Equatable, Sendable {
        let unreadableHeaderCount: Int
        let authorizedPeerPresent: Bool
        var boundedObservationIDs: Set<String> = []
    }

    func discardDashboardHydrationCache() {
        disk.async { [weak self] in self?.inbox.discardHydratedEpochs() }
    }

    func dashboardSnapshotWithDiagnostics(now: Date = Date(), allowMarkerlessRecovery: Bool? = nil, trendMonth: Bool = false, trendWeekTemperature: Bool = false, reuseHydratedEpochs: Bool = false) throws -> (summaries:[HealthRecord], analyticsRecords:[HealthRecord], contentRevision:UUID, profile:HealthUserProfile?, scoreEligibleIDs:Set<String>, hydration:[Int64: SleepV2Hydration], version:HealthDashboardSnapshotVersion, presentationRevision:UUID, unreadableHeaderCount:Int, provenance:ProvenanceDiagnostics) {
        // Capture authorization before queueing; capture the coherent content version
        // only when the disk read starts, after earlier committed receipts.
        let access = try dataAccessToken()
        let requestedAuthorization = dashboardAuthorization
        let recovery = allowMarkerlessRecovery ?? self.allowMarkerlessRecovery
        let nowMs = Int64(now.timeIntervalSince1970 * 1000)
        return try disk.sync {
            try checkDataAccess(access)
            let (version, presentation) = locked { (dashboardSnapshotVersion, presentationRevision) }
            let revision = version.authorization
            guard revision == requestedAuthorization else { throw CancellationError() }
            try Task.checkCancellation()
            let rows = try inbox.summaries()
            try Task.checkCancellation()
            let unreadableHeaders = inbox.unreadableHeaderCount
            func permitted() -> Bool { locked { protectedDataAvailable && access == protectionGeneration && revision == epoch && sleepFeaturesEnabled } }
            let (peer, grant) = locked { (revision == epoch && approvedPeer == approvedSleepPeer ? approvedSleepPeer : nil,
                                           revision == epoch ? approvedObservationGrant : nil) }
            let observationIDs: Set<String>
            if let peer, let grant, permitted(), unreadableHeaders == 0, persistedObservationGrant(peer) == grant {
                observationIDs = inbox.observationGrantIDs(rows: rows, peer: peer, grant: grant)
            } else { observationIDs = [] }
            let authorized = peer != nil && permitted()
            let capturedIDs: Set<String> = peer.flatMap { pin in
                authorized && unreadableHeaders == 0 ? inbox.scoreEligibleIDs(rows: rows, peer: pin) : nil
            } ?? []
            let extendedHistory = trendMonth || trendWeekTemperature
            let monthBounds = extendedHistory ? HealthTrendSeries.monthHistoryBounds(now: now, calendar: .current,
                weekTemperature: trendWeekTemperature) : nil
            let localRows = rows.filter { row in
                guard HealthLocalImportPolicy.isNative(row.source) else { return false }
                guard extendedHistory else { return true }
                if trendWeekTemperature && row.kind == "activityDayV1" { return false }
                guard let monthBounds else { return false }
                return HealthTrendSeries.monthNeeds(row, bounds: monthBounds)
            }
            if !authorized || !reuseHydratedEpochs || unreadableHeaders != 0 {
                inbox.discardHydratedEpochs()
            }
            let hydrated = permitted() ? try inbox.dashboardHydration(localRows, nowMs: recovery ? nowMs : nil,
                observationGrantIDs: observationIDs, scoreEligibleIDs: capturedIDs,
                stillAllowed: { permitted() && !Task.isCancelled },
                cacheAuthorization: authorized && reuseHydratedEpochs && unreadableHeaders == 0 ? revision : nil) :
                HealthInbox.DashboardHydration(records: [], hydration: [:])
            try Task.checkCancellation()
            // Read only the existing explicitly saved local profile, in the
            // same disk snapshot. A corrupt/missing profile makes Energy unavailable.
            let profile: HealthUserProfile?
            if permitted(), let bytes = try? Data(contentsOf: profileURL),
               let parsed = try? JSONDecoder().decode(HealthUserProfile.self, from: bytes), parsed.valid {
                profile = parsed
            } else { profile = nil }
            let scoreIDs = capturedIDs.union(hydrated.observationProofIDs)
            return try locked {
                try checkDataAccess(access)
                let stillAuthorized = authorized && revision == epoch
                let visibleRows = HealthLocalImportPolicy.visibleWorkouts(in: rows.filter(cloudRowVisible))
                let allowedRows = stillAuthorized ? visibleRows : visibleRows.filter { !$0.isSleepFeature }
                return (allowedRows, (stillAuthorized ? hydrated.records : allowedRows).filter { HealthLocalImportPolicy.isNative($0.source) },
                        version.content, stillAuthorized ? profile : nil, stillAuthorized ? scoreIDs : [],
                        stillAuthorized ? hydrated.hydration : [:], version, presentation, unreadableHeaders,
                        .init(unreadableHeaderCount: unreadableHeaders, authorizedPeerPresent: stillAuthorized,
                              boundedObservationIDs: stillAuthorized ? observationIDs : []))
            }
        }
    }
    private static let settingsKey = "loxis_health_settings_proposal_v1"
    public func loadSavedSettingsProposal() -> HealthSettingsProposal {
        guard let bytes = defaults.data(forKey: Self.settingsKey),
              let proposal = try? JSONDecoder().decode(HealthSettingsProposal.self, from: bytes) else { return HealthSettingsProposal() }
        return proposal
    }
    public func saveSettingsProposal(_ proposal: HealthSettingsProposal) {
        if let bytes = try? JSONEncoder().encode(proposal) { defaults.set(bytes, forKey: Self.settingsKey) }
    }
    public var retentionDays: Int {
        get {
            guard defaults.object(forKey: Self.retentionKey) != nil else { return 30 }
            let stored = defaults.integer(forKey: Self.retentionKey)
            return Self.retentionOptions.contains(stored) ? stored : 30
        }
        set {
            let valid = Self.retentionOptions.contains(newValue) ? newValue : 30
            defaults.set(valid, forKey: Self.retentionKey)
        }
    }
    @discardableResult
    public func pruneExpired(now: Date = Date()) -> Int {
        let days = retentionDays
        return disk.sync { pruneOnDisk(retentionDays: days, now: now) }
    }

    private func pruneOnDisk(retentionDays: Int, now: Date, googleOnly: Bool = false) -> Int {
        guard let access = try? dataAccessToken() else { return 0 }
        var invalidated = false
        defer { if invalidated { changed(immediate: true) } }
        return (try? inbox.pruneExpired(retentionDays: retentionDays, now: now, googleOnly: googleOnly,
            beforeRemoval: {
                self.locked { self.contentRevision = UUID(); self.presentationRevision = UUID(); if !googleOnly { self.invalidateWidgetScoreInputs() } }
                invalidated = true
            }, publish: { body in
                try gate { try checkDataAccess(access); try body() }
            })) ?? 0
    }

    public func deleteRecord(id: String) throws {
        guard HealthWire.uuid(id) else { throw HealthWire.Error.invalid }
        defer { changed() }
        try disk.sync {
            if let row = try inbox.record(id), !locked({ cloudRowVisible(row) }) { throw HealthWire.Error.disabled }
            locked { contentRevision = UUID(); presentationRevision = UUID(); invalidateWidgetScoreInputs() }
            try inbox.delete(id: id)
        }
        NotificationCenter.default.post(name: Self.widgetInvalidated, object: self)
    }
    public func summaries()throws->[HealthRecord] {
        let access = try dataAccessToken()
        let revision = dashboardAuthorization
        return try disk.sync {
            try checkDataAccess(access)
            let rows = try inbox.summaries()
            return try locked {
                try checkDataAccess(access)
                let visibleRows = HealthLocalImportPolicy.visibleWorkouts(in: rows.filter(cloudRowVisible))
                return revision == epoch && sleepFeaturesEnabled ? visibleRows : visibleRows.filter { !$0.isProtectedSleepMetadata }
            }
        }
    }
    public func record(id:String)throws->HealthRecord? {
        let access = try dataAccessToken()
        let revision = dashboardAuthorization
        return try disk.sync {
            try checkDataAccess(access)
            let row = try inbox.record(id)
            return try locked {
                try checkDataAccess(access)
                guard let row, cloudRowVisible(row) else { return nil }
                if row.isProtectedSleepMetadata && (revision != epoch || !sleepFeaturesEnabled) { return nil }
                return row.isSleepFeature && (revision != epoch || !sleepFeaturesEnabled) ? row.withoutPayload : row
            }
        }
    }
    public func records()throws->[HealthRecord] {
        let access = try dataAccessToken()
        let revision = dashboardAuthorization
        return try disk.sync {
            try checkDataAccess(access)
            let rows = try inbox.records()
            return try locked {
                try checkDataAccess(access)
                let permitted = revision == epoch && sleepFeaturesEnabled
                return HealthLocalImportPolicy.visibleWorkouts(in: rows.filter { cloudRowVisible($0) && (!$0.isProtectedSleepMetadata || permitted) }).map { $0.isSleepFeature ? $0.withoutPayload : $0 }
            }
        }
    }
    private var profileURL: URL { consentDirectory.appendingPathComponent("body-profile.json") }

    public func localProfile() throws -> HealthUserProfile? {
        let access = try dataAccessToken()
        return try disk.sync {
            try checkDataAccess(access)
            guard FileManager.default.fileExists(atPath: profileURL.path) else { return nil }
            let p = try JSONDecoder().decode(HealthUserProfile.self, from: Data(contentsOf:profileURL))
            guard p.valid else { throw HealthWire.Error.invalid }
            try checkDataAccess(access)
            return p
        }
    }
    public func saveProfile(_ profile: HealthUserProfile) throws {
        guard profile.valid, ["male","female"].contains(profile.sex) else { throw HealthWire.Error.invalid }
        try disk.sync {
            try FileManager.default.createDirectory(at:consentDirectory, withIntermediateDirectories:true)
            let data = try HealthWire.encode(profile)
            locked { contentRevision = UUID(); presentationRevision = UUID(); invalidateWidgetScoreInputs() }
            #if os(iOS)
            var directory = consentDirectory
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try directory.setResourceValues(flags)
            try data.write(to: profileURL, options:[.atomic,.completeFileProtection])
            #else
            try data.write(to: profileURL, options:.atomic)
            #endif
        }
        changed()
    }
    public func erase()throws {
        let access = try dataAccessToken()
        try gate {
            try checkDataAccess(access)
            locked {
                erasing = true; googleImportGeneration = UUID(); protectionGeneration = UUID()
                appleGeneration &+= 1; fileGeneration &+= 1; appleConfig = AppleImportConfiguration()
            }
            NotificationCenter.default.post(name: Self.widgetInvalidated, object: self)
            _ = setEnabled(false)
        }
        defer {
            gate { locked { erasing = false } }
            changed()
        }
        defaults.removeObject(forKey: Self.settingsKey)
        WatchCapabilitiesStore.clear(defaults: defaults)
        try HealthShortcutsSleepExportLedger.reset(defaults: defaults)
        try disk.sync {
            if FileManager.default.fileExists(atPath: profileURL.path) { try FileManager.default.removeItem(at: profileURL) }
            defer { locked { contentRevision = UUID(); presentationRevision = UUID() } }
            if FileManager.default.fileExists(atPath: appleConfigurationURL.path) { try FileManager.default.removeItem(at: appleConfigurationURL) }
            if FileManager.default.fileExists(atPath: appleAnchorDirectory.path) { try FileManager.default.removeItem(at: appleAnchorDirectory) }
            try inbox.erase()
        }
        // Remove both generations of metric receipts only AFTER all source
        // records have gone. A failed/partial erase must not silently replay
        // retained records from an empty ledger. The erasing gate is still held.
        guard HealthShortcutsSyncLedger.reset(defaults: defaults) else {
            throw ShortcutReceiptPreparationError.receiptEraseFailed
        }
    }
    func connected(_ id:UUID?,sender:((Data,UUID,@escaping(Bool)->Void)->Void)?=nil){
        gate {
            locked {
                if let id, let approvedPeer, id.uuidString != approvedPeer {
                    invalidateWidgetScoreInputs()
                    NotificationCenter.default.post(name: Self.widgetInvalidated, object: self)
                }
                live=id;send=sender;epoch=UUID();pulling=nil
            }
        }
        discardDashboardHydrationCache()
        changed()
        if id != nil && canSync { syncNow() }
    }
    func authorizationToken(_ peer:UUID)->UUID? {locked {allowed(peer) ? epoch:nil}}
    func allowed(_ peer:UUID)->Bool {locked {protectedDataAvailable && !erasing && live==peer && approvedPeer==peer.uuidString}}

    private struct CapabilityReplay {
        var request: UUID
        var attempts: Int
        var lastAttempt: TimeInterval
    }
    private var capabilitySelectedPeer: UUID?
    private var capabilityReplay: CapabilityReplay?
    private var capabilityReportAt: TimeInterval?
    private static let capabilityRefreshInterval: TimeInterval = 24 * 3600
    private static let capabilityReplayRetry: TimeInterval = 60

    /// Only the selected, consented peer can be contacted via its protected
    /// ATT mailbox. One nonce, at most two attempts, stable across reconnects.
    func capabilityReplayRequest(peer: UUID, authorization: UUID,
                                 now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Data? {
        locked {
            guard authorization == epoch, allowed(peer) else { return nil }
            if capabilitySelectedPeer != peer {
                capabilitySelectedPeer = peer
                capabilityReplay = nil
                capabilityReportAt = nil
            }
            if let reported = capabilityReportAt, now - reported < Self.capabilityRefreshInterval { return nil }
            if let replay = capabilityReplay, now - replay.lastAttempt >= Self.capabilityRefreshInterval {
                capabilityReplay = nil
            }
            var replay = capabilityReplay ?? .init(request: UUID(), attempts: 0, lastAttempt: 0)
            guard replay.attempts < 2,
                  replay.attempts == 0 || now - replay.lastAttempt >= Self.capabilityReplayRetry else { return nil }
            replay.attempts += 1
            replay.lastAttempt = now
            capabilityReplay = replay
            var bytes = replay.request.uuid
            return Data([0x08]) + withUnsafeBytes(of: &bytes) { Data($0) }
        }
    }

    func capabilityReplayUnsupported(peer: UUID, authorization: UUID) {
        locked {
            guard authorization == epoch, allowed(peer), capabilitySelectedPeer == peer else { return }
            capabilityReplay?.attempts = 2
        }
    }

    enum Delivery: Equatable {
        case saved(String), rejected, unavailable
    }

    enum BatchDelivery: Equatable {
        case savedSingle(String), savedBatch, rejected(recordCount: Int), unavailable
    }

    func persist(_ data: Data, from peer: UUID, completion: @escaping (String?) -> Void) {
        receive(data, from: peer) { result in
            if case let .saved(id) = result { completion(id) } else { completion(nil) }
        }
    }

    func receive(_ data: Data, from peer: UUID, expectedAuthorization:UUID? = nil, negotiatedSleep:Bool = false, negotiatedObservation:Bool = false, negotiatedTemperature:Bool = false, negotiatedEnergyContext:Bool = false, negotiatedWakeEvidence:Bool = false, completion: @escaping (Delivery) -> Void) {
        receiveBatch(data, from: peer, expectedAuthorization: expectedAuthorization, negotiatedSleep: negotiatedSleep, negotiatedObservation: negotiatedObservation, negotiatedTemperature: negotiatedTemperature, negotiatedEnergyContext: negotiatedEnergyContext, negotiatedWakeEvidence: negotiatedWakeEvidence, allowBatch: false) { result in
            switch result {
            case .savedSingle(let id): completion(.saved(id))
            case .savedBatch, .rejected: completion(.rejected)
            case .unavailable: completion(.unavailable)
            }
        }
    }

    func receiveBatch(_ data: Data, from peer: UUID, expectedAuthorization:UUID? = nil, negotiatedSleep:Bool = false, negotiatedObservation:Bool = false, negotiatedTemperature:Bool = false, negotiatedEnergyContext:Bool = false, negotiatedWakeEvidence:Bool = false, allowBatch: Bool = true, completion: @escaping (BatchDelivery) -> Void) {
        guard let gen = authorizationToken(peer), expectedAuthorization == nil || gen == expectedAuthorization else { completion(.unavailable); return }
        // No decoded payload or file operation is performed under the state lock.
        disk.async(execute: DispatchWorkItem {
            var observationGrant: String?
            func current(_ row: HealthRecord? = nil) -> Bool {
                self.locked {
                    self.epoch == gen && self.allowed(peer) &&
                    (row?.kind != "ppg" || self.rawExportEnabled) &&
                    (row?.isSleepFeature != true || (negotiatedSleep && self.sleepFeaturesEnabled &&
                        (row?.isNightTemperature == true || !negotiatedObservation || (observationGrant != nil && self.approvedObservationGrant == observationGrant)))) &&
                    (row?.isNativeSleepBoundary != true || observationGrant == nil ||
                        (negotiatedSleep && negotiatedObservation && self.sleepFeaturesEnabled &&
                         self.approvedSleepPeer == peer.uuidString && self.approvedObservationGrant == observationGrant)) &&
                    (row?.isSleepObservation != true || negotiatedObservation) &&
                    (row?.isObservedRecordingEnd != true || (negotiatedWakeEvidence && negotiatedObservation &&
                        observationGrant != nil && self.approvedSleepPeer == peer.uuidString &&
                        self.approvedObservationGrant == observationGrant)) &&
                    (row?.isNightTemperature != true || negotiatedTemperature) &&
                    (row?.isEnergyContext != true || negotiatedEnergyContext)
                }
            }
            guard current(), self.persistedPin() == peer.uuidString else { completion(.unavailable); return }
            guard let rows = try? HealthWire.decodeRecords(data), !rows.isEmpty,
                  allowBatch || rows.count == 1 else { completion(.rejected(recordCount: 0)); return }
            guard current() else { completion(.unavailable); return }
            // No receipt for an unsolicited V2 record. A streaming peer may skip
            // it (without deleting it) or fall back to single-record mode for a batch.
            if rows.contains(where: { ($0.isSleepFeature && (!negotiatedSleep || !self.sleepFeaturesEnabled)) ||
                ($0.isSleepObservation && !negotiatedObservation) || ($0.isNightTemperature && !negotiatedTemperature) ||
                ($0.isObservedRecordingEnd && (!negotiatedWakeEvidence || !negotiatedObservation)) ||
                ($0.isEnergyContext && !negotiatedEnergyContext) }) {
                completion(.rejected(recordCount: rows.count)); return
            }
            do {
                if negotiatedSleep, negotiatedObservation, rows.contains(where: { $0.isSleepFeature && !$0.isNightTemperature }) {
                    observationGrant = try self.ensureObservationGrant(peer: peer, authorization: gen)
                } else if negotiatedSleep, negotiatedObservation, rows.contains(where: { $0.isNativeSleepBoundary }),
                          let existing = self.persistedObservationGrant(peer.uuidString),
                          self.locked({ self.epoch == gen && self.sleepFeaturesEnabled &&
                              self.approvedSleepPeer == peer.uuidString && self.approvedObservationGrant == existing }) {
                    // Passive events alone never create or restore a sleep grant.
                    observationGrant = existing
                }
                guard rows.allSatisfy({ current($0) }) else { completion(.unavailable); return }
                // Historical rows are not peer-bound merely because an old UUID
                // reappears. Only a newly accepted capability occurrence can bind.
                let freshCapabilityRows = try rows.filter { row in
                    guard row.kind == "watchCapabilitiesV1" else { return false }
                    return try self.inbox.record(row.id) == nil
                }
                let deferDir = self.isSyncing && rows.allSatisfy { $0.kind == "sleepEpoch" }
                var invalidated = false
                defer {
                    if invalidated {
                        let hasNonEpoch = rows.contains { $0.kind != "sleepEpoch" }
                        if hasNonEpoch || !self.isSyncing { self.changed(immediate: hasNonEpoch) }
                    }
                }
                var widgetRows = [HealthRecord]()
                var widgetScoreInputsChanged = false
                let committedNativeRows = try self.inbox.commitBatch(rows, deferDirSync: deferDir, localScorePeer: peer.uuidString, localObservationGrant: observationGrant) { row, publish in
                    try self.gate {
                        guard current(row) else { throw HealthWire.Error.disabled }
                        if !invalidated {
                            // Native commitBatch cannot replace a differing existing row.
                            self.locked { self.contentRevision = UUID() }
                            invalidated = true
                        }
                        if !widgetScoreInputsChanged && Self.widgetMayChangeScore(row.kind) {
                            self.invalidateWidgetScoreInputs()
                            widgetScoreInputsChanged = true
                        }
                        try publish()
                        if ["heartRate","steps"].contains(row.kind) { widgetRows.append(row.withoutPayload) }
                    }
                }
                if committedNativeRows { self.gate { if current() { NotificationCenter.default.post(name: Self.widgetCommitted, object:self, userInfo:["records":widgetRows,"version":self.dashboardSnapshotVersion]) } } }
                // Reconcile local cloud metadata only; never block a watch ACK
                // because a cloud alias update failed.
                if let namespace = self.locked({ self.activeGoogleNamespace }) {
                    try? self.inbox.reconcileGoogleWorkoutLinks(rows, accountNamespace: namespace) { body in
                        try self.gate {
                            guard current(), self.locked({ self.activeGoogleNamespace == namespace })
                            else { throw HealthWire.Error.disabled }
                            try body()
                            self.locked { self.contentRevision = UUID(); self.presentationRevision = UUID() }
                            invalidated = true
                        }
                    }
                }
                let acceptedCapabilities = try freshCapabilityRows.filter { try self.inbox.record($0.id) != nil }
                if let caps = WatchCapabilitiesStore.latestReported(from: acceptedCapabilities) {
                    self.gate {
                        guard current(), self.persistedPin() == peer.uuidString else { return }
                        WatchCapabilitiesStore.save(caps, peerID: peer.uuidString, defaults: self.defaults)
                        self.locked {
                            self.capabilitySelectedPeer = peer
                            self.capabilityReplay = nil
                            self.capabilityReportAt = ProcessInfo.processInfo.systemUptime
                        }
                    }
                }
                guard rows.allSatisfy({ current($0) }) else { completion(.unavailable); return }
                completion(rows.count == 1 ? .savedSingle(rows[0].id) : .savedBatch)
            } catch HealthWire.Error.invalid { completion(.rejected(recordCount: rows.count)) }
            catch { completion(.unavailable) }
        })
    }
    public func requestMeasurement(_ kind:String,expectedPeerId:String,completion:@escaping(Bool)->Void){
        if let caps = WatchCapabilitiesStore.load(forPeerID: expectedPeerId, defaults: defaults),
           !caps.supportsMeasure(kind) {
            completion(false)
            return
        }
        submit(try? HealthWire.remote(kind,nil),expectedPeerId,completion)
    }
    public func sendProfile(_ p:HealthUserProfile,expectedPeerId:String,completion:@escaping(Bool)->Void){
        submit(try? HealthWire.remote(nil,p),expectedPeerId,completion)
    }
    public func proposeSettings(_ settings: HealthSettingsProposal, expectedPeerId: String, completion: @escaping (Bool) -> Void) {
        struct Request: Encodable {
            let v = 1
            let type = "settings"
            let requestId = UUID().uuidString.lowercased()
            let settings: HealthSettingsProposal
        }
        submit(try? HealthWire.encode(Request(settings: settings)), expectedPeerId, completion)
    }
    private func submit(_ data:Data?,_ expected:String,_ done:@escaping(Bool)->Void){
        report(nil)
        let (fn,authorization)=locked {(live?.uuidString==expected && live.map(allowed)==true ? send:nil,epoch)}
        guard let data,let fn else {done(false);return};fn(data,authorization,done)
    }
}

// Import consent/positions never live in the widget/app-group container.
enum AppleImportRoute:String, Codable, Sendable { case direct, shortcut }
private struct AppleImportOwnership: Codable {
    var route: AppleImportRoute
    var cutoffs: [String:Int64]
    // Remember admitted frontiers even after direct deletion, local removal, or expiry. A channel
    // switch must not resurrect a deleted direct UUID through an anonymous Shortcut row.
    var latest: [String:Int64]?
}
private struct AppleImportConfiguration: Codable {
    // Optional to decode existing consent. Keys are local hashed bundle IDs, not user-facing names.
    var ownership: [String:AppleImportOwnership]?
    var enabled = false
    var sources: Set<String> = []
    var owner = UUID()
    var since = Date().addingTimeInterval(-30 * 86400)
    var allowedHashes: Set<String> { Set(sources.map(AppleHealthImportSchema.sourceID)) }
}
extension HealthPhoneSync {
    private var appleConfigurationURL: URL { consentDirectory.appendingPathComponent("apple-import-policy-v1.json") }
    private var appleAnchorDirectory: URL { consentDirectory.appendingPathComponent("apple-import-anchors-v1",isDirectory:true) }
    private func readAppleConfiguration() -> AppleImportConfiguration {
        guard let data = try? Data(contentsOf:appleConfigurationURL), data.count <= 262_144,
              let config = try? JSONDecoder().decode(AppleImportConfiguration.self,from:data),
              (config.ownership?.count ?? 0) <= 256,
              config.sources.count <= 32, config.sources.allSatisfy(AppleHealthImportSchema.allowedBundle)
        else { return .init() }
        return config
    }
    var appleImportEnabled: Bool { locked { protectedDataAvailable && !erasing && appleConfig.enabled } }
    var appleImportSources: Set<String> { locked { protectedDataAvailable && !erasing ? appleConfig.sources : [] } }
    func appleImportStart(generation:UInt64) throws -> Date {
        try gate { try requireExternal(generation,"appleHealthImport"); return appleConfig.since }
    }
    private func writeApplePrivate(_ data:Data,to url:URL) throws {
        let dir = url.deletingLastPathComponent()
        #if os(iOS)
        try FileManager.default.createDirectory(at:dir,withIntermediateDirectories:true,attributes:[.protectionKey:FileProtectionType.complete])
        var directory = dir, values = URLResourceValues()
        values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        try data.write(to:url,options:[.atomic,.completeFileProtection])
        #else
        try FileManager.default.createDirectory(at:dir,withIntermediateDirectories:true,attributes:[.posixPermissions:0o700])
        try data.write(to:url,options:.atomic)
        #endif
    }
    func configureAppleImport(enabled: Bool? = nil, sources: Set<String>? = nil) throws {
        if let sources { guard sources.count <= 32, sources.allSatisfy(AppleHealthImportSchema.allowedBundle) else { throw HealthWire.Error.invalid } }
        let didChange = try gate { () throws -> Bool in
            _ = try dataAccessToken()
            var replacement = locked { appleConfig }
            if let enabled { replacement.enabled = enabled }
            if let sources { replacement.sources = sources }
            guard locked({ appleConfig.enabled != replacement.enabled || appleConfig.sources != replacement.sources }) else { return false }
            // Do not reset the start or a surviving source's cursor when the allowlist changes.
            if !FileManager.default.fileExists(atPath:appleConfigurationURL.path) {
                replacement.since = Date().addingTimeInterval(-Double(min(365,max(1,retentionDays == 0 ? 30 : retentionDays)))*86400)
            }
            try writeApplePrivate(JSONEncoder().encode(replacement),to:appleConfigurationURL)
            locked { appleGeneration &+= 1; appleConfig = replacement; contentRevision = UUID(); presentationRevision = UUID() }
            return true
        }
        if didChange { appleVisibilityChanged() }
    }
    // Main is notified only after releasing gate/disk. A revoked source disappears synchronously.
    private func appleVisibilityChanged() {
        let post = { NotificationCenter.default.post(name:Self.appleImportVisibilityDidChange,object:self) }
        if Thread.isMainThread { post() } else { DispatchQueue.main.sync(execute:post) }
        NotificationCenter.default.post(name:Self.widgetInvalidated,object:self)
        changed()
    }
    func appleImportRoute(for bundle:String) -> AppleImportRoute? {
        locked {
            guard protectedDataAvailable, !erasing, appleConfig.enabled, appleConfig.sources.contains(bundle) else { return nil }
            return appleConfig.ownership?[AppleHealthImportSchema.sourceID(bundle)]?.route
        }
    }
    func appleImportCutoffs(for bundle:String) -> [String:Int64] {
        locked {
            guard protectedDataAvailable, !erasing, appleConfig.enabled, appleConfig.sources.contains(bundle) else { return [:] }
            return appleConfig.ownership?[AppleHealthImportSchema.sourceID(bundle)]?.cutoffs ?? [:]
        }
    }
    // Called on disk, inside the commit gate. Preserve already-imported rows and all distinct HealthKit UUIDs.
    // A switch has a separate cutoff for each metric: newer HR must not mask older unseen sleep or workouts.
    private func bindAppleRoutes(_ ids:Set<String>, to route:AppleImportRoute, switching:Bool) throws -> Bool {
        var replacement = locked { appleConfig }, owners = replacement.ownership ?? [:]
        let changedIDs = ids.filter { id in owners[id] == nil || (switching && owners[id]?.route != route) }
        guard !changedIDs.isEmpty else { return false }
        guard Set(owners.keys).union(changedIDs).count <= 256 else { throw HealthWire.Error.full }
        let existing = try inbox.summaries()
        for id in changedIDs {
            var limits = owners[id]?.cutoffs ?? [:]
            for (kind,stamp) in owners[id]?.latest ?? [:] { limits[kind] = max(limits[kind] ?? -1,stamp) }
            for row in existing where row.source == "appleHealthImport" && row.importSourceID == id {
                limits[row.kind] = max(limits[row.kind] ?? -1,row.startMs)
            }
            owners[id] = .init(route:route,cutoffs:limits,latest:limits)
        }
        replacement.ownership = owners
        try writeApplePrivate(JSONEncoder().encode(replacement),to:appleConfigurationURL)
        locked { appleConfig = replacement }
        return true
    }
    private func checkpointAppleFrontiers(_ rows:[HealthRecord], generation:UInt64) throws {
        guard !rows.isEmpty else { return }
        // disk queue, after commit; CAS/generation failures still stop cursor advancement.
        try gate {
            try requireExternal(generation,"appleHealthImport")
            var replacement = locked { appleConfig }, owners = replacement.ownership ?? [:], dirty = false
            for row in rows.sorted(by:{ $0.startMs > $1.startMs }) {
                guard let id = row.importSourceID, var owner = owners[id],
                      row.startMs > (owner.latest?[row.kind] ?? -1),
                      try inbox.record(row.id,headerOnly:true) != nil else { continue }
                var latest = owner.latest ?? [:]
                latest[row.kind] = row.startMs; owner.latest = latest; owners[id] = owner; dirty = true
            }
            if dirty {
                replacement.ownership = owners
                try writeApplePrivate(JSONEncoder().encode(replacement),to:appleConfigurationURL)
                locked { appleConfig = replacement }
            }
        }
    }
    func setAppleImportRoute(_ route:AppleImportRoute, for bundle:String) throws {
        let generation = try externalImportGeneration(source:"appleHealthImport")
        let didChange = try disk.sync {
            try gate { () throws -> Bool in
                try requireExternal(generation,"appleHealthImport")
                guard appleImportSources.contains(bundle) else { throw HealthWire.Error.disabled }
                guard try bindAppleRoutes([AppleHealthImportSchema.sourceID(bundle)],to:route,switching:true) else { return false }
                locked { appleGeneration &+= 1; contentRevision = UUID(); presentationRevision = UUID() }
                return true
            }
        }
        if didChange { appleVisibilityChanged() }
    }
    func externalImportGeneration(source: String) throws -> UInt64 {
        try locked {
            _ = try dataAccessToken()
            switch source {
            case "fileImport": return fileGeneration
            case "appleHealthImport" where appleConfig.enabled: return appleGeneration
            default: throw HealthWire.Error.disabled
            }
        }
    }
    private func requireExternal(_ generation: UInt64, _ source:String) throws {
        guard try externalImportGeneration(source:source) == generation else { throw HealthWire.Error.disabled }
    }
    @discardableResult func commitExternalImport(_ records:[HealthRecord], generation:UInt64, source:String, appleRoute:AppleImportRoute = .shortcut) throws -> Int {
        guard records.count <= 128 else { throw HealthWire.Error.full }
        try requireExternal(generation,source)
        for row in records {
            guard row.source == source, locked({ cloudRowVisible(row) }) else { throw HealthWire.Error.disabled }
            try row.validate()
        }
        var inserted = 0
        defer {
            if inserted > 0 {
                changed()
                NotificationCenter.default.post(name: Self.widgetCommitted,object:self)
            }
        }
        try disk.sync {
            try requireExternal(generation,source)
            let admissible: [HealthRecord]
            if source == "appleHealthImport" {
                admissible = try gate {
                    try requireExternal(generation,source)
                    let ids = Set(records.compactMap(\.importSourceID))
                    if appleRoute == .shortcut, ids.contains(where:{ id in
                        locked { appleConfig.ownership?[id].map { $0.route != appleRoute } ?? false }
                    }) { throw HealthWire.Error.disabled }
                    _ = try bindAppleRoutes(ids,to:appleRoute,switching:false)
                    return locked {
                        records.filter { row in
                            guard let id = row.importSourceID, let owner = appleConfig.ownership?[id], owner.route == appleRoute else { return false }
                            return row.startMs > (owner.cutoffs[row.kind] ?? -1)
                        }
                    }
                }
            } else { admissible = records }
            _ = try inbox.commitBatch(admissible,externalSource:source) { row, publish in
                try self.gate {
                    try self.requireExternal(generation,source)
                    guard self.locked({ self.cloudRowVisible(row) }) else { throw HealthWire.Error.disabled }
                    try publish()
                    self.locked { self.contentRevision = UUID(); self.presentationRevision = UUID() }; inserted += 1
                }
            }
            if source == "appleHealthImport" { try checkpointAppleFrontiers(admissible,generation:generation) }
            try requireExternal(generation,source)
        }
        return inserted
    }
    /// Apply HealthKit deletion only to a current, explicitly admitted Apple source.
    func removeAppleImportedIDs(_ ids:[String], generation:UInt64, sourceID:String) throws {
        guard ids.count <= 128 else { throw HealthWire.Error.full }
        var removed = false
        defer { if removed { changed(); NotificationCenter.default.post(name:Self.widgetInvalidated,object:self) } }
        try disk.sync {
            for id in ids {
                try gate {
                    try requireExternal(generation,"appleHealthImport")
                    if let r = try inbox.record(id,headerOnly:true), r.source == "appleHealthImport", r.importSourceID == sourceID, locked({cloudRowVisible(r)}) {
                        locked { contentRevision = UUID(); presentationRevision = UUID() }
                        removed = true
                        try inbox.delete(id:id)
                    }
                }
            }
        }
    }
    func appleAnchor(type:String,generation:UInt64) throws -> Data? {
        try gate {
            try requireExternal(generation,"appleHealthImport")
            let url = appleAnchorDirectory.appendingPathComponent(AppleHealthImportSchema.sourceID(appleConfig.owner.uuidString + ":" + type))
            guard FileManager.default.fileExists(atPath:url.path) else { return nil }
            let value = try Data(contentsOf:url); guard value.count <= 16384 else { throw HealthWire.Error.invalid }; return value
        }
    }
    /// Compare-and-set prevents two concurrent queries from advancing over one another.
    func advanceAppleAnchor(type:String,old:Data?,new:Data,generation:UInt64) throws {
        try gate {
            guard !new.isEmpty, new.count <= 16384, try appleAnchor(type:type,generation:generation) == old else { throw HealthWire.Error.disabled }
            let dir = appleAnchorDirectory
            try writeApplePrivate(new,to:dir.appendingPathComponent(AppleHealthImportSchema.sourceID(appleConfig.owner.uuidString + ":" + type)))
        }
    }
}
