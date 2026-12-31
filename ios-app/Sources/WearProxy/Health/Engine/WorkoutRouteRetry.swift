import Foundation

enum WorkoutRouteRetry {
    @MainActor
    static func saveMissing<T>(_ segments: [(Int, T)], allowed: () -> Bool,
                               exists: (Int) async throws -> Bool,
                               save: (Int, T) async throws -> Void) async throws -> Bool {
        for (id, samples) in segments {
            guard allowed() else { return false }
            if try await exists(id) { continue }
            guard allowed() else { return false }
            try await save(id, samples)
        }
        return allowed()
    }
}
