import CryptoKit
import Foundation

/// The key pair of one account's notification subscription. The private half
/// stays in this phone's Keychain (the group's, for the Notification Service
/// extension); the public half goes to the person's own server only.
struct PushKeys: Codable {
    var account: String
    var privateKey: Data
    var auth: Data
    /// The subscription's number on the server.
    var subscription: Int64?
    /// The APNs token the server was given.
    var device: String?

    static func new(account: String) -> PushKeys {
        PushKeys(account: account, privateKey: P256.KeyAgreement.PrivateKey().rawRepresentation,
                 auth: SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) })
    }

    var publicKey: Data {
        (try? P256.KeyAgreement.PrivateKey(rawRepresentation: privateKey).publicKey.x963Representation) ?? Data()
    }

    static func name(_ account: String) -> String {
        "push." + SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    static func load(_ account: String) -> PushKeys? {
        SharedKeychain.load(name(account)).flatMap { try? JSONDecoder().decode(PushKeys.self, from: $0) }
    }

    func save() throws { try SharedKeychain.save(JSONEncoder().encode(self), as: Self.name(account)) }
    func delete() { SharedKeychain.delete(Self.name(account)) }
}

/// The accounts with a subscription (names only; the keys are in the Keychain).
struct PushAccounts: Codable {
    var accounts: [String] = []
    static func shelf() throws -> Shelf<PushAccounts> { try Shelf("push", empty: PushAccounts()) }
}

/// A notification as the server writes it (filex backend/internal/notify/push.go).
struct PushMessage: Decodable, Equatable {
    var id: Int64?
    var title: String
    var body: String
    var tag: String?
    var open: Bool?
    var renotify: Bool?
}

/// Web Push message encryption, the receiving end: RFC 8291 over the
/// "aes128gcm" content coding of RFC 8188 (one record).
enum WebPush {
    enum Failure: Error { case malformed, notForThisKey }

    static func decode(base64url text: String) -> Data? {
        var text = text.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while text.hasSuffix("=") { text.removeLast() }
        text += String(repeating: "=", count: (4 - text.count % 4) % 4)
        return Data(base64Encoded: text)
    }

    static func encode(base64url data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    static func decrypt(_ message: Data, privateKey: Data, auth: Data) throws -> Data {
        let bytes = [UInt8](message)
        // salt(16) | record size(4) | key id length(1) | key id: the sender's public key
        guard bytes.count > 21, auth.count == 16 else { throw Failure.malformed }
        let salt = Data(bytes[0..<16])
        let record = bytes[16..<20].reduce(0) { $0 << 8 | Int($1) }
        let idLength = Int(bytes[20])
        let start = 21 + idLength
        // The tag (16) and the delimiter (1) at least; one record only.
        guard idLength == 65, bytes.count >= start + 17, bytes.count - start <= record else { throw Failure.malformed }
        let mine = try P256.KeyAgreement.PrivateKey(rawRepresentation: privateKey)
        let sender = try P256.KeyAgreement.PublicKey(x963Representation: Data(bytes[21..<start]))
        let shared = try mine.sharedSecretFromKeyAgreement(with: sender)
        let info = Data("WebPush: info\0".utf8) + mine.publicKey.x963Representation + sender.x963Representation
        let ikm = shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: auth, sharedInfo: info, outputByteCount: 32)
        let key = HKDF<SHA256>.deriveKey(inputKeyMaterial: ikm, salt: salt, info: Data("Content-Encoding: aes128gcm\0".utf8), outputByteCount: 16)
        let nonce = HKDF<SHA256>.deriveKey(inputKeyMaterial: ikm, salt: salt, info: Data("Content-Encoding: nonce\0".utf8), outputByteCount: 12)
        let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: nonce.withUnsafeBytes { Data($0) }),
                                        ciphertext: Data(bytes[start..<(bytes.count - 16)]), tag: Data(bytes[(bytes.count - 16)...]))
        guard let plain = try? AES.GCM.open(box, using: key) else { throw Failure.notForThisKey }
        // The last record ends with 0x02 and then zeros.
        guard let end = plain.lastIndex(where: { $0 != 0 }), plain[end] == 2 else { throw Failure.malformed }
        return Data(plain[plain.startIndex..<end])
    }

    /// The first of `keys` the message was written for.
    static func open(_ payload: String, with keys: [PushKeys]) -> (account: String, message: PushMessage)? {
        guard let data = decode(base64url: payload) else { return nil }
        for key in keys {
            guard let plain = try? decrypt(data, privateKey: key.privateKey, auth: key.auth),
                  let message = try? JSONDecoder().decode(PushMessage.self, from: plain) else { continue }
            return (key.account, message)
        }
        return nil
    }
}
