import AuthenticationServices
import Capacitor
import LocalAuthentication
import Security
import UIKit
import WebKit

@objc(FilexNativePlugin)
public final class FilexNativePlugin: CAPPlugin, CAPBridgedPlugin, ASWebAuthenticationPresentationContextProviding {
    public let identifier = "FilexNativePlugin"
    public let jsName = "FilexNative"
    public let pluginMethods: [CAPPluginMethod] = [
        "openAuth", "closeAuth", "authenticate", "openExplorer", "takeShared", "releaseShared",
        "saveToken", "loadToken", "deleteToken", "download", "openFile", "listPins", "removePin", "setBarStyle"
    ].map { CAPPluginMethod(name: $0, returnType: CAPPluginReturnPromise) }

    private let keychain = DispatchQueue(label: "sh.brf.filex.keychain", qos: .userInitiated)
    private let downloads = Downloads()
    private var browser: ASWebAuthenticationSession?
    private var attempt: UUID?
    private var anchor: UIWindow?

    public override func load() {
        for name in [SharedFiles.arrived, UIApplication.didBecomeActiveNotification] {
            NotificationCenter.default.addObserver(self, selector: #selector(checkShares), name: name, object: nil)
        }
    }

    @objc private func checkShares() { notifyListeners("shared", data: [:]) }
    @objc func takeShared(_ call: CAPPluginCall) { SharedFiles.shared.take(call) }
    @objc func releaseShared(_ call: CAPPluginCall) { SharedFiles.shared.release(call) }
    @objc func download(_ call: CAPPluginCall) { downloads.fetch(call) }
    @objc func listPins(_ call: CAPPluginCall) { downloads.list(call) }
    @objc func removePin(_ call: CAPPluginCall) { downloads.remove(call) }
    @objc func openFile(_ call: CAPPluginCall) { downloads.present(call, from: self) }
    // The status bar follows the page's colour scheme by itself here; Android needs to be told.
    @objc func setBarStyle(_ call: CAPPluginCall) { call.resolve() }

    // No remote script gets the Capacitor bridge or a long-lived account token.
    @objc func openExplorer(_ call: CAPPluginCall) {
        DispatchQueue.main.async { [weak self] in
            guard let host = self?.bridge?.viewController, host.view.window != nil,
                  host.presentedViewController == nil,
                  let raw = call.getString("serverUrl"), let entry = URL(string: raw),
                  LiveSite.allows(entry, entry), entry.query == nil, entry.fragment == nil,
                  raw.hasSuffix("/drive/") else { call.resolve(["shown": false]); return }
            let site = LiveSite(entry) { call.resolve(["shown": $0]) }
            let nav = UINavigationController(rootViewController: site)
            nav.modalPresentationStyle = .fullScreen
            nav.isModalInPresentation = true
            host.present(nav, animated: true)
        }
    }

    public func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        anchor ?? ASPresentationAnchor()
    }

    @objc func openAuth(_ call: CAPPluginCall) {
        guard let raw = call.getString("url"), let url = URL(string: raw),
              ["https", "http"].contains(url.scheme?.lowercased() ?? ""), url.host?.isEmpty == false,
              url.user == nil, url.password == nil else { call.reject("HTTP or HTTPS required"); return }
        DispatchQueue.main.async { [self] in
            guard browser == nil, let window = bridge?.viewController?.view.window else {
                call.reject("Browser unavailable"); return
            }
            let id = UUID()
            let session = ASWebAuthenticationSession(url: url, callbackURLScheme: "filex") { [weak self] callback, _ in
                DispatchQueue.main.async {
                    guard let self, self.attempt == id else { return }
                    self.resetBrowser()
                    guard let callback, callback.scheme == "filex", callback.host == "auth",
                          callback.user == nil, callback.password == nil, callback.port == nil else { return }
                    SceneDelegateProxy.shared.handle(openURL: callback)
                }
            }
            anchor = window
            attempt = id
            browser = session
            session.presentationContextProvider = self
            guard session.start() else { resetBrowser(); call.reject("Browser unavailable"); return }
            // Cancellation leaves the manual code screen usable.
            call.resolve()
        }
    }

    private func resetBrowser() { attempt = nil; browser = nil; anchor = nil }

    @objc func closeAuth(_ call: CAPPluginCall) {
        DispatchQueue.main.async { [self] in
            browser?.cancel()
            resetBrowser()
            call.resolve()
        }
    }

    @objc func authenticate(_ call: CAPPluginCall) {
        let context = LAContext()
        context.localizedFallbackTitle = ""
        let reason = call.getString("reason") ?? "Unlock filex"
        guard !reason.isEmpty, context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: nil) else {
            call.resolve(["verified": false]); return
        }
        context.evaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, localizedReason: reason) { success, _ in
            call.resolve(["verified": success])
        }
    }

    private func query(_ account: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "sh.brf.filex.token", kSecAttrAccount as String: account]
    }

    private struct Credential: Codable {
        let server: String
        let token: String
    }

    @objc func saveToken(_ call: CAPPluginCall) {
        guard let account = call.getString("account"), !account.isEmpty,
              let token = call.getString("token"), !token.isEmpty,
              let server = call.getString("serverUrl"), Downloads.valid(server),
              let bytes = try? JSONEncoder().encode(Credential(server: server, token: token)) else {
            call.reject("Invalid account"); return
        }
        let biometric = call.getBool("biometric") == true
        keychain.async { [self] in
            var attributes: [String: Any] = [kSecValueData as String: bytes]
            let protection = biometric ? kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly : kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            if biometric && !LAContext().canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: nil) {
                call.reject("Biometrics unavailable", "AUTH_FAILED"); return
            }
            guard let acl = SecAccessControlCreateWithFlags(nil, protection, biometric ? .biometryCurrentSet : [], nil) else {
                call.reject("Cannot protect token"); return
            }
            attributes[kSecAttrAccessControl as String] = acl
            let key = query(account)
            var status = SecItemAdd(key.merging(attributes) { _, value in value } as CFDictionary, nil)
            if status == errSecDuplicateItem {
                // Never delete a working credential before a replacement succeeds.
                status = SecItemUpdate(key as CFDictionary, attributes as CFDictionary)
            }
            guard status == errSecSuccess else { call.reject("Keychain unavailable (\(status))"); return }
            downloads.activate(account, server, token)
            call.resolve()
        }
    }

    @objc func loadToken(_ call: CAPPluginCall) {
        guard let account = call.getString("account"), !account.isEmpty else { call.reject("Account required"); return }
        keychain.async { [self] in
            downloads.deactivate()
            var key = query(account)
            key[kSecReturnData as String] = true
            let context = LAContext()
            context.localizedReason = "Unlock filex"
            context.localizedFallbackTitle = ""
            key[kSecUseAuthenticationContext as String] = context
            var result: CFTypeRef?
            let status = SecItemCopyMatching(key as CFDictionary, &result)
            if status == errSecItemNotFound { call.resolve(["token": NSNull()]); return }
            // The same codes as Android: `cancelled` when the person turned the
            // prompt away (nothing changed), `unavailable` when the system refused.
            if status == errSecUserCanceled { call.reject("lock not opened", "cancelled"); return }
            guard status == errSecSuccess, let bytes = result as? Data else {
                call.reject("", "unavailable"); return
            }
            if let value = try? JSONDecoder().decode(Credential.self, from: bytes) {
                downloads.activate(account, value.server, value.token)
                call.resolve(["token": value.token])
            } else if let legacy = String(data: bytes, encoding: .utf8) {
                // PoC credentials lack a native server binding. Re-pair before pinning.
                call.resolve(["token": legacy])
            } else { call.reject("Unreadable credential") }
        }
    }

    @objc func deleteToken(_ call: CAPPluginCall) {
        guard let account = call.getString("account"), !account.isEmpty else { call.reject("Account required"); return }
        keychain.async { [self] in
            let status = SecItemDelete(query(account) as CFDictionary)
            downloads.clear(account)
            guard status == errSecSuccess || status == errSecItemNotFound else {
                call.reject("Keychain unavailable (\(status))"); return
            }
            call.resolve()
        }
    }
}

// Never reuse the bridge configuration, script handlers or persistent website store.
private final class LiveSite: UIViewController, WKNavigationDelegate {
    private let entry: URL
    private let complete: (Bool) -> Void
    private var page: WKWebView!
    private var loaded = false
    private var closing = false
    private let turkish = Locale.preferredLanguages.first?.hasPrefix("tr") == true

    init(_ entry: URL, complete: @escaping (Bool) -> Void) {
        self.entry = entry
        self.complete = complete
        super.init(nibName: nil, bundle: nil)
    }
    required init?(coder: NSCoder) { fatalError() }

    /// The chosen origin only, over its own scheme: https, or http when the
    /// address says so (the same rule as live.ts). The app's own origin is never a server.
    static func allows(_ url: URL, _ entry: URL) -> Bool {
        guard let host = url.host?.lowercased(), !host.isEmpty, url.user == nil, url.password == nil,
              host == entry.host?.lowercased(), url.port == entry.port,
              let scheme = url.scheme?.lowercased(), scheme == entry.scheme?.lowercased() else { return false }
        if scheme == "https" { return host != "localhost" }
        return scheme == "http"
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.preferences.javaScriptCanOpenWindowsAutomatically = false
        page = WKWebView(frame: .zero, configuration: config)
        page.navigationDelegate = self
        view = page
        title = entry.host.map { $0 + (entry.port.map { ":\($0)" } ?? "") }
        if entry.scheme?.lowercased() == "http", let origin = title {
            title = origin + (turkish ? " · Bağlantı şifresiz" : " · Connection not encrypted")
        }
        navigationItem.leftBarButtonItem = UIBarButtonItem(barButtonSystemItem: .close, target: self, action: #selector(closeSite))
        navigationItem.rightBarButtonItem = UIBarButtonItem(barButtonSystemItem: .refresh, target: self, action: #selector(refreshSite))
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        if !started {
            started = true
            openEntry()
        }
    }
    private var started = false
    private func openEntry() {
        page.load(URLRequest(url: entry, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20))
    }
    @objc private func closeSite() { confirm { self.finish() } }
    @objc private func refreshSite() { confirm { self.openEntry() } }
    private func confirm(_ action: @escaping () -> Void) {
        let message = turkish ? "Sayfadan çıkılsın mı? Aktarımlar durabilir." : "Leave this page? Active transfers may stop."
        let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: turkish ? "İptal" : "Cancel", style: .cancel))
        alert.addAction(UIAlertAction(title: turkish ? "Devam" : "Continue", style: .destructive) { _ in action() })
        present(alert, animated: true)
    }
    private func finish() {
        guard !closing else { return }
        closing = true
        page.navigationDelegate = nil
        page.stopLoading()
        navigationController?.dismiss(animated: true) { self.complete(self.loaded) }
    }
    private func failed() {
        if !loaded { finish() }
        else { title = turkish ? "Sayfa açılamadı" : "Page unavailable" }
    }
    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard action.targetFrame != nil, let url = action.request.url, Self.allows(url, entry) else {
            decisionHandler(.cancel); return
        }
        decisionHandler(.allow)
    }
    func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse,
                 decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        guard let http = response.response as? HTTPURLResponse, let url = http.url,
              Self.allows(url, entry), (200..<400).contains(http.statusCode), response.canShowMIMEType else {
            decisionHandler(.cancel)
            if response.isForMainFrame && !loaded { failed() }
            return
        }
        decisionHandler(.allow)
    }
    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) { loaded = true }
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if (error as NSError).code != NSURLErrorCancelled { failed() }
    }
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        if (error as NSError).code != NSURLErrorCancelled { failed() }
    }
    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { failed() }
}
