import XCTest
@testable import App

final class BackupTests: XCTestCase {
    private var home: URL!

    override func setUpWithError() throws {
        home = FileManager.default.temporaryDirectory.appendingPathComponent("tests-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: home, withIntermediateDirectories: true)
    }
    override func tearDown() { try? FileManager.default.removeItem(at: home) }

    func testTheAppsWordsFollowTheChosenLanguage() {
        func say(_ words: Words, phone: String) -> String {
            words.say("keep_title", "Keeping {folder}", "{folder} indiriliyor", ["folder": "Docs"], phone: phone)
        }
        XCTAssertEqual(say(Words(), phone: "tr-TR"), "Docs indiriliyor")
        XCTAssertEqual(say(Words(), phone: "de-DE"), "Keeping Docs")
        XCTAssertEqual(say(Words(code: "tr"), phone: "en-US"), "Docs indiriliyor")
        let german = Words(code: "de", strings: ["keep_title": "{folder} wird geladen"])
        XCTAssertEqual(say(german, phone: "tr-TR"), "Docs wird geladen")
        XCTAssertEqual(german.say("later", "Later", "Sonra", phone: "tr-TR"), "Later")
        // A text without the name, or far longer than the English one, is not taken.
        XCTAssertEqual(say(Words(code: "de", strings: ["keep_title": "Alles in Ordnung"]), phone: "de-DE"), "Keeping Docs")
        let long = "{folder} " + String(repeating: "x", count: 300)
        XCTAssertEqual(say(Words(code: "de", strings: ["keep_title": long]), phone: "de-DE"), "Keeping Docs")
        let hebrew = Words(code: "he", strings: ["keep_title": "\u{5E9} {folder}"])
        XCTAssertEqual(say(hebrew, phone: "en-US"), "\u{5E9} \u{2068}Docs\u{2069}")
    }

    func testAnotherPhotoNeverTakesAUsedName() {
        func place(_ names: [(String, Int64)], hash: String? = nil, trust: Bool = true) -> FreeName.Place {
            var files = names.map { ServerFile(path: "Files://" + $0.0, name: $0.0, isFolder: false, size: $0.1) }
            for n in files.indices { files[n].sha256 = hash }
            return FreeName.place("IMG_1.JPG", size: 5, among: files, trustSize: trust) { "aa" }
        }
        XCTAssertEqual(place([]), .free("IMG_1.JPG"))
        XCTAssertEqual(place([("img_1.jpg", 5)]), .there("IMG_1.JPG"))
        XCTAssertEqual(place([("IMG_1.JPG", 5)], trust: false), .free("IMG_1 (1).JPG"))
        XCTAssertEqual(place([("IMG_1.JPG", 5)], hash: "aa", trust: false), .there("IMG_1.JPG"))
        XCTAssertEqual(place([("IMG_1.JPG", 5)], hash: "bb"), .free("IMG_1 (1).JPG"))
        XCTAssertEqual(place([("IMG_1.JPG", 6), ("IMG_1 (1).JPG", 5)]), .there("IMG_1 (1).JPG"))
        XCTAssertEqual(PhoneNames.clean("a/b\u{1}.jpg", fallback: "photo.jpg"), "a_b_.jpg")
        XCTAssertEqual(PhoneNames.clean("..", fallback: "photo.jpg"), "photo.jpg")
    }

    func testTheLedgerCountsAssetsAndKeepsAccountsApart() throws {
        let ledger = try BackupLedger(in: home)
        try ledger.set("a", asset: "1", part: "original", modified: 10, remote: "Files://Camera/1.jpg", state: .queued)
        try ledger.set("a", asset: "1", part: "original", modified: 10, remote: "Files://Camera/1.jpg", state: .done)
        try ledger.set("a", asset: "1", part: BackupLedger.whole, modified: 10, remote: "", state: .done)
        for _ in 0..<2 { try ledger.set("a", asset: "2", part: "original", modified: 10, remote: "Files://Camera/2.jpg", state: .failed) }
        XCTAssertEqual(try ledger.finished("a"), [BackupLedger.key("1", 10)])
        XCTAssertEqual(try ledger.finished("b"), [])
        let counts = try ledger.counts("a")
        XCTAssertEqual(counts.uploaded, 1)
        XCTAssertEqual(counts.failed, 1)
        XCTAssertEqual(try ledger.row("a", remote: "Files://Camera/2.jpg")?.tries, 2)
        // Another process opens the same file.
        XCTAssertEqual(try BackupLedger(in: home).parts("a", asset: "1", modified: 10).count, 2)
        try ledger.forget("a")
        XCTAssertEqual(try ledger.counts("a").uploaded, 0)
    }

    func testTheSystemsUploadGoesToThePersonsServerWithTheFoldersKey() throws {
        let entry = BackupAccount(account: "https://files.example/filex|me", server: "https://files.example/filex", folder: "Files://Camera/iPhone é")
        XCTAssertNil(UploadRequest.make(entry, name: "IMG 1+2.JPG"), "no key, no request")
        try SharedKeychain.save(Data("key".utf8), as: entry.keyName)
        defer { SharedKeychain.delete(entry.keyName) }
        let request = try XCTUnwrap(UploadRequest.make(entry, name: "IMG 1+2.JPG"))
        XCTAssertEqual(request.httpMethod, "POST")
        XCTAssertFalse(request.allowsCellularAccess)
        XCTAssertFalse(request.allowsExpensiveNetworkAccess)
        XCTAssertNotNil(request.value(forHTTPHeaderField: "Authorization") ?? request.value(forHTTPHeaderField: "X-Filex-Token"))
        let place = try XCTUnwrap(UploadRequest.place(request.url))
        XCTAssertEqual(place.server, entry.server)
        XCTAssertEqual(place.folder, entry.folder)
        XCTAssertEqual(place.name, "IMG 1+2.JPG")
    }

    func testAShelfTakesOneChangeAtATime() throws {
        let shelf = try BackupBook.shelf(in: home)
        DispatchQueue.concurrentPerform(iterations: 40) { n in
            try? shelf.change { $0.put(BackupAccount(account: "\(n)", server: "s", folder: "f")) }
        }
        XCTAssertEqual(shelf.read().accounts.count, 40)
        try shelf.change { $0.edit("3") { $0.state = "error" }; $0.drop("4") }
        XCTAssertEqual(try BackupBook.shelf(in: home).read()["3"]?.state, "error")
        XCTAssertNil(shelf.read()["4"])
    }
}
