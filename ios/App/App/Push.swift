import Capacitor
import UIKit
import UserNotifications

/// Notifications while the app is closed. The account's server encrypts each
/// one for this phone and hands it to the relay; Notify/ opens it here.
final class PushRegistrar: NSObject {
    static let shared = PushRegistrar()
    static let arrived = Notification.Name("filex.push.token")
    private var waiting: [CheckedContinuation<String, Error>] = []

    /// This phone's APNs token, in hex.
    @MainActor func token() async throws -> String {
        try await withCheckedThrowingContinuation { continuation in
            waiting.append(continuation)
            UIApplication.shared.registerForRemoteNotifications()
            DispatchQueue.main.asyncAfter(deadline: .now() + 20) { self.finish(.failure(URLError(.timedOut))) }
        }
    }

    /// The token of this run, once Apple gave it.
    static var latest: String?

    @MainActor func finish(_ result: Result<String, Error>) {
        if case .success(let token) = result {
            Self.latest = token
            NotificationCenter.default.post(name: Self.arrived, object: nil)
        }
        let all = waiting
        waiting = []
        for one in all { one.resume(with: result) }
    }

    /// Which of Apple's two gateways the token belongs to: a build signed for
    /// development says so in its profile; a store build carries no profile.
    static var environment: String {
        #if targetEnvironment(simulator)
        return "sandbox"
        #else
        guard let url = Bundle.main.url(forResource: "embedded", withExtension: "mobileprovision"),
              let data = try? Data(contentsOf: url), let start = data.range(of: Data("<?xml".utf8)),
              let end = data.range(of: Data("</plist>".utf8)),
              let plist = try? PropertyListSerialization.propertyList(from: data[start.lowerBound..<end.upperBound], format: nil) as? [String: Any],
              let rights = plist["Entitlements"] as? [String: Any], rights["aps-environment"] as? String == "development" else { return "production" }
        return "sandbox"
        #endif
    }
}

/// Capacitor owns the notification centre's delegate and hands both calls on.
final class PushTaps: NSObject, NotificationHandlerProtocol {
    var opened: (String, Int64?) -> Void = { _, _ in }

    func willPresent(notification: UNNotification) -> UNNotificationPresentationOptions { [.banner, .list, .sound] }

    func didReceive(response: UNNotificationResponse) {
        let info = response.notification.request.content.userInfo
        guard let account = info["account"] as? String else { return }
        opened(account, (info["id"] as? NSNumber)?.int64Value)
    }
}

extension FilexNativePlugin {
    private static let taps = PushTaps()

    func watchPush() {
        Self.taps.opened = { [weak self] account, id in
            // The message says which notification it is, not which file: the page asks the server (src/notification.ts).
            var opened: [String: Any] = ["accountId": account, "path": ""]
            if let id { opened["id"] = id }
            self?.notifyListeners("notificationOpened", data: opened, retainUntilConsumed: true)
        }
        bridge?.notificationRouter.pushNotificationHandler = Self.taps
        // Apple may change the token at any start; the server is told when it did.
        NotificationCenter.default.addObserver(forName: PushRegistrar.arrived, object: nil, queue: nil) { [weak self] _ in self?.renewPush() }
        Task { @MainActor in
            guard let accounts = try? PushAccounts.shelf().read().accounts, !accounts.isEmpty else { return }
            UIApplication.shared.registerForRemoteNotifications()
        }
    }

    @objc func notificationPermission(_ call: CAPPluginCall) {
        // Nothing here notifies unless push is on; that asks (setPush).
        answer(call) { ["granted": await Self.allowed()] }
    }

    private static func allowed() async -> Bool {
        let status = await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
        return status == .authorized || status == .provisional
    }

    private func pushState(_ account: String, reason: String? = nil) async -> [String: Any] {
        let on = PushKeys.load(account)?.subscription != nil
        var supported = on
        if !on, let session, session.account == account,
           let answer = try? await ServerClient(server: session.server, token: session.token).capabilities() {
            supported = (answer["push_kinds"] as? [String])?.contains("apns") == true
        }
        let allowed = await Self.allowed()
        let why = reason ?? (!supported ? "server" : on && !allowed ? "permission" : nil)
        return ["supported": supported, "enabled": on, "reason": why ?? NSNull(), "distributor": NSNull()]
    }

    @objc func getPush(_ call: CAPPluginCall) {
        answer(call) { [self] in await pushState(call.getString("accountId") ?? "") }
    }

    @objc func setPush(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let account = call.getString("accountId") ?? ""
            let session = try session(call, "accountId")
            guard call.getBool("enabled") == true else {
                await forgetPush(account, token: session.token)
                return await pushState(account)
            }
            let now = await pushState(account)
            guard now["supported"] as? Bool == true else { return now }
            guard (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])) == true else {
                return await pushState(account, reason: "permission")
            }
            do {
                try await subscribe(session, device: await PushRegistrar.shared.token())
                return await pushState(account)
            } catch ServerError.because("push_kind_unavailable") {
                // The server knows of it, but has it turned off or no way to Apple.
                return await pushState(account, reason: "server")
            } catch { return await pushState(account, reason: "failed") }
        }
    }

    private func subscribe(_ session: Session, device: String) async throws {
        var keys = PushKeys.load(session.account) ?? .new(account: session.account)
        // Kept before the server has it: a message may come at once.
        try keys.save()
        try PushAccounts.shelf().change { if !$0.accounts.contains(session.account) { $0.accounts.append(session.account) } }
        let client = ServerClient(server: session.server, token: session.token)
        let label = "filex iOS - " + (await MainActor.run { Self.deviceName })
        do {
            let row = try await client.json("POST", "/api/notifications/push/subscriptions", body: [
                "kind": "apns", "device_token": device, "environment": PushRegistrar.environment, "label": label,
                "keys": ["p256dh": WebPush.encode(base64url: keys.publicKey), "auth": WebPush.encode(base64url: keys.auth)],
            ])
            guard let id = (row["id"] as? NSNumber)?.int64Value else { throw ServerError.failed(201) }
            let old = keys.subscription
            keys.subscription = id
            keys.device = device
            try keys.save()
            if let old, old != id { _ = try? await client.json("DELETE", "/api/notifications/push/subscriptions/\(old)") }
        } catch {
            if keys.subscription == nil { drop(session.account) }
            throw error
        }
    }

    private func drop(_ account: String) {
        PushKeys.load(account)?.delete()
        try? PushAccounts.shelf().change { $0.accounts.removeAll { $0 == account } }
    }

    func forgetPush(_ account: String, token: String?) async {
        guard let keys = PushKeys.load(account) else { return }
        // Without the server's agreement the key still goes: what comes then shows as a plain "filex" line.
        if let id = keys.subscription, let token, let server = account.range(of: "|", options: .backwards).map({ String(account[..<$0.lowerBound]) }) {
            _ = try? await ServerClient(server: server, token: token).json("DELETE", "/api/notifications/push/subscriptions/\(id)")
        }
        drop(account)
    }

    /// A token Apple changed, for the account that is open now; the others when they open.
    func renewPush() {
        guard let session, let keys = PushKeys.load(session.account), let device = PushRegistrar.latest, keys.device != device else { return }
        Task { try? await subscribe(session, device: device) }
    }
}
