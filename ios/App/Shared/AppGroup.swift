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

    /// The page's language: Turkish or English, as src/strings.ts picks it.
    static var turkish: Bool { Locale.preferredLanguages.first?.lowercased().hasPrefix("tr") == true }
    static func say(_ english: String, _ inTurkish: String) -> String { turkish ? inTurkish : english }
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

    func read() -> Value {
        guard let data = try? Data(contentsOf: file) else { return empty }
        return (try? JSONDecoder().decode(Value.self, from: data)) ?? empty
    }

    @discardableResult
    func change<T>(_ work: (inout Value) throws -> T) throws -> T {
        let lock = open(file.path + ".lock", O_CREAT | O_RDWR, 0o600)
        guard lock >= 0 else { throw CocoaError(.fileWriteUnknown) }
        defer { close(lock) }
        guard flock(lock, LOCK_EX) == 0 else { throw CocoaError(.fileLocking) }
        defer { flock(lock, LOCK_UN) }
        var value = read()
        let result = try work(&value)
        try JSONEncoder().encode(value).write(
            to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        return result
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

    static func load(_ name: String) -> Data? {
        var key = query(name)
        key[kSecReturnData as String] = true
        var result: CFTypeRef?
        let status = SecItemCopyMatching(key as CFDictionary, &result)
        if status != errSecSuccess, status != errSecItemNotFound { AppGroup.log.error("keychain: \(status)") }
        return status == errSecSuccess ? result as? Data : nil
    }

    static func delete(_ name: String) { SecItemDelete(query(name) as CFDictionary) }

    /// Items outlive the app; its files do not. A new install starts with neither.
    static func deleteAll() {
        var all = query("")
        all.removeValue(forKey: kSecAttrAccount as String)
        SecItemDelete(all as CFDictionary)
    }
}
