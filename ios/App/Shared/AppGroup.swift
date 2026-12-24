import Foundation
import os
import Security

/// What the app and its extensions share on this phone: a folder and the
/// Keychain entries of the app group. Nothing here ever holds the account's
/// own key: each extension works with a key of its own, held to one folder.
enum AppGroup {
    static let id = "group.sh.brf.filex"
    /// What went wrong in the background, in this phone's own log only. No names, addresses or keys.
    static let log = Logger(subsystem: "sh.brf.filex", category: "background")

    static func folder() throws -> URL {
        guard let group = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: id) else {
            throw CocoaError(.fileNoSuchFile)
        }
        let url = group.appendingPathComponent("Library/Application Support/filex", isDirectory: true)
        // Background work runs while the phone is locked, so not `complete`.
        try FileManager.default.createDirectory(
            at: url, withIntermediateDirectories: true,
            attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
        return url
    }

    static func say(_ key: String, _ english: String, _ turkish: String, _ values: [String: String] = [:]) -> String {
        Words.kept.say(key, english, turkish, values)
    }
}

/// The native side's own words, in the language the app speaks (src/locale.ts).
/// The page hands it over and the app group keeps it, so the extensions say the
/// same with the app closed. English and Turkish stand beside each call; any
/// other language comes from the server's language pack, under the call's key
/// after "mobile.ios.", and what a pack lacks, leaves a name out of or says at
/// far greater length is said in English; the texts no pack may change never
/// reach this side (src/own-words.ts). Without a
/// language the phone's counts; so it does for the names iOS itself reads
/// from InfoPlist.strings.
struct Words: Codable, Equatable {
    /// "de"; empty is the phone's own.
    var code = ""
    var strings: [String: String] = [:]

    static var kept: Words { (try? shelf().read()) ?? Words() }
    static func keep(_ words: Words) throws { try shelf().put(words) }
    private static func shelf() throws -> Shelf<Words> { try Shelf("language", empty: Words()) }

    func say(_ key: String, _ english: String, _ turkish: String, _ values: [String: String] = [:],
             phone: String = Locale.preferredLanguages.first ?? "en") -> String {
        let inTurkish = (code.isEmpty ? phone : code).lowercased().hasPrefix("tr")
        let pack = strings[key] ?? ""
        let text = Self.fits(pack, english, Array(values.keys)) ? pack : inTurkish ? turkish : english
        return values.reduce(text) { $0.replacingOccurrences(of: "{\($1.key)}", with: Self.apart($1.value, in: text)) }
    }

    /// Whether a pack's text may stand for this English one (src/pack-texts.ts has the page's rule).
    static func fits(_ text: String, _ english: String, _ names: [String]) -> Bool {
        !text.isEmpty && text.utf16.count <= english.utf16.count * 4 + 100 && names.allSatisfy { text.contains("{\($0)}") }
    }

    /// A name inside a text that reads the other way: kept in one piece.
    static func apart(_ value: String, in text: String) -> String {
        guard (value + text).unicodeScalars.contains(where: turns) else { return value }
        let plain = String(String.UnicodeScalarView(value.unicodeScalars.filter { !steers($0) }))
        return "\u{2068}" + plain + "\u{2069}"
    }
    private static func steers(_ c: Unicode.Scalar) -> Bool { (0x202A...0x202E).contains(c.value) || (0x2066...0x2069).contains(c.value) }
    private static func turns(_ c: Unicode.Scalar) -> Bool {
        steers(c) || (0x0590...0x08FF).contains(c.value) || (0xFB1D...0xFDFF).contains(c.value) || (0xFE70...0xFEFC).contains(c.value)
    }
}

/// A small JSON file two processes may change. Every change is read, made and
/// written under one lock, so neither the app nor an extension loses the other's.
final class Shelf<Value: Codable> {
    private let file: URL
    private let empty: Value

    init(_ name: String, empty: Value, in folder: URL? = nil) throws {
        file = try (folder ?? AppGroup.folder()).appendingPathComponent(name + ".json")
        self.empty = empty
    }

    func read() -> Value { (try? written()) ?? empty }

    /// ⚠ For what follows from something missing: a file that cannot be read is an error here, not an empty one.
    func written() throws -> Value {
        let data: Data
        do { data = try Data(contentsOf: file) } catch CocoaError.fileReadNoSuchFile { return empty }
        return try JSONDecoder().decode(Value.self, from: data)
    }

    /// What a change starts from: one that is out of reach for now is an error,
    /// one whose contents make no sense starts afresh.
    func current() throws -> Value {
        do { return try written() } catch is DecodingError { return empty }
    }

    @discardableResult
    func change<T>(_ work: (inout Value) throws -> T) throws -> T {
        try alone {
            var value = try current()
            let result = try work(&value)
            try write(value)
            return result
        }
    }

    /// In place of what was there, whatever it was.
    func put(_ value: Value) throws { try alone { try write(value) } }

    private func write(_ value: Value) throws {
        try JSONEncoder().encode(value).write(
            to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    private func alone<T>(_ work: () throws -> T) throws -> T {
        let lock = open(file.path + ".lock", O_CREAT | O_RDWR, 0o600)
        guard lock >= 0 else { throw CocoaError(.fileWriteUnknown) }
        defer { close(lock) }
        guard flock(lock, LOCK_EX) == 0 else { throw CocoaError(.fileLocking) }
        defer { flock(lock, LOCK_UN) }
        return try work()
    }

    func remove() {
        try? FileManager.default.removeItem(at: file)
        try? FileManager.default.removeItem(atPath: file.path + ".lock")
    }
}

/// Keys the extensions need: a kept folder's, the camera backup's, a
/// notification subscription's. This device only, after the first unlock.
enum SharedKeychain {
    private static func query(_ name: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "sh.brf.filex.shared",
         kSecAttrAccessGroup as String: AppGroup.id,
         kSecAttrAccount as String: name]
    }

    static func save(_ data: Data, as name: String) throws {
        let value: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        var status = SecItemAdd(query(name).merging(value) { _, new in new } as CFDictionary, nil)
        if status == errSecDuplicateItem { status = SecItemUpdate(query(name) as CFDictionary, value as CFDictionary) }
        guard status == errSecSuccess else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
    }

    /// Reads the Keychain. The tests put a locked phone's answer in its place.
    static var copy: (CFDictionary, UnsafeMutablePointer<CFTypeRef?>?) -> OSStatus = { SecItemCopyMatching($0, $1) }

    static func load(_ name: String) -> Data? { try? find(name) }

    /// Nil when there is none. ⚠ Throws when it is out of reach, as before the phone's first unlock.
    static func find(_ name: String) throws -> Data? {
        var key = query(name)
        key[kSecReturnData as String] = true
        var result: CFTypeRef?
        let status = copy(key as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess else {
            AppGroup.log.error("keychain: \(status)")
            throw NSError(domain: NSOSStatusErrorDomain, code: Int(status))
        }
        return result as? Data
    }

    static func delete(_ name: String) { SecItemDelete(query(name) as CFDictionary) }

    /// Items outlive the app; its files do not. A new install starts with neither.
    static func deleteAll() {
        var all = query("")
        all.removeValue(forKey: kSecAttrAccount as String)
        SecItemDelete(all as CFDictionary)
    }
}
