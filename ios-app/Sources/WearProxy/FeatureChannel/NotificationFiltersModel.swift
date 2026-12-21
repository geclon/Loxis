import Combine
import Foundation

public enum NotificationFilterOption: Int, CaseIterable, Identifiable {
    case other = 0
    case voicemail = 3
    case social = 4
    case schedule = 5
    case email = 6
    case news = 7
    case health = 8
    case finance = 9
    case location = 10
    case entertainment = 11
    case silent = 12
    case preExisting = 13
    case respectWatchDnd = 14

    public var id: Int { rawValue }
    fileprivate var mask: UInt16 { 1 << rawValue }
}

@MainActor
public final class NotificationFiltersModel: ObservableObject {
    public struct Snapshot: Equatable {
        public let revision: UInt32
        public fileprivate(set) var options: UInt16
        public fileprivate(set) var apps: [FeatureFilterApp]

        public func isEnabled(_ option: NotificationFilterOption) -> Bool {
            options & option.mask != 0
        }

        public func matchingApps(_ search: String) -> [FeatureFilterApp] {
            let query = search.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !query.isEmpty else { return apps }
            return apps.filter { $0.name.localizedStandardContains(query) }
        }
    }

    public enum Phase: Equatable {
        case disconnected, unsupported, idle, loading, failed
        case ready(Snapshot)
    }

    @Published public private(set) var phase: Phase = .disconnected
    @Published public private(set) var isRefreshing = false
    @Published public private(set) var isSaving = false
    @Published public private(set) var changeFailed = false

    @Published public private(set) var refreshFailed = false
    @Published public private(set) var hasAppliedChange = false
    public var isConnected: Bool { connection.connected }

    // Presentation only. An optimistic toggle or a successful refresh isn't a write ACK.
    var statusKey: String {
        guard isConnected else { return "watch.filters.waiting" }
        if isSaving { return "watch.filters.saving" }
        if changeFailed || refreshFailed || phase == .failed { return "watch.filters.error" }
        return hasAppliedChange ? "watch.filters.applied" : "watch.filters.connected"
    }

    private let transport: NotificationFilterTransport
    private let pageDelayNanoseconds: UInt64
    private var observer: UUID?
    private var connection = FeatureConnectionState(connected: false, agreedFeatures: [])
    private var isVisible = false
    private var generation = UUID()
    private var nextPageTask: Task<Void, Never>?

    public init(transport: NotificationFilterTransport, pageDelayNanoseconds: UInt64 = 300_000_000) {
        self.transport = transport
        self.pageDelayNanoseconds = pageDelayNanoseconds
        observer = transport.observeConnection { [weak self] connection in
            featureMainAsync { self?.connectionChanged(connection) }
        }
    }

    deinit {
        nextPageTask?.cancel()
        if let observer { transport.removeConnectionObserver(observer) }
    }

    public func setVisible(_ visible: Bool) {
        guard visible != isVisible else { return }
        isVisible = visible
        if !visible {
            if case .ready = phase {
                if isRefreshing {
                    generation = UUID()
                    nextPageTask?.cancel()
                    nextPageTask = nil
                    isRefreshing = false
                }
            } else {
                reset()
            }
            return
        }
        if !connection.connected {
            phase = .disconnected
        } else if !connection.agreedFeatures.contains(.notificationFilters) {
            phase = .unsupported
        } else if case .ready = phase {
            return
        } else {
            load()
        }
    }

    public func refresh() {
        guard canLoad, phase != .loading, !isRefreshing, !isSaving else { return }
        refreshFailed = false
        if case .ready = phase {
            isRefreshing = true
            changeFailed = false
            hasAppliedChange = false
            generation = UUID()
            nextPageTask?.cancel()
            nextPageTask = nil
            fetchPage(revision: 0, offset: 0, snapshot: nil, retryStale: true, keepReadyOnFailure: true)
        } else {
            reset()
            load()
        }
    }

    public func setOption(_ option: NotificationFilterOption, enabled: Bool) {
        guard var snapshot = editableSnapshot, snapshot.isEnabled(option) != enabled else { return }
        if enabled {
            snapshot.options |= option.mask
        } else {
            snapshot.options &= ~option.mask
        }
        save(.options(revision: snapshot.revision, value: snapshot.options), snapshot: snapshot)
    }

    public func setApp(id: UInt16, enabled: Bool) {
        guard var snapshot = editableSnapshot,
              let index = snapshot.apps.firstIndex(where: { $0.id == id }),
              snapshot.apps[index].enabled != enabled else { return }
        let app = snapshot.apps[index]
        snapshot.apps[index] = FeatureFilterApp(id: app.id, name: app.name, enabled: enabled)
        save(.app(revision: snapshot.revision, id: id, enabled: enabled), snapshot: snapshot)
    }

    private var canLoad: Bool {
        isVisible && connection.connected && connection.agreedFeatures.contains(.notificationFilters)
    }

    private var editableSnapshot: Snapshot? {
        guard canLoad, !refreshFailed, !isSaving, !isRefreshing, case .ready(let snapshot) = phase else { return nil }
        return snapshot
    }

    private func connectionChanged(_ newConnection: FeatureConnectionState) {
        let wasConnected = connection.connected
        let hadCapability = connection.agreedFeatures.contains(.notificationFilters)
        connection = newConnection
        guard wasConnected != connection.connected ||
                hadCapability != connection.agreedFeatures.contains(.notificationFilters) else { return }
        reset()
        if canLoad { load() }
    }

    private func reset() {
        generation = UUID()
        nextPageTask?.cancel()
        nextPageTask = nil
        isRefreshing = false
        isSaving = false
        changeFailed = false
        refreshFailed = false
        hasAppliedChange = false
        if !connection.connected {
            phase = .disconnected
        } else if !connection.agreedFeatures.contains(.notificationFilters) {
            phase = .unsupported
        } else {
            phase = .idle
        }
    }

    private func load(retryStale: Bool = true) {
        phase = .loading
        fetchPage(revision: 0, offset: 0, snapshot: nil, retryStale: retryStale)
    }

    private func fetchPage(
        revision: UInt32, offset: UInt16, snapshot: Snapshot?, retryStale: Bool, keepReadyOnFailure: Bool = false
    ) {
        let currentGeneration = generation
        transport.notificationFilters(.page(revision: revision, offset: offset)) { [weak self] status, page in
            featureMainAsync {
                guard let self, self.generation == currentGeneration else { return }
                if status == .notFound && retryStale && snapshot != nil {
                    if keepReadyOnFailure {
                        self.nextPageTask?.cancel()
                        self.nextPageTask = nil
                        self.fetchPage(revision: 0, offset: 0, snapshot: nil, retryStale: false, keepReadyOnFailure: true)
                    } else {
                        self.load(retryStale: false)
                    }
                    return
                }
                guard status == .ok, let page, page.revision != 0,
                      snapshot == nil || (page.revision == revision && page.options == snapshot?.options) else {
                    self.isRefreshing = false
                    if keepReadyOnFailure {
                        self.refreshFailed = true
                    } else {
                        self.phase = .failed
                    }
                    return
                }

                var result = snapshot ?? Snapshot(revision: page.revision, options: page.options, apps: [])
                result.apps.append(contentsOf: page.apps)
                guard result.apps.count <= 256, Set(result.apps.map(\.id)).count == result.apps.count else {
                    self.isRefreshing = false
                    if keepReadyOnFailure {
                        self.refreshFailed = true
                    } else {
                        self.phase = .failed
                    }
                    return
                }
                if let next = page.nextOffset {
                    guard next > offset, Int(next) == result.apps.count, next < 256 else {
                        self.isRefreshing = false
                        if keepReadyOnFailure {
                            self.refreshFailed = true
                        } else {
                            self.phase = .failed
                        }
                        return
                    }
                    let partial = result
                    let delay = self.pageDelayNanoseconds
                    self.nextPageTask = Task { [weak self] in
                        try? await Task.sleep(nanoseconds: delay)
                        guard !Task.isCancelled, let self, self.generation == currentGeneration else { return }
                        self.nextPageTask = nil
                        self.fetchPage(
                            revision: page.revision, offset: next, snapshot: partial,
                            retryStale: retryStale, keepReadyOnFailure: keepReadyOnFailure
                        )
                    }
                } else {
                    result.apps.sort { left, right in
                        let order = left.name.localizedStandardCompare(right.name)
                        return order == .orderedSame ? left.id < right.id : order == .orderedAscending
                    }
                    self.isRefreshing = false
                    self.phase = .ready(result)
                }
            }
        }
    }

    private func save(_ request: FeatureFilterRequest, snapshot: Snapshot) {
        guard case .ready(let previous) = phase else { return }
        let currentGeneration = generation
        isSaving = true
        changeFailed = false
        hasAppliedChange = false
        transport.notificationFilters(request) { [weak self] status, _ in
            featureMainAsync {
                guard let self, self.generation == currentGeneration else { return }
                self.isSaving = false
                if status == .ok {
                    // Only the authenticated watch reply may change the confirmed state.
                    self.phase = .ready(snapshot)
                    self.hasAppliedChange = true
                    return
                }
                self.changeFailed = true
                if status == .notFound {
                    self.load()
                } else {
                    // The ACK may have been lost after the watch applied the write.
                    // Keep the last confirmed display, never replay the write, and read again.
                    self.phase = .ready(previous)
                    if self.canLoad {
                        self.isRefreshing = true
                        self.fetchPage(revision: 0, offset: 0, snapshot: nil, retryStale: true, keepReadyOnFailure: true)
                    } else {
                        self.reset()
                    }
                }
            }
        }
    }
}
