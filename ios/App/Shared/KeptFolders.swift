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
    /// It gets a new key once its account is open: the person signed out, or in again.
    var again: Bool?

    func isStale(now: Date = Date()) -> Bool { status == "syncing" && (since ?? 0) + 60 < now.timeIntervalSince1970 }

    var domain: String { "folder-\(pinId)" }
    var keyName: String { "folder.\(pinId)" }
    var name: String { ServerPath.name(path) }
}

/// An account's whole server as one place in the Files app, listed as it is
/// browsed. A key is held to one storage, so there is one for each.
struct ServerPlace: Codable, Equatable {
    struct Storage: Codable, Equatable {
        var name: String
        var keyName: String
        var keyId: Int64?
    }
    var number: Int
    var account: String
    var server: String
    var storages: [Storage] = []

    var domain: String { "server-\(number)" }
    /// The account's name for the page is `server|email` (src/account.ts keyOf).
    var email: String { account.split(separator: "|").last.map(String.init) ?? account }
}

/// The folders kept on this phone, shared by the app and the Files extension.
struct KeptFolders: Codable {
    var next = 1
    var folders: [KeptFolder] = []
    /// "Wi-Fi only" for kept folders, uploads and the backup.
    var wifiOnly = false
    /// "Sync now" goes over any network: until when (seconds since the epoch), by folder.
    var hurried: [Int: Double] = [:]
    /// Optional, as every field added after the first release must be: a book
    /// written before it would not be read at all, and its folders forgotten.
    private var servers: [ServerPlace]?
    var places: [ServerPlace] { servers ?? [] }

    mutating func place(account: String, server: String) -> ServerPlace {
        if let same = places.first(where: { $0.account == account }) { return same }
        let place = ServerPlace(number: next, account: account, server: server)
        next += 1
        servers = places + [place]
        return place
    }

    mutating func put(_ place: ServerPlace) { servers = places.map { $0.number == place.number ? place : $0 } }
    mutating func dropPlace(_ number: Int) { servers = places.filter { $0.number != number } }

    enum Outcome: Equatable {
        case already(Int)
        case covered(String)
        /// `absorbed`: folders inside the new one, which it keeps from now on.
        case kept(KeptFolder, absorbed: [KeptFolder])
    }

    static func shelf(in folder: URL? = nil) throws -> Shelf<KeptFolders> {
        try Shelf("folders", empty: KeptFolders(), in: folder)
    }

    /// Not known now: nothing goes over a paid network.
    static var wifiOnly: Bool { (try? shelf().current().wifiOnly) ?? true }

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

    /// The person signed in, which can be after the server ended every key this phone had.
    mutating func signedIn(_ account: String) {
        for at in folders.indices where folders[at].account == account { folders[at].again = true }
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

/// Counts the sign-outs of each account since the app started. Work that asks
/// the server something for an account takes the count first and writes down
/// what it got through `keep`: a sign-out takes away what was written before
/// it, and nothing is written during it or after.
final class SignOuts: @unchecked Sendable {
    static let shared = SignOuts()
    struct Gone: Error {}

    private let lock = NSLock()
    private var counts: [String: Int] = [:]
    /// Sign-outs going on now.
    private var leaving: [String: Int] = [:]

    func count(_ account: String) -> Int {
        lock.lock()
        defer { lock.unlock() }
        return counts[account] ?? 0
    }

    /// The account's things are taken away from now on, until `end`.
    func begin(_ account: String) {
        lock.lock()
        defer { lock.unlock() }
        counts[account, default: 0] += 1
        leaving[account, default: 0] += 1
    }

    func end(_ account: String) {
        lock.lock()
        defer { lock.unlock() }
        counts[account, default: 0] += 1
        leaving[account, default: 0] -= 1
    }

    /// Takes something away while no `keep` writes.
    func alone<T>(_ work: () throws -> T) rethrows -> T {
        lock.lock()
        defer { lock.unlock() }
        return try work()
    }

    /// Throws `Gone`, with `work` not done, when the person signed out since. A sign-out waits for `work`.
    func keep<T>(_ account: String, since: Int, _ work: () throws -> T) throws -> T {
        lock.lock()
        defer { lock.unlock() }
        guard leaving[account, default: 0] == 0, counts[account, default: 0] == since else { throw Gone() }
        return try work()
    }
}
