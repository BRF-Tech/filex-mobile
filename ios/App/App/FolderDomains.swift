import Capacitor
import FileProvider
import UIKit

/// The kept folders in the Files app: one File Provider domain each. The
/// extension (Files/) does the syncing; the app adds, removes and wakes them.
enum FolderDomains {
    static func domain(_ folder: KeptFolder, among all: [KeptFolder]) -> NSFileProviderDomain {
        let twin = all.contains { $0.pinId != folder.pinId && $0.name == folder.name }
        let host = URL(string: folder.server)?.host ?? folder.server
        let domain = NSFileProviderDomain(identifier: NSFileProviderDomainIdentifier(rawValue: folder.domain),
                                          displayName: twin ? "\(folder.name) · \(host)" : folder.name)
        // What is deleted goes to the server's own trash.
        if #available(iOS 18.0, *) { domain.supportsSyncingTrash = false }
        return domain
    }

    static func manager(_ folder: KeptFolder) -> NSFileProviderManager? {
        NSFileProviderManager(for: domain(folder, among: []))
    }

    /// Right after the app is installed iOS may not know its extension yet.
    static func add(_ domain: NSFileProviderDomain) async throws {
        for attempt in 1... {
            do { return try await NSFileProviderManager.add(domain) } catch {
                AppGroup.log.error("folder: not added: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
                if attempt == 8 { throw error }
                try await Task.sleep(nanoseconds: 3_000_000_000)
            }
        }
    }

    /// iOS adds a new place to the Files app turned off: until the person turns
    /// it on there, nothing of it is fetched.
    static func isOff(_ folder: KeptFolder) async -> Bool {
        let place = try? await NSFileProviderManager.domains().first { $0.identifier.rawValue == folder.domain }
        if place?.userEnabled == false { return true }
        // It may still say "on" just after it was added.
        return await FolderFiller.isRefused(folder)
    }

    static func wake(_ folder: KeptFolder) async {
        do { try await manager(folder)?.signalEnumerator(for: .workingSet) } catch {
            AppGroup.log.error("folder: not woken: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
        }
    }

    static func wakeAll() async {
        guard let folders = try? KeptFolders.shelf().read().folders else { return }
        for folder in folders { await wake(folder) }
        await FolderFiller.shared.fillAll()
    }

    /// Changes made in the Files app that are not on the server yet.
    static func pending(_ folder: KeptFolder) async -> (uploads: Int, deletes: Int) {
        guard let manager = manager(folder) else { return (0, 0) }
        let count = PendingCount()
        let set = manager.enumeratorForPendingItems()
        set.enumerateItems(for: count, startingAt: NSFileProviderPage(NSFileProviderPage.initialPageSortedByName as Data))
        return await count.value(within: 5)
    }

    private final class PendingCount: NSObject, NSFileProviderEnumerationObserver, @unchecked Sendable {
        private var uploads = 0
        private let lock = NSLock()
        private var waiting: CheckedContinuation<(uploads: Int, deletes: Int), Never>?
        private var finished = false

        func didEnumerate(_ updatedItems: [NSFileProviderItemProtocol]) { lock.lock(); uploads += updatedItems.count; lock.unlock() }
        func finishEnumerating(upTo nextPage: NSFileProviderPage?) { end() }
        func finishEnumeratingWithError(_ error: Error) { end() }

        private func end() {
            lock.lock()
            finished = true
            let done = waiting
            waiting = nil
            let answer = (uploads: uploads, deletes: 0)
            lock.unlock()
            done?.resume(returning: answer)
        }

        func value(within seconds: Double) async -> (uploads: Int, deletes: Int) {
            await withCheckedContinuation { continuation in
                lock.lock()
                if finished { let n = uploads; lock.unlock(); continuation.resume(returning: (n, 0)); return }
                waiting = continuation
                lock.unlock()
                DispatchQueue.global().asyncAfter(deadline: .now() + seconds) { self.end() }
            }
        }
    }

    /// Ends the folder's key on the server: with itself, else with the account's.
    static func revoke(server: String, key: String, keyId: Int64?, accountToken: String?) async -> ServerClient.Revocation {
        var outcome = ServerClient.Revocation.unsupported
        if let token = SharedKeychain.load(key).map({ String(decoding: $0, as: UTF8.self) }) {
            outcome = await ServerClient(server: server, token: token).revokeSelf()
        }
        if outcome != .revoked, let keyId, let accountToken {
            let other = await ServerClient(server: server, token: accountToken).revoke(id: keyId)
            if other == .revoked || outcome == .unsupported { outcome = other }
        }
        SharedKeychain.delete(key)
        return outcome
    }

    static func remove(_ folder: KeptFolder, accountToken: String?) async throws -> ServerClient.Revocation {
        await FolderFiller.shared.stop(folder.pinId)
        do {
            _ = try await NSFileProviderManager.remove(domain(folder, among: []), mode: .removeAll)
        } catch let error as NSError where error.domain == NSFileProviderErrorDomain { /* It was not there. */ }
        let outcome = await revoke(server: folder.server, key: folder.keyName, keyId: folder.keyId, accountToken: accountToken)
        try KeptFolders.shelf().change { $0.drop(folder.pinId) }
        try? FolderSession.shelf(folder.pinId).remove()
        return outcome
    }
}

extension FilexNativePlugin {
    /// Runs a call's work and gives its error the code the page knows.
    func answer(_ call: CAPPluginCall, _ work: @escaping () async throws -> [String: Any]) {
        Task {
            do { call.resolve(try await work()) } catch let error as ServerError {
                call.reject("\(error)", error.code)
            } catch is CancellationError {
                call.reject("cancelled", "cancelled")
            } catch { call.reject(error.localizedDescription, "failed") }
        }
    }

    /// The open account's session, which must be the one the page means.
    func session(_ call: CAPPluginCall, _ key: String = "account") throws -> Session {
        guard let session, session.account == call.getString(key),
              call.getString("serverUrl").map({ $0 == session.server }) ?? true else { throw ServerError.because("locked") }
        return session
    }

    private func kept(_ call: CAPPluginCall) throws -> KeptFolder {
        guard let account = call.getString("account"), let pin = call.getInt("pinId"),
              let folder = try KeptFolders.shelf().read().folders.first(where: { $0.account == account && $0.pinId == pin }) else {
            throw CocoaError(.fileNoSuchFile)
        }
        return folder
    }

    @objc func keepFolder(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let session = try session(call)
            guard let path = ServerPath.clean(call.getString("path") ?? "") else { throw CocoaError(.fileNoSuchFile) }
            if Self.isLocked(session.account), !(await agreesToOpenFolder()) { throw CancellationError() }
            guard !(try await ServerClient(server: session.server, token: session.token).look(path).encrypted) else {
                throw ServerError.because("encrypted")
            }
            let shelf = try KeptFolders.shelf()
            switch try shelf.change({ $0.keep(account: session.account, server: session.server, path: path) }) {
            case .already(let pin):
                if let folder = try shelf.read().folders.first(where: { $0.pinId == pin }), await FolderDomains.isOff(folder) { askToTurnOn(folder) }
                return ["outcome": "already", "pinId": pin]
            case .covered(let parent): return ["outcome": "covered", "parent": parent]
            case .kept(let folder, let absorbed):
                do {
                    try await mint(folder, session)
                    try await FolderDomains.add(FolderDomains.domain(folder, among: shelf.read().folders))
                } catch {
                    _ = try? await FolderDomains.remove(folder, accountToken: session.token)
                    throw error
                }
                for inner in absorbed { _ = try? await FolderDomains.remove(inner, accountToken: session.token) }
                await FolderDomains.wake(folder)
                // Fetched when the app is opened again, with the place turned on.
                if await FolderDomains.isOff(folder) {
                    askToTurnOn(folder)
                    return ["outcome": "kept", "pinId": folder.pinId]
                }
                if !KeepGoing.start(title: AppGroup.say("keep_title", "Keeping {folder} on this phone", "{folder} bu telefona indiriliyor", ["folder": folder.name]),
                                    subtitle: AppGroup.say("keep_text", "Fetching its files", "Dosyaları alınıyor"),
                                    work: { await FolderFiller.shared.fill(folder, $0).value },
                                    stop: { await FolderFiller.shared.stop(folder.pinId) }) { await FolderFiller.shared.fill(folder, nil) }
                return ["outcome": "kept", "pinId": folder.pinId]
            }
        }
    }

    private func mint(_ folder: KeptFolder, _ session: Session) async throws {
        let device = await MainActor.run { Self.deviceName }
        let key = try await ServerClient(server: session.server, token: session.token)
            .mint(label: KeyLabel.make("sync", device: device, folder: folder.path), verbs: "read,write,delete", folder: folder.path)
        try SharedKeychain.save(Data(key.token.utf8), as: folder.keyName)
        try KeptFolders.shelf().change { $0.edit(folder.pinId) { $0.keyId = key.id; $0.status = "queued" } }
    }

    /// The lock covers the app. iOS has no way to take a folder out of the
    /// Files app for a while without deleting its copy, so it is said first.
    @MainActor
    private func agreesToOpenFolder() async -> Bool {
        guard let host = bridge?.viewController, host.presentedViewController == nil else { return false }
        return await withCheckedContinuation { answer in
            let alert = UIAlertController(
                title: AppGroup.say("lock_folders_title", "The lock does not cover kept folders", "Kilit, saklanan klasörleri kapsamaz"),
                message: AppGroup.say("lock_folders_text", "This folder will be in the Files app, where anyone who can unlock this phone can open it.",
                                      "Bu klasör Dosyalar uygulamasında görünür; bu telefonun kilidini açabilen herkes onu açabilir."),
                preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: AppGroup.say("cancel", "Cancel", "Vazgeç"), style: .cancel) { _ in answer.resume(returning: false) })
            alert.addAction(UIAlertAction(title: AppGroup.say("keep_folder", "Keep on phone", "Telefonda sakla"), style: .default) { _ in answer.resume(returning: true) })
            host.present(alert, animated: true)
        }
    }

    /// Only the person can turn a place on, and only in the Files app.
    private func askToTurnOn(_ folder: KeptFolder) {
        Task { @MainActor in
            guard let host = bridge?.viewController, host.presentedViewController == nil else { return }
            let alert = UIAlertController(
                title: AppGroup.say("turn_on_title", "Turn on “{folder}” in the Files app", "“{folder}” konumunu Dosyalar uygulamasında aç", ["folder": folder.name]),
                message: AppGroup.say("turn_on_text", "iPhone adds new places turned off. In Files, open Browse, tap filex and turn it on. The folder is fetched when you come back to filex.",
                                      "iPhone yeni konumları kapalı ekler. Dosyalar'da Göz At'ı aç, filex'e dokun ve onu etkinleştir. Klasör, filex'e döndüğünde indirilir."),
                preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: AppGroup.say("later", "Later", "Sonra"), style: .cancel))
            alert.addAction(UIAlertAction(title: AppGroup.say("open_files", "Open Files", "Dosyalar'ı aç"), style: .default) { _ in
                if let files = URL(string: "shareddocuments://") { UIApplication.shared.open(files) }
            })
            host.present(alert, animated: true)
        }
    }

    @objc func folderPins(_ call: CAPPluginCall) {
        answer(call) {
            let mine = try KeptFolders.shelf().read().folders.filter { $0.account == call.getString("account") }
            var rows: [[String: Any]] = []
            for folder in mine {
                let filling = await FolderFiller.shared.isFilling(folder.pinId)
                var row: [String: Any] = [
                    "pinId": folder.pinId, "path": folder.path, "name": folder.name,
                    "status": folder.isStale() ? (folder.lastSync == nil ? "queued" : "idle") : folder.status == "idle" && filling ? "syncing" : folder.status,
                    "bytes": try FolderSession.shelf(folder.pinId).read().bytes,
                    // The Files app sends each change itself; none waits for an answer here.
                    "heldUploads": 0, "heldDeletes": 0, "hasKey": SharedKeychain.load(folder.keyName) != nil,
                ]
                if let last = folder.lastSync { row["lastSync"] = last }
                rows.append(row)
            }
            return ["folders": rows]
        }
    }

    @objc func syncFolders(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let pin = call.getInt("pinId")
            for folder in try KeptFolders.shelf().read().folders
            where folder.account == call.getString("account") && (pin == nil || pin == folder.pinId) {
                try KeptFolders.shelf().change { $0.hurry(folder.pinId) }
                await FolderDomains.wake(folder)
                if await FolderDomains.isOff(folder) { askToTurnOn(folder) } else { await FolderFiller.shared.fill(folder, nil) }
            }
            return [:]
        }
    }

    @objc func releaseFolder(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let folder = try kept(call)
            if call.getBool("discard") != true {
                let waiting = await FolderDomains.pending(folder)
                if waiting.uploads + waiting.deletes > 0 { return ["removed": false, "uploads": waiting.uploads, "deletes": waiting.deletes] }
            }
            let outcome = try await FolderDomains.remove(folder, accountToken: call.getString("token"))
            return ["removed": true, "revoked": outcome.rawValue]
        }
    }

    @objc func resumeFolder(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let folder = try kept(call)
            try await mint(folder, session(call))
            let manager = FolderDomains.manager(folder)
            try? await manager?.signalErrorResolved(NSFileProviderError(.notAuthenticated))
            await FolderDomains.wake(folder)
            return [:]
        }
    }

    // Android holds a pass that would delete a lot; here the Files app deletes only what the person deleted in it.
    @objc func settleFolder(_ call: CAPPluginCall) { call.resolve() }

    @objc func forgetFolders(_ call: CAPPluginCall) {
        answer(call) { [self] in
            guard let account = call.getString("account") else { throw CocoaError(.fileNoSuchFile) }
            var revoked = 0, left = 0
            for folder in try KeptFolders.shelf().read().folders where folder.account == account {
                if try await FolderDomains.remove(folder, accountToken: call.getString("token")) == .revoked { revoked += 1 } else { left += 1 }
            }
            if let outcome = await BackupRunner.shared.forget(account, token: call.getString("token")) {
                if outcome == .revoked { revoked += 1 } else { left += 1 }
            }
            for outcome in await UploadRunner.shared.forget(account, token: call.getString("token")) {
                if outcome == .revoked { revoked += 1 } else { left += 1 }
            }
            await forgetPush(account, token: call.getString("token"))
            return ["revoked": revoked, "left": left]
        }
    }

    /// The page locked the account: its key and its fetched copies leave memory
    /// and the cache. Kept folders stay in the Files app (see agreesToOpenFolder).
    @objc func lockAccount(_ call: CAPPluginCall) {
        if session?.account == call.getString("account") {
            session = nil
            downloads.deactivate()
        }
        call.resolve()
    }

    @objc func getSyncOptions(_ call: CAPPluginCall) {
        answer(call) { ["wifiOnly": try KeptFolders.shelf().read().wifiOnly] }
    }

    @objc func setSyncOptions(_ call: CAPPluginCall) {
        answer(call) {
            let wifiOnly = call.getBool("wifiOnly") ?? false
            try KeptFolders.shelf().change { $0.wifiOnly = wifiOnly }
            Task { await FolderDomains.wakeAll() }
            UploadRunner.shared.resume()
            return ["wifiOnly": wifiOnly]
        }
    }
}
