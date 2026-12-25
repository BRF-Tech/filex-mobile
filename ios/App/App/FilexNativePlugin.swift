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
        "openAuth", "closeAuth", "phoneLanguages", "setLanguage", "localNetwork", "openAppSettings", "authenticate", "openExplorer", "takeShared", "releaseShared",
        "saveToken", "loadToken", "deleteToken", "download", "openFile", "listPins", "removePin", "setBarStyle",
        "takeLiveNotice", "biometricStatus", "deviceLabel", "shareFile", "saveFromServer",
        "pickSaveTarget", "targetWrite", "targetClose", "targetAbort",
        "keepFolder", "folderPins", "syncFolders", "releaseFolder", "resumeFolder", "settleFolder", "forgetFolders", "leftBehind", "lockAccount",
        "uploadInBackground", "pickUploads", "cancelUploads",
        "getFilesApp", "setFilesApp", "getSyncOptions", "setSyncOptions", "getBackup", "setBackup", "backupNow",
        "waitingSaves", "unsentChanges", "retrySaves", "dropSave", "exportSave", "notificationPermission", "getPush", "setPush"
    ].map { CAPPluginMethod(name: $0, returnType: CAPPluginReturnPromise) }

    private let keychain = DispatchQueue(label: "sh.brf.filex.keychain", qos: .userInitiated)
    let downloads = Downloads()
    let saves = SaveTargets()
    /// The account the page has open: its key is held only while it is.
    struct Session { let account: String; let server: String; let token: String }
    private let sessionLock = NSLock()
    private var open: Session?
    var session: Session? {
        get { sessionLock.lock(); defer { sessionLock.unlock() }; return open }
        set {
            sessionLock.lock(); open = newValue; sessionLock.unlock()
            if newValue != nil { opened() }
        }
    }
    private var browser: ASWebAuthenticationSession?
    private var attempt: UUID?
    private var anchor: UIWindow?

    public override func load() {
        for name in [SharedFiles.arrived, UIApplication.didBecomeActiveNotification] {
            NotificationCenter.default.addObserver(self, selector: #selector(checkShares), name: name, object: nil)
        }
        NotificationCenter.default.addObserver(self, selector: #selector(placeIsBack), name: FolderDomains.back, object: nil)
        Self.cleanAfterReinstall()
        watchPush()
        watchBackup()
        watchUploads()
    }

    /// The Keychain outlives a deleted app, its files do not: keys nothing on
    /// this phone points at any more go on the first start of a new install.
    private static func cleanAfterReinstall() {
        let mark = "filex.installed"
        guard !UserDefaults.standard.bool(forKey: mark) else { return }
        SharedKeychain.deleteAll()
        SecItemDelete([kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "sh.brf.filex.token"] as CFDictionary)
        UserDefaults.standard.set(true, forKey: mark)
    }

    /// The page has an account open: what waited for its key goes on.
    private func opened() {
        renewPush()
        renewServerPlace()
        renewKeptFolders()
        BackupRunner.shared.startAutomatic()
        if let session {
            UploadRunner.shared.opened(session)
            Task { await BackupRunner.shared.endLeft(session) }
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
    /// Android's list of files other apps saved: here the system holds them and sends them itself, so it is empty.
    @objc func waitingSaves(_ call: CAPPluginCall) { call.resolve(["saves": [Any]()]) }
    @objc func retrySaves(_ call: CAPPluginCall) { call.resolve() }
    @objc func dropSave(_ call: CAPPluginCall) { call.reject("no such save", "missing") }
    @objc func exportSave(_ call: CAPPluginCall) { call.reject("no such save", "missing") }

    // Only Android's shared renderer takes the page with it; here the live site's process ends alone.
    @objc func takeLiveNotice(_ call: CAPPluginCall) { call.resolve(["stopped": false]) }
    @objc func shareFile(_ call: CAPPluginCall) { downloads.present(call, from: self) }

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

    /// iOS asks for the local network by itself, at the first connection, with
    /// the reason in Info.plist: nothing for the page to ask before.
    @objc func localNetwork(_ call: CAPPluginCall) { call.resolve(["allowed": true]) }

    /// As the phone's settings list them: the web view names only the first.
    @objc func phoneLanguages(_ call: CAPPluginCall) { call.resolve(["languages": Locale.preferredLanguages]) }

    /// The language of the words said here, not on the page; `strings` are the pack's for them.
    @objc func setLanguage(_ call: CAPPluginCall) {
        let words = Words(code: call.getString("code") ?? "",
                          strings: (call.getObject("strings") ?? [:]).compactMapValues { $0 as? String })
        if words != Words.kept { try? Words.keep(words) }
        call.resolve()
    }

    @objc func openAppSettings(_ call: CAPPluginCall) {
        DispatchQueue.main.async {
            guard let url = URL(string: UIApplication.openSettingsURLString) else { return call.reject("no settings") }
            UIApplication.shared.open(url) { _ in call.resolve() }
        }
    }

    @objc func closeAuth(_ call: CAPPluginCall) {
        DispatchQueue.main.async { [self] in
            browser?.cancel()
            resetBrowser()
            call.resolve()
        }
    }

    /// Face ID, Touch ID or the phone's passcode, as Android's lock takes either.
    private func unlock(_ reason: String, _ done: @escaping (LAContext?, LAError.Code?) -> Void) {
        let context = LAContext()
        var error: NSError?
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &error) else {
            done(nil, error.map { LAError.Code(rawValue: $0.code) ?? .invalidContext }); return
        }
        context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) { success, error in
            done(success ? context : nil, success ? nil : (error as? LAError)?.code ?? .authenticationFailed)
        }
    }

    @objc func authenticate(_ call: CAPPluginCall) {
        let reason = call.getString("reason") ?? ""
        unlock(reason.isEmpty ? AppGroup.say("unlock", "Unlock filex", "filex kilidini aç") : reason) { context, _ in
            call.resolve(["verified": context != nil])
        }
    }

    @objc func biometricStatus(_ call: CAPPluginCall) {
        var error: NSError?
        let available = LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: &error)
        call.resolve(["status": available ? "available" : error?.code == LAError.passcodeNotSet.rawValue ? "none-enrolled" : "unavailable"])
    }

    @objc func deviceLabel(_ call: CAPPluginCall) {
        DispatchQueue.main.async { call.resolve(["label": "filex iOS - " + Self.deviceName]) }
    }

    /// "iPhone (iPhone17,1)": the system no longer gives an app the name the person chose.
    static var deviceName: String {
        var info = utsname()
        uname(&info)
        let model = withUnsafeBytes(of: &info.machine) { String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self) }
        let name = UIDevice.current.name
        return model.isEmpty || name.contains(model) ? name : "\(name) (\(model))"
    }

    private static func lockMark(_ account: String) -> String { "filex.locked." + account }
    /// Whether the account is behind the lock.
    static func isLocked(_ account: String) -> Bool { UserDefaults.standard.bool(forKey: lockMark(account)) }

    private func query(_ account: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "sh.brf.filex.token", kSecAttrAccount as String: account]
    }

    /// Whether the account's own key is on this phone, behind a lock or not; nobody is asked to open it.
    func isSignedIn(_ account: String) -> Bool {
        let silent = LAContext()
        silent.interactionNotAllowed = true
        var key = query(account)
        key[kSecUseAuthenticationContext as String] = silent
        return SecItemCopyMatching(key as CFDictionary, nil) != errSecItemNotFound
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
        let store: (LAContext?) -> Void = { [self] context in
            var attributes: [String: Any] = [kSecValueData as String: bytes]
            let protection = biometric ? kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly : kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            guard let acl = SecAccessControlCreateWithFlags(nil, protection, biometric ? .userPresence : [], nil) else {
                call.reject("Cannot protect token"); return
            }
            attributes[kSecAttrAccessControl as String] = acl
            var key = query(account)
            if let context { key[kSecUseAuthenticationContext as String] = context }
            var status = SecItemAdd(key.merging(attributes) { _, value in value } as CFDictionary, nil)
            if status == errSecDuplicateItem {
                // Never delete a working credential before a replacement succeeds.
                status = SecItemUpdate(key as CFDictionary, attributes as CFDictionary)
            }
            guard status == errSecSuccess else { call.reject("Keychain unavailable (\(status))"); return }
            UserDefaults.standard.set(biometric, forKey: Self.lockMark(account))
            downloads.activate(account, server, token)
            do { try KeptFolders.shelf().change { $0.signedIn(account) } } catch {
                AppGroup.log.error("folder: a sign-in is not noted: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
            }
            session = Session(account: account, server: server, token: token)
            call.resolve()
        }
        guard biometric else { keychain.async { store(nil) }; return }
        // The lock is tried before anything depends on it, as on Android.
        unlock(AppGroup.say("lock_account", "Lock this account", "Bu hesabı kilitle")) { [self] context, code in
            guard let context else {
                call.reject("lock not set", code == .passcodeNotSet ? "none-enrolled" : Self.turnedAway(code) ? "cancelled" : "unavailable"); return
            }
            keychain.async { store(context) }
        }
    }

    private static func turnedAway(_ code: LAError.Code?) -> Bool {
        [.userCancel, .systemCancel, .appCancel, .userFallback, .authenticationFailed].contains(code)
    }

    @objc func loadToken(_ call: CAPPluginCall) {
        guard let account = call.getString("account"), !account.isEmpty else { call.reject("Account required"); return }
        let read: (LAContext?) -> Void = { [self] context in
            var key = query(account)
            key[kSecReturnData as String] = true
            if let context { key[kSecUseAuthenticationContext as String] = context }
            var result: CFTypeRef?
            let status = SecItemCopyMatching(key as CFDictionary, &result)
            if status == errSecItemNotFound {
                // Turning the phone's passcode off takes every locked key with it.
                if Self.isLocked(account) { call.reject("lock changed", "invalidated") } else { call.resolve(["token": NSNull()]) }
                return
            }
            // The same codes as Android: `cancelled` when the person turned the
            // prompt away (nothing changed), `unavailable` when the system refused.
            if status == errSecUserCanceled { call.reject("lock not opened", "cancelled"); return }
            guard status == errSecSuccess, let bytes = result as? Data else {
                call.reject("", "unavailable"); return
            }
            guard let value = try? JSONDecoder().decode(Credential.self, from: bytes) else { call.reject("Unreadable credential"); return }
            downloads.activate(account, value.server, value.token)
            session = Session(account: account, server: value.server, token: value.token)
            call.resolve(["token": value.token])
        }
        keychain.async { [self] in
            downloads.deactivate()
            session = nil
            guard Self.isLocked(account) else { read(nil); return }
            unlock(AppGroup.say("unlock", "Unlock filex", "filex kilidini aç")) { [self] context, code in
                if context != nil || code == .passcodeNotSet { keychain.async { read(context) }; return }
                if Self.turnedAway(code) { call.reject("lock not opened", "cancelled") } else { call.reject("", "unavailable") }
            }
        }
    }

    @objc func deleteToken(_ call: CAPPluginCall) {
        guard let account = call.getString("account"), !account.isEmpty else { call.reject("Account required"); return }
        keychain.async { [self] in
            let status = SecItemDelete(query(account) as CFDictionary)
            downloads.clear(account)
            UserDefaults.standard.removeObject(forKey: Self.lockMark(account))
            if session?.account == account { session = nil }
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
            title = origin + " · " + AppGroup.say("live_insecure", "Connection not encrypted", "Bağlantı şifresiz")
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
        let message = AppGroup.say("live_confirm", "Leave this page? Active transfers may stop.", "Sayfadan çıkılsın mı? Aktarımlar durabilir.")
        let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: AppGroup.say("cancel", "Cancel", "Vazgeç"), style: .cancel))
        alert.addAction(UIAlertAction(title: AppGroup.say("live_leave", "Continue", "Devam"), style: .destructive) { _ in action() })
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
        else { title = AppGroup.say("live_error", "Page unavailable", "Sayfa açılamadı") }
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
