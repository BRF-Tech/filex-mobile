import Network
import Photos
import FileProvider
import UIKit
import UniformTypeIdentifiers
import WebKit
import XCTest
@testable import App

/// Against the filex server scripts/ios/build.sh starts: the calls the
/// extensions and the background work make, end to end.
final class ServerTests: XCTestCase {
    private static let server = ProcessInfo.processInfo.environment["FILEX_SERVER"] ?? ""
    private static var token = ""
    private var client: ServerClient { ServerClient(server: Self.server, token: Self.token) }
    private var home: URL!
    private var folder = ""

    override func setUp() async throws {
        try XCTSkipIf(Self.server.isEmpty, "no filex server (scripts/ios/build.sh test starts one)")
        if Self.token.isEmpty { Self.token = try await newKey(Self.server) }
        home = FileManager.default.temporaryDirectory.appendingPathComponent("tests-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: home, withIntermediateDirectories: true)
        folder = "Files://Tests/" + UUID().uuidString.prefix(8)
        try await client.makeFolders(folder + "/Inner")
    }

    override func tearDown() async throws { if let home { try? FileManager.default.removeItem(at: home) } }

    private func file(_ name: String, _ bytes: Data) throws -> URL {
        let file = home.appendingPathComponent(UUID().uuidString + "-" + name)
        try bytes.write(to: file)
        return file
    }

    private func bytes(_ path: String) async throws -> Data {
        let target = home.appendingPathComponent(UUID().uuidString)
        try await client.download(path, to: target)
        return try Data(contentsOf: target)
    }

    func testUploadsNeverReplaceAnotherFile() async throws {
        let small = Data("one".utf8), other = Data("two".utf8), large = Data((0..<(9 << 20)).map { UInt8(truncatingIfNeeded: $0 &* 31) })
        var there = try await client.list(folder)
        let first = try await client.send(file("a", small), as: "a.txt", into: folder, there: &there, trustSize: false)
        XCTAssertEqual(first, "a.txt")
        // The listing this phone holds is old: the server refuses, and the name moves on.
        var old: [ServerFile] = []
        let second = try await client.send(file("b", other), as: "a.txt", into: folder, there: &old, trustSize: false)
        XCTAssertEqual(second, "a (1).txt")
        let big = try await client.send(file("c", large), as: "büyük dosya.bin", into: folder, there: &there, trustSize: false)
        XCTAssertEqual(big, "büyük dosya.bin")
        let one = try await bytes(folder + "/a.txt"), two = try await bytes(folder + "/a (1).txt"), three = try await bytes(folder + "/" + big)
        XCTAssertEqual(one, small)
        XCTAssertEqual(two, other)
        XCTAssertEqual(three, large)
        // The same bytes again are the same file.
        there = try await client.list(folder)
        let again = try await client.send(file("d", small), as: "a.txt", into: folder, there: &there, trustSize: true)
        XCTAssertEqual(again, "a.txt")
    }

    func testAFoldersKeyReachesOnlyThatFolder() async throws {
        let minted = try await client.mint(label: "ios tests", verbs: "read,write", folder: folder)
        let held = ServerClient(server: Self.server, token: minted.token)
        _ = try await held.list(folder)
        do {
            _ = try await held.list("Files://Docs")
            XCTFail("the key opened another folder")
        } catch let error as ServerError { XCTAssertTrue([.forbidden, .missing].contains(error), "\(error)") }
        let outcome = await held.revokeSelf()
        XCTAssertEqual(outcome, .revoked)
        do {
            _ = try await held.list(folder)
            XCTFail("the key still works")
        } catch let error as ServerError { XCTAssertEqual(error, .refused) }
    }

    func testAKeptFolderFollowsBothSides() async throws {
        guard case .kept(let kept, _) = try KeptFolders.shelf(in: home).change({ $0.keep(account: "t", server: Self.server, path: folder) }) else {
            return XCTFail("not kept")
        }
        let session = try FolderSession(folder: kept, client: client, in: home)
        try await session.refresh()
        var tree = await session.snapshot
        let inner = try XCTUnwrap(tree.child(of: FolderTree.root, named: "Inner"))

        // Made on the phone.
        let made = try await session.create("note.txt", in: inner.id, contents: file("n", Data("v1".utf8)), adopt: false)
        let first = try await bytes(folder + "/Inner/note.txt")
        XCTAssertEqual(first, Data("v1".utf8))
        // Changed on the phone, renamed and moved: the same item.
        let (saved, fetch) = try await session.write(made.id, contents: file("n", Data("v2 longer".utf8)), base: made.signature, device: "phone")
        XCTAssertFalse(fetch)
        XCTAssertEqual(saved.id, made.id)
        // The same bytes handed back are no new version.
        let same = try await session.write(made.id, contents: file("n", Data("v2 longer".utf8)), base: saved.signature, device: "phone")
        XCTAssertEqual(same.item, saved)
        let renamed = try await session.rename(made.id, to: "renamed.txt")
        XCTAssertEqual(renamed.id, made.id)
        let moved = try await session.move(made.id, into: FolderTree.root)
        XCTAssertEqual(moved.id, made.id)
        let second = try await bytes(folder + "/renamed.txt")
        XCTAssertEqual(second, Data("v2 longer".utf8))

        // Changed on the server meanwhile: both versions stay.
        try await Task.sleep(nanoseconds: 1_100_000_000)
        try await client.upload(file("n", Data("from the server".utf8)), as: "renamed.txt", into: folder, expect: moved.signature)
        let (_, again) = try await session.write(made.id, contents: file("n", Data("from the phone".utf8)), base: moved.signature, device: "phone")
        XCTAssertTrue(again)
        let kinds = Set(try await contents(folder))
        XCTAssertTrue(kinds.isSuperset(of: [Data("from the server".utf8), Data("from the phone".utf8)]))

        // Deleted on the server: told as deleted, once.
        let since = await session.snapshot.rev
        try await client.delete(folder + "/Inner")
        try await session.refresh(force: true)
        tree = await session.snapshot
        XCTAssertEqual(try XCTUnwrap(tree.changes(since: since)).deleted, [inner.id])

        // A folder with something in it goes only when asked for with its contents.
        let full = try await session.create("Full", in: FolderTree.root, contents: nil, adopt: false)
        _ = try await session.create("x", in: full.id, contents: file("x", Data("x".utf8)), adopt: false)
        do {
            try await session.delete(full.id, base: nil, recursive: false)
            XCTFail("deleted a full folder")
        } catch let error as ServerError { XCTAssertEqual(error, .notEmpty) }
        try await session.delete(full.id, base: nil, recursive: true)
        let left = try await client.list(folder).map(\.name)
        XCTAssertFalse(left.contains("Full"))
    }

    /// A whole server: nothing is listed before it is opened, with a key per storage.
    func testAWholeServerIsListedAsItIsOpened() async throws {
        try await client.upload(file("a", Data("deep".utf8)), as: "deep.txt", into: folder + "/Inner", expect: "none")
        let minted = try await client.mint(label: "ios tests files", verbs: "read,write,delete", folder: "Files://")
        let place = ServerPlace(number: 1, account: "t", server: Self.server, storages: [.init(name: "Files", keyName: "-", keyId: minted.id)])
        let session = try FolderSession(place: place, clients: ["Files": ServerClient(server: Self.server, token: minted.token)], in: home)
        try await session.open(FolderTree.root)
        var tree = await session.snapshot
        XCTAssertEqual(tree.items.values.map(\.name), ["Files"])
        var at = try XCTUnwrap(tree.child(of: FolderTree.root, named: "Files"))
        XCTAssertTrue(at.isStorage)
        for name in String(folder.dropFirst("Files://".count)).split(separator: "/").map(String.init) + ["Inner"] {
            try await session.open(at.id)
            tree = await session.snapshot
            at = try XCTUnwrap(tree.child(of: at.id, named: name), name)
        }
        let inner = at, mine = inner.parent
        XCTAssertTrue(tree.children(of: inner.id).isEmpty, "listed before it was opened")
        try await session.open(inner.id)
        tree = await session.snapshot
        let deep = try XCTUnwrap(tree.child(of: inner.id, named: "deep.txt"))
        let copy = home.appendingPathComponent("copy")
        _ = try await session.fetch(deep.id, to: copy)
        XCTAssertEqual(try Data(contentsOf: copy), Data("deep".utf8))

        // Saved from the phone, also when the server's file changed meanwhile.
        let (saved, _) = try await session.write(deep.id, contents: file("n", Data("from the phone".utf8)), base: deep.signature, device: "phone")
        let there = try await bytes(folder + "/Inner/deep.txt")
        XCTAssertEqual(there, Data("from the phone".utf8))
        try await Task.sleep(nanoseconds: 1_100_000_000)
        try await client.upload(file("n", Data("from the server".utf8)), as: "deep.txt", into: folder + "/Inner", expect: saved.signature)
        let (_, again) = try await session.write(deep.id, contents: file("n", Data("phone again".utf8)), base: saved.signature, device: "phone")
        XCTAssertTrue(again)
        let kinds = Set(try await contents(folder + "/Inner"))
        XCTAssertEqual(kinds, [Data("from the server".utf8), Data("phone again".utf8)])

        // A renamed folder keeps what is known of it, and what the server changed is seen.
        let renamed = try await session.rename(inner.id, to: "Inner 2")
        XCTAssertEqual(renamed.id, inner.id)
        tree = await session.snapshot
        XCTAssertEqual(tree.children(of: inner.id).count, 2)
        let since = tree.rev
        try await client.upload(file("w", Data("web".utf8)), as: "web.txt", into: folder + "/Inner 2", expect: "none")
        try await session.refresh()
        tree = await session.snapshot
        XCTAssertEqual(try XCTUnwrap(tree.changes(since: since)).updated.map(\.name), ["web.txt"])

        // A storage is no folder of the person's, and nothing goes beside it.
        let storage = try XCTUnwrap(tree.child(of: FolderTree.root, named: "Files"))
        for attempt in [{ _ = try await session.rename(storage.id, to: "x") }, { try await session.delete(storage.id, base: nil, recursive: true) },
                        { _ = try await session.create("x", in: FolderTree.root, contents: nil, adopt: false) }] as [() async throws -> Void] {
            do { try await attempt(); XCTFail("changed a storage") } catch let error as ServerError { XCTAssertEqual(error, .forbidden) }
        }
        try await session.delete(renamed.id, base: nil, recursive: true)
        let left = try await client.list(folder).map(\.name)
        XCTAssertFalse(left.contains("Inner 2"))
        XCTAssertNotNil(tree.item(mine))
        let ended = await ServerClient(server: Self.server, token: minted.token).revokeSelf()
        XCTAssertEqual(ended, .revoked)
    }

    /// A file is seen where it went before the folder it left is listed again: one
    /// item, the same one. Another file of the same name and contents is not it.
    func testAMovedFileStaysTheSameItem() async throws {
        let same = Data("same".utf8)
        try await client.upload(file("a", Data("moves".utf8)), as: "moves.txt", into: folder + "/Inner", expect: "none")
        for place in [folder, folder + "/Inner"] { try await client.upload(file("s", same), as: "same.txt", into: place, expect: "none") }
        let place = ServerPlace(number: 3, account: "t", server: Self.server, storages: [.init(name: "Files", keyName: "-", keyId: 0)])
        let session = try FolderSession(place: place, clients: ["Files": client], in: home)
        try await session.open(FolderTree.root)
        var tree = await session.snapshot
        var at = try XCTUnwrap(tree.child(of: FolderTree.root, named: "Files"))
        for name in String(folder.dropFirst("Files://".count)).split(separator: "/").map(String.init) {
            try await session.open(at.id)
            tree = await session.snapshot
            at = try XCTUnwrap(tree.child(of: at.id, named: name), name)
        }
        try await session.open(at.id)
        tree = await session.snapshot
        let inner = try XCTUnwrap(tree.child(of: at.id, named: "Inner"))
        try await session.open(inner.id)
        tree = await session.snapshot
        let moves = try XCTUnwrap(tree.child(of: inner.id, named: "moves.txt"))
        let twins = Set(tree.items.values.filter { $0.name == "same.txt" }.map(\.id))
        XCTAssertEqual(twins.count, 2)

        try await client.move(folder + "/Inner/moves.txt", into: folder)
        try await session.open(at.id)
        tree = await session.snapshot
        let found = tree.items.values.filter { $0.name == "moves.txt" }
        XCTAssertEqual(found.map(\.id), [moves.id], "known once, as the same item")
        XCTAssertEqual(found.map(\.parent), [at.id])
        XCTAssertEqual(Set(tree.items.values.filter { $0.name == "same.txt" }.map(\.id)), twins)

        // Changed on the phone right after, with the folder it left still not listed again.
        _ = try await session.write(moves.id, contents: file("n", Data("after the move".utf8)), base: found.first?.signature, device: "phone")
        let there = try await bytes(folder + "/moves.txt")
        XCTAssertEqual(there, Data("after the move".utf8))
        try await session.open(inner.id)
        tree = await session.snapshot
        XCTAssertEqual(tree.child(of: at.id, named: "moves.txt")?.id, moves.id)
        XCTAssertEqual(tree.children(of: inner.id).map(\.name), ["same.txt"])
        XCTAssertEqual(Set(tree.items.values.filter { $0.name == "same.txt" }.map(\.id)), twins)
    }

    /// Storages that refuse the phone do not keep the others' changes from it.
    func testAStorageThatFailsHoldsUpNoOther() async throws {
        let minted = try await client.mint(label: "ios tests others", verbs: "read", folder: "Files://")
        var clients = ["Files": ServerClient(server: Self.server, token: minted.token)]
        // Gone through in no set order: with many, one comes first.
        for number in 1...12 { clients["Gone\(number)"] = ServerClient(server: Self.server, token: "no-key") }
        let place = ServerPlace(number: 2, account: "t", server: Self.server, storages: clients.keys.map { .init(name: $0, keyName: "-", keyId: 0) })
        let session = try FolderSession(place: place, clients: clients, in: home)
        try await session.open(FolderTree.root)
        var tree = await session.snapshot
        var at = try XCTUnwrap(tree.child(of: FolderTree.root, named: "Files"))
        for name in String(folder.dropFirst("Files://".count)).split(separator: "/").map(String.init) {
            try await session.open(at.id)
            tree = await session.snapshot
            at = try XCTUnwrap(tree.child(of: at.id, named: name), name)
        }
        try await session.open(at.id)
        try await client.upload(file("n", Data("new".utf8)), as: "new.txt", into: folder, expect: "none")
        do {
            try await session.refresh()
            XCTFail("nobody hears of the storages that failed")
        } catch let error as ServerError { XCTAssertEqual(error, .refused) }
        tree = await session.snapshot
        XCTAssertNotNil(tree.child(of: at.id, named: "new.txt"))
        _ = await clients["Files"]?.revokeSelf()
    }

    private func contents(_ folder: String) async throws -> [Data] {
        var all: [Data] = []
        for file in try await client.list(folder) where !file.isFolder { all.append(try await bytes(ServerPath.join(folder, file.name))) }
        return all
    }

    /// Runs last: a screen test let the app see the simulator's photos.
    func testBacksUpTheCameraRoll() async throws {
        XCTAssertEqual(BackupPhotos.access, "all", "status \(PHPhotoLibrary.authorizationStatus(for: .readWrite).rawValue)")
        let account = "backup-" + UUID().uuidString
        let minted = try await client.mint(label: "ios tests backup", verbs: "read,write", folder: folder)
        let entry = BackupAccount(account: account, server: Self.server, folder: folder, keyId: minted.id, includeVideos: true)
        try SharedKeychain.save(Data(minted.token.utf8), as: entry.keyName)
        try BackupBook.shelf().change { $0.put(entry) }
        let all = BackupPhotos.assets(includeVideos: true).count
        XCTAssertGreaterThan(all, 0)
        let went = await BackupRunner.shared.start(account, asked: true, progress: nil)?.value
        XCTAssertEqual(went, true)
        let counts = try BackupLedger().counts(account)
        XCTAssertEqual(counts.uploaded, all)
        XCTAssertEqual(counts.failed, 0)
        let files = try await client.list(folder).filter { !$0.isFolder }
        XCTAssertGreaterThanOrEqual(files.count, all)
        XCTAssertTrue(files.allSatisfy { $0.size > 0 })
        // A reinstalled app finds its photos there and sends none twice.
        try BackupLedger().forget(account)
        let again = await BackupRunner.shared.start(account, asked: true, progress: nil)?.value
        XCTAssertEqual(again, true)
        let after = try await client.list(folder).filter { !$0.isFolder }.count
        XCTAssertEqual(after, files.count)
        let ended = await BackupRunner.shared.forget(account, token: Self.token)
        XCTAssertEqual(ended, .revoked)
        XCTAssertNil(try BackupBook.shelf().read()[account])
    }

    func testAPersonsUploadsGoToTheFolderAndTheirKeyEnds() async throws {
        let session = FilexNativePlugin.Session(account: "up-" + UUID().uuidString, server: Self.server, token: Self.token)
        let box = home.appendingPathComponent("in")
        try FileManager.default.createDirectory(at: box, withIntermediateDirectories: true)
        let sent = try ["1.txt", "2.txt"].map { name -> URL in
            let file = box.appendingPathComponent(name)
            try Data(name.utf8).write(to: file)
            return file
        }
        let ended = expectation(forNotification: UploadRunner.changed, object: nil) { $0.userInfo?["active"] as? Bool == false && $0.userInfo?["done"] as? Int == 2 }
        // As a server with one storage names it in the file view.
        let started = try await UploadRunner.shared.take(sent, session, to: String(folder.dropFirst("Files://".count)), device: "Test")
        XCTAssertEqual(started, 2)
        await fulfillment(of: [ended], timeout: 60)
        let names = Set(try await client.list(folder).map(\.name))
        XCTAssertTrue(names.isSuperset(of: ["1.txt", "2.txt"]))
        do {
            _ = try await UploadRunner.shared.take([], session, to: "Files://.trash", device: "Test")
            XCTFail("took uploads for the trash")
        } catch let error as ServerError { XCTAssertEqual(error.code, "place") }
    }
}

/// A key of the administrator's, as the app gets one by pairing.
private func newKey(_ server: String) async throws -> String {
    let env = ProcessInfo.processInfo.environment
    let session = URLSession(configuration: .ephemeral)
    func post(_ path: String, _ body: [String: Any]) async throws -> [String: Any] {
        var request = URLRequest(url: URL(string: server + path)!)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue(server, forHTTPHeaderField: "Origin")
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, response) = try await session.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(status) else { throw ServerError.failed(status) }
        return try JSONSerialization.jsonObject(with: data) as? [String: Any] ?? [:]
    }
    _ = try await post("/api/auth/login", ["email": env["FILEX_EMAIL"] ?? "", "password": env["FILEX_PASSWORD"] ?? ""])
    let made = try await post("/api/tokens", ["label": "ios tests", "scopes": "read,write,delete"])
    return try XCTUnwrap(made["token"] as? String)
}

/// The test server behind another address, with `answer` deciding what comes
/// back; an answer that throws is a connection that ends without one.
private final class Between: @unchecked Sendable {
    struct Ask { var method = "", path = "", headers: [String: String] = [:], body = Data() }
    struct Reply { var status = 200, body = Data("{}".utf8) }
    typealias Pass = () async throws -> Reply

    private let listener: NWListener
    private let queue = DispatchQueue(label: "filex.tests.between")
    private let upstream: String
    private let answer: (Ask, Pass) async throws -> Reply
    private(set) var address = ""

    init(_ upstream: String, _ answer: @escaping (Ask, Pass) async throws -> Reply) async throws {
        self.upstream = upstream
        self.answer = answer
        let wanted = NWParameters.tcp
        wanted.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        listener = try NWListener(using: wanted)
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { return }
            connection.start(queue: self.queue)
            self.read(connection, Data())
        }
        listener.start(queue: queue)
        for _ in 0..<100 where listener.state != .ready { try await Task.sleep(nanoseconds: 100_000_000) }
        let port = try XCTUnwrap(listener.port).rawValue
        address = "http://127.0.0.1:\(port)"
    }

    func stop() { listener.cancel() }

    private func read(_ connection: NWConnection, _ before: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 1 << 20) { data, _, done, error in
            let all = before + (data ?? Data())
            if let ask = Self.parse(all) {
                Task { await self.reply(ask, connection) }
            } else if done || error != nil { connection.cancel() } else { self.read(connection, all) }
        }
    }

    private static func parse(_ data: Data) -> Ask? {
        guard let end = data.range(of: Data("\r\n\r\n".utf8)) else { return nil }
        let lines = String(decoding: data[..<end.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")
        let first = lines[0].split(separator: " ").map(String.init)
        guard first.count == 3 else { return nil }
        var ask = Ask(method: first[0], path: first[1])
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            ask.headers[line[..<colon].lowercased()] = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
        }
        ask.body = Data(data[end.upperBound...])
        return ask.body.count >= Int(ask.headers["content-length"] ?? "0") ?? 0 ? ask : nil
    }

    private func reply(_ ask: Ask, _ connection: NWConnection) async {
        guard let reply = try? await answer(ask, { try await self.pass(ask) }) else { connection.cancel(); return }
        let head = "HTTP/1.1 \(reply.status) Answer\r\nContent-Type: application/json\r\nContent-Length: \(reply.body.count)\r\nConnection: close\r\n\r\n"
        connection.send(content: Data(head.utf8) + reply.body, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in connection.cancel() })
    }

    private func pass(_ ask: Ask) async throws -> Reply {
        var request = URLRequest(url: try XCTUnwrap(URL(string: upstream + ask.path)))
        request.httpMethod = ask.method
        for name in ["authorization", "content-type"] { if let value = ask.headers[name] { request.setValue(value, forHTTPHeaderField: name) } }
        if !ask.body.isEmpty { request.httpBody = ask.body }
        let (data, response) = try await URLSession(configuration: .ephemeral).data(for: request)
        return Reply(status: (response as? HTTPURLResponse)?.statusCode ?? 0, body: data)
    }
}

/// The person signs out while the server answers something for the account:
/// nothing of it stays on the phone, and the server ends what it made.
final class SignOutRaceTests: XCTestCase {
    private static let server = ProcessInfo.processInfo.environment["FILEX_SERVER"] ?? ""
    private static var token = ""
    private var plugin: FilexNativePlugin!
    private typealias Session = FilexNativePlugin.Session

    /// What the test and the answers share.
    private final class Notes: @unchecked Sendable {
        private let lock = NSLock()
        private struct Kept { var key: String?; var asked = false, released = false }
        private var kept = Kept()
        var key: String? { read { $0.key } }
        var asked: Bool { read { $0.asked } }
        var released: Bool { read { $0.released } }
        private func read<T>(_ work: (Kept) -> T) -> T { lock.lock(); defer { lock.unlock() }; return work(kept) }
        func release() { lock.lock(); kept.released = true; lock.unlock() }
        /// True for the first that asks.
        func take(_ key: String?) -> Bool { lock.lock(); defer { lock.unlock() }; if kept.asked { return false }; kept.asked = true; kept.key = key; return true }
    }

    override func setUp() async throws {
        try XCTSkipIf(Self.server.isEmpty, "no filex server (scripts/ios/build.sh test starts one)")
        if Self.token.isEmpty { Self.token = try await newKey(Self.server) }
        plugin = await MainActor.run { FilexNativePlugin() }
    }

    private func until(_ what: String, _ check: () async throws -> Bool) async throws {
        for _ in 0..<600 {
            if try await check() { return }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        XCTFail("not within a minute: \(what)")
    }

    private func status(_ key: String) async throws -> Int {
        let client = ServerClient(server: Self.server, token: key)
        return try await client.status(client.request("GET", "/api/auth/me"))
    }

    private func folder() async throws -> String {
        let folder: String = "Files://Tests/" + UUID().uuidString.prefix(8)
        try await ServerClient(server: Self.server, token: Self.token).makeFolders(folder)
        return folder
    }

    /// `work` asks for a key, and the answer waits for the sign-out. `again`: the person signs in
    /// once more and does that before it comes. `away`: the server is gone once it answered.
    private func race(away: Bool = false, _ work: @escaping (Session) async throws -> Void, again: ((Session) async throws -> Void)? = nil,
                      then check: (Session) throws -> Void = { _ in }) async throws {
        let notes = Notes()
        let between = try await Between(Self.server) { ask, pass in
            if away, notes.released, ask.method == "DELETE" { throw URLError(.networkConnectionLost) }
            let reply = try await pass()
            if ask.method == "POST", ask.path == "/api/tokens" {
                let made = (try? JSONSerialization.jsonObject(with: reply.body)) as? [String: Any]
                if notes.take(made?["token"] as? String) {
                    for _ in 0..<500 where !notes.released { try await Task.sleep(nanoseconds: 100_000_000) }
                }
            }
            return reply
        }
        defer { between.stop() }
        let session = Session(account: between.address + "|" + UUID().uuidString, server: between.address, token: Self.token)
        let working = Task { try await work(session) }
        try await until("a key is asked for") { notes.asked }
        let key = try XCTUnwrap(notes.key)
        let before = try await status(key)
        XCTAssertEqual(before, 200, "the key works")
        _ = await plugin.signOut(session.account, token: Self.token)
        try await again?(session)
        notes.release()
        do {
            try await working.value
            XCTFail("it says that it worked")
        } catch { XCTAssertTrue(error is SignOuts.Gone, "\(error)") }
        let after = try await status(key)
        XCTAssertEqual(after, away ? 200 : 401)
        if away { _ = await ServerClient(server: Self.server, token: key).revokeSelf() }
        let book = try KeptFolders.shelf().read()
        XCTAssertFalse(book.folders.contains { $0.account == session.account })
        XCTAssertFalse(book.places.contains { $0.account == session.account })
        try check(session)
        _ = await plugin.signOut(session.account, token: Self.token)
    }

    func testKeepingAFolder() async throws {
        let path = try await folder(), next = try KeptFolders.shelf().read().next
        try await race({ [plugin] in _ = try await plugin!.keep(path, $0, since: SignOuts.shared.count($0.account)) })
        XCTAssertNil(SharedKeychain.load("folder.\(next)"))
    }

    func testKeepingAFolderWithTheServerGone() async throws {
        let path = try await folder(), next = try KeptFolders.shelf().read().next
        try await race(away: true, { [plugin] in _ = try await plugin!.keep(path, $0, since: SignOuts.shared.count($0.account)) })
        XCTAssertNil(SharedKeychain.load("folder.\(next)"))
    }

    func testANewKeyForAFolder() async throws {
        let path = try await folder(), next = try KeptFolders.shelf().read().next
        try await race({ [plugin] session in
            let since = SignOuts.shared.count(session.account)
            guard case .kept(let folder, _) = try KeptFolders.shelf().change({ $0.keep(account: session.account, server: session.server, path: path) }) else {
                return XCTFail("not kept")
            }
            try await plugin!.renew(folder, session, since: since)
        })
        XCTAssertNil(SharedKeychain.load("folder.\(next)"))
    }

    func testTheWholeServer() async throws {
        try await race({ [plugin] in _ = try await plugin!.showServer($0, since: SignOuts.shared.count($0.account)) })
    }

    private func backUp(_ folder: String) -> (Session) async throws -> Void {
        { [plugin] in try await plugin!.backUp(to: folder, $0, since: SignOuts.shared.count($0.account)) { _ in } }
    }

    private func backupKey(_ session: Session) -> String? {
        SharedKeychain.load(BackupAccount(account: session.account, server: session.server, folder: "").keyName).map { String(decoding: $0, as: UTF8.self) }
    }

    func testTheCameraBackup() async throws {
        try await race(backUp(try await folder()), then: {
            XCTAssertNil(self.backupKey($0))
            XCTAssertNil(try BackupBook.shelf().read()[$0.account])
        })
    }

    /// Every sign-in uses the same name for the backup's key.
    func testTheCameraBackupAndSignedInAgain() async throws {
        let first = try await folder(), second = try await self.folder()
        var key: String?
        try await race(backUp(first), again: { session in
            try await self.backUp(second)(session)
            let made = try XCTUnwrap(self.backupKey(session))
            // Moved to another folder: the key before that one ends.
            try await self.backUp(first)(session)
            let old = try await self.status(made)
            XCTAssertEqual(old, 401)
            key = self.backupKey(session)
        }, then: { session in
            XCTAssertNotNil(key)
            XCTAssertEqual(self.backupKey(session), key, "the new sign-in's key stays")
            XCTAssertEqual(try BackupBook.shelf().read()[session.account]?.enabled, true)
        })
    }

    private func here() -> Session { Session(account: Self.server + "|" + UUID().uuidString, server: Self.server, token: Self.token) }

    private func end(_ key: String?) async throws {
        let outcome = await ServerClient(server: Self.server, token: try XCTUnwrap(key)).revokeSelf()
        XCTAssertEqual(outcome, .revoked)
    }

    /// The server ended the backup's key: saving the same folder again gets a new one, and keeps what is known to be there.
    func testSavingTheBackupAgainGetsANewKey() async throws {
        let session = here(), folder = try await self.folder(), save = backUp(folder)
        try await save(session)
        let first = backupKey(session)
        try await save(session)
        XCTAssertEqual(backupKey(session), first, "one that works stays")
        try BackupLedger().set(session.account, asset: "a", part: "original", modified: 1, remote: folder + "/a.jpg", state: .done)
        try await end(first)
        try await save(session)
        let second = try XCTUnwrap(backupKey(session))
        XCTAssertNotEqual(second, first)
        let now = try await status(second)
        XCTAssertEqual(now, 200)
        XCTAssertEqual(try BackupLedger().parts(session.account, asset: "a", modified: 1).count, 1)
        _ = await plugin.signOut(session.account, token: Self.token)
    }

    /// The server ended the place's keys: it gets new ones and stays where it is, also when the server cannot be reached.
    func testTheWholeServerGetsNewKeysInItsPlace() async throws {
        let session = here(), since = SignOuts.shared.count(session.account)
        _ = try await plugin.showServer(session, since: since)
        let place = try XCTUnwrap(KeptFolders.shelf().read().places.first { $0.account == session.account })
        let domain = FolderDomains.domain(place, among: [])
        func keys(_ place: ServerPlace) -> [String?] { place.storages.map { SharedKeychain.load($0.keyName).map { String(decoding: $0, as: UTF8.self) } } }
        let first = keys(place)
        XCTAssertFalse(first.isEmpty)
        let same = try await FolderDomains.fit(place, session, since: since)
        XCTAssertEqual(same, place)
        XCTAssertEqual(keys(same), first, "those that work stay")

        for key in first { try await end(key) }
        let away = Session(account: session.account, server: "http://127.0.0.1:9", token: Self.token)
        do {
            _ = try await plugin.showServer(away, since: since)
            XCTFail("shown")
        } catch { XCTAssertEqual(error as? ServerError, .unreachable) }
        let still = try await listed(domain)
        XCTAssertNotNil(still, "what is not sent yet is still there")

        let now = try await FolderDomains.fit(place, session, since: since)
        XCTAssertEqual(now.number, place.number)
        XCTAssertEqual(now.storages.map(\.keyName), place.storages.map(\.keyName))
        for (key, old) in zip(keys(now), first) {
            XCTAssertNotEqual(key, old)
            let answer = try await status(XCTUnwrap(key))
            XCTAssertEqual(answer, 200)
        }
        XCTAssertEqual(try KeptFolders.shelf().read().places.first { $0.number == place.number }, now)
        let there = try await listed(domain)
        XCTAssertNotNil(there)
        _ = await plugin.signOut(session.account, token: Self.token)
    }

    /// Signed out with changes that are only here: the place stays without its key, and gets a new one for the same account only.
    func testAFolderThatIsLeftWaitsForItsAccount() async throws {
        let session = here(), path = try await self.folder(), since = SignOuts.shared.count(session.account)
        _ = try await plugin.keep(path, session, since: since)
        func now() throws -> KeptFolder { try XCTUnwrap(KeptFolders.shelf().read().folders.first { $0.account == session.account }) }
        func key(_ folder: KeptFolder) -> String? { SharedKeychain.load(folder.keyName).map { String(decoding: $0, as: UTF8.self) } }
        let folder = try now(), first = try XCTUnwrap(key(folder)), domain = FolderDomains.domain(folder, among: [])
        let outcome = try await FolderDomains.leave(folder, accountToken: Self.token)
        XCTAssertEqual(outcome, .revoked)
        let ended = try await status(first)
        XCTAssertEqual(ended, 401)
        XCTAssertNil(key(folder))
        XCTAssertEqual(try now().status, "auth_required")
        let place = try await listed(domain)
        XCTAssertNotNil(place, "its place, with what is not sent, is still there")

        let other = Session(account: Self.server + "|" + UUID().uuidString, server: Self.server, token: Self.token)
        await plugin.renewKeptFolders(other, since: SignOuts.shared.count(other.account))
        let away = Session(account: session.account, server: "http://127.0.0.1:9", token: Self.token)
        await plugin.renewKeptFolders(away, since: since)
        XCTAssertNil(key(folder))
        XCTAssertEqual(try now().again, true, "tried again")

        await plugin.renewKeptFolders(session, since: since)
        let second = try XCTUnwrap(key(folder)), works = try await status(second)
        XCTAssertEqual(works, 200)
        XCTAssertNil(try now().again)
        // Signed in again with a key that still works: it is replaced, and ends.
        try KeptFolders.shelf().change { $0.signedIn(session.account) }
        await plugin.renewKeptFolders(session, since: since)
        let third = try XCTUnwrap(key(folder)), old = try await status(second), new = try await status(third)
        XCTAssertEqual(old, 401)
        XCTAssertEqual(new, 200)
        _ = await plugin.signOut(session.account, token: Self.token)
        XCTAssertFalse(try KeptFolders.shelf().read().folders.contains { $0.account == session.account })
    }

    /// The Files extension lives on while the app gives a place a new key.
    func testAClientUsesTheKeyAsItIsNow() throws {
        var key: String? = "one"
        let client = ServerClient(server: Self.server, token: "first", renewed: { key })
        func sent() throws -> String? { try client.request("GET", "/api/auth/me").value(forHTTPHeaderField: "Authorization") }
        XCTAssertEqual(try sent(), "Bearer one")
        key = "two"
        XCTAssertEqual(try sent(), "Bearer two")
        key = nil
        XCTAssertEqual(try sent(), "Bearer first")
    }

    func testSendingFiles() async throws {
        let path = try await self.folder()
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".txt")
        try Data("sent".utf8).write(to: file)
        try await race({ _ = try await UploadRunner.shared.take([file], $0, to: path, device: "Test") }, then: { session in
            XCTAssertFalse(try Shelf<UploadQueue>("uploads", empty: UploadQueue()).read().rows.contains { $0.account == session.account })
        })
        XCTAssertTrue(FileManager.default.fileExists(atPath: file.path), "the page still has its file")
        try FileManager.default.removeItem(at: file)
    }

    /// The published server knows no APNs subscriptions yet: a stand-in with its rules
    /// (filex backend/internal/db/push_sql.go). A phone has one row, whoever tells of it
    /// last holds it, and only the key that holds it ends it.
    private final class PushRows: @unchecked Sendable {
        private let lock = NSLock()
        private var rows: [String: (id: Int, holder: String, p256dh: String)] = [:]
        private var held = false

        func save(_ ask: Between.Ask) -> Int {
            let body = (try? JSONSerialization.jsonObject(with: ask.body)) as? [String: Any]
            let device = body?["device_token"] as? String ?? "", keys = body?["keys"] as? [String: String]
            lock.lock()
            defer { lock.unlock() }
            let id = rows[device]?.id ?? 40
            rows[device] = (id, ask.headers["authorization"] ?? "", keys?["p256dh"] ?? "")
            return id
        }

        func end(_ ask: Between.Ask) -> Int {
            lock.lock()
            defer { lock.unlock() }
            guard let row = rows.first(where: { ask.path.hasSuffix("/\($0.value.id)") && $0.value.holder == ask.headers["authorization"] }) else { return 404 }
            rows[row.key] = nil
            return 204
        }

        func keys(_ device: String) -> String? { lock.lock(); defer { lock.unlock() }; return rows[device]?.p256dh }
        /// The next subscription's answer waits.
        func hold() { lock.lock(); held = true; lock.unlock() }
        func isHeld() -> Bool { lock.lock(); defer { lock.unlock() }; let was = held; held = false; return was }
    }

    private let device = String(repeating: "ab", count: 32)

    /// While the server answers, `leave` ends the account's notifications; then they are
    /// turned on again for the same phone with `again`'s key, or not. The late answer changes nothing.
    private func push(before: Bool = false, again: String?, leave: (Session) async -> Void) async throws {
        let notes = Notes(), rows = PushRows()
        let between = try await Between(Self.server) { ask, _ in
            guard ask.method == "POST" else { return .init(status: rows.end(ask), body: Data()) }
            let id = rows.save(ask)
            if rows.isHeld(), notes.take(nil) {
                for _ in 0..<500 where !notes.released { try await Task.sleep(nanoseconds: 100_000_000) }
            }
            return .init(status: 201, body: Data("{\"id\":\(id)}".utf8))
        }
        defer { between.stop() }
        let device = self.device
        let session = Session(account: between.address + "|" + UUID().uuidString, server: between.address, token: "fx_one")
        let since = SignOuts.shared.count(session.account)
        if before { try await plugin.subscribe(session, device: device, since: since) }
        rows.hold()
        let working = Task { [plugin] in try await plugin!.subscribe(session, device: device, since: since, renewing: before) }
        try await until("the server is asked") { notes.asked }
        await leave(session)
        XCTAssertNil(PushKeys.load(session.account))
        var second: Task<Void, Error>?
        if let again {
            let next = Session(account: session.account, server: session.server, token: again), now = SignOuts.shared.count(session.account)
            second = Task { [plugin] in try await plugin!.subscribe(next, device: device, since: now) }
            // Time to be through before the late answer, if it does not wait for it.
            try await Task.sleep(nanoseconds: 2_000_000_000)
        }
        notes.release()
        do {
            try await working.value
            XCTFail("it says that it worked")
        } catch { XCTAssertTrue(error is SignOuts.Gone, "\(error)") }
        try await second?.value
        let mine = PushKeys.load(session.account)
        XCTAssertEqual(mine?.subscription, again == nil ? nil : 40)
        XCTAssertEqual(rows.keys(device), mine.map { WebPush.encode(base64url: $0.publicKey) }, "the server encrypts for the keys this phone has, or not at all")
        XCTAssertEqual(try PushAccounts.shelf().read().accounts.contains(session.account), again != nil)
        await plugin.forgetPush(session.account, token: again ?? session.token)
        XCTAssertNil(PushKeys.load(session.account))
        XCTAssertNil(rows.keys(device))
    }

    func testNotifications() async throws {
        try await push(again: nil) { [plugin] in _ = await plugin!.signOut($0.account, token: $0.token) }
    }

    func testNotificationsAndSignedInAgain() async throws {
        try await push(again: "fx_two") { [plugin] in _ = await plugin!.signOut($0.account, token: $0.token) }
    }

    /// The same sign-in, so the late answer's key could end the new row.
    func testNotificationsTurnedOffAndOnAgain() async throws {
        try await push(before: true, again: "fx_one") { [plugin] in await plugin!.forgetPush($0.account, token: $0.token) }
    }

    func testNotificationsTurnedOff() async throws {
        try await push(before: true, again: nil) { [plugin] in await plugin!.forgetPush($0.account, token: $0.token) }
    }
}

/// The upload list out of reach for a while, as behind the phone's lock.
final class UploadListTests: XCTestCase {
    private static let server = ProcessInfo.processInfo.environment["FILEX_SERVER"] ?? ""
    private static var token = ""
    private var home: URL!
    private var folder = ""
    private var client: ServerClient { ServerClient(server: Self.server, token: Self.token) }
    private var list: URL { home.appendingPathComponent("uploads.json") }

    /// What the test and the answers share.
    private final class Notes: @unchecked Sendable {
        private let lock = NSLock()
        private var isAway = false, uploads = 0, keys = 0
        var away: Bool {
            get { lock.lock(); defer { lock.unlock() }; return isAway }
            set { lock.lock(); isAway = newValue; lock.unlock() }
        }
        var counts: (uploads: Int, keys: Int) { lock.lock(); defer { lock.unlock() }; return (uploads, keys) }
        func count(_ path: String, _ method: String) {
            lock.lock()
            defer { lock.unlock() }
            if path.contains("action=upload") { uploads += 1 }
            if method == "POST", path == "/api/tokens" { keys += 1 }
        }
    }

    override func setUp() async throws {
        try XCTSkipIf(Self.server.isEmpty, "no filex server (scripts/ios/build.sh test starts one)")
        if Self.token.isEmpty { Self.token = try await newKey(Self.server) }
        home = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: home, withIntermediateDirectories: true)
        folder = "Files://Tests/" + UUID().uuidString.prefix(8)
        try await client.makeFolders(folder)
    }

    override func tearDown() async throws {
        guard let home else { return }
        try? lock(false)
        try? FileManager.default.removeItem(at: home)
    }

    private func lock(_ away: Bool) throws {
        try FileManager.default.setAttributes([.posixPermissions: away ? 0 : 0o600], ofItemAtPath: list.path)
        XCTAssertEqual((try? Data(contentsOf: list)) == nil, away)
    }

    private func file() throws -> URL {
        let file = home.appendingPathComponent("one.txt")
        try Data("one".utf8).write(to: file)
        return file
    }

    private func names() async throws -> [String] { try await client.list(folder).map(\.name) }

    /// Uploads fail as without a connection while `away`; `sent` runs when the server has one.
    private func between(_ notes: Notes, sent: @escaping () throws -> Void = {}) async throws -> Between {
        try await Between(Self.server) { ask, pass in
            notes.count(ask.path, ask.method)
            guard ask.path.contains("action=upload") else { return try await pass() }
            if notes.away { throw URLError(.networkConnectionLost) }
            let reply = try await pass()
            try sent()
            return reply
        }
    }

    private func session(_ between: Between) -> FilexNativePlugin.Session {
        FilexNativePlugin.Session(account: between.address + "|" + UUID().uuidString, server: between.address, token: Self.token)
    }

    /// The person started it, and the list cannot be read when it is to go on.
    func testNothingIsLostWhileTheListIsOutOfReach() async throws {
        let notes = Notes()
        notes.away = true
        let between = try await self.between(notes)
        defer { between.stop() }
        let runner = UploadRunner(in: home), from = try self.file()
        let taken = try await runner.take([from], session(between), to: folder, device: "Test")
        XCTAssertEqual(taken, 1)
        let first = await runner.drainOnce(nil).value
        XCTAssertFalse(first)
        let account = try XCTUnwrap(Shelf<UploadQueue>("uploads", empty: UploadQueue(), in: home).written().rows.first).account
        let mine = await runner.waiting(account), others = await runner.waiting("nobody")
        XCTAssertEqual(mine, 1, "it is counted")
        XCTAssertEqual(others, 0)
        try lock(true)
        notes.away = false
        let tries = notes.counts.uploads
        let second = await runner.drainOnce(nil).value
        XCTAssertFalse(second, "it does not say that all is sent")
        XCTAssertEqual(notes.counts.uploads, tries)
        try lock(false)
        let third = await runner.drainOnce(nil).value
        XCTAssertTrue(third)
        let there = try await names()
        XCTAssertEqual(there, ["one.txt"])
        let left = try Shelf<UploadQueue>("uploads", empty: UploadQueue(), in: home).written().rows
        XCTAssertEqual(left, [])
    }

    /// It went up, and the list cannot be written: not sent again, also by the next start of the app.
    func testNothingIsSentTwice() async throws {
        let notes = Notes()
        notes.away = true
        let list = self.list
        let between = try await self.between(notes) { try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: list.path) }
        defer { between.stop() }
        let runner = UploadRunner(in: home), from = try file()
        _ = try await runner.take([from], session(between), to: folder, device: "Test")
        _ = await runner.drainOnce(nil).value
        notes.away = false
        _ = await runner.drainOnce(nil).value
        let sent = try await names(), tries = notes.counts.uploads
        XCTAssertEqual(sent, ["one.txt"])
        try lock(false)
        let shelf = try Shelf<UploadQueue>("uploads", empty: UploadQueue(), in: home), rows = try shelf.written().rows
        XCTAssertEqual(rows.count, 1, "the list still names it")
        let next = await UploadRunner(in: home).drainOnce(nil).value
        XCTAssertTrue(next)
        XCTAssertEqual(notes.counts.uploads, tries)
        let still = try await names(), left = try shelf.written().rows
        XCTAssertEqual(still, ["one.txt"])
        XCTAssertEqual(left, [])
        XCTAssertNil(try SharedKeychain.load(XCTUnwrap(rows.first).key), "its key ended with it")
    }

    /// Before the first unlock the Keychain answers errSecInteractionNotAllowed: that is not a key that is gone.
    func testAnUploadWaitsForItsKey() async throws {
        let notes = Notes()
        notes.away = true
        let between = try await self.between(notes)
        defer { between.stop() }
        let runner = UploadRunner(in: home), from = try self.file()
        _ = try await runner.take([from], session(between), to: folder, device: "Test")
        _ = await runner.drainOnce(nil).value
        let row = try XCTUnwrap(Shelf<UploadQueue>("uploads", empty: UploadQueue(), in: home).written().rows.first)
        let copy = SharedKeychain.copy
        defer { SharedKeychain.copy = copy }
        SharedKeychain.copy = { query, result in
            (query as NSDictionary)[kSecAttrAccount as String] as? String == row.key ? errSecInteractionNotAllowed : copy(query, result)
        }
        XCTAssertThrowsError(try SharedKeychain.find(row.key))
        notes.away = false
        let tries = notes.counts.uploads
        let locked = await runner.drainOnce(nil).value
        XCTAssertFalse(locked)
        XCTAssertEqual(notes.counts.uploads, tries)
        XCTAssertTrue(FileManager.default.fileExists(atPath: home.appendingPathComponent("outbox/" + row.id).path), "its file is still here")
        SharedKeychain.copy = copy
        // The phone is unlocked: it goes by itself.
        runner.watchLock()
        await MainActor.run { NotificationCenter.default.post(name: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil) }
        let sent = try await within(60) { try await self.names() == ["one.txt"] }
        XCTAssertTrue(sent)
    }

    /// One file waits, and the server has ended its key, as a password change that signs the phones out does.
    private func ended(_ notes: Notes, _ session: FilexNativePlugin.Session, _ runner: UploadRunner) async throws -> UploadQueue.Row {
        notes.away = true
        _ = try await runner.take([file()], session, to: folder, device: "Test")
        _ = await runner.drainOnce(nil).value
        let row = try XCTUnwrap(Shelf<UploadQueue>("uploads", empty: UploadQueue(), in: home).written().rows.first)
        let key = String(decoding: try XCTUnwrap(SharedKeychain.load(row.key)), as: UTF8.self)
        let outcome = await ServerClient(server: Self.server, token: key).revokeSelf()
        XCTAssertEqual(outcome, .revoked)
        let isRefused = await FolderDomains.isRefused(row.key, server: Self.server)
        XCTAssertTrue(isRefused)
        notes.away = false
        return row
    }

    /// The file may be the only copy there is: it stays, the person is told, and it goes once the account is open again.
    func testAFileWhoseKeyEndedWaitsForANewOne() async throws {
        let notes = Notes(), between = try await self.between(notes), session = self.session(between)
        defer { between.stop() }
        let runner = UploadRunner(in: home), row = try await ended(notes, session, runner)
        let told = expectation(forNotification: UploadRunner.changed, object: nil) {
            $0.userInfo?["active"] as? Bool == false && $0.userInfo?["refused"] as? Int == 1 && $0.userInfo?["failed"] as? Int == 0
        }
        let refused = await runner.drainOnce(nil).value
        XCTAssertFalse(refused)
        await fulfillment(of: [told], timeout: 10)
        let shelf = try Shelf<UploadQueue>("uploads", empty: UploadQueue(), in: home)
        XCTAssertEqual(try shelf.written().rows, [row])
        let kept = home.appendingPathComponent("outbox/" + row.id)
        XCTAssertEqual(try Data(contentsOf: kept), Data("one".utf8))
        let waiting = await runner.waiting(session.account)
        XCTAssertEqual(waiting, 1, "it is counted")

        // Another account's key opens nothing of this one.
        let other = FilexNativePlugin.Session(account: between.address + "|other", server: between.address, token: Self.token)
        await runner.renew(other, since: SignOuts.shared.count(other.account))
        XCTAssertEqual(try shelf.written().rows, [row])

        await runner.renew(session, since: SignOuts.shared.count(session.account))
        let keys = notes.counts.keys
        await runner.renew(session, since: SignOuts.shared.count(session.account))
        XCTAssertEqual(notes.counts.keys, keys, "one that works stays")
        let sent = await runner.drainOnce(nil).value
        XCTAssertTrue(sent)
        let there = try await names(), left = try shelf.written().rows
        XCTAssertEqual(there, ["one.txt"])
        XCTAssertEqual(left, [])
        XCTAssertFalse(FileManager.default.fileExists(atPath: kept.path))
        XCTAssertNil(SharedKeychain.load(row.key))
    }

    /// Signed out while a file waits: it stays without a key, survives another account's Cancel, and goes only for the same account.
    func testASignOutKeepsWhatWaits() async throws {
        let notes = Notes(), between = try await self.between(notes), session = self.session(between)
        defer { between.stop() }
        notes.away = true
        let runner = UploadRunner(in: home)
        _ = try await runner.take([file()], session, to: folder, device: "Test")
        _ = await runner.drainOnce(nil).value
        let shelf = try Shelf<UploadQueue>("uploads", empty: UploadQueue(), in: home), row = try XCTUnwrap(shelf.written().rows.first)
        let key = String(decoding: try XCTUnwrap(SharedKeychain.load(row.key)), as: UTF8.self)
        let ended = await runner.leave(session.account, token: Self.token)
        XCTAssertEqual(ended, [.revoked])
        XCTAssertNil(SharedKeychain.load(row.key))
        let isOver = await ServerClient(server: Self.server, token: key).isRefused()
        XCTAssertTrue(isOver)
        notes.away = false

        let told = expectation(forNotification: UploadRunner.changed, object: nil) {
            $0.userInfo?["active"] as? Bool == false && $0.userInfo?["total"] as? Int == 0
        }
        told.assertForOverFulfill = false
        _ = await runner.drainOnce(nil).value
        await fulfillment(of: [told], timeout: 10)
        await runner.cancel { $0 != session.account }
        let other = FilexNativePlugin.Session(account: between.address + "|other", server: between.address, token: Self.token)
        await runner.renew(other, since: SignOuts.shared.count(other.account))
        _ = await runner.drainOnce(nil).value
        XCTAssertEqual(try shelf.written().rows, [row])
        XCTAssertEqual(try Data(contentsOf: home.appendingPathComponent("outbox/" + row.id)), Data("one".utf8))
        let plugin = await MainActor.run { FilexNativePlugin() }
        XCTAssertFalse(plugin.isSignedIn(session.account), "no key of the account is here")
        let accounts = await runner.accounts(), before = try await names()
        XCTAssertEqual(accounts, [session.account])
        XCTAssertEqual(before, [])

        await runner.renew(session, since: SignOuts.shared.count(session.account))
        _ = await runner.drainOnce(nil).value
        let there = try await names()
        XCTAssertEqual(there, ["one.txt"])
        XCTAssertEqual(try shelf.written().rows, [])
    }

    /// The person's Cancel takes what is signed in, also a file whose key is gone.
    func testACancelTakesWhatIsSignedIn() async throws {
        let notes = Notes(), between = try await self.between(notes), session = self.session(between)
        defer { between.stop() }
        notes.away = true
        let runner = UploadRunner(in: home)
        _ = try await runner.take([file()], session, to: folder, device: "Test")
        _ = await runner.drainOnce(nil).value
        let shelf = try Shelf<UploadQueue>("uploads", empty: UploadQueue(), in: home), row = try XCTUnwrap(shelf.written().rows.first)
        SharedKeychain.delete(row.key)
        await runner.cancel { $0 == session.account }
        XCTAssertEqual(try shelf.written().rows, [])
        XCTAssertFalse(FileManager.default.fileExists(atPath: home.appendingPathComponent("outbox/" + row.id).path))
    }

    /// iOS ends an app that opens the camera for a video without saying what the microphone is for.
    func testTheCameraAndItsSoundSayWhatFor() {
        for name in ["NSCameraUsageDescription", "NSMicrophoneUsageDescription"] {
            XCTAssertFalse((Bundle.main.object(forInfoDictionaryKey: name) as? String ?? "").isEmpty, name)
        }
    }

    /// The app's own page has the camera and nothing else has it; nobody has the microphone. What the web
    /// view asks besides is answered as before.
    @MainActor
    func testThePageHasNoMicrophone() {
        final class Before: NSObject, WKUIDelegate {
            func webViewDidClose(_ webView: WKWebView) {}
        }
        let before = Before(), guarded = NoMicrophone(before, page: URL(string: "capacitor://localhost"))
        XCTAssertEqual(guarded.decision(.camera, mainFrame: true, scheme: "capacitor", host: "localhost"), .grant)
        XCTAssertEqual(guarded.decision(.microphone, mainFrame: true, scheme: "capacitor", host: "localhost"), .deny)
        XCTAssertEqual(guarded.decision(.cameraAndMicrophone, mainFrame: true, scheme: "capacitor", host: "localhost"), .deny)
        XCTAssertEqual(guarded.decision(.camera, mainFrame: false, scheme: "capacitor", host: "localhost"), .deny)
        XCTAssertEqual(guarded.decision(.camera, mainFrame: true, scheme: "https", host: "localhost"), .deny)
        XCTAssertEqual(guarded.decision(.camera, mainFrame: true, scheme: "capacitor", host: "example.com"), .deny)
        XCTAssertTrue(guarded.responds(to: NSSelectorFromString("webView:requestMediaCapturePermissionForOrigin:initiatedByFrame:type:decisionHandler:")))
        XCTAssertTrue(guarded.responds(to: #selector(WKUIDelegate.webViewDidClose(_:))))
        XCTAssertTrue(guarded.forwardingTarget(for: #selector(WKUIDelegate.webViewDidClose(_:))) as AnyObject === before)
        XCTAssertFalse(NoMicrophone(nil, page: nil).responds(to: #selector(WKUIDelegate.webViewDidClose(_:))))
    }

    /// The next file for the same folder does not get the key that ended, and takes the one that waits along.
    func testAnotherFileForThatFolderGetsANewKey() async throws {
        let notes = Notes(), between = try await self.between(notes), session = self.session(between)
        defer { between.stop() }
        let runner = UploadRunner(in: home)
        _ = try await ended(notes, session, runner)
        let second = home.appendingPathComponent("two.txt")
        try Data("two".utf8).write(to: second)
        let taken = try await runner.take([second], session, to: folder, device: "Test")
        XCTAssertEqual(taken, 1)
        let sent = try await within(60) { try await Set(self.names()) == ["one.txt", "two.txt"] }
        XCTAssertTrue(sent)
        XCTAssertEqual(notes.counts.keys, 2)
    }

    /// Notifications that could not be turned on stay off: their new key goes again.
    func testNotificationsNeedTheirList() async throws {
        let shelf = try PushAccounts.shelf()
        try shelf.change { _ in }
        let file = try AppGroup.folder().appendingPathComponent("push.json")
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: file.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: file.path) }
        XCTAssertThrowsError(try shelf.written())
        // Nobody answers there: an error of the server's would mean that it was asked.
        let server = "http://127.0.0.1:9", account = server + "|" + UUID().uuidString
        let plugin = await MainActor.run { FilexNativePlugin() }
        do {
            try await plugin.subscribe(FilexNativePlugin.Session(account: account, server: server, token: "none"), device: "00", since: SignOuts.shared.count(account))
            XCTFail("turned on")
        } catch { XCTAssertFalse(error is ServerError || error is SignOuts.Gone, "\(error)") }
        XCTAssertNil(PushKeys.load(account))
    }

    /// A list whose file is not here: sent when its key is, and lost when it came from another phone's copy.
    func testARowWithoutItsFile() async throws {
        let shelf = try Shelf<UploadQueue>("uploads", empty: UploadQueue(), in: home)
        for isSent in [true, false] {
            let row = UploadQueue.Row(id: UUID().uuidString, account: "a", server: "http://127.0.0.1:9", folder: folder, name: "one.txt", key: "upload." + UUID().uuidString)
            if isSent { try SharedKeychain.save(Data("none".utf8), as: row.key) }
            try shelf.change { $0.rows = [row] }
            let went = await UploadRunner(in: home).drainOnce(nil).value
            XCTAssertEqual(went, isSent)
            let left = try shelf.written().rows
            XCTAssertEqual(left, [])
            XCTAssertNil(SharedKeychain.load(row.key))
        }
    }

    /// The app's own book out of reach for the time of `work`.
    private func without(_ book: String, _ work: () async throws -> Void) async throws {
        let file = try AppGroup.folder().appendingPathComponent(book + ".json")
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: file.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: file.path) }
        try await work()
    }

    func testABackupIsNotOffWhileItsBookIsOutOfReach() async throws {
        let account = Self.server + "|" + UUID().uuidString
        let key = try await client.mint(label: "ios tests backup", verbs: "read,write", folder: folder)
        let entry = BackupAccount(account: account, server: Self.server, folder: folder, keyId: key.id)
        try SharedKeychain.save(Data(key.token.utf8), as: entry.keyName)
        try BackupBook.shelf().change { $0.put(entry) }
        try await without("backup") {
            do {
                _ = try await BackupRunner.shared.turnOff(account, token: Self.token)
                XCTFail("it says that it is off")
            } catch { XCTAssertFalse(error is ServerError, "\(error)") }
            XCTAssertNotNil(SharedKeychain.load(entry.keyName))
            // Signing out ends the key all the same, and says that something is left.
            let outcome = await BackupRunner.shared.forget(account, token: nil)
            XCTAssertEqual(outcome, .failed)
        }
        XCTAssertNil(SharedKeychain.load(entry.keyName))
        let old = ServerClient(server: Self.server, token: key.token)
        let status = try await old.status(old.request("GET", "/api/auth/me"))
        XCTAssertEqual(status, 401)
        try BackupBook.shelf().change { $0.drop(account) }
    }

    /// Turned off while the server is away: the key is kept to be ended later, and it is said until then.
    func testABackupTurnedOffWhileTheServerIsAway() async throws {
        let away = "http://127.0.0.1:1", account = away + "|" + UUID().uuidString
        let key = try await client.mint(label: "ios tests backup", verbs: "read,write", folder: folder)
        let entry = BackupAccount(account: account, server: away, folder: folder, keyId: key.id)
        try SharedKeychain.save(Data(key.token.utf8), as: entry.keyName)
        try BackupBook.shelf().change { $0.put(entry) }
        defer { _ = try? BackupBook.shelf().change { $0.drop(account) } }
        let session = FilexNativePlugin.Session(account: account, server: away, token: Self.token)
        let outcome = try await BackupRunner.shared.turnOff(account, token: Self.token)
        XCTAssertEqual(outcome, .failed)
        XCTAssertNil(SharedKeychain.load(entry.keyName))
        await BackupRunner.shared.endLeft(session)
        let left = try XCTUnwrap(try BackupBook.shelf().read()[account]?.left?.first)
        XCTAssertEqual(left.id, key.id)
        XCTAssertEqual(SharedKeychain.load(left.name), Data(key.token.utf8))

        // It answers again.
        try BackupBook.shelf().change { $0.edit(account) { $0.server = Self.server } }
        await BackupRunner.shared.endLeft(session)
        XCTAssertEqual(try BackupBook.shelf().read()[account]?.left, [])
        XCTAssertNil(SharedKeychain.load(left.name))
        let old = ServerClient(server: Self.server, token: key.token)
        let status = try await old.status(old.request("GET", "/api/auth/me"))
        XCTAssertEqual(status, 401)
    }

    /// The names of the keys kept to be ended later, as the Keychain has them.
    private func leftKeys() throws -> Set<String> {
        let all: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "sh.brf.filex.shared",
                                  kSecAttrAccessGroup as String: AppGroup.id, kSecMatchLimit as String: kSecMatchLimitAll, kSecReturnAttributes as String: true]
        var found: CFTypeRef?
        let status = SecItemCopyMatching(all as CFDictionary, &found)
        if status == errSecItemNotFound { return [] }
        XCTAssertEqual(status, errSecSuccess)
        let rows = try XCTUnwrap(found as? [[String: Any]])
        return Set(rows.compactMap { $0[kSecAttrAccount as String] as? String }.filter { $0.hasPrefix("left.") })
    }

    /// Signed out while the server was being asked: no entry names the key, so it does not stay in the Keychain either.
    func testALeftKeyIsNotKeptForAnAccountThatIsGone() async throws {
        let account = "http://127.0.0.1:1|" + UUID().uuidString, token = "left-" + UUID().uuidString
        let before = try leftKeys()
        XCTAssertFalse(BackupRunner.keepLeft(account, token: token, id: 7))
        XCTAssertEqual(try leftKeys(), before)
        XCTAssertNil(try BackupBook.shelf().current()[account])

        try BackupBook.shelf().change { $0.put(BackupAccount(account: account, server: "http://127.0.0.1:1", folder: folder)) }
        XCTAssertTrue(BackupRunner.keepLeft(account, token: token, id: 7))
        let left = try XCTUnwrap(try BackupBook.shelf().current()[account]?.left?.first)
        XCTAssertEqual(SharedKeychain.load(left.name), Data(token.utf8))
        // Signing out leaves nothing of it.
        _ = await BackupRunner.shared.forget(account, token: nil)
        XCTAssertNil(SharedKeychain.load(left.name))
        XCTAssertNil(try BackupBook.shelf().current()[account])
    }

    /// The settings are looked at while the server takes its time over the key that is left: nobody waits, and the page hears how it ended.
    func testALeftKeyIsTriedBehindTheSettings() async throws {
        let gate = Notes()
        gate.away = true
        let between = try await Between(Self.server) { ask, pass in
            gate.count(ask.path, ask.method)
            if ask.method == "DELETE" { for _ in 0..<200 where gate.away { try await Task.sleep(nanoseconds: 100_000_000) } }
            return try await pass()
        }
        defer { between.stop() }
        let session = self.session(between), account = session.account
        let key = try await client.mint(label: "ios tests backup", verbs: "read,write", folder: folder)
        try BackupBook.shelf().change { $0.put(BackupAccount(account: account, server: between.address, folder: folder, enabled: false)) }
        defer { _ = try? BackupBook.shelf().change { $0.drop(account) } }
        XCTAssertTrue(BackupRunner.keepLeft(account, token: key.token, id: key.id))
        let left = try XCTUnwrap(try BackupBook.shelf().current()[account]?.left?.first)

        let told = expectation(forNotification: BackupRunner.changed, object: nil) { $0.object as? String == account }
        let plugin = await MainActor.run { FilexNativePlugin() }
        let from = Date(), state = try await plugin.lookAtBackup(account, session)
        XCTAssertLessThan(Date().timeIntervalSince(from), 10, "the server is not waited for")
        XCTAssertEqual(state["keyLeft"] as? Bool, true)
        XCTAssertEqual(try BackupBook.shelf().current()[account]?.left, [left], "it has not answered yet")
        gate.away = false
        await fulfillment(of: [told], timeout: 60)
        let after = try await plugin.lookAtBackup(account, session)
        XCTAssertEqual(after["keyLeft"] as? Bool, false)
        XCTAssertNil(SharedKeychain.load(left.name))
        let old = ServerClient(server: Self.server, token: key.token)
        let status = try await old.status(old.request("GET", "/api/auth/me"))
        XCTAssertEqual(status, 401)
    }

    func testAFileIsNotTakenWhileTheListIsOutOfReach() async throws {
        try Data("{\"rows\":[]}".utf8).write(to: list)
        try lock(true)
        let notes = Notes(), between = try await self.between(notes)
        defer { between.stop() }
        let from = try file()
        do {
            _ = try await UploadRunner(in: home).take([from], session(between), to: folder, device: "Test")
            XCTFail("taken")
        } catch { XCTAssertFalse(error is SignOuts.Gone, "\(error)") }
        XCTAssertTrue(FileManager.default.fileExists(atPath: from.path), "the page still has its file")
        XCTAssertEqual(notes.counts.keys, 0)
        let outcomes = await UploadRunner(in: home).forget("nobody", token: nil)
        XCTAssertEqual(outcomes, [.failed], "a sign-out says that something may be left")
        let waiting = await UploadRunner(in: home).waiting("nobody")
        XCTAssertNil(waiting, "nor is it told that nothing waits")
    }
}

private func listed(_ domain: NSFileProviderDomain) async throws -> NSFileProviderDomain? {
    try await NSFileProviderManager.domains().first { $0.identifier == domain.identifier }
}

private func within(_ seconds: Int, _ check: () async throws -> Bool) async throws -> Bool {
    for _ in 0..<seconds * 2 {
        if try await check() { return true }
        try await Task.sleep(nanoseconds: 500_000_000)
    }
    return false
}

/// A place iOS lost, as it does when it drops the extension of the version before an update.
final class PlaceTests: XCTestCase {
    /// Nobody answers there.
    private let server = "http://127.0.0.1:9"

    private func folder() async throws -> (KeptFolder, NSFileProviderDomain) {
        let made = try KeptFolders.shelf().change { $0.keep(account: self.server + "|" + UUID().uuidString, server: self.server, path: "Files://Docs") }
        guard case .kept(let folder, _) = made else { throw CocoaError(.fileNoSuchFile) }
        try SharedKeychain.save(Data("none".utf8), as: folder.keyName)
        // Left behind, the app would put it back, beside the places of the tests on the screen.
        addTeardownBlock { _ = try? await FolderDomains.remove(folder, accountToken: nil) }
        let domain = FolderDomains.domain(folder, among: [])
        // A slow Mac knew the app's extension only 80 seconds after it was installed.
        let known = try await within(180) { (try? await FolderDomains.add(domain, tries: 1)) != nil }
        XCTAssertTrue(known, "iOS does not know the extension")
        let now = await FolderDomains.standing(domain)
        XCTAssertEqual(now, .there)
        return (folder, domain)
    }

    private func lose(_ domain: NSFileProviderDomain) async throws {
        _ = try await NSFileProviderManager.remove(domain, mode: .removeAll)
        let now = await FolderDomains.standing(domain)
        XCTAssertEqual(now, .gone)
    }

    func testALostPlaceComesBack() async throws {
        let (folder, domain) = try await self.folder()
        try await lose(domain)
        let back = try await within(60) { await FolderDomains.mend(); return try await listed(domain) != nil }
        XCTAssertTrue(back)
        _ = try await FolderDomains.remove(folder, accountToken: nil)
        let left = try await listed(domain)
        XCTAssertNil(left)
    }

    func testAFolderLetGoMeanwhileStaysAway() async throws {
        let (folder, domain) = try await self.folder()
        try await lose(domain)
        let mending = Task { await FolderDomains.mend() }
        // It waits a while before it adds, and looks again after.
        try await Task.sleep(nanoseconds: 3_300_000_000)
        _ = try await FolderDomains.remove(folder, accountToken: nil)
        await mending.value
        await FolderDomains.mend()
        let left = try await listed(domain)
        XCTAssertNil(left)
    }

    /// iOS adds it, answers with an error, and the folder is let go at that moment.
    func testAnErrorLeavesNoPlaceOfAFolderLetGo() async throws {
        let (folder, domain) = try await self.folder()
        defer { SharedKeychain.delete(folder.keyName) }
        try await lose(domain)
        var added = false
        for _ in 0..<20 where !added {
            await FolderDomains.mend(adding: { asked in
                guard asked.identifier == domain.identifier else { return }
                try await FolderDomains.add(asked)
                try KeptFolders.shelf().change { $0.drop(folder.pinId) }
                added = true
                throw CocoaError(.featureUnsupported)
            })
            if !added { try await Task.sleep(nanoseconds: 1_000_000_000) }
        }
        XCTAssertTrue(added)
        let left = try await listed(domain)
        XCTAssertNil(left)
    }

    /// Signed out: its keys are gone, also where its row is still here.
    func testAServerWithoutKeysStaysAway() async throws {
        let account = server + "|" + UUID().uuidString
        let place = try KeptFolders.shelf().change { book in
            var place = book.place(account: account, server: self.server)
            place.storages = [ServerPlace.Storage(name: "Files", keyName: place.domain + ".test")]
            book.put(place)
            return place
        }
        defer { _ = try? KeptFolders.shelf().change { $0.dropPlace(place.number) } }
        let domain = FolderDomains.domain(place, among: [])
        for _ in 0..<3 {
            await FolderDomains.mend()
            try await Task.sleep(nanoseconds: 1_000_000_000)
        }
        let without = try await listed(domain)
        XCTAssertNil(without)
        try SharedKeychain.save(Data("none".utf8), as: place.domain + ".test")
        let back = try await within(60) { await FolderDomains.mend(); return try await listed(domain) != nil }
        XCTAssertTrue(back, "with a key it comes back")
        _ = try await FolderDomains.remove(place, accountToken: nil)
    }

    func testABookThatCannotBeReadSaysNothing() async throws {
        let home = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: home, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: home) }
        let shelf = try KeptFolders.shelf(in: home), file = home.appendingPathComponent("folders.json")
        XCTAssertTrue(FolderDomains.isDropped(shelf) { !$0.folders.isEmpty }, "no file: nothing was ever kept")
        try Data("{".utf8).write(to: file)
        XCTAssertThrowsError(try shelf.written())
        XCTAssertFalse(FolderDomains.isDropped(shelf) { !$0.folders.isEmpty })
        // Out of reach, here as a folder in its place: it is not written over either.
        try FileManager.default.removeItem(at: file)
        try FileManager.default.createDirectory(at: file, withIntermediateDirectories: false)
        XCTAssertFalse(FolderDomains.isDropped(shelf) { !$0.folders.isEmpty })
        var asked = false
        XCTAssertThrowsError(try shelf.change { _ in asked = true })
        XCTAssertFalse(asked)
    }

    func testSigningOutCountsABookThatCannotBeRead() async throws {
        let file = try AppGroup.folder().appendingPathComponent("folders.json")
        let before = try? Data(contentsOf: file)
        defer { if let before { try? before.write(to: file, options: .atomic) } else { try? FileManager.default.removeItem(at: file) } }
        try Data("{".utf8).write(to: file, options: .atomic)
        let plugin = await MainActor.run { FilexNativePlugin() }
        let done = await plugin.signOut(server + "|" + UUID().uuidString, token: nil)
        XCTAssertEqual(done.left, 1)
    }

    /// What could not be told is never "nothing waits": the place would go without a question.
    func testWhatWaitsIsNotTold() {
        func all(_ count: Int) -> FolderFiller.Seen { FolderFiller.Seen(count: count) }
        func part(_ count: Int) -> FolderFiller.Seen { FolderFiller.Seen(count: count, isComplete: false) }
        XCTAssertEqual(FolderDomains.waiting(listed: 3, seen: all(0)), 0, "iOS still names what the server has: no warning")
        XCTAssertEqual(FolderDomains.waiting(listed: nil, seen: all(0)), 0)
        XCTAssertEqual(FolderDomains.waiting(listed: 0, seen: all(1)), 1)
        XCTAssertEqual(FolderDomains.waiting(listed: nil, seen: all(1)), 1)
        XCTAssertEqual(FolderDomains.waiting(listed: 3, seen: part(0)), 3, "half a look: the list counts")
        XCTAssertEqual(FolderDomains.waiting(listed: 1, seen: part(2)), 2)
        XCTAssertNil(FolderDomains.waiting(listed: 0, seen: part(0)), "not told is not none")
        XCTAssertNil(FolderDomains.waiting(listed: nil, seen: part(0)))
        XCTAssertFalse(FolderDomains.isOnlyHere(listed: true, file: nil), "it is to come from the server")
        XCTAssertFalse(FolderDomains.isOnlyHere(listed: nil, file: true))
        XCTAssertTrue(FolderDomains.isOnlyHere(listed: false, file: nil))
        XCTAssertTrue(FolderDomains.isOnlyHere(listed: nil, file: false))
        XCTAssertTrue(FolderDomains.isOnlyHere(listed: nil, file: nil), "not told is not sent")
        XCTAssertEqual(FolderDomains.together([]), 0)
        XCTAssertEqual(FolderDomains.together([0, 0]), 0)
        XCTAssertEqual(FolderDomains.together([nil, 2]), 2)
        XCTAssertNil(FolderDomains.together([0, nil]))
    }

    /// A file written a moment ago still counts as sent: "none" is asked again before it is believed.
    func testNoneIsAskedAgainWhileSomethingIsFresh() async {
        func answer(_ looks: [FolderFiller.Seen], within seconds: TimeInterval = 5) async -> (FolderFiller.Seen, Int) {
            var asked = 0
            let said = await FolderFiller.settled(within: seconds, every: 0.01) {
                asked += 1
                return looks[min(asked, looks.count) - 1]
            }
            return (said, asked)
        }
        let quiet = FolderFiller.Seen(), fresh = FolderFiller.Seen(isFresh: true)
        var got = await answer([quiet])
        XCTAssertEqual(got.0, quiet)
        XCTAssertEqual(got.1, 1, "nothing changed: no wait")
        got = await answer([fresh, fresh, FolderFiller.Seen(count: 2, isFresh: true)])
        XCTAssertEqual(got.0.count, 2)
        got = await answer([fresh, fresh, quiet])
        XCTAssertEqual(got.0, quiet)
        XCTAssertEqual(got.1, 3)
        got = await answer([fresh], within: 0.1)
        XCTAssertFalse(got.0.isComplete, "it ends, and the time was not enough")
        got = await answer([fresh, quiet], within: 0)
        XCTAssertEqual(got.1, 2, "also a slow first look is followed by another")
        got = await answer([fresh, FolderFiller.Seen(isComplete: false)])
        XCTAssertFalse(got.0.isComplete)
    }

    /// A folder that cannot be read, or a file that says nothing, and the look is not complete.
    func testALookThatMissesSomethingIsNotComplete() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let gone = await FolderFiller.look(folder)
        XCTAssertFalse(gone.isComplete)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let empty = await FolderFiller.look(folder)
        XCTAssertTrue(empty.isComplete)
        try Data("x".utf8).write(to: folder.appendingPathComponent("in no place of ours.txt"))
        let silent = await FolderFiller.look(folder)
        XCTAssertFalse(silent.isComplete && silent.count == 0, "a file that says nothing is not none")
        let late = Task { () -> FolderFiller.Seen in
            while !Task.isCancelled { await Task.yield() }
            return await FolderFiller.look(folder)
        }
        late.cancel()
        let cut = await late.value
        XCTAssertFalse(cut.isComplete, "the time was up")
    }

    /// iOS takes back the file it hands over: a picked photo is copied to a place of its own, under the name iOS gives it.
    func testAPickedPhotoIsCopied() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let words = Data("not really a picture".utf8), file = folder.appendingPathComponent("Beach.jpg")
        try words.write(to: file)
        let item = try XCTUnwrap(NSItemProvider(contentsOf: file))
        let first = await UploadPicker.copy(item), second = await UploadPicker.copy(item)
        let one = try XCTUnwrap(first), two = try XCTUnwrap(second)
        XCTAssertNotEqual(one, two)
        XCTAssertEqual(try Data(contentsOf: one), words)
        // iOS writes the ending its own way: "jpeg" for a "jpg".
        XCTAssertEqual(UTType(filenameExtension: one.pathExtension), .jpeg)
        UploadPicker.clear(one)
        UploadPicker.clear(two)
        XCTAssertFalse(FileManager.default.fileExists(atPath: one.deletingLastPathComponent().path))
        UploadPicker.clear(file)
        XCTAssertTrue(FileManager.default.fileExists(atPath: file.path), "only a place of its own goes")
        let nothing = await UploadPicker.copy(NSItemProvider())
        XCTAssertNil(nothing)
    }

    /// A copy keeps its old date, and is new here all the same.
    func testACopyWithAnOldDateIsFresh() throws {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: file) }
        try Data("x".utf8).write(to: file)
        try FileManager.default.setAttributes([.modificationDate: Date(timeIntervalSince1970: 1_000_000)], ofItemAtPath: file.path)
        XCTAssertTrue(FolderFiller.isFresh(file))
        XCTAssertFalse(FolderFiller.isFresh(file, now: Date().addingTimeInterval(60)))
        XCTAssertFalse(FolderFiller.isFresh(file.appendingPathExtension("none")))
    }

    /// iOS that drops it every time is not asked for ever.
    func testAPlaceLostAgainAndAgainIsLeft() async throws {
        let (folder, domain) = try await self.folder()
        for _ in 0..<3 {
            try await lose(domain)
            let back = try await within(60) { await FolderDomains.mend(); return try await listed(domain) != nil }
            XCTAssertTrue(back)
        }
        try await lose(domain)
        await FolderDomains.mend()
        let left = try await listed(domain)
        XCTAssertNil(left)
        _ = try await FolderDomains.remove(folder, accountToken: nil)
    }
}

/// The app updated over a place that is turned on (ScreenTests test8), in two parts:
/// scripts/ios/build.sh runs each in a process of its own, and each installs the app again.
final class UpdateTests: XCTestCase {
    private static let words = Data("written before the update".utf8)
    private static let name = "unsent.txt"
    private let env = ProcessInfo.processInfo.environment

    private func place() throws -> (folder: KeptFolder, domain: NSFileProviderDomain) {
        let folder = try XCTUnwrap(KeptFolders.shelf().read().folders.first { $0.path.hasSuffix("Photos") }, "test8 of the screen tests keeps it")
        return (folder, FolderDomains.domain(folder, among: []))
    }

    /// An app started moments after it was installed again may not find its own place for as long as it runs:
    /// iOS says so to that one process, while the place and its extension go on. Such a process ends here, and
    /// build.sh starts the test in a new one, without installing the app again.
    /// ⚠ Only this is tried again: what failed after it once is not.
    private func ready(_ folder: KeptFolder, _ test: String = #function) async throws {
        let begun = FileManager.default.temporaryDirectory.appendingPathComponent("begun-" + test.filter(\.isLetter))
        guard !FileManager.default.fileExists(atPath: begun.path) else { throw XCTestError(.failureWhileWaiting, userInfo: [NSLocalizedDescriptionKey: "it failed in the try before"]) }
        _ = try await root(folder, within: 20)
        try Data().write(to: begun)
    }

    /// The server is out of reach, as without a connection, or back.
    private func server(away: Bool) async throws {
        let url = try XCTUnwrap(URL(string: XCTUnwrap(env["FILEX_QR"]) + "/stand-in/" + (away ? "away" : "here")))
        _ = try await URLSession(configuration: .ephemeral).data(from: url)
    }

    /// After the app was installed again iOS may take more than a minute to know its new extension. Until then
    /// it drops the call (4097) or the whole connection (4099), or knows no such place (-2001): asked again.
    private func root(_ folder: KeptFolder, within seconds: TimeInterval = 180) async throws -> URL {
        let end = Date().addingTimeInterval(seconds)
        while true {
            let manager = try XCTUnwrap(FolderDomains.manager(folder))
            do { return try await manager.getUserVisibleURL(for: .rootContainer) } catch let error as NSError {
                let isNotReady = error.domain == NSCocoaErrorDomain && [NSXPCConnectionInterrupted, NSXPCConnectionInvalid].contains(error.code)
                    || error.domain == NSFileProviderErrorDomain && error.code == -2001
                guard isNotReady, Date() < end else { throw error }
                print("iOS does not know the extension yet (\(error.code)), asking again")
                try await Task.sleep(for: .seconds(1))
            }
        }
    }

    private func inPlace<T>(_ folder: KeptFolder, _ work: (URL) throws -> T) async throws -> T {
        let root = try await self.root(folder)
        let scoped = root.startAccessingSecurityScopedResource()
        defer { if scoped { root.stopAccessingSecurityScopedResource() } }
        return try work(root)
    }

    private func read(_ name: String, _ folder: KeptFolder) async throws -> Data {
        try await inPlace(folder) { root in
            var failure: NSError?
            var found: Result<Data, Error> = .failure(CocoaError(.fileNoSuchFile))
            NSFileCoordinator().coordinate(readingItemAt: root.appendingPathComponent(name), error: &failure) { url in found = Result { try Data(contentsOf: url) } }
            if let failure { throw failure }
            return try found.get()
        }
    }

    func testBefore() async throws {
        let (folder, domain) = try place()
        try await ready(folder)
        let now = try await listed(domain)
        XCTAssertEqual(now?.userEnabled, true, "turned on")
        let photo = try await read("photo.txt", folder)
        XCTAssertEqual(photo, Data("not a photo\n".utf8))
        let none = try await within(60) { await FolderDomains.pending(folder) == 0 }
        XCTAssertTrue(none, "nothing waits yet")
        try await openDeep(folder)
        // A file that came to the server is nothing that waits here, also while iOS still has to take note of it.
        for _ in 0..<15 {
            let waits = await FolderDomains.pending(folder)
            XCTAssertEqual(waits, 0, "nothing was changed on this phone")
            try await Task.sleep(for: .seconds(1))
        }
        await tellPending("before a change", domain)
        try await server(away: true)
        // Beside a file that is not here: the folder itself may then count as not downloaded.
        try await write(Self.deep, folder)
        let below = await FolderDomains.pending(folder)
        XCTAssertGreaterThan(below ?? 0, 0, "a change in a folder of the folder, asked for right after it was made")
        try await tell("changed", folder)
        try await write(Self.name, folder)
        let both = try await within(60) { (await FolderDomains.pending(folder) ?? 0) > 1 }
        XCTAssertTrue(both, "the changes wait for the server")
        await tellPending("two changed", domain)
        try await measure(folder)
    }

    /// How long iOS calls a new file sent without a connection, for the log: `FolderFiller.freshFor` has to cover it.
    private func measure(_ folder: KeptFolder) async throws {
        for turn in 1...3 {
            let root = try await self.root(folder)
            let scoped = root.startAccessingSecurityScopedResource()
            defer { if scoped { root.stopAccessingSecurityScopedResource() } }
            let before = await FolderFiller.look(root).count
            try await write("measured-\(turn).txt", folder)
            let start = Date()
            let seen = try await within(60) { await FolderFiller.look(root).count > before }
            let lag = Date().timeIntervalSince(start)
            print("UNSENT \(turn): seen=\(seen) after \(lag) s, of \(before) before")
            XCTAssertTrue(seen)
            XCTAssertLessThan(lag, FolderFiller.freshFor, "longer than a new file counts as fresh")
        }
    }

    private static let deep = "Deep/unsent.txt"

    /// A folder of the server's, listed here with none of its files fetched.
    private func openDeep(_ folder: KeptFolder) async throws {
        await FolderFiller.shared.stop(folder.pinId)
        let key = try XCTUnwrap(SharedKeychain.load(folder.keyName))
        let client = ServerClient(server: folder.server, token: String(decoding: key, as: UTF8.self))
        let deep = ServerPath.join(folder.path, "Deep"), file = FileManager.default.temporaryDirectory.appendingPathComponent("later.txt")
        try Data("later".utf8).write(to: file)
        try await client.makeFolders(deep)
        var there: [ServerFile] = []
        _ = try await client.send(file, as: "later.txt", into: deep, there: &there, trustSize: false)
        await FolderDomains.wake(folder)
        let came = try await within(60) { try await self.names("", folder).contains("Deep") }
        XCTAssertTrue(came)
        try await tell("before it is opened", folder)
        let listed = try await within(60) { try await self.names("Deep", folder).contains("later.txt") }
        XCTAssertTrue(listed)
        try await tell("opened", folder)
    }

    /// What kind of change iOS's own list names, for the log.
    private func tellPending(_ when: String, _ domain: NSFileProviderDomain) async {
        guard let manager = NSFileProviderManager(for: domain), let items = await FolderDomains.pendingItems(manager) else {
            print("PENDING \(when): no list")
            return
        }
        var kinds: [String: Int] = [:]
        for item in items {
            let file = try? await manager.getUserVisibleURL(for: item.itemIdentifier)
            let kind: String
            if item.parentItemIdentifier == .trashContainer || file == nil {
                kind = "deletion"
            } else if item.isUploaded == false {
                kind = file.flatMap(FolderFiller.isSent) == true ? "content, but its file says sent" : "content"
            } else { kind = "name or place" }
            kinds[kind, default: 0] += 1
        }
        print("PENDING \(when): \(items.count) \(kinds)")
    }

    /// What iOS says of the folder below, for the log.
    private func tell(_ when: String, _ folder: KeptFolder) async throws {
        try await inPlace(folder) { root in
            let deep = root.appendingPathComponent("Deep")
            let status = try? deep.resourceValues(forKeys: [.ubiquitousItemDownloadingStatusKey]).ubiquitousItemDownloadingStatus
            print("DEEP \(when): listed=\(FolderFiller.isListed(deep)) status=\(status?.rawValue ?? "none") file here=\(FolderFiller.isHere(deep.appendingPathComponent("later.txt")))")
        }
    }

    private func names(_ path: String, _ folder: KeptFolder) async throws -> [String] {
        try await inPlace(folder) { root in
            var failure: NSError?
            var found: [String] = []
            NSFileCoordinator().coordinate(readingItemAt: path.isEmpty ? root : root.appendingPathComponent(path), error: &failure) { url in
                found = (try? FileManager.default.contentsOfDirectory(atPath: url.path)) ?? []
            }
            return found
        }
    }

    private func write(_ name: String, _ folder: KeptFolder, _ words: Data = UpdateTests.words) async throws {
        try await inPlace(folder) { root in
            var failure: NSError?, done: Result<Void, Error> = .success(())
            NSFileCoordinator().coordinate(writingItemAt: root.appendingPathComponent(name), options: .forReplacing, error: &failure) { url in
                done = Result { try words.write(to: url) }
            }
            if let failure { throw failure }
            try done.get()
        }
    }

    func testAfter() async throws {
        let (folder, domain) = try place()
        try await ready(folder)
        // Right after an update iOS may not know the app's extension yet and names no place at all (-2001).
        let stands = try await within(180) { await FolderDomains.standing(domain) == .there }
        XCTAssertTrue(stands, "the place outlived the update")
        let now = try await listed(domain)
        XCTAssertEqual(now?.userEnabled, true, "and is still turned on")
        let photo = try await read("photo.txt", folder)
        XCTAssertEqual(photo, Data("not a photo\n".utf8), "kept here, without the server")
        // Adding a place that is there takes nothing away.
        await FolderDomains.mend()
        try await FolderDomains.add(domain)
        let same = try await read(Self.name, folder), still = try await listed(domain)
        XCTAssertEqual(same, Self.words)
        XCTAssertEqual(still?.userEnabled, true)
        let there = URL(fileURLWithPath: try XCTUnwrap(env["FILEX_FILES"])).appendingPathComponent("Photos/" + Self.name)
        XCTAssertFalse(FileManager.default.fileExists(atPath: there.path), "it had not been sent")
        try await server(away: false)
        let sent = try await within(240) { await FolderDomains.wake(folder); return (try? Data(contentsOf: there)) == Self.words }
        XCTAssertTrue(sent, "what waited arrives after the update")
        let below = there.deletingLastPathComponent().appendingPathComponent(Self.deep)
        let sentBelow = try await within(120) { await FolderDomains.wake(folder); return (try? Data(contentsOf: below)) == Self.words }
        XCTAssertTrue(sentBelow)
        await tellPending("all sent", domain)
        let none = try await within(60) { await FolderDomains.pending(folder) == 0 }
        XCTAssertTrue(none, "and nothing waits any more")
        try await changeWhatMoved(folder, there.deletingLastPathComponent())
        await tellPending("moved and sent", domain)
    }

    private func move(_ from: String, to: String, _ folder: KeptFolder) async throws {
        try await inPlace(folder) { root in
            var failure: NSError?, done: Result<Void, Error> = .success(())
            NSFileCoordinator().coordinate(writingItemAt: root.appendingPathComponent(from), options: .forMoving,
                                           writingItemAt: root.appendingPathComponent(to), options: .forReplacing, error: &failure) { old, new in
                done = Result { try FileManager.default.moveItem(at: old, to: new) }
            }
            if let failure { throw failure }
            try done.get()
        }
    }

    /// Moved to another folder and changed at once, then changed the moment the server has the move.
    private func changeWhatMoved(_ folder: KeptFolder, _ files: URL) async throws {
        func arrives(_ name: String, _ words: Data) async throws {
            let file = files.appendingPathComponent(name)
            let first = await FolderDomains.pending(folder)
            let sent = try await within(120) { await FolderDomains.wake(folder); return (try? Data(contentsOf: file)) == words }
            let here = try? await read(name, folder), left = await FolderDomains.pending(folder)
            print("MOVED \(name): sent=\(sent) here=\(here == words) not sent at first=\(String(describing: first)) now=\(String(describing: left))")
            XCTAssertTrue(sent, "the change after the move reaches the server")
            XCTAssertEqual(here, words)
        }
        let one = Data("changed with the move".utf8), two = Data("changed after the move".utf8)
        try await move(Self.deep, to: "moved.txt", folder)
        try await write("moved.txt", folder, one)
        try await arrives("moved.txt", one)
        XCTAssertFalse(FileManager.default.fileExists(atPath: files.appendingPathComponent(Self.deep).path))
        try await move("moved.txt", to: "Deep/moved.txt", folder)
        let there = files.appendingPathComponent("Deep/moved.txt").path
        let moved = try await within(120) { FileManager.default.fileExists(atPath: there) }
        XCTAssertTrue(moved)
        try await write("Deep/moved.txt", folder, two)
        try await arrives("Deep/moved.txt", two)
        XCTAssertFalse(FileManager.default.fileExists(atPath: files.appendingPathComponent("moved.txt").path))
    }
}
