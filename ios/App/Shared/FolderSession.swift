import Foundation

/// One kept folder against its server: the listing, and each change made in
/// the Files app. It knows nothing of File Provider, so it is tested on its own.
actor FolderSession {
    let folder: KeptFolder
    private let client: ServerClient
    private let shelf: Shelf<FolderTree>
    private let folders: Shelf<KeptFolders>
    private var tree: FolderTree
    private var walk: Task<Bool, Error>?
    /// Changes going on now, and a count that moves when one ends: a listing
    /// read across a change may miss it, and is read again.
    private var changing = 0
    private var changes = 0

    init(folder: KeptFolder, client: ServerClient, in home: URL? = nil) throws {
        self.folder = folder
        self.client = client
        shelf = try Self.shelf(folder.pinId, in: home)
        folders = try KeptFolders.shelf(in: home)
        tree = shelf.read()
    }

    static func shelf(_ pinId: Int, in home: URL? = nil) throws -> Shelf<FolderTree> {
        try Shelf("tree-\(pinId)", empty: FolderTree(), in: home)
    }

    var snapshot: FolderTree { tree }

    private func remote(_ id: String) throws -> String {
        guard let path = tree.path(of: id) else { throw ServerError.missing }
        return path.isEmpty ? folder.path : ServerPath.join(folder.path, path)
    }

    // --- listing --------------------------------------------------------

    /// Lists the folder again when the server says something changed (or cannot
    /// say). True when the listing differs. A listing that fails part way
    /// changes nothing: a missing answer is never read as a deletion.
    @discardableResult
    func refresh(force: Bool = false) async throws -> Bool {
        if let walk { return try await walk.value }
        let task = Task { try await self.relist(force: force) }
        walk = task
        defer { walk = nil }
        return try await task.value
    }

    private func relist(force: Bool) async throws -> Bool {
        note { $0.status = "syncing"; $0.since = Date().timeIntervalSince1970 }
        do {
            for turn in 0..<5 {
                if turn > 0 { try await Task.sleep(nanoseconds: 1_000_000_000) }
                if let changed = try await relistOnce(force: force) { return changed }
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
    private func relistOnce(force: Bool) async throws -> Bool? {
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
                        group.addTask { [client] in (inside, try await client.list(path)) }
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
        try shelf.change { $0 = tree }
        finished()
        return changed
    }

    private func finished() {
        note { $0.status = "idle"; $0.lastSync = Int64(Date().timeIntervalSince1970 * 1000) }
    }

    private func note(_ change: (inout KeptFolder) -> Void) {
        try? folders.change { $0.edit(folder.pinId, change) }
    }

    private func making<T>(_ work: () async throws -> T) async throws -> T {
        changing += 1
        defer { changing -= 1; changes += 1 }
        return try await work()
    }

    /// Lists the folder of one item again, after a change made here.
    private func reread(_ ids: [String]) async throws {
        var files: [String: ServerFile] = [:]
        for item in tree.items.values {
            guard let path = tree.path(of: item.id) else { continue }
            files[path] = ServerFile(path: "", name: item.name, isFolder: item.isFolder, size: item.size,
                                     modified: item.modified, node: item.node, mime: item.mime)
        }
        for id in ids {
            guard let inside = tree.path(of: id) else { continue }
            let prefix = inside.isEmpty ? "" : inside + "/"
            let now = try await client.list(inside.isEmpty ? folder.path : ServerPath.join(folder.path, inside))
            let names = Set(now.map(\.name))
            for path in files.keys where path.hasPrefix(prefix) {
                let first = path.dropFirst(prefix.count).split(separator: "/").first.map(String.init) ?? ""
                if !names.contains(first) { files[path] = nil }
            }
            for file in now where ServerPath.validName(file.name) { files[prefix + file.name] = file }
        }
        tree.replace(with: files)
        try shelf.change { $0 = tree }
    }

    // --- what the Files app asks ----------------------------------------

    func item(_ id: String) async throws -> FolderItem {
        if !tree.listed { try await refresh() }
        guard let item = tree.item(id) else { throw ServerError.missing }
        return item
    }

    func fetch(_ id: String, to target: URL) async throws -> FolderItem {
        let item = try await item(id)
        try await client.download(remote(id), to: target)
        try hold(item, target)
        return item
    }

    private func hold(_ item: FolderItem, _ contents: URL) throws {
        tree.held[item.id] = item.signature + " " + (try ServerClient.sha256(contents))
        tree.held = tree.held.filter { tree.item($0.key) != nil }
        try shelf.change { $0 = tree }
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
        let into = try remote(parent)
        let there = try await client.list(into)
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
        let into = try remote(item.parent)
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
        try await client.rename(remote(id), to: name)
        try await reread([item.parent])
        return try found(id, name, in: item.parent)
    }

    func move(_ id: String, into parent: String) async throws -> FolderItem {
        try await making { try await moveNow(id, into: parent) }
    }

    private func moveNow(_ id: String, into parent: String) async throws -> FolderItem {
        let item = try await item(id)
        if item.parent == parent { return item }
        try await client.move(remote(id), into: remote(parent))
        try await reread([item.parent, parent])
        return try found(id, item.name, in: parent)
    }

    /// `base`: the version the person deleted. A file the server has changed since stays.
    func delete(_ id: String, base: String?, recursive: Bool) async throws {
        try await making { try await deleteNow(id, base: base, recursive: recursive) }
    }

    private func deleteNow(_ id: String, base: String?, recursive: Bool) async throws {
        guard let item = tree.item(id) else { return }
        let path = try remote(id)
        let now = try await client.list(remote(item.parent)).first { $0.name == item.name }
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
