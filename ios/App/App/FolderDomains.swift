import Capacitor
import FileProvider
import UIKit

/// The kept folders and whole servers in the Files app: one File Provider domain each. The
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

    static func domain(_ place: ServerPlace, among all: [ServerPlace]) -> NSFileProviderDomain {
        let host = URL(string: place.server)?.host ?? place.server
        let twin = all.contains { $0.number != place.number && URL(string: $0.server)?.host == URL(string: place.server)?.host }
        let domain = NSFileProviderDomain(identifier: NSFileProviderDomainIdentifier(rawValue: place.domain),
                                          displayName: twin ? "\(host) · \(place.email)" : host)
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
    static func isOff(_ folder: KeptFolder) async -> Bool { await isOff(domain(folder, among: [])) }

    static func isOff(_ domain: NSFileProviderDomain) async -> Bool {
        let place = try? await NSFileProviderManager.domains().first { $0.identifier == domain.identifier }
        if place?.userEnabled == false { return true }
        // It may still say "on" just after it was added.
        return await FolderFiller.isRefused(NSFileProviderManager(for: domain))
    }

    static func wake(_ folder: KeptFolder) async {
        do { try await manager(folder)?.signalEnumerator(for: .workingSet) } catch {
            AppGroup.log.error("folder: not woken: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
        }
    }

    static func wakeAll() async {
        guard let book = try? KeptFolders.shelf().read() else { return }
        for folder in book.folders { await wake(folder) }
        for place in book.places { await wake(place) }
        await FolderFiller.shared.fillAll()
    }

    static func wake(_ place: ServerPlace) async {
        try? await NSFileProviderManager(for: domain(place, among: []))?.signalEnumerator(for: .workingSet)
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
        let value = SharedKeychain.load(key)
        let outcome = await end(server: server, token: value.map { String(decoding: $0, as: UTF8.self) }, keyId: keyId, accountToken: accountToken)
        // The backup's name is used again: a key made meanwhile stays.
        if SharedKeychain.load(key) == value { SharedKeychain.delete(key) }
        return outcome
    }

    /// The same for a key this phone names no more.
    @discardableResult
    static func end(server: String, token: String?, keyId: Int64?, accountToken: String?) async -> ServerClient.Revocation {
        var outcome = ServerClient.Revocation.unsupported
        if let token { outcome = await ServerClient(server: server, token: token).revokeSelf() }
        if outcome != .revoked, let keyId, let accountToken {
            let other = await ServerClient(server: server, token: accountToken).revoke(id: keyId)
            if other == .revoked || outcome == .unsupported { outcome = other }
        }
        if outcome != .revoked, token != nil || keyId != nil { AppGroup.log.error("a key was not ended on the server: \(outcome.rawValue, privacy: .public)") }
        return outcome
    }

    /// A key that was made and is not wanted any more: with itself, else with the account's.
    static func giveBack(_ key: (token: String, id: Int64?), _ session: FilexNativePlugin.Session) async {
        await end(server: session.server, token: key.token, keyId: key.id, accountToken: session.token)
    }

    /// Writes down what a new key is for, unless the person signed out since: then the key goes back.
    static func keep<T>(_ key: (token: String, id: Int64?), _ session: FilexNativePlugin.Session, since: Int, _ work: () throws -> T) async throws -> T {
        do {
            return try SignOuts.shared.keep(session.account, since: since, work)
        } catch {
            await giveBack(key, session)
            throw error
        }
    }

    /// A key for each storage the server has now; those of storages that are gone end.
    static func fit(_ place: ServerPlace, _ session: FilexNativePlugin.Session, since: Int) async throws -> ServerPlace {
        let client = ServerClient(server: session.server, token: session.token)
        let names = try await client.storages()
        if names == place.storages.map(\.name) { return place }
        var place = place
        let device = await MainActor.run { FilexNativePlugin.deviceName }
        for gone in place.storages where !names.contains(gone.name) {
            _ = await revoke(server: place.server, key: gone.keyName, keyId: gone.keyId, accountToken: session.token)
        }
        place.storages.removeAll { !names.contains($0.name) }
        for name in names where !place.storages.contains(where: { $0.name == name }) {
            let folder = name + "://"
            let key = try await client.mint(label: KeyLabel.make("files", device: device, folder: folder), verbs: "read,write,delete", folder: folder)
            let storage = ServerPlace.Storage(name: name, keyName: place.domain + "." + UUID().uuidString, keyId: key.id)
            place.storages.append(storage)
            let now = place
            // After each one: a key that is written down can be ended.
            try await keep(key, session, since: since) {
                try SharedKeychain.save(Data(key.token.utf8), as: storage.keyName)
                try KeptFolders.shelf().change { $0.put(now) }
            }
        }
        place.storages.sort { (names.firstIndex(of: $0.name) ?? 0) < (names.firstIndex(of: $1.name) ?? 0) }
        let now = place
        try SignOuts.shared.keep(session.account, since: since) { try KeptFolders.shelf().change { $0.put(now) } }
        return place
    }

    static func remove(_ place: ServerPlace, accountToken: String?) async throws -> [ServerClient.Revocation] {
        do {
            _ = try await NSFileProviderManager.remove(domain(place, among: []), mode: .removeAll)
        } catch let error as NSError where error.domain == NSFileProviderErrorDomain { /* It was not there. */ }
        var outcomes: [ServerClient.Revocation] = []
        for storage in place.storages {
            outcomes.append(await revoke(server: place.server, key: storage.keyName, keyId: storage.keyId, accountToken: accountToken))
        }
        try KeptFolders.shelf().change { $0.dropPlace(place.number) }
        try? FolderSession.shelf(place).remove()
        return outcomes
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
            let since = SignOuts.shared.count(session.account)
            guard let path = ServerPath.clean(call.getString("path") ?? "") else { throw CocoaError(.fileNoSuchFile) }
            if Self.isLocked(session.account), !(await agreesToOpenFolder()) { throw CancellationError() }
            return try await keep(path, session, since: since)
        }
    }

    func keep(_ path: String, _ session: Session, since: Int) async throws -> [String: Any] {
        guard !(try await ServerClient(server: session.server, token: session.token).look(path).encrypted) else {
            throw ServerError.because("encrypted")
        }
        let shelf = try KeptFolders.shelf()
        switch try SignOuts.shared.keep(session.account, since: since, { try shelf.change({ $0.keep(account: session.account, server: session.server, path: path) }) }) {
        case .already(let pin):
            if let folder = try shelf.read().folders.first(where: { $0.pinId == pin }), await FolderDomains.isOff(folder) { askToTurnOn(folder) }
            return ["outcome": "already", "pinId": pin]
        case .covered(let parent): return ["outcome": "covered", "parent": parent]
        case .kept(let folder, let absorbed):
            do {
                try await mint(folder, session, since: since)
                try await FolderDomains.add(FolderDomains.domain(folder, among: shelf.read().folders))
                // Signed out while iOS added it: it goes again.
                try SignOuts.shared.keep(session.account, since: since) {}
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

    private func mint(_ folder: KeptFolder, _ session: Session, since: Int) async throws {
        let device = await MainActor.run { Self.deviceName }
        let key = try await ServerClient(server: session.server, token: session.token)
            .mint(label: KeyLabel.make("sync", device: device, folder: folder.path), verbs: "read,write,delete", folder: folder.path)
        try await FolderDomains.keep(key, session, since: since) {
            try SharedKeychain.save(Data(key.token.utf8), as: folder.keyName)
            try KeptFolders.shelf().change { $0.edit(folder.pinId) { $0.keyId = key.id; $0.status = "queued" } }
        }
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

    // --- the whole server ----------------------------------------------

    /// ⚠ Not for an account behind the lock: iOS has no way to hide a place for a while.
    private func filesApp(_ account: String) throws -> [String: Any] {
        ["supported": !Self.isLocked(account), "enabled": try KeptFolders.shelf().read().places.contains { $0.account == account }]
    }

    @objc func getFilesApp(_ call: CAPPluginCall) {
        answer(call) { [self] in try filesApp(call.getString("account") ?? "") }
    }

    @objc func setFilesApp(_ call: CAPPluginCall) {
        answer(call) { [self] in
            let session = try session(call)
            let since = SignOuts.shared.count(session.account)
            let shelf = try KeptFolders.shelf()
            if call.getBool("enabled") != true {
                for place in shelf.read().places where place.account == session.account { _ = try await FolderDomains.remove(place, accountToken: session.token) }
                return try filesApp(session.account)
            }
            if Self.isLocked(session.account) { throw ServerError.because("locked") }
            return try await showServer(session, since: since)
        }
    }

    func showServer(_ session: Session, since: Int) async throws -> [String: Any] {
        let shelf = try KeptFolders.shelf()
        let place = try shelf.change { $0.place(account: session.account, server: session.server) }
        let domain = FolderDomains.domain(place, among: shelf.read().places)
        do {
            _ = try await FolderDomains.fit(place, session, since: since)
            try await FolderDomains.add(domain)
            try SignOuts.shared.keep(session.account, since: since) {}
        } catch {
            let made = shelf.read().places.first { $0.number == place.number } ?? place
            _ = try? await FolderDomains.remove(made, accountToken: session.token)
            throw error
        }
        if await FolderDomains.isOff(domain) { askToTurnOn(domain.displayName, fetched: false) }
        return try filesApp(session.account)
    }

    /// The account was opened: its place follows the server's storages, and
    /// goes when the account is behind the lock now.
    func renewServerPlace() {
        guard let session else { return }
        let since = SignOuts.shared.count(session.account)
        Task {
            guard let place = try? KeptFolders.shelf().read().places.first(where: { $0.account == session.account }) else { return }
            if Self.isLocked(session.account) { _ = try? await FolderDomains.remove(place, accountToken: session.token); return }
            if let now = try? await FolderDomains.fit(place, session, since: since), now != place { await FolderDomains.wake(now) }
        }
    }

    private func askToTurnOn(_ folder: KeptFolder) { askToTurnOn(folder.name, fetched: true) }

    /// Only the person can turn a place on, and only in the Files app.
    private func askToTurnOn(_ name: String, fetched: Bool) {
        Task { @MainActor in
            guard let host = bridge?.viewController, host.presentedViewController == nil else { return }
            let alert = UIAlertController(
                title: AppGroup.say("turn_on_title", "Turn on “{folder}” in the Files app", "“{folder}” konumunu Dosyalar uygulamasında aç", ["folder": name]),
                message: fetched
                    ? AppGroup.say("turn_on_text", "iPhone adds new places turned off. In Files, open Browse, tap filex and turn it on. The folder is fetched when you come back to filex.",
                                   "iPhone yeni konumları kapalı ekler. Dosyalar'da Göz At'ı aç, filex'e dokun ve onu etkinleştir. Klasör, filex'e döndüğünde indirilir.")
                    : AppGroup.say("turn_on_server_text", "iPhone adds new places turned off. In Files, open Browse, tap filex and turn it on.",
                                   "iPhone yeni konumları kapalı ekler. Dosyalar'da Göz At'ı aç, filex'e dokun ve onu etkinleştir."),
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
            let session = try session(call)
            let since = SignOuts.shared.count(session.account)
            try await renew(try kept(call), session, since: since)
            return [:]
        }
    }

    /// A new key for a folder whose key the server no longer accepts.
    func renew(_ folder: KeptFolder, _ session: Session, since: Int) async throws {
        try await mint(folder, session, since: since)
        try? await FolderDomains.manager(folder)?.signalErrorResolved(NSFileProviderError(.notAuthenticated))
        await FolderDomains.wake(folder)
    }

    // Android holds a pass that would delete a lot; here the Files app deletes only what the person deleted in it.
    @objc func settleFolder(_ call: CAPPluginCall) { call.resolve() }

    @objc func forgetFolders(_ call: CAPPluginCall) {
        answer(call) { [self] in
            guard let account = call.getString("account") else { throw CocoaError(.fileNoSuchFile) }
            let done = await signOut(account, token: call.getString("token"))
            return ["revoked": done.revoked, "left": done.left]
        }
    }

    func signOut(_ account: String, token: String?) async -> (revoked: Int, left: Int) {
        // From here on nothing that is still being made for the account is written down.
        SignOuts.shared.begin(account)
        defer { SignOuts.shared.end(account) }
        var outcomes: [ServerClient.Revocation] = []
        let book = try? KeptFolders.shelf().read()
        // What cannot be taken away does not keep the rest: its keys end all the same, and it counts as left.
        if book == nil { outcomes.append(.failed) }
        for folder in book?.folders ?? [] where folder.account == account {
            do { outcomes.append(try await FolderDomains.remove(folder, accountToken: token)) } catch {
                AppGroup.log.error("folder: not taken away: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
                _ = await FolderDomains.revoke(server: folder.server, key: folder.keyName, keyId: folder.keyId, accountToken: token)
                outcomes.append(.failed)
            }
        }
        for place in book?.places ?? [] where place.account == account {
            do { outcomes += try await FolderDomains.remove(place, accountToken: token) } catch {
                AppGroup.log.error("server: not taken away: \((error as NSError).domain, privacy: .public) \((error as NSError).code)")
                for storage in place.storages { _ = await FolderDomains.revoke(server: place.server, key: storage.keyName, keyId: storage.keyId, accountToken: token) }
                outcomes.append(.failed)
            }
        }
        if let outcome = await BackupRunner.shared.forget(account, token: token) { outcomes.append(outcome) }
        outcomes += await UploadRunner.shared.forget(account, token: token)
        await forgetPush(account, token: token)
        let revoked = outcomes.filter { $0 == .revoked }.count
        return (revoked, outcomes.count - revoked)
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
