import Capacitor
import UniformTypeIdentifiers
import UIKit

final class SharedFiles {
    static let shared = SharedFiles()
    static let arrived = Notification.Name("filex.shared")
    private let queue = DispatchQueue(label: "sh.brf.filex.shares", qos: .userInitiated)
    private let fm = FileManager.default
    private var active: [String: URL] = [:]
    private var failed = 0

    func receive(_ url: URL) {
        let scoped = url.startAccessingSecurityScopedResource()
        queue.async {
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            do {
                let inbox = try ShareInbox()
                var error: NSError?
                NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &error) { file in
                    do { try inbox.append(file) } catch { inbox.skipped += 1 }
                }
                if let error { throw error }
                try inbox.publish()
                let imports = self.fm.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("Inbox")
                if url.deletingLastPathComponent().standardizedFileURL.path == imports.standardizedFileURL.path {
                    try? self.fm.removeItem(at: url)
                }
            } catch { self.failed += 1 }
            DispatchQueue.main.async { NotificationCenter.default.post(name: Self.arrived, object: nil) }
        }
    }

    func take(_ call: CAPPluginCall) {
        queue.async { [self] in
            var files = [[String: Any]]()
            var skipped = failed
            failed = 0
            do {
                let root = try ShareInbox.root()
                for batch in try fm.contentsOfDirectory(at: root, includingPropertiesForKeys: nil) {
                    if batch.lastPathComponent.hasPrefix(".") {
                        // A killed extension can leave an unpublished cache behind.
                        if let date = try? batch.resourceValues(forKeys: [.creationDateKey]).creationDate,
                           date.timeIntervalSinceNow < -86400 { try? fm.removeItem(at: batch) }
                        continue
                    }
                    guard UUID(uuidString: batch.lastPathComponent) != nil else { continue }
                    let marker = batch.appendingPathComponent("skipped")
                    if let text = try? String(contentsOf: marker, encoding: .utf8) {
                        skipped += Int(text) ?? 0
                        try? fm.removeItem(at: marker)
                    }
                    let slots = try fm.contentsOfDirectory(at: batch, includingPropertiesForKeys: nil)
                    for slot in slots {
                        let id = slot.lastPathComponent
                        guard UUID(uuidString: id) != nil, active[id] == nil else { continue }
                        guard let url = try? fm.contentsOfDirectory(at: slot, includingPropertiesForKeys: nil).first,
                              let attrs = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]),
                              attrs.isRegularFile == true, let size = attrs.fileSize else {
                            skipped += 1
                            try? fm.removeItem(at: slot)
                            continue
                        }
                        active[id] = url
                        files.append(["fileId": id, "path": url.path, "name": url.lastPathComponent,
                                      "size": size, "mime": UTType(filenameExtension: url.pathExtension)?.preferredMIMEType ?? "application/octet-stream"])
                    }
                    if slots.isEmpty { try? fm.removeItem(at: batch) }
                }
            } catch {
                // No provisioned group on a development build: don't block startup.
                if skipped == 0 && files.isEmpty { call.resolve(["files": [], "skipped": 0]); return }
            }
            call.resolve(["files": files, "skipped": skipped])
        }
    }

    /// The files of `paths` this class handed out; anything else is left out.
    func urls(_ paths: [String]) -> [URL] {
        queue.sync { active.values.filter { paths.contains($0.path) } }
    }

    func release(_ call: CAPPluginCall) {
        let paths = Set(call.getArray("paths", String.self) ?? [])
        queue.async { [self] in
            do {
                for (id, url) in active where paths.contains(url.path) {
                    let slot = url.deletingLastPathComponent()
                    if fm.fileExists(atPath: slot.path) { try fm.removeItem(at: slot) }
                    active.removeValue(forKey: id)
                    let batch = slot.deletingLastPathComponent()
                    if try fm.contentsOfDirectory(atPath: batch.path).isEmpty { try fm.removeItem(at: batch) }
                }
                call.resolve()
            } catch { call.reject("Could not release cached files") }
        }
    }

    func present(_ call: CAPPluginCall, from plugin: CAPPlugin, download: URL? = nil) {
        let id = call.getString("fileId") ?? ""
        queue.async {
            guard let file = download ?? self.active[id], self.fm.fileExists(atPath: file.path) else {
                call.resolve(["shown": false]); return
            }
            DispatchQueue.main.async {
                guard let host = plugin.bridge?.viewController, host.view.window != nil,
                      host.presentedViewController == nil else { call.resolve(["shown": false]); return }
                let sheet = UIActivityViewController(activityItems: [file], applicationActivities: nil)
                sheet.popoverPresentationController?.sourceView = host.view
                sheet.popoverPresentationController?.sourceRect = CGRect(x: host.view.bounds.midX, y: host.view.bounds.midY, width: 1, height: 1)
                sheet.completionWithItemsHandler = { _, _, _, _ in call.resolve(["shown": true]) }
                host.present(sheet, animated: true)
            }
        }
    }
}
