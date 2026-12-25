import Foundation

/// One place of the Files app against its server, a kept folder or a whole
/// server: the listing, and each change made in the Files app. A kept folder is
/// listed to the bottom, a whole server one folder at a time as it is opened. It knows nothing of File Provider, so it is tested on its own.
actor FolderSession {
    private enum Scope {
        case folder(KeptFolder, ServerClient)
        /// A client for each storage, by its name.
        case server([String: ServerClient])
    }
    private let scope: Scope
    /// Folders of a whole server that are looked at again for changes.
    private static let watched = 60
    /// Listings by the order they were asked for: one that comes back late does
    /// not undo what a later one said.
    private var asked = 0
    private var applied: [String: Int] = [:]
    private let shelf: Shelf<FolderTree>
    private let folders: Shelf<KeptFolders>
    private var tree: FolderTree
    private var walk: Task<Bool, Error>?
    /// Changes going on now, and a count that moves when one ends: a listing
    /// read across a change may miss it, and is read again.
    private var changing = 0
    private var changes = 0

    init(folder: KeptFolder, client: ServerClient, in home: URL? = nil) throws {
        scope = .folder(folder, client)
        shelf = try Self.shelf(folder.pinId, in: home)
        folders = try KeptFolders.shelf(in: home)
        tree = try shelf.current()
    }

    init(place: ServerPlace, clients: [String: ServerClient], in home: URL? = nil) throws {
        scope = .server(clients)
        shelf = try Self.shelf(place, in: home)
        folders = try KeptFolders.shelf(in: home)
        tree = try shelf.current()
    }

    static func shelf(_ place: ServerPlace, in home: URL? = nil) throws -> Shelf<FolderTree> {
        try Shelf("tree-" + place.domain, empty: FolderTree(), in: home)
    }

    static func shelf(_ pinId: Int, in home: URL? = nil) throws -> Shelf<FolderTree> {
        try Shelf("tree-\(pinId)", empty: FolderTree(), in: home)
    }

    var snapshot: FolderTree { tree }

    /// Where an item is on the server, and with which key it is reached.
    private func remote(_ id: String) throws -> (client: ServerClient, path: String) {
        guard let inside = tree.path(of: id) else { throw ServerError.missing }
        switch scope {
        case .folder(let folder, let client): return (client, inside.isEmpty ? folder.path : ServerPath.join(folder.path, inside))
        case .server(let clients):
            // The place itself holds the storages and nothing else.
            guard !inside.isEmpty else { throw ServerError.forbidden }
            let parts = inside.split(separator: "/", maxSplits: 1).map(String.init)
            guard let client = clients[parts[0]] else { throw ServerError.missing }
            return (client, parts[0] + "://" + (parts.count > 1 ? parts[1] : ""))
        }
    }

    /// What a folder has now. ⚠ An encrypted one takes nothing from here: only
    /// the page holds its key, and a plain file would lie open in it.
    private func writable(_ id: String) async throws -> (client: ServerClient, path: String, there: [ServerFile]) {
        let (client, path) = try remote(id)
        let folder = try await client.look(path)
        if folder.encrypted { throw ServerError.forbidden }
        return (client, path, folder.files)
    }

    // --- listing --------------------------------------------------------

    /// Lists the folder again when the server says something changed (or cannot
    /// say). True when the listing differs. A listing that fails part way
    /// changes nothing: a missing answer is never read as a deletion.
    @discardableResult
    func refresh(force: Bool = false) async throws -> Bool {
        if let walk { return try await walk.value }
        let task = Task {
            switch self.scope {
            case .folder(let folder, let client): return try await self.relist(folder, client, force: force)
            case .server(let clients): return try await self.lookAgain(clients, force: force)
            }
        }
        walk = task
        defer { walk = nil }
        return try await task.value
    }

    /// Before one folder (nil: everything known) is shown in the Files app.
    func open(_ id: String?) async throws {
        guard case .server(let clients) = scope else { _ = try await refresh(); return }
        try setStorages(clients)
        if let id, id != FolderTree.root { try await reread([id]) }
    }

    /// The storages are the place's first level; the app says which there are.
    private func setStorages(_ clients: [String: ServerClient]) throws {
        let there = Set(tree.children(of: FolderTree.root).map(\.name))
        guard !tree.listed || there != Set(clients.keys) else { return }
        var files = known().filter { clients[$0.key.split(separator: "/").first.map(String.init) ?? ""] != nil }
        for name in clients.keys where files[name] == nil {
            files[name] = ServerFile(path: "", name: name, isFolder: true, size: 0, modified: 0, node: nil, mime: FolderItem.storage)
        }
        tree.replace(with: files)
        try shelf.put(tree)
    }

    /// A whole server is never walked: the folders opened last are listed
    /// again where their storage says something changed. A storage that does
    /// not answer holds up no other; its error is told once they are through.
    private func lookAgain(_ clients: [String: ServerClient], force: Bool) async throws -> Bool {
        try setStorages(clients)
        let before = tree.rev
        let opened = (tree.seen ?? [:]).sorted { $0.value > $1.value }.prefix(Self.watched).map(\.key)
        var failed: Error?
        for (name, client) in clients {
            do {
                let answer = try await client.changes(name + "://", since: tree.cursors?[name])
                if force || answer?.changed != false || tree.cursors?[name] == nil {
                    try await reread(opened.filter { tree.path(of: $0)?.split(separator: "/").first.map(String.init) == name }, marking: false)
                }
                // The cursor from before the listings: a change during them is seen next time.
                var cursors = tree.cursors ?? [:]
                cursors[name] = answer?.cursor
                tree.cursors = cursors
            } catch {
                if error is CancellationError || Task.isCancelled { throw error }
                failed = failed ?? error
            }
        }
        try shelf.put(tree)
        if let failed { throw failed }
        return tree.rev != before
    }

    private func relist(_ folder: KeptFolder, _ client: ServerClient, force: Bool) async throws -> Bool {
        note { $0.status = "syncing"; $0.since = Date().timeIntervalSince1970 }
        do {
            for turn in 0..<5 {
                if turn > 0 { try await Task.sleep(nanoseconds: 1_000_000_000) }
                if let changed = try await relistOnce(folder, client, force: force) { return changed }
            }
            throw ServerError.unreachable
        } catch {
            note {
                switch error as? ServerError {
                case .refused?: $0.status = "auth_required"
                case .missing?: $0.status = "remote_missing"
                case .unreachable?: $0.status = "queued"
                default: $0.status = "error"
                }
            }
            throw error
        }
    }

    /// Nil when a change made here crossed the listing.
    private func relistOnce(_ folder: KeptFolder, _ client: ServerClient, force: Bool) async throws -> Bool? {
        let before = changes
        let answer = try await client.changes(folder.path, since: tree.cursor)
        if !force, tree.listed, let answer, !answer.changed, tree.cursor != nil {
            tree.cursor = answer.cursor
            finished()
            return false
        }
        var found: [String: ServerFile] = [:]
        var level = [""]
        while !level.isEmpty {
            var below: [String] = []
            for start in stride(from: 0, to: level.count, by: 6) {
                let batch = Array(level[start..<min(start + 6, level.count)])
                try await withThrowingTaskGroup(of: (String, [ServerFile]).self) { group in
                    for inside in batch {
                        let path = inside.isEmpty ? folder.path : ServerPath.join(folder.path, inside)
                        group.addTask { (inside, try await client.list(path)) }
                    }
                    for try await (inside, files) in group {
                        for file in files where ServerPath.validName(file.name) {
                            let path = inside.isEmpty ? file.name : inside + "/" + file.name
                            found[path] = file
                            if file.isFolder { below.append(path) }
                        }
                    }
                }
            }
            level = below
        }
        guard changing == 0, changes == before else { return nil }
        // The cursor from before the walk: a change during it is seen next time.
        let changed = tree.replace(with: found)
        tree.cursor = answer?.cursor
        try shelf.put(tree)
        finished()
        return changed
    }

    private func finished() {
        note { $0.status = "idle"; $0.lastSync = Int64(Date().timeIntervalSince1970 * 1000) }
    }

    private func note(_ change: (inout KeptFolder) -> Void) {
        guard case .folder(let folder, _) = scope else { return }
        try? folders.change { $0.edit(folder.pinId, change) }
    }

    private func making<T>(_ work: () async throws -> T) async throws -> T {
        changing += 1
        defer { changing -= 1; changes += 1 }
        return try await work()
    }

    private func known() -> [String: ServerFile] {
        var files: [String: ServerFile] = [:]
        for item in tree.items.values {
            guard let path = tree.path(of: item.id) else { continue }
            files[path] = ServerFile(path: "", name: item.name, isFolder: item.isFolder, size: item.size,
                                     modified: item.modified, node: item.node, mime: item.mime)
        }
        return files
    }

    /// Lists single folders again: after a change made here, or as they are
    /// opened. One that is gone is left to the listing of the folder it was in.
    private func reread(_ ids: [String], marking: Bool = true) async throws {
        var found: [(id: String, order: Int, files: [ServerFile])] = []
        for start in stride(from: 0, to: ids.count, by: 6) {
            try await withThrowingTaskGroup(of: (String, Int, [ServerFile]?).self) { group in
                for id in ids[start..<min(start + 6, ids.count)] {
                    guard let (client, path) = try? remote(id) else { continue }
                    asked += 1
                    let order = asked, alone = ids.count == 1
                    group.addTask {
                        do {
                            let folder = try await client.look(path)
                            return (id, order, folder.encrypted ? [] : folder.files)
                        } catch ServerError.missing where !alone { return (id, order, nil) }
                    }
                }
                for try await (id, order, files) in group { if let files { found.append((id, order, files)) } }
            }
        }
        // From here on nothing waits: another listing cannot come between.
        for (id, order, now) in found where applied[id, default: 0] < order {
            applied[id] = order
            guard let inside = tree.path(of: id) else { continue }
            var files = known()
            let prefix = inside.isEmpty ? "" : inside + "/"
            let names = Set(now.map(\.name))
            // What was renamed or moved (the server's number for it is the same) leaves
            // its old place, also when that one is listed later: known twice, it could
            // come out under another identifier. A folder takes what is known of it along.
            let nodes = Dictionary(grouping: tree.items.values.filter { $0.node != nil }, by: \.node)
            for file in now where file.node != nil && ServerPath.validName(file.name) {
                for old in nodes[file.node] ?? [] where old.isFolder == file.isFolder {
                    guard let from = tree.path(of: old.id), from != prefix + file.name else { continue }
                    if file.isFolder {
                        for (path, one) in files where path.hasPrefix(from + "/") {
                            files[path] = nil
                            files[prefix + file.name + path.dropFirst(from.count)] = one
                        }
                    }
                    files[from] = nil
                    files[prefix + file.name] = file
                }
            }
            for path in files.keys where path.hasPrefix(prefix) {
                let first = path.dropFirst(prefix.count).split(separator: "/").first.map(String.init) ?? ""
                if !names.contains(first) { files[path] = nil }
            }
            for file in now where ServerPath.validName(file.name) { files[prefix + file.name] = file }
            tree.replace(with: files)
            if marking, case .server = scope {
                var seen = (tree.seen ?? [:]).filter { tree.item($0.key) != nil }
                seen[id] = Date().timeIntervalSince1970
                tree.seen = seen
            }
        }
        try shelf.put(tree)
    }

    // --- what the Files app asks ----------------------------------------

    func item(_ id: String) async throws -> FolderItem {
        if !tree.listed { try await refresh() }
        guard let item = tree.item(id) else { throw ServerError.missing }
        return item
    }

    func fetch(_ id: String, to target: URL) async throws -> FolderItem {
        let item = try await item(id)
        let (client, path) = try remote(id)
        try await client.download(path, to: target)
        try hold(item, target)
        return item
    }

    private func hold(_ item: FolderItem, _ contents: URL) throws {
        tree.held[item.id] = item.signature + " " + (try ServerClient.sha256(contents))
        tree.held = tree.held.filter { tree.item($0.key) != nil }
        try shelf.put(tree)
    }

    /// A new file or folder. A name taken on the server meanwhile gets a number;
    /// `adopt` (the system found it on disk after losing its state) takes the
    /// server's own when it is the same.
    func create(_ name: String, in parent: String, contents: URL?, adopt: Bool) async throws -> FolderItem {
        try await making { try await createNow(name, in: parent, contents: contents, adopt: adopt) }
    }

    private func createNow(_ name: String, in parent: String, contents: URL?, adopt: Bool) async throws -> FolderItem {
        guard ServerPath.validName(name) else { throw CocoaError(.fileWriteInvalidFileName) }
        if !tree.listed { try await refresh() }
        let (client, into, there) = try await writable(parent)
        guard let contents else {
            if !there.contains(where: { $0.name == name && $0.isFolder }) { try await client.makeFolder(name, in: into) }
            return try await landed(name, in: parent)
        }
        let size = (try? FileManager.default.attributesOfItem(atPath: contents.path)[.size] as? NSNumber)?.int64Value ?? 0
        if adopt, there.contains(where: { $0.name == name && !$0.isFolder && $0.size == size }) {
            return try await landed(name, in: parent)
        }
        for n in 1...50 {
            let candidate = n == 1 ? name : ServerPath.numbered(name, n)
            if there.contains(where: { $0.name == candidate }) { continue }
            do {
                try await client.upload(contents, as: candidate, into: into, expect: "none")
                return try await landed(candidate, in: parent)
            } catch ServerError.changed { continue }
        }
        throw ServerError.changed
    }

    /// New contents for `base` (its signature). When the server's file is no
    /// longer that one, both stay: this phone's goes beside it under a name of
    /// its own, and the answer says to fetch the server's.
    func write(_ id: String, contents: URL, base: String?, device: String) async throws -> (item: FolderItem, fetch: Bool) {
        try await making { try await writeNow(id, contents: contents, base: base, device: device) }
    }

    private func writeNow(_ id: String, contents: URL, base: String?, device: String) async throws -> (item: FolderItem, fetch: Bool) {
        let item = try await item(id)
        let (client, into) = try remote(item.parent)
        // The system hands a file back that nobody changed when it lost track of
        // its own copy: the server needs no new version of the same bytes.
        if base == nil || base == item.signature, tree.held[id] == item.signature + " " + (try ServerClient.sha256(contents)) { return (item, false) }
        do {
            try await client.upload(contents, as: item.name, into: into, expect: base ?? item.signature)
            let now = try await landed(item.name, in: item.parent)
            try hold(now, contents)
            return (now, false)
        } catch ServerError.changed {
            let ns = item.name as NSString
            let ext = ns.pathExtension.isEmpty ? "" : "." + ns.pathExtension
            let copy = "\(ns.deletingPathExtension) (\(device))\(ext)"
            _ = try await createNow(copy, in: item.parent, contents: contents, adopt: false)
            guard let now = tree.item(id) else { throw ServerError.missing }
            return (now, true)
        }
    }

    func rename(_ id: String, to name: String) async throws -> FolderItem {
        try await making { try await renameNow(id, to: name) }
    }

    private func renameNow(_ id: String, to name: String) async throws -> FolderItem {
        guard ServerPath.validName(name) else { throw CocoaError(.fileWriteInvalidFileName) }
        let item = try await item(id)
        if item.name == name { return item }
        if item.isStorage { throw ServerError.forbidden }
        let (client, path) = try remote(id)
        try await client.rename(path, to: name)
        try await reread([item.parent])
        return try found(id, name, in: item.parent)
    }

    func move(_ id: String, into parent: String) async throws -> FolderItem {
        try await making { try await moveNow(id, into: parent) }
    }

    private func moveNow(_ id: String, into parent: String) async throws -> FolderItem {
        let item = try await item(id)
        if item.parent == parent { return item }
        if item.isStorage { throw ServerError.forbidden }
        let (client, path) = try remote(id), target = try await writable(parent)
        // A key reaches one storage: the server cannot move between two of them for it.
        guard client === target.client else { throw CocoaError(.featureUnsupported) }
        try await client.move(path, into: target.path)
        try await reread([item.parent, parent])
        return try found(id, item.name, in: parent)
    }

    /// `base`: the version the person deleted. A file the server has changed since stays.
    func delete(_ id: String, base: String?, recursive: Bool) async throws {
        try await making { try await deleteNow(id, base: base, recursive: recursive) }
    }

    private func deleteNow(_ id: String, base: String?, recursive: Bool) async throws {
        guard let item = tree.item(id) else { return }
        if item.isStorage { throw ServerError.forbidden }
        let (client, path) = try remote(id)
        let now = try await client.list(remote(item.parent).path).first { $0.name == item.name }
        guard let now else { return try await reread([item.parent]) }
        if !item.isFolder, let base, now.signature != base {
            try await reread([item.parent])
            throw ServerError.changed
        }
        if item.isFolder, !recursive, try await !client.list(path).isEmpty { throw ServerError.notEmpty }
        try await client.delete(path)
        try await reread([item.parent])
    }

    private func landed(_ name: String, in parent: String) async throws -> FolderItem {
        try await reread([parent])
        guard let item = tree.child(of: parent, named: name) else { throw ServerError.missing }
        return item
    }

    private func found(_ id: String, _ name: String, in parent: String) throws -> FolderItem {
        if let item = tree.item(id), item.parent == parent { return item }
        guard let item = tree.child(of: parent, named: name) else { throw ServerError.missing }
        return item
    }
}
