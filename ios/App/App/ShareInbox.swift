import Foundation
import UniformTypeIdentifiers

/// Both targets see only staged files, never the Keychain or account state.
/// Publish a directory atomically: the host may resume halfway through a share.
final class ShareInbox {
    private let manager = FileManager.default
    private let staging: URL
    private(set) var count = 0
    var skipped = 0
    static let limit = 32

    static func root() throws -> URL {
        let fm = FileManager.default
        guard let group = fm.containerURL(forSecurityApplicationGroupIdentifier: "group.sh.brf.filex") else {
            throw CocoaError(.fileNoSuchFile)
        }
        let root = group.appendingPathComponent("Library/Caches/Incoming", isDirectory: true)
        try fm.createDirectory(at: root, withIntermediateDirectories: true,
                               attributes: [.protectionKey: FileProtectionType.complete])
        return root
    }

    init() throws {
        staging = try Self.root().appendingPathComponent("." + UUID().uuidString, isDirectory: true)
        try manager.createDirectory(at: staging, withIntermediateDirectories: false,
                                    attributes: [.protectionKey: FileProtectionType.complete])
    }

    deinit { try? manager.removeItem(at: staging) }

    // NSItemProvider's temporary URL expires when its completion handler returns.
    func append(_ source: URL, suggestedName: String? = nil) throws {
        guard source.isFileURL, count < Self.limit else { throw CocoaError(.fileReadUnsupportedScheme) }
        let attrs = try source.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
        guard attrs.isRegularFile == true, attrs.isSymbolicLink == false else {
            throw CocoaError(.fileReadUnsupportedScheme)
        }
        let slot = staging.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try manager.createDirectory(at: slot, withIntermediateDirectories: false)
        var name = (suggestedName ?? source.lastPathComponent) as NSString
        if name.pathExtension.isEmpty && !source.pathExtension.isEmpty {
            name = (name.appendingPathExtension(source.pathExtension) ?? source.lastPathComponent) as NSString
        }
        let leaf = name.lastPathComponent
        guard !leaf.isEmpty, leaf != ".", leaf != "..", !leaf.contains("\\"),
              !leaf.unicodeScalars.contains(where: CharacterSet.controlCharacters.contains) else {
            throw CocoaError(.fileWriteInvalidFileName)
        }
        let destination = slot.appendingPathComponent(leaf.replacingOccurrences(of: "[%?#]", with: "_", options: .regularExpression))
        do {
            try manager.copyItem(at: source, to: destination)
            try manager.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: destination.path)
            count += 1
        } catch {
            try? manager.removeItem(at: slot)
            throw error
        }
    }

    func publish() throws {
        try Data(String(skipped).utf8).write(to: staging.appendingPathComponent("skipped"))
        try manager.moveItem(at: staging, to: Self.root().appendingPathComponent(UUID().uuidString))
    }
}
