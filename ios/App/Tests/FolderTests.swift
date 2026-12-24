import XCTest
@testable import App

final class FolderTests: XCTestCase {
    private func file(_ path: String, _ size: Int64 = 1, node: Int64? = nil, folder: Bool = false) -> ServerFile {
        ServerFile(path: "Files://Docs/" + path, name: (path as NSString).lastPathComponent, isFolder: folder, size: size, modified: 1000, node: node)
    }

    func testARenamedFileKeepsItsIdentifier() throws {
        var tree = FolderTree()
        XCTAssertTrue(tree.replace(with: ["a.txt": file("a.txt", node: 7), "b": file("b", folder: true)]))
        let id = try XCTUnwrap(tree.child(of: FolderTree.root, named: "a.txt")).id, before = tree.rev
        XCTAssertFalse(tree.replace(with: ["a.txt": file("a.txt", node: 7), "b": file("b", folder: true)]))
        XCTAssertEqual(tree.rev, before)
        XCTAssertTrue(tree.replace(with: ["b": file("b", folder: true), "b/c.txt": file("b/c.txt", node: 7)]))
        XCTAssertEqual(tree.path(of: id), "b/c.txt")
        let changes = try XCTUnwrap(tree.changes(since: before))
        XCTAssertEqual(changes.updated.map(\.id), [id])
        XCTAssertEqual(changes.deleted, [])
    }

    func testDeletedAndChangedFilesAreReported() throws {
        var tree = FolderTree()
        tree.replace(with: ["a": file("a"), "b": file("b"), "c": file("c")])
        let since = tree.rev, gone = try XCTUnwrap(tree.child(of: FolderTree.root, named: "a")).id
        tree.replace(with: ["b": file("b", 9), "c": file("c")])
        let changes = try XCTUnwrap(tree.changes(since: since))
        XCTAssertEqual(changes.updated.map(\.name), ["b"])
        XCTAssertEqual(changes.deleted, [gone])
        XCTAssertNil(tree.changes(since: tree.rev + 1))
        XCTAssertEqual(tree.bytes, 10)
    }

    func testTheTreeSurvivesItsFile() throws {
        var tree = FolderTree()
        tree.replace(with: ["a": file("a", node: 3)])
        let copy = try JSONDecoder().decode(FolderTree.self, from: JSONEncoder().encode(tree))
        XCTAssertEqual(copy.items, tree.items)
        XCTAssertEqual(copy.rev, tree.rev)
    }

    func testAFolderInsideAKeptOneIsCovered() {
        var book = KeptFolders()
        guard case .kept(let inner, _) = book.keep(account: "a", server: "s", path: "Files://Docs/Work") else { return XCTFail("not kept") }
        XCTAssertEqual(book.keep(account: "a", server: "s", path: "Files://Docs/Work"), .already(inner.pinId))
        XCTAssertEqual(book.keep(account: "a", server: "s", path: "Files://Docs/Work/2026"), .covered("Files://Docs/Work"))
        guard case .kept(let outer, let absorbed) = book.keep(account: "a", server: "s", path: "Files://Docs") else { return XCTFail("not kept") }
        XCTAssertEqual(absorbed.map(\.pinId), [inner.pinId])
        XCTAssertNotEqual(outer.pinId, inner.pinId)
        // The same path of another account is its own folder, and a similar name is another folder.
        guard case .kept = book.keep(account: "b", server: "s", path: "Files://Docs/Work") else { return XCTFail("not kept") }
        guard case .kept = book.keep(account: "a", server: "s", path: "Files://Docs 2") else { return XCTFail("not kept") }
    }

    func testABookFromBeforeWholeServersIsStillRead() throws {
        let home = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: home, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: home) }
        try Data(#"{"next":3,"folders":[{"pinId":2,"account":"a","server":"s","path":"Files://Docs","status":"idle"}],"wifiOnly":true,"hurried":{}}"#.utf8)
            .write(to: home.appendingPathComponent("folders.json"))
        let shelf = try KeptFolders.shelf(in: home)
        XCTAssertEqual(shelf.read().folders.map(\.pinId), [2])
        let place = try shelf.change { $0.place(account: "https://a.example|me@a.example", server: "https://a.example") }
        XCTAssertEqual(place.number, 3)
        XCTAssertEqual(place.email, "me@a.example")
        XCTAssertEqual(try shelf.change { $0.place(account: place.account, server: place.server) }, place)
        XCTAssertEqual(shelf.read().folders.map(\.pinId), [2])
        try shelf.change { $0.dropPlace(place.number) }
        XCTAssertEqual(shelf.read().places, [])
    }

    func testNothingIsWrittenOnceSignedOut() throws {
        let outs = SignOuts()
        let since = outs.count("a")
        XCTAssertEqual(try outs.keep("a", since: since) { 7 }, 7)
        outs.begin("b")
        outs.end("b")
        XCTAssertEqual(try outs.keep("a", since: since) { 8 }, 8, "another account's sign-out")
        outs.begin("a")
        let during = outs.count("a")
        XCTAssertThrowsError(try outs.keep("a", since: during) { 9 }, "while the sign-out goes on")
        outs.end("a")
        XCTAssertThrowsError(try outs.keep("a", since: during) { 9 }, "begun while it went on")
        var wrote = false
        XCTAssertThrowsError(try outs.keep("a", since: since) { wrote = true }) { XCTAssertTrue($0 is SignOuts.Gone) }
        XCTAssertFalse(wrote)
        XCTAssertNoThrow(try outs.keep("a", since: outs.count("a")) { wrote = true }, "signed in again")
        XCTAssertTrue(wrote)
    }

    func testSyncNowDoesNotWaitForWifi() {
        var book = KeptFolders()
        XCTAssertFalse(book.waitsForWifi(1))
        book.wifiOnly = true
        XCTAssertTrue(book.waitsForWifi(1))
        book.hurry(1)
        XCTAssertFalse(book.waitsForWifi(1))
        XCTAssertTrue(book.waitsForWifi(2))
        XCTAssertTrue(book.waitsForWifi(1, now: Date(timeIntervalSinceNow: 700)))
    }

    func testServerPaths() {
        XCTAssertEqual(ServerPath.join("Files://", "a"), "Files://a")
        XCTAssertEqual(ServerPath.join("Files://Docs", "a"), "Files://Docs/a")
        XCTAssertEqual(ServerPath.parent("Files://Docs/a"), "Files://Docs")
        XCTAssertEqual(ServerPath.name("Files://Docs/a"), "a")
        XCTAssertEqual(ServerPath.numbered("a.b.jpg", 2), "a.b (2).jpg")
        XCTAssertNil(ServerPath.clean("Files://Docs/../x"))
        for bad in ["", ".", "..", "a/b", "a\\b"] { XCTAssertFalse(ServerPath.validName(bad), bad) }
    }
}
