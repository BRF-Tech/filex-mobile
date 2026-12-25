import Capacitor
import Photos
import UIKit

/// The backup while the app runs: after it opens, and for "Back up now",
/// where iOS 26 keeps it going behind a progress line of its own. The rest of
/// the time iOS 26.1 and later uploads through PhotoBackup/, the PhotoKit extension.
actor BackupRunner {
    static let shared = BackupRunner()
    static let changed = Notification.Name("filex.backup")

    private var running: [String: Task<Bool, Never>] = [:]
    /// Accounts whose left keys are being tried just now.
    private var ending = Set<String>()

    nonisolated func startAutomatic() {
        Task {
            guard let accounts = try? BackupBook.shelf().read().accounts else { return }
            for entry in accounts where entry.enabled {
                await Self.switchExtension()
                if entry.chargingOnly, !(await Self.charging()) { await self.settle(entry.account, "waiting"); continue }
                _ = await self.start(entry.account, asked: false, progress: nil)
            }
        }
    }

    @MainActor static func charging() -> Bool {
        UIDevice.current.isBatteryMonitoringEnabled = true
        // The simulator has no battery.
        return UIDevice.current.batteryState != .unplugged
    }

    func isRunning(_ account: String) -> Bool { running[account] != nil }

    /// A pass; one at a time for an account. `asked`: over any network.
    @discardableResult
    func start(_ account: String, asked: Bool, progress: Progress?) -> Task<Bool, Never>? {
        if let task = running[account] { return task }
        guard let entry = try? BackupBook.shelf().read()[account], entry.enabled else { return nil }
        let task = Task { await self.pass(entry, asked: asked, progress: progress) }
        running[account] = task
        Self.tell(account)
        return task
    }

    func stop(_ account: String) async {
        guard let task = running[account] else { return }
        task.cancel()
        _ = await task.value
    }

    private func settle(_ account: String, _ state: String, ran: Bool = false) {
        try? BackupBook.shelf().change {
            $0.edit(account) {
                $0.state = state
                if ran { $0.lastRun = Int64(Date().timeIntervalSince1970 * 1000) }
            }
        }
        Self.tell(account)
    }

    private nonisolated static func tell(_ account: String) {
        DispatchQueue.main.async { NotificationCenter.default.post(name: changed, object: account) }
    }

    private func pass(_ entry: BackupAccount, asked: Bool, progress: Progress?) async -> Bool {
        defer { running[entry.account] = nil }
        let status = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        guard status == .authorized || status == .limited, let token = SharedKeychain.load(entry.keyName) else {
            settle(entry.account, status == .authorized || status == .limited ? "error" : "waiting")
            return false
        }
        let client = ServerClient(server: entry.server, token: String(decoding: token, as: UTF8.self), wifiOnly: !asked && (entry.wifiOnly || KeptFolders.wifiOnly))
        // Leaving the app gives the file being sent a little time to finish.
        let time = await MainActor.run { UIApplication.shared.beginBackgroundTask(withName: "filex backup") }
        defer { Task { @MainActor in UIApplication.shared.endBackgroundTask(time) } }
        do {
            let ledger = try BackupLedger()
            let missing = try BackupPhotos.missing(entry, ledger)
            progress?.totalUnitCount = Int64(max(missing.count, 1))
            guard !missing.isEmpty else { settle(entry.account, "idle", ran: true); return true }
            var there = try await client.list(entry.folder)
            if let resumable = await client.takesSystemUploads(), resumable != entry.resumable {
                try BackupBook.shelf().change { $0.edit(entry.account) { $0.resumable = resumable } }
                await Self.switchExtension()
            }
            var failed = 0
            for asset in missing {
                try Task.checkCancellation()
                do {
                    try await send(asset, entry, client, ledger, &there)
                } catch let error as ServerError where [.unreachable, .refused, .full, .missing].contains(error) {
                    throw error
                } catch let error as CancellationError { throw error } catch { failed += 1 }
                progress?.completedUnitCount += 1
                Self.tell(entry.account)
            }
            settle(entry.account, failed == 0 ? "idle" : "error", ran: true)
            return failed == 0
        } catch {
            let waits = error is CancellationError || error as? ServerError == .unreachable
            settle(entry.account, waits ? "waiting" : "error")
            return false
        }
    }

    private func send(_ asset: PHAsset, _ entry: BackupAccount, _ client: ServerClient, _ ledger: BackupLedger, _ there: inout [ServerFile]) async throws {
        let id = asset.localIdentifier, modified = BackupPhotos.modified(asset)
        let done = Set(try ledger.parts(entry.account, asset: id, modified: modified).filter { $0.state == .done }.map(\.part))
        for part in BackupPhotos.parts(of: asset, includeVideos: entry.includeVideos) where !done.contains(part.kind) {
            let file = FileManager.default.temporaryDirectory.appendingPathComponent("backup-" + UUID().uuidString)
            defer { try? FileManager.default.removeItem(at: file) }
            do {
                let options = PHAssetResourceRequestOptions()
                options.isNetworkAccessAllowed = true
                try await PHAssetResourceManager.default().writeData(for: part.resource, toFile: file, options: options)
                // The extension may have sent this very photo: then it is found, not sent again.
                let landed = try await client.send(file, as: part.name, into: entry.folder, there: &there, trustSize: true)
                try ledger.set(entry.account, asset: id, part: part.kind, modified: modified, remote: ServerPath.join(entry.folder, landed), state: .done)
            } catch {
                // A key the server ended is not the photo's fault: it is sent with the next one.
                let said = error as? ServerError
                if !(error is CancellationError), said != .unreachable, said != .refused {
                    try? ledger.set(entry.account, asset: id, part: part.kind, modified: modified, remote: "", state: .failed)
                }
                throw error
            }
        }
        try BackupPhotos.close(asset, entry, ledger)
    }

    // --- "Back up now" --------------------------------------------------

    func now(_ account: String) async -> Bool {
        if running[account] != nil { return true }
        guard (try? BackupBook.shelf().read()[account])?.enabled == true, BackupPhotos.access != "none" else { return false }
        try? BackupLedger().retry(account)
        if KeepGoing.start(title: AppGroup.say("backup_title", "Camera backup", "Kamera yedeği"),
                           subtitle: AppGroup.say("backup_text", "Sending photos to your filex", "Fotoğraflar filex'ine gönderiliyor"),
                           work: { await self.start(account, asked: true, progress: $0)?.value ?? false },
                           stop: { await self.stop(account) }) { return true }
        return start(account, asked: true, progress: nil) != nil
    }

    // --- the PhotoKit extension -----------------------------------------

    /// On while an account backs up to a server that takes the system's
    /// uploads and the app may see the whole library; off otherwise.
    static func switchExtension() async {
        guard #available(iOS 26.1, *) else { return }
        // A book that is out of reach does not turn it off.
        guard let accounts = try? BackupBook.shelf().current().accounts else { return }
        let library = PHPhotoLibrary.shared()
        let want = accounts.contains { $0.enabled && $0.resumable } && PHPhotoLibrary.authorizationStatus(for: .readWrite) == .authorized
        guard want != library.uploadJobExtensionEnabled else { return }
        do { try library.setUploadJobExtensionEnabled(want) } catch { NSLog("filex: photo upload extension: %@", String(describing: error)) }
    }

    /// A key the server has not ended, as it was away: kept to be tried again (`endLeft`), and the settings say so until then.
    /// False when it could not be: also when the account was signed out meanwhile, and nothing would name the key any more.
    @discardableResult
    static func keepLeft(_ account: String, token: String?, id: Int64?) -> Bool {
        let key = BackupAccount.LeftKey(name: "left." + UUID().uuidString, id: id)
        do {
            if let token { try SharedKeychain.save(Data(token.utf8), as: key.name) }
            try BackupBook.shelf().change {
                guard $0[account] != nil else { throw CocoaError(.fileNoSuchFile) }
                $0.edit(account) { $0.left = ($0.left ?? []) + [key] }
            }
            return true
        } catch {
            SharedKeychain.delete(key.name)
            AppGroup.log.error("a backup key the server did not end could not be kept: \(String(describing: error), privacy: .public)")
            return false
        }
    }

    /// The same as `endLeft`, and nobody waits for it: a server that is away takes its time.
    nonisolated func tryLeft(_ session: FilexNativePlugin.Session) { Task { await endLeft(session) } }

    /// The account's key is at hand: what is left is tried again, and the page hears how it ended.
    func endLeft(_ session: FilexNativePlugin.Session) async {
        guard let shelf = try? BackupBook.shelf(), let entry = try? shelf.current()[session.account],
              let left = entry.left, !left.isEmpty, ending.insert(session.account).inserted else { return }
        defer {
            ending.remove(session.account)
            Self.tell(session.account)
        }
        for key in left {
            let token: String?
            // Out of reach is not gone.
            do { token = try SharedKeychain.find(key.name).map { String(decoding: $0, as: UTF8.self) } } catch { continue }
            if token != nil || key.id != nil {
                guard await FolderDomains.end(server: entry.server, token: token, keyId: key.id, accountToken: session.token) == .revoked else { continue }
            }
            SharedKeychain.delete(key.name)
            _ = try? shelf.change { $0.edit(session.account) { $0.left?.removeAll { $0 == key } } }
        }
    }

    /// Its key ends on the server; what was backed up is remembered, for turning it on again.
    /// Throws when its entry could not be read or written: it is not off then.
    /// `leaving`: signing out, when nothing is kept to try again.
    @discardableResult
    func turnOff(_ account: String, token: String?, leaving: Bool = false) async throws -> ServerClient.Revocation? {
        await stop(account)
        let shelf = try BackupBook.shelf()
        guard let entry = try shelf.current()[account], entry.enabled else { return nil }
        let key = SharedKeychain.load(entry.keyName).map { String(decoding: $0, as: UTF8.self) }
        let outcome = await FolderDomains.revoke(server: entry.server, key: entry.keyName, keyId: entry.keyId, accountToken: token)
        try shelf.change { $0.edit(account) { $0.enabled = false; $0.keyId = nil; $0.state = "idle" } }
        var kept = true
        if !leaving, outcome != .revoked, key != nil || entry.keyId != nil { kept = Self.keepLeft(account, token: key, id: entry.keyId) }
        await Self.switchExtension()
        Self.tell(account)
        return kept ? outcome : .failed
    }

    func forget(_ account: String, token: String?) async -> ServerClient.Revocation? {
        var outcome: ServerClient.Revocation?
        do { outcome = try await turnOff(account, token: token, leaving: true) } catch {
            // The key's name and the server follow from the account: it ends without the book.
            let entry = BackupAccount(account: account, server: BackupAccount.server(of: account), folder: "")
            _ = await FolderDomains.revoke(server: entry.server, key: entry.keyName, keyId: nil, accountToken: token)
            outcome = .failed
        }
        let known = try? BackupBook.shelf().current()[account]
        let server = known?.server ?? BackupAccount.server(of: account), left = known?.left ?? []
        for key in left {
            let ended = await FolderDomains.revoke(server: server, key: key.name, keyId: key.id, accountToken: token)
            if ended != .revoked { outcome = .failed }
        }
        try? BackupLedger().forget(account)
        // One that was kept while the others were being ended goes too: nothing names it once the entry is gone.
        var late: [BackupAccount.LeftKey] = []
        do {
            late = try BackupBook.shelf().change { book in
                defer { book.drop(account) }
                return (book[account]?.left ?? []).filter { !left.contains($0) }
            }
        } catch { return .failed }
        for key in late {
            let ended = await FolderDomains.revoke(server: server, key: key.name, keyId: key.id, accountToken: token)
            if ended != .revoked { outcome = .failed }
        }
        return outcome
    }
}

extension FilexNativePlugin {
    func watchBackup() {
        NotificationCenter.default.addObserver(forName: BackupRunner.changed, object: nil, queue: nil) { [weak self] note in
            guard let self, let account = note.object as? String, self.hasListeners("backupState") else { return }
            Task { if let state = try? await self.backupState(account) { self.notifyListeners("backupState", data: state) } }
        }
        for name in [UIApplication.didBecomeActiveNotification, UIApplication.protectedDataDidBecomeAvailableNotification] {
            NotificationCenter.default.addObserver(forName: name, object: nil, queue: nil) { _ in BackupRunner.shared.startAutomatic() }
        }
    }

    private func backupState(_ account: String) async throws -> [String: Any] {
        let known = try BackupBook.shelf().current()[account]
        let folder = known == nil ? await suggestedFolder(account) : ""
        let entry = known ?? BackupAccount(account: account, server: "", folder: folder, enabled: false)
        let ledger = try BackupLedger()
        let counts = try ledger.counts(account)
        let access = BackupPhotos.access
        let running = await BackupRunner.shared.isRunning(account)
        return ["accountId": account, "supported": true, "enabled": entry.enabled, "folder": entry.folder, "wifiOnly": entry.wifiOnly,
                "chargingOnly": entry.chargingOnly, "includeVideos": entry.includeVideos, "lastRun": entry.lastRun ?? NSNull(),
                "pending": entry.enabled && access != "none" ? try BackupPhotos.missing(entry, ledger).count : 0,
                "uploaded": counts.uploaded, "failed": counts.failed, "access": access,
                "keyLeft": entry.left?.isEmpty == false,
                "state": !entry.enabled ? "off" : running ? "running" : access == "none" ? "waiting" : entry.state]
    }

    /// `Files://Camera/iPhone`: on the first storage the account sees.
    private func suggestedFolder(_ account: String) async -> String {
        guard let session, session.account == account,
              let storage = try? await ServerClient(server: session.server, token: session.token).storages().first else { return "" }
        return storage + "://Camera/" + PhoneNames.clean(await MainActor.run { UIDevice.current.name }, fallback: "iPhone")
    }

    @objc func getBackup(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let account = call.getString("accountId") ?? ""
            return try await lookAtBackup(account, session.flatMap { $0.account == account ? $0 : nil })
        }
    }

    /// The state as it is now. A key the server has not ended is tried again behind it: `backupState` says how that ended.
    func lookAtBackup(_ account: String, _ session: Session?) async throws -> [String: Any] {
        let state = try await backupState(account)
        if let session { BackupRunner.shared.tryLeft(session) }
        return state
    }

    @objc func backupNow(_ call: CAPPluginCall) {
        answer(call) { ["started": await BackupRunner.shared.now(call.getString("accountId") ?? "")] }
    }

    @objc func setBackup(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let account = call.getString("accountId") ?? ""
            let session = try session(call, "accountId")
            let since = SignOuts.shared.count(account)
            guard call.getBool("enabled") == true else {
                _ = try await BackupRunner.shared.turnOff(account, token: session.token)
                return try await backupState(account)
            }
            let status = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
            guard status == .authorized || status == .limited else { throw ServerError.because("permission") }
            guard let folder = ServerPath.clean(call.getString("folder") ?? ""), !folder.hasSuffix("://") else { throw CocoaError(.fileNoSuchFile) }
            try await backUp(to: folder, session, since: since) {
                $0.wifiOnly = call.getBool("wifiOnly") ?? $0.wifiOnly
                $0.chargingOnly = call.getBool("chargingOnly") ?? $0.chargingOnly
                $0.includeVideos = call.getBool("includeVideos") ?? $0.includeVideos
            }
            return try await backupState(account)
        }
    }

    func backUp(to folder: String, _ session: Session, since: Int, _ options: (inout BackupAccount) -> Void) async throws {
        let account = session.account
        let shelf = try BackupBook.shelf()
        let client = ServerClient(server: session.server, token: session.token)
        var entry = try shelf.current()[account] ?? BackupAccount(account: account, server: session.server, folder: "")
        await BackupRunner.shared.stop(account)
        let before = entry
        var made: (token: String, id: Int64?)?
        // The same folder saved again: a key the server ended gets a new one.
        var needsKey = entry.folder != folder
        if !needsKey { needsKey = await FolderDomains.isRefused(entry.keyName, server: session.server) }
        if needsKey {
            try await client.makeFolders(folder)
            let place = try await client.look(folder)
            if place.encrypted { throw ServerError.because("encrypted") }
            if place.readOnly { throw ServerError.forbidden }
            let device = await MainActor.run { Self.deviceName }
            let key = try await client.mint(label: KeyLabel.make("backup", device: device, folder: folder), verbs: "read,write", folder: folder)
            made = key
            entry.keyId = key.id
            entry.folder = folder
        }
        options(&entry)
        entry.enabled = true
        entry.state = "idle"
        entry.resumable = await client.takesSystemUploads() ?? false
        let now = entry, key = made
        // Every sign-in uses the same name for the key: the old one is taken out under the
        // same check, and ended by its value, never by its name.
        let old: String?
        do {
            old = try SignOuts.shared.keep(account, since: since) {
                var was: Data?
                if let key {
                    // Another folder has none of the photos yet.
                    if !before.folder.isEmpty, before.folder != folder { try BackupLedger().forget(account) }
                    was = SharedKeychain.load(now.keyName)
                    try SharedKeychain.save(Data(key.token.utf8), as: now.keyName)
                }
                do { try shelf.change { $0.put(now) } } catch {
                    // The list still names the earlier key.
                    if key != nil {
                        if let was { try? SharedKeychain.save(was, as: now.keyName) } else { SharedKeychain.delete(now.keyName) }
                    }
                    throw error
                }
                return was.map { String(decoding: $0, as: UTF8.self) }
            }
        } catch {
            if let key { await FolderDomains.giveBack(key, session) }
            throw error
        }
        if made != nil, old != nil || before.keyId != nil {
            let ended = await FolderDomains.end(server: before.server, token: old, keyId: before.keyId, accountToken: session.token)
            // Not once the person signed out meanwhile: the entry is gone then.
            if ended != .revoked { BackupRunner.keepLeft(account, token: old, id: before.keyId) }
        }
        BackupRunner.shared.startAutomatic()
    }

}
