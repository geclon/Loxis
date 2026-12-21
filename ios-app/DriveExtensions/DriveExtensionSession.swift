import FileProvider
import Foundation
import Security

struct DriveExtensionSession: Codable {
    let baseURL: URL
    let token: String
    let deviceID: String
    let expires: Date

    private static var query: [String: Any]? {
        guard let group = DriveAppGroup.accessibleIdentifier else { return nil }
        return [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrAccessGroup as String: group,
            kSecAttrService as String: "Loxis.Drive.WiFi",
            kSecAttrAccount as String: "active"
        ]
    }

    #if DRIVE_HOST
    private static let updates = DispatchQueue(label: "Loxis.Drive.Session")
    private static var desiredDomain: String?
    private static var revision = 0
    private static var reconciling = false

    static func publish(baseURL: URL, token: String?, deviceID: String?) {
        updates.async {
            guard let query else {
                return
            }
            guard let token, !token.isEmpty, let deviceID, UUID(uuidString: deviceID) != nil,
                  baseURL.scheme == "http", baseURL.host != nil, baseURL.port != nil else {
                SecItemDelete(query as CFDictionary)
                return
            }
            let session = Self(baseURL: baseURL, token: token, deviceID: deviceID,
                               expires: Date().addingTimeInterval(3600))
            guard let bytes = try? JSONEncoder().encode(session) else {
                SecItemDelete(query as CFDictionary)
                return
            }
            // Refresh in place. A delete/add gap lets Files observe missing credentials,
            // and Files can keep a domain suspended even after a successful re-pair.
            let changes: [String: Any] = [
                kSecValueData as String: bytes,
                kSecAttrAccessible as String: kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly
            ]
            var status = SecItemUpdate(query as CFDictionary, changes as CFDictionary)
            if status == errSecItemNotFound {
                let entry = query.merging(changes) { _, value in value }
                status = SecItemAdd(entry as CFDictionary, nil)
            }
            guard status == errSecSuccess else {
                SecItemDelete(query as CFDictionary)
                return
            }
        }
    }

    static func clear() {
        updates.async {
            if let query { SecItemDelete(query as CFDictionary) }
        }
    }

    // Files is registered only for a verified Bluetooth catalog, independently of Wi-Fi Share.
    static func bluetoothDomain(_ id: String?, changed path: String? = nil) {
        updates.async {
            reconcile(id)
            if let id, let path {
                let domain = NSFileProviderDomain(identifier: NSFileProviderDomainIdentifier(rawValue: id), displayName: "L Drive")
                NSFileProviderManager(for: domain)?.signalEnumerator(for: NSFileProviderItemIdentifier(rawValue: "path:" + path)) { _ in }
            }
        }
    }

    // Use a different domain per watch so Files cannot reuse a previous watch's cached paths.
    private static func reconcile(_ deviceID: String?) {
        desiredDomain = deviceID
        revision += 1
        reconcileLatest()
    }

    private static func reconcileLatest() {
        guard !reconciling else { return }
        reconciling = true
        let target = desiredDomain
        let revisionAtStart = revision
        NSFileProviderManager.getDomainsWithCompletionHandler { domains, error in
            let operations = DispatchGroup()
            if error == nil {
                for domain in domains where domain.identifier.rawValue != target {
                    operations.enter()
                    NSFileProviderManager.remove(domain) { _ in operations.leave() }
                }
                if let target {
                    if let existing = domains.first(where: { $0.identifier.rawValue == target }) {
                        if let manager = NSFileProviderManager(for: existing) {
                            // Resume the failed request before refreshing the root. Do not
                            // hold domain reconciliation open while Files retries a network
                            // operation: switching watches or disconnecting must still work.
                            let authError = NSError(domain: NSFileProviderErrorDomain,
                                                    code: NSFileProviderError.Code.notAuthenticated.rawValue)
                            manager.signalErrorResolved(authError) { _ in
                                updates.async {
                                    guard revision == revisionAtStart, desiredDomain == target else { return }
                                    let offline = NSError(domain: NSFileProviderErrorDomain, code: NSFileProviderError.Code.serverUnreachable.rawValue)
                                    manager.signalErrorResolved(offline) { _ in
                                        manager.signalEnumerator(for: .rootContainer) { _ in }
                                        manager.signalEnumerator(for: .workingSet) { _ in }
                                    }
                                }
                            }
                        }
                    } else {
                        let domain = NSFileProviderDomain(identifier: NSFileProviderDomainIdentifier(rawValue: target),
                                                          displayName: "L Drive")
                        operations.enter()
                        NSFileProviderManager.add(domain) { _ in operations.leave() }
                    }
                }
            }
            operations.notify(queue: updates) {
                reconciling = false
                if revisionAtStart != revision { reconcileLatest() }
            }
        }
    }
    #else
    static func active() throws -> Self {
        guard var lookup = query else { throw WatchFSError.unauthorized }
        lookup[kSecReturnData as String] = true
        var result: CFTypeRef?
        guard SecItemCopyMatching(lookup as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data,
              let session = try? JSONDecoder().decode(Self.self, from: data),
              session.expires > Date() else { throw WatchFSError.unauthorized }
        return session
    }

    func client() async throws -> WatchFileManagerClient {
        // Probe the public identity before sending a bearer token to a potentially reassigned LAN address.
        let client = WatchFileManagerClient(baseURL: baseURL, token: token)
        let info = try await client.fetchInfo()
        let current = try Self.active()
        guard info.driveDeviceId == deviceID, info.requiresAuth,
              current.deviceID == deviceID, current.baseURL == baseURL,
              current.token == token else { throw WatchFSError.unauthorized }
        return client
    }
    #endif
}
