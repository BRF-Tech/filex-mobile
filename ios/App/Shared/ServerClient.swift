import CryptoKit
import Foundation

enum ServerError: Error, Equatable {
    /// 401: the key is no longer accepted.
    case refused
    /// 403.
    case forbidden
    /// 404.
    case missing
    /// 412: the target is not what the request said it is.
    case changed
    /// 413 and 507: no room.
    case full
    /// No answer: offline, or the wrong network for "Wi-Fi only".
    case unreachable
    case failed(Int)
    /// A folder that still has something in it.
    case notEmpty
    /// Turned down before the server is asked; the text is the page's code for it.
    case because(String)

    /// The codes src/native.ts gives the page.
    var code: String {
        switch self {
        case .refused: return "refused"
        case .forbidden: return "forbidden"
        case .unreachable: return "unreachable"
        case .because(let code): return code
        default: return "failed"
        }
    }

    init(status: Int) {
        switch status {
        case 401: self = .refused
        case 403: self = .forbidden
        case 404: self = .missing
        case 412: self = .changed
        case 413, 507: self = .full
        default: self = .failed(status)
        }
    }
}

/// One line of the server's listing.
struct ServerFile: Equatable {
    var path: String
    var name: String
    var isFolder: Bool
    var size: Int64
    /// Milliseconds since the epoch, as the listing gives it.
    var modified: Int64
    var node: Int64?
    var mime: String?
    /// Known only for some files, on newer servers.
    var sha256: String?

    /// What `expect` names this version by (filex docs/UPLOADS.md, "Conditional uploads").
    var signature: String { "\(size):\(modified)" }

    init?(_ raw: [String: Any]) {
        guard let path = raw["path"] as? String, let name = raw["basename"] as? String, !name.isEmpty else { return nil }
        self.path = path
        self.name = name
        isFolder = raw["type"] as? String == "dir"
        size = (raw["size"] as? NSNumber)?.int64Value ?? 0
        modified = (raw["last_modified"] as? NSNumber)?.int64Value ?? 0
        node = (raw["id"] as? NSNumber)?.int64Value
        if node == 0 { node = nil }
        mime = raw["mime_type"] as? String
        if let hash = raw["sha256"] as? String, !hash.isEmpty { sha256 = hash.lowercased() }
    }

    init(path: String, name: String, isFolder: Bool, size: Int64 = 0, modified: Int64 = 0, node: Int64? = nil, mime: String? = nil) {
        self.path = path
        self.name = name
        self.isFolder = isFolder
        self.size = size
        self.modified = modified
        self.node = node
        self.mime = mime
    }
}

/// `Files://Docs/a.pdf`: a storage and a path in it.
enum ServerPath {
    static func join(_ folder: String, _ name: String) -> String {
        folder.hasSuffix("/") ? folder + name : folder + "/" + name
    }

    /// The path without a trailing slash; a storage's own root keeps its `://`.
    static func clean(_ path: String) -> String? {
        guard let mark = path.range(of: "://"), mark.lowerBound > path.startIndex else { return nil }
        let parts = path[mark.upperBound...].split(separator: "/", omittingEmptySubsequences: true)
        guard !parts.contains("."), !parts.contains("..") else { return nil }
        return path[..<mark.upperBound] + parts.joined(separator: "/")
    }

    static func parent(_ path: String) -> String {
        guard let mark = path.range(of: "://") else { return path }
        var parts = path[mark.upperBound...].split(separator: "/")
        if !parts.isEmpty { parts.removeLast() }
        return path[..<mark.upperBound] + parts.joined(separator: "/")
    }

    static func name(_ path: String) -> String {
        guard let mark = path.range(of: "://") else { return path }
        return path[mark.upperBound...].split(separator: "/").last.map(String.init) ?? String(path[..<mark.lowerBound])
    }

    /// Whether `inner` is `outer` or inside it.
    static func contains(_ outer: String, _ inner: String) -> Bool {
        outer == inner || inner.hasPrefix(outer.hasSuffix("/") ? outer : outer + "/")
    }

    static func validName(_ name: String) -> Bool {
        !name.isEmpty && name != "." && name != ".." && !name.contains("/") && !name.contains("\\")
            && !name.unicodeScalars.contains(where: CharacterSet.controlCharacters.contains)
    }

    /// "photo.jpg" → "photo (2).jpg".
    static func numbered(_ name: String, _ n: Int) -> String {
        let ns = name as NSString
        return ns.pathExtension.isEmpty || ns.deletingPathExtension.isEmpty
            ? "\(name) (\(n))" : "\(ns.deletingPathExtension) (\(n)).\(ns.pathExtension)"
    }
}

/// The server's API with one key. Requests go to that server only: a redirect
/// is not followed, no cookie or cache is kept.
final class ServerClient {
    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    /// Up to this size a file goes in one request; above it in parts that can be sent again.
    static let stagedFrom: Int64 = 8 << 20

    let server: String
    private let token: String
    private let session: URLSession
    /// The key as it is now, for a client that outlives one: a key the server ended gets a new one under its name.
    private let renewed: (() -> String?)?
    /// Asked for every request, as "Wi-Fi only" may be turned on and off meanwhile.
    private let wifiOnly: () -> Bool

    init(server: String, token: String, wifiOnly: @autoclosure @escaping () -> Bool = false, configuration: URLSessionConfiguration = .ephemeral,
         renewed: (() -> String?)? = nil) {
        self.server = server.hasSuffix("/") ? String(server.dropLast()) : server
        self.token = token
        self.renewed = renewed
        configuration.urlCache = nil
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        self.wifiOnly = wifiOnly
        configuration.timeoutIntervalForRequest = 60
        session = URLSession(configuration: configuration, delegate: NoRedirect(), delegateQueue: nil)
    }

    deinit { session.finishTasksAndInvalidate() }

    /// Another phone's hotspot is Wi-Fi in name only: it counts as mobile data.
    static func hold(_ request: inout URLRequest, wifiOnly: Bool) {
        request.allowsCellularAccess = !wifiOnly
        request.allowsExpensiveNetworkAccess = !wifiOnly
    }

    static func encode(_ value: String) -> String {
        value.addingPercentEncoding(withAllowedCharacters: CharacterSet(charactersIn:
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")) ?? ""
    }

    func request(_ method: String, _ path: String, _ query: [(String, String)] = []) throws -> URLRequest {
        let tail = query.isEmpty ? "" : "?" + query.map { Self.encode($0.0) + "=" + Self.encode($0.1) }.joined(separator: "&")
        guard let url = URL(string: server + path + tail) else { throw ServerError.failed(0) }
        var request = URLRequest(url: url)
        request.httpMethod = method
        request.setValue("Bearer " + (renewed?() ?? token), forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        Self.hold(&request, wifiOnly: wifiOnly())
        return request
    }

    private func answer<T>(_ work: () async throws -> (T, URLResponse)) async throws -> (T, Int) {
        do {
            let (value, response) = try await work()
            return (value, (response as? HTTPURLResponse)?.statusCode ?? 0)
        } catch let error as URLError where error.code == .cancelled {
            throw CancellationError()
        } catch is URLError {
            throw ServerError.unreachable
        }
    }

    func status(_ request: URLRequest) async throws -> Int {
        try await answer { try await session.data(for: request) }.1
    }

    @discardableResult
    func json(_ method: String, _ path: String, _ query: [(String, String)] = [], body: [String: Any]? = nil) async throws -> [String: Any] {
        var request = try request(method, path, query)
        if let body {
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONSerialization.data(withJSONObject: body)
        }
        let (data, status) = try await answer { try await session.data(for: request) }
        let answer = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
        // A 400 names its reason.
        if status == 400, let why = answer["error"] as? String { throw ServerError.because(why) }
        guard (200..<300).contains(status) else { throw ServerError(status: status) }
        return answer
    }

    // --- files ----------------------------------------------------------

    struct Folder {
        var files: [ServerFile]
        var readOnly: Bool
        /// End-to-end encrypted, or inside a vault: only the page can write there, it holds the key.
        var encrypted: Bool
    }

    func list(_ folder: String) async throws -> [ServerFile] { try await look(folder).files }

    func look(_ folder: String) async throws -> Folder {
        let body = try await json("GET", "/api/files/manager", [("action", "index"), ("path", folder)])
        guard let files = body["files"] as? [[String: Any]] else { throw ServerError.failed(200) }
        func says(_ key: String) -> Bool { !(body[key] as? String ?? "").isEmpty }
        return Folder(files: files.compactMap(ServerFile.init), readOnly: body["read_only"] as? Bool ?? false,
                      encrypted: says("e2e_root") || says("e2e_vault_root"))
    }

    func storages() async throws -> [String] {
        try await json("GET", "/api/files/manager", [("action", "index")])["storages"] as? [String] ?? []
    }

    /// Whether anything under `folder` changed since `cursor`; nil on a server that cannot say.
    func changes(_ folder: String, since cursor: String?) async throws -> (cursor: String, changed: Bool)? {
        do {
            let body = try await json("GET", "/api/files/manager", [("action", "changes"), ("path", folder), ("since", cursor ?? "")])
            guard let next = body["cursor"] as? String ?? (body["cursor"] as? NSNumber)?.stringValue else { return nil }
            return (next, body["changed"] as? Bool ?? true)
        } catch ServerError.failed(501) { return nil }
    }

    func capabilities() async throws -> [String: Any] { try await json("GET", "/api/files/capabilities") }

    /// Downloads into `target`, which must not exist yet.
    func download(_ path: String, to target: URL) async throws {
        let request = try request("GET", "/api/files/manager", [("action", "download"), ("path", path)])
        let (file, status) = try await answer { try await session.download(for: request) }
        guard status == 200 else {
            try? FileManager.default.removeItem(at: file)
            throw ServerError(status: status)
        }
        try FileManager.default.moveItem(at: file, to: target)
    }

    func makeFolder(_ name: String, in folder: String) async throws {
        try await json("POST", "/api/files/manager", [("action", "newfolder")], body: ["path": folder, "name": name])
    }

    func rename(_ path: String, to name: String) async throws {
        try await json("POST", "/api/files/manager", [("action", "rename")],
                       body: ["path": ServerPath.parent(path), "item": path, "name": name])
    }

    func move(_ path: String, into folder: String) async throws {
        try await json("POST", "/api/files/manager", [("action", "move")], body: ["path": folder, "items": [["path": path]]])
    }

    func delete(_ path: String) async throws {
        try await json("POST", "/api/files/manager", [("action", "delete")],
                       body: ["path": ServerPath.parent(path), "items": [["path": path]]])
    }

    /// `expect`: "none" for a new file, `ServerFile.signature` to replace that version.
    func upload(_ file: URL, as name: String, into folder: String, expect: String?, sha256: String? = nil) async throws {
        let size = try Int64(FileManager.default.attributesOfItem(atPath: file.path)[.size] as? UInt64 ?? 0)
        if size < Self.stagedFrom { return try await uploadWhole(file, as: name, into: folder, expect: expect) }
        do {
            try await uploadStaged(file, size: size, as: name, into: folder, expect: expect, sha256: sha256)
        } catch ServerError.failed(501) {
            try await uploadWhole(file, as: name, into: folder, expect: expect)
        }
    }

    private func uploadWhole(_ file: URL, as name: String, into folder: String, expect: String?) async throws {
        let boundary = "filex-" + UUID().uuidString
        let form = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: form) }
        guard FileManager.default.createFile(atPath: form.path, contents: nil) else { throw CocoaError(.fileWriteUnknown) }
        let out = try FileHandle(forWritingTo: form)
        func field(_ key: String, _ value: String) throws {
            try out.write(contentsOf: Data("--\(boundary)\r\nContent-Disposition: form-data; name=\"\(key)\"\r\n\r\n\(value)\r\n".utf8))
        }
        do {
            try field("path", folder)
            if let expect { try field("expect", expect) }
            let quoted = name.replacingOccurrences(of: "\"", with: "%22")
            try out.write(contentsOf: Data(("--\(boundary)\r\nContent-Disposition: form-data; name=\"file[]\"; filename=\"\(quoted)\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n").utf8))
            let source = try FileHandle(forReadingFrom: file)
            defer { try? source.close() }
            while let piece = try source.read(upToCount: 1 << 20), !piece.isEmpty { try out.write(contentsOf: piece) }
            try out.write(contentsOf: Data("\r\n--\(boundary)--\r\n".utf8))
            try out.close()
        } catch { try? out.close(); throw error }
        var request = try request("POST", "/api/files/manager", [("action", "upload")])
        request.setValue("multipart/form-data; boundary=" + boundary, forHTTPHeaderField: "Content-Type")
        let (_, status) = try await answer { try await session.upload(for: request, fromFile: form) }
        guard (200..<300).contains(status) else { throw ServerError(status: status) }
    }

    /// The staged protocol (filex docs/UPLOADS.md): parts, each sent again on
    /// its own when it is lost, then a commit that checks the digest.
    private func uploadStaged(_ file: URL, size: Int64, as name: String, into folder: String, expect: String?, sha256: String?) async throws {
        let digest = try sha256 ?? Self.sha256(file)
        let begun = try await json("POST", "/api/files/upload/begin",
                                   body: ["path": folder, "name": name, "size": size, "hash": "sha256:" + digest])
        guard let id = begun["id"] as? String, let chunk = (begun["chunk_size"] as? NSNumber)?.int64Value, chunk > 0 else {
            throw ServerError.failed(200)
        }
        do {
            let source = try FileHandle(forReadingFrom: file)
            defer { try? source.close() }
            var offset: Int64 = 0
            var tries = 0
            while offset < size {
                try Task.checkCancellation()
                try source.seek(toOffset: UInt64(offset))
                guard let part = try source.read(upToCount: Int(min(chunk, size - offset))), !part.isEmpty else {
                    throw CocoaError(.fileReadCorruptFile)
                }
                var request = try request("PUT", "/api/files/upload/" + Self.encode(id))
                request.setValue("bytes \(offset)-\(offset + Int64(part.count) - 1)/\(size)", forHTTPHeaderField: "Content-Range")
                request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
                do {
                    let (_, status) = try await answer { try await session.upload(for: request, from: part) }
                    guard (200..<300).contains(status) else { throw ServerError(status: status) }
                    offset += Int64(part.count)
                    tries = 0
                } catch let error as ServerError {
                    let again: Bool
                    if case .failed(let status) = error { again = status >= 500 } else { again = error == .unreachable }
                    tries += 1
                    guard again, tries < 4 else { throw error }
                    try await Task.sleep(nanoseconds: UInt64(1 << tries) * 500_000_000)
                }
            }
            let done = try await json("POST", "/api/files/upload/" + Self.encode(id) + "/commit", expect.map { [("expect", $0)] } ?? [])
            // Accepted: the file is listed now, its transfer to the storage goes on
            // at the server. A transfer that fails there is an upload that did not happen.
            if let op = done["op_id"] as? String ?? (done["op_id"] as? NSNumber)?.stringValue { try await settled(op) }
        } catch {
            if error as? ServerError != .unreachable, let abort = try? request("DELETE", "/api/files/upload/" + Self.encode(id)) {
                _ = try? await status(abort)
            }
            throw error
        }
    }

    private func settled(_ op: String) async throws {
        for turn in 0..<60 {
            let state = try await json("GET", "/api/files/ops/" + Self.encode(op))
            let status = (state["status"] ?? (state["op"] as? [String: Any])?["status"]) as? String ?? ""
            if status == "ok" || status == "done" { return }
            if status == "failed" || status == "partial" || status == "cancelled" { throw ServerError.failed(500) }
            try await Task.sleep(nanoseconds: turn < 10 ? 300_000_000 : 1_000_000_000)
        }
        // Still on its way after a minute: the server has every byte and keeps going.
    }

    static func sha256(_ file: URL) throws -> String {
        let source = try FileHandle(forReadingFrom: file)
        defer { try? source.close() }
        var hash = SHA256()
        while let piece = try source.read(upToCount: 1 << 20), !piece.isEmpty { hash.update(data: piece) }
        return hash.finalize().map { String(format: "%02x", $0) }.joined()
    }

    // --- keys -----------------------------------------------------------

    enum Revocation: String { case revoked, unsupported, failed }

    /// A key of the same person, held to one folder. `for_device`: the app's own key, not one the
    /// person made, so a password change that signs the phones out ends it too. A server that does
    /// not know it ignores it.
    func mint(label: String, verbs: String, folder: String, days: Int? = nil) async throws -> (token: String, id: Int64?) {
        var wanted: [String: Any] = ["label": label, "scopes": verbs + ",root:" + folder, "for_device": true]
        if let days { wanted["expires_in_days"] = days }
        let body = try await json("POST", "/api/tokens", body: wanted)
        guard let token = body["token"] as? String, !token.isEmpty else { throw ServerError.failed(200) }
        return (token, ((body["row"] as? [String: Any])?["id"] as? NSNumber)?.int64Value)
    }

    /// Whether the server turns this client's key down. ⚠ No answer, or another one, says nothing about the key.
    func isRefused() async -> Bool {
        guard let request = try? request("GET", "/api/auth/me"), let code = try? await status(request) else { return false }
        return code == 401
    }

    /// Ends this client's own key (filex 0.70 and later).
    func revokeSelf() async -> Revocation {
        guard let request = try? request("DELETE", "/api/auth/token"), let code = try? await status(request) else { return .failed }
        switch code {
        case 200..<300, 401: return .revoked
        case 400, 403, 404, 405: return .unsupported
        default: return .failed
        }
    }

    /// Ends another key of the same person by its number (every server has this).
    func revoke(id: Int64) async -> Revocation {
        guard let request = try? request("DELETE", "/api/tokens/\(id)"), let code = try? await status(request) else { return .failed }
        return (200..<300).contains(code) || code == 404 ? .revoked : code >= 500 ? .failed : .unsupported
    }
}

/// The name a file gets in a folder that may already have one like it.
enum FreeName {
    enum Place: Equatable {
        /// The server has this very file under this name.
        case there(String)
        case free(String)
    }

    /// Never over a file that is there. One of the same size is the same file
    /// when the digests agree; a server that gives none is taken at its size
    /// with `trustSize` (the backup, whose folder holds this phone's photos).
    static func place(_ name: String, size: Int64, among files: [ServerFile], trustSize: Bool, digest: () throws -> String) rethrows -> Place {
        let taken = Dictionary(files.map { ($0.name.lowercased(), $0) }) { first, _ in first }
        var mine: String?
        for n in 0...files.count {
            let candidate = n == 0 ? name : ServerPath.numbered(name, n)
            guard let there = taken[candidate.lowercased()] else { return .free(candidate) }
            if there.isFolder || there.size != size { continue }
            if let theirs = there.sha256 {
                let own = try mine ?? digest()
                mine = own
                if own == theirs { return .there(candidate) }
            } else if trustSize { return .there(candidate) }
        }
        return .free(ServerPath.numbered(name, files.count + 1))
    }
}

extension ServerClient {
    /// Uploads `file` as a new file of `folder`, whose listing `there` is kept
    /// current. Answers the name it has on the server.
    func send(_ file: URL, as name: String, into folder: String, there: inout [ServerFile], trustSize: Bool) async throws -> String {
        let size = (try FileManager.default.attributesOfItem(atPath: file.path)[.size] as? NSNumber)?.int64Value ?? 0
        for _ in 0..<3 {
            switch try FreeName.place(name, size: size, among: there, trustSize: trustSize, digest: { try Self.sha256(file) }) {
            case .there(let same): return same
            case .free(let free):
                do {
                    try await upload(file, as: free, into: folder, expect: "none")
                    there.append(ServerFile(path: ServerPath.join(folder, free), name: free, isFolder: false, size: size))
                    return free
                } catch ServerError.changed { there = try await list(folder) } // Somebody took the name meanwhile.
            }
        }
        throw ServerError.changed
    }

    /// Makes each missing folder of `path`.
    func makeFolders(_ path: String) async throws {
        guard let mark = path.range(of: "://") else { throw ServerError.missing }
        var at = String(path[..<mark.upperBound])
        for part in path[mark.upperBound...].split(separator: "/").map(String.init) {
            if !(try await list(at).contains { $0.isFolder && $0.name == part }) { try await makeFolder(part, in: at) }
            at = ServerPath.join(at, part)
        }
    }

    /// Whether the server has the door iOS's own uploader speaks; nil when it did not answer.
    func takesSystemUploads() async -> Bool? {
        guard let answer = try? await capabilities() else { return nil }
        // The version of the draft iOS speaks; another one would only fail.
        return answer["resumable_upload"].map { "\($0)" } == "6"
    }
}
