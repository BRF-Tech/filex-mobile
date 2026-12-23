import UserNotifications
import XCTest
@testable import App

final class PushMessageTests: XCTestCase {
    // RFC 8291, section 5.
    private let message = "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml"
        + "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT"
        + "pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"
    private let privateKey = "q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94"
    private let publicKey = "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
    private let auth = "BTBZMqHH6r4Tts7J_aSIgg"

    private func bytes(_ text: String) throws -> Data { try XCTUnwrap(WebPush.decode(base64url: text)) }

    func testDecryptsTheExampleOfRFC8291() throws {
        let plain = try WebPush.decrypt(bytes(message), privateKey: bytes(privateKey), auth: bytes(auth))
        XCTAssertEqual(String(decoding: plain, as: UTF8.self), "When I grow up, I want to be a watermelon")
    }

    func testTheKeyGivenToTheServerIsTheOneOfTheExample() throws {
        let keys = PushKeys(account: "a", privateKey: try bytes(privateKey), auth: try bytes(auth))
        XCTAssertEqual(WebPush.encode(base64url: keys.publicKey), publicKey)
    }

    func testRefusesAChangedMessageAndAnotherKey() throws {
        var changed = try bytes(message)
        changed[changed.count - 1] ^= 1
        XCTAssertThrowsError(try WebPush.decrypt(changed, privateKey: bytes(privateKey), auth: bytes(auth)))
        XCTAssertThrowsError(try WebPush.decrypt(bytes(message), privateKey: PushKeys.new(account: "b").privateKey, auth: bytes(auth)))
        for length in 0..<110 {
            XCTAssertThrowsError(try WebPush.decrypt(bytes(message).prefix(length), privateKey: bytes(privateKey), auth: bytes(auth)))
        }
    }

    /// Written the way a server writes it, for the second of two accounts.
    func testFindsTheAccountAMessageIsFor() throws {
        let mine = PushKeys.new(account: "https://files.example|me@example.org")
        let json = Data(#"{"v":1,"id":42,"title":"Ayşe shared a file","body":"Plan.docx","tag":"file:7"}"#.utf8)
        let body = try PushExample.encrypt(json, for: mine.publicKey, auth: mine.auth)
        let opened = try XCTUnwrap(WebPush.open(WebPush.encode(base64url: body), with: [.new(account: "other"), mine]))
        XCTAssertEqual(opened.account, mine.account)
        XCTAssertEqual(opened.message, PushMessage(id: 42, title: "Ayşe shared a file", body: "Plan.docx", tag: "file:7"))
        XCTAssertNil(WebPush.open(WebPush.encode(base64url: body), with: [.new(account: "other")]))
        XCTAssertNil(WebPush.open("not base64 !", with: [mine]))
    }

    /// What the extension does, with the keys where the app keeps them.
    func testTheExtensionOpensAMessageOrLeavesItsLine() throws {
        let keys = PushKeys(account: "https://files.example|extension", privateKey: PushKeys.new(account: "x").privateKey, auth: Data(repeating: 3, count: 16))
        let shelf = try PushAccounts.shelf(), before = shelf.read().accounts
        try keys.save()
        try shelf.change { $0.accounts = [keys.account] }
        defer { keys.delete(); try? shelf.change { $0.accounts = before } }

        func shown(_ body: Data) -> UNNotificationContent {
            let sent = UNMutableNotificationContent()
            sent.title = "filex"
            sent.userInfo = ["p": WebPush.encode(base64url: body)]
            return PushNotice.opened(sent)
        }
        let json = Data(#"{"v":1,"id":42,"title":"Ayşe shared a file","body":"Plan.docx","tag":"file:7"}"#.utf8)
        let opened = try shown(PushExample.encrypt(json, for: keys.publicKey, auth: keys.auth))
        XCTAssertEqual([opened.title, opened.body, opened.threadIdentifier], ["Ayşe shared a file", "Plan.docx", "file:7"])
        XCTAssertEqual(opened.userInfo["account"] as? String, keys.account)
        XCTAssertEqual(opened.userInfo["id"] as? Int, 42)

        let foreign = try shown(PushExample.encrypt(json, for: PushKeys.new(account: "y").publicKey, auth: keys.auth))
        XCTAssertEqual([foreign.title, foreign.body], ["filex", ""])
    }
}
