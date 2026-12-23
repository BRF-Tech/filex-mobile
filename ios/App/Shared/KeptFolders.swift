import CryptoKit
import Foundation

/// A server folder kept on this phone. Its key is in the shared Keychain.
struct KeptFolder: Codable, Equatable {
    var pinId: Int
    var account: String
    var server: String
    var path: String
    /// The number the server lists its key under.
    var keyId: Int64?
    /// idle, queued, syncing, error, remote_missing, auth_required (src/native.ts FolderPin).
    var status = "queued"
    var lastSync: Int64?
    /// When "syncing" began: iOS may stop the extension in the middle of it.
    var since: Double?

    func isStale(now: Date = Date()) -> Bool { status == "syncing" && (since ?? 0) + 60 < now.timeIntervalSince1970 }

    var domain: String { "folder-\(pinId)" }
    var keyName: String { "folder.\(pinId)" }
    var name: String { ServerPath.name(path) }
}

/// The folders kept on this phone, shared by the app and the Files extension.
struct KeptFolders: Codable {
    var next = 1
    var folders: [KeptFolder] = []
    /// "Wi-Fi only" for kept folders, uploads and the backup.
    var wifiOnly = false
    /// "Sync now" goes over any network: until when (seconds since the epoch), by folder.
    var hurried: [Int: Double] = [:]

    enum Outcome: Equatable {
        case already(Int)
        case covered(String)
        /// `absorbed`: folders inside the new one, which it keeps from now on.
        case kept(KeptFolder, absorbed: [KeptFolder])
    }

    static func shelf(in folder: URL? = nil) throws -> Shelf<KeptFolders> {
        try Shelf("folders", empty: KeptFolders(), in: folder)
    }

    static var wifiOnly: Bool { (try? shelf().read().wifiOnly) ?? false }

    mutating func hurry(_ pinId: Int, now: Date = Date()) { hurried[pinId] = now.timeIntervalSince1970 + 600 }
    func waitsForWifi(_ pinId: Int, now: Date = Date()) -> Bool { wifiOnly && (hurried[pinId] ?? 0) < now.timeIntervalSince1970 }

    func folder(domain: String) -> KeptFolder? { folders.first { $0.domain == domain } }

    mutating func keep(account: String, server: String, path: String) -> Outcome {
        let mine = folders.filter { $0.account == account }
        if let same = mine.first(where: { $0.path == path }) { return .already(same.pinId) }
        if let outer = mine.first(where: { ServerPath.contains($0.path, path) }) { return .covered(outer.path) }
        let inner = mine.filter { ServerPath.contains(path, $0.path) }
        let folder = KeptFolder(pinId: next, account: account, server: server, path: path)
        next += 1
        folders.append(folder)
        return .kept(folder, absorbed: inner)
    }

    mutating func drop(_ pinId: Int) {
        folders.removeAll { $0.pinId == pinId }
        hurried[pinId] = nil
    }

    mutating func edit(_ pinId: Int, _ change: (inout KeptFolder) -> Void) {
        guard let at = folders.firstIndex(where: { $0.pinId == pinId }) else { return }
        change(&folders[at])
    }
}

/// The name the server lists a key of this phone under.
enum KeyLabel {
    static func make(_ what: String, device: String, folder: String) -> String {
        "filex iOS \(what) - \(device) - " + (folder.count > 120 ? "…" + folder.suffix(119) : folder)
    }
}
