import FileProvider
import Foundation
import UniformTypeIdentifiers

private typealias ID = NSFileProviderItemIdentifier

private func providerError(_ code: NSFileProviderError.Code) -> NSError {
    NSError(domain: NSFileProviderErrorDomain, code: code.rawValue)
}

private func mappedError(_ error: Error) -> Error {
    switch error {
    case DriveBluetoothFiles.Failure.offline, DriveBluetoothFiles.Failure.changed: return providerError(.serverUnreachable)
    case DriveBluetoothFiles.Failure.missing: return providerError(.noSuchItem)
    case WatchFSError.http(404): return providerError(.noSuchItem)
    case is URLError: return providerError(.serverUnreachable)
    default: return error
    }
}

private final class DriveItem: NSObject, NSFileProviderItem {
    let record: WatchFSItem
    let itemIdentifier: ID
    let parentItemIdentifier: ID
    var filename: String { record.name }
    var documentSize: NSNumber? { record.isDirectory ? nil : NSNumber(value: record.size) }
    var contentModificationDate: Date? { Date(timeIntervalSince1970: Double(record.modifiedMs) / 1000) }
    var contentType: UTType {
        record.isDirectory ? .folder : (UTType(filenameExtension: (filename as NSString).pathExtension) ?? .data)
    }
    var capabilities: NSFileProviderItemCapabilities {
        record.isDirectory ? [.allowsReading, .allowsContentEnumerating] : [.allowsReading]
    }
    var itemVersion: NSFileProviderItemVersion {
        let version = Data("\(record.modifiedMs):\(record.size)".utf8)
        return NSFileProviderItemVersion(contentVersion: version, metadataVersion: version)
    }

    init(_ record: WatchFSItem, parent: ID, identifier: ID? = nil) {
        self.record = record
        itemIdentifier = identifier ?? ID(rawValue: "path:" + record.path)
        parentItemIdentifier = parent
    }

    static func folder(_ path: String, _ name: String, seen: Date, id: ID? = nil) -> DriveItem {
        DriveItem(WatchFSItem(name: name, path: path, isDirectory: true, size: 0,
                              modifiedMs: Int64(seen.timeIntervalSince1970 * 1000),
                              mimeType: nil, hasThumbnail: false), parent: .rootContainer, identifier: id)
    }
    static func children(_ id: ID, catalog: DriveBluetoothFiles.Catalog) throws -> [DriveItem] {
        if id == .workingSet || id == .trashContainer { return [] }
        if id == .rootContainer {
            return catalog.roots.map { folder($0.0, $0.1, seen: catalog.directories[$0.0]?.seen ?? catalog.seen) }
        }
        guard id.rawValue.hasPrefix("path:") else { throw DriveBluetoothFiles.Failure.missing }
        let path = String(id.rawValue.dropFirst(5))
        guard catalog.isReachable(path) else { throw DriveBluetoothFiles.Failure.missing }
        guard let list = catalog.directories[path] else { throw DriveBluetoothFiles.Failure.offline }
        return list.rows.map { DriveItem($0.item, parent: id) }
    }
    static func lookup(_ id: ID, catalog: DriveBluetoothFiles.Catalog) throws -> DriveItem {
        if id == .rootContainer { return folder("", "L Drive", seen: catalog.seen, id: id) }
        let roots = try children(.rootContainer, catalog: catalog)
        if let item = roots.first(where: { $0.itemIdentifier == id }) { return item }
        guard id.rawValue.hasPrefix("path:") else { throw DriveBluetoothFiles.Failure.missing }
        let path = String(id.rawValue.dropFirst(5))
        guard catalog.isReachable(path) else { throw DriveBluetoothFiles.Failure.missing }
        for (parent, listing) in catalog.directories {
            if let row = listing.rows.first(where: { $0.path == path }), catalog.isReachable(parent) {
                return DriveItem(row.item, parent: ID(rawValue: "path:" + parent))
            }
        }
        throw DriveBluetoothFiles.Failure.missing
    }
}

private final class DriveEnumerator: NSObject, NSFileProviderEnumerator {
    let domain: NSFileProviderDomain
    let id: ID
    private var task: Task<Void, Never>?

    init(domain: NSFileProviderDomain, id: ID) {
        self.domain = domain
        self.id = id
    }

    func invalidate() { task?.cancel() }

    func enumerateItems(for observer: NSFileProviderEnumerationObserver, startingAt page: NSFileProviderPage) {
        task = Task {
            do {
                let catalog = try DriveBluetoothFiles.read(domain: domain.identifier.rawValue)
                let items = try DriveItem.children(id, catalog: catalog)
                try Task.checkCancellation()
                observer.didEnumerate(items)
                observer.finishEnumerating(upTo: nil)
            } catch { observer.finishEnumeratingWithError(mappedError(error)) }
        }
    }

    // The watch exposes snapshots, not a durable change log. Re-enumerate on a refresh.
    func currentSyncAnchor(completionHandler: @escaping (NSFileProviderSyncAnchor?) -> Void) {
        completionHandler(NSFileProviderSyncAnchor(rawValue: Data([1])))
    }

    func enumerateChanges(for observer: NSFileProviderChangeObserver, from anchor: NSFileProviderSyncAnchor) {
        if id == .workingSet {
            observer.finishEnumeratingChanges(upTo: anchor, moreComing: false)
        } else {
            observer.finishEnumeratingWithError(providerError(.syncAnchorExpired))
        }
    }
}

final class DriveProvider: NSObject, NSFileProviderReplicatedExtension {
    private let domain: NSFileProviderDomain
    required init(domain: NSFileProviderDomain) { self.domain = domain }
    func invalidate() {}

    func enumerator(for containerItemIdentifier: NSFileProviderItemIdentifier,
                    request: NSFileProviderRequest) throws -> NSFileProviderEnumerator {
        DriveEnumerator(domain: domain, id: containerItemIdentifier)
    }

    func item(for identifier: NSFileProviderItemIdentifier, request: NSFileProviderRequest,
              completionHandler: @escaping (NSFileProviderItem?, Error?) -> Void) -> Progress {
        let progress = Progress(totalUnitCount: 1)
        let task = Task {
            do {
                let catalog = try DriveBluetoothFiles.read(domain: domain.identifier.rawValue)
                let item = try DriveItem.lookup(identifier, catalog: catalog)
                progress.completedUnitCount = 1
                completionHandler(item, nil)
            } catch { completionHandler(nil, mappedError(error)) }
        }
        progress.cancellationHandler = { task.cancel() }
        return progress
    }

    func fetchContents(for itemIdentifier: NSFileProviderItemIdentifier, version requestedVersion: NSFileProviderItemVersion?,
                       request: NSFileProviderRequest,
                       completionHandler: @escaping (URL?, NSFileProviderItem?, Error?) -> Void) -> Progress {
        let progress = Progress(totalUnitCount: 1)
        let task = Task {
            do {
                let catalog = try DriveBluetoothFiles.read(domain: domain.identifier.rawValue)
                let item = try DriveItem.lookup(itemIdentifier, catalog: catalog)
                guard !item.record.isDirectory, let manager = NSFileProviderManager(for: domain) else {
                    throw providerError(.noSuchItem)
                }
                if let requestedVersion, requestedVersion != item.itemVersion {
                    NSFileProviderManager(for: domain)?.signalEnumerator(for: item.parentItemIdentifier) { _ in }
                    throw CocoaError(.fileReadUnknown, userInfo: [
                        NSLocalizedDescriptionKey: "The file changed on the watch. Refresh and try again."
                    ])
                }
                let temporary = try manager.temporaryDirectoryURL()
                let url = try DriveBluetoothFiles.materialize(item.record, domain: domain.identifier.rawValue, in: temporary)
                progress.completedUnitCount = progress.totalUnitCount
                completionHandler(url, item, nil)
            } catch { completionHandler(nil, nil, mappedError(error)) }
        }
        progress.cancellationHandler = { task.cancel() }
        return progress
    }

    func createItem(basedOn itemTemplate: NSFileProviderItem, fields: NSFileProviderItemFields, contents url: URL?,
                    options: NSFileProviderCreateItemOptions, request: NSFileProviderRequest,
                    completionHandler: @escaping (NSFileProviderItem?, NSFileProviderItemFields, Bool, Error?) -> Void) -> Progress {
        completionHandler(nil, [], false, CocoaError(.fileWriteNoPermission))
        return Progress(totalUnitCount: 0)
    }

    func modifyItem(_ item: NSFileProviderItem, baseVersion: NSFileProviderItemVersion,
                    changedFields: NSFileProviderItemFields, contents newContents: URL?,
                    options: NSFileProviderModifyItemOptions, request: NSFileProviderRequest,
                    completionHandler: @escaping (NSFileProviderItem?, NSFileProviderItemFields, Bool, Error?) -> Void) -> Progress {
        completionHandler(nil, [], false, CocoaError(.fileWriteNoPermission))
        return Progress(totalUnitCount: 0)
    }

    func deleteItem(identifier: NSFileProviderItemIdentifier, baseVersion: NSFileProviderItemVersion,
                    options: NSFileProviderDeleteItemOptions, request: NSFileProviderRequest,
                    completionHandler: @escaping (Error?) -> Void) -> Progress {
        completionHandler(CocoaError(.fileWriteNoPermission))
        return Progress(totalUnitCount: 0)
    }
}
