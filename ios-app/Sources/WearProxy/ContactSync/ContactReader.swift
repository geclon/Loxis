import Foundation

public enum ContactAuthorizationStatus: Equatable, Sendable {
    case notDetermined, authorized, denied, restricted, limited
}

@MainActor
public protocol ContactReading: AnyObject {
    var authorizationStatus: ContactAuthorizationStatus { get }
    func requestAccess() async throws
    func readContacts() async throws -> [SyncedContact]
    func observeChanges(_ onChange: @escaping @MainActor () -> Void)
    func stopObservingChanges()
}

public extension ContactReading {
    func stopObservingChanges() {}
}

#if canImport(Contacts) && os(iOS)
import Contacts
import ImageIO
import UniformTypeIdentifiers

@MainActor
public final class SystemContactReader: ContactReading {
    private var observer: NSObjectProtocol?
    private var observationID: UUID?
    private var debounce: Task<Void, Never>?

    public init() {}

    public var authorizationStatus: ContactAuthorizationStatus {
        let status = CNContactStore.authorizationStatus(for: .contacts)
        if #available(iOS 18.0, *), status == .limited { return .limited }
        switch status {
        case .notDetermined: return .notDetermined
        case .authorized: return .authorized
        case .denied: return .denied
        case .restricted: return .restricted
        default: return .restricted
        }
    }

    public func requestAccess() async throws {
        _ = try await CNContactStore().requestAccess(for: .contacts)
    }

    public func readContacts() async throws -> [SyncedContact] {
        try await Task.detached(priority: .utility) {
            let keys: [CNKeyDescriptor] = [
                CNContactIdentifierKey, CNContactGivenNameKey, CNContactFamilyNameKey,
                CNContactOrganizationNameKey, CNContactPhoneNumbersKey, CNContactThumbnailImageDataKey
            ].map { $0 as CNKeyDescriptor }
            var contacts: [SyncedContact] = []
            var conversionError: Error?
            let request = CNContactFetchRequest(keysToFetch: keys)
            request.unifyResults = true
            try CNContactStore().enumerateContacts(with: request) { contact, stop in
                let name = [contact.givenName, contact.familyName].filter { !$0.isEmpty }.joined(separator: " ")
                let phones = contact.phoneNumbers.map {
                    ContactPhone(label: $0.label.map { CNLabeledValue<CNPhoneNumber>.localizedString(forLabel: $0) } ?? "",
                                 number: $0.value.stringValue)
                }
                do {
                    let synced = try SyncedContact(
                        contactId: contact.identifier, displayName: name.isEmpty ? contact.organizationName : name,
                        givenName: contact.givenName, familyName: contact.familyName, phones: phones,
                        thumbnailBase64: Self.thumbnail(contact.thumbnailImageData)
                    )
                    contacts.append(synced)
                } catch {
                    conversionError = error
                    stop.pointee = true
                }
            }
            if let conversionError { throw conversionError }
            return deduplicateContacts(contacts)
        }.value
    }

    private nonisolated static func thumbnail(_ data: Data?) -> String? {
        guard let data, let source = CGImageSourceCreateWithData(data as CFData, nil),
              let thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: 96
              ] as CFDictionary) else { return nil }
        for quality: Double in [0.75, 0.55, 0.35, 0.15] {
            let jpeg = NSMutableData()
            guard let destination = CGImageDestinationCreateWithData(jpeg as CFMutableData,
                                                                      UTType.jpeg.identifier as CFString, 1, nil) else {
                return nil
            }
            CGImageDestinationAddImage(destination, thumbnail, [
                kCGImageDestinationLossyCompressionQuality: quality
            ] as CFDictionary)
            if CGImageDestinationFinalize(destination), jpeg.length <= 8192 {
                return jpeg.base64EncodedString()
            }
        }
        return nil
    }

    public func observeChanges(_ onChange: @escaping @MainActor () -> Void) {
        stopObservingChanges()
        let id = UUID()
        observationID = id
        observer = NotificationCenter.default.addObserver(forName: .CNContactStoreDidChange, object: nil, queue: nil) {
            [weak self] _ in
            Task { @MainActor in
                guard let self, self.observationID == id else { return }
                self.debounce?.cancel()
                self.debounce = Task {
                    try? await Task.sleep(nanoseconds: 2_500_000_000)
                    guard !Task.isCancelled else { return }
                    onChange()
                }
            }
        }
    }

    public func stopObservingChanges() {
        observationID = nil
        if let observer { NotificationCenter.default.removeObserver(observer) }
        observer = nil
        debounce?.cancel()
        debounce = nil
    }

    deinit {
        if let observer { NotificationCenter.default.removeObserver(observer) }
        debounce?.cancel()
    }
}
#endif
