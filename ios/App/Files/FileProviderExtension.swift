import FileProvider
import UniformTypeIdentifiers

/// The kept folders in the Files app, one domain each, and whole servers. iOS holds the copies
/// and sends each change here; FolderSession takes it to the server.
final class FileProviderExtension: NSObject, NSFileProviderReplicatedExtension {
    private let domain: NSFileProviderDomain
    private let session: FolderSession?

    required init(domain: NSFileProviderDomain) {
        self.domain = domain
        session = Self.open(domain)
        super.init()
    }

    private var isServer: Bool { domain.identifier.rawValue.hasPrefix("server-") }

    private static func open(_ domain: NSFileProviderDomain) -> FolderSession? {
        if let place = (try? KeptFolders.shelf())?.read().places.first(where: { $0.domain == domain.identifier.rawValue }) {
            var clients: [String: ServerClient] = [:]
            for storage in place.storages {
                guard let key = SharedKeychain.load(storage.keyName) else { continue }
                clients[storage.name] = ServerClient(server: place.server, token: String(decoding: key, as: UTF8.self), renewed: Self.key(storage.keyName))
            }
            if clients.isEmpty { AppGroup.log.error("server: its keys are gone"); return nil }
            return try? FolderSession(place: place, clients: clients)
        }
        guard let shelf = try? KeptFolders.shelf(), let folder = shelf.read().folder(domain: domain.identifier.rawValue) else {
            AppGroup.log.error("folder: not among the kept ones"); return nil
        }
        guard let key = SharedKeychain.load(folder.keyName) else { AppGroup.log.error("folder: its key is gone"); return nil }
        let client = ServerClient(server: folder.server, token: String(decoding: key, as: UTF8.self), wifiOnly: shelf.read().waitsForWifi(folder.pinId),
                                  renewed: Self.key(folder.keyName))
        return try? FolderSession(folder: folder, client: client)
    }

    /// iOS keeps this process while the app gives the place a new key.
    private static func key(_ name: String) -> () -> String? {
        { SharedKeychain.load(name).map { String(decoding: $0, as: UTF8.self) } }
    }

    func invalidate() {}

    static func translate(_ error: Error) -> NSError {
        switch error {
        case ServerError.refused: return NSFileProviderError(.notAuthenticated) as NSError
        case ServerError.missing: return NSFileProviderError(.noSuchItem) as NSError
        case ServerError.unreachable: return NSFileProviderError(.serverUnreachable) as NSError
        case ServerError.full: return NSFileProviderError(.insufficientQuota) as NSError
        case ServerError.notEmpty: return NSFileProviderError(.directoryNotEmpty) as NSError
        case ServerError.forbidden: return CocoaError(.fileWriteNoPermission) as NSError
        case is CancellationError: return CocoaError(.userCancelled) as NSError
        case let error as CocoaError: return error as NSError
        case let error as NSFileProviderError: return error as NSError
        default:
            AppGroup.log.error("folder: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
            return NSFileProviderError(.serverUnreachable, userInfo: [NSUnderlyingErrorKey: error]) as NSError
        }
    }

    /// Runs one request; cancelling the progress ends it.
    private func run(_ work: @escaping (FolderSession) async throws -> Void, failed: @escaping (NSError) -> Void) -> Progress {
        let progress = Progress(totalUnitCount: 1)
        guard let session else { failed(NSFileProviderError(.notAuthenticated) as NSError); return progress }
        let task = Task {
            do {
                try await work(session)
                progress.completedUnitCount = 1
            } catch { failed(Self.translate(error)) }
        }
        progress.cancellationHandler = { task.cancel() }
        return progress
    }

    private func local(_ id: NSFileProviderItemIdentifier) -> String { id == .rootContainer ? FolderTree.root : id.rawValue }

    func item(for identifier: NSFileProviderItemIdentifier, request: NSFileProviderRequest,
              completionHandler: @escaping (NSFileProviderItem?, Error?) -> Void) -> Progress {
        if identifier == .rootContainer {
            completionHandler(RootItem(name: domain.displayName, takesItems: !isServer), nil)
            return Progress(totalUnitCount: 1)
        }
        if identifier == .trashContainer {
            completionHandler(nil, NSFileProviderError(.noSuchItem))
            return Progress(totalUnitCount: 1)
        }
        return run({ completionHandler(Item(try await $0.item(identifier.rawValue)), nil) }, failed: { completionHandler(nil, $0) })
    }

    private func scratch() throws -> URL {
        guard let manager = NSFileProviderManager(for: domain) else { throw NSFileProviderError(.providerNotFound) }
        return try manager.temporaryDirectoryURL().appendingPathComponent(UUID().uuidString)
    }

    func fetchContents(for itemIdentifier: NSFileProviderItemIdentifier, version requestedVersion: NSFileProviderItemVersion?,
                       request: NSFileProviderRequest, completionHandler: @escaping (URL?, NSFileProviderItem?, Error?) -> Void) -> Progress {
        run({ [self] session in
            let file = try scratch()
            let item = try await session.fetch(itemIdentifier.rawValue, to: file)
            completionHandler(file, Item(item), nil)
        }, failed: { completionHandler(nil, nil, $0) })
    }

    func createItem(basedOn template: NSFileProviderItem, fields: NSFileProviderItemFields, contents url: URL?,
                    options: NSFileProviderCreateItemOptions, request: NSFileProviderRequest,
                    completionHandler: @escaping (NSFileProviderItem?, NSFileProviderItemFields, Bool, Error?) -> Void) -> Progress {
        run({ [self] session in
            let folder = template.contentType?.conforms(to: .folder) == true || template.contentType?.conforms(to: .directory) == true
            // A link has no place on the server; an empty file has no contents to send but is one.
            if template.contentType?.conforms(to: .symbolicLink) == true { throw CocoaError(.featureUnsupported) }
            var contents = url
            if !folder, contents == nil {
                let empty = try scratch()
                FileManager.default.createFile(atPath: empty.path, contents: nil)
                contents = empty
            }
            let item = try await session.create(template.filename, in: local(template.parentItemIdentifier), contents: folder ? nil : contents,
                                                adopt: options.contains(.mayAlreadyExist))
            completionHandler(Item(item), [], false, nil)
        }, failed: { completionHandler(nil, [], false, $0) })
    }

    func modifyItem(_ item: NSFileProviderItem, baseVersion version: NSFileProviderItemVersion, changedFields: NSFileProviderItemFields,
                    contents newContents: URL?, options: NSFileProviderModifyItemOptions, request: NSFileProviderRequest,
                    completionHandler: @escaping (NSFileProviderItem?, NSFileProviderItemFields, Bool, Error?) -> Void) -> Progress {
        run({ [self] session in
            let id = item.itemIdentifier.rawValue
            var now = try await session.item(id)
            var fetch = false
            if changedFields.contains(.contents), let newContents {
                (now, fetch) = try await session.write(id, contents: newContents, base: String(data: version.contentVersion, encoding: .utf8),
                                                       device: AppGroup.say("other_copy", "from this phone", "bu telefondan"))
                // The other copy is a new item the system has not asked for.
                if fetch { try? await NSFileProviderManager(for: domain)?.signalEnumerator(for: .workingSet) }
            }
            if changedFields.contains(.parentItemIdentifier) { now = try await session.move(id, into: local(item.parentItemIdentifier)) }
            if changedFields.contains(.filename) { now = try await session.rename(now.id, to: item.filename) }
            // Dates, tags and the rest stay on this phone.
            completionHandler(Item(now), [], fetch, nil)
        }, failed: { completionHandler(nil, [], false, $0) })
    }

    func deleteItem(identifier: NSFileProviderItemIdentifier, baseVersion version: NSFileProviderItemVersion,
                    options: NSFileProviderDeleteItemOptions, request: NSFileProviderRequest,
                    completionHandler: @escaping (Error?) -> Void) -> Progress {
        AppGroup.log.notice("folder: asked to delete")
        return run({ session in
            do {
                try await session.delete(identifier.rawValue, base: String(data: version.contentVersion, encoding: .utf8),
                                         recursive: options.contains(.recursive))
                completionHandler(nil)
            } catch ServerError.changed {
                // Changed on the server since: it stays, and comes back here.
                completionHandler(NSError.fileProviderErrorForRejectedDeletion(of: Item(try await session.item(identifier.rawValue))))
            }
        }, failed: { completionHandler($0) })
    }

    func enumerator(for containerItemIdentifier: NSFileProviderItemIdentifier, request: NSFileProviderRequest) throws -> NSFileProviderEnumerator {
        // Nothing goes there. Saying "not supported" instead leaves the whole place unreadable in the Files app.
        if containerItemIdentifier == .trashContainer { return NoItems() }
        guard let session else { throw NSFileProviderError(.notAuthenticated) }
        return Enumerator(session, container: containerItemIdentifier == .workingSet ? nil : local(containerItemIdentifier))
    }
}

final class NoItems: NSObject, NSFileProviderEnumerator {
    func invalidate() {}
    func enumerateItems(for observer: NSFileProviderEnumerationObserver, startingAt page: NSFileProviderPage) { observer.finishEnumerating(upTo: nil) }
    func enumerateChanges(for observer: NSFileProviderChangeObserver, from anchor: NSFileProviderSyncAnchor) {
        observer.finishEnumeratingChanges(upTo: anchor, moreComing: false)
    }
    func currentSyncAnchor(completionHandler: @escaping (NSFileProviderSyncAnchor?) -> Void) { completionHandler(NSFileProviderSyncAnchor(Data("0".utf8))) }
}

/// The kept folder itself, or the server with its storages.
final class RootItem: NSObject, NSFileProviderItem {
    private let name: String
    private let takesItems: Bool
    init(name: String, takesItems: Bool) { self.name = name; self.takesItems = takesItems }
    var itemIdentifier: NSFileProviderItemIdentifier { .rootContainer }
    var parentItemIdentifier: NSFileProviderItemIdentifier { .rootContainer }
    var filename: String { name }
    var contentType: UTType { .folder }
    /// Asked of every item, or the system takes none of the folder.
    var itemVersion: NSFileProviderItemVersion {
        NSFileProviderItemVersion(contentVersion: Data("folder".utf8), metadataVersion: Data(name.utf8))
    }
    var capabilities: NSFileProviderItemCapabilities {
        takesItems ? [.allowsReading, .allowsContentEnumerating, .allowsAddingSubItems] : [.allowsReading, .allowsContentEnumerating]
    }
}

final class Item: NSObject, NSFileProviderItem {
    private let item: FolderItem
    init(_ item: FolderItem) { self.item = item }

    var itemIdentifier: NSFileProviderItemIdentifier { NSFileProviderItemIdentifier(item.id) }
    var parentItemIdentifier: NSFileProviderItemIdentifier {
        item.parent == FolderTree.root ? .rootContainer : NSFileProviderItemIdentifier(item.parent)
    }
    var filename: String { item.name }
    var contentType: UTType {
        item.isFolder ? .folder : UTType(filenameExtension: (item.name as NSString).pathExtension) ?? item.mime.flatMap { UTType(mimeType: $0) } ?? .data
    }
    var capabilities: NSFileProviderItemCapabilities {
        if item.isStorage { return [.allowsReading, .allowsContentEnumerating, .allowsAddingSubItems] }
        let every: NSFileProviderItemCapabilities = [.allowsReading, .allowsRenaming, .allowsReparenting, .allowsDeleting]
        return item.isFolder ? every.union([.allowsContentEnumerating, .allowsAddingSubItems]) : every.union(.allowsWriting)
    }
    var itemVersion: NSFileProviderItemVersion {
        NSFileProviderItemVersion(contentVersion: Data(item.isFolder ? "folder".utf8 : item.signature.utf8),
                                  metadataVersion: Data("\(item.parent)/\(item.name)".utf8))
    }
    var documentSize: NSNumber? { item.isFolder ? nil : NSNumber(value: item.size) }
    var contentModificationDate: Date? { item.modified > 0 ? Date(timeIntervalSince1970: Double(item.modified) / 1000) : nil }
}

/// One folder's items, or (container nil) everything: the working set, where
/// iOS learns what changed on the server.
final class Enumerator: NSObject, NSFileProviderEnumerator {
    private static let page = 500
    private let session: FolderSession
    private let container: String?
    private var task: Task<Void, Never>?

    init(_ session: FolderSession, container: String?) {
        self.session = session
        self.container = container
    }

    func invalidate() { task?.cancel() }

    private func mine(_ item: FolderItem) -> Bool { container == nil || item.parent == container || item.id == container }

    func enumerateItems(for observer: NSFileProviderEnumerationObserver, startingAt page: NSFileProviderPage) {
        task = Task {
            do {
                // The initial pages are opaque; the later ones are this enumerator's own numbers.
                let start = Int(String(decoding: page.rawValue, as: UTF8.self)) ?? 0
                if start == 0 { try await session.open(container) }
                let tree = await session.snapshot
                let all = (container.map { tree.children(of: $0) } ?? tree.items.values.sorted { $0.id < $1.id })
                let end = min(start + Self.page, all.count)
                if start < end { observer.didEnumerate(all[start..<end].map(Item.init)) }
                observer.finishEnumerating(upTo: end < all.count ? NSFileProviderPage(Data(String(end).utf8)) : nil)
            } catch { observer.finishEnumeratingWithError(FileProviderExtension.translate(error)) }
        }
    }

    func enumerateChanges(for observer: NSFileProviderChangeObserver, from anchor: NSFileProviderSyncAnchor) {
        task = Task {
            do {
                // The working set is where a whole server's opened folders are looked at again.
                // One storage without an answer: what the others changed is still told, and the error when there is nothing else.
                var failed: Error?
                if let container { try await session.open(container) } else { do { try await session.refresh() } catch { failed = error } }
                let tree = await session.snapshot
                guard let since = Int(String(decoding: anchor.rawValue, as: UTF8.self)), let changes = tree.changes(since: since) else {
                    observer.finishEnumeratingWithError(NSFileProviderError(.syncAnchorExpired)); return
                }
                let updated = changes.updated.filter(mine)
                if let failed, updated.isEmpty, changes.deleted.isEmpty { throw failed }
                if !updated.isEmpty { observer.didUpdate(updated.map(Item.init)) }
                if !changes.deleted.isEmpty { observer.didDeleteItems(withIdentifiers: changes.deleted.map { NSFileProviderItemIdentifier($0) }) }
                observer.finishEnumeratingChanges(upTo: Self.anchor(tree), moreComing: false)
            } catch { observer.finishEnumeratingWithError(FileProviderExtension.translate(error)) }
        }
    }

    func currentSyncAnchor(completionHandler: @escaping (NSFileProviderSyncAnchor?) -> Void) {
        Task { completionHandler(Self.anchor(await session.snapshot)) }
    }

    private static func anchor(_ tree: FolderTree) -> NSFileProviderSyncAnchor { NSFileProviderSyncAnchor(Data(String(tree.rev).utf8)) }
}
