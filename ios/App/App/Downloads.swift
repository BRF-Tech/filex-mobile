import Capacitor
import CryptoKit
import Foundation

// Foreground exports and offline copies only. A replicated Files domain needs
// server-side stable item IDs, change anchors and scoped extension credentials;
// test eviction, revocation and offline reconciliation on a provisioned device.
final class Downloads {
    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private struct File: Codable {
        let path: String
        let name: String
    }

    private let queue = DispatchQueue(label: "sh.brf.filex.downloads", qos: .userInitiated)
    private let fm = FileManager.default
    private var account: String?
    private var server: String?
    private var digest: SHA256.Digest?
    private var session: URLSession?

    static func valid(_ server: String) -> Bool {
        guard let url = URLComponents(string: server) else { return false }
        return (url.scheme == "https" || url.scheme == "http") && url.host?.isEmpty == false && url.user == nil && url.password == nil
            && url.query == nil && url.fragment == nil && url.url != nil
    }

    private func root(_ account: String, pin: Bool) -> URL {
        let hash = SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
        return fm.urls(for: pin ? .applicationSupportDirectory : .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("FilexCopies/" + hash, isDirectory: true)
    }

    func activate(_ account: String, _ server: String, _ token: String) {
        queue.sync {
            reset()
            self.account = account
            self.server = server
            digest = SHA256.hash(data: Data(token.utf8))
            let config = URLSessionConfiguration.ephemeral
            config.urlCache = nil
            config.httpCookieStorage = nil
            config.urlCredentialStorage = nil
            session = URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
        }
    }

    private func reset() {
        session?.invalidateAndCancel()
        if let account { try? fm.removeItem(at: root(account, pin: false)) }
        session = nil
        account = nil
        server = nil
        digest = nil
    }

    func deactivate() { queue.sync { reset() } }

    func clear(_ account: String) {
        queue.sync {
            if self.account == account { reset() }
            for pin in [true, false] { try? fm.removeItem(at: root(account, pin: pin)) }
        }
    }

    private func directory(_ account: String, _ id: String, pin: Bool) -> URL {
        root(account, pin: pin).appendingPathComponent(id, isDirectory: true)
    }

    private func metadata(_ dir: URL) -> File? {
        guard let data = try? Data(contentsOf: dir.appendingPathComponent("metadata.json")) else { return nil }
        return try? JSONDecoder().decode(File.self, from: data)
    }

    private func payload(_ dir: URL, _ file: File) -> URL {
        dir.appendingPathComponent("content").appendingPathComponent(file.name)
    }

    func fetch(_ call: CAPPluginCall) {
        queue.async { [self] in
            guard let account, call.getString("account") == account, let server, call.getString("serverUrl") == server,
                  let token = call.getString("token"), SHA256.hash(data: Data(token.utf8)) == digest,
                  let session, let path = call.getString("path"), !path.isEmpty,
                  let name = call.getString("name"), !name.isEmpty, name != ".", name != "..",
                  !name.contains("/"), !name.contains("\\"), !name.unicodeScalars.contains(where: CharacterSet.controlCharacters.contains),
                  let encoded = path.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
                  let url = URL(string: server + "/api/files/manager?action=download&path=" + encoded) else {
                call.reject("Invalid download"); return
            }
            let pin = call.getBool("pin") == true
            var request = URLRequest(url: url)
            request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
            session.downloadTask(with: request) { temp, response, error in
                guard error == nil, let temp, (response as? HTTPURLResponse)?.statusCode == 200 else {
                    call.reject("Download failed"); return
                }
                // The temporary file is valid only until this callback returns.
                self.queue.sync {
                    guard self.session === session else { call.reject("Account changed"); return }
                    let id = UUID().uuidString
                    let dir = self.directory(account, id, pin: pin)
                    let file = File(path: path, name: name)
                    let destination = self.payload(dir, file)
                    do {
                        try self.fm.createDirectory(at: destination.deletingLastPathComponent(), withIntermediateDirectories: true,
                                                    attributes: [.protectionKey: FileProtectionType.complete])
                        var folder = dir
                        var values = URLResourceValues()
                        values.isExcludedFromBackup = true
                        try folder.setResourceValues(values)
                        try self.fm.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: temp.path)
                        try self.fm.moveItem(at: temp, to: destination)
                        try JSONEncoder().encode(file).write(to: dir.appendingPathComponent("metadata.json"), options: [.atomic, .completeFileProtection])
                        call.resolve(["fileId": id])
                    } catch {
                        try? self.fm.removeItem(at: dir)
                        call.reject("Could not save file")
                    }
                }
            }.resume()
        }
    }

    func list(_ call: CAPPluginCall) {
        queue.async { [self] in
            guard let account, call.getString("account") == account else { call.reject("Account locked"); return }
            let root = self.root(account, pin: true)
            var files = [[String: Any]]()
            do {
                if fm.fileExists(atPath: root.path) {
                    for dir in try fm.contentsOfDirectory(at: root, includingPropertiesForKeys: nil) {
                        guard let file = metadata(dir), UUID(uuidString: dir.lastPathComponent) != nil,
                              let size = try payload(dir, file).resourceValues(forKeys: [.fileSizeKey]).fileSize else { continue }
                        files.append(["fileId": dir.lastPathComponent, "path": file.path, "name": file.name, "size": size])
                    }
                }
                call.resolve(["files": files])
            } catch { call.reject("Offline files unavailable") }
        }
    }

    func remove(_ call: CAPPluginCall) {
        queue.async { [self] in
            guard let account, call.getString("account") == account,
                  let id = call.getString("fileId"), UUID(uuidString: id) != nil else { call.reject("Invalid file"); return }
            do {
                try fm.removeItem(at: directory(account, id, pin: true))
                call.resolve()
            } catch { call.reject("Could not remove file") }
        }
    }

    func present(_ call: CAPPluginCall, from plugin: CAPPlugin) {
        queue.async { [self] in
            guard let id = call.getString("fileId"), UUID(uuidString: id) != nil else { call.resolve(["shown": false]); return }
            if let account {
                for pin in [true, false] {
                    let dir = directory(account, id, pin: pin)
                    if let file = metadata(dir) {
                        SharedFiles.shared.present(call, from: plugin, download: payload(dir, file))
                        return
                    }
                }
            }
            SharedFiles.shared.present(call, from: plugin)
        }
    }
}
