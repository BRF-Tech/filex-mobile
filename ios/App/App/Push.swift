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

/// An account's subscriptions are told to the server one after another: the
/// server has one row for this phone, so an earlier answer that comes late
/// would end or overwrite what a later call was given.
private actor PushTurns {
    static let shared = PushTurns()
    private var last: [String: Task<Void, Error>] = [:]

    func take(_ account: String, _ work: @escaping () async throws -> Void) async throws {
        let before = last[account]
        let task = Task {
            _ = await before?.result
            try await work()
        }
        last[account] = task
        try await task.value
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
        // Without an answer from the server it is not known, and there is something to say.
        return ["supported": supported || why == "left", "enabled": on, "reason": why ?? NSNull(), "distributor": NSNull()]
    }

    @objc func getPush(_ call: CAPPluginCall) {
        answer(call) { [self] in await pushState(call.getString("accountId") ?? "") }
    }

    @objc func setPush(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let account = call.getString("accountId") ?? ""
            let session = try session(call, "accountId")
            let since = SignOuts.shared.count(account)
            guard call.getBool("enabled") == true else {
                let ended = await forgetPush(account, token: session.token)
                return await pushState(account, reason: ended ? nil : "left")
            }
            let now = await pushState(account)
            guard now["supported"] as? Bool == true else { return now }
            guard (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])) == true else {
                return await pushState(account, reason: "permission")
            }
            do {
                try await subscribe(session, device: await PushRegistrar.shared.token(), since: since)
                return await pushState(account)
            } catch ServerError.because("push_kind_unavailable") {
                // The server knows of it, but has it turned off or no way to Apple.
                return await pushState(account, reason: "server")
            } catch { return await pushState(account, reason: "failed") }
        }
    }

    /// `since`: the sign-outs when it was asked for. Throws `SignOuts.Gone`, with nothing left
    /// here or on the server, when the person signed out or turned it off meanwhile.
    /// `renewing`: only while it is on.
    func subscribe(_ session: Session, device: String, since: Int, renewing: Bool = false) async throws {
        try await PushTurns.shared.take(session.account) { [self] in try await tell(session, device: device, since: since, renewing: renewing) }
    }

    private func tell(_ session: Session, device: String, since: Int, renewing: Bool) async throws {
        let account = session.account
        var keys = try SignOuts.shared.keep(account, since: since) {
            let there = PushKeys.load(account)
            if renewing, there == nil { throw SignOuts.Gone() }
            let keys = there ?? .new(account: account)
            // Kept before the server has it: a message may come at once.
            try keys.save()
            do { try PushAccounts.shelf().change { if !$0.accounts.contains(account) { $0.accounts.append(account) } } } catch {
                // Off stays off: keys left here would count as on at the next start.
                if there == nil { keys.delete() }
                throw error
            }
            return keys
        }
        let mine = keys.privateKey, old = keys.subscription
        /// Writes while these keys are still the account's.
        func still(_ work: () throws -> Void) throws {
            try SignOuts.shared.keep(account, since: since) {
                guard PushKeys.load(account)?.privateKey == mine else { throw SignOuts.Gone() }
                try work()
            }
        }
        let client = ServerClient(server: session.server, token: session.token)
        let label = "filex iOS - " + (await MainActor.run { Self.deviceName })
        do {
            let row = try await client.json("POST", "/api/notifications/push/subscriptions", body: [
                "kind": "apns", "device_token": device, "environment": PushRegistrar.environment, "label": label,
                "keys": ["p256dh": WebPush.encode(base64url: keys.publicKey), "auth": WebPush.encode(base64url: keys.auth)],
            ])
            guard let id = (row["id"] as? NSNumber)?.int64Value else { throw ServerError.failed(201) }
            keys.subscription = id
            keys.device = device
            let now = keys
            do { try still { try now.save() } } catch {
                // An older one with the same number is still in use here.
                if id != old || error is SignOuts.Gone { await end(id, client) }
                throw error
            }
            if let old, old != id { await end(old, client) }
        } catch {
            if old == nil { try? still { drop(account) } }
            throw error
        }
    }

    /// The server ends a subscription with the key that made it, too: one it does not know is gone.
    @discardableResult
    private func end(_ subscription: Int64, _ client: ServerClient) async -> Bool {
        do { try await client.json("DELETE", "/api/notifications/push/subscriptions/\(subscription)") } catch ServerError.refused {} catch ServerError.missing {} catch {
            AppGroup.log.error("push: a subscription could not be ended: \((error as? ServerError)?.code ?? "failed", privacy: .public)")
            return false
        }
        return true
    }

    private func drop(_ account: String) {
        PushKeys.load(account)?.delete()
        try? PushAccounts.shelf().change { $0.accounts.removeAll { $0 == account } }
    }

    /// False when the server could not be told, and may still send some here.
    @discardableResult
    func forgetPush(_ account: String, token: String?) async -> Bool {
        // Without the server's agreement the key still goes: what comes then shows as a plain "filex" line.
        // It goes first: an answer that is still on its way finds it gone, and gives its subscription back.
        let was = SignOuts.shared.alone {
            let was = PushKeys.load(account)
            if was != nil { drop(account) }
            return was
        }
        guard let id = was?.subscription else { return true }
        guard let token, let server = account.range(of: "|", options: .backwards).map({ String(account[..<$0.lowerBound]) }) else { return false }
        return await end(id, ServerClient(server: server, token: token))
    }

    /// A token Apple changed, for the account that is open now; the others when they open.
    func renewPush() {
        guard let session else { return }
        let since = SignOuts.shared.count(session.account)
        guard let keys = PushKeys.load(session.account), let device = PushRegistrar.latest, keys.device != device else { return }
        Task { try? await subscribe(session, device: device, since: since, renewing: true) }
    }
}
