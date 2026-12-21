import Foundation
import Network

// MARK: - In-Memory DNS Response Cache (RFC-1035)

/// Bounded in-memory DNS response cache for UDP `:53` queries.
/// Caches valid positive (`RCODE=0, ANCOUNT>=1`) and negative (`NODATA` / `NXDOMAIN`) responses
/// with remaining TTL aging and Transaction ID rewriting on hits.
public struct GW7DnsResponseCache {
    public static let maxNegativeTtlSeconds: TimeInterval = 60.0

    private struct CacheKey: Hashable {
        let qname: [Data]
        let qtype: UInt16
        let qclass: UInt16
    }

    private struct RecordTTL {
        let offset: Int
        let lifetime: TimeInterval
    }

    private struct CacheEntry {
        let wireResponse: Data
        let recordTTLs: [RecordTTL]
        let storedAt: TimeInterval
        let expiresAt: TimeInterval
        var lastAccess: TimeInterval
    }

    public let maxEntries: Int
    public let maxTtlSeconds: TimeInterval
    private var entries: [CacheKey: CacheEntry] = [:]

    public init(maxEntries: Int = 1_024, maxTtlSeconds: TimeInterval = 300.0) {
        self.maxEntries = max(1, maxEntries)
        self.maxTtlSeconds = max(1.0, maxTtlSeconds)
    }

    public var count: Int {
        entries.count
    }

    public mutating func removeAll() {
        entries.removeAll()
    }

    public mutating func lookup(query: Data, now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Data? {
        let bytes = [UInt8](query)
        guard bytes.count >= 12 else { return nil }
        let flagsHigh = bytes[2]
        let qr = (flagsHigh & 0x80) != 0
        let opcode = (flagsHigh >> 3) & 0x0F
        let qdCount = (UInt16(bytes[4]) << 8) | UInt16(bytes[5])
        guard !qr, opcode == 0, qdCount == 1 else { return nil }

        guard let (qname, afterName) = Self.parseDomainName(in: bytes, from: 12),
              afterName + 4 <= bytes.count else {
            return nil
        }
        let qtype = (UInt16(bytes[afterName]) << 8) | UInt16(bytes[afterName + 1])
        let qclass = (UInt16(bytes[afterName + 2]) << 8) | UInt16(bytes[afterName + 3])
        let key = CacheKey(qname: qname, qtype: qtype, qclass: qclass)

        guard var entry = entries[key] else { return nil }
        if now >= entry.expiresAt {
            entries.removeValue(forKey: key)
            return nil
        }

        entry.lastAccess = now
        entries[key] = entry

        var reply = entry.wireResponse
        guard reply.count >= 2 else { return nil }
        let rStart = reply.startIndex
        reply[rStart] = bytes[0]
        reply[rStart + 1] = bytes[1]

        let elapsed = max(0, now - entry.storedAt)
        for record in entry.recordTTLs {
            let remaining = UInt32(max(0, record.lifetime - elapsed))
            var wireTTL = remaining.bigEndian
            let ttlStart = rStart + record.offset
            withUnsafeBytes(of: &wireTTL) { ttlBytes in
                reply.replaceSubrange(ttlStart..<(ttlStart + 4), with: ttlBytes)
            }
        }
        return reply
    }

    /// Synthesizes an immediate RFC 1035 NODATA (`RCODE=0, ANCOUNT=0`) response for IPv6 `AAAA` (`qtype=28, qclass=1`)
    /// queries since GW7 SysProxy V1 only transports IPv4 over L2CAP.
    public static func synthesizeAaaaNoDataResponse(for query: Data) -> Data? {
        let bytes = [UInt8](query)
        guard bytes.count >= 12 else { return nil }
        let flagsHigh = bytes[2]
        let qr = (flagsHigh & 0x80) != 0
        let opcode = (flagsHigh >> 3) & 0x0F
        let qdCount = (UInt16(bytes[4]) << 8) | UInt16(bytes[5])
        guard !qr, opcode == 0, qdCount == 1 else { return nil }

        guard let (_, afterName) = parseDomainName(in: bytes, from: 12),
              afterName + 4 <= bytes.count else {
            return nil
        }
        let qtype = (UInt16(bytes[afterName]) << 8) | UInt16(bytes[afterName + 1])
        let qclass = (UInt16(bytes[afterName + 2]) << 8) | UInt16(bytes[afterName + 3])
        guard qtype == 28, qclass == 1 else { return nil }

        let questionEnd = afterName + 4
        var response = Data(capacity: questionEnd)
        response.append(bytes[0])
        response.append(bytes[1])
        response.append(0x80 | (flagsHigh & 0x01)) // QR=1, OPCODE=0, AA=0, TC=0, RD=copied
        response.append(0x80)                      // RA=1, Z=0, RCODE=0
        response.append(contentsOf: [0x00, 0x01])  // QDCOUNT = 1
        response.append(contentsOf: [0x00, 0x00])  // ANCOUNT = 0
        response.append(contentsOf: [0x00, 0x00])  // NSCOUNT = 0
        response.append(contentsOf: [0x00, 0x00])  // ARCOUNT = 0
        response.append(contentsOf: bytes[12..<questionEnd])
        return response
    }

    public mutating func store(response: Data, now: TimeInterval = ProcessInfo.processInfo.systemUptime) {
        let bytes = [UInt8](response)
        guard bytes.count >= 12 else { return }

        let flagsHigh = bytes[2]
        let flagsLow = bytes[3]
        let qr = (flagsHigh & 0x80) != 0
        let opcode = (flagsHigh >> 3) & 0x0F
        let tc = (flagsHigh & 0x02) != 0
        let rcode = flagsLow & 0x0F
        let qdCount = (UInt16(bytes[4]) << 8) | UInt16(bytes[5])
        let anCount = (UInt16(bytes[6]) << 8) | UInt16(bytes[7])
        let nsCount = (UInt16(bytes[8]) << 8) | UInt16(bytes[9])
        let arCount = (UInt16(bytes[10]) << 8) | UInt16(bytes[11])

        let isPositive = (rcode == 0 && anCount >= 1)
        let isNegative = (rcode == 0 && anCount == 0) || (rcode == 3)
        guard qr, opcode == 0, !tc, qdCount == 1, isPositive || isNegative else {
            return
        }

        guard let (qname, afterQName) = Self.parseDomainName(in: bytes, from: 12),
              afterQName + 4 <= bytes.count else {
            return
        }
        let qtype = (UInt16(bytes[afterQName]) << 8) | UInt16(bytes[afterQName + 1])
        let qclass = (UInt16(bytes[afterQName + 2]) << 8) | UInt16(bytes[afterQName + 3])

        var offset = afterQName + 4
        var minTtl: UInt32 = .max
        var soaNegativeTtl: UInt32?
        var hasAuthorityNameServer = false
        var recordTTLs: [RecordTTL] = []
        let recordCount = Int(anCount) + Int(nsCount) + Int(arCount)

        for index in 0..<recordCount {
            guard let (_, afterName) = Self.parseDomainName(in: bytes, from: offset),
                  afterName + 10 <= bytes.count else {
                return
            }
            let rdLength = Int((UInt16(bytes[afterName + 8]) << 8) | UInt16(bytes[afterName + 9]))
            let rdataStart = afterName + 10
            offset = rdataStart + rdLength
            guard offset <= bytes.count else { return }

            let type = (UInt16(bytes[afterName]) << 8) | UInt16(bytes[afterName + 1])
            // An EDNS OPT pseudo-record uses this field for response code, version, and flags.
            if type == 41 {
                guard bytes[afterName + 4] == 0 else { return }
                continue
            }

            let ttlOffset = afterName + 4
            let ttl = (UInt32(bytes[ttlOffset]) << 24) |
                      (UInt32(bytes[ttlOffset + 1]) << 16) |
                      (UInt32(bytes[ttlOffset + 2]) << 8) |
                      UInt32(bytes[ttlOffset + 3])
            if isPositive {
                if index < Int(anCount) {
                    minTtl = min(minTtl, ttl)
                }
                recordTTLs.append(RecordTTL(offset: ttlOffset, lifetime: min(TimeInterval(ttl), maxTtlSeconds)))
            } else {
                let isAuthority = index >= Int(anCount) && index < (Int(anCount) + Int(nsCount))
                if isAuthority && type == 2 {
                    hasAuthorityNameServer = true
                }
                if isAuthority && type == 6 {
                    guard let (_, afterMName) = Self.parseDomainName(in: bytes, from: rdataStart),
                          afterMName < offset,
                          let (_, afterRName) = Self.parseDomainName(in: bytes, from: afterMName),
                          afterRName + 20 == offset else { return }
                    let minOffset = afterRName + 16
                    let soaMinimum = (UInt32(bytes[minOffset]) << 24) |
                                     (UInt32(bytes[minOffset + 1]) << 16) |
                                     (UInt32(bytes[minOffset + 2]) << 8) |
                                     UInt32(bytes[minOffset + 3])
                    let negCandidate = min(ttl, soaMinimum)
                    soaNegativeTtl = soaNegativeTtl.map { min($0, negCandidate) } ?? negCandidate
                }
                recordTTLs.append(RecordTTL(offset: ttlOffset, lifetime: min(TimeInterval(ttl), Self.maxNegativeTtlSeconds)))
            }
        }

        let clampedTtl: TimeInterval
        if isPositive {
            guard minTtl > 0, minTtl != .max else { return }
            clampedTtl = min(max(1.0, TimeInterval(minTtl)), maxTtlSeconds)
        } else if let soaTtl = soaNegativeTtl {
            guard soaTtl > 0 else { return }
            clampedTtl = min(TimeInterval(soaTtl), Self.maxNegativeTtlSeconds, maxTtlSeconds)
        } else {
            // NOERROR with only NS records in authority is a referral.
            guard rcode != 0 || !hasAuthorityNameServer else { return }
            clampedTtl = min(30.0, maxTtlSeconds)
        }
        if isNegative {
            recordTTLs = recordTTLs.map { RecordTTL(offset: $0.offset, lifetime: min($0.lifetime, clampedTtl)) }
        }
        let key = CacheKey(qname: qname, qtype: qtype, qclass: qclass)

        if entries[key] == nil && entries.count >= maxEntries {
            entries = entries.filter { $0.value.expiresAt > now }
            while entries.count >= maxEntries {
                guard let oldestKey = entries.min(by: { $0.value.lastAccess < $1.value.lastAccess })?.key else {
                    break
                }
                entries.removeValue(forKey: oldestKey)
            }
        }

        entries[key] = CacheEntry(
            wireResponse: Data(response),
            recordTTLs: recordTTLs,
            storedAt: now,
            expiresAt: now + clampedTtl,
            lastAccess: now
        )
    }

    private static func parseDomainName(in bytes: [UInt8], from startOffset: Int) -> (name: [Data], nextOffset: Int)? {
        guard startOffset < bytes.count else { return nil }
        var labels = [Data]()
        var expandedLength = 1 // Terminal root label.
        var pos = startOffset
        var nextOffsetAfterName: Int?
        var jumps = 0

        while true {
            guard pos < bytes.count else { return nil }
            let len = Int(bytes[pos])
            if len == 0 {
                let finalNext = nextOffsetAfterName ?? (pos + 1)
                return (labels, finalNext)
            }
            if (len & 0xC0) == 0xC0 {
                guard pos + 1 < bytes.count else { return nil }
                let pointer = ((len & 0x3F) << 8) | Int(bytes[pos + 1])
                guard pointer >= 12, pointer < pos else { return nil }
                if nextOffsetAfterName == nil {
                    nextOffsetAfterName = pos + 2
                }
                pos = pointer
                jumps += 1
                guard jumps <= 64 else { return nil }
                continue
            }
            if (len & 0xC0) != 0 {
                return nil
            }
            let labelStart = pos + 1
            let labelEnd = labelStart + len
            expandedLength += 1 + len
            guard labelEnd <= bytes.count, expandedLength <= 255 else { return nil }
            // DNS case comparison folds only ASCII letters and preserves label boundaries.
            labels.append(Data(bytes[labelStart..<labelEnd].map { (65...90).contains($0) ? $0 + 32 : $0 }))
            pos = labelEnd
            jumps += 1
            guard jumps <= 128 else { return nil }
        }
    }
}

/// Thread-safe shared DNS response cache persisted across BLE L2CAP reconnects so repeated lookups hit in-memory
/// cache immediately instead of reopening upstream UDP :53 or DoT :853 flows.
public final class GW7SharedDnsResponseCache {
    private let lock = NSLock()
    private var cache: GW7DnsResponseCache
    private var _pathEpoch: UInt64 = 0
    private var lastPathSignature: String?

    public let maxEntries: Int
    public let maxTtlSeconds: TimeInterval
    public var pathEpoch: UInt64 {
        lock.lock()
        defer { lock.unlock() }
        return _pathEpoch
    }

    public init(maxEntries: Int = 1_024, maxTtlSeconds: TimeInterval = 300.0) {
        let cache = GW7DnsResponseCache(maxEntries: maxEntries, maxTtlSeconds: maxTtlSeconds)
        self.cache = cache
        self.maxEntries = cache.maxEntries
        self.maxTtlSeconds = cache.maxTtlSeconds
    }

    public var count: Int {
        lock.lock()
        defer { lock.unlock() }
        return cache.count
    }

    public func removeAll() {
        lock.lock()
        defer { lock.unlock() }
        cache.removeAll()
    }

    @discardableResult
    public func updateNetworkPathEpoch(signature: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard lastPathSignature != signature else { return false }
        let hadPrevious = (lastPathSignature != nil)
        lastPathSignature = signature
        if hadPrevious {
            _pathEpoch &+= 1
            cache.removeAll()
            return true
        }
        return false
    }

    @discardableResult
    public func updateNetworkPathEpoch(path: NWPath) -> Bool {
        let statusName: String
        switch path.status {
        case .satisfied:
            statusName = "satisfied"
        case .unsatisfied:
            statusName = "unsatisfied"
        case .requiresConnection:
            statusName = "requiresConnection"
        @unknown default:
            statusName = "unknown"
        }
        let candidates: [(NWInterface.InterfaceType, String)] = [
            (.wifi, "wifi"),
            (.cellular, "cell"),
            (.wiredEthernet, "eth"),
            (.other, "other")
        ]
        let types = candidates.compactMap { path.usesInterfaceType($0.0) ? $0.1 : nil }
        let interfaces = path.availableInterfaces.map(\.name).sorted().joined(separator: ",")
        let gateways = path.gateways.map { String(describing: $0) }.sorted().joined(separator: ",")
        return updateNetworkPathEpoch(signature: "\(statusName)-\(types.joined(separator: ","))-\(interfaces)-\(gateways)-\(path.supportsDNS)")
    }

    public func lookup(query: Data, now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Data? {
        lock.lock()
        defer { lock.unlock() }
        return cache.lookup(query: query, now: now)
    }

    public func store(response: Data, now: TimeInterval = ProcessInfo.processInfo.systemUptime, pathEpoch: UInt64? = nil) {
        lock.lock()
        defer { lock.unlock() }
        guard pathEpoch == nil || pathEpoch == _pathEpoch else { return }
        cache.store(response: response, now: now)
    }
}

// MARK: - UDP DNS Failover

public struct GW7DnsFallbackEntry: Equatable {
    public let datagram: Data
    public let txId: UInt16?
    public let questionKey: Data?
    public let deadline: TimeInterval
    public fileprivate(set) var connectionEpoch: UInt64
    public fileprivate(set) var replyDeadline: TimeInterval
    public fileprivate(set) var failoversDone: Int
}

public struct GW7DnsFailoverTransition: Equatable {
    public let newUpstreamHost: String
    public let newFallbackHost: String
    public let replayDatagrams: [Data]
}

public struct GW7DnsFailoverState: Equatable {
    public private(set) var upstreamHost: String
    public private(set) var fallbackHost: String?
    public let isDnsUdp: Bool
    public private(set) var lastFailoverUptime: TimeInterval = 0
    public private(set) var connectionEpoch: UInt64 = 0
    public private(set) var consecutiveFailoversWithoutReply: Int
    public private(set) var hasTriedNonDnsFallback = false
    public private(set) var pendingEntries: [GW7DnsFallbackEntry] = []

    public init(upstreamHost: String, fallbackHost: String?, isDnsUdp: Bool) {
        self.init(upstreamHost: upstreamHost, fallbackHost: fallbackHost, isDnsUdp: isDnsUdp,
                  consecutiveFailoversWithoutReply: 0)
    }

    internal init(upstreamHost: String, fallbackHost: String?, isDnsUdp: Bool,
                  consecutiveFailoversWithoutReply: Int) {
        self.upstreamHost = upstreamHost
        self.fallbackHost = fallbackHost
        self.isDnsUdp = isDnsUdp
        self.consecutiveFailoversWithoutReply = consecutiveFailoversWithoutReply
    }

    public mutating func armQuery(datagram: Data, txId: UInt16?, now: TimeInterval, timeout: TimeInterval) {
        guard fallbackHost != nil, isDnsUdp || !hasTriedNonDnsFallback else { return }
        discardExpiredUnansweredQueries(now: now)
        if pendingEntries.count >= WearSysProxyV1Session.maxPendingFallbackQueries {
            // Keep the entries that are protecting replies on the current fallback connection.
            guard let replaceable = pendingEntries.firstIndex(where: { !isAwaitingFallbackReply($0, now: now) }) else {
                return
            }
            pendingEntries.remove(at: replaceable)
        }
        pendingEntries.append(GW7DnsFallbackEntry(
            datagram: datagram,
            txId: txId,
            questionKey: isDnsUdp ? WearSysProxyV1Session.parseDnsQuestionKey(from: datagram, isResponse: false) : nil,
            deadline: now + timeout,
            connectionEpoch: connectionEpoch,
            replyDeadline: now + max(timeout, 2.5),
            failoversDone: 0
        ))
    }

    private func isEligibleForFailover(_ entry: GW7DnsFallbackEntry) -> Bool {
        if isDnsUdp {
            return entry.failoversDone < WearSysProxyV1Session.maxDnsQueryFailoverAttempts &&
                consecutiveFailoversWithoutReply < WearSysProxyV1Session.maxConsecutiveDnsFailoversWithoutReply
        }
        return !hasTriedNonDnsFallback
    }

    private func isAwaitingFallbackReply(_ entry: GW7DnsFallbackEntry, now: TimeInterval) -> Bool {
        entry.connectionEpoch == connectionEpoch && entry.failoversDone > 0 && entry.replyDeadline > now
    }

    public func earliestDeadline(now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> TimeInterval? {
        guard let deadline = pendingEntries.lazy.filter({ self.isEligibleForFailover($0) }).map({ $0.deadline }).min() else {
            return nil
        }
        let fallbackReplyDeadline = pendingEntries.lazy
            .filter { self.isAwaitingFallbackReply($0, now: now) }
            .map { $0.replyDeadline }.max()
        return max(deadline, fallbackReplyDeadline ?? deadline)
    }

    internal func latestPendingReplyCleanupDeadline(now: TimeInterval) -> TimeInterval? {
        guard let maxReplyDeadline = pendingEntries.lazy.map(\.replyDeadline).max() else {
            return nil
        }
        return maxReplyDeadline > now ? maxReplyDeadline : (now + 1.0)
    }

    /// Only the V1 DNS path uses an unqualified 0x07. Consume outstanding
    /// valid queries that will not be replayed when this connection is retired.
    internal mutating func takeTerminalV1DNSQueries(
        version: SysProxyV1StreamReader.Version?, remotePort: UInt16
    ) -> [Data] {
        guard version == .v1, remotePort == 53, isDnsUdp else { return [] }
        let exhausted = pendingEntries.filter { $0.connectionEpoch == connectionEpoch && !isEligibleForFailover($0) }
        let terminal = Set(exhausted.map(\.datagram))
        // A retransmission queued later may still be eligible for a retry.
        let retrying = Set(pendingEntries.filter(isEligibleForFailover).map(\.datagram))
        pendingEntries.removeAll { terminal.contains($0.datagram) && !retrying.contains($0.datagram) }
        var seen = Set<Data>()
        return exhausted.compactMap { entry in
            guard entry.txId != nil, entry.questionKey != nil, !retrying.contains(entry.datagram),
                  seen.insert(entry.datagram).inserted else { return nil }
            return entry.datagram
        }
    }

    public func canFailoverNow() -> Bool {
        return fallbackHost != nil && pendingEntries.contains(where: isEligibleForFailover)
    }

    public mutating func triggerFailover(now: TimeInterval) -> GW7DnsFailoverTransition? {
        guard let secondaryHost = fallbackHost else { return nil }
        let replayIndices = pendingEntries.indices.filter { isEligibleForFailover(pendingEntries[$0]) }
        guard !replayIndices.isEmpty else { return nil }

        let previousHost = upstreamHost
        upstreamHost = secondaryHost
        fallbackHost = previousHost
        lastFailoverUptime = now
        connectionEpoch &+= 1
        let replayDatagrams = replayIndices.map { pendingEntries[$0].datagram }
        if isDnsUdp {
            // An immediate connection error can retire queries still waiting on this connection.
            pendingEntries = replayIndices.map { index in
                var entry = pendingEntries[index]
                entry.failoversDone += 1
                entry.connectionEpoch = connectionEpoch
                entry.replyDeadline = max(entry.replyDeadline, now + 2.5)
                return entry
            }
            consecutiveFailoversWithoutReply += 1
        } else {
            hasTriedNonDnsFallback = true
            pendingEntries.removeAll()
        }
        return GW7DnsFailoverTransition(
            newUpstreamHost: secondaryHost,
            newFallbackHost: previousHost,
            replayDatagrams: replayDatagrams
        )
    }

    public mutating func markResponseReceived(
        txId: UInt16?,
        questionKey: Data? = nil,
        isResponsePacket: Bool,
        now: TimeInterval = ProcessInfo.processInfo.systemUptime,
        retireRetransmissions: Bool = false
    ) -> Bool {
        guard isResponsePacket else { return false }
        discardExpiredUnansweredQueries(now: now)
        let matchingIndices = pendingEntries.indices.filter { index in
            let entry = pendingEntries[index]
            guard entry.replyDeadline > now, entry.txId == txId else { return false }
            if let expected = entry.questionKey {
                return questionKey == expected
            }
            return true
        }
        let match = matchingIndices.last { pendingEntries[$0].connectionEpoch == connectionEpoch } ??
            matchingIndices.last
        if !isDnsUdp {
            pendingEntries.removeAll()
            return fallbackHost == nil || match != nil || hasTriedNonDnsFallback
        }
        guard match != nil || fallbackHost == nil else { return false }
        if let match = match {
            if retireRetransmissions {
                let answered = pendingEntries[match].datagram
                pendingEntries.removeAll { $0.datagram == answered }
            } else {
                pendingEntries.remove(at: match)
            }
        }
        consecutiveFailoversWithoutReply = 0
        return true
    }

    internal mutating func discardExpiredUnansweredQueries(now: TimeInterval) {
        pendingEntries = pendingEntries.filter { $0.replyDeadline > now || isEligibleForFailover($0) }
    }
}
