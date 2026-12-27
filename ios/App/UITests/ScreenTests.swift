import XCTest

// notify.h, which Swift does not see.
@_silgen_name("notify_register_check") private func notify_register_check(_ name: UnsafePointer<CChar>, _ token: UnsafeMutablePointer<Int32>) -> UInt32
@_silgen_name("notify_set_state") private func notify_set_state(_ token: Int32, _ state: UInt64) -> UInt32
@_silgen_name("notify_post") private func notify_post(_ name: UnsafePointer<CChar>) -> UInt32
@_silgen_name("notify_cancel") private func notify_cancel(_ token: Int32) -> UInt32

/// The app on a simulator against a filex server of its own (scripts/ios/build.sh):
/// one story, in the order of the names. A failed step leaves its screen and
/// its element tree in the artifact.
final class ScreenTests: XCTestCase {
    private let app = XCUIApplication()
    private let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
    private let env = ProcessInfo.processInfo.environment
    private var server: String { env["FILEX_SERVER"] ?? "" }
    private var email: String { env["FILEX_EMAIL"] ?? "" }
    private var password: String { env["FILEX_PASSWORD"] ?? "" }
    /// The server's storage on this Mac: what arrived there is read directly.
    private var storage: URL { URL(fileURLWithPath: env["FILEX_FILES"] ?? "/nonexistent") }

    override func setUpWithError() throws {
        continueAfterFailure = false
        try XCTSkipIf(server.isEmpty, "no filex server (scripts/ios/build.sh test starts one)")
    }

    override func record(_ issue: XCTIssue) {
        look("failed-" + name.filter { $0.isLetter || $0.isNumber })
        for (label, tree) in [("app", app), ("springboard", springboard)] where tree.state != .notRunning { note("tree-" + label, tree) }
        super.record(issue)
    }

    // --- hands ----------------------------------------------------------

    private func look(_ name: String) {
        let shot = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    private func note(_ name: String, _ tree: XCUIApplication) {
        let text = XCTAttachment(string: tree.debugDescription)
        text.name = name.hasPrefix("tree-") ? name : "tree-" + name
        text.lifetime = .keepAlways
        add(text)
    }

    private func find(_ text: String, in place: XCUIApplication? = nil, _ type: XCUIElement.ElementType = .any) -> XCUIElement {
        (place ?? app).descendants(matching: type).matching(NSPredicate(format: "label == %@", text)).firstMatch
    }
    private func starting(_ text: String, _ type: XCUIElement.ElementType = .any) -> XCUIElement {
        app.descendants(matching: type).matching(NSPredicate(format: "label BEGINSWITH %@", text)).firstMatch
    }

    @discardableResult
    private func wait(_ element: XCUIElement, _ seconds: Double = 60, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        XCTAssertTrue(element.waitForExistence(timeout: seconds), "not on the screen: \(element)", file: file, line: line)
        return element
    }
    private func press(_ element: XCUIElement, _ seconds: Double = 60, file: StaticString = #filePath, line: UInt = #line) {
        wait(element, seconds, file: file, line: line)
        if element.isHittable { element.tap() } else { element.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap() }
    }
    private func until(_ what: String, _ seconds: Double = 60, file: StaticString = #filePath, line: UInt = #line, _ done: () -> Bool) {
        let end = Date(timeIntervalSinceNow: seconds)
        while !done() {
            if Date() > end { XCTFail("waited for \(what)", file: file, line: line); return }
            RunLoop.current.run(until: Date(timeIntervalSinceNow: 0.5))
        }
    }

    private func tap(at frame: CGRect) {
        guard !frame.isEmpty else { return }
        springboard.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: frame.midX, dy: frame.midY)).tap()
    }

    private func start() {
        app.launchArguments = ["-AppleLanguages", "(en)"]
        app.launch()
        wait(app.webViews.firstMatch, 60)
    }

    /// An account's files, signed in first where a test before this one did not get there.
    private func openAccount() {
        start()
        let skip = find("Skip tour", .button), file = find("readme.txt"), connect = find("Add the account to this phone", .button)
        let locked = find("Unlock", .button)
        until("the first screen", 90) { showFace(); return skip.exists || file.exists || connect.exists || locked.exists || find("Cancel", .button).exists }
        if locked.exists { locked.tap() } else if !skip.exists, !file.exists {
            look("connect")
            let leave = find("Cancel", .button)
            if leave.exists { leave.tap() }
            signIn()
        }
        openFiles()
    }

    private func openFiles() {
        // The explorer's first tour hides what is behind it.
        let skip = find("Skip tour", .button), file = find("readme.txt")
        until("the files", 90) { showFace(); return skip.exists || file.exists }
        if skip.exists { skip.tap() }
        if skip.waitForExistence(timeout: 4) { skip.tap() }
        // WebKit sometimes leaves the rows out of its element tree once the tour
        // has gone, though they are drawn: a fresh page has them.
        if !file.waitForExistence(timeout: 15) { app.terminate(); start(); if skip.waitForExistence(timeout: 10) { skip.tap() } }
        wait(file)
    }

    private func menu(_ item: String) {
        press(find("Menu"))
        press(find(item))
    }

    private func hideKeyboard() {
        let done = app.toolbars.buttons["Done"]
        if done.waitForExistence(timeout: 2) { done.tap() }
    }

    private func signIn(lock: Bool = false) {
        let address = wait(app.webViews.textFields.firstMatch, 60)
        // A second try of a test finds the address still there.
        if address.value as? String != server {
            address.tap()
            address.typeText(server)
            hideKeyboard()
        }
        if lock { press(starting("Lock this account")) }
        press(find("Add the account to this phone", .button))
        press(springboard.buttons["Continue"], 90)
        let page = XCUIApplication(bundleIdentifier: "com.apple.SafariViewService")
        let sheet = page.webViews.firstMatch.waitForExistence(timeout: 15) ? page : app
        let secret = sheet.secureTextFields.firstMatch, opening = find("Signing in…")
        until("the sign-in page", 90) { secret.exists || opening.exists || find("Menu").exists }
        // The browser remembers the person: no form then.
        guard secret.exists else { return }
        // Not the app's own page behind the sheet, which has a text field too.
        let name = wait(sheet.webViews.textFields.matching(NSPredicate(format: "label CONTAINS[c] 'mail'")).firstMatch)
        until("the sign-in page to be drawn") { name.isHittable && secret.isHittable }
        look("sign-in-page")
        // A busy Mac drops keys, and even the keyboard, the first time; the
        // value follows a little after the keys.
        name.tap()
        name.typeText(email)
        let whole = NSPredicate(format: "value == %@", email)
        for _ in 0..<3 where XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: whole, object: name)], timeout: 8) != .completed {
            name.coordinate(withNormalizedOffset: CGVector(dx: 0.97, dy: 0.5)).tap()
            name.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 60) + email)
        }
        XCTAssertEqual(name.value as? String, email)
        // The keyboard covers the password: its own button goes there.
        let next = sheet.toolbars.buttons["Next"]
        if next.waitForExistence(timeout: 10) { next.tap() } else { secret.tap() }
        until("the password field to take the keys", 10) { secret.value(forKey: "hasKeyboardFocus") as? Bool == true }
        // Only its length shows; sent before it is whole, the page would sit there without an answer.
        secret.typeText(password)
        for _ in 0..<3 where !holds(secret, password.count) {
            secret.coordinate(withNormalizedOffset: CGVector(dx: 0.9, dy: 0.5)).tap()
            secret.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 60) + password)
        }
        XCTAssertTrue(holds(secret, password.count), "the whole password is in its field")
        secret.typeText("\n")
        // The app is looked at first: once signed in, the browser's own process goes, and asking
        // it for a button then takes XCTest past its time limit.
        let keep = sheet.buttons["Not Now"], skip = app.webViews.buttons["Skip tour"], signedIn = app.webViews.buttons["Menu"]
        let end = Date(timeIntervalSinceNow: 30)
        while Date() < end, !skip.exists, !signedIn.exists, !opening.exists {
            // By its place: XCTest may close this question on its own just before the tap.
            if keep.exists { tap(at: keep.frame); break }
            RunLoop.current.run(until: Date(timeIntervalSinceNow: 0.5))
        }
    }

    private func holds(_ field: XCUIElement, _ count: Int) -> Bool {
        let whole = NSPredicate { field, _ in ((field as? XCUIElement)?.value as? String)?.count == count }
        return XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: whole, object: field)], timeout: 8) == .completed
    }

    // --- the story ------------------------------------------------------

    /// Asked at once here, for the tests after this one (AppDelegate).
    func test0AnswersTheSystem() {
        app.launchArguments = ["-AppleLanguages", "(en)", "-FilexAskSystem"]
        app.launch()
        for button in ["Allow Full Access", "Allow"] where springboard.buttons[button].waitForExistence(timeout: 60) { springboard.buttons[button].tap() }
        // A new simulator starts its browser for the first time: not during the sign-in.
        let browser = XCUIApplication(bundleIdentifier: "com.apple.mobilesafari")
        browser.launch()
        RunLoop.current.run(until: Date(timeIntervalSinceNow: 15))
        browser.terminate()
    }

    func test1SignsInAndLists() {
        openAccount()
        for name in ["Docs", "Photos", "readme.txt"] { XCTAssertTrue(find(name).exists, name) }
        look("files")
    }

    /// Kept folders: chosen in the app, opened and changed in the Files app.
    func test2KeepsAFolderInTheFilesApp() throws {
        let there = storage.appendingPathComponent("Docs/notes.txt")
        let before = try FileManager.default.attributesOfItem(atPath: there.path)[.modificationDate] as? Date
        openAccount()
        select("Docs")
        let keep = find("Keep on phone", .button)
        press(keep)
        // iOS adds the place turned off, and only the person can turn it on.
        let open = app.alerts.buttons["Open Files"]
        let files = XCUIApplication(bundleIdentifier: "com.apple.DocumentsApp")
        // On already: a second try of this test.
        if !open.waitForExistence(timeout: 60), !starting("Docs is already kept").exists, keep.exists { keep.tap() }
        if open.waitForExistence(timeout: 30) {
            look("turn-on")
            open.tap()
            XCTAssertTrue(files.wait(for: .runningForeground, timeout: 30))
            turnOn(in: files)
            app.activate()
        }
        menu("Offline files")
        wait(starting("Docs Last synced"), 90)
        look("offline-files")
        XCTAssertEqual(try FileManager.default.attributesOfItem(atPath: there.path)[.modificationDate] as? Date, before, "the server's file was written though nobody changed it")

        openPlace(in: files)
        let notes = files.cells.matching(NSPredicate(format: "label BEGINSWITH 'notes'")).firstMatch
        wait(notes, 60)
        look("files-app")
        // Deleted there: gone on the server. An open question, not a gate (docs/PLAN.md §3):
        // iOS once showed the place as "paused" and never passed the deletion on. The
        // result says each time what happened.
        let loose = XCTExpectedFailure.Options()
        loose.isStrict = false
        XCTExpectFailure("a deletion in the Files app may not reach the server while the place is paused", options: loose)
        notes.press(forDuration: 1.2)
        // "Delete Now", as the place has no trash of its own, at the end of a menu
        // longer than the screen. By the frames: Files never reports itself idle here.
        let delete = files.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Delete'")).firstMatch
        wait(delete, 15)
        let origin = springboard.coordinate(withNormalizedOffset: .zero)
        let from = files.buttons["Duplicate"].firstMatch.frame, to = files.buttons["Quick Look"].firstMatch.frame
        origin.withOffset(CGVector(dx: from.midX, dy: from.midY))
            .press(forDuration: 0.05, thenDragTo: origin.withOffset(CGVector(dx: to.midX, dy: to.midY)))
        RunLoop.current.run(until: Date(timeIntervalSinceNow: 2))
        look("files-menu")
        tap(at: delete.frame)
        let sure = files.alerts.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Delete'")).firstMatch
        if sure.waitForExistence(timeout: 8) { look("files-sure"); tap(at: sure.frame) }
        until("notes.txt to leave the server", 60) { !FileManager.default.fileExists(atPath: there.path) }
        look("files-app-after")
        files.terminate()
    }

    /// The whole server: a file nobody kept on the phone is opened in the Files app.
    func test2ShowsTheWholeServerInTheFilesApp() throws {
        openAccount()
        menu("Backup, sync and notifications")
        let on = app.descendants(matching: .any).matching(NSPredicate(format: "label BEGINSWITH 'Show this server in the Files app' AND elementType == %d", XCUIElement.ElementType.switch.rawValue)).firstMatch
        press(on)
        let open = app.alerts.buttons["Open Files"]
        if open.waitForExistence(timeout: 120) { look("server-turn-on"); open.tap() }
        let files = XCUIApplication(bundleIdentifier: "com.apple.DocumentsApp")
        let host = try XCTUnwrap(URL(string: server)?.host)
        openPlace(in: files, named: host)
        let yes = files.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Turn On' OR label BEGINSWITH 'Enable'")).firstMatch
        if yes.waitForExistence(timeout: 10) { yes.tap() }
        note("server-place", files)
        press(files.cells.matching(NSPredicate(format: "label BEGINSWITH 'Files'")).firstMatch, 60)
        look("server-storage")
        let readme = files.cells.matching(NSPredicate(format: "label BEGINSWITH 'readme'")).firstMatch
        wait(readme, 60)
        look("server-files")
        readme.tap()
        until("the file to be shown", 60) { !files.cells.matching(NSPredicate(format: "label BEGINSWITH 'readme'")).firstMatch.isHittable }
        // The viewer opens before the file is there: its own words are the proof.
        let words = files.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS 'filex device tests' OR value CONTAINS 'filex device tests'")).firstMatch
        let shown = words.waitForExistence(timeout: 60)
        look("server-file-open")
        note("server-file-open", files)
        XCTAssertTrue(shown, "the file's own text is not on the screen")
        files.terminate()
    }

    /// The places of the Files app; with one folder kept, its place is called "filex".
    private func openPlace(in files: XCUIApplication, named name: String? = nil) {
        // Opened afresh, it may show the last folder, and moves there late.
        files.terminate()
        files.launchArguments = ["-AppleLanguages", "(en)"]
        files.launch()
        let browse = files.tabBars.buttons["Browse"]
        let places = files.cells.matching(NSPredicate(format: "identifier BEGINSWITH 'DOC.sidebar.item.filex'"))
        let place = name.map { places.matching(NSPredicate(format: "label CONTAINS %@ OR identifier CONTAINS %@", $0, $0)).firstMatch } ?? places.firstMatch
        wait(browse, 60)
        RunLoop.current.run(until: Date(timeIntervalSinceNow: 5))
        // It also opens the file again that an earlier test left open, over everything else.
        let close = files.buttons["QLOverlayDoneButtonAccessibilityIdentifier"].firstMatch
        if close.exists { tap(at: close.frame); _ = close.waitForNonExistence(timeout: 5) }
        for _ in 0..<4 where !place.exists { browse.tap(); _ = place.waitForExistence(timeout: 5) }
        look("files-places")
        note("files-places", files)
        press(place, 5)
    }

    private func turnOn(in files: XCUIApplication, showing file: String = "notes") {
        openPlace(in: files)
        let yes = NSPredicate(format: "label IN {'Turn On', 'Enable', 'Allow', 'Continue', 'OK'} OR label BEGINSWITH 'Turn On' OR label BEGINSWITH 'Enable' OR label BEGINSWITH 'Start Sync'")
        let button = files.buttons.matching(yes).firstMatch, asked = springboard.buttons.matching(yes).firstMatch
        for _ in 0..<10 where !button.exists && !asked.exists { RunLoop.current.run(until: Date(timeIntervalSinceNow: 1)) }
        look("files-turn-on")
        note("files-turn-on", files)
        note("files-turn-on-system", springboard)
        // Sometimes iOS has turned it on by itself by now, and the folder just opens.
        if !button.exists, !asked.exists, files.cells.matching(NSPredicate(format: "label BEGINSWITH %@", file)).firstMatch.exists { return }
        press(asked.exists ? asked : button, 5)
        RunLoop.current.run(until: Date(timeIntervalSinceNow: 4))
        look("files-turned-on")
        note("files-turned-on", files)
    }

    func test3TakesAPhotoFromAnotherApp() throws {
        let before = try FileManager.default.contentsOfDirectory(atPath: storage.path)
        let photos = XCUIApplication(bundleIdentifier: "com.apple.mobileslideshow")
        photos.launchArguments = ["-AppleLanguages", "(en)"]
        photos.launch()
        let welcome = photos.buttons["Continue"]
        let photo = photos.images.matching(NSPredicate(format: "label BEGINSWITH 'Photo'")).firstMatch
        // Its "What's new" may come late, and takes no tap while it slides in.
        let share = photos.buttons["Share"].firstMatch
        until("a photo to open", 120) {
            let question = springboard.alerts.buttons["Don’t Allow"].firstMatch
            if question.exists { tap(at: question.frame) } else if welcome.exists { tap(at: welcome.frame) } else if photo.exists, !share.exists { tap(at: photo.frame) }
            return share.waitForExistence(timeout: 3) && !welcome.exists
        }
        press(share)
        look("share-sheet")
        let target = photos.descendants(matching: .any).matching(NSPredicate(format: "label == 'Upload to filex' OR label == 'filex'")).firstMatch
        press(target, 20)
        let done = photos.buttons["Done"].firstMatch
        wait(done, 30)
        look("share-extension")
        done.tap()
        photos.terminate()

        openAccount()
        look("share-bar")
        press(find("Upload here", .button))
        until("the photo on the server", 60) { ((try? FileManager.default.contentsOfDirectory(atPath: storage.path).count) ?? 0) > before.count }
        look("share-uploaded")
    }

    /// The phone's own picker: the photos, without asking for the photo library, and the Files app.
    func test3UploadsAPhotoPickedInTheApp() throws {
        let before = try FileManager.default.contentsOfDirectory(atPath: storage.path)
        openAccount()
        menu("Upload in the background")
        pickAPhoto()
        until("the picked photo on the server", 90) { ((try? FileManager.default.contentsOfDirectory(atPath: storage.path).count) ?? 0) > before.count }
        look("upload-picked")
    }

    /// In the phone's own question where the files come from, and in iOS's picker.
    private func pickAPhoto() {
        let library = wait(find("Photo Library", .button))
        XCTAssertTrue(find("Choose Files", .button).exists)
        look("upload-from")
        library.tap()
        let photo = app.images.matching(NSPredicate(format: "label BEGINSWITH 'Photo'")).firstMatch
        press(photo, 60)
        look("upload-photos")
        press(app.navigationBars.buttons["Add"].firstMatch, 20)
    }

    /// The server's own interface, in its separate session.
    func test4OpensTheServersInterface() {
        openAccount()
        menu("Switch or add account")
        press(find("Leave", .button))
        wait(find("Open server interface", .button), 30)
        look("accounts")
        let address = app.webViews.textFields.firstMatch
        address.tap()
        address.typeText(server)
        hideKeyboard()
        press(find("Open server interface", .button))
        wait(app.secureTextFields.firstMatch, 60)
        look("server-interface")
    }

    /// A push reaches the phone as the relay's plain line. `simctl push` does not
    /// start the extension that opens it: PushMessageTests runs that one itself.
    func test5ShowsANotification() throws {
        let outbox = try XCTUnwrap(env["FILEX_PUSH"])
        XCUIDevice.shared.press(.home)
        try PushExample.payload(title: "Ayşe shared a file with you", body: "Plan 2027.docx").write(to: URL(fileURLWithPath: outbox + "/1.json"), options: .atomic)
        until("the script to send it", 60) { (try? FileManager.default.contentsOfDirectory(atPath: outbox))?.isEmpty == true }
        let shown = springboard.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'NotificationShortLookView' OR label BEGINSWITH[c] 'filex, now'")).firstMatch
        if !shown.waitForExistence(timeout: 15) {
            let top = springboard.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.0))
            top.press(forDuration: 0.1, thenDragTo: springboard.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.8)))
        }
        look("notification")
        wait(shown, 20)
        XCUIDevice.shared.press(.home)
    }

    /// The simulator's Face ID stands in for the phone's lock.
    func test6LocksAnAccount() {
        notify("com.apple.BiometricKit.enrollmentChanged", state: 1)
        openAccount()
        menu("Sign out")
        press(app.buttons.matching(NSPredicate(format: "label == 'Sign out'")).element(boundBy: 0))
        wait(find("Add the account to this phone", .button), 60)
        signIn(lock: true)
        // The prompt before the account is saved.
        permitFaceID()
        openFiles()
        look("locked-account-open")

        app.terminate()
        start()
        permitFaceID(matching: false)
        let again = springboard.buttons["Cancel"].firstMatch
        wait(again, 20)
        look("face-refused")
        again.tap()
        wait(find("Unlock", .button), 30)
        XCTAssertFalse(find("readme.txt").exists)
        look("locked")
        press(find("Unlock", .button))
        permitFaceID()
        openFiles()
        look("unlocked")
    }

    /// A phone connected from a code (src/qr-connect.ts), against a stand-in for
    /// the browser's half (scripts/lib/device-qr-server.mjs). A simulator's
    /// camera shows no code; it comes as the Camera app opens it.
    /// Reading one from a picture is measured in tests/qr-connect.test.mjs.
    func test7ConnectsFromACode() throws {
        let browser = try XCTUnwrap(URL(string: env["FILEX_QR"] ?? ""), "scripts/ios/build.sh starts it")
        func ask(_ path: String) throws -> [String: Any] {
            let answer = try Data(contentsOf: browser.appendingPathComponent("stand-in/" + path))
            return try XCTUnwrap(JSONSerialization.jsonObject(with: answer) as? [String: Any])
        }
        start()
        let unlock = find("Unlock", .button), menuButton = find("Menu"), scan = find("Scan a code", .button)
        until("the first screen", 90) { showFace(); return unlock.exists || menuButton.exists || scan.exists }
        if unlock.exists { press(find("Use another account", .button)) } else if menuButton.exists {
            let skip = find("Skip tour", .button)
            if skip.waitForExistence(timeout: 10) { skip.tap() }
            menu("Switch or add account")
            press(find("Leave", .button))
        }
        press(scan)
        let camera = springboard.alerts.buttons["Allow"]
        if camera.waitForExistence(timeout: 10) { camera.tap() }
        // WebKit gives a simulator a drawn camera, with no code in its picture.
        wait(starting("On a computer, open your filex"))
        RunLoop.current.run(until: Date(timeIntervalSinceNow: 4))
        XCTAssertFalse(starting("The camera could not be opened").exists)
        look("scan")
        press(find("Cancel", .button))

        let link = try XCTUnwrap(URL(string: XCTUnwrap(ask("code")["link"] as? String)))
        XCUIDevice.shared.system.open(link)
        let open = springboard.buttons["Open"]
        if open.waitForExistence(timeout: 10) { open.tap() }
        wait(starting("A link asks this phone to connect to"))
        XCTAssertEqual(try ask("state")["state"] as? String, "waiting", "the server was asked before the person said yes")
        press(find("Continue", .button))
        wait(starting("Connect to \(try XCTUnwrap(browser.host))"))
        XCTAssertTrue(find("Device tests").exists, "the name the server gives itself")
        XCTAssertTrue(find(email).exists, "the account it is about")
        look("connect-question")
        press(find("Connect", .button))
        let number = try XCTUnwrap(ask("state")["check"] as? String)
        wait(find(number))
        look("connect-number")
        XCTAssertEqual(try ask("allow")["ok"] as? Bool, true)
        openFiles()
        XCTAssertEqual(try ask("state")["state"] as? String, "connected")
    }

    /// The file view's own Upload, with the app ended before the server took the file: it goes up at
    /// the next start. An upload of the page itself ends with the page. The server is the one
    /// test7ConnectsFromACode left open, whose stand-in can hold a file back.
    func test7UploadsFromTheFileView() throws {
        let server = try XCTUnwrap(URL(string: env["FILEX_QR"] ?? ""), "scripts/ios/build.sh starts it")
        func ask(_ path: String) throws -> Int {
            let answer = try Data(contentsOf: server.appendingPathComponent("stand-in/" + path))
            return try XCTUnwrap((JSONSerialization.jsonObject(with: answer) as? [String: Any])?["held"] as? Int)
        }
        func files() throws -> [String] { try FileManager.default.contentsOfDirectory(atPath: storage.path) }
        let host = try XCTUnwrap(server.host), port = try XCTUnwrap(server.port)
        start()
        openFiles()
        // The account test7ConnectsFromACode connected.
        wait(app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "\(host):\(port)")).firstMatch, 10)
        let before = try files()
        addTeardownBlock { _ = try? ask("release") }
        _ = try ask("hold")
        press(find("Upload", .button))
        pickAPhoto()
        until("the photo on its way", 90) { ((try? ask("hold")) ?? 0) > 0 }
        look("upload-on-its-way")
        app.terminate()
        XCTAssertTrue(app.wait(for: .notRunning, timeout: 20))
        XCTAssertEqual(try files().count, before.count, "nothing reached the server yet")
        _ = try ask("release")
        start()
        until("the photo on the server", 90) { ((try? files().count) ?? 0) > before.count }
        openFiles()
        look("upload-after-restart")
        XCTAssertEqual(try files().count, before.count + 1, "it arrived once")
    }

    /// A place that is turned on, for UpdateTests: the app is installed again over it.
    func test8TurnsOnAPlaceForTheUpdate() {
        start()
        openFiles()
        select("Photos")
        press(find("Keep on phone", .button))
        let open = app.alerts.buttons["Open Files"], files = XCUIApplication(bundleIdentifier: "com.apple.DocumentsApp")
        // On already: a second try of this test.
        if open.waitForExistence(timeout: 60) {
            open.tap()
            XCTAssertTrue(files.wait(for: .runningForeground, timeout: 30))
            turnOn(in: files, showing: "photo")
            app.activate()
        }
        menu("Offline files")
        wait(starting("Photos Last synced"), 90)
        look("before-the-update")
        files.terminate()
    }

    private func permitFaceID(matching: Bool = true) {
        let ask = springboard.alerts.buttons["Allow"]
        if ask.waitForExistence(timeout: 6) { ask.tap() }
        _ = facePrompt.waitForExistence(timeout: 10)
        RunLoop.current.run(until: Date(timeIntervalSinceNow: 2))
        showFace(matching: matching)
        RunLoop.current.run(until: Date(timeIntervalSinceNow: 2))
    }

    private var facePrompt: XCUIElement {
        springboard.descendants(matching: .any).matching(NSPredicate(format: "label IN {'Face ID', 'Face Not Recognized'}")).firstMatch
    }
    /// A face shown before the prompt looks for one counts for nothing: the
    /// waits after an unlock show it again.
    private func showFace(matching: Bool = true) {
        guard facePrompt.exists else { return }
        notify(matching ? "com.apple.BiometricKit_Sim.pearl.match" : "com.apple.BiometricKit_Sim.pearl.nomatch")
    }

    private func notify(_ name: String, state: UInt64? = nil) {
        var token: Int32 = 0
        _ = notify_register_check(name, &token)
        if let state { _ = notify_set_state(token, state) }
        _ = notify_post(name)
        _ = notify_cancel(token)
    }

    /// The row's check box where the list shows one, else a long press.
    private func select(_ name: String) {
        let row = wait(find(name))
        let boxes = app.webViews.switches.allElementsBoundByIndex + app.webViews.checkBoxes.allElementsBoundByIndex
        if let box = boxes.first(where: { abs($0.frame.midY - row.frame.midY) < 24 }) { box.tap() } else { row.press(forDuration: 1.0) }
    }
}
