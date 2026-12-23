import CryptoKit
import Foundation

/// A push message as a filex server writes one (RFC 8291). The receiver is the
/// one of the RFC's own example, so both test bundles know its keys.
enum PushExample {
    static let account = "https://files.example|person@example.org"
    static let privateKey = Data(base64Encoded: "q1dXpw3UpT5VOmu/cf/v6ih07Aems3njxI+JWgLcM94=")!
    static let auth = Data(base64Encoded: "BTBZMqHH6r4Tts7J/aSIgg==")!

    static func encrypt(_ json: Data, for receiver: Data, auth: Data) throws -> Data {
        let sender = P256.KeyAgreement.PrivateKey()
        let salt = SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) }
        let shared = try sender.sharedSecretFromKeyAgreement(with: P256.KeyAgreement.PublicKey(x963Representation: receiver))
        let mine = sender.publicKey.x963Representation
        let ikm = shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: auth,
                                                 sharedInfo: Data("WebPush: info\0".utf8) + receiver + mine, outputByteCount: 32)
        func derive(_ info: String, _ count: Int) -> Data {
            HKDF<SHA256>.deriveKey(inputKeyMaterial: ikm, salt: salt, info: Data(info.utf8), outputByteCount: count).withUnsafeBytes { Data($0) }
        }
        let box = try AES.GCM.seal(json + [2, 0, 0], using: SymmetricKey(data: derive("Content-Encoding: aes128gcm\0", 16)),
                                   nonce: .init(data: derive("Content-Encoding: nonce\0", 12)))
        let header = salt + Data([0, 0, 16, 0, 65])
        return header + mine + box.ciphertext + box.tag
    }

    /// What the relay hands to Apple (docs/PLAN.md §4).
    static func apns(_ p: Data) throws -> Data {
        let text = p.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        return try JSONSerialization.data(withJSONObject: [
            "aps": ["alert": ["title": "filex"], "mutable-content": 1, "sound": "default"], "p": text,
        ])
    }

    static func payload(title: String, body: String) throws -> Data {
        let json = try JSONSerialization.data(withJSONObject: ["v": 1, "id": 42, "title": title, "body": body, "tag": "file:7"])
        let receiver = try P256.KeyAgreement.PrivateKey(rawRepresentation: privateKey).publicKey.x963Representation
        return try apns(encrypt(json, for: receiver, auth: auth))
    }
}
