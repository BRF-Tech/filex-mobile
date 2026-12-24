import Foundation

/// One item of a kept folder, under an identifier that survives a rename.
struct FolderItem: Codable, Equatable {
    var id: String
    var parent: String
    var name: String
    var isFolder: Bool
    var size: Int64
    var modified: Int64
    var mime: String?
    /// The server's number for it, when it has one.
    var node: Int64?
    /// The tree's revision this item last changed in.
    var rev: Int

    var signature: String { "\(size):\(modified)" }
    /// A storage of a whole server: it can be opened, not renamed, moved or deleted.
    static let storage = "filex/storage"
    var isStorage: Bool { mime == Self.storage }
}

/// What the server had in a kept folder when it was last listed. The Files app
/// asks "what changed since": each listing that differs makes a new revision,
/// and a deleted item leaves a stone with the revision it went in.
struct FolderTree: Codable {
    static let root = "root"
    private static let stones = 5000

    private(set) var rev = 1
    private(set) var items: [String: FolderItem] = [:]
    private var gone: [String: Int] = [:]
    /// Changes older than this are no longer known.
    private var floor = 0
    /// The server's change cursor for the listing this holds.
    var cursor: String?
    var listed = false
    /// The contents this phone last had from the server: signature and SHA-256.
    var held: [String: String] = [:]
    /// Of a whole server: when each folder was last opened, and the change
    /// cursor of each storage. Optional: older files do not have them.
    var seen: [String: Double]?
    var cursors: [String: String]?

    func item(_ id: String) -> FolderItem? { items[id] }
    func children(of id: String) -> [FolderItem] { items.values.filter { $0.parent == id }.sorted { $0.name < $1.name } }
    func child(of id: String, named name: String) -> FolderItem? { items.values.first { $0.parent == id && $0.name == name } }
    var bytes: Int64 { items.values.reduce(0) { $0 + ($1.isFolder ? 0 : $1.size) } }

    /// The path inside the folder, "" for the folder itself; nil for an unknown item.
    func path(of id: String) -> String? {
        var parts: [String] = []
        var at = id
        while at != Self.root {
            guard let item = items[at], parts.count < 512 else { return nil }
            parts.append(item.name)
            at = item.parent
        }
        return parts.reversed().joined(separator: "/")
    }

    /// Takes a whole listing: `files` by their path inside the folder. True when anything differs.
    @discardableResult
    mutating func replace(with files: [String: ServerFile]) -> Bool {
        var byPath: [String: String] = [:]
        var byNode: [Int64: String] = [:]
        for item in items.values {
            if let path = path(of: item.id) { byPath[path] = item.id }
            if let node = item.node { byNode[node] = item.id }
        }
        var next: [String: FolderItem] = [:]
        var ids: [String: String] = ["": Self.root]
        // Parents first, so every item finds the identifier of the folder it is in.
        for path in files.keys.sorted(by: { ($0.split(separator: "/").count, $0) < ($1.split(separator: "/").count, $1) }) {
            guard let file = files[path], let parent = ids[(path as NSString).deletingLastPathComponent] else { continue }
            var known = file.node.flatMap { byNode[$0] }
            if known == nil, let there = byPath[path], let old = items[there], old.isFolder == file.isFolder,
               old.node == nil || file.node == nil { known = there }
            if let id = known, next[id] != nil || items[id]?.isFolder != file.isFolder { known = nil }
            var id = known ?? file.node.map { "n\($0)" } ?? "p" + UUID().uuidString
            if known == nil, next[id] != nil || items[id] != nil { id = "p" + UUID().uuidString }
            ids[path] = id
            var item = FolderItem(id: id, parent: parent, name: file.name, isFolder: file.isFolder,
                                  size: file.isFolder ? 0 : file.size, modified: file.modified, mime: file.mime,
                                  node: file.node ?? items[id]?.node, rev: 0)
            if let old = items[id] {
                item.rev = old.rev
                // A folder's date moves with what is in it; that is not a change of the folder.
                if item.isFolder { item.modified = old.modified }
            }
            next[id] = item
        }
        let changed = next.values.filter { $0 != items[$0.id] }.map(\.id)
        let deleted = items.keys.filter { next[$0] == nil }
        listed = true
        guard !changed.isEmpty || !deleted.isEmpty else { return false }
        rev += 1
        for id in changed { next[id]?.rev = rev; gone[id] = nil }
        for id in deleted { gone[id] = rev }
        items = next
        if gone.count > Self.stones {
            let kept = gone.sorted { $0.value > $1.value }.prefix(Self.stones)
            floor = max(floor, kept.last?.value ?? rev)
            gone = Dictionary(uniqueKeysWithValues: kept.map { ($0.key, $0.value) })
        }
        return true
    }

    /// What changed after revision `since`; nil when that is too long ago to know.
    func changes(since: Int) -> (updated: [FolderItem], deleted: [String])? {
        guard since >= floor, since <= rev else { return nil }
        return (items.values.filter { $0.rev > since }, gone.filter { $0.value > since }.map(\.key))
    }
}
