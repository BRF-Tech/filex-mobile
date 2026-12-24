import Photos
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

    /// A key of the administrator's, as the app gets one by pairing.
    private func key() async throws -> String {
        let env = ProcessInfo.processInfo.environment
        let session = URLSession(configuration: .ephemeral)
        func post(_ path: String, _ body: [String: Any]) async throws -> [String: Any] {
            var request = URLRequest(url: URL(string: Self.server + path)!)
            request.httpMethod = "POST"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.setValue(Self.server, forHTTPHeaderField: "Origin")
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

    override func setUp() async throws {
        try XCTSkipIf(Self.server.isEmpty, "no filex server (scripts/ios/build.sh test starts one)")
        if Self.token.isEmpty { Self.token = try await key() }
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
