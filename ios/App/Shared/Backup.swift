import Foundation
import SQLite3

/// One account's camera-roll backup (src/native.ts BackupSettings). Its key is
/// in the shared Keychain and reaches the backup folder only.
struct BackupAccount: Codable, Equatable {
    var account: String
    var server: String
    var folder: String
    var keyId: Int64?
    var enabled = true
    var wifiOnly = true
    var chargingOnly = false
    var includeVideos = false
    var lastRun: Int64?
    /// "idle", "waiting" or "error"; "running" is known only to the process that runs it.
    var state = "idle"
    /// The server takes the draft the system's own uploader speaks.
    var resumable = false
    /// Keys the server has not ended yet, and nothing here uses.
    var left: [LeftKey]?

    /// `name`: its place in the Keychain.
    struct LeftKey: Codable, Equatable { var name: String; var id: Int64? }

    /// The server in the account's name, `server|email`.
    static func server(of account: String) -> String { account.range(of: "|", options: .backwards).map { String(account[..<$0.lowerBound]) } ?? "" }
    var keyName: String { "backup." + PushKeys.name(account).dropFirst("push.".count) }
}

struct BackupBook: Codable {
    var accounts: [BackupAccount] = []

    static func shelf(in home: URL? = nil) throws -> Shelf<BackupBook> { try Shelf("backup", empty: BackupBook(), in: home) }
    subscript(account: String) -> BackupAccount? { accounts.first { $0.account == account } }

    mutating func put(_ entry: BackupAccount) {
        accounts.removeAll { $0.account == entry.account }
        accounts.append(entry)
    }
    mutating func edit(_ account: String, _ change: (inout BackupAccount) -> Void) {
        guard let at = accounts.firstIndex(where: { $0.account == account }) else { return }
        change(&accounts[at])
    }
    mutating func drop(_ account: String) { accounts.removeAll { $0.account == account } }
}

enum PhoneNames {
    /// The phone's own name, cleaned of what a server path cannot carry.
    static func clean(_ name: String, fallback: String) -> String {
        let bad = CharacterSet.controlCharacters.union(CharacterSet(charactersIn: "/\\"))
        let text = String(name.unicodeScalars.map { bad.contains($0) ? "_" : Character($0) })
        return ServerPath.validName(text) ? text : fallback
    }
}

/// Which photos are on the server: asset, part and modification date. SQLite,
/// as a library has tens of thousands and the app and the extension both write.
final class BackupLedger {
    enum State: String { case queued, done, failed }
    struct Row: Equatable { var asset: String; var part: String; var modified: Int64; var remote: String; var state: State; var tries: Int }
    /// The row that says every part of an asset is done.
    static let whole = "*"

    private var db: OpaquePointer?
    private let lock = NSLock()
    private static let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)

    init(in home: URL? = nil) throws {
        let file = try (home ?? AppGroup.folder()).appendingPathComponent("backup.sqlite").path
        let flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX
            | SQLITE_OPEN_FILEPROTECTION_COMPLETEUNTILFIRSTUSERAUTHENTICATION
        guard sqlite3_open_v2(file, &db, flags, nil) == SQLITE_OK else { sqlite3_close(db); throw CocoaError(.fileReadCorruptFile) }
        sqlite3_busy_timeout(db, 5000)
        try run("""
            CREATE TABLE IF NOT EXISTS parts (account TEXT, asset TEXT, part TEXT, modified INTEGER, remote TEXT, state TEXT,
            tries INTEGER, PRIMARY KEY (account, asset, part, modified))
            """)
        try run("CREATE INDEX IF NOT EXISTS remotes ON parts (account, remote)")
    }

    deinit { sqlite3_close(db) }

    @discardableResult
    private func run(_ sql: String, _ values: [Any] = [], row: (OpaquePointer) -> Void = { _ in }) throws -> Int {
        lock.lock()
        defer { lock.unlock() }
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK, let statement else { throw CocoaError(.fileWriteUnknown) }
        defer { sqlite3_finalize(statement) }
        for (n, value) in values.enumerated() {
            if let number = value as? Int64 { sqlite3_bind_int64(statement, Int32(n + 1), number) }
            else { sqlite3_bind_text(statement, Int32(n + 1), "\(value)", -1, Self.transient) }
        }
        while true {
            switch sqlite3_step(statement) {
            case SQLITE_ROW: row(statement)
            case SQLITE_DONE: return Int(sqlite3_changes(db))
            default: throw CocoaError(.fileWriteUnknown)
            }
        }
    }

    func set(_ account: String, asset: String, part: String, modified: Int64, remote: String, state: State) throws {
        try run("""
            INSERT INTO parts VALUES (?,?,?,?,?,?,?) ON CONFLICT (account, asset, part, modified) DO UPDATE SET
            remote = excluded.remote, state = excluded.state, tries = parts.tries + (excluded.state = 'failed')
            """, [account, asset, part, modified, remote, state.rawValue, Int64(state == .failed ? 1 : 0)])
    }

    private func read(_ statement: OpaquePointer) -> Row {
        func text(_ n: Int32) -> String { sqlite3_column_text(statement, n).map { String(cString: $0) } ?? "" }
        return Row(asset: text(0), part: text(1), modified: sqlite3_column_int64(statement, 2), remote: text(3),
                   state: State(rawValue: text(4)) ?? .failed, tries: Int(sqlite3_column_int64(statement, 5)))
    }

    func parts(_ account: String, asset: String, modified: Int64) throws -> [Row] {
        var rows: [Row] = []
        try run("SELECT asset, part, modified, remote, state, tries FROM parts WHERE account = ? AND asset = ? AND modified = ?",
                [account, asset, modified]) { rows.append(self.read($0)) }
        return rows
    }

    /// The part last sent to a server path, for the system's answer about a job.
    func row(_ account: String, remote: String) throws -> Row? {
        var found: Row?
        try run("""
            SELECT asset, part, modified, remote, state, tries FROM parts WHERE account = ? AND remote = ?
            ORDER BY state = 'queued' DESC LIMIT 1
            """, [account, remote]) { found = self.read($0) }
        return found
    }

    static func key(_ asset: String, _ modified: Int64) -> String { "\(asset)|\(modified)" }

    /// The assets that are wholly on the server, by `key`.
    func finished(_ account: String) throws -> Set<String> {
        var keys = Set<String>()
        try run("SELECT asset, modified FROM parts WHERE account = ? AND part = ? AND state = 'done'", [account, Self.whole]) {
            keys.insert(Self.key(String(cString: sqlite3_column_text($0, 0)), sqlite3_column_int64($0, 1)))
        }
        return keys
    }

    func counts(_ account: String) throws -> (uploaded: Int, failed: Int) {
        var uploaded = 0, failed = 0
        try run("SELECT part = ?, state, COUNT(DISTINCT asset) FROM parts WHERE account = ? GROUP BY 1, 2", [Self.whole, account]) {
            let whole = sqlite3_column_int64($0, 0) == 1
            let state = String(cString: sqlite3_column_text($0, 1))
            if whole, state == "done" { uploaded = Int(sqlite3_column_int64($0, 2)) }
            if !whole, state == "failed" { failed = Int(sqlite3_column_int64($0, 2)) }
        }
        return (uploaded, failed)
    }

    /// Parts that failed are tried again from the start.
    func retry(_ account: String) throws { try run("DELETE FROM parts WHERE account = ? AND state = 'failed'", [account]) }
    func forget(_ account: String) throws { try run("DELETE FROM parts WHERE account = ?", [account]) }
}
