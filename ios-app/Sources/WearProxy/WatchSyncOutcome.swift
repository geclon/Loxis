public enum WatchSyncOutcome: Equatable, Sendable {
    case changed(updated: Int, deleted: Int)
    case unchanged
    case failed
    case paused
}
