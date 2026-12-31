import Foundation

extension HealthRecord {
    // A fixed detector profile can transmit zero without measuring an artifact
    // fraction. Legacy records cannot distinguish that zero from a measured one.
    // Display policy only: do not change the stored fraction, grade or ECG gate.
    var ecgReportableBadSqiPct: Double? {
        guard let percent = ecgBadSqiPct, percent > 0 else { return nil }
        return percent
    }

    var ecgReportableBadSqiText: String? {
        guard let percent = ecgReportableBadSqiPct else { return nil }
        // No positive percentage may round down to a displayed zero.
        let magnitude = (max(0.01, percent) / 100).formatted(.percent.precision(.fractionLength(0...2)))
        return percent < 0.01 ? "<" + magnitude : magnitude
    }
}

/// An export exists only in memory, for a single native share chooser. The
/// UIKit item provider rechecks current authorization when the bytes are read.
@MainActor
final class ECGPDFExport: Identifiable {
    let id = UUID()
    private let authorized: @MainActor () -> Bool
    private var bytes: Data?

    init(bytes: Data, authorized: @escaping @MainActor () -> Bool) {
        self.bytes = bytes
        self.authorized = authorized
    }

    func revoke() { bytes = nil }

    func read() throws -> Data {
        guard authorized(), let bytes else {
            revoke()
            throw CocoaError(.fileReadNoPermission)
        }
        return bytes
    }
}

/// One press allocates one render request. Finishing that *same* request is the
/// presentation trigger; there is no intermediate "prepared, press again" state.
@MainActor
struct ECGPDFShareFlow {
    private(set) var pending: UUID?
    private(set) var ready: ECGPDFExport?

    mutating func begin() -> UUID? {
        guard pending == nil, ready == nil else { return nil }
        let token = UUID()
        pending = token
        return token
    }

    mutating func finish(_ token: UUID, bytes: Data, authorized: @escaping @MainActor () -> Bool) {
        guard pending == token else { return }
        pending = nil
        if authorized() { ready = ECGPDFExport(bytes: bytes, authorized: authorized) }
    }

    mutating func cancel() {
        pending = nil
        ready?.revoke()
        ready = nil
    }
}
