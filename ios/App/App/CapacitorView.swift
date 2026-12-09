import SwiftUI
import Capacitor
import Security

// ⚠ NOT COMPILED YET: this repository has no macOS build host (docs/PLAN.md →
// "iOS build environment"). The plugin lives in this file, which is already a
// member of the App target, so no project.pbxproj edit is needed to add it.

public struct CapacitorView: UIViewControllerRepresentable {
    public func makeUIViewController(context: Context) -> CAPBridgeViewController {
        FilexBridgeViewController()
    }

    public func updateUIViewController(_ vc: CAPBridgeViewController, context: Context) {}
}

/// Registers the app's own plugin before the page loads.
class FilexBridgeViewController: CAPBridgeViewController {
    override func capacitorDidLoad() {
        bridge?.registerPluginInstance(FilexNativePlugin())
    }
}

/// The iOS half of src/native.ts.
///
/// - The token lives in the Keychain (kSecClassGenericPassword, this device
///   only, available after the first unlock so a background backup can read
///   it). Never in the WebView's storage.
/// - Shared files: iOS delivers a share to a Share Extension, a separate
///   target with its own process (docs/PLAN.md → "iOS share extension"). Until
///   that target exists, takeShared() answers that nothing was shared.
@objc(FilexNativePlugin)
public class FilexNativePlugin: CAPPlugin, CAPBridgedPlugin {
    public let identifier = "FilexNativePlugin"
    public let jsName = "FilexNative"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "takeShared", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "releaseShared", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "saveToken", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "loadToken", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "deleteToken", returnType: CAPPluginReturnPromise),
    ]

    private let service = "sh.brf.filex.token"

    @objc func takeShared(_ call: CAPPluginCall) {
        call.resolve(["files": [], "skipped": 0])
    }

    @objc func releaseShared(_ call: CAPPluginCall) {
        call.resolve()
    }

    private func query(_ account: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
    }

    @objc func saveToken(_ call: CAPPluginCall) {
        guard let account = call.getString("account"), let token = call.getString("token") else {
            call.reject("account and token required")
            return
        }
        SecItemDelete(query(account) as CFDictionary)
        var add = query(account)
        add[kSecValueData as String] = Data(token.utf8)
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let status = SecItemAdd(add as CFDictionary, nil)
        if status == errSecSuccess {
            call.resolve()
        } else {
            call.reject("keychain unavailable (\(status))")
        }
    }

    @objc func loadToken(_ call: CAPPluginCall) {
        guard let account = call.getString("account") else {
            call.resolve(["token": NSNull()])
            return
        }
        var q = query(account)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: AnyObject?
        let status = SecItemCopyMatching(q as CFDictionary, &out)
        if status == errSecSuccess, let data = out as? Data, let token = String(data: data, encoding: .utf8) {
            call.resolve(["token": token])
        } else {
            call.resolve(["token": NSNull()])
        }
    }

    @objc func deleteToken(_ call: CAPPluginCall) {
        if let account = call.getString("account") {
            SecItemDelete(query(account) as CFDictionary)
        }
        call.resolve()
    }
}
